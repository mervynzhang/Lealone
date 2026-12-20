/*
 * Thirteenth-round audit regression tests: closing a session must fail and
 * remove every pending ack callback owned by that session (even with
 * networkTimeout < 0), shared connections must keep sibling sessions intact,
 * and late responses for a closed/reused session must be dropped instead of
 * completing the old handler.
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.lealone.client.session.ClientSession;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.RunMode;
import com.lealone.db.async.Future;
import com.lealone.db.session.Session;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.TransferOutputStream;
import com.lealone.net.WritableChannel;
import com.lealone.server.protocol.AckAsyncCallback;
import com.lealone.server.protocol.PacketType;
import com.lealone.server.protocol.statement.StatementUpdate;
import com.lealone.server.protocol.statement.StatementUpdateAck;

public class ThirteenthRoundClientSessionCloseCallbacksTest {

    private static final int SESSION_ID1 = 141;
    private static final int SESSION_ID2 = 142;
    private static final int SESSION_ID3 = 143;

    private static final class CaptureChannel implements WritableChannel {
        volatile boolean closed;
        final List<byte[]> writes = new CopyOnWriteArrayList<>();
        final Object writeLock = new Object();

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19313;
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

        Request request(int index) {
            byte[] bytes = writes.get(index);
            ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
            bb.getInt();
            bb.get();
            int packetId = bb.getInt();
            int type = bb.getInt();
            int sessionId = bb.getInt();
            return new Request(type, packetId, sessionId);
        }
    }

    private static final class Request {
        final int type;
        final int packetId;
        final int sessionId;

        Request(int type, int packetId, int sessionId) {
            this.type = type;
            this.packetId = packetId;
            this.sessionId = sessionId;
        }
    }

    private static final class Fixture implements AutoCloseable {
        final ClientScheduler scheduler;
        final Thread schedulerThread;
        final CaptureChannel channel;
        final TcpClientConnection tcp;
        final ConnectionInfo ci;

        Fixture(boolean shared) throws Exception {
            Map<String, String> config = new HashMap<>();
            config.put("scheduler_loop_interval", "5");
            scheduler = new ClientScheduler(0, 1, config);
            schedulerThread = scheduler.getThread();
            schedulerThread.setDaemon(true);
            channel = new CaptureChannel();
            tcp = new TcpClientConnection(channel, null, 4, shared, scheduler.getInputBuffer(),
                    scheduler.getOutputBuffer());
            tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19313));
            ci = new ConnectionInfo(
                    "jdbc:lealone:tcp://127.0.0.1:19313/lealone?user=root&password=");
            scheduler.start();
        }

        ClientSession attachSession(int id) throws Exception {
            ClientSession session = newSession(tcp, ci, "127.0.0.1:19313", id);
            session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
            session.setAutoCommit(true);
            session.setRunMode(RunMode.CLIENT_SERVER);
            session.setScheduler(scheduler);
            // Explicitly disable ack timeout so only session cleanup can wake waiters.
            session.setNetworkTimeout(-1);
            scheduler.addSession(session);
            assertTrue(tcp.addSession(id, session));
            return session;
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

    @SuppressWarnings("unchecked")
    private static Map<Integer, AckAsyncCallback<?, ?>> callbackMap(TcpClientConnection tcp)
            throws Exception {
        Field field = TcpClientConnection.class.getDeclaredField("callbackMap");
        field.setAccessible(true);
        return (Map<Integer, AckAsyncCallback<?, ?>>) field.get(tcp);
    }

    private static void deliverOk(TcpClientConnection tcp, int packetId, int updateCount) {
        NetBuffer response = new NetBuffer(DataBuffer.createDirect());
        response.appendByte(TransferOutputStream.RESPONSE);
        response.appendInt(packetId);
        response.appendInt(Session.STATUS_OK);
        response.appendInt(updateCount);
        response.flip();
        tcp.handle(response, true);
    }

    @Test(timeout = 20000)
    public void sharedSessionCloseFailsPendingAckOnlyForClosedSessionAndDropsLateResponse()
            throws Exception {
        try (Fixture f = new Fixture(true)) {
            ClientSession s1 = f.attachSession(SESSION_ID1);
            ClientSession s2 = f.attachSession(SESSION_ID2);
            AtomicInteger s1Handled = new AtomicInteger();
            AtomicInteger s2Handled = new AtomicInteger();

            Future<Integer> f1 = s1.<Integer, StatementUpdateAck>send(
                    new StatementUpdate("UPDATE T SET X=1"), ack -> {
                        s1Handled.incrementAndGet();
                        return ack.updateCount;
                    }, null, null);
            Future<Integer> f2 = s2.<Integer, StatementUpdateAck>send(
                    new StatementUpdate("UPDATE T SET X=2"), ack -> {
                        s2Handled.incrementAndGet();
                        return ack.updateCount;
                    }, null, null);
            f.channel.awaitWrites(2, 3000);
            Request r1 = f.channel.request(0);
            Request r2 = f.channel.request(1);
            assertEquals(PacketType.STATEMENT_UPDATE.value, r1.type);
            assertEquals(PacketType.STATEMENT_UPDATE.value, r2.type);
            assertTrue(callbackMap(f.tcp).containsKey(r1.packetId));
            assertTrue(callbackMap(f.tcp).containsKey(r2.packetId));

            s1.close();
            assertTrue("closed session must be marked closed", s1.isClosed());
            assertFalse("shared connection must remain open", f.tcp.isClosed());
            assertFalse("sibling session must remain open", s2.isClosed());

            Throwable failure = null;
            try {
                f1.get(1000);
            } catch (Throwable t) {
                failure = t;
            }
            assertNotNull("pending ack of closed session must fail promptly", failure);
            String text = (String.valueOf(failure) + " / " + String.valueOf(failure.getCause()))
                    .toLowerCase();
            assertTrue("expected session closed failure, got: " + text,
                    text.contains("session closed"));
            assertEquals("closed session's pending callback must be removed",
                    false, callbackMap(f.tcp).containsKey(r1.packetId));
            assertTrue("sibling session's pending callback must remain",
                    callbackMap(f.tcp).containsKey(r2.packetId));

            // Late response for the closed session's packetId must be dropped.
            deliverOk(f.tcp, r1.packetId, 5);
            assertEquals("late response must not invoke old handler", 0, s1Handled.get());

            // Sibling session on the same shared connection still completes normally.
            deliverOk(f.tcp, r2.packetId, 9);
            assertEquals(Integer.valueOf(9), f2.get(2000));
            assertEquals(1, s2Handled.get());
            assertFalse(s2.isClosed());

            // Closing session wrote a SessionClose packet for s1 only.
            boolean sawCloseForS1 = false;
            for (int i = 0; i < f.channel.writes.size(); i++) {
                Request r = f.channel.request(i);
                if (r.type == PacketType.SESSION_CLOSE.value)
                    sawCloseForS1 |= r.sessionId == SESSION_ID1;
            }
            assertTrue("closing s1 must send SessionClose for s1", sawCloseForS1);
        }
    }

    @Test(timeout = 20000)
    public void exclusiveSessionCloseFailsPendingAckAndReusedConnectionDropsLateResponse()
            throws Exception {
        try (Fixture f = new Fixture(false)) {
            ClientSession s1 = f.attachSession(SESSION_ID2);
            AtomicInteger s1Handled = new AtomicInteger();
            Future<Integer> f1 = s1.<Integer, StatementUpdateAck>send(
                    new StatementUpdate("UPDATE T SET Y=1"), ack -> {
                        s1Handled.incrementAndGet();
                        return ack.updateCount;
                    }, null, null);
            f.channel.awaitWrites(1, 3000);
            Request r1 = findRequest(f.channel, PacketType.STATEMENT_UPDATE.value, SESSION_ID2);
            assertNotNull("s1 update request must be written", r1);
            assertEquals(PacketType.STATEMENT_UPDATE.value, r1.type);
            assertEquals(SESSION_ID2, r1.sessionId);

            closeOnScheduler(f.scheduler, s1);
            assertTrue(s1.isClosed());
            assertFalse("exclusive NIO session close keeps the connection reusable",
                    f.tcp.isClosed());
            Throwable failure = null;
            try {
                f1.get(1000);
            } catch (Throwable t) {
                failure = t;
            }
            assertNotNull("pending ack of closed exclusive session must fail promptly", failure);
            String text = (String.valueOf(failure) + " / " + String.valueOf(failure.getCause()))
                    .toLowerCase();
            assertTrue("expected session closed failure, got: " + text,
                    text.contains("session closed"));
            assertFalse(callbackMap(f.tcp).containsKey(r1.packetId));

            // Reuse the same tcp connection for a new session.
            ClientSession s2 = f.attachSession(SESSION_ID3);
            AtomicInteger s2Handled = new AtomicInteger();
            Future<Integer> f2 = s2.<Integer, StatementUpdateAck>send(
                    new StatementUpdate("UPDATE T SET Y=2"), ack -> {
                        s2Handled.incrementAndGet();
                        return ack.updateCount;
                    }, null, null);
            f.channel.awaitWrites(3, 3000);
            Request r2 = findRequest(f.channel, PacketType.STATEMENT_UPDATE.value, SESSION_ID3);
            assertNotNull("s2 update request must be written", r2);
            assertEquals(PacketType.STATEMENT_UPDATE.value, r2.type);
            assertEquals(SESSION_ID3, r2.sessionId);
            assertTrue(r2.packetId != r1.packetId);

            // Late response for old packet must be dropped on the reused connection.
            deliverOk(f.tcp, r1.packetId, 3);
            assertEquals("late response must not hit old session handler", 0, s1Handled.get());
            assertTrue(callbackMap(f.tcp).containsKey(r2.packetId));

            deliverOk(f.tcp, r2.packetId, 11);
            assertEquals(Integer.valueOf(11), f2.get(2000));
            assertEquals(1, s2Handled.get());
            assertFalse(s2.isClosed());
            assertNull("no callback for old packet should remain",
                    callbackMap(f.tcp).get(r1.packetId));
        }
    }

    private static void closeOnScheduler(ClientScheduler scheduler, ClientSession session)
            throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<Throwable> error =
                new java.util.concurrent.atomic.AtomicReference<>();
        scheduler.handle(() -> {
            try {
                session.close();
            } catch (Throwable t) {
                error.set(t);
            } finally {
                done.countDown();
            }
        });
        assertTrue("close task must complete on scheduler",
                done.await(3000, TimeUnit.MILLISECONDS));
        if (error.get() != null)
            throw new AssertionError("close failed", error.get());
    }

    private static Request findRequest(CaptureChannel channel, int type, int sessionId) {
        for (int i = 0; i < channel.writes.size(); i++) {
            Request r = channel.request(i);
            if (r.type == type && r.sessionId == sessionId)
                return r;
        }
        return null;
    }
}
