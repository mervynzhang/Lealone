/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.common.exceptions.DbException;
import com.lealone.db.ConnectionSetting;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.session.ServerSession;
import com.lealone.sql.PreparedSQLStatement;
import com.lealone.sql.StatementBase;
import com.lealone.sql.StatementList;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Round-11 Phase A DDL guard regressions: every DDL execution entry must
 * reject DDL while the transaction (or a parent transaction) has active
 * savepoints, including PREPARE + EXECUTE, nested EXECUTE chains, RUNSCRIPT
 * EXECUTE, StatementList direct update/query and StatementList yieldable
 * execution on a nested session; normal no-savepoint DDL must still work.
 */
public class EleventhRoundSessionDdlGuardTest extends SqlAssertTestBase {

    public EleventhRoundSessionDdlGuardTest() {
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

    private static File writeScript(String content) throws Exception {
        File f = File.createTempFile("r11_ddl_", ".sql");
        Files.write(f.toPath(), content.getBytes(StandardCharsets.UTF_8));
        return f;
    }

    private static String runScriptSql(File f) {
        return "RUNSCRIPT FROM '" + f.getAbsolutePath().replace("'", "''") + "'";
    }

    private static void assertUnsupportedSavepoint(SQLException e, String expectInSql) {
        assertEquals(ErrorCode.FEATURE_NOT_SUPPORTED_1, e.getErrorCode());
        String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
        assertTrue("error should mention savepoint: " + e.getMessage(),
                msg.contains("savepoint"));
        if (expectInSql != null) {
            assertTrue("error should mention " + expectInSql + ": " + e.getMessage(),
                    e.getMessage().contains(expectInSql));
        }
    }

    private static long columnCount(Statement st, String table, String column)
            throws SQLException {
        return queryLong(st, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME='"
                + table + "' AND COLUMN_NAME='" + column + "'");
    }

    @Test(timeout = 60000)
    public void preparedDdlExecuteRejectedUnderSavepointThenAllowedAfterRollback()
            throws Exception {
        String t = "R11_DG_EXEC";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        Connection c2 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,1),(2,2)");
            c1 = getConnection();
            Statement s1 = c1.createStatement();
            // exact repro shape: PREPARE in autocommit, then switch to a manual
            // transaction and create a savepoint before EXECUTE
            s1.executeUpdate(
                    "PREPARE r11_dg_p AS ALTER TABLE " + t + " ADD COLUMN x INT DEFAULT 5");
            s1.executeUpdate("SET AUTOCOMMIT FALSE");
            s1.executeUpdate("SAVEPOINT sp_exec");
            ServerSession sess1 = session(c1);
            assertTrue(sess1.peekTransaction().hasSavepoints());

            try {
                s1.executeUpdate("EXECUTE r11_dg_p");
                fail("EXECUTE of prepared DDL must be rejected under a savepoint");
            } catch (SQLException e) {
                assertUnsupportedSavepoint(e, null);
            }
            assertEquals("rejected EXECUTE must not add column", 0L,
                    columnCount(s1, t, "X"));
            assertTrue("savepoint must remain active after rejected EXECUTE",
                    sess1.peekTransaction().hasSavepoints());

            // transaction is still usable, rollback to savepoint still works
            s1.executeUpdate("UPDATE " + t + " SET v=12 WHERE id=1");
            assertEquals(12L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=1"));
            s1.executeUpdate("ROLLBACK TO SAVEPOINT sp_exec");
            assertFalse(sess1.peekTransaction().hasSavepoints());
            assertEquals(1L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=1"));

            // without savepoint the prepared DDL executes normally
            s1.executeUpdate("EXECUTE r11_dg_p");
            assertEquals(1L, columnCount(s1, t, "X"));
            assertEquals(5L, queryLong(s1, "SELECT x FROM " + t + " WHERE id=1"));
            s1.executeUpdate("UPDATE " + t + " SET x=8 WHERE id=1");
            c1.commit();

            c2 = getConnection();
            Statement s2 = c2.createStatement();
            assertEquals(8L, queryLong(s2, "SELECT x FROM " + t + " WHERE id=1"));
            assertEquals(5L, queryLong(s2, "SELECT x FROM " + t + " WHERE id=2"));
            assertEquals(1L, columnCount(s2, t, "X"));
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void nestedPreparedDdlExecuteChainRejectedUnderSavepoint() throws Exception {
        String t = "R11_DG_CHAIN";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,1)");
            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            s1.executeUpdate(
                    "PREPARE r11_dg_chain1 AS ALTER TABLE " + t + " ADD COLUMN c INT DEFAULT 3");
            // second level EXECUTE wrapper around a prepared DDL
            s1.executeUpdate("PREPARE r11_dg_chain2 AS EXECUTE r11_dg_chain1");
            s1.executeUpdate("SAVEPOINT sp_chain");
            try {
                s1.executeUpdate("EXECUTE r11_dg_chain2");
                fail("nested EXECUTE chain of prepared DDL must be rejected under savepoint");
            } catch (SQLException e) {
                assertUnsupportedSavepoint(e, null);
            }
            assertEquals(0L, columnCount(s1, t, "C"));
            s1.executeUpdate("ROLLBACK TO SAVEPOINT sp_chain");
            s1.executeUpdate("EXECUTE r11_dg_chain2");
            assertEquals(1L, columnCount(s1, t, "C"));
            assertEquals(3L, queryLong(s1, "SELECT c FROM " + t + " WHERE id=1"));
            c1.commit();
        } finally {
            closeQuietly(c1);
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void runScriptPreparedDdlExecuteRejectedAndScriptDmlRolledBack() throws Exception {
        String t = "R11_DG_SCRIPT";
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
            s1.executeUpdate(
                    "PREPARE r11_dg_p2 AS ALTER TABLE " + t + " ADD COLUMN y INT DEFAULT 7");
            s1.executeUpdate("SAVEPOINT sp_script");
            ServerSession sess1 = session(c1);

            script = writeScript("UPDATE " + t + " SET v=77 WHERE id=1;\n" //
                    + "EXECUTE r11_dg_p2;\n");
            try {
                s1.executeUpdate(runScriptSql(script));
                fail("RUNSCRIPT EXECUTE of prepared DDL must be rejected under savepoint");
            } catch (SQLException e) {
                assertUnsupportedSavepoint(e, null);
            }
            assertEquals("RUNSCRIPT EXECUTE must not add column", 0L,
                    columnCount(s1, t, "Y"));
            assertEquals("RUNSCRIPT DML before rejected DDL must be rolled back", 1L,
                    queryLong(s1, "SELECT v FROM " + t + " WHERE id=1"));
            assertTrue("pre-existing savepoint must remain active",
                    sess1.peekTransaction().hasSavepoints());

            s1.executeUpdate("ROLLBACK TO SAVEPOINT sp_script");
            assertFalse(sess1.peekTransaction().hasSavepoints());
            s1.executeUpdate("EXECUTE r11_dg_p2");
            assertEquals(1L, columnCount(s1, t, "Y"));
            assertEquals(7L, queryLong(s1, "SELECT y FROM " + t + " WHERE id=1"));
            c1.commit();

            c2 = getConnection();
            Statement s2 = c2.createStatement();
            assertEquals(7L, queryLong(s2, "SELECT y FROM " + t + " WHERE id=2"));
            assertEquals(1L, columnCount(s2, t, "Y"));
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
    public void statementListDirectUpdateRejectsDdlUnderSavepoint() throws Exception {
        String t = "R11_DG_LIST";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        Connection c2 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,1),(2,2)");
            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            s1.executeUpdate("SAVEPOINT sp_list");
            ServerSession sess1 = session(c1);

            // remaining statement is DDL: direct StatementList.update must check it
            PreparedSQLStatement ps = sess1.prepareStatement("UPDATE " + t
                    + " SET v=88 WHERE id=1; ALTER TABLE " + t + " ADD COLUMN z INT DEFAULT 3");
            assertTrue("expected StatementList but got " + ps.getClass(),
                    ps instanceof StatementList);
            try {
                ((StatementBase) ps).update();
                fail("direct StatementList.update must reject remaining DDL under savepoint");
            } catch (DbException e) {
                assertEquals(ErrorCode.FEATURE_NOT_SUPPORTED_1, e.getErrorCode());
                assertTrue(e.getMessage().toLowerCase().contains("savepoint"));
            }
            assertEquals(0L, columnCount(s1, t, "Z"));
            s1.executeUpdate("ROLLBACK TO SAVEPOINT sp_list");
            assertEquals(1L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=1"));

            // first statement is DDL: direct StatementList.update must reject it
            s1.executeUpdate("SAVEPOINT sp_list2");
            ps = sess1.prepareStatement("ALTER TABLE " + t
                    + " ADD COLUMN w INT DEFAULT 4; SELECT 1");
            assertTrue(ps instanceof StatementList);
            try {
                ((StatementBase) ps).update();
                fail("direct StatementList.update must reject first DDL under savepoint");
            } catch (DbException e) {
                assertEquals(ErrorCode.FEATURE_NOT_SUPPORTED_1, e.getErrorCode());
                assertTrue(e.getMessage().toLowerCase().contains("savepoint"));
            }
            assertEquals(0L, columnCount(s1, t, "W"));
            s1.executeUpdate("ROLLBACK TO SAVEPOINT sp_list2");

            // StatementList.query direct path must check remaining DDL too
            s1.executeUpdate("SAVEPOINT sp_listq");
            ps = sess1.prepareStatement(
                    "SELECT 1; ALTER TABLE " + t + " ADD COLUMN r INT DEFAULT 1");
            assertTrue(ps instanceof StatementList);
            try {
                ((StatementList) ps).query(0);
                fail("direct StatementList.query must reject remaining DDL under savepoint");
            } catch (DbException e) {
                assertEquals(ErrorCode.FEATURE_NOT_SUPPORTED_1, e.getErrorCode());
                assertTrue(e.getMessage().toLowerCase().contains("savepoint"));
            }
            assertEquals(0L, columnCount(s1, t, "R"));
            s1.executeUpdate("ROLLBACK TO SAVEPOINT sp_listq");

            // without savepoints, direct StatementList update with DDL works
            ps = sess1.prepareStatement("UPDATE " + t
                    + " SET v=33 WHERE id=2; ALTER TABLE " + t + " ADD COLUMN q INT DEFAULT 6");
            assertTrue(ps instanceof StatementList);
            ((StatementBase) ps).update();
            assertEquals(1L, columnCount(s1, t, "Q"));
            assertEquals(33L, queryLong(s1, "SELECT v FROM " + t + " WHERE id=2"));
            c1.commit();

            c2 = getConnection();
            Statement s2 = c2.createStatement();
            assertEquals(6L, queryLong(s2, "SELECT q FROM " + t + " WHERE id=1"));
            assertEquals(33L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=2"));
            assertEquals(1L, columnCount(s2, t, "Q"));
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void parentTransactionSavepointRejectsNestedStatementListDdl() throws Exception {
        String t = "R11_DG_PARENT";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        Connection c2 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,1),(2,2)");
            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            s1.executeUpdate("SAVEPOINT sp_parent");
            ServerSession sess1 = session(c1);

            // Multi-statement SQL runs on a nested session whose parent
            // transaction is the outer transaction holding sp_parent.
            try {
                s1.executeUpdate("SELECT 1; ALTER TABLE " + t + " ADD COLUMN p INT DEFAULT 9");
                fail("nested session StatementList DDL must see parent savepoint");
            } catch (SQLException e) {
                assertUnsupportedSavepoint(e, null);
            }
            assertEquals(0L, columnCount(s1, t, "P"));
            assertTrue(sess1.peekTransaction().hasSavepoints());

            // preceding DML in the failed multi-statement list must roll back too
            try {
                s1.executeUpdate("UPDATE " + t + " SET v=99 WHERE id=1; ALTER TABLE " + t
                        + " ADD COLUMN p2 INT DEFAULT 2");
                fail("nested session StatementList DDL must see parent savepoint");
            } catch (SQLException e) {
                assertUnsupportedSavepoint(e, null);
            }
            assertEquals(0L, columnCount(s1, t, "P2"));
            assertEquals("failed multi-statement list must roll back its preceding DML", 1L,
                    queryLong(s1, "SELECT v FROM " + t + " WHERE id=1"));
            assertEquals(0L, queryLong(s1, "SELECT COUNT(*) FROM " + t + " WHERE v=99"));

            s1.executeUpdate("ROLLBACK TO SAVEPOINT sp_parent");
            assertFalse(sess1.peekTransaction().hasSavepoints());
            s1.executeUpdate(
                    "UPDATE " + t + " SET v=44 WHERE id=2; ALTER TABLE " + t + " ADD COLUMN t2 INT DEFAULT 8");
            assertEquals(1L, columnCount(s1, t, "T2"));
            c1.commit();

            c2 = getConnection();
            Statement s2 = c2.createStatement();
            assertEquals(8L, queryLong(s2, "SELECT t2 FROM " + t + " WHERE id=1"));
            assertEquals(44L, queryLong(s2, "SELECT v FROM " + t + " WHERE id=2"));
            assertEquals(1L, columnCount(s2, t, "T2"));
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
