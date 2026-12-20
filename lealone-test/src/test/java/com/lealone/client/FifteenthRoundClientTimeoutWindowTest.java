/*
 * Fifteenth-round regression tests for synchronous transaction/setAutoCommit
 * timeout check-then-act windows: after publishing the pending packet id the
 * task re-checks timedOut before sending, and setAutoCommit carries the cancel
 * flag into ClientSession so a late delegation cannot encode the packet.
 */
package com.lealone.client;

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
import com.lealone.db.DataBuffer;
import com.lealone.db.RunMode;
import com.lealone.db.scheduler.SchedulerThread;
import com.lealone.db.session.DelegatedSession;
import com.lealone.db.session.Session;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.WritableChannel;

public class FifteenthRoundClientTimeoutWindowTest {

    private static final String TIMEOUT_PROPERTY = "lealone.client.scheduler_task_timeout_ms";
    private static final int SESSION_ID = 1505;

    private static final class CaptureChannel implements WritableChannel {
        volatile boolean closed;
        final List<byte[]> writes = new CopyOnWriteArrayList<>();

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19505;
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

    private static final class BlockingGetNextIdTcp extends TcpClientConnection {
        volatile boolean armed;
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        BlockingGetNextIdTcp(WritableChannel wc, NetBuffer in, NetBuffer out) {
            super(wc, null, 4, true, in, out);
        }

        @Override
        public int getNextId() {
            if (armed && SchedulerThread.isScheduler()) {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return super.getNextId();
        }
    }

    private static final class BlockingAutoCommitSession extends DelegatedSession {
        volatile boolean armed;
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        BlockingAutoCommitSession(Session session) {
            super(session);
        }

        @Override
        public void setAutoCommit(boolean autoCommit) {
            if (armed && SchedulerThread.isScheduler()) {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            super.setAutoCommit(autoCommit);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final ClientScheduler scheduler;
        final Thread schedulerThread;
        final CaptureChannel channel;
        final TcpClientConnection tcp;
        final ConnectionInfo ci;
        final ClientSession session;

        Fixture(CaptureChannel channel, TcpClientConnection tcp) throws Exception {
            Map<String, String> config = new HashMap<>();
            config.put("scheduler_loop_interval", "10");
            scheduler = new ClientScheduler(0, 1, config);
            schedulerThread = scheduler.getThread();
            schedulerThread.setDaemon(true);
            this.channel = channel;
            this.tcp = tcp;
            tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19505));
            ci = new ConnectionInfo(
                    "jdbc:lealone:tcp://127.0.0.1:19505/lealone?user=root&password=");
            Constructor<ClientSession> ctor = ClientSession.class.getDeclaredConstructor(
                    TcpClientConnection.class, ConnectionInfo.class, String.class, int.class);
            ctor.setAccessible(true);
            session = ctor.newInstance(tcp, ci, "127.0.0.1:19505", SESSION_ID);
            session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
            session.setAutoCommit(true);
            session.setRunMode(RunMode.CLIENT_SERVER);
            session.setScheduler(scheduler);
            scheduler.addSession(session);
            assertTrue(tcp.addSession(SESSION_ID, session));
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

    private static BlockingGetNextIdTcp newTcp(CaptureChannel channel) {
        return new BlockingGetNextIdTcp(channel, new NetBuffer(DataBuffer.createDirect()),
                new NetBuffer(DataBuffer.createDirect()));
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

    private void runTransactionWindow(boolean commit) throws Exception {
        String previous = System.getProperty(TIMEOUT_PROPERTY);
        System.setProperty(TIMEOUT_PROPERTY, "250");
        try {
            CaptureChannel channel = new CaptureChannel();
            BlockingGetNextIdTcp tcp = newTcp(channel);
            try (Fixture f = new Fixture(channel, tcp)) {
                JdbcConnection jdbc = new JdbcConnection(f.session, f.ci);
                tcp.armed = true;
                AtomicReference<Throwable> error = new AtomicReference<>();
                CountDownLatch done = new CountDownLatch(1);
                Thread caller = new Thread(() -> {
                    try {
                        if (commit)
                            jdbc.commit();
                        else
                            jdbc.rollback();
                    } catch (Throwable t) {
                        error.set(t);
                    } finally {
                        done.countDown();
                    }
                }, commit ? "fifteenth-commit-window" : "fifteenth-rollback-window");
                caller.start();
                assertTrue("task must block after allocating the packet id",
                        tcp.entered.await(3000, TimeUnit.MILLISECONDS));
                assertTrue("sync transaction call must time out",
                        done.await(3000, TimeUnit.MILLISECONDS));
                caller.join(2000);
                assertNotNull("timed out transaction call must fail", error.get());
                String text = failureText(error.get());
                assertTrue("unexpected timeout failure: " + text,
                        text.contains("timeout") || text.contains("callback timeout"));
                assertTrue("nothing may be written while getNextId is blocked",
                        channel.writes.isEmpty());

                tcp.release.countDown();
                awaitSchedulerIdle(f.scheduler);
                assertTrue("cancelled COMMIT/ROLLBACK must not be encoded after timeout",
                        channel.writes.isEmpty());
                assertTrue("no callback may remain pending", callbackMap(tcp).isEmpty());
                assertFalse("connection must stay open", tcp.isClosed());
                assertTrue("local autoCommit must remain true", f.session.isAutoCommit());
            }
        } finally {
            if (previous == null)
                System.clearProperty(TIMEOUT_PROPERTY);
            else
                System.setProperty(TIMEOUT_PROPERTY, previous);
        }
    }

    @Test(timeout = 20000)
    public void commitTimeoutWindowAfterPacketIdAllocationDoesNotSendLate() throws Exception {
        runTransactionWindow(true);
    }

    @Test(timeout = 20000)
    public void rollbackTimeoutWindowAfterPacketIdAllocationDoesNotSendLate() throws Exception {
        runTransactionWindow(false);
    }

    @Test(timeout = 20000)
    public void setAutoCommitTimeoutWindowCancelsLateDelegation() throws Exception {
        String previous = System.getProperty(TIMEOUT_PROPERTY);
        System.setProperty(TIMEOUT_PROPERTY, "250");
        try {
            CaptureChannel channel = new CaptureChannel();
            BlockingGetNextIdTcp tcp = newTcp(channel);
            try (Fixture f = new Fixture(channel, tcp)) {
                BlockingAutoCommitSession wrapper = new BlockingAutoCommitSession(f.session);
                wrapper.armed = true;
                JdbcConnection jdbc = new JdbcConnection(wrapper, f.ci);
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
                }, "fifteenth-autoCommit-window");
                caller.start();
                assertTrue("setAutoCommit must reach the delegating wrapper",
                        wrapper.entered.await(3000, TimeUnit.MILLISECONDS));
                assertTrue("sync setAutoCommit must time out",
                        done.await(3000, TimeUnit.MILLISECONDS));
                caller.join(2000);
                assertNotNull("timed out setAutoCommit must fail", error.get());
                String text = failureText(error.get());
                assertTrue("unexpected timeout failure: " + text,
                        text.contains("timeout") || text.contains("callback timeout"));

                wrapper.release.countDown();
                awaitSchedulerIdle(f.scheduler);
                assertTrue("late setAutoCommit delegation must not encode a packet",
                        channel.writes.isEmpty());
                assertTrue("local autoCommit must remain true", f.session.isAutoCommit());
                assertFalse("connection must stay open", tcp.isClosed());
                assertNull("no write failure may be recorded", tcp.getPendingException());
            }
        } finally {
            if (previous == null)
                System.clearProperty(TIMEOUT_PROPERTY);
            else
                System.setProperty(TIMEOUT_PROPERTY, previous);
        }
    }
}
