/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db.FourteenthRoundSession;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedList;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.ConnectionSetting;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.lock.Lockable;
import com.lealone.db.session.InternalSession;
import com.lealone.db.session.ServerSession;
import com.lealone.test.sql.SqlAssertTestBase;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.aote.AOTransaction;
import com.lealone.transaction.aote.lock.RowLock;

/**
 * Round-14 Phase A regression: endTransaction cleanup failure after the
 * COMMITTED point must not compensate published hash index state. The
 * transaction stays committed, the primary row and hash index both keep the
 * committed row, and duplicate keys still conflict.
 */
public class FourteenthRoundSessionHashCommitCleanupTest extends SqlAssertTestBase {

    public FourteenthRoundSessionHashCommitCleanupTest() {
        addConnectionParameter(ConnectionSetting.IS_SHARED, "false");
    }

    private static ServerSession session(Connection c) {
        return (ServerSession) ((JdbcConnection) c).getSession();
    }

    private static void closeQuietly(Connection c) {
        if (c != null) {
            try {
                if (!c.getAutoCommit())
                    c.rollback();
            } catch (Throwable ignore) {
            }
            try {
                c.close();
            } catch (Throwable ignore) {
            }
        }
    }

    private static boolean messageContains(Throwable t, String expected) {
        Throwable current = t;
        while (current != null) {
            if (current.getMessage() != null && current.getMessage().contains(expected))
                return true;
            Throwable next = current.getCause();
            if (next == current)
                break;
            current = next;
        }
        return false;
    }

    private static long queryLong(Statement st, String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            assertTrue("no row for " + sql, rs.next());
            return rs.getLong(1);
        }
    }

    private static final class FailingUnlockRowLock extends RowLock {
        FailingUnlockRowLock() {
            super((Lockable) null);
        }

        @Override
        public void unlock(InternalSession oldSession, boolean succeeded,
                InternalSession newSession) {
            throw new RuntimeException("r14 injected hash endTransaction unlock failure");
        }
    }

    @SuppressWarnings("unchecked")
    private static void addFailingUnlockLock(Transaction tx) throws Exception {
        Field f = AOTransaction.class.getDeclaredField("locks");
        f.setAccessible(true);
        LinkedList<RowLock> locks = (LinkedList<RowLock>) f.get(tx);
        if (locks == null) {
            locks = new LinkedList<>();
            f.set(tx, locks);
        }
        locks.add(new FailingUnlockRowLock());
    }

    @Test(timeout = 60000)
    public void endTransactionFailureKeepsCommittedHashIndexAndPrimaryRow()
            throws Exception {
        String t = "R14_HASH_END_CLEANUP";
        try {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        } catch (Throwable ignore) {
        }
        Connection c1 = null;
        Connection c2 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,10)");

            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            s1.executeUpdate("INSERT INTO " + t + " VALUES(2,20)");
            ServerSession sess = session(c1);
            Transaction tx = sess.peekTransaction();
            assertNotNull(tx);
            addFailingUnlockLock(tx);

            Throwable failure = null;
            try {
                s1.executeUpdate("COMMIT");
            } catch (Throwable e) {
                failure = e;
            }
            assertNotNull("endTransaction failure must be reported on COMMIT", failure);
            assertTrue("unexpected error: " + failure,
                    messageContains(failure, "r14 injected hash endTransaction unlock failure"));
            assertTrue("transaction remains committed/closed",
                    tx.isClosed() && ((AOTransaction) tx).isCommitted());
            assertEquals(1, tx.getStatus(-1));
            assertNull("session transaction must be cleaned after commit failure response",
                    sess.peekTransaction());

            c2 = getConnection();
            Statement s2 = c2.createStatement();
            assertEquals("committed row must remain visible in primary table", 1L,
                    queryLong(s2, "SELECT COUNT(*) FROM " + t + " WHERE id=2 AND a=20"));
            assertEquals("committed hash index entry must remain searchable", 2L,
                    queryLong(s2, "SELECT id FROM " + t + " WHERE a=20"));
            try {
                s2.executeUpdate("INSERT INTO " + t + " VALUES(3,20)");
                fail("committed unique hash key 20 must still conflict");
            } catch (SQLException e) {
                assertEquals(ErrorCode.DUPLICATE_KEY_1, e.getErrorCode());
            }
            // session remains usable after the post-commit cleanup error
            assertEquals(1L, queryLong(s1, "SELECT 1"));
            s1.executeUpdate("INSERT INTO " + t + " VALUES(4,40)");
            s1.executeUpdate("COMMIT");
            assertEquals(1L, queryLong(s2, "SELECT COUNT(*) FROM " + t + " WHERE id=4"));
            c1.setAutoCommit(true);
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            try {
                executeUpdate("SET AUTOCOMMIT TRUE");
                executeUpdate("DROP TABLE IF EXISTS " + t);
            } catch (Throwable ignore) {
            }
        }
    }
}
