/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.EleventhRoundHash;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-11 Phase B2 D1 regressions: hash index transaction overlays and CHANGE
 * TYPE rekeying/rollback must stay consistent for lazy row conversion, new key
 * types, explicit transactions, savepoints and concurrent active transactions.
 */
public class EleventhRoundHashD1Test extends TenthRoundDdlTestSupport {

    private static long queryLong(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            if (!r.next()) {
                throw new SQLException("no row: " + sql);
            }
            return r.getLong(1);
        }
    }

    private static String queryString(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            if (!r.next()) {
                throw new SQLException("no row: " + sql);
            }
            Object o = r.getObject(1);
            return o == null ? null : String.valueOf(o);
        }
    }

    @Test
    public void d1FailedInsertLeavesConvertedRowAndIndexConsistent() throws Exception {
        String t = "R11B2_D1_R4";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(10) NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_d1_r4_u ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'01')");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            try (Connection c2 = getConnection(); Statement s2 = c2.createStatement()) {
                c2.setAutoCommit(false);
                try {
                    s2.executeUpdate("INSERT INTO " + t + " VALUES(2,1)");
                    fail("duplicate new-type key must be rejected");
                } catch (SQLException e) {
                    assertEquals(ErrorCode.DUPLICATE_KEY_1, e.getErrorCode());
                }
                // The failed insert must not expose row 2 nor lose row 1.
                assertQueryEquals(1, "SELECT COUNT(*) FROM " + t);
                assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=1");
                assertQueryEquals(1, "SELECT id FROM " + t + " WHERE s=1");
                c2.rollback();
                c2.setAutoCommit(true);
            }
            assertSqlFails("INSERT INTO " + t + " VALUES(3,1)", ErrorCode.DUPLICATE_KEY_1);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=1");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void d1LazyConversionSelectRollbackKeepsIndexAndRowsConsistent() throws Exception {
        String u = "R11B2_D1_LAZY_U";
        String n = "R11B2_D1_LAZY_N";
        executeUpdate("DROP TABLE IF EXISTS " + u);
        executeUpdate("DROP TABLE IF EXISTS " + n);
        try {
            executeUpdate("CREATE TABLE " + u + "(id int primary key, s varchar(20) NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_d1_lazy_u ON " + u + "(s)");
            executeUpdate("INSERT INTO " + u + " VALUES(1,'01'),(2,'02'),(3,'03')");
            executeUpdate("ALTER TABLE " + u + " ALTER COLUMN s INT");
            executeUpdate("SET AUTOCOMMIT FALSE");
            // SELECT forces lazy physical conversion inside an explicit tx.
            assertQueryEquals(3, "SELECT COUNT(*) FROM " + u);
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + u + " WHERE s=1");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + u + " WHERE s=2");
            assertQueryEquals(3, "SELECT COUNT(*) FROM " + u);
            assertSqlFails("INSERT INTO " + u + " VALUES(4,1)", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + u + " VALUES(4,4)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + u + " WHERE s=4");

            executeUpdate("CREATE TABLE " + n + "(id int primary key, s varchar(20))");
            executeUpdate("CREATE HASH INDEX r11b2_d1_lazy_n ON " + n + "(s)");
            executeUpdate("INSERT INTO " + n + " VALUES(1,'01'),(2,'02'),(3,'03')");
            executeUpdate("ALTER TABLE " + n + " ALTER COLUMN s INT");
            executeUpdate("SET AUTOCOMMIT FALSE");
            try (Statement s = conn.createStatement()) {
                // Failing SELECT mid-way still must roll back cleanly without
                // losing non-unique index entries.
                try {
                    s.executeQuery("SELECT 1/(id-2) FROM " + n).close();
                } catch (SQLException ignore) {
                }
            }
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + n + " WHERE s=1");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + n + " WHERE s=2");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + n + " WHERE s=1");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + n + " WHERE s=2");
            assertQueryEquals(3, "SELECT COUNT(*) FROM " + n);
            executeUpdate("INSERT INTO " + n + " VALUES(4,4)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + n + " WHERE s=4");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + u);
            executeUpdate("DROP TABLE IF EXISTS " + n);
        }
    }

    @Test
    public void changeTypeNewTypeValuesUniqueAndNonUniqueHash() {
        String t = "R11B2_D1_NEWTYPE";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t
                    + "(id int primary key, n int NOT NULL, s varchar(20), d decimal(10,2))");
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_d1_new_u ON " + t + "(n)");
            executeUpdate("CREATE HASH INDEX r11b2_d1_new_s ON " + t + "(s)");
            executeUpdate("CREATE HASH INDEX r11b2_d1_new_d ON " + t + "(d)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,1,'1',1.50)");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN n VARCHAR(20)");
            executeUpdate("INSERT INTO " + t + " VALUES(2,'abc','a','2.50')");
            executeUpdate("INSERT INTO " + t + " VALUES(3,'01','01','2.5')");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE n='01'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE n='1'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE n='abc'");
            assertSqlFails("INSERT INTO " + t + " VALUES(4,'1','z',3.0)",
                    ErrorCode.DUPLICATE_KEY_1);
            // Non-unique key semantics after type change and new values.
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='1'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='01'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='a'");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE d=2.5");

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("SAVEPOINT sp");
            executeUpdate("UPDATE " + t + " SET n='x' WHERE id=1");
            executeUpdate("DELETE FROM " + t + " WHERE id=2");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE n='x'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE n='1'");
            executeUpdate("ROLLBACK TO SAVEPOINT sp");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE n='1'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE n='abc'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE n='x'");
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void changeTypeMultiPageHashUniqueAndNonUnique() {
        String t = "R11B2_D1_PAGE";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(20) NOT NULL) "
                    + "PARAMETERS(page_size='4k')");
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_d1_page_u ON " + t + "(s)");
            StringBuilder sql = new StringBuilder("INSERT INTO " + t + " VALUES");
            for (int i = 0; i < 500; i++) {
                if (i > 0) {
                    sql.append(',');
                }
                sql.append('(').append(i).append(",'").append(1000 + i).append("')");
            }
            executeUpdate(sql.toString());
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            assertQueryEquals(500, "SELECT COUNT(*) FROM " + t);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=1234");
            assertSqlFails("INSERT INTO " + t + " VALUES(999,1000)", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + t + " VALUES(999,2000)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=2000");
            executeUpdate("SET AUTOCOMMIT FALSE");
            assertQueryEquals(501, "SELECT COUNT(*) FROM " + t + " WHERE s>=0");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=2000");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void rekeyPreservesConcurrentActiveTransactionOverlayAndCommitRollback() throws Exception {
        String t = "R11B2_D1_CONC";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(20) NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_d1_conc_u ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'1'),(2,'2'),(3,'3')");
            try (Connection c2 = getConnection(); Statement s2 = c2.createStatement()) {
                c2.setAutoCommit(false);
                s2.executeUpdate("UPDATE " + t + " SET s='9' WHERE id=1");
                s2.executeUpdate("INSERT INTO " + t + " VALUES(4,'4')");
                s2.executeUpdate("DELETE FROM " + t + " WHERE id=2");
                // ALTER in another session while T2 has active hash overlay +
                // reservations on old-type keys.
                executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
                // T2 sees its own transformed overlay.
                assertEquals(1, queryLong(s2, "SELECT COUNT(*) FROM " + t + " WHERE s=9"));
                assertEquals(0, queryLong(s2, "SELECT COUNT(*) FROM " + t + " WHERE s=1"));
                assertEquals(0, queryLong(s2, "SELECT COUNT(*) FROM " + t + " WHERE s=2"));
                assertEquals(1, queryLong(s2, "SELECT COUNT(*) FROM " + t + " WHERE s=4"));
                // Other sessions see the committed snapshot, not T2's overlay.
                try (Connection c3 = getConnection(); Statement s3 = c3.createStatement()) {
                    assertEquals(1, queryLong(s3, "SELECT COUNT(*) FROM " + t + " WHERE s=1"));
                    assertEquals(1, queryLong(s3, "SELECT COUNT(*) FROM " + t + " WHERE s=2"));
                    assertEquals(0, queryLong(s3, "SELECT COUNT(*) FROM " + t + " WHERE s=9"));
                    assertEquals(0, queryLong(s3, "SELECT COUNT(*) FROM " + t + " WHERE s=4"));
                }
                // Savepoint rollback still undoes the transformed hash mutations.
                s2.executeUpdate("SAVEPOINT sp");
                s2.executeUpdate("UPDATE " + t + " SET s=7 WHERE id=3");
                assertEquals(1, queryLong(s2, "SELECT COUNT(*) FROM " + t + " WHERE s=7"));
                s2.executeUpdate("ROLLBACK TO SAVEPOINT sp");
                assertEquals(0, queryLong(s2, "SELECT COUNT(*) FROM " + t + " WHERE s=7"));
                assertEquals(1, queryLong(s2, "SELECT COUNT(*) FROM " + t + " WHERE s=3"));
                c2.commit();
                c2.setAutoCommit(true);
            }
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=9");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE s=1");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE s=2");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=3");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=4");
            assertQueryEquals(3, "SELECT COUNT(*) FROM " + t);

            // Rollback path for a concurrent active transaction.
            executeUpdate("DELETE FROM " + t + " WHERE id=4");
            try (Connection c2 = getConnection(); Statement s2 = c2.createStatement()) {
                c2.setAutoCommit(false);
                s2.executeUpdate("UPDATE " + t + " SET s=8 WHERE id=1");
                executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s VARCHAR(20)");
                assertEquals(1, queryLong(s2, "SELECT COUNT(*) FROM " + t + " WHERE s='8'"));
                assertEquals(0, queryLong(s2, "SELECT COUNT(*) FROM " + t + " WHERE s='9'"));
                c2.rollback();
                c2.setAutoCommit(true);
            }
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='9'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE s='8'");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void rekeyConcurrentUncommittedDuplicateKeyNotSilentlyOverwritten() throws Exception {
        String t = "R11B2_D1_CONC_DUP";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(20) NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_d1_cdup_u ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'01')");
            try (Connection c2 = getConnection(); Statement s2 = c2.createStatement()) {
                c2.setAutoCommit(false);
                s2.executeUpdate("INSERT INTO " + t + " VALUES(2,'1')");
                // Row 2 is uncommitted; ALTER only sees committed row 1.
                executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
                assertEquals(1, queryLong(s2, "SELECT COUNT(*) FROM " + t + " WHERE s=1"));
                try {
                    c2.commit();
                    fail("commit of colliding converted key must fail");
                } catch (SQLException e) {
                    assertEquals(ErrorCode.DUPLICATE_KEY_1, e.getErrorCode());
                    c2.rollback();
                }
                c2.setAutoCommit(true);
            }
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t);
            assertQueryEquals(1, "SELECT id FROM " + t + " WHERE s=1");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=1");
            executeUpdate("INSERT INTO " + t + " VALUES(3,2)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=2");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void explicitTxnHashDeleteResolvingChangeTypeCollisionAndRollback() {
        String t = "R11B2_D1_DEL_COLLIDE";
        String r = "R11B2_D1_DEL_COLLIDE_RB";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("DROP TABLE IF EXISTS " + r);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(10) NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_d1_dc_u ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'1'),(2,'01')");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("DELETE FROM " + t + " WHERE id=2");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=1");
            assertQueryEquals(1, "SELECT id FROM " + t + " WHERE s=1");
            executeUpdate("DELETE FROM " + t + " WHERE id=1");
            executeUpdate("INSERT INTO " + t + " VALUES(3,1)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=1");
            assertQueryEquals(3, "SELECT id FROM " + t + " WHERE s=1");
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=1");
            assertSqlFails("INSERT INTO " + t + " VALUES(4,1)", ErrorCode.DUPLICATE_KEY_1);

            executeUpdate("CREATE TABLE " + r + "(id int primary key, s varchar(10) NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_d1_dc_rb_u ON " + r + "(s)");
            executeUpdate("INSERT INTO " + r + " VALUES(1,'1'),(2,'01')");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("DELETE FROM " + r + " WHERE id=2");
            executeUpdate("ALTER TABLE " + r + " ALTER COLUMN s INT");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + r + " WHERE s=1");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + r);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + r + " WHERE s='1'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + r + " WHERE s='01'");
            assertQueryEquals(2, "SELECT id FROM " + r + " WHERE s='01'");
            assertSqlFails("INSERT INTO " + r + " VALUES(3,'1')", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + r + " VALUES(3,'2')");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + r + " WHERE s='2'");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
            executeUpdate("DROP TABLE IF EXISTS " + r);
        }
    }

    @Test
    public void rekeyWithSavepointAndNamedRollbackThenDmlCommit() {
        String t = "R11B2_D1_SP";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(10) NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_d1_sp_u ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'1'),(2,'2')");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            executeUpdate("SAVEPOINT sp");
            executeUpdate("INSERT INTO " + t + " VALUES(3,3)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=3");
            executeUpdate("ROLLBACK TO SAVEPOINT sp");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE s=3");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=1");
            executeUpdate("INSERT INTO " + t + " VALUES(4,4)");
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=4");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE s=3");
            assertQueryEquals(3, "SELECT COUNT(*) FROM " + t);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void changeTypeDecimalAndStringHashSemantics() {
        String dec = "R11B2_D1_DECIMAL";
        String str = "R11B2_D1_STR_DEC";
        executeUpdate("DROP TABLE IF EXISTS " + dec);
        executeUpdate("DROP TABLE IF EXISTS " + str);
        try {
            executeUpdate("CREATE TABLE " + dec + "(id int primary key, d int NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_d1_dec_u ON " + dec + "(d)");
            executeUpdate("CREATE HASH INDEX r11b2_d1_dec_n ON " + dec + "(d)");
            executeUpdate("INSERT INTO " + dec + " VALUES(1,1),(2,2)");
            executeUpdate("ALTER TABLE " + dec + " ALTER COLUMN d DECIMAL(10,2)");
            executeUpdate("INSERT INTO " + dec + " VALUES(3,2.5)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + dec + " WHERE d=2.5");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + dec + " WHERE d=2.50");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + dec + " WHERE d=2.500");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + dec + " WHERE d=1");
            assertSqlFails("INSERT INTO " + dec + " VALUES(4,2.50)",
                    ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("SAVEPOINT sp");
            executeUpdate("UPDATE " + dec + " SET d=3.25 WHERE id=1");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + dec + " WHERE d=3.25");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + dec + " WHERE d=1");
            executeUpdate("ROLLBACK TO SAVEPOINT sp");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + dec + " WHERE d=1.00");
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");

            // DECIMAL -> VARCHAR keeps unique key semantics and accepts new
            // strings after type change.
            executeUpdate("ALTER TABLE " + dec + " ALTER COLUMN d VARCHAR(20)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + dec + " WHERE d='1'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + dec + " WHERE d='2.50'");
            executeUpdate("INSERT INTO " + dec + " VALUES(4,'abc')");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + dec + " WHERE d='abc'");
            assertSqlFails("INSERT INTO " + dec + " VALUES(5,'2.50')",
                    ErrorCode.DUPLICATE_KEY_1);

            executeUpdate("CREATE TABLE " + str + "(id int primary key, s varchar(10) NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_d1_sdec_u ON " + str + "(s)");
            executeUpdate("INSERT INTO " + str + " VALUES(1,'1'),(2,'01')");
            assertSqlFails("ALTER TABLE " + str + " ALTER COLUMN s DECIMAL(10,2)",
                    ErrorCode.DUPLICATE_KEY_1);
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + str);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + str + " WHERE s='01'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + str + " WHERE s='1'");
            assertSqlFails("INSERT INTO " + str + " VALUES(3,'1')", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("DELETE FROM " + str + " WHERE id=2");
            executeUpdate("ALTER TABLE " + str + " ALTER COLUMN s DECIMAL(10,2)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + str + " WHERE s=1.00");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + str);
            assertSqlFails("INSERT INTO " + str + " VALUES(3,1.0)", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + str + " VALUES(3,2.5)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + str + " WHERE s=2.50");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + dec);
            executeUpdate("DROP TABLE IF EXISTS " + str);
        }
    }

    @Test
    public void rekeyPreservesOtherTransactionSavepointUndo() throws Exception {
        String t = "R11B2_D1_OTHER_SP";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(20) NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_d1_osp_u ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'1'),(2,'2')");
            try (Connection c2 = getConnection(); Statement s2 = c2.createStatement()) {
                c2.setAutoCommit(false);
                s2.executeUpdate("SAVEPOINT sp");
                s2.executeUpdate("UPDATE " + t + " SET s='9' WHERE id=1");
                s2.executeUpdate("INSERT INTO " + t + " VALUES(3,'3')");
                executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
                assertEquals(1, queryLong(s2, "SELECT COUNT(*) FROM " + t + " WHERE s=9"));
                assertEquals(1, queryLong(s2, "SELECT COUNT(*) FROM " + t + " WHERE s=3"));
                s2.executeUpdate("ROLLBACK TO SAVEPOINT sp");
                // Savepoint rollback must undo the transformed keys and release
                // reservations in the new key type.
                assertEquals(1, queryLong(s2, "SELECT COUNT(*) FROM " + t + " WHERE s=1"));
                assertEquals(1, queryLong(s2, "SELECT COUNT(*) FROM " + t + " WHERE s=2"));
                assertEquals(0, queryLong(s2, "SELECT COUNT(*) FROM " + t + " WHERE s=9"));
                assertEquals(0, queryLong(s2, "SELECT COUNT(*) FROM " + t + " WHERE s=3"));
                c2.commit();
                c2.setAutoCommit(true);
            }
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);
            executeUpdate("INSERT INTO " + t + " VALUES(3,3)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=3");
            assertSqlFails("INSERT INTO " + t + " VALUES(4,1)", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void rekeyTwoActiveTransactionsCollapsedKeyFirstCommitWins() throws Exception {
        String t = "R11B2_D1_COLLAPSE_TX";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(10) NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_d1_ct_u ON " + t + "(s)");
            Connection c2 = getConnection();
            Connection c3 = getConnection();
            try {
                c2.setAutoCommit(false);
                c3.setAutoCommit(false);
                Statement s2 = c2.createStatement();
                Statement s3 = c3.createStatement();
                s2.executeUpdate("INSERT INTO " + t + " VALUES(1,'01')");
                s3.executeUpdate("INSERT INTO " + t + " VALUES(2,'1')");
                // Both active inserts use distinct old VARCHAR keys; after
                // ALTER to INT they collapse onto key 1.
                executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
                assertEquals(1, queryLong(s2, "SELECT COUNT(*) FROM " + t + " WHERE s=1"));
                assertEquals(1, queryLong(s2, "SELECT id FROM " + t + " WHERE s=1"));
                assertEquals(1, queryLong(s3, "SELECT COUNT(*) FROM " + t + " WHERE s=1"));
                assertEquals(2, queryLong(s3, "SELECT id FROM " + t + " WHERE s=1"));
                // T3 commits first and must win; T2's later commit must fail
                // duplicate instead of overwriting T3's base entry.
                c3.commit();
                c3.setAutoCommit(true);
                try {
                    c2.commit();
                    fail("second colliding commit must fail");
                } catch (SQLException e) {
                    assertEquals(ErrorCode.DUPLICATE_KEY_1, e.getErrorCode());
                    c2.rollback();
                }
                c2.setAutoCommit(true);
            } finally {
                try {
                    c2.close();
                } catch (Throwable ignore) {
                }
                try {
                    c3.close();
                } catch (Throwable ignore) {
                }
            }
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t);
            assertQueryEquals(2, "SELECT id FROM " + t + " WHERE s=1");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=1");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
