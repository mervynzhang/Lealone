/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.SeventeenthRoundHash;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.Statement;
import java.util.HashSet;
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
import com.lealone.db.value.ValueString;
import com.lealone.transaction.aote.AOTransaction;
import com.lealone.transaction.aote.AOTransactionEngine;
import com.lealone.transaction.aote.log.UndoLog;

/**
 * Round-17 hash index Medium regressions: TRUNCATE/close must not silently
 * discard pending published commitUndos while leaving restorable state around,
 * and lastRekeyDroppedRowKeys must not leak across truncate/close, overlay
 * re-add/commit, or stale rekey generations.
 */
public class SeventeenthRoundHashMaintenanceTest extends SeventeenthRoundHashTestSupport {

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
        for (int i = 0; i < 500; i++) {
            if (!idx.hasPendingCommitUndos()) {
                return;
            }
            Thread.sleep(10);
        }
        fail("pending commitUndo was not cleared");
    }

    private void setupUnique(String t) {
        cleanup(t);
        executeUpdate("SET QUERY_CACHE_SIZE 0");
        executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(20) NOT NULL)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,'01'),(2,'100')");
        executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
    }

    @Test
    public void truncateRejectsPendingCommitUndoAndPreservesBase() throws Exception {
        String t = "R17H_M_TR";
        setupUnique(t);
        Connection c1 = null;
        try {
            HashIndex<?> idx = readyIndex(t);
            c1 = getConnection();
            c1.setAutoCommit(false);
            Gate g = new Gate("truncate-pending", false);
            installUndoLog(c1, g);
            try (Statement s = c1.createStatement()) {
                s.executeUpdate("DELETE FROM " + t + " WHERE id=1");
            }
            AtomicReference<Throwable> e1 = new AtomicReference<>();
            Thread t1 = commitThread(c1, e1, "r17-truncate-commit");
            assertTrue("commit did not publish", g.reached.await(10, TimeUnit.SECONDS));
            assertTrue("pending commitUndo must be visible", idx.hasPendingCommitUndos());
            int publishedRows = rawRows(idx).size();
            assertEquals("published removal must be visible in base map", 1, publishedRows);

            ServerSession session = serverSession();
            try {
                idx.validateTruncate(session);
                fail("validateTruncate must reject a pending published commitUndo");
            } catch (DbException e) {
                assertEquals(ErrorCode.CANNOT_TRUNCATE_1, e.getErrorCode());
            }
            try {
                idx.truncate(session);
                fail("truncate must reject a pending published commitUndo");
            } catch (DbException e) {
                assertEquals(ErrorCode.CANNOT_TRUNCATE_1, e.getErrorCode());
            }
            assertTrue("rejected truncate must keep pending commitUndo", idx.hasPendingCommitUndos());
            assertEquals("rejected truncate must not clear base map", 1, rawRows(idx).size());
            assertEquals("rejected truncate must not clear reverse map", 1,
                    rawIndexedRows(idx).size());
            assertSqlFails("TRUNCATE TABLE " + t, ErrorCode.CANNOT_TRUNCATE_1);

            g.release.countDown();
            t1.join(10000);
            assertFalse(t1.isAlive());
            assertNotNull("injected commit failure expected", e1.get());
            waitPendingCleared(idx);
            idx = findHashIndex(table(t));
            assertEquals("commit compensation must restore both rows", 2,
                    count("SELECT COUNT(*) FROM " + t));
            assertUniqueTableConsistent(t, idx);

            idx.truncate(serverSession());
            assertEquals(0, rawRows(idx).size());
            assertEquals(0, rawIndexedRows(idx).size());
            assertFalse(idx.hasPendingCommitUndos());
            // Clear the primary table as well and verify a clean reuse.
            executeUpdate("TRUNCATE TABLE " + t);
            assertEquals(0, count("SELECT COUNT(*) FROM " + t));
            executeUpdate("INSERT INTO " + t + " VALUES(1,'01')");
            idx = findHashIndex(table(t));
            assertEquals(1, rawRows(idx).size());
            assertUniqueTableConsistent(t, idx);
        } finally {
            closeQuietly(c1);
            cleanup(t);
        }
    }

    @Test
    public void closeNeutralizesPendingCommitUndoWithoutResurrection() throws Exception {
        for (int round = 0; round < 2; round++) {
            String t = "R17H_M_CLOSE_" + round;
            setupUnique(t);
            Connection c1 = null;
            try {
                HashIndex<?> idx = readyIndex(t);
                c1 = getConnection();
                c1.setAutoCommit(false);
                Gate g = new Gate("close-pending-" + round, round == 1);
                installUndoLog(c1, g);
                try (Statement s = c1.createStatement()) {
                    s.executeUpdate("DELETE FROM " + t + " WHERE id=1");
                }
                AtomicReference<Throwable> e1 = new AtomicReference<>();
                Thread t1 = commitThread(c1, e1, "r17-close-commit-" + round);
                assertTrue("commit did not publish", g.reached.await(10, TimeUnit.SECONDS));
                assertTrue("pending commitUndo must be visible", idx.hasPendingCommitUndos());

                idx.close(serverSession());
                assertEquals("close must clear base map", 0, rawRows(idx).size());
                assertEquals("close must clear reverse map", 0, rawIndexedRows(idx).size());
                assertFalse("close must neutralize pending commitUndo",
                        idx.hasPendingCommitUndos());

                g.release.countDown();
                t1.join(10000);
                assertFalse(t1.isAlive());
                if (round == 0) {
                    assertNotNull("injected failure expected", e1.get());
                } else {
                    assertNull("delegated commit should succeed: " + e1.get(), e1.get());
                }
                waitPendingCleared(idx);
                // A commit failure/rollback after close must never restore old
                // base entries into the closed index.
                assertEquals("closed index must stay empty after commit settlement", 0,
                        rawRows(idx).size());
                assertEquals("closed index reverse map must stay empty", 0,
                        rawIndexedRows(idx).size());
            } finally {
                closeQuietly(c1);
                cleanup(t);
            }
        }
    }

    @Test
    public void lastRekeyDroppedRowKeysClearedOnTruncateAndClose() throws Exception {
        for (int round = 0; round < 2; round++) {
            String t = "R17H_DROP_MAINT_" + round;
            cleanup(t);
            Connection c1 = null;
            try {
                executeUpdate("SET QUERY_CACHE_SIZE 0");
                executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(20) NOT NULL)");
                executeUpdate("INSERT INTO " + t + " VALUES(1,'1'),(2,'01')");
                executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
                HashIndex<?> idx = readyIndex(t);
                c1 = getConnection();
                c1.setAutoCommit(false);
                try (Statement s = c1.createStatement()) {
                    s.executeUpdate("DELETE FROM " + t + " WHERE id=1");
                    s.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
                }
                idx = findHashIndex(table(t));
                HashSet<Long> dropped = lastRekeyDroppedRowKeys(idx);
                assertTrue("forward key collapse should drop hidden row 1: " + dropped,
                        dropped.contains(Long.valueOf(1L)));
                c1.commit();
                c1.setAutoCommit(true);
                if (round == 0) {
                    idx.truncate(serverSession());
                } else {
                    idx.close(serverSession());
                }
                assertTrue("lastRekeyDroppedRowKeys must be cleared, got " + dropped,
                        dropped.isEmpty());
            } finally {
                closeQuietly(c1);
                cleanup(t);
            }
        }
    }

    @Test
    public void lastRekeyDroppedRowKeysOverlayReAddCommitAndStaleGeneration() throws Exception {
        String t = "R17H_DROP_OV";
        cleanup(t);
        Connection c1 = null;
        try {
            executeUpdate("SET QUERY_CACHE_SIZE 0");
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(20) NOT NULL)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'1'),(2,'01'),(3,'3')");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
            HashIndex<?> idx = readyIndex(t);
            c1 = getConnection();
            c1.setAutoCommit(false);
            try (Statement s = c1.createStatement()) {
                s.executeUpdate("DELETE FROM " + t + " WHERE id=1");
                s.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
            }
            idx = findHashIndex(table(t));
            HashSet<Long> dropped = lastRekeyDroppedRowKeys(idx);
            assertTrue("row 1 should be marked dropped: " + dropped,
                    dropped.contains(Long.valueOf(1L)));
            // Pending overlay re-add does not yet own committed base state.
            try (Statement s = c1.createStatement()) {
                s.executeUpdate("INSERT INTO " + t + " VALUES(1,5)");
            }
            assertTrue("pending overlay add must keep the rollback restore marker",
                    dropped.contains(Long.valueOf(1L)));
            c1.commit();
            c1.setAutoCommit(true);
            idx = findHashIndex(table(t));
            dropped = lastRekeyDroppedRowKeys(idx);
            assertFalse("committed overlay re-add into base must clear the marker: " + dropped,
                    dropped.contains(Long.valueOf(1L)));
            assertEquals(3, count("SELECT COUNT(*) FROM " + t));
            assertUniqueTableConsistent(t, idx);
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=5"));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=1"));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=3"));
            assertTrue(rawRows(idx).containsKey(ValueInt.get(5)));

            // A committed deleted dropped row leaves no live overlay owner, so
            // the next forward rekey generation must drop the stale marker.
            executeUpdate("DELETE FROM " + t + " WHERE id=2");
            // Delete committed row 1 (a=5) via a transaction that hides it
            // during a forward rekey is not needed: simply ensure the next
            // rekey does not carry markers for rows with no active overlay.
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a VARCHAR(20)");
            idx = findHashIndex(table(t));
            assertTrue("stale marker must not survive into a new rekey generation: "
                    + lastRekeyDroppedRowKeys(idx),
                    lastRekeyDroppedRowKeys(idx).isEmpty());
            assertUniqueTableConsistent(t, idx);
        } finally {
            closeQuietly(c1);
            cleanup(t);
        }
    }

    @Test
    public void rollbackAfterOverlayReAddRestoresAllIndexedRows() throws Exception {
        String t = "R17H_DROP_RB";
        cleanup(t);
        Connection c1 = null;
        try {
            executeUpdate("SET QUERY_CACHE_SIZE 0");
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(20) NOT NULL)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'1'),(2,'01')");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
            HashIndex<?> idx = readyIndex(t);
            c1 = getConnection();
            c1.setAutoCommit(false);
            try (Statement s = c1.createStatement()) {
                s.executeUpdate("DELETE FROM " + t + " WHERE id=1");
                s.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
                s.executeUpdate("INSERT INTO " + t + " VALUES(1,5)");
            }
            c1.rollback();
            c1.setAutoCommit(true);
            Table tbl = table(t);
            idx = findHashIndex(tbl);
            assertNull(tbl.getLayoutUnavailableError());
            assertEquals(0, tbl.getVersion());
            assertTrue("rollback must consume the dropped-row marker",
                    lastRekeyDroppedRowKeys(idx).isEmpty());
            assertEquals(2, count("SELECT COUNT(*) FROM " + t));
            assertUniqueTableConsistent(t, idx);
            assertTrue(rawRows(idx).containsKey(ValueString.get("1")));
            assertTrue(rawRows(idx).containsKey(ValueString.get("01")));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a='1'"));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a='01'"));
            assertEquals("1", String.valueOf(queryObject("SELECT a FROM " + t + " WHERE id=1")));
            assertEquals("01",
                    String.valueOf(queryObject("SELECT a FROM " + t + " WHERE id=2")));
            assertSqlFails("INSERT INTO " + t + " VALUES(9,'01')", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            closeQuietly(c1);
            cleanup(t);
        }
    }

    @Test
    public void staleDroppedMarkerFromCommittedDeleteClearedOnNextRekeyGeneration()
            throws Exception {
        String t = "R17H_DROP_GEN";
        cleanup(t);
        Connection c1 = null;
        try {
            executeUpdate("SET QUERY_CACHE_SIZE 0");
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(20) NOT NULL)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'1'),(2,'01'),(3,'3')");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
            HashIndex<?> idx = readyIndex(t);
            c1 = getConnection();
            c1.setAutoCommit(false);
            try (Statement s = c1.createStatement()) {
                s.executeUpdate("DELETE FROM " + t + " WHERE id=1");
                s.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
            }
            idx = findHashIndex(table(t));
            HashSet<Long> dropped = lastRekeyDroppedRowKeys(idx);
            assertTrue("row 1 should be marked dropped: " + dropped,
                    dropped.contains(Long.valueOf(1L)));
            c1.commit();
            c1.setAutoCommit(true);
            // Row 1 was committed as deleted and has no live overlay owner.
            // The next forward rekey generation must not carry the stale marker.
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a VARCHAR(20)");
            idx = findHashIndex(table(t));
            assertTrue("stale marker must not survive the next rekey generation: "
                    + lastRekeyDroppedRowKeys(idx), lastRekeyDroppedRowKeys(idx).isEmpty());
            assertEquals(2, count("SELECT COUNT(*) FROM " + t));
            assertUniqueTableConsistent(t, idx);
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a='1'"));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a='3'"));
        } finally {
            closeQuietly(c1);
            cleanup(t);
        }
    }

    @Test
    public void nonUniqueRekeyDroppedMarkerClearedOnTruncateAndClose() throws Exception {
        for (int round = 0; round < 2; round++) {
            String t = "R17H_NU_DROP_" + round;
            cleanup(t);
            try {
                executeUpdate("SET QUERY_CACHE_SIZE 0");
                executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
                executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
                executeUpdate("CREATE HASH INDEX " + t + "_N ON " + t + "(a)");
                HashIndex<?> idx = readyIndex(t);
                Field f = idx.getClass().getDeclaredField("lastRekeyDroppedRowKeys");
                f.setAccessible(true);
                @SuppressWarnings("unchecked")
                HashSet<Long> dropped = (HashSet<Long>) f.get(idx);
                dropped.add(Long.valueOf(1L));
                if (round == 0) {
                    idx.truncate(serverSession());
                } else {
                    idx.close(serverSession());
                }
                assertTrue("non-unique lastRekeyDroppedRowKeys must be cleared",
                        dropped.isEmpty());
            } finally {
                cleanup(t);
            }
        }
    }
}
