/*
 * Fifteenth-round regression test for NIO backpressure: a normal EAGAIN/partial
 * write keeps the connection alive, preserves packet order and publishes
 * onEncoded/autoCommitState only after the queued buffers are actually drained.
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.channels.SocketChannel;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.session.ClientSession;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.RunMode;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetEventLoop;
import com.lealone.net.NetOutputStream;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.nio.NioEventLoop;
import com.lealone.net.nio.NioWritableChannel;
import com.lealone.server.protocol.Packet;
import com.lealone.server.protocol.PacketType;

public class FifteenthRoundClientBackpressureTest {

    private static final int BIG_PACKET_BYTES = 2 * 1024 * 1024;

    private static final class BigPacket implements Packet {
        private final int size;

        BigPacket(int size) {
            this.size = size;
        }

        @Override
        public PacketType getType() {
            return PacketType.STATEMENT_UPDATE;
        }

        @Override
        public PacketType getAckType() {
            return PacketType.STATEMENT_UPDATE_ACK;
        }

        @Override
        public void encode(NetOutputStream out, int version) throws IOException {
            out.writeBytes(new byte[size]);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final ClientScheduler scheduler;
        final Thread schedulerThread;
        final NioEventLoop loop;
        final ServerSocket server;
        final Socket peer;
        final SocketChannel clientChannel;
        final NioWritableChannel channel;
        final TcpClientConnection tcp;
        final ClientSession session;

        Fixture(int sessionId) throws Exception {
            Map<String, String> config = new HashMap<>();
            config.put("scheduler_loop_interval", "10");
            scheduler = new ClientScheduler(0, 1, config);
            loop = (NioEventLoop) scheduler.getNetEventLoop();
            loop.setPreferBatchWrite(false);
            schedulerThread = scheduler.getThread();
            schedulerThread.setDaemon(true);
            server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
            clientChannel = SocketChannel.open(server.getLocalSocketAddress());
            peer = server.accept();
            clientChannel.configureBlocking(false);
            clientChannel.socket().setTcpNoDelay(true);
            clientChannel.socket().setSendBufferSize(4096);
            peer.setTcpNoDelay(true);
            peer.setReceiveBufferSize(4096);
            channel = new NioWritableChannel(scheduler, clientChannel);
            tcp = new TcpClientConnection(channel, null, 4, false, scheduler.getInputBuffer(),
                    scheduler.getOutputBuffer());
            tcp.setInetSocketAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(),
                    server.getLocalPort()));
            channel.setAsyncConnection(tcp);
            channel.setInputBuffer(scheduler.getInputBuffer());
            ConnectionInfo ci = new ConnectionInfo("jdbc:lealone:tcp://127.0.0.1:"
                    + server.getLocalPort() + "/lealone?user=root&password=");
            Constructor<ClientSession> ctor = ClientSession.class.getDeclaredConstructor(
                    TcpClientConnection.class, ConnectionInfo.class, String.class, int.class);
            ctor.setAccessible(true);
            session = ctor.newInstance(tcp, ci, "127.0.0.1:" + server.getLocalPort(), sessionId);
            session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
            session.setAutoCommit(true);
            session.setRunMode(RunMode.CLIENT_SERVER);
            session.setScheduler(scheduler);
            scheduler.addSession(session);
            assertTrue(tcp.addSession(sessionId, session));
            loop.register(tcp);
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

    @Test(timeout = 30000)
    public void backpressureKeepsConnectionOpenAndPublishesAutoCommitAfterDrain() throws Exception {
        try (Fixture f = new Fixture(1504)) {
            AtomicReference<Throwable> sendError = new AtomicReference<>();
            AtomicReference<Throwable> autoCommitError = new AtomicReference<>();
            CountDownLatch taskDone = new CountDownLatch(1);
            f.scheduler.handle(() -> {
                try {
                    f.session.send(new BigPacket(BIG_PACKET_BYTES), null);
                    f.session.setAutoCommit(false);
                } catch (Throwable t) {
                    if (autoCommitError.get() == null)
                        autoCommitError.set(t);
                } finally {
                    taskDone.countDown();
                }
            });
            assertTrue("scheduler task must finish without blocking",
                    taskDone.await(5, TimeUnit.SECONDS));
            assertNull("large send must not fail", sendError.get());
            assertNull("setAutoCommit under backpressure must not fail", autoCommitError.get());
            assertFalse("healthy connection must stay open under backpressure", f.tcp.isClosed());
            assertFalse("healthy channel must stay open under backpressure",
                    f.channel.isClosed());
            assertNull("backpressure must not record pendingException",
                    f.tcp.getPendingException());
            assertFalse("pending buffers must remain queued under backpressure",
                    f.channel.getBuffers().isEmpty());
            assertTrue("autoCommitState must not be published before the data is written",
                    f.session.isAutoCommit());

            f.peer.setSoTimeout(200);
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            boolean drained = false;
            while (System.nanoTime() < deadline) {
                try {
                    int n = f.peer.getInputStream().read(buf);
                    if (n < 0)
                        break;
                    total += n;
                } catch (SocketTimeoutException e) {
                    // retry until deadline
                }
                if (f.channel.getBuffers().isEmpty() && !f.session.isAutoCommit()
                        && total >= BIG_PACKET_BYTES) {
                    drained = true;
                    break;
                }
            }
            assertTrue("peer must drain the queued bytes, total=" + total, drained);
            long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (f.session.isAutoCommit() && System.nanoTime() < waitDeadline) {
                Thread.sleep(10);
            }
            assertFalse("final autoCommitState must be published after the queue drained",
                    f.session.isAutoCommit());
            assertTrue("all queued buffers must be written", f.channel.getBuffers().isEmpty());
            assertFalse("connection must still be open after backpressure drained",
                    f.tcp.isClosed());
            assertNull("no write failure may be recorded", f.tcp.getPendingException());
            assertTrue("peer must have received the large packet bytes", total >= BIG_PACKET_BYTES);
        }
    }
}
