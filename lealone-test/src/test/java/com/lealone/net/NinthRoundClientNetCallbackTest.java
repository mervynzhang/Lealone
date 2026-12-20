/*
 * Ninth-round audit regression test: TcpClientConnection response waiter interrupt
 * handling and decided-latch release ordering before blocking failure callbacks.
 */
package com.lealone.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.session.Session;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.server.protocol.AckAsyncCallback;
import com.lealone.server.protocol.Packet;
import com.lealone.server.protocol.PacketType;
import com.lealone.server.protocol.statement.StatementUpdateAck;

public class NinthRoundClientNetCallbackTest {

    private static final class TestChannel implements WritableChannel {
        final boolean bio;
        volatile boolean closed;

        TestChannel(boolean bio) {
            this.bio = bio;
        }

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19211;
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
            buffer.recycle();
        }
    }

    private static final class UpdatePacket implements Packet {
        @Override
        public PacketType getType() {
            return PacketType.STATEMENT_UPDATE;
        }

        @Override
        public PacketType getAckType() {
            return PacketType.STATEMENT_UPDATE_ACK;
        }

        @Override
        public void encode(NetOutputStream out, int version) {
        }
    }

    private static Session fakeSession(final int networkTimeout) {
        return (Session) Proxy.newProxyInstance(
                NinthRoundClientNetCallbackTest.class.getClassLoader(),
                new Class<?>[] { Session.class }, (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getNetworkTimeout".equals(name))
                        return networkTimeout;
                    if ("getProtocolVersion".equals(name))
                        return Constants.TCP_PROTOCOL_VERSION_CURRENT;
                    if ("getId".equals(name))
                        return 1;
                    if ("isClosed".equals(name))
                        return false;
                    if ("checkClosed".equals(name))
                        return null;
                    Class<?> rt = method.getReturnType();
                    if (!rt.isPrimitive())
                        return null;
                    if (rt == boolean.class)
                        return false;
                    if (rt == int.class)
                        return 0;
                    if (rt == long.class)
                        return 0L;
                    return null;
                });
    }

    private static TcpClientConnection newConnection(boolean shared) {
        NetBuffer in = new NetBuffer(DataBuffer.createDirect());
        NetBuffer out = new NetBuffer(DataBuffer.createDirect());
        TcpClientConnection conn = new TcpClientConnection(new TestChannel(false), null, 4, shared,
                in, out);
        conn.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19211));
        return conn;
    }

    private static NetBuffer responseBuffer(int packetId, int status, int updateCount) {
        NetBuffer buffer = new NetBuffer(DataBuffer.createDirect());
        buffer.appendByte(TransferOutputStream.RESPONSE);
        buffer.appendInt(packetId);
        buffer.appendInt(status);
        buffer.appendInt(updateCount);
        buffer.flip();
        return buffer;
    }

    private static void awaitThreadState(Thread thread, Thread.State state, long timeoutMs)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (thread.getState() == state)
                return;
            Thread.sleep(5L);
        }
        assertEquals("thread did not reach state " + state, state, thread.getState());
    }

    private static void awaitLatchIgnoringInterrupts(CountDownLatch latch) {
        while (true) {
            try {
                latch.await();
                return;
            } catch (InterruptedException ignored) {
                // keep waiting for the test orchestration point
            }
        }
    }

    @Test(timeout = 10000)
    public void claimResponseCallbackInterruptDoesNotDropResponse() throws Exception {
        TcpClientConnection conn = newConnection(true);
        CountDownLatch checkEntered = new CountDownLatch(1);
        CountDownLatch releaseCheck = new CountDownLatch(1);
        AtomicInteger completions = new AtomicInteger();
        AtomicReference<AsyncResult<Integer>> resultRef = new AtomicReference<>();
        AckAsyncCallback<Integer, StatementUpdateAck> cb = new AckAsyncCallback<>(
                new UpdatePacket(), ack -> ack.updateCount, fakeSession(5000)) {
            @Override
            public void checkTimeout(long currentTime) {
                checkEntered.countDown();
                awaitLatchIgnoringInterrupts(releaseCheck);
                super.checkTimeout(currentTime);
            }
        };
        cb.onComplete(ar -> {
            completions.incrementAndGet();
            resultRef.set(ar);
        });
        int packetId = 311;
        conn.addAsyncCallback(packetId, cb);

        AtomicReference<Throwable> timeoutError = new AtomicReference<>();
        Thread timeoutThread = new Thread(() -> {
            try {
                conn.checkTimeout(System.currentTimeMillis());
            } catch (Throwable t) {
                timeoutError.set(t);
            }
        }, "ninth-round-check-timeout");
        timeoutThread.setDaemon(true);
        timeoutThread.start();
        assertTrue("timeout check did not enter", checkEntered.await(2, TimeUnit.SECONDS));

        AtomicReference<Throwable> responseError = new AtomicReference<>();
        AtomicBoolean interruptedAfterResponse = new AtomicBoolean();
        Thread responseThread = new Thread(() -> {
            try {
                conn.handle(responseBuffer(packetId, Session.STATUS_OK, 55), false);
            } catch (Throwable t) {
                responseError.set(t);
            } finally {
                interruptedAfterResponse.set(Thread.currentThread().isInterrupted());
            }
        }, "ninth-round-response");
        responseThread.setDaemon(true);
        responseThread.start();
        awaitThreadState(responseThread, Thread.State.WAITING, 2000);

        responseThread.interrupt();
        Thread.sleep(100L);
        assertTrue("interrupted response waiter must keep waiting for the timeout decision",
                responseThread.isAlive());
        assertEquals("response must not complete before timeout decision", 0,
                completions.get());

        releaseCheck.countDown();
        timeoutThread.join(2000);
        responseThread.join(2000);
        assertFalse("timeout thread did not finish", timeoutThread.isAlive());
        assertFalse("response thread did not finish", responseThread.isAlive());
        assertNull("timeout thread failed: " + timeoutError.get(), timeoutError.get());
        assertNull("response thread failed: " + responseError.get(), responseError.get());
        assertEquals("response must complete exactly once", 1, completions.get());
        assertNotNull(resultRef.get());
        assertTrue("response must win when timeout has not expired", resultRef.get().isSucceeded());
        assertEquals(Integer.valueOf(55), resultRef.get().getResult());
        assertTrue("interrupt status must be restored when the waiter returns",
                interruptedAfterResponse.get());
        conn.close();
    }

    @Test(timeout = 10000)
    public void decidedReleasedBeforeBlockingFailureCallbackWaiterReturns() throws Exception {
        TcpClientConnection conn = newConnection(true);
        CountDownLatch checkEntered = new CountDownLatch(1);
        CountDownLatch releaseCheck = new CountDownLatch(1);
        CountDownLatch handlerEntered = new CountDownLatch(1);
        CountDownLatch releaseHandler = new CountDownLatch(1);
        AtomicInteger completions = new AtomicInteger();
        AckAsyncCallback<Integer, StatementUpdateAck> cb = new AckAsyncCallback<>(
                new UpdatePacket(), ack -> ack.updateCount, fakeSession(5000)) {
            @Override
            public void checkTimeout(long currentTime) {
                checkEntered.countDown();
                awaitLatchIgnoringInterrupts(releaseCheck);
                super.checkTimeout(currentTime);
            }
        };
        cb.onComplete(ar -> {
            completions.incrementAndGet();
            handlerEntered.countDown();
            awaitLatchIgnoringInterrupts(releaseHandler);
        });
        int packetId = 312;
        conn.addAsyncCallback(packetId, cb);

        AtomicReference<Throwable> timeoutError = new AtomicReference<>();
        Thread timeoutThread = new Thread(() -> {
            try {
                conn.checkTimeout(System.currentTimeMillis());
            } catch (Throwable t) {
                timeoutError.set(t);
            }
        }, "ninth-round-blocked-callback-timeout");
        timeoutThread.setDaemon(true);
        timeoutThread.start();
        assertTrue("timeout check did not enter", checkEntered.await(2, TimeUnit.SECONDS));

        AtomicReference<Throwable> responseError = new AtomicReference<>();
        Thread responseThread = new Thread(() -> {
            try {
                conn.handle(responseBuffer(packetId, Session.STATUS_OK, 99), false);
            } catch (Throwable t) {
                responseError.set(t);
            }
        }, "ninth-round-failure-response-waiter");
        responseThread.setDaemon(true);
        responseThread.start();
        awaitThreadState(responseThread, Thread.State.WAITING, 2000);

        // Make the timeout check complete the callback with a failure after it
        // returns from checkTimeout().
        conn.failAsyncCallback(packetId, cb, new RuntimeException("synthetic failure"));
        releaseCheck.countDown();
        assertTrue("failure callback did not start", handlerEntered.await(2, TimeUnit.SECONDS));

        // The response waiter must be released before the blocking failure handler
        // finishes; otherwise a slow callback stalls response dispatch threads.
        responseThread.join(1000);
        assertFalse("response waiter must not be blocked by failure callback",
                responseThread.isAlive());
        assertTrue("failure callback should still be blocked", timeoutThread.isAlive());
        assertEquals("failure completion must be counted before handler returns", 1,
                completions.get());

        releaseHandler.countDown();
        timeoutThread.join(2000);
        assertFalse("timeout thread did not finish", timeoutThread.isAlive());
        assertNull("timeout thread failed: " + timeoutError.get(), timeoutError.get());
        assertNull("response thread failed: " + responseError.get(), responseError.get());
        assertEquals("callback must complete exactly once", 1, completions.get());
        assertNotNull(cb.getAsyncResult());
        assertTrue(cb.getAsyncResult().isFailed());
        conn.close();
    }
}
