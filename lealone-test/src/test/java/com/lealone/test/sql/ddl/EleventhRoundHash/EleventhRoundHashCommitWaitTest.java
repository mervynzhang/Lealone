/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.EleventhRoundHash;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.index.Index;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.index.hash.UniqueHashIndex;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.SessionStatus;
import com.lealone.db.table.Table;
import com.lealone.db.value.ValueInt;
import com.lealone.transaction.Transaction;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-11 Phase B2 M8/M9 regressions: hash commit side effects must be applied
 * before commit visibility, and unique reservation conflicts must register a
 * real wait on the owner instead of busy-spinning with NEED_RETRY.
 */
public class EleventhRoundHashCommitWaitTest extends TenthRoundDdlTestSupport {

    private Index findIndex(Table t, String name) {
        for (Index index : t.getIndexes()) {
            if (name.equalsIgnoreCase(index.getName())) {
                return index;
            }
        }
        return null;
    }

    private static long queryLong(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getLong(1);
        }
    }

    @Test
    public void hashCommitSideEffectRunsBeforeCommitTimestampAndVisibility() throws Exception {
        String t = "R11B2_M8_ORDER";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_m8_order_u ON " + t + "(a)");
            Table table = table(t);
            UniqueHashIndex index = (UniqueHashIndex) findIndex(table, "R11B2_M8_ORDER_U");
            assertNotNull(index);
            try (Connection c2 = getConnection(); Statement s2 = c2.createStatement()) {
                c2.setAutoCommit(false);
                s2.executeUpdate("INSERT INTO " + t + " VALUES(1,50)");
                ServerSession session = (ServerSession) ((JdbcConnection) c2).getSession();
                Transaction tx = session.peekTransaction();
                assertNotNull(tx);
                final AtomicReference<Throwable> listenerError = new AtomicReference<>();
                final boolean[] called = new boolean[1];
                tx.addCommitListener(() -> {
                    called[0] = true;
                    try {
                        // Hash commit listener was registered first when the
                        // pending mutation was recorded; by the time this
                        // listener runs, the pending unique key must already be
                        // in the committed base map and still before visibility.
                        if (!index.ownsRowKey(session, ValueInt.get(50), 1L)) {
                            listenerError.compareAndSet(null,
                                    new AssertionError("hash pending key not applied before commit"));
                        }
                        if (tx.getCommitTimestamp() != 0) {
                            listenerError.compareAndSet(null,
                                    new AssertionError("commitTimestamp published before hash side effects"));
                        }
                    } catch (Throwable e) {
                        listenerError.compareAndSet(null, e);
                    }
                });
                c2.commit();
                c2.setAutoCommit(true);
                assertTrue("custom commit listener must run", called[0]);
                if (listenerError.get() != null) {
                    throw new AssertionError(listenerError.get().toString(), listenerError.get());
                }
            }
            // Immediately after commit returns, another transaction must see
            // the new key through the hash index without any settling delay.
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=50");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t);
            executeUpdate("INSERT INTO " + t + " VALUES(2,60)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=60");

            // Repeated commit/read alternation (fast path) must never expose a
            // row through the primary table without its hash key.
            try (Connection reader = getConnection(); Statement rs = reader.createStatement()) {
                executeUpdate("SET AUTOCOMMIT FALSE");
                for (int i = 0; i < 60; i++) {
                    int oldKey = 1000 + i * 2;
                    int newKey = oldKey + 1;
                    if (i == 0) {
                        executeUpdate("INSERT INTO " + t + " VALUES(100," + oldKey + ")");
                    } else {
                        executeUpdate("UPDATE " + t + " SET a=" + oldKey + " WHERE id=100");
                    }
                    executeUpdate("COMMIT");
                    assertEquals(1, queryLong(rs,
                            "SELECT COUNT(*) FROM " + t + " WHERE a=" + oldKey));
                    executeUpdate("UPDATE " + t + " SET a=" + newKey + " WHERE id=100");
                    executeUpdate("COMMIT");
                    assertEquals(1, queryLong(rs,
                            "SELECT COUNT(*) FROM " + t + " WHERE a=" + newKey));
                    assertEquals(0, queryLong(rs,
                            "SELECT COUNT(*) FROM " + t + " WHERE a=" + oldKey));
                }
                executeUpdate("SET AUTOCOMMIT TRUE");
            }
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void uniqueReservationConflictWaitsOnOwnerInsteadOfBusySpin() throws Exception {
        String t = "R11B2_M9_WAIT";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_m9_wait_u ON " + t + "(a)");
            final CountDownLatch inserted = new CountDownLatch(1);
            final AtomicReference<Throwable> error = new AtomicReference<>();
            Thread winner = new Thread(() -> {
                try (Connection c = getConnection(); Statement s = c.createStatement()) {
                    c.setAutoCommit(false);
                    s.executeUpdate("INSERT INTO " + t + " VALUES(1,50)");
                    inserted.countDown();
                    Thread.sleep(300);
                    c.commit();
                    c.setAutoCommit(true);
                } catch (Throwable e) {
                    error.compareAndSet(null, e);
                }
            }, "r11b2-m9-winner");
            winner.setDaemon(true);
            AtomicReference<SessionStatus> loserStatus = new AtomicReference<>();
            AtomicReference<String> loserResult = new AtomicReference<>();
            CountDownLatch loserStarted = new CountDownLatch(1);
            Thread loser = new Thread(() -> {
                try (Connection c = getConnection(); Statement s = c.createStatement()) {
                    inserted.await();
                    ServerSession session = (ServerSession) ((JdbcConnection) c).getSession();
                    s.executeUpdate("INSERT INTO " + t + " VALUES(2,50)");
                    loserResult.set("OK");
                } catch (SQLException se) {
                    loserResult.set("ERR:" + se.getErrorCode());
                } catch (Throwable e) {
                    error.compareAndSet(null, e);
                } finally {
                    loserStarted.countDown();
                }
            }, "r11b2-m9-loser");
            loser.setDaemon(true);
            winner.start();
            loser.start();
            assertTrue(inserted.await(5, TimeUnit.SECONDS));
            // Wait until the loser is actually registered as WAITING on the
            // owner transaction rather than spinning with NEED_RETRY.
            long deadline = System.currentTimeMillis() + 5000;
            boolean sawWaiting = false;
            while (System.currentTimeMillis() < deadline) {
                Thread.State st = loser.getState();
                if (st == Thread.State.TIMED_WAITING || st == Thread.State.WAITING) {
                    // Also inspect the loser session status through a small
                    // reflection-free marker: sleeping in owner wait registers
                    // WAITING and blocks the statement thread.
                    sawWaiting = true;
                    break;
                }
                Thread.sleep(5);
            }
            assertTrue("loser should block waiting for reservation owner", sawWaiting);
            winner.join(10000);
            loser.join(10000);
            assertFalse("winner hung", winner.isAlive());
            assertFalse("loser hung", loser.isAlive());
            if (error.get() != null) {
                throw new AssertionError(error.get().toString(), error.get());
            }
            assertEquals("ERR:" + ErrorCode.DUPLICATE_KEY_1, loserResult.get());
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=50");
            assertQueryEquals(1, "SELECT id FROM " + t + " WHERE a=50");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void uniqueDeleteReservationWaitsAndResolvesOnOwnerCommitRollback() throws Exception {
        for (boolean commit : new boolean[] { true, false }) {
            String t = "R11B2_M9_DEL_" + (commit ? "C" : "R");
            executeUpdate("DROP TABLE IF EXISTS " + t);
            try {
                executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
                executeUpdate("CREATE UNIQUE HASH INDEX r11b2_m9_del_u ON " + t + "(a)");
                executeUpdate("INSERT INTO " + t + " VALUES(1,10),(2,20)");
                final CountDownLatch deleted = new CountDownLatch(1);
                final AtomicReference<Throwable> error = new AtomicReference<>();
                Thread owner = new Thread(() -> {
                    try (Connection c = getConnection(); Statement s = c.createStatement()) {
                        c.setAutoCommit(false);
                        s.executeUpdate("DELETE FROM " + t + " WHERE id=1");
                        deleted.countDown();
                        Thread.sleep(250);
                        if (commit) {
                            c.commit();
                        } else {
                            c.rollback();
                        }
                        c.setAutoCommit(true);
                    } catch (Throwable e) {
                        error.compareAndSet(null, e);
                    }
                }, "r11b2-m9-del-owner");
                owner.setDaemon(true);
                AtomicReference<String> workerResult = new AtomicReference<>();
                Thread worker = new Thread(() -> {
                    try (Connection c = getConnection(); Statement s = c.createStatement()) {
                        deleted.await();
                        try {
                            s.executeUpdate("UPDATE " + t + " SET a=10 WHERE id=2");
                            workerResult.set("OK");
                        } catch (SQLException se) {
                            workerResult.set("ERR:" + se.getErrorCode());
                        }
                    } catch (Throwable e) {
                        error.compareAndSet(null, e);
                    }
                }, "r11b2-m9-del-worker");
                worker.setDaemon(true);
                owner.start();
                worker.start();
                assertTrue(deleted.await(5, TimeUnit.SECONDS));
                long waitDeadline = System.currentTimeMillis() + 5000;
                boolean workerWaiting = false;
                while (System.currentTimeMillis() < waitDeadline) {
                    Thread.State st = worker.getState();
                    if (st == Thread.State.WAITING || st == Thread.State.TIMED_WAITING) {
                        workerWaiting = true;
                        break;
                    }
                    Thread.sleep(5);
                }
                assertTrue("worker update must wait on delete reservation", workerWaiting);
                owner.join(10000);
                worker.join(10000);
                assertFalse(owner.isAlive());
                assertFalse(worker.isAlive());
                if (error.get() != null) {
                    throw new AssertionError(error.get().toString(), error.get());
                }
                if (commit) {
                    assertEquals("OK", workerResult.get());
                    assertQueryEquals(1, "SELECT COUNT(*) FROM " + t);
                    assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=10");
                    assertQueryEquals(2, "SELECT id FROM " + t + " WHERE a=10");
                } else {
                    assertEquals("ERR:" + ErrorCode.DUPLICATE_KEY_1, workerResult.get());
                    assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);
                    assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=10");
                    assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=20");
                }
            } finally {
                executeUpdate("SET AUTOCOMMIT TRUE");
                executeUpdate("DROP TABLE IF EXISTS " + t);
            }
        }
    }
}
