/*
 * Eleventh-round audit regression test: after ClientSessionFactory has handed off a
 * session, a throwing consumer completion handler must still close/detach the
 * delivered session (attempt.cleanup skips non-ACTIVE states).
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.session.ClientSession;
import com.lealone.client.session.ClientSessionFactory;
import com.lealone.common.util.CaseInsensitiveMap;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.async.AsyncHandler;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.async.Future;
import com.lealone.db.session.Session;
import com.lealone.net.AsyncConnection;
import com.lealone.net.AsyncConnectionManager;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.NetClient;
import com.lealone.net.NetNode;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.TransferOutputStream;
import com.lealone.net.WritableChannel;
import com.lealone.db.scheduler.Scheduler;
import com.lealone.server.protocol.PacketType;

public class EleventhRoundClientFactoryHandoffTest {

    private static void appendString(NetBuffer buffer, String value) {
        buffer.appendInt(value.length());
        buffer.appendChars(value);
    }

    /**
     * BIO channel that records requests and feeds a SessionInitAck response back
     * into the connection when read() is invoked by the BIO send path.
     */
    private static final class InitRespondingBioChannel implements WritableChannel {
        volatile TcpClientConnection tcp;
        volatile boolean closed;
        final List<byte[]> writes = new CopyOnWriteArrayList<>();
        int pendingInitPacketId = -1;

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19214;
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
            return true;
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
            int packetId = pendingInitPacketId;
            if (packetId < 0 || tcp == null || tcp.isClosed())
                return;
            pendingInitPacketId = -1;
            NetBuffer response = new NetBuffer(DataBuffer.createDirect());
            response.appendByte(TransferOutputStream.RESPONSE);
            response.appendInt(packetId);
            response.appendInt(Session.STATUS_OK);
            // SessionInitAck payload: clientVersion, autoCommit, targetNodes, runMode,
            // invalid, consistencyLevel.
            response.appendInt(Constants.TCP_PROTOCOL_VERSION_CURRENT);
            response.appendByte((byte) 1);
            appendString(response, "");
            appendString(response, "CLIENT_SERVER");
            response.appendByte((byte) 0);
            response.appendInt(0);
            response.flip();
            tcp.handle(response, true);
        }

        @Override
        public void write(WritableBuffer buffer) {
            ByteBuffer bb = buffer.getByteBuffer().duplicate();
            byte[] copy = new byte[bb.remaining()];
            bb.get(copy);
            writes.add(copy);
            buffer.recycle();
            ByteBuffer p = ByteBuffer.wrap(copy);
            p.getInt(); // body length
            p.get(); // direction
            int packetId = p.getInt();
            int type = p.getInt();
            p.getInt(); // session id
            if (type == PacketType.SESSION_INIT.value)
                pendingInitPacketId = packetId;
        }
    }

    private static final class ImmediateConnectionFuture implements Future<AsyncConnection> {
        final AsyncConnection connection;

        ImmediateConnectionFuture(AsyncConnection connection) {
            this.connection = connection;
        }

        @Override
        public AsyncConnection get() {
            return connection;
        }

        @Override
        public AsyncConnection get(long timeoutMillis) {
            return connection;
        }

        @Override
        public Future<AsyncConnection> onSuccess(AsyncHandler<AsyncConnection> handler) {
            handler.handle(connection);
            return this;
        }

        @Override
        public Future<AsyncConnection> onFailure(AsyncHandler<Throwable> handler) {
            return this;
        }

        @Override
        public Future<AsyncConnection> onComplete(AsyncResultHandler<AsyncConnection> handler) {
            handler.handle(new AsyncResult<>(connection));
            return this;
        }
    }

    private static final class StaticNetClient implements NetClient {
        final AsyncConnection connection;

        StaticNetClient(AsyncConnection connection) {
            this.connection = connection;
        }

        @Override
        public Future<AsyncConnection> createConnection(java.util.Map<String, String> config,
                NetNode node, AsyncConnectionManager connectionManager, Scheduler scheduler) {
            return new ImmediateConnectionFuture(connection);
        }

        @Override
        public AsyncConnection getConnection(InetSocketAddress inetSocketAddress) {
            return null;
        }

        @Override
        public void addConnection(InetSocketAddress inetSocketAddress, AsyncConnection conn) {
        }

        @Override
        public void removeConnection(AsyncConnection conn) {
        }

        @Override
        public void removeConnection(InetSocketAddress inetSocketAddress) {
        }

        @Override
        public void close() {
        }

        @Override
        public boolean isClosed() {
            return false;
        }

        @Override
        public void checkTimeout(long currentTime) {
        }
    }

    @Test(timeout = 15000)
    public void throwingConsumerHandlerAfterHandoffClosesDeliveredSession() throws Exception {
        InitRespondingBioChannel channel = new InitRespondingBioChannel();
        NetBuffer in = new NetBuffer(DataBuffer.createDirect());
        NetBuffer out = new NetBuffer(DataBuffer.createDirect());
        TcpClientConnection tcp = new TcpClientConnection(channel, null, 4, true, in, out);
        tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19214));
        channel.tcp = tcp;

        AsyncCallback<Session> ac = AsyncCallback.createConcurrentCallback();
        AtomicReference<Session> delivered = new AtomicReference<>();
        ac.onComplete(ar -> {
            if (ar.isSucceeded())
                delivered.set(ar.getResult());
            throw new RuntimeException("synthetic consumer handler failure");
        });

        Method method = ClientSessionFactory.class.getDeclaredMethod("createClientSession",
                ConnectionInfo.class, AsyncCallback.class, CaseInsensitiveMap.class, NetClient.class,
                String.class);
        method.setAccessible(true);
        ConnectionInfo ci = new ConnectionInfo(
                "jdbc:lealone:tcp://127.0.0.1:19214/lealone?user=root&password=");
        method.invoke(null, ci, ac, new CaseInsensitiveMap<>(), new StaticNetClient(tcp),
                "127.0.0.1:19214");

        Session session = delivered.get();
        assertNotNull("session should have been delivered before the handler threw", session);
        assertTrue("handed-off session must be closed when consumer completion throws",
                session.isClosed());
        assertEquals("closed session must be detached from the shared tcp connection", 0,
                tcp.getSharedSize());
        assertFalse("shared tcp connection must remain open", tcp.isClosed());
        assertTrue("SessionInit request must have been written", channel.writes.size() >= 1);
    }
}
