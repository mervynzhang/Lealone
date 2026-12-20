/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db.SeventeenthRoundTdo;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.lealone.db.ConnectionSetting;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Round-17 deferred row race regression: concurrent inserts into tables with
 * non-ADD alter history must never duplicate-insert the same deferred history
 * key when a previous history-row add is still asynchronously in flight, and
 * SessionSession.unlockAll must tolerate lock-list mutation from handlers.
 */
public class SeventeenthRoundTdoDeferredRowRaceTest extends SqlAssertTestBase {

    public SeventeenthRoundTdoDeferredRowRaceTest() {
        super();
        addConnectionParameter(ConnectionSetting.SCHEDULER_COUNT, "4");
    }

    @Test(timeout = 120000)
    public void concurrentInsertWithNonAddHistoryDoesNotDuplicateDeferredRows() throws Exception {
        final String[] tables = { "R17_DRR_T0", "R17_DRR_T1", "R17_DRR_T2" };
        for (String t : tables) {
            executeUpdate("DROP TABLE IF EXISTS " + t);
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int)");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN b int DEFAULT 7");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN a");
        }
        final int threads = 6;
        final int perThread = 40;
        final CountDownLatch start = new CountDownLatch(1);
        final ArrayList<Throwable> errors = new ArrayList<>();
        final AtomicInteger ok = new AtomicInteger();
        Thread[] ts = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            final int ti = t;
            final String table = tables[t % tables.length];
            final int base = 1000 + t * 1000;
            ts[t] = new Thread(() -> {
                try (Connection c = DriverManager.getConnection(getURL());
                        PreparedStatement ps = c.prepareStatement(
                                "INSERT INTO " + table + "(id,b) VALUES(?,?)")) {
                    c.setAutoCommit(true);
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        ps.setInt(1, base + i);
                        ps.setInt(2, i);
                        ps.executeUpdate();
                        ok.incrementAndGet();
                    }
                } catch (Throwable e) {
                    synchronized (errors) {
                        errors.add(e);
                    }
                }
            });
            ts[t].start();
        }
        start.countDown();
        for (Thread t : ts) {
            t.join(60000);
        }
        assertTrue("insert errors: " + errors, errors.isEmpty());
        assertEquals(threads * perThread, ok.get());
        int count = 0;
        for (String t : tables) {
            count += ((Number) queryObject("SELECT COUNT(*) FROM " + t)).intValue();
        }
        assertEquals(threads * perThread, count);
        int deferred = ((Number) queryObject(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY WHERE VERSION < 0"))
                .intValue();
        assertTrue("expected durable deferred evidence rows, got " + deferred, deferred > 0);
        // Every table's deferred row keys must be unique (no duplicate inserts).
        int distinctRows = ((Number) queryObject(
                "SELECT COUNT(DISTINCT ID || ':' || COLUMNS) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY "
                        + "WHERE VERSION < 0"))
                .intValue();
        assertEquals("duplicate deferred row keys", deferred, distinctRows);
        for (String t : tables) {
            executeUpdate("DROP TABLE " + t);
        }
    }
}
