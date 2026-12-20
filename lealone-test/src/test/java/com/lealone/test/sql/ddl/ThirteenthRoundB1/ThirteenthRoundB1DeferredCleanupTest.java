/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.ThirteenthRoundB1;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.function.BooleanSupplier;

import org.junit.Test;

import com.lealone.db.DataHandler;
import com.lealone.db.Database;
import com.lealone.db.index.Index;
import com.lealone.db.index.standard.StandardPrimaryIndex;
import com.lealone.db.index.standard.StandardSecondaryIndex;
import com.lealone.db.table.StandardTable;
import com.lealone.db.table.Table;
import com.lealone.storage.StorageMap;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-13 Phase B1 High/Medium deferred cleanup regressions:
 * - DROP TABLE cleanup triggered from TDO flush inside a SELECT prepare must
 *   not self-wait on the layout publish prepare/lease gate, must not be lost
 *   when invalidate() runs before cleanup succeeds, and must eventually
 *   release the LOB/dataHandler, IndexOperators, storage maps and object id.
 * - DROP INDEX cleanup triggered by TDO flush during an unrelated CREATE
 *   INDEX must not wait synchronously for an active writer (failing the
 *   unrelated DDL) or lose the deferred cleanup; it must retry in the
 *   background until the writer finishes.
 * - A pending index cleanup must not self-wait for 2s when flushed during a
 *   statement prepare.
 */
public class ThirteenthRoundB1DeferredCleanupTest extends TenthRoundDdlTestSupport {

    private static int queryInt(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getInt(1);
        }
    }

    private static void waitUntil(String message, long timeoutMs, BooleanSupplier condition)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10);
        }
        assertTrue(message, condition.getAsBoolean());
    }

    private static Index findIndex(Table table, String name) {
        for (Index idx : table.getIndexes()) {
            if (name.equalsIgnoreCase(idx.getName())) {
                return idx;
            }
        }
        throw new AssertionError("index not found: " + name);
    }

    @Test
    public void dropTableDeferredCleanupSurvivesTdoFlushDuringPrepare() throws Exception {
        final String t = "R13B1_DEF_DROPT";
        final String other = "R13B1_DEF_OTHER";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("DROP TABLE IF EXISTS " + other);
        executeUpdate("CREATE TABLE " + other + "(id int primary key, v int)");
        executeUpdate("INSERT INTO " + other + " VALUES(1,1)");
        executeUpdate("CREATE TABLE " + t
                + "(id int primary key, v int, b blob) PARAMETERS(page_size='4k')");
        executeUpdate("CREATE INDEX R13B1_DEF_DROPT_IDX ON " + t + "(v)");
        StringBuilder sb = new StringBuilder("INSERT INTO " + t + " VALUES");
        for (int i = 1; i <= 100; i++) {
            if (i > 1) {
                sb.append(',');
            }
            sb.append('(').append(i).append(',').append(i).append(",NULL)");
        }
        executeUpdate(sb.toString());
        Table table = table(t);
        final int tableId = table.getId();
        final Database database = table.getDatabase();
        final DataHandler lobHandler = table.getDataHandler();
        assertTrue("table with BLOB column must use table data handler",
                lobHandler != database);
        final StorageMap<?, ?> rawMap = ((StandardPrimaryIndex) table.getScanIndex(serverSession()))
                .getDataMap().getRawMap();
        final Index droppedIdx = findIndex(table, "R13B1_DEF_DROPT_IDX");
        assertNotNull("async index operator must exist", droppedIdx.getIndexOperator());
        executeUpdate("SET LOCK_TIMEOUT 400");
        try (Connection rr = getConnection(); Statement rrStmt = rr.createStatement()) {
            rrStmt.executeUpdate("SET TRANSACTION_ISOLATION_LEVEL 4");
            rr.setAutoCommit(false);
            assertEquals(100, queryInt(rrStmt, "SELECT COUNT(*) FROM " + t));
            executeUpdate("DROP TABLE " + t);
            assertFalse("table must stay alive while RR snapshot references it",
                    table.isInvalid());
            rr.rollback();
            rr.setAutoCommit(true);
            long start = System.currentTimeMillis();
            // Arbitrary SELECT on another table triggers TDO pending
            // invalidation flush during prepare (activeLayoutPrepares == 1).
            assertEquals(1, queryInt(stmt, "SELECT COUNT(*) FROM " + other));
            long elapsed = System.currentTimeMillis() - start;
            assertTrue("prepare must not self-wait on deferred drop cleanup, took " + elapsed
                    + "ms", elapsed < 350);
            waitUntil("dropped table was not invalidated after deferred cleanup", 5000,
                    () -> table.isInvalid());
            assertTrue("primary storage map must be closed after cleanup", rawMap.isClosed());
            assertTrue("index operator must be released after cleanup",
                    ((StandardTable) table).getIndexOperators().isEmpty());
            assertTrue("table LOB dataHandler mapping must be removed after cleanup",
                    database.getDataHandler(tableId) != lobHandler);
            assertFalse("object id must be released after cleanup",
                    database.isObjectIdEnabled(tableId));
        } finally {
            executeUpdate("SET LOCK_TIMEOUT 2000");
            executeUpdate("DROP TABLE IF EXISTS " + t);
            executeUpdate("DROP TABLE IF EXISTS " + other);
        }
    }

    @Test
    public void dropIndexCleanupDoesNotFailUnrelatedCreateIndexWithActiveWriter() throws Exception {
        final String t = "R13B1_DEF_DROPI";
        final String idx = "R13B1_DEF_DROPI_IDX";
        final String idx2 = "R13B1_DEF_DROPI_IDX2";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
        executeUpdate("CREATE INDEX " + idx + " ON " + t + "(v)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,10),(2,20)");
        Table table = table(t);
        Index dropped = findIndex(table, idx);
        final StorageMap<?, ?> indexRawMap = ((StandardSecondaryIndex) dropped).getDataMap()
                .getRawMap();
        executeUpdate("SET LOCK_TIMEOUT 500");
        try (Connection rr = getConnection(); Connection writer = getConnection();
                Statement rrStmt = rr.createStatement();
                Statement writerStmt = writer.createStatement()) {
            rrStmt.executeUpdate("SET TRANSACTION_ISOLATION_LEVEL 4");
            rr.setAutoCommit(false);
            assertEquals(2, queryInt(rrStmt, "SELECT COUNT(*) FROM " + t));
            executeUpdate("DROP INDEX " + idx);
            writer.setAutoCommit(false);
            writerStmt.executeUpdate("INSERT INTO " + t + " VALUES(3,30)");
            rr.rollback();
            rr.setAutoCommit(true);
            long start = System.currentTimeMillis();
            // Unrelated CREATE INDEX triggers the pending DROP INDEX cleanup
            // while writer still holds an uncommitted row lock on the table.
            executeUpdate("CREATE INDEX " + idx2 + " ON " + t + "(v)");
            long elapsed = System.currentTimeMillis() - start;
            assertTrue("unrelated CREATE INDEX must not wait for dropped-index cleanup writer, took "
                    + elapsed + "ms", elapsed < 2000);
            assertFalse("dropped index cleanup must not have completed while writer is active",
                    dropped.isInvalid());
            writer.commit();
            writer.setAutoCommit(true);
            waitUntil("dropped index cleanup did not complete after writer committed", 5000,
                    () -> dropped.isInvalid());
            assertTrue("dropped index storage map must be closed after cleanup",
                    indexRawMap.isClosed());
            assertTrue("dropped index operator must be released",
                    dropped.getIndexOperator() == null);
            assertEquals(1, queryInt(stmt, "SELECT COUNT(*) FROM " + t + " WHERE v=30"));
            assertEquals(1, queryInt(stmt, "SELECT COUNT(*) FROM " + t + " WHERE id=3"));
        } finally {
            executeUpdate("SET LOCK_TIMEOUT 2000");
            executeUpdate("DROP INDEX IF EXISTS " + idx2);
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void pendingIndexCleanupDoesNotSelfWaitDuringPrepare() throws Exception {
        final String t = "R13B1_DEF_PREP";
        final String idx = "R13B1_DEF_PREP_IDX";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
        executeUpdate("CREATE INDEX " + idx + " ON " + t + "(v)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,10),(2,20)");
        Table table = table(t);
        Index dropped = findIndex(table, idx);
        final StorageMap<?, ?> indexRawMap = ((StandardSecondaryIndex) dropped).getDataMap()
                .getRawMap();
        executeUpdate("SET LOCK_TIMEOUT 300");
        try (Connection rr = getConnection(); Statement rrStmt = rr.createStatement()) {
            rrStmt.executeUpdate("SET TRANSACTION_ISOLATION_LEVEL 4");
            rr.setAutoCommit(false);
            assertEquals(2, queryInt(rrStmt, "SELECT COUNT(*) FROM " + t));
            executeUpdate("DROP INDEX " + idx);
            rr.rollback();
            rr.setAutoCommit(true);
            long start = System.currentTimeMillis();
            // SELECT prepare triggers pending invalidation flush; the cleanup
            // must be deferred to a background thread, not self-wait inside
            // this thread's prepare read lock.
            assertEquals(2, queryInt(stmt, "SELECT COUNT(*) FROM " + t));
            long elapsed = System.currentTimeMillis() - start;
            assertTrue("SELECT prepare must not self-wait on index cleanup, took " + elapsed
                    + "ms", elapsed < 250);
            waitUntil("deferred index cleanup did not complete", 5000,
                    () -> dropped.isInvalid());
            assertTrue("index map must be closed after cleanup", indexRawMap.isClosed());
            assertEquals(1, queryInt(stmt, "SELECT COUNT(*) FROM " + t + " WHERE v=20"));
        } finally {
            executeUpdate("SET LOCK_TIMEOUT 2000");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
