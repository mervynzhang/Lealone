/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.transaction.aote.log;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import com.lealone.agent.SystemOutline;
import com.lealone.agent.SystemOutlineNode;
import com.lealone.common.exceptions.DbException;
import com.lealone.common.logging.Logger;
import com.lealone.common.logging.LoggerFactory;
import com.lealone.common.util.MapUtils;
import com.lealone.db.MemoryManager;
import com.lealone.db.RunMode;
import com.lealone.db.scheduler.InternalScheduler;
import com.lealone.db.util.Awaiter;
import com.lealone.transaction.PendingTransaction;
import com.lealone.transaction.aote.AOTransaction;
import com.lealone.transaction.aote.CheckpointService;

public abstract class LogSyncService extends Thread {

    private static final Logger logger = LoggerFactory.getLogger(LogSyncService.class);

    public static final String LOG_SYNC_TYPE_PERIODIC = "periodic";
    public static final String LOG_SYNC_TYPE_INSTANT = "instant";
    public static final String LOG_SYNC_TYPE_NO_SYNC = "no_sync";

    private static final int MAX_NO_PROGRESS_LOOP_COUNT = 200;

    private final Awaiter awaiter = new Awaiter(logger);
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicLong redoLogRecordCount = new AtomicLong();
    private final AtomicLong lastLogId = new AtomicLong();
    // 入队完成后的发布标记：在注册计数/加入scheduler链表之后递增，
    // 让service线程读取该volatile字段后能可靠看到新加入的PendingTransaction。
    private final AtomicLong pendingVersion = new AtomicLong();

    private final InternalScheduler[] waitingSchedulers;
    private final RedoLog redoLog;
    private final long loopInterval;

    private volatile boolean running;
    private volatile CountDownLatch latchOnClose;
    private boolean negativeCountWarned;

    private CheckpointService checkpointService;

    public LogSyncService(Map<String, String> config) {
        setName(getClass().getSimpleName());
        setDaemon(RunMode.isEmbedded(config));
        int schedulerCount = MapUtils.getSchedulerCount(config);
        waitingSchedulers = new InternalScheduler[schedulerCount];
        redoLog = new RedoLog(config, this);

        long loopInterval = MapUtils.getLong(config, "log_sync_service_loop_interval", 3000);
        // 这个参数只是为了兼容老版本
        // 并不是每隔一段时间同步一次，只是一个睡眠时间，新事务有RedoLog要写就会唤醒它去写
        if (config.containsKey("log_sync_period")) {
            long period = MapUtils.getLong(config, "log_sync_period", -1);
            if (period > loopInterval)
                loopInterval = period;
        }
        this.loopInterval = loopInterval;

        int limit = MapUtils.getInt(config, "pending_transaction_limit", 30000);
        PendingTransaction.setLimit(limit);
    }

    public void setCheckpointService(CheckpointService checkpointService) {
        this.checkpointService = checkpointService;
    }

    public CheckpointService getCheckpointService() {
        return checkpointService;
    }

    public RedoLog getRedoLog() {
        return redoLog;
    }

    public long nextLogId() {
        return lastLogId.incrementAndGet();
    }

    public AtomicLong getRedoLogRecordCount() {
        return redoLogRecordCount;
    }

    public long getPendingVersion() {
        return pendingVersion.get();
    }

    private void publishPendingTransaction() {
        pendingVersion.incrementAndGet();
    }

    public int getServiceIndex() {
        return redoLog.getSyncServiceIndex();
    }

    public InternalScheduler[] getWaitingSchedulers() {
        return waitingSchedulers;
    }

    public boolean needSync() {
        return true;
    }

    public boolean isPeriodic() {
        return false;
    }

    public boolean isRunning() {
        return running;
    }

    @Override
    public void run() {
        // 同一个LogSyncService可能先被引擎线程start，又被Lealone启动线程直接run，
        // 两个线程同时跑会破坏redoLogRecordCount和RedoLog里的非线程安全结构，只允许跑一次
        if (!started.compareAndSet(false, true))
            return;
        running = true;
        long lastCheckedAt = System.currentTimeMillis();
        long cpLoopInterval = checkpointService.getLoopInterval();
        int noProgressCount = 0;
        while (running) {
            try {
                if (redoLogRecordCount.get() > 0) {
                    if (redoLog.save() > 0)
                        noProgressCount = 0;
                    else
                        noProgressCount++;
                } else {
                    noProgressCount = 0;
                }
                redoLog.runPendingTransactions();
                if (MemoryManager.needFullGc())
                    checkpointService.fullGc();
                long now = System.currentTimeMillis();
                if (lastCheckedAt + cpLoopInterval < now || checkpointService.hasForceCheckpoint()) {
                    if (!redoLog.hasPendingTransactions())
                        checkpointService.run();
                    redoLog.clearIdleBuffers(now);
                    lastCheckedAt = now;
                }
                if (redoLogRecordCount.get() > 0) {
                    // 连续多轮没有写出任何redo记录，先让出CPU，避免100%空转
                    if (noProgressCount >= MAX_NO_PROGRESS_LOOP_COUNT) {
                        noProgressCount = 0;
                        awaiter.doAwait(loopInterval);
                    }
                    continue;
                }
                awaiter.doAwait(loopInterval);
            } catch (Throwable t) {
                logger.error("Failed to sync redo log", t);
            } finally {
                checkRedoLogRecordCount();
            }
        }
        try {
            // 结束前最后sync一次
            if (redoLogRecordCount.get() > 0)
                redoLog.save();
            redoLog.runPendingTransactions();
            if (!redoLog.hasPendingTransactions())
                checkpointService.run();
        } finally {
            if (latchOnClose != null)
                latchOnClose.countDown();
        }
    }

    // 调用join可能没有效果，run方法可能在main线程中运行，所以统一用CountDownLatch
    public void close() {
        latchOnClose = new CountDownLatch(1);
        running = false;
        wakeUp();
        try {
            latchOnClose.await();
        } catch (InterruptedException e) {
        }
        // 放在最后关闭
        checkpointService.close();
    }

    public void wakeUp() {
        awaiter.wakeUp();
    }

    // redoLogRecordCount是负数说明有并发破坏，打一条日志方便定位，只打一次
    private void checkRedoLogRecordCount() {
        long count = redoLogRecordCount.get();
        if (count < 0 && !negativeCountWarned) {
            negativeCountWarned = true;
            logger.warn("redoLogRecordCount is negative({}), LogSyncService may run in more than one thread",
                    count);
        }
    }

    // 入队阶段先把所有相关 service 的计数和 scheduler 注册好，再让 pt 对其他线程可见，
    // 避免某个 service 先看到 pt 并扣减计数时本 service 的计数还没有增加。
    private void registerPendingTransaction(InternalScheduler scheduler) {
        waitingSchedulers[scheduler.getId()] = scheduler;
        redoLogRecordCount.getAndIncrement();
    }

    private void releaseRegistration(PendingTransaction pt) {
        if (pt.claimServiceAccounting(getServiceIndex())) {
            decrementRedoLogRecordCount();
            wakeUp();
        }
    }

    /**
     * Reconcile one failed/synced pending transaction for this service.
     * Called by the failing service for every service involved in the
     * transaction so each service decrements its redoLogRecordCount exactly
     * once and stops waiting for a transaction that will never complete.
     */
    public void reconcileFailedTransaction(PendingTransaction pt) {
        if (pt.claimServiceAccounting(getServiceIndex())) {
            decrementRedoLogRecordCount();
            wakeUp();
        }
    }

    public boolean decrementRedoLogRecordCount() {
        while (true) {
            long c = redoLogRecordCount.get();
            if (c <= 0)
                return false;
            if (redoLogRecordCount.compareAndSet(c, c - 1))
                return true;
        }
    }

    public abstract void asyncWrite(AOTransaction t, RedoLogRecord r);

    public abstract void syncWrite(AOTransaction t, RedoLogRecord r);

    private static void addPendingTransaction(PendingTransaction pt, AOTransaction t) {
        SystemOutline.createNode(SystemOutlineNode.addPendingTransaction);
        CountDownLatch latch = null;
        InternalScheduler scheduler = pt.getScheduler();
        // 积压了大量待处理事务且内存紧张时，调度服务线程要等待
        if (PendingTransaction.isExceeded() && MemoryManager.isPhysicalMemoryTight()) {
            latch = new CountDownLatch(1);
            scheduler.setLatch(latch);
        }

        LogSyncService[] logSyncServices = t.transactionEngine.getLogSyncServices();
        UndoLog undoLog = ((RedoLogRecord) pt.getRedoLogRecord()).getUndoLog();
        if (undoLog == null)
            undoLog = t.getUndoLog();
        Set<Integer> serviceIndexs = undoLog.getRedoLogServiceIndexs();
        // 不用写RedoLog的内存表直接返回
        if (serviceIndexs == null || serviceIndexs.isEmpty()
                || (serviceIndexs.size() == 1 && serviceIndexs.contains(Integer.valueOf(-1)))) {
            scheduler.addPendingTransaction(pt);
            pt.setSynced(true);
            return;
        }
        LogSyncService[] registered = new LogSyncService[serviceIndexs.size()];
        int registeredCount = 0;
        try {
            for (int i : serviceIndexs) {
                if (i >= 0) {
                    LogSyncService service = logSyncServices[i];
                    service.registerPendingTransaction(scheduler);
                    registered[registeredCount++] = service;
                }
            }
            // 必须在把pt暴露给调度器/save线程之前标记redo已提交：
            // 否则并发rollback可能读到redoLogSubmitted=false而漏写abort marker。
            t.markRedoLogSubmitted();
            scheduler.addPendingTransaction(pt);
            for (int i = 0; i < registeredCount; i++)
                registered[i].publishPendingTransaction();
        } catch (Throwable e) {
            for (int i = 0; i < registeredCount; i++)
                registered[i].releaseRegistration(pt);
            throw toRuntime(e);
        }
        for (int i = 0; i < registeredCount; i++)
            registered[i].wakeUp();

        if (latch != null) {
            scheduler.await();
            scheduler.runPendingTransactions();
        }
    }

    public static LogSyncService create(Map<String, String> config) {
        LogSyncService logSyncService;
        String logSyncType = config.get("log_sync_type");
        if (logSyncType == null || LOG_SYNC_TYPE_PERIODIC.equalsIgnoreCase(logSyncType))
            logSyncService = new Periodic(config);
        else if (LOG_SYNC_TYPE_INSTANT.equalsIgnoreCase(logSyncType))
            logSyncService = new Instant(config);
        else if (LOG_SYNC_TYPE_NO_SYNC.equalsIgnoreCase(logSyncType))
            logSyncService = new NoSync(config);
        else
            throw new IllegalArgumentException("Unknow log_sync_type: " + logSyncType);
        return logSyncService;
    }

    private static class NoSync extends LogSyncService {

        NoSync(Map<String, String> config) {
            super(config);
        }

        @Override
        public boolean needSync() {
            return false;
        }

        @Override
        public void run() {
        }

        @Override
        public void close() {
        }

        @Override
        public void asyncWrite(AOTransaction t, RedoLogRecord r) {
            t.onSynced();
            t.asyncCommitComplete();
        }

        @Override
        public void syncWrite(AOTransaction t, RedoLogRecord r) {
            t.onSynced();
        }
    }

    // 事务需要等到数据fsync到硬盘才能给客户端发回响应消息
    private static class Instant extends LogSyncService {

        Instant(Map<String, String> config) {
            super(config);
        }

        @Override
        public void asyncWrite(AOTransaction t, RedoLogRecord r) {
            // 兼容LobSave包装层(它的getUndoLog会委托给里面的LocalTransactionRLR)，
            // 不能只判断r instanceof LocalTransactionRLR，否则LOB事务重复提交仍会跑两次。
            UndoLog ul = r.getUndoLog();
            // 重复提交时redo log已经写过，由第一次提交负责回调和fsync，
            // 否则重复的PendingTransaction完成时会把下一条语句的事务清空
            if (ul != null && !ul.trySetRedoLogSubmitted())
                return;
            addPendingTransaction(new PendingTransaction(t, r, nextLogId()), t);
        }

        @Override // 会阻塞当前事务直到数据fsync到硬盘
        public void syncWrite(AOTransaction t, RedoLogRecord r) {
            CountDownLatch latch = new CountDownLatch(1);
            PendingTransaction pt = new PendingTransaction(t, r, nextLogId());
            pt.setCompleted(true);
            pt.setLatch(latch);
            addPendingTransaction(pt, t);
            try {
                latch.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw DbException.convert(e);
            }
            // 提交副作用/日志同步失败由fsync线程记录在PendingTransaction上，
            // 必须传回阻塞等待的提交线程，让它回滚并抛错，不能静默成功。
            Throwable failure = pt.getError();
            if (failure != null)
                throw toRuntime(failure);
        }
    }

    private static RuntimeException toRuntime(Throwable t) {
        if (t instanceof RuntimeException)
            return (RuntimeException) t;
        return DbException.convert(t);
    }

    // 事务不需要等到数据fsync到硬盘就能提前给客户端发回响应消息
    private static class Periodic extends LogSyncService {

        Periodic(Map<String, String> config) {
            super(config);
        }

        @Override
        public boolean isPeriodic() {
            return true;
        }

        @Override
        public void asyncWrite(AOTransaction t, RedoLogRecord r) {
            write(t, r, true);
        }

        @Override // 跟asyncWrite一样，并不会阻塞当前事务，只是不用调用asyncCommitComplete()因为上层负责调用它
        public void syncWrite(AOTransaction t, RedoLogRecord r) {
            write(t, r, false);
        }

        private void write(AOTransaction t, RedoLogRecord r, boolean isAsync) {
            PendingTransaction pt = new PendingTransaction(t, r, nextLogId());
            t.onSynced(); // 不能直接pt.setSynced(true);
            pt.setCompleted(true);
            addPendingTransaction(pt, t);
            if (isAsync)
                t.asyncCommitComplete();
        }
    }
}
