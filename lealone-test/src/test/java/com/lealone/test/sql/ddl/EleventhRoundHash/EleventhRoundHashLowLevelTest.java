/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.EleventhRoundHash;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedTransferQueue;

import org.junit.Test;

import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.index.Index;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.index.hash.NonUniqueHashIndex;
import com.lealone.db.index.hash.UniqueHashIndex;
import com.lealone.db.row.Row;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueInt;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-11 Phase B2 L11/L12 regressions: RowKeyBucket collection invariants and
 * HashIndex close/isClosed lifecycle cleanup.
 */
public class EleventhRoundHashLowLevelTest extends TenthRoundDdlTestSupport {

    private Index findIndex(Table t, String name) {
        for (Index index : t.getIndexes()) {
            if (name.equalsIgnoreCase(index.getName())) {
                return index;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private Map<Value, ?> rawRows(HashIndex<?> index) throws Exception {
        Field field = HashIndex.class.getDeclaredField("rows");
        field.setAccessible(true);
        return (Map<Value, ?>) field.get(index);
    }

    @SuppressWarnings("unchecked")
    private Map<?, ?> txStates(HashIndex<?> index) throws Exception {
        Field field = HashIndex.class.getDeclaredField("txStates");
        field.setAccessible(true);
        return (Map<?, ?>) field.get(index);
    }

    @SuppressWarnings("unchecked")
    private Map<?, ?> reservations(UniqueHashIndex index) throws Exception {
        Field field = UniqueHashIndex.class.getDeclaredField("keyReservations");
        field.setAccessible(true);
        return (Map<?, ?>) field.get(index);
    }

    @Test
    public void rowKeyBucketInheritedMethodsStayConsistentWithCounts() throws Exception {
        String t = "R11B2_LOW_BUCKET";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int)");
            executeUpdate("CREATE HASH INDEX r11b2_low_bucket_idx ON " + t + "(a)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,5),(2,5)");
            Table table = table(t);
            NonUniqueHashIndex index = (NonUniqueHashIndex) findIndex(table,
                    "R11B2_LOW_BUCKET_IDX");
            assertNotNull(index);
            Map<Value, ?> raw = rawRows(index);
            Object bucketObj = raw.get(ValueInt.get(5));
            assertTrue(bucketObj instanceof LinkedTransferQueue);
            @SuppressWarnings("unchecked")
            LinkedTransferQueue<Long> queue = (LinkedTransferQueue<Long>) bucketObj;
            assertEquals(2, queue.size());
            String s = queue.toString();
            assertTrue("toString must include elements: " + s, s.contains("1") && s.contains("2"));
            Object[] array = queue.toArray();
            assertEquals(2, array.length);

            // Direct duplicate injection must stay consistent across size,
            // iterator, toArray and toString.
            queue.add(Long.valueOf(1L));
            queue.add(Long.valueOf(1L));
            assertEquals(4, queue.size());
            assertEquals(4, queue.toArray().length);
            List<Long> seen = new ArrayList<>();
            for (Long rowKey : queue) {
                seen.add(rowKey);
            }
            assertEquals(4, seen.size());
            Collections.sort(seen);
            assertEquals(Arrays.asList(1L, 1L, 1L, 2L), seen);
            String dupString = queue.toString();
            assertNotNull(dupString);

            // iterator.remove removes exactly one occurrence and keeps counts.
            Iterator<Long> it = queue.iterator();
            Long first = it.next();
            assertEquals(Long.valueOf(1L), first);
            it.remove();
            assertEquals(3, queue.size());
            assertEquals(3, queue.toArray().length);
            assertEquals(3, queue.stream().count());

            // Index remove clears every remaining copy of the row key and drops
            // the bucket when empty.
            Row row1 = new Row(1L, new Value[] { ValueInt.get(1), ValueInt.get(5) });
            Row row2 = new Row(2L, new Value[] { ValueInt.get(2), ValueInt.get(5) });
            index.remove(serverSession(), row1, row1.getColumns(), true,
                    AsyncResultHandler.emptyHandler());
            assertNotNull("row2 still present", raw.get(ValueInt.get(5)));
            assertFalse(index.containsKey(ValueInt.get(5), 1L));
            assertTrue(index.containsKey(ValueInt.get(5), 2L));
            index.remove(serverSession(), row2, row2.getColumns(), true,
                    AsyncResultHandler.emptyHandler());
            assertNull("empty bucket must be reclaimed", raw.get(ValueInt.get(5)));

            // poll/drainTo/clear keep the underlying queue and counts in sync.
            executeUpdate("INSERT INTO " + t + " VALUES(3,7),(4,7)");
            @SuppressWarnings("unchecked")
            LinkedTransferQueue<Long> q2 = (LinkedTransferQueue<Long>) raw.get(ValueInt.get(7));
            assertNotNull(q2);
            q2.add(Long.valueOf(3L));
            assertEquals(3, q2.size());
            Long polled = q2.poll();
            assertNotNull(polled);
            assertEquals(2, q2.size());
            assertEquals(2, q2.toArray().length);
            List<Long> drained = new ArrayList<>();
            assertEquals(2, q2.drainTo(drained));
            assertEquals(2, drained.size());
            assertTrue(q2.isEmpty());
            assertEquals(0, q2.size());

            // clear() resets counts/size/iteration.
            q2.clear();
            q2.add(Long.valueOf(9L));
            q2.add(Long.valueOf(9L));
            assertFalse(q2.isEmpty());
            q2.clear();
            assertTrue(q2.isEmpty());
            assertEquals(0, q2.size());
            assertFalse(q2.iterator().hasNext());
            assertEquals(0, q2.toArray().length);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void closeAndRemoveClearHashIndexStateAndStopRebuilder() throws Exception {
        String t = "R11B2_LOW_CLOSE";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t
                    + "(id int primary key, a int NOT NULL, s varchar(10))");
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_low_close_u ON " + t + "(a)");
            executeUpdate("CREATE HASH INDEX r11b2_low_close_n ON " + t + "(s)");
            Table table = table(t);
            UniqueHashIndex unique = (UniqueHashIndex) findIndex(table, "R11B2_LOW_CLOSE_U");
            NonUniqueHashIndex nonUnique = (NonUniqueHashIndex) findIndex(table,
                    "R11B2_LOW_CLOSE_N");
            assertNotNull(unique);
            assertNotNull(nonUnique);
            assertFalse(unique.isClosed());
            assertFalse(nonUnique.isClosed());

            // Create pending overlay/reservation state, then close the index.
            Connection c2 = getConnection();
            try {
                c2.setAutoCommit(false);
                Statement s2 = c2.createStatement();
                s2.executeUpdate("INSERT INTO " + t + " VALUES(1,10,'x')");
                assertFalse(txStates(unique).isEmpty());
                assertFalse(reservations(unique).isEmpty());
                unique.close(null);
                assertTrue(unique.isClosed());
                assertTrue("close must clear rows", rawRows(unique).isEmpty());
                assertTrue("close must clear txStates", txStates(unique).isEmpty());
                assertTrue("close must clear reservations", reservations(unique).isEmpty());
                // Closed index operations are inert rather than corrupting state.
                unique.add(serverSession(),
                        new Row(2L, new Value[] { ValueInt.get(2), ValueInt.get(20),
                                com.lealone.db.value.ValueString.get("y") }),
                        AsyncResultHandler.emptyHandler());
                assertTrue(rawRows(unique).isEmpty());
                c2.rollback();
                c2.setAutoCommit(true);
            } finally {
                c2.close();
            }
            // remove() also cleans rows/txStates/reservations and marks closed.
            executeUpdate("INSERT INTO " + t + " VALUES(3,30,'z')");
            assertFalse(rawRows(nonUnique).isEmpty());
            nonUnique.remove(null);
            assertTrue(nonUnique.isClosed());
            assertTrue(rawRows(nonUnique).isEmpty());
            assertTrue(txStates(nonUnique).isEmpty());

            // Closing an index while its async rebuilder is running stops it.
            String big = "R11B2_LOW_CLOSE_BUILD";
            executeUpdate("DROP TABLE IF EXISTS " + big);
            try {
                executeUpdate("CREATE TABLE " + big + "(id int primary key, a int NOT NULL)");
                final int rows = 2000;
                StringBuilder sql = new StringBuilder("INSERT INTO " + big + " VALUES");
                for (int i = 0; i < rows; i++) {
                    if (i > 0) {
                        sql.append(',');
                    }
                    sql.append('(').append(i).append(',').append(4000 + i).append(')');
                }
                executeUpdate(sql.toString());
                executeUpdate("CREATE UNIQUE HASH INDEX r11b2_low_close_build_idx ON " + big
                        + "(a)");
                HashIndex<?> building = (HashIndex<?>) findIndex(table(big),
                        "R11B2_LOW_CLOSE_BUILD_IDX");
                assertNotNull(building);
                building.close(null);
                long deadline = System.currentTimeMillis() + 10000;
                while ((!building.isClosed() || building.isBuilding())
                        && System.currentTimeMillis() < deadline) {
                    Thread.sleep(10);
                }
                assertTrue(building.isClosed());
                assertFalse("IndexRebuilder must stop on close", building.isBuilding());
                assertTrue(rawRows(building).isEmpty());
            } finally {
                executeUpdate("DROP TABLE IF EXISTS " + big);
            }
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void truncateClearsRowsAndReservationsButKeepsIndexUsable() throws Exception {
        String t = "R11B2_LOW_TRUNC";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t
                    + "(id int primary key, a int NOT NULL, s varchar(10))");
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_low_trunc_u ON " + t + "(a)");
            executeUpdate("CREATE HASH INDEX r11b2_low_trunc_n ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,10,'x'),(2,20,'x')");
            Table table = table(t);
            UniqueHashIndex unique = (UniqueHashIndex) findIndex(table, "R11B2_LOW_TRUNC_U");
            NonUniqueHashIndex nonUnique = (NonUniqueHashIndex) findIndex(table,
                    "R11B2_LOW_TRUNC_N");
            executeUpdate("TRUNCATE TABLE " + t);
            assertTrue(rawRows(unique).isEmpty());
            assertTrue(rawRows(nonUnique).isEmpty());
            assertTrue(txStates(unique).isEmpty());
            assertTrue(reservations(unique).isEmpty());
            assertFalse(unique.isClosed());
            assertFalse(nonUnique.isClosed());
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t);
            executeUpdate("INSERT INTO " + t + " VALUES(3,30,'y'),(4,40,'y')");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=30");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE s='y'");
            assertSqlFails("INSERT INTO " + t + " VALUES(5,30,'z')",
                    com.lealone.db.api.ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
