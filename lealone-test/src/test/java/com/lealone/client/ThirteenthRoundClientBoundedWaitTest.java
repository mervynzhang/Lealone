/*
 * Thirteenth-round audit regression tests: synchronous setAutoCommit/commit/
 * rollback on shared/virtual sessions must wait boundedly for the scheduler,
 * fail explicitly on timeout, skip queued tasks after timeout, and preserve the
 * normal network-timeout semantics of commit/rollback.
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Constructor;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.client.session.ClientSession;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.RunMode;
import com.lealone.db.session.Session;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.TransferOutputStream;
import com.lealone.net.WritableChannel;
import com.lealone.server.protocol.PacketType;

public class ThirteenthRoundClientBoundedWaitTest {

    private static final int SESSION_ID = 133;
    private static final String TIMEOUT_PROPERTY = "lealone.client.scheduler_task_timeout_ms";

    private static final class CaptureChannel implements WritableChannel {
        volatile boolean closed;
        volatile boolean respondToTransactionAck;
        volatile TcpClientConnection tcp;
        final List<byte[]> writes = new CopyOnWriteArrayList<>();
        final Object writeLock = new Object();

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19312;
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
            return false;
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
            ByteBuffer bb = buffer.getByteBuffer().duplicate();
            byte[] copy = new byte[bb.remaining()];
            bb.get(copy);
            buffer.recycle();
            writes.add(copy);
            synchronized (writeLock) {
                writeLock.notifyAll();
            }
            if (respondToTransactionAck)
                respondIfNeeded(copy);
        }

        private void respondIfNeeded(byte[] request) {
            ByteBuffer bb = ByteBuffer.wrap(request).order(ByteOrder.BIG_ENDIAN);
            bb.getInt();
            bb.get();
            int packetId = bb.getInt();
            int type = bb.getInt();
            if (type != PacketType.SESSION_TRANSACTION_STATEMENT.value)
                return;
            NetBuffer response = new NetBuffer(DataBuffer.createDirect());
            response.appendByte(TransferOutputStream.RESPONSE);
            response.appendInt(packetId);
            response.appendInt(Session.STATUS_OK);
            response.appendInt(0); // StatementUpdateAck.updateCount
            response.flip();
            TcpClientConnection conn = tcp;
            if (conn != null)
                conn.handle(response, true);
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
            assertTrue("expected " + expected + " writes, got " + writes.size(),
                    writes.size() >= expected);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final ClientScheduler scheduler;
        final Thread schedulerThread;
        final CaptureChannel channel;
        final TcpClientConnection tcp;
        final ConnectionInfo ci;
        final ClientSession session;
        final JdbcConnection jdbc;

        Fixture(boolean respondToTransactionAck) throws Exception {
            Map<String, String> config = new HashMap<>();
            config.put("scheduler_loop_interval", "5");
            scheduler = new ClientScheduler(0, 1, config);
            schedulerThread = scheduler.getThread();
            schedulerThread.setDaemon(true);
            channel = new CaptureChannel();
            channel.respondToTransactionAck = respondToTransactionAck;
            tcp = new TcpClientConnection(channel, null, 4, true, scheduler.getInputBuffer(),
                    scheduler.getOutputBuffer());
            tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19312));
            channel.tcp = tcp;
            ci = new ConnectionInfo(
                    "jdbc:lealone:tcp://127.0.0.1:19312/lealone?user=root&password=");
            session = newSession(tcp, ci, "127.0.0.1:19312", SESSION_ID);
            session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
            session.setAutoCommit(true);
            session.setRunMode(RunMode.CLIENT_SERVER);
            session.setScheduler(scheduler);
            scheduler.addSession(session);
            assertTrue(tcp.addSession(SESSION_ID, session));
            scheduler.start();
            jdbc = new JdbcConnection(session, ci);
        }

        void blockScheduler(CountDownLatch blocked, CountDownLatch release) throws Exception {
            scheduler.handle(() -> {
                blocked.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue("scheduler blocking task must start",
                    blocked.await(3000, TimeUnit.MILLISECONDS));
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
            if (schedulerThread.isAlive())
                schedulerThread.join(2000);
            channel.close();
        }
    }

    private static ClientSession newSession(TcpClientConnection tcp, ConnectionInfo ci, String server,
            int id) throws Exception {
        Constructor<ClientSession> ctor = ClientSession.class.getDeclaredConstructor(
                TcpClientConnection.class, ConnectionInfo.class, String.class, int.class);
        ctor.setAccessible(true);
        return ctor.newInstance(tcp, ci, server, id);
    }

    private interface JdbcOperation {
        void run(JdbcConnection jdbc) throws Exception;
    }

    private static SQLException expectBoundedFailure(Fixture f, JdbcOperation operation,
            String what) throws Exception {
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        f.blockScheduler(blocked, release);
        long start = System.nanoTime();
        SQLException failure = null;
        try {
            operation.run(f.jdbc);
        } catch (SQLException e) {
            failure = e;
        } finally {
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            release.countDown();
            assertNotNull(what + " must fail boundedly instead of hanging", failure);
            String text = (String.valueOf(failure) + " / " + String.valueOf(failure.getCause()))
                    .toLowerCase();
            assertTrue(what + " must report a timeout, got: " + text, text.contains("timeout"));
            assertTrue(what + " timeout must be bounded near configured limit, elapsed=" + elapsedMs,
                    elapsedMs >= 200 && elapsedMs < 4000);
        }
        // The queued task must observe the timeout flag and skip mutating state.
        waitUntil(() -> f.scheduler.getLoad() == 0, 1500);
        assertEquals(what + " queued task must be drained", 0, f.scheduler.getLoad());
        assertTrue(what + " must not send a packet after timeout", f.channel.writes.isEmpty());
        assertTrue(what + " must not update autoCommit", f.jdbc.getAutoCommit());
        assertTrue(f.session.isAutoCommit());
        return failure;
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition, long timeoutMs)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean())
                return;
            Thread.sleep(10L);
        }
    }

    private static String property(String name, String value) {
        String previous = System.getProperty(name);
        System.setProperty(name, value);
        return previous;
    }

    private static void restore(String name, String previous) {
        if (previous == null)
            System.clearProperty(name);
        else
            System.setProperty(name, previous);
    }

    @Test(timeout = 20000)
    public void blockedSchedulerSetAutoCommitFailsBoundedAndSkipsQueuedTask() throws Exception {
        String previous = property(TIMEOUT_PROPERTY, "300");
        try (Fixture f = new Fixture(false)) {
            expectBoundedFailure(f, jdbc -> jdbc.setAutoCommit(false), "setAutoCommit");
        } finally {
            restore(TIMEOUT_PROPERTY, previous);
        }
    }

    @Test(timeout = 20000)
    public void blockedSchedulerCommitFailsBoundedAndSkipsQueuedTask() throws Exception {
        String previous = property(TIMEOUT_PROPERTY, "300");
        try (Fixture f = new Fixture(false)) {
            expectBoundedFailure(f, jdbc -> jdbc.commit(), "commit");
        } finally {
            restore(TIMEOUT_PROPERTY, previous);
        }
    }

    @Test(timeout = 20000)
    public void blockedSchedulerRollbackFailsBoundedAndSkipsQueuedTask() throws Exception {
        String previous = property(TIMEOUT_PROPERTY, "300");
        try (Fixture f = new Fixture(false)) {
            expectBoundedFailure(f, jdbc -> jdbc.rollback(), "rollback");
        } finally {
            restore(TIMEOUT_PROPERTY, previous);
        }
    }

    @Test(timeout = 20000)
    public void commitAckTimeoutStillUsesSessionNetworkTimeout() throws Exception {
        String previous = property(TIMEOUT_PROPERTY, "3000");
        try (Fixture f = new Fixture(false)) {
            f.session.setNetworkTimeout(150);
            java.util.concurrent.atomic.AtomicReference<Throwable> error = new java.util.concurrent.atomic.AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            long start = System.nanoTime();
            Thread caller = new Thread(() -> {
                try {
                    f.jdbc.commit();
                } catch (Throwable t) {
                    error.set(t);
                } finally {
                    done.countDown();
                }
            }, "thirteenth-commit-network-timeout");
            caller.start();
            f.channel.awaitWrites(1, 3000);
            // Trigger the connection's ack timeout deterministically; the waiter's
            // scheduler timeout (3000ms) must not shorter-circuit networkTimeout (150ms).
            f.tcp.checkTimeout(System.currentTimeMillis() + 1000L);
            assertTrue("commit must complete before the scheduler timeout",
                    done.await(2500, TimeUnit.MILLISECONDS));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            Throwable failure = error.get();
            assertNotNull("commit must report the network timeout", failure);
            String text = (String.valueOf(failure) + " / " + String.valueOf(failure.getCause()))
                    .toLowerCase();
            assertTrue("expected ack/network timeout, got: " + text,
                    text.contains("ack timeout") || text.contains("network timeout"));
            assertFalse("network timeout must win over scheduler callback timeout: " + text,
                    text.contains("callback timeout"));
            assertTrue("network timeout should complete promptly, elapsed=" + elapsedMs,
                    elapsedMs < 2500);
        } finally {
            restore(TIMEOUT_PROPERTY, previous);
        }
    }

    @Test(timeout = 20000)
    public void normalSetAutoCommitCommitRollbackStillSucceed() throws Exception {
        String previous = property(TIMEOUT_PROPERTY, "1500");
        try (Fixture f = new Fixture(true)) {
            f.jdbc.setAutoCommit(false);
            assertFalse("setAutoCommit(false) must update state", f.jdbc.getAutoCommit());
            f.jdbc.commit();
            f.jdbc.rollback();
            assertEquals("expected SET_AUTO_COMMIT, COMMIT, ROLLBACK", 3,
                    f.channel.writes.size());
            assertEquals(PacketType.SESSION_SET_AUTO_COMMIT.value,
                    packetType(f.channel.writes.get(0)));
            assertEquals(PacketType.SESSION_TRANSACTION_STATEMENT.value,
                    packetType(f.channel.writes.get(1)));
            assertEquals(PacketType.SESSION_TRANSACTION_STATEMENT.value,
                    packetType(f.channel.writes.get(2)));
        } finally {
            restore(TIMEOUT_PROPERTY, previous);
        }
    }

    private static int packetType(byte[] bytes) {
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        bb.getInt();
        bb.get();
        bb.getInt();
        return bb.getInt();
    }
}
