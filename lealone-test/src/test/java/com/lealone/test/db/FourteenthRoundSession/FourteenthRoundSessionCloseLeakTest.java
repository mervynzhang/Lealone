/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db.FourteenthRoundSession;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Statement;
import java.util.HashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.common.exceptions.DbException;
import com.lealone.db.ConnectionSetting;
import com.lealone.db.DataBuffer;
import com.lealone.db.Database;
import com.lealone.db.DbObjectType;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.scheduler.InternalScheduler;
import com.lealone.db.scheduler.Scheduler;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.SessionStatus;
import com.lealone.db.table.Table;
import com.lealone.net.NetBuffer;
import com.lealone.net.WritableChannel;
import com.lealone.server.TcpServerConnection;
import com.lealone.server.handler.PacketHandler;
import com.lealone.server.handler.PacketHandlers;
import com.lealone.server.protocol.Packet;
import com.lealone.server.protocol.PacketType;
import com.lealone.server.protocol.session.SessionTransactionStatement;
import com.lealone.server.scheduler.PacketHandleTask;
import com.lealone.server.scheduler.ServerSessionInfo;
import com.lealone.sql.PreparedSQLStatement;
import com.lealone.test.sql.SqlAssertTestBase;
import com.lealone.transaction.Transaction;

/**
 * Round-14 Phase A close path leak regressions:
 * (1) TcpServerConnection.closeSession must close the session even when
 * rollback throws pendingDdlRollbackError (rollback and close are separated);
 * (2) a session in TRANSACTION_COMMITTING (protocol COMMIT has no yieldable
 * command, only the scheduler barrier) must be registered for
 * close-after-commit instead of silently ignored, both for SessionClose packets
 * and connection/server close loops; it closes once commit finishes.
 */
public class FourteenthRoundSessionCloseLeakTest extends SqlAssertTestBase {

    public FourteenthRoundSessionCloseLeakTest() {
        addConnectionParameter(ConnectionSetting.IS_SHARED, "false");
    }

    private static ServerSession session(Connection c) {
        return (ServerSession) ((JdbcConnection) c).getSession();
    }

    private static void closeQuietly(Connection c) {
        if (c != null) {
            try {
                if (!c.getAutoCommit())
                    c.rollback();
            } catch (Throwable ignore) {
            }
            try {
                c.close();
            } catch (Throwable ignore) {
            }
        }
    }

    private static void injectDdlRollbackActionFailure(ServerSession sess, String tableName,
            String message) {
        Schema schema = sess.getDatabase().findSchema(null, "PUBLIC");
        assertNotNull(schema);
        Table table = schema.findTableOrView(sess, tableName.toUpperCase());
        assertNotNull(table);
        DbObjectLock lock = schema.tryExclusiveLock(DbObjectType.TABLE_OR_VIEW, sess);
        assertNotNull("could not acquire test DDL table lock", lock);
        table.addDdlAction(sess, lock, () -> {
            throw DbException.get(ErrorCode.GENERAL_ERROR_1, message);
        }, null);
    }

    private static WritableChannel dummyChannel() {
        return (WritableChannel) Proxy.newProxyInstance(
                FourteenthRoundSessionCloseLeakTest.class.getClassLoader(),
                new Class<?>[] { WritableChannel.class }, (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        if ("toString".equals(method.getName()))
                            return "R14DummyChannel";
                        if ("hashCode".equals(method.getName()))
                            return Integer.valueOf(0);
                        if ("equals".equals(method.getName()))
                            return Boolean.FALSE;
                    }
                    if ("getHost".equals(method.getName()))
                        return "localhost";
                    if ("getLocalHost".equals(method.getName()))
                        return "localhost";
                    Class<?> rt = method.getReturnType();
                    if (rt == boolean.class)
                        return Boolean.FALSE;
                    if (rt == int.class)
                        return Integer.valueOf(0);
                    if (rt == long.class)
                        return Long.valueOf(0L);
                    return null;
                });
    }

    private static InternalScheduler dummyScheduler() {
        NetBuffer inBuffer = new NetBuffer(DataBuffer.createDirect());
        NetBuffer outBuffer = new NetBuffer(DataBuffer.createDirect());
        return (InternalScheduler) Proxy.newProxyInstance(
                FourteenthRoundSessionCloseLeakTest.class.getClassLoader(),
                new Class<?>[] { InternalScheduler.class }, (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        if ("toString".equals(method.getName()))
                            return "R14DummyScheduler";
                        if ("hashCode".equals(method.getName()))
                            return Integer.valueOf(0);
                        if ("equals".equals(method.getName()))
                            return Boolean.FALSE;
                    }
                    if ("getInputBuffer".equals(method.getName()))
                        return inBuffer;
                    if ("getOutputBuffer".equals(method.getName()))
                        return outBuffer;
                    Class<?> rt = method.getReturnType();
                    if (rt == boolean.class)
                        return Boolean.FALSE;
                    if (rt == int.class)
                        return Integer.valueOf(0);
                    if (rt == long.class)
                        return Long.valueOf(0L);
                    return null;
                });
    }

    @SuppressWarnings("unchecked")
    private static void installSession(TcpServerConnection conn, int clientSessionId,
            ServerSessionInfo si) throws Exception {
        Field f = TcpServerConnection.class.getDeclaredField("sessions");
        f.setAccessible(true);
        HashMap<Integer, ServerSessionInfo> sessions = (HashMap<Integer, ServerSessionInfo>) f
                .get(conn);
        sessions.put(clientSessionId, si);
    }

    private static boolean databaseContains(Database db, ServerSession s) {
        for (ServerSession x : db.getSessions(false)) {
            if (x == s)
                return true;
        }
        return false;
    }

    private static final class RecordingTask extends PacketHandleTask {
        volatile Packet response;
        volatile Throwable error;

        RecordingTask(int packetId, ServerSessionInfo si, Packet packet,
                PacketHandler<Packet> handler) {
            super(packetId, si, packet, handler, null);
        }

        @Override
        public void sendResponse(Packet ack) {
            response = ack;
        }

        @Override
        public void sendError(Throwable t) {
            error = t;
        }
    }

    @Test(timeout = 60000)
    public void closeSessionRollbackErrorStillClosesAndRemovesSession() throws Exception {
        String t = "R14_CLOSE_ROLLBACK_ERR";
        try {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        } catch (Throwable ignore) {
        }
        Connection c1 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            s1.executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
            ServerSession sess = session(c1);
            injectDdlRollbackActionFailure(sess, t, "r14 close rollback ddl failure");

            InternalScheduler scheduler = dummyScheduler();
            TcpServerConnection conn = new TcpServerConnection(null, dummyChannel(), scheduler);
            ServerSessionInfo si = new ServerSessionInfo(scheduler, conn, sess, 4321, 0);
            installSession(conn, 4321, si);

            // rollback()会抛pendingDdlRollbackError，但close必须仍然执行并摘除session
            conn.closeSession(123, 4321);
            assertTrue("session must be closed even when rollback throws", sess.isClosed());
            assertNull("failed rollback must still clean session transaction",
                    sess.peekTransaction());
            assertFalse("closed session must be removed from database.userSessions",
                    databaseContains(sess.getDatabase(), sess));
            assertEquals("connection session map must remove closed session", 0,
                    conn.getSessionCount());
        } finally {
            closeQuietly(c1);
            try {
                executeUpdate("SET AUTOCOMMIT TRUE");
                executeUpdate("DROP TABLE IF EXISTS " + t);
            } catch (Throwable ignore) {
            }
        }
    }

    @Test(timeout = 60000)
    public void committingSessionCloseIsDeferredUntilCommitFinishes() throws Exception {
        Connection c1 = null;
        try {
            c1 = getConnection();
            c1.setAutoCommit(false);
            ServerSession sess = session(c1);
            sess.setStatus(SessionStatus.TRANSACTION_COMMITTING);

            InternalScheduler scheduler = dummyScheduler();
            TcpServerConnection conn = new TcpServerConnection(null, dummyChannel(), scheduler);
            ServerSessionInfo si = new ServerSessionInfo(scheduler, conn, sess, 4322, 0);
            installSession(conn, 4322, si);
            assertTrue("protocol COMMIT has no yieldableCommand, only status barrier",
                    !sess.hasActiveYieldableCommand());
            assertNotNull("commit barrier must remain visible to scheduler", sess
                    .getYieldableCommand());

            conn.closeSession(123, 4322);
            assertFalse("session must not be force-closed while commit is in progress",
                    sess.isClosed());
            assertTrue("session must stay registered until deferred close runs",
                    databaseContains(sess.getDatabase(), sess));
            assertEquals("connection keeps session until commit finishes", 1,
                    conn.getSessionCount());

            // 模拟异步提交完成离开TRANSACTION_COMMITTING
            sess.setStatus(SessionStatus.TRANSACTION_NOT_START);
            sess.notifyCloseAfterCommitIfReady();
            assertTrue("deferred close must close session after commit finishes",
                    sess.isClosed());
            assertFalse("deferred close must remove session from database",
                    databaseContains(sess.getDatabase(), sess));
            assertEquals("deferred close must remove session from connection map", 0,
                    conn.getSessionCount());
        } finally {
            closeQuietly(c1);
        }
    }

    @Test(timeout = 60000)
    public void connectionCloseLoopWithCommittingSessionClosesAfterCommit() throws Exception {
        Connection c1 = null;
        try {
            c1 = getConnection();
            c1.setAutoCommit(false);
            ServerSession sess = session(c1);
            sess.setStatus(SessionStatus.TRANSACTION_COMMITTING);

            InternalScheduler scheduler = dummyScheduler();
            TcpServerConnection conn = new TcpServerConnection(null, dummyChannel(), scheduler);
            ServerSessionInfo si = new ServerSessionInfo(scheduler, conn, sess, 4323, 0);
            installSession(conn, 4323, si);

            conn.close();
            assertFalse("committing session is closed after commit completes, not force-closed",
                    sess.isClosed());
            sess.setStatus(SessionStatus.TRANSACTION_NOT_START);
            sess.notifyCloseAfterCommitIfReady();
            assertTrue("server close loop deferred session must close after commit", sess.isClosed());
            assertFalse("server close loop deferred session must leave database sessions",
                    databaseContains(sess.getDatabase(), sess));
        } finally {
            closeQuietly(c1);
        }
    }

    @SuppressWarnings("unchecked")
    private static PacketHandler<Packet> tStatementHandler() {
        return (PacketHandler<Packet>) (PacketHandler<?>) PacketHandlers
                .getHandler(PacketType.SESSION_TRANSACTION_STATEMENT);
    }

    @Test(timeout = 60000)
    public void protocolCommitInProgressDisconnectDefersCloseUntilCommitCompletes()
            throws Exception {
        String t = "R14_PROTOCOL_COMMIT_CLOSE";
        try {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        } catch (Throwable ignore) {
        }
        Connection c1 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            s1.executeUpdate("INSERT INTO " + t + " VALUES(1, 10)");
            ServerSession sess = session(c1);

            InternalScheduler scheduler = dummyScheduler();
            TcpServerConnection conn = new TcpServerConnection(null, dummyChannel(), scheduler);
            ServerSessionInfo si = new ServerSessionInfo(scheduler, conn, sess, 4324, 0);
            installSession(conn, 4324, si);

            final CountDownLatch entered = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            Transaction tx = sess.peekTransaction();
            assertNotNull(tx);
            tx.addCommitListener(() -> {
                entered.countDown();
                try {
                    if (!release.await(15, TimeUnit.SECONDS))
                        throw new RuntimeException("r14 commit listener timed out");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });

            final PacketHandler<Packet> handler = tStatementHandler();
            final RecordingTask task = new RecordingTask(1, si,
                    new SessionTransactionStatement(SessionTransactionStatement.COMMIT), handler);
            final AtomicReference<Throwable> threadError = new AtomicReference<>();
            Thread commitThread = new Thread(() -> {
                try {
                    handler.handle(task,
                            new SessionTransactionStatement(SessionTransactionStatement.COMMIT));
                } catch (Throwable e) {
                    threadError.set(e);
                }
            }, "r14-protocol-commit");
            commitThread.setDaemon(true);
            commitThread.start();
            assertTrue("protocol COMMIT must enter commit listener",
                    entered.await(10, TimeUnit.SECONDS));
            assertEquals("session must be in TRANSACTION_COMMITTING while commit blocked",
                    SessionStatus.TRANSACTION_COMMITTING, sess.getStatus());
            assertTrue("protocol COMMIT has no active yieldable command",
                    !sess.hasActiveYieldableCommand());

            // TCP断开/SessionClose在COMMIT进行中到达，不能静默忽略导致泄漏
            conn.closeSession(99, 4324);
            assertFalse("session must stay open until commit completes", sess.isClosed());
            assertEquals("session must stay in connection map until commit completes", 1,
                    conn.getSessionCount());
            assertTrue("session must still be registered in database while committing",
                    databaseContains(sess.getDatabase(), sess));

            release.countDown();
            commitThread.join(15000);
            assertFalse("protocol commit thread hung", commitThread.isAlive());
            assertNull("protocol commit handler must not throw: " + threadError.get(),
                    threadError.get());
            assertNotNull("protocol COMMIT must send ack before deferred close", task.response);
            assertNull("protocol COMMIT must not send error: " + task.error, task.error);
            assertTrue("deferred close must close session after commit finishes", sess.isClosed());
            assertFalse("deferred close must remove session from database",
                    databaseContains(sess.getDatabase(), sess));
            assertEquals("deferred close must remove session from connection", 0,
                    conn.getSessionCount());
            assertTrue("committed row must remain visible after close",
                    ((Number) queryObject("SELECT COUNT(*) FROM " + t)).intValue() == 1);
        } finally {
            closeQuietly(c1);
            try {
                executeUpdate("SET AUTOCOMMIT TRUE");
                executeUpdate("DROP TABLE IF EXISTS " + t);
            } catch (Throwable ignore) {
            }
        }
    }
}
