/*
 * Fourteenth-round regression tests for synchronous COMMIT/ROLLBACK timeout:
 * a timeout that fires before addAsyncCallback() registers the pending callback
 * must be remembered for that packetId, so the late callback fails immediately
 * and the cancelled COMMIT/ROLLBACK packet is never encoded or written.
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
import com.lealone.server.protocol.AckPacket;
import com.lealone.server.protocol.session.SessionTransactionStatement;

public class FourteenthRoundClientTransactionCancelTest {

    private static final String TIMEOUT_PROPERTY = "lealone.client.scheduler_task_timeout_ms";
    private static final int SESSION_ID = 401;

    private static final class CaptureChannel implements WritableChannel {
        volatile boolean closed;
        final List<byte[]> writes = new CopyOnWriteArrayList<>();

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19401;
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

    private static final class BlockingAddTcp extends TcpClientConnection {
        final CountDownLatch inAdd = new CountDownLatch(1);
        final CountDownLatch releaseAdd = new CountDownLatch(1);
        final CountDownLatch addReturned = new CountDownLatch(1);

        BlockingAddTcp(WritableChannel wc, NetBuffer in, NetBuffer out) {
            super(wc, null, 4, true, in, out);
        }

        @Override
        public void addAsyncCallback(int sessionId, int packetId, AckAsyncCallback<?, ?> ac) {
            if (SchedulerThread.isScheduler()) {
                inAdd.countDown();
                try {
                    releaseAdd.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            super.addAsyncCallback(sessionId, packetId, ac);
            addReturned.countDown();
        }
    }

    private static final class Fixture implements AutoCloseable {
        final ClientScheduler scheduler;
        final Thread schedulerThread;
        final CaptureChannel channel;
        final BlockingAddTcp tcp;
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
            tcp = new BlockingAddTcp(channel, scheduler.getInputBuffer(),
                    scheduler.getOutputBuffer());
            tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19401));
            ci = new ConnectionInfo(
                    "jdbc:lealone:tcp://127.0.0.1:19401/lealone?user=root&password=");
            Constructor<ClientSession> ctor = ClientSession.class.getDeclaredConstructor(
                    TcpClientConnection.class, ConnectionInfo.class, String.class, int.class);
            ctor.setAccessible(true);
            session = ctor.newInstance(tcp, ci, "127.0.0.1:19401", SESSION_ID);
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
                ping.await(3000, TimeUnit.MILLISECONDS));
    }

    private void runSyncTransactionTimeout(boolean commit) throws Exception {
        String previous = System.getProperty(TIMEOUT_PROPERTY);
        System.setProperty(TIMEOUT_PROPERTY, "250");
        try (Fixture f = new Fixture()) {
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
            }, commit ? "fourteenth-commit-timeout" : "fourteenth-rollback-timeout");
            caller.start();
            assertTrue("scheduler must reach addAsyncCallback",
                    f.tcp.inAdd.await(3000, TimeUnit.MILLISECONDS));
            assertTrue("sync transaction call must time out",
                    done.await(3000, TimeUnit.MILLISECONDS));
            caller.join(2000);
            assertNotNull("timed out transaction call must fail", error.get());
            String text = failureText(error.get());
            assertTrue("unexpected timeout failure: " + text,
                    text.contains("timeout") || text.contains("callback timeout"));
            assertTrue("no callback may be registered before addAsyncCallback returns",
                    callbackMap(f.tcp).isEmpty());
            assertTrue("no COMMIT/ROLLBACK bytes may be written while add is blocked",
                    f.channel.writes.isEmpty());

            // Release the blocked addAsyncCallback: the late registration must see
            // the cancelled packetId, fail the callback immediately and skip writing.
            f.tcp.releaseAdd.countDown();
            assertTrue("late addAsyncCallback must return", f.tcp.addReturned.await(3000,
                    TimeUnit.MILLISECONDS));
            awaitSchedulerIdle(f.scheduler);
            assertEquals("cancelled transaction packet must not be written", 0,
                    f.channel.writes.size());
            assertTrue("late callback must not be left pending in callbackMap",
                    callbackMap(f.tcp).isEmpty());
            assertFalse("connection must remain open after a cancelled late callback",
                    f.tcp.isClosed());
            assertTrue("local autoCommit must remain true", f.jdbc.getAutoCommit());
            assertTrue(f.session.isAutoCommit());
        } finally {
            if (previous == null)
                System.clearProperty(TIMEOUT_PROPERTY);
            else
                System.setProperty(TIMEOUT_PROPERTY, previous);
        }
    }

    @Test(timeout = 20000)
    public void commitSyncTimeoutBeforeCallbackRegistrationCancelsLatePacket() throws Exception {
        runSyncTransactionTimeout(true);
    }

    @Test(timeout = 20000)
    public void rollbackSyncTimeoutBeforeCallbackRegistrationCancelsLatePacket() throws Exception {
        runSyncTransactionTimeout(false);
    }

    @Test(timeout = 15000)
    public void cancelledPacketIdFailsLateCallbackImmediatelyWithoutRegistration()
            throws Exception {
        String previous = System.getProperty(TIMEOUT_PROPERTY);
        System.clearProperty(TIMEOUT_PROPERTY);
        try (Fixture f = new Fixture()) {
            int packetId = 5001;
            RuntimeException failure = new RuntimeException("synthetic cancel");
            f.tcp.failAsyncCallback(packetId, failure);

            AckAsyncCallback<Object, AckPacket> cb = new AckAsyncCallback<>(
                    new SessionTransactionStatement(SessionTransactionStatement.COMMIT), null,
                    f.session);
            f.tcp.addAsyncCallback(SESSION_ID, packetId, cb);
            assertNotNull("cancelled packet callback must fail immediately",
                    cb.getAsyncResult());
            assertTrue(cb.getAsyncResult().isFailed());
            assertEquals("synthetic cancel", cb.getAsyncResult().getCause().getMessage());
            assertFalse("cancelled callback must not be registered in callbackMap",
                    callbackMap(f.tcp).containsKey(packetId));
            assertTrue("cancelled callback must not write anything", f.channel.writes.isEmpty());

            // A different packetId still registers normally.
            int normalId = packetId + 1;
            AckAsyncCallback<Object, AckPacket> normal = new AckAsyncCallback<>(
                    new SessionTransactionStatement(SessionTransactionStatement.COMMIT), null,
                    f.session);
            f.tcp.addAsyncCallback(SESSION_ID, normalId, normal);
            assertTrue("normal callback must be registered",
                    callbackMap(f.tcp).containsKey(normalId));
            assertNull("normal callback must stay pending", normal.getAsyncResult());
            f.tcp.removeAsyncCallback(normalId);
            assertFalse(callbackMap(f.tcp).containsKey(normalId));

            // removeAsyncCallback() before registration is also remembered.
            int removedId = packetId + 2;
            f.tcp.removeAsyncCallback(removedId);
            AckAsyncCallback<Object, AckPacket> removed = new AckAsyncCallback<>(
                    new SessionTransactionStatement(SessionTransactionStatement.COMMIT), null,
                    f.session);
            f.tcp.addAsyncCallback(SESSION_ID, removedId, removed);
            assertNotNull("removed packet callback must fail immediately",
                    removed.getAsyncResult());
            assertTrue(removed.getAsyncResult().isFailed());
            assertFalse(callbackMap(f.tcp).containsKey(removedId));
        } finally {
            if (previous != null)
                System.setProperty(TIMEOUT_PROPERTY, previous);
        }
    }
}
