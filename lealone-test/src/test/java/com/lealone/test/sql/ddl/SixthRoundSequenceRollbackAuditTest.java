/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.Database;
import com.lealone.db.schema.Schema;
import com.lealone.db.schema.Sequence;
import com.lealone.db.session.ServerSession;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Sixth-round audit: non-transactional sequence operations must not promote
 * uncommitted DDL held by the same transaction (ALTER SEQUENCE rollback and
 * hidden AUTO_INCREMENT sequence cleanup).
 */
public class SixthRoundSequenceRollbackAuditTest extends SqlAssertTestBase {

    private int count(String sql) {
        return ((Number) queryObject(sql)).intValue();
    }

    private ServerSession serverSession() {
        return (ServerSession) ((JdbcConnection) conn).getSession();
    }

    private Schema publicSchema() {
        Database db = serverSession().getDatabase();
        return db.findSchema(null, "PUBLIC");
    }

    private Sequence sequence(String name) {
        return publicSchema().findSequence(serverSession(), name.toUpperCase());
    }

    private void dropSequence(String name) {
        executeUpdate("DROP SEQUENCE IF EXISTS " + name);
    }

    @Test
    public void alterSequenceRollbackRestoresMetadataAndInMemoryState() {
        String seq = "sr6_alter_rb";
        dropSequence(seq);
        try {
            executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1");
            assertQueryEquals(1L, "SELECT NEXTVAL('" + seq + "')");
            Sequence original = sequence(seq);
            assertNotNull(original);
            assertEquals(1L, original.getIncrement());

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 5 MAXVALUE 100");
            Sequence altered = sequence(seq);
            assertNotNull(altered);
            assertEquals(5L, altered.getIncrement());
            assertEquals(100L, altered.getMaxValue());
            // The committed snapshot must still expose the pre-ALTER sequence.
            Sequence committed = publicSchema().findSequence(null, seq.toUpperCase());
            assertNotNull(committed);
            assertEquals("ALTER SEQUENCE must not be promoted mid-transaction",
                    1L, committed.getIncrement());

            // Using the altered sequence inside the same transaction must also roll back
            // together with the uncommitted ALTER SEQUENCE.
            assertQueryEquals(2L, "SELECT NEXTVAL('" + seq + "')");

            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");

            Sequence restored = sequence(seq);
            assertNotNull(restored);
            assertEquals("increment must roll back with ALTER SEQUENCE",
                    1L, restored.getIncrement());
            assertEquals("maxValue must roll back with ALTER SEQUENCE",
                    Long.MAX_VALUE, restored.getMaxValue());
            assertFalse("metadata SQL must not keep rolled-back ALTER SEQUENCE",
                    restored.getCreateSQL().contains("INCREMENT BY 5"));
            assertQueryEquals(2L, "SELECT NEXTVAL('" + seq + "')");
            assertQueryEquals(3L, "SELECT NEXTVAL('" + seq + "')");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            dropSequence(seq);
        }
    }

    @Test
    public void alterSequenceCommitPersistsNewConfiguration() {
        String seq = "sr6_alter_commit";
        dropSequence(seq);
        try {
            executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 5 MAXVALUE 100");
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");

            Sequence committed = sequence(seq);
            assertNotNull(committed);
            assertEquals(5L, committed.getIncrement());
            assertEquals(100L, committed.getMaxValue());
            assertTrue(committed.getCreateSQL().contains("INCREMENT BY 5"));
            assertQueryEquals(1L, "SELECT NEXTVAL('" + seq + "')");
            assertQueryEquals(6L, "SELECT NEXTVAL('" + seq + "')");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            dropSequence(seq);
        }
    }

    @Test
    public void hiddenAutoIncrementSequenceIsCleanedOnRollback() {
        String table = "sr6_ai_rb";
        String seqCountSql = "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SEQUENCES "
                + "WHERE SEQUENCE_NAME LIKE 'SYSTEM_SEQUENCE_%'";
        executeUpdate("DROP TABLE IF EXISTS " + table);
        try {
            int before = count(seqCountSql);
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("CREATE TABLE " + table
                    + "(id BIGINT AUTO_INCREMENT PRIMARY KEY, v INT)");
            executeUpdate("INSERT INTO " + table + "(v) VALUES(10)");
            executeUpdate("INSERT INTO " + table + "(v) VALUES(20)");
            assertQueryEquals("10,20",
                    "SELECT GROUP_CONCAT(v ORDER BY v) FROM " + table);
            assertTrue("hidden auto-increment sequence should exist in the transaction",
                    count(seqCountSql) > before);
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");

            assertQueryEquals(0, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES "
                    + "WHERE TABLE_NAME = '" + table.toUpperCase() + "'");
            assertEquals("hidden auto-increment sequence must not survive rollback",
                    before, count(seqCountSql));
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + table);
        }
    }
}
