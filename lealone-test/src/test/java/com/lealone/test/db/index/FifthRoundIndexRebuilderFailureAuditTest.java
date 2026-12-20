/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db.index;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.Database;
import com.lealone.db.DbObjectType;
import com.lealone.db.LealoneDatabase;
import com.lealone.db.async.AsyncPeriodicTask;
import com.lealone.db.index.Index;
import com.lealone.db.index.IndexRebuilder;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.db.auth.User;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Fifth-round audit: if failed-index cleanup acquires the schema lock but the
 * removal/commit fails, it must keep the failure, periodic task, session and
 * building state for a retry instead of calling onComplete and clearing
 * failure.
 */
public class FifthRoundIndexRebuilderFailureAuditTest extends SqlAssertTestBase {

    private static class FailingCommitSession extends ServerSession {
        int remainingCommitFailures;

        FailingCommitSession(Database database, User user, int id, int failures) {
            super(database, user, id);
            this.remainingCommitFailures = failures;
        }

        @Override
        public void commit() {
            if (remainingCommitFailures > 0) {
                remainingCommitFailures--;
                throw new RuntimeException("injected cleanup commit failure");
            }
            super.commit();
        }
    }

    private static void execute(Connection c, String sql) throws Exception {
        try (Statement stmt = c.createStatement()) {
            stmt.executeUpdate(sql);
        }
    }

    @Test
    public void cleanupCommitFailureKeepsFailureAndTaskForRetry() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS fr5_idxfail");
        try {
            executeUpdate("CREATE TABLE fr5_idxfail(a int)");
            executeUpdate("CREATE INDEX fr5_idxfail_ix ON fr5_idxfail(a)");

            Database db = LealoneDatabase.getInstance().findDatabase(dbName.toUpperCase());
            assertNotNull(db);
            ServerSession s1 = (ServerSession) ((JdbcConnection) conn).getSession();
            Schema schema = db.getSchema(s1, "PUBLIC");
            Table table = schema.getTableOrView(s1, "FR5_IDXFAIL");
            Index index = null;
            for (Index i : table.getIndexes()) {
                if ("FR5_IDXFAIL_IX".equalsIgnoreCase(i.getName())) {
                    index = i;
                    break;
                }
            }
            assertNotNull(index);

            IndexRebuilder rebuilder = new IndexRebuilder(s1, table, index);
            Field taskField = IndexRebuilder.class.getDeclaredField("task");
            taskField.setAccessible(true);
            AsyncPeriodicTask task = new AsyncPeriodicTask(0, 100, () -> {
            });
            taskField.set(rebuilder, task);

            Field sessionField = IndexRebuilder.class.getDeclaredField("session");
            sessionField.setAccessible(true);
            FailingCommitSession failingSession = new FailingCommitSession(db, s1.getUser(), 99991,
                    1);
            failingSession.setScheduler(s1.getScheduler());
            failingSession.setFastPath(true);
            sessionField.set(rebuilder, failingSession);

            Field failureField = IndexRebuilder.class.getDeclaredField("failure");
            failureField.setAccessible(true);
            RuntimeException originalFailure = new RuntimeException("original index build failure");
            failureField.set(rebuilder, originalFailure);
            index.setBuilding(true);

            Method cleanup = IndexRebuilder.class.getDeclaredMethod("cleanupFailedIndex");
            cleanup.setAccessible(true);

            Object first = cleanup.invoke(rebuilder);
            assertEquals(Boolean.FALSE, first);
            assertSame("failure must not be cleared when removal/commit failed",
                    originalFailure, failureField.get(rebuilder));
            assertFalse("periodic task must stay scheduled for retry", task.isCancelled());
            assertFalse("session must stay open for retry", failingSession.isClosed());
            assertTrue("index must stay unusable/building until cleanup succeeds",
                    index.isBuilding());

            // Retry with commit succeeding must complete cleanup and clear failure.
            Object retry = cleanup.invoke(rebuilder);
            assertEquals(Boolean.TRUE, retry);
            assertNull("failure must be cleared only after removal+commit succeeded",
                    failureField.get(rebuilder));
            assertTrue("task should be cancelled after successful cleanup", task.isCancelled());
            assertTrue("session should be closed after successful cleanup", failingSession.isClosed());
            assertFalse("index must leave building state after successful cleanup",
                    index.isBuilding());
        } finally {
            executeUpdate("DROP TABLE IF EXISTS fr5_idxfail");
        }
    }
}
