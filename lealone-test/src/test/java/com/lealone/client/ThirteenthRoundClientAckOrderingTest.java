/*
 * Thirteenth-round audit regression tests: sendViaScheduler must not publish an
 * ACK result/failure to the caller before onFinished has run, even when the
 * response is processed inline while the packet is being written.
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Constructor;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.lealone.client.session.ClientSession;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.RunMode;
import com.lealone.db.async.Future;
import com.lealone.db.session.Session;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.TransferOutputStream;
import com.lealone.net.WritableChannel;
import com.lealone.server.protocol.PacketType;
import com.lealone.server.protocol.statement.StatementUpdate;
import com.lealone.server.protocol.statement.StatementUpdateAck;

public class ThirteenthRoundClientAckOrderingTest {

    private static final int SESSION_ID = 131;

    private static final class CaptureChannel implements WritableChannel {
        final boolean bio;
        volatile boolean closed;
        volatile boolean failWrites;
        volatile boolean respondInlineOk;
        volatile boolean respondInlineError;
        volatile TcpClientConnection tcp;
        final List<byte[]> writes = new CopyOnWriteArrayList<>();

        CaptureChannel(boolean bio) {
            this.bio = bio;
        }

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19310;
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
            if (failWrites) {
                buffer.recycle();
                throw new RuntimeException("synthetic write failure");
            }
            ByteBuffer bb = buffer.getByteBuffer().duplicate();
            byte[] copy = new byte[bb.remaining()];
            bb.get(copy);
            buffer.recycle();
            writes.add(copy);
            if (respondInlineOk || respondInlineError)
                respondIfNeeded(copy);
        }

        private void respondIfNeeded(byte[] request) {
            ByteBuffer bb = ByteBuffer.wrap(request).order(ByteOrder.BIG_ENDIAN);
            bb.getInt();
            bb.get();
            int packetId = bb.getInt();
            int type = bb.getInt();
            if (type != PacketType.STATEMENT_UPDATE.value)
                return;
            NetBuffer response = new NetBuffer(DataBuffer.createDirect());
            response.appendByte(TransferOutputStream.RESPONSE);
            response.appendInt(packetId);
            if (respondInlineError) {
                response.appendInt(Session.STATUS_ERROR);
                appendString(response, "HY000");
                appendString(response, "synthetic inline ack error");
                appendString(response, "UPDATE T SET X=1");
                response.appendInt(90000);
                appendString(response, "");
            } else {
                response.appendInt(Session.STATUS_OK);
                response.appendInt(7); // StatementUpdateAck.updateCount
            }
            response.flip();
            TcpClientConnection conn = tcp;
            if (conn != null)
                conn.handle(response, true);
        }

        private static void appendString(NetBuffer buffer, String value) {
            buffer.appendInt(value.length());
            buffer.appendChars(value);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final ClientScheduler scheduler;
        final Thread schedulerThread;
        final CaptureChannel channel;
        final TcpClientConnection tcp;
        final ConnectionInfo ci;
        final ClientSession session;

        Fixture(CaptureChannel channel) throws Exception {
            Map<String, String> config = new HashMap<>();
            config.put("scheduler_loop_interval", "5");
            scheduler = new ClientScheduler(0, 1, config);
            schedulerThread = scheduler.getThread();
            schedulerThread.setDaemon(true);
            this.channel = channel;
            tcp = new TcpClientConnection(channel, null, 4, true, scheduler.getInputBuffer(),
                    scheduler.getOutputBuffer());
            tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19310));
            channel.tcp = tcp;
            ci = new ConnectionInfo(
                    "jdbc:lealone:tcp://127.0.0.1:19310/lealone?user=root&password=");
            session = newSession(tcp, ci, "127.0.0.1:19310", SESSION_ID);
            session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
            session.setAutoCommit(true);
            session.setRunMode(RunMode.CLIENT_SERVER);
            session.setScheduler(scheduler);
            scheduler.addSession(session);
            assertTrue(tcp.addSession(SESSION_ID, session));
            scheduler.start();
        }

        @Override
        public void close() throws Exception {
            try {
                tcp.close();
            } catch (Throwable ignored) {
            }
            try {
                scheduler.stop();
            } catch (Throwable ignored) {
            }
            if (schedulerThread.isAlive())
                schedulerThread.join(2000);
            channel.close();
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
    public void inlineAckCompletesCallerOnlyAfterOnFinished() throws Exception {
        CaptureChannel channel = new CaptureChannel(false);
        channel.respondInlineOk = true;
        try (Fixture f = new Fixture(channel)) {
            for (int i = 0; i < 40; i++) {
                List<String> events = new CopyOnWriteArrayList<>();
                AtomicInteger finished = new AtomicInteger();
                Future<Integer> future = f.session.<Integer, StatementUpdateAck>send(
                        new StatementUpdate("UPDATE T SET X=1"),
                        (StatementUpdateAck ack) -> {
                            events.add("ack");
                            return ack.updateCount;
                        }, () -> events.add("encoded"), () -> {
                            events.add("finished");
                            finished.incrementAndGet();
                        });
                assertEquals(Integer.valueOf(7), future.get(2000));
                assertEquals("caller must not observe the ACK before onFinished", 1,
                        finished.get());
                assertEquals("onFinished must be the last callback observed by the caller",
                        "finished", events.get(events.size() - 1));
                assertTrue(events.indexOf("encoded") < events.indexOf("finished"));
            }
        }
    }

    @Test(timeout = 20000)
    public void inlineAckErrorCompletesCallerOnlyAfterOnFinished() throws Exception {
        CaptureChannel channel = new CaptureChannel(false);
        channel.respondInlineError = true;
        try (Fixture f = new Fixture(channel)) {
            for (int i = 0; i < 20; i++) {
                AtomicInteger finished = new AtomicInteger();
                Future<Integer> future = f.session.<Integer, StatementUpdateAck>send(
                        new StatementUpdate("UPDATE T SET X=1"),
                        (StatementUpdateAck ack) -> ack.updateCount, null,
                        finished::incrementAndGet);
                Throwable failure = null;
                try {
                    future.get(2000);
                } catch (Throwable t) {
                    failure = t;
                }
                assertNotNull("error ACK must fail the caller future", failure);
                String text = String.valueOf(failure) + " / " + String.valueOf(failure.getCause());
                assertTrue("unexpected error ACK failure: " + text,
                        text.contains("synthetic inline ack error"));
                assertEquals("caller must not observe the ACK failure before onFinished", 1,
                        finished.get());
            }
        }
    }

    @Test(timeout = 20000)
    public void ackWriteFailureIsPublishedAfterOnFinished() throws Exception {
        CaptureChannel channel = new CaptureChannel(false);
        channel.failWrites = true;
        try (Fixture f = new Fixture(channel)) {
            AtomicInteger finished = new AtomicInteger();
            AtomicInteger encoded = new AtomicInteger();
            Future<Integer> future = f.session.<Integer, StatementUpdateAck>send(
                    new StatementUpdate("UPDATE T SET X=1"),
                    (StatementUpdateAck ack) -> ack.updateCount, encoded::incrementAndGet,
                    finished::incrementAndGet);
            Throwable failure = null;
            try {
                future.get(2000);
            } catch (Throwable t) {
                failure = t;
            }
            assertNotNull("write failure must fail the ACK future", failure);
            String text = String.valueOf(failure) + " / " + String.valueOf(failure.getCause());
            assertTrue("unexpected write failure: " + text,
                    text.contains("synthetic write failure"));
            assertEquals("onFinished must run before the failure is observable", 1,
                    finished.get());
            assertEquals("encoded callback must not run after a failed write", 0, encoded.get());
            assertTrue(channel.writes.isEmpty());
        }
    }
}
