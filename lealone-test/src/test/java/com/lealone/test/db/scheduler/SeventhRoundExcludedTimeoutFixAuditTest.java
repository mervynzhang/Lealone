package com.lealone.test.db.scheduler;

import java.lang.reflect.Method;
import java.util.HashMap;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.Session;
import com.lealone.db.session.SessionStatus;
import com.lealone.server.scheduler.GlobalScheduler;
import com.lealone.sql.PreparedSQLStatement;
import com.lealone.test.sql.SqlAssertTestBase;
import com.lealone.transaction.Transaction;

/**
 * Seventh-round audit regression test: GlobalScheduler's excluded-session timeout check must also
 * work for syncExecute sessions that have no outer YieldableCommand set.
 */
public class SeventhRoundExcludedTimeoutFixAuditTest extends SqlAssertTestBase {

    private static final class TestGlobalScheduler extends GlobalScheduler {
        TestGlobalScheduler(int id, int schedulerCount, java.util.Map<String, String> config) {
            super(id, schedulerCount, config);
        }

        void exclude(Session session) {
            addExcludedSession(session);
        }
    }

    @Test
    public void excludedSyncWaitTimeoutWorksWithoutYieldableCommand() throws Exception {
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
            // 不设置 probe.setYieldableCommand(...)，模拟直接 syncExecute 且没有外层命令
            probe.setYieldableCommand(null);
            probe.setLockTimeout(1);
            probe.setLockedBy(SessionStatus.WAITING, holderTxn, "seventh-round-lock");
            Thread.sleep(20);

            scheduler.exclude(probe);
            Method getNextBestCommand = GlobalScheduler.class.getDeclaredMethod(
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
