/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.ThirteenthRoundHash;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.db.index.Index;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.index.hash.UniqueHashIndex;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;
import com.lealone.transaction.Transaction;

/**
 * Round-13 Phase B2 reservation-wake regressions: releasing unique
 * reservations on commit/rollback/close/cleanup must wake waiters registered
 * on the reservation owner, including waiters that arrived while the
 * reservation was being released.
 */
public class ThirteenthRoundHashReservationWakeTest extends TenthRoundDdlTestSupport {

    private void cleanup(String table) {
        try (Connection c = getConnection(); Statement s = c.createStatement()) {
            s.execute("SET AUTOCOMMIT TRUE");
            s.executeUpdate("DROP TABLE IF EXISTS " + table);
        } catch (Throwable ignore) {
        }
    }

    private UniqueHashIndex findUnique(Table t, String namePrefix) {
        for (Index i : t.getIndexes()) {
            if (i instanceof UniqueHashIndex && i.getName().startsWith(namePrefix)) {
                return (UniqueHashIndex) i;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private Map<Value, Transaction> reservations(UniqueHashIndex index) throws Exception {
        Field f = UniqueHashIndex.class.getDeclaredField("keyReservations");
        f.setAccessible(true);
        return (Map<Value, Transaction>) f.get(index);
    }

    @SuppressWarnings("unchecked")
    private Map<Object, Object> txStates(HashIndex<?> index) throws Exception {
        Field f = HashIndex.class.getDeclaredField("txStates");
        f.setAccessible(true);
        return (Map<Object, Object>) f.get(index);
    }

    @Test
    public void waitingInsertWakesWhenIndexCloseClearsReservations() throws Exception {
        String t = "R13H_WAKE_CLOSE";
        cleanup(t);
        Connection c1 = getConnection();
        Statement s1 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
            c1.setAutoCommit(false);
            s1 = c1.createStatement();
            s1.executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
            UniqueHashIndex idx = findUnique(table(t), t + "_U");
            assertNotNull(idx);
            assertEquals(1, reservations(idx).size());

            AtomicReference<String> result = new AtomicReference<>();
            AtomicReference<Throwable> error = new AtomicReference<>();
            CountDownLatch started = new CountDownLatch(1);
            Thread waiter = new Thread(() -> {
                started.countDown();
                try (Connection cb = getConnection(); Statement sb = cb.createStatement()) {
                    try {
                        sb.executeUpdate("INSERT INTO " + t + " VALUES(2,10)");
                        result.set("OK");
                    } catch (SQLException e) {
                        result.set("ERR:" + e.getErrorCode());
                    }
                } catch (Throwable e) {
                    error.set(e);
                }
            }, "r13-hash-wake-close");
            waiter.setDaemon(true);
            waiter.start();
            assertTrue(started.await(5, TimeUnit.SECONDS));
            // Wait until the inserter blocks on A's reservation.
            long deadline = System.currentTimeMillis() + 5000;
            boolean waiting = false;
            while (System.currentTimeMillis() < deadline) {
                Thread.State st = waiter.getState();
                if (st == Thread.State.WAITING || st == Thread.State.TIMED_WAITING) {
                    waiting = true;
                    break;
                }
                Thread.sleep(5);
            }
            assertTrue("inserter should block on the active reservation", waiting);
            assertNull(result.get());

            // close() clears the transaction states/reservations on the closed
            // transaction path and must wake waiters registered on the owner.
            idx.close(null);
            assertTrue(idx.isClosed());
            assertTrue(reservations(idx).isEmpty());
            assertTrue(txStates(idx).isEmpty());
            waiter.join(10000);
            assertFalse("waiter hung after index close cleared reservations",
                    waiter.isAlive());
            assertNull(error.get());
            assertEquals("OK", result.get());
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
    public void waitingInsertWakesOnSuccessfulDeleteCommit() throws Exception {
        String t = "R13H_WAKE_COMMIT";
        cleanup(t);
        Connection c1 = getConnection();
        Connection c2 = getConnection();
        Statement s1 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
            c1.setAutoCommit(false);
            s1 = c1.createStatement();
            s1.executeUpdate("DELETE FROM " + t + " WHERE id=1");
            UniqueHashIndex idx = findUnique(table(t), t + "_U");
            assertEquals(1, reservations(idx).size());

            AtomicReference<String> result = new AtomicReference<>();
            Thread waiter = new Thread(() -> {
                try (Connection cb = getConnection(); Statement sb = cb.createStatement()) {
                    try {
                        sb.executeUpdate("INSERT INTO " + t + " VALUES(2,10)");
                        result.set("OK");
                    } catch (SQLException e) {
                        result.set("ERR:" + e.getErrorCode());
                    }
                } catch (Throwable e) {
                    result.set("EX:" + e);
                }
            }, "r13-hash-wake-commit-delete");
            waiter.setDaemon(true);
            waiter.start();
            Thread.sleep(80);
            assertNull(result.get());
            c1.commit();
            waiter.join(10000);
            assertFalse("waiter hung after delete commit", waiter.isAlive());
            assertEquals("OK", result.get());
            assertTrue("commit must release all reservations",
                    reservations(idx).isEmpty());
            assertEquals(1, count("SELECT COUNT(*) FROM " + t));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE id=2 AND a=10"));
            assertSqlFails("INSERT INTO " + t + " VALUES(3,10)", ErrorCode.DUPLICATE_KEY_1);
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
