/*
 * Fourteenth-round regression tests for NioEventLoop invalid SelectionKey /
 * closed-channel cleanup: queued buffers must be recycled, the connection must
 * be notified/closed (failing pending callbacks and cleaning the pool), and no
 * closed-channel TcpClientConnection may remain behind.
 */
package com.lealone.net;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.util.HashMap;
import java.util.Map;

import org.junit.Test;

import com.lealone.client.ClientScheduler;
import com.lealone.db.Constants;
import com.lealone.db.session.Session;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.nio.NioEventLoop;
import com.lealone.net.nio.NioWritableChannel;
import com.lealone.server.protocol.AckAsyncCallback;
import com.lealone.server.protocol.AckPacket;
import com.lealone.server.protocol.statement.StatementUpdate;

public class FourteenthRoundClientNioInvalidKeyTest {

    private static final class Fixture implements AutoCloseable {
        final ClientScheduler scheduler;
        final Thread schedulerThread;
        final NioEventLoop eventLoop;
        final ServerSocket server;
        final Socket peer;
        final SocketChannel clientChannel;
        final NioWritableChannel channel;
        final TcpClientConnection tcp;

        Fixture() throws Exception {
            Map<String, String> config = new HashMap<>();
            config.put("scheduler_loop_interval", "10");
            scheduler = new ClientScheduler(0, 1, config);
            schedulerThread = scheduler.getThread();
            schedulerThread.setDaemon(true);
            eventLoop = (NioEventLoop) scheduler.getNetEventLoop();
            server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
            clientChannel = SocketChannel.open(server.getLocalSocketAddress());
            peer = server.accept();
            clientChannel.configureBlocking(false);
            clientChannel.socket().setTcpNoDelay(true);
            peer.setTcpNoDelay(true);
            channel = new NioWritableChannel(scheduler, clientChannel);
            tcp = new TcpClientConnection(channel, null, 4, true, scheduler.getInputBuffer(),
                    scheduler.getOutputBuffer());
            tcp.setInetSocketAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(),
                    server.getLocalPort()));
            channel.setAsyncConnection(tcp);
            channel.setInputBuffer(scheduler.getInputBuffer());
            eventLoop.register(tcp);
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
            try {
                peer.close();
            } catch (Throwable ignored) {
            }
            try {
                clientChannel.close();
            } catch (Throwable ignored) {
            }
            try {
                server.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static Session fakeSession() {
        return (Session) Proxy.newProxyInstance(Session.class.getClassLoader(),
                new Class<?>[] { Session.class }, (proxy, method, args) -> {
                    switch (method.getName()) {
                    case "getNetworkTimeout":
                        return 0;
                    case "getProtocolVersion":
                        return Constants.TCP_PROTOCOL_VERSION_CURRENT;
                    case "getId":
                        return 1;
                    case "isClosed":
                        return false;
                    case "isAutoCommit":
                        return true;
                    case "toString":
                        return "fourteenth-fake-session";
                    default:
                        Class<?> rt = method.getReturnType();
                        if (!rt.isPrimitive())
                            return null;
                        if (rt == boolean.class)
                            return false;
                        if (rt == int.class)
                            return 0;
                        if (rt == long.class)
                            return 0L;
                        if (rt == short.class)
                            return (short) 0;
                        if (rt == byte.class)
                            return (byte) 0;
                        if (rt == char.class)
                            return (char) 0;
                        if (rt == float.class)
                            return 0f;
                        if (rt == double.class)
                            return 0d;
                        return null;
                    }
                });
    }

    @SuppressWarnings("unchecked")
    private static Map<Object, Object> channels(NioEventLoop loop) throws Exception {
        Field field = NioEventLoop.class.getDeclaredField("channels");
        field.setAccessible(true);
        return (Map<Object, Object>) field.get(loop);
    }

    private static AckAsyncCallback<Object, AckPacket> pendingCallback() {
        return new AckAsyncCallback<>(new StatementUpdate("UPDATE T SET X=1"), null,
                fakeSession());
    }

    private static WritableBuffer localBuffer(int size) {
        NetBuffer nb = new NetBuffer(com.lealone.db.DataBuffer.createDirect());
        nb.appendBytes(new byte[size], 0, size);
        return nb.createWritableBuffer(0, size);
    }

    private static WritableBuffer sharedOutputBuffer(ClientScheduler scheduler, int size) {
        NetBuffer out = scheduler.getOutputBuffer();
        out.appendBytes(new byte[size], 0, size);
        return out.createWritableBuffer(0, size);
    }

    private static void assertChannelFullyCleaned(Fixture f) throws Exception {
        assertTrue("channel must be closed", f.channel.isClosed());
        assertTrue("TcpClientConnection with closed channel must be closed", f.tcp.isClosed());
        assertFalse("event loop must remove failed channel",
                channels(f.eventLoop).containsKey(f.channel));
        assertNotNull(f.channel.getBuffers());
        assertTrue("queued buffers must be recycled", f.channel.getBuffers().isEmpty());
    }

    @Test(timeout = 15000)
    public void invalidKeyDuringImmediateWriteCleansConnectionAndCallback() throws Exception {
        try (Fixture f = new Fixture()) {
            int packetId = f.tcp.getNextId();
            AckAsyncCallback<Object, AckPacket> cb = pendingCallback();
            f.tcp.addAsyncCallback(packetId, cb);
            assertNull(cb.getAsyncResult());
            SelectionKey key = f.channel.getSelectionKey();
            assertNotNull("channel must be registered", key);
            key.cancel();
            assertFalse(key.isValid());

            WritableBuffer buffer = localBuffer(64);
            f.eventLoop.write(f.channel, buffer);

            assertChannelFullyCleaned(f);
            assertNotNull("pending callback must be failed", cb.getAsyncResult());
            assertTrue("pending callback must fail", cb.getAsyncResult().isFailed());
        }
    }

    @Test(timeout = 15000)
    public void invalidKeyDuringBatchWriteRecyclesBuffersAndCleansConnection() throws Exception {
        try (Fixture f = new Fixture()) {
            int packetId = f.tcp.getNextId();
            AckAsyncCallback<Object, AckPacket> cb = pendingCallback();
            f.tcp.addAsyncCallback(packetId, cb);
            WritableBuffer buffer = sharedOutputBuffer(f.scheduler, 64);
            f.channel.addBuffer(buffer);
            assertTrue(f.channel.getBuffers().size() == 1);
            assertTrue(f.scheduler.getOutputBuffer().getPacketCount() > 0);

            SelectionKey key = f.channel.getSelectionKey();
            assertNotNull(key);
            key.cancel();
            assertFalse(key.isValid());

            f.eventLoop.write();

            assertChannelFullyCleaned(f);
            assertTrue("queued shared output buffer must be recycled",
                    f.scheduler.getOutputBuffer().getPacketCount() == 0);
            assertNotNull(cb.getAsyncResult());
            assertTrue(cb.getAsyncResult().isFailed());
        }
    }

    @Test(timeout = 15000)
    public void closedChannelDuringBatchWriteDoesNotLeaveOpenConnection() throws Exception {
        try (Fixture f = new Fixture()) {
            int packetId = f.tcp.getNextId();
            AckAsyncCallback<Object, AckPacket> cb = pendingCallback();
            f.tcp.addAsyncCallback(packetId, cb);
            WritableBuffer buffer = sharedOutputBuffer(f.scheduler, 64);
            f.channel.addBuffer(buffer);
            // Close the channel without the event-loop dispatch path succeeding
            // (scheduler is not started, so NioWritableChannel falls back to
            // closing only the socket).
            f.channel.close();
            assertTrue(f.channel.isClosed());
            assertTrue("closed channel may still be tracked until event loop sees it",
                    channels(f.eventLoop).containsKey(f.channel));

            f.eventLoop.write();

            assertChannelFullyCleaned(f);
            assertTrue(f.scheduler.getOutputBuffer().getPacketCount() == 0);
            assertNotNull(cb.getAsyncResult());
            assertTrue(cb.getAsyncResult().isFailed());
        }
    }

    @Test(timeout = 15000)
    public void invalidKeyWithoutCallbackRecordsPendingException() throws Exception {
        try (Fixture f = new Fixture()) {
            SelectionKey key = f.channel.getSelectionKey();
            assertNotNull(key);
            key.cancel();
            assertFalse(key.isValid());
            f.eventLoop.write(f.channel, localBuffer(64));
            assertChannelFullyCleaned(f);
            assertNotNull("write/key failure must be recorded when no callback consumes it",
                    f.tcp.getPendingException());
        }
    }
}
