/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.client.jdbc;

import java.io.InputStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.net.URL;
import java.sql.Array;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.NClob;
import java.sql.ParameterMetaData;
import java.sql.PreparedStatement;
import java.sql.Ref;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.RowId;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import com.lealone.client.ClientLobSnapshot;
import com.lealone.client.command.ClientPreparedSQLCommand;
import com.lealone.client.session.ClientSession;
import com.lealone.common.exceptions.DbException;
import com.lealone.common.trace.TraceObjectType;
import com.lealone.common.util.DateTimeUtils;
import com.lealone.common.util.IOUtils;
import com.lealone.common.util.Utils;
import com.lealone.db.DataHandler;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.async.Future;
import com.lealone.db.command.CommandParameter;
import com.lealone.db.command.SQLCommand;
import com.lealone.db.result.Result;
import com.lealone.db.session.Session;
import com.lealone.db.value.BlobBase;
import com.lealone.db.value.ClobBase;
import com.lealone.db.value.DataType;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueBoolean;
import com.lealone.db.value.ValueByte;
import com.lealone.db.value.ValueBytes;
import com.lealone.db.value.ValueDate;
import com.lealone.db.value.ValueDecimal;
import com.lealone.db.value.ValueDouble;
import com.lealone.db.value.ValueFloat;
import com.lealone.db.value.ValueInt;
import com.lealone.db.value.ValueLong;
import com.lealone.db.value.ValueNull;
import com.lealone.db.value.ValueShort;
import com.lealone.db.value.ValueString;
import com.lealone.db.value.ValueTime;
import com.lealone.db.value.ValueTimestamp;

/**
 * Represents a prepared statement.
 * 
 * @author H2 Group
 * @author zhh
 */
public class JdbcPreparedStatement extends JdbcStatement implements PreparedStatement {

    protected SQLCommand command;
    private ArrayList<Value[]> batchParameters;
    private ClientLobSnapshot.Snapshots batchLobSnapshots;
    private HashMap<String, Integer> cachedColumnLabelMap;

    private static final class ParameterSnapshot {
        final Value[] values;
        final ClientLobSnapshot.Snapshots snapshots;

        ParameterSnapshot(Value[] values, ClientLobSnapshot.Snapshots snapshots) {
            this.values = values;
            this.snapshots = snapshots;
        }

        void close() {
            snapshots.close();
        }
    }

    JdbcPreparedStatement(JdbcConnection conn, String sql, int id, int resultSetType,
            int resultSetConcurrency, boolean closedByResultSet, SQLCommand command) {
        super(conn, id, resultSetType, resultSetConcurrency, closedByResultSet);
        this.command = command;
        trace = conn.getTrace(TraceObjectType.PREPARED_STATEMENT, id);
    }

    @Override
    public void setFetchSize(int rows) throws SQLException {
        super.setFetchSize(rows);
        // 不能直接用rows，如果是0在调用父类的setFetchSize后会自动变成默认值
        command.setFetchSize(getFetchSize());
    }

    /**
     * Cache the column labels (looking up the column index can sometimes show
     * up on the performance profile).
     *
     * @param cachedColumnLabelMap the column map
     */
    void setCachedColumnLabelMap(HashMap<String, Integer> cachedColumnLabelMap) {
        this.cachedColumnLabelMap = cachedColumnLabelMap;
    }

    /**
     * Executes a query (select statement) and returns the result set. If
     * another result set exists for this statement, this will be closed (even
     * if this statement fails).
     *
     * @return the result set
     * @throws SQLException if this object is closed or invalid
     */
    @Override
    public ResultSet executeQuery() throws SQLException {
        return executeQueryInternal(false).get();
    }

    public Future<ResultSet> executeQueryAsync() {
        return executeQueryInternal(true).getFuture();
    }

    private JdbcFuture<ResultSet> executeQueryInternal(boolean async) {
        final ParameterSnapshot parameterSnapshot;
        try {
            // 在调用线程捕获参数快照，避免异步任务在调度线程上读可变的参数列表
            parameterSnapshot = snapshotParameters();
        } catch (Exception t) {
            closeOldResultSetAfterSnapshotFailure(t);
            return failedJdbcFuture(t);
        }
        JdbcFuture<ResultSet> jf = executeTask(async, ac -> {
            checkAndClose();
            SQLCommand cmd = getOpenCommand();
            int id = getNextTraceId(TraceObjectType.RESULT_SET);
            if (isDebugEnabled()) {
                debugCodeAssign(TraceObjectType.RESULT_SET, id,
                        async ? "executeQueryAsync()" : "executeQuery()");
            }
            setExecutingStatement(cmd);
            Future<Result> future;
            try {
                future = cmd.executeQuery(maxRows, isScrollable(), parameterSnapshot.values);
            } catch (Throwable t) {
                parameterSnapshot.close();
                setExecutingStatement(null);
                setAsyncResult(ac, t);
                return;
            }
            future.onComplete(ar -> {
                parameterSnapshot.close();
                setExecutingStatement(null);
                if (ar.isSucceeded()) {
                    Result r = ar.getResult();
                    JdbcResultSet resultSet = new JdbcResultSet(JdbcPreparedStatement.this, r, id,
                            cachedColumnLabelMap);
                    // resultSet.setCommand(command); //不能这样做，command是被重用的
                    JdbcPreparedStatement.this.setResultSet(resultSet);
                    ac.setAsyncResult(resultSet);
                } else {
                    setAsyncResult(ac, ar.getCause());
                }
            });
        });
        Future<ResultSet> future = jf.getFuture();
        if (future != null)
            future.onComplete(ar -> parameterSnapshot.close());
        else
            parameterSnapshot.close();
        return jf;
    }

    /**
     * Calling this method is not legal on a PreparedStatement.
     *
     * @param sql ignored
     * @throws SQLException Unsupported Feature
     */
    @Override
    public ResultSet executeQuery(String sql) throws SQLException {
        try {
            debugCodeCall("executeQuery", sql);
            throw DbException.get(ErrorCode.METHOD_NOT_ALLOWED_FOR_PREPARED_STATEMENT);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Executes a statement (insert, update, delete, create, drop)
     * and returns the update count.
     * If another result set exists for this statement, this will be closed
     * (even if this statement fails).
     *
     * If auto commit is on, this statement will be committed.
     * If the statement is a DDL statement (create, drop, alter) and does not
     * throw an exception, the current transaction (if any) is committed after
     * executing the statement.
     *
     * @return the update count (number of row affected by an insert, update or
     *         delete, or 0 if no rows or the statement was a create, drop,
     *         commit or rollback)
     * @throws SQLException if this object is closed or invalid
     */
    @Override
    public int executeUpdate() throws SQLException {
        debugCodeCall("executeUpdate");
        return executeUpdateInternal(false).get();
    }

    public Future<Integer> executeUpdateAsync() {
        debugCodeCall("executeUpdateAsync");
        return executeUpdateInternal(true).getFuture();
    }

    private JdbcFuture<Integer> executeUpdateInternal(boolean async) {
        final ParameterSnapshot parameterSnapshot;
        try {
            // 在调用线程捕获参数快照，避免异步任务在调度线程上读可变的参数列表
            parameterSnapshot = snapshotParameters();
        } catch (Exception t) {
            closeOldResultSetAfterSnapshotFailure(t);
            return failedJdbcFuture(t);
        }
        JdbcFuture<Integer> jf = executeTask(async,
                ac -> executeUpdateInternal(ac, parameterSnapshot));
        Future<Integer> future = jf.getFuture();
        if (future != null)
            future.onComplete(ar -> parameterSnapshot.close());
        else
            parameterSnapshot.close();
        return jf;
    }

    private JdbcFuture<Integer> executeUpdateInternal(Value[] parameterValues, boolean async) {
        return executeTask(async, ac -> executeUpdateInternal(ac, parameterValues, null));
    }

    private void executeUpdateInternal(AsyncCallback<Integer> ac, ParameterSnapshot parameterSnapshot)
            throws SQLException {
        executeUpdateInternal(ac, parameterSnapshot.values, parameterSnapshot);
    }

    private void executeUpdateInternal(AsyncCallback<Integer> ac, Value[] parameterValues,
            ParameterSnapshot parameterSnapshot) throws SQLException {
        checkAndClose();
        SQLCommand cmd = getOpenCommand();
        setExecutingStatement(cmd);
        Future<Integer> future;
        try {
            future = cmd.executeUpdate(parameterValues);
        } catch (Throwable t) {
            if (parameterSnapshot != null)
                parameterSnapshot.close();
            setExecutingStatement(null);
            setAsyncResult(ac, t);
            return;
        }
        future.onComplete(ar -> {
            if (parameterSnapshot != null)
                parameterSnapshot.close();
            setExecutingStatement(null);
            if (ar.isFailed()) {
                setAsyncResult(ac, ar.getCause());
            } else {
                ac.setAsyncResult(ar);
            }
        });
    }

    private <T> JdbcFuture<T> failedJdbcFuture(Throwable t) {
        return new JdbcFuture<>(Future.failedFuture(DbException.toSQLException(t)), this);
    }

    /**
     * Calling this method is not legal on a PreparedStatement.
     *
     * @param sql ignored
     * @throws SQLException Unsupported Feature
     */
    @Override
    public int executeUpdate(String sql) throws SQLException {
        try {
            debugCodeCall("executeUpdate", sql);
            throw DbException.get(ErrorCode.METHOD_NOT_ALLOWED_FOR_PREPARED_STATEMENT);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Calling this method is not legal on a PreparedStatement.
     *
     * @param sql ignored
     * @param autoGeneratedKeys ignored
     * @throws SQLException Unsupported Feature
     */
    @Override
    public int executeUpdate(String sql, int autoGeneratedKeys) throws SQLException {
        try {
            debugCode("executeUpdate(" + quote(sql) + ", " + autoGeneratedKeys + ");");
            throw DbException.get(ErrorCode.METHOD_NOT_ALLOWED_FOR_PREPARED_STATEMENT);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Calling this method is not legal on a PreparedStatement.
     *
     * @param sql ignored
     * @param columnIndexes ignored
     * @throws SQLException Unsupported Feature
     */
    @Override
    public int executeUpdate(String sql, int[] columnIndexes) throws SQLException {
        try {
            debugCode("executeUpdate(" + quote(sql) + ", " + quoteIntArray(columnIndexes) + ");");
            throw DbException.get(ErrorCode.METHOD_NOT_ALLOWED_FOR_PREPARED_STATEMENT);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Calling this method is not legal on a PreparedStatement.
     *
     * @param sql ignored
     * @param columnNames ignored
     * @throws SQLException Unsupported Feature
     */
    @Override
    public int executeUpdate(String sql, String[] columnNames) throws SQLException {
        try {
            debugCode("executeUpdate(" + quote(sql) + ", " + quoteArray(columnNames) + ");");
            throw DbException.get(ErrorCode.METHOD_NOT_ALLOWED_FOR_PREPARED_STATEMENT);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Executes an arbitrary statement. If another result set exists for this
     * statement, this will be closed (even if this statement fails). If auto
     * commit is on, and the statement is not a select, this statement will be
     * committed.
     *
     * @return true if a result set is available, false if not
     * @throws SQLException if this object is closed or invalid
     */
    @Override
    public boolean execute() throws SQLException {
        if (isDebugEnabled()) {
            debugCodeCall("execute");
        }
        try {
            return executeInternal(false).get().booleanValue();
        } catch (Exception e) {
            throw DbException.toSQLException(e);
        }
    }

    public Future<Boolean> executeAsync() {
        if (isDebugEnabled()) {
            debugCodeCall("executeAsync");
        }
        return executeInternal(true);
    }

    private Future<Boolean> executeInternal(boolean async) {
        final ParameterSnapshot parameterSnapshot;
        try {
            // 在调用线程捕获参数快照，避免异步任务在调度线程上读可变的参数列表
            parameterSnapshot = snapshotParameters();
        } catch (Exception t) {
            closeOldResultSetAfterSnapshotFailure(t);
            return this.<Boolean> failedJdbcFuture(t).getFuture();
        }
        JdbcFuture<Boolean> jf = executeTask(async, ac -> {
            checkAndClose();
            executeInternal(ac, getOpenCommand(), true, parameterSnapshot.values,
                    parameterSnapshot::close);
        });
        Future<Boolean> future = jf.getFuture();
        if (future != null)
            future.onComplete(ar -> parameterSnapshot.close());
        else
            parameterSnapshot.close();
        return jf.getFuture();
    }

    /**
     * Calling this method is not legal on a PreparedStatement.
     *
     * @param sql ignored
     * @throws SQLException Unsupported Feature
     */
    @Override
    public boolean execute(String sql) throws SQLException {
        try {
            debugCodeCall("execute", sql);
            throw DbException.get(ErrorCode.METHOD_NOT_ALLOWED_FOR_PREPARED_STATEMENT);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Calling this method is not legal on a PreparedStatement.
     *
     * @param sql ignored
     * @param autoGeneratedKeys ignored
     * @throws SQLException Unsupported Feature
     */
    @Override
    public boolean execute(String sql, int autoGeneratedKeys) throws SQLException {
        try {
            debugCode("execute(" + quote(sql) + ", " + autoGeneratedKeys + ");");
            throw DbException.get(ErrorCode.METHOD_NOT_ALLOWED_FOR_PREPARED_STATEMENT);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Calling this method is not legal on a PreparedStatement.
     *
     * @param sql ignored
     * @param columnIndexes ignored
     * @throws SQLException Unsupported Feature
     */
    @Override
    public boolean execute(String sql, int[] columnIndexes) throws SQLException {
        try {
            debugCode("execute(" + quote(sql) + ", " + quoteIntArray(columnIndexes) + ");");
            throw DbException.get(ErrorCode.METHOD_NOT_ALLOWED_FOR_PREPARED_STATEMENT);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Calling this method is not legal on a PreparedStatement.
     *
     * @param sql ignored
     * @param columnNames ignored
     * @throws SQLException Unsupported Feature
     */
    @Override
    public boolean execute(String sql, String[] columnNames) throws SQLException {
        try {
            debugCode("execute(" + quote(sql) + ", " + quoteArray(columnNames) + ");");
            throw DbException.get(ErrorCode.METHOD_NOT_ALLOWED_FOR_PREPARED_STATEMENT);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Executes the batch.
     * If one of the batched statements fails, this database will continue.
     *
     * @return the array of update counts
     */
    @Override
    public int[] executeBatch() throws SQLException {
        final ClientLobSnapshot.Snapshots snapshotOwner = batchLobSnapshots;
        try {
            return this.<int[]> executeTask(false, ac -> {
                debugCodeCall("executeBatch");
                try {
                    checkAndClose();
                    if (batchParameters == null || batchParameters.isEmpty()) {
                        batchParameters = null;
                        batchLobSnapshots = null;
                        if (snapshotOwner != null)
                            snapshotOwner.close();
                        ac.setAsyncResult(new int[0]);
                        return;
                    }
                    SQLCommand cmd = getOpenCommand();
                    final ArrayList<Value[]> parameters = batchParameters;
                    if (cmd instanceof ClientPreparedSQLCommand) {
                        batchParameters = null;
                        batchLobSnapshots = null;
                        setExecutingStatement(cmd);
                        Future<int[]> batchFuture = ((ClientPreparedSQLCommand) cmd)
                                .executeBatchPreparedSQLCommands(parameters);
                        batchFuture.onComplete(ar -> {
                            // 快照必须在真实 encode 完成后才关闭；send 返回的 future
                            // 完成时 encode 已经结束（或任务已被取消）。
                            if (snapshotOwner != null)
                                snapshotOwner.close();
                            setExecutingStatement(null);
                            ac.setAsyncResult(ar);
                        });
                    } else {
                        executeBatch(ac, parameters.size());
                        batchParameters = null;
                        batchLobSnapshots = null;
                    }
                } catch (Throwable t) {
                    batchParameters = null;
                    batchLobSnapshots = null;
                    if (snapshotOwner != null)
                        snapshotOwner.close();
                    setAsyncResult(ac, t);
                }
            }).get();
        } finally {
            if (snapshotOwner != null)
                snapshotOwner.close();
            if (batchLobSnapshots == snapshotOwner) {
                batchParameters = null;
                batchLobSnapshots = null;
            }
        }
    }

    @Override
    public Future<Boolean> executeAsync(String sql) {
        debugCodeCall("executeAsync", sql);
        return Future.failedFuture(DbException.get(ErrorCode.METHOD_NOT_ALLOWED_FOR_PREPARED_STATEMENT));
    }

    @Override
    protected Future<Integer> executeBatchUpdateAsync(int index) {
        Value[] parameterValues = batchParameters.get(index);
        return executeUpdateInternal(parameterValues, false).getFuture();
    }

    /**
     * Adds the current settings to the batch.
     */
    @Override
    public void addBatch() throws SQLException {
        try {
            debugCodeCall("addBatch");
            checkClosed();
            if (batchParameters == null)
                batchParameters = Utils.newSmallArrayList();
            if (batchLobSnapshots == null)
                batchLobSnapshots = new ClientLobSnapshot.Snapshots();
            batchParameters.add(toValues(getOpenCommand(), batchLobSnapshots));
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    private ParameterSnapshot snapshotParameters() {
        checkClosed();
        SQLCommand cmd = getOpenCommand();
        List<? extends CommandParameter> parameters = cmd.getParameters();
        int size = parameters.size();
        Value[] set = new Value[size];
        for (int i = 0; i < size; i++) {
            CommandParameter param = parameters.get(i);
            param.checkSet();
            set[i] = param.getValue();
        }
        // 参数快照会给异步任务稍后使用；如果调用方随后替换/清空参数，原LOB会被close删除临时文件。
        ClientLobSnapshot.Snapshots snapshots = new ClientLobSnapshot.Snapshots();
        try {
            Value[] values = snapshots.snapshotValues(set, getDataHandler());
            return new ParameterSnapshot(values, snapshots);
        } catch (RuntimeException e) {
            snapshots.close();
            throw e;
        } catch (Error e) {
            snapshots.close();
            throw e;
        }
    }

    private void closeOldResultSetAfterSnapshotFailure(Throwable t) {
        // Capture the exact old result set and its generation before scheduling
        // anything: a late queued task must never close a newer result set.
        final ResultSetSnapshot snapshot = captureResultSetSnapshot();
        Throwable closeError = null;
        AtomicBoolean taskRan = new AtomicBoolean(false);
        boolean fallback = true;
        Session s = session;
        if (s != null && conn != null && conn.isCurrentSession(s)
                && !JdbcConnection.isSessionUnavailable(s)) {
            try {
                AsyncCallback<Void> ac = s.createCallback(false);
                if (ac != null) {
                    s.execute(false, ac, () -> {
                        taskRan.set(true);
                        try {
                            closeResultSetIfCurrent(snapshot);
                            ac.setAsyncResult((Void) null);
                        } catch (Throwable e) {
                            ac.setAsyncResult(e);
                        }
                    });
                    // execute() may fail before submitting/running the task and
                    // complete ac with the failure; wait boundedly either way.
                    try {
                        ac.get(ClientSession.SCHEDULER_TASK_TIMEOUT_MS);
                        fallback = !taskRan.get();
                    } catch (Throwable e) {
                        closeError = appendCloseError(closeError, e);
                        fallback = !taskRan.get();
                    }
                }
            } catch (Throwable e) {
                fallback = !taskRan.get();
                closeError = appendCloseError(closeError, e);
            }
        }
        if (fallback) {
            try {
                // Embedded sessions close result sets purely locally. For a
                // remote session the fallback runs on the caller thread, so
                // only detach local state and never send a ResultClose packet
                // from the wrong thread; any still-queued task will observe
                // the bumped generation and become a no-op.
                if (s != null && s.isServer()) {
                    closeResultSetIfCurrent(snapshot);
                } else {
                    closeResultSetLocallyIfCurrent(snapshot);
                }
            } catch (Throwable e) {
                closeError = appendCloseError(closeError, e);
            }
        }
        if (closeError != null && closeError != t)
            t.addSuppressed(closeError);
    }

    private static Throwable appendCloseError(Throwable error, Throwable e) {
        if (error == null)
            return e;
        if (error != e)
            error.addSuppressed(e);
        return error;
    }

    private DataHandler getDataHandler() {
        Session s = session;
        return s == null ? null : s.getDataHandler();
    }

    private Value[] toValues(SQLCommand cmd, ClientLobSnapshot.Snapshots snapshots) {
        List<? extends CommandParameter> parameters = cmd.getParameters();
        int size = parameters.size();
        Value[] set = new Value[size];
        for (int i = 0; i < size; i++) {
            CommandParameter param = parameters.get(i);
            set[i] = param.getValue();
        }
        return snapshots.snapshotValues(set, getDataHandler());
    }

    private SQLCommand getOpenCommand() {
        SQLCommand cmd = command;
        if (cmd == null) {
            throw DbException.get(ErrorCode.OBJECT_CLOSED);
        }
        return cmd;
    }

    /**
     * Calling this method is not legal on a PreparedStatement.
     *
     * @param sql ignored
     * @throws SQLException Unsupported Feature
     */
    @Override
    public void addBatch(String sql) throws SQLException {
        try {
            debugCodeCall("addBatch", sql);
            throw DbException.get(ErrorCode.METHOD_NOT_ALLOWED_FOR_PREPARED_STATEMENT);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Clears the batch.
     */
    @Override
    public void clearBatch() throws SQLException {
        try {
            debugCodeCall("clearBatch");
            checkClosed();
        } catch (Exception e) {
            throw logAndConvert(e);
        } finally {
            batchParameters = null;
            closeBatchSnapshots();
        }
    }

    /**
     * Clears all parameters.
     *
     * @throws SQLException if this object is closed or invalid
     */
    @Override
    public void clearParameters() throws SQLException {
        try {
            debugCodeCall("clearParameters");
            checkClosed();
            List<? extends CommandParameter> parameters = getOpenCommand().getParameters();
            for (int i = 0, size = parameters.size(); i < size; i++) {
                CommandParameter param = parameters.get(i);
                // can only delete old temp files if they are not in the batch
                param.setValue(null, batchParameters == null);
            }
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Closes this statement.
     * All result sets that where created by this statement
     * become invalid after calling this method.
     */
    @Override
    public void close() throws SQLException {
        if (command == null && conn == null)
            return;
        SQLException failure = null;
        try {
            Session s = session;
            if (s != null && conn != null && conn.isCurrentSession(s)
                    && !JdbcConnection.isSessionUnavailable(s)) {
                long timeoutMs = conn.getCloseWaitTimeoutMs();
                if (timeoutMs > 0) {
                    try {
                        JdbcFuture<Boolean> future = this.<Boolean> executeCloseTask(false, ac -> {
                            Throwable closeError = null;
                            try {
                                closeResourcesLocal();
                            } catch (Throwable t) {
                                closeError = t;
                            }
                            if (closeError != null) {
                                setAsyncResult(ac, closeError);
                            } else {
                                ac.setAsyncResult(true);
                            }
                        });
                        future.getFuture().get(timeoutMs);
                    } catch (Throwable e) {
                        failure = toSQLException(e);
                    }
                }
            }
        } finally {
            // Ensure local resources (batch snapshot temp files, reusable command
            // parameters) are released even if the session is closed/quarantined
            // and the scheduler task could not run.
            try {
                Session s = session;
                if (s != null && s.isServer()) {
                    // Embedded/local sessions have no remote protocol stream, so
                    // normal close stays on the caller thread exactly as before.
                    closeResourcesLocal();
                } else {
                    // Timeout/stale/expired-deadline fallback for a remote session
                    // runs on the caller thread: only detach local state and never
                    // send ResultClose/PreparedStatementClose into the shared
                    // connection's protocol output stream.
                    closeResourcesLocalOnly();
                }
            } catch (Throwable el) {
                SQLException se = toSQLException(el);
                if (failure == null) {
                    failure = se;
                } else if (failure != se) {
                    failure.addSuppressed(se);
                }
            }
        }
        if (failure != null)
            throw failure;
    }

    private SQLException toSQLException(Throwable t) {
        if (t instanceof SQLException)
            return (SQLException) t;
        if (t instanceof Exception)
            return logAndConvert((Exception) t);
        return DbException.toSQLException(t);
    }

    private void closeResourcesLocal() throws SQLException {
        closeResources(true);
    }

    private void closeResourcesLocalOnly() throws SQLException {
        closeResources(false);
    }

    private void closeResources(boolean normal) throws SQLException {
        SQLException closeError = null;
        try {
            setExecutingStatement(null);
        } catch (Throwable t) {
            closeError = toSQLException(t);
        }
        try {
            if (normal)
                super.close();
            else
                super.closeLocalOnly();
        } catch (SQLException e) {
            if (closeError == null) {
                closeError = e;
            } else if (closeError != e) {
                closeError.addSuppressed(e);
            }
        } catch (Throwable t) {
            SQLException se = toSQLException(t);
            if (closeError == null) {
                closeError = se;
            } else {
                closeError.addSuppressed(se);
            }
        }
        batchParameters = null;
        closeBatchSnapshots();
        SQLCommand cmd;
        synchronized (this) {
            cmd = command;
            command = null;
        }
        if (cmd != null) {
            try {
                if (normal)
                    cmd.close();
                else
                    closeCommandLocalOnly(cmd);
            } catch (Throwable t) {
                SQLException se = toSQLException(t);
                if (closeError == null) {
                    closeError = se;
                } else if (closeError != se) {
                    closeError.addSuppressed(se);
                }
            }
        }
        if (closeError != null)
            throw closeError;
    }

    private static void closeCommandLocalOnly(SQLCommand cmd) {
        if (cmd instanceof ClientPreparedSQLCommand)
            ((ClientPreparedSQLCommand) cmd).closeLocalOnly();
        else
            cmd.close();
    }

    private void closeBatchSnapshots() {
        ClientLobSnapshot.Snapshots snapshots;
        synchronized (this) {
            snapshots = batchLobSnapshots;
            batchLobSnapshots = null;
        }
        if (snapshots != null)
            snapshots.close();
    }

    // =============================================================

    /**
     * Sets a parameter to null.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param sqlType the data type (Types.x)
     * @throws SQLException if this object is closed
     */
    @Override
    public void setNull(int parameterIndex, int sqlType) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setNull(" + parameterIndex + ", " + sqlType + ");");
            }
            setParameter(parameterIndex, ValueNull.INSTANCE);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @throws SQLException if this object is closed
     */
    @Override
    public void setInt(int parameterIndex, int x) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setInt(" + parameterIndex + ", " + x + ");");
            }
            setParameter(parameterIndex, ValueInt.get(x));
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @throws SQLException if this object is closed
     */
    @Override
    public void setString(int parameterIndex, String x) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setString(" + parameterIndex + ", " + quote(x) + ");");
            }
            Value v = x == null ? ValueNull.INSTANCE : ValueString.get(x);
            setParameter(parameterIndex, v);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @throws SQLException if this object is closed
     */
    @Override
    public void setBigDecimal(int parameterIndex, BigDecimal x) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setBigDecimal(" + parameterIndex + ", " + quoteBigDecimal(x) + ");");
            }
            Value v = x == null ? ValueNull.INSTANCE : ValueDecimal.get(x);
            setParameter(parameterIndex, v);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @throws SQLException if this object is closed
     */
    @Override
    public void setDate(int parameterIndex, java.sql.Date x) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setDate(" + parameterIndex + ", " + quoteDate(x) + ");");
            }
            Value v = x == null ? ValueNull.INSTANCE : ValueDate.get(x);
            setParameter(parameterIndex, v);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @throws SQLException if this object is closed
     */
    @Override
    public void setTime(int parameterIndex, java.sql.Time x) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setTime(" + parameterIndex + ", " + quoteTime(x) + ");");
            }
            Value v = x == null ? ValueNull.INSTANCE : ValueTime.get(x);
            setParameter(parameterIndex, v);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @throws SQLException if this object is closed
     */
    @Override
    public void setTimestamp(int parameterIndex, java.sql.Timestamp x) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setTimestamp(" + parameterIndex + ", " + quoteTimestamp(x) + ");");
            }
            Value v = x == null ? ValueNull.INSTANCE : ValueTimestamp.get(x);
            setParameter(parameterIndex, v);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter.
     * Objects of unknown classes are serialized (on the client side).
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @throws SQLException if this object is closed
     */
    @Override
    public void setObject(int parameterIndex, Object x) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setObject(" + parameterIndex + ", x);");
            }
            if (x == null) {
                // throw Errors.getInvalidValueException("null", "x");
                setParameter(parameterIndex, ValueNull.INSTANCE);
            } else {
                setParameter(parameterIndex, DataType.convertToValue(session, x, Value.UNKNOWN));
            }
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter. The object is converted, if required, to
     * the specified data type before sending to the database.
     * Objects of unknown classes are serialized (on the client side).
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value, null is allowed
     * @param targetSqlType the type as defined in java.sql.Types
     * @throws SQLException if this object is closed
     */
    @Override
    public void setObject(int parameterIndex, Object x, int targetSqlType) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setObject(" + parameterIndex + ", x, " + targetSqlType + ");");
            }
            int type = DataType.convertSQLTypeToValueType(targetSqlType);
            if (x == null) {
                setParameter(parameterIndex, ValueNull.INSTANCE);
            } else {
                Value v = DataType.convertToValue(session, x, type);
                setParameter(parameterIndex, v.convertTo(type));
            }
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter. The object is converted, if required, to
     * the specified data type before sending to the database.
     * Objects of unknown classes are serialized (on the client side).
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value, null is allowed
     * @param targetSqlType the type as defined in java.sql.Types
     * @param scale is ignored
     * @throws SQLException if this object is closed
     */
    @Override
    public void setObject(int parameterIndex, Object x, int targetSqlType, int scale)
            throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setObject(" + parameterIndex + ", x, " + targetSqlType + ", " + scale + ");");
            }
            setObject(parameterIndex, x, targetSqlType);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @throws SQLException if this object is closed
     */
    @Override
    public void setBoolean(int parameterIndex, boolean x) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setBoolean(" + parameterIndex + ", " + x + ");");
            }
            setParameter(parameterIndex, ValueBoolean.get(x));
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @throws SQLException if this object is closed
     */
    @Override
    public void setByte(int parameterIndex, byte x) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setByte(" + parameterIndex + ", " + x + ");");
            }
            setParameter(parameterIndex, ValueByte.get(x));
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @throws SQLException if this object is closed
     */
    @Override
    public void setShort(int parameterIndex, short x) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setShort(" + parameterIndex + ", (short) " + x + ");");
            }
            setParameter(parameterIndex, ValueShort.get(x));
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @throws SQLException if this object is closed
     */
    @Override
    public void setLong(int parameterIndex, long x) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setLong(" + parameterIndex + ", " + x + "L);");
            }
            setParameter(parameterIndex, ValueLong.get(x));
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @throws SQLException if this object is closed
     */
    @Override
    public void setFloat(int parameterIndex, float x) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setFloat(" + parameterIndex + ", " + x + "f);");
            }
            setParameter(parameterIndex, ValueFloat.get(x));
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @throws SQLException if this object is closed
     */
    @Override
    public void setDouble(int parameterIndex, double x) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setDouble(" + parameterIndex + ", " + x + "d);");
            }
            setParameter(parameterIndex, ValueDouble.get(x));
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * [Not supported] Sets the value of a column as a reference.
     */
    @Override
    public void setRef(int parameterIndex, Ref x) throws SQLException {
        throw unsupported("ref");
    }

    /**
     * Sets the date using a specified time zone. The value will be converted to
     * the local time zone.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @param calendar the calendar
     * @throws SQLException if this object is closed
     */
    @Override
    public void setDate(int parameterIndex, java.sql.Date x, Calendar calendar) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setDate(" + parameterIndex + ", " + quoteDate(x) + ", calendar);");
            }
            if (x == null) {
                setParameter(parameterIndex, ValueNull.INSTANCE);
            } else {
                setParameter(parameterIndex, DateTimeUtils.convertDate(x, calendar));
            }
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the time using a specified time zone. The value will be converted to
     * the local time zone.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @param calendar the calendar
     * @throws SQLException if this object is closed
     */
    @Override
    public void setTime(int parameterIndex, java.sql.Time x, Calendar calendar) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setTime(" + parameterIndex + ", " + quoteTime(x) + ", calendar);");
            }
            if (x == null) {
                setParameter(parameterIndex, ValueNull.INSTANCE);
            } else {
                setParameter(parameterIndex, DateTimeUtils.convertTime(x, calendar));
            }
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the timestamp using a specified time zone. The value will be
     * converted to the local time zone.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @param calendar the calendar
     * @throws SQLException if this object is closed
     */
    @Override
    public void setTimestamp(int parameterIndex, java.sql.Timestamp x, Calendar calendar)
            throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setTimestamp(" + parameterIndex + ", " + quoteTimestamp(x) + ", calendar);");
            }
            if (x == null) {
                setParameter(parameterIndex, ValueNull.INSTANCE);
            } else {
                setParameter(parameterIndex, DateTimeUtils.convertTimestamp(x, calendar));
            }
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * [Not supported] This feature is deprecated and not supported.
     *
     * @deprecated since JDBC 2.0, use setCharacterStream
     */
    @Deprecated
    @Override
    public void setUnicodeStream(int parameterIndex, InputStream x, int length) throws SQLException {
        throw unsupported("unicodeStream");
    }

    /**
     * Sets a parameter to null.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param sqlType the data type (Types.x)
     * @param typeName this parameter is ignored
     * @throws SQLException if this object is closed
     */
    @Override
    public void setNull(int parameterIndex, int sqlType, String typeName) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setNull(" + parameterIndex + ", " + sqlType + ", " + quote(typeName) + ");");
            }
            setNull(parameterIndex, sqlType);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter as a Blob.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @throws SQLException if this object is closed
     */
    @Override
    public void setBlob(int parameterIndex, Blob x) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setBlob(" + parameterIndex + ", x);");
            }
            checkClosed();
            Value v;
            if (x == null) {
                v = ValueNull.INSTANCE;
            } else if (x instanceof BlobBase) {
                v = ((BlobBase) x).getValue();
            } else {
                v = conn.createBlob(x.getBinaryStream(), -1);
            }
            setParameter(parameterIndex, v);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter as a Blob.
     * This method does not close the stream.
     * The stream may be closed after executing the statement.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @throws SQLException if this object is closed
     */
    @Override
    public void setBlob(int parameterIndex, InputStream x) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setBlob(" + parameterIndex + ", x);");
            }
            checkClosed();
            Value v = conn.createBlob(x, -1);
            setParameter(parameterIndex, v);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter as a Clob.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @throws SQLException if this object is closed
     */
    @Override
    public void setClob(int parameterIndex, Clob x) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setClob(" + parameterIndex + ", x);");
            }
            checkClosed();
            Value v;
            if (x == null) {
                v = ValueNull.INSTANCE;
            } else if (x instanceof ClobBase) {
                v = ((ClobBase) x).getValue();
            } else {
                v = conn.createClob(x.getCharacterStream(), -1);
            }
            setParameter(parameterIndex, v);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter as a Clob.
     * This method does not close the reader.
     * The reader may be closed after executing the statement.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @throws SQLException if this object is closed
     */
    @Override
    public void setClob(int parameterIndex, Reader x) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setClob(" + parameterIndex + ", x);");
            }
            checkClosed();
            Value v;
            if (x == null) {
                v = ValueNull.INSTANCE;
            } else {
                v = conn.createClob(x, -1);
            }
            setParameter(parameterIndex, v);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * [Not supported] Sets the value of a parameter as a Array.
     */
    @Override
    public void setArray(int parameterIndex, Array x) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setArray(" + parameterIndex + ", x);");
            }
            checkClosed();
            Value v;
            if (x == null) {
                v = ValueNull.INSTANCE;
            } else {
                v = DataType.convertToValue(session, x, Value.ARRAY);
            }
            setParameter(parameterIndex, v);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter as a byte array.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @throws SQLException if this object is closed
     */
    @Override
    public void setBytes(int parameterIndex, byte[] x) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setBytes(" + parameterIndex + ", " + quoteBytes(x) + ");");
            }
            Value v = x == null ? ValueNull.INSTANCE : ValueBytes.get(x);
            setParameter(parameterIndex, v);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter as an input stream.
     * This method does not close the stream.
     * The stream may be closed after executing the statement.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @param length the maximum number of bytes
     * @throws SQLException if this object is closed
     */
    @Override
    public void setBinaryStream(int parameterIndex, InputStream x, long length) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setBinaryStream(" + parameterIndex + ", x, " + length + "L);");
            }
            checkClosed();
            Value v = conn.createBlob(x, length);
            setParameter(parameterIndex, v);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter as an input stream.
     * This method does not close the stream.
     * The stream may be closed after executing the statement.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @param length the maximum number of bytes
     * @throws SQLException if this object is closed
     */
    @Override
    public void setBinaryStream(int parameterIndex, InputStream x, int length) throws SQLException {
        setBinaryStream(parameterIndex, x, (long) length);
    }

    /**
     * Sets the value of a parameter as an input stream.
     * This method does not close the stream.
     * The stream may be closed after executing the statement.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @throws SQLException if this object is closed
     */
    @Override
    public void setBinaryStream(int parameterIndex, InputStream x) throws SQLException {
        setBinaryStream(parameterIndex, x, -1);
    }

    /**
     * Sets the value of a parameter as an ASCII stream.
     * This method does not close the stream.
     * The stream may be closed after executing the statement.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @param length the maximum number of bytes
     * @throws SQLException if this object is closed
     */
    @Override
    public void setAsciiStream(int parameterIndex, InputStream x, int length) throws SQLException {
        setAsciiStream(parameterIndex, x, (long) length);
    }

    /**
     * Sets the value of a parameter as an ASCII stream.
     * This method does not close the stream.
     * The stream may be closed after executing the statement.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @param length the maximum number of bytes
     * @throws SQLException if this object is closed
     */
    @Override
    public void setAsciiStream(int parameterIndex, InputStream x, long length) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setAsciiStream(" + parameterIndex + ", x, " + length + "L);");
            }
            checkClosed();
            Value v = conn.createClob(IOUtils.getAsciiReader(x), length);
            setParameter(parameterIndex, v);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter as an ASCII stream.
     * This method does not close the stream.
     * The stream may be closed after executing the statement.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @throws SQLException if this object is closed
     */
    @Override
    public void setAsciiStream(int parameterIndex, InputStream x) throws SQLException {
        setAsciiStream(parameterIndex, x, -1);
    }

    /**
     * Sets the value of a parameter as a character stream.
     * This method does not close the reader.
     * The reader may be closed after executing the statement.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @param length the maximum number of characters
     * @throws SQLException if this object is closed
     */
    @Override
    public void setCharacterStream(int parameterIndex, Reader x, int length) throws SQLException {
        setCharacterStream(parameterIndex, x, (long) length);
    }

    /**
     * Sets the value of a parameter as a character stream.
     * This method does not close the reader.
     * The reader may be closed after executing the statement.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @throws SQLException if this object is closed
     */
    @Override
    public void setCharacterStream(int parameterIndex, Reader x) throws SQLException {
        setCharacterStream(parameterIndex, x, -1);
    }

    /**
     * Sets the value of a parameter as a character stream.
     * This method does not close the reader.
     * The reader may be closed after executing the statement.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @param length the maximum number of characters
     * @throws SQLException if this object is closed
     */
    @Override
    public void setCharacterStream(int parameterIndex, Reader x, long length) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setCharacterStream(" + parameterIndex + ", x, " + length + "L);");
            }
            checkClosed();
            Value v = conn.createClob(x, length);
            setParameter(parameterIndex, v);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * [Not supported]
     */
    @Override
    public void setURL(int parameterIndex, URL x) throws SQLException {
        throw unsupported("url");
    }

    /**
     * Gets the result set metadata of the query returned when the statement is
     * executed. If this is not a query, this method returns null.
     *
     * @return the meta data or null if this is not a query
     * @throws SQLException if this object is closed
     */
    @Override
    public ResultSetMetaData getMetaData() throws SQLException {
        debugCodeCall("getMetaData");
        return this.<ResultSetMetaData> executeTask(false, ac -> {
            checkClosed();
            SQLCommand cmd = getOpenCommand();
            cmd.getMetaData().onComplete(ar -> {
                if (ar.isFailed()) {
                    setAsyncResult(ac, ar.getCause());
                    return;
                }
                Result result = ar.getResult();
                if (result == null) {
                    ac.setAsyncResult((ResultSetMetaData) null);
                    return;
                }
                int id = getNextTraceId(TraceObjectType.RESULT_SET_META_DATA);
                if (isDebugEnabled()) {
                    debugCodeAssign(TraceObjectType.RESULT_SET_META_DATA, id, "getMetaData()");
                }
                try {
                    String catalog = conn.getCatalog();
                    ac.setAsyncResult(new JdbcResultSetMetaData(conn, catalog, this, null, result, id));
                } catch (Exception e) {
                    setAsyncResult(ac, e);
                }
            });
        }).get();
    }

    /**
     * Get the parameter meta data of this prepared statement.
     *
     * @return the meta data
     */
    @Override
    public ParameterMetaData getParameterMetaData() throws SQLException {
        try {
            int id = getNextTraceId(TraceObjectType.PARAMETER_META_DATA);
            if (isDebugEnabled()) {
                debugCodeAssign(TraceObjectType.PARAMETER_META_DATA, id, "getParameterMetaData()");
            }
            checkClosed();
            JdbcParameterMetaData meta = new JdbcParameterMetaData(this, getOpenCommand(), id);
            return meta;
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    // =============================================================

    private void setParameter(int parameterIndex, Value value) {
        checkClosed();
        parameterIndex--;
        List<? extends CommandParameter> parameters = getOpenCommand().getParameters();
        if (parameterIndex < 0 || parameterIndex >= parameters.size()) {
            throw DbException.getInvalidValueException("parameterIndex", parameterIndex + 1);
        }
        CommandParameter param = parameters.get(parameterIndex);
        // can only delete old temp files if they are not in the batch
        param.setValue(value, batchParameters == null);
    }

    /**
     * [Not supported] Sets the value of a parameter as a row id.
     */
    // ## Java 1.6 ##
    @Override
    public void setRowId(int parameterIndex, RowId x) throws SQLException {
        throw unsupported("rowId");
    }

    /**
     * Sets the value of a parameter.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @throws SQLException if this object is closed
     */
    @Override
    public void setNString(int parameterIndex, String x) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setNString(" + parameterIndex + ", " + quote(x) + ");");
            }
            Value v = x == null ? ValueNull.INSTANCE : ValueString.get(x);
            setParameter(parameterIndex, v);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter as a character stream.
     * This method does not close the reader.
     * The reader may be closed after executing the statement.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @param length the maximum number of characters
     * @throws SQLException if this object is closed
     */
    @Override
    public void setNCharacterStream(int parameterIndex, Reader x, long length) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setNCharacterStream(" + parameterIndex + ", x, " + length + "L);");
            }
            checkClosed();
            Value v = conn.createClob(x, length);
            setParameter(parameterIndex, v);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter as a character stream.
     * This method does not close the reader.
     * The reader may be closed after executing the statement.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @throws SQLException if this object is closed
     */
    @Override
    public void setNCharacterStream(int parameterIndex, Reader x) throws SQLException {
        setNCharacterStream(parameterIndex, x, -1);
    }

    /**
     * Sets the value of a parameter as a Clob.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @throws SQLException if this object is closed
     */
    // ## Java 1.6 ##
    @Override
    public void setNClob(int parameterIndex, NClob x) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setNClob(" + parameterIndex + ", x);");
            }
            checkClosed();
            Value v;
            if (x == null) {
                v = ValueNull.INSTANCE;
            } else if (x instanceof ClobBase) {
                v = ((ClobBase) x).getValue();
            } else {
                v = conn.createClob(x.getCharacterStream(), -1);
            }
            setParameter(parameterIndex, v);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter as a Clob.
     * This method does not close the reader.
     * The reader may be closed after executing the statement.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @throws SQLException if this object is closed
     */
    @Override
    public void setNClob(int parameterIndex, Reader x) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setNClob(" + parameterIndex + ", x);");
            }
            checkClosed();
            Value v = conn.createClob(x, -1);
            setParameter(parameterIndex, v);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter as a Clob.
     * This method does not close the reader.
     * The reader may be closed after executing the statement.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @param length the maximum number of characters
     * @throws SQLException if this object is closed
     */
    @Override
    public void setClob(int parameterIndex, Reader x, long length) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setClob(" + parameterIndex + ", x, " + length + "L);");
            }
            checkClosed();
            Value v = conn.createClob(x, length);
            setParameter(parameterIndex, v);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter as a Blob.
     * This method does not close the stream.
     * The stream may be closed after executing the statement.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @param length the maximum number of bytes
     * @throws SQLException if this object is closed
     */
    @Override
    public void setBlob(int parameterIndex, InputStream x, long length) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setBlob(" + parameterIndex + ", x, " + length + "L);");
            }
            checkClosed();
            Value v = conn.createBlob(x, length);
            setParameter(parameterIndex, v);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * Sets the value of a parameter as a Clob.
     * This method does not close the reader.
     * The reader may be closed after executing the statement.
     *
     * @param parameterIndex the parameter index (1, 2, ...)
     * @param x the value
     * @param length the maximum number of characters
     * @throws SQLException if this object is closed
     */
    @Override
    public void setNClob(int parameterIndex, Reader x, long length) throws SQLException {
        try {
            if (isDebugEnabled()) {
                debugCode("setNClob(" + parameterIndex + ", x, " + length + "L);");
            }
            checkClosed();
            Value v = conn.createClob(x, length);
            setParameter(parameterIndex, v);
        } catch (Exception e) {
            throw logAndConvert(e);
        }
    }

    /**
     * [Not supported] Sets the value of a parameter as a SQLXML object.
     */
    // ## Java 1.6 ##
    @Override
    public void setSQLXML(int parameterIndex, SQLXML x) throws SQLException {
        throw unsupported("SQLXML");
    }

    /**
     * INTERNAL
     */
    @Override
    public String toString() {
        return getTraceObjectName() + ": " + command;
    }
}
