/*
 * Seventeenth-round regression tests for the synchronous COMMIT/ROLLBACK
 * cancellation vs encode-claim window. Hooks are injected at the exact narrow
 * points around TcpClientConnection.beginPacketEncode/finishPacketEncode:
 * - timeout before the encode claim must prevent encoding and keep the
 *   connection usable;
 * - timeout after the encode claim or after encoding must isolate/close the
 *   connection instead of leaving ambiguous transaction state.
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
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
import com.lealone.client.session.ClientSession;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.RunMode;
import com.lealone.db.scheduler.SchedulerThread;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.WritableChannel;
import com.lealone.server.protocol.AckAsyncCallback;

public class SeventeenthRoundClientTransactionCancelTest {

    private static final String TIMEOUT_PROPERTY = "lealone.client.scheduler_task_timeout_ms";
    private static final int SESSION_ID = 1705;

    private static final class CaptureChannel implements WritableChannel {
        volatile boolean closed;
        final List<byte[]> writes = new CopyOnWriteArrayList<>();

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19705;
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
    }

    private static final class BlockingEncodeTcp extends TcpClientConnection {
        enum Point {
            NONE, BEFORE_CLAIM, AFTER_CLAIM, AFTER_ENCODE
        }

        volatile Point point = Point.NONE;
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        BlockingEncodeTcp(WritableChannel wc, NetBuffer in, NetBuffer out) {
            super(wc, null, 4, true, in, out);
        }

        private void block() {
            if (!SchedulerThread.isScheduler())
                return;
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public boolean beginPacketEncode(int packetId, AckAsyncCallback<?, ?> ac,
                AtomicBoolean cancelFlag) {
            Point p = point;
            if (p == Point.BEFORE_CLAIM)
                block();
            boolean claimed = super.beginPacketEncode(packetId, ac, cancelFlag);
            if (p == Point.AFTER_CLAIM && claimed)
                block();
            return claimed;
        }

        @Override
        public void finishPacketEncode(int packetId, boolean encoded,
                AckAsyncCallback<?, ?> ac) {
            super.finishPacketEncode(packetId, encoded, ac);
            if (point == Point.AFTER_ENCODE && encoded)
                block();
        }
    }

    private static final class Fixture implements AutoCloseable {
        final ClientScheduler scheduler;
        final Thread schedulerThread;
        final CaptureChannel channel;
        final BlockingEncodeTcp tcp;
        final ConnectionInfo ci;
        final ClientSession session;
        final JdbcConnection jdbc;

        Fixture() throws Exception {
            Map<String, String> config = new HashMap<>();
            config.put("scheduler_loop_interval", "10");
            scheduler = new ClientScheduler(0, 1, config);
            schedulerThread = scheduler.getThread();
            schedulerThread.setDaemon(true);
            channel = new CaptureChannel();
            tcp = new BlockingEncodeTcp(channel, scheduler.getInputBuffer(),
                    scheduler.getOutputBuffer());
            tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19705));
            ci = new ConnectionInfo(
                    "jdbc:lealone:tcp://127.0.0.1:19705/lealone?user=root&password=");
            Constructor<ClientSession> ctor = ClientSession.class.getDeclaredConstructor(
                    TcpClientConnection.class, ConnectionInfo.class, String.class, int.class);
            ctor.setAccessible(true);
            session = ctor.newInstance(tcp, ci, "127.0.0.1:19705", SESSION_ID);
            session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
            session.setAutoCommit(true);
            session.setRunMode(RunMode.CLIENT_SERVER);
            session.setScheduler(scheduler);
            scheduler.addSession(session);
            assertTrue(tcp.addSession(SESSION_ID, session));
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
            channel.close();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<Integer, ?> callbackMap(TcpClientConnection tcp) throws Exception {
        Field field = TcpClientConnection.class.getDeclaredField("callbackMap");
        field.setAccessible(true);
        return (Map<Integer, ?>) field.get(tcp);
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

    private static void awaitSchedulerIdle(ClientScheduler scheduler) throws Exception {
        CountDownLatch ping = new CountDownLatch(1);
        scheduler.handle(ping::countDown);
        assertTrue("scheduler must drain the current task",
                ping.await(4000, TimeUnit.MILLISECONDS));
    }

    private void runWindow(BlockingEncodeTcp.Point point, boolean commit) throws Exception {
        String previous = System.getProperty(TIMEOUT_PROPERTY);
        System.setProperty(TIMEOUT_PROPERTY, "250");
        try (Fixture f = new Fixture()) {
            f.tcp.point = point;
            AtomicReference<Throwable> error = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            Thread caller = new Thread(() -> {
                try {
                    if (commit)
                        f.jdbc.commit();
                    else
                        f.jdbc.rollback();
                } catch (Throwable t) {
                    error.set(t);
                } finally {
                    done.countDown();
                }
            }, "seventeenth-tx-" + point + (commit ? "-commit" : "-rollback"));
            caller.start();
            assertTrue("transaction task must reach the injected hook",
                    f.tcp.entered.await(3, TimeUnit.SECONDS));
            assertTrue("sync transaction call must time out",
                    done.await(3, TimeUnit.SECONDS));
            caller.join(2000);
            assertNotNull("timed out transaction call must fail", error.get());
            String text = failureText(error.get());
            assertTrue("unexpected timeout failure: " + text,
                    text.contains("timeout") || text.contains("callback timeout"));

            f.tcp.release.countDown();
            awaitSchedulerIdle(f.scheduler);
            assertTrue("no pending callback may remain", callbackMap(f.tcp).isEmpty());

            if (point == BlockingEncodeTcp.Point.BEFORE_CLAIM) {
                assertEquals("cancelled transaction packet must not be encoded", 0,
                        f.channel.writes.size());
                assertFalse("connection must remain open when cancellation won before encode",
                        f.tcp.isClosed());
                assertNull("no write failure may be recorded", f.tcp.getPendingException());
                assertTrue("local autoCommit must remain true", f.jdbc.getAutoCommit());
                assertTrue(f.session.isAutoCommit());
            } else if (point == BlockingEncodeTcp.Point.AFTER_CLAIM) {
                assertTrue("session must be isolated/closed", f.session.isClosed());
                // Shared connection: only this timed-out session is isolated;
                // sibling sessions on the same TCP connection must stay alive.
                assertFalse("shared TCP connection must stay open", f.tcp.isClosed());
                // Only the ordered SessionClose notification is written; the late
                // COMMIT/ROLLBACK packet itself must not be flushed.
                assertEquals("closed connection must not flush the late packet", 1,
                        f.channel.writes.size());
            } else {
                assertTrue("session must be isolated/closed", f.session.isClosed());
                assertFalse("shared TCP connection must stay open", f.tcp.isClosed());
                assertEquals("encoded packet was already written before timeout; connection"
                        + " must stay isolated instead of silently cancelling it", 2,
                        f.channel.writes.size());
            }
        } finally {
            if (previous == null)
                System.clearProperty(TIMEOUT_PROPERTY);
            else
                System.setProperty(TIMEOUT_PROPERTY, previous);
        }
    }

    @Test(timeout = 25000)
    public void timeoutBeforeEncodeClaimDoesNotWriteLateCommitOrRollback() throws Exception {
        runWindow(BlockingEncodeTcp.Point.BEFORE_CLAIM, true);
        runWindow(BlockingEncodeTcp.Point.BEFORE_CLAIM, false);
    }

    @Test(timeout = 25000)
    public void timeoutDuringEncodeClaimIsolatesConnection() throws Exception {
        runWindow(BlockingEncodeTcp.Point.AFTER_CLAIM, true);
        runWindow(BlockingEncodeTcp.Point.AFTER_CLAIM, false);
    }

    @Test(timeout = 25000)
    public void timeoutAfterEncodeIsolatesConnection() throws Exception {
        runWindow(BlockingEncodeTcp.Point.AFTER_ENCODE, true);
        runWindow(BlockingEncodeTcp.Point.AFTER_ENCODE, false);
    }
}
