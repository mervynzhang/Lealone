/*
 * Thirteenth-round audit regression tests: NioWritableChannel.close() from a
 * non-event-loop thread must be dispatched to the scheduler/event loop and be
 * safe against concurrent event-loop writes; when dispatch times out the safe
 * fallback only closes the underlying socket/channel and must not touch the
 * event loop's internal channels/buffers/selector. Also covers NioEventLoop
 * batch write IOException propagation to the client connection.
 */
package com.lealone.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.ClientScheduler;
import com.lealone.db.DataBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.nio.NioEventLoop;
import com.lealone.net.nio.NioWritableChannel;

public class ThirteenthRoundClientNioCloseSafeTest {

    private static final class Fixture implements AutoCloseable {
        final ClientScheduler scheduler;
        final Thread schedulerThread;
        final ServerSocket server;
        final Socket peer;
        final SocketChannel client;
        final NioWritableChannel channel;
        final TcpClientConnection tcp;
        final NioEventLoop eventLoop;

        Fixture(boolean start) throws Exception {
            Map<String, String> config = new HashMap<>();
            config.put("scheduler_loop_interval", "5");
            scheduler = new ClientScheduler(0, 1, config);
            schedulerThread = scheduler.getThread();
            schedulerThread.setDaemon(true);
            server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
            client = SocketChannel.open(server.getLocalSocketAddress());
            peer = server.accept();
            client.configureBlocking(false);
            client.socket().setTcpNoDelay(true);
            peer.setTcpNoDelay(true);
            eventLoop = (NioEventLoop) scheduler.getNetEventLoop();
            channel = new NioWritableChannel(scheduler, client);
            tcp = new TcpClientConnection(channel, null, 4, true, scheduler.getInputBuffer(),
                    scheduler.getOutputBuffer());
            tcp.setInetSocketAddress(
                    new InetSocketAddress(InetAddress.getLoopbackAddress(), server.getLocalPort()));
            channel.setAsyncConnection(tcp);
            channel.setInputBuffer(scheduler.getInputBuffer());
            eventLoop.register(tcp);
            if (start)
                scheduler.start();
        }

        @SuppressWarnings("unchecked")
        Map<WritableChannel, WritableChannel> channels() throws Exception {
            Field field = NioEventLoop.class.getDeclaredField("channels");
            field.setAccessible(true);
            return (Map<WritableChannel, WritableChannel>) field.get(eventLoop);
        }

        @Override
        public void close() throws Exception {
            try {
                channel.close();
            } catch (Throwable ignored) {
            }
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
                client.close();
            } catch (Throwable ignored) {
            }
            try {
                server.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition, long timeoutMs)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean())
                return;
            Thread.sleep(10L);
        }
    }

    @Test(timeout = 20000)
    public void concurrentExternalCloseWhileEventLoopWritesIsSafe() throws Exception {
        try (Fixture f = new Fixture(true)) {
            final byte[] payload = new byte[64];
            final CountDownLatch loopStarted = new CountDownLatch(1);
            final AtomicReference<Throwable> loopError = new AtomicReference<>();
            f.scheduler.handle(() -> {
                loopStarted.countDown();
                try {
                    for (int i = 0; i < 5000 && !f.channel.isClosed(); i++) {
                        NetBuffer nb = new NetBuffer(DataBuffer.createDirect());
                        nb.appendBytes(payload, 0, payload.length);
                        WritableBuffer wb = nb.createWritableBuffer(0, payload.length);
                        f.eventLoop.write(f.channel, wb);
                        if ((i & 7) == 0)
                            Thread.yield();
                    }
                } catch (Throwable t) {
                    loopError.set(t);
                }
            });
            assertTrue(loopStarted.await(2000, TimeUnit.MILLISECONDS));

            final int closeThreads = 8;
            final CyclicBarrier barrier = new CyclicBarrier(closeThreads);
            final AtomicReference<Throwable> closeError = new AtomicReference<>();
            Thread[] threads = new Thread[closeThreads];
            for (int i = 0; i < closeThreads; i++) {
                threads[i] = new Thread(() -> {
                    try {
                        barrier.await(2, TimeUnit.SECONDS);
                        f.channel.close();
                    } catch (Throwable t) {
                        closeError.set(t);
                    }
                }, "thirteenth-nio-close-" + i);
                threads[i].start();
            }
            for (Thread t : threads) {
                t.join(3000);
                assertFalse("close thread must not hang", t.isAlive());
            }
            assertNullThrowable(closeError.get());
            assertTrue("channel must be marked closed immediately", f.channel.isClosed());
            waitUntil(() -> {
                try {
                    return !f.channels().containsKey(f.channel);
                } catch (Exception e) {
                    return false;
                }
            }, 3000);
            assertFalse("event loop must remove the closed channel from its map",
                    f.channels().containsKey(f.channel));
            assertNullThrowable(loopError.get());
            assertTrue("scheduler thread must stay alive", f.schedulerThread.isAlive());
            assertEquals(0, f.scheduler.getLoad());
        }
    }

    @Test(timeout = 20000)
    public void closeDispatchTimeoutFallbackDoesNotTouchEventLoopInternals() throws Exception {
        try (Fixture f = new Fixture(true)) {
            CountDownLatch blocked = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            f.scheduler.handle(() -> {
                blocked.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue("blocking task must run on scheduler thread",
                    blocked.await(2000, TimeUnit.MILLISECONDS));
            assertTrue("channel must be tracked before close", f.channels().containsKey(f.channel));

            long start = System.nanoTime();
            f.channel.close();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue("cross-thread close must wait boundedly before safe fallback, elapsed="
                    + elapsedMs, elapsedMs >= 100 && elapsedMs < 3000);
            assertTrue("channel must report closed immediately", f.channel.isClosed());
            assertFalse("safe fallback must close the underlying socket channel", f.client.isOpen());
            assertTrue("fallback must not directly mutate event loop channels map",
                    f.channels().containsKey(f.channel));

            release.countDown();
            waitUntil(() -> {
                try {
                    return !f.channels().containsKey(f.channel);
                } catch (Exception e) {
                    return false;
                }
            }, 3000);
            assertFalse("event loop must finish removing the channel after unblocking",
                    f.channels().containsKey(f.channel));
            assertTrue("scheduler thread must stay alive", f.schedulerThread.isAlive());
        }
    }

    @Test(timeout = 20000)
    public void batchWriteIOExceptionSetsPendingExceptionAndClosesChannel() throws Exception {
        // Drive NioEventLoop.write() directly and substitute a closed SocketChannel
        // for the writable channel's socket so batchWrite deterministically gets an
        // IOException (ClosedChannelException) while the selection key stays valid.
        try (Fixture f = new Fixture(false)) {
            SocketChannel closedChannel = SocketChannel.open();
            closedChannel.close();
            Field channelField = NioWritableChannel.class.getDeclaredField("channel");
            channelField.setAccessible(true);
            channelField.set(f.channel, closedChannel);

            byte[] payload = new byte[1024];
            NetBuffer out = f.scheduler.getOutputBuffer();
            out.appendBytes(payload, 0, payload.length);
            WritableBuffer wb = out.createWritableBuffer(0, payload.length);
            f.channel.addBuffer(wb);
            f.eventLoop.write();

            assertNotNull("batch write failure must set pendingException",
                    f.tcp.getPendingException());
            assertTrue("batch write failure must be an IOException",
                    f.tcp.getPendingException() instanceof java.io.IOException);
            assertTrue("batch write failure must close the channel", f.channel.isClosed());
            assertFalse("failed channel must be removed from event loop channels",
                    f.channels().containsKey(f.channel));
        }
    }

    private static void assertNullThrowable(Throwable t) {
        if (t != null)
            throw new AssertionError("unexpected failure", t);
    }
}
