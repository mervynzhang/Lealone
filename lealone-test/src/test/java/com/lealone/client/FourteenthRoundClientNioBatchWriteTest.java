/*
 * Fourteenth-round regression tests for NIO batch writes:
 * - with prefer_batch_write=true, SessionSetAutoCommit must force its write out
 *   and confirm no pending buffers before onEncoded/autoCommitState is updated;
 * - a real NIO RST batch-write failure must fail the synchronous setAutoCommit
 *   call and keep local autoCommit state unchanged;
 * - a queued ACK packet whose batch write fails must fail its Future (not merely
 *   set pendingException for a later check);
 * - if a channel reports unconfirmed pending buffers, onEncoded/local state must
 *   not be published.
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.client.session.ClientSession;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.RunMode;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.async.Future;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.NetOutputStream;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.WritableChannel;
import com.lealone.net.nio.NioEventLoop;
import com.lealone.net.nio.NioWritableChannel;
import com.lealone.server.protocol.AckPacket;
import com.lealone.server.protocol.Packet;
import com.lealone.server.protocol.PacketType;

public class FourteenthRoundClientNioBatchWriteTest {

    private static final class TestAckPacket implements Packet {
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
            out.writeInt(1);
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
        final TcpClientConnection tcp;
        final ConnectionInfo ci;
        final ClientSession session;
        final JdbcConnection jdbc;

        NioFixture(int sessionId, boolean preferBatchWrite) throws Exception {
            Map<String, String> config = new HashMap<>();
            config.put("scheduler_loop_interval", "10");
            scheduler = new ClientScheduler(0, 1, config);
            loop = (NioEventLoop) scheduler.getNetEventLoop();
            loop.setPreferBatchWrite(preferBatchWrite);
            schedulerThread = scheduler.getThread();
            schedulerThread.setDaemon(true);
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
            jdbc = new JdbcConnection(session, ci);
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

    private static ClientSession newSession(TcpClientConnection tcp, ConnectionInfo ci, String server,
            int id) throws Exception {
        Constructor<ClientSession> ctor = ClientSession.class.getDeclaredConstructor(
                TcpClientConnection.class, ConnectionInfo.class, String.class, int.class);
        ctor.setAccessible(true);
        ClientSession s = ctor.newInstance(tcp, ci, server, id);
        s.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
        s.setAutoCommit(true);
        s.setRunMode(RunMode.CLIENT_SERVER);
        return s;
    }

    @SuppressWarnings("unchecked")
    private static Map<Object, Object> channels(NioEventLoop loop) throws Exception {
        Field field = NioEventLoop.class.getDeclaredField("channels");
        field.setAccessible(true);
        return (Map<Object, Object>) field.get(loop);
    }

    private static String failureText(Throwable t) {
        StringBuilder sb = new StringBuilder();
        Throwable cur = t;
        while (cur != null && sb.length() < 4000) {
            sb.append(cur).append(" / ");
            cur = cur.getCause();
        }
        return sb.toString().toLowerCase();
    }

    /**
     * Wait until the scheduler is executing our misc task (so its selector will
     * not consume the peer RST/EOF first), signal the test thread to reset the
     * peer, then force a sticky real write error on the non-blocking socket before
     * running {@code action} on the scheduler/event-loop thread.
     */
    private static void runAfterResetOnScheduler(NioFixture f, Runnable action,
            AtomicReference<Throwable> actionError) throws Exception {
        CountDownLatch schedulerInTask = new CountDownLatch(1);
        CountDownLatch rstReady = new CountDownLatch(1);
        CountDownLatch taskDone = new CountDownLatch(1);
        f.scheduler.handle(() -> {
            schedulerInTask.countDown();
            try {
                if (!rstReady.await(4, TimeUnit.SECONDS))
                    throw new AssertionError("peer reset was not ready");
                forceStickyWriteFailure(f.clientChannel);
                action.run();
            } catch (Throwable t) {
                actionError.set(t);
            } finally {
                taskDone.countDown();
            }
        });
        assertTrue("scheduler must enter test task",
                schedulerInTask.await(3000, TimeUnit.MILLISECONDS));
        f.peer.setSoLinger(true, 0);
        f.peer.close();
        Thread.sleep(80L);
        rstReady.countDown();
        assertTrue("scheduler test task must finish",
                taskDone.await(6000, TimeUnit.MILLISECONDS));
    }

    private static void forceStickyWriteFailure(SocketChannel channel) throws Exception {
        byte[] payload = new byte[64 * 1024];
        ByteBuffer bb = ByteBuffer.wrap(payload);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            bb.clear();
            try {
                int written = channel.write(bb);
                if (written < 0)
                    throw new IOException("channel write returned " + written);
            } catch (IOException e) {
                return;
            }
        }
        throw new AssertionError("could not force real NIO RST write failure");
    }

    @Test(timeout = 20000)
    public void preferBatchWriteRealRstSetAutoCommitFailsWithoutUpdatingState() throws Exception {
        try (NioFixture f = new NioFixture(501, true)) {
            AtomicReference<Throwable> actionError = new AtomicReference<>();
            AtomicReference<SQLException> setError = new AtomicReference<>();
            runAfterResetOnScheduler(f, () -> {
                try {
                    f.jdbc.setAutoCommit(false);
                } catch (SQLException e) {
                    setError.set(e);
                }
            }, actionError);
            if (actionError.get() != null)
                throw new AssertionError("scheduler task failed", actionError.get());
            assertNotNull("real RST batch write must fail setAutoCommit", setError.get());
            String text = failureText(setError.get());
            assertTrue("unexpected setAutoCommit failure: " + text,
                    text.contains("reset") || text.contains("broken pipe")
                            || text.contains("closed") || text.contains("failed to write"));
            assertTrue("local autoCommitState must remain true on failed write",
                    f.session.isAutoCommit());
            assertTrue("connection must be closed after batch write failure", f.tcp.isClosed());
            assertNotNull("pendingException must record the real write failure",
                    f.tcp.getPendingException());
            assertTrue("channel must be closed", f.channel.isClosed());
            assertTrue("failed channel buffers must be recycled",
                    f.channel.getBuffers() != null && f.channel.getBuffers().isEmpty());
            assertFalse("failed channel must be removed from event loop channels",
                    channels(f.loop).containsKey(f.channel));
        }
    }

    @Test(timeout = 20000)
    public void preferBatchWriteRealRstFailsQueuedAckFuture() throws Exception {
        try (NioFixture f = new NioFixture(511, true)) {
            AtomicReference<Throwable> actionError = new AtomicReference<>();
            AtomicReference<Future<Object>> futureRef = new AtomicReference<>();
            AtomicReference<AsyncResult<Object>> resultRef = new AtomicReference<>();
            CountDownLatch futureDone = new CountDownLatch(1);
            runAfterResetOnScheduler(f, () -> {
                Future<Object> future = f.session.<Object, AckPacket>send(new TestAckPacket(),
                        null);
                futureRef.set(future);
                future.onComplete(ar -> {
                    resultRef.set(ar);
                    futureDone.countDown();
                });
            }, actionError);
            if (actionError.get() != null)
                throw new AssertionError("scheduler task failed", actionError.get());
            assertNotNull("send must return a future", futureRef.get());
            assertTrue("batch write failure must complete the pending future",
                    futureDone.await(4000, TimeUnit.MILLISECONDS));
            assertNotNull(resultRef.get());
            assertTrue("queued ACK future must fail on batch write IOException",
                    resultRef.get().isFailed());
            String text = failureText(resultRef.get().getCause());
            assertTrue("unexpected future failure: " + text,
                    text.contains("reset") || text.contains("broken pipe")
                            || text.contains("closed") || text.contains("failed to write"));
            assertTrue("connection must be closed after batch write failure", f.tcp.isClosed());
            assertTrue(f.channel.isClosed());
            assertTrue(f.channel.getBuffers() == null || f.channel.getBuffers().isEmpty());
            assertFalse(channels(f.loop).containsKey(f.channel));
        }
    }

    private static final class UnconfirmedChannel implements WritableChannel {
        volatile boolean closed;
        final List<byte[]> writes = new CopyOnWriteArrayList<>();

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19402;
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
            writes.add(copy);
        }

        @Override
        public boolean flushPendingWrites() {
            return false;
        }
    }

    @Test(timeout = 15000)
    public void unconfirmedPendingBuffersDoNotPublishAutoCommitState() throws Exception {
        Map<String, String> config = new HashMap<>();
        config.put("scheduler_loop_interval", "10");
        ClientScheduler scheduler = new ClientScheduler(0, 1, config);
        Thread schedulerThread = scheduler.getThread();
        schedulerThread.setDaemon(true);
        UnconfirmedChannel channel = new UnconfirmedChannel();
        TcpClientConnection tcp = new TcpClientConnection(channel, null, 4, true,
                scheduler.getInputBuffer(), scheduler.getOutputBuffer());
        tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19402));
        ConnectionInfo ci = new ConnectionInfo(
                "jdbc:lealone:tcp://127.0.0.1:19402/lealone?user=root&password=");
        Constructor<ClientSession> ctor = ClientSession.class.getDeclaredConstructor(
                TcpClientConnection.class, ConnectionInfo.class, String.class, int.class);
        ctor.setAccessible(true);
        ClientSession session = ctor.newInstance(tcp, ci, "127.0.0.1:19402", 521);
        session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
        session.setAutoCommit(true);
        session.setRunMode(RunMode.CLIENT_SERVER);
        session.setScheduler(scheduler);
        scheduler.addSession(session);
        assertTrue(tcp.addSession(521, session));
        scheduler.start();
        try {
            Throwable failure = null;
            try {
                session.setAutoCommit(false);
            } catch (Throwable t) {
                failure = t;
            }
            assertNotNull("unconfirmed write must fail setAutoCommit", failure);
            assertTrue("failure must mention write confirmation/flush: "
                    + failureText(failure), failureText(failure).contains("confirm")
                            || failureText(failure).contains("write")
                            || failureText(failure).contains("broken"));
            assertTrue("autoCommitState must not change when write is not confirmed",
                    session.isAutoCommit());
            assertEquals("encoded packet was handed to the channel once", 1,
                    channel.writes.size());
            assertTrue("unconfirmed write must close the connection", tcp.isClosed());
            assertNotNull("unconfirmed write must record pendingException",
                    tcp.getPendingException());
        } finally {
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
}
