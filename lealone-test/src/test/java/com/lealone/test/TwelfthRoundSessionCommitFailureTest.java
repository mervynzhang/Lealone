/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.common.exceptions.DbException;
import com.lealone.db.ConnectionSetting;
import com.lealone.db.Database;
import com.lealone.db.DbObjectType;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.test.sql.SqlAssertTestBase;
import com.lealone.transaction.Transaction;

/**
 * Round-12 Phase A commit failure regressions:
 * (1) a commit listener failure during COMMIT rolls the transaction back,
 * cleans the session and reports the error on the COMMIT statement itself; the
 * next statement is not polluted and the same key can be reused;
 * (2) a failure in a commit-time DDL commit action is attributed to the
 * COMMIT statement (both async statement completion and synchronous
 * ServerSession.commit()) instead of being delayed to / polluting the next
 * SELECT;
 * (3) a session with redo logging disabled still allocates commitTimestamp and
 * runs commit side effects before publishing commit visibility, and failures
 * in that path also roll back cleanly.
 */
public class TwelfthRoundSessionCommitFailureTest extends SqlAssertTestBase {

    public TwelfthRoundSessionCommitFailureTest() {
        addConnectionParameter(ConnectionSetting.IS_SHARED, "false");
    }

    private static ServerSession session(Connection c) {
        return (ServerSession) ((JdbcConnection) c).getSession();
    }

    private static void closeQuietly(Connection c) {
        if (c != null) {
            try {
                if (!c.getAutoCommit())
                    c.rollback();
            } catch (Throwable ignore) {
            }
            try {
                c.close();
            } catch (Throwable ignore) {
            }
        }
    }

    private void resetBaseTransaction() {
        try {
            executeUpdate("ROLLBACK");
        } catch (Throwable ignore) {
        }
        try {
            executeUpdate("SET AUTOCOMMIT TRUE");
        } catch (Throwable ignore) {
        }
    }

    private static long queryLong(Statement st, String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            assertTrue("no row for: " + sql, rs.next());
            return rs.getLong(1);
        }
    }

    private static boolean messageContains(Throwable t, String expected) {
        Throwable current = t;
        while (current != null) {
            if (current.getMessage() != null && current.getMessage().contains(expected))
                return true;
            Throwable next = current.getCause();
            if (next == current)
                break;
            current = next;
        }
        return false;
    }

    private static void injectDdlCommitActionFailure(ServerSession sess, String tableName,
            String message) {
        Schema schema = sess.getDatabase().findSchema(null, "PUBLIC");
        assertNotNull(schema);
        Table table = schema.findTableOrView(sess, tableName.toUpperCase());
        assertNotNull(table);
        DbObjectLock lock = schema.tryExclusiveLock(DbObjectType.TABLE_OR_VIEW, sess);
        assertNotNull("could not acquire test DDL table lock", lock);
        table.addDdlAction(sess, lock, null, () -> {
            throw DbException.get(ErrorCode.GENERAL_ERROR_1, message);
        });
    }

    @Test(timeout = 60000)
    public void commitListenerFailureRollsBackAndReusesKey() throws Exception {
        String t = "R12_CF_LISTENER";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            s1.executeUpdate("INSERT INTO " + t + " VALUES(1, 10)");
            ServerSession sess = session(c1);
            Transaction tx = sess.peekTransaction();
            assertNotNull(tx);
            tx.addCommitListener(() -> {
                throw new RuntimeException("r12 commit listener failure");
            });

            try {
                s1.executeUpdate("COMMIT");
                fail("COMMIT must fail when a commit listener throws");
            } catch (SQLException e) {
                assertTrue("COMMIT must carry the listener error: " + e,
                        messageContains(e, "r12 commit listener failure"));
            }
            assertNull("failed commit must clean session transaction state",
                    sess.peekTransaction());
            // next statement must work normally and must not see the previous error
            assertEquals(1L, queryLong(s1, "SELECT 1"));
            assertEquals("failed commit must roll back the inserted row", 0L,
                    queryLong(s1, "SELECT COUNT(*) FROM " + t));

            // the rolled-back primary key must be reusable in the next transaction
            s1.executeUpdate("INSERT INTO " + t + " VALUES(1, 20)");
            s1.executeUpdate("COMMIT");
            assertEquals(1L, queryLong(s1, "SELECT COUNT(*) FROM " + t + " WHERE id=1"));
            assertEquals(20L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=1"));
            c1.setAutoCommit(true);
        } finally {
            closeQuietly(c1);
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void ddlCommitActionErrorSurfacesOnCommitStatement() throws Exception {
        String t = "R12_CF_DDL_ACTION";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        Connection c2 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            s1.executeUpdate("INSERT INTO " + t + " VALUES(1, 1)");
            ServerSession sess = session(c1);
            injectDdlCommitActionFailure(sess, t, "r12 injected ddl commit action failure");

            try {
                s1.executeUpdate("COMMIT");
                fail("COMMIT must surface commit-time DDL action failure");
            } catch (SQLException e) {
                assertEquals(ErrorCode.GENERAL_ERROR_1, e.getErrorCode());
                assertTrue("error must belong to COMMIT and carry action message: " + e,
                        messageContains(e, "r12 injected ddl commit action failure"));
            }
            // The next statement must not throw the stale DDL commit error.
            assertEquals("DDL commit action failure must not pollute the next statement", 1L,
                    queryLong(s1, "SELECT COUNT(*) FROM " + t));
            // The transaction itself committed before the commit action failed.
            c2 = getConnection();
            Statement s2 = c2.createStatement();
            assertEquals(1L, queryLong(s2, "SELECT COUNT(*) FROM " + t));

            // Session remains usable for a subsequent transaction.
            s1.executeUpdate("INSERT INTO " + t + " VALUES(2, 2)");
            s1.executeUpdate("COMMIT");
            assertEquals(2L, queryLong(s2, "SELECT COUNT(*) FROM " + t));
            c1.setAutoCommit(true);
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void syncSessionCommitSurfacesDdlCommitActionError() throws Exception {
        String t = "R12_CF_DDL_SYNC";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        Connection c2 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            s1.executeUpdate("INSERT INTO " + t + " VALUES(10, 10)");
            ServerSession sess = session(c1);
            injectDdlCommitActionFailure(sess, t, "r12 sync ddl commit action failure");

            DbException caught = null;
            try {
                sess.commit();
            } catch (RuntimeException e) {
                if (e instanceof DbException)
                    caught = (DbException) e;
                else
                    fail("unexpected exception type: " + e);
            }
            assertNotNull("synchronous ServerSession.commit must surface DDL action failure",
                    caught);
            assertEquals(ErrorCode.GENERAL_ERROR_1, caught.getErrorCode());
            assertTrue("error must carry action message: " + caught,
                    messageContains(caught, "r12 sync ddl commit action failure"));
            // Next statement must not see the consumed DDL commit error.
            assertEquals(1L, queryLong(s1, "SELECT COUNT(*) FROM " + t));
            c2 = getConnection();
            Statement s2 = c2.createStatement();
            assertEquals(1L, queryLong(s2, "SELECT COUNT(*) FROM " + t));

            s1.executeUpdate("INSERT INTO " + t + " VALUES(11, 11)");
            s1.executeUpdate("COMMIT");
            assertEquals(2L, queryLong(s2, "SELECT COUNT(*) FROM " + t));
            c1.setAutoCommit(true);
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void redoLogDisabledCommitAllocatesTimestampRunsSideEffectsAndRollsBackOnFailure()
            throws Exception {
        String t = "R12_CF_NOREDO";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        Connection c2 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            ServerSession sess = session(c1);
            sess.setRedoLogEnabled(false);
            s1.executeUpdate("INSERT INTO " + t + " VALUES(1, 10)");
            Transaction tx = sess.peekTransaction();
            assertNotNull(tx);
            assertEquals(0L, tx.getCommitTimestamp());
            final boolean[] timestampZeroInListener = new boolean[1];
            final int[] listenerRuns = new int[1];
            tx.addCommitListener(() -> {
                listenerRuns[0]++;
                timestampZeroInListener[0] = tx.getCommitTimestamp() == 0;
            });
            s1.executeUpdate("COMMIT");
            assertEquals("redo-disabled commit must run commit side effects", 1, listenerRuns[0]);
            assertTrue("commit side effects must run before commitTimestamp is published",
                    timestampZeroInListener[0]);
            assertTrue("redo-disabled commit must allocate a non-zero commitTimestamp",
                    tx.getCommitTimestamp() > 0);
            assertTrue(tx.isClosed());

            c2 = getConnection();
            Statement s2 = c2.createStatement();
            assertEquals(1L, queryLong(s2, "SELECT COUNT(*) FROM " + t));

            // Failure in the redo-disabled path must still roll back and allow key reuse.
            s1.executeUpdate("INSERT INTO " + t + " VALUES(2, 20)");
            Transaction tx2 = sess.peekTransaction();
            assertNotNull(tx2);
            tx2.addCommitListener(() -> {
                throw new RuntimeException("r12 redo-disabled listener failure");
            });
            try {
                s1.executeUpdate("COMMIT");
                fail("redo-disabled commit must fail when a commit listener throws");
            } catch (SQLException e) {
                assertTrue("error must carry listener message: " + e,
                        messageContains(e, "r12 redo-disabled listener failure"));
            }
            assertNull(sess.peekTransaction());
            assertEquals(1L, queryLong(s1, "SELECT COUNT(*) FROM " + t));
            s1.executeUpdate("INSERT INTO " + t + " VALUES(2, 22)");
            s1.executeUpdate("COMMIT");
            assertEquals(2L, queryLong(s2, "SELECT COUNT(*) FROM " + t));
            assertEquals(22L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=2"));
            c1.setAutoCommit(true);
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
