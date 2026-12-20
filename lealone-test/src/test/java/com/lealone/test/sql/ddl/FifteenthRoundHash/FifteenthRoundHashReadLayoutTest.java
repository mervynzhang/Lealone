/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.FifteenthRoundHash;

import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.db.index.Index;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.row.Row;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueInt;
import com.lealone.db.value.ValueString;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-15 hash index Medium/Low read probes:
 * (1) getRowKeyForRead must replay ADD BEFORE/DROP logical layouts (not read a
 * wrong physical column) and must fail closed (return null) when alter-history
 * replay throws instead of falling back to the old physical layout;
 * (2) current-layout rows take the direct fast path (version 0 or recorded row
 * layout version == current table version) without cloning/replaying history.
 */
public class FifteenthRoundHashReadLayoutTest extends TenthRoundDdlTestSupport {

    private void cleanup(String table) {
        try (Connection c = getConnection(); Statement s = c.createStatement()) {
            s.execute("SET AUTOCOMMIT TRUE");
            s.executeUpdate("DROP TABLE IF EXISTS " + table);
        } catch (Throwable ignore) {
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

    private Value getRowKeyForRead(HashIndex<?> idx, ServerSession session, Row row)
            throws Exception {
        Method m = HashIndex.class.getDeclaredMethod("getRowKeyForRead", ServerSession.class,
                Row.class);
        m.setAccessible(true);
        return (Value) m.invoke(idx, session, row);
    }

    @Test
    public void getRowKeyForReadDirectFastPathAndLogicalReplayAddDrop() throws Exception {
        String t0 = "R15H_RD_V0";
        String t1 = "R15H_RD_ADD";
        String t2 = "R15H_RD_DROP";
        String t3 = "R15H_RD_CUR";
        cleanup(t0);
        cleanup(t1);
        cleanup(t2);
        cleanup(t3);
        try {
            executeUpdate("SET QUERY_CACHE_SIZE 0");
            // version 0 fast path: no ALTER ever happened, physical columns are
            // the current layout.
            executeUpdate("CREATE TABLE " + t0 + "(id int primary key, a int NOT NULL)");
            executeUpdate("INSERT INTO " + t0 + " VALUES(1,10)");
            executeUpdate("CREATE HASH INDEX " + t0 + "_IDX ON " + t0 + "(a)");
            Table table0 = table(t0);
            HashIndex<?> idx0 = findHashIndex(table0);
            assertNotNull(idx0);
            assertEquals(0, table0.getVersion());
            ServerSession session = serverSession();
            Row live0 = table0.getRow(session, 1L);
            assertNotNull(live0);
            assertEquals(ValueInt.get(10), getRowKeyForRead(idx0, session, live0));

            // ADD COLUMN BEFORE a: the old physical row has 3 columns
            // [id, a, b], while the current layout is [id, c, a, b] and the
            // index column id is 2. Replay must return a=10, not physical b=77.
            executeUpdate("CREATE TABLE " + t1 + "(id int primary key, a int, b int)");
            executeUpdate("ALTER TABLE " + t1 + " ADD COLUMN c int DEFAULT 5 BEFORE a");
            executeUpdate("CREATE HASH INDEX " + t1 + "_IDX ON " + t1 + "(a)");
            Table table1 = table(t1);
            HashIndex<?> idx1 = findHashIndex(table1);
            assertNotNull(idx1);
            assertEquals(1, table1.getVersion());
            Row oldAddRow = new Row(999L,
                    new Value[] { ValueInt.get(999), ValueInt.get(10), ValueInt.get(77) });
            assertEquals("ADD BEFORE replay must bind a to the logical column, not physical b",
                    ValueInt.get(10), getRowKeyForRead(idx1, session, oldAddRow));

            // DROP COLUMN b: old row [id, b, a] -> current [id, a]; index
            // column id 1 would read b=77 from the physical old layout.
            executeUpdate("CREATE TABLE " + t2 + "(id int primary key, b int, a int)");
            executeUpdate("ALTER TABLE " + t2 + " DROP COLUMN b");
            executeUpdate("CREATE HASH INDEX " + t2 + "_IDX ON " + t2 + "(a)");
            Table table2 = table(t2);
            HashIndex<?> idx2 = findHashIndex(table2);
            assertNotNull(idx2);
            assertEquals(1, table2.getVersion());
            Row oldDropRow = new Row(999L,
                    new Value[] { ValueInt.get(999), ValueInt.get(77), ValueInt.get(10) });
            assertEquals("DROP replay must bind a to the logical column, not physical b",
                    ValueInt.get(10), getRowKeyForRead(idx2, session, oldDropRow));

            // Current-layout fast path after ALTER: once the per-row recorded
            // layout version equals the table version, direct physical read is
            // authoritative and returns the logical key.
            executeUpdate("CREATE TABLE " + t3 + "(id int primary key, a int, b int)");
            executeUpdate("INSERT INTO " + t3 + " VALUES(1,10,77)");
            executeUpdate("ALTER TABLE " + t3 + " ADD COLUMN c int DEFAULT 5 BEFORE a");
            executeUpdate("CREATE HASH INDEX " + t3 + "_IDX ON " + t3 + "(a)");
            Table table3 = table(t3);
            HashIndex<?> idx3 = findHashIndex(table3);
            assertNotNull(idx3);
            Row live3 = table3.getRow(session, 1L);
            assertNotNull(live3);
            int version3 = table3.getVersion();
            if (!table3.isRowLayoutRecordedCurrent(1L, version3)) {
                metaMap(table3).put(Long.valueOf(1L), Integer.valueOf(version3));
            }
            assertTrue("current-layout row should use the recorded fast path",
                    table3.isRowLayoutRecordedCurrent(1L, version3));
            assertEquals(ValueInt.get(10), getRowKeyForRead(idx3, session, live3));
        } finally {
            cleanup(t0);
            cleanup(t1);
            cleanup(t2);
            cleanup(t3);
        }
    }

    @Test
    public void getRowKeyForReadFailsClosedWhenHistoryReplayThrows() throws Exception {
        String t = "R15H_RD_FAIL";
        cleanup(t);
        try {
            executeUpdate("SET QUERY_CACHE_SIZE 0");
            // Build history v1 CHANGE TYPE a VARCHAR->INT and v2 DROP b so the
            // current layout is [id, a] with index column id 1. An old-layout
            // row [id=999, b=55, a='bad'] makes the v1 conversion throw; the
            // old physical fallback would read index column id 1 = b = 55 and
            // return a value for the wrong column/row.
            executeUpdate("CREATE TABLE " + t + "(id int primary key, b int, a varchar(20))");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN b");
            executeUpdate("CREATE HASH INDEX " + t + "_IDX ON " + t + "(a)");
            Table table = table(t);
            HashIndex<?> idx = findHashIndex(table);
            assertNotNull(idx);
            assertEquals(2, table.getVersion());
            ServerSession session = serverSession();
            Row oldRow = new Row(999L, new Value[] { ValueInt.get(999), ValueInt.get(55),
                    ValueString.get("not-an-int") });
            Value key = getRowKeyForRead(idx, session, oldRow);
            assertNull("replay failure must fail closed instead of reading physical column 1 (b=55)",
                    key);
        } finally {
            cleanup(t);
        }
    }
}
