/*
 * Tenth-round audit regression test: removing a callback while checkTimeout owns it
 * must release the decided latch, preserve the response waiter's interrupt status
 * and leave the explicitly removed callback uncompleted.
 */
package com.lealone.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
import com.lealone.db.session.Session;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.server.protocol.AckAsyncCallback;
import com.lealone.server.protocol.Packet;
import com.lealone.server.protocol.PacketType;
import com.lealone.server.protocol.statement.StatementUpdateAck;

public class TenthRoundClientCallbackGapTest {

    private static final class TestChannel implements WritableChannel {
        volatile boolean closed;

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19215;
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

    private static Session fakeSession() {
        return (Session) Proxy.newProxyInstance(
                TenthRoundClientCallbackGapTest.class.getClassLoader(),
                new Class<?>[] { Session.class }, (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getNetworkTimeout".equals(name))
                        return 5000;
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
    public void removeDuringTimeoutCheckReleasesInterruptedResponseWaiterWithoutCompletion()
            throws Exception {
        NetBuffer in = new NetBuffer(DataBuffer.createDirect());
        NetBuffer out = new NetBuffer(DataBuffer.createDirect());
        TcpClientConnection conn = new TcpClientConnection(new TestChannel(), null, 4, true, in,
                out);
        conn.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19215));

        CountDownLatch checkEntered = new CountDownLatch(1);
        CountDownLatch releaseCheck = new CountDownLatch(1);
        AtomicInteger completions = new AtomicInteger();
        AckAsyncCallback<Integer, StatementUpdateAck> cb = new AckAsyncCallback<>(
                new UpdatePacket(), ack -> ack.updateCount, fakeSession()) {
            @Override
            public void checkTimeout(long currentTime) {
                checkEntered.countDown();
                awaitLatchIgnoringInterrupts(releaseCheck);
                super.checkTimeout(currentTime);
            }
        };
        cb.onComplete(ar -> completions.incrementAndGet());
        int packetId = 413;
        conn.addAsyncCallback(packetId, cb);

        AtomicReference<Throwable> timeoutError = new AtomicReference<>();
        Thread timeoutThread = new Thread(() -> {
            try {
                conn.checkTimeout(System.currentTimeMillis());
            } catch (Throwable t) {
                timeoutError.set(t);
            }
        }, "tenth-round-remove-timeout");
        timeoutThread.setDaemon(true);
        timeoutThread.start();
        assertTrue("timeout check did not enter", checkEntered.await(2, TimeUnit.SECONDS));

        AtomicReference<Throwable> responseError = new AtomicReference<>();
        AtomicBoolean interruptedAfterResponse = new AtomicBoolean();
        Thread responseThread = new Thread(() -> {
            try {
                conn.handle(responseBuffer(packetId, Session.STATUS_OK, 66), false);
            } catch (Throwable t) {
                responseError.set(t);
            } finally {
                interruptedAfterResponse.set(Thread.currentThread().isInterrupted());
            }
        }, "tenth-round-remove-response");
        responseThread.setDaemon(true);
        responseThread.start();
        awaitThreadState(responseThread, Thread.State.WAITING, 2000);

        // Explicitly remove the callback while checkTimeout owns it, then interrupt
        // the response waiter. The waiter must keep waiting until the timeout check
        // counts down the decided latch, then return without claiming the removed
        // callback and with its interrupt status restored.
        conn.removeAsyncCallback(packetId);
        responseThread.interrupt();
        Thread.sleep(100L);
        assertTrue("interrupted response waiter must await timeout decision",
                responseThread.isAlive());
        assertEquals(0, completions.get());

        releaseCheck.countDown();
        timeoutThread.join(2000);
        responseThread.join(2000);
        assertFalse("timeout thread did not finish", timeoutThread.isAlive());
        assertFalse("response thread did not finish", responseThread.isAlive());
        assertNull("timeout thread failed: " + timeoutError.get(), timeoutError.get());
        assertNull("response thread failed: " + responseError.get(), responseError.get());
        assertTrue("interrupt status must be restored", interruptedAfterResponse.get());
        assertEquals("removed callback must not be completed", 0, completions.get());
        assertNull("removed callback must stay uncompleted", cb.getAsyncResult());
        conn.close();
    }
}
