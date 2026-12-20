/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.common.exceptions.DbException;
import com.lealone.db.ConnectionSetting;
import com.lealone.db.DbObjectType;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.SessionInfo;
import com.lealone.db.session.SessionStatus;
import com.lealone.db.table.Table;
import com.lealone.server.handler.PacketHandler;
import com.lealone.server.handler.PacketHandlers;
import com.lealone.server.protocol.Packet;
import com.lealone.server.protocol.PacketType;
import com.lealone.server.protocol.session.SessionTransactionStatement;
import com.lealone.server.protocol.statement.StatementUpdateAck;
import com.lealone.server.scheduler.PacketHandleTask;
import com.lealone.server.scheduler.ServerSessionInfo;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Round-13 Phase A protocol/session commit regressions:
 * (1) protocol COMMIT uses asyncCommit with a result handler and sends ack or
 * error only after commitFinal/failure cleanup; DDL commit action failures are
 * returned on the COMMIT response instead of being swallowed;
 * (2) protocol ROLLBACK consumes pendingDdlRollbackError on the ROLLBACK
 * response and does not pollute the next statement;
 * (3) while async commit is in progress (TRANSACTION_COMMITTING) the session
 * cannot execute the next command (canExecuteNextCommand/yieldable/status);
 * (4) the asyncHandler == null path makes commit failures visible.
 */
public class ThirteenthRoundSessionCommitProtocolTest extends SqlAssertTestBase {

    public ThirteenthRoundSessionCommitProtocolTest() {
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

    private void resetBaseTransaction() {
        try {
            executeUpdate("ROLLBACK");
        } catch (Throwable ignore) {
        }
        try {
            executeUpdate("SET AUTOCOMMIT TRUE");
        } catch (Throwable ignore) {
        }
    }

    private static long queryLong(Statement st, String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            assertTrue("no row for: " + sql, rs.next());
            return rs.getLong(1);
        }
    }

    private static boolean messageContains(Throwable t, String expected) {
        Throwable current = t;
        while (current != null) {
            if (current.getMessage() != null && current.getMessage().contains(expected))
                return true;
            Throwable next = current.getCause();
            if (next == current)
                break;
            current = next;
        }
        return false;
    }

    private static void injectDdlCommitActionFailure(ServerSession sess, String tableName,
            String message) {
        Schema schema = sess.getDatabase().findSchema(null, "PUBLIC");
        assertNotNull(schema);
        Table table = schema.findTableOrView(sess, tableName.toUpperCase());
        assertNotNull(table);
        DbObjectLock lock = schema.tryExclusiveLock(DbObjectType.TABLE_OR_VIEW, sess);
        assertNotNull("could not acquire test DDL table lock", lock);
        table.addDdlAction(sess, lock, null, () -> {
            throw DbException.get(ErrorCode.GENERAL_ERROR_1, message);
        });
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

    private static class RecordingTask extends PacketHandleTask {
        Packet response;
        Throwable error;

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

    @SuppressWarnings("unchecked")
    private static PacketHandler<SessionTransactionStatement> tStatementHandler() {
        return (PacketHandler<SessionTransactionStatement>) PacketHandlers
                .getHandler(PacketType.SESSION_TRANSACTION_STATEMENT);
    }

    @SuppressWarnings("unchecked")
    private static RecordingTask newTask(ServerSession sess, Packet packet,
            PacketHandler<SessionTransactionStatement> handler) {
        SessionInfo oldSi = sess.getSessionInfo();
        ServerSessionInfo si = new ServerSessionInfo(sess.getScheduler(), null, sess, 999, 0);
        RecordingTask task = new RecordingTask(1, si, packet,
                (PacketHandler<Packet>) (PacketHandler<?>) handler);
        // Restore the session's original SessionInfo immediately: only the task
        // needs the synthetic ServerSessionInfo to reach task.session.
        sess.setSessionInfo(oldSi);
        return task;
    }

    @Test(timeout = 60000)
    public void protocolCommitTaskReportsDdlCommitActionFailureInsteadOfAck() throws Exception {
        String t = "R13_CP_COMMIT_ERR";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            ServerSession sess = session(c1);
            s1.executeUpdate("INSERT INTO " + t + " VALUES(1, 10)");
            injectDdlCommitActionFailure(sess, t, "r13 protocol commit ddl failure");

            RecordingTask task = newTask(sess, new SessionTransactionStatement(
                    SessionTransactionStatement.COMMIT), tStatementHandler());
            Packet ack = tStatementHandler().handle(task,
                    new SessionTransactionStatement(SessionTransactionStatement.COMMIT));
            assertNull("COMMIT task must complete asynchronously", ack);
            assertNull("COMMIT failure must not send an early/success ack",
                    task.response);
            assertNotNull("COMMIT failure must be sent as an error response", task.error);
            assertTrue("error must carry DDL commit action message: " + task.error,
                    messageContains(task.error, "r13 protocol commit ddl failure"));
            assertNull("failed commit must clean session transaction state",
                    sess.peekTransaction());
            assertFalse("session must not remain in TRANSACTION_COMMITTING",
                    sess.getStatus() == SessionStatus.TRANSACTION_COMMITTING);
            assertTrue("next command must be allowed after commit completion",
                    sess.canExecuteNextCommand());
            assertEquals("DDL commit action failure must not pollute the next statement", 1L,
                    queryLong(s1, "SELECT COUNT(*) FROM " + t));
            c1.setAutoCommit(true);
        } finally {
            closeQuietly(c1);
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void protocolCommitTaskSendsAckOnlyOnSuccess() throws Exception {
        String t = "R13_CP_COMMIT_OK";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        Connection c2 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            ServerSession sess = session(c1);
            s1.executeUpdate("INSERT INTO " + t + " VALUES(1, 20)");
            RecordingTask task = newTask(sess, new SessionTransactionStatement(
                    SessionTransactionStatement.COMMIT), tStatementHandler());
            Packet ack = tStatementHandler().handle(task,
                    new SessionTransactionStatement(SessionTransactionStatement.COMMIT));
            assertNull(ack);
            assertNull("successful commit must not send error", task.error);
            assertTrue("successful commit must send StatementUpdateAck",
                    task.response instanceof StatementUpdateAck);
            assertNull(sess.peekTransaction());
            assertTrue(sess.canExecuteNextCommand());
            c2 = getConnection();
            Statement s2 = c2.createStatement();
            assertEquals(1L, queryLong(s2, "SELECT COUNT(*) FROM " + t));
            c1.setAutoCommit(true);
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void protocolRollbackTaskReportsDdlRollbackErrorAndClearsPendingError()
            throws Exception {
        String t = "R13_CP_RB_ERR";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            ServerSession sess = session(c1);
            s1.executeUpdate("INSERT INTO " + t + " VALUES(1, 30)");
            injectDdlRollbackActionFailure(sess, t, "r13 protocol rollback ddl failure");

            RecordingTask task = newTask(sess, new SessionTransactionStatement(
                    SessionTransactionStatement.ROLLBACK), tStatementHandler());
            Packet ack = tStatementHandler().handle(task,
                    new SessionTransactionStatement(SessionTransactionStatement.ROLLBACK));
            assertNull("ROLLBACK failure must send error instead of ack", ack);
            assertNull("ROLLBACK failure must not send success ack", task.response);
            assertNotNull("ROLLBACK failure must be returned on this response", task.error);
            assertTrue("ROLLBACK error must carry DDL rollback message: " + task.error,
                    messageContains(task.error, "r13 protocol rollback ddl failure"));
            assertNull(sess.peekTransaction());
            assertNull("pending DDL rollback error must be consumed by ROLLBACK",
                    sess.takePendingDdlRollbackError());
            // Next statement must not throw the stale rollback action error.
            assertEquals(1L, queryLong(s1, "SELECT 1"));
            assertEquals("rolled back insert must be gone", 0L,
                    queryLong(s1, "SELECT COUNT(*) FROM " + t));
            s1.executeUpdate("INSERT INTO " + t + " VALUES(2, 32)");
            s1.executeUpdate("COMMIT");
            assertEquals(1L, queryLong(s1, "SELECT COUNT(*) FROM " + t));
            c1.setAutoCommit(true);
        } finally {
            closeQuietly(c1);
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void directProtocolHandlerCommitAndRollbackErrorsAreVisible() throws Exception {
        String t = "R13_CP_DIRECT";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            ServerSession sess = session(c1);
            PacketHandler<SessionTransactionStatement> handler = tStatementHandler();

            // Direct handler COMMIT path: null-handler asyncCommit degrades to
            // synchronous commit so DDL commit action errors are thrown to caller.
            s1.executeUpdate("INSERT INTO " + t + " VALUES(1, 40)");
            injectDdlCommitActionFailure(sess, t, "r13 direct handler commit failure");
            try {
                handler.handle(sess,
                        new SessionTransactionStatement(SessionTransactionStatement.COMMIT));
                fail("direct protocol COMMIT must surface DDL commit action failure");
            } catch (RuntimeException e) {
                assertTrue("unexpected error: " + e,
                        messageContains(e, "r13 direct handler commit failure"));
            }
            assertEquals(1L, queryLong(s1, "SELECT COUNT(*) FROM " + t));
            assertEquals(1L, queryLong(s1, "SELECT 1"));

            // Direct handler ROLLBACK path: rollback action failure must be
            // thrown and consumed, and not pollute the following statement.
            c1.setAutoCommit(false);
            s1.executeUpdate("INSERT INTO " + t + " VALUES(2, 42)");
            injectDdlRollbackActionFailure(sess, t, "r13 direct handler rollback failure");
            try {
                handler.handle(sess,
                        new SessionTransactionStatement(SessionTransactionStatement.ROLLBACK));
                fail("direct protocol ROLLBACK must surface DDL rollback action failure");
            } catch (RuntimeException e) {
                assertTrue("unexpected error: " + e,
                        messageContains(e, "r13 direct handler rollback failure"));
            }
            assertNull(sess.takePendingDdlRollbackError());
            assertEquals(1L, queryLong(s1, "SELECT 1"));
            s1.executeUpdate("INSERT INTO " + t + " VALUES(3, 43)");
            s1.executeUpdate("COMMIT");
            assertEquals(2L, queryLong(s1, "SELECT COUNT(*) FROM " + t));
            c1.setAutoCommit(true);
        } finally {
            closeQuietly(c1);
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void asyncHandlerResultCompletesCleanupBeforeCallbackAndReportsFailure()
            throws Exception {
        String t = "R13_CP_ASYNC_RESULT";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            ServerSession sess = session(c1);
            s1.executeUpdate("INSERT INTO " + t + " VALUES(1, 50)");
            injectDdlCommitActionFailure(sess, t, "r13 async result ddl failure");
            AtomicReference<Throwable> cause = new AtomicReference<>();
            AtomicReference<SessionStatus> statusAtCallback = new AtomicReference<>();
            boolean[] txNullAtCallback = new boolean[1];
            boolean[] canExecuteAtCallback = new boolean[1];
            AsyncResult<Integer> result = new AsyncResult<>(0);
            sess.asyncCommit(ar -> {
                cause.set(ar.getCause());
                statusAtCallback.set(sess.getStatus());
                txNullAtCallback[0] = sess.peekTransaction() == null;
                canExecuteAtCallback[0] = sess.canExecuteNextCommand();
            }, result);
            assertNotNull("failure result must be delivered to handler", cause.get());
            assertTrue("failure must carry DDL commit action message: " + cause.get(),
                    messageContains(cause.get(), "r13 async result ddl failure"));
            assertTrue("session transaction must be cleaned before callback",
                    txNullAtCallback[0]);
            assertFalse("status must leave TRANSACTION_COMMITTING before callback",
                    statusAtCallback.get() == SessionStatus.TRANSACTION_COMMITTING);
            assertTrue("next command must be allowed after commit cleanup",
                    canExecuteAtCallback[0]);
            assertEquals(1L, queryLong(s1, "SELECT COUNT(*) FROM " + t));
            c1.setAutoCommit(true);
        } finally {
            closeQuietly(c1);
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void asyncHandlerNullMakesCommitFailureVisibleSynchronously() throws Exception {
        String t = "R13_CP_NO_HANDLER";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            ServerSession sess = session(c1);
            s1.executeUpdate("INSERT INTO " + t + " VALUES(1, 60)");
            injectDdlCommitActionFailure(sess, t, "r13 no-handler async commit failure");
            try {
                sess.asyncCommit();
                fail("asyncCommit with null handler must surface commit failure");
            } catch (RuntimeException e) {
                assertTrue("unexpected error: " + e,
                        messageContains(e, "r13 no-handler async commit failure"));
            }
            assertNull("no-handler commit failure must still clean session",
                    sess.peekTransaction());
            assertNull(sess.takePendingDdlRollbackError());
            assertEquals(1L, queryLong(s1, "SELECT COUNT(*) FROM " + t));
            c1.setAutoCommit(true);
        } finally {
            closeQuietly(c1);
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void committingStatusBlocksNextCommandAndExposesYieldableBarrier() throws Exception {
        Connection c1 = null;
        try {
            c1 = getConnection();
            c1.setAutoCommit(false);
            ServerSession sess = session(c1);
            sess.setStatus(SessionStatus.TRANSACTION_COMMITTING);
            try {
                assertFalse("next command must be blocked while committing",
                        sess.canExecuteNextCommand());
                assertNotNull("committing session must expose a non-null yieldable barrier",
                        sess.getYieldableCommand());
                assertNull("yieldable barrier must not be executable by scheduler",
                        sess.getYieldableCommand(false, null));
            } finally {
                sess.setStatus(SessionStatus.TRANSACTION_NOT_COMMIT);
            }
            assertTrue("next command must be allowed after committing ends",
                    sess.canExecuteNextCommand());
            assertNull(sess.getYieldableCommand());
            c1.setAutoCommit(true);
        } finally {
            closeQuietly(c1);
        }
    }
}
