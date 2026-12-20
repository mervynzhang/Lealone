/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.ThirteenthRoundB1;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.lock.Lock;
import com.lealone.db.row.Row;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.SessionStatus;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.storage.page.IPageReference;
import com.lealone.storage.page.PageListener;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-13 Phase B1 Critical/High regressions:
 * - WAITING statement restart repair must not corrupt rows rolled back later
 *   by the waiting transaction (rollback-safe layout evidence).
 * - A page whose persisted metaVersion claims target layout while a row is
 *   still at its old layout must recover by history inference (length change,
 *   equal-length CHANGE TYPE and same-Value-type DECIMAL scale change).
 * - Re-acquiring released layout leases must compare versions under the
 *   acquired lease so a concurrent DDL publish cannot slip through.
 */
public class ThirteenthRoundB1LayoutDurabilityTest extends TenthRoundDdlTestSupport {

    private static int queryInt(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getInt(1);
        }
    }

    private static Row rowById(List<Row> rows, long id) {
        for (Row row : rows) {
            if (row.getKey() == id) {
                return row;
            }
        }
        throw new AssertionError("row not found: " + id);
    }

    /**
     * Emulate a persisted stale page metaVersion that claims every row on the
     * page is already at targetVersion while per-row in-memory evidence is
     * lost (as after a restart).
     */
    private void simulateStaleTargetPageMeta(Table table, List<Row> rows, int targetVersion)
            throws Exception {
        Map<Long, Integer> map = metaMap(table);
        map.clear();
        for (Row row : rows) {
            Object lockObject = row.getLock();
            if (lockObject == null) {
                continue;
            }
            if (lockObject.getClass().getName().endsWith("RowPageLock")) {
                Field field = lockObject.getClass().getDeclaredField("rowMetaVersion");
                field.setAccessible(true);
                field.setInt(lockObject, -1);
            }
            try {
                Lock lock = (Lock) lockObject;
                PageListener listener = lock.getPageListener();
                if (listener != null) {
                    IPageReference ref = listener.getPageReference();
                    if (ref != null) {
                        ref.setMetaVersion(targetVersion);
                    }
                }
            } catch (RuntimeException ignore) {
                // best effort evidence corruption
            }
        }
    }

    @Test
    public void waitingStatementRestartRepairRollsBackCleanly() throws Exception {
        final String t = "R13B1_WAIT_RB";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, a int)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,1),(2,2)");
        final AtomicReference<Throwable> waiterError = new AtomicReference<>();
        final AtomicInteger waiterUpdated = new AtomicInteger(-1);
        try (Connection c1 = getConnection(); Connection c2 = getConnection();
                Statement s1 = c1.createStatement()) {
            c1.setAutoCommit(false);
            c2.setAutoCommit(false);
            try (Statement s2 = c2.createStatement()) {
                // c2's prior statement in the same transaction owns row id=2
                // and still has an old-layout undo record for it.
                s2.executeUpdate("UPDATE " + t + " SET a=22 WHERE id=2");
            }
            s1.executeUpdate("UPDATE " + t + " SET a=10 WHERE id=1");
            final ServerSession waiterSession = (ServerSession) ((JdbcConnection) c2).getSession();
            Thread waiter = new Thread(() -> {
                try {
                    try (Statement s2 = c2.createStatement()) {
                        waiterUpdated.set(s2.executeUpdate(
                                "UPDATE " + t + " SET a=11 WHERE id=1"));
                    }
                } catch (Throwable e) {
                    waiterError.compareAndSet(null, e);
                }
            }, "r13b1-wait-rb");
            waiter.setDaemon(true);
            waiter.start();
            long deadline = System.currentTimeMillis() + 5000;
            while (waiter.isAlive() && System.currentTimeMillis() < deadline
                    && waiterSession.getStatus() != SessionStatus.WAITING) {
                Thread.sleep(5);
            }
            Thread.sleep(50);
            assertTrue("waiter did not reach WAITING", waiterSession.getStatus() == SessionStatus.WAITING);
            // DDL runs while both rows are locked by active transactions.
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
            CountDownLatch released = new CountDownLatch(1);
            Thread releaser = new Thread(() -> {
                try {
                    released.countDown();
                    c1.commit();
                } catch (Throwable e) {
                    waiterError.compareAndSet(null, e);
                }
            }, "r13b1-releaser");
            releaser.setDaemon(true);
            releaser.start();
            released.await(5, TimeUnit.SECONDS);
            waiter.join(15000);
            releaser.join(5000);
            assertFalse("waiting statement did not finish", waiter.isAlive());
            if (waiterError.get() != null) {
                throw new AssertionError("waiting statement failed: " + waiterError.get(),
                        waiterError.get());
            }
            assertEquals(1, waiterUpdated.get());
            c1.setAutoCommit(true);
            // Explicitly roll back the waiting transaction: prior UPDATE id=2
            // and waiter UPDATE id=1 are undone, while the ADD COLUMN layout
            // must remain consistent (row id=2 gets its default x=7 lazily).
            c2.rollback();
            c2.setAutoCommit(true);
            assertEquals(2, count("SELECT COUNT(*) FROM " + t + " WHERE x=7"));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE id=1 AND a=10 AND x=7"));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE id=2 AND a=2 AND x=7"));
            Table table = table(t);
            for (Row row : rowsWithoutAlter(table)) {
                assertEquals("rolled back rows must be converted to [id,a,x]", 3,
                        row.getColumns().length);
            }
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void stalePageMetaRecoversSkippedRowAfterAddColumn() throws Exception {
        final String t = "R13B1_STALE_ADD";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, a int)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,1),(2,2)");
        try (Connection c1 = getConnection(); Statement s1 = c1.createStatement()) {
            c1.setAutoCommit(false);
            s1.executeUpdate("UPDATE " + t + " SET a=22 WHERE id=2");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
            c1.commit();
            c1.setAutoCommit(true);
            Table table = table(t);
            int targetVersion = table.getVersion();
            List<Row> rows = rowsWithoutAlter(table);
            assertEquals(2, rowById(rows, 2).getColumns().length);
            simulateStaleTargetPageMeta(table, rows, targetVersion);
            assertEquals(7, count("SELECT x FROM " + t + " WHERE id=2"));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE id=2 AND a=22 AND x=7"));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE id=1 AND a=1 AND x=7"));
            for (Row row : rowsWithoutAlter(table)) {
                assertEquals("stale page meta row must be materialized", 3,
                        row.getColumns().length);
            }
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void stalePageMetaRecoversSkippedRowAfterEqualLengthChangeType() throws Exception {
        final String t = "R13B1_STALE_CT";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,100),(2,200)");
        try (Connection c1 = getConnection(); Statement s1 = c1.createStatement()) {
            c1.setAutoCommit(false);
            s1.executeUpdate("UPDATE " + t + " SET v=999 WHERE id=2");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN v BIGINT");
            // Force lazy materialization of row id=1 while row id=2 is still
            // locked by c1: row id=1 becomes LONG, row id=2 must stay INT and
            // the page metaVersion must not be advanced to target.
            assertEquals(100L, count("SELECT v FROM " + t + " WHERE id=1"));
            c1.commit();
            c1.setAutoCommit(true);
            Table table = table(t);
            List<Row> rows = rowsWithoutAlter(table);
            assertEquals(2, rowById(rows, 1).getColumns().length);
            assertEquals(2, rowById(rows, 2).getColumns().length);
            assertEquals(Value.INT, rowById(rows, 2).getColumns()[1].getType());
            assertEquals(Value.LONG, rowById(rows, 1).getColumns()[1].getType());
            int pageVersion = 0;
            for (Row row : rows) {
                Lock lock = (Lock) row.getLock();
                PageListener listener = lock == null ? null : lock.getPageListener();
                IPageReference ref = listener == null ? null : listener.getPageReference();
                if (ref != null) {
                    pageVersion = Math.max(pageVersion, ref.getMetaVersion());
                }
            }
            assertTrue("page metaVersion must not advance while an old-layout row was skipped",
                    pageVersion < table.getVersion());
            simulateStaleTargetPageMeta(table, rows, table.getVersion());
            Object v2 = queryObject("SELECT v FROM " + t + " WHERE id=2");
            assertTrue("expected BIGINT/Long value after recovery but was " + v2 + " ("
                    + (v2 == null ? "null" : v2.getClass().getName()) + ")",
                    v2 instanceof Long && ((Long) v2).longValue() == 999L);
            Object v1 = queryObject("SELECT v FROM " + t + " WHERE id=1");
            assertTrue("expected BIGINT/Long value but was " + v1,
                    v1 instanceof Long && ((Long) v1).longValue() == 100L);
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE v=999"));
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void waitingStatementReacquireRacesConcurrentLayoutChange() throws Exception {
        final String t = "R13B1_TOCTOU";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        for (int iter = 0; iter < 8; iter++) {
            final String tt = t + "_" + iter;
            executeUpdate("DROP TABLE IF EXISTS " + tt);
            executeUpdate("CREATE TABLE " + tt + "(id int primary key, a int)");
            executeUpdate("INSERT INTO " + tt + " VALUES(1,1),(2,2)");
            final AtomicReference<Throwable> error = new AtomicReference<>();
            final AtomicInteger waiterUpdated = new AtomicInteger(-1);
            final CountDownLatch ddl2Go = new CountDownLatch(1);
            final CountDownLatch ddl2Done = new CountDownLatch(1);
            try (Connection c1 = getConnection(); Connection c2 = getConnection();
                    Connection ddl2Conn = getConnection()) {
                c1.setAutoCommit(false);
                c2.setAutoCommit(false);
                try (Statement s2 = c2.createStatement()) {
                    s2.executeUpdate("UPDATE " + tt + " SET a=22 WHERE id=2");
                }
                try (Statement s1 = c1.createStatement()) {
                    s1.executeUpdate("UPDATE " + tt + " SET a=10 WHERE id=1");
                }
                final ServerSession waiterSession = (ServerSession) ((JdbcConnection) c2)
                        .getSession();
                Thread waiter = new Thread(() -> {
                    try (Statement s2 = c2.createStatement()) {
                        waiterUpdated.set(s2.executeUpdate(
                                "UPDATE " + tt + " SET a=11 WHERE id=1"));
                    } catch (Throwable e) {
                        error.compareAndSet(null, e);
                    }
                }, "r13b1-toctou-waiter-" + iter);
                waiter.setDaemon(true);
                waiter.start();
                long deadline = System.currentTimeMillis() + 5000;
                while (waiter.isAlive() && System.currentTimeMillis() < deadline
                        && waiterSession.getStatus() != SessionStatus.WAITING) {
                    Thread.sleep(5);
                }
                Thread.sleep(20);
                // First layout change while the statement waits.
                executeUpdate("ALTER TABLE " + tt + " ADD COLUMN x int DEFAULT 7");
                Thread ddl2 = new Thread(() -> {
                    try {
                        ddl2Go.await(5, TimeUnit.SECONDS);
                        try (Statement s = ddl2Conn.createStatement()) {
                            s.executeUpdate("ALTER TABLE " + tt
                                    + " ADD COLUMN y int DEFAULT 9");
                        }
                    } catch (Throwable e) {
                        error.compareAndSet(null, e);
                    } finally {
                        ddl2Done.countDown();
                    }
                }, "r13b1-toctou-ddl2-" + iter);
                ddl2.setDaemon(true);
                ddl2.start();
                CountDownLatch commitGo = new CountDownLatch(1);
                Thread committer = new Thread(() -> {
                    try {
                        commitGo.await(5, TimeUnit.SECONDS);
                        c1.commit();
                    } catch (Throwable e) {
                        error.compareAndSet(null, e);
                    }
                }, "r13b1-toctou-commit-" + iter);
                committer.setDaemon(true);
                committer.start();
                commitGo.countDown();
                ddl2Go.countDown();
                waiter.join(15000);
                ddl2.join(15000);
                committer.join(5000);
                assertFalse("waiter hung in iteration " + iter, waiter.isAlive());
                assertFalse("ddl2 hung in iteration " + iter, ddl2.isAlive());
                assertTrue("ddl2 did not complete in iteration " + iter,
                        ddl2Done.await(1, TimeUnit.SECONDS));
                if (error.get() != null) {
                    throw new AssertionError("iteration " + iter + " failed: " + error.get(),
                            error.get());
                }
                assertEquals("iteration " + iter, 1, waiterUpdated.get());
                c1.setAutoCommit(true);
                c2.commit();
                c2.setAutoCommit(true);
                assertEquals("iteration " + iter, 2, count("SELECT COUNT(*) FROM " + tt));
                assertEquals("iteration " + iter, 2,
                        count("SELECT COUNT(*) FROM " + tt + " WHERE x=7 AND y=9"));
                assertEquals("iteration " + iter, 1,
                        count("SELECT COUNT(*) FROM " + tt + " WHERE id=1 AND a=11 AND x=7 AND y=9"));
                assertEquals("iteration " + iter, 1,
                        count("SELECT COUNT(*) FROM " + tt + " WHERE id=2 AND a=22 AND x=7 AND y=9"));
                executeUpdate("DROP TABLE " + tt);
            } finally {
                executeUpdate("SET AUTOCOMMIT TRUE");
                executeUpdate("DROP TABLE IF EXISTS " + tt);
            }
        }
    }
}
