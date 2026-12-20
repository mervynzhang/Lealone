/*
 * Eighth-round audit regression test: ClientSessionFactory must clean up orphan
 * sessions and always complete the callback when tcp connection closes during
 * scheduler registration or the scheduler registration itself fails.
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.Test;

import com.lealone.client.session.ClientSessionFactory;
import com.lealone.common.util.CaseInsensitiveMap;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.DataBuffer;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.async.AsyncResult;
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

public class EighthRoundClientNetFactoryTest {

    private static final class TestChannel implements WritableChannel {
        volatile boolean closed;

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19210;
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
            return true;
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
            buffer.recycle();
        }
    }

    private static final class CloseAfterAddConnection extends TcpClientConnection {
        CloseAfterAddConnection(WritableChannel channel, int maxSharedSize, boolean shared,
                NetBuffer in, NetBuffer out) {
            super(channel, null, maxSharedSize, shared, in, out);
        }

        @Override
        public boolean addSession(int sessionId, Session session) {
            boolean added = super.addSession(sessionId, session);
            if (added) {
                // Simulate the tcp connection closing immediately after the factory
                // added the session but before the factory could register it with
                // the scheduler (the old ordering bug).
                close();
            }
            return added;
        }
    }

    private static final class FakeNetClient implements NetClient {
        final AsyncConnection connection;

        FakeNetClient(AsyncConnection connection) {
            this.connection = connection;
        }

        @Override
        public Future<AsyncConnection> createConnection(Map<String, String> config, NetNode node,
                AsyncConnectionManager connectionManager, Scheduler scheduler) {
            return Future.succeededFuture(connection);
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

    private static Scheduler fakeScheduler(final List<Session> added, final List<Session> active,
            final boolean throwOnAdd, final List<Session> removed) {
        return (Scheduler) Proxy.newProxyInstance(
                EighthRoundClientNetFactoryTest.class.getClassLoader(),
                new Class<?>[] { Scheduler.class }, (proxy, method, args) -> {
                    String name = method.getName();
                    if ("addSession".equals(name)) {
                        if (throwOnAdd)
                            throw new RuntimeException("scheduler registration failed");
                        Session s = (Session) args[0];
                        added.add(s);
                        active.add(s);
                        return null;
                    }
                    if ("removeSession".equals(name)) {
                        removed.add((Session) args[0]);
                        active.remove(args[0]);
                        return null;
                    }
                    if ("toString".equals(name))
                        return "EighthRoundFakeScheduler";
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
                });
    }

    private static AsyncResult<Session> invokeFactory(ConnectionInfo ci, TcpClientConnection tcp)
            throws Exception {
        FakeNetClient netClient = new FakeNetClient(tcp);
        AsyncCallback<Session> ac = AsyncCallback.createConcurrentCallback();
        Method method = ClientSessionFactory.class.getDeclaredMethod("createClientSession",
                ConnectionInfo.class, AsyncCallback.class, CaseInsensitiveMap.class, NetClient.class,
                String.class);
        method.setAccessible(true);
        method.invoke(null, ci, ac, new CaseInsensitiveMap<>(), netClient, "127.0.0.1:19210");
        return ac.getAsyncResult();
    }

    @Test(timeout = 10000)
    public void factoryDoesNotLeaveClosedOrphanInSchedulerWhenTcpClosesDuringRegistration()
            throws Exception {
        List<Session> added = new CopyOnWriteArrayList<>();
        List<Session> active = new CopyOnWriteArrayList<>();
        List<Session> removed = new CopyOnWriteArrayList<>();
        Scheduler scheduler = fakeScheduler(added, active, false, removed);
        ConnectionInfo ci = new ConnectionInfo(
                "jdbc:lealone:tcp://" + InetAddress.getLoopbackAddress().getHostAddress()
                        + ":19210/lealone?user=root&password=");
        ci.setScheduler(scheduler);
        TestChannel channel = new TestChannel();
        NetBuffer in = new NetBuffer(DataBuffer.createDirect());
        NetBuffer out = new NetBuffer(DataBuffer.createDirect());
        CloseAfterAddConnection tcp = new CloseAfterAddConnection(channel, 4, true, in, out);
        tcp.setInetSocketAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(), 19210));

        AsyncResult<Session> ar = invokeFactory(ci, tcp);
        assertNotNull("factory must always complete the callback", ar);
        assertTrue("factory must report the closed connection", ar.isFailed());
        assertEquals("session should have been registered before tcp attach", 1, added.size());
        assertTrue("closed orphan left in scheduler: " + active, active.isEmpty());
        assertEquals("closed orphan left on tcp connection", 0, tcp.getSharedSize());
        assertTrue(tcp.isClosed());
    }

    @Test(timeout = 10000)
    public void factoryCleansOrphanAndCompletesCallbackWhenSchedulerRegistrationThrows()
            throws Exception {
        List<Session> added = new CopyOnWriteArrayList<>();
        List<Session> active = new CopyOnWriteArrayList<>();
        List<Session> removed = new CopyOnWriteArrayList<>();
        Scheduler scheduler = fakeScheduler(added, active, true, removed);
        ConnectionInfo ci = new ConnectionInfo(
                "jdbc:lealone:tcp://" + InetAddress.getLoopbackAddress().getHostAddress()
                        + ":19210/lealone?user=root&password=");
        ci.setScheduler(scheduler);
        TestChannel channel = new TestChannel();
        NetBuffer in = new NetBuffer(DataBuffer.createDirect());
        NetBuffer out = new NetBuffer(DataBuffer.createDirect());
        TcpClientConnection tcp = new TcpClientConnection(channel, null, 4, true, in, out);
        tcp.setInetSocketAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(), 19210));

        AsyncResult<Session> ar = invokeFactory(ci, tcp);
        assertNotNull("factory must always complete the callback", ar);
        assertTrue("factory must report scheduler registration failure", ar.isFailed());
        assertTrue(added.isEmpty());
        assertTrue(active.isEmpty());
        assertEquals("orphan cleanup should detach from scheduler", 1, removed.size());
        assertEquals("orphan must not be attached to tcp connection", 0, tcp.getSharedSize());
        assertFalse("shared tcp connection must stay open when only orphan cleanup runs",
                tcp.isClosed());
        assertFalse(channel.closed);
    }
}
