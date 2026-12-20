/*
 * Tenth-round audit regression test: ClientSessionAttempt cleanup/handoff must use
 * an atomic ACTIVE->HANDED_OFF vs ACTIVE->CLEANING state transition, and closing an
 * orphan must clear/fail its pending SessionInit callback and resources.
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.session.ClientSession;
import com.lealone.client.session.ClientSessionFactory;
import com.lealone.common.util.CaseInsensitiveMap;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.DataBuffer;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.async.AsyncHandler;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.async.Future;
import com.lealone.db.scheduler.Scheduler;
import com.lealone.db.session.Session;
import com.lealone.net.AsyncConnection;
import com.lealone.net.AsyncConnectionManager;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.NetClient;
import com.lealone.net.NetNode;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.WritableChannel;
import com.lealone.server.protocol.AckAsyncCallback;
import com.lealone.server.protocol.Packet;
import com.lealone.server.protocol.PacketType;

public class TenthRoundClientFactoryCleanupRaceTest {

    private static final String ATTEMPT_CLASS = "com.lealone.client.session.ClientSessionFactory$ClientSessionAttempt";

    private static final class TestChannel implements WritableChannel {
        final boolean bio;
        volatile boolean closed;
        final AtomicInteger writes = new AtomicInteger();

        TestChannel(boolean bio) {
            this.bio = bio;
        }

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19214;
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
            writes.incrementAndGet();
            buffer.recycle();
        }
    }

    private static final class UpdatePacket implements Packet {
        @Override
        public PacketType getType() {
            return PacketType.STATEMENT_UPDATE;
        }

        @Override
        public PacketType getAckType() {
            return PacketType.STATEMENT_UPDATE_ACK;
        }

        @Override
        public void encode(com.lealone.net.NetOutputStream out, int version) {
        }
    }

    private static TcpClientConnection newTcp(TestChannel channel, boolean shared) {
        NetBuffer in = new NetBuffer(DataBuffer.createDirect());
        NetBuffer out = new NetBuffer(DataBuffer.createDirect());
        TcpClientConnection tcp = new TcpClientConnection(channel, null, 4, shared, in, out);
        tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19214));
        return tcp;
    }

    private static ClientSession newSession(TcpClientConnection tcp, int id) throws Exception {
        ConnectionInfo ci = new ConnectionInfo(
                "jdbc:lealone:tcp://127.0.0.1:19214/lealone?user=root&password=");
        Constructor<ClientSession> ctor = ClientSession.class.getDeclaredConstructor(
                TcpClientConnection.class, ConnectionInfo.class, String.class, int.class);
        ctor.setAccessible(true);
        return ctor.newInstance(tcp, ci, "127.0.0.1:19214", id);
    }

    private static Object newAttempt(ClientSession session, TcpClientConnection tcp)
            throws Exception {
        Class<?> cls = Class.forName(ATTEMPT_CLASS);
        Constructor<?> ctor = cls.getDeclaredConstructor();
        ctor.setAccessible(true);
        Object attempt = ctor.newInstance();
        ((AtomicReference<ClientSession>) getField(attempt, "session")).set(session);
        ((AtomicReference<TcpClientConnection>) getField(attempt, "tcpConnection")).set(tcp);
        ((AtomicBoolean) getField(attempt, "tcpRegistered")).set(true);
        return attempt;
    }

    private static Object getField(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    @SuppressWarnings("unchecked")
    private static int tryHandOff(Object attempt) throws Exception {
        Method m = attempt.getClass().getDeclaredMethod("tryHandOff");
        m.setAccessible(true);
        return (Integer) m.invoke(attempt);
    }

    private static void cleanup(Object attempt, Throwable cause) throws Exception {
        Method m = attempt.getClass().getDeclaredMethod("cleanup", Throwable.class);
        m.setAccessible(true);
        try {
            m.invoke(attempt, cause);
        } catch (InvocationTargetException e) {
            throw new RuntimeException(e.getCause());
        }
    }

    @Test(timeout = 20000)
    public void handoffAndCleanupRaceNeverClosesHandedOffSession() throws Exception {
        int handoffWins = 0;
        int cleanupWins = 0;
        for (int i = 0; i < 120; i++) {
            TestChannel channel = new TestChannel(false);
            TcpClientConnection tcp = newTcp(channel, true);
            ClientSession session = newSession(tcp, 100 + i);
            assertTrue(tcp.addSession(100 + i, session));
            Object attempt = newAttempt(session, tcp);
            CyclicBarrier barrier = new CyclicBarrier(2);
            AtomicInteger handoffResult = new AtomicInteger(-1);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread handoff = new Thread(() -> {
                try {
                    barrier.await();
                    handoffResult.set(tryHandOff(attempt));
                } catch (Throwable t) {
                    failure.set(t);
                }
            }, "tenth-round-handoff-" + i);
            Thread cleaner = new Thread(() -> {
                try {
                    barrier.await();
                    cleanup(attempt, new RuntimeException("synthetic concurrent cleanup"));
                } catch (Throwable t) {
                    failure.set(t);
                }
            }, "tenth-round-cleanup-" + i);
            if (i % 2 == 0) {
                cleaner.start();
                handoff.start();
            } else {
                handoff.start();
                cleaner.start();
            }
            handoff.join(3000);
            cleaner.join(3000);
            assertFalse(handoff.isAlive());
            assertFalse(cleaner.isAlive());
            if (failure.get() != null)
                fail("race thread failed: " + failure.get());
            int state = ((AtomicInteger) getField(attempt, "state")).get();
            if (handoffResult.get() == 0) {
                handoffWins++;
                assertEquals("handoff must leave the session open", false, session.isClosed());
                assertEquals("handoff must not detach the tcp session", 1, tcp.getSharedSize());
                assertEquals(1, state);
                assertTrue("cleanup after handoff must be a no-op", channel.writes.get() == 0);
            } else {
                cleanupWins++;
                assertEquals("cleanup winner must make handoff fail with CLEANING", 2,
                        handoffResult.get());
                assertTrue("cleanup winner must close the orphan", session.isClosed());
                assertEquals("cleanup winner must detach the tcp session", 0, tcp.getSharedSize());
                assertEquals(2, state);
            }
        }
        assertTrue("race should exercise both outcomes at least once: handoff=" + handoffWins
                + ", cleanup=" + cleanupWins, handoffWins > 0 || cleanupWins > 0);
        assertTrue("race should exercise both outcomes: handoff=" + handoffWins + ", cleanup="
                + cleanupWins, handoffWins > 0 && cleanupWins > 0);
    }

    @Test(timeout = 10000)
    public void cleanupFailsAndRemovesPendingSessionInitCallback() throws Exception {
        TestChannel channel = new TestChannel(false);
        TcpClientConnection tcp = newTcp(channel, true);
        ClientSession session = newSession(tcp, 201);
        assertTrue(tcp.addSession(201, session));
        Object attempt = newAttempt(session, tcp);

        AtomicInteger completions = new AtomicInteger();
        AtomicReference<AsyncResult<Object>> resultRef = new AtomicReference<>();
        @SuppressWarnings("unchecked")
        AckAsyncCallback<Object, com.lealone.server.protocol.AckPacket> cb = new AckAsyncCallback<>(
                new UpdatePacket(), null, session);
        cb.onComplete(ar -> {
            completions.incrementAndGet();
            resultRef.set(ar);
        });
        int packetId = 501;
        tcp.addAsyncCallback(packetId, cb);
        ((AtomicInteger) getField(attempt, "initPacketId")).set(packetId);
        Field initFuture = attempt.getClass().getDeclaredField("initFuture");
        initFuture.setAccessible(true);
        ((AtomicReference<Future<Session>>) initFuture.get(attempt)).set((Future) cb);

        Throwable cause = new RuntimeException("synthetic orphan cleanup");
        cleanup(attempt, cause);
        cleanup(attempt, new RuntimeException("duplicate cleanup must be a no-op"));

        assertTrue("orphan must be detached from shared tcp", session.isClosed());
        assertEquals(0, tcp.getSharedSize());
        assertFalse("shared tcp connection must remain open", tcp.isClosed());
        @SuppressWarnings("unchecked")
        Map<Integer, AckAsyncCallback<?, ?>> callbackMap = (Map<Integer, AckAsyncCallback<?, ?>>) getField(
                tcp, "callbackMap");
        assertFalse("pending SessionInit callback must be removed from callbackMap",
                callbackMap.containsKey(packetId));
        assertEquals("pending callback must be failed exactly once", 1, completions.get());
        assertNotNull(resultRef.get());
        assertTrue(resultRef.get().isFailed());
        assertEquals(cause, resultRef.get().getCause());
    }

    @Test(timeout = 10000)
    public void createClientSessionOnCompleteThrowFailsPendingInitCallbackAndDetachesOrphan()
            throws Exception {
        TestChannel channel = new TestChannel(true);
        TcpClientConnection tcp = newTcp(channel, true);
        AsyncCallback<Session> ac = AsyncCallback.createConcurrentCallback();
        NetClient netClient = new ThrowingOnCompleteNetClient(tcp);
        Method method = ClientSessionFactory.class.getDeclaredMethod("createClientSession",
                ConnectionInfo.class, AsyncCallback.class, CaseInsensitiveMap.class, NetClient.class,
                String.class);
        method.setAccessible(true);
        ConnectionInfo ci = new ConnectionInfo(
                "jdbc:lealone:tcp://127.0.0.1:19214/lealone?user=root&password=");
        long start = System.nanoTime();
        method.invoke(null, ci, ac, new CaseInsensitiveMap<>(), netClient, "127.0.0.1:19214");
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertTrue(elapsedMs < 2000);
        AsyncResult<Session> ar = ac.getAsyncResult();
        assertNotNull("callback must complete", ar);
        assertTrue("callback must fail", ar.isFailed());
        assertEquals("orphan session must be detached", 0, tcp.getSharedSize());
        assertFalse("shared tcp connection must stay open", tcp.isClosed());
        assertEquals("SessionInit and compensating SessionClose writes must have been flushed", 2,
                channel.writes.get());
        @SuppressWarnings("unchecked")
        Map<Integer, AckAsyncCallback<?, ?>> callbackMap = (Map<Integer, AckAsyncCallback<?, ?>>) getField(
                tcp, "callbackMap");
        assertTrue("orphan cleanup must not leave pending SessionInit callback in callbackMap: "
                + callbackMap.keySet(), callbackMap.isEmpty());
    }

    private static final class ThrowingOnCompleteFuture implements Future<AsyncConnection> {
        final AsyncConnection connection;

        ThrowingOnCompleteFuture(AsyncConnection connection) {
            this.connection = connection;
        }

        @Override
        public AsyncConnection get() {
            return connection;
        }

        @Override
        public AsyncConnection get(long timeoutMillis) {
            return connection;
        }

        @Override
        public Future<AsyncConnection> onSuccess(AsyncHandler<AsyncConnection> handler) {
            return this;
        }

        @Override
        public Future<AsyncConnection> onFailure(AsyncHandler<Throwable> handler) {
            return this;
        }

        @Override
        public Future<AsyncConnection> onComplete(AsyncResultHandler<AsyncConnection> handler) {
            handler.handle(new AsyncResult<>(connection));
            throw new RuntimeException("synthetic onComplete failure");
        }
    }

    private static final class ThrowingOnCompleteNetClient implements NetClient {
        final AsyncConnection connection;

        ThrowingOnCompleteNetClient(AsyncConnection connection) {
            this.connection = connection;
        }

        @Override
        public Future<AsyncConnection> createConnection(Map<String, String> config, NetNode node,
                AsyncConnectionManager connectionManager, Scheduler scheduler) {
            return new ThrowingOnCompleteFuture(connection);
        }

        @Override
        public AsyncConnection getConnection(InetSocketAddress inetSocketAddress) {
            return null;
        }

        @Override
        public void addConnection(InetSocketAddress inetSocketAddress, AsyncConnection conn) {
        }

        @Override
        public void removeConnection(AsyncConnection conn) {
        }

        @Override
        public void removeConnection(InetSocketAddress inetSocketAddress) {
        }

        @Override
        public void close() {
        }

        @Override
        public boolean isClosed() {
            return false;
        }

        @Override
        public void checkTimeout(long currentTime) {
        }
    }
}
