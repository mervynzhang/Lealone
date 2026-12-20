/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.sql.executor;

import java.sql.SQLException;
import java.util.ArrayList;

import com.lealone.common.exceptions.DbException;
import com.lealone.common.trace.Trace;
import com.lealone.common.trace.TraceModuleType;
import com.lealone.db.Constants;
import com.lealone.db.Database;
import com.lealone.db.api.DatabaseEventListener;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.SessionStatus;
import com.lealone.db.table.Table;
import com.lealone.sql.PreparedSQLStatement;
import com.lealone.sql.PreparedSQLStatement.Yieldable;
import com.lealone.sql.StatementBase;

public abstract class YieldableBase<T> implements Yieldable<T> {

    protected final StatementBase statement;
    protected final ServerSession session;
    protected final Trace trace;
    protected final AsyncResultHandler<T> asyncHandler;
    protected AsyncResult<T> asyncResult;
    protected long startTimeNanos;
    protected boolean started;
    protected boolean commandStarted;

    protected Throwable pendingException;
    protected boolean stopped;
    protected boolean yieldEnabled = true;
    private ArrayList<Table.LayoutLease> layoutPinnedLeases;
    private ArrayList<Table> layoutReleasedTables;
    private ArrayList<Integer> layoutReleasedVersions;
    // Tables whose layout version actually changed while the statement was
    // waiting. Only these tables need post-command-rollback row repair.
    private ArrayList<Table> layoutChangedTables;
    protected boolean adoptedCommand;
    // When a statement waited for a lock while its table layout was released
    // and the layout changed before it resumed, the old statement plan may
    // reference obsolete column layouts. We delegate to a freshly recompiled
    // yieldable of the same SQL statement instead of continuing stale state.
    protected YieldableBase<T> replacement;
    private boolean layoutChangedOnResume;
    private boolean commandRolledBack;

    public YieldableBase(StatementBase statement, AsyncResultHandler<T> asyncHandler) {
        this.statement = statement;
        this.session = statement.getSession();
        this.trace = session.getTrace(TraceModuleType.COMMAND);
        this.asyncHandler = asyncHandler;
    }

    /**
     * Pin the table layout for this statement until it stops. DDL publications
     * wait for active statement leases so a statement never observes a layout
     * swap between column snapshot capture and row/index access.
     */
    protected final void pinTableLayout(Table table) {
        if (table == null) {
            return;
        }
        if (layoutPinnedLeases == null) {
            layoutPinnedLeases = new ArrayList<>(2);
        }
        for (int i = 0; i < layoutPinnedLeases.size(); i++) {
            if (layoutPinnedLeases.get(i).getTable() == table) {
                return;
            }
        }
        try {
            layoutPinnedLeases.add(table.acquireLayoutLease(session, !statement.isQuery()));
        } catch (RuntimeException e) {
            releaseLayoutLeases();
            throw e;
        }
    }

    private void releaseLayoutLeases() {
        if (layoutPinnedLeases != null) {
            for (int i = 0; i < layoutPinnedLeases.size(); i++) {
                Table.LayoutLease lease = layoutPinnedLeases.get(i);
                if (lease != null) {
                    lease.getTable().releaseLayoutLease(lease);
                }
            }
            layoutPinnedLeases.clear();
        }
    }

    public final void releaseLayoutLeasesForUnlock() {
        releaseLayoutLeases();
    }

    public final void pinTableLayoutForExecution(Table table) {
        pinTableLayout(table);
    }

    protected final void pinStatementLayoutTables() {
        statement.pinAdditionalLayoutTables(this);
    }

    private void releaseLayoutLeasesWhileWaiting() {
        if (layoutPinnedLeases == null || layoutPinnedLeases.isEmpty()) {
            return;
        }
        if (layoutReleasedTables == null) {
            layoutReleasedTables = new ArrayList<>(layoutPinnedLeases.size());
            layoutReleasedVersions = new ArrayList<>(layoutPinnedLeases.size());
        }
        for (int i = 0; i < layoutPinnedLeases.size(); i++) {
            Table t = layoutPinnedLeases.get(i).getTable();
            if (!layoutReleasedTables.contains(t)) {
                layoutReleasedTables.add(t);
                layoutReleasedVersions.add(Integer.valueOf(t.getVersion()));
            }
        }
        releaseLayoutLeases();
    }

    private void reacquireReleasedLayoutLeases() {
        if (layoutReleasedTables == null || layoutReleasedTables.isEmpty()) {
            return;
        }
        if (layoutPinnedLeases == null) {
            layoutPinnedLeases = new ArrayList<>(layoutReleasedTables.size());
        }
        int acquired = 0;
        try {
            for (int i = 0; i < layoutReleasedTables.size(); i++) {
                Table t = layoutReleasedTables.get(i);
                // Acquire the lease first and compare the version under that
                // lease: a DDL that publishes between a pre-acquire version
                // read and acquireLayoutLease would otherwise leave this
                // statement holding a new-layout lease while still thinking
                // the old layout is pinned.
                layoutPinnedLeases.add(t.acquireLayoutLease(session, !statement.isQuery()));
                acquired++;
                if (layoutReleasedVersions != null && i < layoutReleasedVersions.size()
                        && layoutReleasedVersions.get(i).intValue() != t.getVersion()) {
                    layoutChangedOnResume = true;
                    if (layoutChangedTables == null) {
                        layoutChangedTables = new ArrayList<>(2);
                    }
                    if (!layoutChangedTables.contains(t)) {
                        layoutChangedTables.add(t);
                    }
                }
            }
        } catch (RuntimeException e) {
            for (int i = acquired - 1; i >= 0; i--) {
                Table.LayoutLease lease = layoutPinnedLeases.remove(layoutPinnedLeases.size() - 1);
                lease.getTable().releaseLayoutLease(lease);
            }
            throw e;
        }
        layoutReleasedTables.clear();
        if (layoutReleasedVersions != null) {
            layoutReleasedVersions.clear();
        }
    }

    protected int getReplacementMaxRows() {
        return 0;
    }

    protected boolean isReplacementScrollable() {
        return false;
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    private YieldableBase<T> createReplacement(StatementBase newStatement) {
        AsyncResultHandler handler = asyncHandler;
        if (newStatement.isQuery()) {
            return (YieldableBase<T>) (YieldableBase) newStatement.createYieldableQuery(
                    getReplacementMaxRows(), isReplacementScrollable(), handler);
        }
        return (YieldableBase<T>) (YieldableBase) newStatement
                .createYieldableUpdate(handler);
    }

    private void restartWithNewLayout() {
        // Undo any partial effect of the stale-plan statement and unlock its
        // command-scoped locks before creating a fresh yieldable under the
        // current layout. Row undo may restore old-layout Value[] arrays onto
        // rows that a concurrent DDL already materialized into the new layout,
        // so repair those tables before the replacement reads rows with the
        // new plan. Only tables whose layout actually changed while waiting
        // need repair; untouched pinned tables are left alone.
        ArrayList<Table> tablesToRepair = null;
        if (layoutChangedTables != null && !layoutChangedTables.isEmpty()) {
            tablesToRepair = new ArrayList<>(layoutChangedTables);
            layoutChangedTables.clear();
        }
        releaseLayoutLeases();
        session.rollbackCurrentCommand();
        commandRolledBack = true;
        RuntimeException repairError = null;
        if (tablesToRepair != null) {
            for (int i = 0; i < tablesToRepair.size(); i++) {
                try {
                    tablesToRepair.get(i).repairRowLayoutsAfterCommandRollback(session);
                } catch (RuntimeException e) {
                    if (repairError == null) {
                        repairError = e;
                    } else {
                        repairError.addSuppressed(e);
                    }
                }
            }
        }
        if (repairError != null) {
            try {
                stopInternal();
            } catch (Throwable ignore) {
            }
            throw repairError;
        }
        try {
            stopInternal();
        } catch (Throwable ignore) {
        }
        StatementBase newStatement;
        Table.lockLayoutPrepare();
        try {
            newStatement = statement.recompileIfRequired();
            if (newStatement == null) {
                newStatement = statement;
            }
            replacement = createReplacement(newStatement);
        } catch (RuntimeException e) {
            throw DbException.convert(e);
        } finally {
            Table.unlockLayoutPrepare();
        }
        // Transfer ownership of the already started session command to the
        // replacement yieldable: it must not start a second command, but its
        // stop() must release the original command.
        adoptedCommand = true;
        replacement.commandStarted = commandStarted;
        replacement.adoptedCommand = true;
        commandStarted = false;
    }

    // 子类通常只需要实现以下三个方法
    protected void startInternal() {
    }

    protected void stopInternal() {
    }

    protected abstract void executeInternal();

    protected void setPendingException(Throwable pendingException) {
        if (this.pendingException == null)
            this.pendingException = pendingException;
    }

    protected void setResult(T result, int rowCount) {
        if (result != null) {
            asyncResult = new AsyncResult<>(result);
        }
        if (rowCount < 0) {
            setProgress(DatabaseEventListener.STATE_STATEMENT_WAITING);
        } else {
            statement.trace(startTimeNanos, rowCount);
            setProgress(DatabaseEventListener.STATE_STATEMENT_END);
        }
    }

    @Override
    public T getResult() {
        if (replacement != null) {
            return replacement.getResult();
        }
        return asyncResult != null ? asyncResult.getResult() : null;
    }

    @Override
    public int getPriority() {
        return statement.getPriority();
    }

    @Override
    public ServerSession getSession() {
        return session;
    }

    @Override
    public PreparedSQLStatement getStatement() {
        return statement;
    }

    @Override
    public final void run() {
        if (replacement != null) {
            replacement.run();
            if (replacement.isStopped()) {
                stopped = true;
            }
            return;
        }
        // 已经结束的语句不能再执行一次，否则会重复提交事务(每条语句会被重试循环重新run)
        if (stopped)
            return;
        try {
            if (!started) {
                start();
                started = true;
            }
            session.checkCanceled();

            session.getDatabase().checkPowerOff();
            reacquireReleasedLayoutLeases();
            if (layoutChangedOnResume) {
                layoutChangedOnResume = false;
                restartWithNewLayout();
                replacement.run();
                if (replacement.isStopped()) {
                    stopped = true;
                }
                return;
            }
            executeInternal();
            RuntimeException ddlError = session.takePendingDdlRollbackError();
            if (ddlError != null) {
                throw ddlError;
            }
            if (session.getStatus() == SessionStatus.WAITING) {
                // A statement waiting for a row lock must not keep the table
                // layout lease: the lock holder may need the layout publish
                // gate to roll back a DDL layout, which would otherwise form
                // a cross-transaction lease/row-lock deadlock.
                releaseLayoutLeasesWhileWaiting();
            }
        } catch (Throwable t) {
            pendingException = t;
        }

        if (pendingException != null) {
            if (DbObjectLock.LOCKED_EXCEPTION == pendingException) {
                // LockedException is control flow only when the statement
                // really entered a reschedulable WAITING/YIELDED state. A DDL
                // or operation that throws it without registering a wait would
                // otherwise hang forever; surface a real error instead.
                SessionStatus status = session.getStatus();
                if (status == SessionStatus.WAITING
                        || status == SessionStatus.STATEMENT_YIELDED) {
                    pendingException = null;
                } else {
                    pendingException = DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                            statement.getSQL(),
                            "lock contention occurred without a resumable wait state");
                }
            }
            if (pendingException != null) {
                handleException(pendingException);
            }
        } else if (session.getStatus() == SessionStatus.STATEMENT_COMPLETED) {
            stop();
        }
    }

    private void start() {
        if (session.getDatabase().getQueryStatistics() || trace.isInfoEnabled()) {
            startTimeNanos = System.nanoTime();
        }
        if (!adoptedCommand) {
            commandStarted = true;
            session.startCurrentCommand(statement);
        } else {
            commandStarted = true;
        }
        setProgress(DatabaseEventListener.STATE_STATEMENT_START);
        statement.checkParameters();
        startInternal();
    }

    private void setProgress(int state) {
        session.getDatabase().setProgress(state, statement.getSQL(), 0, 0);
    }

    @Override
    public void handleException(Throwable t) {
        // Release layout leases before any rollback/unlock can run DDL
        // rollback actions that need the layout publish gate.
        releaseLayoutLeases();
        // 如果不设置状态会导致不能执行下一条语句
        session.setStatus(SessionStatus.STATEMENT_COMPLETED);
        DbException e = DbException.convert(t).addSQL(statement.getSQL());
        SQLException s = e.getSQLException();
        Database database = session.getDatabase();
        database.exceptionThrown(s, statement.getSQL());
        if (s.getErrorCode() == ErrorCode.OUT_OF_MEMORY) {
            database.shutdownImmediately();
            throw e;
        }
        database.checkPowerOff();
        if (!statement.isQuery() && !commandRolledBack) {
            if (s.getErrorCode() == ErrorCode.DEADLOCK_1) {
                if (session.getSharedTransactionParent() != null) {
                    // A shared trigger child must not commit/rollback the root
                    // transaction from the statement error path.
                    session.rollbackCurrentCommand();
                } else {
                    session.rollback();
                }
            } else {
                session.rollbackCurrentCommand();
            }
            RuntimeException ddlError = session.takePendingDdlRollbackError();
            if (ddlError != null && ddlError != t) {
                t.addSuppressed(ddlError);
            }
        } else if (commandRolledBack) {
            RuntimeException ddlError = session.takePendingDdlRollbackError();
            if (ddlError != null && ddlError != t) {
                t.addSuppressed(ddlError);
            }
        }
        if (asyncHandler != null) {
            asyncResult = new AsyncResult<>(e);
            asyncHandler.handle(asyncResult);
            asyncResult = null; // 不需要再回调了
            stop();
            if (!commandStarted) {
                session.endYieldableCommandIfMatch(this);
            }
        } else {
            stop();
            if (!commandStarted) {
                session.endYieldableCommandIfMatch(this);
            }
            throw e;
        }
    }

    /**
     * 显式归还当前 yieldable 占用的会话命令计数。可重复调用，避免嵌套 stop/abort
     * 抛异常或上层清理时重复递减 executingStatements。
     */
    public final void releaseCurrentCommand() {
        if (commandStarted) {
            commandStarted = false;
            session.stopCurrentCommand(statement, asyncHandler, asyncResult);
        }
    }

    public final boolean isCommandStarted() {
        return commandStarted;
    }

    @Override
    public void stop() {
        if (replacement != null) {
            if (!replacement.isStopped()) {
                replacement.stop();
            }
            stopped = true;
            return;
        }
        if (stopped) {
            return;
        }
        stopped = true;
        try {
            stopInternal();
        } finally {
            try {
                releaseLayoutLeases();
            } finally {
                releaseCurrentCommand();
            }
        }

        if (startTimeNanos > 0 && trace.isInfoEnabled()) {
            long timeMillis = (System.nanoTime() - startTimeNanos) / 1000 / 1000;
            // 如果一条sql的执行时间大于100毫秒，记下它
            if (timeMillis > Constants.SLOW_QUERY_LIMIT_MS) {
                trace.info("slow query: {0} ms, sql: {1}", timeMillis, statement.getSQL());
            }
        }
    }

    @Override
    public boolean isStopped() {
        return stopped;
    }

    public void disableYield() {
        yieldEnabled = false;
    }

    public boolean yieldIfNeeded(int rowNumber) {
        if (statement.setCurrentRowNumber(rowNumber, yieldEnabled)) {
            session.setStatus(SessionStatus.STATEMENT_YIELDED);
            return true;
        }
        return false;
    }

    public void reset() {
        // do nothing
    }
}
