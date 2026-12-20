/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.session.Session;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.server.protocol.AckAsyncCallback;
import com.lealone.server.protocol.AckPacket;
import com.lealone.server.protocol.Packet;
import com.lealone.server.protocol.PacketType;

/**
 * Sixth-round audit regression test for TcpClientConnection close races and the
 * internal close-packet flush path in TransferOutputStream.
 */
public class SixthRoundNetCloseAuditTest {

    private static final class TestWritableChannel implements WritableChannel {
        volatile boolean closed;
        volatile int writes;

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19210;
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
            writes++;
            buffer.recycle();
        }
    }

    private static final class TestPacket implements Packet {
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

    private static Session fakeSession(final AtomicBoolean closed) {
        return (Session) Proxy.newProxyInstance(SixthRoundNetCloseAuditTest.class.getClassLoader(),
                new Class<?>[] { Session.class }, (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getNetworkTimeout".equals(name))
                        return 5000;
                    if ("getProtocolVersion".equals(name))
                        return Constants.TCP_PROTOCOL_VERSION_CURRENT;
                    if ("getId".equals(name))
                        return 1;
                    if ("isClosed".equals(name))
                        return closed.get();
                    if ("checkClosed".equals(name)) {
                        if (closed.get()) {
                            throw DbException.get(ErrorCode.CONNECTION_BROKEN_1, "session closed");
                        }
                        return null;
                    }
                    if ("toString".equals(name))
                        return "FakeSession";
                    Class<?> rt = method.getReturnType();
                    if (!rt.isPrimitive())
                        return null;
                    if (rt == boolean.class)
                        return false;
                    if (rt == int.class)
                        return 0;
                    if (rt == long.class)
                        return 0L;
                    if (rt == double.class)
                        return 0d;
                    if (rt == float.class)
                        return 0f;
                    if (rt == short.class)
                        return (short) 0;
                    if (rt == byte.class)
                        return (byte) 0;
                    if (rt == char.class)
                        return (char) 0;
                    return null;
                });
    }

    private static TcpClientConnection newConnection(TestWritableChannel channel) {
        NetBuffer in = new NetBuffer(DataBuffer.createDirect());
        NetBuffer out = new NetBuffer(DataBuffer.createDirect());
        TcpClientConnection conn = new TcpClientConnection(channel, null, 4, true, in, out);
        conn.setInetSocketAddress(new java.net.InetSocketAddress("127.0.0.1", 19210));
        return conn;
    }

    @Test
    public void externalFlushRejectsClosingButInternalCloseFlushWorks() throws Exception {
        AtomicBoolean closed = new AtomicBoolean(false);
        Session session = fakeSession(closed);
        TestWritableChannel channel = new TestWritableChannel();
        NetBuffer outBuffer = new NetBuffer(DataBuffer.createDirect());
        TransferOutputStream out = new TransferOutputStream(channel, outBuffer);

        out.writeRequestHeader(session, 1, PacketType.SESSION_CLOSE);
        closed.set(true);
        out.flushWithoutSessionCheck();
        assertEquals(1, channel.writes);

        out.writeRequestHeader(session, 2, PacketType.SESSION_CLOSE);
        try {
            out.flush();
            fail("external flush must reject a closing session");
        } catch (DbException e) {
            assertTrue(e.getMessage().contains("session closed"));
        }
        assertEquals("external flush must not write the packet after checkClosed fails", 1,
                channel.writes);
    }

    @Test
    public void closeDrainsCallbacksByRemovingAndRejectsNewOnes() {
        TestWritableChannel channel = new TestWritableChannel();
        TcpClientConnection conn = newConnection(channel);
        Session session = fakeSession(new AtomicBoolean(false));

        AtomicInteger completions = new AtomicInteger();
        AckAsyncCallback<Void, AckPacket> cb1 = new AckAsyncCallback<>(new TestPacket(), ack -> null,
                session);
        AckAsyncCallback<Void, AckPacket> cb2 = new AckAsyncCallback<>(new TestPacket(), ack -> null,
                session);
        cb1.onComplete(ar -> {
            assertTrue(ar.isFailed());
            completions.incrementAndGet();
        });
        cb2.onComplete(ar -> {
            assertTrue(ar.isFailed());
            completions.incrementAndGet();
        });
        conn.addAsyncCallback(1, cb1);
        conn.addAsyncCallback(2, cb2);
        // Simulate a concurrent response already consuming cb1 before close.
        conn.removeAsyncCallback(1);

        conn.close();
        assertTrue(conn.isClosed());
        assertTrue(channel.closed);
        assertEquals("only the still-pending callback should be failed by close", 1,
                completions.get());
        assertTrue(cb1.getAsyncResult() == null);
        assertTrue(cb2.getAsyncResult().isFailed());

        conn.close();
        assertEquals("reentrant/repeated close must not complete callbacks twice", 1,
                completions.get());

        AckAsyncCallback<Void, AckPacket> late = new AckAsyncCallback<>(new TestPacket(),
                ack -> null, session);
        try {
            conn.addAsyncCallback(3, late);
            fail("addAsyncCallback after close must be rejected");
        } catch (DbException e) {
            assertTrue(e.getMessage().contains("connection closed"));
        }
        assertTrue(late.getAsyncResult() == null);
    }

    @Test
    public void addSessionAfterCloseIsRejectedAndRaceNeverLeaks() throws Exception {
        TestWritableChannel channel = new TestWritableChannel();
        TcpClientConnection conn = newConnection(channel);
        Session session = fakeSession(new AtomicBoolean(false));
        conn.addSession(1, session);
        assertEquals(1, conn.getSharedSize());
        conn.close();
        conn.addSession(2, session);
        assertEquals("sessions must not be added after the connection is closed", 0,
                conn.getSharedSize());

        for (int i = 0; i < 200; i++) {
            TcpClientConnection c = newConnection(new TestWritableChannel());
            CountDownLatch start = new CountDownLatch(1);
            Thread t = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                c.addSession(1, fakeSession(new AtomicBoolean(false)));
            });
            t.start();
            start.countDown();
            c.close();
            t.join(2000);
            assertFalse("addSession thread did not finish", t.isAlive());
            assertEquals("addSession/close race leaked a session", 0, c.getSharedSize());
        }
    }
}
