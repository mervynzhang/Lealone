/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.TwelfthRoundHash;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-12 Phase B2 H4 regressions: UNIQUE hash index CHANGE TYPE rekey must
 * rebuild each active transaction overlay in ops order (preserving the
 * applyOverlayMutation special cases) instead of overwriting the overlay entry
 * with the last converted op. Covers delete/insert/delete collapse and
 * ADD-before-REMOVE collapse commit, rollback and savepoint rollback.
 */
public class TwelfthRoundHashUniqueRekeyOverlayTest extends TenthRoundDdlTestSupport {

    private int cnt(String sql) {
        return ((Number) queryObject(sql)).intValue();
    }

    private void cleanup(String table) {
        try (Connection c = getConnection(); Statement s = c.createStatement()) {
            s.execute("SET AUTOCOMMIT TRUE");
            s.executeUpdate("DROP TABLE IF EXISTS " + table);
        } catch (Throwable ignore) {
        }
    }

    private String setupTable(String table) {
        executeUpdate("DROP TABLE IF EXISTS " + table);
        executeUpdate("CREATE TABLE " + table + "(id int primary key, s varchar(20) NOT NULL)");
        executeUpdate("CREATE UNIQUE HASH INDEX " + table + "_U ON " + table + "(s)");
        return table;
    }

    @Test
    public void deleteInsertDeleteKeyCollapseCommitKeepsPendingAdd() throws Exception {
        String t = setupTable("R12H_OV_DID");
        try {
            executeUpdate("INSERT INTO " + t + " VALUES(1,'1'),(2,'01')");
            try (Connection c = getConnection(); Statement s = c.createStatement()) {
                c.setAutoCommit(false);
                s.executeUpdate("DELETE FROM " + t + " WHERE id=1");
                s.executeUpdate("INSERT INTO " + t + " VALUES(3,'1')");
                s.executeUpdate("DELETE FROM " + t + " WHERE id=2");
                s.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
                c.commit();
                c.setAutoCommit(true);
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s=1"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE id=3"));
                assertSqlFails("INSERT INTO " + t + " VALUES(4,1)", ErrorCode.DUPLICATE_KEY_1);
            }
        } finally {
            cleanup(t);
        }
    }

    @Test
    public void insertDeleteKeyCollapseCommitKeepsPendingAdd() throws Exception {
        String t = setupTable("R12H_OV_ID");
        try {
            executeUpdate("INSERT INTO " + t + " VALUES(1,'1')");
            try (Connection c = getConnection(); Statement s = c.createStatement()) {
                c.setAutoCommit(false);
                s.executeUpdate("INSERT INTO " + t + " VALUES(2,'001')");
                s.executeUpdate("DELETE FROM " + t + " WHERE id=1");
                s.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
                c.commit();
                c.setAutoCommit(true);
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s=1"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE id=2"));
                assertSqlFails("INSERT INTO " + t + " VALUES(4,1)", ErrorCode.DUPLICATE_KEY_1);
            }
        } finally {
            cleanup(t);
        }
    }

    @Test
    public void addBeforeRemoveCollapseCommitKeepsAddedRow() throws Exception {
        String t = setupTable("R12H_OV_ADDREM");
        try {
            executeUpdate("INSERT INTO " + t + " VALUES(1,'01'),(2,'2')");
            try (Connection c = getConnection(); Statement s = c.createStatement()) {
                c.setAutoCommit(false);
                // ADD '001' then REMOVE '01': both collapse to INT 1 after
                // ALTER, and the REMOVE must not drop the earlier pending ADD.
                s.executeUpdate("INSERT INTO " + t + " VALUES(3,'001')");
                s.executeUpdate("DELETE FROM " + t + " WHERE id=1");
                s.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
                c.commit();
                c.setAutoCommit(true);
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s=1"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE id=3"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s=2"));
                assertEquals(2, cnt("SELECT COUNT(*) FROM " + t));
                assertSqlFails("INSERT INTO " + t + " VALUES(4,1)", ErrorCode.DUPLICATE_KEY_1);
            }
        } finally {
            cleanup(t);
        }
    }

    @Test
    public void deleteInsertDeleteKeyCollapseRollbackRestoresOriginalRowsAndKeys() throws Exception {
        String t = setupTable("R12H_OV_RB");
        try {
            executeUpdate("INSERT INTO " + t + " VALUES(1,'1'),(2,'01'),(3,'3')");
            try (Connection c = getConnection(); Statement s = c.createStatement()) {
                c.setAutoCommit(false);
                s.executeUpdate("DELETE FROM " + t + " WHERE id=1");
                s.executeUpdate("INSERT INTO " + t + " VALUES(4,'1')");
                s.executeUpdate("DELETE FROM " + t + " WHERE id=2");
                s.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
                c.rollback();
                c.setAutoCommit(true);
                assertEquals(3, cnt("SELECT COUNT(*) FROM " + t));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s='1'"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s='01'"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s='3'"));
                assertEquals(0, cnt("SELECT COUNT(*) FROM " + t + " WHERE id=4"));
                assertSqlFails("INSERT INTO " + t + " VALUES(5,'01')",
                        ErrorCode.DUPLICATE_KEY_1);
            }
        } finally {
            cleanup(t);
        }
    }

    @Test
    public void addBeforeRemoveCollapseRollbackRestoresOriginalRowsAndKeys() throws Exception {
        String t = setupTable("R12H_OV_ADDREM_RB");
        try {
            executeUpdate("INSERT INTO " + t + " VALUES(1,'01'),(2,'2')");
            try (Connection c = getConnection(); Statement s = c.createStatement()) {
                c.setAutoCommit(false);
                s.executeUpdate("INSERT INTO " + t + " VALUES(3,'001')");
                s.executeUpdate("DELETE FROM " + t + " WHERE id=1");
                s.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
                c.rollback();
                c.setAutoCommit(true);
                assertEquals(2, cnt("SELECT COUNT(*) FROM " + t));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s='01'"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s='2'"));
                assertEquals(0, cnt("SELECT COUNT(*) FROM " + t + " WHERE id=3"));
                assertSqlFails("INSERT INTO " + t + " VALUES(4,'01')",
                        ErrorCode.DUPLICATE_KEY_1);
                executeUpdate("INSERT INTO " + t + " VALUES(5,'001')");
            }
        } finally {
            cleanup(t);
        }
    }

    @Test
    public void savepointRollbackAfterRekeyRebuildsCollapsedOverlay() throws Exception {
        String t = setupTable("R12H_OV_SAVEPOINT");
        try {
            executeUpdate("INSERT INTO " + t + " VALUES(1,'1'),(2,'2')");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            try (Connection c = getConnection(); Statement s = c.createStatement()) {
                c.setAutoCommit(false);
                s.executeUpdate("SAVEPOINT sp");
                s.executeUpdate("DELETE FROM " + t + " WHERE id=1");
                s.executeUpdate("INSERT INTO " + t + " VALUES(3,1)");
                s.executeUpdate("DELETE FROM " + t + " WHERE id=2");
                s.executeUpdate("INSERT INTO " + t + " VALUES(4,2)");
                // Inside the transaction the collapsed overlay must reflect the
                // newest ADD for each key while the SP is active.
                try (ResultSet r = s.executeQuery("SELECT id FROM " + t + " WHERE s=1")) {
                    assertTrue(r.next());
                    assertEquals(3, r.getInt(1));
                    assertFalse(r.next());
                }
                s.execute("ROLLBACK TO SAVEPOINT sp");
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s=1"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE id=1"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s=2"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE id=2"));
                assertEquals(0, cnt("SELECT COUNT(*) FROM " + t + " WHERE id=3"));
                assertEquals(0, cnt("SELECT COUNT(*) FROM " + t + " WHERE id=4"));
                c.commit();
                c.setAutoCommit(true);
                assertEquals(2, cnt("SELECT COUNT(*) FROM " + t));
                assertSqlFails("INSERT INTO " + t + " VALUES(5,1)",
                        ErrorCode.DUPLICATE_KEY_1);
            }
        } finally {
            cleanup(t);
        }
    }
}
