/*
 * Sixteenth-round regression tests for client auto-commit state under NIO
 * backpressure, cancel-flag timing, wrapper reconnect and request generations.
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.SocketChannel;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.client.session.AutoReconnectSession;
import com.lealone.client.session.ClientSession;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.RunMode;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.session.DelegatedSession;
import com.lealone.db.session.Session;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.NetEventLoop;
import com.lealone.net.NetOutputStream;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.TransferOutputStream;
import com.lealone.net.WritableChannel;
import com.lealone.net.WritableChannel.FlushResult;
import com.lealone.net.nio.NioEventLoop;
import com.lealone.net.nio.NioWritableChannel;
import com.lealone.server.protocol.Packet;
import com.lealone.server.protocol.PacketType;

public class SixteenthRoundClientAutoCommitBackpressureTest {

    private static final int BIG = 2 * 1024 * 1024;
    private static final int BIG_FRAME_OVERHEAD = 21; // len(4)+header(13)+dataLen(4)
    private static final int SET_AUTO_COMMIT_FRAME = 18; // len(4)+header(13)+bool(1)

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

    private static final class WorkPacket implements Packet {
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
            out.writeInt(7);
        }
    }

    private static final class Frame {
        int type;
        int txType;
        boolean autoCommit;
        int bodyLength;

        @Override
        public String toString() {
            return "Frame[type=" + type + ",tx=" + txType + ",autoCommit=" + autoCommit + ",len="
                    + bodyLength + "]";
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
            if (f.type == PacketType.SESSION_SET_AUTO_COMMIT.value) {
                bb.getInt(); // sessionId
                f.autoCommit = bb.get() == 1;
            } else if (f.type == PacketType.SESSION_TRANSACTION_STATEMENT.value) {
                bb.getInt(); // sessionId
                f.txType = bb.getInt();
            }
            bb.position(start + len);
            frames.add(f);
        }
        return frames;
    }

    private static ClientSession newSession(TcpClientConnection tcp, ConnectionInfo ci, String server,
            int id) throws Exception {
        Constructor<ClientSession> ctor = ClientSession.class.getDeclaredConstructor(
                TcpClientConnection.class, ConnectionInfo.class, String.class, int.class);
        ctor.setAccessible(true);
        return ctor.newInstance(tcp, ci, server, id);
    }

    private static final class NioFixture implements AutoCloseable {
        final ClientScheduler scheduler;
        final Thread schedulerThread;
        final NioEventLoop loop;
        final ServerSocket server;
        final Socket peer;
        final SocketChannel clientChannel;
        final NioWritableChannel channel;
        final TcpClientConnection tcp;
        final ConnectionInfo ci;
        final ClientSession session;

        NioFixture(int sessionId) throws Exception {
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
            tcp = new TcpClientConnection(channel, null, 4, true, scheduler.getInputBuffer(),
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

        void runOnScheduler(Runnable r) throws Exception {
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Throwable> error = new AtomicReference<>();
            scheduler.handle(() -> {
                try {
                    r.run();
                } catch (Throwable t) {
                    error.set(t);
                } finally {
                    done.countDown();
                }
            });
            assertTrue("scheduler task did not finish", done.await(5, TimeUnit.SECONDS));
            if (error.get() != null)
                throw new AssertionError("scheduler task failed", error.get());
        }

        byte[] readExpectedBytes(int expected) throws Exception {
            peer.setSoTimeout(200);
            byte[] all = new byte[expected];
            int total = 0;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (total < expected && System.nanoTime() < deadline) {
                try {
                    int n = peer.getInputStream().read(all, total, expected - total);
                    if (n < 0)
                        break;
                    total += n;
                } catch (SocketTimeoutException e) {
                    // retry until deadline
                }
            }
            if (total != expected)
                throw new AssertionError("expected " + expected + " bytes, received " + total);
            return all;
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

    private static final class BackpressureChannel implements WritableChannel {
        final List<byte[]> writes = new CopyOnWriteArrayList<>();
        final List<Runnable> drainedCallbacks = new CopyOnWriteArrayList<>();
        final Object lock = new Object();
        volatile boolean holding = true;
        volatile boolean closed;
        volatile boolean failNextWrite;
        volatile TcpClientConnection tcp;
        volatile boolean respondToTransactionAck = true;

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19616;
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
            return false;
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
            ByteBuffer bb = buffer.getByteBuffer().duplicate();
            byte[] copy = new byte[bb.remaining()];
            bb.get(copy);
            buffer.recycle();
            if (failNextWrite) {
                failNextWrite = false;
                throw new RuntimeException("synthetic write failure");
            }
            writes.add(copy);
            synchronized (lock) {
                lock.notifyAll();
            }
            if (respondToTransactionAck)
                respondIfNeeded(copy);
        }

        private void respondIfNeeded(byte[] request) {
            ByteBuffer bb = ByteBuffer.wrap(request).order(ByteOrder.BIG_ENDIAN);
            bb.getInt(); // body length
            bb.get(); // direction
            int packetId = bb.getInt();
            int type = bb.getInt();
            if (type == PacketType.SESSION_TRANSACTION_STATEMENT.value) {
                NetBuffer response = new NetBuffer(DataBuffer.createDirect());
                response.appendByte(TransferOutputStream.RESPONSE);
                response.appendInt(packetId);
                response.appendInt(Session.STATUS_OK);
                response.appendInt(0);
                response.flip();
                TcpClientConnection conn = tcp;
                if (conn != null)
                    conn.handle(response, true);
            }
        }

        @Override
        public FlushResult flushPendingWritesResult(Runnable onDrained) {
            if (closed)
                return FlushResult.FAILED;
            if (!holding)
                return FlushResult.FLUSHED;
            if (onDrained != null) {
                synchronized (lock) {
                    drainedCallbacks.add(onDrained);
                }
            }
            return FlushResult.BACKPRESSURE;
        }

        void releaseAndRunCallbacks(ClientScheduler scheduler) throws Exception {
            holding = false;
            List<Runnable> callbacks;
            synchronized (lock) {
                callbacks = new ArrayList<>(drainedCallbacks);
                drainedCallbacks.clear();
            }
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Throwable> error = new AtomicReference<>();
            scheduler.handle(() -> {
                try {
                    for (Runnable callback : callbacks)
                        callback.run();
                } catch (Throwable t) {
                    error.set(t);
                } finally {
                    done.countDown();
                }
            });
            assertTrue("drain callbacks did not run", done.await(5, TimeUnit.SECONDS));
            if (error.get() != null)
                throw new AssertionError("drain callback failed", error.get());
        }
    }

    private static final class BackpressureFixture implements AutoCloseable {
        final ClientScheduler scheduler;
        final Thread schedulerThread;
        final BackpressureChannel channel;
        final TcpClientConnection tcp;
        final ConnectionInfo ci;
        final ClientSession session;

        BackpressureFixture(int sessionId) throws Exception {
            Map<String, String> config = new HashMap<>();
            config.put("scheduler_loop_interval", "10");
            scheduler = new ClientScheduler(0, 1, config);
            schedulerThread = scheduler.getThread();
            schedulerThread.setDaemon(true);
            channel = new BackpressureChannel();
            tcp = new TcpClientConnection(channel, null, 4, true, scheduler.getInputBuffer(),
                    scheduler.getOutputBuffer());
            tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19616));
            channel.tcp = tcp;
            ci = new ConnectionInfo("jdbc:lealone:tcp://127.0.0.1:19616/lealone?user=root&password=");
            session = newSession(tcp, ci, "127.0.0.1:19616", sessionId);
            session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
            session.setAutoCommit(true);
            session.setRunMode(RunMode.CLIENT_SERVER);
            session.setScheduler(scheduler);
            scheduler.addSession(session);
            assertTrue(tcp.addSession(sessionId, session));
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
            channel.close();
        }
    }

    private static ClientSession attachSession(ClientScheduler scheduler, BackpressureChannel channel,
            ConnectionInfo ci, int sessionId) throws Exception {
        TcpClientConnection tcp = new TcpClientConnection(channel, null, 4, true,
                scheduler.getInputBuffer(), scheduler.getOutputBuffer());
        tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19616));
        channel.tcp = tcp;
        ClientSession session = newSession(tcp, ci, "127.0.0.1:19616", sessionId);
        session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
        session.setAutoCommit(true);
        session.setRunMode(RunMode.CLIENT_SERVER);
        session.setScheduler(scheduler);
        scheduler.addSession(session);
        assertTrue(tcp.addSession(sessionId, session));
        return session;
    }

    @Test(timeout = 30000)
    public void realNioBackpressureKeepsPendingToggleAndDoesNotDuplicate() throws Exception {
        try (NioFixture f = new NioFixture(1661)) {
            f.runOnScheduler(() -> {
                try {
                    f.session.send(new BigPacket(), null);
                } catch (Throwable t) {
                    throw new RuntimeException(t);
                }
            });
            assertFalse("seed packet must create backpressure", f.channel.getBuffers().isEmpty());
            assertTrue(f.session.isAutoCommit());

            JdbcConnection jdbc = new JdbcConnection(f.session, f.ci);
            jdbc.setAutoCommit(false);
            assertFalse("pending switch must be visible to JDBC before drain",
                    jdbc.getAutoCommit());
            assertTrue("published session state must wait for drain", f.session.isAutoCommit());
            int buffersAfterFirstSwitch = f.channel.getBuffers().size();
            assertTrue("switch packet must be queued", buffersAfterFirstSwitch > 0);

            // Same requested value must not send a duplicate switch.
            jdbc.setAutoCommit(false);
            assertEquals("duplicate setAutoCommit(false) must be skipped",
                    buffersAfterFirstSwitch, f.channel.getBuffers().size());

            // No statement was sent under manual commit yet, so the switch back can
            // be queued without an unnecessary COMMIT round-trip.
            jdbc.setAutoCommit(true);
            assertTrue("requested switch back must be visible immediately", jdbc.getAutoCommit());

            byte[] data = f.readExpectedBytes(BIG + BIG_FRAME_OVERHEAD + 2 * SET_AUTO_COMMIT_FRAME);
            List<Frame> frames = parseFrames(data);
            assertEquals("unexpected frames: " + frames, 3, frames.size());
            assertEquals(PacketType.STATEMENT_UPDATE.value, frames.get(0).type);
            assertEquals(PacketType.SESSION_SET_AUTO_COMMIT.value, frames.get(1).type);
            assertFalse(frames.get(1).autoCommit);
            assertEquals(PacketType.SESSION_SET_AUTO_COMMIT.value, frames.get(2).type);
            assertTrue(frames.get(2).autoCommit);

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while ((!f.channel.getBuffers().isEmpty() || !f.session.isAutoCommit())
                    && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertTrue("drained channel must be empty", f.channel.getBuffers().isEmpty());
            assertTrue("final published autoCommit must be true", f.session.isAutoCommit());
            assertTrue("final JDBC autoCommit must be true", jdbc.getAutoCommit());
            assertFalse("healthy connection must stay open", f.tcp.isClosed());
            assertEquals(2, countAutoCommitFrames(frames));
        }
    }

    private static int countAutoCommitFrames(List<Frame> frames) {
        int count = 0;
        for (Frame f : frames) {
            if (f.type == PacketType.SESSION_SET_AUTO_COMMIT.value)
                count++;
        }
        return count;
    }

    @Test(timeout = 20000)
    public void manualCommitWorkForcesCommitBeforeSwitchingBack() throws Exception {
        try (BackpressureFixture f = new BackpressureFixture(1662)) {
            JdbcConnection jdbc = new JdbcConnection(f.session, f.ci);
            jdbc.setAutoCommit(false);
            assertFalse(jdbc.getAutoCommit());
            assertTrue(f.session.isAutoCommit());
            int writesAfterSwitch = f.channel.writes.size();
            assertEquals(1, writesAfterSwitch);

            // Calling setAutoCommit again with the same value must be a no-op.
            jdbc.setAutoCommit(false);
            assertEquals(writesAfterSwitch, f.channel.writes.size());

            // A statement packet encoded after the queued switch request means a
            // manual transaction may exist on the server.
            f.session.send(new WorkPacket(), null);
            assertTrue("statement under pending manual commit must be tracked",
                    f.session.needsCommitBeforeAutoCommitOn());

            jdbc.setAutoCommit(true);
            assertTrue(jdbc.getAutoCommit());
            List<Frame> frames = new ArrayList<>();
            for (byte[] w : f.channel.writes)
                frames.addAll(parseFrames(w));
            assertEquals("unexpected frames: " + frames, 4, frames.size());
            assertEquals(PacketType.SESSION_SET_AUTO_COMMIT.value, frames.get(0).type);
            assertFalse(frames.get(0).autoCommit);
            assertEquals(PacketType.STATEMENT_UPDATE.value, frames.get(1).type);
            assertEquals(PacketType.SESSION_TRANSACTION_STATEMENT.value, frames.get(2).type);
            assertEquals(123, frames.get(2).txType); // COMMIT
            assertEquals(PacketType.SESSION_SET_AUTO_COMMIT.value, frames.get(3).type);
            assertTrue(frames.get(3).autoCommit);

            f.channel.releaseAndRunCallbacks(f.scheduler);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!f.session.isAutoCommit() && System.nanoTime() < deadline)
                Thread.sleep(5);
            assertTrue("final published state must be true", f.session.isAutoCommit());
            assertTrue(jdbc.getAutoCommit());
        }
    }

    @Test(timeout = 20000)
    public void delayedOnEncodedPublishesEvenIfCancelFlagFlipsAfterEncode() throws Exception {
        try (BackpressureFixture f = new BackpressureFixture(1663)) {
            AtomicBoolean cancelFlag = new AtomicBoolean();
            f.scheduler.handle(() -> f.session.setAutoCommit(false, cancelFlag));
            // Wait until the switch request has been encoded into the held buffer.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (f.channel.writes.isEmpty() && System.nanoTime() < deadline)
                Thread.sleep(5);
            assertEquals(1, f.channel.writes.size());
            assertTrue("state must not publish before drain", f.session.isAutoCommit());

            // Timeout flips the flag after the packet is already encoded; the
            // delayed callback must still publish the state the server received.
            cancelFlag.set(true);
            f.channel.releaseAndRunCallbacks(f.scheduler);
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (f.session.isAutoCommit() && System.nanoTime() < deadline)
                Thread.sleep(5);
            assertFalse("encoded switch must publish state despite late cancel flag",
                    f.session.isAutoCommit());
            assertFalse("pending state must agree with the published switch",
                    f.session.getPendingAutoCommit());
            assertFalse(new JdbcConnection(f.session, f.ci).getAutoCommit());
        }
    }

    @Test(timeout = 20000)
    public void alreadyCancelledCallDoesNotRevertAnotherPendingRequest() throws Exception {
        try (BackpressureFixture f = new BackpressureFixture(1664)) {
            JdbcConnection jdbc = new JdbcConnection(f.session, f.ci);
            jdbc.setAutoCommit(false);
            assertFalse(f.session.getPendingAutoCommit());
            int writes = f.channel.writes.size();
            assertEquals(1, writes);

            AtomicBoolean cancelled = new AtomicBoolean(true);
            f.scheduler.handle(() -> {
                // These calls are already cancelled: they must send nothing and
                // must not roll back the pending false request above.
                f.session.setAutoCommit(false, cancelled);
                f.session.setAutoCommit(true, cancelled);
            });
            assertFalse("pending state must not be reverted by an unrelated cancelled call",
                    f.session.getPendingAutoCommit());
            assertFalse(jdbc.getAutoCommit());
            assertEquals(writes, f.channel.writes.size());

            f.channel.releaseAndRunCallbacks(f.scheduler);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (f.session.isAutoCommit() && System.nanoTime() < deadline)
                Thread.sleep(5);
            assertFalse(f.session.isAutoCommit());
            assertFalse(jdbc.getAutoCommit());
        }
    }

    @Test(timeout = 20000)
    public void failedSwitchRevertsOnlyItsOwnRequest() throws Exception {
        try (BackpressureFixture f = new BackpressureFixture(1665)) {
            JdbcConnection jdbc = new JdbcConnection(f.session, f.ci);
            f.channel.failNextWrite = true;
            try {
                jdbc.setAutoCommit(false);
                fail("synthetic write failure must be reported");
            } catch (SQLException expected) {
                String text = String.valueOf(expected) + " / " + String.valueOf(expected.getCause());
                assertTrue("unexpected failure: " + text, text.contains("synthetic write failure"));
            }
            assertTrue("failed request must roll back pending state", f.session.getPendingAutoCommit());
            assertTrue(f.session.isAutoCommit());
            assertTrue(jdbc.getAutoCommit());

            // A later request still works cleanly.
            jdbc.setAutoCommit(false);
            assertFalse(f.session.getPendingAutoCommit());
            assertFalse(jdbc.getAutoCommit());
            f.channel.releaseAndRunCallbacks(f.scheduler);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (f.session.isAutoCommit() && System.nanoTime() < deadline)
                Thread.sleep(5);
            assertFalse(f.session.isAutoCommit());
        }
    }

    private static final class SwitchingDelegate extends DelegatedSession {
        volatile boolean armed;
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        volatile Session next;

        SwitchingDelegate(Session session) {
            super(session);
        }

        @Override
        public void setAutoCommit(boolean autoCommit) {
            if (armed) {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            Session target = next;
            if (target != null)
                setSession(target);
            super.setAutoCommit(autoCommit);
        }
    }

    @Test(timeout = 20000)
    public void timedOutAutoReconnectWrapperReconnectUsesCallScopedCancelFlag() throws Exception {
        String previous = System.getProperty("lealone.client.scheduler_task_timeout_ms");
        System.setProperty("lealone.client.scheduler_task_timeout_ms", "250");
        BackpressureFixture first = new BackpressureFixture(1666);
        try {
            BackpressureChannel secondChannel = new BackpressureChannel();
            ClientSession second = attachSession(first.scheduler, secondChannel, first.ci, 1667);
            SwitchingDelegate delegate = new SwitchingDelegate(first.session);
            delegate.next = second;
            delegate.armed = true;
            Constructor<AutoReconnectSession> ctor = AutoReconnectSession.class
                    .getDeclaredConstructor(ConnectionInfo.class, Session.class);
            ctor.setAccessible(true);
            AutoReconnectSession wrapper = ctor.newInstance(first.ci, delegate);
            JdbcConnection jdbc = new JdbcConnection(wrapper, first.ci);

            AtomicReference<Throwable> error = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            Thread caller = new Thread(() -> {
                try {
                    jdbc.setAutoCommit(false);
                } catch (Throwable t) {
                    error.set(t);
                } finally {
                    done.countDown();
                }
            }, "sixteenth-autoreconnect-timeout");
            caller.start();
            assertTrue("setAutoCommit must reach the wrapper",
                    delegate.entered.await(3, TimeUnit.SECONDS));
            assertTrue("sync setAutoCommit must time out", done.await(3, TimeUnit.SECONDS));
            caller.join(2000);
            assertNotNull("timed out setAutoCommit must fail", error.get());

            delegate.release.countDown();
            CountDownLatch idle = new CountDownLatch(1);
            first.scheduler.handle(idle::countDown);
            assertTrue("scheduler must drain the task", idle.await(3, TimeUnit.SECONDS));

            assertTrue("late delegation to the reconnected session must not be encoded",
                    secondChannel.writes.isEmpty());
            assertTrue("old session must not receive a packet", first.channel.writes.isEmpty());
            assertTrue("new session local state must remain true", second.isAutoCommit());
            assertTrue("new session pending state must remain true",
                    second.getPendingAutoCommit());
            assertTrue(jdbc.getAutoCommit());
        } finally {
            first.close();
            if (previous == null)
                System.clearProperty("lealone.client.scheduler_task_timeout_ms");
            else
                System.setProperty("lealone.client.scheduler_task_timeout_ms", previous);
        }
    }
}
