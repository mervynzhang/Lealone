/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.transaction;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.link.LinkableBase;
import com.lealone.db.scheduler.InternalScheduler;

public class PendingTransaction extends LinkableBase<PendingTransaction> {

    private static final AtomicLong globalCount = new AtomicLong();
    private static int limit; // 限制待处理的事务数，避免出内存问题

    public static void increment() {
        globalCount.incrementAndGet();
    }

    public static void decrement() {
        globalCount.decrementAndGet();
    }

    public static void setLimit(int limit) {
        PendingTransaction.limit = limit;
    }

    public static boolean isExceeded() {
        return globalCount.get() > limit;
    }

    private final Transaction transaction;
    private final Object redoLogRecord;

    private final long logId;
    private volatile CountDownLatch latch;
    private volatile boolean synced;
    private volatile boolean completed;
    private volatile Throwable error;
    private boolean completionAttempted;
    // 每个 redo log service 对该待处理事务的计数只允许扣减一次。
    // 正常路径由 service 处理完自己的 redo 记录后扣减，失败路径由
    // failPendingTransactions 通知所有相关 service 扣减，claim 保证不会重复扣减成负数。
    private final java.util.Set<Integer> accountedServiceIndexs = ConcurrentHashMap.newKeySet();

    public PendingTransaction(Transaction transaction, Object redoLogRecord, long logId) {
        this.transaction = transaction;
        this.redoLogRecord = redoLogRecord;
        this.logId = logId;
    }

    public Transaction getTransaction() {
        return transaction;
    }

    public Object getRedoLogRecord() {
        return redoLogRecord;
    }

    public long getLogId() {
        return logId;
    }

    public void setLatch(CountDownLatch latch) {
        this.latch = latch;
    }

    public boolean isSynced() {
        return synced;
    }

    /**
     * The first failure recorded while syncing or completing this pending
     * transaction, or null if it succeeded. Waiting callers/callbacks must
     * check this after the latch/scheduler wake-up to observe commit side
     * effect failures instead of swallowing them on the fsync thread.
     */
    public Throwable getError() {
        return error;
    }

    public boolean isFailed() {
        return error != null;
    }

    /**
     * Atomically claim the redoLogRecordCount decrement for one log sync
     * service. Returns true only for the first caller for that service, so
     * concurrent save/failure/reconciliation paths never decrement the same
     * service's count twice.
     */
    public boolean claimServiceAccounting(int serviceIndex) {
        return accountedServiceIndexs.add(Integer.valueOf(serviceIndex));
    }

    public void setSynced(boolean synced) {
        Throwable failure = null;
        synchronized (this) {
            try {
                // onSynced must run at most once even if several log sync
                // services complete the same pending transaction concurrently.
                if (!completionAttempted) {
                    completionAttempted = true;
                    if (transaction != null)
                        transaction.onSynced();
                }
            } catch (Throwable t) {
                failure = t;
                recordFailureLocked(t);
            } finally {
                // Even when a commit listener throws, the pending transaction
                // must be marked synced and wake up waiters/schedulers so the
                // commit thread can roll back instead of blocking forever.
                this.synced = synced;
                CountDownLatch l = latch;
                if (l != null)
                    l.countDown();
            }
        }
        if (failure != null)
            throw toRuntime(failure);
    }

    /**
     * Complete this pending transaction as failed without running commit side
     * effects. Used for redo-log write/fsync failures. The transaction is
     * notified so its commit completion path rolls it back and reports the
     * failure to the waiting caller or async callback.
     */
    public void setFailed(Throwable failure) {
        synchronized (this) {
            if (synced)
                return;
            if (failure != null)
                recordFailureLocked(failure);
            this.synced = true;
            CountDownLatch l = latch;
            if (l != null)
                l.countDown();
        }
    }

    private void recordFailureLocked(Throwable failure) {
        if (failure == null)
            return;
        if (error == null)
            error = failure;
        else if (error != failure)
            error.addSuppressed(failure);
        if (transaction != null) {
            try {
                transaction.onCommitFailure(failure);
            } catch (Throwable t) {
                if (failure != t)
                    failure.addSuppressed(t);
            }
        }
    }

    private static RuntimeException toRuntime(Throwable t) {
        if (t instanceof RuntimeException)
            return (RuntimeException) t;
        return DbException.convert(t);
    }

    public boolean isCompleted() {
        return completed;
    }

    public void setCompleted(boolean completed) {
        this.completed = completed;
    }

    public InternalScheduler getScheduler() {
        return transaction.getScheduler();
    }
}
