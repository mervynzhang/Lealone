/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.FourteenthRoundB1;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;
import com.lealone.transaction.Transaction;

/**
 * Round-14 Phase B1 DDL/concurrency regressions:
 * - CREATE TABLE inline constraints/indexes must wait/retry on a contended
 *   schema constraint lock instead of returning OK with the constraint dropped.
 * - DROP TABLE gate ownership is per transaction: a concurrent DROP INDEX must
 *   not overwrite the DROP TABLE gate and allow a parent delete that becomes an
 *   orphan after rollback.
 * - DROP CONSTRAINT rollback must keep the write gate closed until constraint
 *   restoration finishes.
 * - ALTER ADD COLUMN (named constraint) and ALTER ADD CONSTRAINT acquire schema
 *   and table locks in consistent order and do not livelock on different tables.
 */
public class FourteenthRoundB1ConcurrencyTest extends TenthRoundDdlTestSupport {

    private static int queryInt(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getInt(1);
        }
    }

    private static SQLException expectFailure(Statement s, String sql) {
        try {
            s.executeUpdate(sql);
            return null;
        } catch (SQLException e) {
            return e;
        }
    }

    private static SQLException expectQueryFailure(Statement s, String sql) {
        try (ResultSet r = s.executeQuery(sql)) {
            return null;
        } catch (SQLException e) {
            return e;
        }
    }

    @Test
    public void createTableInlineConstraintsWaitForConstraintLockNoSilentDrop() throws Exception {
        final String p1 = "R14B1_CK_P1";
        final String p3 = "R14B1_CK_P3";
        final String p4 = "R14B1_CK_P4";
        executeUpdate("DROP TABLE IF EXISTS " + p4);
        executeUpdate("DROP TABLE IF EXISTS " + p3);
        executeUpdate("DROP TABLE IF EXISTS " + p1);
        executeUpdate("CREATE TABLE " + p1 + "(id int primary key)");
        executeUpdate("INSERT INTO " + p1 + " VALUES(1)");
        try (Connection c1 = getConnection(); Statement s1 = c1.createStatement()) {
            c1.setAutoCommit(false);
            s1.executeUpdate("ALTER TABLE " + p1
                    + " ADD CONSTRAINT ck_p1 CHECK(id > 0)");
            final AtomicReference<Throwable> error = new AtomicReference<>();
            Thread creator = new Thread(() -> {
                try (Connection c = getConnection(); Statement s = c.createStatement()) {
                    s.executeUpdate("CREATE TABLE " + p3
                            + "(a int, CONSTRAINT ck_p3 CHECK(a > 0))");
                } catch (Throwable t) {
                    error.compareAndSet(null, t);
                }
            }, "r14b1-ct-inline-ck");
            creator.setDaemon(true);
            creator.start();
            Thread.sleep(150);
            assertTrue("CREATE TABLE inline constraint should wait for the constraint lock",
                    creator.isAlive());
            c1.commit();
            c1.setAutoCommit(true);
            creator.join(15000);
            assertFalse("CREATE TABLE did not finish", creator.isAlive());
            if (error.get() != null) {
                throw new AssertionError("CREATE TABLE failed: " + error.get(), error.get());
            }
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                    + "WHERE TABLE_NAME='" + p3 + "'"));
            SQLException violation = expectFailure(s1, "INSERT INTO " + p3 + " VALUES(-5)");
            assertNotNull("inline CHECK constraint must be enforced", violation);
            assertEquals(ErrorCode.CHECK_CONSTRAINT_VIOLATED_1, violation.getErrorCode());
            s1.executeUpdate("INSERT INTO " + p3 + " VALUES(5)");
            assertEquals(1, queryInt(s1, "SELECT COUNT(*) FROM " + p3));

            // Inline PK/UNIQUE/FK must also survive a contended constraint lock.
            c1.setAutoCommit(false);
            s1.executeUpdate("ALTER TABLE " + p1
                    + " DROP CONSTRAINT ck_p1");
            Thread creator2 = new Thread(() -> {
                try (Connection c = getConnection(); Statement s = c.createStatement()) {
                    s.executeUpdate("CREATE TABLE " + p4 + "(id int primary key, u int unique, pid int, "
                            + "CONSTRAINT fk_p4 FOREIGN KEY(pid) REFERENCES " + p1 + "(id))");
                } catch (Throwable t) {
                    error.compareAndSet(null, t);
                }
            }, "r14b1-ct-inline-pk");
            creator2.setDaemon(true);
            creator2.start();
            Thread.sleep(150);
            assertTrue("CREATE TABLE inline PK/FK should wait for the constraint lock",
                    creator2.isAlive());
            c1.commit();
            c1.setAutoCommit(true);
            creator2.join(15000);
            assertFalse("CREATE TABLE inline PK/FK did not finish", creator2.isAlive());
            if (error.get() != null) {
                throw new AssertionError("CREATE TABLE inline PK/FK failed: " + error.get(),
                        error.get());
            }
            assertTrue("expected PK/UNIQUE/FK constraints",
                    count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS WHERE TABLE_NAME='"
                            + p4 + "'") >= 3);
            s1.executeUpdate("INSERT INTO " + p4 + " VALUES(1,10,1)");
            assertSqlFails("INSERT INTO " + p4 + " VALUES(1,11,1)", ErrorCode.DUPLICATE_KEY_1);
            assertSqlFails("INSERT INTO " + p4 + " VALUES(2,12,999)",
                    ErrorCode.REFERENTIAL_INTEGRITY_VIOLATED_PARENT_MISSING_1);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            try {
                executeUpdate("DROP TABLE IF EXISTS " + p4);
                executeUpdate("DROP TABLE IF EXISTS " + p3);
                executeUpdate("DROP TABLE IF EXISTS " + p1);
            } catch (Throwable ignore) {
            }
        }
    }

    @Test
    public void dropTableGateNotOverwrittenByConcurrentDropIndex() throws Exception {
        final String parent = "R14B1_GATE_PARENT";
        final String child = "R14B1_GATE_CHILD";
        final String idx = "R14B1_GATE_IDX";
        executeUpdate("DROP TABLE IF EXISTS " + child);
        executeUpdate("DROP TABLE IF EXISTS " + parent);
        executeUpdate("CREATE TABLE " + parent + "(id int primary key, v int)");
        executeUpdate("CREATE INDEX " + idx + " ON " + parent + "(v)");
        executeUpdate("CREATE TABLE " + child + "(id int primary key, pid int, "
                + "CONSTRAINT fk_gate FOREIGN KEY(pid) REFERENCES " + parent + "(id))");
        executeUpdate("INSERT INTO " + parent + " VALUES(1,10)");
        executeUpdate("INSERT INTO " + child + " VALUES(1,1)");
        try (Connection c1 = getConnection(); Connection c2 = getConnection();
                Connection c3 = getConnection(); Statement s1 = c1.createStatement();
                Statement s2 = c2.createStatement(); Statement s3 = c3.createStatement()) {
            c1.setAutoCommit(false);
            c3.setAutoCommit(true);
            s3.executeUpdate("SET LOCK_TIMEOUT 250");
            s1.executeUpdate("DROP TABLE " + child);
            final AtomicReference<Throwable> dropIndexError = new AtomicReference<>();
            final AtomicInteger dropIndexDone = new AtomicInteger();
            Thread dropper = new Thread(() -> {
                try {
                    s2.executeUpdate("DROP INDEX " + idx);
                } catch (Throwable t) {
                    dropIndexError.compareAndSet(null, t);
                } finally {
                    dropIndexDone.set(1);
                }
            }, "r14b1-drop-index");
            dropper.setDaemon(true);
            dropper.start();
            Thread.sleep(120);
            // The concurrent DROP INDEX must wait for the DROP TABLE transaction
            // rather than overwriting its full gate and finishing early.
            assertEquals("DROP INDEX must not finish while DROP TABLE is uncommitted",
                    0, dropIndexDone.get());
            SQLException blockedDelete = expectFailure(s3,
                    "DELETE FROM " + parent + " WHERE id=1");
            assertNotNull("DELETE parent must be blocked by the DROP TABLE full gate",
                    blockedDelete);
            assertEquals(ErrorCode.LOCK_TIMEOUT_1, blockedDelete.getErrorCode());
            // The dropping transaction itself is exempt from its gate.
            assertEquals(1, queryInt(s1, "SELECT COUNT(*) FROM " + parent));
            c1.rollback();
            c1.setAutoCommit(true);
            dropper.join(15000);
            assertFalse("DROP INDEX hung", dropper.isAlive());
            if (dropIndexError.get() != null) {
                throw new AssertionError("DROP INDEX failed after rollback: "
                        + dropIndexError.get(), dropIndexError.get());
            }
            // DROP TABLE was rolled back: child/FK restored, no orphan row, and
            // deleting the referenced parent row must still be rejected.
            assertEquals(1, queryInt(s3, "SELECT COUNT(*) FROM " + child));
            assertEquals(1, queryInt(s3, "SELECT COUNT(*) FROM " + parent));
            SQLException fkViolation = expectFailure(s3,
                    "DELETE FROM " + parent + " WHERE id=1");
            assertNotNull("FK must be restored and enforce parent-child integrity", fkViolation);
            assertTrue("expected FK violation but got " + fkViolation.getErrorCode(),
                    fkViolation.getErrorCode() == ErrorCode.REFERENTIAL_INTEGRITY_VIOLATED_CHILD_EXISTS_1
                            || fkViolation.getErrorCode() == ErrorCode.REFERENTIAL_INTEGRITY_VIOLATED_PARENT_MISSING_1);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            try {
                executeUpdate("DROP TABLE IF EXISTS " + child);
                executeUpdate("DROP TABLE IF EXISTS " + parent);
            } catch (Throwable ignore) {
            }
        }
    }

    @Test
    public void dropConstraintRollbackGateStaysClosedUntilRestore() throws Exception {
        final String t = "R14B1_CK_RB_GATE";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, a int, "
                + "CONSTRAINT ck_rb CHECK(a > 0))");
        executeUpdate("INSERT INTO " + t + " VALUES(1, 1)");
        try {
            for (int iter = 0; iter < 15; iter++) {
                final int iteration = iter;
                try (Connection c1 = getConnection(); Connection c2 = getConnection();
                        Statement s1 = c1.createStatement(); Statement s2 = c2.createStatement()) {
                    c1.setAutoCommit(false);
                    c2.setAutoCommit(true);
                    s2.executeUpdate("SET LOCK_TIMEOUT 3000");
                    s1.executeUpdate("ALTER TABLE " + t + " DROP CONSTRAINT ck_rb");
                    final AtomicInteger violatingSuccess = new AtomicInteger();
                    final AtomicReference<Throwable> unexpected = new AtomicReference<>();
                    final CountDownLatch go = new CountDownLatch(1);
                    Thread writer = new Thread(() -> {
                        try {
                            go.await(5, TimeUnit.SECONDS);
                            for (int i = 0; i < 30; i++) {
                                int id = 1000 + iteration * 100 + i;
                                try {
                                    s2.executeUpdate("INSERT INTO " + t + " VALUES(" + id + ",-5)");
                                    violatingSuccess.incrementAndGet();
                                } catch (SQLException e) {
                                    int code = e.getErrorCode();
                                    if (code != ErrorCode.CHECK_CONSTRAINT_VIOLATED_1
                                            && code != ErrorCode.LOCK_TIMEOUT_1) {
                                        unexpected.compareAndSet(null, e);
                                        return;
                                    }
                                }
                            }
                        } catch (Throwable e) {
                            unexpected.compareAndSet(null, e);
                        }
                    }, "r14b1-ck-rb-writer-" + iter);
                    writer.setDaemon(true);
                    writer.start();
                    go.countDown();
                    Thread.sleep(20);
                    c1.rollback();
                    c1.setAutoCommit(true);
                    writer.join(15000);
                    assertFalse("writer did not finish in iteration " + iter, writer.isAlive());
                    if (unexpected.get() != null) {
                        throw new AssertionError("writer failed in iteration " + iter + ": "
                                + unexpected.get(), unexpected.get());
                    }
                    assertEquals("violating write slipped through rollback gate in iteration "
                            + iter, 0, violatingSuccess.get());
                    SQLException after = expectFailure(s2, "INSERT INTO " + t + " VALUES(2,-5)");
                    assertNotNull("CHECK constraint must be restored after rollback", after);
                    assertEquals(ErrorCode.CHECK_CONSTRAINT_VIOLATED_1, after.getErrorCode());
                    assertEquals("no violating row may remain", 0,
                            queryInt(s2, "SELECT COUNT(*) FROM " + t + " WHERE a < 0"));
                }
            }
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void concurrentAlterTableDdlLockOrderDoesNotLivelock() throws Exception {
        final String t1 = "R14B1_LOCK_T1";
        final String t2 = "R14B1_LOCK_T2";
        try {
            for (int iter = 0; iter < 12; iter++) {
                executeUpdate("DROP TABLE IF EXISTS " + t1);
                executeUpdate("DROP TABLE IF EXISTS " + t2);
                executeUpdate("CREATE TABLE " + t1 + "(id int primary key)");
                executeUpdate("CREATE TABLE " + t2 + "(id int primary key)");
                executeUpdate("INSERT INTO " + t1 + " VALUES(1)");
                executeUpdate("INSERT INTO " + t2 + " VALUES(1)");
                final CountDownLatch start = new CountDownLatch(1);
                final AtomicReference<Throwable> error = new AtomicReference<>();
                Thread a = new Thread(() -> {
                    try (Connection c = getConnection(); Statement s = c.createStatement()) {
                        start.await(5, TimeUnit.SECONDS);
                        s.executeUpdate("ALTER TABLE " + t1
                                + " ADD COLUMN x int DEFAULT 7 CONSTRAINT ck_t1 CHECK(x > 0)");
                    } catch (Throwable e) {
                        error.compareAndSet(null, e);
                    }
                }, "r14b1-ddl-a-" + iter);
                Thread b = new Thread(() -> {
                    try (Connection c = getConnection(); Statement s = c.createStatement()) {
                        start.await(5, TimeUnit.SECONDS);
                        s.executeUpdate("ALTER TABLE " + t2
                                + " ADD CONSTRAINT ck_t2 CHECK(id > 0)");
                    } catch (Throwable e) {
                        error.compareAndSet(null, e);
                    }
                }, "r14b1-ddl-b-" + iter);
                a.setDaemon(true);
                b.setDaemon(true);
                a.start();
                b.start();
                start.countDown();
                a.join(15000);
                b.join(15000);
                assertFalse("ALTER ADD COLUMN hung in iteration " + iter, a.isAlive());
                assertFalse("ALTER ADD CONSTRAINT hung in iteration " + iter, b.isAlive());
                if (error.get() != null) {
                    throw new AssertionError("DDL failed in iteration " + iter + ": "
                            + error.get(), error.get());
                }
                assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                        + "WHERE TABLE_NAME='" + t1 + "' AND CONSTRAINT_NAME='CK_T1'"));
                assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                        + "WHERE TABLE_NAME='" + t2 + "' AND CONSTRAINT_NAME='CK_T2'"));
                assertEquals(1, count("SELECT COUNT(*) FROM " + t1 + " WHERE x=7"));
            }
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t1);
            executeUpdate("DROP TABLE IF EXISTS " + t2);
        }
    }

    @Test
    public void dropGateMultiOwnerModeStackingAndExactClear() throws Exception {
        final String t = "R14B1_GATE_STACK";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, a int)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,1)");
        Table tb = table(t);
        Connection c1 = null;
        Connection c2 = null;
        try (Connection c3 = getConnection(); Statement s3 = c3.createStatement()) {
            c1 = getConnection();
            c2 = getConnection();
            c1.setAutoCommit(false);
            c2.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            Statement s2 = c2.createStatement();
            s1.executeQuery("SELECT COUNT(*) FROM " + t).close();
            s2.executeQuery("SELECT COUNT(*) FROM " + t).close();
            Transaction tx1 = ((ServerSession) ((com.lealone.client.jdbc.JdbcConnection) c1)
                    .getSession()).getTransaction();
            Transaction tx2 = ((ServerSession) ((com.lealone.client.jdbc.JdbcConnection) c2)
                    .getSession()).getTransaction();
            try {
                tb.markDropInProgressForWritesOnly(tx1);
                tb.markDropInProgress(tx2);
                s3.executeUpdate("SET LOCK_TIMEOUT 200");
                SQLException readBlocked = expectQueryFailure(s3,
                        "SELECT COUNT(*) FROM " + t);
                assertNotNull("full gate must block reads", readBlocked);
                assertEquals(ErrorCode.LOCK_TIMEOUT_1, readBlocked.getErrorCode());
                // Clearing the full owner must not clear the write-only owner.
                tb.clearDropInProgress(tx2);
                assertTrue("write-only gate must allow reads",
                        queryInt(s3, "SELECT COUNT(*) FROM " + t) == 1);
                SQLException writeBlocked = expectFailure(s3,
                        "UPDATE " + t + " SET a=2 WHERE id=1");
                assertNotNull("write-only gate must block writes", writeBlocked);
                assertEquals(ErrorCode.LOCK_TIMEOUT_1, writeBlocked.getErrorCode());
                // A full mark for another owner dominates an existing write-only gate.
                tb.markDropInProgress(tx2);
                SQLException readBlocked2 = expectQueryFailure(s3,
                        "SELECT COUNT(*) FROM " + t);
                assertNotNull("full gate must dominate write-only gate", readBlocked2);
                assertEquals(ErrorCode.LOCK_TIMEOUT_1, readBlocked2.getErrorCode());
                // Clearing the write-only owner must not clear the other full owner.
                tb.clearDropInProgress(tx1);
                SQLException readBlocked3 = expectQueryFailure(s3,
                        "SELECT COUNT(*) FROM " + t);
                assertNotNull("other full owner must remain active", readBlocked3);
                assertEquals(ErrorCode.LOCK_TIMEOUT_1, readBlocked3.getErrorCode());
                tb.clearDropInProgress(tx2);
                s3.executeUpdate("SET LOCK_TIMEOUT 2000");
                assertTrue(queryInt(s3, "SELECT COUNT(*) FROM " + t) == 1);
                s3.executeUpdate("UPDATE " + t + " SET a=3 WHERE id=1");
                assertEquals(3, queryInt(s3, "SELECT a FROM " + t + " WHERE id=1"));
            } finally {
                try {
                    tb.clearDropInProgress(tx1);
                } catch (Throwable ignore) {
                }
                try {
                    tb.clearDropInProgress(tx2);
                } catch (Throwable ignore) {
                }
                try {
                    s1.close();
                    s2.close();
                } catch (Throwable ignore) {
                }
            }
        } finally {
            try {
                if (c1 != null) {
                    c1.rollback();
                    c1.setAutoCommit(true);
                    c1.close();
                }
            } catch (Throwable ignore) {
            }
            try {
                if (c2 != null) {
                    c2.rollback();
                    c2.setAutoCommit(true);
                    c2.close();
                }
            } catch (Throwable ignore) {
            }
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
