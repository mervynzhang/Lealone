/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.SixteenthRoundHash;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.db.value.ValueInt;
import com.lealone.transaction.aote.AOTransaction;
import com.lealone.transaction.aote.AOTransactionEngine;
import com.lealone.transaction.aote.log.UndoLog;

/**
 * Round-16 hash index High regression: two published-uncommitted commits whose
 * CHANGE TYPE key collapse puts both pending commitUndos on the same key must
 * not chain base versions and silently skip the earlier compensation. The
 * overlapping second publish is rejected with a retryable lock timeout and both
 * commit-failure / finalize-then-retry orders keep rows, indexedRowKeys,
 * reservations and unique constraints consistent.
 */
public class SixteenthRoundHashDoubleCommitUndoTest extends SixteenthRoundHashTestSupport {

    private static final class Gate {
        final String name;
        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final boolean delegate;

        Gate(String name, boolean delegate) {
            this.name = name;
            this.delegate = delegate;
        }
    }

    private void installUndoLog(Connection c, Gate g) throws Exception {
        ServerSession sess = disableRedoLog(c);
        sess.getTransaction();
        final AOTransaction tx = (AOTransaction) sess.peekTransaction();
        UndoLog failing = new UndoLog(tx) {
            @Override
            public int commit(AOTransactionEngine te) {
                g.reached.countDown();
                try {
                    if (!g.release.await(15, TimeUnit.SECONDS)) {
                        throw DbException.get(ErrorCode.GENERAL_ERROR_1, "gate timeout");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                if (g.delegate) {
                    return super.commit(te);
                }
                throw DbException.get(ErrorCode.GENERAL_ERROR_1, "injected fail " + g.name);
            }
        };
        Field f = AOTransaction.class.getDeclaredField("undoLog");
        f.setAccessible(true);
        f.set(tx, failing);
    }

    private Thread commitThread(Connection c, AtomicReference<Throwable> result, String name) {
        Thread t = new Thread(() -> {
            try (Statement s = c.createStatement()) {
                s.executeUpdate("COMMIT");
            } catch (Throwable e) {
                result.set(e);
            }
        }, name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    private void waitPendingCleared(HashIndex<?> idx) throws Exception {
        for (int i = 0; i < 200; i++) {
            if (!idx.hasPendingCommitUndos()) {
                return;
            }
            Thread.sleep(10);
        }
        fail("pending commitUndo was not cleared");
    }

    private void setup(String t) {
        cleanup(t);
        executeUpdate("SET QUERY_CACHE_SIZE 0");
        executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(20) NOT NULL)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,'01'),(2,'100')");
        executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
    }

    private HashIndex<?> readyIndex(String t) throws Exception {
        Table table = table(t);
        HashIndex<?> idx = findHashIndex(table);
        assertNotNull(idx);
        waitBuildDone(idx, 10000);
        return idx;
    }

    private void assertCollapsedKeyState(String t, HashIndex<?> idx, String sqlForA1) throws Exception {
        executeUpdate("SET QUERY_CACHE_SIZE 0");
        assertEquals("table count", 2, count("SELECT COUNT(*) FROM " + t));
        assertEquals("id=1 must be restored", 1, count("SELECT COUNT(*) FROM " + t + " WHERE id=1"));
        assertEquals("id=2 must be restored", 1, count("SELECT COUNT(*) FROM " + t + " WHERE id=2"));
        assertEquals("id=3 must be rolled back", 0, count("SELECT COUNT(*) FROM " + t + " WHERE id=3"));
        assertEquals("a=1 lookup", 1, count("SELECT COUNT(*) FROM " + t + " WHERE a=" + sqlForA1));
        assertEquals("a=100 lookup", 1, count("SELECT COUNT(*) FROM " + t + " WHERE a=100"));
        assertEquals("distinct values", 2, count("SELECT COUNT(DISTINCT a) FROM " + t));
        assertHashIndexBijection(t, idx, true, 2);
        assertTrue("raw key 1 must map to row 1",
                Long.valueOf(1L).equals(rawRows(idx).get(ValueInt.get(1))));
        assertEquals("reverse mapping row 1 must be key 1", ValueInt.get(1),
                rawIndexedRows(idx).get(Long.valueOf(1L)));
        assertEquals("reverse mapping row 3 must be cleared", null,
                rawIndexedRows(idx).get(Long.valueOf(3L)));
        // Unique constraint must still reject a duplicate key 1.
        assertSqlFails("INSERT INTO " + t + " VALUES(9,1)", ErrorCode.DUPLICATE_KEY_1);
        assertSqlFails("INSERT INTO " + t + " VALUES(9,100)", ErrorCode.DUPLICATE_KEY_1);
    }

    @Test
    public void secondOverlappingPublishRejectedThenFirstRollsBack() throws Exception {
        String t = "R16H_DBL_RB";
        setup(t);
        Connection c1 = null, c2 = null;
        try {
            HashIndex<?> idx = readyIndex(t);
            c1 = getConnection();
            c2 = getConnection();
            c1.setAutoCommit(false);
            c2.setAutoCommit(false);
            Gate g1 = new Gate("A-del", false);
            Gate g2 = new Gate("B-ins", false);
            installUndoLog(c1, g1);
            installUndoLog(c2, g2);
            try (Statement s = c1.createStatement()) {
                s.executeUpdate("DELETE FROM " + t + " WHERE id=1");
            }
            try (Statement s = c2.createStatement()) {
                s.executeUpdate("INSERT INTO " + t + " VALUES(3,'1')");
            }
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");

            AtomicReference<Throwable> e1 = new AtomicReference<>();
            AtomicReference<Throwable> e2 = new AtomicReference<>();
            Thread t1 = commitThread(c1, e1, "r16-c1");
            assertTrue("first commit did not publish", g1.reached.await(10, TimeUnit.SECONDS));
            assertTrue("pending commitUndo must be visible", idx.hasPendingCommitUndos());

            Thread t2 = commitThread(c2, e2, "r16-c2");
            t2.join(10000);
            assertFalse("second commit thread did not finish", t2.isAlive());
            assertNotNull("second overlapping commit must fail", e2.get());
            assertEquals("second commit must fail with retryable LOCK_TIMEOUT",
                    ErrorCode.LOCK_TIMEOUT_1, errorCodeOf(e2.get()));
            assertEquals("second closed gate must not be reached", 1,
                    g2.reached.getCount());
            assertTrue("first pending commitUndo must remain", idx.hasPendingCommitUndos());

            g1.release.countDown();
            t1.join(10000);
            assertFalse("first commit thread did not finish", t1.isAlive());
            assertNotNull("first commit must fail by injection", e1.get());
            assertEquals("first commit failure code", ErrorCode.GENERAL_ERROR_1, errorCodeOf(e1.get()));
            waitPendingCleared(idx);

            assertCollapsedKeyState(t, idx, "1");
            // Inserting a fresh non-conflicting key must still work.
            executeUpdate("INSERT INTO " + t + " VALUES(4,200)");
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=200"));
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            cleanup(t);
        }
    }

    @Test
    public void secondRejectedThenFirstFinalizesAndRetrySucceeds() throws Exception {
        String t = "R16H_DBL_OK";
        setup(t);
        Connection c1 = null, c2 = null;
        try {
            HashIndex<?> idx = readyIndex(t);
            c1 = getConnection();
            c2 = getConnection();
            c1.setAutoCommit(false);
            c2.setAutoCommit(false);
            Gate g1 = new Gate("A-del-ok", true);
            installUndoLog(c1, g1);
            try (Statement s = c1.createStatement()) {
                s.executeUpdate("DELETE FROM " + t + " WHERE id=1");
            }
            try (Statement s = c2.createStatement()) {
                s.executeUpdate("INSERT INTO " + t + " VALUES(3,'1')");
            }
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");

            AtomicReference<Throwable> e1 = new AtomicReference<>();
            Thread t1 = commitThread(c1, e1, "r16-c1-ok");
            assertTrue("first commit did not publish", g1.reached.await(10, TimeUnit.SECONDS));
            assertTrue(idx.hasPendingCommitUndos());

            try (Statement s2 = c2.createStatement()) {
                s2.executeUpdate("COMMIT");
                fail("second overlapping commit must be rejected while first is pending");
            } catch (Throwable e) {
                assertEquals("second commit must fail with retryable LOCK_TIMEOUT",
                        ErrorCode.LOCK_TIMEOUT_1, errorCodeOf(e));
            }
            assertTrue("first pending commitUndo must remain", idx.hasPendingCommitUndos());

            g1.release.countDown();
            t1.join(10000);
            assertFalse("first commit thread did not finish", t1.isAlive());
            assertNull("first commit must succeed: " + e1.get(), e1.get());
            waitPendingCleared(idx);

            // First delete committed (key 1 is free now). Retry the insert on a
            // fresh transaction: it must now publish and keep unique mappings.
            try (Statement s2 = c2.createStatement()) {
                s2.executeUpdate("INSERT INTO " + t + " VALUES(3,1)");
                s2.executeUpdate("COMMIT");
            }
            assertEquals("table count", 2, count("SELECT COUNT(*) FROM " + t));
            assertEquals("row 2 present", 1, count("SELECT COUNT(*) FROM " + t + " WHERE id=2"));
            assertEquals("row 3 present", 1, count("SELECT COUNT(*) FROM " + t + " WHERE id=3"));
            assertEquals("row 1 deleted", 0, count("SELECT COUNT(*) FROM " + t + " WHERE id=1"));
            assertEquals("a=1 lookup", 1, count("SELECT COUNT(*) FROM " + t + " WHERE a=1"));
            assertEquals("distinct values", 2, count("SELECT COUNT(DISTINCT a) FROM " + t));
            assertHashIndexBijection(t, idx, true, 2);
            assertTrue("raw key 1 must map to row 3",
                    Long.valueOf(3L).equals(rawRows(idx).get(ValueInt.get(1))));
            assertNull("row 1 reverse mapping cleared", rawIndexedRows(idx).get(Long.valueOf(1L)));
            assertEquals("row 3 reverse mapping", ValueInt.get(1),
                    rawIndexedRows(idx).get(Long.valueOf(3L)));
            assertSqlFails("INSERT INTO " + t + " VALUES(9,1)", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            cleanup(t);
        }
    }

    @Test
    public void firstRollsBackBeforeSecondAttemptThenSecondRejectedByDuplicate() throws Exception {
        String t = "R16H_DBL_REV";
        setup(t);
        Connection c1 = null, c2 = null;
        try {
            HashIndex<?> idx = readyIndex(t);
            c1 = getConnection();
            c2 = getConnection();
            c1.setAutoCommit(false);
            c2.setAutoCommit(false);
            Gate g1 = new Gate("A-del-fail", false);
            installUndoLog(c1, g1);
            try (Statement s = c1.createStatement()) {
                s.executeUpdate("DELETE FROM " + t + " WHERE id=1");
            }
            try (Statement s = c2.createStatement()) {
                s.executeUpdate("INSERT INTO " + t + " VALUES(3,'1')");
            }
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");

            AtomicReference<Throwable> e1 = new AtomicReference<>();
            Thread t1 = commitThread(c1, e1, "r16-c1-rev");
            assertTrue("first commit did not publish", g1.reached.await(10, TimeUnit.SECONDS));
            g1.release.countDown();
            t1.join(10000);
            assertFalse(t1.isAlive());
            assertNotNull("first commit must fail by injection", e1.get());
            waitPendingCleared(idx);

            // First transaction failed first, restoring row 1's key 1. The
            // second transaction's collapsed insert now conflicts with the
            // restored committed row and must be rejected (not silently win).
            try (Statement s2 = c2.createStatement()) {
                s2.executeUpdate("COMMIT");
                fail("second commit must be rejected after first rolled back key 1");
            } catch (Throwable e) {
                assertEquals("second commit must detect duplicate key",
                        ErrorCode.DUPLICATE_KEY_1, errorCodeOf(e));
            }
            assertCollapsedKeyState(t, idx, "1");
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            cleanup(t);
        }
    }

    private void closeQuietly(Connection c) {
        if (c != null) {
            try {
                c.setAutoCommit(true);
            } catch (Throwable ignore) {
            }
            try {
                c.close();
            } catch (Throwable ignore) {
            }
        }
    }
}
