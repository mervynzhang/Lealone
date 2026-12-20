/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.EleventhRoundB1;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.SessionStatus;
import com.lealone.db.table.Table;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-11 Phase B1 layout lease/rollback regressions: waiting DML statements
 * release the layout lease so a DDL transaction can roll back, failed
 * statements release leases before rollback handlers run, the rollback/layout
 * failure is propagated, and statement construction errors do not leak leases.
 */
public class EleventhRoundB1LayoutLeaseTest extends TenthRoundDdlTestSupport {

    @Test
    public void rollbackChangeTypeWithWaitingDmlDoesNotDeadlock() throws Exception {
        final String t = "R11B1_LEASE_WAIT";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, 1), (2, 2)");
            final AtomicReference<Throwable> dmlError = new AtomicReference<>();
            final AtomicInteger updated = new AtomicInteger(-1);
            try (Connection c1 = getConnection(); Connection c2 = getConnection();
                    Statement s1 = c1.createStatement()) {
                c1.setAutoCommit(false);
                s1.executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
                // T1 holds the row lock on id=1 while its uncommitted DDL layout
                // is active.
                s1.executeUpdate("UPDATE " + t + " SET a = 11 WHERE id = 1");

                final CountDownLatch started = new CountDownLatch(1);
                Thread waiter = new Thread(() -> {
                    try {
                        started.countDown();
                        try (Statement s2 = c2.createStatement()) {
                            updated.set(s2.executeUpdate(
                                    "UPDATE " + t + " SET a = 99 WHERE id = 1"));
                        }
                    } catch (Throwable e) {
                        dmlError.compareAndSet(null, e);
                    }
                }, "r11b1-dml-waiter");
                waiter.setDaemon(true);
                waiter.start();
                started.await(5, TimeUnit.SECONDS);
                ServerSession waiterSession = (ServerSession) ((JdbcConnection) c2).getSession();
                long deadline = System.currentTimeMillis() + 5000;
                while (waiter.isAlive() && System.currentTimeMillis() < deadline
                        && waiterSession.getStatus() != SessionStatus.WAITING) {
                    Thread.sleep(5);
                }
                // Let it reach the row lock wait if it has not already.
                Thread.sleep(50);
                long rollbackStart = System.currentTimeMillis();
                s1.execute("ROLLBACK");
                long rollbackCost = System.currentTimeMillis() - rollbackStart;
                c1.setAutoCommit(true);
                assertTrue("ROLLBACK must not block for the 2s layout timeout, took "
                        + rollbackCost + "ms", rollbackCost < 1500);
                waiter.join(10000);
                assertFalse("waiter did not finish", waiter.isAlive());
                if (dmlError.get() != null) {
                    throw new AssertionError("waiter failed: " + dmlError.get(), dmlError.get());
                }
                assertEquals(1, updated.get());
            }
            // c1's rollback restored the original layout; c2's committed change
            // survived and the table is still usable.
            assertQueryEquals(99, "SELECT a FROM " + t + " WHERE id = 1");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);
            assertEquals(2, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME='" + t + "'"));
            executeUpdate("INSERT INTO " + t + " VALUES(3, 3)");
            assertQueryEquals(3, "SELECT COUNT(*) FROM " + t);
            Table table = table(t);
            assertEquals("no layout lease may leak", 0, table.getActiveLayoutLeases());
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void failedUpdateThenExplicitRollbackDoesNotSelfDeadlock() {
        String t = "R11B1_LEASE_SELF";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, 1)");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
            try {
                executeUpdate("UPDATE " + t + " SET a = CAST('abc' AS INT)");
                fail("expected conversion failure");
            } catch (RuntimeException expected) {
            }
            long start = System.currentTimeMillis();
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertTrue("rollback must complete without waiting on its own lease",
                    System.currentTimeMillis() - start < 1500);
            assertQueryEquals(1, "SELECT a FROM " + t + " WHERE id = 1");
            assertEquals(2, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME='" + t + "'"));
            executeUpdate("INSERT INTO " + t + " VALUES(2, 2)");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);
            assertEquals(0, table(t).getActiveLayoutLeases());
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void constructionExceptionDoesNotLeakLayoutLease() {
        String t = "R11B1_LEASE_CTOR";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, 1)");
            try {
                executeUpdate("DELETE FROM " + t + " LIMIT CAST('abc' AS INT)");
                fail("expected invalid limit expression failure");
            } catch (RuntimeException expected) {
            }
            Table table = table(t);
            assertEquals("failed yieldable constructor must not leak a lease", 0,
                    table.getActiveLayoutLeases());
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN c int DEFAULT 5");
            assertQueryEquals(5, "SELECT c FROM " + t + " WHERE id = 1");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void rollbackChangeTypeFailureIsPropagatedAndMarksTableUnavailable() throws Exception {
        final String t = "R11B1_LEASE_RBFAIL";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, n int)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, 1)");
            try (Connection c1 = getConnection(); Connection c2 = getConnection()) {
                c1.setAutoCommit(false);
                try (Statement s1 = c1.createStatement()) {
                    s1.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN n VARCHAR(20)");
                }
                try (Statement s2 = c2.createStatement()) {
                    s2.executeUpdate("INSERT INTO " + t + " VALUES(2, 'abc')");
                }
                boolean failed = false;
                try (Statement s1 = c1.createStatement()) {
                    s1.execute("ROLLBACK");
                } catch (Exception expected) {
                    failed = true;
                }
                assertTrue("rollback conversion failure must be propagated", failed);
                try (Statement s1 = c1.createStatement()) {
                    try (ResultSet r = s1.executeQuery("SELECT n FROM " + t)) {
                        r.next();
                        fail("table must be unavailable after failed layout rollback");
                    } catch (Exception expected) {
                        // explicit layout-unavailable error is expected
                    }
                }
            }
        } finally {
            try (Connection c = getConnection(); Statement s = c.createStatement()) {
                s.executeUpdate("SET AUTOCOMMIT TRUE");
                s.executeUpdate("DROP TABLE IF EXISTS " + t);
            } catch (Throwable ignore) {
            }
        }
    }

    @Test
    public void longYieldingSelectAndAlterDoNotDeadlock() throws Exception {
        final String t = "R11B1_LEASE_YIELD";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int, b varchar(20))");
            StringBuilder sql = new StringBuilder("INSERT INTO " + t + " VALUES");
            for (int i = 0; i < 2000; i++) {
                if (i > 0)
                    sql.append(',');
                sql.append('(').append(i).append(',').append(i).append(",'v").append(i)
                        .append("')");
            }
            executeUpdate(sql.toString());
            final CountDownLatch start = new CountDownLatch(1);
            final AtomicReference<Throwable> error = new AtomicReference<>();
            Thread queryThread = new Thread(() -> {
                try (Connection c = getConnection(); Statement s = c.createStatement()) {
                    start.await();
                    for (int i = 0; i < 30; i++) {
                        try (ResultSet r = s.executeQuery(
                                "SELECT COUNT(*) FROM " + t + " WHERE a >= 0 AND b LIKE 'v%'")) {
                            r.next();
                            if (r.getInt(1) != 2000) {
                                throw new AssertionError("bad count " + r.getInt(1));
                            }
                        }
                    }
                } catch (Throwable e) {
                    error.compareAndSet(null, e);
                }
            }, "r11b1-long-query");
            Thread alterThread = new Thread(() -> {
                try (Connection c = getConnection(); Statement s = c.createStatement()) {
                    start.await();
                    for (int i = 0; i < 10; i++) {
                        s.executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
                        s.executeUpdate("ALTER TABLE " + t + " DROP COLUMN x");
                    }
                } catch (Throwable e) {
                    error.compareAndSet(null, e);
                }
            }, "r11b1-long-alter");
            queryThread.setDaemon(true);
            alterThread.setDaemon(true);
            queryThread.start();
            alterThread.start();
            start.countDown();
            queryThread.join(30000);
            alterThread.join(30000);
            assertFalse("query did not finish", queryThread.isAlive());
            assertFalse("alter did not finish", alterThread.isAlive());
            if (error.get() != null) {
                throw new AssertionError("worker failed: " + error.get(), error.get());
            }
            assertQueryEquals(2000, "SELECT COUNT(*) FROM " + t);
            assertEquals(0, table(t).getActiveLayoutLeases());
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
