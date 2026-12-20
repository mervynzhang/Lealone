/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.server.scheduler;

import java.io.IOException;
import java.nio.channels.Selector;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.lealone.common.exceptions.DbException;
import com.lealone.common.logging.Logger;
import com.lealone.common.logging.LoggerFactory;
import com.lealone.db.MemoryManager;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.async.AsyncTask;
import com.lealone.db.link.LinkableBase;
import com.lealone.db.link.LinkableList;
import com.lealone.db.scheduler.InternalSchedulerBase;
import com.lealone.db.scheduler.SchedulerThread;
import com.lealone.db.session.InternalSession;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.Session;
import com.lealone.db.session.SessionInfo;
import com.lealone.db.session.SessionStatus;
import com.lealone.net.NetEventLoop;
import com.lealone.net.NetFactory;
import com.lealone.server.AsyncServerManager;
import com.lealone.sql.PreparedSQLStatement;
import com.lealone.sql.PreparedSQLStatement.YieldableCommand;
import com.lealone.storage.page.PageOperation;
import com.lealone.storage.page.PageOperation.PageOperationResult;

public class GlobalScheduler extends InternalSchedulerBase {

    private static final Logger logger = LoggerFactory.getLogger(GlobalScheduler.class);

    // 预防客户端不断创建新连接试探用户名和密码，试错多次后降低接入新连接的速度
    private final SessionValidator sessionValidator = new SessionValidator();
    private final LinkableList<SessionInitTask> sessionInitTasks = new LinkableList<>();
    private final LinkableList<ServerSessionInfo> sessions = new LinkableList<>();

    // 杂七杂八的任务，数量不多，执行完就删除
    private final LinkableList<LinkableTask> miscTasks = new LinkableList<>();

    private final NetEventLoop netEventLoop;

    private YieldableCommand nextBestCommand;

    public GlobalScheduler(int id, int schedulerCount, Map<String, String> config) {
        super(id, "ScheduleService-" + id, schedulerCount, config);
        netEventLoop = NetFactory.getFactory(config, NetFactory.NIO).createNetEventLoop(this,
                loopInterval);
    }

    @Override
    public Logger getLogger() {
        return logger;
    }

    @Override
    public long getLoad() {
        return super.getLoad() + sessions.size() + lockedPageOperationTasks.size();
    }

    @Override
    protected void runTasks() {
        runRegisterAccepterTasks();
        runSessionInitTasks();
        runMiscTasks();
        runPageOperationTasks();
        runSessionTasks();
        runPendingTransactions();
        gcCompletedTasks();
        executeNextStatement();
        runPeriodicTasks();
        runEventLoop();
    }

    @Override
    public void handle(AsyncTask task) {
        LinkableTask ltask = new LinkableTask() {
            @Override
            public void run() {
                task.run();
            }
        };
        miscTasks.add(ltask);
    }

    @Override
    protected void runMiscTasks() {
        if (!miscTasks.isEmpty()) {
            LinkableTask task = miscTasks.getHead();
            while (task != null) {
                // 先取出旧的，避免重复执行
                LinkableTask old = task;
                task = task.next;
                miscTasks.setHead(task);
                miscTasks.decrementSize();
                if (miscTasks.getHead() == null)
                    miscTasks.setTail(null);
                try {
                    old.run();
                } catch (Throwable t) {
                    handleException("Failed to run misc task: " + old, t);
                }
            }
            if (miscTasks.getHead() == null)
                miscTasks.setTail(null);
        }
    }

    private void addSessionInfo(ServerSessionInfo si) {
        sessions.add(si);
        // 此时可以初始化了
        si.getSession().init();
    }

    private void removeSessionInfo(ServerSessionInfo si) {
        if (!si.getSession().isClosed())
            sessions.remove(si);
    }

    @Override
    public void addSession(InternalSession session) {
        ServerSession s = (ServerSession) session;
        ServerSessionInfo si = new ServerSessionInfo(this, null, s, -1, -1);
        addSessionInfo(si);
    }

    @Override
    public void removeSession(InternalSession session) {
        if (sessions.isEmpty() || session.isClosed())
            return;
        ServerSessionInfo si = sessions.getHead();
        while (si != null) {
            if (si.getSession() == session) {
                sessions.remove(si);
                break;
            }
            si = si.next;
        }
    }

    private void runSessionTasks() {
        if (sessions.isEmpty())
            return;
        ServerSessionInfo si = sessions.getHead();
        while (si != null) {
            if (!si.isMarkClosed()) {
                ServerSession session = si.getSession();
                if (isSessionExcluded(session)) {
                    // 正在 syncExecute 的 session 不能执行它的命令，但仍要检查等锁超时。
                    // 只做非破坏性的重试标记，由执行线程自己处理超时/回滚/响应。
                    checkExcludedSessionTimeout(session, true);
                } else {
                    si.runSessionTasks();
                }
            }
            si = si.next;
        }
    }

    // 跟 EmbeddedScheduler 一样只判断等锁超时并把 session 标成就绪，不触发 timeout listener、
    // 不在这里回滚事务或结束命令。正在 syncExecute 的线程会自己重试并抛出超时错误。
    // syncExecute 直接调用时外层可能没有 YieldableCommand，超时判断只依赖事务/等锁状态。
    private static void checkExcludedSessionTimeout(ServerSession session, boolean checkTimeout) {
        if (session.getStatus() != SessionStatus.WAITING)
            return;
        if (checkTimeout && session.isLockWaitTimeout()) {
            session.retryForLockTimeout();
        }
    }

    private void checkSessionTimeout() {
        if (sessions.isEmpty())
            return;
        long currentTime = System.currentTimeMillis();
        ServerSessionInfo si = sessions.getHead();
        while (si != null) {
            si.checkSessionTimeout(currentTime);
            si = si.next;
        }
    }

    private void addSessionInitTask(SessionInitTask task) {
        sessionInitTasks.add(task);
    }

    private void runSessionInitTasks() {
        if (!sessionInitTasks.isEmpty() && canHandleNextSessionInitTask()) {
            int size = sessionInitTasks.size();
            SessionInitTask task = sessionInitTasks.getHead();
            for (int i = 0; i < size; i++) {
                try {
                    if (!task.run()) {
                        // 继续加到最后，但是不会马上执行
                        // 要copy一下，否则next又指向自己
                        sessionInitTasks.add(task.copy());
                    }
                } catch (Throwable t) {
                    handleException("Failed to run session init task: " + task, t);
                }
                task = task.next;
                sessionInitTasks.setHead(task);
                sessionInitTasks.decrementSize();
                if (!canHandleNextSessionInitTask()) {
                    break;
                }
            }
            if (sessionInitTasks.getHead() == null)
                sessionInitTasks.setTail(null);
        }
    }

    @Override
    public void validateSession(boolean isUserAndPasswordCorrect) {
        sessionValidator.validate(isUserAndPasswordCorrect);
    }

    boolean canHandleNextSessionInitTask() {
        return sessionValidator.canHandleNextSessionInitTask();
    }

    private void gc() {
        if (MemoryManager.needFullGc()) {
            ServerSessionInfo si = sessions.getHead();
            while (si != null) {
                si.getSession().clearQueryCache();
                si = si.next;
            }
        }
    }

    @Override
    public <T> AsyncResult<T> await(AsyncCallback<T> ac, long timeoutMillis) {
        // While a command synchronously awaits a nested query/result on the
        // scheduler thread, never re-enter its own suspended YieldableCommand.
        Session excluded = getCurrentSession();
        addExcludedSession(excluded);
        try {
            return executeNextStatement(ac, timeoutMillis);
        } finally {
            removeExcludedSession(excluded);
        }
    }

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

    // --------------------- 实现 SQLStatement 相关的代码 ---------------------

    @Override
    public void executeNextStatement() {
        executeNextStatement(null, -1);
    }

    private <T> AsyncResult<T> executeNextStatement(AsyncCallback<T> ac, long timeoutMillis) {
        long deadlineNanos = deadlineNanos(timeoutMillis);
        int priority = PreparedSQLStatement.MIN_PRIORITY - 1; // 最小优先级减一，保证能取到最小的
        while (true) {
            if (ac != null) {
                AsyncResult<T> ar = ac.getAsyncResult();
                if (ar != null || isExpired(deadlineNanos))
                    return ar;
            }
            if (netEventLoop.needWriteImmediately())
                netEventLoop.write();
            gc();
            YieldableCommand c = nextBestCommand;
            nextBestCommand = null;
            if (c == null || isSessionExcluded(c.getSession())) {
                c = getNextBestCommand(null, priority, true);
            }
            if (c == null) {
                runSessionTasks();
                c = getNextBestCommand(null, priority, true);
            }
            // 同步执行prepareStatement时
            if (ac != null) {
                AsyncResult<T> ar = ac.getAsyncResult();
                if (ar != null || isExpired(deadlineNanos))
                    return ar;
            }
            if (c == null) {
                runRegisterAccepterTasks();
                checkSessionTimeout();
                runPageOperationTasks();
                runSessionTasks();
                runPendingTransactions();
                gcCompletedTasks();
                runMiscTasks();
                c = getNextBestCommand(null, priority, true);
                if (c == null) {
                    if (ac != null) {
                        AsyncResult<T> ar = ac.getAsyncResult();
                        if (ar != null || isExpired(deadlineNanos))
                            return ar;
                        runEventLoop(remainingWaitMillis(deadlineNanos, loopInterval));
                        continue;
                    } else {
                        return null;
                    }
                }
            }
            Session oldSession = getCurrentSession();
            Session oldThreadSession = SchedulerThread.pushCurrentSession(c.getSession());
            try {
                setCurrentSession(c.getSession());
                c.run();

                if (ac != null) {
                    AsyncResult<T> ar = ac.getAsyncResult();
                    if (ar != null)
                        return ar;
                }
            } catch (Throwable t) {
                ServerSessionInfo si = sessions.getHead();
                while (si != null) {
                    if (si.getSessionId() == c.getSessionId()) {
                        si.sendError(c.getPacketId(), t);
                        break;
                    }
                    si = si.next;
                }
                handleException("Failed to execute statement: " + c, t);
            } finally {
                SchedulerThread.restoreCurrentSession(oldThreadSession);
                setCurrentSession(oldSession);
            }
        }
    }

    @Override
    public boolean yieldIfNeeded(PreparedSQLStatement current) {
        // 如果有新的session需要创建，那么先接入新的session
        runRegisterAccepterTasks();
        try {
            netEventLoop.getSelector().selectNow();
        } catch (IOException e) {
            logger.warn("Failed to selectNow", e);
        }
        netEventLoop.handleSelectedKeys();
        netEventLoop.write();
        runSessionInitTasks();
        runSessionTasks();
        netEventLoop.write();

        // 提前调用一下，前面执行handleSelectedKeys可能把数据包读完了，
        // 如果后面执行runEventLoop可能会在select()等待一会
        wakeUp();

        // 如果为null说明当前执行的任务优先级很低，比如正在为一个现有的表创建新的索引
        if (current == null) {
            int priority = PreparedSQLStatement.MIN_PRIORITY - 1;
            nextBestCommand = getNextBestCommand(null, priority, false);
            return nextBestCommand != null;
        }

        // 至少有两个session才需要yield
        if (sessions.size() < 2)
            return false;

        // 如果来了更高优化级的命令，那么当前正在执行的语句就让出当前线程，
        // 当前线程转去执行高优先级的命令
        int priority = current.getPriority();
        nextBestCommand = getNextBestCommand(current.getSession(), priority, false);
        if (nextBestCommand != null) {
            current.setPriority(priority + 1);
            return true;
        }
        return false;
    }

    private YieldableCommand getNextBestCommand(Session currentSession, int priority,
            boolean checkTimeout) {
        if (sessions.isEmpty())
            return null;
        YieldableCommand best = null;
        ServerSessionInfo si = sessions.getHead();
        while (si != null) {
            ServerSession session = si.getSession();
            // 执行yieldIfNeeded时，不需要检查当前session
            if (currentSession == session || si.isMarkClosed()) {
                si = si.next;
                continue;
            }
            if (isSessionExcluded(session)) {
                // 不能执行当前正在 syncExecute 的 session 的外层命令。
                // 不能调用 getYieldableCommand(true)：它会触发 timeout listener 和 rollback，
                // 跟正在执行 syncExecute 的线程重复响应/提交。
                checkExcludedSessionTimeout(session, checkTimeout);
                si = si.next;
                continue;
            }
            YieldableCommand c = si.getYieldableCommand(checkTimeout);
            si = si.next;
            if (c == null)
                continue;
            if (c.getPriority() > priority) {
                best = c;
                priority = c.getPriority();
            }
        }
        return best;
    }

    // --------------------- 实现 PageOperation 相关代码 ---------------------

    protected final LinkableList<LinkablePageOperation> lockedPageOperationTasks = new LinkableList<>();
    // 跨线程安全的page operation计数器，hasPendingPageOperations需要从其他线程读取
    private final AtomicInteger pageOperationCount = new AtomicInteger();

    protected static class LinkablePageOperation extends LinkableBase<LinkablePageOperation> {
        final PageOperation po;

        public LinkablePageOperation(PageOperation po) {
            this.po = po;
        }
    }

    @Override
    public void handlePageOperation(PageOperation po) {
        pageOperationCount.incrementAndGet();
        lockedPageOperationTasks.add(new LinkablePageOperation(po));
    }

    @Override
    public boolean hasPendingPageOperations() {
        return pageOperationCount.get() > 0;
    }

    @Override
    protected void runPageOperationTasks() {
        if (lockedPageOperationTasks.isEmpty())
            return;
        while (lockedPageOperationTasks.getHead() != null) {
            int size = lockedPageOperationTasks.size();
            LinkablePageOperation task = lockedPageOperationTasks.getHead();
            LinkablePageOperation last = null;
            while (task != null) {
                Session old = getCurrentSession();
                setCurrentSession(task.po.getSession());
                try {
                    PageOperationResult result = task.po.run(this);
                    if (result == PageOperationResult.LOCKED) {
                        last = task;
                        task = task.next;
                        continue;
                    } else if (result == PageOperationResult.RETRY) {
                        // 保留在队列里，下一轮再试；不能原地 continue，否则会空转
                        last = task;
                        task = task.next;
                        continue;
                    }
                    task = task.next;
                    if (last == null)
                        lockedPageOperationTasks.setHead(task);
                    else
                        last.next = task;
                } catch (Throwable t) {
                    handleException("Failed to run page operation: " + task, t);
                    task = task.next;
                    if (last == null)
                        lockedPageOperationTasks.setHead(task);
                    else
                        last.next = task;
                } finally {
                    setCurrentSession(old);
                }
                lockedPageOperationTasks.decrementSize();
                pageOperationCount.decrementAndGet();
            }
            if (lockedPageOperationTasks.getHead() == null)
                lockedPageOperationTasks.setTail(null);
            else
                lockedPageOperationTasks.setTail(last);

            // 全都锁住了，没必要再试了
            if (size == lockedPageOperationTasks.size())
                break;
        }
    }

    // --------------------- 实现 Scheduler 接口 ---------------------

    @Override
    public void addSessionInitTask(Object task) {
        addSessionInitTask((SessionInitTask) task);
    }

    @Override
    public void addSessionInfo(SessionInfo si) {
        addSessionInfo((ServerSessionInfo) si);
    }

    @Override
    public void removeSessionInfo(SessionInfo si) {
        removeSessionInfo((ServerSessionInfo) si);
    }

    // --------------------- 注册 Accepter ---------------------

    private void runRegisterAccepterTasks() {
        AsyncServerManager.runRegisterAccepterTasks(this);
    }

    // --------------------- 网络事件循环相关 ---------------------

    @Override
    public NetEventLoop getNetEventLoop() {
        return netEventLoop;
    }

    @Override
    public Selector getSelector() {
        return netEventLoop.getSelector();
    }

    @Override
    protected void runEventLoop() {
        runEventLoop(loopInterval);
    }

    protected void runEventLoop(long selectTimeoutMillis) {
        try {
            netEventLoop.write();
            netEventLoop.select(selectTimeoutMillis);
            netEventLoop.handleSelectedKeys();
        } catch (Throwable t) {
            handleException("Failed to runEventLoop", t);
        }
    }

    @Override
    protected void onStopped() {
        super.onStopped();
        netEventLoop.close();
    }

    private volatile CountDownLatch latch;

    @Override
    public void setLatch(CountDownLatch latch) {
        if (DbException.ASSERT) {
            DbException.assertTrue(SchedulerThread.currentScheduler() == this);
        }
        this.latch = latch;
    }

    @Override
    public void wakeUp() {
        netEventLoop.wakeUp();
        if (latch != null) {
            latch.countDown();
        }
    }

    @Override
    public void await() {
        if (DbException.ASSERT) {
            DbException.assertTrue(SchedulerThread.currentScheduler() == this);
        }
        if (latch != null) {
            try {
                latch.await(5L, TimeUnit.SECONDS);
                latch = null;
            } catch (InterruptedException e) {
                throw DbException.convert(e);
            }
        }
    }
}
