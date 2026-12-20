/*
 * Ninth-round audit regression test: prepared statement timeout/stale/expired-deadline
 * close fallbacks for a remote session must detach locally without sending protocol
 * packets from the caller thread.
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.sql.ResultSet;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.lealone.client.command.ClientPreparedSQLCommand;
import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.client.jdbc.JdbcPreparedStatement;
import com.lealone.client.jdbc.JdbcResultSet;
import com.lealone.client.jdbc.JdbcStatement;
import com.lealone.client.result.ClientResult;
import com.lealone.client.session.ClientSession;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.DataBuffer;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.async.AsyncTask;
import com.lealone.db.command.CommandParameter;
import com.lealone.db.command.SQLCommand;
import com.lealone.db.session.DelegatedSession;
import com.lealone.db.session.Session;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueString;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.TransferInputStream;
import com.lealone.net.WritableChannel;

public class NinthRoundClientNetPreparedCloseTest {

    private static final class CountingChannel implements WritableChannel {
        final boolean bio;
        volatile boolean closed;
        final AtomicInteger writes = new AtomicInteger();
        final List<String> writeThreads = new CopyOnWriteArrayList<>();

        CountingChannel(boolean bio) {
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
            writes.incrementAndGet();
            writeThreads.add(Thread.currentThread().getName());
            buffer.recycle();
        }
    }

    private static final class TrackingValue extends ValueString {
        final AtomicBoolean closed = new AtomicBoolean();

        TrackingValue(String value) {
            super(value);
        }

        @Override
        public void close() {
            closed.set(true);
        }
    }

    private static final class SimpleParameter implements CommandParameter {
        final int index;
        final Value value;

        SimpleParameter(int index, Value value) {
            this.index = index;
            this.value = value;
        }

        @Override
        public int getIndex() {
            return index;
        }

        @Override
        public void setValue(Value value, boolean closeOld) {
        }

        @Override
        public void setValue(Value value) {
        }

        @Override
        public Value getValue() {
            return value;
        }

        @Override
        public void checkSet() {
        }

        @Override
        public boolean isValueSet() {
            return value != null;
        }

        @Override
        public int getType() {
            return value == null ? Value.NULL : value.getType();
        }

        @Override
        public long getPrecision() {
            return 0;
        }

        @Override
        public int getScale() {
            return 0;
        }

        @Override
        public int getNullable() {
            return 0;
        }
    }

    private static final class RemoteFixture implements AutoCloseable {
        final CountingChannel channel = new CountingChannel(false);
        final TcpClientConnection tcp;
        final ClientSession realSession;
        final DelegatedSession delegate;
        JdbcConnection jdbc;
        final ConnectionInfo ci;
        volatile boolean expireDeadlineOnDrop;
        volatile boolean failDroppedTaskImmediately;

        RemoteFixture(boolean dropSchedulerTasks) throws Exception {
            NetBuffer in = new NetBuffer(DataBuffer.createDirect());
            NetBuffer out = new NetBuffer(DataBuffer.createDirect());
            tcp = new TcpClientConnection(channel, null, 4, true, in, out);
            tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19211));
            ci = new ConnectionInfo(
                    "jdbc:lealone:tcp://127.0.0.1:19211/lealone?user=root&password=");
            Constructor<ClientSession> ctor = ClientSession.class.getDeclaredConstructor(
                    TcpClientConnection.class, ConnectionInfo.class, String.class, int.class);
            ctor.setAccessible(true);
            realSession = ctor.newInstance(tcp, ci, "127.0.0.1:19211", 31);
            assertTrue(tcp.addSession(31, realSession));
            delegate = new DelegatedSession(realSession) {
                @Override
                public <T> void execute(boolean async, AsyncCallback<T> ac, AsyncTask task) {
                    if (dropSchedulerTasks) {
                        // Simulate a blocked scheduler: accept the task but never run
                        // or complete the callback.
                        if (expireDeadlineOnDrop && jdbc != null) {
                            try {
                                setCloseDeadlineMillis(System.currentTimeMillis() - 1L);
                            } catch (Exception ignored) {
                            }
                        }
                        if (failDroppedTaskImmediately) {
                            ac.setAsyncResult(new RuntimeException("synthetic blocked scheduler"));
                        }
                        return;
                    }
                    super.execute(async, ac, task);
                }

                @Override
                public void close() {
                    // Isolate statement/connection close from SessionClose protocol I/O;
                    // this fixture verifies prepared statement fallback only.
                }
            };
            jdbc = new JdbcConnection(delegate, ci);
        }

        void setCloseDeadlineMillis(long value) throws Exception {
            Field field = JdbcConnection.class.getDeclaredField("closeDeadlineMillis");
            field.setAccessible(true);
            field.setLong(jdbc, value);
        }

        ClientPreparedSQLCommand newCommand(String sql) {
            return new ClientPreparedSQLCommand(realSession, sql, 100);
        }

        JdbcPreparedStatement newPreparedStatement(SQLCommand command, int id) throws Exception {
            Constructor<JdbcPreparedStatement> ctor = JdbcPreparedStatement.class
                    .getDeclaredConstructor(JdbcConnection.class, String.class, int.class,
                            int.class, int.class, boolean.class, SQLCommand.class);
            ctor.setAccessible(true);
            return ctor.newInstance(jdbc, "SELECT ?", id, ResultSet.TYPE_FORWARD_ONLY,
                    ResultSet.CONCUR_READ_ONLY, false, command);
        }

        JdbcResultSet attachResultSet(JdbcPreparedStatement ps, int resultId) throws Exception {
            NetBuffer in = new NetBuffer(DataBuffer.createDirect());
            TransferInputStream tin = new TransferInputStream(in);
            // rowCount=1 preserves resultId > 0; fetchSize=0 makes construction row-free.
            ClientResult result = ClientResult.create(realSession, tin, resultId, 0, 1, 0);
            JdbcResultSet rs = new JdbcResultSet(ps, result, 500 + resultId);
            Method setResultSet = JdbcStatement.class.getDeclaredMethod("setResultSet",
                    JdbcResultSet.class);
            setResultSet.setAccessible(true);
            setResultSet.invoke(ps, rs);
            return rs;
        }

        @Override
        public void close() {
            try {
                tcp.close();
            } catch (Throwable ignored) {
            }
            channel.close();
        }
    }

    private static Object commandSession(ClientPreparedSQLCommand command) throws Exception {
        Field field = com.lealone.client.command.ClientSQLCommand.class.getDeclaredField("session");
        field.setAccessible(true);
        return field.get(command);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    @Test(timeout = 10000)
    public void expiredDeadlinePreparedStatementCloseDetachesLocallyWithoutProtocolWrites()
            throws Exception {
        try (RemoteFixture f = new RemoteFixture(false)) {
            TrackingValue value = new TrackingValue("x");
            ClientPreparedSQLCommand cmd = f.newCommand("SELECT ?");
            cmd.getParameters().add(new SimpleParameter(1, value));
            JdbcPreparedStatement ps = f.newPreparedStatement(cmd, 11);
            JdbcResultSet rs = f.attachResultSet(ps, 77);
            assertNotNull(cmd.getParameters());
            assertFalse(ps.isClosed());
            assertFalse(rs.isClosed());

            f.setCloseDeadlineMillis(System.currentTimeMillis() - 1L);
            ps.close();

            assertEquals("fallback must not write any protocol packet: " + f.channel.writeThreads,
                    0, f.channel.writes.get());
            assertTrue("statement must be locally detached", ps.isClosed());
            assertTrue("old result set must be locally detached", rs.isClosed());
            assertTrue("command parameters must be released", value.closed.get());
            assertNull("command parameters reference must be cleared", cmd.getParameters());
            assertNull("command session reference must be cleared", commandSession(cmd));
            assertEquals("session must stay attached to shared tcp connection", 1,
                    f.tcp.getSharedSize());
            assertFalse(f.tcp.isClosed());
            assertFalse(f.channel.closed);
        }
    }

    @Test(timeout = 10000)
    public void staleSessionPreparedStatementCloseDetachesLocallyWithoutProtocolWrites()
            throws Exception {
        try (RemoteFixture f = new RemoteFixture(false)) {
            TrackingValue value = new TrackingValue("y");
            ClientPreparedSQLCommand cmd = f.newCommand("SELECT ?");
            cmd.getParameters().add(new SimpleParameter(1, value));
            JdbcPreparedStatement ps = f.newPreparedStatement(cmd, 12);
            JdbcResultSet rs = f.attachResultSet(ps, 78);
            // Replace the current session so the statement's captured session is stale.
            f.jdbc.setSession(new DelegatedSession(f.realSession));

            ps.close();

            assertEquals("stale fallback must not write any protocol packet: "
                    + f.channel.writeThreads, 0, f.channel.writes.get());
            assertTrue(ps.isClosed());
            assertTrue(rs.isClosed());
            assertTrue(value.closed.get());
            assertNull(cmd.getParameters());
            assertNull(commandSession(cmd));
        }
    }

    @Test(timeout = 15000)
    public void connectionCloseWithBlockedSchedulerDetachesAllCachedStatementsLocally()
            throws Exception {
        try (RemoteFixture f = new RemoteFixture(true)) {
            TrackingValue value1 = new TrackingValue("a");
            TrackingValue value2 = new TrackingValue("b");
            ClientPreparedSQLCommand cmd1 = f.newCommand("SELECT ?");
            cmd1.getParameters().add(new SimpleParameter(1, value1));
            ClientPreparedSQLCommand cmd2 = f.newCommand("SELECT ?");
            cmd2.getParameters().add(new SimpleParameter(1, value2));
            JdbcPreparedStatement first = f.newPreparedStatement(cmd1, 13);
            JdbcPreparedStatement second = f.newPreparedStatement(cmd2, 14);
            JdbcResultSet rs1 = f.attachResultSet(first, 81);
            JdbcResultSet rs2 = f.attachResultSet(second, 82);
            setField(f.jdbc, "getTIL", first);
            setField(f.jdbc, "setTIL", second);
            // The first cached statement sees the full connection-close deadline; its
            // blocked close task fails fast and expires the deadline for the second
            // statement, which must also clean up locally without protocol writes.
            f.expireDeadlineOnDrop = true;
            f.failDroppedTaskImmediately = true;

            long start = System.nanoTime();
            Throwable failure = null;
            try {
                f.jdbc.close();
            } catch (Throwable t) {
                failure = t;
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            assertTrue("connection close must stay bounded, elapsed=" + elapsedMs,
                    elapsedMs < 3000);
            assertNotNull("blocked close task should be reported", failure);
            assertEquals("no cached statement fallback may write protocol packets: "
                    + f.channel.writeThreads, 0, f.channel.writes.get());
            assertTrue(f.jdbc.isClosed());
            assertTrue(first.isClosed());
            assertTrue(second.isClosed());
            assertTrue(rs1.isClosed());
            assertTrue(rs2.isClosed());
            assertTrue(value1.closed.get());
            assertTrue(value2.closed.get());
            assertNull(cmd1.getParameters());
            assertNull(cmd2.getParameters());
            assertNull(commandSession(cmd1));
            assertNull(commandSession(cmd2));
        }
    }

    @Test(timeout = 15000)
    public void blockedSchedulerTaskTimeoutFallsBackLocallyWithoutProtocolWrites()
            throws Exception {
        try (RemoteFixture f = new RemoteFixture(true)) {
            TrackingValue value = new TrackingValue("t");
            ClientPreparedSQLCommand cmd = f.newCommand("SELECT ?");
            cmd.getParameters().add(new SimpleParameter(1, value));
            JdbcPreparedStatement ps = f.newPreparedStatement(cmd, 15);
            JdbcResultSet rs = f.attachResultSet(ps, 83);
            f.setCloseDeadlineMillis(System.currentTimeMillis() + 150L);

            long start = System.nanoTime();
            Throwable failure = null;
            try {
                ps.close();
            } catch (Throwable t) {
                failure = t;
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            assertTrue("blocked close task wait must be bounded, elapsed=" + elapsedMs,
                    elapsedMs < 3000);
            assertNotNull("blocked close task timeout should be reported", failure);
            assertEquals("timeout fallback must not write protocol packets: "
                    + f.channel.writeThreads, 0, f.channel.writes.get());
            assertTrue(ps.isClosed());
            assertTrue(rs.isClosed());
            assertTrue(value.closed.get());
            assertNull(cmd.getParameters());
            assertNull(commandSession(cmd));
        }
    }
}
