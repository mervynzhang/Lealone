/*
 * Seventeenth-round regression tests for AutoReconnect PreparedStatement:
 * reconnecting must go through the AutoReconnectSession wrapper shared with the
 * connection/transaction state, atomically replace the current session, close
 * the replaced session, preserve the requested auto-commit mode and never split
 * the prepared command onto a private S2/S3 session.
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.lealone.client.command.ClientPreparedSQLCommand;
import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.client.session.AutoReconnectSession;
import com.lealone.client.session.ClientSession;
import com.lealone.common.exceptions.DbException;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.RunMode;
import com.lealone.db.async.Future;
import com.lealone.db.session.DelegatedSession;
import com.lealone.db.session.Session;
import com.lealone.db.session.SessionFactoryBase;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.TransferOutputStream;
import com.lealone.net.WritableChannel;
import com.lealone.server.protocol.PacketType;

public class SeventeenthRoundClientAutoReconnectPreparedTest {

    private static final class CaptureChannel implements WritableChannel {
        final int port;
        volatile boolean closed;
        volatile TcpClientConnection tcp;
        final List<byte[]> writes = new CopyOnWriteArrayList<>();

        CaptureChannel(int port) {
            this.port = port;
        }

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return port;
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
            ByteBuffer bb = buffer.getByteBuffer().duplicate();
            byte[] copy = new byte[bb.remaining()];
            bb.get(copy);
            buffer.recycle();
            writes.add(copy);
            respondIfNeeded(copy);
        }

        private void respondIfNeeded(byte[] request) {
            if (request.length < 13)
                return;
            ByteBuffer bb = ByteBuffer.wrap(request).order(ByteOrder.BIG_ENDIAN);
            bb.getInt(); // frame length prefix
            bb.get(); // direction
            int packetId = bb.getInt();
            int type = bb.getInt();
            if (type == PacketType.PREPARED_STATEMENT_PREPARE.value) {
                NetBuffer response = baseResponse(packetId);
                response.appendByte((byte) 0); // isQuery = false
                finishResponse(response);
            } else if (type == PacketType.PREPARED_STATEMENT_PREPARE_READ_PARAMS.value) {
                NetBuffer response = baseResponse(packetId);
                response.appendByte((byte) 0); // isQuery = false
                response.appendInt(0); // parameter count
                finishResponse(response);
            } else if (type == PacketType.PREPARED_STATEMENT_UPDATE.value) {
                NetBuffer response = baseResponse(packetId);
                response.appendInt(1); // updateCount
                finishResponse(response);
            }
        }

        private NetBuffer baseResponse(int packetId) {
            NetBuffer response = new NetBuffer(DataBuffer.createDirect());
            response.appendByte(TransferOutputStream.RESPONSE);
            response.appendInt(packetId);
            response.appendInt(Session.STATUS_OK);
            return response;
        }

        private void finishResponse(NetBuffer response) {
            response.flip();
            TcpClientConnection conn = tcp;
            if (conn != null)
                conn.handle(response, true);
        }

        List<Integer> packetTypes() {
            List<Integer> types = new ArrayList<>();
            for (byte[] request : writes) {
                if (request.length < 13)
                    continue;
                ByteBuffer bb = ByteBuffer.wrap(request).order(ByteOrder.BIG_ENDIAN);
                bb.getInt();
                bb.get();
                bb.getInt();
                types.add(bb.getInt());
            }
            return types;
        }

        int countType(int type) {
            int count = 0;
            for (Integer t : packetTypes()) {
                if (t == type)
                    count++;
            }
            return count;
        }
    }

    private static final class ClosedDelegatedSession extends DelegatedSession {
        ClosedDelegatedSession(Session session) {
            super(session);
        }

        @Override
        public boolean isClosed() {
            return true;
        }
    }

    private static final class Fixture implements AutoCloseable {
        final ClientScheduler scheduler;
        final Thread schedulerThread;
        final ConnectionInfo ci;
        final List<CaptureChannel> channels = new ArrayList<>();
        final List<TcpClientConnection> tcps = new ArrayList<>();
        final List<ClientSession> sessions = new ArrayList<>();

        Fixture() throws Exception {
            Map<String, String> config = new HashMap<>();
            config.put("scheduler_loop_interval", "10");
            scheduler = new ClientScheduler(0, 1, config);
            schedulerThread = scheduler.getThread();
            schedulerThread.setDaemon(true);
            ci = new ConnectionInfo("jdbc:lealone:tcp://127.0.0.1:19717/lealone"
                    + "?user=root&password=&AUTO_RECONNECT=true");
            assertTrue("fixture URL must enable AUTO_RECONNECT", ci.isAutoReconnect());
        }

        ClientSession addSession(int sessionId, int port) throws Exception {
            CaptureChannel channel = new CaptureChannel(port);
            channels.add(channel);
            TcpClientConnection tcp = new TcpClientConnection(channel, null, 4, true,
                    scheduler.getInputBuffer(), scheduler.getOutputBuffer());
            tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", port));
            channel.tcp = tcp;
            tcps.add(tcp);
            Constructor<ClientSession> ctor = ClientSession.class.getDeclaredConstructor(
                    TcpClientConnection.class, ConnectionInfo.class, String.class, int.class);
            ctor.setAccessible(true);
            ClientSession session = ctor.newInstance(tcp, ci, "127.0.0.1:" + port, sessionId);
            session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
            session.setAutoCommit(true);
            session.setRunMode(RunMode.CLIENT_SERVER);
            session.setScheduler(scheduler);
            scheduler.addSession(session);
            assertTrue(tcp.addSession(sessionId, session));
            sessions.add(session);
            return session;
        }

        void start() {
            scheduler.start();
        }

        @Override
        public void close() throws Exception {
            for (TcpClientConnection tcp : tcps) {
                try {
                    tcp.close();
                } catch (Throwable ignored) {
                }
            }
            try {
                scheduler.stop();
            } catch (Throwable ignored) {
            }
            if (schedulerThread.isAlive())
                schedulerThread.join(2000);
            for (CaptureChannel channel : channels)
                channel.close();
        }
    }

    private static AutoReconnectSession newWrapper(ConnectionInfo ci, Session delegate)
            throws Exception {
        Constructor<AutoReconnectSession> ctor = AutoReconnectSession.class
                .getDeclaredConstructor(ConnectionInfo.class, Session.class);
        ctor.setAccessible(true);
        return ctor.newInstance(ci, delegate);
    }

    private static ClientSession commandSession(PreparedStatement ps) throws Exception {
        Field commandField = ps.getClass().getDeclaredField("command");
        commandField.setAccessible(true);
        Object command = commandField.get(ps);
        Field sessionField = command.getClass().getSuperclass().getDeclaredField("session");
        sessionField.setAccessible(true);
        return (ClientSession) sessionField.get(command);
    }

    private static AutoReconnectSession commandWrapper(PreparedStatement ps) throws Exception {
        Field commandField = ps.getClass().getDeclaredField("command");
        commandField.setAccessible(true);
        ClientPreparedSQLCommand command = (ClientPreparedSQLCommand) commandField.get(ps);
        Field wrapperField = ClientPreparedSQLCommand.class
                .getDeclaredField("autoReconnectSession");
        wrapperField.setAccessible(true);
        return (AutoReconnectSession) wrapperField.get(command);
    }

    @Test(timeout = 25000)
    public void preparedStatementReconnectUsesWrapperAndDoesNotSplitSessions() throws Exception {
        Fixture f = new Fixture();
        try {
            ClientSession s1 = f.addSession(1761, 19717);
            ClientSession s2 = f.addSession(1762, 19718);
            ClientSession s3 = f.addSession(1763, 19719);
            CaptureChannel ch1 = f.channels.get(0);
            CaptureChannel ch2 = f.channels.get(1);
            CaptureChannel ch3 = f.channels.get(2);

            final List<Session> reconnectTargets = Arrays.<Session> asList(s2, s3);
            final AtomicInteger factoryCalls = new AtomicInteger();
            f.ci.setSessionFactory(new SessionFactoryBase() {
                @Override
                public Future<Session> createSession(ConnectionInfo info, boolean allowRedirect) {
                    int index = factoryCalls.getAndIncrement();
                    if (index >= reconnectTargets.size())
                        return Future.failedFuture(DbException.get(
                                com.lealone.db.api.ErrorCode.GENERAL_ERROR_1,
                                "unexpected extra reconnect attempt #" + (index + 1)));
                    try {
                        return Future.succeededFuture(
                                newWrapper(info, reconnectTargets.get(index)));
                    } catch (Throwable t) {
                        return Future.failedFuture(t);
                    }
                }
            });
            AutoReconnectSession wrapper = newWrapper(f.ci, s1);
            f.start();
            JdbcConnection jdbc = new JdbcConnection(wrapper, f.ci);

            // Create the prepared statement through the wrapper: the command must
            // hold the wrapper, not just S1.
            PreparedStatement ps = jdbc.prepareStatement("UPDATE t SET v = 1");
            assertNotNull(ps);
            assertSame("command must hold the AutoReconnectSession wrapper", wrapper,
                    commandWrapper(ps));
            assertSame("initial command session must be S1", s1, commandSession(ps));
            assertEquals("initial prepare must use S1", 1,
                    ch1.countType(PacketType.PREPARED_STATEMENT_PREPARE_READ_PARAMS.value));
            assertEquals("reconnect must not have happened yet", 0, factoryCalls.get());

            // Enter manual-commit mode on S1; the reconnected S2 must receive the
            // same requested auto-commit state atomically with the swap.
            jdbc.setAutoCommit(false);
            assertFalse(jdbc.getAutoCommit());
            assertFalse(s1.getPendingAutoCommit());
            int ch1PrepareBefore = ch1.countType(
                    PacketType.PREPARED_STATEMENT_PREPARE_READ_PARAMS.value)
                    + ch1.countType(PacketType.PREPARED_STATEMENT_PREPARE.value);
            int ch1UpdateBefore = ch1.countType(PacketType.PREPARED_STATEMENT_UPDATE.value);

            // Simulate a broken underlying session: isClosed() reports true while
            // the wrapper must replace it and explicitly close the old one.
            wrapper.setSession(new ClosedDelegatedSession(s1));

            int updateCount = ps.executeUpdate();
            assertEquals("prepared update must execute on the reconnected session", 1,
                    updateCount);

            assertEquals("only one reconnect must be created (no S2/S3 split)", 1,
                    factoryCalls.get());
            assertSame("wrapper current session must be S2", s2, wrapper.getSession());
            assertSame("command must point to the wrapper's S2", s2, commandSession(ps));
            assertSame("command must keep holding the wrapper", wrapper, commandWrapper(ps));
            assertTrue("replaced old session S1 must be closed", s1.isClosed());
            assertFalse("new session S2 must stay open", s2.isClosed());
            assertFalse("unused S3 must not be closed", s3.isClosed());
            assertTrue("S3 must never receive any packet", ch3.writes.isEmpty());
            assertEquals("S1 must not receive a late prepare after reconnect",
                    ch1PrepareBefore,
                    ch1.countType(PacketType.PREPARED_STATEMENT_PREPARE_READ_PARAMS.value)
                            + ch1.countType(PacketType.PREPARED_STATEMENT_PREPARE.value));
            assertEquals("S1 must not receive a late update after reconnect",
                    ch1UpdateBefore,
                    ch1.countType(PacketType.PREPARED_STATEMENT_UPDATE.value));
            assertTrue("S2 must receive the prepare request",
                    ch2.countType(PacketType.PREPARED_STATEMENT_PREPARE.value) >= 1);
            assertTrue("S2 must receive the update request",
                    ch2.countType(PacketType.PREPARED_STATEMENT_UPDATE.value) >= 1);
            assertTrue("S2 must restore manual-commit mode",
                    ch2.countType(PacketType.SESSION_SET_AUTO_COMMIT.value) >= 1);
            assertFalse("JDBC autoCommit must remain false after reconnect",
                    jdbc.getAutoCommit());
            assertFalse("S2 pending autoCommit must be false",
                    s2.getPendingAutoCommit());
            assertFalse("S2 published autoCommit must be false",
                    s2.isAutoCommit());
            assertNull("reconnect must not record a connection failure",
                    f.tcps.get(1).getPendingException());
        } finally {
            f.close();
        }
    }
}
