/*
 * Eighth-round audit regression test: JDBC result-set tracking, bounded prepared
 * statement close, and stale/closed session rejection for close tasks.
 */
package com.lealone.client;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.client.jdbc.JdbcPreparedStatement;
import com.lealone.client.session.AutoReconnectSession;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.async.AsyncTask;
import com.lealone.db.session.DelegatedSession;
import com.lealone.db.session.Session;
import com.lealone.test.sql.SqlAssertTestBase;

public class EighthRoundClientNetJdbcLifecycleTest extends SqlAssertTestBase {

    @Test(timeout = 10000)
    public void executeQueryStringTracksResultSetAndClosesOld() throws Exception {
        Statement st = conn.createStatement();
        try {
            ResultSet r1 = st.executeQuery("SELECT 1 AS X");
            assertSame("executeQuery(String) must publish its result set", r1,
                    st.getResultSet());
            ResultSet r2 = st.executeQuery("SELECT 2 AS X");
            assertSame(r2, st.getResultSet());
            assertTrue("previous result set must be closed by the next executeQuery",
                    r1.isClosed());
            assertFalse(r2.isClosed());

            try {
                st.executeQuery("SELECT * FROM NO_SUCH_TABLE_EIGHTH_ROUND");
                fail("expected query failure");
            } catch (SQLException expected) {
            }
            assertTrue("old result set must be closed even if next query fails", r2.isClosed());
            assertNull("failed query must not leave a stale result set",
                    st.getResultSet());

            ResultSet r3 = st.executeQuery("SELECT 3 AS X");
            assertSame(r3, st.getResultSet());
            st.close();
            assertTrue("Statement.close() must close the tracked result set", r3.isClosed());
            assertTrue(st.isClosed());
        } finally {
            if (!st.isClosed())
                st.close();
        }
    }

    @Test(timeout = 10000)
    public void preparedStatementCloseRejectsStaleSessionAndFallsBackLocally() throws Exception {
        JdbcConnection jdbc = (JdbcConnection) conn;
        Session real = jdbc.getSession();
        PreparedStatement ps = conn.prepareStatement("SELECT ?");
        ResultSet old = null;
        try {
            ps.setInt(1, 5);
            old = ps.executeQuery();
            assertFalse(old.isClosed());

            // The connection switches to a different current session; the prepared
            // statement's captured session is now stale.
            jdbc.setSession(new DelegatedSession(real));
            long start = System.nanoTime();
            ps.close();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue("stale close task must be rejected quickly, elapsed=" + elapsedMs,
                    elapsedMs < 2000);
            assertTrue("statement must be closed locally", ps.isClosed());
            assertTrue("old result set must be closed by local fallback", old.isClosed());
        } finally {
            jdbc.setSession(real);
            if (!ps.isClosed())
                ps.close();
        }
    }

    @Test(timeout = 10000)
    public void autoReconnectSessionWithClosedUnderlyingRejectsCloseTask() throws Exception {
        JdbcConnection jdbc = (JdbcConnection) conn;
        Session real = jdbc.getSession();
        ConnectionInfo ci = real.getConnectionInfo();
        Constructor<AutoReconnectSession> ctor = AutoReconnectSession.class
                .getDeclaredConstructor(ConnectionInfo.class, Session.class);
        ctor.setAccessible(true);
        AutoReconnectSession auto = ctor.newInstance(ci, real);
        jdbc.setSession(auto);
        PreparedStatement ps = null;
        ResultSet old = null;
        try {
            ps = conn.prepareStatement("SELECT ?");
            ps.setInt(1, 6);
            old = ps.executeQuery();
            assertFalse(old.isClosed());

            // AutoReconnectSession.isClosed() always returns false even though its
            // underlying session is gone.
            auto.setSession(new DelegatedSession(real) {
                @Override
                public boolean isClosed() {
                    return true;
                }
            });
            assertFalse(auto.isClosed());

            long start = System.nanoTime();
            ps.close();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue("closed underlying session must reject close task quickly, elapsed="
                    + elapsedMs, elapsedMs < 2000);
            assertTrue(ps.isClosed());
            assertTrue(old.isClosed());
        } finally {
            auto.setSession(real);
            jdbc.setSession(real);
            if (ps != null && !ps.isClosed())
                ps.close();
        }
    }

    @Test(timeout = 30000)
    public void connectionCloseBoundsCachedPreparedStatementWaitAndCleansUpLocally()
            throws Exception {
        JdbcConnection jdbc = (JdbcConnection) conn;
        Session real = jdbc.getSession();
        AtomicBoolean dropTasks = new AtomicBoolean(false);
        DelegatedSession droppingSession = new DelegatedSession(real) {
            @Override
            public <T> void execute(boolean async, AsyncCallback<T> ac, AsyncTask task) {
                if (dropTasks.get()) {
                    // Simulate a scheduler task that is accepted but never runs and
                    // never completes the callback.
                    return;
                }
                super.execute(async, ac, task);
            }
        };
        jdbc.setSession(droppingSession);
        int isolation = jdbc.getTransactionIsolation();
        assertTrue(isolation >= Connection.TRANSACTION_READ_UNCOMMITTED);
        Field getTILField = JdbcConnection.class.getDeclaredField("getTIL");
        getTILField.setAccessible(true);
        JdbcPreparedStatement cached = (JdbcPreparedStatement) getTILField.get(jdbc);
        assertNotNull("getTransactionIsolation should cache a prepared statement", cached);
        assertFalse(cached.isClosed());

        dropTasks.set(true);
        long start = System.nanoTime();
        Throwable failure = null;
        try {
            jdbc.close();
        } catch (Throwable t) {
            failure = t;
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue("connection close waited longer than bounded timeout: " + elapsedMs,
                elapsedMs < 13_000);
        assertNotNull("bounded close timeout should be reported", failure);
        assertTrue("connection must be closed after bounded fallback", jdbc.isClosed());
        assertTrue("cached prepared statement must be locally closed after timeout",
                cached.isClosed());
    }
}
