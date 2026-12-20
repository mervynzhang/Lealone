/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.sql.executor;

import com.lealone.db.async.AsyncResult;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.row.Row;
import com.lealone.db.session.SessionStatus;
import com.lealone.db.table.Table;
import com.lealone.sql.StatementBase;
import com.lealone.transaction.Transaction;

public abstract class YieldableLoopUpdateBase extends YieldableUpdateBase {

    protected int updateCount;
    protected int loopCount;
    protected boolean loopEnd;
    private int pendingOperationCount;
    private boolean executingLoop;
    private boolean pendingRetry;
    private volatile boolean suspendedForPendingOperation;

    public YieldableLoopUpdateBase(StatementBase statement, AsyncResultHandler<Integer> asyncHandler) {
        super(statement, asyncHandler);
    }

    @Override
    protected void executeInternal() {
        while (!loopEnd && pendingException == null) {
            session.setStatus(SessionStatus.STATEMENT_RUNNING);
            pendingRetry = false;
            executingLoop = true;
            try {
                executeLoopUpdate();
            } finally {
                executingLoop = false;
            }
            if (pendingRetry && session.getStatus() == SessionStatus.STATEMENT_RUNNING) {
                session.setStatus(SessionStatus.STATEMENT_YIELDED);
            }
            if (session.needYieldOrWait() || suspendedForPendingOperation || pendingRetry) {
                return;
            }
        }
        handleResult();
    }

    protected abstract void executeLoopUpdate();

    private void handleResult() {
        if (loopEnd && pendingOperationCount <= 0) {
            setResult(updateCount);
            session.setStatus(SessionStatus.STATEMENT_COMPLETED);
        }
    }

    protected void onLoopEnd() {
        // 等锁/重试期间不能标记循环结束，否则锁释放后重试会直接按 updateCount 完成语句
        if (pendingRetry || suspendedForPendingOperation
                || session.getStatus() == SessionStatus.WAITING) {
            loopEnd = false;
            return;
        }
        // 循环已经结束了，但是异步更新可能没有完成，所以先把状态改成STATEMENT_RUNNING，避免调度器空转
        session.setStatus(SessionStatus.STATEMENT_RUNNING);
        loopEnd = true;
    }

    protected void onPendingOperationStart() {
        pendingOperationCount++;
    }

    protected boolean hasPendingOperation() {
        return pendingOperationCount > 0;
    }

    protected boolean isPendingOperationRetry() {
        return pendingRetry;
    }

    public boolean isSuspendedForPendingOperation() {
        return suspendedForPendingOperation;
    }

    protected static boolean isWaitOrRetryResult(AsyncResult<Integer> ar) {
        if (ar == null || !ar.isSucceeded()) {
            return false;
        }
        Integer result = ar.getResult();
        return result != null && (result == Transaction.OPERATION_NEED_WAIT
                || result == Transaction.OPERATION_NEED_RETRY);
    }

    /**
     * 异步操作在 addRow/updateRow/removeRow 返回时还没有回调，循环必须挂起并把控制权交回调度器，
     * 否则会在调度线程里空转，页面操作/回调永远没有机会执行。
     */
    protected void suspendForPendingOperation() {
        suspendedForPendingOperation = true;
        // 这只是等待异步 page operation 回调，并不是在等某个事务释放锁；
        // 不能使用 WAITING，否则没有 LockWaitInfo 时调度器会永远跳过这个 session。
        // 保持/切到 STATEMENT_RUNNING，让调度器先跳过该命令去执行 page operation，
        // 回调完成时再由 resumeIfSuspended 转成 STATEMENT_YIELDED。
        if (session.getStatus() != SessionStatus.WAITING) {
            session.setStatus(SessionStatus.STATEMENT_RUNNING);
        }
    }

    // addRow/updateRow/removeRow 在真正调用回调前抛出了 LOCKED_EXCEPTION 时撤销 pending 计数
    protected void onPendingOperationAbortedForRetry() {
        if (pendingOperationCount > 0) {
            pendingOperationCount--;
        }
        pendingRetry = true;
        loopEnd = false;
        if (!session.needYieldOrWait()) {
            session.setStatus(SessionStatus.STATEMENT_YIELDED);
        }
    }

    private void resumeIfSuspended() {
        if (suspendedForPendingOperation) {
            suspendedForPendingOperation = false;
            // 真正的锁等待状态是 WAITING（由 addWaitingTransaction 设置，有 waiter），不能改；
            // 人为的异步挂起状态是 STATEMENT_RUNNING，这里恢复成 YIELDED 让命令重新被调度。
            if (session.getStatus() == SessionStatus.STATEMENT_RUNNING) {
                session.setStatus(SessionStatus.STATEMENT_YIELDED);
            }
        }
    }

    // 执行回调的线程跟执行命令的线程都是同一个
    protected void onPendingOperationComplete(AsyncResult<Integer> ar) {
        if (pendingOperationCount > 0) {
            pendingOperationCount--;
        }
        if (ar.isSucceeded()) {
            Integer result = ar.getResult();
            if (result != null && (result == Transaction.OPERATION_NEED_WAIT
                    || result == Transaction.OPERATION_NEED_RETRY)) {
                // 墓碑冲突等 wait/retry 结果不是成功更新：不能增加 updateCount，
                // 也不能直接完成语句。正在循环中时抛出 LOCKED_EXCEPTION 让子类中断本次循环
                // (insert/update 都保持当前行游标，等待锁释放后重跑同一行)。
                pendingRetry = true;
                suspendedForPendingOperation = false;
                // 只有 addWaitingTransaction 真正登记了等待者才会把状态置为 WAITING。
                // 人为异步挂起已经改成 STATEMENT_RUNNING；NEED_WAIT 若没有 waiter
                // （例如某些索引路径直接返回 NEED_WAIT）必须转成 YIELDED，不能卡死在 WAITING。
                if (result == Transaction.OPERATION_NEED_RETRY
                        || session.getStatus() != SessionStatus.WAITING) {
                    session.setStatus(SessionStatus.STATEMENT_YIELDED);
                }
                loopEnd = false;
                if (executingLoop) {
                    throw DbObjectLock.LOCKED_EXCEPTION;
                }
                // 异步回调：不要 reset()（会重扫整张表或跳过当前行），由子类保留当前行/索引重试
                return;
            }
            updateCount++;
        } else {
            setPendingException(ar.getCause());
        }
        resumeIfSuspended();
        handleResult();
    }

    protected boolean fireBeforeRow(Table table, Row oldRow, Row newRow) {
        try {
            // 有可能抛出异常
            return table.fireBeforeRow(session, oldRow, newRow); // INSTEAD OF触发器会返回true
        } catch (Throwable e) {
            setPendingException(e);
            return true;
        }
    }

    protected void fireAfterRow(Table table, Row oldRow, Row newRow) {
        try {
            // 有可能抛出异常
            table.fireAfterRow(session, oldRow, newRow, false);
        } catch (Throwable e) {
            setPendingException(e);
        }
    }
}
