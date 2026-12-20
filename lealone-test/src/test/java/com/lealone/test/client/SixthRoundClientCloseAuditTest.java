/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.client;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.async.AsyncTask;
import com.lealone.db.session.DelegatedSession;
import com.lealone.db.session.Session;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Sixth-round audit regression test for JdbcConnection.close monitor handling and
 * JdbcPreparedStatement.closeOldResultSetAfterSnapshotFailure().
 */
public class SixthRoundClientCloseAuditTest extends SqlAssertTestBase {

    @Test
    public void jdbcConnectionCloseDoesNotHoldSessionMonitor() throws Exception {
        JdbcConnection jdbc = (JdbcConnection) conn;
        Session real = jdbc.getSession();
        ConnectionInfo ci = real.getConnectionInfo();
        AtomicBoolean workerFinished = new AtomicBoolean(false);
        DelegatedSession fake = new DelegatedSession(real) {
            @Override
            public void close() {
                Thread worker = new Thread(() -> {
                    // Simulate ClientSession cleanup reacquiring the session monitor.
                    synchronized (this) {
                        workerFinished.set(true);
                    }
                }, "sixth-round-close-worker");
                worker.setDaemon(true);
                worker.start();
                try {
                    worker.join(2000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                if (worker.isAlive()) {
                    throw new RuntimeException(
                            "deadlock: JdbcConnection.close still holds the session monitor");
                }
            }
        };
        JdbcConnection wrapper = new JdbcConnection(fake, ci);
        wrapper.close();
        assertTrue("off-thread cleanup could not acquire session monitor", workerFinished.get());
        assertTrue(wrapper.isClosed());
    }

    @Test
    public void preparedStatementReplacesOldResultSet() throws Exception {
        PreparedStatement ps = conn.prepareStatement("SELECT ?");
        try {
            ps.setInt(1, 1);
            ResultSet r1 = ps.executeQuery();
            assertNotNull(r1);
            assertFalse(r1.isClosed());
            ResultSet r2 = ps.executeQuery();
            assertNotNull(r2);
            assertTrue("old result set must be closed when a new query is executed", r1.isClosed());
            assertFalse(r2.isClosed());
            r2.close();
        } finally {
            ps.close();
        }
    }

    @Test
    public void snapshotFailureFallsBackWhenSchedulerTaskDidNotRun() throws Exception {
        JdbcConnection jdbc = (JdbcConnection) conn;
        Session real = jdbc.getSession();
        AtomicBoolean dropTasks = new AtomicBoolean(false);
        DelegatedSession wrapper = new DelegatedSession(real) {
            @Override
            public <T> void execute(boolean async, AsyncCallback<T> ac, AsyncTask task) {
                if (dropTasks.get()) {
                    // Simulate execute() completing without ever running the task.
                    ac.setAsyncResult(new AsyncResult<T>((T) null));
                } else {
                    super.execute(async, ac, task);
                }
            }
        };
        jdbc.setSession(wrapper);
        PreparedStatement ps = null;
        try {
            ps = conn.prepareStatement("SELECT ?");
            ps.setInt(1, 1);
            ResultSet old = ps.executeQuery();
            assertNotNull(old);
            assertFalse(old.isClosed());

            ps.clearParameters();
            dropTasks.set(true);
            try {
                ps.executeQuery();
                fail("expected snapshot failure for unset parameter");
            } catch (SQLException expected) {
                // expected
            }
            assertTrue(
                    "old result set must be closed by local fallback when the task never ran",
                    old.isClosed());
        } finally {
            dropTasks.set(false);
            if (ps != null)
                ps.close();
            jdbc.setSession(real);
        }
    }
}
