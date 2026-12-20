/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.ConnectionSetting;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.session.ServerSession;
import com.lealone.test.sql.SqlAssertTestBase;
import com.lealone.transaction.Transaction;

/**
 * Tenth-round session regressions:
 * (1) mid-command commit inside RUNSCRIPT (SET TRANSACTION_ISOLATION_LEVEL)
 * must refresh command savepoint/lock boundaries so a later failed statement
 * rolls back its partial writes and releases only its own new locks;
 * (2) normal nested RUNSCRIPT failure keeps prior statement locks and rolls
 * back the whole script statement;
 * (3) DDL is rejected while the transaction has active savepoints, leaving
 * the table/transaction usable;
 * (4) peekTransaction never creates or replaces the session transaction.
 */
public class TenthRoundSessionNestedCommandTest extends SqlAssertTestBase {

    public TenthRoundSessionNestedCommandTest() {
        addConnectionParameter(ConnectionSetting.IS_SHARED, "false");
    }

    private ServerSession session() {
        return (ServerSession) ((JdbcConnection) conn).getSession();
    }

    private static ServerSession session(Connection c) {
        return (ServerSession) ((JdbcConnection) c).getSession();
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

    private static long queryLong(Statement st, String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            assertTrue("no row for: " + sql, rs.next());
            return rs.getLong(1);
        }
    }

    private static File writeScript(String content) throws Exception {
        File f = File.createTempFile("t10_session_", ".sql");
        Files.write(f.toPath(), content.getBytes(StandardCharsets.UTF_8));
        return f;
    }

    private static String runScriptSql(File f) {
        return "RUNSCRIPT FROM '" + f.getAbsolutePath().replace("'", "''") + "'";
    }

    private static void assertUnsupportedWithSavepoint(Statement st, String sql, String expectInSql)
            throws SQLException {
        try {
            st.executeUpdate(sql);
            fail("expected DDL to be rejected while savepoints are active: " + sql);
        } catch (SQLException e) {
            assertEquals("expected FEATURE_NOT_SUPPORTED for: " + sql,
                    ErrorCode.FEATURE_NOT_SUPPORTED_1, e.getErrorCode());
            String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
            assertTrue("error message should mention savepoint: " + e.getMessage(),
                    msg.contains("savepoint"));
            if (expectInSql != null) {
                assertTrue("error message should contain SQL: " + e.getMessage(),
                        e.getMessage().contains(expectInSql));
            }
        }
    }

    @Test(timeout = 60000)
    public void runScriptMidCommitDoesNotCommitFailedStatementOrLeakLocks() throws Exception {
        String t = "T10_NESTED_1";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        Connection c2 = null;
        File script = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, 1), (2, 2)");

            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            s1.executeUpdate("UPDATE " + t + " SET v=11 WHERE id=1");
            ServerSession sess1 = session(c1);
            assertEquals("prior UPDATE must hold one RowLock", 1, sess1.getLocks().length);
            assertEquals("RowLock", sess1.getLocks()[0].getLockType());

            script = writeScript("SET TRANSACTION_ISOLATION_LEVEL 2;\nUPDATE " + t
                    + " SET v=CASE WHEN id=1 THEN 77 ELSE 1/0 END WHERE id IN(1,2);\n");
            try {
                s1.executeUpdate(runScriptSql(script));
                fail("RUNSCRIPT with division by zero must fail");
            } catch (SQLException e) {
                assertEquals(ErrorCode.DIVISION_BY_ZERO_1, e.getErrorCode());
            }

            assertEquals("failed nested command must not leak the new transaction's RowLock", 0,
                    sess1.getLocks().length);
            assertEquals("failed statement's partial write must be rolled back", 11L,
                    queryLong(s1, "SELECT v FROM " + t + " WHERE id=1"));
            assertEquals(2L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=2"));
            assertEquals(0L,
                    queryLong(s1, "SELECT COUNT(*) FROM " + t + " WHERE v=77"));

            // SET TRANSACTION_ISOLATION_LEVEL commits the prior transaction; row 1 must be 11
            // (never 77) and another connection must be able to lock/update it.
            c2 = getConnection();
            Statement s2 = c2.createStatement();
            s2.executeUpdate("SET LOCK_TIMEOUT 300");
            assertEquals("prior UPDATE committed by SET must be visible", 11L,
                    queryLong(s2, "SELECT v FROM " + t + " WHERE id=1"));
            assertEquals(0L,
                    queryLong(s2, "SELECT COUNT(*) FROM " + t + " WHERE v=77"));
            s2.executeUpdate("UPDATE " + t + " SET v=99 WHERE id=1");
            assertEquals(99L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=1"));

            // session transaction stays usable after the failed nested command
            s1.executeUpdate("UPDATE " + t + " SET v=22 WHERE id=2");
            assertEquals(22L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=2"));
            c1.commit();
            assertEquals(22L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=2"));
            assertEquals(99L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=1"));
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            if (script != null)
                script.delete();
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void nestedRunScriptFailureKeepsPriorDmlLockAndRollsBackWholeScript() throws Exception {
        String t = "T10_NESTED_2";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        Connection c2 = null;
        File script = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, 10), (2, 20)");

            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            s1.executeUpdate("UPDATE " + t + " SET v=11 WHERE id=1");
            ServerSession sess1 = session(c1);
            assertEquals(1, sess1.getLocks().length);

            script = writeScript("UPDATE " + t + " SET v=33 WHERE id=2;\nUPDATE " + t
                    + " SET v=1/0 WHERE id=1;\n");
            for (int i = 0; i < 3; i++) {
                try {
                    s1.executeUpdate(runScriptSql(script));
                    fail("RUNSCRIPT must fail on division by zero");
                } catch (SQLException e) {
                    assertEquals(ErrorCode.DIVISION_BY_ZERO_1, e.getErrorCode());
                }
                assertEquals("retry #" + i
                        + " must keep only the previous successful statement's RowLock", 1,
                        sess1.getLocks().length);
                assertEquals(11L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=1"));
                assertEquals(20L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=2"));
            }

            c2 = getConnection();
            Statement s2 = c2.createStatement();
            s2.executeUpdate("SET LOCK_TIMEOUT 300");
            assertEquals("other session must not see uncommitted prior update", 10L,
                    queryLong(s2, "SELECT v FROM " + t + " WHERE id=1"));
            // row 2 lock from the failed script must be released
            s2.executeUpdate("UPDATE " + t + " SET v=22 WHERE id=2");
            assertEquals(22L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=2"));
            // row 1 lock from the previous successful statement must still be held
            try {
                s2.executeUpdate("UPDATE " + t + " SET v=99 WHERE id=1");
                fail("prior statement's row lock must still block other connections");
            } catch (SQLException e) {
                assertEquals(ErrorCode.LOCK_TIMEOUT_1, e.getErrorCode());
            }
            assertEquals(10L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=1"));

            c1.commit();
            assertEquals(11L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=1"));
            s2.executeUpdate("UPDATE " + t + " SET v=12 WHERE id=1");
            assertEquals(12L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=1"));
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            if (script != null)
                script.delete();
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void runScriptMidCommitRollsBackAllWritesOfNewTransaction() throws Exception {
        String t = "T10_NESTED_4";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        Connection c2 = null;
        File script = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, 1), (2, 2)");

            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            s1.executeUpdate("UPDATE " + t + " SET v=11 WHERE id=1");

            script = writeScript("SET TRANSACTION_ISOLATION_LEVEL 2;\nUPDATE " + t
                    + " SET v=33 WHERE id=2;\nUPDATE " + t + " SET v=1/0 WHERE id=1;\n");
            try {
                s1.executeUpdate(runScriptSql(script));
                fail("RUNSCRIPT must fail on division by zero");
            } catch (SQLException e) {
                assertEquals(ErrorCode.DIVISION_BY_ZERO_1, e.getErrorCode());
            }

            ServerSession sess1 = session(c1);
            assertEquals("all new-transaction locks from the failed script must be released", 0,
                    sess1.getLocks().length);
            assertEquals(11L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=1"));
            assertEquals("successful write before the failed statement in the post-SET "
                    + "transaction must also be rolled back", 2L,
                    queryLong(s1, "SELECT v FROM " + t + " WHERE id=2"));

            c2 = getConnection();
            Statement s2 = c2.createStatement();
            s2.executeUpdate("SET LOCK_TIMEOUT 300");
            assertEquals(11L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=1"));
            assertEquals(2L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=2"));
            // no RowLock leak: other connection can lock either row immediately
            s2.executeUpdate("UPDATE " + t + " SET v=99 WHERE id=1");
            s2.executeUpdate("UPDATE " + t + " SET v=22 WHERE id=2");
            assertEquals(99L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=1"));
            assertEquals(22L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=2"));
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            if (script != null)
                script.delete();
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void runScriptMidCommitSuccessfulTailRollsBackWithNewTransaction() throws Exception {
        String t = "T10_NESTED_3";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        Connection c2 = null;
        File script = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, 10), (2, 20)");

            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            s1.executeUpdate("UPDATE " + t + " SET v=11 WHERE id=1");

            script = writeScript("SET TRANSACTION_ISOLATION_LEVEL 2;\nUPDATE " + t
                    + " SET v=55 WHERE id=1;\n");
            s1.executeUpdate(runScriptSql(script));

            ServerSession sess1 = session(c1);
            assertEquals("new transaction tail statement must hold its RowLock", 1,
                    sess1.getLocks().length);
            assertEquals(55L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=1"));

            c2 = getConnection();
            Statement s2 = c2.createStatement();
            assertEquals(11L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=1"));

            c1.rollback();
            assertEquals(0, sess1.getLocks().length);
            assertEquals("post-SET tail must roll back to the committed 11", 11L,
                    queryLong(s1, "SELECT v FROM " + t + " WHERE id=1"));
            assertEquals(11L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=1"));

            s1.executeUpdate("UPDATE " + t + " SET v=12 WHERE id=1");
            c1.commit();
            assertEquals(12L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=1"));
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            if (script != null)
                script.delete();
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void ddlRejectedWhileSavepointActiveAndTableRemainsUsable() throws Exception {
        String t = "T10_DDL_SP";
        String seq = "T10_DDL_SP_SEQ";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
        Connection c1 = null;
        Connection c2 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, 1), (2, 2)");
            executeUpdate(
                    "CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1 CACHE 1");

            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            s1.executeUpdate("UPDATE " + t + " SET v=10 WHERE id=1");
            s1.executeUpdate("SAVEPOINT sp");
            ServerSession sess1 = session(c1);
            assertTrue("transaction must report active savepoints",
                    sess1.peekTransaction().hasSavepoints());

            assertUnsupportedWithSavepoint(s1,
                    "ALTER TABLE " + t + " ADD COLUMN x INT DEFAULT 5", "ALTER TABLE");
            assertUnsupportedWithSavepoint(s1, "ALTER SEQUENCE " + seq + " INCREMENT BY 7",
                    "ALTER SEQUENCE");

            // nothing was applied
            assertEquals(0L, queryLong(s1,
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME='" + t
                            + "' AND COLUMN_NAME='X'"));
            assertEquals(1L, queryLong(s1,
                    "SELECT INCREMENT FROM INFORMATION_SCHEMA.SEQUENCES WHERE SEQUENCE_NAME='"
                            + seq + "'"));
            assertEquals(10L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=1"));
            assertTrue("rejected DDL must not release prior statement lock",
                    sess1.getLocks().length >= 1);

            // transaction still usable: roll back to the named savepoint
            s1.executeUpdate("UPDATE " + t + " SET v=20 WHERE id=2");
            s1.executeUpdate("ROLLBACK TO SAVEPOINT sp");
            assertFalse("named savepoint is gone after rollback to it",
                    sess1.peekTransaction().hasSavepoints());
            assertEquals(10L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=1"));
            assertEquals(2L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=2"));

            // DDL is allowed again once no active savepoint remains
            s1.executeUpdate("ALTER TABLE " + t + " ADD COLUMN x INT DEFAULT 5");
            s1.executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 7");
            assertEquals(5L, queryLong(s1, "SELECT x FROM " + t + " WHERE id=1"));
            s1.executeUpdate("UPDATE " + t + " SET x=8 WHERE id=1");
            c1.commit();
            assertNull(sess1.peekTransaction());

            c2 = getConnection();
            Statement s2 = c2.createStatement();
            assertEquals(8L, queryLong(s2, "SELECT x FROM " + t + " WHERE id=1"));
            assertEquals(5L, queryLong(s2, "SELECT x FROM " + t + " WHERE id=2"));
            assertEquals(1L, queryLong(s2,
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME='" + t
                            + "' AND COLUMN_NAME='X'"));
            assertEquals(7L, queryLong(s2,
                    "SELECT INCREMENT FROM INFORMATION_SCHEMA.SEQUENCES WHERE SEQUENCE_NAME='"
                            + seq + "'"));
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
            executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
        }
    }

    @Test(timeout = 60000)
    public void savepointActiveCommitPriorDmlAndRunScriptDdlGuard() throws Exception {
        String t = "T10_DDL_SP2";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        Connection c2 = null;
        File script = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, 1), (2, 2)");

            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            s1.executeUpdate("SAVEPOINT sp2");
            s1.executeUpdate("UPDATE " + t + " SET v=44 WHERE id=2");
            assertUnsupportedWithSavepoint(s1, "ALTER TABLE " + t + " ADD COLUMN y INT",
                    "ALTER TABLE");

            // commit the prior DML while the savepoint is still active
            c1.commit();
            ServerSession sess1 = session(c1);
            assertNull("commit must end the transaction and clear savepoints",
                    sess1.peekTransaction());

            c2 = getConnection();
            Statement s2 = c2.createStatement();
            assertEquals(44L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=2"));
            assertEquals(0L, queryLong(s2,
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME='" + t
                            + "' AND COLUMN_NAME='Y'"));

            // DDL works normally after the transaction ended
            s2.executeUpdate("ALTER TABLE " + t + " ADD COLUMN y INT DEFAULT 9");
            assertEquals(9L, queryLong(s2, "SELECT y FROM " + t + " WHERE id=1"));

            // RUNSCRIPT's nested DDL must also be rejected while savepoints are active
            s1.executeUpdate("SAVEPOINT sp3");
            script = writeScript("UPDATE " + t + " SET v=77 WHERE id=1;\nALTER TABLE " + t
                    + " ADD COLUMN z INT DEFAULT 3;\n");
            try {
                s1.executeUpdate(runScriptSql(script));
                fail("RUNSCRIPT DDL with active savepoint must fail");
            } catch (SQLException e) {
                assertEquals(ErrorCode.FEATURE_NOT_SUPPORTED_1, e.getErrorCode());
                assertTrue(e.getMessage().toLowerCase().contains("savepoint"));
            }
            assertEquals("failed RUNSCRIPT must roll back its preceding DML", 1L,
                    queryLong(s1, "SELECT v FROM " + t + " WHERE id=1"));
            assertEquals(0L, queryLong(s1,
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME='" + t
                            + "' AND COLUMN_NAME='Z'"));
            assertTrue(sess1.peekTransaction().hasSavepoints());
            s1.executeUpdate("ROLLBACK TO SAVEPOINT sp3");
            assertEquals(1L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=1"));
            c1.rollback();
            assertEquals(1L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=1"));
            assertEquals(44L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=2"));
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            if (script != null)
                script.delete();
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void temporaryTableAndNormalDdlStillWork() throws Exception {
        String tmp = "T10_TMP_TABLE";
        String t = "T10_NORMAL_DDL";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        try {
            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            s1.executeUpdate("CREATE LOCAL TEMPORARY TABLE " + tmp + "(id INT, v INT)");
            s1.executeUpdate("INSERT INTO " + tmp + " VALUES(1, 10)");
            assertEquals(1L, queryLong(s1, "SELECT COUNT(*) FROM " + tmp));
            s1.executeUpdate("DROP TABLE " + tmp);

            s1.executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            s1.executeUpdate("ALTER TABLE " + t + " ADD COLUMN x INT DEFAULT 7");
            s1.executeUpdate("INSERT INTO " + t + "(id, v) VALUES(1, 1)");
            c1.commit();
            assertEquals(7L, queryLong(s1, "SELECT x FROM " + t + " WHERE id=1"));
        } finally {
            closeQuietly(c1);
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + tmp);
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    private static Transaction transactionField(ServerSession session) throws Exception {
        Field f = ServerSession.class.getDeclaredField("transaction");
        f.setAccessible(true);
        return (Transaction) f.get(session);
    }

    @Test(timeout = 60000)
    public void peekTransactionNeverCreatesOrReplacesTransaction() throws Exception {
        resetBaseTransaction();
        ServerSession s = session();
        assertNull("autocommit idle session has no transaction", transactionField(s));
        assertNull(s.peekTransaction());
        assertNull("peekTransaction must not create a transaction", transactionField(s));

        Transaction t1 = s.getTransaction();
        assertNotNull(t1);
        assertSame(t1, transactionField(s));
        assertSame(t1, s.peekTransaction());
        assertSame(t1, s.peekTransaction());

        // A transaction closed directly behind the session's back must be reported as
        // absent by peekTransaction without creating/replacing it.
        t1.rollback();
        assertTrue(t1.isClosed());
        assertNull(s.peekTransaction());
        assertSame("peekTransaction must not replace the stale closed reference", t1,
                transactionField(s));

        Transaction t2 = s.getTransaction();
        assertNotNull(t2);
        assertNotSame(t1, t2);
        assertSame(t2, s.peekTransaction());
        assertSame(t2, transactionField(s));

        s.rollback();
        assertNull(s.peekTransaction());
        assertNull(transactionField(s));
        resetBaseTransaction();
    }
}
