/*
 * Sixteenth-round regression tests for abandoned send tasks: a real packet id
 * whose pre-registration cancellation was recorded but whose task gave up
 * before encoding must not stay in cancelledCallbacks and evict genuine
 * pending cancellations from the bounded LRU.
 */
package com.lealone.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import com.lealone.client.ClientScheduler;
import com.lealone.client.session.ClientSession;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.RunMode;
import com.lealone.db.async.Future;
import com.lealone.db.session.Session;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.server.protocol.AckAsyncCallback;
import com.lealone.server.protocol.AckPacket;
import com.lealone.server.protocol.session.SessionSetAutoCommit;
import com.lealone.server.protocol.session.SessionTransactionStatement;

public class SixteenthRoundClientCancelledCallbacksTest {

    private static final String DISPATCH_TIMEOUT_PROPERTY = "lealone.client.send_dispatch_timeout_ms";

    private static final class DummyChannel implements WritableChannel {
        final List<byte[]> writes = new CopyOnWriteArrayList<>();
        volatile boolean closed;

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19661;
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
            java.nio.ByteBuffer bb = buffer.getByteBuffer().duplicate();
            byte[] copy = new byte[bb.remaining()];
            bb.get(copy);
            buffer.recycle();
            writes.add(copy);
        }
    }

    private static Session dummySession() {
        InvocationHandler handler = (proxy, method, args) -> {
            String name = method.getName();
            if ("getNetworkTimeout".equals(name))
                return 0;
            if ("getProtocolVersion".equals(name))
                return 0;
            if ("isClosed".equals(name))
                return false;
            if ("isServer".equals(name))
                return false;
            if ("toString".equals(name))
                return "dummy-session";
            if ("hashCode".equals(name))
                return System.identityHashCode(proxy);
            if ("equals".equals(name))
                return proxy == args[0];
            Class<?> rt = method.getReturnType();
            if (!rt.isPrimitive())
                return null;
            if (rt == boolean.class)
                return false;
            if (rt == int.class)
                return 0;
            if (rt == long.class)
                return 0L;
            return null;
        };
        return (Session) Proxy.newProxyInstance(
                SixteenthRoundClientCancelledCallbacksTest.class.getClassLoader(),
                new Class<?>[] { Session.class }, handler);
    }

    private static AckAsyncCallback<Object, AckPacket> newCallback() {
        return new AckAsyncCallback<>(new SessionSetAutoCommit(false), null, dummySession());
    }

    private static TcpClientConnection newConnection(WritableChannel channel) throws Exception {
        TcpClientConnection tcp = new TcpClientConnection(channel, null, 4, true,
                new NetBuffer(DataBuffer.createDirect()), new NetBuffer(DataBuffer.createDirect()));
        tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19661));
        return tcp;
    }

    @SuppressWarnings("unchecked")
    private static Map<Integer, ?> mapField(TcpClientConnection tcp, String name) throws Exception {
        Field field = TcpClientConnection.class.getDeclaredField(name);
        field.setAccessible(true);
        return (Map<Integer, ?>) field.get(tcp);
    }

    private static ClientSession newClientSession(TcpClientConnection tcp, ConnectionInfo ci,
            int sessionId) throws Exception {
        Constructor<ClientSession> ctor = ClientSession.class.getDeclaredConstructor(
                TcpClientConnection.class, ConnectionInfo.class, String.class, int.class);
        ctor.setAccessible(true);
        return ctor.newInstance(tcp, ci, "127.0.0.1:19661", sessionId);
    }

    private static final class Fixture implements AutoCloseable {
        final ClientScheduler scheduler;
        final Thread schedulerThread;
        final DummyChannel channel;
        final TcpClientConnection tcp;
        final ConnectionInfo ci;
        final ClientSession session;

        Fixture(int sessionId) throws Exception {
            Map<String, String> config = new HashMap<>();
            config.put("scheduler_loop_interval", "10");
            scheduler = new ClientScheduler(0, 1, config);
            schedulerThread = scheduler.getThread();
            schedulerThread.setDaemon(true);
            channel = new DummyChannel();
            tcp = newConnection(channel);
            ci = new ConnectionInfo("jdbc:lealone:tcp://127.0.0.1:19661/lealone?user=root&password=");
            session = newClientSession(tcp, ci, sessionId);
            session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
            session.setAutoCommit(true);
            session.setRunMode(RunMode.CLIENT_SERVER);
            session.setScheduler(scheduler);
            scheduler.addSession(session);
            assertTrue(tcp.addSession(sessionId, session));
            scheduler.start();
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

    @Test(timeout = 15000)
    public void discardedAbandonedIdsDoNotEvictRealPendingCancellation() throws Exception {
        DummyChannel channel = new DummyChannel();
        TcpClientConnection tcp = newConnection(channel);
        try {
            int realId = tcp.getNextId();
            RuntimeException realFailure = new RuntimeException("real pending cancellation");
            tcp.failAsyncCallback(realId, realFailure);
            assertTrue("real pending cancellation must be recorded",
                    mapField(tcp, "cancelledCallbacks").containsKey(realId));

            // Simulate real packet ids whose send task gave up after a
            // pre-registration cancellation was recorded.
            for (int i = 0; i < 1200; i++) {
                int abandonedId = tcp.getNextId();
                tcp.failAsyncCallback(abandonedId, new IOException("abandoned " + i));
                assertTrue(mapField(tcp, "cancelledCallbacks").containsKey(abandonedId));
                tcp.discardCancelledCallback(abandonedId);
                assertFalse("abandoned cancellation must be removed",
                        mapField(tcp, "cancelledCallbacks").containsKey(abandonedId));
                assertTrue("abandoned id must be marked completed",
                        mapField(tcp, "completedCallbacks").containsKey(abandonedId));
                // A stale late failure for the abandoned id must not resurrect it.
                tcp.failAsyncCallback(abandonedId, new IOException("stale " + i));
                assertFalse("stale failure for abandoned id must not be recorded",
                        mapField(tcp, "cancelledCallbacks").containsKey(abandonedId));
            }
            assertTrue("real pending cancellation must survive abandoned id flood",
                    mapField(tcp, "cancelledCallbacks").containsKey(realId));

            AckAsyncCallback<Object, AckPacket> cb = newCallback();
            tcp.addAsyncCallback(-1, realId, cb);
            assertNotNull("real pending cancellation must still fail its callback",
                    cb.getAsyncResult());
            assertTrue(cb.getAsyncResult().isFailed());
            assertEquals("real pending cancellation", cb.getAsyncResult().getCause().getMessage());
            assertFalse("cancelled callback must not be registered",
                    mapField(tcp, "callbackMap").containsKey(realId));
        } finally {
            tcp.close();
        }
    }

    @Test(timeout = 20000)
    public void abandonedSendTaskRemovesItsCancellationRecord() throws Exception {
        String previous = System.getProperty(DISPATCH_TIMEOUT_PROPERTY);
        System.setProperty(DISPATCH_TIMEOUT_PROPERTY, "300");
        try (Fixture f = new Fixture(1691)) {
            // Block the scheduler thread so the queued send task cannot run.
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            f.scheduler.handle(() -> {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue("blocking task must run", entered.await(3, TimeUnit.SECONDS));

            int realId = f.tcp.getNextId();
            RuntimeException realFailure = new RuntimeException("real pending cancellation");
            f.tcp.failAsyncCallback(realId, realFailure);

            int abandonedId = f.session.getNextId();
            f.tcp.failAsyncCallback(abandonedId, new IOException("timeout cancel"));
            assertTrue("pre-cancellation of the real id must be recorded",
                    mapField(f.tcp, "cancelledCallbacks").containsKey(abandonedId));

            Future<Object> future = f.session.send(new SessionTransactionStatement(
                    SessionTransactionStatement.COMMIT), abandonedId, null);
            assertNotNull("ACK send must return a future", future);
            try {
                future.get(3000);
                fail("timed out send must fail");
            } catch (RuntimeException expected) {
                String text = String.valueOf(expected) + " / " + String.valueOf(expected.getCause());
                assertTrue("unexpected timeout failure: " + text, text.toLowerCase()
                        .contains("timeout"));
            }
            assertTrue("abandoned task must not encode the packet", f.channel.writes.isEmpty());
            assertFalse("abandoned real id cancellation must be removed",
                    mapField(f.tcp, "cancelledCallbacks").containsKey(abandonedId));
            assertTrue("abandoned id must be marked completed",
                    mapField(f.tcp, "completedCallbacks").containsKey(abandonedId));
            assertTrue("unrelated real pending cancellation must remain",
                    mapField(f.tcp, "cancelledCallbacks").containsKey(realId));

            // Flood abandoned real ids; the genuine pending cancellation must survive.
            for (int i = 0; i < 1200; i++) {
                int id = f.tcp.getNextId();
                f.tcp.failAsyncCallback(id, new IOException("abandoned " + i));
                f.tcp.discardCancelledCallback(id);
            }
            AckAsyncCallback<Object, AckPacket> cb = newCallback();
            f.tcp.addAsyncCallback(-1, realId, cb);
            assertNotNull("real pending cancellation must survive", cb.getAsyncResult());
            assertEquals("real pending cancellation", cb.getAsyncResult().getCause().getMessage());
            assertFalse(mapField(f.tcp, "callbackMap").containsKey(realId));

            release.countDown();
            CountDownLatch idle = new CountDownLatch(1);
            f.scheduler.handle(idle::countDown);
            assertTrue("scheduler must drain", idle.await(3, TimeUnit.SECONDS));
            assertTrue("abandoned task must not write after scheduler resumes",
                    f.channel.writes.isEmpty());
        } finally {
            if (previous == null)
                System.clearProperty(DISPATCH_TIMEOUT_PROPERTY);
            else
                System.setProperty(DISPATCH_TIMEOUT_PROPERTY, previous);
        }
    }
}
