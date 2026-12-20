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
import com.lealone.db.ConnectionSetting;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.session.ServerSession;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Round-12 Phase A DDL guard regressions: PREPARE and DEALLOCATE do not
 * execute DDL themselves and must not be rejected as DDL while a savepoint is
 * active; EXECUTE of a prepared DDL statement must still be rejected under a
 * savepoint (dynamic ExecuteProcedure.isDDL check).
 */
public class TwelfthRoundSessionDdlGuardTest extends SqlAssertTestBase {

    public TwelfthRoundSessionDdlGuardTest() {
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

    private static void assertUnsupportedSavepoint(SQLException e) {
        assertEquals(ErrorCode.FEATURE_NOT_SUPPORTED_1, e.getErrorCode());
        String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
        assertTrue("error should mention savepoint: " + e.getMessage(), msg.contains("savepoint"));
    }

    @Test(timeout = 60000)
    public void prepareAndDeallocateAllowedUnderSavepointWhileExecuteDdlRejected() throws Exception {
        String t = "R12_DG_T";
        String created = "R12_DG_NEW";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("DROP TABLE IF EXISTS " + created);
        Connection c1 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, 1)");
            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            ServerSession sess = session(c1);
            s1.executeUpdate("SAVEPOINT sp_prep");

            // PREPARE SELECT and DEALLOCATE must work while a savepoint is active.
            s1.executeUpdate("PREPARE r12_dg_select AS SELECT 1");
            try (ResultSet rs = s1.executeQuery("EXECUTE r12_dg_select")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
            }
            s1.executeUpdate("DEALLOCATE r12_dg_select");

            // Preparing DDL only parses/caches the statement; actual execution must
            // still be rejected by ExecuteProcedure.isDDL under the active savepoint.
            s1.executeUpdate("PREPARE r12_dg_ddl AS CREATE TABLE " + created + "(id INT)");
            try {
                s1.executeUpdate("EXECUTE r12_dg_ddl");
                fail("EXECUTE of prepared DDL must be rejected under a savepoint");
            } catch (SQLException e) {
                assertUnsupportedSavepoint(e);
            }
            assertEquals(0L, queryLong(s1,
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME='"
                            + created + "'"));
            s1.executeUpdate("DEALLOCATE r12_dg_ddl");

            s1.executeUpdate("ROLLBACK TO SAVEPOINT sp_prep");
            assertFalse("savepoint must be removed by rollback to savepoint",
                    sess.peekTransaction().hasSavepoints());

            // Without an active savepoint, the prepared DDL executes normally.
            s1.executeUpdate("PREPARE r12_dg_ddl2 AS CREATE TABLE " + created + "(id INT)");
            s1.executeUpdate("EXECUTE r12_dg_ddl2");
            s1.executeUpdate("DEALLOCATE r12_dg_ddl2");
            assertEquals(1L, queryLong(s1,
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME='"
                            + created + "'"));
            s1.executeUpdate("COMMIT");
            c1.setAutoCommit(true);
        } finally {
            closeQuietly(c1);
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + created);
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void multiStatementListPrepareDeallocateAllowedUnderSavepoint() throws Exception {
        String t = "R12_DG_ML_T";
        resetBaseTransaction();
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id INT PRIMARY KEY, v INT)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, 1)");
            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            ServerSession sess = session(c1);
            s1.executeUpdate("SAVEPOINT sp_ml");
            // StatementList checks each statement's isDDL; PREPARE/DEALLOCATE are not DDL.
            s1.executeUpdate("PREPARE r12_dg_ml AS SELECT 1; EXECUTE r12_dg_ml; DEALLOCATE r12_dg_ml");
            assertTrue("savepoint must remain active", sess.peekTransaction().hasSavepoints());
            s1.executeUpdate("ROLLBACK TO SAVEPOINT sp_ml");
            assertFalse(sess.peekTransaction().hasSavepoints());
            assertEquals(1L, queryLong(s1, "SELECT COUNT(*) FROM " + t));
            c1.setAutoCommit(true);
        } finally {
            closeQuietly(c1);
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
