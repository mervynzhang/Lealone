/*
 * Fifteenth-round regression tests for TcpClientConnection.cancelledCallbacks:
 * stale cancellations for completed packet ids must be ignored, and unknown
 * packet ids must not evict a real pending cancellation.
 */
package com.lealone.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.Map;

import org.junit.Test;

import com.lealone.db.DataBuffer;
import com.lealone.db.session.Session;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.server.protocol.AckAsyncCallback;
import com.lealone.server.protocol.AckPacket;
import com.lealone.server.protocol.session.SessionSetAutoCommit;

public class FifteenthRoundClientCancelledCallbacksTest {

    private static final class DummyChannel implements WritableChannel {
        volatile boolean closed;

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19515;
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
            if (buffer != null)
                buffer.recycle();
        }
    }

    private static Session dummySession() {
        InvocationHandler handler = (proxy, method, args) -> {
            String name = method.getName();
            if ("getNetworkTimeout".equals(name))
                return 0;
            if ("getProtocolVersion".equals(name))
                return 0;
            if ("isClosed".equals(name))
                return false;
            if ("isServer".equals(name))
                return false;
            if ("toString".equals(name))
                return "dummy-session";
            if ("hashCode".equals(name))
                return System.identityHashCode(proxy);
            if ("equals".equals(name))
                return proxy == args[0];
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
        };
        return (Session) Proxy.newProxyInstance(
                FifteenthRoundClientCancelledCallbacksTest.class.getClassLoader(),
                new Class<?>[] { Session.class }, handler);
    }

    private static AckAsyncCallback<Object, AckPacket> newCallback() {
        return new AckAsyncCallback<>(new SessionSetAutoCommit(false), null, dummySession());
    }

    private static TcpClientConnection newConnection() throws Exception {
        DummyChannel channel = new DummyChannel();
        TcpClientConnection tcp = new TcpClientConnection(channel, null, 4, true,
                new NetBuffer(DataBuffer.createDirect()), new NetBuffer(DataBuffer.createDirect()));
        tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19515));
        return tcp;
    }

    @SuppressWarnings("unchecked")
    private static Map<Integer, ?> callbackMap(TcpClientConnection tcp) throws Exception {
        Field field = TcpClientConnection.class.getDeclaredField("callbackMap");
        field.setAccessible(true);
        return (Map<Integer, ?>) field.get(tcp);
    }

    @Test(timeout = 15000)
    public void staleFailOrRemoveForCompletedCallbackDoesNotCancelReusedId() throws Exception {
        TcpClientConnection tcp = newConnection();
        try {
            int packetId = 1;
            AckAsyncCallback<Object, AckPacket> first = newCallback();
            tcp.addAsyncCallback(-1, packetId, first);
            assertTrue("callback must register", callbackMap(tcp).containsKey(packetId));
            tcp.failAsyncCallback(packetId, first, new IOException("completed"));
            assertNotNull("callback must be completed", first.getAsyncResult());
            assertFalse(callbackMap(tcp).containsKey(packetId));

            // A late failure for an already completed packet id must not be
            // remembered as a pre-cancellation.
            tcp.failAsyncCallback(packetId, new IOException("stale failure"));
            AckAsyncCallback<Object, AckPacket> second = newCallback();
            tcp.addAsyncCallback(-1, packetId, second);
            assertNull("stale failure must not cancel a later registration",
                    second.getAsyncResult());
            assertTrue("second callback must register", callbackMap(tcp).containsKey(packetId));

            tcp.failAsyncCallback(packetId, second, new IOException("completed again"));
            assertNotNull(second.getAsyncResult());
            tcp.removeAsyncCallback(packetId);
            AckAsyncCallback<Object, AckPacket> third = newCallback();
            tcp.addAsyncCallback(-1, packetId, third);
            assertNull("stale remove on completed id must not cancel a later registration",
                    third.getAsyncResult());
            assertTrue("third callback must register", callbackMap(tcp).containsKey(packetId));
            tcp.removeAsyncCallback(packetId);
        } finally {
            tcp.close();
        }
    }

    @Test(timeout = 15000)
    public void unknownPacketIdFloodDoesNotEvictRealPendingCancellation() throws Exception {
        TcpClientConnection tcp = newConnection();
        try {
            int realId = tcp.getNextId();
            RuntimeException cancelFailure = new RuntimeException("real pending cancellation");
            tcp.failAsyncCallback(realId, cancelFailure);
            for (int i = 0; i < 3000; i++) {
                tcp.failAsyncCallback(100000 + i, new IOException("unknown " + i));
            }
            AckAsyncCallback<Object, AckPacket> cb = newCallback();
            tcp.addAsyncCallback(-1, realId, cb);
            assertNotNull("real pending cancellation must survive unknown id flood",
                    cb.getAsyncResult());
            assertTrue(cb.getAsyncResult().isFailed());
            assertEquals("real pending cancellation", cb.getAsyncResult().getCause().getMessage());
            assertFalse("cancelled callback must not be registered",
                    callbackMap(tcp).containsKey(realId));
        } finally {
            tcp.close();
        }
    }

    @Test(timeout = 15000)
    public void markedPendingRegistrationCancellationSurvivesUnknownFlood() throws Exception {
        TcpClientConnection tcp = newConnection();
        try {
            int pendingId = 9000;
            tcp.markCallbackPendingRegistration(pendingId);
            tcp.failAsyncCallback(pendingId, new RuntimeException("pending cancel"));
            for (int i = 0; i < 3000; i++) {
                tcp.failAsyncCallback(20000 + i, new IOException("unknown " + i));
            }
            tcp.clearCallbackPendingRegistration(pendingId);
            AckAsyncCallback<Object, AckPacket> cb = newCallback();
            tcp.addAsyncCallback(-1, pendingId, cb);
            assertNotNull("marked pending cancellation must survive unknown id flood",
                    cb.getAsyncResult());
            assertTrue(cb.getAsyncResult().isFailed());
            assertEquals("pending cancel", cb.getAsyncResult().getCause().getMessage());
            assertFalse(callbackMap(tcp).containsKey(pendingId));
        } finally {
            tcp.close();
        }
    }
}
