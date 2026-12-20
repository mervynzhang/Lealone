/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.FourteenthRoundHash;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.index.Index;
import com.lealone.db.index.IndexColumn;
import com.lealone.db.index.IndexRebuilder;
import com.lealone.db.index.IndexType;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.index.hash.UniqueHashIndex;
import com.lealone.db.row.Row;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueInt;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-14 Phase B2 online hash index build regressions:
 * (1) deferred rows must not become part of the completed prefix/watermark;
 * tail queries and unique prechecks must keep covering them, concurrent same
 * key inserts must be rejected and retrying the deferred row must succeed;
 * (2) tail precheck/query must replay alter history for old physical layouts
 * instead of calling getIndexKey() on the physical row;
 * (3) a genuinely deferred addForBuild returns deferred, gets recorded and is
 * conservatively covered by uniqueness precheck, then succeeds on retry.
 */
public class FourteenthRoundHashBuildTest extends TenthRoundDdlTestSupport {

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

    @SuppressWarnings("unchecked")
    private Map<Long, Value> indexedRowKeys(HashIndex<?> index) throws Exception {
        Field f = HashIndex.class.getDeclaredField("indexedRowKeys");
        f.setAccessible(true);
        return (Map<Long, Value>) f.get(index);
    }

    private HashIndex<?> findHashIndex(Table t, String namePrefix) {
        for (Index i : t.getIndexes()) {
            if (i instanceof HashIndex && i.getName().startsWith(namePrefix)) {
                return (HashIndex<?>) i;
            }
        }
        return null;
    }

    private ServerSession newBuilderSession(Table table) {
        ServerSession session = table.getDatabase().createSession(
                table.getDatabase().getSystemUser(), serverSession().getScheduler());
        session.setFastPath(true);
        return session;
    }

    private boolean addForBuild(HashIndex<?> index, ServerSession builder, long rowKey)
            throws Exception {
        final List<Object> result = new ArrayList<>();
        boolean deferred = index.addForRebuilder(builder, new Row(rowKey, null),
                new AsyncResultHandler<Integer>() {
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
        return deferred;
    }

    private void markDeferred(HashIndex<?> index, long rowKey) throws Exception {
        Method m = HashIndex.class.getDeclaredMethod("addBuildDeferredRowKey", long.class);
        m.setAccessible(true);
        m.invoke(index, Long.valueOf(rowKey));
    }

    private boolean invokeTailHasKey(HashIndex<?> index, ServerSession session, Value key,
            long excludeRowKey) throws Exception {
        Method m = HashIndex.class.getDeclaredMethod("buildingTailHasKey", ServerSession.class,
                Value.class, long.class);
        m.setAccessible(true);
        return ((Boolean) m.invoke(index, session, key, Long.valueOf(excludeRowKey)))
                .booleanValue();
    }

    private void waitUntilBuilt(HashIndex<?> index, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (index.isBuilding() && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        assertFalse("hash index build did not finish", index.isBuilding());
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
    public void deferredRowKeepsTailCoverageForUniquePrecheckQueryAndRetry() throws Exception {
        String t = "R14H_BLD_DEFER";
        cleanup(t);
        ServerSession builder = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,10),(2,20)");
            Table table = table(t);
            HashIndex<?> idx = findHashIndex(table, t + "_U");
            assertNotNull(idx);
            idx.truncate(serverSession());
            idx.setBuilding(true);
            builder = newBuilderSession(table);

            // Row 2 is already indexed into the building base.
            assertFalse(addForBuild(idx, builder, 2L));
            assertEquals(Long.valueOf(2L), rawRows(idx).get(ValueInt.get(20)));

            // Row 1 was deferred and row 2 completed: the watermark must stay
            // before the deferred row instead of advancing to row 2.
            markDeferred(idx, 1L);
            idx.setLastIndexedRowKey(2L);
            Long last = idx.getLastIndexedRowKey();
            assertTrue("watermark must not pass deferred row 1, was " + last,
                    last == null || last.longValue() <= 0L);
            assertTrue(idx.hasBuildDeferredRowKeys());
            assertNull("deferred row must not be in the base map yet",
                    rawRows(idx).get(ValueInt.get(10)));

            Connection c = getConnection();
            try {
                // Same key insert must be rejected by the unique tail precheck.
                assertDuplicate(c, "INSERT INTO " + t + " VALUES(3,10)");
                // Hash query must still see the deferred committed row.
                assertEquals("hash query must not miss deferred row 1", 1,
                        cnt(c, "SELECT COUNT(*) FROM " + t + " WHERE a=10"));
                try (Statement s = c.createStatement();
                        ResultSet rs = s.executeQuery(
                                "SELECT id FROM " + t + " WHERE a=10")) {
                    assertTrue(rs.next());
                    assertEquals(1, rs.getInt(1));
                }
                assertEquals("failed concurrent insert must not persist", 2,
                        cnt(c, "SELECT COUNT(*) FROM " + t));

                // Retry the deferred row: it now completes, is removed from
                // the deferred set and the watermark may advance.
                assertFalse("retried row 1 must now be indexed", addForBuild(idx, builder, 1L));
                assertFalse(idx.hasBuildDeferredRowKeys());
                assertEquals(Long.valueOf(1L), rawRows(idx).get(ValueInt.get(10)));
                assertEquals(Long.valueOf(2L), rawRows(idx).get(ValueInt.get(20)));
                assertEquals(ValueInt.get(10),
                        indexedRowKeys(idx).get(Long.valueOf(1L)));
                assertEquals(ValueInt.get(20),
                        indexedRowKeys(idx).get(Long.valueOf(2L)));
                idx.setLastIndexedRowKey(2L);
                assertEquals(Long.valueOf(2L), idx.getLastIndexedRowKey());
                idx.setBuilding(false);

                // Final index and primary table agree after the deferred row
                // was retried successfully.
                assertEquals(1, cnt(c, "SELECT COUNT(*) FROM " + t + " WHERE a=10"));
                assertDuplicate(c, "INSERT INTO " + t + " VALUES(5,10)");
                executeUpdate("INSERT INTO " + t + " VALUES(5,30)");
                assertEquals(1, cnt(c, "SELECT COUNT(*) FROM " + t + " WHERE a=30"));
            } finally {
                c.close();
            }
        } finally {
            if (builder != null) {
                try {
                    builder.close();
                } catch (Throwable ignore) {
                }
            }
            cleanup(t);
        }
    }

    @Test
    public void oldLayoutTailPrecheckAndQueryReplayAlterHistory() throws Exception {
        String t = "R14H_BLD_OLD";
        cleanup(t);
        Connection c2 = null;
        Connection c3 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, c int, a int NOT NULL)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,0,10),(2,0,20)");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
            Table table = table(t);
            HashIndex<?> idx = findHashIndex(table, t + "_U");
            assertNotNull(idx);

            // Rebuild the existing real unique index online while row 1 keeps
            // its old physical layout.
            idx.truncate(serverSession());
            idx.setBuilding(true);

            c2 = getConnection();
            c2.setAutoCommit(false);
            try (Statement s2 = c2.createStatement()) {
                // Lock row 1 without changing the unique index column so c2
                // holds no unique key reservation for key 10.
                s2.executeUpdate("UPDATE " + t + " SET c=1 WHERE id=1");
            }
            // ADD COLUMN computed BEFORE a cannot materialize the locked row 1,
            // so row 1 stays at the old 2-column layout while the table layout
            // and the recalled index column position move to 3 columns.
            executeUpdate("ALTER TABLE " + t
                    + " ADD COLUMN b int GENERATED ALWAYS AS (a * 2) STORED BEFORE a");
            assertTrue("row 1 must still be locked by c2", c2.getAutoCommit() == false);

            c3 = getConnection();
            // Query and uniqueness precheck go through the hash index tail and
            // must replay the old physical row with the pinned layout version.
            assertEquals("hash query must find row 1 through tail replay", 1,
                    cnt(c3, "SELECT COUNT(*) FROM " + t + " WHERE a=10"));
            try (Statement s3 = c3.createStatement();
                    ResultSet rs = s3.executeQuery("SELECT id FROM " + t + " WHERE a=10")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
            }
            assertDuplicate(c3, "INSERT INTO " + t + "(id,b,c,a) VALUES(3,0,0,10)");
            assertEquals(1, cnt(c3, "SELECT COUNT(*) FROM " + t + " WHERE a=20"));

            // Roll back the lock: row 1 still has its old physical layout and
            // the build retry must index the logical key 10 / 20 correctly.
            c2.rollback();
            c2.setAutoCommit(true);
            new IndexRebuilder(serverSession(), table, idx).rebuild();
            waitUntilBuilt(idx, 10000);

            assertEquals(Long.valueOf(1L), rawRows(idx).get(ValueInt.get(10)));
            assertEquals(Long.valueOf(2L), rawRows(idx).get(ValueInt.get(20)));
            assertEquals(1, cnt(c3, "SELECT COUNT(*) FROM " + t + " WHERE a=10"));
            assertEquals(1, cnt(c3, "SELECT COUNT(*) FROM " + t + " WHERE a=20"));
            assertDuplicate(c3, "INSERT INTO " + t + "(id,b,c,a) VALUES(4,0,0,10)");
            executeUpdate("INSERT INTO " + t + "(id,b,c,a) VALUES(4,0,0,30)");
            assertEquals(1, cnt(c3, "SELECT COUNT(*) FROM " + t + " WHERE a=30"));
        } finally {
            if (c2 != null) {
                try {
                    c2.rollback();
                } catch (Throwable ignore) {
                }
                try {
                    c2.setAutoCommit(true);
                } catch (Throwable ignore) {
                }
                try {
                    c2.close();
                } catch (Throwable ignore) {
                }
            }
            if (c3 != null) {
                try {
                    c3.close();
                } catch (Throwable ignore) {
                }
            }
            cleanup(t);
        }
    }

    @Test
    public void actualDeferredAddForBuildReturnsTrueAndSucceedsOnRetry() throws Exception {
        String t = "R14H_BLD_ACTUAL";
        cleanup(t);
        Connection c2 = null;
        ServerSession builder = null;
        UniqueHashIndex manual = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
            c2 = getConnection();
            c2.setAutoCommit(false);
            try (Statement s2 = c2.createStatement()) {
                s2.executeUpdate("UPDATE " + t + " SET a=15 WHERE id=1");
            }
            executeUpdate("ALTER TABLE " + t
                    + " ADD COLUMN b int GENERATED ALWAYS AS (a * 2) STORED BEFORE a");
            Table table = table(t);
            Column b = table.getColumn("B");
            assertNotNull(b);
            // Unique hash index on the newly added computed column. Row 1 is
            // old-layout and locked by c2, so its b value cannot be computed
            // without materialization: addForBuild must report deferred.
            manual = new UniqueHashIndex(table, 9001, "R14H_BLD_MANUAL_U",
                    IndexType.createUnique(true), IndexColumn.wrap(new Column[] { b }));
            manual.setBuilding(true);
            builder = newBuilderSession(table);
            assertTrue("old-layout locked computed column must defer",
                    addForBuild(manual, builder, 1L));
            assertTrue(manual.hasBuildDeferredRowKeys());
            assertTrue("deferred tail row must be conservatively treated as a conflict",
                    invokeTailHasKey(manual, serverSession(), ValueInt.get(20), 99L));
            assertTrue("raw build map must not contain a partial entry",
                    rawRows(manual).isEmpty());

            // Releasing the lock lets the retry materialize the row and compute
            // the deferred key; the deferred marker must be cleared.
            c2.rollback();
            c2.setAutoCommit(true);
            assertFalse("deferred retry must succeed after lock release",
                    addForBuild(manual, builder, 1L));
            assertFalse(manual.hasBuildDeferredRowKeys());
            assertEquals(Long.valueOf(1L), rawRows(manual).get(ValueInt.get(20)));
            assertEquals(ValueInt.get(20),
                    indexedRowKeys(manual).get(Long.valueOf(1L)));
            manual.setBuilding(false);
        } finally {
            if (manual != null) {
                try {
                    manual.close(serverSession());
                } catch (Throwable ignore) {
                }
            }
            if (builder != null) {
                try {
                    builder.close();
                } catch (Throwable ignore) {
                }
            }
            if (c2 != null) {
                try {
                    c2.rollback();
                } catch (Throwable ignore) {
                }
                try {
                    c2.setAutoCommit(true);
                } catch (Throwable ignore) {
                }
                try {
                    c2.close();
                } catch (Throwable ignore) {
                }
            }
            cleanup(t);
        }
    }
}
