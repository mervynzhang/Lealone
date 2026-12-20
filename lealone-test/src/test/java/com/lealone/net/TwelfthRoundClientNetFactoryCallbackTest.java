/*
 * Twelfth-round audit regression tests: createConnection futures complete once,
 * NioNetClient.connectionEstablished closes a partially set-up connection and
 * fails the callback once when post-setup selection-key work throws, and
 * ClientSessionFactory ignores duplicate createConnection callbacks without
 * leaking a second session/attempt.
 */
package com.lealone.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.ClientScheduler;
import com.lealone.client.session.ClientSessionFactory;
import com.lealone.common.util.CaseInsensitiveMap;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.ConnectionSetting;
import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.async.AsyncHandler;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.async.Future;
import com.lealone.db.scheduler.Scheduler;
import com.lealone.db.session.Session;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.nio.NioEventLoop;
import com.lealone.net.nio.NioNetClient;
import com.lealone.server.protocol.PacketType;

public class TwelfthRoundClientNetFactoryCallbackTest {

    private static final class DummyConnection extends AsyncConnection {
        DummyConnection() {
            super(null, false);
        }

        @Override
        public void handle(NetBuffer buffer, boolean autoRecycle) {
        }
    }

    private static final class DoubleCompleteNetClient extends NetClientBase {
        final AsyncConnection first;
        final AsyncConnection second;

        DoubleCompleteNetClient(AsyncConnection first, AsyncConnection second) {
            this.first = first;
            this.second = second;
        }

        @Override
        protected void createConnectionInternal(Map<String, String> config, NetNode node,
                AsyncConnectionManager connectionManager, AsyncCallback<AsyncConnection> ac,
                Scheduler scheduler) {
            ac.setAsyncResult(first);
            ac.setAsyncResult(second);
            ac.setAsyncResult(new RuntimeException("late failure after success"));
        }
    }

    private static final class FailureThenSuccessNetClient extends NetClientBase {
        final AsyncConnection conn;

        FailureThenSuccessNetClient(AsyncConnection conn) {
            this.conn = conn;
        }

        @Override
        protected void createConnectionInternal(Map<String, String> config, NetNode node,
                AsyncConnectionManager connectionManager, AsyncCallback<AsyncConnection> ac,
                Scheduler scheduler) {
            ac.setAsyncResult(new RuntimeException("first failure"));
            ac.setAsyncResult(conn);
            ac.setAsyncResult(conn);
        }
    }

    @Test(timeout = 10000)
    public void createConnectionFutureCompletesOnceEvenIfInternalCompletesTwice() {
        AsyncConnection first = new DummyConnection();
        AsyncConnection second = new DummyConnection();
        DoubleCompleteNetClient client = new DoubleCompleteNetClient(first, second);
        try {
            Future<AsyncConnection> future = client.createConnection(new HashMap<>(),
                    NetNode.createTCP("127.0.0.1:19302"), null, null);
            AtomicReference<AsyncResult<AsyncConnection>> completed = new AtomicReference<>();
            int[] count = { 0 };
            future.onComplete(ar -> {
                count[0]++;
                completed.set(ar);
            });
            assertEquals("duplicate internal completion must not invoke consumer twice", 1,
                    count[0]);
            assertTrue(completed.get().isSucceeded());
            assertSame(first, completed.get().getResult());
            assertSame(first, future.get(1000));
        } finally {
            client.close();
        }
    }

    @Test(timeout = 10000)
    public void createConnectionFailureWinsAndLaterSuccessIsIgnored() {
        AsyncConnection conn = new DummyConnection();
        FailureThenSuccessNetClient client = new FailureThenSuccessNetClient(conn);
        try {
            Future<AsyncConnection> future = client.createConnection(new HashMap<>(),
                    NetNode.createTCP("127.0.0.1:19302"), null, null);
            int[] count = { 0 };
            AtomicReference<AsyncResult<AsyncConnection>> completed = new AtomicReference<>();
            future.onComplete(ar -> {
                count[0]++;
                completed.set(ar);
            });
            assertEquals("duplicate internal completion must not invoke consumer twice", 1,
                    count[0]);
            assertTrue("first failure must win", completed.get().isFailed());
            Throwable failure = null;
            try {
                future.get(1000);
            } catch (Throwable t) {
                failure = t;
            }
            assertNotNull(failure);
            assertTrue(String.valueOf(failure).contains("first failure")
                    || (failure.getCause() != null
                            && String.valueOf(failure.getCause()).contains("first failure")));
        } finally {
            client.close();
        }
    }

    private static final class CancellingAddConnectionNioNetClient extends NioNetClient {
        final AtomicReference<AsyncConnection> added = new AtomicReference<>();
        final int[] addCalls = { 0 };

        @Override
        public void addConnection(InetSocketAddress inetSocketAddress, AsyncConnection conn) {
            addCalls[0]++;
            added.set(conn);
            // Simulate the channel closing/failing right after the connection was
            // added to the event loop but before selection-key setup finished.
            // The subsequent register() throws ClosedChannelException.
            try {
                conn.getWritableChannel().getSocketChannel().close();
            } catch (Exception ignored) {
            }
        }
    }

    @Test(timeout = 15000)
    public void nioConnectionEstablishedSetupFailureClosesConnectionAndCompletesOnce()
            throws Exception {
        Map<String, String> config = new HashMap<>();
        config.put("scheduler_loop_interval", "10");
        config.put(ConnectionSetting.NET_FACTORY_NAME.name(), "nio");
        ClientScheduler scheduler = new ClientScheduler(0, 1, config);
        CancellingAddConnectionNioNetClient client = new CancellingAddConnectionNioNetClient();
        NioEventLoop eventLoop = (NioEventLoop) scheduler.getNetEventLoop();
        eventLoop.setNetClient(client);
        ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        try {
            Future<AsyncConnection> future = client.createConnection(config,
                    NetNode.createTCP("127.0.0.1:" + server.getLocalPort()), null, scheduler);
            AtomicReference<AsyncResult<AsyncConnection>> completed = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            int[] count = { 0 };
            future.onComplete(ar -> {
                count[0]++;
                completed.set(ar);
                done.countDown();
            });
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (done.getCount() > 0 && System.nanoTime() < deadline) {
                eventLoop.select(5);
                eventLoop.handleSelectedKeys();
                Thread.sleep(2L);
            }
            assertTrue("connection establishment must complete its callback",
                    done.await(1, TimeUnit.SECONDS));
            Thread.sleep(100L);
            assertEquals("setup failure must complete the callback exactly once", 1, count[0]);
            assertTrue("setup failure must fail the future: "
                    + (completed.get().isSucceeded()
                            ? "succeeded with " + completed.get().getResult()
                            : "cause=" + completed.get().getCause()),
                    completed.get().isFailed());
            assertEquals("addConnection should be called once", 1, client.addCalls[0]);
            AsyncConnection conn = client.added.get();
            assertNotNull(conn);
            assertTrue("failed setup must close the connection", conn.isClosed());
            assertTrue("failed setup must close the channel",
                    conn.getWritableChannel().isClosed());
        } finally {
            try {
                client.close();
            } catch (Throwable ignored) {
            }
            try {
                scheduler.stop();
            } catch (Throwable ignored) {
            }
            try {
                server.close();
            } catch (Throwable ignored) {
            }
        }
    }

    // ------------------------------------------------- factory duplicate callback

    private static void appendString(NetBuffer buffer, String value) {
        buffer.appendInt(value.length());
        buffer.appendChars(value);
    }

    private static final class InitRespondingBioChannel implements WritableChannel {
        volatile TcpClientConnection tcp;
        volatile boolean closed;
        final List<byte[]> writes = new CopyOnWriteArrayList<>();
        int pendingInitPacketId = -1;

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19303;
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
            int packetId = pendingInitPacketId;
            if (packetId < 0 || tcp == null || tcp.isClosed())
                return;
            pendingInitPacketId = -1;
            NetBuffer response = new NetBuffer(DataBuffer.createDirect());
            response.appendByte(TransferOutputStream.RESPONSE);
            response.appendInt(packetId);
            response.appendInt(Session.STATUS_OK);
            response.appendInt(Constants.TCP_PROTOCOL_VERSION_CURRENT);
            response.appendByte((byte) 1); // autoCommit
            appendString(response, "");
            appendString(response, "CLIENT_SERVER");
            response.appendByte((byte) 0);
            response.appendInt(0);
            response.flip();
            tcp.handle(response, true);
        }

        @Override
        public void write(WritableBuffer buffer) {
            ByteBuffer bb = buffer.getByteBuffer().duplicate();
            byte[] copy = new byte[bb.remaining()];
            bb.get(copy);
            buffer.recycle();
            writes.add(copy);
            ByteBuffer p = ByteBuffer.wrap(copy);
            p.getInt(); // body length
            p.get(); // direction
            int packetId = p.getInt();
            int type = p.getInt();
            p.getInt(); // session id
            if (type == PacketType.SESSION_INIT.value)
                pendingInitPacketId = packetId;
        }
    }

    private static final class DoubleCallbackFuture implements Future<AsyncConnection> {
        final AsyncConnection conn;
        final boolean successFirst;

        DoubleCallbackFuture(AsyncConnection conn, boolean successFirst) {
            this.conn = conn;
            this.successFirst = successFirst;
        }

        @Override
        public AsyncConnection get() {
            return conn;
        }

        @Override
        public AsyncConnection get(long timeoutMillis) {
            return conn;
        }

        @Override
        public Future<AsyncConnection> onSuccess(AsyncHandler<AsyncConnection> handler) {
            handler.handle(conn);
            return this;
        }

        @Override
        public Future<AsyncConnection> onFailure(AsyncHandler<Throwable> handler) {
            handler.handle(new RuntimeException("synthetic duplicate failure"));
            return this;
        }

        @Override
        public Future<AsyncConnection> onComplete(AsyncResultHandler<AsyncConnection> handler) {
            if (successFirst) {
                handler.handle(new AsyncResult<>(conn));
                handler.handle(new AsyncResult<>(conn));
                handler.handle(new AsyncResult<>(new RuntimeException("late duplicate failure")));
            } else {
                handler.handle(new AsyncResult<>(new RuntimeException("first failure")));
                handler.handle(new AsyncResult<>(conn));
                handler.handle(new AsyncResult<>(conn));
            }
            return this;
        }
    }

    private static NetClient netClientReturning(final Future<AsyncConnection> future) {
        return (NetClient) Proxy.newProxyInstance(
                TwelfthRoundClientNetFactoryCallbackTest.class.getClassLoader(),
                new Class<?>[] { NetClient.class }, (proxy, method, args) -> {
                    switch (method.getName()) {
                    case "createConnection":
                        return future;
                    case "getConnection":
                        return null;
                    case "isClosed":
                        return false;
                    case "toString":
                        return "twelfth-duplicate-net-client";
                    case "hashCode":
                        return System.identityHashCode(proxy);
                    case "equals":
                        return proxy == args[0];
                    default:
                        return defaultValue(method.getReturnType());
                    }
                });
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

    private static TcpClientConnection newBioTcp(InitRespondingBioChannel channel) {
        NetBuffer in = new NetBuffer(DataBuffer.createDirect());
        NetBuffer out = new NetBuffer(DataBuffer.createDirect());
        TcpClientConnection tcp = new TcpClientConnection(channel, null, 4, true, in, out);
        tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19303));
        channel.tcp = tcp;
        return tcp;
    }

    private static AsyncCallback<Session> invokeFactory(TcpClientConnection tcp,
            Future<AsyncConnection> future) throws Exception {
        AsyncCallback<Session> ac = AsyncCallback.createConcurrentCallback();
        Method method = ClientSessionFactory.class.getDeclaredMethod("createClientSession",
                ConnectionInfo.class, AsyncCallback.class, CaseInsensitiveMap.class, NetClient.class,
                String.class);
        method.setAccessible(true);
        ConnectionInfo ci = new ConnectionInfo(
                "jdbc:lealone:tcp://127.0.0.1:19303/lealone?user=root&password=");
        method.invoke(null, ci, ac, new CaseInsensitiveMap<>(), netClientReturning(future),
                "127.0.0.1:19303");
        return ac;
    }

    @Test(timeout = 15000)
    public void factoryIgnoresDuplicateCreateConnectionSuccessCallback() throws Exception {
        InitRespondingBioChannel channel = new InitRespondingBioChannel();
        TcpClientConnection tcp = newBioTcp(channel);
        AsyncCallback<Session> ac = invokeFactory(tcp, new DoubleCallbackFuture(tcp, true));
        Session session = ac.get(2000);
        assertNotNull(session);
        assertEquals("duplicate callback must not create a second session on the tcp connection",
                1, tcp.getSharedSize());
        assertEquals("duplicate callback must not send a second SessionInit/SessionClose", 1,
                channel.writes.size());
        assertTrue("delivered session must stay open", !session.isClosed());
        try {
            session.close();
        } catch (Throwable ignored) {
            // No scheduler is configured in this direct factory test; cleanup still runs.
        }
        assertEquals("closing the delivered session must detach it", 0, tcp.getSharedSize());
    }

    @Test(timeout = 15000)
    public void factoryFailureCallbackWinsAndDoesNotCreateOrphanSession() throws Exception {
        InitRespondingBioChannel channel = new InitRespondingBioChannel();
        TcpClientConnection tcp = newBioTcp(channel);
        AsyncCallback<Session> ac = invokeFactory(tcp, new DoubleCallbackFuture(tcp, false));
        Throwable failure = null;
        try {
            ac.get(2000);
        } catch (Throwable t) {
            failure = t;
        }
        assertNotNull("first failure callback must fail session creation", failure);
        assertEquals("later duplicate success callback must not create a session", 0,
                tcp.getSharedSize());
        assertTrue("later duplicate success callback must not write any packet",
                channel.writes.isEmpty());
    }
}
