/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db.ThirteenthRoundB1;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.common.exceptions.DbException;
import com.lealone.db.ManualCloseable;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.SessionInfo;
import com.lealone.db.session.SessionStatus;
import com.lealone.db.util.ExpiringMap;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueInt;
import com.lealone.server.handler.PacketHandler;
import com.lealone.server.handler.PacketHandlers;
import com.lealone.server.protocol.Packet;
import com.lealone.server.protocol.PacketType;
import com.lealone.server.protocol.batch.BatchStatementPreparedUpdate;
import com.lealone.server.protocol.batch.BatchStatementUpdate;
import com.lealone.server.protocol.batch.BatchStatementUpdateAck;
import com.lealone.server.protocol.ps.PreparedStatementUpdate;
import com.lealone.server.scheduler.LinkableTask;
import com.lealone.server.scheduler.PacketHandleTask;
import com.lealone.server.scheduler.ServerSessionInfo;
import com.lealone.sql.PreparedSQLStatement;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Round-13 B1 batch protocol handler regressions:
 * (1) a subtask that fails while preparing/validating a statement must mark its
 * index EXECUTE_FAILED and still decrement the completion counter so the
 * client gets a BatchStatementUpdateAck instead of waiting forever;
 * (2) missing/evicted prepared commands produce an immediate error (or a
 * failed result) instead of NPE/hang;
 * (3) empty/malformed batch packets are rejected/answered promptly.
 * The test drives the real packet handler on an embedded ServerSession with a
 * deterministic SessionInfo that queues subtasks/yieldables; subtask
 * exceptions are caught and swallowed exactly like ServerSessionInfo.runTask
 * does, so the baseline handler hangs (no response) and fails the test.
 */
public class ThirteenthRoundB1HandlerBatchHangTest extends SqlAssertTestBase {

    private static ServerSession session(Connection c) {
        return (ServerSession) ((JdbcConnection) c).getSession();
    }

    private int countRows(String sql) throws SQLException {
        try (Statement s = conn.createStatement(); ResultSet r = s.executeQuery(sql)) {
            assertTrue("no row for: " + sql, r.next());
            return r.getInt(1);
        }
    }

    private static class RecordingTask extends PacketHandleTask {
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

    /**
     * Queues subtasks/yieldables instead of racing the EmbeddedScheduler so
     * the test can execute them deterministically on one thread.
     */
    private static class DrivingSessionInfo extends ServerSessionInfo {
        final Deque<LinkableTask> tasks = new ArrayDeque<>();
        final Deque<PreparedSQLStatement.Yieldable<?>> yieldables = new ArrayDeque<>();
        final ServerSession session;
        volatile int evictOnSubmitCommandId = -1;

        DrivingSessionInfo(ServerSession session) {
            super(session.getScheduler(), null, session, 987654, 0);
            this.session = session;
        }

        @Override
        public void updateLastActiveTime() {
        }

        @Override
        public void submitTask(LinkableTask task, boolean updateTime) {
            int commandId = evictOnSubmitCommandId;
            if (commandId >= 0) {
                evictOnSubmitCommandId = -1;
                session.removeCache(commandId, true);
            }
            tasks.add(task);
        }

        @Override
        public void submitYieldableCommand(int packetId,
                PreparedSQLStatement.Yieldable<?> yieldable) {
            // Do not call super: keep the EmbeddedScheduler background thread
            // from running the yieldable concurrently with the test driver.
            yieldables.add(yieldable);
        }
    }

    @SuppressWarnings("unchecked")
    private static PacketHandler<Packet> handler(PacketType type) {
        return (PacketHandler<Packet>) (PacketHandler<?>) PacketHandlers.getHandler(type);
    }

    private static RecordingTask newTask(ServerSession sess, Packet packet,
            PacketHandler<Packet> handler, DrivingSessionInfo[] siHolder) {
        SessionInfo oldSi = sess.getSessionInfo();
        DrivingSessionInfo si = new DrivingSessionInfo(sess);
        try {
            siHolder[0] = si;
            return new RecordingTask(1, si, packet, handler);
        } finally {
            sess.setSessionInfo(oldSi);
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
                    // ServerSessionInfo.runTask catches and logs subtask failures;
                    // it never notifies the client on its own.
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
            if (!didWork) {
                Thread.sleep(2);
            }
        }
    }

    private static void runYieldable(ServerSession sess,
            PreparedSQLStatement.Yieldable<?> yieldable) {
        yieldable.run();
        int spins = 0;
        while (!yieldable.isStopped() && spins++ < 1000) {
            if (sess.getStatus() == SessionStatus.WAITING) {
                Thread.yield();
            } else {
                yieldable.run();
            }
        }
    }

    private static ExpiringMap<Integer, ManualCloseable> nullReturningCache(
            ServerSession sess) {
        return new ExpiringMap<Integer, ManualCloseable>(sess.getScheduler(), 0, null) {
            @Override
            public ManualCloseable get(Integer key) {
                return null;
            }
        };
    }

    private static void closeQuietly(Connection c) {
        if (c != null) {
            try {
                if (!c.getAutoCommit()) {
                    c.rollback();
                }
            } catch (Throwable ignore) {
            }
            try {
                c.close();
            } catch (Throwable ignore) {
            }
        }
    }

    @Test(timeout = 60000)
    public void batchStatementUpdatePrepareFailureStillSendsAck() throws Exception {
        final String t = "R13B1_BATCH_RAW";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
        Connection c = null;
        try {
            c = getConnection();
            ServerSession sess = session(c);
            sess.setAutoCommit(true);
            List<String> sqls = Arrays.asList("INSERT INTO " + t + " VALUES(1, 10)",
                    "INSERT INTO R13B1_BATCH_MISSING VALUES(2, 20)",
                    "INSERT INTO " + t + " VALUES(3, 30)");
            BatchStatementUpdate packet = new BatchStatementUpdate(sqls.size(), sqls);
            PacketHandler<Packet> h = handler(PacketType.BATCH_STATEMENT_UPDATE);
            DrivingSessionInfo[] si = new DrivingSessionInfo[1];
            RecordingTask task = newTask(sess, packet, h, si);
            assertNull(h.handle(task, packet));
            drive(sess, si[0], task, 5000);
            assertNull("failed batch must still return results, not an error", task.error);
            assertNotNull("batch must not hang client after subtask failure", task.response);
            assertTrue("expected BatchStatementUpdateAck but got " + task.response,
                    task.response instanceof BatchStatementUpdateAck);
            int[] results = ((BatchStatementUpdateAck) task.response).results;
            assertEquals(3, results.length);
            assertEquals(1, results[0]);
            assertEquals(Statement.EXECUTE_FAILED, results[1]);
            assertEquals(1, results[2]);
            assertEquals(1, task.responseCount.get());
            assertEquals(2, countRows("SELECT COUNT(*) FROM " + t));
            assertTrue("autoCommit must be restored after batch completion",
                    sess.isAutoCommit());
        } finally {
            closeQuietly(c);
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void preparedBatchParameterMismatchMarksFailedIndexAndResponds() throws Exception {
        final String t = "R13B1_BATCH_PARAM";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
        executeUpdate("INSERT INTO " + t + " VALUES(1, 10), (2, 20), (3, 30)");
        Connection c = null;
        try {
            c = getConnection();
            ServerSession sess = session(c);
            sess.setAutoCommit(true);
            sess.setCache(new ExpiringMap<>(sess.getScheduler(), 0, null));
            int commandId = 777;
            // UPDATE (not INSERT/MerSert) exercises the handleOhter subtask path.
            PreparedSQLStatement command = sess
                    .prepareStatement("UPDATE " + t + " SET v=? WHERE id=?", -1);
            command.setId(commandId);
            sess.addCache(commandId, command);
            Value[] valid = new Value[] { ValueInt.get(100), ValueInt.get(1) };
            // More values than parameters: baseline subtask throws
            // IndexOutOfBounds and never decrements count.
            Value[] tooMany = new Value[] { ValueInt.get(200), ValueInt.get(2), ValueInt.get(30) };
            BatchStatementPreparedUpdate packet = new BatchStatementPreparedUpdate(commandId, 2,
                    Arrays.asList(valid, tooMany));
            PacketHandler<Packet> h = handler(PacketType.BATCH_STATEMENT_PREPARED_UPDATE);
            DrivingSessionInfo[] si = new DrivingSessionInfo[1];
            RecordingTask task = newTask(sess, packet, h, si);
            assertNull(h.handle(task, packet));
            drive(sess, si[0], task, 5000);
            assertNull("failed prepared batch must still return results", task.error);
            assertNotNull("prepared batch must not hang after parameter mismatch", task.response);
            assertTrue(task.response instanceof BatchStatementUpdateAck);
            int[] results = ((BatchStatementUpdateAck) task.response).results;
            assertEquals(2, results.length);
            assertEquals(1, results[0]);
            assertEquals(Statement.EXECUTE_FAILED, results[1]);
            assertEquals(1, task.responseCount.get());
            assertEquals(100, countRows("SELECT v FROM " + t + " WHERE id=1"));
            assertEquals(20, countRows("SELECT v FROM " + t + " WHERE id=2"));
            assertEquals(3, countRows("SELECT COUNT(*) FROM " + t));
            assertTrue("autoCommit must be restored", sess.isAutoCommit());
        } finally {
            closeQuietly(c);
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void preparedBatchCacheEvictedAfterHandleStillResponds() throws Exception {
        final String t = "R13B1_BATCH_EVICT";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
        executeUpdate("INSERT INTO " + t + " VALUES(1, 10), (2, 20)");
        Connection c = null;
        try {
            c = getConnection();
            ServerSession sess = session(c);
            sess.setAutoCommit(true);
            sess.setCache(new ExpiringMap<>(sess.getScheduler(), 0, null));
            int commandId = 778;
            PreparedSQLStatement command = sess
                    .prepareStatement("UPDATE " + t + " SET v=? WHERE id=?", -1);
            command.setId(commandId);
            sess.addCache(commandId, command);
            BatchStatementPreparedUpdate packet = new BatchStatementPreparedUpdate(commandId, 2,
                    Arrays.asList(new Value[] { ValueInt.get(100), ValueInt.get(1) },
                            new Value[] { ValueInt.get(200), ValueInt.get(2) }));
            PacketHandler<Packet> h = handler(PacketType.BATCH_STATEMENT_PREPARED_UPDATE);
            SessionInfo oldSi = sess.getSessionInfo();
            DrivingSessionInfo si = new DrivingSessionInfo(sess);
            si.evictOnSubmitCommandId = commandId; // evict after handle() captured command
            try {
                RecordingTask task = new RecordingTask(1, si, packet, h);
                sess.setSessionInfo(oldSi);
                assertNull(h.handle(task, packet));
                drive(sess, si, task, 5000);
                assertNull("evicted cached command must not fail the batch with an error: "
                        + task.error, task.error);
                assertNotNull("evicted cached command must still produce a response",
                        task.response);
                assertTrue("expected ack, got " + task.response,
                        task.response instanceof BatchStatementUpdateAck);
                int[] results = ((BatchStatementUpdateAck) task.response).results;
                assertEquals(2, results.length);
                assertEquals(1, results[0]);
                assertEquals(1, results[1]);
                assertEquals(1, task.responseCount.get());
                assertEquals(100, countRows("SELECT v FROM " + t + " WHERE id=1"));
                assertEquals(200, countRows("SELECT v FROM " + t + " WHERE id=2"));
            } finally {
                sess.setSessionInfo(oldSi);
            }
        } finally {
            closeQuietly(c);
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void preparedBatchMerSertSuccessSendsAckAndClearsBatchValues() throws Exception {
        final String t = "R13B1_BATCH_MERSERT";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
        Connection c = null;
        try {
            c = getConnection();
            ServerSession sess = session(c);
            sess.setAutoCommit(true);
            sess.setCache(new ExpiringMap<>(sess.getScheduler(), 0, null));
            int commandId = 779;
            PreparedSQLStatement command = sess
                    .prepareStatement("INSERT INTO " + t + " VALUES(?, ?)", -1);
            command.setId(commandId);
            sess.addCache(commandId, command);
            BatchStatementPreparedUpdate packet = new BatchStatementPreparedUpdate(commandId, 2,
                    Arrays.asList(new Value[] { ValueInt.get(1), ValueInt.get(10) },
                            new Value[] { ValueInt.get(2), ValueInt.get(20) }));
            PacketHandler<Packet> h = handler(PacketType.BATCH_STATEMENT_PREPARED_UPDATE);
            DrivingSessionInfo[] si = new DrivingSessionInfo[1];
            RecordingTask task = newTask(sess, packet, h, si);
            assertNull(h.handle(task, packet));
            drive(sess, si[0], task, 5000);
            assertNull("MerSert batch must not fail: " + task.error, task.error);
            assertNotNull("MerSert batch must respond", task.response);
            assertTrue(task.response instanceof BatchStatementUpdateAck);
            int[] results = ((BatchStatementUpdateAck) task.response).results;
            assertEquals(2, results.length);
            assertEquals(1, results[0]);
            assertEquals(1, results[1]);
            assertEquals(1, task.responseCount.get());
            assertEquals(2, countRows("SELECT COUNT(*) FROM " + t));
            assertTrue("autoCommit must be restored", sess.isAutoCommit());
        } finally {
            closeQuietly(c);
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void preparedBatchWithNullCommandSendsImmediateError() throws Exception {
        Connection c = null;
        try {
            c = getConnection();
            ServerSession sess = session(c);
            sess.setCache(nullReturningCache(sess));
            BatchStatementPreparedUpdate packet = new BatchStatementPreparedUpdate(4242, 2,
                    Arrays.asList(new Value[] { ValueInt.get(1), ValueInt.get(2) },
                            new Value[] { ValueInt.get(3), ValueInt.get(4) }));
            PacketHandler<Packet> h = handler(PacketType.BATCH_STATEMENT_PREPARED_UPDATE);
            DrivingSessionInfo[] si = new DrivingSessionInfo[1];
            RecordingTask task = newTask(sess, packet, h, si);
            assertNull(h.handle(task, packet));
            assertNull("missing command must not send a success ack", task.response);
            assertNotNull("missing command must send an immediate error", task.error);
            assertTrue("error should be DbException, got " + task.error,
                    task.error instanceof DbException);
            assertEquals(ErrorCode.OBJECT_CLOSED, ((DbException) task.error).getErrorCode());
            assertEquals(1, task.errorCount.get());
            assertTrue("no subtasks should be queued for a missing command",
                    si[0].tasks.isEmpty());
            assertTrue("no yieldable should be submitted for a missing command",
                    si[0].yieldables.isEmpty());
        } finally {
            closeQuietly(c);
        }
    }

    @Test(timeout = 60000)
    public void preparedUpdatePacketWithNullCommandSendsImmediateErrorInsteadOfNpe()
            throws Exception {
        Connection c = null;
        try {
            c = getConnection();
            ServerSession sess = session(c);
            sess.setCache(nullReturningCache(sess));
            PreparedStatementUpdate packet = new PreparedStatementUpdate(555,
                    new Value[] { ValueInt.get(1) });
            PacketHandler<Packet> h = handler(PacketType.PREPARED_STATEMENT_UPDATE);
            DrivingSessionInfo[] si = new DrivingSessionInfo[1];
            RecordingTask task = newTask(sess, packet, h, si);
            task.run();
            assertNull("missing command must not send an ack", task.response);
            assertNotNull("missing command must send an error response", task.error);
            assertTrue("error should be a DbException not NPE, got " + task.error,
                    task.error instanceof DbException);
            assertEquals(ErrorCode.OBJECT_CLOSED, ((DbException) task.error).getErrorCode());
            assertEquals(1, task.errorCount.get());
        } finally {
            closeQuietly(c);
        }
    }

    @Test(timeout = 60000)
    public void emptyBatchUpdateReturnsEmptyAckInsteadOfHanging() throws Exception {
        Connection c = null;
        try {
            c = getConnection();
            ServerSession sess = session(c);
            BatchStatementUpdate packet = new BatchStatementUpdate(0, Collections.emptyList());
            PacketHandler<Packet> h = handler(PacketType.BATCH_STATEMENT_UPDATE);
            DrivingSessionInfo[] si = new DrivingSessionInfo[1];
            RecordingTask task = newTask(sess, packet, h, si);
            assertNull(h.handle(task, packet));
            assertNull("empty batch must not error", task.error);
            assertNotNull("empty batch must still respond", task.response);
            assertTrue(task.response instanceof BatchStatementUpdateAck);
            BatchStatementUpdateAck ack = (BatchStatementUpdateAck) task.response;
            assertEquals(0, ack.size);
            assertEquals(0, ack.results.length);
            assertEquals(1, task.responseCount.get());
            assertTrue(si[0].tasks.isEmpty());
            assertTrue(si[0].yieldables.isEmpty());
        } finally {
            closeQuietly(c);
        }
    }
}
