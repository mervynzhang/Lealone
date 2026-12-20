/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.SeventeenthRoundHash;

import java.sql.Connection;
import java.sql.Statement;
import java.util.HashMap;

import org.junit.Test;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.index.IndexBase;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueInt;
import com.lealone.db.value.ValueString;

/**
 * Round-17 hash index High regressions (Hash side): rollback rekey with
 * another active hash-only writer must preserve the committed base rows and
 * the active writer's overlay key history, and must fail closed with a
 * retryable LOCK_TIMEOUT (never permanent state) only when the exact old key
 * cannot be proven while the writer stays active.
 */
public class SeventeenthRoundHashRollbackActiveWriterTest extends SeventeenthRoundHashTestSupport {

    private HashMap<Long, Value> oldVisibleKeys(HashIndex<?> idx, String[][] entries)
            throws Exception {
        HashMap<Long, Value> visible = new HashMap<>();
        for (String[] e : entries) {
            Long rowKey = (Long) rawRows(idx).get(ValueInt.get(Integer.parseInt(e[0])));
            assertNotNull("missing base row " + e[0], rowKey);
            visible.put(rowKey, ValueString.get(e[1]));
        }
        return visible;
    }

    private void assertRetry(DbException e) {
        assertEquals(ErrorCode.LOCK_TIMEOUT_1, e.getErrorCode());
    }

    @Test
    public void rollbackRekeyWithActiveOtherWriterSameTargetKeyPreservesBaseAndOverlay()
            throws Exception {
        String t = "R17H_RB_SAME";
        cleanup(t);
        Connection c2 = null;
        try {
            executeUpdate("SET QUERY_CACHE_SIZE 0");
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(20) NOT NULL)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'1'),(2,'2')");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(s)");
            HashIndex<?> idx = readyIndex(t);
            Table tbl = table(t);
            Column[] oldColumns = tbl.getColumns().clone();
            for (int i = 0; i < oldColumns.length; i++) {
                oldColumns[i] = oldColumns[i].getClone();
            }
            int changedPos = tbl.getColumn("S").getColumnId();

            c2 = getConnection();
            c2.setAutoCommit(false);
            try (Statement s = c2.createStatement()) {
                s.executeUpdate("UPDATE " + t + " SET s='01' WHERE id=1");
            }
            // Forward CHANGE TYPE succeeds because '1' and '01' collapse to the
            // same INT target key and no committed row is dropped.
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            tbl = table(t);
            idx = findHashIndex(tbl);
            assertEquals(1, tbl.getVersion());
            assertHashIndexBijection(t, idx, true, 2);
            Column sourceColumn = tbl.getColumn("S");
            Column targetColumn = oldColumns[changedPos];
            Column[] targetColumns = tbl.getColumns().clone();
            targetColumns[changedPos] = targetColumn;
            HashMap<Long, Value> visible = oldVisibleKeys(idx,
                    new String[][] { { "1", "1" }, { "2", "2" } });

            // A wrong/uncommitted visible key for the active-owned row must
            // fail closed rather than guessing an old key.
            HashMap<Long, Value> stale = new HashMap<>(visible);
            Long rowKey1 = (Long) rawRows(idx).get(ValueInt.get(1));
            stale.put(rowKey1, ValueString.get("09"));
            try {
                idx.validateRekeyForChangeType(sourceColumn, targetColumn, stale, -1, true);
                fail("stale visible key for active-owned row must fail closed");
            } catch (DbException e) {
                assertRetry(e);
            }
            assertEquals("failed validation must not mutate base", 2, rawRows(idx).size());

            // Committed old key '1' from the active writer's REMOVE history
            // matches the rollback scan, so rollback rekey can proceed.
            idx.validateRekeyForChangeType(sourceColumn, targetColumn, visible, -1, true);

            IndexBase.RebindState sourceState = idx.prepareRebindColumns(tbl.getColumns());
            IndexBase.RebindState targetState = idx.prepareRebindColumns(targetColumns);
            Object plan;
            Object undo;
            idx.lockExclusive();
            try {
                plan = idx.prepareRekeyLocked(sourceColumn, targetColumn, visible, true, -1, true);
                assertNotNull(plan);
                undo = idx.captureRekeyUndoLocked();
                idx.applyRekeyPlanLocked(plan);
                idx.applyRebindState(targetState);
            } finally {
                idx.unlockExclusive();
            }
            assertEquals("rollback base map must restore old layout keys", 2, rawRows(idx).size());
            assertEquals("rollback reverse map must be complete", 2, rawIndexedRows(idx).size());
            assertTrue(rawRows(idx).containsKey(ValueString.get("1")));
            assertTrue(rawRows(idx).containsKey(ValueString.get("2")));
            assertNull("rollback base must not keep INT key 1", rawRows(idx).get(ValueInt.get(1)));

            // Restore the INT layout and verify the active writer overlays are
            // still consistent with the base map so its commit succeeds.
            idx.lockExclusive();
            try {
                idx.restoreRekeyUndoLocked(undo);
                idx.applyRebindState(sourceState);
            } finally {
                idx.unlockExclusive();
            }
            assertEquals(2, rawRows(idx).size());
            assertTrue(rawRows(idx).containsKey(ValueInt.get(1)));
            assertTrue(rawRows(idx).containsKey(ValueInt.get(2)));

            c2.commit();
            c2.setAutoCommit(true);
            Table after = table(t);
            HashIndex<?> afterIdx = findHashIndex(after);
            assertEquals(2, count("SELECT COUNT(*) FROM " + t));
            assertHashIndexBijection(t, afterIdx, true, 2);
            assertEquals(2, count("SELECT COUNT(DISTINCT s) FROM " + t));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE s=1"));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE s=2"));
            assertSqlFails("INSERT INTO " + t + " VALUES(9,1)", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            closeQuietly(c2);
            cleanup(t);
        }
    }

    @Test
    public void rollbackRekeyFailsClosedForPostForwardActiveWriterMutation() throws Exception {
        String t = "R17H_RB_POST";
        cleanup(t);
        Connection c2 = null;
        try {
            executeUpdate("SET QUERY_CACHE_SIZE 0");
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(20) NOT NULL)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'01'),(2,'2')");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(s)");
            HashIndex<?> idx = readyIndex(t);
            Table tbl = table(t);
            Column[] oldColumns = tbl.getColumns().clone();
            for (int i = 0; i < oldColumns.length; i++) {
                oldColumns[i] = oldColumns[i].getClone();
            }
            int changedPos = tbl.getColumn("S").getColumnId();
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            tbl = table(t);
            idx = findHashIndex(tbl);
            Column sourceColumn = tbl.getColumn("S");
            Column targetColumn = oldColumns[changedPos];
            Column[] targetColumns = tbl.getColumns().clone();
            targetColumns[changedPos] = targetColumn;
            HashMap<Long, Value> visible = oldVisibleKeys(idx,
                    new String[][] { { "1", "01" }, { "2", "2" } });

            c2 = getConnection();
            c2.setAutoCommit(false);
            try (Statement s = c2.createStatement()) {
                // Mutation created after the forward rekey: its key history
                // has no VARCHAR edge, so the exact old '01' key cannot be
                // proven while c2 is active.
                s.executeUpdate("UPDATE " + t + " SET s=5 WHERE id=1");
            }
            try {
                idx.validateRekeyForChangeType(sourceColumn, targetColumn, visible, -1, true);
                fail("post-forward active writer must fail closed with retryable LOCK_TIMEOUT");
            } catch (DbException e) {
                assertRetry(e);
            }
            assertHashIndexBijection(t, idx, true, 2);
            assertEquals(2, rawRows(idx).size());

            c2.rollback();
            c2.setAutoCommit(true);
            idx.validateRekeyForChangeType(sourceColumn, targetColumn, visible, -1, true);

            IndexBase.RebindState sourceState = idx.prepareRebindColumns(tbl.getColumns());
            IndexBase.RebindState targetState = idx.prepareRebindColumns(targetColumns);
            idx.lockExclusive();
            try {
                Object plan = idx.prepareRekeyLocked(sourceColumn, targetColumn, visible, true, -1,
                        true);
                assertNotNull(plan);
                Object undo = idx.captureRekeyUndoLocked();
                idx.applyRekeyPlanLocked(plan);
                idx.applyRebindState(targetState);
                assertTrue(rawRows(idx).containsKey(ValueString.get("01")));
                assertTrue(rawRows(idx).containsKey(ValueString.get("2")));
                assertNull(rawRows(idx).get(ValueString.get("1")));
                assertEquals(2, rawIndexedRows(idx).size());
                idx.restoreRekeyUndoLocked(undo);
                idx.applyRebindState(sourceState);
            } finally {
                idx.unlockExclusive();
            }
            idx = findHashIndex(table(t));
            assertEquals(2, rawRows(idx).size());
            assertHashIndexBijection(t, idx, true, 2);
        } finally {
            closeQuietly(c2);
            cleanup(t);
        }
    }
}
