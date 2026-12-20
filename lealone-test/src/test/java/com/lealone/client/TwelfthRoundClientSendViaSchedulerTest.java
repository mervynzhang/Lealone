/*
 * Twelfth-round audit regression tests for sendViaScheduler state handling:
 * wakeUp failure after the task is RUNNING must not finish caller state/fail the
 * send, timeout while RUNNING must return/observe the running task instead of
 * failing a packet still being encoded, quarantined sends still run onFinished,
 * and dispatch waiting is independent from the ack networkTimeout.
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.session.ClientSession;
import com.lealone.common.exceptions.DbException;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.RunMode;
import com.lealone.db.async.Future;
import com.lealone.db.session.Session;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.TransferOutputStream;
import com.lealone.net.WritableChannel;
import com.lealone.server.protocol.AckPacket;
import com.lealone.server.protocol.PacketType;
import com.lealone.server.protocol.session.SessionCancelStatement;
import com.lealone.server.protocol.statement.StatementUpdate;
import com.lealone.server.protocol.statement.StatementUpdateAck;

public class TwelfthRoundClientSendViaSchedulerTest {

    private static final int SESSION_ID = 79;
    private static final String DISPATCH_TIMEOUT_PROPERTY = "lealone.client.send_dispatch_timeout_ms";

    private static final class CaptureChannel implements WritableChannel {
        final boolean bio;
        volatile boolean closed;
        volatile Runnable beforeWrite;
        volatile boolean respondToStatementUpdate;
        volatile TcpClientConnection tcp;
        final List<byte[]> writes = new CopyOnWriteArrayList<>();
        final List<Thread> writerThreads = new CopyOnWriteArrayList<>();
        final Object writeLock = new Object();

        CaptureChannel(boolean bio) {
            this.bio = bio;
        }

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19300;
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
            return bio;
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
            Runnable hook = beforeWrite;
            if (hook != null)
                hook.run();
            ByteBuffer bb = buffer.getByteBuffer().duplicate();
            byte[] copy = new byte[bb.remaining()];
            bb.get(copy);
            buffer.recycle();
            writes.add(copy);
            writerThreads.add(Thread.currentThread());
            synchronized (writeLock) {
                writeLock.notifyAll();
            }
            if (respondToStatementUpdate)
                respondIfNeeded(copy);
        }

        private void respondIfNeeded(byte[] request) {
            ByteBuffer bb = ByteBuffer.wrap(request).order(ByteOrder.BIG_ENDIAN);
            bb.getInt();
            bb.get();
            int packetId = bb.getInt();
            int type = bb.getInt();
            if (type == PacketType.STATEMENT_UPDATE.value) {
                NetBuffer response = new NetBuffer(DataBuffer.createDirect());
                response.appendByte(TransferOutputStream.RESPONSE);
                response.appendInt(packetId);
                response.appendInt(Session.STATUS_OK);
                response.appendInt(7); // StatementUpdateAck.updateCount
                response.flip();
                TcpClientConnection conn = tcp;
                if (conn != null)
                    conn.handle(response, true);
            }
        }

        void awaitWrites(int expected, long timeoutMs) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            synchronized (writeLock) {
                while (writes.size() < expected) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0L)
                        break;
                    long millis = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining));
                    writeLock.wait(Math.min(millis, 50L));
                }
            }
            assertTrue("expected " + expected + " writes, got " + writes.size(),
                    writes.size() >= expected);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final ClientScheduler scheduler;
        final CaptureChannel channel;
        final TcpClientConnection tcp;
        final ConnectionInfo ci;
        final ClientSession session;

        Fixture(ClientScheduler scheduler, CaptureChannel channel, boolean shared,
                boolean startScheduler) throws Exception {
            this.scheduler = scheduler;
            this.channel = channel;
            channel.tcp = null;
            tcp = new TcpClientConnection(channel, null, 4, shared, scheduler.getInputBuffer(),
                    scheduler.getOutputBuffer());
            tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19300));
            channel.tcp = tcp;
            ci = new ConnectionInfo(
                    "jdbc:lealone:tcp://127.0.0.1:19300/lealone?user=root&password=");
            session = newSession(tcp, ci, "127.0.0.1:19300", SESSION_ID);
            session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
            session.setAutoCommit(true);
            session.setRunMode(RunMode.CLIENT_SERVER);
            session.setScheduler(scheduler);
            scheduler.addSession(session);
            assertTrue(tcp.addSession(SESSION_ID, session));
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
            Thread thread = scheduler.getThread();
            if (thread != null && thread.isAlive())
                thread.join(2000);
            channel.close();
        }
    }

    private static ClientSession newSession(TcpClientConnection tcp, ConnectionInfo ci, String server,
            int id) throws Exception {
        Constructor<ClientSession> ctor = ClientSession.class.getDeclaredConstructor(
                TcpClientConnection.class, ConnectionInfo.class, String.class, int.class);
        ctor.setAccessible(true);
        return ctor.newInstance(tcp, ci, server, id);
    }

    private static Map<String, String> schedulerConfig() {
        Map<String, String> config = new HashMap<>();
        config.put("scheduler_loop_interval", "5");
        return config;
    }

    private static Fixture newRunningFixture(CaptureChannel channel) throws Exception {
        ClientScheduler scheduler = new ClientScheduler(0, 1, schedulerConfig());
        return new Fixture(scheduler, channel, true, true);
    }

    private static final class WakeUpThrowingScheduler extends ClientScheduler {
        final CountDownLatch writeStarted;
        final CountDownLatch wakeUpFailed = new CountDownLatch(1);
        private boolean failNext = true;

        WakeUpThrowingScheduler(Map<String, String> config, CountDownLatch writeStarted) {
            super(0, 1, config);
            this.writeStarted = writeStarted;
        }

        @Override
        public void wakeUp() {
            if (failNext) {
                failNext = false;
                try {
                    writeStarted.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                wakeUpFailed.countDown();
                throw new RuntimeException("synthetic wakeup failure");
            }
            super.wakeUp();
        }
    }

    @Test(timeout = 15000)
    public void wakeUpFailureWhileVoidTaskRunningDoesNotFinishEarlyOrFailSend()
            throws Exception {
        CountDownLatch writeStarted = new CountDownLatch(1);
        CountDownLatch releaseWrite = new CountDownLatch(1);
        CaptureChannel channel = new CaptureChannel(false);
        channel.beforeWrite = () -> {
            writeStarted.countDown();
            try {
                releaseWrite.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        WakeUpThrowingScheduler scheduler = new WakeUpThrowingScheduler(schedulerConfig(),
                writeStarted);
        try (Fixture f = new Fixture(scheduler, channel, true, true)) {
            List<String> events = new CopyOnWriteArrayList<>();
            AtomicInteger finished = new AtomicInteger();
            AtomicInteger finishedWhileBlocked = new AtomicInteger(-1);
            Thread releaser = new Thread(() -> {
                try {
                    if (!scheduler.wakeUpFailed.await(3, TimeUnit.SECONDS))
                        return;
                    Thread.sleep(200L);
                    finishedWhileBlocked.set(finished.get());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    releaseWrite.countDown();
                }
            }, "twelfth-wakeup-releaser");
            releaser.start();
            Throwable failure = null;
            Future<Object> future = null;
            try {
                future = f.session.<Object, AckPacket>send(new SessionCancelStatement(1), null,
                        () -> events.add("encoded"), () -> {
                            events.add("finished");
                            finished.incrementAndGet();
                        });
            } catch (Throwable t) {
                failure = t;
            }
            releaser.join(3000);
            assertNull("wakeUp failure after task started must not fail the send: " + failure,
                    failure);
            assertNull("VOID send that completed normally returns null", future);
            assertEquals("onFinished must not run while encode is still in progress", 0,
                    finishedWhileBlocked.get());
            assertEquals(1, finished.get());
            assertEquals(Arrays.asList("encoded", "finished"), events);
            assertEquals(1, channel.writes.size());
        }
    }

    @Test(timeout = 15000)
    public void wakeUpFailureWhileAckTaskRunningReturnsDirectFuture() throws Exception {
        CountDownLatch writeStarted = new CountDownLatch(1);
        CountDownLatch releaseWrite = new CountDownLatch(1);
        CaptureChannel channel = new CaptureChannel(false);
        channel.respondToStatementUpdate = true;
        channel.beforeWrite = () -> {
            writeStarted.countDown();
            try {
                releaseWrite.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        WakeUpThrowingScheduler scheduler = new WakeUpThrowingScheduler(schedulerConfig(),
                writeStarted);
        try (Fixture f = new Fixture(scheduler, channel, true, true)) {
            List<String> events = new CopyOnWriteArrayList<>();
            AtomicInteger finished = new AtomicInteger();
            AtomicInteger finishedWhileBlocked = new AtomicInteger(-1);
            Thread releaser = new Thread(() -> {
                try {
                    if (!scheduler.wakeUpFailed.await(3, TimeUnit.SECONDS))
                        return;
                    Thread.sleep(200L);
                    finishedWhileBlocked.set(finished.get());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    releaseWrite.countDown();
                }
            }, "twelfth-wakeup-ack-releaser");
            releaser.start();
            Future<Integer> future = f.session.<Integer, StatementUpdateAck>send(
                    new StatementUpdate("UPDATE T SET X=1"),
                    (StatementUpdateAck ack) -> ack.updateCount, () -> events.add("encoded"),
                    () -> {
                        events.add("finished");
                        finished.incrementAndGet();
                    });
            releaser.join(3000);
            assertEquals(0, finishedWhileBlocked.get());
            assertEquals(Integer.valueOf(7), future.get(2000));
            assertEquals(1, finished.get());
            assertEquals(Arrays.asList("encoded", "finished"), events);
            assertEquals(1, channel.writes.size());
        }
    }

    @Test(timeout = 15000)
    public void timeoutWhileVoidTaskRunningReturnsFutureInsteadOfFailingPacket()
            throws Exception {
        String previous = System.setProperty(DISPATCH_TIMEOUT_PROPERTY, "250");
        try {
            CountDownLatch writeStarted = new CountDownLatch(1);
            CountDownLatch releaseWrite = new CountDownLatch(1);
            CaptureChannel channel = new CaptureChannel(false);
            channel.beforeWrite = () -> {
                writeStarted.countDown();
                try {
                    releaseWrite.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };
            try (Fixture f = newRunningFixture(channel)) {
                f.session.setNetworkTimeout(100);
                AtomicInteger encoded = new AtomicInteger();
                AtomicInteger finished = new AtomicInteger();
                Future<Object> future = f.session.<Object, AckPacket>send(
                        new SessionCancelStatement(1), null, encoded::incrementAndGet,
                        finished::incrementAndGet);
                assertNotNull("timeout while RUNNING must return a future, not fail the caller",
                        future);
                assertEquals("packet must still be encoding when dispatch timeout fires", 0,
                        finished.get());
                assertTrue("task should have reached the network write",
                        writeStarted.await(1000, TimeUnit.MILLISECONDS));
                assertEquals(0, encoded.get());
                assertTrue(channel.writes.isEmpty());
                releaseWrite.countDown();
                assertNull(future.get(2000));
                assertEquals(1, encoded.get());
                assertEquals(1, finished.get());
                assertEquals(1, channel.writes.size());
            }
        } finally {
            restoreProperty(previous);
        }
    }

    @Test(timeout = 15000)
    public void timeoutWhileAckTaskRunningReturnsFutureThatCompletes() throws Exception {
        String previous = System.setProperty(DISPATCH_TIMEOUT_PROPERTY, "250");
        try {
            CountDownLatch writeStarted = new CountDownLatch(1);
            CountDownLatch releaseWrite = new CountDownLatch(1);
            CaptureChannel channel = new CaptureChannel(false);
            channel.respondToStatementUpdate = true;
            channel.beforeWrite = () -> {
                writeStarted.countDown();
                try {
                    releaseWrite.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };
            try (Fixture f = newRunningFixture(channel)) {
                f.session.setNetworkTimeout(100);
                AtomicInteger finished = new AtomicInteger();
                Future<Integer> future = f.session.<Integer, StatementUpdateAck>send(
                        new StatementUpdate("UPDATE T SET X=1"),
                        (StatementUpdateAck ack) -> ack.updateCount, () -> {
                        }, finished::incrementAndGet);
                assertNotNull("ack send timeout while RUNNING must return a future", future);
                assertTrue(writeStarted.await(1000, TimeUnit.MILLISECONDS));
                assertEquals("onFinished must wait for the running encode", 0, finished.get());
                AtomicInteger completions = new AtomicInteger();
                java.util.concurrent.CountDownLatch completionLatch = new java.util.concurrent.CountDownLatch(1);
                AtomicReference<Throwable> earlyFailure = new AtomicReference<>();
                future.onComplete(ar -> {
                    completions.incrementAndGet();
                    completionLatch.countDown();
                });
                future.onFailure(earlyFailure::set);
                assertEquals("timed-out caller must not observe a synthetic completion", 0,
                        completions.get());
                assertNull("timed-out caller must not observe a synthetic failure",
                        earlyFailure.get());
                releaseWrite.countDown();
                assertEquals(Integer.valueOf(7), future.get(2000));
                assertTrue("onComplete handler must run after result publication",
                        completionLatch.await(2, TimeUnit.SECONDS));
                assertEquals(1, finished.get());
                assertEquals(1, completions.get());
                assertEquals(1, channel.writes.size());
            }
        } finally {
            restoreProperty(previous);
        }
    }

    private static void restoreProperty(String previous) {
        if (previous == null)
            System.clearProperty(DISPATCH_TIMEOUT_PROPERTY);
        else
            System.setProperty(DISPATCH_TIMEOUT_PROPERTY, previous);
    }

    @Test(timeout = 15000)
    public void smallNetworkTimeoutDoesNotShortenDispatchWaitForHealthyScheduler()
            throws Exception {
        String previous = System.clearProperty(DISPATCH_TIMEOUT_PROPERTY);
        try {
            CaptureChannel channel = new CaptureChannel(false);
            channel.beforeWrite = () -> {
                try {
                    Thread.sleep(300L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };
            try (Fixture f = newRunningFixture(channel)) {
                f.session.setNetworkTimeout(50);
                AtomicInteger finished = new AtomicInteger();
                long start = System.nanoTime();
                Future<Object> future = f.session.<Object, AckPacket>send(
                        new SessionCancelStatement(1), null, null, finished::incrementAndGet);
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                assertNull("send should complete normally, not dispatch-timeout", future);
                assertTrue("dispatch must wait for the healthy scheduler, elapsed=" + elapsedMs,
                        elapsedMs >= 250);
                assertTrue("dispatch should be bounded near the task time, elapsed=" + elapsedMs,
                        elapsedMs < 1800);
                assertEquals(1, finished.get());
                assertEquals(1, channel.writes.size());
            }
        } finally {
            restoreProperty(previous);
        }
    }

    @Test(timeout = 15000)
    public void ackTimeoutStillUsesNetworkTimeout() throws Exception {
        CaptureChannel channel = new CaptureChannel(false);
        try (Fixture f = newRunningFixture(channel)) {
            f.session.setNetworkTimeout(50);
            Future<Integer> future = f.session.<Integer, StatementUpdateAck>send(
                    new StatementUpdate("UPDATE T SET X=1"),
                    (StatementUpdateAck ack) -> ack.updateCount);
            channel.awaitWrites(1, 2000);
            f.tcp.checkTimeout(System.currentTimeMillis() + 1000L);
            Throwable failure = null;
            try {
                future.get(1000);
            } catch (Throwable t) {
                failure = t;
            }
            assertNotNull("ack timeout must still use networkTimeout", failure);
            String text = String.valueOf(failure) + " / "
                    + String.valueOf(failure.getCause());
            assertTrue("unexpected ack timeout failure: " + text,
                    text.contains("ack timeout") || text.contains("network timeout")
                            || text.contains("Timeout"));
        }
    }

    @Test(timeout = 15000)
    public void quarantinedSendRunsOnFinishedBeforeThrowing() throws Exception {
        CaptureChannel channel = new CaptureChannel(false);
        try (Fixture f = newRunningFixture(channel)) {
            Method quarantine = ClientSession.class.getDeclaredMethod("quarantine",
                    String.class);
            quarantine.setAccessible(true);
            quarantine.invoke(f.session, "twelfth-quarantine");
            AtomicInteger encoded = new AtomicInteger();
            AtomicInteger finished = new AtomicInteger();
            Throwable failure = null;
            try {
                f.session.<Object, AckPacket>send(new SessionCancelStatement(1), null,
                        encoded::incrementAndGet, finished::incrementAndGet);
                fail("quarantined send must throw");
            } catch (Throwable t) {
                failure = t;
            }
            assertTrue("quarantined send must throw DbException", failure instanceof DbException);
            assertEquals("early quarantine throw must still run onFinished exactly once", 1,
                    finished.get());
            assertEquals(0, encoded.get());
            assertTrue(channel.writes.isEmpty());
        }
    }
}
