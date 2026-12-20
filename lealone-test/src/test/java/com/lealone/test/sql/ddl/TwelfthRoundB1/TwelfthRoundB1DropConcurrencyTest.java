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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-12 Phase B1 Critical DROP TABLE/DROP INDEX/TRUNCATE concurrency
 * regressions: destructive DDL must drain active statement layout leases and
 * reject uncommitted writers/active RR readers instead of destroying maps or
 * losing committed writes.
 */
public class TwelfthRoundB1DropConcurrencyTest extends TenthRoundDdlTestSupport {

    private static int queryInt(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getInt(1);
        }
    }

    @Test
    public void dropTableWaitsActiveSelectAndKeepsCorrectCount() throws Exception {
        final String t = "R12B1_DROP_SEL";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
        executeUpdate("CREATE INDEX R12B1_DROP_SEL_IDX ON " + t + "(v)");
        StringBuilder sb = new StringBuilder("INSERT INTO " + t + " VALUES");
        for (int i = 1; i <= 3000; i++) {
            if (i > 1) {
                sb.append(',');
            }
            sb.append('(').append(i).append(',').append(i).append(')');
        }
        executeUpdate(sb.toString());
        try (Connection qc = getConnection(); Connection dc = getConnection();
                Statement qs = qc.createStatement(); Statement ds = dc.createStatement()) {
            final CountDownLatch started = new CountDownLatch(1);
            final AtomicInteger count = new AtomicInteger(-1);
            final AtomicReference<Throwable> error = new AtomicReference<>();
            Thread query = new Thread(() -> {
                try {
                    started.countDown();
                    count.set(queryInt(qs,
                            "SELECT COUNT(*) FROM " + t + " a, " + t + " b WHERE a.v=b.v"));
                } catch (Throwable e) {
                    error.compareAndSet(null, e);
                }
            }, "r12b1-drop-select");
            query.setDaemon(true);
            query.start();
            started.await(5, TimeUnit.SECONDS);
            Thread.sleep(20);
            ds.executeUpdate("DROP TABLE " + t);
            query.join(15000);
            assertFalse("query did not finish", query.isAlive());
            if (error.get() != null) {
                throw new AssertionError("query failed: " + error.get(), error.get());
            }
            assertEquals("concurrent SELECT must see baseline count", 3000, count.get());
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void dropIndexWaitsActiveSelectAndKeepsCorrectCount() throws Exception {
        final String t = "R12B1_DROPIDX_SEL";
        final String idx = "R12B1_DROPIDX_SEL_IDX";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
        executeUpdate("CREATE INDEX " + idx + " ON " + t + "(v)");
        StringBuilder sb = new StringBuilder("INSERT INTO " + t + " VALUES");
        for (int i = 1; i <= 3000; i++) {
            if (i > 1) {
                sb.append(',');
            }
            sb.append('(').append(i).append(',').append(i % 1000).append(')');
        }
        executeUpdate(sb.toString());
        try (Connection qc = getConnection(); Connection dc = getConnection();
                Statement qs = qc.createStatement(); Statement ds = dc.createStatement()) {
            final CountDownLatch started = new CountDownLatch(1);
            final AtomicInteger count = new AtomicInteger(-1);
            final AtomicReference<Throwable> error = new AtomicReference<>();
            Thread query = new Thread(() -> {
                try {
                    started.countDown();
                    count.set(queryInt(qs,
                            "SELECT COUNT(*) FROM " + t + " a, " + t + " b WHERE a.v=b.v"));
                } catch (Throwable e) {
                    error.compareAndSet(null, e);
                }
            }, "r12b1-dropidx-select");
            query.setDaemon(true);
            query.start();
            started.await(5, TimeUnit.SECONDS);
            Thread.sleep(20);
            ds.executeUpdate("DROP INDEX " + idx);
            query.join(15000);
            assertFalse("query did not finish", query.isAlive());
            if (error.get() != null) {
                throw new AssertionError("query failed: " + error.get(), error.get());
            }
            // 1000 distinct v values, 3 rows each => 1000 * 3 * 3
            assertEquals("concurrent SELECT must see baseline count", 9000, count.get());
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void dropTableRejectsUncommittedWriterAndKeepsCommittedRows() throws Exception {
        final String t = "R12B1_DROP_WR";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
        try (Connection c1 = getConnection(); Connection c2 = getConnection();
                Statement s1 = c1.createStatement(); Statement s2 = c2.createStatement()) {
            c1.setAutoCommit(false);
            s1.executeUpdate("INSERT INTO " + t + " VALUES(2,20)");
            boolean rejected = false;
            try {
                s2.executeUpdate("DROP TABLE " + t);
            } catch (SQLException expected) {
                rejected = true;
            }
            assertTrue("DROP TABLE must reject an active uncommitted writer", rejected);
            c1.commit();
            c1.setAutoCommit(true);
            assertEquals("writer row must not be lost", 2, queryInt(s2, "SELECT COUNT(*) FROM " + t));
            executeUpdate("DROP TABLE " + t);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void dropIndexRejectsUncommittedWriterAndKeepsIndexUsable() throws Exception {
        final String t = "R12B1_DROPIDX_WR";
        final String idx = "R12B1_DROPIDX_WR_IDX";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
        executeUpdate("CREATE INDEX " + idx + " ON " + t + "(v)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
        try (Connection c1 = getConnection(); Connection c2 = getConnection();
                Statement s1 = c1.createStatement(); Statement s2 = c2.createStatement()) {
            c1.setAutoCommit(false);
            s1.executeUpdate("INSERT INTO " + t + " VALUES(2,20)");
            boolean rejected = false;
            try {
                s2.executeUpdate("DROP INDEX " + idx);
            } catch (SQLException expected) {
                rejected = true;
            }
            assertTrue("DROP INDEX must reject an active uncommitted writer", rejected);
            c1.commit();
            c1.setAutoCommit(true);
            assertEquals(1, queryInt(s2, "SELECT COUNT(*) FROM " + t + " WHERE v=20"));
            executeUpdate("DROP INDEX " + idx);
            assertEquals(1, queryInt(s2, "SELECT COUNT(*) FROM " + t + " WHERE v=20"));
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void truncateWaitsActiveSelectAndRejectsActiveRrReader() throws Exception {
        final String t = "R12B1_TRUNC_RR";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,10),(2,20)");
        try (Connection rr = getConnection(); Connection ddl = getConnection();
                Statement rrStmt = rr.createStatement(); Statement ddlStmt = ddl.createStatement()) {
            rrStmt.executeUpdate("SET TRANSACTION_ISOLATION_LEVEL 4");
            rr.setAutoCommit(false);
            assertEquals(2, queryInt(rrStmt, "SELECT COUNT(*) FROM " + t));
            boolean rejected = false;
            try {
                ddlStmt.executeUpdate("TRUNCATE TABLE " + t);
            } catch (SQLException expected) {
                rejected = true;
            }
            assertTrue("TRUNCATE must protect active RR reader", rejected);
            assertEquals("RR reader must still see rows", 2,
                    queryInt(rrStmt, "SELECT COUNT(*) FROM " + t));
            rr.rollback();
            rr.setAutoCommit(true);
            ddlStmt.executeUpdate("TRUNCATE TABLE " + t);
            assertEquals(0, queryInt(ddlStmt, "SELECT COUNT(*) FROM " + t));
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void dropSchemaWaitsActiveSelectAndRecreatesCleanly() throws Exception {
        final String schema = "R12B1_DROP_SCHEMA";
        final String t = schema + ".T";
        try {
            executeUpdate("DROP SCHEMA IF EXISTS " + schema);
        } catch (Throwable ignore) {
        }
        executeUpdate("CREATE SCHEMA " + schema);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
            executeUpdate("CREATE INDEX " + schema + ".IDX ON " + t + "(v)");
            StringBuilder sb = new StringBuilder("INSERT INTO " + t + " VALUES");
            for (int i = 1; i <= 200; i++) {
                if (i > 1) {
                    sb.append(',');
                }
                sb.append('(').append(i).append(',').append(i % 20).append(')');
            }
            executeUpdate(sb.toString());
            try (Connection qc = getConnection(); Connection dc = getConnection();
                    Statement qs = qc.createStatement(); Statement ds = dc.createStatement()) {
                final CountDownLatch started = new CountDownLatch(1);
                final AtomicInteger count = new AtomicInteger(-1);
                final AtomicReference<Throwable> error = new AtomicReference<>();
                Thread query = new Thread(() -> {
                    try {
                        started.countDown();
                        count.set(queryInt(qs,
                                "SELECT COUNT(*) FROM " + t + " a, " + t + " b WHERE a.v=b.v"));
                    } catch (Throwable e) {
                        error.compareAndSet(null, e);
                    }
                }, "r12b1-drop-schema-select");
                query.setDaemon(true);
                query.start();
                started.await(5, TimeUnit.SECONDS);
                Thread.sleep(20);
                ds.executeUpdate("DROP SCHEMA " + schema);
                query.join(15000);
                assertFalse("query did not finish", query.isAlive());
                if (error.get() != null) {
                    throw new AssertionError("query failed: " + error.get(), error.get());
                }
                // 20 distinct v values, 10 rows each => 20 * 10 * 10
                assertEquals(2000, count.get());
            }
            executeUpdate("CREATE SCHEMA " + schema);
            executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE v=10"));
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            try {
                executeUpdate("DROP SCHEMA IF EXISTS " + schema);
            } catch (Throwable ignore) {
            }
        }
    }
}
