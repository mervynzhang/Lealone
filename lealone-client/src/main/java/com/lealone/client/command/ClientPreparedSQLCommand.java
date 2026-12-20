/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.client.command;

import java.util.ArrayList;
import java.util.List;

import com.lealone.client.ClientLobSnapshot;
import com.lealone.client.result.ClientResult;
import com.lealone.client.session.AutoReconnectSession;
import com.lealone.client.session.ClientSession;
import com.lealone.common.exceptions.DbException;
import com.lealone.common.trace.Trace;
import com.lealone.common.util.Utils;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.DataHandler;
import com.lealone.db.SysProperties;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.Future;
import com.lealone.db.command.CommandParameter;
import com.lealone.db.result.Result;
import com.lealone.db.session.Session;
import com.lealone.db.value.Value;
import com.lealone.server.protocol.Packet;
import com.lealone.server.protocol.batch.BatchStatementPreparedUpdate;
import com.lealone.server.protocol.batch.BatchStatementUpdateAck;
import com.lealone.server.protocol.ps.PreparedStatementClose;
import com.lealone.server.protocol.ps.PreparedStatementGetMetaData;
import com.lealone.server.protocol.ps.PreparedStatementGetMetaDataAck;
import com.lealone.server.protocol.ps.PreparedStatementPrepare;
import com.lealone.server.protocol.ps.PreparedStatementPrepareAck;
import com.lealone.server.protocol.ps.PreparedStatementPrepareReadParams;
import com.lealone.server.protocol.ps.PreparedStatementPrepareReadParamsAck;
import com.lealone.server.protocol.ps.PreparedStatementQuery;
import com.lealone.server.protocol.ps.PreparedStatementUpdate;
import com.lealone.server.protocol.statement.StatementQueryAck;
import com.lealone.server.protocol.statement.StatementUpdateAck;

public class ClientPreparedSQLCommand extends ClientSQLCommand {

    private final boolean isAutoReconnect;
    private ArrayList<CommandParameter> parameters;
    // Set when this command was created through an AutoReconnectSession. The
    // command must reconnect through the same wrapper as the connection's
    // transaction/auto-commit state instead of creating a private session.
    private AutoReconnectSession autoReconnectSession;

    public ClientPreparedSQLCommand(ClientSession session, String sql, int fetchSize) {
        super(session, sql, fetchSize);
        // commandId重新prepare时会变，但是parameters不会变
        parameters = Utils.newSmallArrayList();
        isAutoReconnect = session.getConnectionInfo().isAutoReconnect();
    }

    public void setAutoReconnectSession(AutoReconnectSession autoReconnectSession) {
        this.autoReconnectSession = autoReconnectSession;
    }

    @Override
    public int getType() {
        return CLIENT_PREPARED_SQL_COMMAND;
    }

    private void reconnectIfNeeded() {
        if (session == null)
            throw DbException.get(ErrorCode.OBJECT_CLOSED);
        if (autoReconnectSession != null) {
            ClientSession current = autoReconnectSession.reconnectIfNeededClientSession();
            if (current == null)
                throw DbException.get(ErrorCode.OBJECT_CLOSED);
            if (current != session) {
                session = current;
                prepareOnCurrent(false).get();
            }
            return;
        }
        if (isAutoReconnect) {
            if (session.isClosed()) {
                ConnectionInfo ci = session.getConnectionInfo();
                Session s = ci.getSessionFactory().createSession(ci).get();
                AutoReconnectSession a = s instanceof AutoReconnectSession
                        ? (AutoReconnectSession) s
                        : null;
                ClientSession newSession;
                if (a != null) {
                    Session raw = a.getSession();
                    newSession = raw instanceof ClientSession ? (ClientSession) raw : null;
                } else {
                    newSession = s instanceof ClientSession ? (ClientSession) s : null;
                }
                if (newSession == null)
                    throw DbException.get(ErrorCode.OBJECT_CLOSED);
                ClientSession old = session;
                session = newSession;
                if (a != null)
                    autoReconnectSession = a;
                try {
                    prepareOnCurrent(false).get();
                } finally {
                    try {
                        old.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        } else {
            session.checkClosed();
        }
    }

    private void prepareIfRequired() {
        reconnectIfNeeded();
        if (commandId <= session.getCurrentId() - SysProperties.SERVER_CACHED_OBJECTS) {
            // object is too old - we need to prepare again
            prepare(false);
        }
    }

    @Override
    public Future<Boolean> prepare(boolean readParams) {
        reconnectIfNeeded();
        return prepareOnCurrent(readParams);
    }

    private Future<Boolean> prepareOnCurrent(boolean readParams) {
        // Prepared SQL的ID，每次执行时都发给后端
        commandId = session.getNextId();
        if (readParams) {
            return session.<Boolean, PreparedStatementPrepareReadParamsAck> send(
                    new PreparedStatementPrepareReadParams(commandId, sql), ack -> {
                        isQuery = ack.isQuery;
                        parameters = new ArrayList<>(ack.params);
                        return isQuery;
                    });
        } else {
            return session.<Boolean, PreparedStatementPrepareAck> send(
                    new PreparedStatementPrepare(commandId, sql), ack -> {
                        isQuery = ack.isQuery;
                        return isQuery;
                    });
        }
    }

    @Override
    public ArrayList<CommandParameter> getParameters() {
        return parameters;
    }

    @Override
    public Future<Result> getMetaData() {
        if (!isQuery) {
            return Future.succeededFuture(null);
        }
        try {
            prepareIfRequired();
            return session.<Result, PreparedStatementGetMetaDataAck> send(
                    new PreparedStatementGetMetaData(commandId), ack -> {
                        return ClientResult.create(session, ack.in, -1, ack.columnCount, 0, 0);
                    });
        } catch (Throwable t) {
            return failedFuture(t);
        }
    }

    @Override
    public Future<Result> executeQuery(int maxRows, boolean scrollable, Value[] parameterValues) {
        ClientLobSnapshot.Snapshots snapshots = new ClientLobSnapshot.Snapshots();
        boolean handedOff = false;
        try {
            Value[] values = resolveParameterValues(parameterValues, snapshots);
            isQuery = true;
            int fetch;
            if (scrollable) {
                fetch = Integer.MAX_VALUE;
            } else {
                fetch = fetchSize;
            }
            // resultId在重连/重新prepare之后才能取，否则可能用旧连接的数量
            int resultId = session.getNextId();
            Future<Result> future = sendQuery(maxRows, scrollable, fetch, resultId, values,
                    snapshots);
            handedOff = true;
            return future;
        } catch (Throwable t) {
            return failedFuture(t);
        } finally {
            if (!handedOff)
                snapshots.close();
        }
    }

    @Override
    protected Future<Result> query(int maxRows, boolean scrollable, int fetch, int resultId,
            Value[] parameterValues) {
        ClientLobSnapshot.Snapshots snapshots = new ClientLobSnapshot.Snapshots();
        boolean handedOff = false;
        try {
            Value[] values = resolveParameterValues(parameterValues, snapshots);
            isQuery = true;
            Future<Result> future = sendQuery(maxRows, scrollable, fetch, resultId, values,
                    snapshots);
            handedOff = true;
            return future;
        } catch (Throwable t) {
            return failedFuture(t);
        } finally {
            if (!handedOff)
                snapshots.close();
        }
    }

    private Future<Result> sendQuery(int maxRows, boolean scrollable, int fetch, int resultId,
            Value[] parameterValues, ClientLobSnapshot.Snapshots snapshots) {
        Packet packet = new PreparedStatementQuery(resultId, maxRows, fetch, scrollable, commandId,
                parameterValues);
        return session.<Result, StatementQueryAck> send(packet, ack -> {
            return getQueryResult(ack, fetch, resultId);
        }, null, snapshots::close);
    }

    @Override
    public Future<Integer> executeUpdate() {
        return executeUpdate((Value[]) null);
    }

    @Override
    public Future<Integer> executeUpdate(Value[] parameterValues) {
        ClientLobSnapshot.Snapshots snapshots = new ClientLobSnapshot.Snapshots();
        boolean handedOff = false;
        try {
            Value[] values = resolveParameterValues(parameterValues, snapshots);
            Packet packet = new PreparedStatementUpdate(commandId, values);
            // 如果不给send方法传递packetId，它会自己创建一个，所以这里的调用是安全的
            Future<Integer> future = session.<Integer, StatementUpdateAck> send(packet, ack -> {
                return ack.updateCount;
            }, null, snapshots::close);
            handedOff = true;
            return future;
        } catch (Throwable t) {
            return failedFuture(t);
        } finally {
            // 快照生命周期绑定到实际 encode 任务：只有 send 不接受包时才在这里关闭。
            if (!handedOff)
                snapshots.close();
        }
    }

    // 快照路径也必须校验参数、重连并刷新commandId，不能把旧commandId或null条目发给服务端
    private Value[] resolveParameterValues(Value[] parameterValues,
            ClientLobSnapshot.Snapshots snapshots) {
        if (parameters == null)
            throw DbException.get(ErrorCode.OBJECT_CLOSED);
        if (parameterValues == null) {
            checkParameters();
            prepareIfRequired();
            Value[] values = readParameterValues();
            validateParameterValues(values);
            return snapshots.snapshotValues(values, session.getDataHandler());
        }
        validateParameterValues(parameterValues);
        prepareIfRequired();
        return snapshots.snapshotValues(parameterValues, session.getDataHandler());
    }

    private Value[] readParameterValues() {
        int size = parameters.size();
        Value[] values = new Value[size];
        for (int i = 0; i < size; i++) {
            values[i] = parameters.get(i).getValue();
        }
        return values;
    }

    private void validateParameterValues(Value[] parameterValues) {
        int size = parameters.size();
        if (parameterValues.length != size) {
            throw DbException.getInvalidValueException("parameterValues.length",
                    parameterValues.length);
        }
        for (int i = 0; i < size; i++) {
            if (parameterValues[i] == null) {
                throw DbException.get(ErrorCode.PARAMETER_NOT_SET_1, "#" + (i + 1));
            }
        }
    }

    private void checkParameters() {
        for (CommandParameter p : parameters) {
            p.checkSet();
        }
    }

    @Override
    public void cancel() {
        // Cancellation is best effort and must never reconnect or re-prepare the
        // statement on a new session.
        ClientSession s = session;
        if (s == null || commandId <= 0)
            return;
        if (autoReconnectSession != null) {
            if (s.isClosed())
                return;
            autoReconnectSession.cancelStatement(commandId);
            return;
        }
        if (!s.isClosed()) {
            try {
                s.cancelStatement(commandId);
            } catch (RuntimeException ignore) {
            }
        }
    }

    @Override
    public void close() {
        ClientSession s = session;
        try {
            if (s != null && !s.isClosed()) {
                int packetId = s.getNextId();
                s.traceOperation("COMMAND_CLOSE", packetId);
                try {
                    Future<?> future = s.send(new PreparedStatementClose(commandId));
                    if (future != null) {
                        future.onFailure(e -> {
                            if (s.getTrace() != null)
                                s.getTrace().error(e, "close session");
                        });
                    }
                } catch (Exception e) {
                    s.getTrace().error(e, "close session");
                }
            }
        } finally {
            releaseLocalResources();
        }
    }

    /**
     * Release local command state without sending PreparedStatementClose.
     * Used by bounded/stale close fallbacks that run on a caller thread where
     * protocol writes into the shared TransferOutputStream would be unsafe.
     */
    public void closeLocalOnly() {
        try {
            releaseLocalResources();
        } finally {
            synchronized (this) {
                session = null;
            }
        }
    }

    private synchronized void releaseLocalResources() {
        try {
            if (parameters != null) {
                ClientSession s = session;
                try {
                    for (CommandParameter p : parameters) {
                        Value v = p.getValue();
                        if (v != null) {
                            v.close();
                        }
                    }
                } catch (DbException e) {
                    if (s != null)
                        s.getTrace().error(e, "close command parameters");
                } finally {
                    parameters = null;
                }
            }
        } finally {
            session = null;
        }
    }

    @Override
    public String toString() {
        ArrayList<CommandParameter> params = getParameters();
        if (params == null)
            return sql;
        return sql + Trace.formatParams(params);
    }

    public Future<int[]> executeBatchPreparedSQLCommands(List<Value[]> batchParameters) {
        ClientLobSnapshot.Snapshots snapshots = new ClientLobSnapshot.Snapshots();
        boolean handedOff = false;
        try {
            if (parameters == null)
                throw DbException.get(ErrorCode.OBJECT_CLOSED);
            prepareIfRequired();
            for (Value[] values : batchParameters) {
                validateParameterValues(values);
            }
            DataHandler dataHandler = session.getDataHandler();
            ArrayList<Value[]> snapshotParameters = new ArrayList<>(batchParameters.size());
            for (Value[] values : batchParameters) {
                snapshotParameters.add(snapshots.snapshotValues(values, dataHandler));
            }
            Future<int[]> future = session.<int[], BatchStatementUpdateAck> send(
                    new BatchStatementPreparedUpdate(commandId, snapshotParameters.size(),
                            snapshotParameters),
                    ack -> {
                        return ack.results;
                    }, null, snapshots::close);
            handedOff = true;
            return future;
        } catch (Throwable t) {
            return failedFuture(t);
        } finally {
            if (!handedOff)
                snapshots.close();
        }
    }
}
