/*
 * Eighth-round audit regression test: TcpClientConnection callback locking,
 * timeout/response/close/fail races and real loopback TCP dispatch.
 */
package com.lealone.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.DataOutputStream;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.SocketChannel;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.session.Session;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.nio.NioWritableChannel;
import com.lealone.server.protocol.AckAsyncCallback;
import com.lealone.server.protocol.Packet;
import com.lealone.server.protocol.PacketType;
import com.lealone.server.protocol.statement.StatementUpdateAck;

public class EighthRoundClientNetCallbackTest {

    private static final class TestChannel implements WritableChannel {
        final boolean bio;
        volatile boolean closed;

        TestChannel(boolean bio) {
            this.bio = bio;
        }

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
        public void encode(NetOutputStream out, int version) {
        }
    }

    private static Session fakeSession(final int networkTimeout) {
        return (Session) Proxy.newProxyInstance(
                EighthRoundClientNetCallbackTest.class.getClassLoader(),
                new Class<?>[] { Session.class }, (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getNetworkTimeout".equals(name))
                        return networkTimeout;
                    if ("getProtocolVersion".equals(name))
                        return Constants.TCP_PROTOCOL_VERSION_CURRENT;
                    if ("getId".equals(name))
                        return 1;
                    if ("isClosed".equals(name))
                        return false;
                    if ("checkClosed".equals(name))
                        return null;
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

    private static TcpClientConnection newConnection(WritableChannel channel, boolean shared) {
        NetBuffer in = new NetBuffer(DataBuffer.createDirect());
        NetBuffer out = new NetBuffer(DataBuffer.createDirect());
        TcpClientConnection conn = new TcpClientConnection(channel, null, 4, shared, in, out);
        conn.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19210));
        return conn;
    }

    private static NetBuffer responseBuffer(int packetId, int status, int updateCount) {
        NetBuffer buffer = new NetBuffer(DataBuffer.createDirect());
        buffer.appendByte(TransferOutputStream.RESPONSE);
        buffer.appendInt(packetId);
        buffer.appendInt(status);
        buffer.appendInt(updateCount);
        buffer.flip();
        return buffer;
    }

    @Test(timeout = 10000)
    public void responseHandlerRunsOutsideCallbackLock() throws Exception {
        TcpClientConnection conn = newConnection(new TestChannel(false), true);
        AtomicBoolean closerFinished = new AtomicBoolean();
        AtomicInteger completions = new AtomicInteger();
        AtomicReference<Thread> closerRef = new AtomicReference<>();
        AckAsyncCallback<Integer, StatementUpdateAck> cb = new AckAsyncCallback<>(
                new UpdatePacket(), ack -> ack.updateCount, fakeSession(5000));
        cb.onComplete(ar -> {
            Thread closer = new Thread(conn::close, "eighth-round-close-during-response");
            closer.setDaemon(true);
            closerRef.set(closer);
            closer.start();
            try {
                closer.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            closerFinished.set(!closer.isAlive());
            completions.incrementAndGet();
        });
        conn.addAsyncCallback(1, cb);
        conn.handle(responseBuffer(1, Session.STATUS_OK, 7), false);
        Thread closer = closerRef.get();
        if (closer != null)
            closer.join(2000);
        assertTrue("response handler must not run while holding callbackLock", closerFinished.get());
        assertEquals(1, completions.get());
        assertTrue(conn.isClosed());
    }

    @Test(timeout = 10000)
    public void timeoutHandlerRunsOutsideCallbackLock() throws Exception {
        TcpClientConnection conn = newConnection(new TestChannel(false), true);
        AtomicBoolean closerFinished = new AtomicBoolean();
        AtomicInteger completions = new AtomicInteger();
        AtomicReference<Thread> closerRef = new AtomicReference<>();
        AckAsyncCallback<Integer, StatementUpdateAck> cb = new AckAsyncCallback<>(
                new UpdatePacket(), ack -> ack.updateCount, fakeSession(5000));
        cb.onComplete(ar -> {
            Thread closer = new Thread(conn::close, "eighth-round-close-during-timeout");
            closer.setDaemon(true);
            closerRef.set(closer);
            closer.start();
            try {
                closer.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            closerFinished.set(!closer.isAlive());
            completions.incrementAndGet();
        });
        conn.addAsyncCallback(2, cb);
        conn.checkTimeout(System.currentTimeMillis() + 6000);
        Thread closer = closerRef.get();
        if (closer != null)
            closer.join(2000);
        assertTrue("timeout handler must not run while holding callbackLock",
                closerFinished.get());
        assertEquals(1, completions.get());
        assertNotNull(cb.getAsyncResult());
        assertTrue(cb.getAsyncResult().isFailed());
        conn.close();
    }

    @Test(timeout = 30000)
    public void timeoutResponseCloseFailRaceCompletesExactlyOnce() throws Exception {
        for (int i = 0; i < 100; i++) {
            TcpClientConnection conn = newConnection(new TestChannel(false), true);
            AtomicInteger completions = new AtomicInteger();
            AckAsyncCallback<Integer, StatementUpdateAck> cb = new AckAsyncCallback<>(
                    new UpdatePacket(), ack -> ack.updateCount, fakeSession(5000));
            cb.onComplete(ar -> completions.incrementAndGet());
            int packetId = 1000 + i;
            conn.addAsyncCallback(packetId, cb);
            CountDownLatch start = new CountDownLatch(1);
            long timeoutTime = System.currentTimeMillis() + 6000;
            Runnable[] tasks = new Runnable[] { () -> conn.checkTimeout(timeoutTime), () -> {
                try {
                    conn.handle(responseBuffer(packetId, Session.STATUS_OK, 1), false);
                } catch (Throwable ignored) {
                }
            }, () -> conn.failAsyncCallback(packetId, cb, new RuntimeException("synthetic fail")),
                    conn::close };
            Thread[] threads = new Thread[tasks.length];
            for (int t = 0; t < tasks.length; t++) {
                final Runnable task = tasks[t];
                threads[t] = new Thread(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    task.run();
                }, "eighth-round-race-" + t);
                threads[t].setDaemon(true);
                threads[t].start();
            }
            start.countDown();
            for (Thread thread : threads) {
                thread.join(5000);
                assertFalse("race thread did not finish: " + thread.getName(), thread.isAlive());
            }
            assertEquals("timeout/response/close/fail race completed more than once at iteration "
                    + i, 1, completions.get());
            conn.close();
        }
    }

    @Test(timeout = 10000)
    public void nonExpiredTimeoutCheckKeepsCallbackCompletableByResponse() throws Exception {
        TcpClientConnection conn = newConnection(new TestChannel(false), true);
        AtomicInteger completions = new AtomicInteger();
        AtomicReference<AsyncResult<Integer>> result = new AtomicReference<>();
        AckAsyncCallback<Integer, StatementUpdateAck> cb = new AckAsyncCallback<>(
                new UpdatePacket(), ack -> ack.updateCount, fakeSession(5000));
        cb.onComplete(ar -> {
            completions.incrementAndGet();
            result.set(ar);
        });
        conn.addAsyncCallback(77, cb);
        conn.checkTimeout(System.currentTimeMillis());
        assertEquals(0, completions.get());
        assertTrue(cb.getAsyncResult() == null);

        conn.handle(responseBuffer(77, Session.STATUS_OK, 123), false);
        assertEquals(1, completions.get());
        assertTrue(result.get().isSucceeded());
        assertEquals(Integer.valueOf(123), result.get().getResult());
        conn.close();
    }

    @Test(timeout = 30000)
    public void concurrentNonExpiredTimeoutCheckNeverDropsResponse() throws Exception {
        for (int i = 0; i < 100; i++) {
            TcpClientConnection conn = newConnection(new TestChannel(false), true);
            AtomicInteger completions = new AtomicInteger();
            AtomicReference<AsyncResult<Integer>> result = new AtomicReference<>();
            AckAsyncCallback<Integer, StatementUpdateAck> cb = new AckAsyncCallback<>(
                    new UpdatePacket(), ack -> ack.updateCount, fakeSession(5000));
            cb.onComplete(ar -> {
                completions.incrementAndGet();
                result.set(ar);
            });
            int packetId = 2000 + i;
            conn.addAsyncCallback(packetId, cb);
            CountDownLatch start = new CountDownLatch(1);
            Thread timeoutThread = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                conn.checkTimeout(System.currentTimeMillis());
            }, "eighth-round-nonexpired-timeout");
            Thread responseThread = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                try {
                    conn.handle(responseBuffer(packetId, Session.STATUS_OK, 55), false);
                } catch (Throwable ignored) {
                }
            }, "eighth-round-nonexpired-response");
            timeoutThread.setDaemon(true);
            responseThread.setDaemon(true);
            timeoutThread.start();
            responseThread.start();
            start.countDown();
            timeoutThread.join(5000);
            responseThread.join(5000);
            assertFalse(timeoutThread.isAlive());
            assertFalse(responseThread.isAlive());
            assertEquals("non-expired timeout check/response race must complete exactly once", 1,
                    completions.get());
            assertNotNull(result.get());
            assertTrue("response must win when timeout has not expired", result.get().isSucceeded());
            assertEquals(Integer.valueOf(55), result.get().getResult());
            conn.close();
        }
    }

    @Test(timeout = 10000)
    public void realLoopbackTcpResponseDispatchesOutsideCallbackLock() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                SocketChannel client = SocketChannel.open(server.getLocalSocketAddress());
                Socket peer = server.accept()) {
            client.configureBlocking(true);
            peer.setTcpNoDelay(true);
            client.socket().setTcpNoDelay(true);
            NetBuffer in = new NetBuffer(DataBuffer.createDirect());
            NetBuffer out = new NetBuffer(DataBuffer.createDirect());
            NioWritableChannel channel = new NioWritableChannel(null, client);
            TcpClientConnection conn = new TcpClientConnection(channel, null, 4, true, in, out);
            conn.setInetSocketAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(),
                    server.getLocalPort()));
            channel.setAsyncConnection(conn);
            channel.setInputBuffer(in);

            AtomicReference<AsyncResult<Integer>> resultRef = new AtomicReference<>();
            AtomicBoolean closerFinished = new AtomicBoolean();
            AtomicReference<Thread> closerRef = new AtomicReference<>();
            AckAsyncCallback<Integer, StatementUpdateAck> cb = new AckAsyncCallback<>(
                    new UpdatePacket(), ack -> ack.updateCount, fakeSession(5000));
            cb.onComplete(ar -> {
                resultRef.set(ar);
                Thread closer = new Thread(conn::close,
                        "eighth-round-close-during-real-tcp-response");
                closer.setDaemon(true);
                closerRef.set(closer);
                closer.start();
                try {
                    closer.join(2000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                closerFinished.set(!closer.isAlive());
            });
            conn.addAsyncCallback(42, cb);

            int bodyLength = 1 + 4 + 4 + 4;
            DataOutputStream dos = new DataOutputStream(peer.getOutputStream());
            dos.writeInt(bodyLength);
            dos.writeByte(TransferOutputStream.RESPONSE);
            dos.writeInt(42);
            dos.writeInt(Session.STATUS_OK);
            dos.writeInt(99);
            dos.flush();

            channel.read();
            Thread closer = closerRef.get();
            if (closer != null)
                closer.join(2000);
            AsyncResult<Integer> ar = resultRef.get();
            assertNotNull("real TCP response did not complete the callback", ar);
            assertTrue(ar.isSucceeded());
            assertEquals(Integer.valueOf(99), ar.getResult());
            assertTrue("response handler must not block concurrent close on real TCP connection",
                    closerFinished.get());
            assertTrue(conn.isClosed());
            assertTrue(channel.isClosed());
        }
    }
}
