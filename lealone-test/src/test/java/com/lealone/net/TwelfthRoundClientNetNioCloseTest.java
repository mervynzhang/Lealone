/*
 * Twelfth-round audit regression tests: TcpClientConnection.close() must not
 * recycle the scheduler-shared NIO input buffer (close can run inside a
 * handleResponse callback while NioEventLoop.read is still parsing packets),
 * and callback-driven close on a real NIO connection must leave the read loop
 * and shared input buffer usable for subsequent connections.
 */
package com.lealone.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.SocketChannel;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.ClientScheduler;
import com.lealone.client.session.ClientSession;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.RunMode;
import com.lealone.db.session.Session;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.nio.NioWritableChannel;
import com.lealone.server.protocol.AckAsyncCallback;
import com.lealone.server.protocol.statement.StatementUpdate;
import com.lealone.server.protocol.statement.StatementUpdateAck;

public class TwelfthRoundClientNetNioCloseTest {

    private static final int SESSION_ID = 80;

    private static final class DummyChannel implements WritableChannel {
        volatile boolean closed;

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19301;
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
            buffer.recycle();
        }
    }

    private static ClientSession newSession(TcpClientConnection tcp, ConnectionInfo ci, String server,
            int id) throws Exception {
        Constructor<ClientSession> ctor = ClientSession.class.getDeclaredConstructor(
                TcpClientConnection.class, ConnectionInfo.class, String.class, int.class);
        ctor.setAccessible(true);
        return ctor.newInstance(tcp, ci, server, id);
    }

    private static ClientSession attachSession(ClientScheduler scheduler, TcpClientConnection tcp,
            String server, int id) throws Exception {
        ConnectionInfo ci = new ConnectionInfo(
                "jdbc:lealone:tcp://127.0.0.1:19301/lealone?user=root&password=");
        ClientSession session = newSession(tcp, ci, server, id);
        session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
        session.setAutoCommit(true);
        session.setRunMode(RunMode.CLIENT_SERVER);
        session.setScheduler(scheduler);
        scheduler.addSession(session);
        assertTrue(tcp.addSession(id, session));
        return session;
    }

    private static byte[] responseFrame(int packetId, int updateCount) throws Exception {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        DataOutputStream b = new DataOutputStream(body);
        b.writeByte(TransferOutputStream.RESPONSE);
        b.writeInt(packetId);
        b.writeInt(Session.STATUS_OK);
        b.writeInt(updateCount);
        b.flush();
        byte[] payload = body.toByteArray();
        ByteBuffer frame = ByteBuffer.allocate(4 + payload.length).order(ByteOrder.BIG_ENDIAN);
        frame.putInt(payload.length);
        frame.put(payload);
        return frame.array();
    }

    @Test(timeout = 10000)
    public void tcpCloseDoesNotRecycleSharedSchedulerInputBuffer() throws Exception {
        Map<String, String> config = new HashMap<>();
        config.put("scheduler_loop_interval", "10");
        ClientScheduler scheduler = new ClientScheduler(0, 1, config);
        DummyChannel channel = new DummyChannel();
        NetBuffer sharedIn = scheduler.getInputBuffer();
        sharedIn.appendInt(0x12345678);
        sharedIn.flip();
        sharedIn.position(1);
        sharedIn.limit(4);
        int positionBefore = sharedIn.getByteBuffer().position();
        int limitBefore = sharedIn.getByteBuffer().limit();
        TcpClientConnection tcp = new TcpClientConnection(channel, null, 4, true, sharedIn,
                scheduler.getOutputBuffer());
        tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19301));
        tcp.close();
        assertTrue(tcp.isClosed());
        assertTrue(channel.closed);
        assertEquals("close() must not reset the shared scheduler inputBuffer position",
                positionBefore, sharedIn.getByteBuffer().position());
        assertEquals("close() must not reset the shared scheduler inputBuffer limit",
                limitBefore, sharedIn.getByteBuffer().limit());
    }

    @Test(timeout = 15000)
    public void callbackCloseDuringNioReadKeepsReadLoopAndSharedBufferUsable() throws Exception {
        Map<String, String> config = new HashMap<>();
        config.put("scheduler_loop_interval", "10");
        ClientScheduler scheduler = new ClientScheduler(0, 1, config);
        Thread schedulerThread = scheduler.getThread();
        schedulerThread.setDaemon(true);
        ServerSocket server = new ServerSocket(0, 2, InetAddress.getLoopbackAddress());
        SocketChannel clientChannel = SocketChannel.open(server.getLocalSocketAddress());
        Socket peer = server.accept();
        clientChannel.configureBlocking(false);
        clientChannel.socket().setTcpNoDelay(true);
        peer.setTcpNoDelay(true);
        NioWritableChannel channel = new NioWritableChannel(scheduler, clientChannel);
        TcpClientConnection tcp = new TcpClientConnection(channel, null, 4, true,
                scheduler.getInputBuffer(), scheduler.getOutputBuffer());
        tcp.setInetSocketAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(),
                server.getLocalPort()));
        channel.setAsyncConnection(tcp);
        channel.setInputBuffer(scheduler.getInputBuffer());
        ClientSession session = attachSession(scheduler, tcp, "127.0.0.1:" + server.getLocalPort(),
                SESSION_ID);
        scheduler.getNetEventLoop().register(tcp);
        scheduler.start();

        final CountDownLatch closeCalled = new CountDownLatch(1);
        final AtomicInteger secondHandlerCalls = new AtomicInteger();
        int packetId1 = tcp.getNextId();
        int packetId2 = tcp.getNextId();
        AckAsyncCallback<Object, StatementUpdateAck> cb1 = new AckAsyncCallback<>(
                new StatementUpdate("UPDATE T SET X=1"), ack -> {
                    tcp.close();
                    closeCalled.countDown();
                    return null;
                }, session);
        AckAsyncCallback<Object, StatementUpdateAck> cb2 = new AckAsyncCallback<>(
                new StatementUpdate("UPDATE T SET X=2"), ack -> {
                    secondHandlerCalls.incrementAndGet();
                    return null;
                }, session);
        tcp.addAsyncCallback(packetId1, cb1);
        tcp.addAsyncCallback(packetId2, cb2);

        // Deliver both responses in one TCP segment so NioEventLoop.read keeps
        // parsing the shared input buffer while cb1 closes the connection.
        byte[] f1 = responseFrame(packetId1, 1);
        byte[] f2 = responseFrame(packetId2, 2);
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        all.write(f1);
        all.write(f2);
        OutputStream peerOut = peer.getOutputStream();
        peerOut.write(all.toByteArray());
        peerOut.flush();

        assertTrue("first callback must run", closeCalled.await(3000, TimeUnit.MILLISECONDS));
        assertTrue("connection must be closed from callback", tcp.isClosed());
        assertTrue("NioWritableChannel must be closed", channel.isClosed());
        Thread.sleep(150L);
        assertEquals("second response must not invoke a handler after close", 0,
                secondHandlerCalls.get());
        assertTrue("scheduler thread must stay alive after callback close",
                schedulerThread.isAlive());

        // The same scheduler and shared inputBuffer must serve a new connection.
        ServerSocket server2 = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        SocketChannel clientChannel2 = SocketChannel.open(server2.getLocalSocketAddress());
        Socket peer2 = server2.accept();
        clientChannel2.configureBlocking(false);
        clientChannel2.socket().setTcpNoDelay(true);
        peer2.setTcpNoDelay(true);
        NioWritableChannel channel2 = new NioWritableChannel(scheduler, clientChannel2);
        TcpClientConnection tcp2 = new TcpClientConnection(channel2, null, 4, true,
                scheduler.getInputBuffer(), scheduler.getOutputBuffer());
        tcp2.setInetSocketAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(),
                server2.getLocalPort()));
        channel2.setAsyncConnection(tcp2);
        channel2.setInputBuffer(scheduler.getInputBuffer());
        assertTrue(tcp2.addSession(SESSION_ID + 1, session));
        scheduler.getNetEventLoop().register(tcp2);
        final CountDownLatch ack2Done = new CountDownLatch(1);
        final AtomicReference<Integer> ack2Value = new AtomicReference<>();
        int packetId3 = tcp2.getNextId();
        tcp2.addAsyncCallback(packetId3, new AckAsyncCallback<Object, StatementUpdateAck>(
                new StatementUpdate("UPDATE T SET X=3"), ack -> {
                    ack2Value.set(ack.updateCount);
                    ack2Done.countDown();
                    return null;
                }, session));
        OutputStream peer2Out = peer2.getOutputStream();
        peer2Out.write(responseFrame(packetId3, 9));
        peer2Out.flush();
        assertTrue("new connection on the same scheduler must receive a response",
                ack2Done.await(3000, TimeUnit.MILLISECONDS));
        assertEquals(Integer.valueOf(9), ack2Value.get());
        assertFalse(tcp2.isClosed());

        try {
            tcp2.close();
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
            peer2.close();
        } catch (Throwable ignored) {
        }
        try {
            server.close();
        } catch (Throwable ignored) {
        }
        try {
            server2.close();
        } catch (Throwable ignored) {
        }
    }
}
