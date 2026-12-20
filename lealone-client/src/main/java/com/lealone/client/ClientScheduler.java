/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.client;

import java.nio.channels.Selector;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.lealone.client.session.ClientSession;
import com.lealone.common.exceptions.DbException;
import com.lealone.common.logging.Logger;
import com.lealone.common.logging.LoggerFactory;
import com.lealone.common.util.MapUtils;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.ConnectionSetting;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.async.AsyncPeriodicTask;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.async.AsyncTask;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.scheduler.Scheduler;
import com.lealone.db.scheduler.SchedulerBase;
import com.lealone.db.scheduler.SchedulerFactory;
import com.lealone.db.scheduler.SchedulerFactoryBase;
import com.lealone.db.session.Session;
import com.lealone.db.session.SessionInfo;
import com.lealone.net.NetClient;
import com.lealone.net.NetEventLoop;
import com.lealone.net.NetFactory;

public class ClientScheduler extends SchedulerBase {

    private static final Logger logger = LoggerFactory.getLogger(ClientScheduler.class);

    // 杂七杂八的任务，数量不多，执行完就删除
    private final ConcurrentLinkedQueue<AsyncTask> miscTasks = new ConcurrentLinkedQueue<>();
    private final Object taskQueueLock = new Object();
    private final Object stopMonitor = new Object();
    private volatile boolean stopDrainClosed;
    private volatile boolean stopFinished;
    private final NetClient netClient;
    private final NetEventLoop netEventLoop;
    private final AtomicLong load = new AtomicLong(0);

    public ClientScheduler(int id, int schedulerCount, Map<String, String> config) {
        super(id, "CScheduleService-" + id, schedulerCount, config);
        NetFactory netFactory = NetFactory.getFactory(config);
        netClient = netFactory.createNetClient();
        netEventLoop = netFactory.createNetEventLoop(this, loopInterval);
        netEventLoop.setNetClient(netClient);
        netEventLoop.setPreferBatchWrite(false);
        getThread().setDaemon(true);
        addPeriodicTask(new AsyncPeriodicTask(250L,
                () -> netClient.checkTimeout(System.currentTimeMillis())));
    }

    @Override
    public Logger getLogger() {
        return logger;
    }

    @Override
    public long getLoad() {
        return super.getLoad() + miscTasks.size() + load.get();
    }

    @Override
    public boolean isBusy() {
        return load.get() > 0;
    }

    @Override
    public void handle(AsyncTask task) {
        synchronized (taskQueueLock) {
            if (isStopped()) {
                throw DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                        "client scheduler is stopped");
            }
            miscTasks.add(task);
        }
        wakeUp();
    }

    @Override
    protected void runMiscTasks() {
        runMiscTasks(miscTasks);
    }

    @Override
    protected void runTasks() {
        if (netEventLoop.needWriteImmediately())
            netEventLoop.write();
        runMiscTasks();
        runSessionTasks();
        runEventLoop();
        runPeriodicTasks();
    }

    @Override
    public void executeNextStatement() {
        runMiscTasks();
        runSessionTasks();
        // 客户端阻塞在同步方法时运行事件循环执行回调
        runEventLoop();
    }

    private void runSessionTasks() {
        if (sessions.isEmpty())
            return;
        for (ClientSessionInfo si : sessions) {
            si.runSessionTasks();
        }
    }

    private final CopyOnWriteArrayList<ClientSessionInfo> sessions = new CopyOnWriteArrayList<>();

    public static class ClientSessionInfo implements SessionInfo {

        private final ClientSession session;
        private final ClientScheduler scheduler;
        private final LinkedBlockingQueue<QueuedTask> tasks = new LinkedBlockingQueue<>();
        private final Object taskLock = new Object();
        private volatile boolean removed;
        // False while the session is temporarily detached from this scheduler
        // (for example during a toBio transition). New tasks must not be queued
        // into a detached session info because nobody will poll them.
        private volatile boolean attached;

        private static final class QueuedTask {
            final AsyncTask task;
            final Runnable onRejected;

            QueuedTask(AsyncTask task, Runnable onRejected) {
                this.task = task;
                this.onRejected = onRejected;
            }
        }

        public ClientSessionInfo(ClientSession session, ClientScheduler scheduler) {
            this.session = session;
            this.scheduler = scheduler;
            this.session.setSessionInfo(this);
        }

        @Override
        public Session getSession() {
            return session;
        }

        @Override
        public int getSessionId() {
            return session.getId();
        }

        @Override
        public void submitTask(AsyncTask task) {
            if (!submitTask(task, null)) {
                throw DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                        "session was removed from scheduler");
            }
        }

        public boolean submitTask(AsyncTask task, Runnable onRejected) {
            return submitTaskWithToken(task, onRejected) != null;
        }

        // Returns the queued-task token (null when the session was already removed)
        // so callers can atomically remove a task that was rejected on the caller
        // thread (for example wakeUp failure / dispatch timeout) and roll back load.
        public Object submitTaskWithToken(AsyncTask task, Runnable onRejected) {
            synchronized (taskLock) {
                if (removed || !attached)
                    return null;
                if (scheduler.isStopped())
                    return null;
                QueuedTask queued = new QueuedTask(task, onRejected);
                tasks.add(queued);
                scheduler.load.incrementAndGet();
                return queued;
            }
        }

        public boolean removeQueuedTask(Object token) {
            if (!(token instanceof QueuedTask))
                return false;
            if (tasks.remove(token)) {
                scheduler.load.decrementAndGet();
                return true;
            }
            return false;
        }

        public boolean isRemoved() {
            return removed;
        }

        boolean setAttached(boolean attached) {
            synchronized (taskLock) {
                if (removed)
                    return false;
                this.attached = attached;
                return true;
            }
        }

        boolean isAttached() {
            return attached && !removed;
        }

        // Permanently detach this session info: reject new tasks and fail queued
        // tasks so callers waiting on them never hang forever.
        public void markRemoved() {
            List<QueuedTask> rejected = new ArrayList<>();
            markRemovedAndCollect(rejected);
            rejectTasks(rejected);
        }

        void markRemovedAndCollect(List<QueuedTask> rejected) {
            synchronized (taskLock) {
                removed = true;
                attached = false;
                QueuedTask task;
                while ((task = tasks.poll()) != null) {
                    scheduler.load.decrementAndGet();
                    if (rejected != null)
                        rejected.add(task);
                }
            }
        }

        void markDetachedAndCollect(List<QueuedTask> rejected) {
            synchronized (taskLock) {
                attached = false;
                if (rejected != null) {
                    QueuedTask task;
                    while ((task = tasks.poll()) != null) {
                        scheduler.load.decrementAndGet();
                        rejected.add(task);
                    }
                }
            }
        }

        void rejectTasks(List<QueuedTask> rejected) {
            if (rejected == null || rejected.isEmpty())
                return;
            for (QueuedTask task : rejected) {
                if (task.onRejected == null)
                    continue;
                try {
                    task.onRejected.run();
                } catch (Throwable t) {
                    scheduler.getLogger().warn("Failed to reject queued session task", t);
                }
            }
        }

        void runSessionTasks() {
            QueuedTask task;
            while ((task = pollTask()) != null) {
                runTask(task.task);
            }
        }

        boolean isEmpty() {
            return !isAttached() || tasks.isEmpty();
        }

        QueuedTask pollTask() {
            if (removed || !attached)
                return null;
            QueuedTask task = tasks.poll();
            if (task != null)
                scheduler.load.decrementAndGet();
            return task;
        }

        private void runTask(AsyncTask task) {
            Session old = scheduler.getCurrentSession();
            scheduler.setCurrentSession(session);
            try {
                task.run();
            } catch (Throwable t) {
                scheduler.handleException(
                        "Failed to run async session task: " + task + ", session id: " + getSessionId(),
                        t);
            } finally {
                scheduler.setCurrentSession(old);
            }
        }
    }

    // --------------------- 网络事件循环 ---------------------

    @Override
    public NetEventLoop getNetEventLoop() {
        return netEventLoop;
    }

    @Override
    public Selector getSelector() {
        return netEventLoop.getSelector();
    }

    @Override
    public void wakeUp() {
        netEventLoop.wakeUp();
    }

    @Override
    protected void runEventLoop() {
        runEventLoop(loopInterval);
    }

    protected void runEventLoop(long selectTimeoutMillis) {
        try {
            netEventLoop.write();
            netEventLoop.select(Math.min(selectTimeoutMillis, 250L));
            netEventLoop.handleSelectedKeys();
            netEventLoop.checkConnectionTimeouts();
        } catch (Throwable t) {
            handleException("Failed to runEventLoop", t);
        }
    }

    private int nestCount;
    private int maxNest;
    private Iterator<ClientSessionInfo> sessionIterator;

    private static long deadlineNanos(long timeoutMillis) {
        if (timeoutMillis <= 0)
            return Long.MAX_VALUE;
        long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        if (timeoutNanos <= 0 || timeoutNanos == Long.MAX_VALUE)
            return Long.MAX_VALUE;
        long now = System.nanoTime();
        // 真正的加法溢出检测；溢出的超时按无超时处理，避免得到已经过期的 deadline
        if (now > Long.MAX_VALUE - timeoutNanos)
            return Long.MAX_VALUE;
        return now + timeoutNanos;
    }

    private static boolean isExpired(long deadlineNanos) {
        if (deadlineNanos == Long.MAX_VALUE)
            return false;
        // deadline 只在不会加法溢出的情况下生成，直接比较即可避免相减溢出
        return deadlineNanos <= System.nanoTime();
    }

    private static long remainingWaitMillis(long deadlineNanos, long maxMillis) {
        // select(0) 会无限阻塞，所以返回值永远不能是 0
        long max = maxMillis > 0 ? maxMillis : 1L;
        if (deadlineNanos == Long.MAX_VALUE)
            return max;
        long now = System.nanoTime();
        if (deadlineNanos <= now)
            return 1L;
        long remaining;
        if (now < 0 && deadlineNanos > 0) {
            remaining = Long.MAX_VALUE;
        } else {
            remaining = deadlineNanos - now;
            if (remaining <= 0)
                remaining = Long.MAX_VALUE;
        }
        long millis = (remaining - 1L) / 1_000_000L + 1L;
        if (millis <= 0)
            millis = 1L;
        long wait = Math.min(max, millis);
        return wait > 0 ? wait : 1L;
    }

    @Override
    public <T> AsyncResult<T> await(AsyncCallback<T> ac, long timeoutMillis) {
        long deadlineNanos = deadlineNanos(timeoutMillis);
        maxNest = Math.min(10, sessions.size());
        if (nestCount++ == 0)
            sessionIterator = sessions.iterator();
        try {
            while (true) {
                if (ac != null) {
                    AsyncResult<T> ar = ac.getAsyncResult();
                    if (ar != null || isExpired(deadlineNanos))
                        return ar;
                } else if (isExpired(deadlineNanos)) {
                    return null;
                }
                // 自动重连等操作会在调度线程上通过scheduler.handle()提交miscTasks，
                // 调度线程停在await里时必须自己排空它们，否则任务永远不执行导致挂死
                runMiscTasks();
                runPeriodicTasks();
                if (ac != null) {
                    AsyncResult<T> ar = ac.getAsyncResult();
                    if (ar != null)
                        return ar;
                }
                if (nestCount >= maxNest) {
                    if (isExpired(deadlineNanos))
                        return ac != null ? ac.getAsyncResult() : null;
                    runEventLoop(remainingWaitMillis(deadlineNanos, loopInterval));
                    if (ac != null && ac.getAsyncResult() != null) {
                        return ac.getAsyncResult();
                    }
                    continue;
                }
                ClientSessionInfo current = currentSession != null
                        ? (ClientSessionInfo) currentSession.getSessionInfo()
                        : null;
                while (sessionIterator.hasNext()) {
                    if (ac != null) {
                        AsyncResult<T> ar = ac.getAsyncResult();
                        if (ar != null || isExpired(deadlineNanos))
                            return ar;
                    } else if (isExpired(deadlineNanos)) {
                        return null;
                    }
                    ClientSessionInfo si = sessionIterator.next();
                    if (current == si || si.isEmpty())
                        continue;
                    ClientSessionInfo.QueuedTask task = si.pollTask();
                    if (task != null) {
                        si.runTask(task.task);
                    }
                    if (ac != null && ac.getAsyncResult() != null) {
                        return ac.getAsyncResult();
                    }
                }
                if (isExpired(deadlineNanos))
                    return ac != null ? ac.getAsyncResult() : null;
                runEventLoop(remainingWaitMillis(deadlineNanos, loopInterval));
                runPeriodicTasks();
                if (ac != null && ac.getAsyncResult() != null) {
                    return ac.getAsyncResult();
                }
            }
        } catch (Throwable t) {
            throw DbException.convert(t);
        } finally {
            if (--nestCount == 0)
                sessionIterator = null;
        }
    }

    @Override
    protected void onStopped() {
        try {
            super.onStopped();
            // A stopped scheduler will never drain queued session tasks. Reject
            // them so callers waiting on callbacks (for example shared-session
            // isolation close tasks) run their fallback cleanup instead of
            // becoming permanent zombies.
            if (sessions != null) {
                ArrayList<ClientSessionInfo> snapshot;
                synchronized (sessions) {
                    snapshot = new ArrayList<>(sessions);
                    sessions.clear();
                }
                for (ClientSessionInfo si : snapshot) {
                    try {
                        si.markRemoved();
                    } catch (Throwable t) {
                        getLogger().warn("Failed to reject queued session task on scheduler stop", t);
                    }
                }
            }
            while (true) {
                ArrayList<AsyncTask> miscSnapshot = new ArrayList<>();
                synchronized (taskQueueLock) {
                    if (miscTasks.isEmpty()) {
                        stopDrainClosed = true;
                        break;
                    }
                    AsyncTask task;
                    while ((task = miscTasks.poll()) != null) {
                        miscSnapshot.add(task);
                    }
                }
                for (int i = 0; i < miscSnapshot.size(); i++) {
                    try {
                        miscSnapshot.get(i).run();
                    } catch (Throwable t) {
                        getLogger().warn("Failed to run queued scheduler task on stop", t);
                    }
                }
            }
            netEventLoop.close();
        } catch (Throwable t) {
            getLogger().warn("Failed to clean scheduler resources on stop", t);
        } finally {
            stopFinished = true;
            synchronized (stopMonitor) {
                stopMonitor.notifyAll();
            }
        }
    }

    public boolean submitStopTask(AsyncTask task) {
        synchronized (taskQueueLock) {
            if (!isStartSucceeded() || stopDrainClosed || stopFinished) {
                return false;
            }
            miscTasks.add(task);
            return true;
        }
    }

    public boolean isStopFinished() {
        return stopFinished;
    }

    public void awaitStopFinished(long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(1L, timeoutMs);
        synchronized (stopMonitor) {
            while (!stopFinished) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    return;
                }
                try {
                    stopMonitor.wait(remaining);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private static volatile SchedulerFactory clientSchedulerFactory;

    public static Scheduler getScheduler(ConnectionInfo ci, Map<String, String> config) {
        if (clientSchedulerFactory == null) {
            synchronized (ClientScheduler.class) {
                if (clientSchedulerFactory == null) {
                    clientSchedulerFactory = SchedulerFactoryBase
                            .createSchedulerFactory(ClientScheduler.class.getName(), config);
                }
            }
        }
        return SchedulerFactoryBase.getScheduler(clientSchedulerFactory, ci);
    }

    @Override
    public void addSession(Session session) {
        addSessionChecked(session);
    }

    /**
     * Register a session and report whether it is (still) alive on this scheduler.
     * Returns false when the existing session info was permanently removed or a
     * concurrent detach/remove made the registration impossible.
     */
    public boolean addSessionChecked(Session session) {
        ClientSession cs = (ClientSession) session;
        synchronized (sessions) {
            if (isStopped())
                return false;
            SessionInfo existing = cs.getSessionInfo();
            if (existing instanceof ClientSessionInfo) {
                ClientSessionInfo si = (ClientSessionInfo) existing;
                if (si.session == cs && si.scheduler == this) {
                    if (si.isRemoved())
                        return false;
                    // toBio()回滚或toNio()恢复时重用原来的ClientSessionInfo，避免丢失已排队任务
                    if (!sessions.contains(si)) {
                        sessions.add(si);
                    }
                    // Second check under taskLock: if a concurrent permanent
                    // removal marked the info removed (or reattaching failed) after
                    // the membership lookup, undo the re-add instead of creating a
                    // zombie entry.
                    if (!si.setAttached(true)) {
                        sessions.remove(si);
                        return false;
                    }
                    if (si.isRemoved()) {
                        sessions.remove(si);
                        return false;
                    }
                    return true;
                }
            }
            ClientSessionInfo si = new ClientSessionInfo(cs, this);
            if (!si.setAttached(true))
                return false;
            sessions.add(si);
            if (si.isRemoved()) {
                sessions.remove(si);
                return false;
            }
            return true;
        }
    }

    public boolean containsSession(Session session) {
        if (session == null)
            return false;
        synchronized (sessions) {
            for (ClientSessionInfo si : sessions) {
                if (si.session == session && !si.isRemoved())
                    return true;
            }
            return false;
        }
    }

    @Override
    public void removeSession(Session session) {
        removeSession(session, true);
    }

    /**
     * Temporarily detach a live session (toBio transition): the session info is
     * reused if the switch rolls back or toNio() restores it, so queued tasks are
     * preserved. While detached, new submissions are rejected instead of being
     * queued where nobody would consume them. Close cleanup must use
     * removeSession()/removeSessionPermanently() to reject and drain tasks.
     */
    public boolean detachSession(Session session) {
        return removeSession(session, false);
    }

    /**
     * Permanently remove a closed session and fail any queued tasks. This is used
     * by close cleanup (removeSession delegates here).
     */
    public boolean removeSessionPermanently(Session session) {
        return removeSession(session, true);
    }

    private boolean removeSession(Session session, boolean permanent) {
        if (session == null)
            return false;
        List<ClientSessionInfo.QueuedTask> rejectedTasks = null;
        ClientSessionInfo removedInfo = null;
        boolean removed = false;
        // Serialize addSessionChecked/containsSession and permanent removal on
        // the sessions lock, using a consistent sessions -> taskLock order.
        synchronized (sessions) {
            if (!sessions.isEmpty()) {
                for (ClientSessionInfo si : sessions) {
                    if (si.session == session) {
                        boolean removedEntry = sessions.remove(si);
                        if (permanent) {
                            // A concurrent detach may have removed the COW entry
                            // between the lookup above and sessions.remove(si),
                            // making remove() return false. Removal is permanent
                            // either way: markRemoved must still drain/reject
                            // queued tasks and roll back load.
                            rejectedTasks = new ArrayList<>();
                            si.markRemovedAndCollect(rejectedTasks);
                            removedInfo = si;
                            removed = true;
                            break;
                        }
                        if (removedEntry) {
                            si.setAttached(false);
                            removed = true;
                            break;
                        }
                    }
                }
            }
            if (!removed && permanent) {
                // Rescan in case the COW snapshot changed during the first pass.
                if (!sessions.isEmpty()) {
                    for (ClientSessionInfo si : sessions) {
                        if (si.session == session) {
                            sessions.remove(si);
                            rejectedTasks = new ArrayList<>();
                            si.markRemovedAndCollect(rejectedTasks);
                            removedInfo = si;
                            removed = true;
                            break;
                        }
                    }
                }
                if (!removed) {
                    SessionInfo info = session.getSessionInfo();
                    if (info instanceof ClientSessionInfo) {
                        ClientSessionInfo si = (ClientSessionInfo) info;
                        if (si.session == session && si.scheduler == this) {
                            sessions.remove(si);
                            rejectedTasks = new ArrayList<>();
                            si.markRemovedAndCollect(rejectedTasks);
                            removedInfo = si;
                            removed = true;
                        }
                    }
                }
            }
        }
        if (removedInfo != null && rejectedTasks != null)
            removedInfo.rejectTasks(rejectedTasks);
        return removed;
    }

    /**
     * Reject and drain any tasks still queued in a temporarily detached session
     * info after its transition permanently left the scheduler (for example a
     * completed toBio switch). The info is not marked removed so a later toNio()
     * can still reuse it.
     */
    public void rejectDetachedSessionTasks(Session session) {
        if (session == null)
            return;
        SessionInfo info = session.getSessionInfo();
        if (!(info instanceof ClientSessionInfo))
            return;
        ClientSessionInfo si = (ClientSessionInfo) info;
        if (si.session != session)
            return;
        List<ClientSessionInfo.QueuedTask> rejected = new ArrayList<>();
        si.markDetachedAndCollect(rejected);
        si.rejectTasks(rejected);
    }
}
