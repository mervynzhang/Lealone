/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db.FifteenthRoundSession;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.ConnectionSetting;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.SessionInfo;
import com.lealone.db.session.SessionStatus;
import com.lealone.server.handler.PacketHandler;
import com.lealone.server.handler.PacketHandlers;
import com.lealone.server.protocol.Packet;
import com.lealone.server.protocol.PacketType;
import com.lealone.server.protocol.batch.BatchStatementUpdate;
import com.lealone.server.protocol.batch.BatchStatementUpdateAck;
import com.lealone.server.scheduler.LinkableTask;
import com.lealone.server.scheduler.PacketHandleTask;
import com.lealone.server.scheduler.ServerSessionInfo;
import com.lealone.sql.PreparedSQLStatement;
import com.lealone.test.sql.SqlAssertTestBase;
import com.lealone.transaction.Transaction;

/**
 * Round-15 Phase A batch autoCommit regression: when ServerSession.asyncCommit
 * rejects the commit during pre-commit validation (for example rollback-only),
 * the transaction is intentionally left open; the batch failure callback must
 * explicitly roll it back/clean it before restoring autoCommit, otherwise the
 * failed batch's partial rows stay in an open autoCommit session.
 */
public class FifteenthRoundSessionBatchAutoCommitRollbackTest extends SqlAssertTestBase {

    public FifteenthRoundSessionBatchAutoCommitRollbackTest() {
        addConnectionParameter(ConnectionSetting.IS_SHARED, "false");
    }

    private static ServerSession session(Connection c) {
        return (ServerSession) ((JdbcConnection) c).getSession();
    }

    private static final class RecordingTask extends PacketHandleTask {
        volatile Packet response;
        volatile Throwable error;
        final AtomicInteger responseCount = new AtomicInteger();
        final AtomicInteger errorCount = new AtomicInteger();

        RecordingTask(int packetId, ServerSessionInfo si, Packet packet,
                PacketHandler<Packet> handler) {
            super(packetId, si, packet, handler, null);
        }

        @Override
        public void sendResponse(Packet ack) {
            response = ack;
            responseCount.incrementAndGet();
        }

        @Override
        public void sendError(Throwable t) {
            error = t;
            errorCount.incrementAndGet();
        }
    }

    private static final class DrivingSessionInfo extends ServerSessionInfo {
        final Deque<LinkableTask> tasks = new ArrayDeque<>();
        final Deque<PreparedSQLStatement.Yieldable<?>> yieldables = new ArrayDeque<>();

        DrivingSessionInfo(ServerSession session) {
            super(session.getScheduler(), null, session, 987654, 0);
        }

        @Override
        public void updateLastActiveTime() {
        }

        @Override
        public void submitTask(LinkableTask task, boolean updateTime) {
            tasks.add(task);
        }

        @Override
        public void submitYieldableCommand(int packetId,
                PreparedSQLStatement.Yieldable<?> yieldable) {
            yieldables.add(yieldable);
        }
    }

    @SuppressWarnings("unchecked")
    private static PacketHandler<Packet> handler(PacketType type) {
        return (PacketHandler<Packet>) (PacketHandler<?>) PacketHandlers.getHandler(type);
    }

    private static void runYieldable(ServerSession sess,
            PreparedSQLStatement.Yieldable<?> yieldable) {
        yieldable.run();
        int spins = 0;
        while (!yieldable.isStopped() && spins++ < 1000) {
            if (sess.getStatus() == SessionStatus.WAITING)
                Thread.yield();
            else
                yieldable.run();
        }
    }

    private static void drive(ServerSession sess, DrivingSessionInfo si, RecordingTask task,
            long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (task.response == null && task.error == null
                && System.currentTimeMillis() < deadline) {
            boolean didWork = false;
            LinkableTask subTask = si.tasks.poll();
            if (subTask != null) {
                didWork = true;
                try {
                    subTask.run();
                } catch (Throwable ignored) {
                }
            }
            if (task.response == null && task.error == null) {
                PreparedSQLStatement.Yieldable<?> yieldable = si.yieldables.poll();
                if (yieldable != null) {
                    didWork = true;
                    try {
                        runYieldable(sess, yieldable);
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (!didWork)
                Thread.sleep(2);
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

    private void closeQuietly(Connection c) {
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

    private int countRows(String sql) throws SQLException {
        try (Statement s = conn.createStatement(); ResultSet r = s.executeQuery(sql)) {
            assertTrue("no row for " + sql, r.next());
            return r.getInt(1);
        }
    }

    @Test(timeout = 60000)
    public void batchAutoCommitValidationFailureRollsBackOpenTransaction() throws Exception {
        String t = "R15_BATCH_COMMIT_VALIDATION";
        try {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        } catch (Throwable ignore) {
        }
        Connection c = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
            c = getConnection();
            ServerSession sess = session(c);
            sess.setAutoCommit(true);
            List<String> sqls = Arrays.asList("INSERT INTO " + t + " VALUES(1, 10)");
            BatchStatementUpdate packet = new BatchStatementUpdate(sqls.size(), sqls);
            PacketHandler<Packet> h = handler(PacketType.BATCH_STATEMENT_UPDATE);
            DrivingSessionInfo si = new DrivingSessionInfo(sess);
            RecordingTask task = new RecordingTask(1, si, packet, h);
            SessionInfo oldSi = sess.getSessionInfo();
            try {
                assertNull(h.handle(task, packet));
                assertFalse("batch handler must temporarily disable autoCommit",
                        sess.isAutoCommit());
                // 让ServerSession.asyncCommit在beforeCommit校验阶段失败(rollback-only)，
                // 此时ServerSession按设计保留打开的事务等待显式rollback。
                Transaction tx = sess.getTransaction();
                tx.setRollbackOnly();
                drive(sess, si, task, 5000);
            } finally {
                sess.setSessionInfo(oldSi);
            }
            assertNotNull("batch commit validation failure must send an error response",
                    task.error);
            assertTrue("error must carry rollback-only validation failure: " + task.error,
                    messageContains(task.error, "rollback-only"));
            assertNull("validation failure must not send a success ack", task.response);
            assertEquals("error must be sent exactly once", 1, task.errorCount.get());
            assertEquals(0, task.responseCount.get());
            assertTrue("autoCommit must be restored after commit failure", sess.isAutoCommit());
            assertNull("failed batch transaction must be rolled back and cleaned",
                    sess.peekTransaction());
            assertTrue("session must accept next command", sess.canExecuteNextCommand());
            assertEquals("failed batch rows must be rolled back", 0,
                    countRows("SELECT COUNT(*) FROM " + t));

            // 后续正常batch仍应成功返回ack
            List<String> sqls2 = Arrays.asList("INSERT INTO " + t + " VALUES(2, 20)");
            BatchStatementUpdate packet2 = new BatchStatementUpdate(sqls2.size(), sqls2);
            DrivingSessionInfo si2 = new DrivingSessionInfo(sess);
            RecordingTask task2 = new RecordingTask(2, si2, packet2, h);
            SessionInfo oldSi2 = sess.getSessionInfo();
            try {
                assertNull(h.handle(task2, packet2));
                drive(sess, si2, task2, 5000);
            } finally {
                sess.setSessionInfo(oldSi2);
            }
            assertNull("successful batch must not send error: " + task2.error, task2.error);
            assertNotNull("successful batch must send ack", task2.response);
            assertTrue(task2.response instanceof BatchStatementUpdateAck);
            int[] results = ((BatchStatementUpdateAck) task2.response).results;
            assertEquals(1, results.length);
            assertEquals(1, results[0]);
            assertEquals(1, task2.responseCount.get());
            assertTrue(sess.isAutoCommit());
            assertEquals(1, countRows("SELECT COUNT(*) FROM " + t));
        } finally {
            closeQuietly(c);
            try {
                executeUpdate("SET AUTOCOMMIT TRUE");
                executeUpdate("DROP TABLE IF EXISTS " + t);
            } catch (Throwable ignore) {
            }
        }
    }

    @Test(timeout = 60000)
    public void batchAutoCommitDisabledRollbackFailureStillCleansTransaction() throws Exception {
        String t = "R15_BATCH_COMMIT_DISABLED";
        try {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        } catch (Throwable ignore) {
        }
        Connection c = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
            c = getConnection();
            final ServerSession sess = session(c);
            sess.setAutoCommit(true);
            List<String> sqls = Arrays.asList("INSERT INTO " + t + " VALUES(1, 10)");
            BatchStatementUpdate packet = new BatchStatementUpdate(sqls.size(), sqls);
            PacketHandler<Packet> h = handler(PacketType.BATCH_STATEMENT_UPDATE);
            DrivingSessionInfo si = new DrivingSessionInfo(sess);
            RecordingTask task = new RecordingTask(1, si, packet, h);
            SessionInfo oldSi = sess.getSessionInfo();
            try {
                assertNull(h.handle(task, packet));
                assertFalse(sess.isAutoCommit());
                // commitOrRollbackDisabled会让beforeCommit/rollback都拒绝；失败清理
                // 必须临时放开限制并把仍打开的事务回滚干净。
                sess.setCommitOrRollbackDisabled(true);
                drive(sess, si, task, 5000);
            } finally {
                sess.setCommitOrRollbackDisabled(false);
                sess.setSessionInfo(oldSi);
            }
            assertNotNull("batch commit validation failure must send an error response",
                    task.error);
            assertNull("must not send success ack", task.response);
            assertTrue("autoCommit must be restored", sess.isAutoCommit());
            assertNull("open transaction must be cleaned even when rollback was disabled",
                    sess.peekTransaction());
            assertTrue("session must accept next command", sess.canExecuteNextCommand());
            assertEquals("failed batch rows must be rolled back", 0,
                    countRows("SELECT COUNT(*) FROM " + t));
        } finally {
            closeQuietly(c);
            try {
                executeUpdate("SET AUTOCOMMIT TRUE");
                executeUpdate("DROP TABLE IF EXISTS " + t);
            } catch (Throwable ignore) {
            }
        }
    }
}
