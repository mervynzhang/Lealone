package com.lealone.test.db.scheduler;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.scheduler.EmbeddedScheduler;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.Session;
import com.lealone.db.session.SessionStatus;
import com.lealone.sql.PreparedSQLStatement;
import com.lealone.test.sql.SqlAssertTestBase;
import com.lealone.transaction.Transaction;

/**
 * Eighth-round audit regression test: EmbeddedScheduler must mirror GlobalScheduler's
 * non-destructive lock-timeout handling for syncExecute sessions, even when they have no outer
 * YieldableCommand set and/or are excluded from command execution.
 */
public class EighthRoundEmbeddedSchedulerAuditTest extends SqlAssertTestBase {

    private static final class TestEmbeddedScheduler extends EmbeddedScheduler {
        TestEmbeddedScheduler(int id, int schedulerCount, java.util.Map<String, String> config) {
            super(id, schedulerCount, config);
        }

        void exclude(Session session) {
            addExcludedSession(session);
        }

        void unexclude(Session session) {
            removeExcludedSession(session);
        }
    }

    @Test
    public void excludedSyncWaitTimeoutWorksWithoutYieldableCommand() throws Exception {
        ServerSession base = (ServerSession) ((JdbcConnection) conn).getSession();
        TestEmbeddedScheduler scheduler = new TestEmbeddedScheduler(0, 1, new HashMap<>());
        ServerSession probe = null;
        ServerSession holder = null;
        Transaction probeTxn = null;
        Transaction holderTxn = null;
        try {
            probe = base.getDatabase().createSession(base.getUser(), scheduler);
            holder = base.getDatabase().createSession(base.getUser(), scheduler);
            probe.setAutoCommit(false);
            holder.setAutoCommit(false);
            probeTxn = probe.getTransaction();
            holderTxn = holder.getTransaction();
            probe.setYieldableCommand(null);
            probe.setLockTimeout(1);
            probe.setLockedBy(SessionStatus.WAITING, holderTxn, "eighth-round-lock");
            Thread.sleep(20);

            scheduler.exclude(probe);
            Method getNextBestCommand = EmbeddedScheduler.class.getDeclaredMethod(
                    "getNextBestCommand", Session.class, int.class, boolean.class);
            getNextBestCommand.setAccessible(true);
            Object result = getNextBestCommand.invoke(scheduler, null,
                    PreparedSQLStatement.MIN_PRIORITY - 1, true);

            assertNull("excluded session command must not be returned for execution", result);
            assertEquals("timeout must mark waiting session retry-ready without outer command",
                    SessionStatus.RETRYING_RETURN_ACK, probe.getStatus());
            assertNull("test must not install an outer YieldableCommand",
                    probe.getYieldableCommand());
            assertFalse("scheduler timeout check must not roll back the executing transaction",
                    probeTxn.isClosed());
            assertFalse("holder transaction must remain open", holderTxn.isClosed());
        } finally {
            if (probeTxn != null && !probeTxn.isClosed())
                probeTxn.rollback();
            if (holderTxn != null && !holderTxn.isClosed())
                holderTxn.rollback();
            if (probe != null) {
                probe.setYieldableCommand(null);
                probe.close();
            }
            if (holder != null) {
                holder.close();
            }
        }
    }

    @Test
    public void runSessionTasksChecksTimeoutWithoutYieldableCommand() throws Exception {
        ServerSession base = (ServerSession) ((JdbcConnection) conn).getSession();
        TestEmbeddedScheduler scheduler = new TestEmbeddedScheduler(0, 2, new HashMap<>());
        ServerSession probe = null;
        ServerSession holder = null;
        Transaction probeTxn = null;
        Transaction holderTxn = null;
        try {
            probe = base.getDatabase().createSession(base.getUser(), scheduler);
            holder = base.getDatabase().createSession(base.getUser(), scheduler);
            probe.setAutoCommit(false);
            holder.setAutoCommit(false);
            probeTxn = probe.getTransaction();
            holderTxn = holder.getTransaction();
            probe.setYieldableCommand(null);
            probe.setLockTimeout(1);
            probe.setLockedBy(SessionStatus.WAITING, holderTxn, "eighth-round-run-tasks-lock");
            Thread.sleep(20);

            Method runSessionTasks = EmbeddedScheduler.class.getDeclaredMethod("runSessionTasks");
            runSessionTasks.setAccessible(true);
            runSessionTasks.invoke(scheduler);

            assertEquals("runSessionTasks must check lock timeout without outer command",
                    SessionStatus.RETRYING_RETURN_ACK, probe.getStatus());
            assertNull(probe.getYieldableCommand());
            assertFalse(probeTxn.isClosed());
            assertFalse(holderTxn.isClosed());
        } finally {
            if (probeTxn != null && !probeTxn.isClosed())
                probeTxn.rollback();
            if (holderTxn != null && !holderTxn.isClosed())
                holderTxn.rollback();
            if (probe != null) {
                probe.setYieldableCommand(null);
                probe.close();
            }
            if (holder != null) {
                holder.close();
            }
        }
    }

    @Test
    public void excludedSessionRunSessionTasksStillChecksTimeout() throws Exception {
        ServerSession base = (ServerSession) ((JdbcConnection) conn).getSession();
        TestEmbeddedScheduler scheduler = new TestEmbeddedScheduler(0, 2, new HashMap<>());
        ServerSession probe = null;
        ServerSession holder = null;
        Transaction probeTxn = null;
        Transaction holderTxn = null;
        try {
            probe = base.getDatabase().createSession(base.getUser(), scheduler);
            holder = base.getDatabase().createSession(base.getUser(), scheduler);
            probe.setAutoCommit(false);
            holder.setAutoCommit(false);
            probeTxn = probe.getTransaction();
            holderTxn = holder.getTransaction();
            probe.setYieldableCommand(null);
            probe.setLockTimeout(1);
            probe.setLockedBy(SessionStatus.WAITING, holderTxn,
                    "eighth-round-excluded-run-tasks-lock");
            AtomicBoolean taskRan = new AtomicBoolean();
            probe.getSessionInfo().submitTask(() -> taskRan.set(true));
            Thread.sleep(20);

            scheduler.exclude(probe);
            Method runSessionTasks = EmbeddedScheduler.class.getDeclaredMethod("runSessionTasks");
            runSessionTasks.setAccessible(true);
            runSessionTasks.invoke(scheduler);

            assertEquals("excluded runSessionTasks must still mark lock timeout",
                    SessionStatus.RETRYING_RETURN_ACK, probe.getStatus());
            assertFalse("excluded session tasks must not run from scheduler", taskRan.get());
            assertNull(probe.getYieldableCommand());
            assertFalse("scheduler timeout check must not roll back the executing transaction",
                    probeTxn.isClosed());
            assertFalse("holder transaction must remain open", holderTxn.isClosed());

            scheduler.unexclude(probe);
            runSessionTasks.invoke(scheduler);
            assertTrue("queued session task must run once the session is no longer excluded",
                    taskRan.get());
        } finally {
            if (probeTxn != null && !probeTxn.isClosed())
                probeTxn.rollback();
            if (holderTxn != null && !holderTxn.isClosed())
                holderTxn.rollback();
            if (probe != null) {
                probe.setYieldableCommand(null);
                probe.close();
            }
            if (holder != null) {
                holder.close();
            }
        }
    }
}
