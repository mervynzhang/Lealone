/*
 * Seventeenth-round regression tests for NioEventLoop OP_WRITE cleanup:
 * - after a backpressured batch write fully drains, OP_WRITE must be removed so
 *   the shared event loop is not perpetually ready/busy-spinning;
 * - batchWrite(channel) with an empty buffer list must also clear a residual
 *   OP_WRITE interest.
 */
package com.lealone.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.ClientScheduler;
import com.lealone.client.session.ClientSession;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.RunMode;
import com.lealone.net.nio.NioEventLoop;
import com.lealone.net.nio.NioWritableChannel;
import com.lealone.server.protocol.Packet;
import com.lealone.server.protocol.PacketType;

public class SeventeenthRoundClientNioEventLoopOpWriteTest {

    private static final int BIG = 2 * 1024 * 1024;
    private static final int BIG_FRAME_SIZE = BIG + 21;

    private static final class BigPacket implements Packet {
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
            out.writeBytes(new byte[BIG]);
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

    @Test(timeout = 25000)
    public void drainedBatchWriteClearsOpWrite() throws Exception {
        try (Fixture f = new Fixture(1751)) {
            CountDownLatch seeded = new CountDownLatch(1);
            AtomicReference<Throwable> seedError = new AtomicReference<>();
            f.scheduler.handle(() -> {
                try {
                    f.session.send(new BigPacket(), null);
                } catch (Throwable t) {
                    seedError.set(t);
                } finally {
                    seeded.countDown();
                }
            });
            assertTrue("seed task must finish", seeded.await(5, TimeUnit.SECONDS));
            assertNull("seed must not fail", seedError.get());
            assertFalse("seed packet must create queued backpressure buffers",
                    f.channel.getBuffers().isEmpty());
            SelectionKey key = f.channel.getSelectionKey();
            assertNotNull(key);
            assertTrue("backpressured channel must register OP_WRITE",
                    (key.interestOps() & SelectionKey.OP_WRITE) != 0);

            final byte[] buf = new byte[64 * 1024];
            final long[] total = new long[1];
            final AtomicReference<Throwable> readError = new AtomicReference<>();
            CountDownLatch readerDone = new CountDownLatch(1);
            Thread reader = new Thread(() -> {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                try {
                    f.peer.setSoTimeout(200);
                    while (total[0] < BIG_FRAME_SIZE && System.nanoTime() < deadline) {
                        try {
                            int n = f.peer.getInputStream().read(buf);
                            if (n < 0)
                                break;
                            total[0] += n;
                        } catch (SocketTimeoutException e) {
                            // keep draining until deadline
                        }
                    }
                } catch (Throwable t) {
                    readError.set(t);
                } finally {
                    readerDone.countDown();
                }
            }, "seventeenth-opwrite-reader");
            reader.setDaemon(true);
            reader.start();

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
            while (!f.channel.getBuffers().isEmpty() && System.nanoTime() < deadline) {
                f.scheduler.wakeUp();
                Thread.sleep(10);
            }
            assertTrue("queued buffers must drain into the peer",
                    f.channel.getBuffers().isEmpty());
            assertTrue("peer reader must finish", readerDone.await(5, TimeUnit.SECONDS));
            assertNull("peer reader must not fail", readError.get());
            assertEquals("peer must receive the complete frame", BIG_FRAME_SIZE, total[0]);

            long opsDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < opsDeadline
                    && (key.interestOps() & SelectionKey.OP_WRITE) != 0) {
                Thread.sleep(5);
            }
            assertFalse("OP_WRITE must be cleared after the batch fully drains",
                    (key.interestOps() & SelectionKey.OP_WRITE) != 0);
            assertEquals("drained channel must only be interested in OP_READ",
                    SelectionKey.OP_READ, key.interestOps());
        }
    }

    @Test(timeout = 15000)
    public void emptyBatchWriteAndFlushClearResidualOpWrite() throws Exception {
        try (Fixture f = new Fixture(1752)) {
            SelectionKey key = f.channel.getSelectionKey();
            assertNotNull(key);
            Method batchWrite = NioEventLoop.class.getDeclaredMethod("batchWrite",
                    WritableChannel.class);
            batchWrite.setAccessible(true);
            AtomicReference<Throwable> error = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            f.scheduler.handle(() -> {
                try {
                    key.interestOps(SelectionKey.OP_READ | SelectionKey.OP_WRITE);
                    assertTrue((key.interestOps() & SelectionKey.OP_WRITE) != 0);
                    batchWrite.invoke(f.loop, f.channel);
                    assertFalse("empty batchWrite must clear residual OP_WRITE",
                            (key.interestOps() & SelectionKey.OP_WRITE) != 0);
                    assertEquals(SelectionKey.OP_READ, key.interestOps());

                    key.interestOps(SelectionKey.OP_READ | SelectionKey.OP_WRITE);
                    assertTrue("flush must succeed for an empty channel",
                            f.loop.flushPendingWrites(f.channel));
                    assertFalse("empty flush must clear residual OP_WRITE",
                            (key.interestOps() & SelectionKey.OP_WRITE) != 0);
                    assertEquals(SelectionKey.OP_READ, key.interestOps());
                } catch (Throwable t) {
                    error.set(t);
                } finally {
                    done.countDown();
                }
            });
            assertTrue("scheduler task must finish", done.await(4, TimeUnit.SECONDS));
            assertNull("OP_WRITE cleanup task must not fail", error.get());
        }
    }
}
