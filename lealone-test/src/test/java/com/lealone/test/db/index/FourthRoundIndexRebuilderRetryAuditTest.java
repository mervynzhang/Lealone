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
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Fourth-round audit: if a failed index rebuild cannot acquire the schema INDEX
 * lock, cleanup must keep the periodic task and session alive so the next tick
 * can retry instead of calling onComplete/close prematurely.
 */
public class FourthRoundIndexRebuilderRetryAuditTest extends SqlAssertTestBase {

    private static void execute(Connection c, String sql) throws Exception {
        try (Statement stmt = c.createStatement()) {
            stmt.executeUpdate(sql);
        }
    }

    @Test
    public void cleanupKeepsTaskAndSessionWhenSchemaLockUnavailable() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS fr4_idxretry");
        try {
            executeUpdate("CREATE TABLE fr4_idxretry(a int)");
            executeUpdate("CREATE INDEX fr4_idxretry_ix ON fr4_idxretry(a)");

            Database db = LealoneDatabase.getInstance().findDatabase(dbName.toUpperCase());
            assertNotNull(db);
            ServerSession s1 = (ServerSession) ((JdbcConnection) conn).getSession();
            Schema schema = db.getSchema(s1, "PUBLIC");
            Table table = schema.getTableOrView(s1, "FR4_IDXRETRY");
            Index index = null;
            for (Index i : table.getIndexes()) {
                if ("FR4_IDXRETRY_IX".equalsIgnoreCase(i.getName())) {
                    index = i;
                    break;
                }
            }
            assertNotNull(index);

            try (Connection c2 = DriverManager.getConnection(getURL())) {
                c2.setAutoCommit(false);
                try (Statement st = c2.createStatement();
                        ResultSet rs = st.executeQuery("SELECT 1")) {
                    rs.next();
                }
                ServerSession s2 = (ServerSession) ((JdbcConnection) c2).getSession();
                Schema schema2 = db.getSchema(s2, "PUBLIC");
                DbObjectLock lock = schema2.tryExclusiveLock(DbObjectType.INDEX, s2);
                assertNotNull("second session should acquire INDEX lock", lock);

                IndexRebuilder rebuilder = new IndexRebuilder(s1, table, index);
                Field taskField = IndexRebuilder.class.getDeclaredField("task");
                taskField.setAccessible(true);
                AsyncPeriodicTask task = new AsyncPeriodicTask(0, 100, () -> {
                });
                taskField.set(rebuilder, task);
                Field sessionField = IndexRebuilder.class.getDeclaredField("session");
                sessionField.setAccessible(true);
                ServerSession rebuildSession = (ServerSession) sessionField.get(rebuilder);

                Method cleanup = IndexRebuilder.class.getDeclaredMethod("cleanupFailedIndex");
                cleanup.setAccessible(true);
                Object result = cleanup.invoke(rebuilder);
                assertEquals(Boolean.FALSE, result);
                assertFalse("periodic task must stay scheduled for retry", task.isCancelled());
                assertFalse("session must stay open for retry", rebuildSession.isClosed());

                // Release the schema lock: the next tick's retry must succeed and complete.
                c2.rollback();
                Object retry = cleanup.invoke(rebuilder);
                assertEquals(Boolean.TRUE, retry);
                assertTrue("task should be cancelled after successful cleanup", task.isCancelled());
                assertTrue("session should be closed after successful cleanup", rebuildSession.isClosed());
            }
        } finally {
            executeUpdate("DROP TABLE IF EXISTS fr4_idxretry");
        }
    }
}
