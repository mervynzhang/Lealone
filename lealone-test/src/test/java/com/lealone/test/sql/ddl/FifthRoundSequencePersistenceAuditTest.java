/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.schema.Schema;
import com.lealone.db.schema.Sequence;
import com.lealone.db.session.ServerSession;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Fifth-round audit: sequence persistence after shrink/expand or increment
 * change must keep START/MIN/MAX explicitly and consistently, and a changed
 * increment after exhaustion must advance from the real frontier using the new
 * increment instead of reviving already-returned values.
 */
public class FifthRoundSequencePersistenceAuditTest extends SqlAssertTestBase {

    private void drop(String name) {
        executeUpdate("DROP SEQUENCE IF EXISTS " + name);
    }

    private Sequence sequence(String name) {
        ServerSession s = (ServerSession) ((JdbcConnection) conn).getSession();
        Schema schema = s.getDatabase().findSchema(null, "PUBLIC");
        return schema.findSequence(s, name.toUpperCase());
    }

    private void assertExplicitBounds(String seqName, long min, long max) {
        String sql = sequence(seqName).getCreateSQL();
        assertTrue("MINVALUE must be explicit in: " + sql, sql.contains(" MINVALUE " + min + " "));
        assertTrue("MAXVALUE must be explicit in: " + sql, sql.contains(" MAXVALUE " + max + " "));
    }

    @Test
    public void incrementChangeAfterAscendingExhaustionUsesNewIncrement() {
        String seq = "fr5_p_inc1";
        drop(seq);
        try {
            executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 2 "
                    + "MINVALUE 1 MAXVALUE 10");
            long[] expected = { 1, 3, 5, 7, 9 };
            for (long e : expected) {
                assertQueryEquals(e, "SELECT NEXTVAL('" + seq + "')");
            }
            assertSqlFails("SELECT NEXTVAL('" + seq + "')", ErrorCode.SEQUENCE_EXHAUSTED);

            // 9 is the real frontier; with the new increment 1 the value 10 was never issued.
            executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 1");
            assertExplicitBounds(seq, 1, 10);
            assertQueryEquals(10L, "SELECT NEXTVAL('" + seq + "')");
            assertSqlFails("SELECT NEXTVAL('" + seq + "')", ErrorCode.SEQUENCE_EXHAUSTED);

            // Expand and change increment again: real frontier is 10, new increment 3 => 13.
            executeUpdate("ALTER SEQUENCE " + seq + " MAXVALUE 20 INCREMENT BY 3");
            assertExplicitBounds(seq, 1, 20);
            assertQueryEquals(13L, "SELECT NEXTVAL('" + seq + "')");
        } finally {
            drop(seq);
        }
    }

    @Test
    public void incrementDirectionChangeAfterDescendingExhaustionDoesNotRepeat() {
        String seq = "fr5_p_inc_neg";
        drop(seq);
        try {
            executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 2 "
                    + "MINVALUE 1 MAXVALUE 9");
            long[] expected = { 1, 3, 5, 7, 9 };
            for (long e : expected) {
                assertQueryEquals(e, "SELECT NEXTVAL('" + seq + "')");
            }
            assertSqlFails("SELECT NEXTVAL('" + seq + "')", ErrorCode.SEQUENCE_EXHAUSTED);

            executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY -1");
            String sql = sequence(seq).getCreateSQL();
            assertTrue(sql.contains(" MINVALUE 1 "));
            assertTrue(sql.contains(" MAXVALUE 9 "));
            assertTrue(sql.contains(" INCREMENT BY -1 "));
            // Must resume from frontier 9 using new increment -1, not repeat 9.
            assertQueryEquals(8L, "SELECT NEXTVAL('" + seq + "')");
            assertQueryEquals(7L, "SELECT NEXTVAL('" + seq + "')");
        } finally {
            drop(seq);
        }
    }

    @Test
    public void shrinkExpandFrontierPersistsStartAndExplicitBounds() {
        String seq = "fr5_p_frontier";
        drop(seq);
        try {
            executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1 "
                    + "MINVALUE 1 MAXVALUE 100");
            for (long i = 1; i <= 5; i++) {
                assertQueryEquals(i, "SELECT NEXTVAL('" + seq + "')");
            }
            executeUpdate("ALTER SEQUENCE " + seq + " MAXVALUE 3");
            assertSqlFails("SELECT NEXTVAL('" + seq + "')", ErrorCode.SEQUENCE_EXHAUSTED);
            String shrunkSql = sequence(seq).getCreateSQL();
            assertTrue("real frontier must be persisted as START WITH: " + shrunkSql,
                    shrunkSql.contains(" START WITH 5 "));
            assertExplicitBounds(seq, 1, 3);

            executeUpdate("ALTER SEQUENCE " + seq + " MAXVALUE 2");
            assertExplicitBounds(seq, 1, 2);

            // Expand from real frontier 5 with new increment 2 => 7.
            executeUpdate("ALTER SEQUENCE " + seq + " MAXVALUE 10 INCREMENT BY 2");
            assertExplicitBounds(seq, 1, 10);
            assertQueryEquals(7L, "SELECT NEXTVAL('" + seq + "')");
            assertQueryEquals(9L, "SELECT NEXTVAL('" + seq + "')");
            assertSqlFails("SELECT NEXTVAL('" + seq + "')", ErrorCode.SEQUENCE_EXHAUSTED);
        } finally {
            drop(seq);
        }
    }
}
