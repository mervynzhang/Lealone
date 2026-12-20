package com.lealone.test.db.scheduler;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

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
 * Ninth-round audit regression tests: EmbeddedScheduler.getNextBestCommand must honor the
 * checkTimeout flag for non-excluded WAITING sessions without using the destructive
 * ServerSession.getYieldableCommand(true, ...) rollback path.
 */
public class NinthRoundSciSqlEmbeddedSchedulerTimeoutTest extends SqlAssertTestBase {

    private static final class TestEmbeddedScheduler extends EmbeddedScheduler {
        TestEmbeddedScheduler(int id, int schedulerCount, Map<String, String> config) {
            super(id, schedulerCount, config);
        }

        void exclude(Session session) {
            addExcludedSession(session);
        }

        void unexclude(Session session) {
            removeExcludedSession(session);
        }
    }

    private static final class DummyYieldable implements PreparedSQLStatement.Yieldable<Object> {
        private final ServerSession session;

        DummyYieldable(ServerSession session) {
            this.session = session;
        }

        @Override
        public void run() {
        }

        @Override
        public void stop() {
        }

        @Override
        public boolean isStopped() {
            return false;
        }

        @Override
        public Object getResult() {
            return null;
        }

        @Override
        public int getPriority() {
            return PreparedSQLStatement.NORM_PRIORITY;
        }

        @Override
        public Session getSession() {
            return session;
        }

        @Override
        public PreparedSQLStatement getStatement() {
            return null;
        }

        @Override
        public void handleException(Throwable t) {
        }
    }

    private final class ProbeEnv implements AutoCloseable {
        final TestEmbeddedScheduler scheduler;
        final ServerSession probe;
        final ServerSession holder;
        final Transaction probeTxn;
        final Transaction holderTxn;

        ProbeEnv(int schedulerCount) {
            ServerSession base = (ServerSession) ((JdbcConnection) conn).getSession();
            scheduler = new TestEmbeddedScheduler(0, schedulerCount, new HashMap<>());
            probe = base.getDatabase().createSession(base.getUser(), scheduler);
            holder = base.getDatabase().createSession(base.getUser(), scheduler);
            probe.setAutoCommit(false);
            holder.setAutoCommit(false);
            probeTxn = probe.getTransaction();
            holderTxn = holder.getTransaction();
            probe.setYieldableCommand(null);
            probe.setLockTimeout(1);
        }

        PreparedSQLStatement.YieldableCommand attachCommand(int packetId) {
            PreparedSQLStatement.YieldableCommand command = new PreparedSQLStatement.YieldableCommand(
                    packetId, new DummyYieldable(probe), 1);
            probe.setYieldableCommand(command);
            return command;
        }

        void waitLockExpired(String lockedObject) throws InterruptedException {
            probe.setLockedBy(SessionStatus.WAITING, holderTxn, lockedObject);
            Thread.sleep(20);
        }

        @Override
        public void close() {
            try {
                probe.setYieldableCommand(null);
                try {
                    probe.rollback();
                } catch (Throwable ignore) {
                }
            } finally {
                try {
                    probe.close();
                } catch (Throwable ignore) {
                }
                try {
                    holder.rollback();
                } catch (Throwable ignore) {
                }
                try {
                    holder.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    private static Object getNextBestCommand(TestEmbeddedScheduler scheduler, Session current,
            boolean checkTimeout) throws Exception {
        Method m = EmbeddedScheduler.class.getDeclaredMethod("getNextBestCommand", Session.class,
                int.class, boolean.class);
        m.setAccessible(true);
        return m.invoke(scheduler, current, PreparedSQLStatement.MIN_PRIORITY - 1, checkTimeout);
    }

    @Test
    public void checkTimeoutFalseDoesNotMarkWaitingSessions() throws Exception {
        try (ProbeEnv env = new ProbeEnv(1)) {
            PreparedSQLStatement.YieldableCommand command = env.attachCommand(101);
            env.waitLockExpired("r9-check-timeout-false");

            Object result = getNextBestCommand(env.scheduler, null, false);
            assertNull("yieldIfNeeded path must not return a WAITING session command", result);
            assertEquals("checkTimeout=false must not mark lock timeout", SessionStatus.WAITING,
                    env.probe.getStatus());
            assertSame("command must remain attached", command, env.probe.getYieldableCommand());
            assertFalse("checkTimeout=false must not roll back probe transaction",
                    env.probeTxn.isClosed());
            assertFalse("holder transaction must remain open", env.holderTxn.isClosed());
        }
    }

    @Test
    public void excludedWaitHonorsCheckTimeoutFlag() throws Exception {
        try (ProbeEnv env = new ProbeEnv(1)) {
            PreparedSQLStatement.YieldableCommand command = env.attachCommand(102);
            env.scheduler.exclude(env.probe);
            env.waitLockExpired("r9-excluded-flag");

            Object result = getNextBestCommand(env.scheduler, null, false);
            assertNull("excluded session command must not be returned", result);
            assertEquals("checkTimeout=false must not mark excluded session timeout",
                    SessionStatus.WAITING, env.probe.getStatus());
            assertSame(command, env.probe.getYieldableCommand());
            assertFalse(env.probeTxn.isClosed());

            result = getNextBestCommand(env.scheduler, null, true);
            assertNull("excluded session command must not be returned", result);
            assertEquals("excluded checkTimeout=true must mark timeout",
                    SessionStatus.RETRYING_RETURN_ACK, env.probe.getStatus());
            assertSame("excluded command must not be ended by timeout check", command,
                    env.probe.getYieldableCommand());
            assertFalse(env.probeTxn.isClosed());
            assertFalse(env.holderTxn.isClosed());
        }
    }

    @Test
    public void checkTimeoutTrueMarksNonExcludedWaitingWithoutOuterCommand() throws Exception {
        try (ProbeEnv env = new ProbeEnv(1)) {
            env.probe.setYieldableCommand(null);
            env.waitLockExpired("r9-non-excluded-no-command");

            Object result = getNextBestCommand(env.scheduler, null, true);
            assertNull(result);
            assertEquals("non-excluded WAITING without outer command must still be marked timeout",
                    SessionStatus.RETRYING_RETURN_ACK, env.probe.getStatus());
            assertNull(env.probe.getYieldableCommand());
            assertFalse(env.probeTxn.isClosed());
            assertFalse(env.holderTxn.isClosed());
        }
    }

    @Test
    public void checkTimeoutTrueReturnsNonExcludedWaitingCommandWithoutRollback() throws Exception {
        try (ProbeEnv env = new ProbeEnv(1)) {
            PreparedSQLStatement.YieldableCommand command = env.attachCommand(103);
            env.waitLockExpired("r9-non-excluded-with-command");

            Object result = getNextBestCommand(env.scheduler, null, true);
            assertSame("timed-out non-excluded waiting command must be eligible to retry", command,
                    result);
            assertEquals("non-excluded WAITING must be marked retry-ready",
                    SessionStatus.RETRYING_RETURN_ACK, env.probe.getStatus());
            assertSame("command must not be ended by timeout check", command,
                    env.probe.getYieldableCommand());
            assertFalse("timeout check must not roll back probe transaction",
                    env.probeTxn.isClosed());
            assertFalse("holder transaction must remain open", env.holderTxn.isClosed());
        }
    }

    @Test
    public void nonWaitingSessionsAreNotTimedOut() throws Exception {
        try (ProbeEnv env = new ProbeEnv(1)) {
            PreparedSQLStatement.YieldableCommand command = env.attachCommand(104);
            env.probe.setLockedBy(SessionStatus.STATEMENT_YIELDED, env.holderTxn,
                    "r9-non-waiting");
            Thread.sleep(20);

            Object result = getNextBestCommand(env.scheduler, null, true);
            assertSame("non-WAITING command should remain a normal candidate", command, result);
            assertEquals("STATEMENT_YIELDED must not be marked as lock timeout",
                    SessionStatus.STATEMENT_YIELDED, env.probe.getStatus());
            assertSame(command, env.probe.getYieldableCommand());
            assertFalse(env.probeTxn.isClosed());

            env.probe.setLockedBy(SessionStatus.STATEMENT_RUNNING, env.holderTxn, "r9-running");
            result = getNextBestCommand(env.scheduler, null, true);
            assertNull("STATEMENT_RUNNING session must not be scheduled as command candidate",
                    result);
            assertEquals(SessionStatus.STATEMENT_RUNNING, env.probe.getStatus());
            assertSame(command, env.probe.getYieldableCommand());
            assertFalse(env.probeTxn.isClosed());
            assertFalse(env.holderTxn.isClosed());
        }
    }

    @Test
    public void repeatedTimeoutChecksAreIdempotentAndKeepWaitStart() throws Exception {
        try (ProbeEnv env = new ProbeEnv(1)) {
            PreparedSQLStatement.YieldableCommand command = env.attachCommand(105);
            env.waitLockExpired("r9-repeat-timeout");

            Object first = getNextBestCommand(env.scheduler, null, true);
            assertSame(command, first);
            assertEquals(SessionStatus.RETRYING_RETURN_ACK, env.probe.getStatus());

            Object second = getNextBestCommand(env.scheduler, null, true);
            assertSame(command, second);
            assertEquals("repeated timeout check must stay retry-ready",
                    SessionStatus.RETRYING_RETURN_ACK, env.probe.getStatus());
            assertSame(command, env.probe.getYieldableCommand());
            assertFalse(env.probeTxn.isClosed());

            // 模拟执行线程重试时再次进入 WAITING：等待起点不能被重置，否则 LOCK_TIMEOUT 永远不触发
            env.probe.setLockedBy(SessionStatus.WAITING, env.holderTxn, "r9-repeat-retry");
            Thread.sleep(5);
            Object third = getNextBestCommand(env.scheduler, null, true);
            assertSame(command, third);
            assertEquals("retry wait must time out based on original lock start",
                    SessionStatus.RETRYING_RETURN_ACK, env.probe.getStatus());
            assertSame(command, env.probe.getYieldableCommand());
            assertFalse(env.probeTxn.isClosed());
            assertFalse(env.holderTxn.isClosed());
        }
    }
}
