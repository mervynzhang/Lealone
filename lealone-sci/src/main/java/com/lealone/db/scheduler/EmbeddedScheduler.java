/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.db.scheduler;

import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.lealone.common.logging.Logger;
import com.lealone.common.logging.LoggerFactory;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.async.AsyncTask;
import com.lealone.db.session.InternalSession;
import com.lealone.db.session.Session;
import com.lealone.db.session.SessionStatus;
import com.lealone.sql.PreparedSQLStatement.YieldableCommand;
import com.lealone.db.session.SessionInfo;
import com.lealone.db.util.Awaiter;
import com.lealone.sql.PreparedSQLStatement;
import com.lealone.sql.PreparedSQLStatement.YieldableCommand;
import com.lealone.storage.page.PageOperation;
import com.lealone.storage.page.PageOperation.PageOperationResult;
import com.lealone.transaction.PendingTransaction;

public class EmbeddedScheduler extends InternalSchedulerBase {

    private static final Logger logger = LoggerFactory.getLogger(EmbeddedScheduler.class);
    private final Awaiter awaiter = new Awaiter(logger);

    // 杂七杂八的任务，数量不多，执行完就删除
    private final ConcurrentLinkedQueue<AsyncTask> miscTasks = new ConcurrentLinkedQueue<>();
    private YieldableCommand nextBestCommand;

    public EmbeddedScheduler(int id, int schedulerCount, Map<String, String> config) {
        super(id, "EScheduleService-" + id, schedulerCount, config);
    }

    @Override
    public Logger getLogger() {
        return logger;
    }

    @Override
    public long getLoad() {
        return pageOperationSize.get() + miscTasks.size();
    }

    @Override
    public boolean isEmbedded() {
        return true;
    }

    @Override
    public void handle(AsyncTask task) {
        miscTasks.add(task);
        wakeUp();
    }

    @Override
    protected void runMiscTasks() {
        runMiscTasks(miscTasks);
    }

    @Override
    protected void runTasks() {
        runMiscTasks();
        runSessionTasks();
        runPageOperationTasks();
        runPendingTransactions();
        gcCompletedTasks();
        executeNextStatement();
        runPeriodicTasks();
        doAwait();
    }

    @Override
    public void wakeUp() {
        awaiter.wakeUp();
    }

    private void doAwait() {
        awaiter.doAwait(loopInterval);
    }

    private void doAwait(long timeoutMillis) {
        awaiter.doAwait(timeoutMillis);
    }

    // --------------------- 跟 PendingTransaction 相关 ---------------------
    // --------------------- 嵌入式场景可能有多个线程在写，所以需要加synchronized ----
    @Override
    public synchronized void runPendingTransactions() {
        super.runPendingTransactions();
    }

    @Override
    public synchronized void addPendingTransaction(PendingTransaction pt) {
        super.addPendingTransaction(pt);
    }

    // --------------------- 实现 PageOperation 相关代码 ---------------------

    // LinkedBlockingQueue测出的性能不如ConcurrentLinkedQueue好
    // 外部线程和调度线程会并发访问这个队列
    private final ConcurrentLinkedQueue<PageOperation> pageOperations = new ConcurrentLinkedQueue<>();
    private final AtomicLong pageOperationSize = new AtomicLong();
    private PageOperation lockedPageOperation;

    @Override
    public void handlePageOperation(PageOperation po) {
        pageOperationSize.incrementAndGet();
        pageOperations.add(po);
        wakeUp();
    }

    @Override
    public boolean hasPendingPageOperations() {
        return pageOperationSize.get() > 0;
    }

    @Override
    protected void runPageOperationTasks() {
        PageOperation po;
        // 先执行上一个被锁定的PageOperation，严格保证每个PageOperation的执行顺序
        if (lockedPageOperation != null) {
            po = lockedPageOperation;
            lockedPageOperation = null;
        } else {
            po = pageOperations.poll();
        }
        while (po != null) {
            Session oldSession = getCurrentSession();
            Session oldThreadSession = SchedulerThread.pushCurrentSession(po.getSession());
            try {
                setCurrentSession(po.getSession());
                PageOperationResult result = po.run(this);
                if (result == PageOperationResult.LOCKED) {
                    lockedPageOperation = po;
                    break;
                } else if (result == PageOperationResult.RETRY) {
                    lockedPageOperation = po;
                    break;
                }
            } catch (Throwable t) {
                handleException("Failed to run page operation: " + po, t);
            } finally {
                SchedulerThread.restoreCurrentSession(oldThreadSession);
                setCurrentSession(oldSession);
            }
            pageOperationSize.decrementAndGet();
            po = pageOperations.poll();
        }
    }

    private final CopyOnWriteArrayList<EmbeddedSessionInfo> sessions = new CopyOnWriteArrayList<>();

    private static class EmbeddedSessionInfo implements SessionInfo {

        private final InternalSession session;
        private final Scheduler scheduler;
        private final LinkedBlockingQueue<AsyncTask> tasks = new LinkedBlockingQueue<>();

        public EmbeddedSessionInfo(InternalSession session, Scheduler scheduler) {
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
            return 0;
        }

        @Override
        public void submitTask(AsyncTask task) {
            tasks.add(task);
        }

        void runSessionTasks(boolean skipTasks) {
            checkLockTimeout();
            if (skipTasks || session.getYieldableCommand() != null) {
                return;
            }
            if (!tasks.isEmpty()) {
                AsyncTask task;
                while ((task = tasks.poll()) != null) {
                    runTask(task);
                    if (session.getYieldableCommand() != null)
                        break;
                }
            }
        }

        // 等锁的session被挂起后没人再检查它，必须由调度器定期检查。
        // 超时后只把session标成就绪，让重试这条语句的线程自己抛超时错误，
        // 不能在这里回滚事务或者执行语句，否则会跟执行语句的线程互相破坏状态
        private void checkLockTimeout() {
            checkExcludedSessionTimeout(session, true);
        }

        private void runTask(AsyncTask task) {
            Session old = scheduler.getCurrentSession();
            Session oldThreadSession = SchedulerThread.pushCurrentSession(session);
            scheduler.setCurrentSession(session);
            try {
                task.run();
            } catch (Throwable t) {
                scheduler.handleException(
                        "Failed to run async session task: " + task + ", session id: " + getSessionId(),
                        t);
            } finally {
                SchedulerThread.restoreCurrentSession(oldThreadSession);
                scheduler.setCurrentSession(old);
            }
        }
    }

    private void runSessionTasks() {
        if (sessions.isEmpty())
            return;
        for (EmbeddedSessionInfo si : sessions) {
            si.runSessionTasks(isSessionExcluded(si.session));
        }
    }

    @Override
    public void addSession(InternalSession session) {
        sessions.add(new EmbeddedSessionInfo(session, this));
        session.init();
    }

    @Override
    public void removeSession(InternalSession session) {
        if (sessions.isEmpty())
            return;
        for (EmbeddedSessionInfo si : sessions) {
            if (si.session == session) {
                sessions.remove(si);
                break;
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
                runPageOperationTasks();
                runPendingTransactions();
                gcCompletedTasks();
                runMiscTasks();
                runSessionTasks();
                c = getNextBestCommand(null, priority, true);
                if (c == null) {
                    if (ac != null) {
                        AsyncResult<T> ar = ac.getAsyncResult();
                        if (ar != null || isExpired(deadlineNanos))
                            return ar;
                        doAwait(remainingWaitMillis(deadlineNanos, loopInterval));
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
        runMiscTasks();
        runSessionTasks();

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
        for (EmbeddedSessionInfo si : sessions) {
            // 执行yieldIfNeeded时，不需要检查当前session
            if (currentSession == si.session) {
                continue;
            }
            if (isSessionExcluded(si.session)) {
                // 不能执行正在 syncExecute 的 session 的外层命令，但仍要检查等锁超时，
                // 只做非破坏性重试标记，由执行线程自己处理超时/回滚/响应。
                checkExcludedSessionTimeout(si.session, checkTimeout);
                continue;
            }
            // 非 excluded 的 WAITING session 在 checkTimeout=true 时也要及时标记等锁超时。
            // 不能直接调用 getYieldableCommand(checkTimeout, null)：ServerSession 的实现会在
            // 超时后 rollback()，而 EmbeddedScheduler 没有网络超时监听器给调用方返回错误，
            // 会导致 embedded 调用方一直等不到响应；GlobalScheduler 靠 ServerSessionInfo.onTimeout
            // 发送错误响应，这里沿用非破坏性的 retryForLockTimeout 标记，让执行线程重试时自己
            // 抛出超时错误并完成回调。checkTimeout=false(yieldIfNeeded) 时不能做超时标记；
            // getYieldableCommand(false, null) 仍会执行 wakeUpIfNeeded/重新挂上等待调度器等逻辑。
            if (checkTimeout) {
                checkExcludedSessionTimeout(si.session, true);
            }
            YieldableCommand c = si.session.getYieldableCommand(false, null);
            if (c == null)
                continue;
            if (c.getPriority() > priority) {
                best = c;
                priority = c.getPriority();
            }
        }
        return best;
    }

    // 跟 GlobalScheduler 一样只判断等锁超时并把 session 标成就绪，不触发 timeout listener、
    // 不在这里回滚事务或结束命令。excluded 和非 excluded 的 WAITING session 都走这里；
    // syncExecute 直接调用时外层可能没有 YieldableCommand，超时判断只依赖事务/等锁状态。
    // isLockWaitTimeout 不修改状态，retryForLockTimeout 用 CAS(WAITING -> RETRYING_RETURN_ACK)，
    // 重复调用是幂等的，且不会重置等锁起点。
    private static void checkExcludedSessionTimeout(InternalSession session, boolean checkTimeout) {
        if (session.getStatus() != SessionStatus.WAITING)
            return;
        if (checkTimeout && session.isLockWaitTimeout()) {
            session.retryForLockTimeout();
        }
    }
}
