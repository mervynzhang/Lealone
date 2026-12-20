/*
 * Ninth-round audit regression test: ClientSessionFactory synchronous exceptions in
 * createClientSession/createSession scheduler lambda/createSessionRandom must always
 * complete the callback (and clean up any orphan session) without throwing or hanging.
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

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
import com.lealone.net.NetEventLoop;
import com.lealone.net.NetNode;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.WritableChannel;

public class NinthRoundClientNetFactoryTest {

    private static final class TestChannel implements WritableChannel {
        volatile boolean closed;

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19211;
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

    private static class FakeNetClient implements NetClient {
        final AsyncConnection connection;
        final RuntimeException createFailure;
        final AtomicInteger createCount = new AtomicInteger();

        FakeNetClient(AsyncConnection connection, RuntimeException createFailure) {
            this.connection = connection;
            this.createFailure = createFailure;
        }

        @Override
        public Future<AsyncConnection> createConnection(Map<String, String> config, NetNode node,
                AsyncConnectionManager connectionManager, Scheduler scheduler) {
            createCount.incrementAndGet();
            if (createFailure != null)
                throw createFailure;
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

    private static final class ThrowingOnCompleteNetClient extends FakeNetClient {
        ThrowingOnCompleteNetClient(AsyncConnection connection) {
            super(connection, null);
        }

        @Override
        public Future<AsyncConnection> createConnection(Map<String, String> config, NetNode node,
                AsyncConnectionManager connectionManager, Scheduler scheduler) {
            createCount.incrementAndGet();
            return new ThrowingOnCompleteFuture(connection);
        }
    }

    private static NetEventLoop fakeEventLoop(final NetClient netClient) {
        return (NetEventLoop) Proxy.newProxyInstance(
                NinthRoundClientNetFactoryTest.class.getClassLoader(),
                new Class<?>[] { NetEventLoop.class }, (proxy, method, args) -> {
                    if ("getNetClient".equals(method.getName()))
                        return netClient;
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

    private static Scheduler fakeScheduler(final NetClient netClient, final boolean runTasks,
            final boolean throwOnHandle) {
        return (Scheduler) Proxy.newProxyInstance(
                NinthRoundClientNetFactoryTest.class.getClassLoader(),
                new Class<?>[] { Scheduler.class }, (proxy, method, args) -> {
                    String name = method.getName();
                    if ("handle".equals(name)) {
                        if (throwOnHandle)
                            throw new RuntimeException("synthetic scheduler handle failure");
                        if (runTasks)
                            ((Runnable) args[0]).run();
                        return null;
                    }
                    if ("getNetEventLoop".equals(name))
                        return fakeEventLoop(netClient);
                    if ("toString".equals(name))
                        return "NinthRoundFakeScheduler";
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

    private static ConnectionInfo newConnectionInfo() {
        return new ConnectionInfo("jdbc:lealone:tcp://" + InetAddress.getLoopbackAddress().getHostAddress()
                + ":19211/lealone?user=root&password=");
    }

    private static TcpClientConnection newTcpConnection(TestChannel channel, boolean shared) {
        NetBuffer in = new NetBuffer(DataBuffer.createDirect());
        NetBuffer out = new NetBuffer(DataBuffer.createDirect());
        TcpClientConnection tcp = new TcpClientConnection(channel, null, 4, shared, in, out);
        tcp.setInetSocketAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(), 19211));
        return tcp;
    }

    private static void invokeCreateClientSession(ConnectionInfo ci, AsyncCallback<Session> ac,
            NetClient netClient, String server) throws Exception {
        Method method = ClientSessionFactory.class.getDeclaredMethod("createClientSession",
                ConnectionInfo.class, AsyncCallback.class, CaseInsensitiveMap.class, NetClient.class,
                String.class);
        method.setAccessible(true);
        try {
            method.invoke(null, ci, ac, new CaseInsensitiveMap<>(), netClient, server);
        } catch (InvocationTargetException e) {
            fail("createClientSession must not throw synchronously: " + e.getCause());
        }
    }

    @Test(timeout = 10000)
    public void createClientSessionMalformedServerFailsCallbackWithoutThrowing()
            throws Exception {
        ConnectionInfo ci = newConnectionInfo();
        AsyncCallback<Session> ac = AsyncCallback.createConcurrentCallback();
        FakeNetClient netClient = new FakeNetClient(null, null);
        long start = System.nanoTime();
        invokeCreateClientSession(ci, ac, netClient, "127.0.0.1:not-a-port");
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        AsyncResult<Session> ar = ac.getAsyncResult();
        assertNotNull("malformed server must complete the callback", ar);
        assertTrue("malformed server must fail the callback", ar.isFailed());
        assertEquals("createConnection must not run for a malformed server", 0,
                netClient.createCount.get());
        assertTrue("callback must complete without waiting, elapsed=" + elapsedMs,
                elapsedMs < 2000);
    }

    @Test(timeout = 10000)
    public void createClientSessionConnectionSyncThrowFailsCallbackWithoutThrowing()
            throws Exception {
        ConnectionInfo ci = newConnectionInfo();
        AsyncCallback<Session> ac = AsyncCallback.createConcurrentCallback();
        FakeNetClient netClient = new FakeNetClient(null,
                new RuntimeException("synthetic createConnection failure"));
        long start = System.nanoTime();
        invokeCreateClientSession(ci, ac, netClient, "127.0.0.1:19211");
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        AsyncResult<Session> ar = ac.getAsyncResult();
        assertNotNull("createConnection sync throw must complete the callback", ar);
        assertTrue("createConnection sync throw must fail the callback", ar.isFailed());
        assertEquals(1, netClient.createCount.get());
        assertTrue("callback must complete without waiting, elapsed=" + elapsedMs,
                elapsedMs < 2000);
    }

    @Test(timeout = 10000)
    public void createClientSessionOnCompleteThrowCleansOrphanAndFailsCallback()
            throws Exception {
        ConnectionInfo ci = newConnectionInfo();
        TestChannel channel = new TestChannel();
        TcpClientConnection tcp = newTcpConnection(channel, true);
        AsyncCallback<Session> ac = AsyncCallback.createConcurrentCallback();
        ThrowingOnCompleteNetClient netClient = new ThrowingOnCompleteNetClient(tcp);
        long start = System.nanoTime();
        invokeCreateClientSession(ci, ac, netClient, "127.0.0.1:19211");
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        AsyncResult<Session> ar = ac.getAsyncResult();
        assertNotNull("onComplete throw must complete the callback", ar);
        assertTrue("onComplete throw must fail the callback", ar.isFailed());
        assertEquals("orphan session must be detached from tcp connection", 0,
                tcp.getSharedSize());
        assertFalse("shared tcp connection must stay open", tcp.isClosed());
        assertTrue("callback must complete without waiting, elapsed=" + elapsedMs,
                elapsedMs < 2000);
    }

    @Test(timeout = 10000)
    public void createSessionSchedulerLambdaSyncThrowCompletesCallback() throws Exception {
        FakeNetClient netClient = new FakeNetClient(null, null);
        Scheduler scheduler = fakeScheduler(netClient, true, false);
        ConnectionInfo throwingCi = new ConnectionInfo(
                "jdbc:lealone:tcp://" + InetAddress.getLoopbackAddress().getHostAddress()
                        + ":19211/lealone?user=root&password=") {
            @Override
            public String getServers() {
                throw new RuntimeException("synthetic getServers failure");
            }
        };
        throwingCi.setScheduler(scheduler);
        long start = System.nanoTime();
        Future<Session> future = ClientSessionFactory.getInstance().createSession(throwingCi, true);
        Throwable failure = null;
        try {
            future.get(2000);
        } catch (Throwable t) {
            failure = t;
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertNotNull("scheduler lambda sync exception must complete the callback", failure);
        assertNotNull("future must have a failed result instead of timing out",
                ((AsyncCallback<?>) future).getAsyncResult());
        assertTrue("callback must fail without latch timeout, elapsed=" + elapsedMs,
                elapsedMs < 2000);
    }

    @Test(timeout = 10000)
    public void createSessionSchedulerHandleSyncThrowCompletesCallback() throws Exception {
        FakeNetClient netClient = new FakeNetClient(null, null);
        Scheduler scheduler = fakeScheduler(netClient, false, true);
        ConnectionInfo ci = newConnectionInfo();
        ci.setScheduler(scheduler);
        long start = System.nanoTime();
        Future<Session> future;
        try {
            future = ClientSessionFactory.getInstance().createSession(ci, true);
        } catch (Throwable t) {
            fail("createSession must not throw when scheduler.handle throws: " + t);
            return;
        }
        Throwable failure = null;
        try {
            future.get(2000);
        } catch (Throwable t) {
            failure = t;
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertNotNull("scheduler handle sync exception must complete the callback", failure);
        assertNotNull(((AsyncCallback<?>) future).getAsyncResult());
        assertTrue("callback must fail without latch timeout, elapsed=" + elapsedMs,
                elapsedMs < 2000);
    }

    @Test(timeout = 10000)
    public void createSessionRandomSyncExceptionIsForwardedAndTriesAllServers()
            throws Exception {
        ConnectionInfo ci = newConnectionInfo();
        AsyncCallback<Session> ac = AsyncCallback.createConcurrentCallback();
        FakeNetClient netClient = new FakeNetClient(null,
                new RuntimeException("synthetic random createConnection failure"));
        Method method = ClientSessionFactory.class.getDeclaredMethod("createSessionRandom",
                ConnectionInfo.class, AsyncCallback.class, CaseInsensitiveMap.class, NetClient.class,
                String[].class, Random.class);
        method.setAccessible(true);
        String[] servers = new String[] { "127.0.0.1:19211", "127.0.0.1:19212" };
        long start = System.nanoTime();
        try {
            method.invoke(null, ci, ac, new CaseInsensitiveMap<>(), netClient, servers,
                    new Random(1L));
        } catch (InvocationTargetException e) {
            fail("createSessionRandom must not throw synchronously: " + e.getCause());
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        AsyncResult<Session> ar = ac.getAsyncResult();
        assertNotNull("random factory sync exceptions must complete the callback", ar);
        assertTrue("random factory sync exceptions must fail the callback", ar.isFailed());
        assertEquals("all candidate servers must be attempted", 2, netClient.createCount.get());
        assertTrue("callback must complete without waiting, elapsed=" + elapsedMs,
                elapsedMs < 2000);
    }
}
