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
 * Eighth-round audit (Medium): after a row-level wait/retry invalidates the
 * statement's start savepoint token, a later statement failure must still roll
 * back the earlier successful row of the same statement.
 */
public class EighthRoundStorageStatementRollbackTest extends SqlAssertTestBase {

    @Test(timeout = 30000)
    public void failedStatementAfterRowRetryRollsBackEarlierRow() throws Exception {
        String table = "er8_stmt_rb";
        executeUpdate("DROP TABLE IF EXISTS " + table);
        Connection c1 = getConnection();
        Connection c2 = getConnection();
        try {
            executeUpdate("CREATE TABLE " + table + "(id INT PRIMARY KEY, v INT UNIQUE)");
            executeUpdate("INSERT INTO " + table + " VALUES(1, 10), (2, 20), (3, 99)");

            c1.setAutoCommit(false);
            try (Statement s1 = c1.createStatement()) {
                s1.executeUpdate("UPDATE " + table + " SET v = 15 WHERE id = 1");
            }

            ServerSession s2 = (ServerSession) ((JdbcConnection) c2).getSession();
            c2.setAutoCommit(true);
            try (Statement st = c2.createStatement()) {
                st.executeUpdate("SET LOCK_TIMEOUT 10000");
            }

            AtomicReference<Throwable> error = new AtomicReference<>();
            Thread worker = new Thread(() -> {
                try (Statement st = c2.createStatement()) {
                    // Row 1 waits on c1, then updates successfully to 11 after c1 commits;
                    // row 2 then tries to set v=99 which duplicates row 3 and fails.
                    st.executeUpdate("UPDATE " + table
                            + " SET v = CASE WHEN id = 1 THEN 11 ELSE 99 END WHERE id IN (1, 2)");
                } catch (Throwable t) {
                    error.set(t);
                }
            }, "er8-stmt-rb-worker");
            worker.start();

            long deadline = System.currentTimeMillis() + 10000;
            while (System.currentTimeMillis() < deadline
                    && s2.getStatus() != SessionStatus.WAITING) {
                Thread.sleep(5);
            }
            assertEquals("worker did not reach lock wait", SessionStatus.WAITING, s2.getStatus());

            c1.commit();
            c1.setAutoCommit(true);
            worker.join(15000);
            assertFalse("worker did not finish", worker.isAlive());
            assertNotNull("expected duplicate key failure", error.get());
            assertTrue("expected SQLException but got " + error.get(), error.get() instanceof SQLException);
            assertEquals(ErrorCode.DUPLICATE_KEY_1, ((SQLException) error.get()).getErrorCode());

            // The failed statement must roll back row 1 too (autocommit statement atomicity).
            assertQueryEquals(15, "SELECT v FROM " + table + " WHERE id = 1");
            assertQueryEquals(20, "SELECT v FROM " + table + " WHERE id = 2");
            assertQueryEquals(99, "SELECT v FROM " + table + " WHERE id = 3");
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + table);
        }
    }

    private static void closeQuietly(Connection c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignore) {
            }
        }
    }
}
