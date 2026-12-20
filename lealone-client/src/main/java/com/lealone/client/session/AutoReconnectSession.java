/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.client.session;

import com.lealone.client.command.ClientPreparedSQLCommand;
import com.lealone.common.exceptions.DbException;
import com.lealone.common.logging.Logger;
import com.lealone.common.trace.Trace;
import com.lealone.common.trace.TraceModuleType;
import com.lealone.common.trace.TraceObjectType;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.DataHandler;
import com.lealone.db.RunMode;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.async.AsyncTask;
import com.lealone.db.async.Future;
import com.lealone.db.command.SQLCommand;
import com.lealone.db.scheduler.Scheduler;
import com.lealone.db.scheduler.SchedulerThread;
import com.lealone.db.session.DelegatedSession;
import com.lealone.db.session.Session;
import com.lealone.db.session.SessionInfo;
import com.lealone.server.protocol.AckPacket;
import com.lealone.server.protocol.AckPacketHandler;
import com.lealone.server.protocol.Packet;

public class AutoReconnectSession extends DelegatedSession {

    private final ConnectionInfo ci;
    private final Object closeLock = new Object();
    private final Object reconnectLock = new Object();
    private volatile boolean closed;
    // Volatile mirror of the protected DelegatedSession.session field so
    // unwrapping callers (JdbcConnection/session-unavailable checks) observe the
    // atomically published replacement session.
    private volatile Session currentSession;

    AutoReconnectSession(ConnectionInfo ci, Session session) {
        this.ci = ci;
        this.session = session;
        this.currentSession = session;
    }

    @Override
    public Session getSession() {
        return currentSession;
    }

    @Override
    public void setSession(Session session) {
        super.setSession(session);
        this.currentSession = session;
    }

    @Override
    public boolean isClosed() {
        // Before close() this stays false even when the underlying session broke,
        // because reconnectIfNeeded() will transparently reconnect. After close()
        // it is monotonically true so a closed session is never resurrected.
        return closed;
    }

    @Override
    public void close() {
        Session s;
        synchronized (closeLock) {
            if (closed)
                return;
            closed = true;
            s = session;
        }
        if (s != null)
            s.close();
    }

    private Session reconnect() {
        // 重连的线程不是Scheduler时重置ConnectionInfo
        if (SchedulerThread.currentScheduler() == null) {
            ci.setScheduler(null);
        }
        Session s = ci.getSessionFactory().createSession(ci).get();
        if (s instanceof AutoReconnectSession) {
            Session raw = ((AutoReconnectSession) s).getSession();
            if (raw == null)
                throw DbException.get(ErrorCode.OBJECT_CLOSED);
            return raw;
        }
        return s;
    }

    private static ClientSession unwrapClientSession(Session s) {
        Session cur = s;
        for (int i = 0; cur instanceof DelegatedSession && i < 16; i++) {
            Session next = ((DelegatedSession) cur).getSession();
            if (next == null || next == cur)
                break;
            cur = next;
        }
        return cur instanceof ClientSession ? (ClientSession) cur : null;
    }

    private static void closeQuietly(Session s) {
        if (s == null)
            return;
        try {
            s.close();
        } catch (Throwable ignored) {
        }
    }

    private static RuntimeException rethrowAsRuntime(Throwable t) {
        if (t instanceof DbException)
            return (DbException) t;
        if (t instanceof RuntimeException)
            return (RuntimeException) t;
        if (t instanceof Error)
            throw (Error) t;
        return DbException.convert(t);
    }

    private Session reconnectIfNeededInternal() {
        synchronized (reconnectLock) {
            if (closed)
                throw DbException.get(ErrorCode.OBJECT_CLOSED);
            Session current = session;
            if (current == null)
                throw DbException.get(ErrorCode.OBJECT_CLOSED);
            if (!current.isClosed())
                return current;
            // Capture the requested auto-commit/transaction state before replacing
            // the broken session so the fresh server session is configured before
            // it becomes visible to other threads.
            boolean requestedAutoCommit = current.isAutoCommit();
            ClientSession oldClientSession = unwrapClientSession(current);
            if (oldClientSession != null)
                requestedAutoCommit = oldClientSession.getPendingAutoCommit();
            Session reconnected;
            try {
                reconnected = reconnect();
            } catch (Throwable t) {
                throw rethrowAsRuntime(t);
            }
            if (reconnected == null)
                throw DbException.get(ErrorCode.OBJECT_CLOSED);
            Session old;
            try {
                ClientSession newClientSession = unwrapClientSession(reconnected);
                if (newClientSession != null) {
                    // A reconnected server session starts with no transaction; its
                    // auto-commit mode must match the requested mode of the old one
                    // before the swap is published.
                    newClientSession.setAutoCommit(requestedAutoCommit);
                }
                synchronized (closeLock) {
                    if (closed) {
                        // close() won the race while reconnecting; never publish or
                        // leak the newly created underlying session.
                        closeQuietly(reconnected);
                        throw DbException.get(ErrorCode.OBJECT_CLOSED);
                    }
                    if (session != current) {
                        // Another thread already installed a newer session; keep it
                        // and discard this redundant connection.
                        closeQuietly(reconnected);
                        return session;
                    }
                    old = session;
                    setSession(reconnected);
                }
            } catch (Throwable t) {
                closeQuietly(reconnected);
                throw rethrowAsRuntime(t);
            }
            // Replacing the current session must release the old connection even
            // when its isClosed() was already true.
            closeQuietly(old);
            return reconnected;
        }
    }

    /**
     * Atomically reconnect if needed and return the current raw ClientSession.
     * Prepared statements hold this wrapper (not a raw session) so reconnects are
     * shared with the connection/transaction/auto-commit object graph instead of
     * splitting into separate S2/S3 sessions.
     */
    public ClientSession reconnectIfNeededClientSession() {
        Session s = reconnectIfNeededInternal();
        ClientSession cs = unwrapClientSession(s);
        if (cs == null)
            throw DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                    "auto-reconnect session is not backed by a client session");
        return cs;
    }

    @Override
    public void checkClosed() {
        reconnectIfNeededInternal().checkClosed();
    }

    @Override
    public <T> void execute(boolean async, AsyncCallback<T> ac, AsyncTask task) {
        reconnectIfNeededInternal().execute(async, ac, task);
    }

    @Override
    public <T> AsyncCallback<T> createCallback() {
        return reconnectIfNeededInternal().createCallback();
    }

    @Override
    public <T> AsyncCallback<T> createCallback(boolean async) {
        return reconnectIfNeededInternal().createCallback(async);
    }

    @Override
    public <R, P extends AckPacket> Future<R> send(Packet packet, int packetId,
            AckPacketHandler<R, P> ackPacketHandler) {
        return reconnectIfNeededInternal().send(packet, packetId, ackPacketHandler);
    }

    @Override
    public <R, P extends AckPacket> Future<R> send(Packet packet,
            AckPacketHandler<R, P> ackPacketHandler) {
        return reconnectIfNeededInternal().send(packet, ackPacketHandler);
    }

    @Override
    public <P extends AckPacket> Future<P> send(Packet packet) {
        return reconnectIfNeededInternal().send(packet);
    }

    @Override
    public <P extends AckPacket> Future<P> send(Packet packet, int packetId) {
        return reconnectIfNeededInternal().send(packet, packetId);
    }

    @Override
    public Scheduler getScheduler() {
        return reconnectIfNeededInternal().getScheduler();
    }

    @Override
    public SessionInfo getSessionInfo() {
        return reconnectIfNeededInternal().getSessionInfo();
    }

    @Override
    public void cancel() {
        // cancel() is a best-effort signal (called by JdbcConnection.close()):
        // never trigger a reconnect/open session or block on a dead server here.
        Session cur = currentOpenSessionOrNull();
        if (cur != null) {
            try {
                cur.cancel();
            } catch (RuntimeException ignore) {
            }
        }
    }

    @Override
    public void cancelStatement(int statementId) {
        Session cur = currentOpenSessionOrNull();
        if (cur != null) {
            try {
                cur.cancelStatement(statementId);
            } catch (RuntimeException ignore) {
            }
        }
    }

    private Session currentOpenSessionOrNull() {
        synchronized (closeLock) {
            if (closed)
                return null;
            Session cur = currentSession;
            if (cur == null || cur.isClosed())
                return null;
            return cur;
        }
    }

    @Override
    public boolean isAutoCommit() {
        return reconnectIfNeededInternal().isAutoCommit();
    }

    @Override
    public int getId() {
        return reconnectIfNeededInternal().getId();
    }

    @Override
    public void setScheduler(Scheduler scheduler) {
        reconnectIfNeededInternal().setScheduler(scheduler);
    }

    @Override
    public void setSessionInfo(SessionInfo si) {
        reconnectIfNeededInternal().setSessionInfo(si);
    }

    @Override
    public void runModeChanged(String newTargetNodes, String deadNodes, String writableNodes) {
        reconnectIfNeededInternal().runModeChanged(newTargetNodes, deadNodes, writableNodes);
    }

    @Override
    public void setRunMode(RunMode runMode) {
        reconnectIfNeededInternal().setRunMode(runMode);
    }

    @Override
    public RunMode getRunMode() {
        return reconnectIfNeededInternal().getRunMode();
    }

    @Override
    public void setProtocolVersion(int version) {
        reconnectIfNeededInternal().setProtocolVersion(version);
    }

    @Override
    public int getProtocolVersion() {
        return reconnectIfNeededInternal().getProtocolVersion();
    }

    @Override
    public void setNetworkTimeout(int milliseconds) {
        reconnectIfNeededInternal().setNetworkTimeout(milliseconds);
    }

    @Override
    public int getNetworkTimeout() {
        return reconnectIfNeededInternal().getNetworkTimeout();
    }

    @Override
    public void setConnectionInfo(ConnectionInfo ci) {
        reconnectIfNeededInternal().setConnectionInfo(ci);
    }

    @Override
    public ConnectionInfo getConnectionInfo() {
        return reconnectIfNeededInternal().getConnectionInfo();
    }

    @Override
    public DataHandler getDataHandler() {
        return reconnectIfNeededInternal().getDataHandler();
    }

    @Override
    public Trace getTrace(TraceModuleType traceModuleType, TraceObjectType traceObjectType) {
        return reconnectIfNeededInternal().getTrace(traceModuleType, traceObjectType);
    }

    @Override
    public Trace getTrace(TraceModuleType traceModuleType, TraceObjectType traceObjectType,
            int traceObjectId) {
        return reconnectIfNeededInternal().getTrace(traceModuleType, traceObjectType,
                traceObjectId);
    }

    @Override
    public boolean isServer() {
        return reconnectIfNeededInternal().isServer();
    }

    @Override
    public void autoFixBugIfNeeded(Logger logger, Object message, Throwable t, Object... params) {
        reconnectIfNeededInternal().autoFixBugIfNeeded(logger, message, t, params);
    }

    @Override
    public void setAutoCommit(boolean autoCommit) {
        reconnectIfNeededInternal().setAutoCommit(autoCommit);
    }

    @Override
    public SQLCommand createSQLCommand(String sql, int fetchSize, boolean prepared) {
        Session s = reconnectIfNeededInternal();
        SQLCommand command = s.createSQLCommand(sql, fetchSize, prepared);
        if (command instanceof ClientPreparedSQLCommand)
            ((ClientPreparedSQLCommand) command).setAutoReconnectSession(this);
        return command;
    }
}
