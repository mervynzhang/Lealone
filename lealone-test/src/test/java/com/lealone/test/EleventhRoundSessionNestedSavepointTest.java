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
 * Round-11 Phase A session regressions:
 * (1) a nested ROLLBACK TO SAVEPOINT invalidates the outer command's start
 * token; a later failure inside the same RUNSCRIPT must still roll back the
 * command's partial writes (resolving the old token to the nested rollback's
 * generation base) and only then release its own locks;
 * (2) multi-level nested savepoint rollback/failure must roll back all writes
 * of the failed command, not just writes after the innermost savepoint;
 * (3) named savepoints created inside a failed command are removed even when
 * their token equals the command-start token, while pre-existing savepoints
 * at the command-start token survive;
 * (4) if the command boundary rollback itself fails, the whole transaction is
 * rolled back instead of releasing locks with partial writes left behind.
 */
public class EleventhRoundSessionNestedSavepointTest extends SqlAssertTestBase {

    public EleventhRoundSessionNestedSavepointTest() {
        addConnectionParameter(ConnectionSetting.IS_SHARED, "false");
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
        File f = File.createTempFile("r11_session_", ".sql");
        Files.write(f.toPath(), content.getBytes(StandardCharsets.UTF_8));
        return f;
    }

    private static String runScriptSql(File f) {
        return "RUNSCRIPT FROM '" + f.getAbsolutePath().replace("'", "''") + "'";
    }

    @Test(timeout = 60000)
    public void nestedRollbackToSavepointThenFailureRollsBackPartialWriteAndLocks()
            throws Exception {
        String t = "R11_NS_RB1";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        Connection c2 = null;
        File script = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,1),(2,2),(3,3),(4,4)");

            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            s1.executeUpdate("UPDATE " + t + " SET v=11 WHERE id=1");
            s1.executeUpdate("SAVEPOINT sp");
            s1.executeUpdate("UPDATE " + t + " SET v=22 WHERE id=2");
            ServerSession sess1 = session(c1);
            assertEquals("prior statement locks: id1, id2", 2, sess1.getLocks().length);

            script = writeScript("ROLLBACK TO SAVEPOINT sp;\n" //
                    + "UPDATE " + t + " SET v=33 WHERE id=3;\n" //
                    + "UPDATE " + t
                    + " SET v = CASE WHEN id=1 THEN 77 ELSE 1/0 END WHERE id IN (1,2);\n");
            try {
                s1.executeUpdate(runScriptSql(script));
                fail("RUNSCRIPT with division by zero must fail");
            } catch (SQLException e) {
                assertEquals(ErrorCode.DIVISION_BY_ZERO_1, e.getErrorCode());
            }

            assertEquals("failed script must release only its own new lock", 2,
                    sess1.getLocks().length);
            assertEquals("prior UPDATE id=1 must remain", 11L,
                    queryLong(s1, "SELECT v FROM " + t + " WHERE id=1"));
            assertEquals("explicit ROLLBACK TO sp must undo id=2", 2L,
                    queryLong(s1, "SELECT v FROM " + t + " WHERE id=2"));
            assertEquals("failed script's UPDATE id=3 must be rolled back", 3L,
                    queryLong(s1, "SELECT v FROM " + t + " WHERE id=3"));
            assertEquals(4L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=4"));
            assertEquals(0L,
                    queryLong(s1, "SELECT COUNT(*) FROM " + t + " WHERE v IN (22,33,77)"));
            assertFalse("no savepoint remains after nested rollback + command rollback",
                    sess1.peekTransaction().hasSavepoints());

            c2 = getConnection();
            Statement s2 = c2.createStatement();
            s2.executeUpdate("SET LOCK_TIMEOUT 300");
            // other connection must see committed values only (no uncommitted dirty read)
            assertEquals(1L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=1"));
            assertEquals(2L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=2"));
            assertEquals(3L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=3"));
            assertEquals(0L,
                    queryLong(s2, "SELECT COUNT(*) FROM " + t + " WHERE v IN (22,33,77)"));
            // row3 lock from failed script was released legitimately after rollback succeeded
            s2.executeUpdate("UPDATE " + t + " SET v=44 WHERE id=3");
            assertTrue("prior statement's row1 lock must still be held",
                    isLockTimeout(s2, "UPDATE " + t + " SET v=99 WHERE id=1"));
            s2.executeUpdate("UPDATE " + t + " SET v=45 WHERE id=4");

            c1.rollback();
            assertEquals(1L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=1"));
            assertEquals(2L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=2"));
            assertEquals(44L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=3"));
            assertEquals(45L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=4"));

            // session remains usable after the failed nested command
            s1.executeUpdate("UPDATE " + t + " SET v=12 WHERE id=2");
            c1.commit();
            assertEquals(12L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=2"));
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            if (script != null)
                script.delete();
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    private static boolean isLockTimeout(Statement st, String sql) throws SQLException {
        try {
            st.executeUpdate(sql);
            return false;
        } catch (SQLException e) {
            assertEquals("expected LOCK_TIMEOUT for: " + sql, ErrorCode.LOCK_TIMEOUT_1,
                    e.getErrorCode());
            return true;
        }
    }

    @Test(timeout = 60000)
    public void multiLevelNestedRollbackThenFailureRollsBackAllCommandWrites()
            throws Exception {
        String t = "R11_NS_RB2";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        Connection c2 = null;
        File script = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,1),(2,2),(3,3),(4,4),(5,5)");

            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            s1.executeUpdate("UPDATE " + t + " SET v=11 WHERE id=1");
            s1.executeUpdate("SAVEPOINT sp");
            s1.executeUpdate("UPDATE " + t + " SET v=22 WHERE id=2");
            ServerSession sess1 = session(c1);
            assertEquals(2, sess1.getLocks().length);

            // First nested rollback truncates the command-start token to log1.
            // The second rollback (to sp2, created inside the script) must not
            // become the failed command's boundary: all writes after log1
            // (including UPDATE id=3 before sp2) must still be rolled back.
            script = writeScript("ROLLBACK TO SAVEPOINT sp;\n" //
                    + "UPDATE " + t + " SET v=33 WHERE id=3;\n" //
                    + "SAVEPOINT sp2;\n" //
                    + "UPDATE " + t + " SET v=44 WHERE id=4;\n" //
                    + "ROLLBACK TO SAVEPOINT sp2;\n" //
                    + "UPDATE " + t + " SET v=55 WHERE id=5;\n" //
                    + "SAVEPOINT sp3;\n" //
                    + "UPDATE " + t + " SET v=44 WHERE id=4;\n" //
                    + "UPDATE " + t
                    + " SET v = CASE WHEN id=4 THEN 66 ELSE 1/0 END WHERE id IN (4,5);\n");
            try {
                s1.executeUpdate(runScriptSql(script));
                fail("RUNSCRIPT with division by zero must fail");
            } catch (SQLException e) {
                assertEquals(ErrorCode.DIVISION_BY_ZERO_1, e.getErrorCode());
            }

            assertEquals("only the two prior statement locks remain", 2,
                    sess1.getLocks().length);
            assertEquals(11L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=1"));
            assertEquals(2L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=2"));
            assertEquals("UPDATE id=3 before inner savepoint must also be rolled back", 3L,
                    queryLong(s1, "SELECT v FROM " + t + " WHERE id=3"));
            assertEquals(4L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=4"));
            assertEquals(5L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=5"));
            assertEquals(0L,
                    queryLong(s1, "SELECT COUNT(*) FROM " + t + " WHERE v IN (22,33,44,55,66)"));
            assertFalse("sp2/sp3 created inside failed script must be removed",
                    sess1.peekTransaction().hasSavepoints());

            c2 = getConnection();
            Statement s2 = c2.createStatement();
            s2.executeUpdate("SET LOCK_TIMEOUT 300");
            s2.executeUpdate("UPDATE " + t + " SET v=34 WHERE id=3");
            s2.executeUpdate("UPDATE " + t + " SET v=35 WHERE id=4");
            s2.executeUpdate("UPDATE " + t + " SET v=36 WHERE id=5");
            assertTrue("row1 lock of prior statement must remain",
                    isLockTimeout(s2, "UPDATE " + t + " SET v=99 WHERE id=1"));
            assertTrue("row2 lock of prior statement must remain",
                    isLockTimeout(s2, "UPDATE " + t + " SET v=99 WHERE id=2"));

            c1.rollback();
            assertEquals(1L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=1"));
            assertEquals(2L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=2"));
            assertEquals(34L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=3"));
            assertEquals(35L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=4"));
            assertEquals(36L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=5"));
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
    public void savepointCreatedInsideFailedCommandWithStartTokenIsRemoved()
            throws Exception {
        String t = "R11_NS_SP_INNER";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        Connection c2 = null;
        File script = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,1),(2,2)");

            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            s1.executeUpdate("UPDATE " + t + " SET v=10 WHERE id=1");
            ServerSession sess1 = session(c1);
            assertEquals(1, sess1.getLocks().length);

            // SAVEPOINT inner_sp has the same token as the RUNSCRIPT command
            // boundary (no undo-log write between command start and SAVEPOINT).
            script = writeScript("SAVEPOINT inner_sp;\n" //
                    + "UPDATE " + t + " SET v=20 WHERE id=2;\n" //
                    + "UPDATE " + t + " SET v=1/0 WHERE id=2;\n");
            try {
                s1.executeUpdate(runScriptSql(script));
                fail("RUNSCRIPT with division by zero must fail");
            } catch (SQLException e) {
                assertEquals(ErrorCode.DIVISION_BY_ZERO_1, e.getErrorCode());
            }

            assertFalse("savepoint created inside failed command must be removed",
                    sess1.peekTransaction().hasSavepoints());
            assertEquals(1, sess1.getLocks().length);
            assertEquals(10L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=1"));
            assertEquals(2L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=2"));
            try {
                s1.executeUpdate("ROLLBACK TO SAVEPOINT inner_sp");
                fail("inner_sp created in failed command must not survive");
            } catch (SQLException e) {
                assertEquals(ErrorCode.SAVEPOINT_IS_INVALID_1, e.getErrorCode());
            }

            // DDL must be allowed again because no active savepoint remains
            s1.executeUpdate("ALTER TABLE " + t + " ADD COLUMN n INT DEFAULT 7");
            assertEquals(7L, queryLong(s1, "SELECT n FROM " + t + " WHERE id=1"));
            assertEquals(7L, queryLong(s1, "SELECT n FROM " + t + " WHERE id=2"));
            c1.commit();

            c2 = getConnection();
            Statement s2 = c2.createStatement();
            assertEquals(10L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=1"));
            assertEquals(7L, queryLong(s2, "SELECT n FROM " + t + " WHERE id=2"));
            assertEquals(1L, queryLong(s2,
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME='" + t
                            + "' AND COLUMN_NAME='N'"));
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
    public void preExistingSavepointAtStartTokenSurvivesFailedCommand() throws Exception {
        String t = "R11_NS_SP_KEEP";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        Connection c2 = null;
        File script = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,1),(2,2),(3,3)");

            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            s1.executeUpdate("UPDATE " + t + " SET v=10 WHERE id=1");
            s1.executeUpdate("SAVEPOINT keep_sp");
            ServerSession sess1 = session(c1);

            script = writeScript("UPDATE " + t + " SET v=20 WHERE id=2;\n" //
                    + "SAVEPOINT inner_sp;\n" //
                    + "UPDATE " + t + " SET v=30 WHERE id=3;\n" //
                    + "UPDATE " + t + " SET v=1/0 WHERE id=3;\n");
            try {
                s1.executeUpdate(runScriptSql(script));
                fail("RUNSCRIPT with division by zero must fail");
            } catch (SQLException e) {
                assertEquals(ErrorCode.DIVISION_BY_ZERO_1, e.getErrorCode());
            }

            assertTrue("pre-existing keep_sp must survive the failed command",
                    sess1.peekTransaction().hasSavepoints());
            assertEquals(10L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=1"));
            assertEquals(2L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=2"));
            assertEquals(3L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=3"));
            assertTrue("only the failed command's own lock was released",
                    sess1.getLocks().length >= 1);

            // DDL is still rejected while keep_sp is active
            try {
                s1.executeUpdate("ALTER TABLE " + t + " ADD COLUMN bad INT");
                fail("DDL must still be rejected while keep_sp is active");
            } catch (SQLException e) {
                assertEquals(ErrorCode.FEATURE_NOT_SUPPORTED_1, e.getErrorCode());
                assertTrue(e.getMessage().toLowerCase().contains("savepoint"));
            }
            assertEquals(0L, queryLong(s1,
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME='" + t
                            + "' AND COLUMN_NAME='BAD'"));

            s1.executeUpdate("ROLLBACK TO SAVEPOINT keep_sp");
            assertFalse(sess1.peekTransaction().hasSavepoints());
            assertEquals(10L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=1"));
            assertEquals(2L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=2"));

            s1.executeUpdate("ALTER TABLE " + t + " ADD COLUMN k INT DEFAULT 5");
            assertEquals(5L, queryLong(s1, "SELECT k FROM " + t + " WHERE id=1"));
            c1.commit();

            c2 = getConnection();
            Statement s2 = c2.createStatement();
            assertEquals(5L, queryLong(s2, "SELECT k FROM " + t + " WHERE id=2"));
            assertEquals(10L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=1"));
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
    public void rollbackOnlyTransactionRejectsCommitUntilRollback() throws Exception {
        String t = "R11_NS_ROLLBACK_ONLY";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,1)");
            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            s1.executeUpdate("UPDATE " + t + " SET v=77 WHERE id=1");
            Transaction tx = session(c1).peekTransaction();
            assertNotNull(tx);
            tx.setRollbackOnly();
            assertTrue(tx.isRollbackOnly());
            try {
                c1.commit();
                fail("commit of a rollback-only transaction must fail");
            } catch (SQLException e) {
                assertEquals(ErrorCode.GENERAL_ERROR_1, e.getErrorCode());
                assertTrue(e.getMessage().contains("rollback-only"));
            }
            // transaction remains open after rejected commit and must be rolled back
            assertNotNull(session(c1).peekTransaction());
            c1.rollback();
            assertNull(session(c1).peekTransaction());
            assertEquals(1L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=1"));
        } finally {
            closeQuietly(c1);
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void failedCommandBoundaryRollbackFallsBackToWholeTransactionRollback()
            throws Exception {
        String t = "R11_NS_FALLBACK";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        Connection c2 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,1),(2,2),(3,3)");
            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            s1.executeUpdate("UPDATE " + t + " SET v=11 WHERE id=1");
            s1.executeUpdate("UPDATE " + t + " SET v=22 WHERE id=2");
            ServerSession sess1 = session(c1);
            assertEquals(2, sess1.getLocks().length);

            // A statement executed during the simulated command adds a third
            // row lock and a partial write.
            s1.executeUpdate("UPDATE " + t + " SET v=33 WHERE id=3");
            assertEquals("new command lock added", 3, sess1.getLocks().length);

            // Force an unresolvable command savepoint token so the command
            // boundary rollback cannot restore only the command's writes. It
            // must roll back the whole transaction (never release the new lock
            // while the partial write survives).
            Transaction tx = sess1.peekTransaction();
            assertNotNull(tx);
            setField(sess1, "currentCommandTransaction", tx);
            setField(sess1, "currentCommandSavepointId", 999999);
            setField(sess1, "currentCommandUndoLogId", tx.getCurrentUndoLogId());
            setField(sess1, "currentCommandSavepointWatermark", 0L);
            setField(sess1, "currentCommandSideEffectSequence", 0L);
            setField(sess1, "currentCommandLockIndex", 2);

            sess1.rollbackCurrentCommand();
            assertEquals("fallback must release all transaction locks", 0,
                    sess1.getLocks().length);
            assertNull("fallback must end the whole transaction",
                    sess1.peekTransaction());

            // all three updates must be gone; session is usable with a fresh txn
            assertEquals(1L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=1"));
            assertEquals(2L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=2"));
            assertEquals(3L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=3"));

            c2 = getConnection();
            Statement s2 = c2.createStatement();
            s2.executeUpdate("SET LOCK_TIMEOUT 300");
            s2.executeUpdate("UPDATE " + t + " SET v=99 WHERE id=1");
            s2.executeUpdate("UPDATE " + t + " SET v=98 WHERE id=3");
            assertEquals(99L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=1"));
            assertEquals(98L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=3"));

            s1.executeUpdate("UPDATE " + t + " SET v=12 WHERE id=2");
            c1.commit();
            assertEquals(12L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=2"));
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    private static void setField(ServerSession session, String name, Object value)
            throws Exception {
        Field f = ServerSession.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(session, value);
    }
}
