/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.SessionStatus;
import com.lealone.db.table.Table;

/**
 * Tenth-round Phase B rowMetaVersions regressions: SAVEPOINT rollback must
 * restore the per-row layout-version cache, and rollback/commit must undo the
 * cache before releasing row locks so a waiting transaction's newer cache
 * updates can never be overwritten by stale undo state.
 */
public class TenthRoundRowMetaTest extends TenthRoundDdlTestSupport {

    @Test
    public void rowMetaVersionsRollbackToSavepointThenCommit() throws Exception {
        String t = "T10_RM_SP";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, v varchar(10))");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'a'),(2,'b')");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN c int DEFAULT 5");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE c=5");
            Table table = table(t);
            Map<Long, Integer> map = metaMap(table);
            assertEquals(Integer.valueOf(1), map.get(1L));
            assertEquals(Integer.valueOf(1), map.get(2L));

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("SAVEPOINT sp");
            executeUpdate("UPDATE " + t + " SET id=10 WHERE id=1");
            assertTrue("new key tracked", map.containsKey(10L));
            assertFalse("old key cleared", map.containsKey(1L));
            assertTrue(map.containsKey(2L));
            executeUpdate("ROLLBACK TO SAVEPOINT sp");
            assertTrue("savepoint rollback restores old key", map.containsKey(1L));
            assertFalse("savepoint rollback removes new key", map.containsKey(10L));
            assertEquals(Integer.valueOf(1), map.get(1L));
            assertEquals(Integer.valueOf(1), map.get(2L));
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertEquals(Integer.valueOf(1), map.get(1L));
            assertEquals(Integer.valueOf(1), map.get(2L));
            assertFalse(map.containsKey(10L));
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE c=5");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE id=1");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE id=10");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void rowMetaVersionsSavepointWithDeleteInsertAndRetry() throws Exception {
        String t = "T10_RM_SP2";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, v varchar(10))");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'a'),(2,'b')");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN c int DEFAULT 5");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE c=5");
            Table table = table(t);
            Map<Long, Integer> map = metaMap(table);
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("SAVEPOINT sp");
            executeUpdate("DELETE FROM " + t + " WHERE id=1");
            executeUpdate("INSERT INTO " + t + " VALUES(3,'c',5)");
            executeUpdate("UPDATE " + t + " SET id=20 WHERE id=2");
            assertFalse(map.containsKey(1L));
            assertFalse(map.containsKey(2L));
            assertTrue(map.containsKey(20L));
            executeUpdate("ROLLBACK TO SAVEPOINT sp");
            assertTrue(map.containsKey(1L));
            assertTrue(map.containsKey(2L));
            assertFalse(map.containsKey(3L));
            assertFalse(map.containsKey(20L));
            assertEquals(Integer.valueOf(1), map.get(1L));
            assertEquals(Integer.valueOf(1), map.get(2L));
            // A failed statement after the savepoint rollback must not disturb
            // the restored state, and a later successful update must still track.
            assertSqlFails("UPDATE " + t + " SET id=2 WHERE id=1", ErrorCode.DUPLICATE_KEY_1);
            assertTrue(map.containsKey(1L));
            assertTrue(map.containsKey(2L));
            executeUpdate("UPDATE " + t + " SET id=30 WHERE id=1");
            assertTrue(map.containsKey(30L));
            assertFalse(map.containsKey(1L));
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertTrue(map.containsKey(2L));
            assertTrue(map.containsKey(30L));
            assertFalse(map.containsKey(1L));
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE c=5");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE id=30");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void rollbackUndoesRowMetaBeforeReleasingRowLock() throws Exception {
        final String t = "T10_RM_ORDER";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,1)");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN c int DEFAULT 5");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE c=5");
            final Table table = table(t);
            final Map<Long, Integer> map = metaMap(table);
            assertTrue(map.containsKey(1L));

            try (Connection c1 = getConnection(); Connection c2 = getConnection();
                    Statement s1 = c1.createStatement(); Statement s2 = c2.createStatement()) {
                c1.setAutoCommit(false);
                c2.setAutoCommit(false);
                s1.executeUpdate("UPDATE " + t + " SET id=10 WHERE id=1");
                assertTrue(map.containsKey(10L));
                assertFalse(map.containsKey(1L));

                final CountDownLatch started = new CountDownLatch(1);
                final AtomicReference<Throwable> error = new AtomicReference<>();
                final AtomicInteger deleted = new AtomicInteger(-1);
                Thread waiter = new Thread(() -> {
                    try {
                        started.countDown();
                        deleted.set(s2.executeUpdate("DELETE FROM " + t + " WHERE id=1"));
                        c2.commit();
                        c2.setAutoCommit(true);
                    } catch (Throwable e) {
                        error.compareAndSet(null, e);
                    }
                }, "t10-rowmeta-waiter");
                waiter.setDaemon(true);
                waiter.start();
                started.await(5, TimeUnit.SECONDS);
                ServerSession waiterSession = (ServerSession) ((JdbcConnection) c2).getSession();
                long deadline = System.currentTimeMillis() + 5000;
                while (waiter.isAlive() && System.currentTimeMillis() < deadline
                        && waiterSession.getStatus() != SessionStatus.WAITING) {
                    Thread.sleep(5);
                }
                // Let the waiter reach the row lock wait if it has not already.
                Thread.sleep(50);
                s1.execute("ROLLBACK");
                c1.setAutoCommit(true);
                waiter.join(10000);
                assertFalse("waiter did not finish", waiter.isAlive());
                if (error.get() != null) {
                    throw new AssertionError("waiter failed: " + error.get(), error.get());
                }
                assertEquals(1, deleted.get());
            }
            // The waiter deleted row 1 after tx1 rolled back. The rowMeta cache
            // must reflect the delete (no stale undo restoring key 1).
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t);
            assertFalse("stale rollback must not restore a deleted row's meta version",
                    map.containsKey(1L));
            assertFalse(map.containsKey(10L));
            executeUpdate("INSERT INTO " + t + " VALUES(2,2,5)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE c=5");
            assertQueryEquals(2, "SELECT id FROM " + t);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void rollbackCurrentCommandOrderWithRowMetaAndRollback() throws Exception {
        String t = "T10_RM_CMD";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, v varchar(10))");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'a'),(2,'b')");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN c int DEFAULT 5");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE c=5");
            Table table = table(t);
            Map<Long, Integer> map = metaMap(table);
            executeUpdate("SET AUTOCOMMIT FALSE");
            // Successful PK move, then a failed statement, then rollback of the
            // whole transaction: the map must end at the committed shape.
            executeUpdate("UPDATE " + t + " SET id=10 WHERE id=1");
            assertSqlFails("UPDATE " + t + " SET id=2 WHERE id=10", ErrorCode.DUPLICATE_KEY_1);
            assertTrue(map.containsKey(10L));
            assertFalse(map.containsKey(1L));
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertTrue(map.containsKey(1L));
            assertTrue(map.containsKey(2L));
            assertFalse(map.containsKey(10L));
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE c=5");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
