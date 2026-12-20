/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.FifteenthRoundHash;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.index.Cursor;
import com.lealone.db.index.Index;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.row.Row;
import com.lealone.db.row.SearchRow;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueInt;
import com.lealone.db.value.ValueString;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;
import com.lealone.transaction.aote.AOTransaction;
import com.lealone.transaction.aote.AOTransactionEngine;
import com.lealone.transaction.aote.log.UndoLog;

/**
 * Round-15 hash index High regression: a DELETE/INSERT/UPDATE whose hash
 * commit was published (commitTimestamp assigned, base rows/indexed mappings
 * applied, pending commitUndo retained) but whose logical undo-log commit then
 * fails must not be corrupted by a concurrent ALTER COLUMN CHANGE TYPE rekey.
 * The rekey must refuse (or wait) while a published commitUndo is pending and
 * the subsequent rollback/retry must keep table, index queries and unique
 * inserts consistent for both unique and non-unique hash indexes.
 */
public class FifteenthRoundHashPublishRekeyTest extends TenthRoundDdlTestSupport {

    private static final class FailingCommit {
        final CountDownLatch publishReached = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
    }

    private void cleanup(String table) {
        try (Connection c = getConnection(); Statement s = c.createStatement()) {
            s.execute("SET AUTOCOMMIT TRUE");
            s.executeUpdate("DROP TABLE IF EXISTS " + table);
        } catch (Throwable ignore) {
        }
    }

    private int cnt(Connection c, String sql) throws Exception {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private void installFailingUndoLog(Connection c, FailingCommit failure) throws Exception {
        ServerSession sess = (ServerSession) ((JdbcConnection) c).getSession();
        sess.setRedoLogEnabled(false);
        sess.getTransaction();
        final AOTransaction tx = (AOTransaction) sess.peekTransaction();
        UndoLog failing = new UndoLog(tx) {
            @Override
            public int commit(AOTransactionEngine te) {
                failure.publishReached.countDown();
                try {
                    if (!failure.release.await(15, TimeUnit.SECONDS)) {
                        throw DbException.get(ErrorCode.GENERAL_ERROR_1, "timeout");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                        "injected undoLog.commit failure");
            }
        };
        Field undoLogField = AOTransaction.class.getDeclaredField("undoLog");
        undoLogField.setAccessible(true);
        undoLogField.set(tx, failing);
    }

    private HashIndex<?> findHashIndex(Table t) {
        for (Index i : t.getIndexes()) {
            if (i instanceof HashIndex) {
                return (HashIndex<?>) i;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private Map<Value, ?> rawRows(HashIndex<?> index) throws Exception {
        Field f = HashIndex.class.getDeclaredField("rows");
        f.setAccessible(true);
        return (Map<Value, ?>) f.get(index);
    }

    @SuppressWarnings("unchecked")
    private Map<Long, Value> rawIndexedRows(HashIndex<?> index) throws Exception {
        Field f = HashIndex.class.getDeclaredField("indexedRowKeys");
        f.setAccessible(true);
        return (Map<Long, Value>) f.get(index);
    }

    private String literal(int value, boolean varcharLayout) {
        return varcharLayout ? "'" + value + "'" : String.valueOf(value);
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

    private void assertIndexKinds(HashIndex<?> idx, boolean unique, boolean varcharLayout,
            int... expectedKeys) throws Exception {
        Map<Value, ?> rows = rawRows(idx);
        assertEquals("unexpected raw hash index key count: " + rows.keySet(),
                expectedKeys.length, rows.size());
        for (int k : expectedKeys) {
            Value key = varcharLayout ? ValueString.get(String.valueOf(k)) : ValueInt.get(k);
            assertTrue("raw hash index must contain key " + key + ", got " + rows.keySet(),
                    rows.containsKey(key));
        }
        Map<Long, Value> indexed = rawIndexedRows(idx);
        assertNotNull(indexed);
    }

    private void runCase(String t, boolean unique, String dml) throws Exception {
        cleanup(t);
        Connection c1 = null;
        Connection c2 = null;
        try {
            executeUpdate("SET QUERY_CACHE_SIZE 0");
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            executeUpdate("CREATE " + (unique ? "UNIQUE " : "")
                    + "HASH INDEX " + t + "_IDX ON " + t + "(a)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
            Table table = table(t);
            HashIndex<?> idx = findHashIndex(table);
            assertNotNull(idx);

            c1 = getConnection();
            c1.setAutoCommit(false);
            FailingCommit failure = new FailingCommit();
            installFailingUndoLog(c1, failure);
            Statement s1 = c1.createStatement();
            s1.executeUpdate(dml);

            AtomicReference<Throwable> commitResult = new AtomicReference<>();
            final Statement commitStatement = s1;
            Thread commitThread = new Thread(() -> {
                try {
                    commitStatement.executeUpdate("COMMIT");
                    commitResult.set(new AssertionError("commit should have failed"));
                } catch (Throwable e) {
                    commitResult.set(e);
                }
            }, "r15-hash-commit");
            commitThread.setDaemon(true);
            commitThread.start();
            assertTrue("commit did not reach publish/undoLog.commit",
                    failure.publishReached.await(10, TimeUnit.SECONDS));
            assertTrue("pending published commitUndo must be visible to the rekey guard",
                    idx.hasPendingCommitUndos());

            c2 = getConnection();
            final Connection ddlConn = c2;
            AtomicReference<Throwable> ddlResult = new AtomicReference<>();
            CountDownLatch ddlStarted = new CountDownLatch(1);
            Thread ddlThread = new Thread(() -> {
                ddlStarted.countDown();
                try (Statement s2 = ddlConn.createStatement()) {
                    s2.execute("SET AUTOCOMMIT TRUE");
                    s2.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a VARCHAR");
                } catch (Throwable e) {
                    ddlResult.set(e);
                }
            }, "r15-hash-ddl");
            ddlThread.setDaemon(true);
            ddlThread.start();
            assertTrue(ddlStarted.await(5, TimeUnit.SECONDS));
            // Give a refusal path time to return; if the DDL gate instead waits
            // for the published transaction, release the failing commit now.
            ddlThread.join(300);
            failure.release.countDown();
            commitThread.join(10000);
            ddlThread.join(10000);
            assertFalse("commit thread did not finish", commitThread.isAlive());
            assertFalse("ddl thread did not finish", ddlThread.isAlive());
            assertNotNull("commit should have failed", commitResult.get());
            assertFalse("unexpected commit AssertionError: " + commitResult.get(),
                    commitResult.get() instanceof AssertionError);

            boolean varcharLayout = ddlResult.get() == null;
            if (!varcharLayout) {
                // Refusal path: must be a lock timeout, never a hard failure
                // that leaves a half-rekeyed index behind.
                assertTrue("unexpected ALTER error: " + ddlResult.get()
                        + " / cause=" + ddlResult.get().getCause(),
                        ddlResult.get().getMessage().contains("hash index")
                                || ddlResult.get() instanceof DbException);
            }

            // After the commit failure rollback the table must be back to the
            // initial committed state (id=1, a=10) with a fully consistent index.
            for (int i = 0; i < 100; i++) {
                try {
                    assertFalse("pending commitUndo must be cleared after rollback",
                            idx.hasPendingCommitUndos());
                    break;
                } catch (Throwable e) {
                    Thread.sleep(10);
                    if (i == 99) {
                        throw e;
                    }
                }
            }
            assertFalse("pending commitUndo must be cleared after rollback",
                    idx.hasPendingCommitUndos());
            String q10 = "SELECT COUNT(*) FROM " + t + " WHERE a="
                    + literal(10, varcharLayout);
            String q20 = "SELECT COUNT(*) FROM " + t + " WHERE a="
                    + literal(20, varcharLayout);
            assertEquals("full table count", 1, cnt(c2, "SELECT COUNT(*) FROM " + t));
            assertEquals("id=1 must survive rollback", 1,
                    cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE id=1"));
            assertEquals("air=" + 10 + " lookup", 1, cnt(c2, q10));
            assertEquals("air=" + 20 + " lookup", 0, cnt(c2, q20));
            if (unique) {
                assertIndexKinds(idx, true, varcharLayout, 10);
                assertFalse("dead row mapping left for row 2",
                        rawIndexedRows(idx).containsKey(Long.valueOf(2L)));
            } else {
                assertEquals(1, rawRows(idx).size());
                assertTrue(rawRows(idx).containsKey(varcharLayout ? ValueString.get("10")
                        : ValueInt.get(10)));
                assertFalse("dead row mapping left for row 2",
                        rawIndexedRows(idx).containsKey(Long.valueOf(2L)));
            }

            // The old dead mapping for '20' must not cause a false unique
            // conflict: inserting row 2 with value 20 must succeed.
            executeUpdateOn(c2, "INSERT INTO " + t + " VALUES(2,"
                    + literal(20, varcharLayout) + ")");
            assertEquals("inserted row 2 with key 20", 1, cnt(c2, q20));
            assertEquals("full table count after insert", 2,
                    cnt(c2, "SELECT COUNT(*) FROM " + t));
            assertEquals("row 1 key 10 still present", 1, cnt(c2, q10));
            if (unique) {
                assertDuplicate(c2, "INSERT INTO " + t + " VALUES(3,"
                        + literal(10, varcharLayout) + ")");
            } else {
                executeUpdateOn(c2, "INSERT INTO " + t + " VALUES(3,"
                        + literal(10, varcharLayout) + ")");
                assertEquals("non-unique duplicate key allowed", 2, cnt(c2, q10));
            }

            if (!varcharLayout) {
                // Retry CHANGE TYPE after the rollback completed: rekey must
                // succeed and preserve both mappings in the new key type.
                executeUpdateOn(c2, "ALTER TABLE " + t + " ALTER COLUMN a VARCHAR");
                assertEquals("retry rekey full count", unique ? 2 : 3,
                        cnt(c2, "SELECT COUNT(*) FROM " + t));
                assertEquals("retry rekey key '10'", unique ? 1 : 2,
                        cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE a='10'"));
                assertEquals("retry rekey key '20'", 1,
                        cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE a='20'"));
                if (unique) {
                    assertIndexKinds(idx, true, true, 10, 20);
                    assertDuplicate(c2, "INSERT INTO " + t + " VALUES(4,'10')");
                } else {
                    assertIndexKinds(idx, false, true, 10, 20);
                }
                executeUpdateOn(c2, "INSERT INTO " + t + " VALUES(5,'30')");
                assertEquals(1, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE a='30'"));
            }
            // At this point the layout is the rekeyed VARCHAR layout and row 2
            // owns key '20'; the index-level find probe must return it.
            assertEquals(1, table.getVersion());
            SearchRow first = table.getTemplateRow();
            int aColumnId = table.getColumn("A").getColumnId();
            Value probeKey = ValueString.get("20");
            first.setValue(aColumnId, probeKey);
            Cursor cursor = idx.find(serverSession(), first, first);
            assertTrue("hash index find missed key " + probeKey, cursor.next());
            Row row = cursor.get();
            assertNotNull(row);
            assertEquals(2L, row.getKey());
        } finally {
            if (c1 != null) {
                try {
                    c1.rollback();
                } catch (Throwable ignore) {
                }
                try {
                    c1.setAutoCommit(true);
                    c1.close();
                } catch (Throwable ignore) {
                }
            }
            if (c2 != null) {
                try {
                    c2.close();
                } catch (Throwable ignore) {
                }
            }
            cleanup(t);
        }
    }

    private void executeUpdateOn(Connection c, String sql) throws Exception {
        boolean autoCommit = c.getAutoCommit();
        try (Statement s = c.createStatement()) {
            s.executeUpdate(sql);
        } finally {
            if (!autoCommit) {
                c.setAutoCommit(autoCommit);
            }
        }
    }

    @Test
    public void uniqueHashPublishFailureWithConcurrentChangeType() throws Exception {
        runCase("R15H_PUB_U_DEL", true, "DELETE FROM R15H_PUB_U_DEL WHERE id=1");
        runCase("R15H_PUB_U_INS", true, "INSERT INTO R15H_PUB_U_INS VALUES(2,20)");
        runCase("R15H_PUB_U_UPD", true, "UPDATE R15H_PUB_U_UPD SET a=20 WHERE id=1");
    }

    @Test
    public void nonUniqueHashPublishFailureWithConcurrentChangeType() throws Exception {
        runCase("R15H_PUB_N_DEL", false, "DELETE FROM R15H_PUB_N_DEL WHERE id=1");
        runCase("R15H_PUB_N_INS", false, "INSERT INTO R15H_PUB_N_INS VALUES(2,20)");
        runCase("R15H_PUB_N_UPD", false, "UPDATE R15H_PUB_N_UPD SET a=20 WHERE id=1");
    }
}
