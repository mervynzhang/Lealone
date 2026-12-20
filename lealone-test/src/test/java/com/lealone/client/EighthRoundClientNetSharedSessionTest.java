/*
 * Eighth-round audit regression test: ClientSession close fallback must not close a
 * shared tcp connection, while exclusive connections may still be closed. Uses real
 * loopback TCP sockets.
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.DataInputStream;
import java.lang.reflect.Constructor;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.SocketChannel;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.Test;

import com.lealone.client.session.ClientSession;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.DataBuffer;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.async.AsyncResult;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.TransferOutputStream;
import com.lealone.net.WritableChannel;
import com.lealone.net.nio.NioWritableChannel;
import com.lealone.server.protocol.PacketType;

public class EighthRoundClientNetSharedSessionTest {

    // Delegates to a real NioWritableChannel but reports non-BIO mode, exercising
    // the scheduler-dependent close path while still closing a real loopback socket.
    private static final class NonBioChannel implements WritableChannel {
        final NioWritableChannel delegate;

        NonBioChannel(NioWritableChannel delegate) {
            this.delegate = delegate;
        }

        @Override
        public String getHost() {
            return delegate.getHost();
        }

        @Override
        public int getPort() {
            return delegate.getPort();
        }

        @Override
        public String getLocalHost() {
            return delegate.getLocalHost();
        }

        @Override
        public int getLocalPort() {
            return delegate.getLocalPort();
        }

        @Override
        public void setInputBuffer(NetBuffer inputBuffer) {
            delegate.setInputBuffer(inputBuffer);
        }

        @Override
        public List<WritableBuffer> getBuffers() {
            return delegate.getBuffers();
        }

        @Override
        public void addBuffer(WritableBuffer buffer) {
            delegate.addBuffer(buffer);
        }

        @Override
        public boolean isBio() {
            return false;
        }

        @Override
        public boolean isClosed() {
            return delegate.isClosed();
        }

        @Override
        public void close() {
            delegate.close();
        }

        @Override
        public void read() {
            delegate.read();
        }

        @Override
        public void write(WritableBuffer buffer) {
            delegate.write(buffer);
        }
    }

    private static final class TcpFixture implements AutoCloseable {
        final ServerSocket server;
        final SocketChannel client;
        final Socket peer;
        final WritableChannel channel;
        final TcpClientConnection tcp;

        TcpFixture(boolean shared) throws Exception {
            this(shared, false);
        }

        TcpFixture(boolean shared, boolean nonBio) throws Exception {
            server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
            client = SocketChannel.open(server.getLocalSocketAddress());
            peer = server.accept();
            client.configureBlocking(true);
            peer.setTcpNoDelay(true);
            client.socket().setTcpNoDelay(true);
            NetBuffer in = new NetBuffer(DataBuffer.createDirect());
            NetBuffer out = new NetBuffer(DataBuffer.createDirect());
            NioWritableChannel rawChannel = new NioWritableChannel(null, client);
            channel = nonBio ? new NonBioChannel(rawChannel) : rawChannel;
            tcp = new TcpClientConnection(channel, null, 4, shared, in, out);
            tcp.setInetSocketAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(),
                    server.getLocalPort()));
            rawChannel.setAsyncConnection(tcp);
            rawChannel.setInputBuffer(in);
        }

        @Override
        public void close() throws Exception {
            try {
                tcp.close();
            } catch (Throwable ignored) {
            }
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

    private static ClientSession newSession(TcpFixture fixture, int id, int serverPort)
            throws Exception {
        ConnectionInfo ci = new ConnectionInfo("jdbc:lealone:tcp://127.0.0.1:" + serverPort
                + "/lealone?user=root&password=");
        Constructor<ClientSession> ctor = ClientSession.class.getDeclaredConstructor(
                TcpClientConnection.class, ConnectionInfo.class, String.class, int.class);
        ctor.setAccessible(true);
        ClientSession session = ctor.newInstance(fixture.tcp, ci,
                "127.0.0.1:" + serverPort, id);
        assertTrue("failed to register session on tcp connection",
                fixture.tcp.addSession(id, session));
        return session;
    }

    @Test(timeout = 10000)
    public void sharedFallbackCloseDetachesOnlyCurrentSessionAndKeepsTcpAlive() throws Exception {
        try (TcpFixture fixture = new TcpFixture(true)) {
            ClientSession s1 = newSession(fixture, 11, fixture.server.getLocalPort());
            ClientSession s2 = newSession(fixture, 12, fixture.server.getLocalPort());
            assertFalse(s1.isClosed());
            assertFalse(s2.isClosed());
            Throwable failure = null;
            try {
                // No scheduler/sessionInfo is attached, so close() takes the bounded
                // fallback cleanup path immediately.
                s1.close();
            } catch (Throwable t) {
                failure = t;
            }
            assertNotNull("fallback close should report the failed close task", failure);
            assertTrue("closing session must be marked closed", s1.isClosed());
            assertFalse("fallback cleanup must not close sibling session", s2.isClosed());
            assertFalse("fallback cleanup must not close shared tcp connection",
                    fixture.tcp.isClosed());
            assertFalse("fallback cleanup must not close shared tcp channel",
                    fixture.channel.isClosed());
            assertEquals("only the sibling session must remain registered", 1,
                    fixture.tcp.getSharedSize());
        }
    }

    @Test(timeout = 10000)
    public void exclusiveFallbackCloseStillClosesTcpConnection() throws Exception {
        try (TcpFixture fixture = new TcpFixture(false, true)) {
            ClientSession session = newSession(fixture, 21, fixture.server.getLocalPort());
            Throwable failure = null;
            try {
                session.close();
            } catch (Throwable t) {
                failure = t;
            }
            assertNotNull("fallback close should report the failed close task", failure);
            assertTrue("session must be closed", session.isClosed());
            assertTrue("exclusive tcp connection must be closed on fallback",
                    fixture.tcp.isClosed());
            assertTrue("exclusive tcp channel must be closed on fallback",
                    fixture.channel.isClosed());
            assertEquals(0, fixture.tcp.getSharedSize());
        }
    }

    @Test(timeout = 10000)
    public void exclusiveCloseSendsSessionCloseOverRealTcpAndRejectsLateExecute() throws Exception {
        try (TcpFixture fixture = new TcpFixture(false)) {
            int sessionId = 31;
            ClientSession session = newSession(fixture, sessionId, fixture.server.getLocalPort());
            session.close();

            DataInputStream dis = new DataInputStream(fixture.peer.getInputStream());
            int bodyLength = dis.readInt();
            byte direction = dis.readByte();
            dis.readInt(); // packet id
            int packetType = dis.readInt();
            int receivedSessionId = dis.readInt();
            assertEquals(1 + 4 + 4 + 4, bodyLength);
            assertEquals(TransferOutputStream.REQUEST, direction);
            assertEquals(PacketType.SESSION_CLOSE.value, packetType);
            assertEquals(sessionId, receivedSessionId);

            assertTrue(session.isClosed());
            assertTrue(fixture.tcp.isClosed());
            assertTrue(fixture.channel.isClosed());

            AtomicBoolean taskRan = new AtomicBoolean();
            AsyncCallback<Void> ac = session.createCallback(false);
            session.execute(false, ac, () -> taskRan.set(true));
            AsyncResult<Void> ar = ac.getAsyncResult();
            assertNotNull("execute on a closed session must complete the callback", ar);
            assertTrue("execute on a closed session must fail", ar.isFailed());
            assertFalse("task must not run on a closed session", taskRan.get());
        }
    }
}
