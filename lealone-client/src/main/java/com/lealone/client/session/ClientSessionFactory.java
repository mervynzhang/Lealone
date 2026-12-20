/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.client.session;

import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.lealone.client.ClientScheduler;
import com.lealone.common.exceptions.DbException;
import com.lealone.common.util.CaseInsensitiveMap;
import com.lealone.common.util.StringUtils;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.async.Future;
import com.lealone.db.scheduler.Scheduler;
import com.lealone.db.scheduler.SchedulerThread;
import com.lealone.db.session.Session;
import com.lealone.db.session.SessionFactoryBase;
import com.lealone.net.NetClient;
import com.lealone.net.NetEventLoop;
import com.lealone.net.NetFactory;
import com.lealone.net.NetNode;
import com.lealone.net.TcpClientConnection;
import com.lealone.server.protocol.session.SessionInit;
import com.lealone.server.protocol.session.SessionInitAck;

public class ClientSessionFactory extends SessionFactoryBase {

    private static final ClientSessionFactory instance = new ClientSessionFactory();

    public static ClientSessionFactory getInstance() {
        return instance;
    }

    @Override
    public Future<Session> createSession(ConnectionInfo ci, boolean allowRedirect) {
        if (DbException.ASSERT) {
            DbException.assertTrue(ci.isRemote());
        }
        SessionContext ctx = null;
        try {
            CaseInsensitiveMap<String> config = ci.getConfig();
            // 内部会调用 AsyncConnectionPool.setMaxExclusiveSize
            NetFactory netFactory = NetFactory.getFactory(config);
            if (NetFactory.isBio(config)) {
                NetClient netClient = netFactory.createNetClient();
                final NetClient bioNetClient = netClient;
                ctx = new SessionContext(AsyncCallback.createSingleThreadCallback(),
                        () -> bioNetClient.close());
                final SessionContext bioCtx = ctx;
                try {
                    createSession(ci, bioCtx, config, netClient);
                } catch (Throwable t) {
                    bioCtx.fail(t);
                }
            } else {
                Scheduler scheduler = ci.getScheduler();
                if (scheduler == null)
                    scheduler = ClientScheduler.getScheduler(ci, config);
                if (!scheduler.isStarted() || scheduler.isStopped())
                    throw DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                            "client scheduler is not running");
                NetEventLoop eventLoop = (NetEventLoop) scheduler.getNetEventLoop();
                NetClient netClient = eventLoop.getNetClient();
                ctx = new SessionContext(AsyncCallback.create(SchedulerThread.isScheduler()));
                final SessionContext asyncCtx = ctx;
                final Scheduler targetScheduler = scheduler;
                // 让调度线程负责创建session; lambda内同步异常也必须完成回调
                try {
                    scheduler.handle(() -> {
                        if (targetScheduler.isStopped() || !targetScheduler.isStarted()) {
                            asyncCtx.fail(DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                                    "client scheduler is stopped"));
                            return;
                        }
                        try {
                            createSession(ci, asyncCtx, config, netClient);
                        } catch (Throwable t) {
                            asyncCtx.fail(t);
                        }
                    });
                } catch (Throwable t) {
                    asyncCtx.fail(t);
                }
            }
        } catch (Throwable t) {
            if (ctx != null)
                ctx.fail(t);
            else
                return Future.failedFuture(t);
        }
        return ctx.ac;
    }

    private static void createSession(ConnectionInfo ci, SessionContext ctx,
            CaseInsensitiveMap<String> config, NetClient netClient) {
        String[] servers = StringUtils.arraySplit(ci.getServers(), ',');
        if (servers.length == 1) {
            createClientSession(ctx, ci, config, netClient, servers[0]);
        } else {
            Random random = new Random(System.currentTimeMillis());
            createSessionRandom(ctx, ci, config, netClient, servers, random);
        }
    }

    // servers是接入节点，可以有多个，会随机选择一个进行连接，这个被选中的接入节点可能不是所要连接的数居库所在的节点，
    // 这时接入节点会返回数据库的真实所在节点，最后再根据数据库的运行模式打开合适的连接即可，
    // 复制模式需要打开所有节点，其他运行模式只需要打开一个。
    // 如果第一次从servers中随机选择的一个连接失败了，会尝试其他的，当所有尝试都失败了才会抛出异常。
    private static void createSessionRandom(ConnectionInfo ci, AsyncCallback<Session> ac,
            CaseInsensitiveMap<String> config, NetClient netClient, String[] servers, Random random) {
        SessionContext ctx = new SessionContext(ac);
        try {
            createSessionRandom(ctx, ci, config, netClient, servers, random);
        } catch (Throwable t) {
            ctx.fail(t);
        }
    }

    private static void createSessionRandom(SessionContext ctx, ConnectionInfo ci,
            CaseInsensitiveMap<String> config, NetClient netClient, String[] servers, Random random) {
        final int randomIndex;
        final String server;
        try {
            randomIndex = random.nextInt(servers.length);
            server = servers[randomIndex];
        } catch (Throwable t) {
            ctx.fail(t);
            return;
        }
        AsyncCallback<Session> subAc = AsyncCallback.createSingleThreadCallback();
        SessionContext subCtx = new SessionContext(subAc);
        final AtomicBoolean subHandled = new AtomicBoolean();
        subAc.onComplete(ar -> {
            if (!subHandled.compareAndSet(false, true))
                return;
            try {
                if (ar.isSucceeded()) {
                    Session session = ar.getResult();
                    if (!ctx.complete(session))
                        closeSessionQuietly(session);
                    return;
                }
                // 如果已经是最后一个了那就可以直接抛异常了，否则再选其他的
                if (servers.length == 1) {
                    Throwable e = DbException.getCause(ar.getCause());
                    e = DbException.get(ErrorCode.CONNECTION_BROKEN_1, e, ci.getServers());
                    ctx.fail(e);
                } else {
                    int len = servers.length;
                    String[] newServers = new String[len - 1];
                    for (int i = 0, j = 0; j < len; j++) {
                        if (j != randomIndex)
                            newServers[i++] = servers[j];
                    }
                    try {
                        createSessionRandom(ctx, ci, config, netClient, newServers, random);
                    } catch (Throwable t) {
                        ctx.fail(t);
                    }
                }
            } catch (Throwable t) {
                ctx.fail(t);
            }
        });
        try {
            createClientSession(subCtx, ci, config, netClient, server);
        } catch (Throwable t) {
            subCtx.fail(t);
        }
    }

    private static void createClientSession(ConnectionInfo ci, AsyncCallback<Session> ac,
            CaseInsensitiveMap<String> config, NetClient netClient, String server) {
        SessionContext ctx = new SessionContext(ac);
        try {
            createClientSession(ctx, ci, config, netClient, server);
        } catch (Throwable t) {
            ctx.fail(t);
        }
    }

    private static void createClientSession(SessionContext ctx, ConnectionInfo ci,
            CaseInsensitiveMap<String> config, NetClient netClient, String server) {
        final ClientSessionAttempt attempt = new ClientSessionAttempt();
        final AtomicBoolean connectionHandled = new AtomicBoolean();
        try {
            NetNode node = NetNode.createTCP(server);
            Scheduler scheduler = ci.getScheduler();
            // 多个客户端session会共用同一条TCP连接
            netClient.createConnection(config, node, scheduler).onComplete(ar1 -> {
                // createConnection future is completed once at the NetClientBase
                // boundary, but guard here too: a duplicate callback must not
                // create a second session/attempt on the same connection.
                if (!connectionHandled.compareAndSet(false, true))
                    return;
                if (!ar1.isSucceeded()) {
                    Throwable cause = ar1.getCause();
                    attempt.cleanup(cause);
                    ctx.fail(cause);
                    return;
                }
                TcpClientConnection tcpConnection;
                try {
                    if (DbException.ASSERT) {
                        DbException.assertTrue(ar1.getResult() instanceof TcpClientConnection);
                    }
                    tcpConnection = (TcpClientConnection) ar1.getResult();
                } catch (Throwable t) {
                        ctx.fail(t);
                        return;
                    }
                boolean sessionRegistered = false;
                try {
                    // 每一个通过网络传输的协议包都会带上sessionId，
                    // 这样就能在同一条TCP连接中区分不同的客户端session了
                    attempt.tcpConnection.set(tcpConnection);
                    int sessionId = tcpConnection.getNextId();
                    ClientSession clientSession = new ClientSession(tcpConnection, ci, server,
                            sessionId);
                    attempt.session.set(clientSession);
                    if (!attempt.isActive()) {
                        // Cleanup already claimed this attempt before the session was
                        // published; do not register it anywhere.
                        attempt.session.compareAndSet(clientSession, null);
                        tcpConnection.releaseReservedSessionSlot();
                        discardOrphanSession(clientSession);
                        return;
                    }
                    // Register with the scheduler before attaching to the tcp connection.
                    // If the connection closes concurrently right after addSession,
                    // TcpClientConnection.close() invokes ClientSession.close() which
                    // removes the scheduler registration. The reverse order could
                    // register a closed orphan after its cleanup already ran.
                    if (scheduler != null) {
                        clientSession.setScheduler(scheduler);
                        scheduler.addSession(clientSession);
                    }
                    if (!tcpConnection.addSession(sessionId, clientSession)) {
                        Throwable cause = tcpConnection.getPendingException();
                        throw DbException.get(ErrorCode.CONNECTION_BROKEN_1, cause,
                                "connection closed");
                    }
                    sessionRegistered = true;
                    attempt.tcpRegistered.set(true);
                    if (!attempt.isActive()) {
                        // Cleanup won the race before tcp registration was visible;
                        // undo the registration so no closed orphan stays attached.
                        tcpConnection.removeSession(sessionId);
                        discardOrphanSession(clientSession);
                        return;
                    }
                    final ClientSession cs = clientSession;
                    Future<Session> initFuture;
                    synchronized (attempt.initLock) {
                        if (!attempt.isActive())
                            return;
                        int initPacketId = tcpConnection.getNextId();
                        attempt.initPacketId.set(initPacketId);
                        cs.markSessionInitPossiblySent();
                        initFuture = cs.<Session, SessionInitAck> send(new SessionInit(ci),
                                initPacketId, ack -> {
                                    cs.setProtocolVersion(ack.clientVersion);
                                    cs.setAutoCommit(ack.autoCommit);
                                    cs.setRunMode(ack.runMode);
                                    return cs;
                                });
                        attempt.initFuture.set(initFuture);
                    }
                    final AtomicBoolean initHandled = new AtomicBoolean();
                    initFuture.onComplete(ar2 -> {
                        if (!initHandled.compareAndSet(false, true))
                            return;
                        Session handedOffSession = null;
                        try {
                            if (ar2.isSucceeded()) {
                                Session session = ar2.getResult();
                                if (ci.isAutoReconnect()) {
                                    session = new AutoReconnectSession(ci, session);
                                }
                                // Only the thread that atomically moves ACTIVE -> HANDED_OFF
                                // owns the session. A concurrent cleanup can only move
                                // ACTIVE -> CLEANING and will then close the orphan itself.
                                if (attempt.tryHandOff() != ClientSessionAttempt.ACTIVE) {
                                    // cleanup owns attempt.session (the raw ClientSession);
                                    // the session held here may be an AutoReconnectSession
                                    // wrapper around it, so close our own reference too.
                                    closeSessionQuietly(session);
                                    return;
                                }
                                if (NetFactory.isBio(config)) {
                                    // Only a delivered BIO session owns the
                                    // per-createSession NetClient; failed
                                    // failover attempts must keep it open for
                                    // the remaining servers.
                                    TcpClientConnection handedOffTcp = attempt.tcpConnection.get();
                                    if (handedOffTcp != null) {
                                        handedOffTcp.setCloseNetClientOnClose(true);
                                    }
                                }
                                handedOffSession = session;
                                if (!ctx.complete(session))
                                    closeSessionQuietly(session);
                            } else {
                                Throwable cause = ar2.getCause();
                                attempt.cleanup(cause);
                                ctx.fail(cause);
                            }
                        } catch (Throwable t) {
                            if (handedOffSession != null) {
                                // 已经 HANDED_OFF：attempt.cleanup 会因非 ACTIVE 跳过，
                                // 必须在这里关闭已交付的 session，避免资源泄漏。
                                closeSessionQuietly(handedOffSession);
                            } else {
                                attempt.cleanup(t);
                            }
                            ctx.fail(t);
                        }
                    });
                } catch (Throwable t) {
                    if (!sessionRegistered && tcpConnection != null) {
                        tcpConnection.releaseReservedSessionSlot();
                    }
                    attempt.cleanup(t);
                    ctx.fail(t);
                }
            });
        } catch (Throwable t) {
            attempt.cleanup(t);
            ctx.fail(t);
        }
    }

    private static final class ClientSessionAttempt {
        static final int ACTIVE = 0;
        static final int HANDED_OFF = 1;
        static final int CLEANING = 2;

        final AtomicInteger state = new AtomicInteger(ACTIVE);
        final AtomicReference<ClientSession> session = new AtomicReference<>();
        final AtomicBoolean tcpRegistered = new AtomicBoolean();
        final AtomicReference<TcpClientConnection> tcpConnection = new AtomicReference<>();
        final AtomicInteger initPacketId = new AtomicInteger();
        final AtomicReference<Future<Session>> initFuture = new AtomicReference<>();
        final Object initLock = new Object();

        boolean isActive() {
            return state.get() == ACTIVE;
        }

        // Returns the previous state: ACTIVE means this caller handed off the session.
        int tryHandOff() {
            if (state.compareAndSet(ACTIVE, HANDED_OFF))
                return ACTIVE;
            return state.get();
        }

        void cleanup(Throwable cause) {
            if (!state.compareAndSet(ACTIVE, CLEANING))
                return;
            ClientSession cs = session.getAndSet(null);
            if (cs == null)
                return;
            if (tcpRegistered.get()) {
                // Close the orphan first so a caller woken by the pending callback's
                // failure observes the fully detached session/connection state.
                closeOrphanSession(cs);
                clearPendingInitCallback(cs, cause);
            } else {
                discardOrphanSession(cs);
            }
        }

        private void clearPendingInitCallback(ClientSession cs, Throwable cause) {
            int packetId;
            Future<Session> future;
            synchronized (initLock) {
                packetId = initPacketId.getAndSet(0);
                future = initFuture.getAndSet(null);
            }
            if (packetId <= 0)
                return;
            TcpClientConnection tcp = tcpConnection.get();
            Throwable failure = cause != null ? cause
                    : DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                            "session creation attempt cleaned up");
            if (tcp != null) {
                try {
                    // Atomically removes the packetId's callback (if still pending) and
                    // fails it exactly once, so a late SessionInitAck cannot resurrect
                    // the orphan. Works whether future is the raw AckAsyncCallback or
                    // the sendViaScheduler result callback.
                    tcp.failAsyncCallback(packetId, failure);
                    return;
                } catch (Throwable ignored) {
                }
            }
            cs.removeAsyncCallback(packetId);
        }
    }

    private static final class SessionContext {
        final AsyncCallback<Session> ac;
        final AtomicBoolean completed = new AtomicBoolean();
        final Runnable failureCleanup;

        SessionContext(AsyncCallback<Session> ac) {
            this(ac, null);
        }

        SessionContext(AsyncCallback<Session> ac, Runnable failureCleanup) {
            this.ac = ac;
            this.failureCleanup = failureCleanup;
        }

        boolean complete(Session session) {
            if (completed.compareAndSet(false, true)) {
                ac.setAsyncResult(session);
                return true;
            }
            return false;
        }

        void fail(Throwable cause) {
            if (completed.compareAndSet(false, true)) {
                if (cause == null)
                    cause = DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                            "failed to create session");
                ac.setAsyncResult(cause);
                if (failureCleanup != null) {
                    try {
                        failureCleanup.run();
                    } catch (Throwable ignore) {
                    }
                }
            }
        }
    }

    private static void closeSessionQuietly(Session session) {
        if (session == null)
            return;
        try {
            session.close();
        } catch (Throwable ignored) {
        }
    }

    private static void closeOrphanSession(ClientSession session) {
        try {
            if (!session.isSessionInitPossiblySent()) {
                session.suppressSessionCloseOnClose();
            }
            session.close();
        } catch (Throwable ignored) {
        }
    }

    private static void discardOrphanSession(ClientSession session) {
        try {
            session.closeOrphan();
        } catch (Throwable ignored) {
        }
    }
}
