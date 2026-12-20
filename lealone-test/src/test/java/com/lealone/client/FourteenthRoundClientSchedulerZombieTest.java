/*
 * Fourteenth-round regression tests for ClientScheduler session registration:
 * addSessionChecked() and removeSessionPermanently() must be serialized with a
 * consistent sessions -> taskLock order and re-check removed after re-adding, so
 * a concurrent permanent removal can never leave a zombie session in the list.
 */
package com.lealone.client;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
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

public class FourteenthRoundClientSchedulerZombieTest {

    private static final int SESSION_ID = 301;

    private static final class DummyChannel implements WritableChannel {
        volatile boolean closed;

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19331;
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

        Fixture() throws Exception {
            Map<String, String> config = new HashMap<>();
            config.put("scheduler_loop_interval", "10");
            scheduler = new ClientScheduler(0, 1, config);
            DummyChannel channel = new DummyChannel();
            tcp = new TcpClientConnection(channel, null, 4, true, scheduler.getInputBuffer(),
                    scheduler.getOutputBuffer());
            tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19331));
            ci = new ConnectionInfo(
                    "jdbc:lealone:tcp://127.0.0.1:19331/lealone?user=root&password=");
        }

        ClientSession newSession(int id) throws Exception {
            Constructor<ClientSession> ctor = ClientSession.class.getDeclaredConstructor(
                    TcpClientConnection.class, ConnectionInfo.class, String.class, int.class);
            ctor.setAccessible(true);
            ClientSession s = ctor.newInstance(tcp, ci, "127.0.0.1:19331", id);
            s.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
            s.setAutoCommit(true);
            s.setRunMode(RunMode.CLIENT_SERVER);
            s.setScheduler(scheduler);
            assertTrue(tcp.addSession(id, s));
            return s;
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

    private static final class BlockingContainsList extends CopyOnWriteArrayList<ClientSessionInfo> {
        private static final long serialVersionUID = 1L;
        private final ClientSessionInfo target;
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        private final AtomicBoolean armed = new AtomicBoolean(true);

        BlockingContainsList(ClientSessionInfo target) {
            this.target = target;
        }

        @Override
        public boolean contains(Object o) {
            if (o == target && Thread.currentThread().getName().startsWith("fourteenth-zombie")
                    && armed.compareAndSet(true, false)) {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return super.contains(o);
        }
    }

    @SuppressWarnings("unchecked")
    private static CopyOnWriteArrayList<ClientSessionInfo> sessions(ClientScheduler scheduler)
            throws Exception {
        Field field = ClientScheduler.class.getDeclaredField("sessions");
        field.setAccessible(true);
        return (CopyOnWriteArrayList<ClientSessionInfo>) field.get(scheduler);
    }

    @Test(timeout = 15000)
    public void addSessionCheckedUndoesReAddWhenInfoMarkedRemovedConcurrently() throws Exception {
        try (Fixture f = new Fixture()) {
            ClientSession session = f.newSession(SESSION_ID);
            f.scheduler.addSession(session);
            ClientSessionInfo si = (ClientSessionInfo) session.getSessionInfo();
            // Detach so addSessionChecked() must take the re-add branch.
            assertTrue(f.scheduler.detachSession(session));
            assertFalse(sessions(f.scheduler).contains(si));

            BlockingContainsList racing = new BlockingContainsList(si);
            sessionsField(f.scheduler).set(f.scheduler, racing);
            // Keep si absent; the overridden contains() returns super.contains(si)==false.

            AtomicReference<Boolean> added = new AtomicReference<>();
            AtomicReference<Throwable> error = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            Thread adder = new Thread(() -> {
                try {
                    added.set(f.scheduler.addSessionChecked(session));
                } catch (Throwable t) {
                    error.set(t);
                } finally {
                    done.countDown();
                }
            }, "fourteenth-zombie-add");
            adder.start();
            assertTrue("addSessionChecked must reach the contains() check",
                    racing.entered.await(3000, TimeUnit.MILLISECONDS));
            // Concurrent permanent removal without the sessions lock (markRemoved only
            // takes taskLock), exactly the state the second check must detect.
            si.markRemoved();
            racing.release.countDown();
            assertTrue("addSessionChecked must finish", done.await(3000, TimeUnit.MILLISECONDS));
            adder.join(2000);
            if (error.get() != null)
                throw new AssertionError("addSessionChecked failed", error.get());
            assertTrue("addSessionChecked returned after removal",
                    added.get() != null && !added.get());
            assertFalse("removed info must not be re-added as a zombie",
                    racing.contains(si));
            assertTrue("racing list must stay empty", racing.isEmpty());
            assertFalse("containsSession must be consistent after removal",
                    f.scheduler.containsSession(session));
            assertTrue("session info must stay marked removed", si.isRemoved());
        }
    }

    @Test(timeout = 20000)
    public void concurrentAddAndPermanentRemoveNeverLeavesZombie() throws Exception {
        try (Fixture f = new Fixture()) {
            for (int i = 0; i < 80; i++) {
                ClientSession session = f.newSession(SESSION_ID + 1 + i);
                f.scheduler.addSession(session);
                ClientSessionInfo si = (ClientSessionInfo) session.getSessionInfo();
                f.scheduler.detachSession(session);
                assertFalse(sessions(f.scheduler).contains(si));

                CyclicBarrier barrier = new CyclicBarrier(2);
                AtomicBoolean added = new AtomicBoolean();
                AtomicReference<Throwable> error = new AtomicReference<>();
                Thread adder = new Thread(() -> {
                    try {
                        barrier.await(2, TimeUnit.SECONDS);
                        added.set(f.scheduler.addSessionChecked(session));
                    } catch (Throwable t) {
                        error.set(t);
                    }
                }, "fourteenth-zombie-race-add-" + i);
                Thread remover = new Thread(() -> {
                    try {
                        barrier.await(2, TimeUnit.SECONDS);
                        if (!f.scheduler.removeSessionPermanently(session))
                            throw new AssertionError("permanent removal must succeed");
                    } catch (Throwable t) {
                        error.set(t);
                    }
                }, "fourteenth-zombie-race-remove-" + i);
                adder.start();
                remover.start();
                adder.join(3000);
                remover.join(3000);
                assertFalse("adder hung in iteration " + i, adder.isAlive());
                assertFalse("remover hung in iteration " + i, remover.isAlive());
                if (error.get() != null)
                    throw new AssertionError("race iteration " + i + " failed", error.get());
                assertTrue("session info must be removed in iteration " + i, si.isRemoved());
                assertFalse("removed info must not remain in the sessions list in iteration " + i,
                        sessions(f.scheduler).contains(si));
                assertFalse("containsSession must be false in iteration " + i,
                        f.scheduler.containsSession(session));
                if (added.get()) {
                    // If add won before removal it must have been undone by removal.
                    assertFalse("successful add must not survive permanent removal",
                            f.scheduler.containsSession(session));
                }
            }
            assertTrue("sessions list must be empty",
                    sessions(f.scheduler).isEmpty());
        }
    }

    @Test(timeout = 15000)
    public void containsSessionIgnoresRemovedZombieEntryAndAddRejectsRemoved() throws Exception {
        try (Fixture f = new Fixture()) {
            ClientSession session = f.newSession(SESSION_ID + 200);
            f.scheduler.addSession(session);
            ClientSessionInfo si = (ClientSessionInfo) session.getSessionInfo();
            assertTrue(f.scheduler.containsSession(session));
            assertTrue(f.scheduler.removeSessionPermanently(session));
            assertTrue(si.isRemoved());
            assertFalse(f.scheduler.containsSession(session));
            assertFalse("addSessionChecked must reject permanently removed info",
                    f.scheduler.addSessionChecked(session));

            // Simulate a zombie entry inserted by an old racy code path.
            sessions(f.scheduler).add(si);
            assertFalse("containsSession must ignore removed entries",
                    f.scheduler.containsSession(session));
            sessions(f.scheduler).remove(si);
        }
    }

    private static Field sessionsField(ClientScheduler scheduler) throws Exception {
        Field field = ClientScheduler.class.getDeclaredField("sessions");
        field.setAccessible(true);
        return field;
    }
}
