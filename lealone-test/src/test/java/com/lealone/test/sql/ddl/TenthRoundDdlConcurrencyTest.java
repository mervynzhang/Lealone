/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.db.row.Row;
import com.lealone.db.table.Table;

/**
 * Tenth-round concurrent DDL/DML regression: one connection repeatedly adds
 * and drops a column while another runs SELECT/UPDATE. Layout publication is
 * gated against statement layout leases, and alterRowsIfNeeded uses the
 * entry-captured target version.
 */
public class TenthRoundDdlConcurrencyTest extends TenthRoundDdlTestSupport {

    @Test
    public void concurrentAlterAndDmlStaysStable() throws Exception {
        String t = "T10_CONC";
        final int alterIters = 120;
        final int dmlIters = alterIters * 3;
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, a int, b varchar(20))");
        StringBuilder sql = new StringBuilder("INSERT INTO " + t + " VALUES");
        for (int i = 0; i < 20; i++) {
            if (i > 0) {
                sql.append(',');
            }
            sql.append('(').append(i).append(',').append(i).append(",'v").append(i).append("')");
        }
        executeUpdate(sql.toString());
        final CountDownLatch start = new CountDownLatch(1);
        final AtomicReference<Throwable> alterError = new AtomicReference<>();
        final AtomicReference<Throwable> dmlError = new AtomicReference<>();
        Thread alterThread = new Thread(() -> {
            try (Connection c = getConnection(); Statement s = c.createStatement()) {
                start.await();
                for (int i = 0; i < alterIters; i++) {
                    s.executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
                    s.executeUpdate("ALTER TABLE " + t + " DROP COLUMN x");
                }
            } catch (Throwable e) {
                alterError.compareAndSet(null, e);
            }
        }, "t10-alter");
        Thread dmlThread = new Thread(() -> {
            try (Connection c = getConnection(); Statement s = c.createStatement()) {
                start.await();
                for (int i = 0; i < dmlIters; i++) {
                    try (ResultSet r = s
                            .executeQuery("SELECT id,a,b FROM " + t + " ORDER BY id")) {
                        int rows = 0;
                        while (r.next()) {
                            r.getInt(1);
                            r.getInt(2);
                            if (r.getString(3) == null) {
                                throw new RuntimeException("unexpected null b");
                            }
                            rows++;
                        }
                        if (rows != 20) {
                            throw new RuntimeException("unexpected row count: " + rows);
                        }
                    }
                    if (i % 2 == 0) {
                        int updated = s.executeUpdate(
                                "UPDATE " + t + " SET a = a + 1 WHERE id = " + (i % 20));
                        if (updated != 1) {
                            throw new RuntimeException("unexpected update count: " + updated);
                        }
                    } else if (i % 7 == 0) {
                        try (ResultSet r = s.executeQuery("SELECT * FROM " + t + " ORDER BY id")) {
                            int cols = r.getMetaData().getColumnCount();
                            int rows = 0;
                            while (r.next()) {
                                for (int j = 1; j <= cols; j++) {
                                    r.getObject(j);
                                }
                                rows++;
                            }
                            if (rows != 20) {
                                throw new RuntimeException("unexpected wildcard row count: " + rows);
                            }
                        }
                    } else {
                        assertQueryCount(s, "SELECT COUNT(*) FROM " + t, 20);
                    }
                }
            } catch (Throwable e) {
                dmlError.compareAndSet(null, e);
            }
        }, "t10-dml");
        alterThread.setDaemon(true);
        dmlThread.setDaemon(true);
        alterThread.start();
        dmlThread.start();
        start.countDown();
        alterThread.join(TimeUnit.SECONDS.toMillis(60));
        dmlThread.join(TimeUnit.SECONDS.toMillis(60));
        try {
            assertFalse("alter thread did not finish (possible deadlock)", alterThread.isAlive());
            assertFalse("dml thread did not finish (possible deadlock)", dmlThread.isAlive());
            if (alterError.get() != null) {
                throw new AssertionError("ALTER worker failed: " + alterError.get(), alterError.get());
            }
            if (dmlError.get() != null) {
                throw new AssertionError("DML worker failed: " + dmlError.get(), dmlError.get());
            }
            assertQueryEquals(20, "SELECT COUNT(*) FROM " + t);
            assertQueryEquals(20, "SELECT COUNT(*) FROM " + t + " WHERE b IS NOT NULL");
            assertEquals(3, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME='" + t + "'"));
            // Materialize all rows to the final (3-column) layout.
            try (ResultSet r = stmt.executeQuery("SELECT id,a,b FROM " + t + " ORDER BY id")) {
                int rows = 0;
                while (r.next()) {
                    rows++;
                }
                assertEquals(20, rows);
            }
            Table table = table(t);
            List<Row> rows = rowsWithoutAlter(table);
            assertEquals(20, rows.size());
            for (Row row : rows) {
                assertEquals("final physical rows must match the 3-column layout", 3,
                        row.getColumns().length);
            }
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    private static void assertQueryCount(Statement s, String sql, int expected) throws Exception {
        try (ResultSet r = s.executeQuery(sql)) {
            if (!r.next() || r.getInt(1) != expected) {
                throw new RuntimeException("unexpected count for " + sql);
            }
        }
    }
}
