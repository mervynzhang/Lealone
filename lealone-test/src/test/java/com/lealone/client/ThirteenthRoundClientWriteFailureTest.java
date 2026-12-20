/*
 * Thirteenth-round audit regression tests: a real socket write failure (RST)
 * through NioWritableChannel must not be swallowed; VOID onEncoded /
 * autoCommitState must not update after a failed write and the failure must be
 * reported to send()/setAutoCommit() callers.
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.sql.SQLException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.client.session.ClientSession;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.RunMode;
import com.lealone.db.async.Future;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetOutputStream;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.WritableChannel;
import com.lealone.net.nio.NioWritableChannel;
import com.lealone.server.protocol.AckPacket;
import com.lealone.server.protocol.Packet;
import com.lealone.server.protocol.PacketType;
import com.lealone.server.protocol.session.SessionSetAutoCommit;

public class ThirteenthRoundClientWriteFailureTest {

    private static final int SESSION_ID = 151;

    private static final class LargeVoidPacket implements Packet {
        final byte[] payload;

        LargeVoidPacket(int size) {
            payload = new byte[size];
        }

        @Override
        public PacketType getType() {
            return PacketType.SESSION_CANCEL_STATEMENT;
        }

        @Override
        public PacketType getAckType() {
            return PacketType.VOID;
        }

        @Override
        public void encode(NetOutputStream out, int version) throws IOException {
            out.writeBytes(payload);
        }
    }

    private static final class BioFixture implements AutoCloseable {
        final ServerSocket server;
        final Socket peer;
        final SocketChannel client;
        final NioWritableChannel channel;
        final TcpClientConnection tcp;
        final ConnectionInfo ci;
        final ClientSession session;

        BioFixture(int id) throws Exception {
            server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
            client = SocketChannel.open(server.getLocalSocketAddress());
            peer = server.accept();
            client.configureBlocking(true);
            client.socket().setTcpNoDelay(true);
            peer.setTcpNoDelay(true);
            NetBuffer in = new NetBuffer(DataBuffer.createDirect());
            NetBuffer out = new NetBuffer(DataBuffer.createDirect());
            channel = new NioWritableChannel(null, client);
            tcp = new TcpClientConnection(channel, null, 4, false, in, out);
            tcp.setInetSocketAddress(
                    new InetSocketAddress(InetAddress.getLoopbackAddress(), server.getLocalPort()));
            channel.setAsyncConnection(tcp);
            channel.setInputBuffer(in);
            ci = new ConnectionInfo("jdbc:lealone:tcp://127.0.0.1:" + server.getLocalPort()
                    + "/lealone?user=root&password=");
            session = newSession(tcp, ci, "127.0.0.1:" + server.getLocalPort(), id);
            session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
            session.setAutoCommit(true);
            session.setRunMode(RunMode.CLIENT_SERVER);
            assertTrue(tcp.addSession(id, session));
        }

        void forceWriteFailure() throws Exception {
            peer.setSoLinger(true, 0);
            peer.close();
            Thread.sleep(60L);
            // Writing a large payload after the peer closed triggers the kernel
            // RST handling; once a raw write fails the socket error is sticky, so
            // the next NioWritableChannel.write() deterministically throws.
            byte[] payload = new byte[64 * 1024];
            ByteBuffer bb = ByteBuffer.wrap(payload);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                bb.clear();
                try {
                    client.write(bb);
                } catch (IOException e) {
                    return;
                }
            }
            throw new AssertionError("could not force socket write failure");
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

    private static ClientSession newSession(TcpClientConnection tcp, ConnectionInfo ci, String server,
            int id) throws Exception {
        Constructor<ClientSession> ctor = ClientSession.class.getDeclaredConstructor(
                TcpClientConnection.class, ConnectionInfo.class, String.class, int.class);
        ctor.setAccessible(true);
        return ctor.newInstance(tcp, ci, server, id);
    }

    @Test(timeout = 20000)
    public void resetSocketVoidSendFailsWithoutUpdatingOnEncodedState() throws Exception {
        try (BioFixture f = new BioFixture(SESSION_ID)) {
            f.forceWriteFailure();
            AtomicInteger encoded = new AtomicInteger();
            AtomicInteger finished = new AtomicInteger();
            Throwable failure = null;
            try {
                f.session.<Object, AckPacket>send(new LargeVoidPacket(1024), null,
                        encoded::incrementAndGet, finished::incrementAndGet);
            } catch (Throwable t) {
                failure = t;
            }
            assertNotNull("socket write on failed socket must be reported", failure);
            assertEquals("failed VOID send must not invoke onEncoded", 0, encoded.get());
            assertEquals("onFinished must run once for the failed send attempt", 1,
                    finished.get());
            assertTrue("write failure must close the NioWritableChannel", f.channel.isClosed());
            assertNotNull("write failure must be recorded on the channel",
                    f.channel.getWriteFailure());
            assertNotNull("write failure must set pendingException",
                    f.tcp.getPendingException());

            // A subsequent SessionSetAutoCommit on the failed connection must fail
            // and leave local autoCommit state untouched.
            AtomicInteger encoded2 = new AtomicInteger();
            AtomicInteger finished2 = new AtomicInteger();
            Throwable second = null;
            try {
                f.session.<Object, AckPacket>send(new SessionSetAutoCommit(false), null,
                        encoded2::incrementAndGet, finished2::incrementAndGet);
            } catch (Throwable t) {
                second = t;
            }
            assertNotNull("SessionSetAutoCommit on failed connection must fail", second);
            assertEquals("failed SessionSetAutoCommit must not invoke onEncoded", 0,
                    encoded2.get());
            assertEquals(1, finished2.get());
            assertTrue("local autoCommit must remain true after failed send",
                    f.session.isAutoCommit());
        }
    }

    @Test(timeout = 20000)
    public void resetSocketSetAutoCommitFailsAndKeepsState() throws Exception {
        try (BioFixture f = new BioFixture(SESSION_ID + 1)) {
            f.forceWriteFailure();
            JdbcConnection jdbc = new JdbcConnection(f.session, f.ci);
            SQLException failure = null;
            try {
                jdbc.setAutoCommit(false);
            } catch (SQLException e) {
                failure = e;
            }
            assertNotNull("setAutoCommit after socket write failure must fail", failure);
            String text = (String.valueOf(failure) + " / " + String.valueOf(failure.getCause()))
                    .toLowerCase();
            assertTrue("failure must describe the write/connection failure: " + text,
                    text.contains("failed to write") || text.contains("broken pipe")
                            || text.contains("reset") || text.contains("closed"));
            assertTrue("autoCommit must not change on failed write", jdbc.getAutoCommit());
            assertTrue("session autoCommit must not change on failed write",
                    f.session.isAutoCommit());
            assertTrue("failed write must close the channel", f.channel.isClosed());
            assertNotNull("failed write must be recorded on the channel",
                    f.channel.getWriteFailure());
            assertNotNull("failed write must set pendingException",
                    f.tcp.getPendingException());
        }
    }

}
