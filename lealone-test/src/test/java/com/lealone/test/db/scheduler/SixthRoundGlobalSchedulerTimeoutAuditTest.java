package com.lealone.test.db.scheduler;

import java.lang.reflect.Method;
import java.util.HashMap;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.result.Result;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.Session;
import com.lealone.db.session.SessionStatus;
import com.lealone.server.scheduler.GlobalScheduler;
import com.lealone.sql.PreparedSQLStatement;
import com.lealone.test.sql.SqlAssertTestBase;
import com.lealone.transaction.Transaction;

/**
 * Sixth-round audit regression test: GlobalScheduler must not invoke the destructive
 * getYieldableCommand(true) timeout path (timeout listener + rollback) for an excluded session that
 * is actively running syncExecute.
 */
public class SixthRoundGlobalSchedulerTimeoutAuditTest extends SqlAssertTestBase {

    private static final class TestGlobalScheduler extends GlobalScheduler {
        TestGlobalScheduler(int id, int schedulerCount, java.util.Map<String, String> config) {
            super(id, schedulerCount, config);
        }

        void exclude(Session session) {
            addExcludedSession(session);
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

    @Test
    public void excludedSessionTimeoutMarksRetryWithoutRollbackOrEndingCommand() throws Exception {
        ServerSession base = (ServerSession) ((JdbcConnection) conn).getSession();
        TestGlobalScheduler scheduler = new TestGlobalScheduler(0, 1, new HashMap<>());
        ServerSession probe = null;
        ServerSession holder = null;
        try {
            probe = base.getDatabase().createSession(base.getUser(), scheduler);
            holder = base.getDatabase().createSession(base.getUser(), scheduler);
            probe.setAutoCommit(false);
            holder.setAutoCommit(false);
            Transaction probeTxn = probe.getTransaction();
            Transaction holderTxn = holder.getTransaction();

            PreparedSQLStatement.YieldableCommand command = new PreparedSQLStatement.YieldableCommand(
                    4321, new DummyYieldable(probe), 99);
            probe.setYieldableCommand(command);
            probe.setLockTimeout(1);
            probe.setLockedBy(SessionStatus.WAITING, holderTxn, "sixth-round-lock");
            Thread.sleep(20);

            scheduler.exclude(probe);
            Method getNextBestCommand = GlobalScheduler.class.getDeclaredMethod(
                    "getNextBestCommand", Session.class, int.class, boolean.class);
            getNextBestCommand.setAccessible(true);
            Object result = getNextBestCommand.invoke(scheduler, null,
                    PreparedSQLStatement.MIN_PRIORITY - 1, true);

            assertNull("excluded session command must not be returned for execution", result);
            assertEquals("timeout must only mark the waiting session ready to retry",
                    SessionStatus.RETRYING_RETURN_ACK, probe.getStatus());
            assertSame("excluded session command must not be ended by scheduler timeout check",
                    command, probe.getYieldableCommand());
            assertFalse("scheduler timeout check must not roll back the executing transaction",
                    probeTxn.isClosed());
            assertFalse("probe transaction must remain open", holderTxn.isClosed());
        } finally {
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
