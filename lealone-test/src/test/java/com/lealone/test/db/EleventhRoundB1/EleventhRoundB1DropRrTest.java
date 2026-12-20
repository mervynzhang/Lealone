/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db.EleventhRoundB1;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Round-11 Phase B1 DROP TABLE/DROP INDEX/TRUNCATE regressions: deferred
 * storage map destruction for RR snapshots, DROP TABLE rollback safety and
 * TRUNCATE conflict detection with uncommitted writers.
 */
public class EleventhRoundB1DropRrTest extends SqlAssertTestBase {

    private int count(String sql) {
        return ((Number) queryObject(sql)).intValue();
    }

    private int intQuery(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getInt(1);
        }
    }

    @Test
    public void rrSnapshotSeesDataAfterDropTable() throws Exception {
        String t = "R11B1_DROP_RR";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
            executeUpdate("CREATE INDEX R11B1_DROP_RR_IDX ON " + t + "(v)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, 10), (2, 20)");
            try (Connection rr = getConnection(); Connection ddl = getConnection();
                    Statement rrStmt = rr.createStatement();
                    Statement ddlStmt = ddl.createStatement()) {
                rr.setAutoCommit(true);
                rrStmt.executeUpdate("SET TRANSACTION_ISOLATION_LEVEL 4");
                rr.setAutoCommit(false);
                assertEquals(2, intQuery(rrStmt, "SELECT COUNT(*) FROM " + t));
                assertEquals(1,
                        intQuery(rrStmt, "SELECT COUNT(*) FROM " + t + " WHERE v = 10"));

                ddl.setAutoCommit(true);
                ddlStmt.executeUpdate("DROP TABLE " + t);
                assertEquals(0, intQuery(ddlStmt,
                        "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME='" + t
                                + "'"));

                // RR snapshot must still see the dropped table's rows/index data.
                assertEquals("RR COUNT must see old rows", 2,
                        intQuery(rrStmt, "SELECT COUNT(*) FROM " + t));
                assertEquals("RR indexed lookup must see old rows", 1,
                        intQuery(rrStmt, "SELECT COUNT(*) FROM " + t + " WHERE v = 20"));
                assertEquals(20, intQuery(rrStmt, "SELECT v FROM " + t + " WHERE id = 2"));

                rr.rollback();
                rr.setAutoCommit(true);
            }
            // After the last RR snapshot ends the table is gone for new sessions.
            executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
            executeUpdate("INSERT INTO " + t + " VALUES(9, 90)");
            assertEquals(1, count("SELECT COUNT(*) FROM " + t));
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void dropTableThenRollbackRestoresDataAndIndexes() throws Exception {
        String t = "R11B1_DROP_RB";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, v int NOT NULL)");
            executeUpdate("CREATE UNIQUE INDEX R11B1_DROP_RB_IDX ON " + t + "(v)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, 10), (2, 20)");
            try (Connection c1 = getConnection(); Statement s1 = c1.createStatement()) {
                c1.setAutoCommit(false);
                s1.executeUpdate("DROP TABLE " + t);
                s1.execute("ROLLBACK");
                c1.setAutoCommit(true);
            }
            assertEquals(2, count("SELECT COUNT(*) FROM " + t));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE v = 10"));
            assertSqlFails("INSERT INTO " + t + " VALUES(3, 10)", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + t + " VALUES(3, 30)");
            assertEquals(3, count("SELECT COUNT(*) FROM " + t));
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void rrSnapshotUsesDroppedIndexData() throws Exception {
        String t = "R11B1_DROPIDX_RR";
        String idx = "R11B1_DROPIDX_RR_IDX";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
            executeUpdate("CREATE INDEX " + idx + " ON " + t + "(v)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, 10), (2, 10), (3, 20)");
            try (Connection rr = getConnection(); Connection ddl = getConnection();
                    Statement rrStmt = rr.createStatement();
                    Statement ddlStmt = ddl.createStatement()) {
                rrStmt.executeUpdate("SET TRANSACTION_ISOLATION_LEVEL 4");
                rr.setAutoCommit(false);
                assertEquals(2, intQuery(rrStmt, "SELECT COUNT(*) FROM " + t + " WHERE v = 10"));
                ddl.setAutoCommit(true);
                ddlStmt.executeUpdate("DROP INDEX " + idx);
                assertEquals(2, intQuery(rrStmt, "SELECT COUNT(*) FROM " + t + " WHERE v = 10"));
                assertEquals(3, intQuery(rrStmt, "SELECT COUNT(*) FROM " + t));
                rr.rollback();
                rr.setAutoCommit(true);
            }
            executeUpdate("DROP TABLE " + t);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void truncateRejectsConcurrentUncommittedWriter() throws Exception {
        String t = "R11B1_TRUNC";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, 10)");
            try (Connection c1 = getConnection(); Connection c2 = getConnection();
                    Statement s1 = c1.createStatement(); Statement s2 = c2.createStatement()) {
                c1.setAutoCommit(false);
                s1.executeUpdate("INSERT INTO " + t + " VALUES(2, 20)");
                boolean rejected = false;
                try {
                    s2.executeUpdate("TRUNCATE TABLE " + t);
                } catch (SQLException expected) {
                    rejected = true;
                }
                assertTrue("TRUNCATE must reject an active uncommitted writer", rejected);
                c1.commit();
                c1.setAutoCommit(true);
                assertEquals("committed row from concurrent transaction must survive", 2,
                        intQuery(s2, "SELECT COUNT(*) FROM " + t));
                // With no active writer TRUNCATE still works.
                s2.executeUpdate("TRUNCATE TABLE " + t);
                assertEquals(0, intQuery(s2, "SELECT COUNT(*) FROM " + t));
            }
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
