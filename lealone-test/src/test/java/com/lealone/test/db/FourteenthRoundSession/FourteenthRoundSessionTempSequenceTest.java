/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db.FourteenthRoundSession;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.ConnectionSetting;
import com.lealone.db.schema.Sequence;
import com.lealone.db.session.ServerSession;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Round-14 Phase A temporary hidden sequence regressions:
 * (1) Sequence.copy() preserves the temporary flag;
 * (2) ALTER TABLE ... ALTER COLUMN RESTART on a LOCAL TEMPORARY table with
 * AUTO_INCREMENT/IDENTITY hidden sequence modifies the live temporary sequence
 * in place instead of writing schema TDO/meta rows or creating a
 * liveReplacement, and rolls back its snapshot when the transaction rolls back;
 * (3) no hidden sequence leaks into INFORMATION_SCHEMA.SEQUENCES/schema TDO.
 */
public class FourteenthRoundSessionTempSequenceTest extends SqlAssertTestBase {

    public FourteenthRoundSessionTempSequenceTest() {
        addConnectionParameter(ConnectionSetting.IS_SHARED, "false");
    }

    private static ServerSession session(Connection c) {
        return (ServerSession) ((JdbcConnection) c).getSession();
    }

    private long queryLong(Statement st, String sql) throws Exception {
        try (ResultSet rs = st.executeQuery(sql)) {
            assertTrue("no row for " + sql, rs.next());
            return rs.getLong(1);
        }
    }

    private int hiddenSequenceCount() {
        return ((Number) queryObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SEQUENCES "
                + "WHERE SEQUENCE_NAME LIKE 'SYSTEM_SEQUENCE_%'")).intValue();
    }

    @Test(timeout = 60000)
    public void temporarySequenceCopyPreservesTemporaryFlag() {
        ServerSession sess = session(conn);
        Sequence seq = new Sequence(sess.getDatabase().findSchema(null, "PUBLIC"), 765432,
                "R14_TEMP_COPY_SEQ", 1L, 1L);
        seq.setTemporary(true);
        assertTrue(seq.isTemporary());
        Sequence copy = seq.copy();
        assertTrue("Sequence.copy() must preserve temporary flag", copy.isTemporary());
        assertTrue("session-aware copy must preserve temporary flag",
                seq.copy(sess).isTemporary());
        assertFalse("normal sequence copy stays non-temporary",
                new Sequence(sess.getDatabase().findSchema(null, "PUBLIC"), 765433,
                        "R14_NORMAL_COPY_SEQ", 1L, 1L).copy().isTemporary());
    }

    @Test(timeout = 60000)
    public void temporaryAutoIncrementAlterRestartModifiesInPlaceWithoutSchemaPollution()
            throws Exception {
        String t = "R14_TMP_SEQ_AUTO";
        try {
            stmt.executeUpdate("DROP TABLE IF EXISTS " + t);
        } catch (Throwable ignore) {
        }
        int hiddenBefore = hiddenSequenceCount();
        try {
            assertUpdateCount(0,
                    "CREATE LOCAL TEMPORARY TABLE " + t + "(id INT AUTO_INCREMENT PRIMARY KEY, v INT)");
            assertUpdateCount(1, "INSERT INTO " + t + "(v) VALUES(10)");
            assertUpdateCount(1, "INSERT INTO " + t + "(v) VALUES(20)");
            assertQueryEquals(2, "SELECT MAX(id) FROM " + t);

            // ALTER TABLE ... RESTART uses AlterSequence on the hidden temp sequence; it
            // must succeed and modify the same in-memory Sequence object in place.
            assertUpdateCount(0, "ALTER TABLE " + t + " ALTER COLUMN id RESTART WITH 10");
            assertUpdateCount(1, "INSERT INTO " + t + "(v) VALUES(30)");
            assertQueryEquals(10, "SELECT MAX(id) FROM " + t);
            assertUpdateCount(1, "INSERT INTO " + t + "(v) VALUES(40)");
            assertQueryEquals(11, "SELECT MAX(id) FROM " + t);
            assertEquals("temporary ALTER must not create schema TDO/meta sequence", hiddenBefore,
                    hiddenSequenceCount());
        } finally {
            try {
                stmt.executeUpdate("DROP TABLE IF EXISTS " + t);
            } catch (Throwable ignore) {
            }
        }
        assertEquals("temp table drop must not leave hidden sequences", hiddenBefore,
                hiddenSequenceCount());
    }

    @Test(timeout = 60000)
    public void temporaryIdentityAlterRestartRollbackRestoresSnapshot() throws Exception {
        String t = "R14_TMP_SEQ_IDENT";
        try {
            stmt.executeUpdate("DROP TABLE IF EXISTS " + t);
        } catch (Throwable ignore) {
        }
        int hiddenBefore = hiddenSequenceCount();
        try {
            assertUpdateCount(0, "CREATE LOCAL TEMPORARY TABLE " + t
                    + "(id BIGINT GENERATED ALWAYS AS IDENTITY, v INT)");
            assertUpdateCount(1, "INSERT INTO " + t + "(v) VALUES(1)");
            assertUpdateCount(1, "INSERT INTO " + t + "(v) VALUES(2)");
            assertQueryEquals(2, "SELECT MAX(id) FROM " + t);

            conn.setAutoCommit(false);
            try {
                stmt.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN id RESTART WITH 100");
                assertUpdateCount(1, "INSERT INTO " + t + "(v) VALUES(3)");
                assertQueryEquals(100, "SELECT MAX(id) FROM " + t);
                conn.rollback();
            } finally {
                conn.setAutoCommit(true);
            }

            // 回滚后临时序列恢复到ALTER前的快照(next=3)，不能留在100
            assertUpdateCount(1, "INSERT INTO " + t + "(v) VALUES(4)");
            assertQueryEquals(3, "SELECT MAX(id) FROM " + t);
            assertEquals("temporary identity ALTER must not pollute schema TDO", hiddenBefore,
                    hiddenSequenceCount());
        } finally {
            try {
                if (!conn.getAutoCommit())
                    conn.rollback();
            } catch (Throwable ignore) {
            }
            try {
                conn.setAutoCommit(true);
            } catch (Throwable ignore) {
            }
            try {
                stmt.executeUpdate("DROP TABLE IF EXISTS " + t);
            } catch (Throwable ignore) {
            }
        }
        assertEquals(hiddenBefore, hiddenSequenceCount());
    }
}
