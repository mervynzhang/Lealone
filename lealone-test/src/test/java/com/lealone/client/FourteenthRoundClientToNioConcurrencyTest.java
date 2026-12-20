/*
 * Fourteenth-round regression tests for ClientSession.toNio():
 * - waiting for the scheduler register task must not hold the session monitor,
 *   so a real register failure whose cleanup calls
 *   TcpClientConnection.handleException/close does not deadlock the scheduler;
 * - interrupt/timeout rollback must cancel or wait for a started register task
 *   and confirm NIO deregistration before restoring blocking/BIO state;
 * - a register task still queued behind a blocked scheduler is cancelled so it
 *   never registers later.
 */
package com.lealone.client;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.Selector;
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
import com.lealone.db.scheduler.Scheduler;
import com.lealone.net.AsyncConnection;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetEventLoop;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.nio.NioEventLoop;
import com.lealone.net.nio.NioNetClient;
import com.lealone.net.nio.NioWritableChannel;

public class FourteenthRoundClientToNioConcurrencyTest {

    private static final String TIMEOUT_PROPERTY = "lealone.client.scheduler_task_timeout_ms";

    /**
     * Uses the real NioEventLoop.register() path but hands it an already closed
     * selector, so register throws ClosedSelectorException -> handleRegisterFailure
     * -> conn.handleException -> NetClientBase.removeConnection -> conn.close()
     * exactly like a real register I/O failure.
     */
    private static final class RealFailureLoop extends NioEventLoop {
        private final Selector closedSelector;

        RealFailureLoop(Scheduler scheduler, long interval, Map<String, String> config)
                throws IOException {
            super(scheduler, interval, config);
            closedSelector = Selector.open();
            closedSelector.close();
        }

        @Override
        public Selector getSelector() {
            return closedSelector;
        }
    }

    /** Registers the channel for real, then blocks the scheduler task until released. */
    private static final class DelayedRegisterLoop extends NioEventLoop {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        DelayedRegisterLoop(Scheduler scheduler, long interval, Map<String, String> config) {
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

    private static final class CountingRegisterLoop extends NioEventLoop {
        final AtomicInteger registerCalls = new AtomicInteger();

        CountingRegisterLoop(Scheduler scheduler, long interval, Map<String, String> config) {
            super(scheduler, interval, config);
        }

        @Override
        public void register(AsyncConnection conn) {
            registerCalls.incrementAndGet();
            super.register(conn);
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

    private static Map<String, String> schedulerConfig() {
        Map<String, String> config = new HashMap<>();
        config.put("scheduler_loop_interval", "5");
        return config;
    }

    private static final class Fixture implements AutoCloseable {
        final TestScheduler scheduler;
        final NioEventLoop loop;
        final Thread schedulerThread;
        final ServerSocket server;
        final Socket peer;
        final SocketChannel clientChannel;
        final NioWritableChannel channel;
        final TcpClientConnection tcp;
        final ConnectionInfo ci;
        final ClientSession session;

        Fixture(TestScheduler scheduler, NioEventLoop loop, int sessionId, boolean withNetClient,
                boolean startScheduler) throws Exception {
            this.scheduler = scheduler;
            this.loop = loop;
            schedulerThread = scheduler.getThread();
            schedulerThread.setDaemon(true);
            server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
            clientChannel = SocketChannel.open(server.getLocalSocketAddress());
            peer = server.accept();
            clientChannel.configureBlocking(true);
            clientChannel.socket().setTcpNoDelay(true);
            peer.setTcpNoDelay(true);
            NetBuffer in = new NetBuffer(DataBuffer.createDirect());
            NetBuffer out = new NetBuffer(DataBuffer.createDirect());
            channel = new NioWritableChannel(null, clientChannel);
            tcp = new TcpClientConnection(channel, withNetClient ? new NioNetClient() : null, 4,
                    false, in, out);
            tcp.setInetSocketAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(),
                    server.getLocalPort()));
            channel.setAsyncConnection(tcp);
            channel.setInputBuffer(in);
            ci = new ConnectionInfo("jdbc:lealone:tcp://127.0.0.1:" + server.getLocalPort()
                    + "/lealone?user=root&password=");
            session = newSession(tcp, ci, "127.0.0.1:" + server.getLocalPort(), sessionId);
            session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
            session.setAutoCommit(true);
            session.setRunMode(RunMode.CLIENT_SERVER);
            session.setScheduler(scheduler);
            assertTrue(tcp.addSession(sessionId, session));
            if (startScheduler)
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

    private static ClientSession newSession(TcpClientConnection tcp, ConnectionInfo ci, String server,
            int id) throws Exception {
        Constructor<ClientSession> ctor = ClientSession.class.getDeclaredConstructor(
                TcpClientConnection.class, ConnectionInfo.class, String.class, int.class);
        ctor.setAccessible(true);
        return ctor.newInstance(tcp, ci, server, id);
    }

    private static boolean isBio(ClientSession session) throws Exception {
        Field field = ClientSession.class.getDeclaredField("isBio");
        field.setAccessible(true);
        return field.getBoolean(session);
    }

    @SuppressWarnings("unchecked")
    private static Map<Object, Object> eventLoopChannels(NioEventLoop loop) throws Exception {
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
        return sb.toString();
    }

    private static void assertSchedulerResponsive(TestScheduler scheduler) throws Exception {
        CountDownLatch ping = new CountDownLatch(1);
        scheduler.handle(ping::countDown);
        assertTrue("scheduler thread must stay responsive",
                ping.await(2000, TimeUnit.MILLISECONDS));
        assertTrue("scheduler thread must stay alive", scheduler.getThread().isAlive());
    }

    private static void assertRolledBackToBio(Fixture f) throws Exception {
        assertTrue("channel must be blocking again", f.clientChannel.isBlocking());
        assertNull("channel event loop must be restored to null", f.channel.getEventLoop());
        assertTrue("channel must report BIO", f.channel.isBio());
        assertTrue("session must be back in BIO mode", isBio(f.session));
        assertNull("sessionInfo created by toNio must be rolled back",
                f.session.getSessionInfo());
        assertFalse("session must not remain registered",
                f.scheduler.containsSession(f.session));
        assertFalse("event loop must not retain the channel",
                eventLoopChannels(f.loop).containsKey(f.channel));
        if (f.channel.getSelectionKey() != null)
            assertFalse("registration key must be cancelled/invalid",
                    f.channel.getSelectionKey().isValid());
    }

    @Test(timeout = 20000)
    public void realRegisterFailureDoesNotDeadlockScheduler() throws Exception {
        Map<String, String> config = schedulerConfig();
        TestScheduler scheduler = new TestScheduler(config);
        RealFailureLoop loop = new RealFailureLoop(scheduler, 5, config);
        scheduler.setLoop(loop);
        try (Fixture f = new Fixture(scheduler, loop, 201, true, true)) {
            AtomicBoolean taskRan = new AtomicBoolean();
            AsyncCallback<Void> ac = f.session.createCallback(true);
            AtomicReference<Throwable> callerError = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            long start = System.nanoTime();
            Thread caller = new Thread(() -> {
                try {
                    f.session.execute(true, ac, () -> {
                        taskRan.set(true);
                        ac.setAsyncResult((Void) null);
                    });
                } catch (Throwable t) {
                    callerError.set(t);
                } finally {
                    done.countDown();
                }
            }, "fourteenth-toNio-real-failure");
            caller.start();
            boolean finished = done.await(4000, TimeUnit.MILLISECONDS);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue("toNio must not wait for the 10s scheduler timeout, elapsed=" + elapsedMs,
                    finished && elapsedMs < 3000);
            assertNull("execute should fail through ac, not throw", callerError.get());
            assertNotNull("register failure must complete the callback", ac.getAsyncResult());
            assertFalse("register failure must fail the async execute",
                    ac.getAsyncResult().isSucceeded());
            String text = failureText(ac.getAsyncResult().getCause()).toLowerCase();
            assertTrue("real register error must surface: " + text,
                    text.contains("selector") || text.contains("closed"));
            assertFalse("task must not run after failed toNio", taskRan.get());
            assertSchedulerResponsive(f.scheduler);
            assertTrue("failed connection must close", f.tcp.isClosed());
            assertNotNull("real register error must be recorded", f.tcp.getPendingException());
            assertTrue("channel must be closed", f.channel.isClosed());
            assertTrue("session must remain BIO", isBio(f.session));
            assertFalse("session must not remain registered",
                    f.scheduler.containsSession(f.session));
            assertNull("sessionInfo created by toNio must be rolled back",
                    f.session.getSessionInfo());
            assertFalse("event loop must not retain the channel",
                    eventLoopChannels(f.loop).containsKey(f.channel));
        }
    }

    @Test(timeout = 20000)
    public void interruptDuringStartedRegisterWaitsForSelfDeregisterBeforeRestoringBlocking()
            throws Exception {
        Map<String, String> config = schedulerConfig();
        TestScheduler scheduler = new TestScheduler(config);
        DelayedRegisterLoop loop = new DelayedRegisterLoop(scheduler, 5, config);
        scheduler.setLoop(loop);
        try (Fixture f = new Fixture(scheduler, loop, 211, false, true)) {
            assertSame(loop, scheduler.getNetEventLoop());
            AtomicBoolean taskRan = new AtomicBoolean();
            AsyncCallback<Void> ac = f.session.createCallback(true);
            CountDownLatch done = new CountDownLatch(1);
            Thread caller = new Thread(() -> {
                try {
                    f.session.execute(true, ac, () -> {
                        taskRan.set(true);
                        ac.setAsyncResult((Void) null);
                    });
                } catch (Throwable ignored) {
                } finally {
                    done.countDown();
                }
            }, "fourteenth-toNio-interrupt");
            caller.start();
            assertTrue("register task must start", loop.entered.await(3000, TimeUnit.MILLISECONDS));
            assertFalse("socket must be non-blocking while register runs",
                    f.clientChannel.isBlocking());
            caller.interrupt();
            Thread.sleep(250L);
            assertTrue("caller must wait for the started register task before returning",
                    caller.isAlive());
            assertFalse("blocking must not be restored before deregistration is confirmed",
                    f.clientChannel.isBlocking());
            loop.release.countDown();
            assertTrue("interrupted caller must finish after register cancellation",
                    done.await(3000, TimeUnit.MILLISECONDS));
            caller.join(2000);
            assertFalse("task must not run after interrupted toNio", taskRan.get());
            assertNotNull("interrupted toNio must fail the callback", ac.getAsyncResult());
            assertFalse(ac.getAsyncResult().isSucceeded());
            String text = failureText(ac.getAsyncResult().getCause()).toLowerCase();
            assertTrue("failure must report interruption/cancellation: " + text,
                    text.contains("interrupt") || text.contains("cancel")
                            || text.contains("closed"));
            assertRolledBackToBio(f);
            assertSchedulerResponsive(f.scheduler);
        }
    }

    @Test(timeout = 20000)
    public void timeoutDuringStartedRegisterCancelsAndRollsBackBeforeRestoringBlocking()
            throws Exception {
        String previous = System.getProperty(TIMEOUT_PROPERTY);
        System.setProperty(TIMEOUT_PROPERTY, "250");
        Map<String, String> config = schedulerConfig();
        TestScheduler scheduler = new TestScheduler(config);
        DelayedRegisterLoop loop = new DelayedRegisterLoop(scheduler, 5, config);
        scheduler.setLoop(loop);
        try (Fixture f = new Fixture(scheduler, loop, 221, false, true)) {
            AtomicBoolean taskRan = new AtomicBoolean();
            AsyncCallback<Void> ac = f.session.createCallback(true);
            CountDownLatch done = new CountDownLatch(1);
            Thread caller = new Thread(() -> {
                try {
                    f.session.execute(true, ac, () -> {
                        taskRan.set(true);
                        ac.setAsyncResult((Void) null);
                    });
                } catch (Throwable ignored) {
                } finally {
                    done.countDown();
                }
            }, "fourteenth-toNio-timeout");
            caller.start();
            assertTrue("register task must start", loop.entered.await(3000, TimeUnit.MILLISECONDS));
            Thread.sleep(450L);
            assertTrue("caller must wait for started register rollback after timeout",
                    caller.isAlive());
            assertFalse("blocking must not be restored before deregistration is confirmed",
                    f.clientChannel.isBlocking());
            loop.release.countDown();
            assertTrue("timed-out caller must finish after register cancellation",
                    done.await(3000, TimeUnit.MILLISECONDS));
            caller.join(2000);
            assertFalse("task must not run after timed-out toNio", taskRan.get());
            assertNotNull(ac.getAsyncResult());
            assertFalse(ac.getAsyncResult().isSucceeded());
            String text = failureText(ac.getAsyncResult().getCause()).toLowerCase();
            assertTrue("failure must report timeout: " + text, text.contains("timeout"));
            assertRolledBackToBio(f);
            assertSchedulerResponsive(f.scheduler);
        } finally {
            if (previous == null)
                System.clearProperty(TIMEOUT_PROPERTY);
            else
                System.setProperty(TIMEOUT_PROPERTY, previous);
        }
    }

    @Test(timeout = 20000)
    public void timeoutWhileRegisterTaskQueuedCancelsTaskAndRollsBackImmediately() throws Exception {
        String previous = System.getProperty(TIMEOUT_PROPERTY);
        System.setProperty(TIMEOUT_PROPERTY, "250");
        Map<String, String> config = schedulerConfig();
        TestScheduler scheduler = new TestScheduler(config);
        CountingRegisterLoop loop = new CountingRegisterLoop(scheduler, 5, config);
        scheduler.setLoop(loop);
        try (Fixture f = new Fixture(scheduler, loop, 231, false, true)) {
            CountDownLatch blocked = new CountDownLatch(1);
            CountDownLatch releaseScheduler = new CountDownLatch(1);
            scheduler.handle(() -> {
                blocked.countDown();
                try {
                    releaseScheduler.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue("scheduler must be blocked", blocked.await(3000, TimeUnit.MILLISECONDS));

            AtomicBoolean taskRan = new AtomicBoolean();
            AsyncCallback<Void> ac = f.session.createCallback(true);
            long start = System.nanoTime();
            f.session.execute(true, ac, () -> {
                taskRan.set(true);
                ac.setAsyncResult((Void) null);
            });
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue("queued register task must be cancelled on timeout without waiting for "
                    + "the blocked scheduler, elapsed=" + elapsedMs, elapsedMs < 2000);
            assertNotNull(ac.getAsyncResult());
            assertFalse(ac.getAsyncResult().isSucceeded());
            assertTrue(failureText(ac.getAsyncResult().getCause()).toLowerCase()
                    .contains("timeout"));
            assertFalse(taskRan.get());
            assertRolledBackToBio(f);

            releaseScheduler.countDown();
            assertSchedulerResponsive(f.scheduler);
            Thread.sleep(150L);
            assertTrue("cancelled queued register task must never call register",
                    loop.registerCalls.get() == 0);
            assertFalse("cancelled queued register task must not register the channel",
                    eventLoopChannels(loop).containsKey(f.channel));
        } finally {
            if (previous == null)
                System.clearProperty(TIMEOUT_PROPERTY);
            else
                System.setProperty(TIMEOUT_PROPERTY, previous);
        }
    }
}
