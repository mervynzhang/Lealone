/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.ThirteenthRoundHash;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.db.Database;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.index.Index;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.row.Row;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueInt;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;
import com.lealone.transaction.Transaction;

/**
 * Round-13 Phase B2 online hash index build regressions:
 * (1) CREATE HASH INDEX waits for pre-existing active writers so their
 * rollback/commit outcome is reflected by the builder's MVCC snapshot;
 * (2) the builder never relocates to a live uncommitted row (R13_PROBE_BUILD);
 * (3) deferred/old-layout rows from a computed ADD COLUMN BEFORE the indexed
 * column are safely materialized/aligned instead of failing and silently
 * dropping the index.
 */
public class ThirteenthRoundHashBuildTest extends TenthRoundDdlTestSupport {

    @Before
    public void disableQueryCache() {
        executeUpdate("SET QUERY_CACHE_SIZE 0");
    }

    @After
    public void restoreQueryCache() {
        try {
            executeUpdate("SET QUERY_CACHE_SIZE 8");
        } catch (Throwable ignore) {
        }
    }

    private int cnt(Connection c, String sql) throws Exception {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private void cleanup(String table) {
        try (Connection c = getConnection(); Statement s = c.createStatement()) {
            s.execute("SET AUTOCOMMIT TRUE");
            s.executeUpdate("DROP TABLE IF EXISTS " + table);
        } catch (Throwable ignore) {
        }
    }

    @SuppressWarnings("unchecked")
    private Map<Value, ?> rawRows(HashIndex<?> index) throws Exception {
        Field f = HashIndex.class.getDeclaredField("rows");
        f.setAccessible(true);
        return (Map<Value, ?>) f.get(index);
    }

    private HashIndex<?> findHashIndex(Table t, String namePrefix) {
        for (Index i : t.getIndexes()) {
            if (i instanceof HashIndex && i.getName().startsWith(namePrefix)) {
                return (HashIndex<?>) i;
            }
        }
        return null;
    }

    private void waitUntilBuilt(HashIndex<?> index, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (index.isBuilding() && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        assertFalse("hash index build did not finish", index.isBuilding());
    }

    private Throwable awaitCreateIndex(final String sql, Connection c2, final boolean commit)
            throws Exception {
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final CountDownLatch started = new CountDownLatch(1);
        Thread thread = new Thread(() -> {
            started.countDown();
            try (Connection c = getConnection(); Statement s = c.createStatement()) {
                s.executeUpdate(sql);
            } catch (Throwable e) {
                error.compareAndSet(null, e);
            }
        }, "r13-hash-create-index");
        thread.setDaemon(true);
        thread.start();
        assertTrue("CREATE INDEX thread did not start", started.await(5, java.util.concurrent.TimeUnit.SECONDS));
        Thread.sleep(250);
        assertTrue("CREATE INDEX should wait for the active writer: " + sql,
                thread.isAlive() || error.get() != null);
        try (Statement s = c2.createStatement()) {
            if (commit) {
                c2.commit();
            } else {
                c2.rollback();
            }
            c2.setAutoCommit(true);
        }
        thread.join(15000);
        assertFalse("CREATE INDEX thread hung", thread.isAlive());
        return error.get();
    }

    @Test
    public void preActiveUpdateRollbackAndCommitBuildCorrectIndex() throws Exception {
        for (boolean commit : new boolean[] { false, true }) {
            String t = "R13H_BUILD_UPD_" + (commit ? "C" : "R");
            cleanup(t);
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
            Connection c2 = getConnection();
            c2.setAutoCommit(false);
            try (Statement s2 = c2.createStatement()) {
                s2.executeUpdate("UPDATE " + t + " SET a=20 WHERE id=1");
            }
            Throwable error = awaitCreateIndex(
                    "CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)", c2, commit);
            if (error != null) {
                throw new AssertionError(error.toString(), error);
            }
            Table table = table(t);
            HashIndex<?> idx = findHashIndex(table, t + "_U");
            assertNotNull("hash index must exist after successful build", idx);
            waitUntilBuilt(idx, 10000);
            Map<Value, ?> raw = rawRows(idx);
            if (commit) {
                assertEquals(1, raw.size());
                assertEquals(Long.valueOf(1L), raw.get(ValueInt.get(20)));
                assertNull(raw.get(ValueInt.get(10)));
                assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=20"));
                assertEquals(0, count("SELECT COUNT(*) FROM " + t + " WHERE a=10"));
                assertSqlFails("INSERT INTO " + t + " VALUES(2,20)",
                        ErrorCode.DUPLICATE_KEY_1);
                executeUpdate("INSERT INTO " + t + " VALUES(2,10)");
                assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=10"));
            } else {
                assertEquals(1, raw.size());
                assertEquals(Long.valueOf(1L), raw.get(ValueInt.get(10)));
                assertNull(raw.get(ValueInt.get(20)));
                assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=10"));
                assertEquals(0, count("SELECT COUNT(*) FROM " + t + " WHERE a=20"));
                assertSqlFails("INSERT INTO " + t + " VALUES(2,10)",
                        ErrorCode.DUPLICATE_KEY_1);
                executeUpdate("INSERT INTO " + t + " VALUES(2,20)");
                assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=20"));
            }
            c2.close();
            cleanup(t);
        }
    }

    @Test
    public void preActiveInsertRollbackAndCommitBuildCorrectIndex() throws Exception {
        for (boolean commit : new boolean[] { false, true }) {
            String t = "R13H_BUILD_INS_" + (commit ? "C" : "R");
            cleanup(t);
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
            Connection c2 = getConnection();
            c2.setAutoCommit(false);
            try (Statement s2 = c2.createStatement()) {
                s2.executeUpdate("INSERT INTO " + t + " VALUES(2,20)");
            }
            Throwable error = awaitCreateIndex(
                    "CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)", c2, commit);
            if (error != null) {
                throw new AssertionError(error.toString(), error);
            }
            Table table = table(t);
            HashIndex<?> idx = findHashIndex(table, t + "_U");
            assertNotNull("hash index must exist after successful build", idx);
            waitUntilBuilt(idx, 10000);
            Map<Value, ?> raw = rawRows(idx);
            if (commit) {
                assertEquals(2, raw.size());
                assertEquals(Long.valueOf(1L), raw.get(ValueInt.get(10)));
                assertEquals(Long.valueOf(2L), raw.get(ValueInt.get(20)));
                assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=20"));
                assertSqlFails("INSERT INTO " + t + " VALUES(3,20)",
                        ErrorCode.DUPLICATE_KEY_1);
                executeUpdate("INSERT INTO " + t + " VALUES(3,30)");
                assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=30"));
            } else {
                assertEquals(1, raw.size());
                assertEquals(Long.valueOf(1L), raw.get(ValueInt.get(10)));
                assertNull(raw.get(ValueInt.get(20)));
                assertEquals(0, count("SELECT COUNT(*) FROM " + t + " WHERE a=20"));
                executeUpdate("INSERT INTO " + t + " VALUES(3,20)");
                assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=20"));
            }
            c2.close();
            cleanup(t);
        }
    }

    @Test
    public void computedAddColumnBeforeIndexedColumnBuildsAfterActiveWriterFinishes()
            throws Exception {
        for (boolean commit : new boolean[] { false, true }) {
            for (String target : new String[] { "a", "b" }) {
                String t = "R13H_BUILD_DEF_" + (commit ? "C" : "R") + "_" + target.toUpperCase();
                cleanup(t);
                Connection c2 = getConnection();
                try {
                    executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
                    executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
                    c2.setAutoCommit(false);
                    try (Statement s2 = c2.createStatement()) {
                        s2.executeUpdate("UPDATE " + t + " SET a=20 WHERE id=1");
                    }
                    // ADD COLUMN computed BEFORE a: while c2 holds the row lock,
                    // materialization keeps the row at its old physical layout and
                    // validation of the generated column defers.
                    try (Connection c1 = getConnection(); Statement s1 = c1.createStatement()) {
                        c1.setAutoCommit(true);
                        s1.executeUpdate("ALTER TABLE " + t
                                + " ADD COLUMN b int GENERATED ALWAYS AS (a * 2) STORED BEFORE a");
                    }
                    String ddl = "a".equals(target)
                            ? "CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)"
                            : "CREATE HASH INDEX " + t + "_U ON " + t + "(b)";
                    Throwable error = awaitCreateIndex(ddl, c2, commit);
                    if (error != null) {
                        throw new AssertionError(error.toString(), error);
                    }
                    Table table = table(t);
                    HashIndex<?> idx = findHashIndex(table, t + "_U");
                    assertNotNull("hash index must exist after deferred-layout build", idx);
                    waitUntilBuilt(idx, 10000);
                    Map<Value, ?> raw = rawRows(idx);
                    if ("a".equals(target)) {
                        int key = commit ? 20 : 10;
                        assertEquals(1, raw.size());
                        assertEquals(Long.valueOf(1L), raw.get(ValueInt.get(key)));
                        assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=" + key));
                        assertSqlFails("INSERT INTO " + t + "(id,b,a) VALUES(2,0," + key + ")",
                                ErrorCode.DUPLICATE_KEY_1);
                        executeUpdate("INSERT INTO " + t + "(id,b,a) VALUES(3,0,"
                                + (key + 1) + ")");
                        assertEquals(2, count("SELECT COUNT(*) FROM " + t));
                    } else {
                        int aValue = commit ? 20 : 10;
                        int bValue = aValue * 2;
                        assertTrue("expected hash entry for computed b=" + bValue + " in " + raw,
                                raw.containsKey(ValueInt.get(bValue)));
                        Object bucket = raw.get(ValueInt.get(bValue));
                        assertTrue(bucket instanceof java.util.concurrent.LinkedTransferQueue);
                        assertTrue(((java.util.concurrent.LinkedTransferQueue<?>) bucket)
                                .contains(Long.valueOf(1L)));
                        assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE b=" + bValue));
                        assertEquals(aValue, ((Number) queryObject(
                                "SELECT a FROM " + t + " WHERE id=1")).intValue());
                        executeUpdate("INSERT INTO " + t + "(id,b,a) VALUES(3,0,"
                                + (aValue + 1) + ")");
                        assertEquals(2, count("SELECT COUNT(*) FROM " + t));
                    }
                } finally {
                    try {
                        c2.close();
                    } catch (Throwable ignore) {
                    }
                    cleanup(t);
                }
            }
        }
    }

    @Test
    public void createIndexTimeoutWithUnresolvedActiveWriterLeavesNoPartialIndex()
            throws Exception {
        String t = "R13H_BUILD_TIMEOUT";
        cleanup(t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
        Connection c1 = getConnection();
        Connection c2 = getConnection();
        try {
            c2.setAutoCommit(false);
            try (Statement s2 = c2.createStatement()) {
                s2.executeUpdate("UPDATE " + t + " SET a=20 WHERE id=1");
            }
            try (Statement s1 = c1.createStatement()) {
                s1.execute("SET LOCK_TIMEOUT 200");
                boolean failed = false;
                try {
                    s1.executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
                } catch (SQLException e) {
                    failed = true;
                }
                assertTrue("CREATE INDEX must fail cleanly while another writer holds the row",
                        failed);
            }
            try (Statement s2 = c2.createStatement()) {
                c2.rollback();
                c2.setAutoCommit(true);
            }
            // No partial index/unique constraint may remain after the timeout.
            executeUpdate("INSERT INTO " + t + " VALUES(2,10)");
            executeUpdate("DROP TABLE " + t);
        } finally {
            try {
                c1.close();
            } catch (Throwable ignore) {
            }
            try {
                c2.close();
            } catch (Throwable ignore) {
            }
            cleanup(t);
        }
    }

    @Test
    public void lowLevelBuildAddUsesMvccSnapshotNotLiveUncommittedRow() throws Exception {
        String t = "R13H_BUILD_SNAP";
        cleanup(t);
        Connection c2 = getConnection();
        ServerSession builder = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
            Table table = table(t);
            HashIndex<?> idx = findHashIndex(table, t + "_U");
            assertNotNull(idx);
            idx.truncate(serverSession());
            idx.setBuilding(true);
            builder = table.getDatabase().createSession(table.getDatabase().getSystemUser(),
                    serverSession().getScheduler());
            builder.setFastPath(true);

            // Uncommitted UPDATE must not leak its live value (20) into the
            // build; the builder must index the MVCC-visible committed value 10.
            c2.setAutoCommit(false);
            try (Statement s2 = c2.createStatement()) {
                s2.executeUpdate("UPDATE " + t + " SET a=20 WHERE id=1");
            }
            addForBuild(idx, builder, 1L);
            Map<Value, ?> raw = rawRows(idx);
            assertEquals("builder must index committed old value 10", Long.valueOf(1L),
                    raw.get(ValueInt.get(10)));
            assertNull("builder must not read live uncommitted value 20",
                    raw.get(ValueInt.get(20)));
            try (Statement s2 = c2.createStatement()) {
                c2.rollback();
            }

            // Uncommitted INSERT is invisible to the builder until its own
            // commit listener publishes it.
            idx.truncate(serverSession());
            idx.setBuilding(true);
            try (Statement s2 = c2.createStatement()) {
                s2.executeUpdate("INSERT INTO " + t + " VALUES(2,30)");
            }
            addForBuild(idx, builder, 2L);
            raw = rawRows(idx);
            assertTrue("uncommitted insert must not be indexed by the builder",
                    raw.get(ValueInt.get(30)) == null);
            c2.commit();
            c2.setAutoCommit(true);
            raw = rawRows(idx);
            assertEquals("committed insert is published by its commit listener",
                    Long.valueOf(2L), raw.get(ValueInt.get(30)));
            idx.setBuilding(false);
        } finally {
            if (builder != null) {
                try {
                    builder.close();
                } catch (Throwable ignore) {
                }
            }
            try {
                c2.rollback();
            } catch (Throwable ignore) {
            }
            try {
                c2.close();
            } catch (Throwable ignore) {
            }
            cleanup(t);
        }
    }

    private void addForBuild(HashIndex<?> index, ServerSession builder, long rowKey)
            throws Exception {
        final List<Object> result = new ArrayList<>();
        index.add(builder, new Row(rowKey, new Value[] { ValueInt.get((int) rowKey),
                ValueInt.get(0) }), new AsyncResultHandler<Integer>() {
                    @Override
                    public void handle(AsyncResult<Integer> ar) {
                        result.add(ar.isSucceeded() ? ar.getResult() : ar.getCause());
                    }
                });
        assertEquals(1, result.size());
        Object value = result.get(0);
        if (value instanceof Throwable) {
            throw new AssertionError("build add failed", (Throwable) value);
        }
    }
}
