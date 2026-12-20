/*
 * Twelfth-round audit regression tests for the execute/close race: a task
 * submitted after its ClientSessionInfo was removed (or already queued when the
 * session was removed) must fail promptly instead of hanging forever. Covers
 * queued execute/readLob/fetchAndReadRows/JDBC tasks, user-thread close, and
 * scheduler-thread TCP close.
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.ClientScheduler.ClientSessionInfo;
import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.client.jdbc.JdbcResultSet;
import com.lealone.client.jdbc.JdbcStatement;
import com.lealone.client.result.ClientResult;
import com.lealone.client.session.ClientSession;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.RunMode;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.async.AsyncTask;
import com.lealone.db.session.Session;
import com.lealone.db.session.SessionInfo;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.TransferInputStream;
import com.lealone.net.WritableChannel;
import com.lealone.server.protocol.PacketType;

public class TwelfthRoundClientCloseExecuteRaceTest {

    private static final int SESSION_ID = 78;

    private interface BooleanSupplier {
        boolean getAsBoolean();
    }

    private static void awaitTrue(BooleanSupplier condition, long timeoutMs, String message)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean())
                return;
            Thread.sleep(5L);
        }
        assertTrue(message, condition.getAsBoolean());
    }

    private static final class CaptureChannel implements WritableChannel {
        final boolean bio;
        volatile boolean closed;
        volatile boolean failWrites;
        volatile Runnable beforeWrite;
        final List<byte[]> writes = new CopyOnWriteArrayList<>();
        final List<Thread> writerThreads = new CopyOnWriteArrayList<>();
        final Object writeLock = new Object();

        CaptureChannel(boolean bio) {
            this.bio = bio;
        }

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19299;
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
            Runnable hook = beforeWrite;
            if (hook != null)
                hook.run();
            if (failWrites) {
                buffer.recycle();
                throw new RuntimeException("synthetic write failure");
            }
            ByteBuffer bb = buffer.getByteBuffer().duplicate();
            byte[] copy = new byte[bb.remaining()];
            bb.get(copy);
            buffer.recycle();
            writes.add(copy);
            writerThreads.add(Thread.currentThread());
            synchronized (writeLock) {
                writeLock.notifyAll();
            }
        }
    }

    private static final class Fixture implements AutoCloseable {
        final ClientScheduler scheduler;
        final Thread schedulerThread;
        final CaptureChannel channel;
        final TcpClientConnection tcp;
        final ConnectionInfo ci;
        final ClientSession session;
        final JdbcConnection jdbc;

        Fixture(boolean startScheduler, boolean shared) throws Exception {
            Map<String, String> config = new HashMap<>();
            config.put("scheduler_loop_interval", "10");
            scheduler = new ClientScheduler(0, 1, config);
            schedulerThread = scheduler.getThread();
            schedulerThread.setDaemon(true);
            channel = new CaptureChannel(false);
            tcp = new TcpClientConnection(channel, null, 4, shared, scheduler.getInputBuffer(),
                    scheduler.getOutputBuffer());
            tcp.setInetSocketAddress(new InetSocketAddress("127.0.0.1", 19299));
            ci = new ConnectionInfo(
                    "jdbc:lealone:tcp://127.0.0.1:19299/lealone?user=root&password=");
            session = newSession(tcp, ci, "127.0.0.1:19299", SESSION_ID);
            session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
            session.setAutoCommit(true);
            session.setRunMode(RunMode.CLIENT_SERVER);
            session.setScheduler(scheduler);
            scheduler.addSession(session);
            assertTrue(tcp.addSession(SESSION_ID, session));
            if (startScheduler)
                scheduler.start();
            jdbc = new JdbcConnection(session, ci);
        }

        ClientSessionInfo sessionInfo() {
            return (ClientSessionInfo) session.getSessionInfo();
        }

        int pendingTasks() throws Exception {
            Field field = ClientSessionInfo.class.getDeclaredField("tasks");
            field.setAccessible(true);
            return ((Collection<?>) field.get(session.getSessionInfo())).size();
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
            if (schedulerThread != null && schedulerThread.isAlive())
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

    private static void awaitThreadDone(Thread thread, long timeoutMs, String what)
            throws InterruptedException {
        thread.join(timeoutMs);
        assertFalse(what + " hung", thread.isAlive());
    }

    private static Throwable waitFailure(CountDownLatch done, AtomicReference<Throwable> error,
            long timeoutMs, String what) throws InterruptedException {
        assertTrue(what + " must complete instead of hanging",
                done.await(timeoutMs, TimeUnit.MILLISECONDS));
        return error.get();
    }

    @Test(timeout = 20000)
    public void removedSessionInfoFailsDrainedExecuteReadLobFetchAndJdbcTasks() throws Exception {
        try (Fixture f = new Fixture(false, true)) {
            final ClientSessionInfo si = f.sessionInfo();
            final AtomicBoolean directTaskRan = new AtomicBoolean();
            AsyncCallback<Void> directAc = f.session.createCallback();
            f.session.execute(false, directAc, () -> {
                directTaskRan.set(true);
                directAc.setAsyncResult((Void) null);
            });

            final CountDownLatch jdbcDone = new CountDownLatch(1);
            final AtomicReference<Throwable> jdbcError = new AtomicReference<>();
            Thread jdbcThread = new Thread(() -> {
                try {
                    f.jdbc.setAutoCommit(false);
                } catch (Throwable t) {
                    jdbcError.set(t);
                } finally {
                    jdbcDone.countDown();
                }
            }, "twelfth-race-jdbc");

            final CountDownLatch lobDone = new CountDownLatch(1);
            final AtomicReference<Throwable> lobError = new AtomicReference<>();
            Thread lobThread = new Thread(() -> {
                try {
                    f.session.readLob(1L, null, 0L, new byte[10], 0, 10);
                } catch (Throwable t) {
                    lobError.set(t);
                } finally {
                    lobDone.countDown();
                }
            }, "twelfth-race-lob");

            JdbcStatement st = f.jdbc.createStatement(ResultSet.TYPE_SCROLL_INSENSITIVE,
                    ResultSet.CONCUR_READ_ONLY);
            NetBuffer rowIn = new NetBuffer(DataBuffer.createDirect());
            rowIn.appendByte((byte) 1);
            rowIn.flip();
            ClientResult result = ClientResult.create(f.session, new TransferInputStream(rowIn), 55,
                    0, 2, 1);
            JdbcResultSet rs = new JdbcResultSet(st, result, 555);
            Method setResultSet = JdbcStatement.class.getDeclaredMethod("setResultSet",
                    JdbcResultSet.class);
            setResultSet.setAccessible(true);
            setResultSet.invoke(st, rs);
            assertTrue(rs.next());
            final CountDownLatch fetchDone = new CountDownLatch(1);
            final AtomicReference<Throwable> fetchError = new AtomicReference<>();
            Thread fetchThread = new Thread(() -> {
                try {
                    rs.next();
                } catch (Throwable t) {
                    fetchError.set(t);
                } finally {
                    fetchDone.countDown();
                }
            }, "twelfth-race-fetch");

            jdbcThread.start();
            lobThread.start();
            fetchThread.start();
            awaitTrue(() -> {
                try {
                    return f.pendingTasks() >= 4;
                } catch (Exception e) {
                    return false;
                }
            }, 3000, "expected execute/JDBC/readLob/fetch tasks queued, pending="
                    + f.pendingTasks());

            assertTrue(f.scheduler.removeSessionPermanently(f.session));
            assertTrue("removed session info must drain queued tasks", si.isEmpty());

            awaitThreadDone(jdbcThread, 3000, "JdbcConnection.setAutoCommit");
            awaitThreadDone(lobThread, 3000, "ClientSession.readLob");
            awaitThreadDone(fetchThread, 3000, "ClientResult.fetchAndReadRows");
            assertTrue("drained JDBC task must complete the callback",
                    jdbcDone.await(100, TimeUnit.MILLISECONDS));
            assertTrue("drained readLob task must complete the callback",
                    lobDone.await(100, TimeUnit.MILLISECONDS));
            assertTrue("drained fetch task must complete the callback",
                    fetchDone.await(100, TimeUnit.MILLISECONDS));
            assertNotNull("queued JDBC setAutoCommit must report failure", jdbcError.get());
            assertNotNull("queued readLob must report failure", lobError.get());
            assertNotNull("queued fetch must report failure", fetchError.get());
            assertFalse("drained execute task must not run after removal", directTaskRan.get());
            assertTrue("drained setAutoCommit task must not update autoCommit",
                    f.jdbc.getAutoCommit());

            Throwable directFailure = null;
            try {
                directAc.get(1000);
            } catch (Throwable t) {
                directFailure = t;
            }
            assertNotNull("drained direct execute must fail its callback", directFailure);

            // A new execute submitted after removal must be rejected immediately.
            AsyncCallback<Void> lateAc = f.session.createCallback();
            long start = System.nanoTime();
            f.session.execute(false, lateAc, () -> lateAc.setAsyncResult((Void) null));
            Throwable lateFailure = null;
            try {
                lateAc.get(1000);
            } catch (Throwable t) {
                lateFailure = t;
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertNotNull("execute after removal must complete the callback with failure",
                    lateFailure);
            assertTrue("execute after removal must fail promptly, elapsed=" + elapsedMs,
                    elapsedMs < 1000);
            assertTrue("late execute must not be queued", si.isEmpty());
        }
    }

    @Test(timeout = 15000)
    public void executeSubmitAfterConcurrentRemovalFailsWithoutHanging() throws Exception {
        try (Fixture f = new Fixture(false, true)) {
            final SessionInfo original = f.session.getSessionInfo();
            final AtomicBoolean taskRan = new AtomicBoolean();
            SessionInfo racingInfo = new SessionInfo() {
                @Override
                public Session getSession() {
                    return original.getSession();
                }

                @Override
                public int getSessionId() {
                    return original.getSessionId();
                }

                @Override
                public void submitTask(AsyncTask task) {
                    // Simulate close cleanup removing the ClientSessionInfo after
                    // execute()'s checkClosed() but before submitTask().
                    f.scheduler.removeSessionPermanently(f.session);
                    original.submitTask(task);
                }
            };
            f.session.setSessionInfo(racingInfo);
            AsyncCallback<Void> ac = f.session.createCallback();
            long start = System.nanoTime();
            f.session.execute(false, ac, () -> {
                taskRan.set(true);
                ac.setAsyncResult((Void) null);
            });
            Throwable failure = null;
            try {
                ac.get(1500);
            } catch (Throwable t) {
                failure = t;
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertNotNull("submit after removal must complete ac with failure", failure);
            assertTrue("must fail promptly instead of hanging, elapsed=" + elapsedMs,
                    elapsedMs < 1000);
            assertFalse("rejected task must not run", taskRan.get());
            assertTrue("original session info queue must stay empty",
                    ((ClientSessionInfo) original).isEmpty());
        }
    }

    private static void installBlockingFirstWrite(Fixture f, CountDownLatch firstWriteStarted,
            CountDownLatch releaseWrite) {
        AtomicBoolean first = new AtomicBoolean(true);
        f.channel.beforeWrite = () -> {
            if (first.compareAndSet(true, false)) {
                firstWriteStarted.countDown();
                try {
                    releaseWrite.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
    }

    @Test(timeout = 20000)
    public void userThreadCloseRacesWithQueuedExecuteTasksWithoutHanging() throws Exception {
        try (Fixture f = new Fixture(true, true)) {
            CountDownLatch firstWriteStarted = new CountDownLatch(1);
            CountDownLatch releaseWrite = new CountDownLatch(1);
            installBlockingFirstWrite(f, firstWriteStarted, releaseWrite);

            final AtomicReference<Throwable> t1Error = new AtomicReference<>();
            Thread t1 = new Thread(() -> {
                try {
                    f.jdbc.setAutoCommit(false);
                } catch (Throwable t) {
                    t1Error.set(t);
                }
            }, "twelfth-user-close-running-task");
            t1.start();
            assertTrue("first task must reach the network write",
                    firstWriteStarted.await(3000, TimeUnit.MILLISECONDS));

            final AtomicReference<Throwable> jdbcError = new AtomicReference<>();
            Thread t2 = new Thread(() -> {
                try {
                    f.jdbc.prepareStatement("SELECT 1");
                } catch (Throwable t) {
                    jdbcError.set(t);
                }
            }, "twelfth-user-close-queued-jdbc");
            final AtomicReference<Throwable> lobError = new AtomicReference<>();
            Thread t3 = new Thread(() -> {
                try {
                    f.session.readLob(2L, null, 0L, new byte[4], 0, 4);
                } catch (Throwable t) {
                    lobError.set(t);
                }
            }, "twelfth-user-close-queued-lob");
            t2.start();
            t3.start();
            awaitTrue(() -> {
                try {
                    return f.pendingTasks() >= 2;
                } catch (Exception e) {
                    return false;
                }
            }, 3000, "expected queued JDBC/readLob tasks");

            final AtomicReference<Throwable> closeError = new AtomicReference<>();
            Thread closer = new Thread(() -> {
                try {
                    f.jdbc.close();
                } catch (Throwable t) {
                    closeError.set(t);
                }
            }, "twelfth-user-close-closer");
            closer.start();
            awaitTrue(() -> {
                try {
                    return f.pendingTasks() >= 3;
                } catch (Exception e) {
                    return false;
                }
            }, 3000, "expected close task queued behind blocked scheduler");
            releaseWrite.countDown();

            awaitThreadDone(t1, 5000, "running setAutoCommit");
            awaitThreadDone(t2, 5000, "queued prepareStatement");
            awaitThreadDone(t3, 5000, "queued readLob");
            awaitThreadDone(closer, 5000, "JdbcConnection.close");
            assertEquals(null, t1Error.get());
            assertNotNull("queued JDBC task must fail with close in progress", jdbcError.get());
            assertNotNull("queued readLob task must fail with close in progress", lobError.get());
            assertEquals("close should not fail", null, closeError.get());
            assertTrue(f.session.isClosed());
            assertTrue(f.jdbc.isClosed());
            assertFalse("shared tcp connection must stay open", f.tcp.isClosed());
            assertEquals("only running setAutoCommit + SessionClose should be written", 2,
                    f.channel.writes.size());
            assertEquals(PacketType.SESSION_SET_AUTO_COMMIT.value,
                    packetType(f.channel.writes.get(0)));
            assertEquals(PacketType.SESSION_CLOSE.value,
                    packetType(f.channel.writes.get(1)));
        }
    }

    @Test(timeout = 20000)
    public void schedulerThreadTcpCloseFailsQueuedAndPendingTasksWithoutHanging() throws Exception {
        try (Fixture f = new Fixture(true, true)) {
            CountDownLatch firstWriteStarted = new CountDownLatch(1);
            CountDownLatch releaseWrite = new CountDownLatch(1);
            installBlockingFirstWrite(f, firstWriteStarted, releaseWrite);

            final AtomicReference<Throwable> runningError = new AtomicReference<>();
            Thread t1 = new Thread(() -> {
                try {
                    f.jdbc.setAutoCommit(false);
                } catch (Throwable t) {
                    runningError.set(t);
                }
            }, "twelfth-tcp-close-running");
            t1.start();
            assertTrue(firstWriteStarted.await(3000, TimeUnit.MILLISECONDS));

            final AtomicReference<Throwable> jdbcError = new AtomicReference<>();
            final CountDownLatch jdbcDone = new CountDownLatch(1);
            Thread t2 = new Thread(() -> {
                try {
                    f.jdbc.prepareStatement("SELECT 1");
                } catch (Throwable t) {
                    jdbcError.set(t);
                } finally {
                    jdbcDone.countDown();
                }
            }, "twelfth-tcp-close-jdbc");
            final AtomicReference<Throwable> lobError = new AtomicReference<>();
            final CountDownLatch lobDone = new CountDownLatch(1);
            Thread t3 = new Thread(() -> {
                try {
                    f.session.readLob(3L, null, 0L, new byte[4], 0, 4);
                } catch (Throwable t) {
                    lobError.set(t);
                } finally {
                    lobDone.countDown();
                }
            }, "twelfth-tcp-close-lob");
            t2.start();
            t3.start();
            awaitTrue(() -> {
                try {
                    return f.pendingTasks() >= 2;
                } catch (Exception e) {
                    return false;
                }
            }, 3000, "expected queued JDBC/readLob tasks");

            // Simulate TCP close delivered on the session's scheduler thread (e.g.
            // NioEventLoop.read detecting EOF) while the scheduler is busy.
            f.scheduler.handle(() -> f.tcp.close());
            releaseWrite.countDown();

            awaitThreadDone(t1, 5000, "running setAutoCommit");
            awaitThreadDone(t2, 5000, "queued prepareStatement");
            awaitThreadDone(t3, 5000, "queued readLob");
            assertEquals(null, runningError.get());
            assertTrue("pending JDBC task must complete after tcp close",
                    jdbcDone.await(3000, TimeUnit.MILLISECONDS));
            assertTrue("pending readLob task must complete after tcp close",
                    lobDone.await(3000, TimeUnit.MILLISECONDS));
            assertNotNull("pending JDBC task must fail after tcp close", jdbcError.get());
            assertNotNull("pending readLob task must fail after tcp close", lobError.get());
            assertTrue(f.tcp.isClosed());
            assertTrue(f.session.isClosed());
        }
    }

    private static int packetType(byte[] bytes) {
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.BIG_ENDIAN);
        bb.getInt();
        bb.get();
        bb.getInt();
        return bb.getInt();
    }
}
