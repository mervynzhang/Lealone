/*
 * Thirteenth-round audit regression tests: when wakeUp() throws while a queued
 * task is still PENDING (and is abandoned/cancelled on the caller thread), the
 * task must be removed from ClientSessionInfo.tasks and the scheduler load
 * rolled back instead of keeping a no-op task and inflated load forever.
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Constructor;
import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.Test;

import com.lealone.client.ClientScheduler.ClientSessionInfo;
import com.lealone.client.session.ClientSession;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.RunMode;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.async.Future;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.WritableChannel;
import com.lealone.server.protocol.AckPacket;
import com.lealone.server.protocol.PacketType;
import com.lealone.server.protocol.session.SessionCancelStatement;
import com.lealone.server.protocol.statement.StatementUpdate;
import com.lealone.server.protocol.statement.StatementUpdateAck;

public class ThirteenthRoundClientWakeUpRollbackTest {

    private static final int SESSION_ID = 171;
    private static final String DISPATCH_TIMEOUT_PROPERTY = "lealone.client.send_dispatch_timeout_ms";

    private static final class DummyChannel implements WritableChannel {
        volatile boolean closed;
        volatile int writes;

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19314;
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
            writes++;
            buffer.recycle();
        }
    }

    private static final class ThrowingWakeUpScheduler extends ClientScheduler {
        ThrowingWakeUpScheduler(Map<String, String> config) {
            super(0, 1, config);
        }

        @Override
        public void wakeUp() {
            throw new RuntimeException("synthetic wakeup failure");
        }
    }

    private static final class Fixture implements AutoCloseable {
        final ClientScheduler scheduler;
        final DummyChannel channel;
        final TcpClientConnection tcp;
        final ClientSession session;

        Fixture(ClientScheduler scheduler) throws Exception {
            this.scheduler = scheduler;
            channel = new DummyChannel();
            tcp = new TcpClientConnection(channel, null, 4, true, scheduler.getInputBuffer(),
                    scheduler.getOutputBuffer());
            tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19314));
            ConnectionInfo ci = new ConnectionInfo(
                    "jdbc:lealone:tcp://127.0.0.1:19314/lealone?user=root&password=");
            session = newSession(tcp, ci, "127.0.0.1:19314", SESSION_ID);
            session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
            session.setAutoCommit(true);
            session.setRunMode(RunMode.CLIENT_SERVER);
            session.setScheduler(scheduler);
            scheduler.addSession(session);
            assertTrue(tcp.addSession(SESSION_ID, session));
        }

        ClientSessionInfo sessionInfo() {
            return (ClientSessionInfo) session.getSessionInfo();
        }

        @Override
        public void close() {
            try {
                tcp.close();
            } catch (Throwable ignored) {
            }
            try {
                scheduler.stop();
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

    private static Map<String, String> config() {
        Map<String, String> config = new HashMap<>();
        config.put("scheduler_loop_interval", "5");
        return config;
    }

    @Test(timeout = 15000)
    public void wakeUpFailureAbandonsQueuedExecuteTaskAndRollsBackLoad() throws Exception {
        ThrowingWakeUpScheduler scheduler = new ThrowingWakeUpScheduler(config());
        try (Fixture f = new Fixture(scheduler)) {
            AtomicBoolean taskRan = new AtomicBoolean();
            AsyncCallback<Void> ac = f.session.createCallback(false);
            f.session.execute(false, ac, () -> {
                taskRan.set(true);
                ac.setAsyncResult((Void) null);
            });
            Throwable failure = null;
            try {
                ac.get(1000);
            } catch (Throwable t) {
                failure = t;
            }
            assertNotNull("abandoned execute task must complete its callback with failure", failure);
            String text = String.valueOf(failure) + " / " + String.valueOf(failure.getCause());
            assertTrue("unexpected failure: " + text,
                    text.contains("synthetic wakeup failure"));
            assertFalse("abandoned task must not run", taskRan.get());
            assertTrue("abandoned task must be removed from the session queue",
                    f.sessionInfo().isEmpty());
            assertEquals("scheduler load must be rolled back", 0, scheduler.getLoad());
            assertEquals(0, f.channel.writes);
        }
    }

    @Test(timeout = 15000)
    public void wakeUpFailureRemovesQueuedVoidAndAckSendTasks() throws Exception {
        ThrowingWakeUpScheduler scheduler = new ThrowingWakeUpScheduler(config());
        try (Fixture f = new Fixture(scheduler)) {
            Throwable voidFailure = null;
            try {
                f.session.<AckPacket>send(new SessionCancelStatement(1));
            } catch (Throwable t) {
                voidFailure = t;
            }
            assertNotNull("VOID send must fail on wakeUp failure", voidFailure);
            String voidText = String.valueOf(voidFailure) + " / "
                    + String.valueOf(voidFailure.getCause());
            assertTrue("unexpected VOID failure: " + voidText,
                    voidText.contains("synthetic wakeup failure"));
            assertTrue("VOID task must be removed from the session queue",
                    f.sessionInfo().isEmpty());
            assertEquals("load after VOID wakeUp failure must be zero", 0, scheduler.getLoad());

            Future<Integer> ackFuture = f.session.<Integer, StatementUpdateAck>send(
                    new StatementUpdate("UPDATE T SET X=1"),
                    (StatementUpdateAck ack) -> ack.updateCount);
            Throwable ackFailure = null;
            try {
                ackFuture.get(1000);
            } catch (Throwable t) {
                ackFailure = t;
            }
            assertNotNull("ACK send future must fail on wakeUp failure", ackFailure);
            String ackText = String.valueOf(ackFailure) + " / "
                    + String.valueOf(ackFailure.getCause());
            assertTrue("unexpected ACK failure: " + ackText,
                    ackText.contains("synthetic wakeup failure"));
            assertTrue("ACK task must be removed from the session queue",
                    f.sessionInfo().isEmpty());
            assertEquals("load after ACK wakeUp failure must be zero", 0, scheduler.getLoad());
            assertEquals("cancelled tasks must not encode any packet", 0, f.channel.writes);
        }
    }

    @Test(timeout = 15000)
    public void dispatchTimeoutRemovesQueuedAckTaskAndRollsBackLoad() throws Exception {
        String previous = System.setProperty(DISPATCH_TIMEOUT_PROPERTY, "150");
        ClientScheduler scheduler = new ClientScheduler(0, 1, config());
        try (Fixture f = new Fixture(scheduler)) {
            Future<Integer> future = f.session.<Integer, StatementUpdateAck>send(
                    new StatementUpdate("UPDATE T SET X=2"),
                    (StatementUpdateAck ack) -> ack.updateCount);
            Throwable failure = null;
            try {
                future.get(1500);
            } catch (Throwable t) {
                failure = t;
            }
            assertNotNull("timed-out dispatch must fail the future", failure);
            String text = String.valueOf(failure) + " / " + String.valueOf(failure.getCause());
            assertTrue("unexpected dispatch timeout failure: " + text,
                    text.toLowerCase().contains("timeout"));
            assertTrue("timed-out queued task must be removed",
                    f.sessionInfo().isEmpty());
            assertEquals("load after dispatch timeout must be zero", 0, scheduler.getLoad());
            assertEquals("timed-out task must not encode any packet", 0, f.channel.writes);
        } finally {
            if (previous == null)
                System.clearProperty(DISPATCH_TIMEOUT_PROPERTY);
            else
                System.setProperty(DISPATCH_TIMEOUT_PROPERTY, previous);
        }
    }
}
