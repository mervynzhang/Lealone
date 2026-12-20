/*
 * Fifteenth-round regression tests for concurrent ClientSession.toNio() calls:
 * one transition owner, waiters reuse its outcome, and rollback never undoes the
 * owner's registration.
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.SocketChannel;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.session.ClientSession;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.RunMode;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.async.AsyncResult;
import com.lealone.net.AsyncConnection;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetEventLoop;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.nio.NioEventLoop;
import com.lealone.net.nio.NioWritableChannel;

public class FifteenthRoundClientConcurrentToNioTest {

    private static final class FirstBlockLoop extends NioEventLoop {
        final AtomicInteger registerCalls = new AtomicInteger();
        final CountDownLatch firstEntered = new CountDownLatch(1);
        final CountDownLatch releaseFirst = new CountDownLatch(1);

        FirstBlockLoop(ClientScheduler scheduler, long interval, Map<String, String> config) {
            super(scheduler, interval, config);
        }

        @Override
        public void register(AsyncConnection conn) {
            int n = registerCalls.incrementAndGet();
            if (n == 1) {
                firstEntered.countDown();
                try {
                    releaseFirst.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            super.register(conn);
        }
    }

    private static final class FirstFailLoop extends NioEventLoop {
        final AtomicInteger registerCalls = new AtomicInteger();
        final CountDownLatch firstEntered = new CountDownLatch(1);
        final CountDownLatch releaseFirst = new CountDownLatch(1);

        FirstFailLoop(ClientScheduler scheduler, long interval, Map<String, String> config) {
            super(scheduler, interval, config);
        }

        @Override
        public void register(AsyncConnection conn) {
            if (registerCalls.incrementAndGet() == 1) {
                firstEntered.countDown();
                try {
                    releaseFirst.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new RuntimeException("synthetic concurrent register failure");
            }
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

    private static final class Fixture implements AutoCloseable {
        final TestScheduler scheduler;
        final NioEventLoop loop;
        final Thread schedulerThread;
        final ServerSocket server;
        final Socket peer;
        final SocketChannel clientChannel;
        final NioWritableChannel channel;
        final TcpClientConnection tcp;
        final ClientSession session;

        Fixture(TestScheduler scheduler, NioEventLoop loop, int sessionId) throws Exception {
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
            tcp = new TcpClientConnection(channel, null, 4, false, in, out);
            tcp.setInetSocketAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(),
                    server.getLocalPort()));
            channel.setAsyncConnection(tcp);
            channel.setInputBuffer(in);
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
        return sb.toString().toLowerCase();
    }

    private static Map<String, String> config() {
        Map<String, String> config = new HashMap<>();
        config.put("scheduler_loop_interval", "5");
        return config;
    }

    @Test(timeout = 20000)
    public void concurrentToNioReusesSingleSuccessfulTransition() throws Exception {
        Map<String, String> config = config();
        TestScheduler scheduler = new TestScheduler(config);
        FirstBlockLoop loop = new FirstBlockLoop(scheduler, 5, config);
        scheduler.setLoop(loop);
        try (Fixture f = new Fixture(scheduler, loop, 1502)) {
            AtomicReference<Throwable> errA = new AtomicReference<>();
            AtomicReference<Throwable> errB = new AtomicReference<>();
            AsyncCallback<Void> acA = f.session.createCallback(true);
            AsyncCallback<Void> acB = f.session.createCallback(true);
            AtomicInteger ran = new AtomicInteger();
            CountDownLatch tasksRan = new CountDownLatch(2);
            CountDownLatch doneA = new CountDownLatch(1);
            CountDownLatch doneB = new CountDownLatch(1);
            Thread ta = new Thread(() -> {
                try {
                    f.session.execute(true, acA, () -> {
                        ran.incrementAndGet();
                        tasksRan.countDown();
                        acA.setAsyncResult((Void) null);
                    });
                } catch (Throwable t) {
                    errA.set(t);
                } finally {
                    doneA.countDown();
                }
            }, "fifteenth-toNio-A");
            Thread tb = new Thread(() -> {
                try {
                    f.session.execute(true, acB, () -> {
                        ran.incrementAndGet();
                        tasksRan.countDown();
                        acB.setAsyncResult((Void) null);
                    });
                } catch (Throwable t) {
                    errB.set(t);
                } finally {
                    doneB.countDown();
                }
            }, "fifteenth-toNio-B");
            ta.start();
            assertTrue("first register must start",
                    loop.firstEntered.await(3, TimeUnit.SECONDS));
            tb.start();
            assertFalse("second toNio must wait for the in-progress transition",
                    doneB.await(400, TimeUnit.MILLISECONDS));
            loop.releaseFirst.countDown();
            assertTrue("first toNio caller must finish", doneA.await(3, TimeUnit.SECONDS));
            assertTrue("second toNio caller must finish", doneB.await(3, TimeUnit.SECONDS));
            ta.join(2000);
            tb.join(2000);
            assertNull("first execute must not throw", errA.get());
            assertNull("second execute must not throw", errB.get());
            assertTrue("both queued tasks must run", tasksRan.await(4, TimeUnit.SECONDS));
            assertEquals(2, ran.get());
            assertTrue("callback A must complete successfully", isSuccess(acA));
            assertTrue("callback B must complete successfully", isSuccess(acB));
            assertEquals("concurrent callers must perform only one registration", 1,
                    loop.registerCalls.get());
            assertFalse("session must be in NIO mode", isBio(f.session));
            assertFalse("channel must be non-blocking", f.clientChannel.isBlocking());
            assertEquals(loop, f.channel.getEventLoop());
            assertFalse("channel must be closed", f.channel.isClosed());
            assertTrue("event loop must retain the channel exactly once",
                    eventLoopChannels(loop).containsKey(f.channel));
            assertTrue("scheduler must contain the session",
                    scheduler.containsSession(f.session));
            assertNotNull("session info must be attached", f.session.getSessionInfo());
        }
    }

    private static boolean isSuccess(AsyncCallback<?> ac) {
        AsyncResult<?> ar = ac.getAsyncResult();
        return ar != null && ar.isSucceeded();
    }

    @Test(timeout = 20000)
    public void concurrentToNioReusesFailedTransitionAndRollsBackOnce() throws Exception {
        Map<String, String> config = config();
        TestScheduler scheduler = new TestScheduler(config);
        FirstFailLoop loop = new FirstFailLoop(scheduler, 5, config);
        scheduler.setLoop(loop);
        try (Fixture f = new Fixture(scheduler, loop, 1503)) {
            AsyncCallback<Void> acA = f.session.createCallback(true);
            AsyncCallback<Void> acB = f.session.createCallback(true);
            AtomicInteger ran = new AtomicInteger();
            CountDownLatch doneA = new CountDownLatch(1);
            CountDownLatch doneB = new CountDownLatch(1);
            Thread ta = new Thread(() -> {
                try {
                    f.session.execute(true, acA, () -> {
                        ran.incrementAndGet();
                        acA.setAsyncResult((Void) null);
                    });
                } catch (Throwable ignored) {
                } finally {
                    doneA.countDown();
                }
            }, "fifteenth-toNio-fail-A");
            Thread tb = new Thread(() -> {
                try {
                    f.session.execute(true, acB, () -> {
                        ran.incrementAndGet();
                        acB.setAsyncResult((Void) null);
                    });
                } catch (Throwable ignored) {
                } finally {
                    doneB.countDown();
                }
            }, "fifteenth-toNio-fail-B");
            ta.start();
            assertTrue("first register must start",
                    loop.firstEntered.await(3, TimeUnit.SECONDS));
            tb.start();
            assertFalse("second toNio must wait for the failing transition",
                    doneB.await(300, TimeUnit.MILLISECONDS));
            loop.releaseFirst.countDown();
            assertTrue(doneA.await(4, TimeUnit.SECONDS));
            assertTrue(doneB.await(4, TimeUnit.SECONDS));
            ta.join(2000);
            tb.join(2000);
            assertEquals("waiter must not attempt its own registration", 1,
                    loop.registerCalls.get());
            assertEquals("no task may run after failed toNio", 0, ran.get());
            assertNotNull("callback A must be failed", acA.getAsyncResult());
            assertFalse("callback A must be failed", acA.getAsyncResult().isSucceeded());
            assertNotNull("callback B must observe the same failed outcome", acB.getAsyncResult());
            assertFalse("callback B must be failed", acB.getAsyncResult().isSucceeded());
            assertTrue("waiter must receive the same register failure: "
                    + failureText(acB.getAsyncResult().getCause()),
                    failureText(acB.getAsyncResult().getCause()).contains("synthetic"));
            assertTrue("session must roll back to BIO", isBio(f.session));
            assertTrue("channel must be blocking again", f.clientChannel.isBlocking());
            assertNull("channel event loop must be restored", f.channel.getEventLoop());
            assertNull("session info must be rolled back", f.session.getSessionInfo());
            assertFalse("session must not stay registered",
                    scheduler.containsSession(f.session));
            assertFalse("event loop must not retain the channel",
                    eventLoopChannels(loop).containsKey(f.channel));
            assertFalse("connection must stay open after rolled back transition",
                    f.tcp.isClosed());
        }
    }
}
