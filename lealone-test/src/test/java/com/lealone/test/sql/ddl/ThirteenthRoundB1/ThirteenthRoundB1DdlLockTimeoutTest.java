/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.ThirteenthRoundB1;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-13 Phase B1 DDL lock-timeout regressions: a LOCK_TIMEOUT before the table
 * layout is published must propagate the original timeout and leave the table
 * fully usable, instead of re-acquiring the publish gate in the rollback path
 * and permanently marking the untouched table layoutUnavailable.
 */
public class ThirteenthRoundB1DdlLockTimeoutTest extends TenthRoundDdlTestSupport {

    private static final int ROWS = 4000;

    private void createAndFill(String table) {
        executeUpdate("DROP TABLE IF EXISTS " + table);
        executeUpdate("CREATE TABLE " + table + "(id int primary key, a int, b int)");
        StringBuilder sb = new StringBuilder("INSERT INTO " + table + " VALUES");
        for (int i = 1; i <= ROWS; i++) {
            if (i > 1) {
                sb.append(',');
            }
            sb.append('(').append(i).append(',').append(i).append(',').append(i).append(')');
        }
        executeUpdate(sb.toString());
    }

    private Thread startLongQuery(Statement queryStmt, String table, CountDownLatch started,
            AtomicLong result, AtomicReference<Throwable> error) {
        Thread query = new Thread(() -> {
            try {
                started.countDown();
                try (ResultSet r = queryStmt
                        .executeQuery("SELECT COUNT(*) FROM " + table + " x, " + table + " y")) {
                    r.next();
                    result.set(r.getLong(1));
                }
            } catch (Throwable e) {
                error.compareAndSet(null, e);
            }
        }, "r13b1-ddl-long-query-" + table);
        query.setDaemon(true);
        query.start();
        return query;
    }

    private void awaitQueryLayoutLease(Table table, Thread query) throws Exception {
        long deadline = System.currentTimeMillis() + 10000;
        while (query.isAlive() && table.getActiveLayoutLeases() == 0
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(1);
        }
        assertTrue("long-running query must still be running",
                query.isAlive());
        assertTrue("expected an active layout lease held by the long-running query",
                table.getActiveLayoutLeases() > 0);
    }

    private void assertQueryFinishedCleanly(Thread query, AtomicLong result,
            AtomicReference<Throwable> error) throws Exception {
        query.join(30000);
        assertFalse("long-running query did not finish", query.isAlive());
        if (error.get() != null) {
            throw new AssertionError("long-running query failed: " + error.get(), error.get());
        }
        assertEquals(ROWS * (long) ROWS, result.get());
    }

    @Test
    public void addColumnLockTimeoutOnLongQueryLeaseLeavesTableUsable() throws Exception {
        final String t = "R13B1_DDL_ADD_TIMEOUT";
        createAndFill(t);
        Table table = table(t);
        try (Connection queryConn = getConnection();
                Statement queryStmt = queryConn.createStatement()) {
            final CountDownLatch started = new CountDownLatch(1);
            final AtomicLong result = new AtomicLong(-1);
            final AtomicReference<Throwable> error = new AtomicReference<>();
            Thread query = startLongQuery(queryStmt, t, started, result, error);
            started.await(5, TimeUnit.SECONDS);
            awaitQueryLayoutLease(table, query);
            try {
                executeUpdate("SET LOCK_TIMEOUT 100");
                try {
                    assertSqlFails("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7",
                            ErrorCode.LOCK_TIMEOUT_1);
                    assertTrue("ADD COLUMN timeout must happen while the query holds its lease",
                            query.isAlive());
                    assertNull("untouched table must not be marked layoutUnavailable",
                            table.getLayoutUnavailableError());
                    assertEquals("columns must be unchanged after pre-publish timeout", 3,
                            table.getColumns().length);
                    assertEquals(0, table.getVersion());
                } finally {
                    query.join(30000);
                }
                assertQueryFinishedCleanly(query, result, error);
                executeUpdate("SET LOCK_TIMEOUT 2000");
                assertNull(table.getLayoutUnavailableError());
                assertEquals(3, table.getColumns().length);
                assertEquals(ROWS, count("SELECT COUNT(*) FROM " + t));
                assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE id=1 AND a=1 AND b=1"));

                executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
                assertNull(table.getLayoutUnavailableError());
                assertEquals(4, table.getColumns().length);
                assertEquals(ROWS, count("SELECT COUNT(*) FROM " + t + " WHERE x=7"));
            } finally {
                if (query.isAlive()) {
                    query.join(10000);
                }
            }
        } finally {
            executeUpdate("SET LOCK_TIMEOUT 2000");
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void changeTypeLockTimeoutOnLongQueryLeaseLeavesTableUsable() throws Exception {
        final String t = "R13B1_DDL_CHGTYPE_TIMEOUT";
        createAndFill(t);
        Table table = table(t);
        try (Connection queryConn = getConnection();
                Statement queryStmt = queryConn.createStatement()) {
            final CountDownLatch started = new CountDownLatch(1);
            final AtomicLong result = new AtomicLong(-1);
            final AtomicReference<Throwable> error = new AtomicReference<>();
            Thread query = startLongQuery(queryStmt, t, started, result, error);
            started.await(5, TimeUnit.SECONDS);
            awaitQueryLayoutLease(table, query);
            try {
                executeUpdate("SET LOCK_TIMEOUT 100");
                try {
                    assertSqlFails(
                            "ALTER TABLE " + t + " ALTER COLUMN a SET DATA TYPE varchar(50)",
                            ErrorCode.LOCK_TIMEOUT_1);
                    assertTrue("CHANGE TYPE timeout must happen while the query holds its lease",
                            query.isAlive());
                    assertNull("untouched table must not be marked layoutUnavailable",
                            table.getLayoutUnavailableError());
                    assertEquals(3, table.getColumns().length);
                    assertEquals(Value.INT, table.getColumn("A").getType());
                    assertEquals(0, table.getVersion());
                } finally {
                    query.join(30000);
                }
                assertQueryFinishedCleanly(query, result, error);
                executeUpdate("SET LOCK_TIMEOUT 2000");
                assertNull(table.getLayoutUnavailableError());
                assertEquals(ROWS, count("SELECT COUNT(*) FROM " + t));
                assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=1"));

                executeUpdate(
                        "ALTER TABLE " + t + " ALTER COLUMN a SET DATA TYPE varchar(50)");
                assertNull(table.getLayoutUnavailableError());
                assertEquals(Value.STRING, table.getColumn("A").getType());
                assertEquals(ROWS, count("SELECT COUNT(*) FROM " + t));
                assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a='1'"));
            } finally {
                if (query.isAlive()) {
                    query.join(10000);
                }
            }
        } finally {
            executeUpdate("SET LOCK_TIMEOUT 2000");
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void dropColumnLockTimeoutOnLongQueryLeaseLeavesTableUsable() throws Exception {
        final String t = "R13B1_DDL_DROP_TIMEOUT";
        createAndFill(t);
        Table table = table(t);
        try (Connection queryConn = getConnection();
                Statement queryStmt = queryConn.createStatement()) {
            final CountDownLatch started = new CountDownLatch(1);
            final AtomicLong result = new AtomicLong(-1);
            final AtomicReference<Throwable> error = new AtomicReference<>();
            Thread query = startLongQuery(queryStmt, t, started, result, error);
            started.await(5, TimeUnit.SECONDS);
            awaitQueryLayoutLease(table, query);
            try {
                executeUpdate("SET LOCK_TIMEOUT 100");
                try {
                    assertSqlFails("ALTER TABLE " + t + " DROP COLUMN b",
                            ErrorCode.LOCK_TIMEOUT_1);
                    assertTrue("DROP COLUMN timeout must happen while the query holds its lease",
                            query.isAlive());
                    assertNull("untouched table must not be marked layoutUnavailable",
                            table.getLayoutUnavailableError());
                    assertEquals(3, table.getColumns().length);
                    assertNotNull(table.getColumn("B"));
                    assertEquals(0, table.getVersion());
                } finally {
                    query.join(30000);
                }
                assertQueryFinishedCleanly(query, result, error);
                executeUpdate("SET LOCK_TIMEOUT 2000");
                assertNull(table.getLayoutUnavailableError());
                assertEquals(ROWS, count("SELECT COUNT(*) FROM " + t));
                assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE b=1"));

                executeUpdate("ALTER TABLE " + t + " DROP COLUMN b");
                assertNull(table.getLayoutUnavailableError());
                assertEquals(2, table.getColumns().length);
                assertEquals(ROWS, count("SELECT COUNT(*) FROM " + t));
                assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=1"));
            } finally {
                if (query.isAlive()) {
                    query.join(10000);
                }
            }
        } finally {
            executeUpdate("SET LOCK_TIMEOUT 2000");
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
