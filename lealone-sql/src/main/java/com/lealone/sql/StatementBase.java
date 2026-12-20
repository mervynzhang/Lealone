/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.sql;

import java.util.ArrayList;
import java.util.List;

import com.lealone.common.exceptions.DbException;
import com.lealone.common.trace.Trace;
import com.lealone.common.util.StatementBuilder;
import com.lealone.db.Database;
import com.lealone.db.SysProperties;
import com.lealone.db.api.DatabaseEventListener;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.async.Future;
import com.lealone.db.command.CommandParameter;
import com.lealone.db.result.Result;
import com.lealone.db.DbObject;
import com.lealone.db.scheduler.InternalSchedulerBase;
import com.lealone.db.scheduler.SchedulerThread;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.SessionStatus;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.sql.executor.YieldableBase;
import com.lealone.sql.executor.YieldableLocalUpdate;
import com.lealone.sql.executor.YieldableLoopUpdateBase;
import com.lealone.sql.expression.Expression;
import com.lealone.sql.expression.visitor.DependenciesVisitor;
import com.lealone.sql.expression.visitor.ExpressionVisitorFactory;
import com.lealone.sql.expression.Parameter;
import com.lealone.sql.optimizer.IndexCursor;
import com.lealone.sql.optimizer.PlanItem;
import com.lealone.sql.optimizer.TableFilter;
import com.lealone.sql.query.YieldableLocalQuery;

/**
 * A parsed and prepared statement.
 * 
 * @author H2 Group
 * @author zhh
 */
public abstract class StatementBase implements PreparedSQLStatement, ParsedSQLStatement {

    /**
     * The session.
     */
    protected ServerSession session;

    /**
     * The SQL string.
     */
    protected String sql;

    /**
     * The list of parameters.
     */
    protected ArrayList<Parameter> parameters;

    /**
     * If the query should be prepared before each execution. This is set for
     * queries with LIKE ?, because the query plan depends on the parameter value.
     */
    protected boolean prepareAlways;

    protected int priority = NORM_PRIORITY;

    private int statementId;
    private long modificationMetaId;
    private int objectId;
    private int currentRowNumber;
    private int rowScanCount;
    private boolean canReuse;
    private int fetchSize = SysProperties.SERVER_RESULT_SET_FETCH_SIZE;
    // 元数据改变之后重新编译出来的语句
    private StatementBase delegate;

    /**
     * Create a new object.
     *
     * @param session the session
     */
    public StatementBase(ServerSession session) {
        this.session = session;
        modificationMetaId = session.getDatabase().getModificationMetaId();
    }

    public void setLocal(boolean local) {
    }

    @Override
    public ServerSession getSession() {
        return session;
    }

    /**
     * Set the session for this statement.
     *
     * @param currentSession the new session
     */
    public void setSession(ServerSession currentSession) {
        this.session = currentSession;
    }

    /**
     * Get the SQL statement.
     *
     * @return the SQL statement
     */
    @Override
    public String getSQL() {
        return sql;
    }

    /**
     * Set the SQL statement.
     *
     * @param sql the SQL statement
     */
    public void setSQL(String sql) {
        this.sql = sql;
    }

    @Override
    public int getId() {
        return statementId;
    }

    @Override
    public void setId(int id) {
        statementId = id;
    }

    @Override
    public int getPriority() {
        return priority;
    }

    @Override
    public void setPriority(int priority) {
        this.priority = priority;
    }

    @Override
    public int getFetchSize() {
        return fetchSize;
    }

    @Override
    public void setFetchSize(int fetchSize) {
        if (fetchSize < 0) {
            throw DbException.getInvalidValueException("fetchSize", fetchSize);
        }
        if (fetchSize == 0) {
            fetchSize = SysProperties.SERVER_RESULT_SET_FETCH_SIZE;
        }
        this.fetchSize = fetchSize;
    }

    @Override
    public Future<Result> getMetaData() {
        return Future.succeededFuture(null);
    }

    /**
     * Get the statement type as defined in SQLStatement
     *
     * @return the statement type
     */
    @Override
    public abstract int getType();

    /**
     * Check if the statement needs to be re-compiled.
     *
     * @return true if it must
     */
    public boolean needRecompile() {
        Database db = session.getDatabase();
        if (db == null) {
            throw DbException.get(ErrorCode.CONNECTION_BROKEN_1, "database closed");
        }
        // parser: currently, compiling every create/drop/... twice
        // because needRecompile return true even for the first execution
        return prepareAlways || modificationMetaId < db.getModificationMetaId()
                || db.getSettings().recompileAlways;
    }

    @Override
    public StatementBase recompileIfRequired() {
        if (delegate != null) {
            delegate = delegate.recompileIfRequired();
            return delegate;
        }
        boolean pendingLayoutRestored = false;
        if (isDDL()) {
            pendingLayoutRestored = Table.retryPendingLayoutRestoresForSql(session, sql);
        } else {
            ArrayList<Table> layoutTables = getLayoutTables();
            if (layoutTables != null) {
                for (int i = 0; i < layoutTables.size(); i++) {
                    Table t = layoutTables.get(i);
                    if (t != null && t.hasPendingLayoutRestore()) {
                        t.retryPendingLayoutRestore(session);
                        pendingLayoutRestored = true;
                    }
                }
            }
        }
        if (!pendingLayoutRestored && !needRecompile()) {
            return this;
        }
        // 不能用session.prepareStatement，因为它可能从查询缓存中拿出一个已经关闭的语句，
        // 编译计划还是旧的
        StatementBase stmt = (StatementBase) session.prepareStatementLocal(sql);
        if (fetchSize != SysProperties.SERVER_RESULT_SET_FETCH_SIZE) {
            stmt.setFetchSize(fetchSize);
        }
        // 重新编译出来的语句要继承旧语句已经设置好的参数值: 否则在语句准备好之后、
        // 执行之前发生了 DDL(比如在触发器里建表), 语句会被重新编译, 参数值随之丢失,
        // 执行时报 Parameter "#n" is not set
        copyParameterValues(stmt);
        // prepareAlways的语句每次执行都要重新编译，不需要保留
        if (!prepareAlways) {
            delegate = stmt;
        }
        return stmt;
    }

    private void copyParameterValues(StatementBase newStatement) {
        ArrayList<Parameter> oldList = parameters;
        ArrayList<Parameter> newList = newStatement.parameters;
        if (oldList == null || newList == null)
            return;
        for (int i = 0, n = Math.min(oldList.size(), newList.size()); i < n; i++) {
            Parameter old = oldList.get(i);
            if (old.isValueSet()) {
                newList.get(i).setValue(old.getValue());
            }
        }
    }

    /**
     * Get the meta data modification id of the database when this statement was
     * compiled.
     *
     * @return the meta data modification id
     */
    public long getModificationMetaId() {
        return modificationMetaId;
    }

    /**
     * Set the meta data modification id of this statement.
     *
     * @param id the new id
     */
    public void setModificationMetaId(long id) {
        this.modificationMetaId = id;
    }

    /**
     * Get the parameter list.
     *
     * @return the parameter list
     */
    @Override
    public ArrayList<Parameter> getParameters() {
        return delegate == null ? parameters : delegate.getParameters();
    }

    /**
     * Set the parameter list of this statement.
     *
     * @param parameters the parameter list
     */
    public void setParameterList(ArrayList<Parameter> parameters) {
        this.parameters = parameters;
    }

    public void setBatchParameterValues(List<Value[]> batchParameterValues) {
    }

    /**
     * Check if all parameters have been set.
     *
     * @throws DbException if any parameter has not been set
     */
    public void checkParameters() {
        if (parameters != null) {
            for (int i = 0, size = parameters.size(); i < size; i++) {
                Parameter param = parameters.get(i);
                param.checkSet();
            }
        }
    }

    /**
     * Set the object id for this statement.
     *
     * @param objectId the object id
     */
    @Override
    public void setObjectId(int objectId) {
        this.objectId = objectId;
    }

    /**
     * Get the object id to use for the database object that is created in this
     * statement. This id is only set when the object is persistent.
     * If not set, this method returns 0.
     *
     * @return the object id or 0 if not set
     */
    protected int getCurrentObjectId() {
        return objectId;
    }

    /**
     * Get the current object id, or get a new id from the database. The object
     * id is used when creating new database object (CREATE statement).
     *
     * @return the object id
     */
    protected int getObjectId() {
        return getObjectId(session.getDatabase());
    }

    protected int getObjectId(Database db) {
        int id = objectId;
        if (id == 0) {
            id = db.allocateObjectId();
        } else {
            objectId = 0;
        }
        return id;
    }

    /**
     * Convert the statement to a String.
     *
     * @return the SQL statement
     */
    @Override
    public String toString() {
        return sql;
    }

    /**
     * Get the SQL statement with the execution plan.
     *
     * @return the execution plan
     */
    public String getPlanSQL() {
        return getSQL();
    }

    public String getPlanSQL(boolean isDistributed) {
        return getSQL();
    }

    /**
     * Get the SQL snippet of the value list.
     *
     * @param values the value list
     * @return the SQL snippet
     */
    protected static String getSQL(Value[] values) {
        StatementBuilder buff = new StatementBuilder();
        for (Value v : values) {
            buff.appendExceptFirst(", ");
            if (v != null) {
                buff.append(v.getSQL());
            }
        }
        return buff.toString();
    }

    /**
     * Get the SQL snippet of the expression list.
     *
     * @param list the expression list
     * @return the SQL snippet
     */
    protected static String getSQL(Expression[] list) {
        StatementBuilder buff = new StatementBuilder();
        for (Expression e : list) {
            buff.appendExceptFirst(", ");
            if (e != null) {
                buff.append(e.getSQL());
            }
        }
        return buff.toString();
    }

    /**
     * Check if this statement was canceled.
     *
     * @throws DbException if it was canceled
     */
    public void checkCanceled() {
        session.checkCanceled();
    }

    @Override
    public void cancel() {
        session.cancel();
    }

    /**
     * Print information about the statement executed if info trace level is enabled.
     *
     * @param startTimeNanos when the statement was started
     * @param rowCount the query or update row count
     */
    public void trace(long startTimeNanos, int rowCount) {
        // startTimeNanos can be zero for the command that actually turns on statistics
        if (startTimeNanos > 0) {
            long now = System.nanoTime();
            long deltaTimeNanos = now - startTimeNanos;
            if (session.getTrace().isInfoEnabled()) {
                String params = Trace.formatParams(getParameters());
                session.getTrace().infoSQL(getSQL(), params, rowCount, deltaTimeNanos / 1000 / 1000);
            }
            Database db = session.getDatabase();
            if (db.getQueryStatistics()) {
                db.getQueryStatisticsData().update(getSQL(), deltaTimeNanos, rowCount);
            }
        }
    }

    /**
     * Set the prepare always flag.
     * If set, the statement is re-compiled whenever it is executed.
     *
     * @param prepareAlways the new value
     */
    public void setPrepareAlways(boolean prepareAlways) {
        this.prepareAlways = prepareAlways;
    }

    /**
     * Get the current row number.
     *
     * @return the row number
     */
    public int getCurrentRowNumber() {
        return currentRowNumber;
    }

    /**
     * Set the current row number.
     *
     * @param rowNumber the row number
     */
    public boolean setCurrentRowNumber(int rowNumber) {
        return setCurrentRowNumber(rowNumber, true);
    }

    public boolean setCurrentRowNumber(int rowNumber, boolean yieldEnabled) {
        this.currentRowNumber = rowNumber;
        if ((++rowScanCount & 127) == 0) {
            checkCanceled();
            setProgress();
            if (yieldEnabled && session.getScheduler() != null && SchedulerThread.isScheduler())
                return session.getScheduler().yieldIfNeeded(this);
        }
        return false;
    }

    /**
     * Notifies query progress via the DatabaseEventListener
     */
    private void setProgress() {
        session.getDatabase().setProgress(DatabaseEventListener.STATE_STATEMENT_PROGRESS, sql,
                currentRowNumber, 0);
    }

    /**
     * Set the SQL statement of the exception to the given row.
     *
     * @param e the exception
     * @param rowId the row number
     * @param values the values of the row
     * @return the exception
     */
    public DbException setRow(DbException e, int rowId, String values) {
        StringBuilder buff = new StringBuilder();
        if (sql != null) {
            buff.append(sql);
        }
        buff.append(" -- ");
        if (rowId > 0) {
            buff.append("row #").append(rowId + 1).append(' ');
        }
        buff.append('(').append(values).append(')');
        return e.addSQL(buff.toString());
    }

    /**
     * Whether the statement is already closed (in which case it can be re-used).
     *
     * @return true if it can be re-used
     */
    @Override
    public boolean canReuse() {
        return canReuse;
    }

    /**
     * The statement is now re-used, therefore reset the canReuse flag, and the
     * parameter values.
     */
    @Override
    public void reuse() {
        canReuse = false;
        ArrayList<? extends CommandParameter> parameters = getParameters();
        for (int i = 0, size = parameters.size(); i < size; i++) {
            CommandParameter param = parameters.get(i);
            param.setValue(null, true);
        }
    }

    @Override
    public void close() {
        canReuse = true;
    }

    /**
     * Prepare this statement.
     */
    @Override
    public PreparedSQLStatement prepare() {
        // nothing to do
        return this;
    }

    @Override
    public Future<Boolean> prepare(boolean readParams) {
        prepare();
        return Future.succeededFuture(isQuery());
    }

    /**
     * Check if this object is a query.
     *
     * @return true if it is
     */
    @Override
    public boolean isQuery() {
        return false;
    }

    /**
     * Execute the query.
     *
     * @param maxRows the maximum number of rows to return
     * @return the result set
     * @throws DbException if it is not a query
     */
    @Override
    public Result query(int maxRows) {
        throw DbException.get(ErrorCode.METHOD_ONLY_ALLOWED_FOR_QUERY);
    }

    /**
     * Execute a query on behalf of an internal/nested consumer without reading or populating the
     * shared result cache. Statements that do not implement result caching just run normally.
     */
    public Result queryNoCache(int maxRows) {
        return query(maxRows);
    }

    /**
     * Execute the statement.
     *
     * @return the update count
     * @throws DbException if it is a query
     */
    @Override
    public int update() {
        throw DbException.get(ErrorCode.METHOD_NOT_ALLOWED_FOR_QUERY);
    }

    // 以同步的方式运行
    protected <K> K syncExecute(YieldableBase<K> yieldable) {
        yieldable.disableYield();
        while (!yieldable.isStopped()) {
            checkCanceled(yieldable);
            yieldable.run();
            if (yieldable.isStopped()) {
                break;
            }
            SessionStatus status = session.getStatus();
            boolean suspended = status == SessionStatus.STATEMENT_RUNNING
                    && yieldable instanceof YieldableLoopUpdateBase
                    && ((YieldableLoopUpdateBase) yieldable).isSuspendedForPendingOperation();
            if (status == SessionStatus.WAITING || suspended) {
                // 等待其他事务释放锁时不能在调度线程上睡眠，否则同一个调度线程里的其他session
                // (包括持有锁的那个)都没有机会执行，等待时间至少会多出一个睡眠周期。
                // suspendForPendingOperation 把状态保持在 STATEMENT_RUNNING 等待异步
                // page operation 回调，同样不能直接反复 run 造成空转。
                int spinCount = 0;
                while (!yieldable.isStopped()) {
                    checkCanceled(yieldable);
                    status = session.getStatus();
                    boolean stillWaiting = status == SessionStatus.WAITING
                            || status == SessionStatus.STATEMENT_RUNNING
                                    && yieldable instanceof YieldableLoopUpdateBase
                                    && ((YieldableLoopUpdateBase) yieldable)
                                            .isSuspendedForPendingOperation();
                    if (!stillWaiting) {
                        break;
                    }
                    if (session.getScheduler() != null && spinCount++ < 100) {
                        executeNextStatementExcludingCurrentSession();
                        Thread.yield();
                    } else {
                        try {
                            Thread.sleep(1);
                        } catch (InterruptedException e) {
                        }
                        spinCount = 0;
                    }
                }
            } else if (session.getScheduler() != null) {
                // 如果在存储引擎层面没有顺利结束，需要执行其他语句，
                // 但不能再次执行当前 session 上尚未结束的外层 yieldableCommand
                executeNextStatementExcludingCurrentSession();
            }
        }
        return yieldable.getResult();
    }

    private <K> void checkCanceled(YieldableBase<K> yieldable) {
        if (!yieldable.isCommandStarted()) {
            return;
        }
        try {
            session.checkCanceled();
        } catch (DbException e) {
            // Route cancellation through the yieldable so its command
            // savepoints/executingStatements are cleaned up before throwing.
            yieldable.handleException(e);
        }
    }

    private void executeNextStatementExcludingCurrentSession() {
        if (session.getScheduler() == null) {
            return;
        }
        if (session.getScheduler() instanceof InternalSchedulerBase) {
            ((InternalSchedulerBase) session.getScheduler()).executeNextStatementExcluding(session);
        } else {
            session.getScheduler().executeNextStatement();
        }
    }

    /**
     * Tables whose layout must stay stable while this statement is being
     * recompiled/executed. Temporary leases acquired here overlap the
     * yieldable's statement leases so no layout publish can slip between
     * recompile and execution.
     */
    protected ArrayList<Table> getLayoutTables() {
        TableFilter filter = getTableFilter();
        if (filter == null || filter.getTable() == null) {
            return null;
        }
        ArrayList<Table> tables = new ArrayList<>(1);
        tables.add(filter.getTable());
        return tables;
    }

    /**
     * Pin additional tables referenced through subqueries/expressions so a DDL
     * layout publish cannot change their layout while the statement executes.
     */
    public void pinAdditionalLayoutTables(YieldableBase<?> yieldable) {
        java.util.HashSet<DbObject> deps = new java.util.HashSet<>();
        collectLayoutExpressionDependencies(deps);
        if (!deps.isEmpty()) {
            for (DbObject d : deps) {
                if (d instanceof Table) {
                    yieldable.pinTableLayoutForExecution((Table) d);
                }
            }
        }
    }

    protected void collectLayoutExpressionDependencies(java.util.Set<DbObject> dependencies) {
    }

    protected final void visitLayoutExpression(java.util.Set<DbObject> dependencies,
            Expression expression) {
        if (expression == null || dependencies == null) {
            return;
        }
        DependenciesVisitor visitor = ExpressionVisitorFactory.getDependenciesVisitor(dependencies);
        expression.accept(visitor);
    }

    public static ArrayList<Table.LayoutLease> acquireLayoutLeases(ArrayList<Table> tables,
            ServerSession session) {
        return acquireLayoutLeases(tables, session, true);
    }

    public static ArrayList<Table.LayoutLease> acquireLayoutLeases(ArrayList<Table> tables,
            ServerSession session, boolean forWrite) {
        ArrayList<Table.LayoutLease> leases = tables == null ? null
                : new ArrayList<>(tables.size());
        if (tables != null) {
            int acquired = 0;
            try {
                for (int i = 0; i < tables.size(); i++) {
                    Table.LayoutLease lease = tables.get(i).acquireLayoutLease(session, forWrite);
                    leases.add(lease);
                    acquired++;
                }
            } catch (RuntimeException e) {
                for (int i = acquired - 1; i >= 0; i--) {
                    tables.get(i).releaseLayoutLease(leases.get(i));
                }
                throw e;
            }
        }
        return leases;
    }

    private static ArrayList<Table.LayoutLease> acquireLayoutLeases(ArrayList<Table> tables) {
        return acquireLayoutLeases(tables, null);
    }

    private static void releaseLayoutLeases(ArrayList<Table.LayoutLease> leases) {
        if (leases != null) {
            for (int i = leases.size() - 1; i >= 0; i--) {
                Table.LayoutLease lease = leases.get(i);
                if (lease != null) {
                    lease.getTable().releaseLayoutLease(lease);
                }
            }
        }
    }

    /**
     * Acquire layout leases for all tables of this statement (used by the
     * server packet path around prepare/recompile and yieldable creation).
     */
    public ArrayList<Table.LayoutLease> acquireExecutionLayoutLeases(ServerSession session) {
        return acquireLayoutLeases(getLayoutTables(), session, !isQuery());
    }

    public static void releaseExecutionLayoutLeases(ArrayList<Table.LayoutLease> leases) {
        releaseLayoutLeases(leases);
    }

    @Override
    public Future<Result> executeQuery(int maxRows, boolean scrollable, Value[] parameterValues) {
        // Hold the global layout prepare read lock across recompile,
        // yieldable creation (which pins its own table layout leases) and
        // command submission, so a DDL layout publish cannot slip into the
        // prepare -> execution gap.
        Table.lockLayoutPrepare();
        PreparedExecution<Result> prepared;
        try {
            StatementBase stmt = recompileIfRequired();
            prepared = stmt.prepareQueryExecution(maxRows, scrollable, parameterValues);
        } finally {
            Table.unlockLayoutPrepare();
        }
        // Submit/run only after releasing the prepare read lock: a DDL
        // statement executed synchronously below needs the write lock.
        return submitQueryExecution(prepared);
    }

    private static final class PreparedExecution<T> {
        final YieldableBase<T> yieldable;
        final AsyncCallback<T> ac;
        final Value[] parameterValues;

        PreparedExecution(YieldableBase<T> yieldable, AsyncCallback<T> ac,
                Value[] parameterValues) {
            this.yieldable = yieldable;
            this.ac = ac;
            this.parameterValues = parameterValues;
        }
    }

    private PreparedExecution<Result> prepareQueryExecution(int maxRows, boolean scrollable,
            Value[] parameterValues) {
        AsyncCallback<Result> ac = session.createCallback();
        YieldableBase<Result> yieldable = createYieldableQuery(maxRows, scrollable, ar -> {
            if (ar.isSucceeded()) {
                ac.setAsyncResult(ar.getResult());
            } else {
                ac.setAsyncResult(ar.getCause());
            }
        });
        return new PreparedExecution<>(yieldable, ac, parameterValues);
    }

    private Future<Result> submitQueryExecution(PreparedExecution<Result> prepared) {
        try {
            setYieldableCommand(prepared.yieldable, prepared.parameterValues, prepared.ac);
        } catch (RuntimeException e) {
            prepared.yieldable.releaseLayoutLeasesForUnlock();
            throw e;
        }
        return prepared.ac;
    }

    private void setYieldableCommand(YieldableBase<?> yieldable, Value[] parameterValues,
            AsyncCallback<?> ac) {
        YieldableCommand c = new YieldableCommand(-1, yieldable, -1);
        // 不能把参数值提前设置，因为批量操作时，如果提前设置了会覆盖前面的，只能等到执行YieldableCommand时设置
        if (parameterValues != null)
            c.setParameterValues(parameterValues);
        if (SchedulerThread.isScheduler()) {
            session.setYieldableCommand(c);
        } else {
            if (session.isSyncMode()) {
                int maxRetryCount = 3;
                while (true) {
                    c.run();
                    if (ac.getAsyncResult() != null)
                        return;
                    if (session.needYieldOrWait() || --maxRetryCount == 0) {
                        session.setYieldableCommand(c);
                        session.getScheduler().wakeUp();
                        return;
                    }
                }
            } else {
                session.getSessionInfo().submitTask(() -> session.setYieldableCommand(c));
                session.getScheduler().wakeUp();
            }
        }
    }

    @Override
    public Future<Integer> executeUpdate() {
        return executeUpdate(null);
    }

    @Override
    public Future<Integer> executeUpdate(Value[] parameterValues) {
        Table.lockLayoutPrepare();
        PreparedExecution<Integer> prepared;
        try {
            StatementBase stmt = recompileIfRequired();
            prepared = stmt.prepareUpdateExecution(parameterValues);
        } finally {
            Table.unlockLayoutPrepare();
        }
        return submitUpdateExecution(prepared);
    }

    private PreparedExecution<Integer> prepareUpdateExecution(Value[] parameterValues) {
        AsyncCallback<Integer> ac = session.createCallback();
        YieldableBase<Integer> yieldable = createYieldableUpdate(ar -> {
            if (ar.isSucceeded()) {
                ac.setAsyncResult(ar.getResult());
            } else {
                ac.setAsyncResult(ar.getCause());
            }
        });
        return new PreparedExecution<>(yieldable, ac, parameterValues);
    }

    private Future<Integer> submitUpdateExecution(PreparedExecution<Integer> prepared) {
        try {
            setYieldableCommand(prepared.yieldable, prepared.parameterValues, prepared.ac);
        } catch (RuntimeException e) {
            prepared.yieldable.releaseLayoutLeasesForUnlock();
            throw e;
        }
        return prepared.ac;
    }

    @Override
    public YieldableBase<Result> createYieldableQuery(int maxRows, boolean scrollable,
            AsyncResultHandler<Result> asyncHandler) {
        return new YieldableLocalQuery(this, maxRows, scrollable, asyncHandler);
    }

    public YieldableBase<Result> createYieldableQueryNoCache(int maxRows, boolean scrollable,
            AsyncResultHandler<Result> asyncHandler) {
        return createYieldableQuery(maxRows, scrollable, asyncHandler);
    }

    @Override
    public YieldableBase<Integer> createYieldableUpdate(AsyncResultHandler<Integer> asyncHandler) {
        return new YieldableLocalUpdate(this, asyncHandler);
    }

    public TableFilter getTableFilter() {
        return null;
    }

    @Override
    public String getTableName() {
        return getTableFilter() != null ? getTableFilter().getTable().getName() : null;
    }

    public boolean isShardingMode() {
        return false;
    }

    public YieldableBase<Result> createYieldableShardingQuery(int maxRows, boolean scrollable,
            AsyncResultHandler<Result> asyncHandler) {
        return null;
    }

    public YieldableBase<Integer> createYieldableShardingUpdate(
            AsyncResultHandler<Integer> asyncHandler) {
        return null;
    }

    public static PlanItem getDistributedBestPlanItem(ServerSession s, IndexCursor cursor, Table table) {
        return null;
    }
}
