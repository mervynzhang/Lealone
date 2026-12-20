/*
 * Fifteenth-round regression tests for closing a session during the BIO -> NIO
 * transition and for NioWritableChannel writes on a non-blocking channel with no
 * event loop yet.
 */
package com.lealone.client;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.session.ClientSession;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.RunMode;
import com.lealone.db.async.AsyncCallback;
import com.lealone.net.AsyncConnection;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.NetEventLoop;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.nio.NioEventLoop;
import com.lealone.net.nio.NioWritableChannel;

public class FifteenthRoundClientToNioCloseRaceTest {

    private static final class DelayedRegisterLoop extends NioEventLoop {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        DelayedRegisterLoop(ClientScheduler scheduler, long interval, Map<String, String> config) {
            super(scheduler, interval, config);
        }

        @Override
        public void register(AsyncConnection conn) {
            super.register(conn);
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static final class TestScheduler extends ClientScheduler {
        private NioEventLoop loop;

        TestScheduler(Map<String, String> config) {
            super(0, 1, config);
        }

        void setLoop(NioEventLoop loop) {
            this.loop = loop;
        }

        @Override
        public NetEventLoop getNetEventLoop() {
            return loop;
        }
    }

    private static final class CountingChannel extends NioWritableChannel {
        final AtomicInteger writes = new AtomicInteger();

        CountingChannel(SocketChannel channel) throws IOException {
            super(null, channel);
        }

        @Override
        public void write(WritableBuffer buffer) {
            writes.incrementAndGet();
            super.write(buffer);
        }
    }

    private static ClientSession newSession(TcpClientConnection tcp, ConnectionInfo ci, String server,
            int id) throws Exception {
        Constructor<ClientSession> ctor = ClientSession.class.getDeclaredConstructor(
                TcpClientConnection.class, ConnectionInfo.class, String.class, int.class);
        ctor.setAccessible(true);
        return ctor.newInstance(tcp, ci, server, id);
    }

    private static void fillSendBuffer(SocketChannel client, Socket peer) throws Exception {
        ByteBuffer fill = ByteBuffer.allocate(64 * 1024);
        long total = 0;
        for (int i = 0; i < 100000; i++) {
            fill.clear();
            int n = client.write(fill);
            if (n <= 0) {
                ByteBuffer one = ByteBuffer.allocate(64 * 1024);
                int again = client.write(one);
                if (again <= 0)
                    break;
                total += again;
            } else {
                total += n;
            }
            if (total > 16 * 1024 * 1024)
                break;
        }
        assertTrue("send buffer should have been filled", total > 0);
        peer.setSoTimeout(200);
    }

    @Test(timeout = 20000)
    public void closeDuringToNioTransitionDoesNotWriteThroughNonBlockingChannel() throws Exception {
        Map<String, String> config = new HashMap<>();
        config.put("scheduler_loop_interval", "5");
        TestScheduler scheduler = new TestScheduler(config);
        DelayedRegisterLoop loop = new DelayedRegisterLoop(scheduler, 5, config);
        scheduler.setLoop(loop);
        Thread schedulerThread = scheduler.getThread();
        schedulerThread.setDaemon(true);
        ServerSocket server = new ServerSocket();
        server.setReceiveBufferSize(4096);
        server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 1);
        SocketChannel client = SocketChannel.open();
        client.socket().setTcpNoDelay(true);
        client.socket().setSendBufferSize(4096);
        client.configureBlocking(true);
        client.connect(server.getLocalSocketAddress());
        Socket peer = server.accept();
        peer.setTcpNoDelay(true);
        peer.setReceiveBufferSize(4096);
        NetBuffer in = new NetBuffer(DataBuffer.createDirect());
        NetBuffer out = new NetBuffer(DataBuffer.createDirect());
        CountingChannel channel = new CountingChannel(client);
        TcpClientConnection tcp = new TcpClientConnection(channel, null, 4, false, in, out);
        tcp.setInetSocketAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(),
                server.getLocalPort()));
        channel.setAsyncConnection(tcp);
        channel.setInputBuffer(in);
        ConnectionInfo ci = new ConnectionInfo("jdbc:lealone:tcp://127.0.0.1:"
                + server.getLocalPort() + "/lealone?user=root&password=");
        ClientSession session = newSession(tcp, ci, "127.0.0.1:" + server.getLocalPort(), 1501);
        session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
        session.setAutoCommit(true);
        session.setRunMode(RunMode.CLIENT_SERVER);
        session.setScheduler(scheduler);
        assertTrue(tcp.addSession(1501, session));
        scheduler.start();

        AtomicBoolean taskRan = new AtomicBoolean();
        AsyncCallback<Void> ac = session.createCallback(true);
        AtomicReference<Throwable> execError = new AtomicReference<>();
        CountDownLatch execDone = new CountDownLatch(1);
        Thread execThread = new Thread(() -> {
            try {
                session.execute(true, ac, () -> {
                    taskRan.set(true);
                    ac.setAsyncResult((Void) null);
                });
            } catch (Throwable t) {
                execError.set(t);
            } finally {
                execDone.countDown();
            }
        }, "fifteenth-toNio");
        try {
            execThread.start();
            assertTrue("register task must start",
                    loop.entered.await(3, TimeUnit.SECONDS));
            assertFalse("socket is non-blocking during transition", client.isBlocking());
            fillSendBuffer(client, peer);

            AtomicReference<Throwable> closeError = new AtomicReference<>();
            CountDownLatch closeDone = new CountDownLatch(1);
            Thread closeThread = new Thread(() -> {
                try {
                    session.close();
                } catch (Throwable t) {
                    closeError.set(t);
                } finally {
                    closeDone.countDown();
                }
            }, "fifteenth-close");
            long start = System.nanoTime();
            closeThread.start();
            boolean finished = closeDone.await(1500, TimeUnit.MILLISECONDS);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue("close must not spin in a blocking write loop, elapsed=" + elapsedMs,
                    finished);
            assertNull("close must not fail on the transition path", closeError.get());
            assertTrue("session must be closed", session.isClosed());
            assertTrue("exclusive tcp connection must be closed", tcp.isClosed());
            assertTrue("channel must be closed", channel.isClosed());
            assertTrue("no SessionClose may be written through the transitioning channel",
                    channel.writes.get() == 0);

            loop.release.countDown();
            assertTrue("toNio caller must finish after register releases",
                    execDone.await(5, TimeUnit.SECONDS));
            execThread.join(2000);
            assertTrue("execute catches failures into the callback", execError.get() == null);
            assertNotNull("async callback must be failed", ac.getAsyncResult());
            assertFalse("toNio task must not run after close raced the transition", taskRan.get());
            assertTrue("connection must remain closed", tcp.isClosed());
        } finally {
            loop.release.countDown();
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
                client.close();
            } catch (Throwable ignored) {
            }
            try {
                server.close();
            } catch (Throwable ignored) {
            }
        }
    }

    @Test(timeout = 15000)
    public void nonBlockingWriteWithoutEventLoopFailsInsteadOfSpinning() throws Exception {
        ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        SocketChannel client = SocketChannel.open();
        client.configureBlocking(true);
        client.socket().setTcpNoDelay(true);
        client.socket().setSendBufferSize(4096);
        client.connect(server.getLocalSocketAddress());
        Socket peer = server.accept();
        peer.setTcpNoDelay(true);
        peer.setReceiveBufferSize(4096);
        try {
            client.configureBlocking(false);
            fillSendBuffer(client, peer);
            NioWritableChannel channel = new NioWritableChannel(null, client);
            AtomicReference<Throwable> error = new AtomicReference<>();
            AsyncConnection conn = new AsyncConnection(channel, false) {
                @Override
                public void handle(NetBuffer buffer, boolean autoRecycle) {
                }

                @Override
                public void handleException(Exception e) {
                    error.set(e);
                }
            };
            channel.setAsyncConnection(conn);
            NetBuffer out = new NetBuffer(DataBuffer.createDirect());
            out.appendBytes(new byte[64 * 1024], 0, 64 * 1024);
            WritableBuffer buffer = out.createWritableBuffer(0, 64 * 1024);
            long start = System.nanoTime();
            channel.write(buffer);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue("write must return without spinning, elapsed=" + elapsedMs,
                    elapsedMs < 1000);
            assertNotNull("non-blocking write without event loop must record failure",
                    channel.getWriteFailure());
            assertNotNull("connection must be notified of the write failure", error.get());
            assertTrue("failed channel must be closed", channel.isClosed());
        } finally {
            try {
                peer.close();
            } catch (Throwable ignored) {
            }
            try {
                client.close();
            } catch (Throwable ignored) {
            }
            try {
                server.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
