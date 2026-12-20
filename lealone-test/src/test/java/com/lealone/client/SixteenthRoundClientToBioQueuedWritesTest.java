/*
 * Sixteenth-round regression tests for toBio: queued NIO backpressure buffers
 * and their write-drained callbacks must be flushed before the channel switches
 * to blocking mode, and a failed switch must keep the session on NIO.
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.Test;

import com.lealone.client.session.ClientSession;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.RunMode;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.async.AsyncTask;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.NetOutputStream;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.WritableChannel.FlushResult;
import com.lealone.net.nio.NioEventLoop;
import com.lealone.net.nio.NioWritableChannel;
import com.lealone.server.protocol.Packet;
import com.lealone.server.protocol.PacketType;

public class SixteenthRoundClientToBioQueuedWritesTest {

    private static final int BIG = 2 * 1024 * 1024;
    private static final int BIG_FRAME_OVERHEAD = 21; // len(4)+header(13)+dataLen(4)
    private static final int SET_AUTO_COMMIT_FRAME = 18; // len(4)+header(13)+bool(1)
    private static final int MARKER_FRAME_OVERHEAD = 21; // len(4)+header(13)+int(4)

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

    private static final class MarkerPacket implements Packet {
        @Override
        public PacketType getType() {
            return PacketType.STATEMENT_UPDATE;
        }

        @Override
        public PacketType getAckType() {
            return PacketType.VOID;
        }

        @Override
        public void encode(NetOutputStream out, int version) throws IOException {
            out.writeInt(0x11223344);
        }
    }

    private static final class Frame {
        int type;
        boolean autoCommit;
        int bodyLength;
        int payloadStart;
        int payloadLength;

        @Override
        public String toString() {
            return "Frame[type=" + type + ",autoCommit=" + autoCommit + ",len=" + bodyLength + "]";
        }
    }

    private static List<Frame> parseFrames(byte[] data) {
        ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
        List<Frame> frames = new ArrayList<>();
        while (bb.remaining() > 0) {
            int len = bb.getInt();
            int start = bb.position();
            bb.get(); // direction
            bb.getInt(); // packetId
            Frame f = new Frame();
            f.type = bb.getInt();
            f.bodyLength = len;
            bb.getInt(); // sessionId
            f.payloadLength = len - 13;
            if (f.type == PacketType.SESSION_SET_AUTO_COMMIT.value) {
                f.autoCommit = bb.get() == 1;
                f.payloadLength = 1;
            } else if (f.bodyLength == BIG + 17) {
                // writeBytes(): 4-byte payload length followed by BIG data bytes.
                f.payloadStart = start + 17;
                f.payloadLength = BIG;
            }
            bb.position(start + len);
            frames.add(f);
        }
        return frames;
    }

    private static void assertBigPayloadAllZero(byte[] data, Frame bigFrame) {
        int end = bigFrame.payloadStart + BIG;
        assertTrue("big frame payload must be within received data", end <= data.length);
        int nonzero = 0;
        int first = -1;
        for (int i = bigFrame.payloadStart; i < end; i++) {
            if (data[i] != 0) {
                nonzero++;
                if (first < 0)
                    first = i;
            }
        }
        assertEquals("queued big frame was overtaken by BIO frames, first nonzero=" + first
                + ", total=" + nonzero, 0, nonzero);
    }

    private static ClientSession newSession(TcpClientConnection tcp, ConnectionInfo ci, String server,
            int id) throws Exception {
        Constructor<ClientSession> ctor = ClientSession.class.getDeclaredConstructor(
                TcpClientConnection.class, ConnectionInfo.class, String.class, int.class);
        ctor.setAccessible(true);
        return ctor.newInstance(tcp, ci, server, id);
    }

    private static boolean isBioField(ClientSession session) throws Exception {
        Field f = ClientSession.class.getDeclaredField("isBio");
        f.setAccessible(true);
        return f.getBoolean(session);
    }

    @SuppressWarnings("unchecked")
    private static List<Runnable> writeDrainedCallbacks(NioWritableChannel channel) throws Exception {
        Field f = NioWritableChannel.class.getDeclaredField("writeDrainedCallbacks");
        f.setAccessible(true);
        synchronized (channel) {
            return new ArrayList<>((List<Runnable>) f.get(channel));
        }
    }

    private static final class PeerReader {
        final Socket peer;
        final ByteArrayOutputStream received = new ByteArrayOutputStream();
        final CountDownLatch done = new CountDownLatch(1);
        final int expected;
        volatile Throwable error;

        PeerReader(Socket peer, int expected) {
            this.peer = peer;
            this.expected = expected;
        }

        void start() {
            Thread t = new Thread(() -> {
                byte[] buf = new byte[64 * 1024];
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                try {
                    peer.setSoTimeout(200);
                    while (System.nanoTime() < deadline && received.size() < expected) {
                        try {
                            int n = peer.getInputStream().read(buf);
                            if (n < 0)
                                break;
                            synchronized (received) {
                                received.write(buf, 0, n);
                            }
                        } catch (SocketTimeoutException e) {
                            // retry until deadline
                        }
                    }
                } catch (Throwable err) {
                    error = err;
                } finally {
                    done.countDown();
                }
            }, "sixteenth-peer-reader");
            t.setDaemon(true);
            t.start();
        }

        byte[] await() throws Exception {
            assertTrue("peer reader did not finish", done.await(16, TimeUnit.SECONDS));
            if (error != null)
                throw new AssertionError("peer reader failed", error);
            synchronized (received) {
                byte[] data = received.toByteArray();
                assertEquals("expected " + expected + " bytes, received " + data.length, expected,
                        data.length);
                return data;
            }
        }
    }

    private static final class NioFixture implements AutoCloseable {
        final ClientScheduler scheduler;
        final Thread schedulerThread;
        final NioEventLoop loop;
        final ServerSocket server;
        final Socket peer;
        final SocketChannel clientChannel;
        final NioWritableChannel channel;
        final StuckNioWritableChannel stuckChannel;
        final TcpClientConnection tcp;
        final ConnectionInfo ci;
        final ClientSession session;

        NioFixture(int sessionId) throws Exception {
            this(sessionId, false);
        }

        NioFixture(int sessionId, boolean stuck) throws Exception {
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
            if (stuck) {
                stuckChannel = new StuckNioWritableChannel(scheduler, clientChannel);
                stuckChannel.stuck = true;
                channel = stuckChannel;
            } else {
                stuckChannel = null;
                channel = new NioWritableChannel(scheduler, clientChannel);
            }
            // shared=false: a synchronous non-scheduler execute() on this exclusive
            // NIO session takes the toBio path.
            tcp = new TcpClientConnection(channel, null, 1, false, scheduler.getInputBuffer(),
                    scheduler.getOutputBuffer());
            tcp.setInetSocketAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(),
                    server.getLocalPort()));
            channel.setAsyncConnection(tcp);
            channel.setInputBuffer(scheduler.getInputBuffer());
            ci = new ConnectionInfo("jdbc:lealone:tcp://127.0.0.1:" + server.getLocalPort()
                    + "/lealone?user=root&password=");
            session = newSession(tcp, ci, "127.0.0.1:" + server.getLocalPort(), sessionId);
            session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
            session.setAutoCommit(true);
            session.setRunMode(RunMode.CLIENT_SERVER);
            session.setScheduler(scheduler);
            scheduler.addSession(session);
            assertTrue(tcp.addSession(sessionId, session));
            loop.register(tcp);
            scheduler.start();
        }

        void seedBigPacket() throws Exception {
            CountDownLatch seeded = new CountDownLatch(1);
            Throwable[] error = new Throwable[1];
            scheduler.handle(() -> {
                try {
                    session.send(new BigPacket(), null);
                } catch (Throwable t) {
                    error[0] = t;
                } finally {
                    seeded.countDown();
                }
            });
            assertTrue("seed task did not finish", seeded.await(5, TimeUnit.SECONDS));
            if (error[0] != null)
                throw new AssertionError("seed failed", error[0]);
            assertFalse("seed packet must create queued backpressure buffers",
                    channel.getBuffers().isEmpty());
        }

        void awaitBuffersEmpty(long timeoutMs) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (!channel.getBuffers().isEmpty() && System.nanoTime() < deadline) {
                scheduler.wakeUp();
                Thread.sleep(10);
            }
            assertTrue("queued buffers did not drain", channel.getBuffers().isEmpty());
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

    private static final class StuckNioWritableChannel extends NioWritableChannel {
        volatile boolean stuck;

        StuckNioWritableChannel(ClientScheduler scheduler, SocketChannel channel) throws IOException {
            super(scheduler, channel);
        }

        @Override
        public FlushResult flushPendingWritesResult(Runnable onDrained) {
            if (stuck)
                return FlushResult.BACKPRESSURE;
            return super.flushPendingWritesResult(onDrained);
        }
    }

    private static AsyncResult<Void> runSyncExecute(ClientSession session, AsyncTask task) {
        AsyncCallback<Void> ac = session.createCallback(true);
        session.execute(false, ac, (AsyncTask) () -> {
            task.run();
            ac.setAsyncResult((Void) null);
        });
        return ac.getAsyncResult();
    }

    @Test(timeout = 30000)
    public void toBioFlushesQueuedBackpressureBuffersBeforeSwitching() throws Exception {
        try (NioFixture f = new NioFixture(1771)) {
            f.seedBigPacket();
            assertFalse("session starts on NIO", isBioField(f.session));
            PeerReader reader = new PeerReader(f.peer,
                    BIG + BIG_FRAME_OVERHEAD + SET_AUTO_COMMIT_FRAME);
            reader.start();

            AsyncResult<Void> result = runSyncExecute(f.session, () -> {
                f.session.setAutoCommit(false);
            });
            assertNotNull("sync execute must publish a result", result);
            assertTrue("sync execute failed: " + result.getCause(), result.isSucceeded());
            assertTrue("exclusive synchronous execute must switch to BIO", isBioField(f.session));
            assertFalse("BIO write must publish autoCommit state", f.session.isAutoCommit());
            assertFalse("healthy connection must stay open", f.tcp.isClosed());

            byte[] data = reader.await();
            List<Frame> frames = parseFrames(data);
            assertEquals("unexpected frames: " + frames, 2, frames.size());
            assertEquals(PacketType.STATEMENT_UPDATE.value, frames.get(0).type);
            assertBigPayloadAllZero(data, frames.get(0));
            assertEquals(PacketType.SESSION_SET_AUTO_COMMIT.value, frames.get(1).type);
            assertFalse(frames.get(1).autoCommit);
        }
    }

    @Test(timeout = 30000)
    public void toBioDrainsWriteCallbacksFromEarlierBackpressuredAutoCommit() throws Exception {
        try (NioFixture f = new NioFixture(1772)) {
            f.seedBigPacket();
            // Queue a setAutoCommit switch under backpressure: its onEncoded callback
            // is deferred in the channel's write-drained callback list.
            CountDownLatch taskDone = new CountDownLatch(1);
            f.scheduler.handle(() -> {
                try {
                    f.session.setAutoCommit(false);
                } finally {
                    taskDone.countDown();
                }
            });
            assertTrue(taskDone.await(5, TimeUnit.SECONDS));
            assertTrue("state must not publish before drain", f.session.isAutoCommit());
            assertFalse(f.session.getPendingAutoCommit());
            assertFalse("write-drained callback must be pending",
                    writeDrainedCallbacks(f.channel).isEmpty());

            PeerReader reader = new PeerReader(f.peer,
                    BIG + BIG_FRAME_OVERHEAD + SET_AUTO_COMMIT_FRAME + MARKER_FRAME_OVERHEAD);
            reader.start();

            AsyncResult<Void> result = runSyncExecute(f.session, () -> {
                f.session.send(new MarkerPacket());
            });
            assertNotNull(result);
            assertTrue("sync execute failed: " + result.getCause(), result.isSucceeded());
            assertTrue("session switched to BIO", isBioField(f.session));
            assertFalse("drained callback must publish autoCommit state before switch",
                    f.session.isAutoCommit());
            assertTrue("write-drained callback list must be empty after toBio",
                    writeDrainedCallbacks(f.channel).isEmpty());

            byte[] data = reader.await();
            List<Frame> frames = parseFrames(data);
            assertEquals("unexpected frames: " + frames, 3, frames.size());
            assertEquals(PacketType.STATEMENT_UPDATE.value, frames.get(0).type);
            assertEquals(BIG, frames.get(0).payloadLength);
            assertBigPayloadAllZero(data, frames.get(0));
            assertEquals(PacketType.SESSION_SET_AUTO_COMMIT.value, frames.get(1).type);
            assertFalse(frames.get(1).autoCommit);
            assertEquals(PacketType.STATEMENT_UPDATE.value, frames.get(2).type);
            assertEquals(4, frames.get(2).payloadLength);
        }
    }

    @Test(timeout = 30000)
    public void toBioFailsAndKeepsNioWhenQueuedBuffersDoNotDrain() throws Exception {
        try (NioFixture f = new NioFixture(1773, true)) {
            f.seedBigPacket();
            long start = System.nanoTime();
            AtomicBoolean firstTaskRan = new AtomicBoolean();
            AsyncResult<Void> result = runSyncExecute(f.session, () -> {
                firstTaskRan.set(true);
            });
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertNotNull("failed toBio must publish failure", result);
            assertFalse("toBio must fail when queued buffers cannot drain", result.isSucceeded());
            assertFalse("task must not run after failed switch", firstTaskRan.get());
            assertFalse("failure must keep the session on NIO", isBioField(f.session));
            assertFalse("queued buffers must be preserved", f.channel.getBuffers().isEmpty());
            assertFalse("healthy connection must stay open", f.tcp.isClosed());
            assertNull("no write failure may be recorded", f.tcp.getPendingException());
            assertTrue("toBio failure must be bounded, elapsed=" + elapsedMs,
                    elapsedMs >= 1000 && elapsedMs < 8000);

            // Once the peer drains, the NIO event loop finishes the queued frame and
            // a later synchronous execute can switch to BIO normally.
            f.stuckChannel.stuck = false;
            PeerReader reader = new PeerReader(f.peer,
                    BIG + BIG_FRAME_OVERHEAD + MARKER_FRAME_OVERHEAD);
            reader.start();
            f.awaitBuffersEmpty(10_000);
            AtomicBoolean secondTaskRan = new AtomicBoolean();
            AsyncResult<Void> secondResult = runSyncExecute(f.session, () -> {
                secondTaskRan.set(true);
                f.session.send(new MarkerPacket());
            });
            assertNotNull(secondResult);
            assertTrue("second sync execute failed: " + secondResult.getCause(),
                    secondResult.isSucceeded());
            assertTrue(secondTaskRan.get());
            assertTrue("session must switch to BIO after buffers drained", isBioField(f.session));

            byte[] data = reader.await();
            List<Frame> frames = parseFrames(data);
            assertEquals("unexpected frames: " + frames, 2, frames.size());
            assertEquals(PacketType.STATEMENT_UPDATE.value, frames.get(0).type);
            assertBigPayloadAllZero(data, frames.get(0));
            assertEquals(PacketType.STATEMENT_UPDATE.value, frames.get(1).type);
            assertEquals(4, frames.get(1).payloadLength);
        }
    }

    @Test(timeout = 15000)
    public void nioWritableChannelFlushWithoutEventLoopFailsOnQueuedBuffers() throws Exception {
        ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        SocketChannel client = SocketChannel.open(server.getLocalSocketAddress());
        Socket peer = server.accept();
        try {
            client.configureBlocking(false);
            NioWritableChannel channel = new NioWritableChannel(null, client);
            NetBuffer nb = new NetBuffer(DataBuffer.createDirect());
            nb.appendBytes(new byte[16], 0, 16);
            WritableBuffer wb = nb.createWritableBuffer(0, nb.position());
            channel.addBuffer(wb);

            AtomicBoolean ran = new AtomicBoolean();
            Method add = NioWritableChannel.class.getDeclaredMethod("addWriteDrainedCallback",
                    Runnable.class);
            add.setAccessible(true);
            add.invoke(channel, (Runnable) () -> ran.set(true));

            assertEquals("eventLoop==null with queued buffers must not report FLUSHED",
                    FlushResult.FAILED, channel.flushPendingWritesResult());
            assertFalse("drained callback must not run for FAILED", ran.get());
            assertTrue("FAILED flush must clear write-drained callbacks",
                    writeDrainedCallbacks(channel).isEmpty());
            assertFalse(channel.flushPendingWrites());

            // With no queued buffers, a pending callback runs on the successful flush.
            channel.close();
            assertTrue("close must recycle leftover buffers", channel.getBuffers().isEmpty());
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

        // Empty buffer list with eventLoop null: FLUSHED and callback runs.
        ServerSocket server2 = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        SocketChannel client2 = SocketChannel.open(server2.getLocalSocketAddress());
        Socket peer2 = server2.accept();
        try {
            client2.configureBlocking(false);
            NioWritableChannel channel = new NioWritableChannel(null, client2);
            AtomicBoolean ran = new AtomicBoolean();
            Method add = NioWritableChannel.class.getDeclaredMethod("addWriteDrainedCallback",
                    Runnable.class);
            add.setAccessible(true);
            add.invoke(channel, (Runnable) () -> ran.set(true));
            assertEquals(FlushResult.FLUSHED, channel.flushPendingWritesResult());
            assertTrue("callback must run when flush confirms no pending buffers", ran.get());
            channel.close();
        } finally {
            try {
                peer2.close();
            } catch (Throwable ignored) {
            }
            try {
                client2.close();
            } catch (Throwable ignored) {
            }
            try {
                server2.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
