/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.dml;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.db.api.Trigger;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Second-round DML audit regressions: wait/retry must retain the current row and must not fire
 * AFTER triggers on the intermediate wait/retry result.
 */
public class DmlWaitRetrySecondRoundAuditTest extends SqlAssertTestBase {

    public static class AfterRowCounter implements Trigger {
        static final AtomicInteger COUNT = new AtomicInteger();

        @Override
        public void init(Connection conn, String schemaName, String triggerName, String tableName,
                boolean before, int type) throws SQLException {
        }

        @Override
        public void fire(Connection conn, Object[] oldRow, Object[] newRow) throws SQLException {
            COUNT.incrementAndGet();
        }

        @Override
        public void close() throws SQLException {
        }

        @Override
        public void remove() throws SQLException {
        }
    }

    @Test(timeout = 30000)
    public void insertWaitRetainsRowAndFiresAfterTriggerOnce() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS dml_sr_ins");
        executeUpdate("CREATE TABLE dml_sr_ins(id int primary key, v int)");
        executeUpdate("CREATE TRIGGER dml_sr_ins_trig AFTER INSERT ON dml_sr_ins "
                + "FOR EACH ROW QUEUE 10 NOWAIT CALL \"" + AfterRowCounter.class.getName() + "\"");
        executeUpdate("INSERT INTO dml_sr_ins VALUES(1, 100)");
        AfterRowCounter.COUNT.set(0);
        Connection c1 = getConnection();
        try {
            c1.setAutoCommit(false);
            try (Statement s = c1.createStatement()) {
                s.executeUpdate("DELETE FROM dml_sr_ins WHERE id = 1");
            }
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Throwable> error = new AtomicReference<>();
            Thread t = new Thread(() -> {
                try (Connection c = getConnection(); Statement s = c.createStatement()) {
                    s.executeUpdate("INSERT INTO dml_sr_ins VALUES(1, 200)");
                } catch (Throwable e) {
                    error.set(e);
                } finally {
                    done.countDown();
                }
            });
            t.start();
            Thread.sleep(400);
            c1.commit();
            assertTrue("insert waiter hung", done.await(15, TimeUnit.SECONDS));
            assertNull("insert waiter failed: " + error.get(), error.get());
            assertQueryEquals(1L, "SELECT COUNT(*) FROM dml_sr_ins");
            assertQueryEquals(200, "SELECT v FROM dml_sr_ins WHERE id = 1");
            assertEquals("AFTER INSERT must fire once", 1, AfterRowCounter.COUNT.get());
        } finally {
            c1.close();
            executeUpdate("DROP TRIGGER IF EXISTS dml_sr_ins_trig");
            executeUpdate("DROP TABLE IF EXISTS dml_sr_ins");
        }
    }

    @Test(timeout = 30000)
    public void multiRowInsertWaitRetainsIndexAndDoesNotSkipRows() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS dml_sr_ins_multi");
        executeUpdate("CREATE TABLE dml_sr_ins_multi(id int primary key, v int)");
        executeUpdate("CREATE TRIGGER dml_sr_ins_multi_trig AFTER INSERT ON dml_sr_ins_multi "
                + "FOR EACH ROW QUEUE 10 NOWAIT CALL \"" + AfterRowCounter.class.getName() + "\"");
        executeUpdate("INSERT INTO dml_sr_ins_multi VALUES(1, 100)");
        AfterRowCounter.COUNT.set(0);
        Connection c1 = getConnection();
        try {
            c1.setAutoCommit(false);
            try (Statement s = c1.createStatement()) {
                s.executeUpdate("DELETE FROM dml_sr_ins_multi WHERE id = 1");
            }
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Throwable> error = new AtomicReference<>();
            AtomicInteger updated = new AtomicInteger(-1);
            Thread t = new Thread(() -> {
                try (Connection c = getConnection(); Statement s = c.createStatement()) {
                    updated.set(s.executeUpdate(
                            "INSERT INTO dml_sr_ins_multi VALUES(1, 200), (2, 300)"));
                } catch (Throwable e) {
                    error.set(e);
                } finally {
                    done.countDown();
                }
            });
            t.start();
            Thread.sleep(400);
            c1.commit();
            assertTrue("insert waiter hung", done.await(15, TimeUnit.SECONDS));
            assertNull("insert waiter failed: " + error.get(), error.get());
            assertEquals(2, updated.get());
            assertQueryEquals(2L, "SELECT COUNT(*) FROM dml_sr_ins_multi");
            assertQueryEquals(200, "SELECT v FROM dml_sr_ins_multi WHERE id = 1");
            assertQueryEquals(300, "SELECT v FROM dml_sr_ins_multi WHERE id = 2");
            assertEquals("AFTER INSERT must fire once per row", 2, AfterRowCounter.COUNT.get());
        } finally {
            c1.close();
            executeUpdate("DROP TRIGGER IF EXISTS dml_sr_ins_multi_trig");
            executeUpdate("DROP TABLE IF EXISTS dml_sr_ins_multi");
        }
    }

    @Test(timeout = 30000)
    public void updateWaitRetainsRowAndFiresAfterTriggerOnce() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS dml_sr_upd");
        executeUpdate("CREATE TABLE dml_sr_upd(id int primary key, u int unique)");
        executeUpdate("CREATE TRIGGER dml_sr_upd_trig AFTER UPDATE ON dml_sr_upd "
                + "FOR EACH ROW QUEUE 10 NOWAIT CALL \"" + AfterRowCounter.class.getName() + "\"");
        executeUpdate("INSERT INTO dml_sr_upd VALUES(1, 10), (2, 20)");
        AfterRowCounter.COUNT.set(0);
        Connection c1 = getConnection();
        try {
            c1.setAutoCommit(false);
            try (Statement s = c1.createStatement()) {
                s.executeUpdate("DELETE FROM dml_sr_upd WHERE id = 2");
            }
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Throwable> error = new AtomicReference<>();
            Thread t = new Thread(() -> {
                try (Connection c = getConnection(); Statement s = c.createStatement()) {
                    s.executeUpdate("UPDATE dml_sr_upd SET u = 20 WHERE id = 1");
                } catch (Throwable e) {
                    error.set(e);
                } finally {
                    done.countDown();
                }
            });
            t.start();
            Thread.sleep(400);
            c1.commit();
            assertTrue("update waiter hung", done.await(15, TimeUnit.SECONDS));
            assertNull("update waiter failed: " + error.get(), error.get());
            assertQueryEquals(20, "SELECT u FROM dml_sr_upd WHERE id = 1");
            assertQueryEquals(1L, "SELECT COUNT(*) FROM dml_sr_upd");
            assertEquals("AFTER UPDATE must fire once", 1, AfterRowCounter.COUNT.get());
        } finally {
            c1.close();
            executeUpdate("DROP TRIGGER IF EXISTS dml_sr_upd_trig");
            executeUpdate("DROP TABLE IF EXISTS dml_sr_upd");
        }
    }

    @Test(timeout = 30000)
    public void copyFromWaitRetainsCurrentRow() throws Exception {
        Path d = Files.createTempDirectory(Path.of("/tmp/opencode"), "copy_sr_wait_");
        Path in = d.resolve("in.txt");
        executeUpdate("DROP TABLE IF EXISTS dml_sr_copy");
        executeUpdate("CREATE TABLE dml_sr_copy(id int primary key, v int)");
        executeUpdate("INSERT INTO dml_sr_copy VALUES(9, 900)");
        Files.writeString(in, "1\t111\n2\t222\n", StandardCharsets.UTF_8);
        Connection c1 = getConnection();
        try {
            c1.setAutoCommit(false);
            try (Statement s = c1.createStatement()) {
                s.executeUpdate("DELETE FROM dml_sr_copy WHERE id = 1");
            }
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Throwable> error = new AtomicReference<>();
            AtomicInteger updated = new AtomicInteger(-1);
            Thread t = new Thread(() -> {
                try (Connection c = getConnection(); Statement s = c.createStatement()) {
                    updated.set(s.executeUpdate("COPY dml_sr_copy FROM '" + in
                            + "' WITH (FORMAT text)"));
                } catch (Throwable e) {
                    error.set(e);
                } finally {
                    done.countDown();
                }
            });
            t.start();
            Thread.sleep(400);
            c1.commit();
            assertTrue("copy waiter hung", done.await(15, TimeUnit.SECONDS));
            assertNull("copy waiter failed: " + error.get(), error.get());
            assertEquals(2, updated.get());
            assertQueryEquals(3L, "SELECT COUNT(*) FROM dml_sr_copy");
            assertQueryEquals(111, "SELECT v FROM dml_sr_copy WHERE id = 1");
            assertQueryEquals(222, "SELECT v FROM dml_sr_copy WHERE id = 2");
            assertQueryEquals(900, "SELECT v FROM dml_sr_copy WHERE id = 9");
        } finally {
            c1.close();
            executeUpdate("DROP TABLE IF EXISTS dml_sr_copy");
            Files.deleteIfExists(in);
            Files.deleteIfExists(d);
        }
    }
}
