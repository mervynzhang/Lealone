/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.SessionStatus;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Ninth-round audit (High): row-level wait/retry rolls back the row savepoint
 * inside IndexBatchState, and then Update/MerSert/Delete roll back the same
 * token again. This duplicate rollback must be idempotent instead of throwing
 * SAVEPOINT_IS_INVALID.
 */
public class NinthRoundStorageTxDoubleRollbackSqlTest extends SqlAssertTestBase {

    private void closeQuietly(Connection c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignore) {
            }
        }
    }

    private void waitForWaiting(ServerSession s2) throws Exception {
        long deadline = System.currentTimeMillis() + 10000;
        while (System.currentTimeMillis() < deadline && s2.getStatus() != SessionStatus.WAITING) {
            Thread.sleep(5);
        }
        assertEquals("worker did not reach lock wait", SessionStatus.WAITING, s2.getStatus());
    }

    @Test(timeout = 30000)
    public void concurrentUniqueIndexWaitThenCommitReportsDuplicateNotInvalidSavepoint()
            throws Exception {
        String table = "NR9_TX_DBL_COMMIT";
        executeUpdate("DROP TABLE IF EXISTS " + table);
        Connection c1 = getConnection();
        Connection c2 = getConnection();
        try {
            executeUpdate("CREATE TABLE " + table + "(id INT PRIMARY KEY, u INT UNIQUE)");
            executeUpdate("INSERT INTO " + table + " VALUES(1, 1), (2, 2), (3, 3)");

            c1.setAutoCommit(false);
            try (Statement s1 = c1.createStatement()) {
                s1.executeUpdate("UPDATE " + table + " SET u = 99 WHERE id = 3");
            }

            ServerSession s2 = (ServerSession) ((JdbcConnection) c2).getSession();
            c2.setAutoCommit(true);
            try (Statement st = c2.createStatement()) {
                st.executeUpdate("SET LOCK_TIMEOUT 10000");
            }

            AtomicReference<Throwable> error = new AtomicReference<>();
            Thread worker = new Thread(() -> {
                try (Statement st = c2.createStatement()) {
                    st.executeUpdate("UPDATE " + table + " SET u = 99 WHERE id = 1");
                } catch (Throwable t) {
                    error.set(t);
                }
            }, "nr9-double-rb-commit");
            worker.start();
            waitForWaiting(s2);

            c1.commit();
            c1.setAutoCommit(true);
            worker.join(15000);
            assertFalse("worker did not finish", worker.isAlive());
            assertNotNull("expected duplicate key failure", error.get());
            assertTrue("expected SQLException but got " + error.get(),
                    error.get() instanceof SQLException);
            SQLException e = (SQLException) error.get();
            assertEquals(ErrorCode.DUPLICATE_KEY_1, e.getErrorCode());
            assertFalse("must not fail with SAVEPOINT_IS_INVALID",
                    e.getErrorCode() == ErrorCode.SAVEPOINT_IS_INVALID_1);

            assertQueryEquals(1, "SELECT u FROM " + table + " WHERE id = 1");
            assertQueryEquals(2, "SELECT u FROM " + table + " WHERE id = 2");
            assertQueryEquals(99, "SELECT u FROM " + table + " WHERE id = 3");
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + table);
        }
    }

    @Test(timeout = 30000)
    public void concurrentUniqueIndexWaitThenRollbackRetriesAndSucceeds() throws Exception {
        String table = "NR9_TX_DBL_ROLLBACK";
        executeUpdate("DROP TABLE IF EXISTS " + table);
        Connection c1 = getConnection();
        Connection c2 = getConnection();
        try {
            executeUpdate("CREATE TABLE " + table + "(id INT PRIMARY KEY, u INT UNIQUE)");
            executeUpdate("INSERT INTO " + table + " VALUES(1, 1), (2, 2), (3, 3)");

            c1.setAutoCommit(false);
            try (Statement s1 = c1.createStatement()) {
                s1.executeUpdate("UPDATE " + table + " SET u = 99 WHERE id = 3");
            }

            ServerSession s2 = (ServerSession) ((JdbcConnection) c2).getSession();
            c2.setAutoCommit(true);
            try (Statement st = c2.createStatement()) {
                st.executeUpdate("SET LOCK_TIMEOUT 10000");
            }

            AtomicReference<Throwable> error = new AtomicReference<>();
            Thread worker = new Thread(() -> {
                try (Statement st = c2.createStatement()) {
                    st.executeUpdate("UPDATE " + table + " SET u = 99 WHERE id = 1");
                } catch (Throwable t) {
                    error.set(t);
                }
            }, "nr9-double-rb-rollback");
            worker.start();
            waitForWaiting(s2);

            c1.rollback();
            c1.setAutoCommit(true);
            worker.join(15000);
            assertFalse("worker did not finish", worker.isAlive());
            assertNull("worker should retry and succeed after owner rollback: " + error.get(),
                    error.get());

            assertQueryEquals(99, "SELECT u FROM " + table + " WHERE id = 1");
            assertQueryEquals(2, "SELECT u FROM " + table + " WHERE id = 2");
            assertQueryEquals(3, "SELECT u FROM " + table + " WHERE id = 3");
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + table);
        }
    }
}
