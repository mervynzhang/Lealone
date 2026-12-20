/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.common.exceptions.DbException;
import com.lealone.db.ConnectionSetting;
import com.lealone.db.Database;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.schema.Schema;
import com.lealone.db.schema.Sequence;
import com.lealone.db.session.ServerSession;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Round-12 Phase A dropped sequence resurrection regressions:
 * (1) SQL repro: within one transaction NEXTVAL through a prepared statement,
 * DROP SEQUENCE, then EXECUTE again must fail with SEQUENCE_NOT_FOUND instead
 * of returning the next value and resurrecting the sequence at COMMIT;
 * (2) direct stale Sequence references (getNext/tryLock/modify/flush/
 * getCurrentValue) must not issue values or write the dropped object back to
 * the schema;
 * (3) rolling back an uncommitted DROP SEQUENCE must still leave the sequence
 * usable.
 */
public class TwelfthRoundSessionSequenceDropTest extends SqlAssertTestBase {

    public TwelfthRoundSessionSequenceDropTest() {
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

    private void resetBaseTransaction() {
        try {
            executeUpdate("ROLLBACK");
        } catch (Throwable ignore) {
        }
        try {
            executeUpdate("SET AUTOCOMMIT TRUE");
        } catch (Throwable ignore) {
        }
    }

    private static long queryLong(Statement st, String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            assertTrue("no row for: " + sql, rs.next());
            return rs.getLong(1);
        }
    }

    private static void assertSequenceNotFound(Runnable action) {
        try {
            action.run();
            fail("stale reference to a dropped sequence must fail");
        } catch (DbException e) {
            assertEquals(ErrorCode.SEQUENCE_NOT_FOUND_1, e.getErrorCode());
        }
    }

    private static long sequenceCount(Statement st, String seq) throws SQLException {
        return queryLong(st,
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SEQUENCES WHERE SEQUENCE_NAME='"
                        + seq.toUpperCase() + "'");
    }

    @Test(timeout = 60000)
    public void preparedNextValueAfterDropSequenceCannotResurrect() throws Exception {
        String seq = "R12_SEQ_DROP";
        resetBaseTransaction();
        executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
        Connection c1 = null;
        try {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("CREATE SEQUENCE " + seq
                    + " START WITH 1 INCREMENT BY 1 CACHE 1 TRANSACTIONAL");
            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            s1.executeUpdate("PREPARE r12_seq_p AS SELECT NEXT VALUE FOR " + seq);
            try (ResultSet rs = s1.executeQuery("EXECUTE r12_seq_p")) {
                assertTrue(rs.next());
                assertEquals(1L, rs.getLong(1));
            }
            s1.executeUpdate("DROP SEQUENCE " + seq);
            try {
                s1.executeQuery("EXECUTE r12_seq_p");
                fail("EXECUTE of prepared NEXT VALUE FOR after DROP SEQUENCE must fail");
            } catch (SQLException e) {
                assertEquals(ErrorCode.SEQUENCE_NOT_FOUND_1, e.getErrorCode());
            }
            s1.executeUpdate("COMMIT");
            c1.setAutoCommit(true);
            assertEquals("dropped sequence must stay dropped after COMMIT", 0L,
                    sequenceCount(s1, seq));
            try {
                s1.executeQuery("SELECT NEXT VALUE FOR " + seq);
                fail("NEXT VALUE FOR on dropped sequence must fail");
            } catch (SQLException e) {
                assertEquals(ErrorCode.SEQUENCE_NOT_FOUND_1, e.getErrorCode());
            }
        } finally {
            closeQuietly(c1);
            resetBaseTransaction();
            executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
        }
    }

    @Test(timeout = 60000)
    public void staleSequenceReferenceCannotIssueOrResurrectAfterDrop() throws Exception {
        String seq = "R12_SEQ_OLDREF";
        resetBaseTransaction();
        executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
        Connection c1 = null;
        try {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("CREATE SEQUENCE " + seq
                    + " START WITH 1 INCREMENT BY 1 CACHE 1 TRANSACTIONAL");
            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            ServerSession sess = session(c1);
            Database db = sess.getDatabase();
            Schema schema = db.findSchema(null, "PUBLIC");
            assertNotNull(schema);
            Sequence old = schema.findSequence(sess, seq.toUpperCase());
            assertNotNull(old);
            assertEquals(1L, old.getNext(sess));

            s1.executeUpdate("DROP SEQUENCE " + seq);
            assertSequenceNotFound(() -> old.getNext(sess));
            assertSequenceNotFound(() -> old.tryLock(sess));
            assertSequenceNotFound(() -> old.modify(sess, 10L, null, null, null, true, false));
            assertSequenceNotFound(() -> old.flush(sess, 10L, false));
            assertSequenceNotFound(() -> old.getCurrentValue(sess));

            s1.executeUpdate("COMMIT");
            c1.setAutoCommit(true);
            assertEquals("stale references must not resurrect the sequence", 0L,
                    sequenceCount(s1, seq));
            assertNull("schema must not contain the dropped sequence",
                    schema.findSequence(session(c1), seq.toUpperCase()));
        } finally {
            closeQuietly(c1);
            resetBaseTransaction();
            executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
        }
    }

    @Test(timeout = 60000)
    public void rollbackOfDropSequenceKeepsSequenceUsable() throws Exception {
        String seq = "R12_SEQ_DROP_RB";
        resetBaseTransaction();
        executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
        Connection c1 = null;
        try {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("CREATE SEQUENCE " + seq
                    + " START WITH 1 INCREMENT BY 1 CACHE 1 TRANSACTIONAL");
            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            ServerSession sess = session(c1);
            Schema schema = sess.getDatabase().findSchema(null, "PUBLIC");
            Sequence old = schema.findSequence(sess, seq.toUpperCase());
            assertNotNull(old);
            assertEquals(1L, old.getNext(sess));
            s1.executeUpdate("DROP SEQUENCE " + seq);
            assertSequenceNotFound(() -> old.getNext(sess));
            s1.executeUpdate("ROLLBACK");
            assertTrue(sess.peekTransaction() == null);
            c1.setAutoCommit(true);
            assertEquals("rolled-back DROP SEQUENCE must leave the sequence present", 1L,
                    sequenceCount(s1, seq));
            long next = queryLong(s1, "SELECT NEXT VALUE FOR " + seq);
            assertTrue("sequence must still issue values after rollback", next >= 1L);
        } finally {
            closeQuietly(c1);
            resetBaseTransaction();
            executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
        }
    }
}
