/*
 * Twelfth-round audit regression tests for client auto-commit and auto-reconnect:
 * shared/virtual JDBC setAutoCommit must wait for the scheduler task and surface
 * failures, consecutive setAutoCommit/getAutoCommit transitions must stay ordered,
 * and AutoReconnectSession.close() must be monotonic/visible through isClosed().
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.client.session.AutoReconnectSession;
import com.lealone.client.session.ClientSession;
import com.lealone.common.exceptions.DbException;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.RunMode;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.session.Session;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.TransferOutputStream;
import com.lealone.net.WritableChannel;
import com.lealone.server.protocol.PacketType;

public class TwelfthRoundClientAutoCommitTest {

    private static final int SESSION_ID = 77;

    private static final class CaptureChannel implements WritableChannel {
        final boolean bio;
        volatile boolean closed;
        volatile boolean failWrites;
        volatile boolean respondToTransactionAck;
        volatile TcpClientConnection tcp;
        final List<byte[]> writes = new CopyOnWriteArrayList<>();
        final List<Thread> writerThreads = new CopyOnWriteArrayList<>();
        final Object writeLock = new Object();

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
            if (failWrites) {
                buffer.recycle();
                throw new RuntimeException("synthetic write failure");
            }
            ByteBuffer bb = buffer.getByteBuffer().duplicate();
            byte[] copy = new byte[bb.remaining()];
            bb.get(copy);
            buffer.recycle();
            writes.add(copy);
            Thread current = Thread.currentThread();
            writerThreads.add(current);
            synchronized (writeLock) {
                writeLock.notifyAll();
            }
            if (respondToTransactionAck)
                respondIfNeeded(copy);
        }

        private void respondIfNeeded(byte[] request) {
            ByteBuffer bb = ByteBuffer.wrap(request).order(ByteOrder.BIG_ENDIAN);
            bb.getInt(); // body length
            bb.get(); // direction
            int packetId = bb.getInt();
            int type = bb.getInt();
            if (type == PacketType.SESSION_TRANSACTION_STATEMENT.value) {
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

        Fixture(boolean shared, boolean respondToTransactionAck) throws Exception {
            Map<String, String> config = new HashMap<>();
            config.put("scheduler_loop_interval", "10");
            scheduler = new ClientScheduler(0, 1, config);
            schedulerThread = scheduler.getThread();
            schedulerThread.setDaemon(true);
            channel = new CaptureChannel(false);
            channel.respondToTransactionAck = respondToTransactionAck;
            tcp = new TcpClientConnection(channel, null, 4, shared, scheduler.getInputBuffer(),
                    scheduler.getOutputBuffer());
            tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19298));
            channel.tcp = tcp;
            ci = new ConnectionInfo(
                    "jdbc:lealone:tcp://127.0.0.1:19298/lealone?user=root&password=");
            session = newSession(tcp, ci, "127.0.0.1:19298", SESSION_ID);
            session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
            session.setAutoCommit(true);
            session.setRunMode(RunMode.CLIENT_SERVER);
            session.setScheduler(scheduler);
            scheduler.addSession(session);
            assertTrue(tcp.addSession(SESSION_ID, session));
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
            if (schedulerThread != null && schedulerThread.isAlive())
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

    private static int packetType(byte[] bytes) {
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        bb.getInt();
        bb.get();
        bb.getInt();
        return bb.getInt();
    }

    private static boolean autoCommitValue(byte[] bytes) {
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        bb.getInt(); // length
        bb.get(); // direction
        bb.getInt(); // packet id
        bb.getInt(); // type
        bb.getInt(); // session id
        return bb.get() == 1;
    }

    @Test(timeout = 15000)
    public void sharedSetAutoCommitIsSynchronousAndOrdered() throws Exception {
        try (Fixture f = new Fixture(true, true)) {
            assertTrue(f.jdbc.getAutoCommit());
            f.jdbc.setAutoCommit(false);
            assertFalse("setAutoCommit(false) must update state before returning",
                    f.jdbc.getAutoCommit());
            assertFalse(f.session.isAutoCommit());
            assertEquals(1, f.channel.writes.size());
            assertEquals(PacketType.SESSION_SET_AUTO_COMMIT.value,
                    packetType(f.channel.writes.get(0)));
            assertFalse(autoCommitValue(f.channel.writes.get(0)));

            // Immediately switching back must not be skipped by stale local state:
            // it has to commit first, then send SessionSetAutoCommit(true).
            f.jdbc.setAutoCommit(true);
            assertTrue("setAutoCommit(true) must be visible immediately", f.jdbc.getAutoCommit());
            assertTrue(f.session.isAutoCommit());
            assertEquals("expected setAutoCommit(false), commit, setAutoCommit(true)", 3,
                    f.channel.writes.size());
            assertEquals(PacketType.SESSION_SET_AUTO_COMMIT.value,
                    packetType(f.channel.writes.get(0)));
            assertEquals(PacketType.SESSION_TRANSACTION_STATEMENT.value,
                    packetType(f.channel.writes.get(1)));
            assertEquals(PacketType.SESSION_SET_AUTO_COMMIT.value,
                    packetType(f.channel.writes.get(2)));
            assertTrue(autoCommitValue(f.channel.writes.get(2)));
            for (Thread writer : f.channel.writerThreads) {
                assertEquals("all shared writes must run on the session scheduler thread",
                        f.schedulerThread, writer);
            }
        }
    }

    @Test(timeout = 15000)
    public void virtualThreadSetAutoCommitIsSynchronous() throws Exception {
        try (Fixture f = new Fixture(false, true)) {
            AtomicReference<Throwable> error = new AtomicReference<>();
            AtomicReference<Boolean> observed = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            Thread vt = Thread.startVirtualThread(() -> {
                try {
                    f.jdbc.setAutoCommit(false);
                    observed.set(f.jdbc.getAutoCommit());
                } catch (Throwable t) {
                    error.set(t);
                } finally {
                    done.countDown();
                }
            });
            assertTrue("virtual thread setAutoCommit must not hang",
                    done.await(5000, TimeUnit.MILLISECONDS));
            assertTrue(vt.isVirtual());
            if (error.get() != null)
                throw new AssertionError("virtual thread setAutoCommit failed", error.get());
            assertEquals(Boolean.FALSE, observed.get());
            assertFalse(f.session.isAutoCommit());
            assertEquals(1, f.channel.writes.size());
            assertEquals("virtual-thread encode must run on the scheduler thread",
                    f.schedulerThread, f.channel.writerThreads.get(0));
        }
    }

    @Test(timeout = 15000)
    public void setAutoCommitFailureIsVisibleAndDoesNotUpdateState() throws Exception {
        try (Fixture f = new Fixture(true, false)) {
            f.channel.failWrites = true;
            long start = System.nanoTime();
            SQLException failure = null;
            try {
                f.jdbc.setAutoCommit(false);
            } catch (SQLException e) {
                failure = e;
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertNotNull("shared setAutoCommit write failure must be reported", failure);
            assertTrue("failure should propagate promptly, elapsed=" + elapsedMs,
                    elapsedMs < 3000);
            String text = String.valueOf(failure) + " / " + String.valueOf(failure.getCause());
            assertTrue("unexpected failure: " + text, text.contains("synthetic write failure"));
            assertTrue("failed setAutoCommit must not update local state", f.jdbc.getAutoCommit());
            assertTrue(f.session.isAutoCommit());
            assertTrue(f.channel.writes.isEmpty());
        }
    }

    @Test(timeout = 15000)
    public void autoReconnectSessionCloseIsMonotonicAndPreventsReconnect() throws Exception {
        ConnectionInfo ci = new ConnectionInfo(
                "jdbc:lealone:tcp://127.0.0.1:19210/lealone?user=root&password=");
        AtomicBoolean delegateClosed = new AtomicBoolean();
        AtomicInteger delegateCloses = new AtomicInteger();
        AtomicInteger setAutoCommitCalls = new AtomicInteger();
        InvocationHandler handler = (proxy, method, args) -> {
            switch (method.getName()) {
            case "isClosed":
                return delegateClosed.get();
            case "close":
                delegateClosed.set(true);
                delegateCloses.incrementAndGet();
                return null;
            case "setAutoCommit":
                setAutoCommitCalls.incrementAndGet();
                return null;
            case "toString":
                return "twelfth-delegate";
            case "hashCode":
                return System.identityHashCode(proxy);
            case "equals":
                return proxy == args[0];
            default:
                return defaultValue(method.getReturnType());
            }
        };
        Session delegate = (Session) Proxy.newProxyInstance(
                TwelfthRoundClientAutoCommitTest.class.getClassLoader(),
                new Class<?>[] { Session.class }, handler);
        Constructor<AutoReconnectSession> ctor = AutoReconnectSession.class
                .getDeclaredConstructor(ConnectionInfo.class, Session.class);
        ctor.setAccessible(true);
        final AutoReconnectSession ar = ctor.newInstance(ci, delegate);
        assertFalse(ar.isClosed());
        delegateClosed.set(true);
        assertFalse("underlying failure alone must not report the wrapper closed", ar.isClosed());

        AtomicBoolean sawFalseAfterTrue = new AtomicBoolean();
        CountDownLatch readerStarted = new CountDownLatch(1);
        Thread reader = new Thread(() -> {
            readerStarted.countDown();
            boolean seenTrue = false;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < deadline) {
                boolean closed = ar.isClosed();
                if (closed)
                    seenTrue = true;
                else if (seenTrue)
                    sawFalseAfterTrue.set(true);
            }
        }, "twelfth-autoreconnect-reader");
        reader.start();
        readerStarted.await(1, TimeUnit.SECONDS);
        Thread.sleep(20L);
        ar.close();
        assertTrue("close() must be visible through isClosed()", ar.isClosed());
        reader.join(3000);
        assertFalse(reader.isAlive());
        assertFalse("closed volatile state must not flip back to false",
                sawFalseAfterTrue.get());
        assertEquals(1, delegateCloses.get());
        ar.close();
        assertEquals("close must be idempotent", 1, delegateCloses.get());

        try {
            ar.setAutoCommit(false);
            fail("closed auto-reconnect session must reject setAutoCommit");
        } catch (DbException e) {
            assertEquals(ErrorCode.OBJECT_CLOSED, e.getErrorCode());
        }
        try {
            ar.createSQLCommand("SELECT 1", 100, false);
            fail("closed auto-reconnect session must reject createSQLCommand");
        } catch (DbException e) {
            assertEquals(ErrorCode.OBJECT_CLOSED, e.getErrorCode());
        }
        assertEquals("closed session must not call through to the delegate",
                0, setAutoCommitCalls.get());
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive())
            return null;
        if (type == boolean.class)
            return false;
        if (type == int.class)
            return 0;
        if (type == long.class)
            return 0L;
        if (type == short.class)
            return (short) 0;
        if (type == byte.class)
            return (byte) 0;
        if (type == char.class)
            return (char) 0;
        if (type == float.class)
            return 0f;
        if (type == double.class)
            return 0d;
        return null;
    }
}
