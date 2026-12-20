/*
 * Eleventh-round audit regression tests for client session/JDBC concurrency:
 * isValid/checkClosed lock-order deadlock, cross-scheduler execute/close/LOB write
 * ownership, fetchAndReadRows/readLob failure completion, sendViaScheduler timeout
 * cancellation and once completion, VOID error visibility, local autoCommit
 * ordering, and detached ClientResult error consistency.
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.command.ClientPreparedSQLCommand;
import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.client.jdbc.JdbcPreparedStatement;
import com.lealone.client.jdbc.JdbcResultSet;
import com.lealone.client.jdbc.JdbcStatement;
import com.lealone.client.result.ClientResult;
import com.lealone.client.session.ClientSession;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.RunMode;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.async.Future;
import com.lealone.db.command.CommandParameter;
import com.lealone.db.command.SQLCommand;
import com.lealone.db.result.Result;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueInt;
import com.lealone.db.value.ValueLob;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.TransferInputStream;
import com.lealone.net.WritableChannel;
import com.lealone.server.protocol.PacketType;
import com.lealone.server.protocol.session.SessionCancelStatement;
import com.lealone.server.protocol.statement.StatementUpdate;

public class EleventhRoundClientRegressionTest {

    private interface BooleanSupplier {
        boolean getAsBoolean();
    }

    private static void awaitTrue(BooleanSupplier condition, long timeoutMs, String message)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean())
                return;
            Thread.sleep(5L);
        }
        assertTrue(message, condition.getAsBoolean());
    }

    private static final class CaptureChannel implements WritableChannel {
        final boolean bio;
        volatile boolean closed;
        volatile boolean failWrites;
        volatile Runnable beforeWrite;
        volatile Thread lastWriter;
        final List<byte[]> writes = new CopyOnWriteArrayList<>();
        final List<Thread> writerThreads = new CopyOnWriteArrayList<>();
        final Object writeLock = new Object();
        final CountDownLatch firstWriteStarted = new CountDownLatch(1);

        CaptureChannel(boolean bio) {
            this.bio = bio;
        }

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19298;
        }

        @Override
        public String getLocalHost() {
            return "127.0.0.1";
        }

        @Override
        public int getLocalPort() {
            return 0;
        }

        @Override
        public void setInputBuffer(NetBuffer inputBuffer) {
        }

        @Override
        public boolean isBio() {
            return bio;
        }

        @Override
        public boolean isClosed() {
            return closed;
        }

        @Override
        public void close() {
            closed = true;
        }

        @Override
        public void read() {
        }

        @Override
        public void write(WritableBuffer buffer) {
            Runnable hook = beforeWrite;
            if (hook != null)
                hook.run();
            firstWriteStarted.countDown();
            if (failWrites) {
                buffer.recycle();
                throw new RuntimeException("synthetic write failure");
            }
            ByteBuffer bb = buffer.getByteBuffer().duplicate();
            byte[] copy = new byte[bb.remaining()];
            bb.get(copy);
            writes.add(copy);
            Thread current = Thread.currentThread();
            writerThreads.add(current);
            lastWriter = current;
            buffer.recycle();
            synchronized (writeLock) {
                writeLock.notifyAll();
            }
        }

        void awaitWrites(int expected, long timeoutMs) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            synchronized (writeLock) {
                while (writes.size() < expected) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0L)
                        break;
                    long millis = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining));
                    writeLock.wait(Math.min(millis, 50L));
                }
            }
            assertTrue("expected " + expected + " protocol writes, got " + writes.size(),
                    writes.size() >= expected);
        }
    }

    private static int packetType(byte[] bytes) {
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        bb.getInt(); // body length
        bb.get(); // direction
        bb.getInt(); // packet id
        return bb.getInt();
    }

    private static int packetBodyLength(byte[] bytes) {
        return ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN).getInt();
    }

    private static ClientSession newSession(TcpClientConnection tcp, ConnectionInfo ci, String server,
            int id) throws Exception {
        Constructor<ClientSession> ctor = ClientSession.class.getDeclaredConstructor(
                TcpClientConnection.class, ConnectionInfo.class, String.class, int.class);
        ctor.setAccessible(true);
        return ctor.newInstance(tcp, ci, server, id);
    }

    private static JdbcPreparedStatement newPreparedStatement(JdbcConnection jdbc, String sql,
            SQLCommand command) throws Exception {
        Constructor<JdbcPreparedStatement> ctor = JdbcPreparedStatement.class
                .getDeclaredConstructor(JdbcConnection.class, String.class, int.class, int.class,
                        int.class, boolean.class, SQLCommand.class);
        ctor.setAccessible(true);
        return ctor.newInstance(jdbc, sql, 91, ResultSet.TYPE_FORWARD_ONLY,
                ResultSet.CONCUR_READ_ONLY, false, command);
    }

    private static JdbcResultSet attachSyntheticResult(JdbcStatement st, ClientSession session,
            int resultId, int rowCount, int fetchSize) throws Exception {
        NetBuffer in = new NetBuffer(DataBuffer.createDirect());
        in.appendByte((byte) 1);
        in.flip();
        ClientResult result = ClientResult.create(session, new TransferInputStream(in), resultId, 0,
                rowCount, fetchSize);
        JdbcResultSet rs = new JdbcResultSet(st, result, 500 + resultId);
        Method setResultSet = JdbcStatement.class.getDeclaredMethod("setResultSet",
                JdbcResultSet.class);
        setResultSet.setAccessible(true);
        setResultSet.invoke(st, rs);
        return rs;
    }

    private static final class StaticIsolationCommand implements SQLCommand {
        private int fetchSize;

        @Override
        public int getType() {
            return CLIENT_SQL_COMMAND;
        }

        @Override
        public int getFetchSize() {
            return fetchSize;
        }

        @Override
        public void setFetchSize(int fetchSize) {
            this.fetchSize = fetchSize;
        }

        @Override
        public List<? extends CommandParameter> getParameters() {
            return new ArrayList<>(0);
        }

        @Override
        public Future<Result> getMetaData() {
            return Future.succeededFuture(null);
        }

        @Override
        public boolean isQuery() {
            return true;
        }

        @Override
        public Future<Result> executeQuery(int maxRows, boolean scrollable,
                Value[] parameterValues) {
            com.lealone.db.result.LocalResult result = new com.lealone.db.result.LocalResult(null,
                    null, 1);
            result.addRow(new Value[] { ValueInt.get(2) });
            return Future.succeededFuture(result);
        }

        @Override
        public Future<Integer> executeUpdate() {
            return Future.succeededFuture(0);
        }

        @Override
        public Future<Integer> executeUpdate(Value[] parameterValues) {
            return Future.succeededFuture(0);
        }

        @Override
        public Future<Boolean> prepare(boolean readParams) {
            return Future.succeededFuture(true);
        }

        @Override
        public void close() {
        }

        @Override
        public void cancel() {
        }
    }

    private static final class FixedParameter implements CommandParameter {
        private final Value value;

        FixedParameter(Value value) {
            this.value = value;
        }

        @Override
        public int getIndex() {
            return 1;
        }

        @Override
        public void setValue(Value value, boolean closeOld) {
        }

        @Override
        public void setValue(Value value) {
        }

        @Override
        public Value getValue() {
            return value;
        }

        @Override
        public void checkSet() {
        }

        @Override
        public boolean isValueSet() {
            return true;
        }

        @Override
        public int getType() {
            return value == null ? Value.NULL : value.getType();
        }

        @Override
        public long getPrecision() {
            return value == null ? 0 : value.getPrecision();
        }

        @Override
        public int getScale() {
            return 0;
        }

        @Override
        public int getNullable() {
            return 1;
        }
    }

    private static final class SessionFixture implements AutoCloseable {
        final ClientScheduler scheduler;
        final SchedulerThreadHolder schedulerThread;
        final CaptureChannel channel;
        final TcpClientConnection tcp;
        final ConnectionInfo ci;
        final ClientSession session;
        final JdbcConnection jdbc;
        final int sessionId = 77;

        SessionFixture(boolean shared) throws Exception {
            Map<String, String> config = new HashMap<>();
            config.put("scheduler_loop_interval", "10");
            scheduler = new ClientScheduler(0, 1, config);
            schedulerThread = new SchedulerThreadHolder(scheduler);
            scheduler.getThread().setDaemon(true);
            channel = new CaptureChannel(false);
            tcp = new TcpClientConnection(channel, null, 4, shared, scheduler.getInputBuffer(),
                    scheduler.getOutputBuffer());
            tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19298));
            ci = new ConnectionInfo(
                    "jdbc:lealone:tcp://127.0.0.1:19298/lealone?user=root&password=");
            session = newSession(tcp, ci, "127.0.0.1:19298", sessionId);
            session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
            session.setAutoCommit(true);
            session.setRunMode(RunMode.CLIENT_SERVER);
            session.setScheduler(scheduler);
            scheduler.addSession(session);
            assertTrue(tcp.addSession(sessionId, session));
            scheduler.start();
            jdbc = new JdbcConnection(session, ci);
        }

        @Override
        public void close() throws Exception {
            try {
                tcp.close();
            } catch (Throwable ignored) {
            }
            try {
                scheduler.stop();
            } catch (Throwable ignored) {
            }
            schedulerThread.join(2000);
            channel.close();
        }
    }

    private static final class SchedulerThreadHolder {
        final Thread thread;

        SchedulerThreadHolder(ClientScheduler scheduler) {
            this.thread = scheduler.getThread();
        }

        void join(long timeoutMs) throws InterruptedException {
            if (thread != null && thread.isAlive())
                thread.join(timeoutMs);
        }
    }

    private static void installIsolationStatement(JdbcConnection jdbc) throws Exception {
        JdbcPreparedStatement ps = newPreparedStatement(jdbc,
                "CALL TRANSACTION_ISOLATION_LEVEL()", new StaticIsolationCommand());
        Field field = JdbcConnection.class.getDeclaredField("getTIL");
        field.setAccessible(true);
        field.set(jdbc, ps);
    }

    // ---------------------------------------------------------------- deadlock

    @Test(timeout = 15000)
    public void isValidOnSharedSessionDoesNotDeadlock() throws Exception {
        try (SessionFixture f = new SessionFixture(true)) {
            installIsolationStatement(f.jdbc);
            AtomicBoolean valid = new AtomicBoolean();
            AtomicReference<Throwable> error = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            Thread probe = new Thread(() -> {
                try {
                    valid.set(f.jdbc.isValid(0));
                } catch (Throwable t) {
                    error.set(t);
                } finally {
                    done.countDown();
                }
            }, "eleventh-isvalid-shared");
            probe.start();
            assertTrue("isValid on shared session deadlocked", done.await(5000, TimeUnit.MILLISECONDS));
            assertNull(error.get());
            assertTrue("isValid should succeed", valid.get());
        }
    }

    @Test(timeout = 15000)
    public void isValidOnVirtualThreadExclusiveSessionDoesNotDeadlock() throws Exception {
        try (SessionFixture f = new SessionFixture(false)) {
            installIsolationStatement(f.jdbc);
            AtomicBoolean valid = new AtomicBoolean();
            AtomicReference<Throwable> error = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            Thread probe = Thread.startVirtualThread(() -> {
                try {
                    valid.set(f.jdbc.isValid(0));
                } catch (Throwable t) {
                    error.set(t);
                } finally {
                    done.countDown();
                }
            });
            assertTrue("isValid on virtual thread deadlocked",
                    done.await(5000, TimeUnit.MILLISECONDS));
            assertNull(error.get());
            assertTrue("isValid should succeed", valid.get());
            assertTrue(probe.isVirtual());
        }
    }

    // ------------------------------------------------------- cross-scheduler IO

    private static final class TwoSchedulerFixture implements AutoCloseable {
        final ClientScheduler schedA;
        final ClientScheduler schedB;
        final Thread threadA;
        final Thread threadB;
        final CaptureChannel channel;
        final TcpClientConnection tcp;
        final ConnectionInfo ci;
        final ClientSession sessionB;
        final JdbcConnection jdbcB;
        final int sessionId = 88;
        boolean bStarted;

        TwoSchedulerFixture(boolean startB) throws Exception {
            Map<String, String> config = new HashMap<>();
            config.put("scheduler_loop_interval", "10");
            schedA = new ClientScheduler(0, 2, config);
            schedB = new ClientScheduler(1, 2, config);
            threadA = schedA.getThread();
            threadB = schedB.getThread();
            schedA.getThread().setDaemon(true);
            schedB.getThread().setDaemon(true);
            schedA.start();
            if (startB)
                startB();
            channel = new CaptureChannel(false);
            tcp = new TcpClientConnection(channel, null, 4, true, schedB.getInputBuffer(),
                    schedB.getOutputBuffer());
            tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19298));
            ci = new ConnectionInfo(
                    "jdbc:lealone:tcp://127.0.0.1:19298/lealone?user=root&password=");
            sessionB = newSession(tcp, ci, "127.0.0.1:19298", sessionId);
            sessionB.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
            sessionB.setAutoCommit(true);
            sessionB.setRunMode(RunMode.CLIENT_SERVER);
            sessionB.setScheduler(schedB);
            schedB.addSession(sessionB);
            assertTrue(tcp.addSession(sessionId, sessionB));
            jdbcB = new JdbcConnection(sessionB, ci);
        }

        void startB() {
            if (!bStarted) {
                bStarted = true;
                schedB.start();
            }
        }

        void runOnA(CountDownLatch done, AtomicReference<Throwable> error, Runnable action) {
            schedA.handle(() -> {
                try {
                    action.run();
                } catch (Throwable t) {
                    error.set(t);
                } finally {
                    done.countDown();
                }
            });
        }

        @Override
        public void close() throws Exception {
            try {
                tcp.close();
            } catch (Throwable ignored) {
            }
            try {
                schedA.stop();
            } catch (Throwable ignored) {
            }
            try {
                schedB.stop();
            } catch (Throwable ignored) {
            }
            joinQuietly(threadA, 2000);
            joinQuietly(threadB, 2000);
            channel.close();
        }

        private static void joinQuietly(Thread thread, long timeoutMs) throws InterruptedException {
            if (thread != null && thread.isAlive())
                thread.join(timeoutMs);
        }
    }

    @Test(timeout = 15000)
    public void crossSchedulerExecuteRunsOnSessionSchedulerAndCompletesOnFailure()
            throws Exception {
        try (TwoSchedulerFixture f = new TwoSchedulerFixture(true)) {
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Throwable> error = new AtomicReference<>();
            AtomicReference<Thread> ranOn = new AtomicReference<>();
            f.runOnA(done, error, () -> {
                AsyncCallback<Void> ac = AsyncCallback.createConcurrentCallback();
                f.sessionB.execute(false, ac, () -> {
                    ranOn.set(Thread.currentThread());
                    ac.setAsyncResult((Void) null);
                });
                ac.get(3000);
            });
            assertTrue(done.await(5000, TimeUnit.MILLISECONDS));
            assertNull(error.get());
            assertSame("foreign scheduler must not run the task inline", f.schedB.getThread(),
                    ranOn.get());

            AsyncCallback<Void> failing = AsyncCallback.createConcurrentCallback();
            CountDownLatch submitted = new CountDownLatch(1);
            f.runOnA(submitted, error, () -> f.sessionB.execute(false, failing, () -> {
                throw new RuntimeException("queued task boom");
            }));
            assertTrue(submitted.await(3000, TimeUnit.MILLISECONDS));
            Throwable failure = null;
            try {
                failing.get(3000);
            } catch (Throwable t) {
                failure = t;
            }
            assertNotNull("queued task exception must complete the callback", failure);
            assertTrue("unexpected failure: " + failure,
                    String.valueOf(failure).contains("queued task boom")
                            || (failure.getCause() != null
                                    && String.valueOf(failure.getCause()).contains("queued task boom")));
        }
    }

    @Test(timeout = 15000)
    public void crossSchedulerCloseWritesSessionCloseOnOwnSchedulerThread() throws Exception {
        try (TwoSchedulerFixture f = new TwoSchedulerFixture(true)) {
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Throwable> error = new AtomicReference<>();
            f.runOnA(done, error, () -> {
                try {
                    f.jdbcB.close();
                } catch (SQLException e) {
                    throw new RuntimeException(e);
                }
            });
            assertTrue("close from another scheduler must finish",
                    done.await(5000, TimeUnit.MILLISECONDS));
            assertNull(error.get());
            assertEquals(1, f.channel.writes.size());
            assertSame("SessionClose must be written on the session's own scheduler thread",
                    f.schedB.getThread(), f.channel.lastWriter);
            assertEquals(PacketType.SESSION_CLOSE.value, packetType(f.channel.writes.get(0)));
            assertTrue(f.sessionB.isClosed());
            assertTrue(f.jdbcB.isClosed());
        }
    }

    @Test(timeout = 20000)
    public void crossSchedulerAutoCommitUpdatesLocalStateOnlyAfterEncode() throws Exception {
        try (TwoSchedulerFixture f = new TwoSchedulerFixture(false)) {
            AtomicBoolean autoCommitDuringWrite = new AtomicBoolean(true);
            f.channel.beforeWrite = () -> autoCommitDuringWrite.set(f.sessionB.isAutoCommit());
            CountDownLatch submitted = new CountDownLatch(1);
            AtomicReference<Throwable> error = new AtomicReference<>();
            f.runOnA(submitted, error, () -> f.sessionB.setAutoCommit(false));
            assertTrue(submitted.await(3000, TimeUnit.MILLISECONDS));
            assertNull(error.get());
            assertTrue("local autoCommit must not change before the queued packet is encoded",
                    f.sessionB.isAutoCommit());
            assertTrue(f.channel.writes.isEmpty());

            f.startB();
            f.channel.awaitWrites(1, 5000);
            awaitTrue(() -> !f.sessionB.isAutoCommit(), 5000,
                    "local autoCommit was not updated after encode");
            assertTrue("local autoCommit changed before the packet was encoded",
                    autoCommitDuringWrite.get());
            assertSame(f.schedB.getThread(), f.channel.lastWriter);
            assertEquals(PacketType.SESSION_SET_AUTO_COMMIT.value, packetType(f.channel.writes.get(0)));
            assertFalse(f.sessionB.isAutoCommit());
        }
    }

    @Test(timeout = 25000)
    public void crossSchedulerPreparedUpdateKeepsLobSnapshotOpenUntilEncode() throws Exception {
        try (TwoSchedulerFixture f = new TwoSchedulerFixture(false)) {
            byte[] data = new byte[1024 * 1024 + 4096];
            for (int i = 0; i < data.length; i++)
                data[i] = (byte) (i * 31);
            ValueLob original = ValueLob.createTempBlob(new ByteArrayInputStream(data), data.length,
                    f.sessionB.getDataHandler());
            assertNull("test requires a temporary-file backed LOB", original.getSmall());
            try {
                ClientPreparedSQLCommand cmd = new ClientPreparedSQLCommand(f.sessionB,
                        "UPDATE T SET B = ?", 100);
                ArrayList<CommandParameter> params = new ArrayList<>();
                params.add(new FixedParameter(original));
                Field parametersField = ClientPreparedSQLCommand.class
                        .getDeclaredField("parameters");
                parametersField.setAccessible(true);
                parametersField.set(cmd, params);

                AtomicReference<Future<Integer>> futureRef = new AtomicReference<>();
                CountDownLatch submitted = new CountDownLatch(1);
                AtomicReference<Throwable> error = new AtomicReference<>();
                f.runOnA(submitted, error, () -> futureRef.set(cmd.executeUpdate()));
                assertTrue(submitted.await(3000, TimeUnit.MILLISECONDS));
                assertNull(error.get());
                assertTrue("snapshot must stay alive until the encode task runs",
                        f.channel.writes.isEmpty());

                f.startB();
                f.channel.awaitWrites(1, 8000);
                assertSame("LOB encode must run on the session scheduler thread",
                        f.schedB.getThread(), f.channel.lastWriter);
                assertTrue("encoded packet must contain the LOB bytes, bodyLength="
                        + packetBodyLength(f.channel.writes.get(0)),
                        packetBodyLength(f.channel.writes.get(0)) > data.length);
                assertNotNull(futureRef.get());
            } finally {
                original.close();
            }
        }
    }

    // ------------------------------------------------------ sendViaScheduler

    @Test(timeout = 15000)
    public void sendViaSchedulerTimeoutHonorsNetworkTimeoutAndDropsLatePacket() throws Exception {
        try (TwoSchedulerFixture f = new TwoSchedulerFixture(false)) {
            f.sessionB.setNetworkTimeout(150);
            long start = System.nanoTime();
            Throwable timeout = null;
            try {
                f.sessionB.send(new SessionCancelStatement(1));
            } catch (Throwable t) {
                timeout = t;
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertNotNull("queued VOID send against a stopped scheduler must time out", timeout);
            // Dispatch waiting is separated from the ack timeout: a small
            // networkTimeout must not shorten it to 150ms. The fixed dispatch
            // timeout is 2s so a healthy but busy scheduler is not misjudged.
            assertTrue("dispatch timeout must not be shortened by networkTimeout=150ms, elapsed="
                    + elapsedMs, elapsedMs >= 1500);
            assertTrue("dispatch timeout should stay bounded near 2s, elapsed=" + elapsedMs,
                    elapsedMs < 5000);
            assertTrue(f.channel.writes.isEmpty());

            f.startB();
            AsyncCallback<Void> drained = AsyncCallback.createConcurrentCallback();
            f.sessionB.execute(false, drained, () -> drained.setAsyncResult((Void) null));
            drained.get(3000);
            assertTrue("timed-out queued task must not encode a late packet",
                    f.channel.writes.isEmpty());
        }
    }

    @Test(timeout = 15000)
    public void sendViaSchedulerTimeoutCompletesAckCallbackExactlyOnce() throws Exception {
        try (TwoSchedulerFixture f = new TwoSchedulerFixture(false)) {
            f.sessionB.setNetworkTimeout(150);
            long start = System.nanoTime();
            Future<Integer> future = f.sessionB.send(new StatementUpdate("UPDATE T SET X=1"),
                    ack -> 1);
            long sendElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertNotNull(future);
            assertTrue("ack send dispatch wait must not use networkTimeout=150ms, elapsed="
                    + sendElapsedMs, sendElapsedMs >= 1500);
            assertTrue("ack send dispatch wait should stay bounded near 2s, elapsed="
                    + sendElapsedMs, sendElapsedMs < 5000);
            AtomicInteger completions = new AtomicInteger();
            future.onComplete(ar -> completions.incrementAndGet());
            Throwable error = null;
            try {
                future.get(1000);
            } catch (Throwable t) {
                error = t;
            }
            assertNotNull("timed-out ack send must fail", error);
            assertEquals("result callback must complete once", 1, completions.get());

            f.startB();
            AsyncCallback<Void> drained = AsyncCallback.createConcurrentCallback();
            f.sessionB.execute(false, drained, () -> drained.setAsyncResult((Void) null));
            drained.get(3000);
            assertTrue("timed-out queued task must not encode a late packet",
                    f.channel.writes.isEmpty());
            assertEquals("result callback must not complete a second time", 1,
                    completions.get());
        }
    }

    @Test(timeout = 15000)
    public void foreignSchedulerVoidFailureIsVisibleThroughReturnedFuture() throws Exception {
        try (TwoSchedulerFixture f = new TwoSchedulerFixture(true)) {
            f.channel.failWrites = true;
            AtomicReference<Future<?>> futureRef = new AtomicReference<>();
            CountDownLatch submitted = new CountDownLatch(1);
            AtomicReference<Throwable> error = new AtomicReference<>();
            f.runOnA(submitted, error, () -> futureRef.set(f.sessionB
                    .<com.lealone.server.protocol.AckPacket> send(new SessionCancelStatement(5))));
            assertTrue(submitted.await(3000, TimeUnit.MILLISECONDS));
            assertNull(error.get());
            Future<?> future = futureRef.get();
            assertNotNull("foreign-scheduler VOID send must return a future, not null", future);
            Throwable failure = null;
            try {
                future.get(3000);
            } catch (Throwable t) {
                failure = t;
            }
            assertNotNull("queued VOID encode failure must be visible", failure);
            String text = String.valueOf(failure) + " / " + String.valueOf(failure.getCause());
            assertTrue("unexpected VOID failure: " + text,
                    text.contains("synthetic write failure"));
        }
    }

    // ------------------------------------------------ fetchAndReadRows/readLob

    @Test(timeout = 15000)
    public void fetchAndReadRowsWriteFailureCompletesAndDetachesResultConsistently()
            throws Exception {
        try (SessionFixture f = new SessionFixture(true)) {
            f.channel.failWrites = true;
            JdbcStatement st = f.jdbc.createStatement(ResultSet.TYPE_SCROLL_INSENSITIVE,
                    ResultSet.CONCUR_READ_ONLY);
            try {
                JdbcResultSet rs = attachSyntheticResult(st, f.session, 55, 2, 1);
                assertTrue(rs.next());
                AtomicReference<Throwable> error = new AtomicReference<>();
                CountDownLatch done = new CountDownLatch(1);
                Thread probe = new Thread(() -> {
                    try {
                        rs.next();
                    } catch (Throwable t) {
                        error.set(t);
                    } finally {
                        done.countDown();
                    }
                }, "eleventh-fetch-write-fail");
                probe.start();
                assertTrue("fetch failure must complete instead of hanging",
                        done.await(4000, TimeUnit.MILLISECONDS));
                assertNotNull(error.get());
                assertFalse(error.get() instanceof NullPointerException);
                assertNotNull(error.get().getMessage());

                Throwable second = null;
                try {
                    rs.next();
                } catch (Throwable t) {
                    second = t;
                }
                assertNotNull("detached result must reject subsequent next()", second);
                assertFalse("detached result must not throw NPE", second instanceof NullPointerException);
                Throwable reset = null;
                try {
                    rs.beforeFirst();
                } catch (Throwable t) {
                    reset = t;
                }
                assertNotNull("detached result must reject reset consistently", reset);
                assertFalse("detached reset must not throw NPE", reset instanceof NullPointerException);
            } finally {
                st.close();
            }
        }
    }

    @Test(timeout = 15000)
    public void fetchAndReadRowsAckTimeoutCompletesAndPropagatesError() throws Exception {
        try (SessionFixture f = new SessionFixture(true)) {
            f.session.setNetworkTimeout(150);
            JdbcStatement st = f.jdbc.createStatement(ResultSet.TYPE_FORWARD_ONLY,
                    ResultSet.CONCUR_READ_ONLY);
            try {
                JdbcResultSet rs = attachSyntheticResult(st, f.session, 56, 2, 1);
                assertTrue(rs.next());
                AtomicReference<Throwable> error = new AtomicReference<>();
                CountDownLatch done = new CountDownLatch(1);
                Thread probe = new Thread(() -> {
                    try {
                        rs.next();
                    } catch (Throwable t) {
                        error.set(t);
                    } finally {
                        done.countDown();
                    }
                }, "eleventh-fetch-timeout");
                probe.start();
                f.channel.awaitWrites(1, 3000);
                // Trigger the connection's ack timeout check deterministically.
                f.tcp.checkTimeout(System.currentTimeMillis() + 1000);
                assertTrue("fetch ack timeout must complete instead of hanging",
                        done.await(4000, TimeUnit.MILLISECONDS));
                assertNotNull(error.get());
                assertFalse(error.get() instanceof NullPointerException);
                assertNotNull(error.get().getMessage());
                Throwable second = null;
                try {
                    rs.next();
                } catch (Throwable t) {
                    second = t;
                }
                assertNotNull("timed-out result must stay failed on later next()", second);
                assertFalse(second instanceof NullPointerException);
            } finally {
                st.close();
            }
        }
    }

    @Test(timeout = 15000)
    public void readLobWriteFailureCompletesAndDoesNotBlockClose() throws Exception {
        try (SessionFixture f = new SessionFixture(true)) {
            f.channel.failWrites = true;
            AtomicReference<Throwable> lobError = new AtomicReference<>();
            CountDownLatch lobDone = new CountDownLatch(1);
            Thread lob = new Thread(() -> {
                try {
                    f.session.readLob(1L, null, 0L, new byte[10], 0, 10);
                } catch (Throwable t) {
                    lobError.set(t);
                } finally {
                    lobDone.countDown();
                }
            }, "eleventh-readlob-fail");
            lob.start();
            assertTrue("readLob must reach the network write",
                    f.channel.firstWriteStarted.await(3000, TimeUnit.MILLISECONDS));
            CountDownLatch closeDone = new CountDownLatch(1);
            Thread closer = new Thread(() -> {
                try {
                    f.session.close();
                } catch (Throwable ignored) {
                } finally {
                    closeDone.countDown();
                }
            }, "eleventh-readlob-close");
            closer.start();
            assertTrue("readLob failure must complete instead of hanging",
                    lobDone.await(4000, TimeUnit.MILLISECONDS));
            assertNotNull(lobError.get());
            assertTrue("readLob must not hold the session monitor across the network wait",
                    closeDone.await(3000, TimeUnit.MILLISECONDS));
            assertTrue("close must finish", f.session.isClosed());
            // closeError may be non-null because the test channel fails writes for
            // SessionClose too; the key property is that close is not blocked.
        }
    }

    @Test(timeout = 15000)
    public void readLobTimeoutPropagatesErrorWithoutBlockingClose() throws Exception {
        try (SessionFixture f = new SessionFixture(true)) {
            f.session.setNetworkTimeout(150);
            AtomicReference<Throwable> lobError = new AtomicReference<>();
            CountDownLatch lobDone = new CountDownLatch(1);
            Thread lob = new Thread(() -> {
                try {
                    f.session.readLob(2L, null, 0L, new byte[10], 0, 10);
                } catch (Throwable t) {
                    lobError.set(t);
                } finally {
                    lobDone.countDown();
                }
            }, "eleventh-readlob-timeout");
            lob.start();
            assertTrue("readLob must reach the network write",
                    f.channel.firstWriteStarted.await(3000, TimeUnit.MILLISECONDS));
            f.tcp.checkTimeout(System.currentTimeMillis() + 1000);
            assertTrue("readLob timeout must propagate",
                    lobDone.await(4000, TimeUnit.MILLISECONDS));
            assertNotNull(lobError.get());
            CountDownLatch closeDone = new CountDownLatch(1);
            Thread closer = new Thread(() -> {
                try {
                    f.session.close();
                } finally {
                    closeDone.countDown();
                }
            }, "eleventh-readlob-timeout-close");
            closer.start();
            assertTrue("close must not be blocked after readLob timeout",
                    closeDone.await(3000, TimeUnit.MILLISECONDS));
            assertTrue(f.session.isClosed());
        }
    }
}
