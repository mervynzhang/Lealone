/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.TwelfthRoundB1;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.db.row.Row;
import com.lealone.db.table.Table;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-12 Phase B1 CHANGE TYPE rollback/rekey regressions: locked rows are
 * never skipped while restoring a layout, standard secondary index rekey never
 * hangs on another active transaction's uncommitted key, the empty-table fast
 * path does not skip standard index rekey, and chained change-type inference
 * validates replay feasibility/stability.
 */
public class TwelfthRoundB1ChangeTypeRollbackTest extends TenthRoundDdlTestSupport {

    private static int queryInt(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getInt(1);
        }
    }

    @Test
    public void rollbackChangeTypeWithOtherUncommittedWriterFailsAtomically() throws Exception {
        final String t = "R12B1_CT_ROLLBACK_LOCK";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(20))");
        executeUpdate("CREATE INDEX R12B1_CT_ROLLBACK_LOCK_IDX ON " + t + "(s)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,'1'),(2,'2')");
        boolean unavailable = false;
        try (Connection c1 = getConnection(); Connection c2 = getConnection();
                Statement s1 = c1.createStatement(); Statement s2 = c2.createStatement()) {
            c1.setAutoCommit(false);
            s1.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            c2.setAutoCommit(false);
            s2.executeUpdate("UPDATE " + t + " SET s='2' WHERE id=1");
            try {
                s1.execute("ROLLBACK");
            } catch (SQLException expected) {
                unavailable = true;
            }
            assertTrue("ROLLBACK with another active writer must not silently restore a partial layout",
                    unavailable);
            try (ResultSet r = s1.executeQuery("SELECT s FROM " + t)) {
                r.next();
                fail("table must be unavailable after failed layout rollback");
            } catch (SQLException expected) {
                // layout unavailable
            }
            c2.rollback();
            c2.setAutoCommit(true);
        } finally {
            try (Connection c = getConnection(); Statement s = c.createStatement()) {
                s.executeUpdate("SET AUTOCOMMIT TRUE");
                s.executeUpdate("DROP TABLE IF EXISTS " + t);
            } catch (Throwable ignore) {
            }
        }
    }

    @Test
    public void rollbackChangeTypeWaitsForConcurrentWriterCommitThenRestoresIndex() throws Exception {
        final String t = "R12B1_CT_ROLLBACK_WAIT";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(20))");
        executeUpdate("CREATE UNIQUE INDEX R12B1_CT_ROLLBACK_WAIT_IDX ON " + t + "(s)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,'1'),(2,'2')");
        try (Connection c1 = getConnection(); Connection c2 = getConnection();
                Statement s1 = c1.createStatement(); Statement s2 = c2.createStatement()) {
            c1.setAutoCommit(false);
            s1.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            c2.setAutoCommit(false);
            s2.executeUpdate("UPDATE " + t + " SET s=3 WHERE id=1");
            Thread committer = new Thread(() -> {
                try {
                    Thread.sleep(150);
                    c2.commit();
                    c2.setAutoCommit(true);
                } catch (Throwable e) {
                }
            }, "r12b1-ct-committer");
            committer.setDaemon(true);
            committer.start();
            s1.execute("ROLLBACK");
            committer.join(5000);
            c1.setAutoCommit(true);
            assertEquals(2, queryInt(s1, "SELECT COUNT(*) FROM " + t));
            assertEquals(1, queryInt(s1, "SELECT COUNT(*) FROM " + t + " WHERE s='3'"));
            assertEquals(1, queryInt(s1, "SELECT COUNT(*) FROM " + t + " WHERE s='2'"));
            Table table = table(t);
            List<Row> rows = rowsWithoutAlter(table);
            assertEquals(2, rows.size());
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void standardIndexChangeTypeWithActiveUncommittedKeyFailsWithRealError() throws Exception {
        final String t = "R12B1_CT_STD_LOCK";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(20))");
        // nullable unique -> degrades to StandardSecondaryIndex
        executeUpdate("CREATE UNIQUE HASH INDEX R12B1_CT_STD_LOCK_IDX ON " + t + "(s)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,'1'),(2,'2')");
        try (Connection c1 = getConnection(); Connection c2 = getConnection();
                Statement s1 = c1.createStatement(); Statement s2 = c2.createStatement()) {
            c2.setAutoCommit(false);
            s2.executeUpdate("UPDATE " + t + " SET s='9' WHERE id=1");
            boolean failed = false;
            long start = System.currentTimeMillis();
            try {
                s1.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            } catch (SQLException expected) {
                failed = true;
            }
            long cost = System.currentTimeMillis() - start;
            assertTrue("change type with another active standard index key must fail cleanly, cost="
                    + cost, failed);
            assertTrue("change type must not hang, cost=" + cost, cost < 10000);
            // DDL failure must leave the table usable and rollbackable, and
            // DROP TABLE must not hit a leaked layout lock.
            assertEquals(2, queryInt(s1, "SELECT COUNT(*) FROM " + t));
            assertEquals(1, queryInt(s1, "SELECT COUNT(*) FROM " + t + " WHERE s='1'"));
            c2.rollback();
            c2.setAutoCommit(true);
            s1.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            assertEquals(1, queryInt(s1, "SELECT COUNT(*) FROM " + t + " WHERE s=2"));
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void emptyTableStandardIndexRekeyHandlesActiveInsertOrRejectsCleanly() throws Exception {
        final String t = "R12B1_CT_STD_EMPTY";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(20))");
        executeUpdate("CREATE UNIQUE HASH INDEX R12B1_CT_STD_EMPTY_IDX ON " + t + "(s)");
        try (Connection c1 = getConnection(); Connection c2 = getConnection();
                Statement s1 = c1.createStatement(); Statement s2 = c2.createStatement()) {
            c2.setAutoCommit(false);
            s2.executeUpdate("INSERT INTO " + t + " VALUES(1,'1')");
            s2.executeUpdate("INSERT INTO " + t + " VALUES(2,'2')");
            s2.executeUpdate("INSERT INTO " + t + " VALUES(3,'10')");
            boolean rejected = false;
            try {
                s1.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            } catch (SQLException expected) {
                rejected = true;
            }
            if (rejected) {
                // Rejection is allowed, but it must be clean and retryable.
                c2.rollback();
                c2.setAutoCommit(true);
                s1.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
                s1.executeUpdate("INSERT INTO " + t + " VALUES(1,2)");
                s1.executeUpdate("INSERT INTO " + t + " VALUES(2,10)");
            } else {
                // If accepted, active entries must be rekeyed/overlay-safe and
                // later become queryable under the new comparator.
                c2.commit();
                c2.setAutoCommit(true);
            }
            assertEquals(1, queryInt(s1, "SELECT COUNT(*) FROM " + t + " WHERE s=2"));
            assertEquals(1, queryInt(s1, "SELECT COUNT(*) FROM " + t + " WHERE s=10"));
            assertSqlFails("INSERT INTO " + t + " VALUES(4,2)", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void standardIndexChangeTypeReordersCrossComparatorKeys() throws Exception {
        final String t = "R12B1_CT_STD_ORDER";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(20))");
        executeUpdate("CREATE INDEX R12B1_CT_STD_ORDER_IDX ON " + t + "(s)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,'1'),(2,'2'),(3,'10')");
        executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
        assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE s=2"));
        assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE s=10"));
        executeUpdate("INSERT INTO " + t + " VALUES(4,3)");
        assertEquals(4, count("SELECT COUNT(*) FROM " + t));
        assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE s=2"));
        assertEquals(2, count("SELECT COUNT(*) FROM " + t + " WHERE s >= 2 AND s < 10"));
    }

    @Test
    public void chainedChangeTypeEvidencePreservedAndAmbiguityReported() throws Exception {
        final String t = "R12B1_CT_CHAIN_EVID";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(20))");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s VARCHAR(20)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'abc'),(2,'01')");
            assertEquals("abc", queryObject("SELECT s FROM " + t + " WHERE id=1"));
            assertEquals("01", queryObject("SELECT s FROM " + t + " WHERE id=2"));
            Table table = table(t);
            List<Row> rows = rowsWithoutAlter(table);
            resetLayoutEvidence(table, rows);
            // 'abc' can only be at the final VARCHAR layout: replaying it
            // through INT throws, so the low candidate is excluded.
            assertEquals("abc", queryObject("SELECT s FROM " + t + " WHERE id=1"));
            // '01' is replayable from both ends with different values ('1' vs
            // '01'); it must not silently become '1'.
            try {
                Object v = queryObject("SELECT s FROM " + t + " WHERE id=2");
                assertEquals("must not silently rewrite ambiguous value", "01", v);
            } catch (RuntimeException expected) {
                // reporting ambiguity is also acceptable
            }
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
