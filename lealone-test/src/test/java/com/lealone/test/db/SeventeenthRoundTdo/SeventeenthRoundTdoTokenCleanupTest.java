/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db.SeventeenthRoundTdo;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.db.Database;
import com.lealone.db.index.Index;
import com.lealone.db.index.standard.StandardDataIndex;
import com.lealone.db.index.standard.StandardSecondaryIndex;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.StandardTable;
import com.lealone.db.table.Table;
import com.lealone.test.db.DbObjectTestBase;

/**
 * Round-17 id-generation regressions:
 * - token 0 is treated as no generation and must refuse destructive cleanup;
 * - deferred drop cleanup with a mismatched table-id token still cleans old
 *   object-only resources without harming a new table that reused the id/map.
 */
public class SeventeenthRoundTdoTokenCleanupTest extends DbObjectTestBase {

    public SeventeenthRoundTdoTokenCleanupTest() {
        super("R17TdoTokenCleanupDb");
    }

    private void dropQuietly(String sql) {
        try {
            executeUpdate(sql);
        } catch (Throwable ignore) {
        }
    }

    private void closeQuietly(ServerSession s) {
        if (s != null) {
            try {
                if (!s.isAutoCommit())
                    s.rollback();
            } catch (Throwable ignore) {
            }
            try {
                s.setAutoCommit(true);
            } catch (Throwable ignore) {
            }
            try {
                s.close();
            } catch (Throwable ignore) {
            }
        }
    }

    private int countRows(String sql) {
        com.lealone.db.result.Result r = executeQuery(sql);
        try {
            return r.next() ? r.currentRow()[0].getInt() : -1;
        } finally {
            r.close();
        }
    }

    private static final class BitFieldAccess {
        final Object bitField;
        final Method get;
        final Method clear;

        BitFieldAccess(Database db) throws Exception {
            Field f = Database.class.getDeclaredField("objectIds");
            f.setAccessible(true);
            bitField = f.get(db);
            get = bitField.getClass().getMethod("get", int.class);
            clear = bitField.getClass().getMethod("clear", int.class);
        }

        void clear(int id) throws Exception {
            clear.invoke(bitField, Integer.valueOf(id));
        }
    }

    @Test(timeout = 60000)
    public void tokenZeroRefusesDestructiveCleanup() throws Exception {
        String t = "R17_TK_T";
        dropQuietly("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(10))");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
            executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
            Table table = schema.findTableOrView(session, t);
            assertNotNull(table);
            int id = table.getId();
            assertTrue("live id must have a nonzero token", db.getObjectIdToken(id) != 0);
            assertFalse("token 0 must be rejected as no generation",
                    db.isObjectIdGenerationCurrent(id, 0L));
            assertFalse("token 0 must be rejected as unchanged",
                    db.isObjectIdTokenUnchanged(id, 0L));
            int historyBefore = countRows(
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY WHERE ID=" + id);
            assertTrue("expected alter-history/deferred rows", historyBefore > 0);
            // Derives token from the live table (nonzero) but pass 0 explicitly.
            db.getTableAlterHistory().deleteRecordsForCleanup(db, id, 0L);
            assertEquals("token0 cleanup must not delete history rows", historyBefore,
                    countRows("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY WHERE ID="
                            + id));
            // Correct token cleanup is allowed.
            db.getTableAlterHistory().deleteRecordsForCleanup(db, id,
                    db.getObjectIdToken(id));
            assertEquals(0, countRows(
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY WHERE ID=" + id));
        } finally {
            dropQuietly("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 120000)
    public void deferredDropTokenMismatchCleansOldResourcesWithoutHarmingNewTable()
            throws Exception {
        String oldT = "R17_TK_OLD";
        String newT = "R17_TK_NEW";
        String idx = "R17_TK_IDX";
        dropQuietly("DROP TABLE IF EXISTS " + newT);
        dropQuietly("DROP TABLE IF EXISTS " + oldT);
        ServerSession rr = null;
        try {
            executeUpdate("CREATE TABLE " + oldT + "(id int primary key, a varchar(20))");
            executeUpdate("CREATE INDEX " + idx + " ON " + oldT + "(a)");
            executeUpdate("INSERT INTO " + oldT + " VALUES(1,'x')");
            Table oldTable = schema.findTableOrView(session, oldT);
            assertNotNull(oldTable);
            int oldId = oldTable.getId();
            Index oldIndex = null;
            for (Index i : oldTable.getIndexes()) {
                if (i instanceof StandardSecondaryIndex) {
                    oldIndex = i;
                    break;
                }
            }
            assertNotNull(oldIndex);
            String oldIndexMap = ((StandardDataIndex) oldIndex).getMapName();

            // RR snapshot keeps old table from being invalidated after DROP.
            rr = createSession();
            rr.setAutoCommit(false);
            rr.executeUpdateLocal("SET TRANSACTION_ISOLATION_LEVEL 4");
            com.lealone.db.result.Result rrResult = rr.executeQueryLocal("SELECT * FROM " + oldT,
                    0, false);
            try {
                while (rrResult.next()) {
                }
            } finally {
                rrResult.close();
            }
            executeUpdate("DROP TABLE " + oldT);
            assertFalse("old table must stay alive for RR", oldTable.isInvalid());

            // Simulate historical id reallocation: clear id bit and create a new
            // table which reuses the same table id and shares the same map name.
            new BitFieldAccess(db).clear(oldId);
            executeUpdate("CREATE TABLE " + newT + "(id int primary key, a varchar(20))");
            Table newTable = schema.findTableOrView(session, newT);
            assertNotNull(newTable);
            assertEquals("new table must reuse the cleared id", oldId, newTable.getId());
            assertNotNull("new table meta row must exist", db.findMeta(session, newTable.getId()));

            // End RR snapshot: old table invalidation runs deferred cleanup with
            // a token mismatch branch while the new table owns the id/map.
            rr.rollback();
            rr.close();
            rr = null;
            long deadline = System.currentTimeMillis() + 5000;
            while (!oldTable.isInvalid() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            assertTrue("old table should finish invalidation", oldTable.isInvalid());
            assertNull(oldTable.getLayoutUnavailableError());
            assertNotNull("new table meta row must not be removed by old cleanup",
                    db.findMeta(session, newTable.getId()));
            executeUpdate("INSERT INTO " + newT + " VALUES(2,'new')");
            assertEquals(1, countRows("SELECT COUNT(*) FROM " + newT + " WHERE a='new'"));
            assertTrue("old secondary index map should be cleaned up",
                    oldIndex.isClosed() || !db.getStorage(
                            ((StandardTable) newTable).getStorageEngine()).hasMap(oldIndexMap));
        } finally {
            closeQuietly(rr);
            dropQuietly("DROP TABLE IF EXISTS " + newT);
            dropQuietly("DROP TABLE IF EXISTS " + oldT);
        }
    }
}
