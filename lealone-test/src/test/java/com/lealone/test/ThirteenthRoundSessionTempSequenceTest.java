/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test;

import java.sql.Connection;
import java.sql.ResultSet;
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
 * Round-13 Phase A temporary hidden sequence regressions:
 * (1) temporary table AUTO_INCREMENT/IDENTITY/SERIAL hidden sequences are not
 * stored in the schema TDO; resolveLiveSequence must accept them without
 * failing with SEQUENCE_NOT_FOUND, including GLOBAL TEMPORARY tables and
 * ALTER TABLE ADD COLUMN IDENTITY;
 * (2) invalid/dropped old sequence references (including name == null and
 * session == null calls) must fail with SEQUENCE_NOT_FOUND and never resurrect.
 */
public class ThirteenthRoundSessionTempSequenceTest extends SqlAssertTestBase {

    public ThirteenthRoundSessionTempSequenceTest() {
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

    private static void assertSequenceNotFound(Runnable action) {
        try {
            action.run();
            fail("stale invalid sequence reference must fail with SEQUENCE_NOT_FOUND");
        } catch (DbException e) {
            assertEquals(ErrorCode.SEQUENCE_NOT_FOUND_1, e.getErrorCode());
        }
    }

    @Test(timeout = 60000)
    public void temporaryTableAutoIncrementHiddenSequenceWorks() throws Exception {
        String t = "R13_TMP_AUTO_INC";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE LOCAL TEMPORARY TABLE " + t
                    + "(id INT AUTO_INCREMENT PRIMARY KEY, v INT)");
            executeUpdate("INSERT INTO " + t + "(v) VALUES(10)");
            executeUpdate("INSERT INTO " + t + "(v) VALUES(20)");
            try (ResultSet rs = stmt.executeQuery("SELECT id, v FROM " + t + " ORDER BY id")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
                assertEquals(10, rs.getInt(2));
                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1));
                assertEquals(20, rs.getInt(2));
                assertFalse(rs.next());
            }
        } finally {
            try {
                executeUpdate("DROP TABLE IF EXISTS " + t);
            } catch (Throwable ignore) {
            }
        }
    }

    @Test(timeout = 60000)
    public void temporaryTableIdentityAndSerialHiddenSequencesWork() throws Exception {
        String tId = "R13_TMP_IDENTITY";
        String tSerial = "R13_TMP_SERIAL";
        executeUpdate("DROP TABLE IF EXISTS " + tId);
        executeUpdate("DROP TABLE IF EXISTS " + tSerial);
        try {
            executeUpdate("CREATE LOCAL TEMPORARY TABLE " + tId + "(id IDENTITY, v INT)");
            executeUpdate("INSERT INTO " + tId + "(v) VALUES(1)");
            executeUpdate("INSERT INTO " + tId + "(v) VALUES(2)");
            try (ResultSet rs = stmt.executeQuery("SELECT id FROM " + tId + " ORDER BY id")) {
                assertTrue(rs.next());
                assertEquals(1L, rs.getLong(1));
                assertTrue(rs.next());
                assertEquals(2L, rs.getLong(1));
            }
            // Also cover GENERATED ALWAYS AS IDENTITY form.
            String tGen = "R13_TMP_GEN_IDENTITY";
            executeUpdate("DROP TABLE IF EXISTS " + tGen);
            executeUpdate("CREATE LOCAL TEMPORARY TABLE " + tGen
                    + "(id BIGINT GENERATED ALWAYS AS IDENTITY, v INT)");
            executeUpdate("INSERT INTO " + tGen + "(v) VALUES(5)");
            assertEquals(1L,
                    ((Number) queryObject("SELECT id FROM " + tGen)).longValue());
            executeUpdate("DROP TABLE IF EXISTS " + tGen);

            executeUpdate("CREATE LOCAL TEMPORARY TABLE " + tSerial + "(id SERIAL, v INT)");
            executeUpdate("INSERT INTO " + tSerial + "(v) VALUES(7)");
            executeUpdate("INSERT INTO " + tSerial + "(v) VALUES(8)");
            try (ResultSet rs = stmt.executeQuery("SELECT id FROM " + tSerial + " ORDER BY id")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1));
            }
        } finally {
            try {
                executeUpdate("DROP TABLE IF EXISTS " + tId);
            } catch (Throwable ignore) {
            }
            try {
                executeUpdate("DROP TABLE IF EXISTS " + tSerial);
            } catch (Throwable ignore) {
            }
        }
    }

    @Test(timeout = 60000)
    public void globalTemporaryAndAlterAddIdentityHiddenSequencesWork() throws Exception {
        String g = "R13_GTT_AUTO_INC";
        String t = "R13_ADD_IDENTITY";
        executeUpdate("DROP TABLE IF EXISTS " + g);
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE GLOBAL TEMPORARY TABLE " + g
                    + "(id INT AUTO_INCREMENT PRIMARY KEY, v INT)");
            executeUpdate("INSERT INTO " + g + "(v) VALUES(11)");
            executeUpdate("INSERT INTO " + g + "(v) VALUES(12)");
            try (ResultSet rs = stmt.executeQuery("SELECT id FROM " + g + " ORDER BY id")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1));
            }

            executeUpdate("CREATE TABLE " + t + "(id INT, v INT)");
            executeUpdate("INSERT INTO " + t + " VALUES(100, 1)");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN id2 INT IDENTITY");
            executeUpdate("INSERT INTO " + t + "(id, v) VALUES(101, 2)");
            try (ResultSet rs = stmt
                    .executeQuery("SELECT id, id2 FROM " + t + " ORDER BY id")) {
                assertTrue(rs.next());
                assertEquals(100, rs.getInt(1));
                assertEquals(1L, rs.getLong(2));
                assertTrue(rs.next());
                assertEquals(101, rs.getInt(1));
                assertEquals(2L, rs.getLong(2));
            }
        } finally {
            try {
                executeUpdate("ROLLBACK");
            } catch (Throwable ignore) {
            }
            try {
                executeUpdate("DROP TABLE IF EXISTS " + g);
            } catch (Throwable ignore) {
            }
            try {
                executeUpdate("DROP TABLE IF EXISTS " + t);
            } catch (Throwable ignore) {
            }
        }
    }

    @Test(timeout = 60000)
    public void invalidOldSequenceReferencesFailWithSequenceNotFound() throws Exception {
        String seq = "R13_SEQ_INVALID_REF";
        String liveSeqName = "R13_SEQ_LIVE_REF";
        executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
        executeUpdate("DROP SEQUENCE IF EXISTS " + liveSeqName);
        Connection c1 = null;
        try {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("CREATE SEQUENCE " + seq
                    + " START WITH 1 INCREMENT BY 1 CACHE 1 TRANSACTIONAL");
            executeUpdate("CREATE SEQUENCE " + liveSeqName
                    + " START WITH 1 INCREMENT BY 1 CACHE 1 TRANSACTIONAL");
            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            ServerSession sess = session(c1);
            Database db = sess.getDatabase();
            Schema schema = db.findSchema(null, "PUBLIC");
            assertNotNull(schema);
            Sequence old = schema.findSequence(sess, seq.toUpperCase());
            Sequence live = schema.findSequence(sess, liveSeqName.toUpperCase());
            assertNotNull(old);
            assertNotNull(live);
            // session == null on a valid non-temporary sequence must still validate alias.
            assertSame(live, live.resolveLiveSequence(null));
            assertEquals(1L, live.getIncrement(null));

            s1.executeUpdate("DROP SEQUENCE " + seq);
            s1.executeUpdate("COMMIT");
            c1.setAutoCommit(true);
            assertTrue("dropped old reference must be invalid", old.isInvalid());
            assertNull("invalidated sequence name is cleared by invalidate", old.getName());
            assertSequenceNotFound(() -> old.resolveLiveSequence(sess));
            assertSequenceNotFound(() -> old.resolveLiveSequence(null));
            assertSequenceNotFound(() -> old.getIncrement(sess));
            assertSequenceNotFound(() -> old.getIncrement(null));
            assertSequenceNotFound(() -> old.getNext(null));
            assertSequenceNotFound(() -> old.getCurrentValue(null));
            assertSequenceNotFound(() -> old.getCreateSQL(null));
            assertNull(schema.findSequence(sess, seq.toUpperCase()));
        } finally {
            closeQuietly(c1);
            try {
                executeUpdate("ROLLBACK");
            } catch (Throwable ignore) {
            }
            try {
                executeUpdate("SET AUTOCOMMIT TRUE");
            } catch (Throwable ignore) {
            }
            executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
            executeUpdate("DROP SEQUENCE IF EXISTS " + liveSeqName);
        }
    }

}
