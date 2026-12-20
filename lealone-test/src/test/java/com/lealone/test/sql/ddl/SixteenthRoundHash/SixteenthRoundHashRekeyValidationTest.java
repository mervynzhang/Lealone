/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.SixteenthRoundHash;

import java.util.HashMap;
import java.util.Map;
import java.util.Collection;

import org.junit.Test;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueInt;
import com.lealone.db.value.ValueString;

/**
 * Round-16 hash index fail-closed rekey validation regressions. These call the
 * public hash index validation/prepare/apply entry points directly so the
 * uncovered base row, stale scan value, committed duplicate and changed-base
 * snapshot cases are deterministic for both unique and non-unique hash indexes
 * and for forward and rollback rekeys.
 */
public class SixteenthRoundHashRekeyValidationTest extends SixteenthRoundHashTestSupport {

    private long rowKeyOf(HashIndex<?> idx, Value key) throws Exception {
        Object rk = rawRows(idx).get(key);
        assertNotNull("missing base key " + key + " in " + rawRows(idx).keySet(), rk);
        if (rk instanceof Collection) {
            Collection<?> bucket = (Collection<?>) rk;
            assertFalse("empty bucket for key " + key, bucket.isEmpty());
            rk = bucket.iterator().next();
        }
        return ((Long) rk).longValue();
    }

    private void assertRetry(DbException e, String what) {
        assertEquals("expected retryable LOCK_TIMEOUT for " + what, ErrorCode.LOCK_TIMEOUT_1,
                e.getErrorCode());
        assertTrue("error should mention hash index for " + what,
                e.getMessage() != null && e.getMessage().contains("hash index"));
    }

    private void assertDuplicate(DbException e, String what) {
        assertEquals("expected duplicate key for " + what, ErrorCode.DUPLICATE_KEY_1,
                e.getErrorCode());
    }

    @Test
    public void uniqueForwardRekeyRejectsUncoveredStaleAndDuplicate() throws Exception {
        String t = "R16H_VAL_UF";
        String t2 = "R16H_VAL_UFD";
        cleanup(t);
        cleanup(t2);
        try {
            executeUpdate("SET QUERY_CACHE_SIZE 0");
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(20) NOT NULL)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'0020'),(2,'100')");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
            Table table = table(t);
            HashIndex<?> idx = findHashIndex(table);
            waitBuildDone(idx, 10000);
            Column source = table.getColumn("A");
            Column target = new Column("a", Value.INT);
            long rk1 = rowKeyOf(idx, ValueString.get("0020"));
            long rk2 = rowKeyOf(idx, ValueString.get("100"));

            HashMap<Long, Value> visible = new HashMap<>();
            visible.put(Long.valueOf(rk1), ValueInt.get(20));
            visible.put(Long.valueOf(rk2), ValueInt.get(100));
            idx.validateRekeyForChangeType(source, target, visible, -1, false);

            HashMap<Long, Value> missing = new HashMap<>(visible);
            missing.remove(Long.valueOf(rk1));
            try {
                idx.validateRekeyForChangeType(source, target, missing, -1, false);
                fail("uncovered committed base row must fail closed");
            } catch (DbException e) {
                assertRetry(e, "unique forward uncovered row");
            }

            HashMap<Long, Value> stale = new HashMap<>(visible);
            stale.put(Long.valueOf(rk1), ValueInt.get(999));
            try {
                idx.validateRekeyForChangeType(source, target, stale, -1, false);
                fail("stale scan value must fail closed");
            } catch (DbException e) {
                assertRetry(e, "unique forward stale row");
            }

            // Two committed rows whose target conversions collide must be a
            // real duplicate-key rejection, never a silent drop.
            executeUpdate("CREATE TABLE " + t2 + "(id int primary key, a varchar(20) NOT NULL)");
            executeUpdate("INSERT INTO " + t2 + " VALUES(1,'0020'),(2,'20')");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t2 + "_U ON " + t2 + "(a)");
            Table table2 = table(t2);
            HashIndex<?> idx2 = findHashIndex(table2);
            waitBuildDone(idx2, 10000);
            Column source2 = table2.getColumn("A");
            long a = rowKeyOf(idx2, ValueString.get("0020"));
            long b = rowKeyOf(idx2, ValueString.get("20"));
            HashMap<Long, Value> dup = new HashMap<>();
            dup.put(Long.valueOf(a), ValueInt.get(20));
            dup.put(Long.valueOf(b), ValueInt.get(20));
            try {
                idx2.validateRekeyForChangeType(source2, target, dup, -1, false);
                fail("committed collision must throw duplicate key");
            } catch (DbException e) {
                assertDuplicate(e, "unique forward duplicate");
            }
        } finally {
            cleanup(t);
            cleanup(t2);
        }
    }

    @Test
    public void uniqueRollbackRekeyRejectsUncoveredAndStale() throws Exception {
        String t = "R16H_VAL_URB";
        cleanup(t);
        try {
            executeUpdate("SET QUERY_CACHE_SIZE 0");
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(20) NOT NULL)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'0020'),(2,'100')");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
            HashIndex<?> idx = findHashIndex(table(t));
            waitBuildDone(idx, 10000);
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
            Table table = table(t);
            idx = findHashIndex(table);
            Column source = table.getColumn("A"); // current INT layout
            Column target = new Column("a", Value.STRING); // rollback target
            long rk1 = rowKeyOf(idx, ValueInt.get(20));
            long rk2 = rowKeyOf(idx, ValueInt.get(100));

            HashMap<Long, Value> visible = new HashMap<>();
            visible.put(Long.valueOf(rk1), ValueString.get("0020"));
            visible.put(Long.valueOf(rk2), ValueString.get("100"));
            idx.validateRekeyForChangeType(source, target, visible, -1, true);

            HashMap<Long, Value> missing = new HashMap<>(visible);
            missing.remove(Long.valueOf(rk2));
            try {
                idx.validateRekeyForChangeType(source, target, missing, -1, true);
                fail("rollback rekey must reject uncovered base row");
            } catch (DbException e) {
                assertRetry(e, "unique rollback uncovered row");
            }

            HashMap<Long, Value> stale = new HashMap<>(visible);
            stale.put(Long.valueOf(rk1), ValueString.get("999"));
            try {
                idx.validateRekeyForChangeType(source, target, stale, -1, true);
                fail("rollback rekey must reject stale restored key");
            } catch (DbException e) {
                assertRetry(e, "unique rollback stale row");
            }
        } finally {
            cleanup(t);
        }
    }

    @Test
    public void nonUniqueForwardAndRollbackRekeyValidation() throws Exception {
        String t = "R16H_VAL_NU";
        cleanup(t);
        try {
            executeUpdate("SET QUERY_CACHE_SIZE 0");
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(20) NOT NULL)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'0020'),(2,'20'),(3,'100')");
            executeUpdate("CREATE HASH INDEX " + t + "_N ON " + t + "(a)");
            Table table = table(t);
            HashIndex<?> idx = findHashIndex(table);
            waitBuildDone(idx, 10000);
            Column source = table.getColumn("A");
            Column target = new Column("a", Value.INT);
            long rk1 = rowKeyOf(idx, ValueString.get("0020"));
            long rk2 = rowKeyOf(idx, ValueString.get("20"));
            long rk3 = rowKeyOf(idx, ValueString.get("100"));
            HashMap<Long, Value> visible = new HashMap<>();
            visible.put(Long.valueOf(rk1), ValueInt.get(20));
            visible.put(Long.valueOf(rk2), ValueInt.get(20));
            visible.put(Long.valueOf(rk3), ValueInt.get(100));
            // Non-unique indexes allow a collapsed target key.
            idx.validateRekeyForChangeType(source, target, visible, -1, false);

            HashMap<Long, Value> missing = new HashMap<>(visible);
            missing.remove(Long.valueOf(rk3));
            try {
                idx.validateRekeyForChangeType(source, target, missing, -1, false);
                fail("non-unique uncovered base row must fail closed");
            } catch (DbException e) {
                assertRetry(e, "non-unique forward uncovered row");
            }

            HashMap<Long, Value> stale = new HashMap<>(visible);
            stale.put(Long.valueOf(rk1), ValueInt.get(1));
            try {
                idx.validateRekeyForChangeType(source, target, stale, -1, false);
                fail("non-unique stale scan value must fail closed");
            } catch (DbException e) {
                assertRetry(e, "non-unique forward stale row");
            }

            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
            table = table(t);
            idx = findHashIndex(table);
            Column current = table.getColumn("A");
            Column oldTarget = new Column("a", Value.STRING);
            HashMap<Long, Value> rb = new HashMap<>();
            rb.put(Long.valueOf(rk1), ValueString.get("0020"));
            rb.put(Long.valueOf(rk2), ValueString.get("20"));
            rb.put(Long.valueOf(rk3), ValueString.get("100"));
            idx.validateRekeyForChangeType(current, oldTarget, rb, -1, true);

            HashMap<Long, Value> rbMissing = new HashMap<>(rb);
            rbMissing.remove(Long.valueOf(rk1));
            try {
                idx.validateRekeyForChangeType(current, oldTarget, rbMissing, -1, true);
                fail("non-unique rollback must reject uncovered base row");
            } catch (DbException e) {
                assertRetry(e, "non-unique rollback uncovered row");
            }
        } finally {
            cleanup(t);
        }
    }

    @Test
    public void applyRekeyPlanRejectsChangedBaseSnapshot() throws Exception {
        String t = "R16H_VAL_APPLY";
        cleanup(t);
        try {
            executeUpdate("SET QUERY_CACHE_SIZE 0");
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(20) NOT NULL)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'20'),(2,'100')");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
            Table table = table(t);
            HashIndex<?> idx = findHashIndex(table);
            waitBuildDone(idx, 10000);
            Column source = table.getColumn("A");
            Column target = new Column("a", Value.INT);
            long rk1 = rowKeyOf(idx, ValueString.get("20"));
            long rk2 = rowKeyOf(idx, ValueString.get("100"));
            HashMap<Long, Value> visible = new HashMap<>();
            visible.put(Long.valueOf(rk1), ValueInt.get(20));
            visible.put(Long.valueOf(rk2), ValueInt.get(100));

            Object plan;
            idx.lockExclusive();
            try {
                plan = idx.prepareRekeyLocked(source, target, visible, false, -1, false);
            } finally {
                idx.unlockExclusive();
            }
            // Commit another row after the plan snapshot was taken.
            executeUpdate("INSERT INTO " + t + " VALUES(3,'300')");

            idx.lockExclusive();
            try {
                idx.applyRekeyPlanLocked(plan);
                fail("apply must reject a plan whose source snapshot changed");
            } catch (DbException e) {
                assertRetry(e, "apply changed base snapshot");
            } finally {
                idx.unlockExclusive();
            }
            // Nothing may have been mutated by the rejected apply.
            assertEquals(3, rawRows(idx).size());
            assertNotNull(rawRows(idx).get(ValueString.get("20")));
            assertNotNull(rawRows(idx).get(ValueString.get("100")));
            assertNotNull(rawRows(idx).get(ValueString.get("300")));
            assertNull("rejected apply must not write INT keys", rawRows(idx).get(ValueInt.get(20)));
            assertHashIndexBijection(t, idx, true, 3);
        } finally {
            cleanup(t);
        }
    }
}
