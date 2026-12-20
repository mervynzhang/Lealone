/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.LinkedTransferQueue;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.Database;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.index.Cursor;
import com.lealone.db.index.Index;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.index.hash.NonUniqueHashIndex;
import com.lealone.db.index.hash.UniqueHashIndex;
import com.lealone.db.row.Row;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueInt;
import com.lealone.db.value.ValueNull;
import com.lealone.db.value.ValueString;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Ninth-round hash index regressions: unique remove ownership + bounds/null
 * safety, NULLS NOT DISTINCT NULL key normalization, non-unique duplicate row
 * keys/remove-all-copies, and atomic per-key add/remove under concurrency.
 */
public class NinthRoundDdlHashIndexTest extends SqlAssertTestBase {

    private ServerSession serverSession() {
        return (ServerSession) ((JdbcConnection) conn).getSession();
    }

    private Table table(String name) {
        ServerSession session = serverSession();
        Database db = session.getDatabase();
        Schema schema = db.getSchema(session, "PUBLIC");
        return schema.getTableOrView(session, name);
    }

    private Index findIndex(Table t, String name) {
        for (Index index : t.getIndexes()) {
            if (name.equalsIgnoreCase(index.getName())) {
                return index;
            }
        }
        fail("index not found: " + name);
        return null;
    }

    private List<Row> rows(Table t) {
        ServerSession session = serverSession();
        List<Row> list = new ArrayList<>();
        Cursor cursor = t.getScanIndex(session).find(session, null, null);
        while (cursor.next()) {
            Row row = cursor.get();
            if (row != null && row.getColumns() != null) {
                list.add(row);
            }
        }
        return list;
    }

    private boolean uniqueIndexHas(UniqueHashIndex index, int keyValue) {
        ServerSession session = serverSession();
        Row probe = new Row(-1,
                new Value[] { ValueNull.INSTANCE, ValueInt.get(keyValue), ValueNull.INSTANCE });
        Cursor cursor = index.find(session, probe, probe);
        return cursor.next() && cursor.get() != null;
    }

    private boolean uniqueIndexHasNullKey(UniqueHashIndex index) {
        ServerSession session = serverSession();
        Row probe = new Row(-1, new Value[] { ValueNull.INSTANCE, ValueNull.INSTANCE });
        Cursor cursor = index.find(session, probe, probe);
        return cursor.next() && cursor.get() != null;
    }

    private int countIndexRows(NonUniqueHashIndex index, int keyValue) {
        ServerSession session = serverSession();
        Row probe = new Row(-1, new Value[] { ValueInt.get(keyValue) });
        Cursor cursor = index.find(session, probe, probe);
        int count = 0;
        while (cursor.next()) {
            count++;
        }
        return count;
    }

    @SuppressWarnings("unchecked")
    private Map<Value, ?> rawRows(HashIndex<?> index) throws Exception {
        Field field = HashIndex.class.getDeclaredField("rows");
        field.setAccessible(true);
        return (Map<Value, ?>) field.get(index);
    }

    @Test
    public void uniqueHashIndexRemoveOnlyOwnsEntryAndHandlesBadArrays() throws Exception {
        String t = "N9_UHASH_REMOVE";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL, b varchar(10))");
            executeUpdate("CREATE UNIQUE HASH INDEX n9_uhash_idx ON " + t + "(a)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, 11, 'x'), (2, 22, 'y')");
            Table table = table(t);
            table.flushIndexOperations();
            Index raw = findIndex(table, "N9_UHASH_IDX");
            assertTrue("expected UniqueHashIndex but was " + raw.getClass().getName(),
                    raw instanceof UniqueHashIndex);
            UniqueHashIndex index = (UniqueHashIndex) raw;
            ServerSession session = serverSession();
            AsyncResultHandler<Integer> handler = AsyncResultHandler.emptyHandler();
            List<Row> rows = rows(table);
            Row row1 = null;
            Row row2 = null;
            for (Row row : rows) {
                int a = row.getColumns()[1].getInt();
                if (a == 11) {
                    row1 = row;
                } else if (a == 22) {
                    row2 = row;
                }
            }
            assertNotNull(row1);
            assertNotNull(row2);
            assertTrue(uniqueIndexHas(index, 11));
            assertTrue(uniqueIndexHas(index, 22));

            // Short/null/out-of-bounds old layout arrays are no-ops, never an
            // NPE/AIOOBE.
            index.remove(session, row1, null, true, handler);
            index.remove(session, row1, new Value[0], true, handler);
            index.remove(session, row1, new Value[] { null }, true, handler);
            index.remove(session, row1, new Value[] { ValueInt.get(1) }, true, handler);
            index.remove(session, row1, new Value[] { ValueInt.get(1), null }, true, handler);

            // Wrong key owned by another row must not remove that row's entry.
            index.remove(session, row1,
                    new Value[] { ValueInt.get(1), ValueInt.get(22), ValueString.get("x") },
                    true, handler);
            // Old-layout-like array with a non-matching key is also a no-op.
            index.remove(session, row1,
                    new Value[] { ValueInt.get(1), ValueString.get("x") }, true, handler);
            assertTrue("row1 entry must survive invalid removes", uniqueIndexHas(index, 11));
            assertTrue("row2 entry must not be removed by row1", uniqueIndexHas(index, 22));
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);
            assertSqlFails("INSERT INTO " + t + " VALUES(3, 22, 'z')", ErrorCode.DUPLICATE_KEY_1);

            // Removing the actual owned entry works and adding it back is
            // idempotent for the same row key.
            index.remove(session, row1, row1.getColumns(), true, handler);
            assertFalse(uniqueIndexHas(index, 11));
            assertTrue(uniqueIndexHas(index, 22));
            index.add(session, row1, handler);
            index.add(session, row1, handler);
            assertTrue(uniqueIndexHas(index, 11));
            assertSqlFails("INSERT INTO " + t + " VALUES(3, 11, 'z')", ErrorCode.DUPLICATE_KEY_1);

            // Short/null search rows must not throw; they find nothing.
            Row shortProbe = new Row(-1, new Value[] { ValueInt.get(1) });
            Cursor c = index.find(session, shortProbe, shortProbe);
            assertFalse(c.next());
            Row nullProbe = new Row(-1, null);
            c = index.find(session, nullProbe, nullProbe);
            assertFalse(c.next());
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void uniqueHashNullableNullsNotDistinctNormalizesNullKey() throws Exception {
        String t = "N9_UHASH_NULL_KEY";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(10))");
            executeUpdate("CREATE UNIQUE HASH INDEX n9_uhash_null_idx ON " + t
                    + "(s) NULLS NOT DISTINCT");
            executeUpdate("INSERT INTO " + t + " VALUES(1, NULL)");
            Table table = table(t);
            table.flushIndexOperations();
            Index raw = findIndex(table, "N9_UHASH_NULL_IDX");
            assertTrue("expected UniqueHashIndex but was " + raw.getClass().getName(),
                    raw instanceof UniqueHashIndex);
            UniqueHashIndex index = (UniqueHashIndex) raw;
            ServerSession session = serverSession();
            AsyncResultHandler<Integer> handler = AsyncResultHandler.emptyHandler();
            assertTrue(uniqueIndexHasNullKey(index));
            assertSqlFails("INSERT INTO " + t + " VALUES(2, NULL)", ErrorCode.DUPLICATE_KEY_1);
            Row row = rows(table).get(0);

            // A Java null slot in the index column normalizes to ValueNull, so
            // direct remove matches the NULL entry.
            index.remove(session, row,
                    new Value[] { row.getColumns()[0], null }, true, handler);
            assertFalse(uniqueIndexHasNullKey(index));
            index.add(session, row, handler);
            assertTrue(uniqueIndexHasNullKey(index));

            index.remove(session, row, row.getColumns(), true, handler);
            assertFalse(uniqueIndexHasNullKey(index));
            index.add(session, row, handler);
            assertTrue(uniqueIndexHasNullKey(index));

            executeUpdate("DELETE FROM " + t + " WHERE s IS NULL");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t);
            executeUpdate("INSERT INTO " + t + " VALUES(2, NULL)");
            assertSqlFails("INSERT INTO " + t + " VALUES(3, NULL)", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void nonUniqueHashIndexDeduplicatesAndRemovesAllCopies() throws Exception {
        String t = "N9_NHASH_DEDUPE";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(a int, b int)");
            executeUpdate("CREATE HASH INDEX n9_nhash_idx ON " + t + "(a)");
            executeUpdate("INSERT INTO " + t + " VALUES(5, 1), (5, 2), (6, 3)");
            Table table = table(t);
            table.flushIndexOperations();
            Index raw = findIndex(table, "N9_NHASH_IDX");
            assertTrue("expected NonUniqueHashIndex but was " + raw.getClass().getName(),
                    raw instanceof NonUniqueHashIndex);
            NonUniqueHashIndex index = (NonUniqueHashIndex) raw;
            ServerSession session = serverSession();
            AsyncResultHandler<Integer> handler = AsyncResultHandler.emptyHandler();
            List<Row> rows = rows(table);
            Row row1 = null;
            Row row2 = null;
            for (Row row : rows) {
                if (row.getColumns()[0].getInt() == 5) {
                    if (row.getColumns()[1].getInt() == 1) {
                        row1 = row;
                    } else if (row.getColumns()[1].getInt() == 2) {
                        row2 = row;
                    }
                }
            }
            assertNotNull(row1);
            assertNotNull(row2);
            assertEquals(2, countIndexRows(index, 5));

            // Re-adding the same row key must not duplicate the queue entry.
            index.add(session, row1, handler);
            index.add(session, row1, handler);
            assertEquals(2, countIndexRows(index, 5));

            // Force duplicate copies to prove remove cleans every copy of the
            // row key while preserving the other row's entry.
            Value key5 = ValueInt.get(5);
            LinkedTransferQueue<Long> queue = (LinkedTransferQueue<Long>) rawRows(index).get(key5);
            assertNotNull(queue);
            queue.add(Long.valueOf(row1.getKey()));
            queue.add(Long.valueOf(row1.getKey()));
            assertEquals(4, queue.size());
            index.remove(session, row1, row1.getColumns(), true, handler);
            assertFalse(index.containsKey(key5, row1.getKey()));
            assertTrue(index.containsKey(key5, row2.getKey()));
            assertEquals(1, queue.size());
            assertEquals(1, countIndexRows(index, 5));

            // Removing the last entry drops the empty queue from the map.
            index.remove(session, row2, row2.getColumns(), true, handler);
            assertFalse(rawRows(index).containsKey(key5));
            assertEquals(0, countIndexRows(index, 5));

            // Direct malformed arrays/rows are no-ops without NPE/AIOOBE.
            Row synthetic = new Row(9999L, new Value[] { ValueInt.get(5), ValueInt.get(9) });
            index.remove(session, synthetic, null, true, handler);
            index.remove(session, synthetic, new Value[0], true, handler);
            index.remove(session, synthetic, new Value[] { null }, true, handler);
            index.add(session, new Row(9998L, new Value[0]), handler);
            index.add(session, new Row(9997L, null), handler);

            // Null index values normalize to ValueNull for both add and remove.
            Row nullRow = new Row(8888L, new Value[] { null });
            index.add(session, nullRow, handler);
            assertTrue(index.containsKey(ValueNull.INSTANCE, 8888L));
            index.remove(session, nullRow, new Value[] { null }, true, handler);
            assertFalse(index.containsKey(ValueNull.INSTANCE, 8888L));
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void nonUniqueHashIndexConcurrentAddRemoveDoesNotLoseEntries() throws Exception {
        String t = "N9_NHASH_CONC";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(a int)");
            executeUpdate("CREATE HASH INDEX n9_nhash_conc_idx ON " + t + "(a)");
            Table table = table(t);
            table.flushIndexOperations();
            Index raw = findIndex(table, "N9_NHASH_CONC_IDX");
            assertTrue(raw instanceof NonUniqueHashIndex);
            NonUniqueHashIndex index = (NonUniqueHashIndex) raw;
            ServerSession session = serverSession();
            AsyncResultHandler<Integer> handler = AsyncResultHandler.emptyHandler();
            Value key = ValueInt.get(777);
            Row baseRow = new Row(1L, new Value[] { key });
            Value[] baseCols = new Value[] { key };
            final int iterations = 400;
            CyclicBarrier start = new CyclicBarrier(3);
            CyclicBarrier done = new CyclicBarrier(3);
            AtomicReference<Throwable> error = new AtomicReference<>();
            Thread remover = new Thread(() -> {
                try {
                    for (int i = 0; i < iterations; i++) {
                        start.await();
                        index.remove(session, baseRow, baseCols, true, handler);
                        done.await();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Throwable e) {
                    error.compareAndSet(null, e);
                }
            }, "n9-hash-remover");
            Thread adder = new Thread(() -> {
                try {
                    for (int i = 0; i < iterations; i++) {
                        start.await();
                        Row row = new Row(100000L + i, new Value[] { key });
                        index.add(session, row, handler);
                        done.await();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Throwable e) {
                    error.compareAndSet(null, e);
                }
            }, "n9-hash-adder");
            remover.setDaemon(true);
            adder.setDaemon(true);
            remover.start();
            adder.start();
            boolean lost = false;
            try {
                for (int i = 0; i < iterations; i++) {
                    // Ensure the queue has the base entry so the remover races
                    // to empty/remove it exactly while the adder adds a new
                    // row key for the same hash key.
                    index.add(session, baseRow, handler);
                    start.await();
                    done.await();
                    if (!index.containsKey(key, 100000L + i)) {
                        lost = true;
                        break;
                    }
                    index.remove(session, new Row(100000L + i, new Value[] { key }),
                            new Value[] { key }, true, handler);
                }
            } finally {
                remover.interrupt();
                adder.interrupt();
                remover.join(5000);
                adder.join(5000);
            }
            assertNull("worker error: " + error.get(), error.get());
            assertFalse("concurrent remove lost a newly added row key", lost);
            assertFalse(remover.isAlive());
            assertFalse(adder.isAlive());
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
