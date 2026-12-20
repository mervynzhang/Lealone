/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.client.session;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.SocketChannel;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import com.lealone.client.ClientScheduler;
import com.lealone.client.command.ClientPreparedSQLCommand;
import com.lealone.client.command.ClientSQLCommand;
import com.lealone.common.exceptions.DbException;
import com.lealone.common.trace.Trace;
import com.lealone.common.trace.TraceModuleType;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.DataBuffer;
import com.lealone.db.DataHandler;
import com.lealone.db.DbSetting;
import com.lealone.db.LocalDataHandler;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.async.AsyncTask;
import com.lealone.db.async.Future;
import com.lealone.db.command.SQLCommand;
import com.lealone.db.scheduler.Scheduler;
import com.lealone.db.scheduler.SchedulerBase;
import com.lealone.db.scheduler.SchedulerThread;
import com.lealone.db.session.SessionBase;
import com.lealone.db.session.SessionInfo;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.NetEventLoop;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.TransferOutputStream;
import com.lealone.net.WritableChannel;
import com.lealone.net.WritableChannel.FlushResult;
import com.lealone.net.nio.NioEventLoop;
import com.lealone.net.nio.NioWritableChannel;
import com.lealone.server.protocol.AckAsyncCallback;
import com.lealone.server.protocol.AckPacket;
import com.lealone.server.protocol.AckPacketHandler;
import com.lealone.server.protocol.Packet;
import com.lealone.server.protocol.PacketType;
import com.lealone.server.protocol.lob.LobRead;
import com.lealone.server.protocol.lob.LobReadAck;
import com.lealone.server.protocol.session.SessionCancelStatement;
import com.lealone.server.protocol.session.SessionClose;
import com.lealone.server.protocol.session.SessionSetAutoCommit;
import com.lealone.server.protocol.session.SessionTransactionStatement;
import com.lealone.storage.lob.LobLocalStorage;

/**
 * The client side part of a session when using the server mode. 
 * This object communicates with a session on the server side.
 * 
 * @author H2 Group
 * @author zhh
 */
// 一个ClientSession对应一条JdbcConnection，多个ClientSession共用一个TcpClientConnection。
// 同JdbcConnection一样，每个ClientSession对象也不是线程安全的，只能在单线程中使用。
// 另外，每个ClientSession只对应一个server，
// 虽然ConnectionInfo允许在JDBC URL中指定多个server，但是放在ClientSessionFactory中处理了。
public class ClientSession extends SessionBase implements LobLocalStorage.LobReader {

    private static final ScheduledExecutorService SHARED_ISOLATION_WATCHDOG = Executors
            .newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "lealone-shared-isolation-watchdog");
                t.setDaemon(true);
                return t;
            });

    private static boolean isVirtualThread() {
        return Thread.currentThread().isVirtual();
    }

    private final TcpClientConnection tcpConnection;
    private final ConnectionInfo ci;
    private final String server;
    private final int id;
    private final LocalDataHandler dataHandler;
    private final Trace trace;
    private volatile Scheduler scheduler;
    private volatile TransferOutputStream out; // 如果是阻塞io，输出流的buffer可以复用
    private volatile boolean isBio;
    private final Object cleanupLock = new Object();
    private volatile boolean sessionClosed;
    private volatile boolean closing;
    private volatile boolean resourcesClosed;
    private volatile boolean quarantined;
    private volatile String quarantineReason;
    // Published/confirmed auto-commit mode (what the server has been sent and
    // the queued write has drained). Kept for the session-level boolean state.
    private volatile boolean autoCommitState = true;
    // Latest requested/queued auto-commit mode; may differ from autoCommitState
    // while a write is under backpressure and its onEncoded callback is deferred
    // until the queued buffers are actually drained. Each request is tracked by
    // its own generation so a stale cancel/failure can never roll back a newer
    // request or a state transition that has already been encoded.
    private final Object autoCommitLock = new Object();
    private final ArrayDeque<AutoCommitRequest> pendingAutoCommitRequests = new ArrayDeque<>();
    private long nextAutoCommitRequestId;
    private long lastPublishedAutoCommitRequestId;
    private volatile boolean pendingAutoCommitState = true;
    // True after a statement packet has been encoded while the requested
    // auto-commit mode is false. Used by JdbcConnection to decide whether
    // returning to auto-commit mode must issue a COMMIT before the switch.
    private volatile boolean transactionWorkUnderManualCommit;
    // Per-call cancel context used by JdbcConnection around setAutoCommit so
    // the flag follows a delegating wrapper across a reconnect to a new
    // ClientSession instead of sticking to an old session instance.
    private static final ThreadLocal<AtomicBoolean> CURRENT_AUTO_COMMIT_CANCEL_FLAG = new ThreadLocal<>();
    // Set by JdbcConnection around a timed setAutoCommit call so the session can
    // cancel again immediately before encoding if the caller already timed out.
    private volatile AtomicBoolean autoCommitCancelFlag;
    // Serializes concurrent toNio() callers and lets close() observe a channel
    // transition instead of writing through a half-switched channel.
    private volatile boolean switchingToNio;
    private ToNioOutcome currentToNioOutcome;
    // Serializes NIO -> BIO transitions and lets concurrent synchronous
    // execute/close callers reuse the in-progress outcome instead of running a
    // second toBio() initialization on the same channel/buffers/output stream.
    private volatile boolean switchingToBio;
    private ToBioOutcome currentToBioOutcome;
    // Serializes synchronous tasks executed directly on caller threads once an
    // exclusive session is in BIO mode, so concurrent callers cannot write to
    // the shared TransferOutputStream at the same time.
    private final ReentrantLock syncTaskLock = new ReentrantLock();
    private ReentrantLock getWriteLock() {
        return tcpConnection.getWriteLock();
    }
    private final AtomicBoolean sharedIsolationFallbackClaimed = new AtomicBoolean();
    private final AtomicBoolean sessionCloseCompensated = new AtomicBoolean();
    private volatile boolean serverCloseSent;
    private volatile boolean orphanCloseWithoutSessionClose;
    private volatile boolean sessionInitPossiblySent;
    private final AtomicBoolean directCloseRetryScheduled = new AtomicBoolean();
    private final AtomicInteger directCloseRetryAttempts = new AtomicInteger();
    private static final int MAX_DIRECT_CLOSE_RETRY_ATTEMPTS = 60;

    void suppressSessionCloseOnClose() {
        orphanCloseWithoutSessionClose = true;
    }

    void markSessionInitPossiblySent() {
        sessionInitPossiblySent = true;
    }

    boolean isSessionInitPossiblySent() {
        return sessionInitPossiblySent;
    }
    // Set only on the thread submitting this session's own close task, so other
    // tasks cannot bypass the closing check.
    private final ThreadLocal<Boolean> closeTaskBypass = new ThreadLocal<>();

    private static final class AutoCommitRequest {
        final long id;
        final boolean autoCommit;

        AutoCommitRequest(long id, boolean autoCommit) {
            this.id = id;
            this.autoCommit = autoCommit;
        }
    }

    ClientSession(TcpClientConnection tcpConnection, ConnectionInfo ci, String server, int id) {
        this.tcpConnection = tcpConnection;
        this.ci = ci;
        this.server = server;
        this.id = id;

        String cipher = ci.getProperty(DbSetting.CIPHER.getName());
        dataHandler = new LocalDataHandler(cipher);
        dataHandler.setLobReader(this);

        initTraceSystem(ci);
        trace = traceSystem == null ? Trace.NO_TRACE : traceSystem.getTrace(TraceModuleType.JDBC);

        isBio = tcpConnection.getWritableChannel().isBio();
        out = tcpConnection.getTransferOutputStream();
    }

    @Override
    public String toString() {
        return "ClientSession[" + id + ", " + server + "]";
    }

    @Override
    public int getId() {
        return id;
    }

    public int getNextId() {
        return tcpConnection.getNextId();
    }

    public int getCurrentId() {
        return tcpConnection.getCurrentId();
    }

    InetSocketAddress getInetSocketAddress() {
        return tcpConnection.getInetSocketAddress();
    }

    @Override
    public Scheduler getScheduler() {
        return scheduler;
    }

    @Override
    public void setScheduler(Scheduler scheduler) {
        this.scheduler = scheduler;
    }

    @Override
    public boolean isClosed() {
        return sessionClosed || closing || quarantined || tcpConnection.isClosed();
    }

    @Override
    public void checkClosed() {
        if (quarantined) {
            throw getQuarantineException();
        }
        if (tcpConnection.isClosed()) {
            String msg = tcpConnection.getWritableChannel().getHost() + " tcp connection closed";
            throw getConnectionBrokenException(msg);
        }
        if (sessionClosed || closing) {
            throw getConnectionBrokenException("session closed");
        }
    }

    private DbException getConnectionBrokenException(String msg) {
        return DbException.get(ErrorCode.CONNECTION_BROKEN_1, tcpConnection.getPendingException(), msg);
    }

    private void quarantine(String reason) {
        synchronized (this) {
            if (!quarantined) {
                quarantineReason = reason;
                quarantined = true;
            }
        }
    }

    private DbException getQuarantineException() {
        return getConnectionBrokenException("session quarantined: " + quarantineReason);
    }

    @Override
    public void cancel() {
        // this method is called when closing the connection
        // the statement that is currently running is not canceled in this case
        // however Statement.cancel is supported
    }

    /**
     * Cancel the statement with the given id.
     *
     * @param statementId the statement id
     */
    @Override
    public void cancelStatement(int statementId) {
        try {
            Future<?> future = send(new SessionCancelStatement(statementId));
            if (future != null)
                future.onFailure(e -> trace.debug(e, "could not cancel statement"));
        } catch (Exception e) {
            trace.debug(e, "could not cancel statement");
        }
    }

    @Override
    public boolean isAutoCommit() {
        return autoCommitState;
    }

    /**
     * Latest requested auto-commit mode, including a queued switch whose bytes
     * have not been drained yet. JDBC calls use this for transition/commit
     * decisions and getAutoCommit() so a backpressured switch is not lost or
     * sent twice.
     */
    public boolean getPendingAutoCommit() {
        synchronized (autoCommitLock) {
            return pendingAutoCommitState;
        }
    }

    /**
     * Whether enabling auto-commit must first send a COMMIT. When the published
     * server state is already false that is always required. When only the
     * requested state is false (the switch packet is still queued under
     * backpressure) a COMMIT is only needed if a statement packet was actually
     * encoded after that switch request; otherwise the switch pair can be
     * flushed back-to-back without a redundant round-trip.
     */
    public boolean needsCommitBeforeAutoCommitOn() {
        synchronized (autoCommitLock) {
            if (!autoCommitState)
                return true;
            return !pendingAutoCommitState && transactionWorkUnderManualCommit;
        }
    }

    /**
     * Push a cancel flag for the current call thread. The previous value is
     * returned so the caller can restore it in a finally block; passing null
     * clears the context.
     */
    public static AtomicBoolean pushAutoCommitCancelFlag(AtomicBoolean cancelFlag) {
        AtomicBoolean previous = CURRENT_AUTO_COMMIT_CANCEL_FLAG.get();
        if (cancelFlag == null)
            CURRENT_AUTO_COMMIT_CANCEL_FLAG.remove();
        else
            CURRENT_AUTO_COMMIT_CANCEL_FLAG.set(cancelFlag);
        return previous;
    }

    public static void restoreAutoCommitCancelFlag(AtomicBoolean previous) {
        if (previous == null)
            CURRENT_AUTO_COMMIT_CANCEL_FLAG.remove();
        else
            CURRENT_AUTO_COMMIT_CANCEL_FLAG.set(previous);
    }

    private static AtomicBoolean currentAutoCommitCancelFlag() {
        return CURRENT_AUTO_COMMIT_CANCEL_FLAG.get();
    }

    @Override
    public void setAutoCommit(boolean autoCommit) {
        setAutoCommit(autoCommit, null);
    }

    public void setAutoCommit(boolean autoCommit, AtomicBoolean cancelFlag) {
        AtomicBoolean effectiveCancelFlag = cancelFlag != null ? cancelFlag
                : currentAutoCommitCancelFlag();
        if (effectiveCancelFlag == null)
            effectiveCancelFlag = autoCommitCancelFlag;
        // A call that was already cancelled must not send a packet and must not
        // touch any other request's pending state.
        if (effectiveCancelFlag != null && effectiveCancelFlag.get())
            return;
        AutoCommitRequest request;
        synchronized (autoCommitLock) {
            if (pendingAutoCommitState == autoCommit)
                return;
            request = new AutoCommitRequest(++nextAutoCommitRequestId, autoCommit);
            pendingAutoCommitRequests.addLast(request);
            pendingAutoCommitState = autoCommit;
            if (!autoCommit)
                transactionWorkUnderManualCommit = false;
        }
        setAutoCommitSend(request, effectiveCancelFlag);
    }

    public void setAutoCommitCancelFlag(AtomicBoolean cancelFlag) {
        this.autoCommitCancelFlag = cancelFlag;
    }

    private void onAutoCommitEncoded(AutoCommitRequest request) {
        synchronized (autoCommitLock) {
            pendingAutoCommitRequests.remove(request);
            if (request.id > lastPublishedAutoCommitRequestId) {
                lastPublishedAutoCommitRequestId = request.id;
                autoCommitState = request.autoCommit;
                this.autoCommit = request.autoCommit;
                if (request.autoCommit)
                    transactionWorkUnderManualCommit = false;
            }
            updatePendingAutoCommitLocked();
        }
    }

    private void failAutoCommitRequest(AutoCommitRequest request) {
        synchronized (autoCommitLock) {
            if (pendingAutoCommitRequests.remove(request))
                updatePendingAutoCommitLocked();
        }
    }

    private void updatePendingAutoCommitLocked() {
        AutoCommitRequest last = pendingAutoCommitRequests.peekLast();
        pendingAutoCommitState = last != null ? last.autoCommit : autoCommitState;
    }

    private void notePacketEncoded(Packet packet) {
        if (packet instanceof SessionSetAutoCommit || packet instanceof SessionClose
                || packet instanceof SessionCancelStatement)
            return;
        if (packet instanceof SessionTransactionStatement) {
            int type = ((SessionTransactionStatement) packet).getStatementType();
            if (type == SessionTransactionStatement.COMMIT
                    || type == SessionTransactionStatement.ROLLBACK) {
                synchronized (autoCommitLock) {
                    transactionWorkUnderManualCommit = false;
                }
                return;
            }
        }
        if (!pendingAutoCommitState) {
            synchronized (autoCommitLock) {
                if (!pendingAutoCommitState)
                    transactionWorkUnderManualCommit = true;
            }
        }
    }

    private void setAutoCommitSend(final AutoCommitRequest request,
            final AtomicBoolean cancelFlag) {
        final boolean newAutoCommit = request.autoCommit;
        try {
            traceOperation("SESSION_SET_AUTOCOMMIT", newAutoCommit ? 1 : 0);
            // Update local state only after the packet has actually been encoded and
            // flushed (possibly on this session's scheduler thread). Updating before a
            // queued packet is written would expose an inconsistent local/server state
            // and would leave the local flag changed if the send fails.
            // The cancel decision is made before encoding; once encoded (even when
            // NIO backpressure defers this callback until the buffer drains) the
            // state is published unconditionally so client and server stay aligned.
            Runnable onEncoded = () -> onAutoCommitEncoded(request);
            Future<?> future = this.<Object, AckPacket> send(new SessionSetAutoCommit(newAutoCommit),
                    null, onEncoded, null, cancelFlag);
            if (future != null) {
                future.onFailure(e -> {
                    failAutoCommitRequest(request);
                    if (trace != null)
                        trace.error(e, "SESSION_SET_AUTOCOMMIT");
                });
            }
        } catch (Exception e) {
            failAutoCommitRequest(request);
            handleException(e);
        }
    }

    public void handleException(Throwable e) {
        if (e instanceof DbException)
            throw (DbException) e;
        throw DbException.convert(e);
    }

    @Override
    public SQLCommand createSQLCommand(String sql, int fetchSize, boolean prepared) {
        if (prepared)
            return new ClientPreparedSQLCommand(this, sql, fetchSize);
        else
            return new ClientSQLCommand(this, sql, fetchSize);
    }

    @Override
    public void close() {
        boolean duringToNio;
        boolean duringToBio;
        synchronized (this) {
            if (closing)
                return;
            if (sessionClosed) {
                if (!resourcesClosed) {
                    closing = true;
                    closeQuarantinedLocked();
                    closing = false;
                    notifyAll();
                } else {
                    // A concurrent tcp close may have completed cleanup while a session
                    // was being registered (for example ClientSessionFactory registering
                    // with the scheduler). Re-detaching here is a best-effort guard
                    // against leaving a closed orphan registered anywhere.
                    detachSessionReferences();
                }
                return;
            }
            closing = true;
            if (quarantined || tcpConnection.isClosed()) {
                closeQuarantinedLocked();
                closing = false;
                notifyAll();
                return;
            }
            duringToNio = switchingToNio;
            duringToBio = switchingToBio;
        }
        Throwable closeError = null;
        try {
            if (duringToNio && !tcpConnection.isShared()) {
                // The channel is in the middle of the BIO -> NIO transition (it may
                // already be non-blocking with no event loop yet). Do not write a
                // SessionClose through it; the finally block closes this exclusive
                // connection directly and safely.
            } else {
                if (duringToNio) {
                    // Shared connection: never close the underlying socket from
                    // here. Wait boundedly for the transition to finish and then
                    // run the normal close path (which routes through the session
                    // scheduler for NIO/shared sessions).
                    awaitToNioTransition(getRegisterWaitTimeoutMs());
                }
                boolean skipCloseTask = false;
                if (duringToBio) {
                    // A concurrent execute owns the NIO -> BIO transition. Wait
                    // boundedly for its shared outcome; if it cannot settle into
                    // BIO, take over by closing the exclusive connection directly
                    // instead of writing SessionClose through a transitional
                    // channel or starting a second toBio.
                    boolean settled = awaitToBioTransition(getBioSwitchWaitTimeoutMs());
                    if (!settled) {
                        quarantine("close took over an in-progress switch to BIO mode");
                    }
                    if (!settled || !isBio()) {
                        if (!tcpConnection.isShared())
                            skipCloseTask = true;
                    }
                }
                Scheduler closeScheduler = getScheduler();
                boolean schedulerCannotRunClose = closeScheduler != null
                        && ((!closeScheduler.isStarted() && !closeScheduler.isStopped())
                                || (closeScheduler.isStopped()
                                        && !closeScheduler.isStartSucceeded()));
                if (!skipCloseTask && !schedulerCannotRunClose) {
                    AsyncCallback<Void> ac = createCallback();
                    // Only this session's own close task is allowed to run while closing.
                    closeTaskBypass.set(Boolean.TRUE);
                    try {
                        execute(false, ac, () -> runCloseTask(ac));
                    } finally {
                        closeTaskBypass.remove();
                    }
                    // Shared/virtual connections queue the close task on a scheduler.
                    // Never wait unboundedly: a stuck scheduler must not hang close().
                    try {
                        ac.get(SCHEDULER_TASK_TIMEOUT_MS);
                    } catch (Throwable t) {
                        closeError = t;
                    }
                }
            }
        } catch (Throwable t) {
            closeError = t;
        } finally {
            boolean cleanupNeeded;
            synchronized (this) {
                cleanupNeeded = !sessionClosed;
            }
            if (cleanupNeeded) {
                try {
                    closeError = cleanupSessionResourcesAndTrace(closeError, true);
                } catch (Throwable t) {
                    closeError = appendError(closeError, t);
                }
            }
            if (isShared() && !orphanCloseWithoutSessionClose && !serverCloseSent
                    && !tcpConnection.isClosed()) {
                tryDirectSessionClose();
                if (!serverCloseSent) {
                    scheduleCompensatingSessionClose();
                }
            }
            synchronized (this) {
                resourcesClosed = true;
                closing = false;
                notifyAll();
            }
        }
        if (closeError != null) {
            if (closeError instanceof DbException)
                throw (DbException) closeError;
            if (closeError instanceof RuntimeException)
                throw (RuntimeException) closeError;
            if (closeError instanceof Error)
                throw (Error) closeError;
            throw DbException.convert(closeError);
        }
    }

    private void runCloseTask(AsyncCallback<Void> ac) {
        Throwable error = null;
        try {
            try {
                if (!sessionClosed && !tcpConnection.isClosed() && !switchingToNio
                        && !switchingToBio && !orphanCloseWithoutSessionClose) {
                    sendSessionClose();
                }
            } catch (Throwable e) {
                if (trace != null)
                    trace.error(e, "close");
                error = e;
            }
            error = cleanupSessionResourcesAndTrace(error, isBio());
        } catch (Throwable e) {
            error = appendError(error, e);
        } finally {
            // A queued task runs outside ClientSession.execute()'s try/catch
            // (for shared/virtual connections), so it must always complete ac
            // itself even if cleanup or callback setup throws.
            try {
                if (error != null)
                    ac.setAsyncResult(error);
                else
                    ac.setAsyncResult((Void) null);
            } catch (Throwable ignored) {
            }
        }
    }

    // Called by ClientSessionFactory for a session that was never attached to its
    // tcp connection. Releases local resources without sending a SessionClose packet.
    void closeOrphan() {
        synchronized (this) {
            if (closing)
                return;
            if (sessionClosed && resourcesClosed)
                return;
            closing = true;
            closeQuarantinedLocked();
            closing = false;
            notifyAll();
        }
    }

    private void detachSessionReferences() {
        try {
            tcpConnection.removeSession(id);
        } catch (Throwable ignored) {
        }
        try {
            Scheduler s = getScheduler();
            if (s != null)
                removeSessionFromScheduler(s);
        } catch (Throwable ignored) {
        }
    }

    private void removeSessionFromScheduler(Scheduler s) {
        if (s instanceof ClientScheduler)
            ((ClientScheduler) s).removeSessionPermanently(this);
        else
            s.removeSession(this);
    }

    private void closeQuarantined() {
        synchronized (this) {
            if (sessionClosed && resourcesClosed)
                return;
            closing = true;
            closeQuarantinedLocked();
            closing = false;
            notifyAll();
        }
    }

    private void closeQuarantinedLocked() {
        Throwable closeError = cleanupSessionResourcesAndTrace(null, true);
        if (closeError != null && trace != null) {
            trace.error(closeError, "close quarantined session");
        }
    }

    private Throwable cleanupSessionResourcesAndTrace(Throwable error, boolean closeTcp) {
        synchronized (cleanupLock) {
            try {
                error = cleanupSessionResources(error, closeTcp);
            } catch (Throwable e) {
                error = appendError(error, e);
            } finally {
                try {
                    closeTraceSystem();
                } catch (Throwable e) {
                    error = appendError(error, e);
                } finally {
                    resourcesClosed = true;
                }
            }
            return error;
        }
    }

    private Throwable cleanupSessionResources(Throwable error, boolean closeTcp) {
        // Do not synchronize on this session: close cleanup may run on the scheduler
        // while a caller is still holding the session monitor and waiting for the task.
        synchronized (cleanupLock) {
            try {
                if (closeTcp && !tcpConnection.isShared()) {
                    tcpConnection.markClosing();
                }
                tcpConnection.removeSession(id);
            } catch (Throwable e) {
                error = appendError(error, e);
            }
            try {
                // Fail and detach every pending ack callback of this session so a
                // shared connection never keeps waiting on a closed session, and
                // a late response for an old packetId is dropped instead of
                // invoking the closed session's handler.
                Throwable failure = quarantined ? getQuarantineException()
                        : getConnectionBrokenException("session closed");
                tcpConnection.failAsyncCallbacksForSession(id, failure);
            } catch (Throwable e) {
                error = appendError(error, e);
            }
            try {
                Scheduler s = getScheduler();
                if (s != null)
                    removeSessionFromScheduler(s);
            } catch (Throwable e) {
                error = appendError(error, e);
            }
            try {
                super.close();
            } catch (Throwable e) {
                error = appendError(error, e);
            } finally {
                sessionClosed = true;
            }
            // Only an exclusive connection may be closed together with its session;
            // a shared connection may carry other sessions that must stay alive.
            if (closeTcp && !tcpConnection.isShared()) {
                try {
                    tcpConnection.close();
                } catch (Throwable e) {
                    error = appendError(error, e);
                }
            }
            return error;
        }
    }

    private static Throwable appendError(Throwable error, Throwable e) {
        if (error == null)
            return e;
        if (error != e)
            error.addSuppressed(e);
        return error;
    }

    // 等待调度器执行任务的超时。这里**必须有界**：实测偶发情况下客户端调度线程全都停在
    // NioEventLoop.select 上、任务队列不推进，而无超时的 latch.await() 会让调用方永久阻塞 ——
    // 关连接时就会把整个测试套件挂死(每次都要等满 300 秒超时才报错，且当时没有任何线程栈可看)。
    public static final long SCHEDULER_TASK_TIMEOUT_MS = 10_000;

    /**
     * 等待调度器完成任务，超时抛明确异常。绝不允许无限等待：调用方(比如关连接)宁可失败，
     * 也不能把线程永久挂住。
     */
    public static void awaitOrThrow(CountDownLatch latch, long timeoutMs, String operation)
            throws InterruptedException {
        if (latch.await(timeoutMs, TimeUnit.MILLISECONDS))
            return;
        throw DbException.get(ErrorCode.GENERAL_ERROR_1, "Timeout " + timeoutMs
                + " ms waiting for session scheduler to run: " + operation);
    }

    public Trace getTrace() {
        return trace;
    }

    /**
     * Write the operation to the trace system if debug trace is enabled.
     *
     * @param operation the operation performed
     * @param id the id of the operation
     */
    public void traceOperation(String operation, int id) {
        if (trace.isDebugEnabled()) {
            trace.debug("{0} {1}", operation, id);
        }
    }

    @Override
    public DataHandler getDataHandler() {
        return dataHandler;
    }

    @Override
    public int readLob(long lobId, byte[] hmac, long offset, byte[] buff, int off, int length) {
        try {
            AsyncCallback<Integer> ac = createCallback();
            final AtomicBoolean completed = new AtomicBoolean();
            execute(false, ac, () -> {
                Future<LobReadAck> future;
                try {
                    future = this.<LobReadAck> send(new LobRead(lobId, hmac, offset, length));
                } catch (Throwable t) {
                    completeLob(ac, completed, t);
                    return;
                }
                if (future == null) {
                    completeLob(ac, completed, DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                            "LobRead send did not return a future"));
                    return;
                }
                future.onComplete(ar -> {
                    try {
                        if (ar.isSucceeded()) {
                            LobReadAck ack = ar.getResult();
                            if (ack != null && ack.buff != null && ack.buff.length > 0) {
                                System.arraycopy(ack.buff, 0, buff, off, ack.buff.length);
                                completeLob(ac, completed, ack.buff.length);
                            } else {
                                // 读到末尾，服务端返回0个字节，这里也要结束回调，否则调用者会一直等下去
                                completeLob(ac, completed, 0);
                            }
                        } else {
                            completeLob(ac, completed, ar.getCause());
                        }
                    } catch (Throwable t) {
                        completeLob(ac, completed, t);
                    }
                });
            });
            return ac.get();
        } catch (Exception e) {
            handleException(e);
        }
        return -1;
    }

    private static void completeLob(AsyncCallback<Integer> ac, AtomicBoolean completed,
            Throwable error) {
        if (completed.compareAndSet(false, true)) {
            if (error != null)
                ac.setAsyncResult(error);
            else
                ac.setAsyncResult(0);
        }
    }

    private static void completeLob(AsyncCallback<Integer> ac, AtomicBoolean completed, int value) {
        if (completed.compareAndSet(false, true))
            ac.setAsyncResult(value);
    }

    @Override
    public ConnectionInfo getConnectionInfo() {
        return ci;
    }

    @Override
    public void setNetworkTimeout(int milliseconds) {
        ci.setNetworkTimeout(milliseconds);
    }

    @Override
    public int getNetworkTimeout() {
        return ci.getNetworkTimeout();
    }

    @Override
    public <R, P extends AckPacket> Future<R> send(Packet packet,
            AckPacketHandler<R, P> ackPacketHandler) {
        int packetId = getNextId();
        return send(packet, packetId, ackPacketHandler);
    }

    public <R, P extends AckPacket> Future<R> send(Packet packet,
            AckPacketHandler<R, P> ackPacketHandler, Runnable onEncoded, Runnable onFinished) {
        return send(packet, ackPacketHandler, onEncoded, onFinished, null);
    }

    private <R, P extends AckPacket> Future<R> send(Packet packet,
            AckPacketHandler<R, P> ackPacketHandler, Runnable onEncoded, Runnable onFinished,
            AtomicBoolean cancelFlag) {
        int packetId = getNextId();
        return send(packet, packetId, ackPacketHandler, onEncoded, onFinished, cancelFlag);
    }

    @Override
    public <R, P extends AckPacket> Future<R> send(Packet packet, int packetId,
            AckPacketHandler<R, P> ackPacketHandler) {
        return send(packet, packetId, ackPacketHandler, null, null);
    }

    /**
     * Send a packet and bind caller-owned state to the actual encode task:
     * {@code onEncoded} runs on the thread that encodes the packet, only after a
     * successful encode/flush; {@code onFinished} runs exactly once after the encode
     * attempt completes, or after a queued task is cancelled before it ever encodes.
     */
    public <R, P extends AckPacket> Future<R> send(Packet packet, int packetId,
            AckPacketHandler<R, P> ackPacketHandler, Runnable onEncoded, Runnable onFinished) {
        return send(packet, packetId, ackPacketHandler, onEncoded, onFinished, null);
    }

    /**
     * Send a packet carrying a caller-owned cancel flag. The flag is checked and
     * published atomically with the encode claim so a caller that already timed
     * out can never have its packet encoded late.
     */
    public <R, P extends AckPacket> Future<R> sendWithCancelFlag(Packet packet, int packetId,
            AckPacketHandler<R, P> ackPacketHandler, AtomicBoolean cancelFlag) {
        return send(packet, packetId, ackPacketHandler, null, null, cancelFlag);
    }

    /**
     * Cancel a pending packet callback for a timed-out synchronous transaction
     * statement. Returns the atomic cancellation outcome; ENCODING/ENCODED means
     * the packet may have been (or is being) written and the caller must isolate
     * the connection instead of treating the operation as cancelled.
     */
    public TcpClientConnection.CancelOutcome cancelPendingCallback(int packetId, Throwable error,
            AtomicBoolean cancelFlag) {
        return tcpConnection.cancelAsyncCallback(packetId, error, cancelFlag);
    }

    /**
     * Isolate a connection after a synchronous transaction statement could not be
     * cancelled before encoding. Closing the connection prevents a later
     * request/response on the same stream from observing ambiguous COMMIT/ROLLBACK
     * state after the caller already received a timeout.
     */
    public void isolateAfterTransactionCancelRace(int packetId, Throwable error) {
        if (tcpConnection.isShared()) {
            // A shared TCP connection may carry other sessions: isolate only this
            // session (and notify the server via an ordered SessionClose task)
            // instead of closing the socket for everyone.
            isolateSharedSessionAsync(packetId, error);
            return;
        }
        quarantine("transaction statement timeout after encode claim, packetId=" + packetId);
        Throwable pending = tcpConnection.getPendingException();
        if (pending == null)
            tcpConnection.handleException(new IOException("transaction statement timeout after"
                    + " encode claim, packetId=" + packetId, error));
        try {
            tcpConnection.close();
        } catch (Throwable ignored) {
        }
    }

    private void isolateSharedSessionAsync(int packetId, Throwable error) {
        synchronized (this) {
            if (sessionClosed)
                return;
            closing = true;
        }
        Scheduler scheduler = getScheduler();
        if (scheduler == null || !scheduler.isStarted() || scheduler.isStopped()) {
            cleanupSharedIsolationFallback(packetId);
            return;
        }
        AsyncCallback<Void> ac = createCallback();
        ac.onComplete(ar -> {
            if (ar != null && ar.isFailed()) {
                cleanupSharedIsolationFallback(packetId);
            } else {
                synchronized (ClientSession.this) {
                    if (sessionClosed) {
                        closing = false;
                        notifyAll();
                    }
                }
            }
        });
        closeTaskBypass.set(Boolean.TRUE);
        boolean fallback = false;
        try {
            execute(true, ac, () -> runCloseTask(ac), true);
            AsyncResult<Void> result = ac.getAsyncResult();
            fallback = result != null && !result.isSucceeded();
            scheduler = getScheduler();
            if (!fallback && (scheduler == null || !scheduler.isStarted()
                    || scheduler.isStopped())) {
                synchronized (this) {
                    fallback = !sessionClosed;
                }
            }
            if (!fallback) {
                SHARED_ISOLATION_WATCHDOG.schedule(() -> {
                    boolean needsCleanup;
                    synchronized (ClientSession.this) {
                        needsCleanup = closing && !sessionClosed;
                    }
                    if (needsCleanup)
                        cleanupSharedIsolationFallback(packetId);
                }, SCHEDULER_TASK_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            }
        } catch (Throwable t) {
            fallback = true;
        } finally {
            closeTaskBypass.remove();
            if (fallback) {
                // If the scheduler is already gone, execute() swallows the
                // submission failure into ac. close() would早退 because
                // closing=true was set above, so clean resources directly.
                cleanupSharedIsolationFallback(packetId);
            }
        }
    }

    private boolean cleanupSharedIsolationFallback(int packetId) {
        if (!sharedIsolationFallbackClaimed.compareAndSet(false, true)) {
            return false;
        }
        synchronized (this) {
            if (sessionClosed && resourcesClosed) {
                closing = false;
                notifyAll();
                return false;
            }
        }
        boolean cleaned = false;
        try {
            cleanupSessionResourcesAndTrace(null, false);
            cleaned = true;
        } catch (Throwable ignore) {
        } finally {
            synchronized (this) {
                sessionClosed = true;
                resourcesClosed = true;
                closing = false;
                notifyAll();
            }
        }
        if (cleaned)
            scheduleCompensatingSessionClose();
        return cleaned;
    }

    /**
     * The local fallback removed this session's scheduler info, which also
     * rejects the queued close task. When the shared TCP connection is still
     * alive and its scheduler later recovers, send the missing SessionClose as
     * a compensation task so the server does not keep the session/transaction
     * forever.
     */
    private void scheduleCompensatingSessionClose() {
        if (!tcpConnection.isShared() || tcpConnection.isClosed())
            return;
        if (orphanCloseWithoutSessionClose)
            return;
        if (serverCloseSent)
            return;
        if (!sessionCloseCompensated.compareAndSet(false, true))
            return;
        AsyncTask task = () -> {
            if (tcpConnection.isClosed() || switchingToNio || switchingToBio
                    || serverCloseSent)
                return;
            try {
                tryDirectSessionClose(false);
            } catch (Throwable ignore) {
            }
        };
        Scheduler s = getScheduler();
        if (s == null) {
            tryDirectSessionCloseBlocking();
            return;
        }
        if (s.isStopped() && s instanceof ClientScheduler) {
            ClientScheduler cs = (ClientScheduler) s;
            if (cs.submitStopTask(task)) {
                return;
            }
            if (cs.isStartSucceeded()) {
                cs.awaitStopFinished(2000);
            }
            tryDirectSessionCloseBlocking();
            return;
        }
        if (!s.isStarted() && !s.isStopped()) {
            tryDirectSessionCloseBlocking();
            return;
        }
        try {
            s.handle(task);
        } catch (Throwable ignore) {
            if (s instanceof ClientScheduler) {
                ClientScheduler cs = (ClientScheduler) s;
                if (cs.submitStopTask(task)) {
                    return;
                }
                if (cs.isStartSucceeded()) {
                    cs.awaitStopFinished(2000);
                }
            }
            tryDirectSessionCloseBlocking();
        }
    }

    private boolean canDirectWriteNow() {
        WritableChannel wc = tcpConnection.getWritableChannel();
        if (wc instanceof NioWritableChannel) {
            NioWritableChannel nwc = (NioWritableChannel) wc;
            if (nwc.getEventLoop() != null && !nwc.isEventLoopRegistered()) {
                // Writing through an unregistered/dead selection key triggers
                // handleChannelFailure and closes the whole shared connection.
                return false;
            }
        }
        if (isCurrentScheduler()) {
            return true;
        }
        if (wc == null || wc.isBio()) {
            return true;
        }
        // Non-NIO test/custom channels carry their own connection/buffer lock;
        // direct writes are serialized by NetBuffer.getWriteLock().
        if (!(wc instanceof NioWritableChannel)) {
            return true;
        }
        Scheduler s = getScheduler();
        if (s == null) {
            return true;
        }
        int state = s.getLifecycleState();
        if (state == SchedulerBase.LIFECYCLE_NEVER_STARTED
                || state == SchedulerBase.LIFECYCLE_STOPPED) {
            // A NioWritableChannel still bound to an event loop may only be
            // written from that loop's thread. Even if the scheduler never
            // started or has stopped, writing through its dead event loop can
            // close the shared TCP connection and sibling sessions.
            if (((NioWritableChannel) wc).getEventLoop() != null) {
                return false;
            }
            if (state == SchedulerBase.LIFECYCLE_NEVER_STARTED) {
                return true;
            }
            if (s instanceof ClientScheduler) {
                ClientScheduler cs = (ClientScheduler) s;
                return cs.isStopFinished() || cs.isStopCompleted() || !cs.isStartSucceeded();
            }
            if (s instanceof SchedulerBase) {
                return ((SchedulerBase) s).isStopCompleted() || !s.isStartSucceeded();
            }
            Thread st = s.getThread();
            return st != null && !st.isAlive();
        }
        // The scheduler is running: only its own thread may touch NIO channel
        // state.
        return false;
    }

    private void tryDirectSessionClose() {
        tryDirectSessionClose(false);
    }

    private void tryDirectSessionCloseBlocking() {
        tryDirectSessionClose(true);
    }

    private boolean tryDirectSessionClose(boolean blocking) {
        if (tcpConnection.isClosed() || serverCloseSent)
            return true;
        if (switchingToNio || switchingToBio) {
            scheduleAsyncDirectSessionCloseRetry();
            return false;
        }
        if (!canDirectWriteNow()) {
            scheduleAsyncDirectSessionCloseRetry();
            return false;
        }
        ReentrantLock writeLock = getWriteLock();
        boolean locked = false;
        try {
            if (blocking) {
                try {
                    locked = writeLock.tryLock(3500, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    scheduleAsyncDirectSessionCloseRetry();
                    return false;
                }
                if (!locked) {
                    scheduleAsyncDirectSessionCloseRetry();
                    return false;
                }
            } else {
                try {
                    locked = writeLock.tryLock(100, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    scheduleAsyncDirectSessionCloseRetry();
                    return false;
                }
            }
            if (!locked) {
                scheduleAsyncDirectSessionCloseRetry();
                return false;
            }
            if (tcpConnection.isClosed() || serverCloseSent)
                return true;
            if (switchingToNio || switchingToBio || !canDirectWriteNow()) {
                scheduleAsyncDirectSessionCloseRetry();
                return false;
            }
            writeSessionCloseDirect();
            return serverCloseSent;
        } catch (Throwable ignore) {
            scheduleAsyncDirectSessionCloseRetry();
            return false;
        } finally {
            if (locked) {
                writeLock.unlock();
            }
        }
    }

    private void scheduleAsyncDirectSessionCloseRetry() {
        if (tcpConnection.isClosed() || serverCloseSent) {
            return;
        }
        if (directCloseRetryAttempts.get() >= MAX_DIRECT_CLOSE_RETRY_ATTEMPTS) {
            return;
        }
        if (!directCloseRetryScheduled.compareAndSet(false, true)) {
            return;
        }
        try {
            SHARED_ISOLATION_WATCHDOG.schedule(() -> {
                directCloseRetryScheduled.set(false);
                if (tcpConnection.isClosed() || serverCloseSent) {
                    return;
                }
                directCloseRetryAttempts.incrementAndGet();
                Scheduler s = getScheduler();
                if (s != null && s.isStarted() && !s.isStopped()) {
                    AsyncTask task = () -> {
                        if (!tcpConnection.isClosed() && !serverCloseSent) {
                            try {
                                tryDirectSessionClose(false);
                            } catch (Throwable ignore) {
                            }
                        }
                        if (!tcpConnection.isClosed() && !serverCloseSent) {
                            scheduleAsyncDirectSessionCloseRetry();
                        }
                    };
                    try {
                        s.handle(task);
                        return;
                    } catch (Throwable ignore) {
                    }
                }
                if (!tryDirectSessionClose(false)) {
                    scheduleAsyncDirectSessionCloseRetry();
                }
            }, 150L, TimeUnit.MILLISECONDS);
        } catch (Throwable ignore) {
            directCloseRetryScheduled.set(false);
        }
    }

    private <R, P extends AckPacket> Future<R> send(Packet packet, int packetId,
            AckPacketHandler<R, P> ackPacketHandler, Runnable onEncoded, Runnable onFinished,
            AtomicBoolean cancelFlag) {
        final AtomicBoolean finished = new AtomicBoolean();
        final Runnable finish = () -> {
            if (finished.compareAndSet(false, true))
                runCallbackQuietly(onFinished);
        };
        if (switchingToNio && !isCurrentScheduler()) {
            ToNioOutcome outcome;
            synchronized (this) {
                outcome = switchingToNio ? currentToNioOutcome : null;
            }
            if (outcome != null) {
                long waitTimeoutMs = getRegisterWaitTimeoutMs()
                        + SCHEDULER_TASK_TIMEOUT_MS + 1_000;
                if (!awaitToNioOutcome(outcome, waitTimeoutMs)) {
                    finish.run();
                    throw DbException.get(ErrorCode.NETWORK_TIMEOUT_1,
                            "Timeout " + waitTimeoutMs
                                    + " ms waiting for concurrent switch to NIO mode");
                }
            }
        }
        if (isBio() || isCurrentScheduler()) {
            try {
                return sendDirect(packet, packetId, ackPacketHandler, onEncoded, cancelFlag);
            } finally {
                finish.run();
            }
        }
        if (!isShared() && switchingToBio) {
            // Do not queue a send task into a session info that is temporarily
            // detached during the NIO -> BIO switch. Wait for the shared
            // outcome and, when the switch succeeded, send directly in BIO mode.
            awaitToBioTransition(getBioSwitchWaitTimeoutMs());
            if (isBio()) {
                try {
                    return sendDirect(packet, packetId, ackPacketHandler, onEncoded, cancelFlag);
                } finally {
                    finish.run();
                }
            }
            if (switchingToBio) {
                finish.run();
                throw DbException.get(ErrorCode.NETWORK_TIMEOUT_1,
                        "Timeout waiting for concurrent switch to BIO mode");
            }
        }
        return sendViaScheduler(packet, packetId, ackPacketHandler, onEncoded, finish, cancelFlag);
    }

    private boolean isCurrentScheduler() {
        if (!SchedulerThread.isScheduler())
            return false;
        Scheduler s = getScheduler();
        if (s == null)
            return false;
        SchedulerThread schedulerThread = s.getThread();
        if (schedulerThread != null)
            return Thread.currentThread() == schedulerThread;
        return SchedulerThread.currentScheduler() == s;
    }

    // 所有协议写操作必须在 BIO 线程或会话所属调度线程中完成。
    // 非 BIO 会话从外部线程调用时，投递到该会话的调度线程执行整段 encode+flush，
    // 不在调用线程碰共享的 TransferOutputStream/NetBuffer。
    private <R, P extends AckPacket> Future<R> sendViaScheduler(Packet packet, int packetId,
            AckPacketHandler<R, P> ackPacketHandler, Runnable onEncoded, Runnable finish,
            AtomicBoolean cancelFlag) {
        if (quarantined) {
            finish.run();
            throw getQuarantineException();
        }
        final boolean hasAck = packet.getAckType() != PacketType.VOID;
        final boolean otherSchedulerCaller = SchedulerThread.isScheduler();
        final AsyncCallback<R> resultCallback = AsyncCallback.createConcurrentCallback();
        final AtomicBoolean completed = new AtomicBoolean();
        // ACK completion is staged here and published only after finish.run() so a
        // caller observing the returned future also observes onFinished (and LOB /
        // resource lifetimes stay ordered).
        final AtomicBoolean taskFinished = new AtomicBoolean();
        final AtomicReference<AsyncResult<R>> deferredResult = new AtomicReference<>();
        final CountDownLatch dispatched = new CountDownLatch(1);
        final AtomicReference<Throwable> sendError = new AtomicReference<>();
        // PENDING -> RUNNING is owned by the queued task; a timed-out caller may
        // atomically move PENDING -> CANCELLED so a late task never encodes the packet.
        final AtomicInteger state = new AtomicInteger(SEND_TASK_PENDING);
        final Runnable rejectTask = () -> {
            if (!state.compareAndSet(SEND_TASK_PENDING, SEND_TASK_CANCELLED))
                return;
            if (hasAck)
                tcpConnection.discardCancelledCallback(packetId);
            finish.run();
            taskFinished.set(true);
            Throwable rejection = getSessionClosedException();
            sendError.compareAndSet(null, rejection);
            completeSendError(resultCallback, completed, rejection);
            dispatched.countDown();
        };
        final AsyncTask task = () -> {
            if (!state.compareAndSet(SEND_TASK_PENDING, SEND_TASK_RUNNING)) {
                if (hasAck)
                    tcpConnection.discardCancelledCallback(packetId);
                finish.run();
                taskFinished.set(true);
                dispatched.countDown();
                return;
            }
            try {
                if (isSessionClosedForTask()) {
                    if (hasAck)
                        tcpConnection.discardCancelledCallback(packetId);
                    throw getSessionClosedException();
                }
                if (cancelFlag != null && cancelFlag.get()) {
                    if (hasAck)
                        tcpConnection.discardCancelledCallback(packetId);
                    throw getCancelledSendException(packet);
                }
                Future<R> direct = sendDirect(packet, packetId, ackPacketHandler, onEncoded,
                        cancelFlag);
                if (hasAck) {
                    if (direct != null) {
                        direct.onComplete(ar -> {
                            deferredResult.set(ar);
                            if (taskFinished.get() && completed.compareAndSet(false, true))
                                resultCallback.setAsyncResult(ar);
                        });
                    } else {
                        AsyncResult<R> nullResult = new AsyncResult<>();
                        nullResult.setResult((R) null);
                        deferredResult.compareAndSet(null, nullResult);
                    }
                } else {
                    // VOID: completion is published after finish.run() below so a
                    // caller observing the returned future also observes onFinished.
                }
            } catch (Throwable t) {
                if (hasAck)
                    tcpConnection.discardCancelledCallback(packetId);
                sendError.set(t);
                if (otherSchedulerCaller && !hasAck && trace != null) {
                    trace.error(t, "failed to send " + packet.getType() + " asynchronously");
                }
            } finally {
                finish.run();
                taskFinished.set(true);
                if (!hasAck) {
                    // VOID: complete the future as well so foreign-scheduler callers can
                    // observe encode failures instead of receiving null and losing them.
                    Throwable error = sendError.get();
                    if (error == null)
                        completeSendValue(resultCallback, completed, (R) null);
                    else
                        completeSendError(resultCallback, completed, error);
                } else if (!completed.get()) {
                    // Publish the staged ACK outcome (success, direct future failure,
                    // or pre-send error) only after onFinished has run.
                    Throwable error = sendError.get();
                    if (error != null) {
                        completeSendError(resultCallback, completed, error);
                    } else {
                        AsyncResult<R> ar = deferredResult.get();
                        if (ar != null && completed.compareAndSet(false, true))
                            resultCallback.setAsyncResult(ar);
                    }
                }
                state.set(SEND_TASK_DONE);
                dispatched.countDown();
            }
        };
        Throwable submitError = null;
        SessionInfo submitInfo = null;
        Object queuedToken = null;
        try {
            Scheduler scheduler = getScheduler();
            SessionInfo si = getSessionInfo();
            if (scheduler == null || si == null) {
                throw DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                        "session scheduler is not available");
            }
            checkClosed();
            submitInfo = si;
            queuedToken = submitSessionTaskWithToken(si, task, rejectTask);
            if (queuedToken == null)
                throw getSessionClosedException();
            try {
                scheduler.wakeUp();
            } catch (Throwable t) {
                submitError = t;
            }
        } catch (Throwable t) {
            submitError = t;
        }
        if (submitError != null) {
            if (state.compareAndSet(SEND_TASK_PENDING, SEND_TASK_CANCELLED)) {
                removeQueuedSessionTask(submitInfo, queuedToken);
                if (hasAck)
                    tcpConnection.discardCancelledCallback(packetId);
                finish.run();
                taskFinished.set(true);
                if (hasAck) {
                    completeSendError(resultCallback, completed, submitError);
                    return resultCallback;
                }
                throw convertSendFailure(submitError);
            }
            if (state.get() == SEND_TASK_CANCELLED) {
                // The queued task was rejected by close/removal after submit; wait
                // briefly for the rejection callback to publish the failure.
                try {
                    dispatched.await(1_000L, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            // Otherwise the task already started (RUNNING) or finished: wakeUp's
            // failure must not close caller state while the packet may still be
            // encoded. Fall through and observe the task outcome.
        }
        // 已经在本会话调度线程上的调用不会走到这里；其他调度线程不能阻塞等待，
        // 否则可能和目标任务互相等待。任务已按会话队列 FIFO 投递，顺序仍然保持。
        if (otherSchedulerCaller) {
            // 其他调度线程不能阻塞，统一返回回调；VOID 包也返回非 null 的 Future，
            // 这样排队任务失败/超时时错误可以被调用方观察到。
            return resultCallback;
        }
        try {
            long timeoutMs = getSendDispatchTimeoutMs();
            if (!dispatched.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                if (state.compareAndSet(SEND_TASK_PENDING, SEND_TASK_CANCELLED)) {
                    removeQueuedSessionTask(submitInfo, queuedToken);
                    if (hasAck)
                        tcpConnection.discardCancelledCallback(packetId);
                    finish.run();
                    taskFinished.set(true);
                    DbException timeout = DbException.get(ErrorCode.NETWORK_TIMEOUT_1,
                            "Timeout " + timeoutMs
                                    + " ms waiting for session scheduler to send " + packet.getType());
                    if (hasAck) {
                        completeSendError(resultCallback, completed, timeout);
                        return resultCallback;
                    }
                    throw timeout;
                }
                int currentState = state.get();
                if (currentState == SEND_TASK_RUNNING) {
                    // Never fail a caller while the packet is already being encoded:
                    // return the direct/result future and let the running task own
                    // finish (e.g. keeping LOB snapshots alive until encode ends).
                    return resultCallback;
                }
                if (currentState == SEND_TASK_CANCELLED) {
                    try {
                        dispatched.await(1_000L, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (state.compareAndSet(SEND_TASK_PENDING, SEND_TASK_CANCELLED)) {
                removeQueuedSessionTask(submitInfo, queuedToken);
                if (hasAck)
                    tcpConnection.discardCancelledCallback(packetId);
                finish.run();
                taskFinished.set(true);
                DbException interrupted = DbException.convert(e);
                if (hasAck) {
                    completeSendError(resultCallback, completed, interrupted);
                    return resultCallback;
                }
                throw interrupted;
            }
            if (state.get() == SEND_TASK_RUNNING) {
                return resultCallback;
            }
        }
        Throwable error = sendError.get();
        if (error != null) {
            completeSendError(resultCallback, completed, error);
            if (hasAck)
                return resultCallback;
            // 与直接发送的语义保持一致：sendDirect 对带 ack 的包在 try 内捕获，
            // 只有前置检查失败才会抛到调用方。
            throw convertSendFailure(error);
        }
        if (state.get() == SEND_TASK_CANCELLED) {
            // Rejected concurrently after dispatch; surface a deterministic failure
            // instead of pretending the send succeeded.
            DbException cancelled = getSessionClosedException();
            completeSendError(resultCallback, completed, cancelled);
            if (hasAck)
                return resultCallback;
            throw cancelled;
        }
        if (!hasAck)
            return null;
        return resultCallback;
    }

    private static final int SEND_TASK_PENDING = 0;
    private static final int SEND_TASK_RUNNING = 1;
    private static final int SEND_TASK_CANCELLED = 2;
    private static final int SEND_TASK_DONE = 3;

    // 外部线程投递协议发送的有界等待时间。调度线程只做短小的 encode+flush，
    // 不能像 close 那样等满 10 秒，否则阻塞调度器场景下 JDBC 调用会长时间挂住。
    // 这个等待与 ack 响应超时(networkTimeout)分离：networkTimeout 只控制等待响应，
    // 较小的 networkTimeout 不能让健康但繁忙的调度器被误判为投递失败。
    private static final long SEND_DISPATCH_TIMEOUT_MS = 2_000;
    private static final String SEND_DISPATCH_TIMEOUT_PROPERTY = "lealone.client.send_dispatch_timeout_ms";

    private long getSendDispatchTimeoutMs() {
        String value = System.getProperty(SEND_DISPATCH_TIMEOUT_PROPERTY);
        if (value != null) {
            try {
                long timeout = Long.parseLong(value);
                if (timeout > 0)
                    return timeout;
            } catch (NumberFormatException ignored) {
            }
        }
        return SEND_DISPATCH_TIMEOUT_MS;
    }

    private static <T> void completeSendValue(AsyncCallback<T> ac, AtomicBoolean completed,
            T value) {
        if (completed.compareAndSet(false, true))
            ac.setAsyncResult(value);
    }

    private static <T> void completeSendError(AsyncCallback<T> ac, AtomicBoolean completed,
            Throwable error) {
        if (completed.compareAndSet(false, true))
            ac.setAsyncResult(error);
    }

    private void runCallbackQuietly(Runnable callback) {
        if (callback == null)
            return;
        try {
            callback.run();
        } catch (Throwable t) {
            if (trace != null)
                trace.error(t, "send callback");
        }
    }

    private static DbException convertSendFailure(Throwable t) {
        if (t instanceof DbException)
            return (DbException) t;
        return DbException.convert(t);
    }

    private static DbException getCancelledSendException(Packet packet) {
        return DbException.get(ErrorCode.NETWORK_TIMEOUT_1,
                "send cancelled before encoding " + packet.getType());
    }

    private <R, P extends AckPacket> Future<R> sendDirect(Packet packet, int packetId,
            AckPacketHandler<R, P> ackPacketHandler) {
        return sendDirect(packet, packetId, ackPacketHandler, null, null);
    }

    private <R, P extends AckPacket> Future<R> sendDirect(Packet packet, int packetId,
            AckPacketHandler<R, P> ackPacketHandler, Runnable onEncoded) {
        return sendDirect(packet, packetId, ackPacketHandler, onEncoded, null);
    }

    private <R, P extends AckPacket> Future<R> sendDirect(Packet packet, int packetId,
            AckPacketHandler<R, P> ackPacketHandler, Runnable onEncoded,
            AtomicBoolean cancelFlag) {
        if (DbException.ASSERT) {
            DbException.assertTrue(isBio() || isCurrentScheduler());
        }
        traceOperation(packet.getType().name(), packetId);
        if (quarantined)
            throw getQuarantineException();
        AckAsyncCallback<R, P> ac = null;
        boolean encodeClaimed = false;
        boolean encodeFinished = false;
        boolean readBio = false;
        ReentrantLock writeLock = getWriteLock();
        writeLock.lock();
        try {
            if (switchingToNio || (!isBio() && !isCurrentScheduler())) {
                throw DbException.get(ErrorCode.NETWORK_TIMEOUT_1,
                        "session switched to NIO mode during direct send");
            }
        try {
            boolean hasAck = packet.getAckType() != PacketType.VOID;
            if (hasAck) {
                if (cancelFlag != null && cancelFlag.get()) {
                    // This packet id may already have a pre-registration
                    // cancellation recorded by the timing-out caller; the task
                    // will never register a callback for it, so consume it.
                    tcpConnection.discardCancelledCallback(packetId);
                    throw getCancelledSendException(packet);
                }
                tcpConnection.markCallbackPendingRegistration(packetId);
                try {
                    ac = new AckAsyncCallback<>(packet, ackPacketHandler, this);
                    tcpConnection.addAsyncCallback(id, packetId, ac);
                } finally {
                    tcpConnection.clearCallbackPendingRegistration(packetId);
                }
                if (ac.getAsyncResult() != null) {
                    // The packetId was cancelled/failed before addAsyncCallback()
                    // registered it (for example a sync transaction timeout while
                    // addAsyncCallback was blocked). The callback is already failed;
                    // do not encode or write the cancelled COMMIT/ROLLBACK packet.
                    return ac;
                }
            }
            // Atomically claim permission to encode against a concurrent
            // timeout cancellation. A cancelled/removed callback must never be
            // followed by an encode; once the claim succeeds, a concurrent
            // cancellation reports ENCODING/ENCODED and the connection is
            // isolated instead of silently cancelling a possibly written packet.
            if (hasAck || cancelFlag != null) {
                if (!tcpConnection.beginPacketEncode(packetId, ac, cancelFlag))
                    throw getCancelledSendException(packet);
                encodeClaimed = true;
            }
            // Capture the output stream once: a concurrent transition must never
            // redirect the flush of an already-encoded header/payload to a new
            // stream/buffer.
            TransferOutputStream stream = out;
            stream.writeRequestHeader(this, packetId, packet.getType());
            packet.encode(stream, getProtocolVersion());
            stream.flush();
            if (encodeClaimed) {
                tcpConnection.finishPacketEncode(packetId, true, ac);
                encodeFinished = true;
            }
            notePacketEncoded(packet);
            FlushResult flushResult = FlushResult.FLUSHED;
            if (packet instanceof SessionSetAutoCommit || onEncoded != null) {
                // NIO batch mode only queues the write; force it out and confirm
                // the channel has no pending buffers before onEncoded publishes
                // local state (autoCommitState). A real write failure must fail
                // send()/setAutoCommit() synchronously instead of surfacing as a
                // later pendingException.
                WritableChannel wc = tcpConnection.getWritableChannel();
                Runnable drainedCallback = null;
                if (onEncoded != null) {
                    drainedCallback = () -> {
                        if (sessionClosed || closing || quarantined || tcpConnection.isClosed()
                                || tcpConnection.getPendingException() != null)
                            return;
                        runCallbackQuietly(onEncoded);
                    };
                }
                flushResult = wc.flushPendingWritesResult(drainedCallback);
                if (flushResult == FlushResult.FAILED) {
                    Throwable pending = tcpConnection.getPendingException();
                    if (pending == null && !tcpConnection.isClosed() && !wc.isClosed()) {
                        // Pending buffers could not be confirmed as written; close
                        // the connection so client and server cannot diverge on the
                        // local state this packet carries.
                        tcpConnection.handleException(new IOException(
                                "failed to confirm write of " + packet.getType()));
                        if (!tcpConnection.isClosed()) {
                            try {
                                tcpConnection.close();
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                    checkWriteFailureAfterFlush(packet);
                    throw DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                            "failed to confirm write of " + packet.getType());
                }
            }
            // NioWritableChannel / NioEventLoop record socket write failures in
            // pendingException (or close the channel) instead of throwing through
            // flush(); check before publishing any success state (onEncoded /
            // autoCommitState).
            checkWriteFailureAfterFlush(packet);
            // Under normal NIO backpressure the packet stays queued in order and
            // onEncoded runs from the write-drained callback once the socket has
            // actually accepted the bytes.
            if (onEncoded != null && flushResult != FlushResult.BACKPRESSURE)
                runCallbackQuietly(onEncoded);
            if (ac != null && isBio)
                readBio = true;
        } catch (Throwable e) {
            if (encodeClaimed && !encodeFinished)
                tcpConnection.finishPacketEncode(packetId, false, ac);
            if (ac != null) {
                tcpConnection.failAsyncCallback(packetId, ac, e);
            } else {
                handleException(e);
            }
        }
        } finally {
            writeLock.unlock();
        }
        if (readBio) {
            try {
                tcpConnection.getWritableChannel().read();
            } catch (Throwable e) {
                if (ac != null) {
                    tcpConnection.failAsyncCallback(packetId, ac, e);
                } else {
                    handleException(e);
                }
            }
        }
        return ac;
    }

    private void checkWriteFailureAfterFlush(Packet packet) {
        Throwable pending = tcpConnection.getPendingException();
        if (pending == null && !tcpConnection.isClosed()
                && !tcpConnection.getWritableChannel().isClosed())
            return;
        if (pending instanceof DbException)
            throw (DbException) pending;
        String msg = "failed to write " + packet.getType();
        if (pending == null)
            msg = tcpConnection.getWritableChannel().getHost() + " " + msg + ": connection closed";
        throw DbException.get(ErrorCode.CONNECTION_BROKEN_1, pending, msg);
    }

    // 外部插件会用到，所以独立出一个public方法
    public void removeAsyncCallback(int packetId) {
        tcpConnection.removeAsyncCallback(packetId);
    }

    public void failAsyncCallback(int packetId, Throwable e) {
        tcpConnection.failAsyncCallback(packetId, e);
    }

    @Override
    public <T> AsyncCallback<T> createCallback() {
        if (SchedulerThread.isScheduler())
            return AsyncCallback.createSingleThreadCallback();
        else if (isShared() || isVirtualThread())
            return AsyncCallback.createConcurrentCallback();
        else
            return AsyncCallback.createSingleThreadCallback();
    }

    @Override
    public <T> AsyncCallback<T> createCallback(boolean async) {
        if (SchedulerThread.isScheduler())
            return AsyncCallback.createSingleThreadCallback();
        else if (isShared() || async || isVirtualThread())
            return AsyncCallback.createConcurrentCallback();
        else
            return AsyncCallback.createSingleThreadCallback();
    }

    private boolean isShared() {
        return tcpConnection.isShared();
    }

    private boolean isBio() {
        return isBio;
    }

    // 取消运行中的toBio后最多等多久让任务走完回滚再向调用方返回超时
    private static final long TO_BIO_ROLLBACK_WAIT_MS = 1_000;
    // toBio must not carry queued NIO write buffers into BIO mode. Wait
    // boundedly for backpressured buffers to drain before deregistering the
    // channel; if they do not drain, fail the switch and keep NIO active.
    private static final long TO_BIO_FLUSH_TIMEOUT_MS = 2_000;

    private static final int TO_BIO_PENDING = 0;
    private static final int TO_BIO_RUNNING = 1;
    private static final int TO_BIO_COMPLETED = 2;
    private static final int TO_BIO_FAILED = 3;
    private static final int TO_BIO_CANCELLED = 4;

    private static final class ToBioOutcome {
        final AtomicInteger state = new AtomicInteger(TO_BIO_PENDING);
        final AtomicReference<Throwable> error = new AtomicReference<>();
        // The scheduler-side switch task completion. The owning toBio() caller
        // waits on this; other callers wait on 'done', which the owner only
        // counts down after publishing the final state/error and clearing
        // switchingToBio.
        final CountDownLatch taskDone = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(1);
        // True when the owner is this session's own close task (close() marks
        // closing=true before submitting its task). Only that transition may
        // proceed while closing; regular execute() must abort on closing.
        final boolean allowClosing;

        ToBioOutcome(boolean allowClosing) {
            this.allowClosing = allowClosing;
        }
    }

    private static final class BioSwitchCancelledException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private static final BioSwitchCancelledException INSTANCE = new BioSwitchCancelledException();

        private BioSwitchCancelledException() {
            super("switch to bio cancelled", null, false, false);
        }
    }

    private static void checkBioSwitchRunning(ToBioOutcome outcome) {
        if (outcome.state.get() != TO_BIO_RUNNING)
            throw BioSwitchCancelledException.INSTANCE;
    }

    private static boolean awaitToBioOutcome(ToBioOutcome outcome, long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        boolean interrupted = false;
        try {
            while (true) {
                if (outcome.done.getCount() == 0)
                    return true;
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0)
                    return outcome.done.getCount() == 0;
                try {
                    if (outcome.done.await(remaining, TimeUnit.NANOSECONDS))
                        return true;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted)
                Thread.currentThread().interrupt();
        }
    }

    private static boolean awaitToBioOutcomeQuietly(ToBioOutcome outcome, long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        boolean interrupted = false;
        try {
            while (outcome.done.getCount() != 0) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0)
                    break;
                try {
                    outcome.done.await(remaining, TimeUnit.NANOSECONDS);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted)
                Thread.currentThread().interrupt();
        }
        return outcome.done.getCount() == 0;
    }

    private static boolean awaitToBioTaskQuietly(ToBioOutcome outcome, long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        boolean interrupted = false;
        try {
            while (outcome.taskDone.getCount() != 0) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0)
                    break;
                try {
                    outcome.taskDone.await(remaining, TimeUnit.NANOSECONDS);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted)
                Thread.currentThread().interrupt();
        }
        return outcome.taskDone.getCount() == 0;
    }

    private static void rethrowToBioFailure(Throwable t) {
        if (t == null) {
            throw DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                    "switch to BIO mode failed without an error");
        }
        if (t instanceof RuntimeException)
            throw (RuntimeException) t;
        if (t instanceof Error)
            throw (Error) t;
        throw DbException.convert(t);
    }

    private static long getBioSwitchWaitTimeoutMs() {
        return TO_BIO_FLUSH_TIMEOUT_MS + SCHEDULER_TASK_TIMEOUT_MS + TO_BIO_ROLLBACK_WAIT_MS
                + 2_000;
    }

    // Poll pending NIO writes on the calling thread (never on the shared
    // scheduler/event-loop thread). Each flush attempt itself is dispatched to
    // the event loop and returns quickly, so other sessions keep running and
    // OP_WRITE can be processed between attempts.
    private void flushPendingWritesBeforeBio(WritableChannel wc, ToBioOutcome outcome) {
        long deadline = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(TO_BIO_FLUSH_TIMEOUT_MS);
        while (true) {
            checkBioSwitchRunning(outcome);
            FlushResult result = wc.flushPendingWritesResult();
            if (result == FlushResult.FAILED) {
                Throwable pending = tcpConnection.getPendingException();
                String msg = "cannot switch to bio mode: failed to flush pending NIO writes";
                if (pending != null)
                    throw DbException.get(ErrorCode.CONNECTION_BROKEN_1, pending, msg);
                throw DbException.get(ErrorCode.CONNECTION_BROKEN_1, msg);
            }
            List<WritableBuffer> remaining = wc.getBuffers();
            if (result == FlushResult.FLUSHED && (remaining == null || remaining.isEmpty()))
                return;
            if (System.nanoTime() >= deadline) {
                int count = remaining == null ? 0 : remaining.size();
                throw DbException.get(ErrorCode.NETWORK_TIMEOUT_1,
                        "cannot switch to bio mode: " + count
                                + " queued NIO write buffer(s) did not drain within "
                                + TO_BIO_FLUSH_TIMEOUT_MS + " ms");
            }
            try {
                Thread.sleep(1L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw DbException.get(ErrorCode.NETWORK_TIMEOUT_1,
                        "interrupted while flushing NIO writes before switching to bio mode");
            }
        }
    }

    private boolean isBioSwitchAborted(boolean allowClosing) {
        if (sessionClosed || tcpConnection.isClosed())
            return true;
        return closing && !allowClosing;
    }

    private void toBio(boolean allowClosing) {
        ToBioOutcome outcome;
        boolean owner = false;
        synchronized (this) {
            if (isBio)
                return;
            if (switchingToBio) {
                outcome = currentToBioOutcome;
                if (outcome == null)
                    throw DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                            "switch to BIO mode is already in progress without an outcome");
            } else {
                if (quarantined)
                    throw getQuarantineException();
                if (isBioSwitchAborted(allowClosing))
                    throw getSessionClosedException();
                switchingToBio = true;
                outcome = new ToBioOutcome(allowClosing);
                currentToBioOutcome = outcome;
                owner = true;
            }
        }
        if (!owner) {
            // Concurrent execute/close callers wait on the single owner's outcome
            // and never touch channel/buffers/output stream themselves.
            long waitTimeoutMs = getBioSwitchWaitTimeoutMs();
            if (!awaitToBioOutcome(outcome, waitTimeoutMs)) {
                throw DbException.get(ErrorCode.NETWORK_TIMEOUT_1, "Timeout " + waitTimeoutMs
                        + " ms waiting for concurrent switch to BIO mode");
            }
            if (outcome.state.get() == TO_BIO_COMPLETED)
                return;
            rethrowToBioFailure(outcome.error.get());
        }
        Throwable failure = null;
        WritableChannel bioFlushChannel = null;
        boolean writesPausedForBio = false;
        try {
            if (!outcome.state.compareAndSet(TO_BIO_PENDING, TO_BIO_RUNNING))
                throw getSessionClosedException();
            WritableChannel wc;
            synchronized (this) {
                if (isBio) {
                    outcome.state.compareAndSet(TO_BIO_RUNNING, TO_BIO_COMPLETED);
                    return;
                }
                if (!switchingToBio || currentToBioOutcome != outcome)
                    throw getSessionClosedException();
                if (quarantined)
                    throw getQuarantineException();
                if (isBioSwitchAborted(outcome.allowClosing))
                    throw getSessionClosedException();
                wc = tcpConnection.getWritableChannel();
                bioFlushChannel = wc;
                wc.pauseWritesForBio();
                writesPausedForBio = true;
            }
            flushPendingWritesBeforeBio(wc, outcome);
            checkBioSwitchRunning(outcome);
            Scheduler scheduler = getScheduler();
            SessionInfo si = getSessionInfo();
            if (scheduler == null || si == null)
                throw DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                        "session scheduler is not available");
            AsyncTask switchTask = () -> runBioSwitchTask(outcome);
            Runnable rejected = () -> {
                outcome.error.compareAndSet(null, getSessionClosedException());
                outcome.state.compareAndSet(TO_BIO_RUNNING, TO_BIO_FAILED);
                outcome.taskDone.countDown();
            };
            Object token = submitSessionTaskWithToken(si, switchTask, rejected);
            if (token == null) {
                outcome.error.compareAndSet(null, getSessionClosedException());
                outcome.state.compareAndSet(TO_BIO_RUNNING, TO_BIO_FAILED);
                outcome.taskDone.countDown();
                throw getSessionClosedException();
            }
            Throwable wakeFailure = null;
            try {
                scheduler.wakeUp();
            } catch (Throwable t) {
                wakeFailure = t;
            }
            if (wakeFailure != null && removeQueuedSessionTask(si, token)) {
                outcome.state.compareAndSet(TO_BIO_RUNNING, TO_BIO_CANCELLED);
                outcome.error.compareAndSet(null, wakeFailure);
                outcome.taskDone.countDown();
                failure = wakeFailure;
                throw wakeFailure;
            }
            boolean interrupted = false;
            boolean done;
            try {
                done = outcome.taskDone.await(SCHEDULER_TASK_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                interrupted = true;
                done = outcome.taskDone.getCount() == 0;
            }
            if (interrupted)
                failure = DbException.convert(new InterruptedException(
                        "interrupted while switching connection to bio mode"));
            if (!done) {
                boolean cancelled = outcome.state.compareAndSet(TO_BIO_RUNNING,
                        TO_BIO_CANCELLED);
                boolean rollbackCompleted = true;
                if (cancelled) {
                    if (removeQueuedSessionTask(si, token)) {
                        outcome.taskDone.countDown();
                    } else {
                        rollbackCompleted = awaitToBioTaskQuietly(outcome,
                                TO_BIO_ROLLBACK_WAIT_MS);
                    }
                }
                if (!rollbackCompleted) {
                    quarantine("switch to bio mode rollback did not complete within "
                            + TO_BIO_ROLLBACK_WAIT_MS + " ms");
                    DbException e = DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                            "switch to bio mode rollback did not complete within "
                                    + TO_BIO_ROLLBACK_WAIT_MS + " ms; session quarantined");
                    outcome.error.compareAndSet(null, e);
                    failure = e;
                    throw e;
                }
                if (outcome.state.get() == TO_BIO_COMPLETED) {
                    // toBio() finished just around the timeout: treat as success.
                    failure = null;
                    return;
                }
                if (failure == null) {
                    Throwable switchError = outcome.error.get();
                    if (switchError != null)
                        failure = switchError;
                    else
                        failure = DbException.get(ErrorCode.GENERAL_ERROR_1, "Timeout "
                                + SCHEDULER_TASK_TIMEOUT_MS
                                + " ms waiting for session scheduler to run: switch connection to bio mode");
                }
                rethrowToBioFailure(failure);
                return;
            }
            if (outcome.state.get() == TO_BIO_COMPLETED) {
                failure = null;
                return;
            }
            Throwable switchError = outcome.error.get();
            if (switchError != null) {
                if (failure == null)
                    failure = switchError;
            } else if (failure == null) {
                failure = DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                        "switch to bio mode did not complete");
            }
        } catch (Throwable t) {
            if (failure == null)
                failure = t;
            outcome.error.compareAndSet(null, failure);
            outcome.state.compareAndSet(TO_BIO_PENDING, TO_BIO_FAILED);
            outcome.state.compareAndSet(TO_BIO_RUNNING, TO_BIO_FAILED);
        } finally {
            if (writesPausedForBio) {
                try {
                    bioFlushChannel.resumeWritesForBio();
                } catch (Throwable ignored) {
                }
            }
            synchronized (this) {
                switchingToBio = false;
                if (currentToBioOutcome == outcome)
                    currentToBioOutcome = null;
            }
            outcome.done.countDown();
        }
        if (failure != null)
            rethrowToBioFailure(failure);
    }

    private void runBioSwitchTask(ToBioOutcome outcome) {
        try {
            synchronized (this) {
                if (isBio) {
                    outcome.state.compareAndSet(TO_BIO_RUNNING, TO_BIO_COMPLETED);
                    return;
                }
                if (!switchingToBio || currentToBioOutcome != outcome)
                    return;
                if (outcome.state.get() != TO_BIO_RUNNING)
                    return;
                if (quarantined)
                    throw getQuarantineException();
                if (isBioSwitchAborted(outcome.allowClosing))
                    throw getSessionClosedException();
            }
            boolean ok = toBio(outcome);
            if (!ok && outcome.state.get() == TO_BIO_RUNNING)
                outcome.state.compareAndSet(TO_BIO_RUNNING, TO_BIO_CANCELLED);
        } catch (Throwable t) {
            outcome.error.compareAndSet(null, t);
            outcome.state.compareAndSet(TO_BIO_RUNNING, TO_BIO_FAILED);
        } finally {
            outcome.taskDone.countDown();
        }
    }

    private boolean toBio(ToBioOutcome outcome) {
        Scheduler scheduler = getScheduler();
        WritableChannel wc = null;
        NioEventLoop eventLoop = null;
        boolean removedSession = false;
        boolean deregistered = false;
        boolean blockingSet = false;
        boolean eventLoopCleared = false;
        boolean inputBufferSet = false;
        boolean outReset = false;
        boolean bioSet = false;
        boolean rolledBack = false;
        NetBuffer bioInputBuffer = null;
        NetBuffer bioOutputBuffer = null;
        try {
            checkBioSwitchRunning(outcome);
            eventLoop = (NioEventLoop) scheduler.getNetEventLoop();
            wc = tcpConnection.getWritableChannel();
            // Re-validate ownership/isBio under the session monitor inside the
            // transition task so a stale or duplicated switch can never
            // initialize the input/output buffers a second time.
            synchronized (this) {
                if (isBio) {
                    outcome.state.compareAndSet(TO_BIO_RUNNING, TO_BIO_COMPLETED);
                    return true;
                }
                if (!switchingToBio || currentToBioOutcome != outcome
                        || outcome.state.get() != TO_BIO_RUNNING)
                    throw BioSwitchCancelledException.INSTANCE;
            }
            // The caller-thread flush loop already drained queued NIO buffers.
            // Verify once without blocking/sleeping on the shared event loop; if
            // new buffers appeared in the meantime, fail the switch instead of
            // sleeping on the scheduler.
            FlushResult flushResult = wc.flushPendingWritesResult();
            if (flushResult == FlushResult.FAILED) {
                Throwable pending = tcpConnection.getPendingException();
                String msg = "cannot switch to bio mode: failed to flush pending NIO writes";
                if (pending != null)
                    throw DbException.get(ErrorCode.CONNECTION_BROKEN_1, pending, msg);
                throw DbException.get(ErrorCode.CONNECTION_BROKEN_1, msg);
            }
            List<WritableBuffer> remaining = wc.getBuffers();
            if (flushResult == FlushResult.BACKPRESSURE
                    || (remaining != null && !remaining.isEmpty())) {
                int count = remaining == null ? 0 : remaining.size();
                throw DbException.get(ErrorCode.NETWORK_TIMEOUT_1,
                        "cannot switch to bio mode: " + count
                                + " queued NIO write buffer(s) did not drain before switch");
            }
            checkBioSwitchRunning(outcome);

            removedSession = true;
            if (scheduler instanceof ClientScheduler)
                ((ClientScheduler) scheduler).detachSession(this);
            else
                scheduler.removeSession(this);
            checkBioSwitchRunning(outcome);

            // 先置位再调用：deregister可能已经移除channel/取消key后才抛异常，回滚时必须重新register
            deregistered = true;
            eventLoop.deregister(tcpConnection);
            checkBioSwitchRunning(outcome);

            ReentrantLock writeLock = getWriteLock();
            writeLock.lock();
            try {
                wc.getSocketChannel().configureBlocking(true);
                blockingSet = true;
                checkBioSwitchRunning(outcome);

                wc.setEventLoop(null);
                eventLoopCleared = true;
                bioInputBuffer = new NetBuffer(DataBuffer.createDirect());
                inputBufferSet = true;
                wc.setInputBuffer(bioInputBuffer);
                bioOutputBuffer = new NetBuffer(DataBuffer.createDirect());
                outReset = true;
                out = tcpConnection.resetTransferOutputStream(bioOutputBuffer);
                isBio = true;
                bioSet = true;
            } finally {
                writeLock.unlock();
            }

            if (!outcome.state.compareAndSet(TO_BIO_RUNNING, TO_BIO_COMPLETED)) {
                rolledBack = true;
                Throwable rollbackFailure = rollbackToBio(scheduler, eventLoop, wc, removedSession,
                        deregistered, blockingSet, eventLoopCleared, inputBufferSet, outReset, bioSet,
                        bioInputBuffer, bioOutputBuffer);
                if (rollbackFailure != null)
                    throw newRollbackFailureException(null, rollbackFailure);
                return false;
            }
            if (scheduler instanceof ClientScheduler)
                ((ClientScheduler) scheduler).rejectDetachedSessionTasks(this);
            return true;
        } catch (Throwable t) {
            if (!rolledBack) {
                Throwable rollbackFailure = rollbackToBio(scheduler, eventLoop, wc, removedSession,
                        deregistered, blockingSet, eventLoopCleared, inputBufferSet, outReset, bioSet,
                        bioInputBuffer, bioOutputBuffer);
                if (rollbackFailure != null)
                    throw newRollbackFailureException(t, rollbackFailure);
            }
            if (t instanceof BioSwitchCancelledException)
                return false;
            if (t instanceof RuntimeException)
                throw (RuntimeException) t;
            if (t instanceof Error)
                throw (Error) t;
            throw DbException.convert(t);
        }
    }

    private DbException newRollbackFailureException(Throwable primary, Throwable rollbackFailure) {
        DbException e = DbException.get(ErrorCode.CONNECTION_BROKEN_1, rollbackFailure,
                "switch to bio mode rollback failed: " + rollbackFailure + "; session quarantined");
        if (primary != null && primary != rollbackFailure)
            e.addSuppressed(primary);
        return e;
    }

    private static void recycleBioNetBuffer(NetBuffer buffer) {
        if (buffer != null) {
            try {
                buffer.recycle();
            } catch (Throwable ignored) {
            }
        }
    }

    private void sendSessionClose() throws IOException {
        if (quarantined)
            throw getQuarantineException();
        if (switchingToNio) {
            // The channel is in the middle of the BIO -> NIO transition; writing
            // through it here (possibly from a non-event-loop thread) could hit a
            // non-blocking channel with no event loop. close() handles this case
            // by closing an exclusive connection directly or waiting boundedly.
            return;
        }
        if (isBio() || isCurrentScheduler()) {
            writeSessionCloseDirect();
            return;
        }
        if (SchedulerThread.isScheduler()) {
            // Another scheduler thread must never write into this session's shared
            // output stream. ClientSession.execute() ensures runCloseTask executes on
            // the session's own scheduler, so reaching here is a programming error.
            throw DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                    "SessionClose must be written on the session's own scheduler thread");
        }
        // Defensive fallback for a foreign non-scheduler caller: route the write
        // through the session's scheduler and wait boundedly.
        Scheduler s = getScheduler();
        SessionInfo si = getSessionInfo();
        if (s == null || si == null)
            throw DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                    "session scheduler is not available");
        AtomicReference<Throwable> error = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        AsyncTask closeTask = () -> {
            try {
                if (!quarantined && !sessionClosed && !tcpConnection.isClosed())
                    writeSessionCloseDirect();
            } catch (Throwable t) {
                error.compareAndSet(null, t);
            } finally {
                done.countDown();
            }
        };
        if (!submitSessionTask(si, closeTask, () -> {
            error.compareAndSet(null, getSessionClosedException());
            done.countDown();
        })) {
            throw getSessionClosedException();
        }
        s.wakeUp();
        try {
            if (!done.await(SCHEDULER_TASK_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                throw DbException.get(ErrorCode.NETWORK_TIMEOUT_1,
                        "Timeout " + SCHEDULER_TASK_TIMEOUT_MS
                                + " ms waiting for session scheduler to send SESSION_CLOSE");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw DbException.convert(e);
        }
        Throwable t = error.get();
        if (t != null) {
            if (t instanceof DbException)
                throw (DbException) t;
            if (t instanceof RuntimeException)
                throw (RuntimeException) t;
            if (t instanceof Error)
                throw (Error) t;
            throw DbException.convert(t);
        }
    }

    private void writeSessionCloseDirect() throws IOException {
        if (switchingToNio)
            return;
        ReentrantLock writeLock = getWriteLock();
        writeLock.lock();
        try {
            if (switchingToNio || serverCloseSent)
                return;
            int packetId = getNextId();
            traceOperation(PacketType.SESSION_CLOSE.name(), packetId);
            SessionClose packet = new SessionClose();
            TransferOutputStream stream = out;
            stream.writeRequestHeader(this, packetId, packet.getType());
            packet.encode(stream, getProtocolVersion());
            // The session is already marked closing; only this internal packet is
            // allowed to flush while closing, external operations still check closed.
            stream.flushWithoutSessionCheck();
            WritableChannel wc = tcpConnection.getWritableChannel();
            if (tcpConnection.isClosed() || tcpConnection.getPendingException() != null
                    || wc == null || wc.isClosed()) {
                return;
            }
            serverCloseSent = true;
        } finally {
            writeLock.unlock();
        }
    }

    private boolean rollbackAborted() {
        return sessionClosed || closing || quarantined || tcpConnection.isClosed();
    }

    private Throwable rollbackToBio(Scheduler scheduler, NioEventLoop eventLoop, WritableChannel wc,
            boolean removedSession, boolean deregistered, boolean blockingSet,
            boolean eventLoopCleared, boolean inputBufferSet, boolean outReset, boolean bioSet,
            NetBuffer bioInputBuffer, NetBuffer bioOutputBuffer) {
        Throwable failure = null;
        ReentrantLock writeLock = getWriteLock();
        writeLock.lock();
        try {
        synchronized (this) {
            // A late rollback after the session has been quarantined/closed must not
            // re-register the connection or re-add the dead session to the scheduler.
            if (rollbackAborted()) {
                recycleBioNetBuffer(bioOutputBuffer);
                recycleBioNetBuffer(bioInputBuffer);
                return null;
            }
            // 超时取消时按相反顺序撤销已经做过的状态修改, 避免调用方看到半切换状态
            if (bioSet)
                isBio = false;
            if (outReset) {
                try {
                    out = tcpConnection.resetTransferOutputStream(scheduler.getOutputBuffer());
                } catch (Throwable e) {
                    failure = appendError(failure, e);
                } finally {
                    recycleBioNetBuffer(bioOutputBuffer);
                }
            } else {
                recycleBioNetBuffer(bioOutputBuffer);
            }
            if (inputBufferSet) {
                try {
                    wc.setInputBuffer(scheduler.getInputBuffer());
                } catch (Throwable e) {
                    failure = appendError(failure, e);
                } finally {
                    recycleBioNetBuffer(bioInputBuffer);
                }
            } else {
                recycleBioNetBuffer(bioInputBuffer);
            }
            if (eventLoopCleared) {
                try {
                    wc.setEventLoop(eventLoop);
                } catch (Throwable e) {
                    failure = appendError(failure, e);
                }
            }
            if (blockingSet) {
                try {
                    wc.getSocketChannel().configureBlocking(false);
                } catch (Throwable e) {
                    failure = appendError(failure, e);
                }
            }
            if (deregistered && !rollbackAborted()) {
                try {
                    eventLoop.register(tcpConnection);
                } catch (Throwable e) {
                    failure = appendError(failure, e);
                }
            }
            if (removedSession && !rollbackAborted()) {
                try {
                    if (!addSessionToScheduler(scheduler, this)) {
                        failure = appendError(failure, DbException.get(
                                ErrorCode.CONNECTION_BROKEN_1,
                                "session was removed from scheduler"));
                    }
                } catch (Throwable e) {
                    failure = appendError(failure, e);
                }
            }
            if (failure != null) {
                String msg = "switch to bio mode rollback failed: " + failure;
                quarantine(msg);
                if (trace != null)
                    trace.error(failure, "switch to bio mode rollback failed");
            }
            return failure;
        }
        } finally {
            writeLock.unlock();
        }
    }

    private static final int REGISTER_PENDING = 0;
    private static final int REGISTER_RUNNING = 1;
    private static final int REGISTER_CANCELLING = 2;
    private static final int REGISTER_SUCCEEDED = 3;
    private static final int REGISTER_FAILED = 4;
    private static final int REGISTER_CANCELLED = 5;
    private static final int REGISTER_CLEANUP_FAILED = 6;

    // Explicit shared outcome between the toNio() caller and the scheduler register
    // task. Memory visibility is provided by the atomic state/error plus the done
    // latch; rollback decisions never rely on caller-thread local flags.
    private static final class RegisterOutcome {
        final AtomicInteger state = new AtomicInteger(REGISTER_PENDING);
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final CountDownLatch done = new CountDownLatch(1);
    }

    private void runRegisterTask(RegisterOutcome outcome, NioEventLoop eventLoop) {
        if (!outcome.state.compareAndSet(REGISTER_PENDING, REGISTER_RUNNING)) {
            outcome.done.countDown();
            return;
        }
        Throwable error = null;
        try {
            eventLoop.register(tcpConnection);
        } catch (Throwable t) {
            error = t;
        }
        if (error != null) {
            outcome.error.compareAndSet(null, error);
            outcome.state.set(REGISTER_FAILED);
            outcome.done.countDown();
            return;
        }
        if (outcome.state.compareAndSet(REGISTER_RUNNING, REGISTER_SUCCEEDED)) {
            outcome.done.countDown();
            return;
        }
        // Cancellation won after register() already succeeded: deregister on this
        // event-loop thread so the channel is not left NIO-registered while the
        // session rolls back to BIO.
        Throwable cleanupError = null;
        try {
            eventLoop.deregister(tcpConnection);
        } catch (Throwable t) {
            cleanupError = t;
        }
        if (cleanupError != null) {
            outcome.error.compareAndSet(null, cleanupError);
            outcome.state.set(REGISTER_CLEANUP_FAILED);
        } else {
            outcome.state.set(REGISTER_CANCELLED);
        }
        outcome.done.countDown();
    }

    private void cancelRegisterTask(RegisterOutcome outcome, SessionInfo info, Object token) {
        while (true) {
            int state = outcome.state.get();
            if (state == REGISTER_PENDING) {
                if (outcome.state.compareAndSet(REGISTER_PENDING, REGISTER_CANCELLED)) {
                    removeQueuedSessionTask(info, token);
                    outcome.done.countDown();
                    return;
                }
            } else if (state == REGISTER_RUNNING) {
                if (outcome.state.compareAndSet(REGISTER_RUNNING, REGISTER_CANCELLING))
                    return;
            } else {
                return;
            }
        }
    }

    private static boolean awaitRegisterDone(RegisterOutcome outcome, long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        boolean interrupted = false;
        try {
            while (true) {
                if (outcome.done.getCount() == 0)
                    return true;
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0)
                    return outcome.done.getCount() == 0;
                try {
                    if (outcome.done.await(remaining, TimeUnit.NANOSECONDS))
                        return true;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted)
                Thread.currentThread().interrupt();
        }
    }

    private static long getRegisterWaitTimeoutMs() {
        String value = System.getProperty("lealone.client.scheduler_task_timeout_ms");
        if (value != null) {
            try {
                long timeout = Long.parseLong(value);
                if (timeout > 0)
                    return timeout;
            } catch (NumberFormatException ignored) {
            }
        }
        return SCHEDULER_TASK_TIMEOUT_MS;
    }

    private static final class ToNioOutcome {
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicBoolean succeeded = new AtomicBoolean();
        final AtomicReference<Throwable> error = new AtomicReference<>();
    }

    private static boolean awaitToNioOutcome(ToNioOutcome outcome, long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        boolean interrupted = false;
        try {
            while (true) {
                if (outcome.done.getCount() == 0)
                    return true;
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0)
                    return outcome.done.getCount() == 0;
                try {
                    if (outcome.done.await(remaining, TimeUnit.NANOSECONDS))
                        return true;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted)
                Thread.currentThread().interrupt();
        }
    }

    private static boolean awaitToNioOutcomeQuietly(ToNioOutcome outcome, long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        boolean interrupted = false;
        try {
            while (outcome.done.getCount() != 0) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0)
                    break;
                try {
                    outcome.done.await(remaining, TimeUnit.NANOSECONDS);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted)
                Thread.currentThread().interrupt();
        }
        return outcome.done.getCount() == 0;
    }

    private void awaitToNioTransition(long timeoutMs) {
        ToNioOutcome outcome;
        synchronized (this) {
            if (!switchingToNio)
                return;
            outcome = currentToNioOutcome;
        }
        if (outcome != null)
            awaitToNioOutcomeQuietly(outcome, timeoutMs);
    }

    private boolean awaitToBioTransition(long timeoutMs) {
        ToBioOutcome outcome;
        synchronized (this) {
            if (!switchingToBio)
                return true;
            outcome = currentToBioOutcome;
        }
        if (outcome == null)
            return false;
        return awaitToBioOutcomeQuietly(outcome, timeoutMs);
    }

    private static void rethrowToNioFailure(Throwable t) {
        if (t == null) {
            throw DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                    "switch to NIO mode failed without an error");
        }
        if (t instanceof RuntimeException)
            throw (RuntimeException) t;
        if (t instanceof Error)
            throw (Error) t;
        throw DbException.convert(t);
    }

    private void toNio() {
        ToNioOutcome outcome;
        boolean owner = false;
        synchronized (this) {
            if (!isBio)
                return;
            if (switchingToNio) {
                outcome = currentToNioOutcome;
                if (outcome == null) {
                    throw DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                            "switch to NIO mode is already in progress without an outcome");
                }
            } else {
                if (quarantined)
                    throw getQuarantineException();
                if (rollbackAborted())
                    throw getSessionClosedException();
                switchingToNio = true;
                outcome = new ToNioOutcome();
                currentToNioOutcome = outcome;
                owner = true;
            }
        }
        if (!owner) {
            // Concurrent toNio() callers reuse the in-progress transition outcome
            // and never touch channel/scheduler/event-loop state themselves, so
            // they cannot roll back the owner's registration.
            long waitTimeoutMs = getRegisterWaitTimeoutMs() + SCHEDULER_TASK_TIMEOUT_MS + 1_000;
            if (!awaitToNioOutcome(outcome, waitTimeoutMs)) {
                throw DbException.get(ErrorCode.NETWORK_TIMEOUT_1,
                        "Timeout " + waitTimeoutMs
                                + " ms waiting for concurrent switch to NIO mode");
            }
            if (outcome.succeeded.get())
                return;
            rethrowToNioFailure(outcome.error.get());
        }
        Throwable failure = null;
        try {
            toNioInternal();
            outcome.succeeded.set(true);
        } catch (Throwable t) {
            failure = t;
            outcome.error.compareAndSet(null, t);
        } finally {
            synchronized (this) {
                switchingToNio = false;
                if (currentToNioOutcome == outcome)
                    currentToNioOutcome = null;
            }
            outcome.done.countDown();
        }
        if (failure != null)
            rethrowToNioFailure(failure);
    }

    private void toNioInternal() {
        WritableChannel wc;
        SocketChannel socketChannel;
        Scheduler oldScheduler;
        Scheduler scheduler;
        SessionInfo oldInfo;
        SessionInfo newInfo = null;
        boolean reusedSessionInfo = false;
        boolean wasAttached = false;
        NioEventLoop eventLoop;
        NetEventLoop oldEventLoop;
        NetBuffer oldInputBuffer;
        boolean blockingChanged = false;
        boolean eventLoopChanged = false;
        boolean inputBufferChanged = false;
        boolean schedulerChanged = false;
        boolean committed = false;
        RegisterOutcome outcome = null;

        synchronized (this) {
            if (!isBio)
                return;
            if (quarantined)
                throw getQuarantineException();
            wc = tcpConnection.getWritableChannel();
            if (tcpConnection.isClosed() || wc.isClosed())
                throw getConnectionBrokenException("connection closed");
            socketChannel = wc.getSocketChannel();
            if (socketChannel == null)
                throw DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                        "socket channel is not available");
            oldScheduler = getScheduler();
            oldInfo = getSessionInfo();
            oldEventLoop = wc.getEventLoop();
            oldInputBuffer = wc.getInputBuffer();
        }
        scheduler = oldScheduler;
        if (scheduler == null) {
            scheduler = ClientScheduler.getScheduler(ci, ci.getConfig());
        }
        NetEventLoop netEventLoop = (NetEventLoop) scheduler.getNetEventLoop();
        if (!(netEventLoop instanceof NioEventLoop))
            throw DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                    "NIO event loop is not available");
        eventLoop = (NioEventLoop) netEventLoop;

        synchronized (this) {
            if (!isBio)
                return;
            if (quarantined)
                throw getQuarantineException();
            if (rollbackAborted())
                throw getSessionClosedException();
            wasAttached = scheduler instanceof ClientScheduler
                    && ((ClientScheduler) scheduler).containsSession(this);
            if (!addSessionToScheduler(scheduler, this))
                throw DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                        "session was removed from scheduler");
            newInfo = getSessionInfo();
            reusedSessionInfo = oldInfo != null && newInfo == oldInfo;
        }
        if (newInfo == null) {
            rollbackSessionRegistration(scheduler, oldInfo, null, false, wasAttached);
            throw DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                    "session scheduler is not available");
        }
        try {
            ReentrantLock writeLock = getWriteLock();
            writeLock.lock();
            try {
                socketChannel.configureBlocking(false);
                blockingChanged = true;
            } finally {
                writeLock.unlock();
            }
            // 注册和轮询OP_READ事件的线程必需是同一个，否则会有很诡异的问题，比如可能读不到数据
            final RegisterOutcome registerOutcome = new RegisterOutcome();
            outcome = registerOutcome;
            final NioEventLoop registerLoop = eventLoop;
            AsyncTask registerTask = () -> runRegisterTask(registerOutcome, registerLoop);
            Runnable registerRejected = () -> {
                registerOutcome.error.compareAndSet(null, getSessionClosedException());
                registerOutcome.state.compareAndSet(REGISTER_PENDING, REGISTER_FAILED);
                registerOutcome.done.countDown();
            };
            Object registerToken = submitSessionTaskWithToken(newInfo, registerTask,
                    registerRejected);
            if (registerToken == null) {
                registerOutcome.error.compareAndSet(null, getSessionClosedException());
                registerOutcome.state.compareAndSet(REGISTER_PENDING, REGISTER_FAILED);
                registerOutcome.done.countDown();
                throw getSessionClosedException();
            }
            Throwable wakeFailure = null;
            try {
                scheduler.wakeUp();
            } catch (Throwable t) {
                wakeFailure = t;
            }
            if (wakeFailure != null) {
                if (removeQueuedSessionTask(newInfo, registerToken)) {
                    if (registerOutcome.state.compareAndSet(REGISTER_PENDING, REGISTER_FAILED)) {
                        registerOutcome.error.compareAndSet(null, wakeFailure);
                        registerOutcome.done.countDown();
                    }
                    throw wakeFailure;
                }
            }
            long waitTimeoutMs = getRegisterWaitTimeoutMs();
            boolean completed;
            boolean interrupted = false;
            try {
                // Never hold the session monitor while waiting for the scheduler task.
                completed = registerOutcome.done.await(waitTimeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                interrupted = true;
                completed = false;
                Thread.currentThread().interrupt();
            }
            if (!completed) {
                cancelRegisterTask(registerOutcome, newInfo, registerToken);
                // If the register task already started, wait for it to finish or to
                // self-deregister after observing cancellation before rolling back.
                if (!awaitRegisterDone(registerOutcome, SCHEDULER_TASK_TIMEOUT_MS)) {
                    quarantine("register connection to NIO event loop did not finish rollback");
                    throw DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                            "register connection to NIO event loop did not finish rollback");
                }
                int finalState = registerOutcome.state.get();
                if (finalState == REGISTER_CLEANUP_FAILED || finalState == REGISTER_RUNNING
                        || finalState == REGISTER_CANCELLING) {
                    quarantine("register connection to NIO event loop failed to roll back");
                    Throwable regError = registerOutcome.error.get();
                    if (regError instanceof RuntimeException)
                        throw (RuntimeException) regError;
                    if (regError instanceof Error)
                        throw (Error) regError;
                    if (regError != null)
                        throw DbException.convert(regError);
                    throw DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                            "register connection to NIO event loop failed to roll back");
                }
                Throwable regError = registerOutcome.error.get();
                if (interrupted)
                    throw DbException.convert(new InterruptedException(
                            "interrupted while registering connection to NIO event loop"));
                if (finalState == REGISTER_FAILED && regError != null)
                    throw regError;
                throw DbException.get(ErrorCode.NETWORK_TIMEOUT_1,
                        "Timeout " + waitTimeoutMs
                                + " ms waiting for session scheduler to run: register connection to NIO event loop");
            }
            if (interrupted)
                throw DbException.convert(new InterruptedException(
                        "interrupted while registering connection to NIO event loop"));
            int state = registerOutcome.state.get();
            if (state == REGISTER_FAILED) {
                Throwable regError = registerOutcome.error.get();
                if (regError == null)
                    regError = getConnectionBrokenException(
                            "register connection to NIO event loop failed");
                throw regError;
            }
            if (state == REGISTER_CLEANUP_FAILED) {
                quarantine("register connection to NIO event loop failed to roll back");
                Throwable regError = registerOutcome.error.get();
                if (regError instanceof RuntimeException)
                    throw (RuntimeException) regError;
                if (regError instanceof Error)
                    throw (Error) regError;
                if (regError != null)
                    throw DbException.convert(regError);
                throw DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                        "register connection to NIO event loop failed to roll back");
            }
            if (state != REGISTER_SUCCEEDED)
                throw getSessionClosedException();
            // Validation and registration are complete. Publish the NIO
            // channel/scheduler/out state in a short critical section; the wait for
            // the register task never holds the session monitor.
            ReentrantLock publishWriteLock = getWriteLock();
            publishWriteLock.lock();
            try {
                synchronized (this) {
                    if (!isBio || rollbackAborted() || !isSessionInfoAttached(newInfo))
                        throw getSessionClosedException();
                    wc.setEventLoop(eventLoop);
                    eventLoopChanged = true;
                    wc.setInputBuffer(scheduler.getInputBuffer());
                    inputBufferChanged = true;
                    if (oldScheduler == null) {
                        setScheduler(scheduler);
                        schedulerChanged = true;
                    }
                    out = tcpConnection.resetTransferOutputStream(scheduler.getOutputBuffer());
                    isBio = false;
                    committed = true;
                }
            } finally {
                publishWriteLock.unlock();
            }
        } catch (Throwable t) {
            if (!committed) {
                int state = outcome != null ? outcome.state.get() : REGISTER_CANCELLED;
                boolean registrationActive = state == REGISTER_SUCCEEDED;
                boolean registrationUncertain = state == REGISTER_RUNNING
                        || state == REGISTER_CANCELLING
                        || state == REGISTER_CLEANUP_FAILED;
                boolean cleanupConfirmed = !registrationUncertain;
                if (registrationActive) {
                    cleanupConfirmed = deregisterOnScheduler(scheduler, eventLoop);
                    if (!cleanupConfirmed)
                        quarantine("failed to deregister connection from NIO event loop during rollback");
                } else if (registrationUncertain) {
                    quarantine("NIO registration state is uncertain during rollback");
                }
                Throwable rollbackFailure = null;
                synchronized (this) {
                    if (inputBufferChanged) {
                        try {
                            wc.setInputBuffer(oldInputBuffer);
                        } catch (Throwable e) {
                            rollbackFailure = appendError(rollbackFailure, e);
                        }
                    }
                    if (eventLoopChanged) {
                        try {
                            wc.setEventLoop(oldEventLoop);
                        } catch (Throwable e) {
                            rollbackFailure = appendError(rollbackFailure, e);
                        }
                    }
                    if (schedulerChanged)
                        setScheduler(oldScheduler);
                    if (cleanupConfirmed && blockingChanged && socketChannel.isOpen()
                            && !tcpConnection.isClosed()) {
                        try {
                            socketChannel.configureBlocking(true);
                        } catch (Throwable e) {
                            rollbackFailure = appendError(rollbackFailure, e);
                        }
                    }
                }
                rollbackSessionRegistration(scheduler, oldInfo, newInfo, reusedSessionInfo,
                        wasAttached);
                if (rollbackFailure != null) {
                    quarantine("switch to NIO mode rollback failed: " + rollbackFailure);
                    if (trace != null)
                        trace.error(rollbackFailure, "switch to NIO mode rollback failed");
                    DbException e = DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                            rollbackFailure,
                            "switch to NIO mode rollback failed: " + rollbackFailure
                                    + "; session quarantined");
                    if (t != null && t != rollbackFailure)
                        e.addSuppressed(t);
                    throw e;
                }
                if (!cleanupConfirmed) {
                    throw DbException.get(ErrorCode.CONNECTION_BROKEN_1, t,
                            "switch to NIO mode rollback failed: NIO registration state could not be confirmed");
                }
            }
            if (t instanceof RuntimeException)
                throw (RuntimeException) t;
            if (t instanceof Error)
                throw (Error) t;
            throw DbException.convert(t);
        }
    }

    private static boolean addSessionToScheduler(Scheduler scheduler, ClientSession session) {
        if (scheduler instanceof ClientScheduler)
            return ((ClientScheduler) scheduler).addSessionChecked(session);
        scheduler.addSession(session);
        return true;
    }

    private static boolean isSessionInfoAttached(SessionInfo info) {
        if (info == null)
            return false;
        if (info instanceof ClientScheduler.ClientSessionInfo)
            return !((ClientScheduler.ClientSessionInfo) info).isRemoved();
        return true;
    }

    private void rollbackSessionRegistration(Scheduler scheduler, SessionInfo oldInfo,
            SessionInfo newInfo, boolean reusedSessionInfo, boolean wasAttached) {
        try {
            if (!reusedSessionInfo) {
                if (scheduler instanceof ClientScheduler)
                    ((ClientScheduler) scheduler).removeSessionPermanently(this);
                else
                    scheduler.removeSession(this);
                if (getSessionInfo() == newInfo)
                    setSessionInfo(oldInfo);
            } else if (!wasAttached) {
                if (scheduler instanceof ClientScheduler)
                    ((ClientScheduler) scheduler).detachSession(this);
                else
                    scheduler.removeSession(this);
            }
        } catch (Throwable ignored) {
        }
    }

    private boolean deregisterOnScheduler(Scheduler scheduler, NioEventLoop eventLoop) {
        if (scheduler == null)
            return true;
        CountDownLatch done = new CountDownLatch(1);
        AtomicBoolean deregistered = new AtomicBoolean(false);
        try {
            scheduler.handle(() -> {
                try {
                    eventLoop.deregister(tcpConnection);
                    deregistered.set(true);
                } catch (Throwable ignored) {
                } finally {
                    done.countDown();
                }
            });
        } catch (Throwable t) {
            return false;
        }
        boolean interrupted = false;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SCHEDULER_TASK_TIMEOUT_MS);
        try {
            while (done.getCount() != 0) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0)
                    break;
                try {
                    done.await(remaining, TimeUnit.NANOSECONDS);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted)
                Thread.currentThread().interrupt();
        }
        return done.getCount() == 0 && deregistered.get();
    }

    @Override
    public <T> void execute(boolean async, AsyncCallback<T> ac, AsyncTask task) {
        boolean allowClosing = Boolean.TRUE.equals(closeTaskBypass.get());
        execute(async, ac, task, allowClosing);
    }

    private <T> void execute(boolean async, AsyncCallback<T> ac, AsyncTask task,
            boolean allowClosing) {
        try {
            if (quarantined)
                throw getQuarantineException();
            if (allowClosing) {
                if (tcpConnection.isClosed()) {
                    String msg = tcpConnection.getWritableChannel().getHost()
                            + " tcp connection closed";
                    throw getConnectionBrokenException(msg);
                }
                if (sessionClosed)
                    throw getConnectionBrokenException("session closed");
            } else {
                checkClosed();
            }
            // 当前线程是调度器，如果是异步直接把任务放到队列这样方便批量写，如果是同步则直接执行
            if (SchedulerThread.isScheduler()) {
                if (isCurrentScheduler()) {
                    if (async)
                        submitTaskToScheduler(task, ac, false, allowClosing);
                    else
                        runTask(task, ac, allowClosing);
                } else {
                    // 其他调度器线程绝不能在本线程内联执行属于本会话的任务（包括
                    // close/encode），必须投递到该会话真正的调度线程。
                    submitTaskToScheduler(task, ac, true, allowClosing);
                }
                return;
            }
            // 共享连接只能让调度器执行任务
            if (isShared()) {
                submitTaskToScheduler(task, ac, true, allowClosing);
            } else {
                if (allowClosing) {
                    // Close is allowed to run while closing=true and must not
                    // attempt to switch BIO -> NIO (toNio rejects closing sessions).
                    boolean locked = false;
                    try {
                        locked = acquireSyncTaskLock(true);
                        if (!isBio())
                            toBio(true);
                        runTask(task, ac, true);
                    } finally {
                        if (locked)
                            syncTaskLock.unlock();
                    }
                    return;
                }
                if (async || isVirtualThread()) {
                    ToNioOutcome concurrentNioOutcome;
                    synchronized (ClientSession.this) {
                        concurrentNioOutcome = switchingToNio ? currentToNioOutcome : null;
                    }
                    if (concurrentNioOutcome != null) {
                        // Reuse an in-progress transition (and its failure)
                        // instead of retrying and starting a second registration.
                        long waitTimeoutMs = getRegisterWaitTimeoutMs()
                                + SCHEDULER_TASK_TIMEOUT_MS + 1_000;
                        if (!awaitToNioOutcome(concurrentNioOutcome, waitTimeoutMs)) {
                            throw DbException.get(ErrorCode.NETWORK_TIMEOUT_1,
                                    "Timeout " + waitTimeoutMs
                                            + " ms waiting for concurrent switch to NIO mode");
                        }
                        if (!concurrentNioOutcome.succeeded.get())
                            rethrowToNioFailure(concurrentNioOutcome.error.get());
                    }
                    boolean locked = false;
                    try {
                        locked = acquireSyncTaskLock(allowClosing);
                        if (switchingToBio) {
                            awaitToBioTransition(getBioSwitchWaitTimeoutMs());
                        }
                        if (isBio()) {
                            toNio();
                        }
                        submitTaskToScheduler(task, ac, true, allowClosing);
                    } finally {
                        if (locked)
                            syncTaskLock.unlock();
                    }
                } else {
                    boolean locked = false;
                    try {
                        locked = acquireSyncTaskLock(allowClosing);
                        if (!isBio()) {
                            // Shared state machine: one owner performs the NIO -> BIO
                            // switch (flushing on the caller thread and finalizing on
                            // the scheduler); concurrent sync execute/close callers
                            // reuse or wait on that same outcome and never run a second
                            // toBio/initialize the channel twice.
                            toBio(allowClosing);
                        }
                        if (!allowClosing && isSessionClosedForTask()) {
                            completeExecuteFailure(ac, getSessionClosedException());
                            return;
                        }
                        runTask(task, ac, allowClosing);
                    } finally {
                        if (locked)
                            syncTaskLock.unlock();
                    }
                }
            }
        } catch (Throwable t) {
            if (ac != null)
                ac.setAsyncResult(DbException.toSQLException(t));
        }
    }

    private boolean acquireSyncTaskLock(boolean allowClosing) {
        if (allowClosing) {
            try {
                boolean locked = syncTaskLock.tryLock(SCHEDULER_TASK_TIMEOUT_MS,
                        TimeUnit.MILLISECONDS);
                if (!locked)
                    throw DbException.get(ErrorCode.NETWORK_TIMEOUT_1, "Timeout "
                            + SCHEDULER_TASK_TIMEOUT_MS
                            + " ms waiting for session sync task lock");
                return locked;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw DbException.convert(e);
            }
        }
        syncTaskLock.lock();
        return true;
    }

    private static final int EXECUTE_TASK_PENDING = 0;
    private static final int EXECUTE_TASK_RUNNING = 1;
    private static final int EXECUTE_TASK_ABANDONED = 2;

    private <T> void submitTaskToScheduler(AsyncTask task, AsyncCallback<T> ac, boolean wakeUp,
            boolean allowClosing) {
        Scheduler s = getScheduler();
        SessionInfo si = getSessionInfo();
        if (s == null || si == null)
            throw DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                    "session scheduler is not available");
        final AtomicInteger taskState = new AtomicInteger(EXECUTE_TASK_PENDING);
        AsyncTask wrapped = () -> {
            if (!taskState.compareAndSet(EXECUTE_TASK_PENDING, EXECUTE_TASK_RUNNING))
                return;
            if (!allowClosing && isSessionClosedForTask()) {
                completeExecuteFailure(ac, getSessionClosedException());
                return;
            }
            try {
                task.run();
            } catch (Throwable t) {
                // 排队任务在调度线程上运行，异常必须完成回调，否则等待方会无限挂起。
                if (ac != null && ac.getAsyncResult() == null)
                    ac.setAsyncResult(DbException.toSQLException(t));
            }
        };
        Object token = submitSessionTaskWithToken(si, wrapped, () -> {
            if (taskState.compareAndSet(EXECUTE_TASK_PENDING, EXECUTE_TASK_ABANDONED))
                completeExecuteFailure(ac, getSessionClosedException());
        });
        if (token == null) {
            taskState.set(EXECUTE_TASK_ABANDONED);
            throw getSessionClosedException();
        }
        if (!allowClosing && isSessionClosedForTask()) {
            // execute() checked closed before submitting; close may have won the
            // race right after submission and removed the session info.
            if (taskState.compareAndSet(EXECUTE_TASK_PENDING, EXECUTE_TASK_ABANDONED)) {
                removeQueuedSessionTask(si, token);
                completeExecuteFailure(ac, getSessionClosedException());
            }
        }
        if (wakeUp) {
            try {
                s.wakeUp();
            } catch (Throwable t) {
                if (taskState.compareAndSet(EXECUTE_TASK_PENDING, EXECUTE_TASK_ABANDONED)) {
                    // Remove the abandoned queued task so it cannot hold callbacks
                    // or inflate scheduler load until the scheduler happens to run.
                    removeQueuedSessionTask(si, token);
                    completeExecuteFailure(ac, t);
                }
                // Otherwise the task already started and owns completion.
            }
        }
    }

    private static final Object SUBMITTED_TASK_TOKEN = new Object();

    private static Object submitSessionTaskWithToken(SessionInfo si, AsyncTask task,
            Runnable onRejected) {
        if (si instanceof ClientScheduler.ClientSessionInfo)
            return ((ClientScheduler.ClientSessionInfo) si).submitTaskWithToken(task, onRejected);
        si.submitTask(task);
        return SUBMITTED_TASK_TOKEN;
    }

    private static boolean submitSessionTask(SessionInfo si, AsyncTask task, Runnable onRejected) {
        return submitSessionTaskWithToken(si, task, onRejected) != null;
    }

    private static boolean removeQueuedSessionTask(SessionInfo si, Object token) {
        if (token == null || token == SUBMITTED_TASK_TOKEN)
            return false;
        if (si instanceof ClientScheduler.ClientSessionInfo)
            return ((ClientScheduler.ClientSessionInfo) si).removeQueuedTask(token);
        return false;
    }

    private <T> void runTask(AsyncTask task, AsyncCallback<T> ac, boolean allowClosing) {
        if (!allowClosing && isSessionClosedForTask()) {
            completeExecuteFailure(ac, getSessionClosedException());
            return;
        }
        try {
            task.run();
        } catch (Throwable t) {
            if (ac != null && ac.getAsyncResult() == null)
                ac.setAsyncResult(DbException.toSQLException(t));
        }
    }

    private boolean isSessionClosedForTask() {
        return quarantined || sessionClosed || closing || tcpConnection.isClosed();
    }

    private DbException getSessionClosedException() {
        if (quarantined)
            return getQuarantineException();
        if (tcpConnection.isClosed()) {
            String msg = tcpConnection.getWritableChannel().getHost() + " tcp connection closed";
            return getConnectionBrokenException(msg);
        }
        return getConnectionBrokenException("session closed");
    }

    private static <T> void completeExecuteFailure(AsyncCallback<T> ac, Throwable t) {
        if (ac != null && ac.getAsyncResult() == null)
            ac.setAsyncResult(DbException.toSQLException(t));
    }
}
