/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.EleventhRoundHash;

import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.db.index.Index;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.index.hash.NonUniqueHashIndex;
import com.lealone.db.index.hash.UniqueHashIndex;
import com.lealone.db.table.Table;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-11 Phase B2 I6 regressions: clearAllTxStates/truncate/rebuild must use
 * one lock order with UniqueHashIndex DML, never lose active mutations and
 * reject truncate while a transaction still has pending hash state.
 */
public class EleventhRoundHashLockOrderTest extends TenthRoundDdlTestSupport {

    private Index findIndex(Table t, String name) {
        for (Index index : t.getIndexes()) {
            if (name.equalsIgnoreCase(index.getName())) {
                return index;
            }
        }
        return null;
    }

    private void clearAllTxStates(HashIndex<?> index) throws Exception {
        Method m = HashIndex.class.getDeclaredMethod("clearAllTxStates");
        m.setAccessible(true);
        m.invoke(index);
    }

    private static long queryLong(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getLong(1);
        }
    }

    @Test
    public void concurrentClearAllTxStatesWithUniqueAndNonUniqueDmlStress() throws Exception {
        String t = "R11B2_LOCK_CLEAR";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t
                    + "(id int primary key, a int NOT NULL, s varchar(10) NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_lock_clear_u ON " + t + "(a)");
            executeUpdate("CREATE HASH INDEX r11b2_lock_clear_n ON " + t + "(s)");
            Table table = table(t);
            UniqueHashIndex unique = (UniqueHashIndex) findIndex(table, "R11B2_LOCK_CLEAR_U");
            NonUniqueHashIndex nonUnique = (NonUniqueHashIndex) findIndex(table,
                    "R11B2_LOCK_CLEAR_N");
            assertNotNull(unique);
            assertNotNull(nonUnique);
            final int writerCount = 2;
            final int rounds = 40;
            final int perRound = 3;
            AtomicBoolean done = new AtomicBoolean();
            AtomicReference<Throwable> error = new AtomicReference<>();
            ArrayList<Thread> threads = new ArrayList<>();
            for (int w = 0; w < writerCount; w++) {
                final int writer = w;
                Thread thread = new Thread(() -> {
                    try (Connection c = getConnection(); Statement s = c.createStatement()) {
                        c.setAutoCommit(false);
                        int base = writer * 100000;
                        for (int r = 0; r < rounds; r++) {
                            int id = base + r * perRound;
                            for (int k = 0; k < perRound; k++) {
                                int a = id + 500000 + k;
                                s.executeUpdate("INSERT INTO " + t + " VALUES(" + (id + k) + ","
                                        + a + ",'s" + writer + "')");
                            }
                            s.executeUpdate("UPDATE " + t + " SET a=a+3000 WHERE id=" + (id + 1));
                            s.executeUpdate("DELETE FROM " + t + " WHERE id=" + (id + 2));
                            s.executeUpdate("SAVEPOINT sp");
                            s.executeUpdate("INSERT INTO " + t + " VALUES(" + (id + 90000)
                                    + "," + (id + 900000) + ",'tmp')");
                            s.executeUpdate("ROLLBACK TO SAVEPOINT sp");
                            c.commit();
                        }
                        c.commit();
                        c.setAutoCommit(true);
                    } catch (Throwable e) {
                        error.compareAndSet(null, e);
                    }
                }, "r11b2-hash-writer-" + writer);
                thread.setDaemon(true);
                threads.add(thread);
            }
            Thread clearer = new Thread(() -> {
                try {
                    while (!done.get()) {
                        clearAllTxStates(unique);
                        clearAllTxStates(nonUnique);
                        Thread.yield();
                    }
                } catch (Throwable e) {
                    error.compareAndSet(null, e);
                }
            }, "r11b2-hash-clearer");
            clearer.setDaemon(true);
            for (Thread thread : threads) {
                thread.start();
            }
            clearer.start();
            for (Thread thread : threads) {
                thread.join(15000);
                assertFalse("hash writer deadlocked", thread.isAlive());
            }
            done.set(true);
            clearer.join(5000);
            assertFalse("clearAllTxStates deadlocked", clearer.isAlive());
            if (error.get() != null) {
                throw new AssertionError(error.get().toString(), error.get());
            }
            for (int w = 0; w < writerCount; w++) {
                int base = w * 100000;
                for (int r = 0; r < rounds; r++) {
                    int id = base + r * perRound;
                    assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE id=" + id);
                    assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a="
                            + (id + 500000));
                    assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE id=" + (id + 1));
                    assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a="
                            + (id + 1 + 500000 + 3000));
                    assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE id=" + (id + 2));
                }
                assertQueryEquals(rounds * 2, "SELECT COUNT(*) FROM " + t + " WHERE s='s" + w + "'");
            }
            assertQueryEquals(writerCount * rounds * 2, "SELECT COUNT(*) FROM " + t);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void truncateRejectsActiveHashTransactionState() throws Exception {
        String t = "R11B2_LOCK_TRUNC";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t
                    + "(id int primary key, a int NOT NULL, s varchar(10) NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_lock_trunc_u ON " + t + "(a)");
            executeUpdate("CREATE HASH INDEX r11b2_lock_trunc_n ON " + t + "(s)");
            Table table = table(t);
            UniqueHashIndex unique = (UniqueHashIndex) findIndex(table, "R11B2_LOCK_TRUNC_U");
            NonUniqueHashIndex nonUnique = (NonUniqueHashIndex) findIndex(table,
                    "R11B2_LOCK_TRUNC_N");
            assertNotNull(unique);
            assertNotNull(nonUnique);
            Connection c2 = getConnection();
            try {
                c2.setAutoCommit(false);
                Statement s2 = c2.createStatement();
                s2.executeUpdate("INSERT INTO " + t + " VALUES(1,10,'x')");
                s2.executeUpdate("INSERT INTO " + t + " VALUES(2,20,'x')");
                // SQL TRUNCATE is rejected while another tx has pending rows.
                assertSqlFails("TRUNCATE TABLE " + t, ErrorCode.CANNOT_TRUNCATE_1);
                // Direct index truncate must also refuse to clear active
                // overlays/reservations instead of silently dropping them.
                try {
                    unique.truncate(serverSession());
                    fail("hash unique truncate must reject active tx state");
                } catch (RuntimeException e) {
                    assertTrue(String.valueOf(e.getMessage()),
                            e.getMessage() != null && e.getMessage().contains("Cannot truncate"));
                }
                try {
                    nonUnique.truncate(serverSession());
                    fail("hash non-unique truncate must reject active tx state");
                } catch (RuntimeException e) {
                    assertTrue(String.valueOf(e.getMessage()),
                            e.getMessage() != null && e.getMessage().contains("Cannot truncate"));
                }
                c2.commit();
                c2.setAutoCommit(true);
            } finally {
                try {
                    c2.close();
                } catch (Throwable ignore) {
                }
            }
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=10");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=20");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void concurrentSavepointClearAndCommitKeepsMutations() throws Exception {
        String t = "R11B2_LOCK_SP";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t
                    + "(id int primary key, a int NOT NULL, s varchar(10) NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_lock_sp_u ON " + t + "(a)");
            executeUpdate("CREATE HASH INDEX r11b2_lock_sp_n ON " + t + "(s)");
            Table table = table(t);
            UniqueHashIndex unique = (UniqueHashIndex) findIndex(table, "R11B2_LOCK_SP_U");
            NonUniqueHashIndex nonUnique = (NonUniqueHashIndex) findIndex(table,
                    "R11B2_LOCK_SP_N");
            assertNotNull(unique);
            assertNotNull(nonUnique);
            AtomicBoolean done = new AtomicBoolean();
            AtomicReference<Throwable> error = new AtomicReference<>();
            Thread writer = new Thread(() -> {
                try (Connection c = getConnection(); Statement s = c.createStatement()) {
                    c.setAutoCommit(false);
                    for (int i = 0; i < 120; i++) {
                        s.executeUpdate("INSERT INTO " + t + " VALUES(" + i + "," + (i + 50)
                                + ",'v')");
                        s.executeUpdate("SAVEPOINT sp" + i);
                        s.executeUpdate("UPDATE " + t + " SET a=a+100000 WHERE id=" + i);
                        s.executeUpdate("ROLLBACK TO SAVEPOINT sp" + i);
                        if (i % 10 == 0) {
                            c.commit();
                        }
                    }
                    c.commit();
                    c.setAutoCommit(true);
                } catch (Throwable e) {
                    error.compareAndSet(null, e);
                } finally {
                    done.set(true);
                }
            }, "r11b2-hash-sp-writer");
            writer.setDaemon(true);
            Thread clearer = new Thread(() -> {
                try {
                    while (!done.get()) {
                        clearAllTxStates(unique);
                        clearAllTxStates(nonUnique);
                        Thread.yield();
                    }
                } catch (Throwable e) {
                    error.compareAndSet(null, e);
                }
            }, "r11b2-hash-sp-clearer");
            clearer.setDaemon(true);
            writer.start();
            clearer.start();
            writer.join(15000);
            clearer.join(5000);
            assertFalse("writer deadlocked", writer.isAlive());
            assertFalse("clearer deadlocked", clearer.isAlive());
            if (error.get() != null) {
                throw new AssertionError(error.get().toString(), error.get());
            }
            assertQueryEquals(120, "SELECT COUNT(*) FROM " + t);
            assertQueryEquals(120, "SELECT COUNT(*) FROM " + t + " WHERE s='v'");
            for (int i = 0; i < 120; i++) {
                assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=" + (i + 50));
                assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE a="
                        + (i + 50 + 100000));
            }
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
