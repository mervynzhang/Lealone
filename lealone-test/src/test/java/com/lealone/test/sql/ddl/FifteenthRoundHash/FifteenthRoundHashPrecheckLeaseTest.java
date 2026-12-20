/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.FifteenthRoundHash;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.db.index.Cursor;
import com.lealone.db.index.Index;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.index.hash.UniqueHashIndex;
import com.lealone.db.row.Row;
import com.lealone.db.row.SearchRow;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.db.value.ValueInt;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-15 hash index Medium/Low regressions:
 * (1) unique precheckCommit must hold one layout lease across the overlay
 * snapshot and tail scan so a concurrent CHANGE TYPE rekey cannot make the
 * pending old-type key miss a new-layout tail duplicate;
 * (2) low-level find(null, ...) during an online build must cover tail rows
 * when their physical layout matches the current layout (version 0/current),
 * while still deferring/refusing rows that would require alter replay without
 * a session.
 */
public class FifteenthRoundHashPrecheckLeaseTest extends TenthRoundDdlTestSupport {

    private void cleanup(String table) {
        try (Connection c = getConnection(); Statement s = c.createStatement()) {
            s.execute("SET AUTOCOMMIT TRUE");
            s.executeUpdate("DROP TABLE IF EXISTS " + table);
        } catch (Throwable ignore) {
        }
    }

    private int cnt(Connection c, String sql) throws Exception {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private HashIndex<?> findHashIndex(Table t) {
        for (Index i : t.getIndexes()) {
            if (i instanceof HashIndex) {
                return (HashIndex<?>) i;
            }
        }
        return null;
    }

    private SearchRow searchRow(Table table, int columnId, int value) {
        Row row = table.getTemplateRow();
        row.setValue(columnId, ValueInt.get(value));
        return row;
    }

    private void assertDuplicate(Connection c, String sql) throws Exception {
        try (Statement s = c.createStatement()) {
            s.executeUpdate(sql);
            fail("expected duplicate key for " + sql);
        } catch (SQLException e) {
            assertEquals("unexpected error: " + e + " / cause=" + e.getCause(),
                    ErrorCode.DUPLICATE_KEY_1, e.getErrorCode());
        }
    }

    @Test
    public void precheckCommitLayoutLeasePreventsOldKeyVsNewLayoutMiss() throws Exception {
        int fillers = 200;
        int pendingRows = 80;
        for (int iter = 0; iter < 3; iter++) {
            String t = "R15H_PRE_" + iter;
            cleanup(t);
            Connection c1 = null;
            Connection c2 = null;
            try {
                executeUpdate("SET QUERY_CACHE_SIZE 0");
                executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(20) NOT NULL)");
                StringBuilder setup = new StringBuilder("INSERT INTO ").append(t)
                        .append(" VALUES(1,'10'),(2,'0020')");
                for (int k = 0; k < fillers; k++) {
                    setup.append(",(").append(10 + k).append(",'").append(100 + k).append("')");
                }
                executeUpdate(setup.toString());
                executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
                Table table = table(t);
                UniqueHashIndex idx = (UniqueHashIndex) findHashIndex(table);
                assertNotNull(idx);
                // Online-build state: base map empty, every committed row is in
                // the not-yet-indexed tail (the builder has not indexed them).
                idx.truncate(serverSession());

                c1 = getConnection();
                c1.setAutoCommit(false);
                final Statement s1 = c1.createStatement();
                // Pending overlay ADDs: key '20' (which becomes INT 20 and
                // collides with tail row '0020' after rekey) plus extra
                // numeric keys so the precheck loops over several keys and
                // releases/reacquires leases in the old (buggy) code.
                StringBuilder pending = new StringBuilder("INSERT INTO ").append(t)
                        .append(" VALUES(1000,'20')");
                for (int k = 1; k < pendingRows; k++) {
                    pending.append(",(").append(1000 + k).append(",'").append(900 + k)
                            .append("')");
                }
                s1.executeUpdate(pending.toString());
                idx.setBuilding(true);

                c2 = getConnection();
                final Connection ddlConn = c2;
                final Connection commitConn = c1;
                final CountDownLatch start = new CountDownLatch(2);
                final CountDownLatch commitStarted = new CountDownLatch(1);
                final AtomicReference<Throwable> commitErr = new AtomicReference<>();
                final AtomicReference<Throwable> ddlErr = new AtomicReference<>();
                Thread commitThread = new Thread(() -> {
                    try {
                        start.await(5, TimeUnit.SECONDS);
                        commitStarted.countDown();
                        s1.executeUpdate("COMMIT");
                    } catch (Throwable e) {
                        commitErr.set(e);
                    }
                }, "r15-precheck-commit-" + iter);
                Thread ddlThread = new Thread(() -> {
                    try {
                        start.await(5, TimeUnit.SECONDS);
                        commitStarted.await(5, TimeUnit.SECONDS);
                        // Let COMMIT enter precheckCommit's snapshot/tail loop
                        // before the rekey DDL starts competing for layout.
                        Thread.sleep(3);
                        try (Statement s2 = ddlConn.createStatement()) {
                            s2.execute("SET AUTOCOMMIT TRUE");
                            s2.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
                        }
                    } catch (Throwable e) {
                        ddlErr.set(e);
                    }
                }, "r15-precheck-ddl-" + iter);
                commitThread.setDaemon(true);
                ddlThread.setDaemon(true);
                commitThread.start();
                ddlThread.start();
                start.countDown();
                commitThread.join(15000);
                ddlThread.join(15000);
                assertFalse("commit thread stuck in iteration " + iter,
                        commitThread.isAlive());
                assertFalse("ddl thread stuck in iteration " + iter, ddlThread.isAlive());
                boolean commitOk = commitErr.get() == null;
                boolean ddlOk = ddlErr.get() == null;
                if (commitOk && ddlOk) {
                    fail("iteration " + iter
                            + ": both commit(key '20' -> INT 20) and CHANGE TYPE succeeded,"
                            + " creating duplicate logical values");
                }
                int baseRows = 2 + fillers;
                int total = cnt(c2, "SELECT COUNT(*) FROM " + t);
                assertEquals("iteration " + iter + " row count", commitOk ? baseRows + pendingRows
                        : baseRows, total);
                assertEquals("iteration " + iter + " duplicate logical values detected", total,
                        cnt(c2, "SELECT COUNT(DISTINCT a) FROM " + t));
                if (ddlOk) {
                    // The rekey published INT layout; the pending old-type key
                    // had to match the replayed tail row 20 and reject commit.
                    assertFalse("iteration " + iter + ": commit should conflict with tail row 20",
                            commitOk);
                    assertEquals(1, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE a=10"));
                    assertEquals(1, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE a=20"));
                    assertDuplicate(c2, "INSERT INTO " + t + " VALUES(3000,20)");
                } else {
                    // CHANGE TYPE was rejected; the VARCHAR layout remains and
                    // '0020' / '20' stay distinct.
                    assertEquals(1, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE a='0020'"));
                    assertEquals(commitOk ? 1 : 0,
                            cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE a='20'"));
                    assertDuplicate(c2, "INSERT INTO " + t + " VALUES(3000,'0020')");
                }
                if (commitOk) {
                    // Committed row must be visible through the index query.
                    assertEquals(1, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE id=1000"));
                    assertEquals(pendingRows, cnt(c2, "SELECT COUNT(*) FROM " + t
                            + " WHERE id>=1000"));
                }
            } finally {
                if (c1 != null) {
                    try {
                        c1.rollback();
                    } catch (Throwable ignore) {
                    }
                    try {
                        c1.setAutoCommit(true);
                        c1.close();
                    } catch (Throwable ignore) {
                    }
                }
                if (c2 != null) {
                    try {
                        c2.setAutoCommit(true);
                        c2.close();
                    } catch (Throwable ignore) {
                    }
                }
                cleanup(t);
            }
        }
    }

    @Test
    public void lowLevelFindNullSessionCoversCurrentLayoutBuildingTail() throws Exception {
        String tu = "R15H_NUL_U";
        String tn = "R15H_NUL_N";
        cleanup(tu);
        cleanup(tn);
        try {
            executeUpdate("SET QUERY_CACHE_SIZE 0");
            executeUpdate("CREATE TABLE " + tu + "(id int primary key, a int NOT NULL)");
            executeUpdate("INSERT INTO " + tu + " VALUES(1,10),(2,20)");
            executeUpdate("CREATE UNIQUE HASH INDEX " + tu + "_U ON " + tu + "(a)");
            Table tableU = table(tu);
            HashIndex<?> idxU = findHashIndex(tableU);
            assertNotNull(idxU);
            idxU.truncate(serverSession());
            idxU.setBuilding(true);
            int aColumnU = tableU.getColumn("A").getColumnId();
            SearchRow first20U = searchRow(tableU, aColumnU, 20);
            Cursor cursorU = idxU.find(null, first20U, first20U);
            assertTrue("unique low-level find(null,...) must cover current-layout building tail",
                    cursorU.next());
            assertNotNull(cursorU.get());
            assertEquals(2L, cursorU.get().getKey());
            idxU.setBuilding(false);

            executeUpdate("CREATE TABLE " + tn + "(id int primary key, a int NOT NULL)");
            executeUpdate("INSERT INTO " + tn + " VALUES(1,10),(2,20)");
            executeUpdate("CREATE HASH INDEX " + tn + "_N ON " + tn + "(a)");
            Table tableN = table(tn);
            HashIndex<?> idxN = findHashIndex(tableN);
            assertNotNull(idxN);
            idxN.truncate(serverSession());
            idxN.setBuilding(true);
            int aColumnN = tableN.getColumn("A").getColumnId();
            SearchRow first20N = searchRow(tableN, aColumnN, 20);
            Cursor cursorN = idxN.find(null, first20N, first20N);
            assertTrue("non-unique low-level find(null,...) must cover current-layout building tail",
                    cursorN.next());
            assertNotNull(cursorN.get());
            assertEquals(2L, cursorN.get().getKey());
            idxN.setBuilding(false);
        } finally {
            cleanup(tu);
            cleanup(tn);
        }
    }

    @Test
    public void lowLevelFindNullSessionDefersOldLayoutBuildingTail() throws Exception {
        String t = "R15H_NUL_OLD";
        cleanup(t);
        Connection c2 = null;
        try {
            executeUpdate("SET QUERY_CACHE_SIZE 0");
            executeUpdate("CREATE TABLE " + t + "(id int primary key, c int, a int NOT NULL)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,0,10),(2,0,20)");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
            Table table = table(t);
            UniqueHashIndex idx = (UniqueHashIndex) findHashIndex(table);
            assertNotNull(idx);
            idx.truncate(serverSession());
            idx.setBuilding(true);
            c2 = getConnection();
            c2.setAutoCommit(false);
            try (Statement s2 = c2.createStatement()) {
                s2.executeUpdate("UPDATE " + t + " SET c=1 WHERE id=1");
            }
            executeUpdate("ALTER TABLE " + t
                    + " ADD COLUMN b int GENERATED ALWAYS AS (a * 2) STORED BEFORE a");
            int aColumn = table.getColumn("A").getColumnId();
            SearchRow first10 = searchRow(table, aColumn, 10);
            // Row 1 stays at the old physical layout and needs history replay,
            // which a null session cannot perform: it must be deferred instead
            // of matched with the wrong physical column.
            Cursor cursor = idx.find(null, first10, first10);
            assertFalse("old-layout tail row without session must not be matched physically",
                    cursor.next());
            assertTrue("old-layout tail row must be recorded as deferred",
                    idx.hasBuildDeferredRowKeys());
            idx.setBuilding(false);
        } finally {
            if (c2 != null) {
                try {
                    c2.rollback();
                } catch (Throwable ignore) {
                }
                try {
                    c2.setAutoCommit(true);
                    c2.close();
                } catch (Throwable ignore) {
                }
            }
            cleanup(t);
        }
    }
}
