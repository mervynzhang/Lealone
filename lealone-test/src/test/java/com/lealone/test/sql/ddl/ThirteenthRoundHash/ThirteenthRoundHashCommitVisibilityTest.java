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
import com.lealone.db.api.ErrorCode;
import com.lealone.db.index.Index;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueInt;
import com.lealone.db.value.ValueString;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;
import com.lealone.transaction.Transaction;

/**
 * Round-13 Phase B2 regressions for hash index commit visibility:
 * (1) the commit-side-effect / publish window must not expose uncommitted
 * hash base mutations (or make the committed old row disappear) to concurrent
 * queries;
 * (2) another transaction inserting the same unique key during that window
 * must wait/retry and observe the correct committed outcome instead of
 * clobbering or bypassing uniqueness;
 * (3) DDL CHANGE TYPE rekey running during the window must transform both the
 * base map and the commit-window transaction overlay/reservations.
 */
public class ThirteenthRoundHashCommitVisibilityTest extends TenthRoundDdlTestSupport {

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

    private static final class CommitOutcome {
        final AtomicReference<Throwable> error = new AtomicReference<>();
        volatile boolean failed;
        volatile boolean succeeded;

        void success() {
            succeeded = true;
        }

        void failure(Throwable t) {
            failed = true;
            error.set(t);
        }
    }

    private int cnt(Connection c, String sql) throws Exception {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private String str(Connection c, String sql) throws Exception {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private void cleanup(String table) {
        try (Connection c = getConnection(); Statement s = c.createStatement()) {
            s.execute("SET AUTOCOMMIT TRUE");
            s.executeUpdate("DROP TABLE IF EXISTS " + table);
        } catch (Throwable ignore) {
        }
    }

    private ServerSession sessionOf(Connection c) {
        return (ServerSession) ((JdbcConnection) c).getSession();
    }

    private Transaction txOf(Connection c) {
        ServerSession sess = sessionOf(c);
        sess.getTransaction();
        return sess.peekTransaction();
    }

    private void addBlockingListener(Connection c, CountDownLatch entered, CountDownLatch release,
            boolean fail) {
        Transaction tx = txOf(c);
        tx.addCommitListener(() -> {
            entered.countDown();
            try {
                if (!release.await(15, TimeUnit.SECONDS)) {
                    throw new RuntimeException("timed out waiting to release commit listener");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (fail) {
                throw new RuntimeException("injected commit listener failure");
            }
        });
    }

    @SuppressWarnings("unchecked")
    private Map<Value, ?> rawRows(HashIndex<?> index) throws Exception {
        Field f = HashIndex.class.getDeclaredField("rows");
        f.setAccessible(true);
        return (Map<Value, ?>) f.get(index);
    }

    private HashIndex<?> findUniqueHashIndex(Table t, String namePrefix) {
        for (Index i : t.getIndexes()) {
            if (i instanceof HashIndex && i.getName().startsWith(namePrefix)) {
                return (HashIndex<?>) i;
            }
        }
        return null;
    }

    private CommitOutcome startCommit(Connection c, Statement s, CountDownLatch entered,
            CountDownLatch release) {
        // Register the listener before starting the commit thread so its
        // order relative to the already-registered hash publisher is fixed.
        addBlockingListener(c, entered, release, true);
        CommitOutcome outcome = new CommitOutcome();
        Thread thread = new Thread(() -> {
            try {
                s.executeUpdate("COMMIT");
                outcome.success();
            } catch (Throwable e) {
                outcome.failure(e);
            }
        }, "r13-hash-commit-visible");
        thread.setDaemon(true);
        thread.start();
        return outcome;
    }

    private void waitEntered(CountDownLatch entered) throws Exception {
        assertTrue("commit listener was not reached", entered.await(10, TimeUnit.SECONDS));
    }

    private void joinCommit(CommitOutcome outcome) throws Exception {
        long deadline = System.currentTimeMillis() + 15000;
        while (!outcome.succeeded && !outcome.failed && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        assertTrue("commit thread did not finish", outcome.succeeded || outcome.failed);
    }

    @Test
    public void concurrentReaderSeesCommittedOldStateDuringUpdateCommitWindow() throws Exception {
        String t = "R13H_VIS_UPD_FAIL";
        cleanup(t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
        executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
        Connection c1 = getConnection();
        Connection c2 = getConnection();
        Statement s1 = null;
        try {
            c1.setAutoCommit(false);
            s1 = c1.createStatement();
            s1.executeUpdate("UPDATE " + t + " SET a=20 WHERE id=1");

            // Query path while the commit thread is blocked after the hash
            // prepare listener: old committed row must still be visible and
            // the uncommitted new key must be invisible.
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            CommitOutcome outcome = startCommit(c1, s1, entered, release);
            waitEntered(entered);
            assertEquals(1, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE a=10"));
            assertEquals("10", str(c2, "SELECT a FROM " + t + " WHERE a=10"));
            assertEquals(0, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE a=20"));
            assertEquals(1, cnt(c2, "SELECT COUNT(*) FROM " + t));
            // A different key must not conflict with the unpublished base.
            try (Statement s2 = c2.createStatement()) {
                s2.executeUpdate("INSERT INTO " + t + " VALUES(2,30)");
            }
            assertEquals(1, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE a=30"));
            release.countDown();
            joinCommit(outcome);
            assertTrue("injected listener failure must fail commit", outcome.failed);

            // A rolled back; row1 stays at 10, row2 at 30 is preserved.
            assertEquals(2, cnt(c2, "SELECT COUNT(*) FROM " + t));
            assertEquals(1, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE a=10"));
            assertEquals(0, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE a=20"));
            assertEquals(1, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE a=30"));
            Table table = table(t);
            HashIndex<?> idx = findUniqueHashIndex(table, t + "_U");
            assertNotNull(idx);
            Map<Value, ?> raw = rawRows(idx);
            assertEquals(Long.valueOf(1L), raw.get(ValueInt.get(10)));
            assertNull(raw.get(ValueInt.get(20)));
            assertEquals(Long.valueOf(2L), raw.get(ValueInt.get(30)));
            try (Statement s2 = c2.createStatement()) {
                try {
                    s2.executeUpdate("INSERT INTO " + t + " VALUES(3,10)");
                    fail("duplicate key 10 must still be rejected");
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
    public void concurrentReaderSeesNewStateOnlyAfterSuccessfulCommit() throws Exception {
        String t = "R13H_VIS_UPD_OK";
        cleanup(t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
        executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
        Connection c1 = getConnection();
        Connection c2 = getConnection();
        Statement s1 = null;
        try {
            c1.setAutoCommit(false);
            s1 = c1.createStatement();
            s1.executeUpdate("UPDATE " + t + " SET a=20 WHERE id=1");
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Transaction tx = txOf(c1);
            tx.addCommitListener(() -> {
                entered.countDown();
                try {
                    release.await(15, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            CommitOutcome outcome = new CommitOutcome();
            final Statement commitStmt = s1;
            Thread thread = new Thread(() -> {
                try {
                    commitStmt.executeUpdate("COMMIT");
                    outcome.success();
                } catch (Throwable e) {
                    outcome.failure(e);
                }
            });
            thread.setDaemon(true);
            thread.start();
            waitEntered(entered);
            assertEquals(1, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE a=10"));
            assertEquals(0, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE a=20"));
            release.countDown();
            joinCommit(outcome);
            assertTrue("commit should succeed", outcome.succeeded);
            assertEquals(0, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE a=10"));
            assertEquals(1, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE a=20"));
            assertEquals("20", str(c2, "SELECT a FROM " + t + " WHERE a=20"));
            HashIndex<?> idx = findUniqueHashIndex(table(t), t + "_U");
            Map<Value, ?> raw = rawRows(idx);
            assertNull(raw.get(ValueInt.get(10)));
            assertEquals(Long.valueOf(1L), raw.get(ValueInt.get(20)));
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
    public void concurrentInsertSameKeyWaitsAndResolvesOnCommitOrRollback() throws Exception {
        String t = "R13H_VIS_WAIT";
        cleanup(t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
        executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
        Connection c1 = getConnection();
        Statement s1 = null;
        try {
            c1.setAutoCommit(false);
            s1 = c1.createStatement();
            s1.executeUpdate("DELETE FROM " + t + " WHERE id=1");
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            CommitOutcome outcome = startCommit(c1, s1, entered, release);
            waitEntered(entered);

            AtomicReference<String> insertResult = new AtomicReference<>();
            CountDownLatch insertDone = new CountDownLatch(1);
            Thread inserter = new Thread(() -> {
                try (Connection cb = getConnection(); Statement sb = cb.createStatement()) {
                    try {
                        sb.executeUpdate("INSERT INTO " + t + " VALUES(2,10)");
                        insertResult.set("OK");
                    } catch (SQLException e) {
                        insertResult.set("ERR:" + e.getErrorCode());
                    }
                } catch (Throwable e) {
                    insertResult.set("EX:" + e);
                } finally {
                    insertDone.countDown();
                }
            }, "r13-hash-same-key-insert");
            inserter.setDaemon(true);
            inserter.start();
            // The inserter waits on the delete reservation; it must not
            // succeed based on the unpublished hash deletion.
            Thread.sleep(120);
            assertNull("insert must wait while commit is still unpublished", insertResult.get());
            release.countDown();
            joinCommit(outcome);
            assertTrue("commit listener failure must roll back A", outcome.failed);
            assertTrue("inserter did not finish", insertDone.await(10, TimeUnit.SECONDS));
            // A rolled back, so row1 still owns key 10; the waiting insert
            // must be rejected as duplicate and the index must still map 10->1.
            assertEquals("ERR:" + ErrorCode.DUPLICATE_KEY_1, insertResult.get());
            assertEquals(1, count("SELECT COUNT(*) FROM " + t));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE id=1 AND a=10"));
            HashIndex<?> idx = findUniqueHashIndex(table(t), t + "_U");
            Map<Value, ?> raw = rawRows(idx);
            assertEquals(Long.valueOf(1L), raw.get(ValueInt.get(10)));
            assertEquals(1, raw.size());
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
            cleanup(t);
        }
    }

    @Test
    public void concurrentInsertSameKeySucceedsAfterDeleteCommit() throws Exception {
        String t = "R13H_VIS_WAIT_OK";
        cleanup(t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
        executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
        Connection c1 = getConnection();
        Statement s1 = null;
        try {
            c1.setAutoCommit(false);
            s1 = c1.createStatement();
            s1.executeUpdate("DELETE FROM " + t + " WHERE id=1");
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Transaction tx = txOf(c1);
            tx.addCommitListener(() -> {
                entered.countDown();
                try {
                    release.await(15, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            CommitOutcome outcome = new CommitOutcome();
            final Statement commitStmt = s1;
            Thread commitThread = new Thread(() -> {
                try {
                    commitStmt.executeUpdate("COMMIT");
                    outcome.success();
                } catch (Throwable e) {
                    outcome.failure(e);
                }
            });
            commitThread.setDaemon(true);
            commitThread.start();
            waitEntered(entered);

            AtomicReference<String> insertResult = new AtomicReference<>();
            CountDownLatch insertDone = new CountDownLatch(1);
            Thread inserter = new Thread(() -> {
                try (Connection cb = getConnection(); Statement sb = cb.createStatement()) {
                    try {
                        sb.executeUpdate("INSERT INTO " + t + " VALUES(2,10)");
                        insertResult.set("OK");
                    } catch (SQLException e) {
                        insertResult.set("ERR:" + e.getErrorCode());
                    }
                } catch (Throwable e) {
                    insertResult.set("EX:" + e);
                } finally {
                    insertDone.countDown();
                }
            }, "r13-hash-same-key-insert-ok");
            inserter.setDaemon(true);
            inserter.start();
            Thread.sleep(120);
            assertNull("insert must wait while delete commit is unpublished", insertResult.get());
            release.countDown();
            joinCommit(outcome);
            assertTrue("delete commit should succeed", outcome.succeeded);
            assertTrue("inserter did not finish", insertDone.await(10, TimeUnit.SECONDS));
            assertEquals("OK", insertResult.get());
            assertEquals(1, count("SELECT COUNT(*) FROM " + t));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE id=2 AND a=10"));
            HashIndex<?> idx = findUniqueHashIndex(table(t), t + "_U");
            Map<Value, ?> raw = rawRows(idx);
            assertEquals(Long.valueOf(2L), raw.get(ValueInt.get(10)));
            assertEquals(1, raw.size());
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
            cleanup(t);
        }
    }

    @Test
    public void changeTypeRekeyDuringCommitWindowKeepsPublishedBaseConsistent() throws Exception {
        for (boolean fail : new boolean[] { true, false }) {
            String t = "R13H_VIS_REKEY_" + (fail ? "FAIL" : "OK");
            cleanup(t);
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(20) NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'01')");
            Connection c1 = getConnection();
            Connection c2 = getConnection();
            Statement s1 = null;
            try {
                c1.setAutoCommit(false);
                s1 = c1.createStatement();
                s1.executeUpdate("UPDATE " + t + " SET s='02' WHERE id=1");
                CountDownLatch entered = new CountDownLatch(1);
                CountDownLatch release = new CountDownLatch(1);
                Transaction tx = txOf(c1);
                tx.addCommitListener(() -> {
                    entered.countDown();
                    try {
                        release.await(15, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    if (fail) {
                        throw new RuntimeException("injected commit listener failure");
                    }
                });
                CommitOutcome outcome = new CommitOutcome();
                final Statement commitStmt = s1;
                Thread commitThread = new Thread(() -> {
                    try {
                        commitStmt.executeUpdate("COMMIT");
                        outcome.success();
                    } catch (Throwable e) {
                        outcome.failure(e);
                    }
                });
                commitThread.setDaemon(true);
                commitThread.start();
                waitEntered(entered);
                // DDL rekey races with the blocked commit: the prepared
                // transaction state must stay in txStates and be transformed
                // together with the committed base and reservations.
                try (Statement s2 = c2.createStatement()) {
                    s2.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
                }
                release.countDown();
                joinCommit(outcome);
                if (fail) {
                    assertTrue(outcome.failed);
                    assertEquals(1, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE s=1"));
                    assertEquals(0, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE s=2"));
                    try (Statement s2 = c2.createStatement()) {
                        s2.executeUpdate("INSERT INTO " + t + " VALUES(2,2)");
                    }
                    assertEquals(1, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE s=2"));
                } else {
                    assertTrue(outcome.succeeded);
                    assertEquals(0, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE s=1"));
                    assertEquals(1, cnt(c2, "SELECT COUNT(*) FROM " + t + " WHERE s=2"));
                    try (Statement s2 = c2.createStatement()) {
                        try {
                            s2.executeUpdate("INSERT INTO " + t + " VALUES(2,2)");
                            fail("unexpected duplicate key 2 after rekeyed commit");
                        } catch (SQLException e) {
                            assertEquals(ErrorCode.DUPLICATE_KEY_1, e.getErrorCode());
                        }
                    }
                }
                HashIndex<?> idx = findUniqueHashIndex(table(t), t + "_U");
                Map<Value, ?> raw = rawRows(idx);
                if (fail) {
                    assertEquals(Long.valueOf(1L), raw.get(ValueInt.get(1)));
                    assertEquals(Long.valueOf(2L), raw.get(ValueInt.get(2)));
                    assertNull(raw.get(ValueInt.get(3)));
                    assertEquals(2, raw.size());
                } else {
                    assertEquals(Long.valueOf(1L), raw.get(ValueInt.get(2)));
                    assertNull(raw.get(ValueInt.get(1)));
                    assertEquals(1, raw.size());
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
    }
}
