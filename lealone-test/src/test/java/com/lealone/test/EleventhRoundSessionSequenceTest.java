/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.ConnectionSetting;
import com.lealone.db.Database;
import com.lealone.db.schema.Schema;
import com.lealone.db.schema.Sequence;
import com.lealone.db.session.ServerSession;
import com.lealone.test.sql.SqlAssertTestBase;
import com.lealone.transaction.Transaction;

/**
 * Round-11 Phase A Sequence regressions:
 * (1) an old Sequence reference inside the same transaction sees an
 * uncommitted ALTER SEQUENCE through session-aware getters/setters/copy/
 * getCreateSQL, while no-argument getters stay on the latest committed alias
 * (never exposing uncommitted DDL to other transactions) and rollback discards
 * the uncommitted state;
 * (2) publishLiveReplacement defensively refuses to append into an existing
 * cycle or to create a new cycle, and still appends normal live chains.
 */
public class EleventhRoundSessionSequenceTest extends SqlAssertTestBase {

    public EleventhRoundSessionSequenceTest() {
        addConnectionParameter(ConnectionSetting.IS_SHARED, "false");
    }

    private static ServerSession session(Connection c) {
        return (ServerSession) ((JdbcConnection) c).getSession();
    }

    private ServerSession session() {
        return session(conn);
    }

    private static Schema publicSchema(ServerSession s) {
        Database db = s.getDatabase();
        return db.findSchema(null, "PUBLIC");
    }

    private static Sequence findSequence(ServerSession s, String name) {
        return publicSchema(s).findSequence(s, name.toUpperCase());
    }

    // schema.findSequence may create an empty transaction on an idle autocommit
    // session; commit it when we caused it so later DDL doesn't reuse an old id.
    private Sequence liveSequence(String name) {
        ServerSession s = session();
        Transaction before = s.peekTransaction();
        Sequence seq = findSequence(s, name);
        if (s.isAutoCommit() && before == null && s.peekTransaction() != null) {
            s.commit();
        }
        return seq;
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

    private static long queryLong(Statement st, String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            assertTrue("no row for: " + sql, rs.next());
            return rs.getLong(1);
        }
    }

    private static long sessionIncrement(Sequence seq, ServerSession s) {
        Transaction before = s.peekTransaction();
        long value = seq.getIncrement(s);
        if (s.isAutoCommit() && before == null && s.peekTransaction() != null) {
            s.commit();
        }
        return value;
    }

    @Test(timeout = 60000)
    public void uncommittedAlterSequenceVisibleThroughSessionAwareOldReference()
            throws Exception {
        String seq = "R11_SEQ_UNC";
        resetBaseTransaction();
        executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
        Connection c1 = null;
        Connection c2 = null;
        try {
            executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1 CACHE 1");
            Sequence s0 = liveSequence(seq);
            assertNotNull(s0);
            assertEquals(1L, s0.getIncrement());

            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            ServerSession sess1 = session(c1);
            s1.executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 5 CACHE 10");

            // no-arg getters follow only the latest committed live alias
            assertEquals("no-arg committed getter must stay old before commit", 1L,
                    s0.getIncrement());
            assertEquals(1L, s0.getCacheSize());
            assertFalse(s0.getCycle());

            // session-aware getters/copy/createSQL see the uncommitted ALTER
            assertEquals("session-aware getter must see uncommitted ALTER", 5L,
                    s0.getIncrement(sess1));
            assertEquals(10L, s0.getCacheSize(sess1));
            assertEquals(1L, s0.getMinValue(sess1));
            long max = s0.getMaxValue(sess1);
            assertEquals(Long.MAX_VALUE, max);
            assertFalse(s0.getCycle(sess1));
            Sequence uncommitted = findSequence(sess1, seq);
            assertNotNull(uncommitted);
            assertEquals(uncommitted.isTransactional(), s0.isTransactional(sess1));
            assertEquals(uncommitted.getBelongsToTable(), s0.getBelongsToTable(sess1));
            String createSql = s0.getCreateSQL(sess1);
            assertNotNull(createSql);
            assertTrue("session-aware createSQL must contain new increment: " + createSql,
                    createSql.contains("INCREMENT BY 5"));
            assertTrue("session-aware createSQL must contain new cache: " + createSql,
                    createSql.contains("CACHE 10"));
            Sequence copy = s0.copy(sess1);
            assertNotNull(copy);
            assertEquals(5L, copy.getIncrement());
            assertEquals(10L, copy.getCacheSize());
            assertTrue(s0.getDropSQL(sess1).contains(seq));

            // session-aware setters route to the transaction-visible sequence
            s0.setCycle(sess1, true);
            assertTrue(s0.getCycle(sess1));
            assertTrue("visible live sequence must reflect session-aware setter",
                    findSequence(sess1, seq).getCycle());
            s0.setCacheSize(sess1, 12);
            assertEquals(12L, s0.getCacheSize(sess1));
            assertTrue(s0.getCreateSQL(sess1).contains("CACHE 12"));
            // no-arg old reference still describes committed configuration
            assertFalse(s0.getCycle());
            assertEquals(1L, s0.getCacheSize());

            // another connection must not observe the uncommitted ALTER
            c2 = getConnection();
            Statement s2 = c2.createStatement();
            assertEquals(1L, queryLong(s2,
                    "SELECT INCREMENT FROM INFORMATION_SCHEMA.SEQUENCES WHERE SEQUENCE_NAME='"
                            + seq + "'"));
            assertEquals(1L, queryLong(s2,
                    "SELECT CACHE FROM INFORMATION_SCHEMA.SEQUENCES WHERE SEQUENCE_NAME='" + seq
                            + "'"));

            c1.rollback();
            c1.setAutoCommit(true);
            assertEquals("rollback must discard uncommitted ALTER for old references", 1L,
                    sessionIncrement(s0, sess1));
            assertFalse(s0.getCycle(sess1));
            assertEquals(1L, s0.getIncrement());
            assertEquals(1L, s0.getCacheSize());
            assertSame("rolled-back ALTER must not publish a live redirect", s0,
                    s0.getLiveAlias());

            // committed ALTER publishes the replacement; old refs follow it
            executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 7 CACHE 6");
            assertEquals(7L, s0.getIncrement());
            assertEquals(6L, s0.getCacheSize());
            String committedSql = s0.getCreateSQL();
            assertTrue(committedSql.contains("INCREMENT BY 7"));
            assertTrue(committedSql.contains("CACHE 6"));
            assertEquals(7L, s0.copy().getIncrement());
            assertNotSame(s0, s0.getLiveAlias());
            assertEquals(7L, sessionIncrement(s0, sess1));
            assertEquals(7L, queryLong(s2,
                    "SELECT INCREMENT FROM INFORMATION_SCHEMA.SEQUENCES WHERE SEQUENCE_NAME='"
                            + seq + "'"));
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            resetBaseTransaction();
            executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
        }
    }

    @Test(timeout = 30000)
    public void publishLiveReplacementDefendsAgainstCycles() throws Exception {
        Schema schema = publicSchema(session());
        Sequence a = new Sequence(schema, -1001, "R11_FAKE_A", 1L, 1L);
        Sequence b = new Sequence(schema, -1002, "R11_FAKE_B", 1L, 1L);
        Sequence c = new Sequence(schema, -1003, "R11_FAKE_C", 1L, 1L);
        Sequence d = new Sequence(schema, -1004, "R11_FAKE_D", 1L, 1L);
        Sequence e = new Sequence(schema, -1005, "R11_FAKE_E", 1L, 1L);
        Field linkField = Sequence.class.getDeclaredField("liveReplacement");
        linkField.setAccessible(true);
        Method publish = Sequence.class.getDeclaredMethod("publishLiveReplacement",
                Sequence.class, Sequence.class);
        publish.setAccessible(true);

        // normal chain append: a -> b -> c -> d
        linkField.set(a, b);
        publish.invoke(null, a, c);
        assertSame(c, linkField.get(b));
        assertNull(linkField.get(c));
        publish.invoke(null, a, d);
        assertSame(d, linkField.get(c));
        assertSame(d, a.getLiveAlias());
        assertSame(d, b.getLiveAlias());
        assertSame(d, c.getLiveAlias());

        // existing cycle a2 <-> b2: must terminate and not append c2
        Sequence a2 = new Sequence(schema, -1011, "R11_FAKE_A2", 1L, 1L);
        Sequence b2 = new Sequence(schema, -1012, "R11_FAKE_B2", 1L, 1L);
        Sequence c2 = new Sequence(schema, -1013, "R11_FAKE_C2", 1L, 1L);
        linkField.set(a2, b2);
        linkField.set(b2, a2);
        assertSame("getLiveAlias must survive a cycle", a2, a2.getLiveAlias());
        publish.invoke(null, a2, c2);
        assertSame(b2, linkField.get(a2));
        assertSame(a2, linkField.get(b2));
        assertNull("must not attach into a cyclic chain", linkField.get(c2));

        // newSequence already leads to oldSequence: must not create a cycle
        Sequence a3 = new Sequence(schema, -1021, "R11_FAKE_A3", 1L, 1L);
        Sequence b3 = new Sequence(schema, -1022, "R11_FAKE_B3", 1L, 1L);
        linkField.set(b3, a3);
        publish.invoke(null, a3, b3);
        assertNull("publishing must not create a cycle", linkField.get(a3));

        // publishing the same object is a no-op
        publish.invoke(null, e, e);
        assertNull(linkField.get(e));
    }
}
