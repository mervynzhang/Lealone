/*
 * Thirteenth-round audit regression tests: permanent scheduler removal must
 * still markRemoved (drain queued tasks and roll back load) when a concurrent
 * detach already removed the CopyOnWriteArrayList entry and remove() returns
 * false.
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.ClientScheduler.ClientSessionInfo;
import com.lealone.client.session.ClientSession;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.RunMode;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.WritableChannel;

public class ThirteenthRoundClientSchedulerRaceTest {

    private static final int SESSION_ID = 132;

    private static final class DummyChannel implements WritableChannel {
        volatile boolean closed;

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19311;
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

    private static final class Fixture implements AutoCloseable {
        final ClientScheduler scheduler;
        final TcpClientConnection tcp;
        final ConnectionInfo ci;
        final ClientSession session;

        Fixture() throws Exception {
            Map<String, String> config = new HashMap<>();
            config.put("scheduler_loop_interval", "10");
            scheduler = new ClientScheduler(0, 1, config);
            DummyChannel channel = new DummyChannel();
            tcp = new TcpClientConnection(channel, null, 4, true, scheduler.getInputBuffer(),
                    scheduler.getOutputBuffer());
            tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19311));
            ci = new ConnectionInfo(
                    "jdbc:lealone:tcp://127.0.0.1:19311/lealone?user=root&password=");
            session = newSession(tcp, ci, "127.0.0.1:19311", SESSION_ID);
            session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
            session.setAutoCommit(true);
            session.setRunMode(RunMode.CLIENT_SERVER);
            session.setScheduler(scheduler);
            assertTrue(tcp.addSession(SESSION_ID, session));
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
        }
    }

    private static ClientSession newSession(TcpClientConnection tcp, ConnectionInfo ci, String server,
            int id) throws Exception {
        Constructor<ClientSession> ctor = ClientSession.class.getDeclaredConstructor(
                TcpClientConnection.class, ConnectionInfo.class, String.class, int.class);
        ctor.setAccessible(true);
        ClientSession s = ctor.newInstance(tcp, ci, server, id);
        s.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
        s.setAutoCommit(true);
        s.setRunMode(RunMode.CLIENT_SERVER);
        return s;
    }

    private static final class DetachWinningSessions extends CopyOnWriteArrayList<ClientSessionInfo> {
        private static final long serialVersionUID = 1L;
        private final ClientSessionInfo target;
        private boolean triggered;

        DetachWinningSessions(ClientSessionInfo target) {
            this.target = target;
        }

        @Override
        public boolean remove(Object o) {
            if (o == target && !triggered) {
                triggered = true;
                // Simulate a concurrent detach winning the COW remove between the
                // permanent removal's lookup and its remove() call.
                super.remove(o);
                return false;
            }
            return super.remove(o);
        }
    }

    @SuppressWarnings("unchecked")
    @Test(timeout = 15000)
    public void permanentRemoveAfterConcurrentDetachStillMarksRemovedAndDrainsTasks()
            throws Exception {
        try (Fixture f = new Fixture()) {
            f.scheduler.addSession(f.session);
            ClientSessionInfo si = (ClientSessionInfo) f.session.getSessionInfo();
            assertTrue(f.scheduler.containsSession(f.session));

            AtomicBoolean taskRan = new AtomicBoolean();
            AtomicBoolean rejected = new AtomicBoolean();
            assertTrue(si.submitTask(() -> taskRan.set(true), () -> rejected.set(true)));
            assertEquals(1, f.scheduler.getLoad());

            Field sessionsField = ClientScheduler.class.getDeclaredField("sessions");
            sessionsField.setAccessible(true);
            DetachWinningSessions racing = new DetachWinningSessions(si);
            racing.add(si);
            sessionsField.set(f.scheduler, racing);

            assertTrue("permanent removal must report success even if COW remove lost",
                    f.scheduler.removeSessionPermanently(f.session));
            assertTrue("session info must be marked removed", si.isRemoved());
            assertTrue("queued task must be rejected", rejected.get());
            assertFalse("queued task must not run", taskRan.get());
            assertTrue("queued tasks must be drained", si.isEmpty());
            assertEquals("load must be rolled back", 0, f.scheduler.getLoad());

            // Idempotent second call: fallback sessionInfo path marks removed again.
            assertTrue(f.scheduler.removeSessionPermanently(f.session));
            assertTrue(si.isRemoved());
            assertTrue(si.isEmpty());
            assertEquals(0, f.scheduler.getLoad());
        }
    }

    @Test(timeout = 20000)
    public void concurrentDetachAndPermanentRemoveAlwaysLeaveSessionRemoved() throws Exception {
        try (Fixture f = new Fixture()) {
            for (int i = 0; i < 60; i++) {
                ClientSession session = newSession(f.tcp, f.ci, "127.0.0.1:19311",
                        SESSION_ID + 1 + i);
                session.setScheduler(f.scheduler);
                f.scheduler.addSession(session);
                ClientSessionInfo si = (ClientSessionInfo) session.getSessionInfo();
                AtomicBoolean rejected = new AtomicBoolean();
                assertTrue(si.submitTask(() -> {
                }, () -> rejected.set(true)));

                CyclicBarrier barrier = new CyclicBarrier(2);
                AtomicReference<Throwable> error = new AtomicReference<>();
                Thread detacher = new Thread(() -> {
                    try {
                        barrier.await(2, TimeUnit.SECONDS);
                        f.scheduler.detachSession(session);
                    } catch (Throwable t) {
                        error.set(t);
                    }
                }, "thirteenth-detach-" + i);
                Thread remover = new Thread(() -> {
                    try {
                        barrier.await(2, TimeUnit.SECONDS);
                        assertTrue(f.scheduler.removeSessionPermanently(session));
                    } catch (Throwable t) {
                        error.set(t);
                    }
                }, "thirteenth-remove-" + i);
                detacher.start();
                remover.start();
                detacher.join(3000);
                remover.join(3000);
                assertFalse(detacher.isAlive());
                assertFalse(remover.isAlive());
                if (error.get() != null)
                    throw new AssertionError("race iteration " + i + " failed", error.get());
                assertTrue("session must be marked removed in iteration " + i, si.isRemoved());
                assertTrue("queued task must be drained in iteration " + i, rejected.get());
                assertTrue(si.isEmpty());
            }
            assertEquals("scheduler load must stay zero", 0, f.scheduler.getLoad());
        }
    }
}
