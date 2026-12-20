/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.ThirteenthRoundHash;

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
 * Round-13 Phase B2 regressions for post-publish commit failure compensation:
 * a transaction whose undoLog.commit fails after its hash base changes were
 * published must compensate only entries still equal to what it applied and
 * must never clobber/delete another transaction's committed base entry or
 * active reservation.
 */
public class ThirteenthRoundHashCompensationTest extends TenthRoundDdlTestSupport {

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

    private void startFailingCommit(Connection c, Statement s, FailingCommit failure,
            AtomicReference<Throwable> result) {
        Thread thread = new Thread(() -> {
            try {
                s.executeUpdate("COMMIT");
                result.set(new AssertionError("commit should have failed"));
            } catch (Throwable e) {
                result.set(e);
            }
        }, "r13-hash-undo-fail");
        thread.setDaemon(true);
        thread.start();
    }

    private void awaitLatch(CountDownLatch latch) throws Exception {
        assertTrue("latch timed out", latch.await(10, TimeUnit.SECONDS));
    }

    private Thread startInsert(final Connection c, final String sql,
            final AtomicReference<Throwable> result, final CountDownLatch started) {
        Thread thread = new Thread(() -> {
            started.countDown();
            try (Statement s = c.createStatement()) {
                s.executeUpdate(sql);
                result.set(null);
            } catch (Throwable e) {
                result.set(e);
            }
        }, "r13-hash-concurrent-insert");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private void assertDuplicateKey(Throwable error) {
        assertNotNull("concurrent insert must fail after the key is restored", error);
        assertTrue("expected duplicate key failure, got " + error,
                error instanceof SQLException
                        && ((SQLException) error).getErrorCode() == ErrorCode.DUPLICATE_KEY_1);
    }

    @Test
    public void failedDeleteCommitDoesNotClobberConcurrentInsertedBaseEntry() throws Exception {
        String t = "R13H_CMP_DEL";
        cleanup(t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
        executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
        Connection c1 = getConnection();
        Connection c2 = getConnection();
        Statement s1 = null;
        try {
            c1.setAutoCommit(false);
            FailingCommit failure = new FailingCommit();
            installFailingUndoLog(c1, failure);
            s1 = c1.createStatement();
            s1.executeUpdate("DELETE FROM " + t + " WHERE id=1");
            AtomicReference<Throwable> result = new AtomicReference<>();
            startFailingCommit(c1, s1, failure, result);
            awaitLatch(failure.publishReached);

            // A published its delete and then blocked in undoLog.commit.
            // The logical commit point has not been reached yet, so A keeps
            // the unique key reservation: B must wait instead of claiming the
            // key before A's commit outcome is known.
            AtomicReference<Throwable> insertResult = new AtomicReference<>();
            CountDownLatch insertStarted = new CountDownLatch(1);
            Thread insertThread = startInsert(c2, "INSERT INTO " + t + " VALUES(2,10)",
                    insertResult, insertStarted);
            assertTrue("insert thread did not start",
                    insertStarted.await(5, TimeUnit.SECONDS));
            Thread.sleep(250);
            assertTrue("concurrent insert must wait for A's pending commit",
                    insertThread.isAlive());
            assertNull("concurrent insert must not commit while A is pending",
                    insertResult.get());
            failure.release.countDown();
            long deadline = System.currentTimeMillis() + 10000;
            while (result.get() == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(5);
            }
            assertNotNull("commit thread did not finish", result.get());
            assertTrue("commit must fail at undoLog.commit",
                    result.get() instanceof SQLException || result.get() instanceof DbException);
            insertThread.join(10000);
            assertFalse("concurrent insert did not finish", insertThread.isAlive());
            assertDuplicateKey(insertResult.get());

            Table table = table(t);
            HashIndex<?> idx = findUniqueHashIndex(table, t + "_U");
            Map<Value, ?> raw = rawRows(idx);
            // A failed before the logical commit point, so its delete is rolled
            // back and the primary table / unique index both keep row 1.
            assertEquals(Long.valueOf(1L), raw.get(ValueInt.get(10)));
            assertEquals(1, raw.size());
            @SuppressWarnings("unchecked")
            Map<Long, Value> indexed = indexedRowKeys(idx);
            assertEquals(ValueInt.get(10), indexed.get(Long.valueOf(1L)));
            assertNull("failed concurrent insert must not map row 2", indexed.get(Long.valueOf(2L)));
            assertFalse("hash index must keep a single mapping for key 10",
                    raw.containsKey(ValueInt.get(10)) && raw.size() != 1);
            assertEquals("hash query must find the restored row", 1,
                    id(c2, "SELECT id FROM " + t + " WHERE a=10"));
            assertEquals("full scan must agree with the hash query", 1,
                    cnt(c2, "SELECT COUNT(*) FROM " + t));
            try (Statement s2 = c2.createStatement()) {
                try {
                    s2.executeUpdate("INSERT INTO " + t + " VALUES(3,10)");
                    fail("key 10 is still owned by restored row 1");
                } catch (SQLException e) {
                    assertEquals(ErrorCode.DUPLICATE_KEY_1, e.getErrorCode());
                }
            }
        } finally {
            if (s1 != null) {
                try {
                    s1.close();
                } catch (Throwable ignore) {
                }
            }
            try {
                c1.rollback();
            } catch (Throwable ignore) {
            }
            try {
                c1.setAutoCommit(true);
            } catch (Throwable ignore) {
            }
            c1.close();
            c2.close();
            cleanup(t);
        }
    }

    @Test
    public void failedUpdateCommitRestoresOwnKeysButKeepsOtherCommittedKey() throws Exception {
        String t = "R13H_CMP_UPD";
        cleanup(t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
        executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
        Connection c1 = getConnection();
        Connection c2 = getConnection();
        Statement s1 = null;
        try {
            c1.setAutoCommit(false);
            FailingCommit failure = new FailingCommit();
            installFailingUndoLog(c1, failure);
            s1 = c1.createStatement();
            s1.executeUpdate("UPDATE " + t + " SET a=20 WHERE id=1");
            AtomicReference<Throwable> result = new AtomicReference<>();
            startFailingCommit(c1, s1, failure, result);
            awaitLatch(failure.publishReached);
            try (Statement s2 = c2.createStatement()) {
                s2.executeUpdate("INSERT INTO " + t + " VALUES(2,30)");
            }
            failure.release.countDown();
            long deadline = System.currentTimeMillis() + 10000;
            while (result.get() == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(5);
            }
            assertNotNull("commit thread did not finish", result.get());

            Table table = table(t);
            HashIndex<?> idx = findUniqueHashIndex(table, t + "_U");
            Map<Value, ?> raw = rawRows(idx);
            assertEquals(Long.valueOf(1L), raw.get(ValueInt.get(10)));
            assertNull(raw.get(ValueInt.get(20)));
            assertEquals(Long.valueOf(2L), raw.get(ValueInt.get(30)));
            assertEquals(2, raw.size());
            assertEquals(1, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE id=1 AND a=10"));
            assertEquals(1, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE id=2 AND a=30"));
            assertEquals(0, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE a=20"));
            try (Statement s2 = c2.createStatement()) {
                try {
                    s2.executeUpdate("INSERT INTO " + t + " VALUES(3,10)");
                    fail("rolled back update must restore key 10 reservation");
                } catch (SQLException e) {
                    assertEquals(ErrorCode.DUPLICATE_KEY_1, e.getErrorCode());
                }
            }
        } finally {
            if (s1 != null) {
                try {
                    s1.close();
                } catch (Throwable ignore) {
                }
            }
            try {
                c1.rollback();
            } catch (Throwable ignore) {
            }
            try {
                c1.setAutoCommit(true);
            } catch (Throwable ignore) {
            }
            c1.close();
            c2.close();
            cleanup(t);
        }
    }

    @Test
    public void pendingCommitKeepsReservationUntilRollbackThenRejectsConcurrentInsert()
            throws Exception {
        String t = "R13H_CMP_RES";
        cleanup(t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
        executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
        Connection c1 = getConnection();
        Connection c2 = getConnection();
        Statement s1 = null;
        try {
            c1.setAutoCommit(false);
            FailingCommit failure = new FailingCommit();
            Transaction txA = installFailingUndoLog(c1, failure);
            s1 = c1.createStatement();
            s1.executeUpdate("DELETE FROM " + t + " WHERE id=1");
            AtomicReference<Throwable> result = new AtomicReference<>();
            startFailingCommit(c1, s1, failure, result);
            awaitLatch(failure.publishReached);

            c2.setAutoCommit(false);
            Table table = table(t);
            UniqueHashIndex idx = (UniqueHashIndex) findUniqueHashIndex(table, t + "_U");
            assertEquals("A must keep the key reservation while its commit is pending",
                    txA, reservations(idx).get(ValueInt.get(10)));

            AtomicReference<Throwable> insertResult = new AtomicReference<>();
            CountDownLatch insertStarted = new CountDownLatch(1);
            Thread insertThread = startInsert(c2, "INSERT INTO " + t + " VALUES(2,10)",
                    insertResult, insertStarted);
            assertTrue("insert thread did not start",
                    insertStarted.await(5, TimeUnit.SECONDS));
            Thread.sleep(250);
            assertTrue("B must wait on A's reservation", insertThread.isAlive());
            assertEquals("A's reservation must not be stolen while pending", txA,
                    reservations(idx).get(ValueInt.get(10)));

            failure.release.countDown();
            long deadline = System.currentTimeMillis() + 10000;
            while (result.get() == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(5);
            }
            assertNotNull("commit thread did not finish", result.get());
            insertThread.join(10000);
            assertFalse("concurrent insert did not finish", insertThread.isAlive());
            assertDuplicateKey(insertResult.get());
            c2.rollback();
            c2.setAutoCommit(true);
            Map<Value, ?> raw = rawRows(idx);
            assertEquals(Long.valueOf(1L), raw.get(ValueInt.get(10)));
            assertEquals(1, raw.size());
            assertTrue("all reservations must be released",
                    reservations(idx).isEmpty());
            assertEquals(1, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE a=10"));
            assertEquals(1, cnt(c2, "SELECT COUNT(*) FROM " + t));
        } finally {
            if (s1 != null) {
                try {
                    s1.close();
                } catch (Throwable ignore) {
                }
            }
            try {
                c1.rollback();
            } catch (Throwable ignore) {
            }
            try {
                c1.setAutoCommit(true);
            } catch (Throwable ignore) {
            }
            try {
                c2.rollback();
            } catch (Throwable ignore) {
            }
            try {
                c2.setAutoCommit(true);
            } catch (Throwable ignore) {
            }
            c1.close();
            c2.close();
            cleanup(t);
        }
    }
}
