/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db.FourteenthRoundB1;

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
import com.lealone.db.async.AsyncResult;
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
 * Round-14 Phase B1 batch protocol strict validation regressions:
 * - packet size must exactly match statement/parameter list length;
 * - each prepared batch row's value count must equal the statement parameter
 *   count, otherwise the row fails instead of silently reusing the previous
 *   row's parameter values;
 * - MerSert batch parameter count mismatch also fails instead of reusing stale
 *   values;
 * - non-batch prepared packets with missing parameters are rejected.
 */
public class FourteenthRoundB1HandlerBatchValidationTest extends SqlAssertTestBase {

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

    private static class DrivingSessionInfo extends ServerSessionInfo {
        final Deque<LinkableTask> tasks = new ArrayDeque<>();
        final Deque<PreparedSQLStatement.Yieldable<?>> yieldables = new ArrayDeque<>();
        final ServerSession session;

        DrivingSessionInfo(ServerSession session) {
            super(session.getScheduler(), null, session, 987654, 0);
            this.session = session;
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

    @Test
    public void batchStatementUpdateSizeMustEqualListLength() throws Exception {
        Connection c = null;
        try {
            c = getConnection();
            ServerSession sess = session(c);
            PacketHandler<Packet> h = handler(PacketType.BATCH_STATEMENT_UPDATE);
            Packet[] badPackets = new Packet[] {
                    new BatchStatementUpdate(2, Collections.singletonList("SELECT 1")),
                    new BatchStatementUpdate(1, Arrays.asList("SELECT 1", "SELECT 2")),
                    new BatchStatementUpdate(1, null),
                    new BatchStatementUpdate(0, Collections.singletonList("SELECT 1")) };
            for (Packet packet : badPackets) {
                DrivingSessionInfo[] si = new DrivingSessionInfo[1];
                RecordingTask task = newTask(sess, packet, h, si);
                assertNull(h.handle(task, packet));
                assertNotNull("malformed batch packet must return an error", task.error);
                assertTrue(task.error instanceof DbException);
                assertNull("malformed batch packet must not return a result ack",
                        task.response);
                assertNull("malformed batch packet must not queue subtasks", si[0].tasks.poll());
                assertEquals(0, si[0].yieldables.size());
            }
            // Empty batch remains valid only when the list is empty or null.
            BatchStatementUpdate empty = new BatchStatementUpdate(0, Collections.emptyList());
            DrivingSessionInfo[] si = new DrivingSessionInfo[1];
            RecordingTask task = newTask(sess, empty, h, si);
            assertNull(h.handle(task, empty));
            assertNull(task.error);
            assertNotNull(task.response);
            assertTrue(task.response instanceof BatchStatementUpdateAck);
        } finally {
            closeQuietly(c);
        }
    }

    @Test
    public void batchPreparedUpdateSizeMustEqualParameterListLength() throws Exception {
        Connection c = null;
        try {
            c = getConnection();
            ServerSession sess = session(c);
            PacketHandler<Packet> h = handler(PacketType.BATCH_STATEMENT_PREPARED_UPDATE);
            List<Value[]> one = Collections
                    .singletonList(new Value[] { ValueInt.get(1), ValueInt.get(2) });
            List<Value[]> two = Arrays.asList(new Value[] { ValueInt.get(1), ValueInt.get(2) },
                    new Value[] { ValueInt.get(3), ValueInt.get(4) });
            Packet[] badPackets = new Packet[] {
                    new BatchStatementPreparedUpdate(1, 2, one),
                    new BatchStatementPreparedUpdate(1, 1, two),
                    new BatchStatementPreparedUpdate(1, 1, null),
                    new BatchStatementPreparedUpdate(1, 0, one) };
            for (Packet packet : badPackets) {
                DrivingSessionInfo[] si = new DrivingSessionInfo[1];
                RecordingTask task = newTask(sess, packet, h, si);
                assertNull(h.handle(task, packet));
                assertNotNull("malformed prepared batch packet must return an error",
                        task.error);
                assertTrue(task.error instanceof DbException);
                assertNull(task.response);
                assertNull(si[0].tasks.poll());
                assertEquals(0, si[0].yieldables.size());
            }
        } finally {
            closeQuietly(c);
        }
    }

    @Test(timeout = 60000)
    public void batchPerRowParameterCountMismatchFailsWithoutReuse() throws Exception {
        final String t = "R14B1_BATCH_PARAM_STRICT";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
        executeUpdate("INSERT INTO " + t + " VALUES(1, 10), (2, 20)");
        Connection c = null;
        try {
            c = getConnection();
            ServerSession sess = session(c);
            sess.setAutoCommit(true);
            sess.setCache(new ExpiringMap<>(sess.getScheduler(), 0, null));
            int commandId = 8801;
            PreparedSQLStatement command = sess
                    .prepareStatement("UPDATE " + t + " SET v=? WHERE id=?", -1);
            command.setId(commandId);
            sess.addCache(commandId, command);
            BatchStatementPreparedUpdate packet = new BatchStatementPreparedUpdate(commandId, 3,
                    Arrays.asList(new Value[] { ValueInt.get(100), ValueInt.get(1) },
                            new Value[] { ValueInt.get(200) },
                            new Value[] { ValueInt.get(300), ValueInt.get(2), ValueInt.get(9) }));
            PacketHandler<Packet> h = handler(PacketType.BATCH_STATEMENT_PREPARED_UPDATE);
            DrivingSessionInfo[] si = new DrivingSessionInfo[1];
            RecordingTask task = newTask(sess, packet, h, si);
            assertNull(h.handle(task, packet));
            drive(sess, si[0], task, 5000);
            assertNull("per-row parameter failure must return results, not packet error: "
                    + task.error, task.error);
            assertNotNull(task.response);
            assertTrue(task.response instanceof BatchStatementUpdateAck);
            int[] results = ((BatchStatementUpdateAck) task.response).results;
            assertEquals(3, results.length);
            assertEquals(1, results[0]);
            assertEquals(java.sql.Statement.EXECUTE_FAILED, results[1]);
            assertEquals(java.sql.Statement.EXECUTE_FAILED, results[2]);
            // Row 2 must not have been updated with row 1's reused id parameter.
            assertEquals(100, countRows("SELECT v FROM " + t + " WHERE id=1"));
            assertEquals(20, countRows("SELECT v FROM " + t + " WHERE id=2"));
            assertEquals(2, countRows("SELECT COUNT(*) FROM " + t));
        } finally {
            closeQuietly(c);
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void merSertBatchPerRowParameterMismatchFailsWithoutReuse() throws Exception {
        final String t = "R14B1_MERSERT_PARAM_STRICT";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
        Connection c = null;
        try {
            c = getConnection();
            ServerSession sess = session(c);
            sess.setAutoCommit(true);
            sess.setCache(new ExpiringMap<>(sess.getScheduler(), 0, null));
            int commandId = 8802;
            PreparedSQLStatement command = sess
                    .prepareStatement("INSERT INTO " + t + " VALUES(?, ?)", -1);
            command.setId(commandId);
            sess.addCache(commandId, command);
            BatchStatementPreparedUpdate packet = new BatchStatementPreparedUpdate(commandId, 2,
                    Arrays.asList(new Value[] { ValueInt.get(1), ValueInt.get(10) },
                            new Value[] { ValueInt.get(2) }));
            PacketHandler<Packet> h = handler(PacketType.BATCH_STATEMENT_PREPARED_UPDATE);
            DrivingSessionInfo[] si = new DrivingSessionInfo[1];
            RecordingTask task = newTask(sess, packet, h, si);
            assertNull(h.handle(task, packet));
            drive(sess, si[0], task, 5000);
            assertNotNull("MerSert batch must respond", task.response);
            assertTrue(task.response instanceof BatchStatementUpdateAck);
            int[] results = ((BatchStatementUpdateAck) task.response).results;
            assertEquals(2, results.length);
            assertEquals(java.sql.Statement.EXECUTE_FAILED, results[1]);
            // Missing second parameter must not reuse row 1's v=10.
            assertEquals(0, countRows("SELECT COUNT(*) FROM " + t + " WHERE id=2"));
            assertEquals(0, countRows("SELECT COUNT(*) FROM " + t + " WHERE v=10 AND id=2"));
        } finally {
            closeQuietly(c);
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void preparedUpdateWithMissingParametersRejected() throws Exception {
        final String t = "R14B1_PREP_MISSING_PARAM";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
        executeUpdate("INSERT INTO " + t + " VALUES(1, 10), (2, 20)");
        Connection c = null;
        try {
            c = getConnection();
            ServerSession sess = session(c);
            sess.setAutoCommit(true);
            sess.setCache(new ExpiringMap<>(sess.getScheduler(), 0, null));
            int commandId = 8803;
            PreparedSQLStatement command = sess
                    .prepareStatement("UPDATE " + t + " SET v=? WHERE id=?", -1);
            command.setId(commandId);
            sess.addCache(commandId, command);
            // Only one value for a two-parameter statement: must fail instead of
            // executing with a stale/missing id parameter.
            PreparedStatementUpdate packet = new PreparedStatementUpdate(commandId,
                    new Value[] { ValueInt.get(300) });
            PacketHandler<Packet> h = handler(PacketType.PREPARED_STATEMENT_UPDATE);
            DrivingSessionInfo[] si = new DrivingSessionInfo[1];
            RecordingTask task = newTask(sess, packet, h, si);
            task.run();
            assertNull("missing parameter packet must not return a success ack", task.response);
            assertNotNull("missing parameter packet must return an error", task.error);
            assertTrue("expected DbException but got " + task.error,
                    task.error instanceof DbException);
            assertEquals(10, countRows("SELECT v FROM " + t + " WHERE id=1"));
            assertEquals(20, countRows("SELECT v FROM " + t + " WHERE id=2"));
            // A correctly sized parameter array still works.
            sess.setCache(new ExpiringMap<>(sess.getScheduler(), 0, null));
            PreparedSQLStatement command2 = sess
                    .prepareStatement("UPDATE " + t + " SET v=? WHERE id=?", -1);
            command2.setId(commandId);
            sess.addCache(commandId, command2);
            PreparedStatementUpdate okPacket = new PreparedStatementUpdate(commandId,
                    new Value[] { ValueInt.get(300), ValueInt.get(2) });
            DrivingSessionInfo[] si2 = new DrivingSessionInfo[1];
            RecordingTask okTask = newTask(sess, okPacket, h, si2);
            okTask.run();
            drive(sess, si2[0], okTask, 5000);
            assertNull("valid prepared update failed: " + okTask.error, okTask.error);
            assertNotNull(okTask.response);
            assertEquals(300, countRows("SELECT v FROM " + t + " WHERE id=2"));
        } finally {
            closeQuietly(c);
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
