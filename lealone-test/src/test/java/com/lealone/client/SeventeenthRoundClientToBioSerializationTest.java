/*
 * Seventeenth-round regression tests for ClientSession.toBio():
 * - concurrent synchronous execute/close callers share one transition outcome
 *   and never run toBio() initialization twice;
 * - synchronous BIO tasks are serialized instead of writing concurrently;
 * - pending NIO flush polling happens on the caller thread, keeping the shared
 *   scheduler responsive;
 * - a detached session info rejects new tasks instead of queueing tasks that
 *   nobody will consume.
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.SocketChannel;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.ClientScheduler.ClientSessionInfo;
import com.lealone.client.session.ClientSession;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.RunMode;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.async.AsyncResult;
import com.lealone.net.NetBuffer;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.WritableChannel.FlushResult;
import com.lealone.net.nio.NioEventLoop;
import com.lealone.net.nio.NioWritableChannel;

public class SeventeenthRoundClientToBioSerializationTest {

    private static final class BlockingFlushChannel extends NioWritableChannel {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger inputSetCalls = new AtomicInteger();
        volatile boolean armed;

        BlockingFlushChannel(ClientScheduler scheduler, SocketChannel channel) throws IOException {
            super(scheduler, channel);
        }

        @Override
        public FlushResult flushPendingWritesResult(Runnable onDrained) {
            if (armed) {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return super.flushPendingWritesResult(onDrained);
        }

        @Override
        public void setInputBuffer(NetBuffer buffer) {
            inputSetCalls.incrementAndGet();
            super.setInputBuffer(buffer);
        }
    }

    private static final class StuckFlushChannel extends NioWritableChannel {
        final CountDownLatch entered = new CountDownLatch(1);
        volatile boolean stuck = true;

        StuckFlushChannel(ClientScheduler scheduler, SocketChannel channel) throws IOException {
            super(scheduler, channel);
        }

        @Override
        public FlushResult flushPendingWritesResult(Runnable onDrained) {
            entered.countDown();
            if (stuck)
                return FlushResult.BACKPRESSURE;
            return super.flushPendingWritesResult(onDrained);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final ClientScheduler scheduler;
        final Thread schedulerThread;
        final ServerSocket server;
        final Socket peer;
        final SocketChannel clientChannel;
        final NioWritableChannel channel;
        final BlockingFlushChannel blocking;
        final StuckFlushChannel stuck;
        final TcpClientConnection tcp;
        final ConnectionInfo ci;
        final ClientSession session;

        Fixture(int sessionId, boolean stuckMode) throws Exception {
            Map<String, String> config = new HashMap<>();
            config.put("scheduler_loop_interval", "10");
            scheduler = new ClientScheduler(0, 1, config);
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
            if (stuckMode) {
                stuck = new StuckFlushChannel(scheduler, clientChannel);
                blocking = null;
                channel = stuck;
            } else {
                blocking = new BlockingFlushChannel(scheduler, clientChannel);
                stuck = null;
                channel = blocking;
            }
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
            ((NioEventLoop) scheduler.getNetEventLoop()).register(tcp);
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

    private static AsyncResult<Void> runSyncExecute(ClientSession session, Runnable task) {
        AsyncCallback<Void> ac = session.createCallback(true);
        session.execute(false, ac, () -> {
            task.run();
            ac.setAsyncResult((Void) null);
        });
        return ac.getAsyncResult();
    }

    private static void runTaskBody(AtomicInteger active, AtomicInteger maxActive,
            AtomicInteger ran) {
        int now = active.incrementAndGet();
        maxActive.accumulateAndGet(now, Math::max);
        try {
            ran.incrementAndGet();
            Thread.sleep(40L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            active.decrementAndGet();
        }
    }

    @Test(timeout = 40000)
    public void concurrentSyncExecuteUsesSingleToBioAndSerializesTasks() throws Exception {
        for (int iter = 0; iter < 3; iter++) {
            try (Fixture f = new Fixture(1701 + iter, false)) {
                f.blocking.inputSetCalls.set(0);
                f.blocking.armed = true;
                AtomicInteger active = new AtomicInteger();
                AtomicInteger maxActive = new AtomicInteger();
                AtomicInteger ran = new AtomicInteger();
                AtomicReference<AsyncResult<Void>> resultA = new AtomicReference<>();
                AtomicReference<AsyncResult<Void>> resultB = new AtomicReference<>();
                AtomicReference<Throwable> errorA = new AtomicReference<>();
                AtomicReference<Throwable> errorB = new AtomicReference<>();
                CountDownLatch doneA = new CountDownLatch(1);
                CountDownLatch doneB = new CountDownLatch(1);
                Thread ta = new Thread(() -> {
                    try {
                        resultA.set(runSyncExecute(f.session,
                                () -> runTaskBody(active, maxActive, ran)));
                    } catch (Throwable t) {
                        errorA.set(t);
                    } finally {
                        doneA.countDown();
                    }
                }, "seventeenth-toBio-A-" + iter);
                ta.start();
                assertTrue("A must enter the caller-thread flush",
                        f.blocking.entered.await(3, TimeUnit.SECONDS));
                Thread tb = new Thread(() -> {
                    try {
                        resultB.set(runSyncExecute(f.session,
                                () -> runTaskBody(active, maxActive, ran)));
                    } catch (Throwable t) {
                        errorB.set(t);
                    } finally {
                        doneB.countDown();
                    }
                }, "seventeenth-toBio-B-" + iter);
                tb.start();
                assertFalse("second sync execute must wait for the in-progress outcome",
                        doneB.await(150, TimeUnit.MILLISECONDS));

                f.blocking.release.countDown();
                assertTrue("A must finish", doneA.await(6, TimeUnit.SECONDS));
                assertTrue("B must finish", doneB.await(6, TimeUnit.SECONDS));
                ta.join(2000);
                tb.join(2000);
                assertNull("A must not throw", errorA.get());
                assertNull("B must not throw", errorB.get());
                assertNotNull(resultA.get());
                assertNotNull(resultB.get());
                assertTrue("A result failed: " + resultA.get().getCause(),
                        resultA.get().isSucceeded());
                assertTrue("B result failed: " + resultB.get().getCause(),
                        resultB.get().isSucceeded());
                assertEquals("both queued tasks must run", 2, ran.get());
                assertEquals("sync tasks must not execute concurrently", 1, maxActive.get());
                assertEquals("toBio must initialize the channel exactly once", 1,
                        f.blocking.inputSetCalls.get());
                assertTrue("session must be in BIO mode", isBio(f.session));
                assertFalse("healthy connection must stay open", f.tcp.isClosed());
                assertFalse("scheduler must not retain the detached session",
                        f.scheduler.containsSession(f.session));
                assertNull("channel event loop must be cleared in BIO mode",
                        f.channel.getEventLoop());
            }
        }
    }

    @Test(timeout = 30000)
    public void concurrentCloseDuringToBioDoesNotDoubleInitializeOrWait10s() throws Exception {
        try (Fixture f = new Fixture(1710, false)) {
            f.blocking.inputSetCalls.set(0);
            f.blocking.armed = true;
            AtomicBoolean aRan = new AtomicBoolean();
            AtomicReference<AsyncResult<Void>> aResult = new AtomicReference<>();
            AtomicReference<Throwable> aError = new AtomicReference<>();
            CountDownLatch aDone = new CountDownLatch(1);
            Thread ta = new Thread(() -> {
                try {
                    aResult.set(runSyncExecute(f.session, () -> aRan.set(true)));
                } catch (Throwable t) {
                    aError.set(t);
                } finally {
                    aDone.countDown();
                }
            }, "seventeenth-toBio-close-A");
            ta.start();
            assertTrue("execute must enter the flush phase",
                    f.blocking.entered.await(3, TimeUnit.SECONDS));

            AtomicReference<Throwable> closeError = new AtomicReference<>();
            CountDownLatch closeDone = new CountDownLatch(1);
            Thread tc = new Thread(() -> {
                try {
                    f.session.close();
                } catch (Throwable t) {
                    closeError.set(t);
                } finally {
                    closeDone.countDown();
                }
            }, "seventeenth-toBio-close");
            tc.start();
            assertFalse("close must wait for the in-progress transition outcome",
                    closeDone.await(150, TimeUnit.MILLISECONDS));

            f.blocking.release.countDown();
            assertTrue("close must not wait the 10s scheduler timeout",
                    closeDone.await(4, TimeUnit.SECONDS));
            assertTrue("execute must finish", aDone.await(5, TimeUnit.SECONDS));
            tc.join(2000);
            ta.join(2000);
            assertNull("close must not fail", closeError.get());
            assertNull("execute must not throw", aError.get());
            assertNotNull("execute must publish a result", aResult.get());
            assertFalse("close won before the switch committed", aRan.get());
            assertTrue("session must be closed", f.session.isClosed());
            assertTrue("exclusive tcp connection must be closed", f.tcp.isClosed());
            assertEquals("close must not initialize the channel during an aborted switch",
                    0, f.blocking.inputSetCalls.get());
        }
    }

    @Test(timeout = 15000)
    public void closeOnExclusiveNioSessionCompletesItsOwnToBioTransition() throws Exception {
        try (Fixture f = new Fixture(1740, false)) {
            f.blocking.inputSetCalls.set(0);
            f.blocking.armed = false;
            f.session.close();
            assertTrue("session must be closed", f.session.isClosed());
            assertTrue("exclusive tcp connection must be closed", f.tcp.isClosed());
            assertEquals("close must perform exactly one toBio transition", 1,
                    f.blocking.inputSetCalls.get());
        }
    }

    @Test(timeout = 20000)
    public void toBioFlushPollingDoesNotBlockSharedScheduler() throws Exception {
        try (Fixture f = new Fixture(1720, true)) {
            AtomicBoolean taskRan = new AtomicBoolean();
            AtomicReference<AsyncResult<Void>> result = new AtomicReference<>();
            AtomicReference<Throwable> error = new AtomicReference<>();
            CountDownLatch executeDone = new CountDownLatch(1);
            long start = System.nanoTime();
            Thread caller = new Thread(() -> {
                try {
                    result.set(runSyncExecute(f.session, () -> taskRan.set(true)));
                } catch (Throwable t) {
                    error.set(t);
                } finally {
                    executeDone.countDown();
                }
            }, "seventeenth-toBio-stuck");
            caller.start();
            assertTrue("flush loop must start on the caller thread",
                    f.stuck.entered.await(3, TimeUnit.SECONDS));

            CountDownLatch ping = new CountDownLatch(1);
            long pingStart = System.nanoTime();
            f.scheduler.handle(ping::countDown);
            assertTrue("shared scheduler must stay responsive during toBio flush polling",
                    ping.await(500, TimeUnit.MILLISECONDS));
            long pingMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - pingStart);
            assertTrue("ping must complete promptly, elapsed=" + pingMs, pingMs < 1000);
            assertFalse("sync execute must remain bounded by the flush timeout",
                    executeDone.await(150, TimeUnit.MILLISECONDS));

            assertTrue("sync execute must finish", executeDone.await(6, TimeUnit.SECONDS));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            caller.join(2000);
            assertNull("execute must not throw", error.get());
            assertNotNull("failed toBio must publish a result", result.get());
            assertFalse("toBio must fail when buffers do not drain", result.get().isSucceeded());
            assertFalse("task must not run after a failed switch", taskRan.get());
            assertFalse("failed switch must keep NIO mode", isBio(f.session));
            assertFalse("healthy connection must stay open", f.tcp.isClosed());
            assertTrue("failure must be bounded, elapsed=" + elapsedMs,
                    elapsedMs >= 1000 && elapsedMs < 5000);

            // The scheduler is still usable after the failed transition.
            CountDownLatch after = new CountDownLatch(1);
            f.scheduler.handle(after::countDown);
            assertTrue("scheduler must stay responsive after failure",
                    after.await(1000, TimeUnit.MILLISECONDS));
        }
    }

    @Test(timeout = 15000)
    public void detachedSessionInfoRejectsNewTasksInsteadOfQueueingUnattended()
            throws Exception {
        try (Fixture f = new Fixture(1730, false)) {
            f.blocking.armed = false;
            assertTrue("session must detach", f.scheduler.detachSession(f.session));
            assertFalse("detached session must not be listed", f.scheduler.containsSession(f.session));

            AtomicBoolean taskRan = new AtomicBoolean();
            AsyncCallback<Void> ac = f.session.createCallback(true);
            long start = System.nanoTime();
            f.session.execute(true, ac, () -> {
                taskRan.set(true);
                ac.setAsyncResult((Void) null);
            });
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertNotNull("task submitted to a detached session info must fail immediately",
                    ac.getAsyncResult());
            assertFalse("detached task must be failed", ac.getAsyncResult().isSucceeded());
            assertFalse("detached task must not run", taskRan.get());
            assertTrue("rejection must not wait for a scheduler timeout, elapsed=" + elapsedMs,
                    elapsedMs < 1500);

            Field tasksField = ClientSessionInfo.class.getDeclaredField("tasks");
            tasksField.setAccessible(true);
            Collection<?> tasks = (Collection<?>) tasksField.get(f.session.getSessionInfo());
            assertTrue("no unattended task may be left queued in the detached info",
                    tasks.isEmpty());
        }
    }
}
