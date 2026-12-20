/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.FourteenthRoundHash;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.index.Cursor;
import com.lealone.db.index.Index;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.index.hash.UniqueHashIndex;
import com.lealone.db.row.Row;
import com.lealone.db.row.SearchRow;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueInt;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-14 Phase B2 query/consistency regressions:
 * (1) find() must validate that a row snapshotted by rowKey still belongs to
 * the queried key when fetching it (non-unique deterministic cursor snapshot,
 * plus concurrent unique update/find stress);
 * (2) pending base-version history is cleared once no published commitUndo
 * references it, so keyBaseVersions/rowBaseVersions cannot grow unbounded.
 */
public class FourteenthRoundHashFindTest extends TenthRoundDdlTestSupport {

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

    @SuppressWarnings("unchecked")
    private Map<Value, ?> rawRows(HashIndex<?> index) throws Exception {
        Field f = HashIndex.class.getDeclaredField("rows");
        f.setAccessible(true);
        return (Map<Value, ?>) f.get(index);
    }

    @SuppressWarnings("unchecked")
    private Map<Value, Long> keyBaseVersions(HashIndex<?> index) throws Exception {
        Field f = HashIndex.class.getDeclaredField("keyBaseVersions");
        f.setAccessible(true);
        return (Map<Value, Long>) f.get(index);
    }

    @SuppressWarnings("unchecked")
    private Map<Long, Long> rowBaseVersions(HashIndex<?> index) throws Exception {
        Field f = HashIndex.class.getDeclaredField("rowBaseVersions");
        f.setAccessible(true);
        return (Map<Long, Long>) f.get(index);
    }

    private HashIndex<?> findHashIndex(Table t, String namePrefix) {
        for (Index i : t.getIndexes()) {
            if (i instanceof HashIndex && i.getName().startsWith(namePrefix)) {
                return (HashIndex<?>) i;
            }
        }
        return null;
    }

    private void cleanup(String table) {
        try (Connection c = getConnection(); Statement s = c.createStatement()) {
            s.execute("SET AUTOCOMMIT TRUE");
            s.executeUpdate("DROP TABLE IF EXISTS " + table);
        } catch (Throwable ignore) {
        }
    }

    private SearchRow searchRow(Table table, int columnId, int value) {
        Row row = table.getTemplateRow();
        row.setValue(columnId, ValueInt.get(value));
        return row;
    }

    private int cnt(Connection c, String sql) throws Exception {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    @Test
    public void nonUniqueStaleSnapshotCursorDoesNotReturnRowMovedToAnotherKey()
            throws Exception {
        String t = "R14H_FIND_NU";
        cleanup(t);
        Connection c2 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            executeUpdate("CREATE HASH INDEX " + t + "_IDX ON " + t + "(a)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
            Table table = table(t);
            HashIndex<?> idx = findHashIndex(table, t + "_IDX");
            assertNotNull(idx);
            int aColumnId = table.getColumn("A").getColumnId();

            c2 = getConnection();
            c2.setAutoCommit(true);
            try (Statement s = c2.createStatement()) {
                s.executeQuery("SELECT 1").close();
            }
            ServerSession readSession = (ServerSession) ((JdbcConnection) c2).getSession();
            SearchRow first = searchRow(table, aColumnId, 10);
            Cursor cursor = idx.find(readSession, first, first);
            // While the cursor holds its snapshot rowKey, another transaction
            // commits a move of the row from key 10 to key 20.
            executeUpdate("UPDATE " + t + " SET a=20 WHERE id=1");
            assertFalse("stale snapshot cursor must not return row now owning key 20",
                    cursor.next());
            assertEquals(1, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE a=20"));

            // The reverse direction must behave the same for a fresh query on 10.
            Cursor empty = idx.find(readSession, first, first);
            assertFalse("no row remains under key 10", empty.next());
        } finally {
            if (c2 != null) {
                try {
                    c2.close();
                } catch (Throwable ignore) {
                }
            }
            cleanup(t);
        }
    }

    @Test
    public void buildingCursorSkipsRowMovedToAnotherKey() throws Exception {
        String t = "R14H_FIND_NUB";
        cleanup(t);
        Connection c2 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            executeUpdate("CREATE HASH INDEX " + t + "_IDX ON " + t + "(a)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
            Table table = table(t);
            HashIndex<?> idx = findHashIndex(table, t + "_IDX");
            assertNotNull(idx);
            idx.setBuilding(true);
            int aColumnId = table.getColumn("A").getColumnId();

            c2 = getConnection();
            c2.setAutoCommit(true);
            try (Statement s = c2.createStatement()) {
                s.executeQuery("SELECT 1").close();
            }
            ServerSession readSession = (ServerSession) ((JdbcConnection) c2).getSession();
            SearchRow first = searchRow(table, aColumnId, 10);
            Cursor cursor = idx.find(readSession, first, first);
            executeUpdate("UPDATE " + t + " SET a=20 WHERE id=1");
            assertFalse("building cursor must skip row moved to key 20", cursor.next());
            idx.setBuilding(false);
        } finally {
            if (c2 != null) {
                try {
                    c2.close();
                } catch (Throwable ignore) {
                }
            }
            cleanup(t);
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    public void uniqueFindValidatesRowKeyAgainstCurrentRowKey() throws Exception {
        String t = "R14H_FIND_U";
        cleanup(t);
        Connection c2 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,10),(2,20)");
            Table table = table(t);
            UniqueHashIndex idx = (UniqueHashIndex) findHashIndex(table, t + "_U");
            assertNotNull(idx);
            int aColumnId = table.getColumn("A").getColumnId();

            c2 = getConnection();
            c2.setAutoCommit(true);
            try (Statement s = c2.createStatement()) {
                s.executeQuery("SELECT 1").close();
            }
            ServerSession readSession = (ServerSession) ((JdbcConnection) c2).getSession();

            // Simulate the exact race outcome: the rowKey captured for key 20
            // is stale and points to row 1, whose current key is 10. find()
            // must re-validate the fetched row and never return it for key 20.
            Map<Value, Long> rows = (Map<Value, Long>) (Map<?, ?>) rawRows(idx);
            rows.put(ValueInt.get(20), Long.valueOf(1L));
            SearchRow first20 = searchRow(table, aColumnId, 20);
            Cursor stale = idx.find(readSession, first20, first20);
            assertFalse("unique find must reject row whose current key is 10",
                    stale.next());

            SearchRow first10 = searchRow(table, aColumnId, 10);
            Cursor valid = idx.find(readSession, first10, first10);
            assertTrue(valid.next());
            Row row = valid.get();
            assertNotNull(row);
            assertEquals(10, row.getValue(aColumnId).getInt());
        } finally {
            if (c2 != null) {
                try {
                    c2.close();
                } catch (Throwable ignore) {
                }
            }
            cleanup(t);
        }
    }

    @Test
    public void baseVersionHistoryClearedWhenNoPendingCommitUndo() throws Exception {
        String t = "R14H_VER";
        cleanup(t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL, c int)");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
            executeUpdate("CREATE HASH INDEX " + t + "_N ON " + t + "(c)");
            Table table = table(t);
            HashIndex<?> unique = findHashIndex(table, t + "_U");
            HashIndex<?> nonUnique = findHashIndex(table, t + "_N");
            assertNotNull(unique);
            assertNotNull(nonUnique);

            for (int i = 1; i <= 50; i++) {
                executeUpdate("INSERT INTO " + t + " VALUES(" + i + "," + (i * 10) + "," + i + ")");
            }
            for (int i = 1; i <= 20; i++) {
                executeUpdate("UPDATE " + t + " SET a=" + (i * 10 + 1) + ", c=" + (i + 100)
                        + " WHERE id=" + i);
            }
            for (int i = 41; i <= 50; i++) {
                executeUpdate("DELETE FROM " + t + " WHERE id=" + i);
            }
            assertEquals(40, count("SELECT COUNT(*) FROM " + t));

            assertTrue("unique keyBaseVersions must be cleared, size="
                    + keyBaseVersions(unique).size(), keyBaseVersions(unique).isEmpty());
            assertTrue("unique rowBaseVersions must be cleared, size="
                    + rowBaseVersions(unique).size(), rowBaseVersions(unique).isEmpty());
            assertTrue("non-unique keyBaseVersions must be cleared, size="
                    + keyBaseVersions(nonUnique).size(), keyBaseVersions(nonUnique).isEmpty());
            assertTrue("non-unique rowBaseVersions must be cleared, size="
                    + rowBaseVersions(nonUnique).size(), rowBaseVersions(nonUnique).isEmpty());
            assertTrue("unique raw map must still hold rows",
                    !rawRows(unique).isEmpty());
        } finally {
            cleanup(t);
        }
    }
}
