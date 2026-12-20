/*
 * Tenth-round audit regression test: on a shared NIO session all caller-thread
 * protocol sends (ResultClose/ResultReset/ResultChangeId/SessionCancelStatement/
 * PreparedStatementClose) must be encoded and flushed on that session's scheduler
 * thread, never on the JDBC caller thread. Uses a real loopback TCP connection, a
 * real ClientScheduler thread and a capturing NIO channel.
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.SocketChannel;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import com.lealone.client.ClientScheduler;
import com.lealone.client.command.ClientPreparedSQLCommand;
import com.lealone.client.command.ClientSQLCommand;
import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.client.jdbc.JdbcPreparedStatement;
import com.lealone.client.jdbc.JdbcResultSet;
import com.lealone.client.jdbc.JdbcStatement;
import com.lealone.client.result.ClientResult;
import com.lealone.client.session.ClientSession;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.RunMode;
import com.lealone.db.SysProperties;
import com.lealone.db.async.Future;
import com.lealone.db.command.SQLCommand;
import com.lealone.db.scheduler.SchedulerThread;
import com.lealone.db.value.Value;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.NetEventLoop;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.TransferInputStream;
import com.lealone.net.TransferOutputStream;
import com.lealone.net.WritableChannel;
import com.lealone.net.nio.NioWritableChannel;
import com.lealone.server.protocol.PacketType;

public class TenthRoundClientNetSharedSendTest {

    private static final int TOTAL_ROWS = 5;

    private static final class WriteRecord {
        final Thread thread;
        final byte[] bytes;

        WriteRecord(Thread thread, byte[] bytes) {
            this.thread = thread;
            this.bytes = bytes;
        }
    }

    private static final class CapturingNioChannel extends NioWritableChannel {
        final List<WriteRecord> writes = new CopyOnWriteArrayList<>();

        CapturingNioChannel(ClientScheduler scheduler, SocketChannel channel) throws IOException {
            super(scheduler, channel);
        }

        @Override
        public void write(WritableBuffer buffer) {
            ByteBuffer bb = buffer.getByteBuffer().duplicate();
            byte[] copy = new byte[bb.remaining()];
            bb.get(copy);
            writes.add(new WriteRecord(Thread.currentThread(), copy));
            super.write(buffer);
        }
    }

    private static final class ParsedPacket {
        int bodyLength;
        byte direction;
        int packetId;
        int type;
        int sessionId;
        int arg1;
        int arg2;
        int arg3;
        boolean flag;
        String sql;
    }

    private static ParsedPacket parse(byte[] data) {
        ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
        ParsedPacket p = new ParsedPacket();
        p.bodyLength = bb.getInt();
        p.direction = bb.get();
        p.packetId = bb.getInt();
        p.type = bb.getInt();
        p.sessionId = bb.getInt();
        switch (p.type) {
        case 2: // SESSION_CANCEL_STATEMENT
        case 20: // PREPARED_STATEMENT_CLOSE
        case 53: // RESULT_RESET
        case 54: // RESULT_CLOSE
            p.arg1 = bb.getInt();
            break;
        case 52: // RESULT_CHANGE_ID
            p.arg1 = bb.getInt();
            p.arg2 = bb.getInt();
            break;
        case 30: // STATEMENT_QUERY
            p.arg1 = bb.getInt(); // resultId
            p.arg2 = bb.getInt(); // maxRows
            p.arg3 = bb.getInt(); // fetchSize
            p.flag = bb.get() == 1;
            p.sql = readString(bb);
            break;
        default:
            break;
        }
        return p;
    }

    private static String readString(ByteBuffer bb) {
        int len = bb.getInt();
        if (len == -1)
            return null;
        char[] chars = new char[len];
        for (int i = 0; i < len; i++)
            chars[i] = bb.getChar();
        return new String(chars);
    }

    private static void writeString(DataOutputStream out, String s) throws IOException {
        if (s == null) {
            out.writeInt(-1);
        } else {
            out.writeInt(s.length());
            for (int i = 0; i < s.length(); i++)
                out.writeChar(s.charAt(i));
        }
    }

    private static void writeColumn(DataOutputStream out) throws IOException {
        writeString(out, "C");
        writeString(out, null);
        writeString(out, null);
        writeString(out, "C");
        out.writeInt(Value.INT);
        out.writeLong(10L);
        out.writeInt(0);
        out.writeInt(11);
        out.writeBoolean(false);
        out.writeInt(1);
    }

    private static void writeIntRow(DataOutputStream out, int value) throws IOException {
        out.writeBoolean(true);
        out.writeInt(Value.INT);
        out.writeInt(value);
    }

    private static final class Request {
        final int type;
        final int packetId;
        final int sessionId;
        int resultId;
        int fetchSize;
        int count;
        int oldId;
        int newId;
        int statementId;
        int commandId;
        boolean scrollable;
        String sql;

        Request(int type, int packetId, int sessionId) {
            this.type = type;
            this.packetId = packetId;
            this.sessionId = sessionId;
        }
    }

    private static final class FakeServer extends Thread {
        final List<Request> requests = new CopyOnWriteArrayList<>();
        final Map<Integer, Integer> nextRows = new ConcurrentHashMap<>();
        final DataInputStream in;
        final DataOutputStream out;
        final Object outLock = new Object();
        final Socket peer;
        volatile boolean running = true;
        volatile Request pendingSlow;

        FakeServer(Socket peer) throws IOException {
            super("tenth-round-fake-server");
            setDaemon(true);
            this.peer = peer;
            peer.setTcpNoDelay(true);
            this.in = new DataInputStream(new BufferedInputStream(peer.getInputStream()));
            this.out = new DataOutputStream(peer.getOutputStream());
        }

        @Override
        public void run() {
            try {
                while (running) {
                    int bodyLength = in.readInt();
                    byte direction = in.readByte();
                    int packetId = in.readInt();
                    int type = in.readInt();
                    int sessionId = in.readInt();
                    Request req = readRequest(bodyLength, direction, packetId, type, sessionId);
                    if (req == null)
                        break;
                    requests.add(req);
                    handle(req);
                }
            } catch (IOException e) {
                // connection closed by the test fixture
            }
        }

        private Request readRequest(int bodyLength, byte direction, int packetId, int type,
                int sessionId) throws IOException {
            if (direction != TransferOutputStream.REQUEST)
                return null;
            Request req = new Request(type, packetId, sessionId);
            switch (type) {
            case 2: // SESSION_CANCEL_STATEMENT
                req.statementId = in.readInt();
                break;
            case 20: // PREPARED_STATEMENT_CLOSE
                req.commandId = in.readInt();
                break;
            case 30: // STATEMENT_QUERY
                req.resultId = in.readInt();
                in.readInt(); // maxRows
                req.fetchSize = in.readInt();
                req.scrollable = in.readBoolean();
                req.sql = readString();
                break;
            case 50: // RESULT_FETCH_ROWS
                req.resultId = in.readInt();
                req.count = in.readInt();
                break;
            case 52: // RESULT_CHANGE_ID
                req.oldId = in.readInt();
                req.newId = in.readInt();
                break;
            case 53: // RESULT_RESET
            case 54: // RESULT_CLOSE
                req.resultId = in.readInt();
                break;
            default:
                int remaining = bodyLength - 13;
                while (remaining-- > 0)
                    in.readByte();
                break;
            }
            return req;
        }

        private String readString() throws IOException {
            int len = in.readInt();
            if (len == -1)
                return null;
            char[] chars = new char[len];
            for (int i = 0; i < len; i++)
                chars[i] = in.readChar();
            return new String(chars);
        }

        private void handle(Request req) throws IOException {
            switch (req.type) {
            case 2: // SESSION_CANCEL_STATEMENT
                Request slow = pendingSlow;
                if (slow != null) {
                    pendingSlow = null;
                    writeQueryAck(slow, 0, 0, 0);
                }
                break;
            case 30: // STATEMENT_QUERY
                if (req.sql != null && req.sql.contains("SLOW")) {
                    pendingSlow = req;
                } else {
                    int initial = Math.min(req.scrollable ? 2 : Math.min(req.fetchSize, TOTAL_ROWS),
                            TOTAL_ROWS);
                    writeQueryAck(req, TOTAL_ROWS, initial, 1);
                    nextRows.put(req.resultId, initial);
                }
                break;
            case 50: // RESULT_FETCH_ROWS
                writeFetchRowsAck(req);
                break;
            case 52: // RESULT_CHANGE_ID
                Integer state = nextRows.remove(req.oldId);
                if (state != null)
                    nextRows.put(req.newId, state);
                break;
            case 53: // RESULT_RESET
                nextRows.put(req.resultId, 0);
                break;
            case 54: // RESULT_CLOSE
                nextRows.remove(req.resultId);
                break;
            default:
                break;
            }
        }

        private void writeQueryAck(Request req, int rowCount, int initialRows, int fetchSizeField)
                throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream p = new DataOutputStream(bytes);
            p.writeInt(rowCount);
            p.writeInt(1); // columnCount
            p.writeInt(fetchSizeField);
            writeColumn(p);
            for (int i = 0; i < initialRows; i++)
                writeIntRow(p, i);
            // If the client asked for more rows than this batch contains, terminate the
            // initial batch exactly like ResultFetchRowsAck.writeRow does.
            if (rowCount > 0 && req.fetchSize > initialRows)
                p.writeBoolean(false);
            p.flush();
            writeFrame(req.packetId, 1000, bytes.toByteArray());
        }

        private void writeFetchRowsAck(Request req) throws IOException {
            int next = nextRows.getOrDefault(req.resultId, 0);
            int available = Math.max(0, TOTAL_ROWS - next);
            int send = Math.min(Math.max(req.count, 0), available);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream p = new DataOutputStream(bytes);
            for (int i = 0; i < send; i++)
                writeIntRow(p, next + i);
            if (send < req.count)
                p.writeBoolean(false);
            p.flush();
            nextRows.put(req.resultId, next + send);
            writeFrame(req.packetId, 1000, bytes.toByteArray());
        }

        private void writeFrame(int packetId, int status, byte[] payload) throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream d = new DataOutputStream(bytes);
            d.writeByte(TransferOutputStream.RESPONSE);
            d.writeInt(packetId);
            d.writeInt(status);
            d.write(payload);
            d.flush();
            byte[] body = bytes.toByteArray();
            synchronized (outLock) {
                out.writeInt(body.length);
                out.write(body);
                out.flush();
            }
        }

        Request awaitQuery(String sql, long timeoutMs) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (System.nanoTime() < deadline) {
                for (Request r : requests) {
                    if (r.type == 30 && sql.equals(r.sql))
                        return r;
                }
                Thread.sleep(5L);
            }
            throw new AssertionError("fake server did not receive query: " + sql);
        }

        Request awaitCount(int type, int count, long timeoutMs) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (System.nanoTime() < deadline) {
                int seen = 0;
                for (Request r : requests) {
                    if (r.type == type && ++seen == count)
                        return r;
                }
                Thread.sleep(5L);
            }
            throw new AssertionError("fake server did not receive " + count + " requests of type "
                    + type);
        }

        void closeQuietly() {
            running = false;
            try {
                peer.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static final class Fixture implements AutoCloseable {
        final ServerSocket server;
        final Socket peer;
        final SocketChannel clientChannel;
        final ClientScheduler scheduler;
        final SchedulerThread schedulerThread;
        final CapturingNioChannel channel;
        final TcpClientConnection tcp;
        final ConnectionInfo ci;
        final ClientSession session;
        final JdbcConnection jdbc;
        final FakeServer fakeServer;
        final int sessionId = 11;

        Fixture() throws Exception {
            server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
            clientChannel = SocketChannel.open(server.getLocalSocketAddress());
            peer = server.accept();
            clientChannel.configureBlocking(false);
            clientChannel.socket().setTcpNoDelay(true);
            peer.setTcpNoDelay(true);
            Map<String, String> config = new HashMap<>();
            config.put("scheduler_loop_interval", "10");
            scheduler = new ClientScheduler(0, 1, config);
            schedulerThread = scheduler.getThread();
            schedulerThread.setDaemon(true);
            channel = new CapturingNioChannel(scheduler, clientChannel);
            tcp = new TcpClientConnection(channel, null, 4, true, scheduler.getInputBuffer(),
                    scheduler.getOutputBuffer());
            tcp.setInetSocketAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(),
                    server.getLocalPort()));
            channel.setAsyncConnection(tcp);
            channel.setInputBuffer(scheduler.getInputBuffer());
            ci = new ConnectionInfo("jdbc:lealone:tcp://127.0.0.1:" + server.getLocalPort()
                    + "/lealone?user=root&password=");
            session = newClientSession(tcp, ci, "127.0.0.1:" + server.getLocalPort(), sessionId);
            session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
            session.setAutoCommit(true);
            session.setRunMode(RunMode.CLIENT_SERVER);
            session.setScheduler(scheduler);
            scheduler.addSession(session);
            assertTrue(tcp.addSession(sessionId, session));
            scheduler.getNetEventLoop().register(tcp);
            fakeServer = new FakeServer(peer);
            scheduler.start();
            fakeServer.start();
            jdbc = new JdbcConnection(session, ci);
        }

        ParsedPacket onlyNewWrite(int previousCount, int expectedType) {
            List<WriteRecord> writes = channel.writes;
            assertEquals("expected exactly one protocol write, got "
                    + describe(writes.subList(previousCount, writes.size())), previousCount + 1,
                    writes.size());
            WriteRecord record = writes.get(previousCount);
            assertSame("protocol write must happen on the session scheduler thread",
                    schedulerThread, record.thread);
            assertTrue("unexpected writer thread name: " + record.thread.getName(),
                    record.thread.getName().startsWith("CScheduleService"));
            ParsedPacket p = parse(record.bytes);
            assertEquals(TransferOutputStream.REQUEST, p.direction);
            assertEquals("wrong packet type", expectedType, p.type);
            assertEquals(sessionId, p.sessionId);
            assertEquals(record.bytes.length - 4, p.bodyLength);
            return p;
        }

        void assertAllWritesOnSchedulerThread() {
            for (WriteRecord record : channel.writes) {
                assertSame("all shared connection writes must be on the scheduler thread, found "
                        + record.thread.getName(), schedulerThread, record.thread);
            }
        }

        @Override
        public void close() throws Exception {
            try {
                tcp.close();
            } catch (Throwable ignored) {
            }
            try {
                Object loop = scheduler.getNetEventLoop();
                if (loop instanceof NetEventLoop)
                    ((NetEventLoop) loop).close();
            } catch (Throwable ignored) {
            }
            try {
                scheduler.stop();
            } catch (Throwable ignored) {
            }
            if (schedulerThread != null)
                schedulerThread.join(2000);
            fakeServer.closeQuietly();
            fakeServer.join(2000);
            try {
                server.close();
            } catch (Throwable ignored) {
            }
            try {
                clientChannel.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String describe(List<WriteRecord> records) {
        StringBuilder sb = new StringBuilder();
        for (WriteRecord r : records) {
            ParsedPacket p = parse(r.bytes);
            if (sb.length() > 0)
                sb.append(',');
            sb.append(p.type).append('@').append(r.thread.getName());
        }
        return sb.toString();
    }

    private static ClientSession newClientSession(TcpClientConnection tcp, ConnectionInfo ci,
            String server, int id) throws Exception {
        Constructor<ClientSession> ctor = ClientSession.class.getDeclaredConstructor(
                TcpClientConnection.class, ConnectionInfo.class, String.class, int.class);
        ctor.setAccessible(true);
        return ctor.newInstance(tcp, ci, server, id);
    }

    private static JdbcStatement newStatement(Fixture f, int type, int fetchSize)
            throws Exception {
        JdbcStatement st = f.jdbc.createStatement(type, ResultSet.CONCUR_READ_ONLY);
        st.setFetchSize(fetchSize);
        return st;
    }

    private static int countWrites(Fixture f) {
        return f.channel.writes.size();
    }

    @Test(timeout = 20000)
    public void resultSetCloseWritesResultCloseOnSchedulerThread() throws Exception {
        try (Fixture f = new Fixture()) {
            JdbcStatement st = newStatement(f, ResultSet.TYPE_FORWARD_ONLY, 2);
            try {
                ResultSet rs = st.executeQuery("SELECT CLOSE_RS");
                Request query = f.fakeServer.awaitQuery("SELECT CLOSE_RS", 3000);
                assertFalse(rs.isClosed());
                int before = countWrites(f);
                rs.close();
                ParsedPacket p = f.onlyNewWrite(before, PacketType.RESULT_CLOSE.value);
                assertEquals(query.resultId, p.arg1);
                assertTrue(rs.isClosed());
                f.assertAllWritesOnSchedulerThread();
            } finally {
                st.close();
            }
        }
    }

    @Test(timeout = 20000)
    public void statementCloseWritesResultCloseOnSchedulerThread() throws Exception {
        try (Fixture f = new Fixture()) {
            JdbcStatement st = newStatement(f, ResultSet.TYPE_FORWARD_ONLY, 2);
            ResultSet rs = st.executeQuery("SELECT CLOSE_ST");
            Request query = f.fakeServer.awaitQuery("SELECT CLOSE_ST", 3000);
            assertFalse(rs.isClosed());
            int before = countWrites(f);
            st.close();
            ParsedPacket p = f.onlyNewWrite(before, PacketType.RESULT_CLOSE.value);
            assertEquals(query.resultId, p.arg1);
            assertTrue(rs.isClosed());
            assertTrue(st.isClosed());
            f.assertAllWritesOnSchedulerThread();
        }
    }

    @Test(timeout = 20000)
    public void consumingAllRowsSendsResultCloseOnSchedulerThread() throws Exception {
        try (Fixture f = new Fixture()) {
            JdbcStatement st = newStatement(f, ResultSet.TYPE_FORWARD_ONLY, 2);
            try {
                ResultSet rs = st.executeQuery("SELECT ALL_ROWS");
                Request query = f.fakeServer.awaitQuery("SELECT ALL_ROWS", 3000);
                int rows = 0;
                while (rs.next())
                    rows++;
                assertEquals(TOTAL_ROWS, rows);
                boolean sawResultClose = false;
                for (WriteRecord record : f.channel.writes) {
                    assertSame(f.schedulerThread, record.thread);
                    ParsedPacket p = parse(record.bytes);
                    if (p.type == PacketType.RESULT_CLOSE.value) {
                        assertEquals(query.resultId, p.arg1);
                        sawResultClose = true;
                    }
                }
                assertTrue("normal end-of-result close must still send ResultClose on scheduler",
                        sawResultClose);
                f.assertAllWritesOnSchedulerThread();
            } finally {
                st.close();
            }
        }
    }

    @Test(timeout = 20000)
    public void getMoreResultsClosesResultSetOnSchedulerThread() throws Exception {
        try (Fixture f = new Fixture()) {
            JdbcStatement st = newStatement(f, ResultSet.TYPE_FORWARD_ONLY, 2);
            try {
                ResultSet rs = st.executeQuery("SELECT MORE_RESULTS");
                Request query = f.fakeServer.awaitQuery("SELECT MORE_RESULTS", 3000);
                assertFalse(rs.isClosed());
                int before = countWrites(f);
                assertFalse(st.getMoreResults());
                ParsedPacket p = f.onlyNewWrite(before, PacketType.RESULT_CLOSE.value);
                assertEquals(query.resultId, p.arg1);
                assertTrue(rs.isClosed());
                f.assertAllWritesOnSchedulerThread();
            } finally {
                st.close();
            }
        }
    }

    @Test(timeout = 20000)
    public void resetWritesResultResetOnSchedulerThread() throws Exception {
        try (Fixture f = new Fixture()) {
            JdbcStatement st = newStatement(f, ResultSet.TYPE_SCROLL_INSENSITIVE, 2);
            try {
                ResultSet rs = st.executeQuery("SELECT RESET_RS");
                Request query = f.fakeServer.awaitQuery("SELECT RESET_RS", 3000);
                assertTrue(rs.next());
                int before = countWrites(f);
                rs.beforeFirst();
                ParsedPacket p = f.onlyNewWrite(before, PacketType.RESULT_RESET.value);
                assertEquals(query.resultId, p.arg1);
                f.assertAllWritesOnSchedulerThread();
            } finally {
                st.close();
            }
        }
    }

    @Test(timeout = 20000)
    public void remapIfOldWritesResultChangeIdOnSchedulerThread() throws Exception {
        try (Fixture f = new Fixture()) {
            JdbcStatement st = newStatement(f, ResultSet.TYPE_FORWARD_ONLY, 2);
            try {
                ResultSet rs = st.executeQuery("SELECT REMAP_RS");
                Request query = f.fakeServer.awaitQuery("SELECT REMAP_RS", 3000);
                int target = query.resultId + SysProperties.SERVER_CACHED_OBJECTS / 2;
                while (f.tcp.getCurrentId() < target)
                    f.tcp.getNextId();
                int beforeWrite = countWrites(f);
                int idBefore = f.tcp.getCurrentId();
                assertTrue(rs.next());
                assertEquals(beforeWrite + 1, countWrites(f));
                WriteRecord record = f.channel.writes.get(beforeWrite);
                assertSame(f.schedulerThread, record.thread);
                ParsedPacket change = parse(record.bytes);
                assertEquals(PacketType.RESULT_CHANGE_ID.value, change.type);
                assertEquals(query.resultId, change.arg1);
                assertEquals(idBefore + 1, change.arg2);
                int closeBefore = countWrites(f);
                rs.close();
                ParsedPacket close = f.onlyNewWrite(closeBefore, PacketType.RESULT_CLOSE.value);
                assertEquals("local resultId must follow the remapped id", idBefore + 1, close.arg1);
                f.assertAllWritesOnSchedulerThread();
            } finally {
                st.close();
            }
        }
    }

    @Test(timeout = 20000)
    public void cancelWritesSessionCancelStatementOnSchedulerThread() throws Exception {
        try (Fixture f = new Fixture()) {
            JdbcStatement st = newStatement(f, ResultSet.TYPE_FORWARD_ONLY, 2);
            try {
                Future<ResultSet> future = st.executeQueryAsync("SELECT SLOW");
                Request slow = f.fakeServer.awaitQuery("SELECT SLOW", 3000);
                int before = countWrites(f);
                st.cancel();
                ParsedPacket cancel = f.onlyNewWrite(before,
                        PacketType.SESSION_CANCEL_STATEMENT.value);
                assertEquals("cancel must target the executing command id", slow.packetId,
                        cancel.arg1);
                Request received = f.fakeServer.awaitCount(2, 1, 3000);
                assertEquals(slow.packetId, received.statementId);
                // The fake server responds to the slow query after seeing the cancel
                // request; the pending execute must complete rather than hang.
                ResultSet rs = future.get(3000);
                assertNotNull(rs);
                rs.close();
                f.assertAllWritesOnSchedulerThread();
            } finally {
                st.close();
            }
        }
    }

    @Test(timeout = 20000)
    public void concurrentSharedSessionClosesKeepStrictSingleWriterOnSchedulerThread()
            throws Exception {
        try (Fixture f = new Fixture()) {
            ClientSession session2 = newClientSession(f.tcp, f.ci,
                    "127.0.0.1:" + f.server.getLocalPort(), 22);
            session2.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
            session2.setAutoCommit(true);
            session2.setRunMode(RunMode.CLIENT_SERVER);
            session2.setScheduler(f.scheduler);
            f.scheduler.addSession(session2);
            assertTrue(f.tcp.addSession(22, session2));
            JdbcConnection jdbc2 = new JdbcConnection(session2, f.ci);
            JdbcStatement st1 = newStatement(f, ResultSet.TYPE_FORWARD_ONLY, 2);
            JdbcStatement st2 = jdbc2.createStatement(ResultSet.TYPE_FORWARD_ONLY,
                    ResultSet.CONCUR_READ_ONLY);
            st2.setFetchSize(2);
            try {
                ResultSet rs1 = st1.executeQuery("SELECT SHARED_1");
                ResultSet rs2 = st2.executeQuery("SELECT SHARED_2");
                Request q1 = f.fakeServer.awaitQuery("SELECT SHARED_1", 3000);
                Request q2 = f.fakeServer.awaitQuery("SELECT SHARED_2", 3000);
                int before = countWrites(f);
                CountDownLatch start = new CountDownLatch(1);
                Thread t1 = new Thread(() -> {
                    try {
                        start.await();
                        rs1.close();
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }, "tenth-round-shared-close-1");
                Thread t2 = new Thread(() -> {
                    try {
                        start.await();
                        rs2.close();
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }, "tenth-round-shared-close-2");
                t1.start();
                t2.start();
                start.countDown();
                t1.join(3000);
                t2.join(3000);
                assertFalse(t1.isAlive());
                assertFalse(t2.isAlive());
                assertTrue(rs1.isClosed());
                assertTrue(rs2.isClosed());
                List<WriteRecord> writes = f.channel.writes;
                assertEquals("each caller-thread close must produce exactly one write", before + 2,
                        writes.size());
                java.util.Set<Integer> resultIds = new java.util.HashSet<>();
                java.util.Set<Integer> sessionIds = new java.util.HashSet<>();
                for (int i = before; i < writes.size(); i++) {
                    WriteRecord record = writes.get(i);
                    assertSame("concurrent shared closes must have one writer thread",
                            f.schedulerThread, record.thread);
                    ParsedPacket p = parse(record.bytes);
                    assertEquals(PacketType.RESULT_CLOSE.value, p.type);
                    resultIds.add(p.arg1);
                    sessionIds.add(p.sessionId);
                }
                assertTrue(resultIds.contains(q1.resultId));
                assertTrue(resultIds.contains(q2.resultId));
                assertTrue(sessionIds.contains(11));
                assertTrue(sessionIds.contains(22));
                f.assertAllWritesOnSchedulerThread();
            } finally {
                st1.close();
                st2.close();
            }
        }
    }

    private static JdbcPreparedStatement newPreparedStatement(Fixture f, int commandId,
            int resultId) throws Exception {
        ClientPreparedSQLCommand cmd = new ClientPreparedSQLCommand(f.session, "SELECT ?", 100);
        Field commandIdField = ClientSQLCommand.class.getDeclaredField("commandId");
        commandIdField.setAccessible(true);
        commandIdField.setInt(cmd, commandId);
        Constructor<JdbcPreparedStatement> ctor = JdbcPreparedStatement.class.getDeclaredConstructor(
                JdbcConnection.class, String.class, int.class, int.class, int.class,
                boolean.class, SQLCommand.class);
        ctor.setAccessible(true);
        JdbcPreparedStatement ps = ctor.newInstance(f.jdbc, "SELECT ?", 91,
                ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY, false, cmd);
        NetBuffer in = new NetBuffer(DataBuffer.createDirect());
        TransferInputStream tin = new TransferInputStream(in);
        ClientResult result = ClientResult.create(f.session, tin, resultId, 0, 1, 0);
        JdbcResultSet rs = new JdbcResultSet(ps, result, 500 + resultId);
        Method setResultSet = JdbcStatement.class.getDeclaredMethod("setResultSet",
                JdbcResultSet.class);
        setResultSet.setAccessible(true);
        setResultSet.invoke(ps, rs);
        return ps;
    }

    @Test(timeout = 20000)
    public void normalRemotePreparedStatementCloseSendsBothPacketsOnSchedulerThread()
            throws Exception {
        try (Fixture f = new Fixture()) {
            JdbcPreparedStatement ps = newPreparedStatement(f, 42, 77);
            ResultSet rs = ps.getResultSet();
            assertNotNull(rs);
            assertFalse(rs.isClosed());
            int before = countWrites(f);
            ps.close();
            List<WriteRecord> writes = f.channel.writes;
            assertEquals("expected ResultClose + PreparedStatementClose, got "
                    + describe(writes.subList(before, writes.size())), before + 2, writes.size());
            WriteRecord first = writes.get(before);
            WriteRecord second = writes.get(before + 1);
            assertSame(f.schedulerThread, first.thread);
            assertSame(f.schedulerThread, second.thread);
            ParsedPacket resultClose = parse(first.bytes);
            ParsedPacket preparedClose = parse(second.bytes);
            assertEquals(PacketType.RESULT_CLOSE.value, resultClose.type);
            assertEquals(77, resultClose.arg1);
            assertEquals(PacketType.PREPARED_STATEMENT_CLOSE.value, preparedClose.type);
            assertEquals(42, preparedClose.arg1);
            assertTrue(ps.isClosed());
            assertTrue(rs.isClosed());
            f.assertAllWritesOnSchedulerThread();
        }
    }

    private static final class BioCaptureChannel implements WritableChannel {
        final List<WriteRecord> writes = new CopyOnWriteArrayList<>();
        final boolean bio;
        volatile boolean closed;

        BioCaptureChannel(boolean bio) {
            this.bio = bio;
        }

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19212;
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
            ByteBuffer bb = buffer.getByteBuffer().duplicate();
            byte[] copy = new byte[bb.remaining()];
            bb.get(copy);
            writes.add(new WriteRecord(Thread.currentThread(), copy));
            buffer.recycle();
        }
    }

    @Test(timeout = 10000)
    public void normalRemotePreparedStatementCloseOnBioSendsBothPacketsOnCallerThread()
            throws Exception {
        BioCaptureChannel channel = new BioCaptureChannel(true);
        NetBuffer in = new NetBuffer(DataBuffer.createDirect());
        NetBuffer out = new NetBuffer(DataBuffer.createDirect());
        TcpClientConnection tcp = new TcpClientConnection(channel, null, 1, false, in, out);
        tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19212));
        ConnectionInfo ci = new ConnectionInfo(
                "jdbc:lealone:tcp://127.0.0.1:19212/lealone?user=root&password=");
        ClientSession session = newClientSession(tcp, ci, "127.0.0.1:19212", 13);
        session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
        tcp.addSession(13, session);
        JdbcConnection jdbc = new JdbcConnection(session, ci);

        ClientPreparedSQLCommand cmd = new ClientPreparedSQLCommand(session, "SELECT ?", 100);
        Field commandIdField = ClientSQLCommand.class.getDeclaredField("commandId");
        commandIdField.setAccessible(true);
        commandIdField.setInt(cmd, 43);
        Constructor<JdbcPreparedStatement> ctor = JdbcPreparedStatement.class.getDeclaredConstructor(
                JdbcConnection.class, String.class, int.class, int.class, int.class,
                boolean.class, SQLCommand.class);
        ctor.setAccessible(true);
        JdbcPreparedStatement ps = ctor.newInstance(jdbc, "SELECT ?", 92,
                ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY, false, cmd);
        NetBuffer resultIn = new NetBuffer(DataBuffer.createDirect());
        TransferInputStream tin = new TransferInputStream(resultIn);
        ClientResult result = ClientResult.create(session, tin, 78, 0, 1, 0);
        JdbcResultSet rs = new JdbcResultSet(ps, result, 578);
        Method setResultSet = JdbcStatement.class.getDeclaredMethod("setResultSet",
                JdbcResultSet.class);
        setResultSet.setAccessible(true);
        setResultSet.invoke(ps, rs);

        Thread caller = Thread.currentThread();
        ps.close();
        assertEquals(2, channel.writes.size());
        for (WriteRecord record : channel.writes) {
            assertSame("BIO close must stay on the calling(BIO) thread", caller, record.thread);
        }
        ParsedPacket resultClose = parse(channel.writes.get(0).bytes);
        ParsedPacket preparedClose = parse(channel.writes.get(1).bytes);
        assertEquals(PacketType.RESULT_CLOSE.value, resultClose.type);
        assertEquals(78, resultClose.arg1);
        assertEquals(PacketType.PREPARED_STATEMENT_CLOSE.value, preparedClose.type);
        assertEquals(43, preparedClose.arg1);
        assertTrue(ps.isClosed());
        assertTrue(rs.isClosed());
        assertTrue(channel.writes.stream().noneMatch(w -> w.thread == null));
    }

    private static JdbcResultSet attachSyntheticResult(JdbcStatement st, ClientSession session,
            int resultId) throws Exception {
        NetBuffer in = new NetBuffer(DataBuffer.createDirect());
        TransferInputStream tin = new TransferInputStream(in);
        ClientResult result = ClientResult.create(session, tin, resultId, 0, 1, 0);
        JdbcResultSet rs = new JdbcResultSet(st, result, 500 + resultId);
        Method setResultSet = JdbcStatement.class.getDeclaredMethod("setResultSet",
                JdbcResultSet.class);
        setResultSet.setAccessible(true);
        setResultSet.invoke(st, rs);
        return rs;
    }

    @Test(timeout = 15000)
    public void blockedSchedulerCloseIsBoundedAndNeverWritesFromCallerThread() throws Exception {
        Map<String, String> config = new HashMap<>();
        config.put("scheduler_loop_interval", "10");
        // Construct but never start the scheduler: submitted tasks stay queued forever.
        ClientScheduler scheduler = new ClientScheduler(0, 1, config);
        BioCaptureChannel channel = new BioCaptureChannel(false);
        NetBuffer in = new NetBuffer(DataBuffer.createDirect());
        NetBuffer out = new NetBuffer(DataBuffer.createDirect());
        TcpClientConnection tcp = new TcpClientConnection(channel, null, 4, true, in, out);
        tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19212));
        ConnectionInfo ci = new ConnectionInfo(
                "jdbc:lealone:tcp://127.0.0.1:19212/lealone?user=root&password=");
        ClientSession session = newClientSession(tcp, ci, "127.0.0.1:19212", 14);
        session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
        session.setScheduler(scheduler);
        scheduler.addSession(session);
        assertTrue(tcp.addSession(14, session));
        JdbcConnection jdbc = new JdbcConnection(session, ci);

        JdbcStatement st = jdbc.createStatement();
        JdbcResultSet rs = attachSyntheticResult(st, session, 99);
        long start = System.nanoTime();
        rs.close();
        long closeElapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue("blocked scheduler ResultSet.close must be bounded, elapsed=" + closeElapsed,
                closeElapsed < 5000);
        assertTrue("result set must detach locally after send timeout", rs.isClosed());
        assertEquals("caller thread must not write into the shared output buffer", 0,
                channel.writes.size());

        JdbcStatement st2 = jdbc.createStatement();
        attachSyntheticResult(st2, session, 100);
        start = System.nanoTime();
        st2.close();
        long stCloseElapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue("blocked scheduler Statement.close must be bounded, elapsed="
                + stCloseElapsed, stCloseElapsed < 5000);
        assertTrue("statement must detach locally after send timeout", st2.isClosed());
        assertEquals("caller thread must not write into the shared output buffer", 0,
                channel.writes.size());

        JdbcStatement st3 = jdbc.createStatement(ResultSet.TYPE_SCROLL_INSENSITIVE,
                ResultSet.CONCUR_READ_ONLY);
        NetBuffer rowIn = new NetBuffer(DataBuffer.createDirect());
        rowIn.appendByte((byte) 1);
        rowIn.flip();
        ClientResult resetResult = ClientResult.create(session, new TransferInputStream(rowIn),
                101, 0, 2, 1);
        JdbcResultSet rs3 = new JdbcResultSet(st3, resetResult, 601);
        Method setResultSet = JdbcStatement.class.getDeclaredMethod("setResultSet",
                JdbcResultSet.class);
        setResultSet.setAccessible(true);
        setResultSet.invoke(st3, rs3);
        assertTrue(rs3.next());
        start = System.nanoTime();
        try {
            rs3.beforeFirst();
            fail("expected bounded reset timeout");
        } catch (SQLException expected) {
            // expected timeout fallback
        }
        long resetElapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue("blocked scheduler reset must be bounded, elapsed=" + resetElapsed,
                resetElapsed < 5000);
        assertEquals("caller thread must not write during reset fallback", 0,
                channel.writes.size());
        start = System.nanoTime();
        rs3.close();
        long detachedCloseElapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue("reset failure must detach locally so close does not wait again, elapsed="
                + detachedCloseElapsed, detachedCloseElapsed < 1000);
        assertTrue(rs3.isClosed());
    }
}
