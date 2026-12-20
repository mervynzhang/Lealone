/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.ThirteenthRoundB1;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-13 Phase B1 High regressions: DROP CONSTRAINT must gate other
 * sessions' DML until the dropping transaction commits or rolls back.
 * Otherwise the uncommitted drop immediately removes the shared constraint
 * list, lets another session insert a violating row, and after rollback the
 * constraint is restored while the violating row remains.
 */
public class ThirteenthRoundB1ConstraintGateTest extends TenthRoundDdlTestSupport {

    private static int queryInt(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getInt(1);
        }
    }

    private static SQLException expectSqlFailure(Statement s, String sql) {
        try {
            s.executeUpdate(sql);
            fail("expected SQL failure for: " + sql);
            return null;
        } catch (SQLException e) {
            return e;
        }
    }

    @Test
    public void dropCheckConstraintGatesOtherSessionDmlUntilRollback() throws Exception {
        final String t = "R13B1_CK_GATE";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t
                + "(id int primary key, a int, CONSTRAINT ck_a CHECK (a > 0))");
        executeUpdate("INSERT INTO " + t + " VALUES(1,1)");
        try (Connection c1 = getConnection(); Connection c2 = getConnection();
                Statement s1 = c1.createStatement(); Statement s2 = c2.createStatement()) {
            c1.setAutoCommit(false);
            c2.setAutoCommit(false);
            s2.executeUpdate("SET LOCK_TIMEOUT 250");
            s1.executeUpdate("ALTER TABLE " + t + " DROP CONSTRAINT ck_a");
            // Another session must be blocked from inserting a row that
            // violates the still-uncommitted drop.
            SQLException blocked = expectSqlFailure(s2,
                    "INSERT INTO " + t + " VALUES(2,-5)");
            assertTrue("expected lock timeout while DROP CONSTRAINT is uncommitted, got "
                    + blocked, blocked.getErrorCode() == com.lealone.db.api.ErrorCode.LOCK_TIMEOUT_1);
            assertEquals(1, queryInt(s2, "SELECT COUNT(*) FROM " + t));
            c1.rollback();
            c1.setAutoCommit(true);
            // Constraint restored AND no violating row survived.
            SQLException violation = expectSqlFailure(s2,
                    "INSERT INTO " + t + " VALUES(2,-5)");
            assertTrue("expected CHECK violation after rollback, got " + violation,
                    violation.getErrorCode() == com.lealone.db.api.ErrorCode.CHECK_CONSTRAINT_VIOLATED_1);
            assertEquals(1, queryInt(s2, "SELECT COUNT(*) FROM " + t));
            s2.executeUpdate("INSERT INTO " + t + " VALUES(2,5)");
            c2.commit();
            assertEquals(2, queryInt(s2, "SELECT COUNT(*) FROM " + t));
            // Commit path: after the drop commits, violating inserts are allowed
            // and the drop gate is cleared.
            c1.setAutoCommit(false);
            s1.executeUpdate("ALTER TABLE " + t + " DROP CONSTRAINT ck_a");
            c1.commit();
            c1.setAutoCommit(true);
            s2.executeUpdate("INSERT INTO " + t + " VALUES(3,-9)");
            c2.commit();
            assertEquals(3, queryInt(s2, "SELECT COUNT(*) FROM " + t));
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void dropForeignKeyConstraintGatesBothTablesUntilRollback() throws Exception {
        final String parent = "R13B1_FK_PARENT";
        final String child = "R13B1_FK_CHILD";
        executeUpdate("DROP TABLE IF EXISTS " + child);
        executeUpdate("DROP TABLE IF EXISTS " + parent);
        executeUpdate("CREATE TABLE " + parent + "(id int primary key)");
        executeUpdate("CREATE TABLE " + child + "(id int primary key, pid int, "
                + "CONSTRAINT fk_child FOREIGN KEY(pid) REFERENCES " + parent + "(id))");
        executeUpdate("INSERT INTO " + parent + " VALUES(1)");
        executeUpdate("INSERT INTO " + child + " VALUES(1,1)");
        try (Connection c1 = getConnection(); Connection c2 = getConnection();
                Statement s1 = c1.createStatement(); Statement s2 = c2.createStatement()) {
            c1.setAutoCommit(false);
            c2.setAutoCommit(false);
            s2.executeUpdate("SET LOCK_TIMEOUT 250");
            s1.executeUpdate("ALTER TABLE " + child + " DROP CONSTRAINT fk_child");
            SQLException blocked = expectSqlFailure(s2,
                    "INSERT INTO " + child + " VALUES(2,999)");
            assertTrue("expected lock timeout while FK DROP CONSTRAINT is uncommitted, got "
                    + blocked, blocked.getErrorCode() == com.lealone.db.api.ErrorCode.LOCK_TIMEOUT_1);
            // DML on the referenced (parent) table is gated too.
            SQLException parentBlocked = expectSqlFailure(s2,
                    "INSERT INTO " + parent + " VALUES(2)");
            assertTrue("expected parent table DML to be gated, got " + parentBlocked,
                    parentBlocked.getErrorCode() == com.lealone.db.api.ErrorCode.LOCK_TIMEOUT_1);
            // The FK drop also detaches its constraint-owned index inside the
            // uncommitted DDL transaction, so the dropping session itself can
            // still read; other sessions' writes were blocked above.
            assertEquals(1, queryInt(s1, "SELECT COUNT(*) FROM " + child));
            c1.rollback();
            c1.setAutoCommit(true);
            SQLException violation = expectSqlFailure(s2,
                    "INSERT INTO " + child + " VALUES(2,999)");
            assertTrue("expected FK violation after rollback, got " + violation,
                    violation.getErrorCode() == com.lealone.db.api.ErrorCode.REFERENTIAL_INTEGRITY_VIOLATED_CHILD_EXISTS_1
                            || violation.getErrorCode() == com.lealone.db.api.ErrorCode.REFERENTIAL_INTEGRITY_VIOLATED_PARENT_MISSING_1);
            assertEquals(1, queryInt(s2, "SELECT COUNT(*) FROM " + child));
            s2.executeUpdate("INSERT INTO " + child + " VALUES(2,1)");
            c2.commit();
            assertEquals(2, queryInt(s2, "SELECT COUNT(*) FROM " + child));
            // Commit path: gate cleared, violating row can be inserted.
            c1.setAutoCommit(false);
            s1.executeUpdate("ALTER TABLE " + child + " DROP CONSTRAINT fk_child");
            c1.commit();
            c1.setAutoCommit(true);
            s2.executeUpdate("INSERT INTO " + child + " VALUES(3,999)");
            c2.commit();
            assertEquals(3, queryInt(s2, "SELECT COUNT(*) FROM " + child));
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            try {
                executeUpdate("DROP TABLE IF EXISTS " + child);
                executeUpdate("DROP TABLE IF EXISTS " + parent);
            } catch (RuntimeException cleanupError) {
                System.err.println("cleanup failed: " + cleanupError);
            }
        }
    }
}
