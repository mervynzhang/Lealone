/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.db.index;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import com.lealone.common.exceptions.DbException;
import com.lealone.common.logging.Logger;
import com.lealone.common.logging.LoggerFactory;
import com.lealone.db.Database;
import com.lealone.db.DbObjectType;
import com.lealone.db.async.AsyncPeriodicTask;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.link.LinkableBase;
import com.lealone.db.link.LinkableList;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.row.Row;
import com.lealone.db.scheduler.InternalScheduler;
import com.lealone.db.scheduler.Scheduler;
import com.lealone.db.scheduler.SchedulerFactory;
import com.lealone.db.scheduler.SchedulerListener;
import com.lealone.db.scheduler.SchedulerTaskManager;
import com.lealone.db.scheduler.SchedulerThread;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.StandardTable;
import com.lealone.db.value.Value;
import com.lealone.transaction.Transaction;

public class IndexOperator implements Runnable, SchedulerTaskManager {

    private static final Logger logger = LoggerFactory.getLogger(IndexOperator.class);

    private final InternalScheduler scheduler;
    private final StandardTable table;
    private final Index index;
    private final ServerSession session; // 这个session只用于加锁
    private final ServerSession ioSession; // 这个session只用于执行索引操作
    private final AsyncPeriodicTask task;

    private final LinkableList<IndexOperation>[] pendingIosArray;
    private final boolean[] taskManagerAdded;
    private final AtomicLong indexOperationSize = new AtomicLong(0);
    private final AtomicBoolean indexOperationErrorLogged = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final DbObjectLock lock = new DbObjectLock(DbObjectType.INDEX);
    private static final long FLUSH_TIMEOUT_MS = 5000;
    private final Object pendingPageLock = new Object();
    private final ArrayList<PendingPageTransaction> pendingPageTransactions = new ArrayList<>();

    private static final class PendingPageTransaction {
        final InternalScheduler scheduler;
        final Transaction transaction;

        PendingPageTransaction(InternalScheduler scheduler, Transaction transaction) {
            this.scheduler = scheduler;
            this.transaction = transaction;
        }
    }

    @SuppressWarnings("unchecked")
    public IndexOperator(InternalScheduler scheduler, StandardTable table, Index index) {
        this.scheduler = scheduler;
        this.table = table;
        this.index = index;
        Database db = table.getDatabase();
        session = db.createSession(db.getSystemUser(), scheduler);
        ioSession = db.createSession(db.getSystemUser(), scheduler);
        ioSession.setRedoLogEnabled(false);
        task = new AsyncPeriodicTask(0, 100, this);
        scheduler.addPeriodicTask(task);
        pendingIosArray = new LinkableList[scheduler.getSchedulerFactory().getSchedulerCount()];
        taskManagerAdded = new boolean[pendingIosArray.length];
    }

    public boolean hasPendingIndexOperation() {
        return indexOperationSize.get() > 0;
    }

    /**
     * 把还没有执行的索引操作尽量执行完，返回还留在队列里的事务的最小事务id。
     * 非唯一索引的写操作是异步批量执行的，执行checkpoint或关闭数据库时如果不先flush，
     * 索引map会被保存成不完整的状态，而checkpoint同时会截断redo log，
     * 重启后索引里就会永久丢失这部分记录(全表扫描正常，走索引的等值查询查不到)。
     * 如果有些索引操作所属的事务还没有提交，它们不能执行，checkpoint必须把
     * lastTransactionId限制在这些事务之前，让redo log在重启时把这些索引操作重做一遍。
     */
    public long flush() {
        if (!hasPendingIndexOperation() && !hasAnyPendingPageOperations())
            return Long.MAX_VALUE;
        Scheduler currentScheduler = SchedulerThread.currentScheduler();
        if (isOnSchedulerThread(scheduler) && currentScheduler == scheduler) {
            // 当前线程就是这个索引操作绑定的调度器线程，不能sleep等待自己。
            // 直接执行并处理完page operation后继续，直到没有可执行的索引操作。
            long deadline = System.currentTimeMillis() + FLUSH_TIMEOUT_MS;
            while (System.currentTimeMillis() < deadline) {
                long lastSize = indexOperationSize.get();
                if (lastSize > 0) {
                    run();
                }
                if (hasAnyPendingPageOperations()) {
                    if (!waitForPendingPageOperations(null)) {
                        break;
                    }
                    continue;
                }
                if (indexOperationSize.get() == lastSize || !hasExecutableIndexOperation()) {
                    break;
                }
                Thread.yield();
            }
            return getMinPendingTransactionId();
        }
        if (SchedulerThread.isScheduler() && currentScheduler instanceof InternalScheduler) {
            // 当前线程是另一个调度器线程: 不能sleep阻塞自己的调度器(可能正好有page operation要执行)，
            // 用当前调度器的listener.await驱动自己的page operation，同时唤醒目标调度器执行索引操作
            InternalScheduler driver = (InternalScheduler) currentScheduler;
            long deadline = System.currentTimeMillis() + FLUSH_TIMEOUT_MS;
            Runnable wakeups = () -> {
                task.resetLast();
                wakeUpPendingSchedulers(null);
                scheduler.wakeUp();
            };
            BooleanSupplier done = () -> !hasExecutableIndexOperation()
                    && !hasAnyPendingPageOperations();
            while (System.currentTimeMillis() < deadline && !done.getAsBoolean()) {
                wakeups.run();
                if (!awaitWhileDriving(driver, done, wakeups, deadline)) {
                    break;
                }
            }
            return getMinPendingTransactionId();
        }
        long deadline = System.currentTimeMillis() + FLUSH_TIMEOUT_MS;
        // 索引操作只是把page operation提交给调度器，所以还要等page operation真正执行完
        while ((hasExecutableIndexOperation() || hasAnyPendingPageOperations())
                && System.currentTimeMillis() < deadline) {
            task.resetLast(); // 让周期任务马上执行，不用等下一次100ms周期
            wakeUpPendingSchedulers(null);
            scheduler.wakeUp();
            try {
                Thread.sleep(1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return getMinPendingTransactionId();
            }
        }
        return getMinPendingTransactionId();
    }

    // 只有真正的调度器线程才能直接驱动调度器/直接取消任务。
    // 客户端线程或main线程可能通过SchedulerThread.bindScheduler绑定到某个scheduler，
    // currentScheduler()也会返回它，但当前线程并不是该scheduler的线程，不能在上面跑
    // listener.await()/cancelTask()。
    private static boolean isOnSchedulerThread(InternalScheduler target) {
        if (target == null || !SchedulerThread.isScheduler())
            return false;
        Thread current = Thread.currentThread();
        return target.getThread() == current || SchedulerThread.currentScheduler() == target;
    }

    // 在当前调度器线程上通过listener.await驱动自己的page operation，直到条件满足或超时。
    // watcher是普通线程，可以安全sleep/轮询，不会阻塞调度器线程。
    private boolean awaitWhileDriving(InternalScheduler driver, BooleanSupplier done,
            Runnable wakeups, long deadline) {
        if (done.getAsBoolean())
            return true;
        if (!SchedulerThread.isScheduler() || !isOnSchedulerThread(driver)) {
            // 非调度器线程不能调用driver.createSchedulerListener().await()(会在这个线程里跑调度循环)，
            // 退化为普通轮询等待
            while (!done.getAsBoolean() && System.currentTimeMillis() < deadline) {
                if (wakeups != null)
                    wakeups.run();
                try {
                    Thread.sleep(1);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return done.getAsBoolean();
        }
        SchedulerListener<Boolean> listener = driver.createSchedulerListener();
        Thread watcher = new Thread(() -> {
            while (!done.getAsBoolean() && System.currentTimeMillis() < deadline) {
                if (wakeups != null)
                    wakeups.run();
                try {
                    Thread.sleep(1);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            listener.handle(new AsyncResult<>(done.getAsBoolean()));
        }, "index-operator-waiter");
        watcher.setDaemon(true);
        watcher.start();
        try {
            Boolean doneResult = listener.await();
            return Boolean.TRUE.equals(doneResult) && done.getAsBoolean();
        } catch (Throwable t) {
            logger.warn("Failed to wait while driving scheduler page operations: " + table.getName()
                    + " " + index.getName(), t);
            return false;
        } finally {
            try {
                watcher.join(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // 是否有可以立即执行的索引操作(已经提交或已经回滚)，未提交的事务会阻塞它后面的索引操作
    private boolean hasExecutableIndexOperation() {
        return hasExecutableIndexOperation(null);
    }

    private boolean hasExecutableIndexOperation(ServerSession session) {
        synchronized (pendingIosArray) {
            for (int i = 0, len = pendingIosArray.length; i < len; i++) {
                LinkableList<IndexOperation> pendingIos = pendingIosArray[i];
                if (pendingIos == null)
                    continue;
                IndexOperation io = pendingIos.getHead();
                while (io != null && io.isCompleted())
                    io = io.getNext();
                if (io != null) {
                    int status = getStatus(io);
                    if (status != 0)
                        return true;
                    if (session != null && io.transaction == session.getTransaction())
                        return true;
                }
            }
        }
        return false;
    }

    // 还没有执行完的索引操作所属事务的最小事务id，没有就返回Long.MAX_VALUE
    private long getMinPendingTransactionId() {
        long minTid = Long.MAX_VALUE;
        synchronized (pendingIosArray) {
            for (int i = 0, len = pendingIosArray.length; i < len; i++) {
                LinkableList<IndexOperation> pendingIos = pendingIosArray[i];
                if (pendingIos == null)
                    continue;
                IndexOperation io = pendingIos.getHead();
                while (io != null) {
                    if (!io.isCompleted()) {
                        try {
                            long tid = io.getTransaction().getTransactionId();
                            if (tid < minTid)
                                minTid = tid;
                        } catch (Exception e) {
                            // 事务已经关闭时忽略
                        }
                    }
                    io = io.getNext();
                }
            }
        }
        long pageTid = getMinPendingPageOperationTransactionId();
        if (pageTid < minTid)
            minTid = pageTid;
        return minTid;
    }

    private void recordPendingPageTransaction(InternalScheduler target, Transaction transaction) {
        if (target == null || transaction == null)
            return;
        synchronized (pendingPageLock) {
            for (int i = 0, size = pendingPageTransactions.size(); i < size; i++) {
                PendingPageTransaction p = pendingPageTransactions.get(i);
                if (p.scheduler == target && p.transaction == transaction)
                    return;
            }
            pendingPageTransactions.add(new PendingPageTransaction(target, transaction));
        }
    }

    private void clearPendingPageTransactions() {
        synchronized (pendingPageLock) {
            pendingPageTransactions.clear();
        }
    }

    private boolean hasAnyPendingPageOperations() {
        if (scheduler.hasPendingPageOperations())
            return true;
        synchronized (pendingPageLock) {
            boolean any = false;
            for (int i = pendingPageTransactions.size() - 1; i >= 0; i--) {
                PendingPageTransaction p = pendingPageTransactions.get(i);
                if (p.scheduler.hasPendingPageOperations())
                    any = true;
                else
                    pendingPageTransactions.remove(i);
            }
            return any;
        }
    }

    private void addPendingPageScheduler(List<InternalScheduler> list, InternalScheduler target) {
        if (target == null || !target.hasPendingPageOperations())
            return;
        for (int i = 0, size = list.size(); i < size; i++) {
            if (list.get(i) == target)
                return;
        }
        list.add(target);
    }

    private List<InternalScheduler> collectPendingPageSchedulers(ServerSession session) {
        List<InternalScheduler> list = new ArrayList<>(4);
        addPendingPageScheduler(list, scheduler);
        if (session != null)
            addPendingPageScheduler(list, session.getScheduler());
        synchronized (pendingPageLock) {
            for (int i = pendingPageTransactions.size() - 1; i >= 0; i--) {
                PendingPageTransaction p = pendingPageTransactions.get(i);
                if (p.scheduler.hasPendingPageOperations())
                    addPendingPageScheduler(list, p.scheduler);
                else
                    pendingPageTransactions.remove(i);
            }
        }
        return list;
    }

    private void wakeUpPendingSchedulers(ServerSession session) {
        List<InternalScheduler> targets = collectPendingPageSchedulers(session);
        for (int i = 0, size = targets.size(); i < size; i++) {
            targets.get(i).wakeUp();
        }
    }

    private long getMinPendingPageOperationTransactionId() {
        synchronized (pendingPageLock) {
            long minTid = Long.MAX_VALUE;
            for (int i = pendingPageTransactions.size() - 1; i >= 0; i--) {
                PendingPageTransaction p = pendingPageTransactions.get(i);
                if (!p.scheduler.hasPendingPageOperations()) {
                    pendingPageTransactions.remove(i);
                    continue;
                }
                try {
                    long tid = p.transaction.getTransactionId();
                    if (tid < minTid)
                        minTid = tid;
                } catch (Exception e) {
                    // 事务已经关闭时忽略
                }
            }
            return minTid;
        }
    }

    private boolean hasPendingPageOperations(ServerSession session) {
        if (scheduler.hasPendingPageOperations())
            return true;
        if (session != null) {
            InternalScheduler s = session.getScheduler();
            if (s != null && s != scheduler && s.hasPendingPageOperations())
                return true;
        }
        return hasAnyPendingPageOperations();
    }

    // 等待调度器把排队的page operation真正执行完。当前线程是调度器线程时
    // 不能sleep，否则自己等自己死锁，需要通过调度器的listener循环来执行page operation。
    private boolean waitForPageOperations(InternalScheduler target) {
        if (!target.hasPendingPageOperations()) {
            return true;
        }
        Scheduler currentScheduler = SchedulerThread.currentScheduler();
        if (SchedulerThread.isScheduler() && currentScheduler instanceof InternalScheduler
                && isOnSchedulerThread((InternalScheduler) currentScheduler)) {
            long deadline = System.currentTimeMillis() + FLUSH_TIMEOUT_MS;
            BooleanSupplier done = () -> !target.hasPendingPageOperations();
            Runnable wakeups = target::wakeUp;
            // 即使当前是另一个调度器线程也不能sleep，要驱动当前调度器的page operation
            return awaitWhileDriving((InternalScheduler) currentScheduler, done, wakeups, deadline);
        }
        long deadline = System.currentTimeMillis() + FLUSH_TIMEOUT_MS;
        while (target.hasPendingPageOperations() && System.currentTimeMillis() < deadline) {
            target.wakeUp();
            try {
                Thread.sleep(1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return !target.hasPendingPageOperations();
            }
        }
        return !target.hasPendingPageOperations();
    }

    private boolean waitForPendingPageOperations(ServerSession session) {
        while (true) {
            List<InternalScheduler> targets = collectPendingPageSchedulers(session);
            if (targets.isEmpty())
                return true;
            for (int i = 0, size = targets.size(); i < size; i++) {
                if (!waitForPageOperations(targets.get(i)))
                    return false;
            }
            if (!hasPendingPageOperations(session))
                return true;
        }
    }

    public boolean hasPendingOperations(ServerSession session) {
        return hasPendingIndexOperation() || hasPendingPageOperations(session);
    }

    // 供同步find调用：把已提交的索引操作以及它们产生的page operation都执行完
    public boolean drain(ServerSession session) {
        if (!hasPendingOperations(session))
            return true;
        long deadline = System.currentTimeMillis() + FLUSH_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            if (hasPendingIndexOperation()) {
                run(session);
            }
            if (hasPendingPageOperations(session)) {
                if (!waitForPendingPageOperations(session))
                    return false;
                continue;
            }
            if (!hasPendingIndexOperation()) {
                return true;
            }
            if (!hasExecutableIndexOperation(session)) {
                return true;
            }
        }
        return !hasPendingIndexOperation() && !hasPendingPageOperations(session);
    }

    private void addIndexOperation(InternalScheduler currentScheduler, IndexOperation io) {
        // 加索引操作的线程(客户端线程或调度线程)可能跟gcCompletedTasks所在的调度线程不同，
        // 不加锁时LinkableList会被并发修改，索引操作会丢失
        int schedulerId = currentScheduler.getId();
        boolean needAddTaskManager = false;
        synchronized (pendingIosArray) {
            if (closed.get())
                return;
            LinkableList<IndexOperation> pendingIos = pendingIosArray[schedulerId];
            if (pendingIos == null) {
                pendingIos = new LinkableList<>();
                pendingIosArray[schedulerId] = pendingIos;
            }
            if (!taskManagerAdded[schedulerId]) {
                taskManagerAdded[schedulerId] = true;
                needAddTaskManager = true;
            }
            pendingIos.add(io);
            indexOperationSize.incrementAndGet();
        }
        // 不能持pendingIosArray的锁去注册task manager，scheduler的taskManagers链表有自己的锁，
        // 反过来scheduler执行gcCompletedTasks时也会用pendingIosArray的锁
        if (needAddTaskManager)
            currentScheduler.addTaskManager(this);

        // 调用wakeUp会降低一点点性能
        // if (currentScheduler != scheduler)
        // scheduler.wakeUp();
    }

    @Override
    public boolean gcCompletedTasks(InternalScheduler scheduler) {
        synchronized (pendingIosArray) {
            LinkableList<IndexOperation> pendingIos = pendingIosArray[scheduler.getId()];
            if (pendingIos == null)
                return true;
            else if (pendingIos.isEmpty()) {
                pendingIosArray[scheduler.getId()] = null;
                taskManagerAdded[scheduler.getId()] = false;
                return true;
            }
            IndexOperation io = pendingIos.getHead();
            while (io != null && io.isCompleted()) {
                io = io.getNext();
                pendingIos.decrementSize();
                pendingIos.setHead(io);
            }
            if (pendingIos.getHead() == null) {
                pendingIos.setTail(null);
                pendingIosArray[scheduler.getId()] = null;
                taskManagerAdded[scheduler.getId()] = false;
                return true;
            }
            return false;
        }
    }

    private void cancelTask() {
        task.cancel();
        scheduler.removePeriodicTask(task);
        synchronized (pendingIosArray) {
            for (int i = 0; i < pendingIosArray.length; i++) {
                pendingIosArray[i] = null;
                taskManagerAdded[i] = false;
            }
            indexOperationSize.set(0);
        }
        clearPendingPageTransactions();
    }

    private void cancelOnSchedulerThread() {
        if (isOnSchedulerThread(scheduler) || scheduler.isStopped() || !scheduler.isStarted()
                || scheduler.getThread() == null) {
            cancelTask();
            return;
        }
        CountDownLatch latch = new CountDownLatch(1);
        try {
            scheduler.handle(() -> {
                try {
                    cancelTask();
                } finally {
                    latch.countDown();
                }
            });
            scheduler.wakeUp();
            if (!latch.await(FLUSH_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                logger.warn("Timed out canceling index operator on scheduler thread: "
                        + table.getName() + " " + index.getName());
                cancelTask();
            }
        } catch (Throwable t) {
            logger.warn("Failed to cancel index operator on scheduler thread: " + table.getName()
                    + " " + index.getName(), t);
            cancelTask();
        }
    }

    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        // 表已经invalid(比如drop)时索引map可能已经关闭/删除，不能再flush
        if (!table.isInvalid() && !index.isClosed()) {
            // 关闭前先把所有已提交的索引操作及它们产生的page operation执行完，
            // 否则直接cancel会丢掉已提交但还没执行的索引项，索引map落盘后与主表不一致。
            try {
                flush();
                if (hasPendingIndexOperation() || hasAnyPendingPageOperations()) {
                    logger.warn("Closing index operator with pending operations: " + table.getName()
                            + " " + index.getName() + ", pendingIndexOps="
                            + indexOperationSize.get());
                }
            } catch (Throwable t) {
                logger.warn("Failed to flush index operations before closing: " + table.getName()
                        + " " + index.getName(), t);
            }
        }
        // 与调度器线程同步地取消任务和清理pending结构，避免和run()/gcCompletedTasks并发修改
        cancelOnSchedulerThread();
        try {
            session.close();
        } catch (Throwable t) {
            logger.warn("Failed to close index operator session: " + table.getName() + " "
                    + index.getName(), t);
        }
        try {
            ioSession.close();
        } catch (Throwable t) {
            logger.warn("Failed to close index operator io session: " + table.getName() + " "
                    + index.getName(), t);
        }
    }

    @Override
    public void run() {
        run(session);
    }

    public void run(ServerSession session) {
        if (indexOperationSize.get() <= 0)
            return;
        if (!lock.tryExclusiveLock(session)) {
            if (session != this.session)
                throw DbObjectLock.LOCKED_EXCEPTION;
            return;
        }
        if (table.isInvalid()) { // 比如已经drop了
            cancelTask();
            return;
        }
        int count = 0;
        try {
            AtomicInteger index = new AtomicInteger(0);
            // 要用session的当前调度器
            InternalScheduler currentScheduler = session.getScheduler();
            Scheduler[] schedulers = currentScheduler.getSchedulerFactory().getSchedulers();
            int schedulerCount = pendingIosArray.length;
            while (indexOperationSize.get() > 0) {
                long lastSize = indexOperationSize.get();
                IndexOperation[] lastIos = new IndexOperation[schedulerCount];
                IndexOperation[] ios = new IndexOperation[schedulerCount];
                outer: for (int i = 0; i < schedulerCount; i++) {
                    while (true) {
                        IndexOperation sameTx = null;
                        IndexOperation ready = null;
                        boolean uncommitted = false;
                        synchronized (pendingIosArray) {
                            LinkableList<IndexOperation> pendingIos = pendingIosArray[i];
                            if (pendingIos == null)
                                break;
                            IndexOperation io = pendingIos.getHead();
                            while (io != null) {
                                if (io.isCompleted()) {
                                    io = io.getNext();
                                    continue;
                                }
                                int status = getStatus(io);
                                if (status == 0) {
                                    // 如果当前事务未提交，可以在当前事务中直接执行索引操作
                                    if (io.transaction == session.getTransaction())
                                        sameTx = io;
                                    else
                                        uncommitted = true;
                                    break;
                                } else if (status < 0) {
                                    io.setCompleted(true); // 已经回滚，直接废弃
                                    indexOperationSize.decrementAndGet();
                                    io = io.getNext();
                                    continue;
                                } else {
                                    ready = io;
                                    break;
                                }
                            }
                        }
                        if (uncommitted) {
                            continue outer; // 未提交，不能进行后续处理
                        }
                        if (sameTx != null) {
                            sameTx.run(this.index, session);
                            sameTx.setCompleted(true);
                            indexOperationSize.decrementAndGet();
                            InternalScheduler ss = session.getScheduler();
                            if (ss != null && ss.hasPendingPageOperations()) {
                                recordPendingPageTransaction(ss, sameTx.getTransaction());
                                if (scheduler.hasPendingPageOperations()) {
                                    recordPendingPageTransaction(scheduler, sameTx.getTransaction());
                                }
                                task.resetLast();
                                scheduler.wakeUp();
                                if (ss != scheduler) {
                                    ss.wakeUp();
                                }
                                return;
                            }
                            continue;
                        }
                        if (ready != null)
                            ios[i] = ready;
                        break;
                    }
                }
                // 找出提交时间戳最小的IndexOperation
                IndexOperation io = nextIndexOperation(ios, index);
                while (io != null) {
                    run(io);
                    int i = index.get();
                    lastIos[i] = io;
                    // 索引项的写入是异步的页操作：先结束本批次，让调度线程执行完这些页操作，
                    // 否则同一个索引的下一个操作读不到上一个操作刚写入的索引项，旧索引项会残留
                    if (hasPendingPageOperations(session)) {
                        InternalScheduler ss = session.getScheduler();
                        if (ss != null && ss.hasPendingPageOperations()) {
                            recordPendingPageTransaction(ss, io.getTransaction());
                        }
                        if (scheduler.hasPendingPageOperations()) {
                            recordPendingPageTransaction(scheduler, io.getTransaction());
                        }
                        schedulers[i].wakeUp();
                        task.resetLast(); // 让周期任务马上执行，不用等下一次100ms周期
                        scheduler.wakeUp();
                        if (ss != null && ss != scheduler) {
                            ss.wakeUp();
                        }
                        return;
                    }
                    advanceIndexOperation(ios, i, io);
                    if ((++count & 127) == 0) {
                        if (currentScheduler.yieldIfNeeded(null))
                            return;
                    }
                    io = nextIndexOperation(ios, index);
                }
                for (int i = 0; i < schedulerCount; i++) {
                    if (lastIos[i] == null) {
                        continue;
                    }
                    schedulers[i].wakeUp();
                }
                // 所有的事务都没提交，直接退出
                if (lastSize == indexOperationSize.get())
                    break;
            }
        } catch (Throwable t) {
            if (table.isInvalid()) {
                cancelTask();
            } else {
                throw DbException.convert(t);
            }
        } finally {
            if (session == this.session) {
                session.asyncCommit();
            } else {
                session.removeLock(lock);
                lock.unlockFast();
            }
        }
    }

    private void advanceIndexOperation(IndexOperation[] ios, int schedulerIndex,
            IndexOperation current) {
        synchronized (pendingIosArray) {
            IndexOperation io = current.getNext();
            while (io != null) {
                if (io.isCompleted()) {
                    io = io.getNext();
                    continue;
                }
                // 索引操作链表中的下一个索引操作对应的父事务若是没有提交就不能执行它了
                int status = getStatus(io);
                if (status == 0) {
                    ios[schedulerIndex] = null; // 未提交，不能进行后续处理
                    return;
                } else if (status < 0) {
                    io.setCompleted(true); // 已经回滚，直接废弃
                    indexOperationSize.decrementAndGet();
                    io = io.getNext();
                    continue;
                } else {
                    ios[schedulerIndex] = io;
                    return;
                }
            }
            ios[schedulerIndex] = null;
        }
    }

    private IndexOperation nextIndexOperation(IndexOperation[] ios, AtomicInteger index) {
        IndexOperation minIo = null;
        long minCommitTimestamp = Long.MAX_VALUE;
        synchronized (pendingIosArray) {
            for (int i = 0, len = ios.length; i < len; i++) {
                IndexOperation io = ios[i];
                while (io != null) {
                    if (io.isCompleted()) {
                        io = io.getNext();
                        ios[i] = io;
                        continue;
                    }
                    if (io.getTransaction().getCommitTimestamp() < minCommitTimestamp) {
                        minCommitTimestamp = io.getTransaction().getCommitTimestamp();
                        minIo = io;
                        index.set(i);
                    }
                    break;
                }
            }
        }
        return minIo;
    }

    // getStatus读的maxCommittedLogId不是volatile的，并发时可能读到旧值。
    // commitTimestamp>0 只用来触发一次重新读取status，绝不能直接返回1：
    // 显式事务里的某条语句回滚到savepoint后，事务后面仍可能提交，
    // 这时commitTimestamp>0但这条索引操作对应的savepoint必须仍返回-1(已回滚)。
    private static int getStatus(IndexOperation io) {
        int status = io.getStatus();
        if (status != 0) {
            return status;
        }
        Transaction t = io.getTransaction();
        if (t.getCommitTimestamp() > 0) {
            for (int i = 0; i < 100 && status == 0; i++) {
                status = io.getStatus();
                if (status != 0) {
                    break;
                }
                Thread.yield();
            }
        }
        return status;
    }

    private void run(IndexOperation io) {
        // 在没有可重复读事务的情况下，对索引执行insert或delete操作可以不用走事务层，直接走存储层
        // 任意调度器上的page operation还没执行完时都不能走存储层快路径，否则同一个索引key上的操作可能乱序
        boolean fastPath = !(table.getDatabase().getTransactionEngine()
                .containsRepeatableReadTransactions() || io instanceof UIO
                || hasAnyPendingPageOperations());
        ioSession.setFastPath(fastPath);
        if (!fastPath) {
            Transaction transaction = ioSession.getTransaction();
            transaction.setParentTransaction(io.getTransaction());
        }
        try {
            io.run(index, ioSession);
        } catch (Exception e) {
            if (table.isInvalid()) {
                cancelTask();
            } else if (indexOperationErrorLogged.compareAndSet(false, true)) {
                logger.warn("Failed to run index operation: " + table.getName() + " "
                        + index.getName() + " " + io.getClass().getSimpleName() + " rowKey="
                        + io.rowKey, e);
            }
        } finally {
            io.setCompleted(true);
            indexOperationSize.decrementAndGet();
            try {
                if (!fastPath) {
                    // 同步提交，索引操作真正生效之后才算完成，保证后续操作能看到它
                    ioSession.commit();
                }
            } finally {
                // 索引操作虽然已完成，但它产生的异步page operation可能还没真正落到索引map，
                // 在page operation执行完之前仍要把所属事务当作pending，避免checkpoint截断redo
                InternalScheduler target = ioSession.getScheduler();
                if (target != null && target.hasPendingPageOperations()) {
                    recordPendingPageTransaction(target, io.getTransaction());
                }
                if (scheduler.hasPendingPageOperations()) {
                    recordPendingPageTransaction(scheduler, io.getTransaction());
                }
            }
        }
    }

    public static void addIndexOperation(ServerSession session, StandardTable table, IndexOperation io) {
        // 0是合法的rowKey，只有AIO在自增主键场景下rowKey要等主键写成功才确定，才需要用lastIdentity回填；
        // UIO/RIO的rowKey一定有效，用lastIdentity覆盖会把索引操作当成别的行的
        if (io instanceof AIO && io.rowKey == 0)
            io.rowKey = session.getLastIdentity();
        // 同一个row key的索引操作必须由同一个调度器按顺序执行，否则并发更新同一个索引key时会丢更新
        InternalScheduler target = getSchedulerByRowKey(session.getScheduler(), io.rowKey);
        List<IndexOperator> indexOperators = table.getIndexOperators();
        for (int i = 0, size = indexOperators.size(); i < size; i++) {
            indexOperators.get(i).addIndexOperation(target, (i == 0 ? io : io.copy()));
        }
    }

    private static InternalScheduler getSchedulerByRowKey(InternalScheduler current, long rowKey) {
        SchedulerFactory factory = current.getSchedulerFactory();
        int count = factory.getSchedulerCount();
        if (count <= 1)
            return current;
        Scheduler s = factory.getScheduler((int) Math.floorMod(rowKey, count));
        return s instanceof InternalScheduler ? (InternalScheduler) s : current;
    }

    public static IndexOperation createAIO(long rowKey, Value[] columns) {
        return new AIO(rowKey, columns);
    }

    public static IndexOperation createUIO(long oldRowKey, long newRowKey, Value[] oldColumns,
            Value[] newColumns, int[] updateColumns) {
        return new UIO(oldRowKey, newRowKey, oldColumns, newColumns, updateColumns);
    }

    public static IndexOperation createRIO(long rowKey, Value[] columns) {
        return new RIO(rowKey, columns);
    }

    public static abstract class IndexOperation extends LinkableBase<IndexOperation> {

        long rowKey; // addRow的场景需要回填
        final Value[] columns;

        Transaction transaction;
        int savepointId;

        public IndexOperation(long rowKey, Value[] columns) {
            this.rowKey = rowKey;
            this.columns = columns;
        }

        public int getSavepointId() {
            return savepointId;
        }

        public Transaction getTransaction() {
            return transaction;
        }

        public void setTransaction(Transaction transaction) {
            this.transaction = transaction;
            this.savepointId = transaction.getSavepointId();
        }

        public int getStatus() {
            return transaction.getStatus(savepointId);
        }

        private boolean completed;

        public boolean isCompleted() {
            return completed;
        }

        public void setCompleted(boolean completed) {
            this.completed = completed;
        }

        public abstract void run(Index index, ServerSession session);

        public abstract IndexOperation copy();

        public IndexOperation copy(IndexOperation io) {
            io.transaction = transaction;
            io.savepointId = savepointId;
            return io;
        }
    }

    private static class AIO extends IndexOperation {

        public AIO(long rowKey, Value[] columns) {
            super(rowKey, columns);
        }

        @Override
        public void run(Index index, ServerSession session) {
            index.add(session, new Row(rowKey, columns), AsyncResultHandler.emptyHandler());
        }

        @Override
        public IndexOperation copy() {
            return super.copy(new AIO(rowKey, columns));
        }
    }

    private static class UIO extends IndexOperation {

        final long oldRowKey;
        final Value[] oldColumns;
        final int[] updateColumns;

        public UIO(long oldRowKey, long newRowKey, Value[] oldColumns, Value[] newColumns,
                int[] updateColumns) {
            super(newRowKey, newColumns);
            this.oldRowKey = oldRowKey;
            this.oldColumns = oldColumns;
            this.updateColumns = updateColumns;
        }

        @Override
        public void run(Index index, ServerSession session) {
            index.update(session, new Row(oldRowKey, oldColumns), new Row(rowKey, columns), oldColumns,
                    updateColumns, true, AsyncResultHandler.emptyHandler());
        }

        @Override
        public IndexOperation copy() {
            return super.copy(new UIO(oldRowKey, rowKey, oldColumns, columns, updateColumns));
        }
    }

    private static class RIO extends IndexOperation {

        public RIO(long rowKey, Value[] columns) {
            super(rowKey, columns);
        }

        @Override
        public void run(Index index, ServerSession session) {
            index.remove(session, new Row(rowKey, columns), columns, true,
                    AsyncResultHandler.emptyHandler());
        }

        @Override
        public IndexOperation copy() {
            return super.copy(new RIO(rowKey, columns));
        }
    }
}
