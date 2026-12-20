/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;

/**
 * Tenth-round Phase B hash index transaction regressions: unique/non-unique
 * hash indexes must roll back with the transaction/statement/savepoint and
 * keep only committed or current-transaction changes visible.
 */
public class TenthRoundHashIndexTransactionTest extends TenthRoundDdlTestSupport {

    private static int queryInt(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            if (!r.next()) {
                throw new SQLException("no row: " + sql);
            }
            return r.getInt(1);
        }
    }

    @Test
    public void uniqueHashIndexUpdateRollbackRestoresOldKey() {
        String t = "T10_HASH_RB1";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX t10_hash_rb1_idx ON " + t + "(a)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,10),(2,20)");
            assertTrue(explain("SELECT * FROM " + t + " WHERE a=10").toUpperCase()
                    .contains("T10_HASH_RB1_IDX"));

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("UPDATE " + t + " SET a=30 WHERE id=1");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=30");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE a=10");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");

            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=10");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE a=30");
            executeUpdate("INSERT INTO " + t + " VALUES(3,30)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=30");
            assertSqlFails("INSERT INTO " + t + " VALUES(4,30)", ErrorCode.DUPLICATE_KEY_1);
            assertSqlFails("INSERT INTO " + t + " VALUES(5,10)", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void uniqueHashIndexFailedUpdateKeepsOldKey() {
        String t = "T10_HASH_RB2";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX t10_hash_rb2_idx ON " + t + "(a)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,10),(2,20)");
            executeUpdate("SET AUTOCOMMIT FALSE");
            assertSqlFails("UPDATE " + t + " SET a=20 WHERE id=1", ErrorCode.DUPLICATE_KEY_1);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=10");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE id=1 AND a=20");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=20");
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=10");
            assertSqlFails("INSERT INTO " + t + " VALUES(3,20)", ErrorCode.DUPLICATE_KEY_1);
            assertSqlFails("INSERT INTO " + t + " VALUES(3,10)", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + t + " VALUES(3,30)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=30");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void uniqueHashIndexBulkUpdateFailureRollsBackAllKeys() {
        String t = "T10_HASH_BULK";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX t10_hash_bulk_idx ON " + t + "(a)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,10),(2,20),(3,30)");
            // Row 1 first moves 10->20 (conflict with row 2) or row 3 30->40 then row 2
            // conflicts depending on update order; either way the whole statement must
            // leave every old key intact.
            executeUpdate("SET AUTOCOMMIT FALSE");
            assertSqlFails("UPDATE " + t + " SET a = a + 10 WHERE id IN (1,2)",
                    ErrorCode.DUPLICATE_KEY_1);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=10");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=20");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=30");
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(3, "SELECT COUNT(*) FROM " + t);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=10");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=20");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=30");
            assertSqlFails("INSERT INTO " + t + " VALUES(4,10)", ErrorCode.DUPLICATE_KEY_1);
            assertSqlFails("INSERT INTO " + t + " VALUES(4,20)", ErrorCode.DUPLICATE_KEY_1);
            assertSqlFails("INSERT INTO " + t + " VALUES(4,30)", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void nonUniqueHashIndexSameTxDeleteAndRollback() {
        String t = "T10_HASH_NU";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(10))");
            executeUpdate("CREATE HASH INDEX t10_hash_nu_idx ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'x'),(2,'x'),(3,'y')");
            assertTrue(explain("SELECT * FROM " + t + " WHERE s='x'").toUpperCase()
                    .contains("T10_HASH_NU_IDX"));

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("DELETE FROM " + t + " WHERE id=1");
            // Same-transaction index probe must reflect the pending delete.
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(3, "SELECT COUNT(*) FROM " + t);

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("UPDATE " + t + " SET s='z' WHERE id=2");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='z'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE id=2 AND s='x'");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE s='z'");

            // Same-transaction insert is visible to index probes, and removed by rollback.
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("INSERT INTO " + t + " VALUES(4,'w')");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='w'");
            assertQueryEquals(4, "SELECT COUNT(*) FROM " + t);
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE s='w'");
            assertQueryEquals(3, "SELECT COUNT(*) FROM " + t);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void hashIndexSavepointRollbackThenCommit() {
        String u = "T10_HASH_SP_U";
        String n = "T10_HASH_SP_N";
        executeUpdate("DROP TABLE IF EXISTS " + u);
        executeUpdate("DROP TABLE IF EXISTS " + n);
        try {
            executeUpdate("CREATE TABLE " + u + "(id int primary key, a int NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX t10_hash_sp_u_idx ON " + u + "(a)");
            executeUpdate("INSERT INTO " + u + " VALUES(1,10),(2,20)");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("SAVEPOINT sp");
            executeUpdate("UPDATE " + u + " SET a=30 WHERE id=1");
            executeUpdate("INSERT INTO " + u + " VALUES(3,40)");
            executeUpdate("DELETE FROM " + u + " WHERE id=2");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + u + " WHERE a=30");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + u + " WHERE a=40");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + u + " WHERE a=20");
            executeUpdate("ROLLBACK TO SAVEPOINT sp");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + u + " WHERE a=10");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + u + " WHERE a=20");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + u + " WHERE a=30");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + u + " WHERE a=40");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + u);
            executeUpdate("INSERT INTO " + u + " VALUES(4,30)");
            executeUpdate("INSERT INTO " + u + " VALUES(5,40)");
            assertSqlFails("INSERT INTO " + u + " VALUES(6,10)", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("SAVEPOINT sp2");
            executeUpdate("UPDATE " + u + " SET a=50 WHERE id=1");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + u + " WHERE a=50");
            executeUpdate("ROLLBACK TO SAVEPOINT sp2");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + u + " WHERE a=10");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + u + " WHERE a=50");
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + u + " WHERE a=10");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + u + " WHERE a=20");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + u + " WHERE a=30");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + u + " WHERE a=40");
            assertSqlFails("INSERT INTO " + u + " VALUES(7,30)", ErrorCode.DUPLICATE_KEY_1);

            executeUpdate("CREATE TABLE " + n + "(id int primary key, s varchar(10))");
            executeUpdate("CREATE HASH INDEX t10_hash_sp_n_idx ON " + n + "(s)");
            executeUpdate("INSERT INTO " + n + " VALUES(1,'x'),(2,'x'),(3,'y')");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("SAVEPOINT sp");
            executeUpdate("DELETE FROM " + n + " WHERE id=1");
            executeUpdate("UPDATE " + n + " SET s='z' WHERE id=2");
            executeUpdate("INSERT INTO " + n + " VALUES(4,'w')");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + n + " WHERE s='x'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + n + " WHERE s='z'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + n + " WHERE s='w'");
            executeUpdate("ROLLBACK TO SAVEPOINT sp");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + n + " WHERE s='x'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + n + " WHERE s='y'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + n + " WHERE s='z'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + n + " WHERE s='w'");
            executeUpdate("DELETE FROM " + n + " WHERE id=1");
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + n + " WHERE s='x'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + n + " WHERE s='y'");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + n);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + u);
            executeUpdate("DROP TABLE IF EXISTS " + n);
        }
    }

    @Test
    public void hashIndexFailureAfterSavepointKeepsSavepointState() {
        String t = "T10_HASH_SP_FAIL";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX t10_hash_sp_fail_idx ON " + t + "(a)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,10),(2,20)");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("SAVEPOINT sp");
            executeUpdate("UPDATE " + t + " SET a=30 WHERE id=1");
            assertSqlFails("UPDATE " + t + " SET a=20 WHERE id=1", ErrorCode.DUPLICATE_KEY_1);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=30");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE a=10");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=20");
            // A statement failure after the savepoint must not discard work done
            // between SAVEPOINT and the failed statement.
            executeUpdate("ROLLBACK TO SAVEPOINT sp");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=10");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE a=30");
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=10");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=20");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void committedVisibilityAcrossTransactions() throws Exception {
        String t = "T10_HASH_CONC_VIS";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL, s varchar(10))");
            executeUpdate("CREATE UNIQUE HASH INDEX t10_hash_vis_u ON " + t + "(a)");
            executeUpdate("CREATE HASH INDEX t10_hash_vis_n ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,10,'x'),(2,20,'x')");

            final AtomicReference<Throwable> error = new AtomicReference<>();
            final CountDownLatch updated = new CountDownLatch(1);
            final CountDownLatch checkedOld = new CountDownLatch(1);
            final CountDownLatch rollbackDone = new CountDownLatch(1);
            Thread reader = new Thread(() -> {
                try (Connection c = getConnection(); Statement s = c.createStatement()) {
                    updated.await();
                    // Uncommitted update/delete must stay invisible to the other tx.
                    if (queryInt(s, "SELECT COUNT(*) FROM " + t + " WHERE a=10") != 1) {
                        throw new SQLException("uncommitted update leaked out of hash index");
                    }
                    if (queryInt(s, "SELECT COUNT(*) FROM " + t + " WHERE a=30") != 0) {
                        throw new SQLException("uncommitted new key visible in hash index");
                    }
                    if (queryInt(s, "SELECT COUNT(*) FROM " + t + " WHERE s='x'") != 2) {
                        throw new SQLException("uncommitted non-unique delete leaked out");
                    }
                    checkedOld.countDown();
                    rollbackDone.await();
                    if (queryInt(s, "SELECT COUNT(*) FROM " + t + " WHERE a=10") != 1) {
                        throw new SQLException("rolled back key missing in hash index");
                    }
                    if (queryInt(s, "SELECT COUNT(*) FROM " + t + " WHERE s='x'") != 2) {
                        throw new SQLException("rolled back non-unique index entry missing");
                    }
                } catch (Throwable e) {
                    error.compareAndSet(null, e);
                }
            }, "t10-hash-reader");
            reader.setDaemon(true);
            reader.start();

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("UPDATE " + t + " SET a=30 WHERE id=1");
            executeUpdate("DELETE FROM " + t + " WHERE id=1 AND s='x'");
            // restore the delete for a simpler rollback check? keep both changes:
            // row1 has a=30 and is deleted, row2 still x. Reader sees old row1
            // (a=10,s='x') and row2 (a=20,s='x').
            updated.countDown();
            assertTrue(checkedOld.await(10, TimeUnit.SECONDS));
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            rollbackDone.countDown();
            reader.join(10000);
            assertFalse(reader.isAlive());
            if (error.get() != null) {
                throw new AssertionError(error.get().toString(), error.get());
            }

            // Commit path: reader sees new key after commit, old key gone.
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("UPDATE " + t + " SET a=30 WHERE id=1");
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=30");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE a=10");
            assertSqlFails("INSERT INTO " + t + " VALUES(3,30,'y')", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void concurrentDuplicateUniqueHashInsertKeepsOneWinner() throws Exception {
        String t = "T10_HASH_CONC_DUP";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX t10_hash_dup_idx ON " + t + "(a)");
            final CountDownLatch firstInserted = new CountDownLatch(1);
            final AtomicReference<Throwable> winnerError = new AtomicReference<>();
            final AtomicReference<Throwable> loserError = new AtomicReference<>();
            Thread winner = new Thread(() -> {
                try (Connection c = getConnection(); Statement s = c.createStatement()) {
                    c.setAutoCommit(false);
                    s.executeUpdate("INSERT INTO " + t + " VALUES(1,50)");
                    firstInserted.countDown();
                    Thread.sleep(150);
                    c.commit();
                    c.setAutoCommit(true);
                } catch (Throwable e) {
                    winnerError.compareAndSet(null, e);
                }
            }, "t10-hash-winner");
            Thread loser = new Thread(() -> {
                try (Connection c = getConnection(); Statement s = c.createStatement()) {
                    firstInserted.await();
                    try {
                        s.executeUpdate("INSERT INTO " + t + " VALUES(2,50)");
                    } catch (SQLException se) {
                        if (se.getErrorCode() != ErrorCode.DUPLICATE_KEY_1) {
                            throw se;
                        }
                    }
                } catch (Throwable e) {
                    loserError.compareAndSet(null, e);
                }
            }, "t10-hash-loser");
            winner.setDaemon(true);
            loser.setDaemon(true);
            winner.start();
            loser.start();
            winner.join(15000);
            loser.join(15000);
            assertFalse("winner hung", winner.isAlive());
            assertFalse("loser hung", loser.isAlive());
            if (winnerError.get() != null) {
                throw new AssertionError("winner failed: " + winnerError.get(), winnerError.get());
            }
            if (loserError.get() != null) {
                throw new AssertionError("loser failed: " + loserError.get(), loserError.get());
            }
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=50");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t);
            executeUpdate("INSERT INTO " + t + " VALUES(3,60)");
            assertSqlFails("INSERT INTO " + t + " VALUES(4,60)", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void multiTransactionSequenceKeepsIndexConsistent() {
        String t = "T10_HASH_MULTI_TX";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL, s varchar(10))");
            executeUpdate("CREATE UNIQUE HASH INDEX t10_hash_multi_u ON " + t + "(a)");
            executeUpdate("CREATE HASH INDEX t10_hash_multi_n ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,10,'x'),(2,20,'x')");
            int currentA = 10;
            boolean row1IsX = true;
            for (int i = 0; i < 5; i++) {
                executeUpdate("SET AUTOCOMMIT FALSE");
                int newA = currentA + 1;
                executeUpdate("UPDATE " + t + " SET a=" + newA + " WHERE id=1");
                executeUpdate("UPDATE " + t + " SET s='y' WHERE id=1");
                assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=" + newA);
                assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE a=" + currentA);
                if (row1IsX) {
                    assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='y'");
                    assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
                } else {
                    assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='y'");
                    assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
                }
                if (i % 2 == 0) {
                    executeUpdate("ROLLBACK");
                    executeUpdate("SET AUTOCOMMIT TRUE");
                    assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=" + currentA);
                    assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE a=" + newA);
                    if (row1IsX) {
                        assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
                        assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE s='y'");
                    } else {
                        assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
                        assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='y'");
                    }
                } else {
                    executeUpdate("COMMIT");
                    executeUpdate("SET AUTOCOMMIT TRUE");
                    currentA = newA;
                    row1IsX = false;
                    assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=" + currentA);
                    assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='y'");
                    assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
                }
            }
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void statementFailureRollsBackAllHashIndexes() {
        String t = "T10_HASH_MULTI_IDX_FAIL";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t
                    + "(id int primary key, a int NOT NULL, s varchar(10))");
            executeUpdate("CREATE UNIQUE HASH INDEX t10_hash_mif_u ON " + t + "(a)");
            executeUpdate("CREATE HASH INDEX t10_hash_mif_n ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,10,'x')");
            // The non-unique index add runs before the unique index rejects the
            // row in the same statement; statement rollback must undo it.
            assertSqlFails("INSERT INTO " + t + " VALUES(2,10,'new')",
                    ErrorCode.DUPLICATE_KEY_1);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t);
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE s='new'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=10");
            executeUpdate("INSERT INTO " + t + " VALUES(2,20,'new')");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='new'");

            executeUpdate("SET AUTOCOMMIT FALSE");
            assertSqlFails("INSERT INTO " + t + " VALUES(3,20,'bad')",
                    ErrorCode.DUPLICATE_KEY_1);
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE s='bad'");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);
            executeUpdate("INSERT INTO " + t + " VALUES(3,30,'ok')");
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='ok'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE s='bad'");
            assertQueryEquals(3, "SELECT COUNT(*) FROM " + t);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void uniqueHashIndexPrimaryKeyMoveAndDeleteReinsert() {
        String t = "T10_HASH_PKMOVE";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(10) NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX t10_hash_pkmove_idx ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'x'),(2,'y')");
            executeUpdate("SET AUTOCOMMIT FALSE");
            // Primary key change keeps the same indexed value but changes rowKey.
            executeUpdate("UPDATE " + t + " SET id=10 WHERE id=1");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(10, "SELECT id FROM " + t + " WHERE s='x'");
            assertSqlFails("INSERT INTO " + t + " VALUES(11,'x')", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("SAVEPOINT sp");
            executeUpdate("DELETE FROM " + t + " WHERE id=10");
            executeUpdate("INSERT INTO " + t + " VALUES(10,'x')");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(10, "SELECT id FROM " + t + " WHERE s='x'");
            executeUpdate("ROLLBACK TO SAVEPOINT sp");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(10, "SELECT id FROM " + t + " WHERE s='x'");
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(10, "SELECT id FROM " + t + " WHERE s='x'");
            assertSqlFails("INSERT INTO " + t + " VALUES(12,'x')", ErrorCode.DUPLICATE_KEY_1);
            assertSqlFails("INSERT INTO " + t + " VALUES(12,'y')", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + t + " VALUES(12,'z')");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='z'");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
