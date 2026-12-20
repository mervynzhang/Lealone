/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.FourteenthRoundHash;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.index.Index;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.index.hash.UniqueHashIndex;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueInt;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.aote.AOTransaction;
import com.lealone.transaction.aote.AOTransactionEngine;
import com.lealone.transaction.aote.log.UndoLog;

/**
 * Round-14 Phase B2 post-publish logical-commit failure regressions:
 * while a transaction is blocked in undoLog.commit (after hash publish but
 * before the irreversible logical commit point) its unique key reservation
 * must stay held so a concurrent transaction cannot claim the key. If the
 * logical commit fails and the primary row is rolled back, the unique index
 * must restore the same row mapping so full-table scan and hash-index query
 * agree and no duplicate key can slip in.
 */
public class FourteenthRoundHashCompensationTest extends TenthRoundDdlTestSupport {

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

    private int id(Connection c, String sql) throws Exception {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getInt(1) : -1;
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

    @SuppressWarnings("unchecked")
    private Map<Value, Transaction> reservations(UniqueHashIndex index) throws Exception {
        Field f = UniqueHashIndex.class.getDeclaredField("keyReservations");
        f.setAccessible(true);
        return (Map<Value, Transaction>) f.get(index);
    }

    private HashIndex<?> findUniqueHashIndex(Table t, String namePrefix) {
        for (Index i : t.getIndexes()) {
            if (i instanceof HashIndex && i.getName().startsWith(namePrefix)) {
                return (HashIndex<?>) i;
            }
        }
        return null;
    }

    private static final class FailingCommit {
        final CountDownLatch publishReached = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
    }

    private Transaction installFailingUndoLog(Connection c, FailingCommit failure) throws Exception {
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
                        throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                                "timed out waiting to fail undoLog.commit");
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
        return tx;
    }

    @Test
    public void publishFailureKeepsReservationAndRestoresConsistentTableAndIndex()
            throws Exception {
        String t = "R14H_CMP_PUB";
        cleanup(t);
        Connection c1 = null;
        Connection c2 = null;
        Statement s1 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
            c1 = getConnection();
            c2 = getConnection();
            c1.setAutoCommit(false);
            FailingCommit failure = new FailingCommit();
            Transaction txA = installFailingUndoLog(c1, failure);
            s1 = c1.createStatement();
            s1.executeUpdate("DELETE FROM " + t + " WHERE id=1");
            final Statement commitStatement = s1;
            final Connection c2Final = c2;
            AtomicReference<Throwable> commitResult = new AtomicReference<>();
            Thread commitThread = new Thread(() -> {
                try {
                    commitStatement.executeUpdate("COMMIT");
                    commitResult.set(new AssertionError("commit should have failed"));
                } catch (Throwable e) {
                    commitResult.set(e);
                }
            }, "r14-hash-publish-fail");
            commitThread.setDaemon(true);
            commitThread.start();
            assertTrue("commit did not reach undoLog.commit",
                    failure.publishReached.await(10, TimeUnit.SECONDS));

            Table table = table(t);
            UniqueHashIndex idx = (UniqueHashIndex) findUniqueHashIndex(table, t + "_U");
            assertNotNull(idx);
            assertEquals("A must still own key 10 reservation during logical commit",
                    txA, reservations(idx).get(ValueInt.get(10)));

            AtomicReference<Throwable> insertResult = new AtomicReference<>();
            CountDownLatch insertStarted = new CountDownLatch(1);
            Thread insertThread = new Thread(() -> {
                insertStarted.countDown();
                try (Statement s = c2Final.createStatement()) {
                    s.executeUpdate("INSERT INTO " + t + " VALUES(2,10)");
                    insertResult.set(null);
                } catch (Throwable e) {
                    insertResult.set(e);
                }
            }, "r14-hash-publish-fail-insert");
            insertThread.setDaemon(true);
            insertThread.start();
            assertTrue(insertStarted.await(5, TimeUnit.SECONDS));
            Thread.sleep(250);
            assertTrue("concurrent insert must wait for A's pending commit",
                    insertThread.isAlive());
            assertNull("concurrent insert must not claim the key before logical commit",
                    insertResult.get());

            failure.release.countDown();
            long deadline = System.currentTimeMillis() + 10000;
            while (commitResult.get() == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(5);
            }
            assertNotNull("A commit thread did not finish", commitResult.get());
            insertThread.join(10000);
            assertFalse("concurrent insert did not finish", insertThread.isAlive());
            assertNotNull("concurrent insert must fail after row 1 is restored",
                    insertResult.get());
            assertTrue("expected duplicate key error, got " + insertResult.get(),
                    insertResult.get() instanceof SQLException
                            && ((SQLException) insertResult.get())
                                    .getErrorCode() == ErrorCode.DUPLICATE_KEY_1);

            // Full scan and hash-index query must both see only restored row 1.
            assertEquals(1, cnt(c2, "SELECT COUNT(*) FROM " + t));
            assertEquals(1, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE id=1 AND a=10"));
            assertEquals(0, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE id=2"));
            assertEquals("hash query must return restored row 1", 1,
                    id(c2, "SELECT id FROM " + t + " WHERE a=10"));
            Map<Value, ?> raw = rawRows(idx);
            assertEquals(Long.valueOf(1L), raw.get(ValueInt.get(10)));
            assertEquals(1, raw.size());
            assertEquals(ValueInt.get(10),
                    indexedRowKeys(idx).get(Long.valueOf(1L)));
            assertNull(indexedRowKeys(idx).get(Long.valueOf(2L)));
            assertEquals("reservations must be released after failure compensation",
                    0, reservations(idx).size());
            assertTrue("keyBaseVersions must be cleared after rollback compensation",
                    keyBaseVersions(idx).isEmpty());
            assertTrue("rowBaseVersions must be cleared after rollback compensation",
                    rowBaseVersions(idx).isEmpty());
            try (Statement s2 = c2.createStatement()) {
                try {
                    s2.executeUpdate("INSERT INTO " + t + " VALUES(3,10)");
                    fail("restored key 10 must still be unique");
                } catch (SQLException e) {
                    assertEquals(ErrorCode.DUPLICATE_KEY_1, e.getErrorCode());
                }
            }
            executeUpdate("INSERT INTO " + t + " VALUES(3,30)");
            assertEquals(2, cnt(c2, "SELECT COUNT(*) FROM " + t));
        } finally {
            if (s1 != null) {
                try {
                    s1.close();
                } catch (Throwable ignore) {
                }
            }
            if (c1 != null) {
                try {
                    c1.rollback();
                } catch (Throwable ignore) {
                }
                try {
                    c1.setAutoCommit(true);
                } catch (Throwable ignore) {
                }
                try {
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
}
