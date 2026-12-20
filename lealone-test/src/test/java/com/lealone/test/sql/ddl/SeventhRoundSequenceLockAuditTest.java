/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.common.exceptions.DbException;
import com.lealone.db.Database;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.schema.Schema;
import com.lealone.db.schema.Sequence;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Seventh-round audit: using a stale old Sequence reference after ALTER
 * SEQUENCE must not release the DDL schema/row locks retained until the
 * transaction ends, and must operate on the transaction's live sequence.
 */
public class SeventhRoundSequenceLockAuditTest extends SqlAssertTestBase {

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
    public void staleOldSequenceReferenceKeepsAlterLocksAndUsesLiveSequence() {
        String seq = "sr7_stale_old";
        dropSequence(seq);
        try {
            executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1");
            assertQueryEquals(1L, "SELECT NEXTVAL('" + seq + "')");
            ServerSession session = serverSession();
            Sequence oldReference = publicSchema().findSequence(session, seq.toUpperCase());
            assertNotNull(oldReference);
            assertEquals(1L, oldReference.getIncrement());

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 5");

            Sequence committed = publicSchema().findSequence(null, seq.toUpperCase());
            assertNotNull(committed);
            assertEquals(1L, committed.getIncrement());

            // Simulates a cached prepared statement/Column holding the pre-ALTER object.
            long next = oldReference.getNext(session);
            assertEquals(2L, next);

            Sequence stillCommitted = publicSchema().findSequence(null, seq.toUpperCase());
            assertNotNull(stillCommitted);
            assertEquals("stale sequence use must not promote uncommitted ALTER SEQUENCE",
                    1L, stillCommitted.getIncrement());

            Sequence live = sequence(seq);
            assertNotNull(live);
            assertEquals(5L, live.getIncrement());
            assertQueryEquals(7L, "SELECT NEXTVAL('" + seq + "')");

            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");

            Sequence restored = sequence(seq);
            assertNotNull(restored);
            assertEquals("increment must roll back", 1L, restored.getIncrement());
            assertQueryEquals(2L, "SELECT NEXTVAL('" + seq + "')");
            assertQueryEquals(3L, "SELECT NEXTVAL('" + seq + "')");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            dropSequence(seq);
        }
    }

    @Test
    public void defaultSequenceExpressionResolvesLiveAlteredSequence() {
        String seq = "sr7_default_live";
        String table = "sr7_default_tab";
        dropSequence(seq);
        executeUpdate("DROP TABLE IF EXISTS " + table);
        try {
            executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1");
            executeUpdate("CREATE TABLE " + table
                    + "(id BIGINT DEFAULT NEXT VALUE FOR " + seq + ", v INT)");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 5");
            executeUpdate("INSERT INTO " + table + "(v) VALUES(10)");
            assertQueryEquals(1L, "SELECT id FROM " + table + " WHERE v=10");

            Sequence committed = publicSchema().findSequence(null, seq.toUpperCase());
            assertNotNull(committed);
            assertEquals("INSERT using stale default expression must not promote ALTER",
                    1L, committed.getIncrement());

            executeUpdate("INSERT INTO " + table + "(v) VALUES(20)");
            assertQueryEquals(6L, "SELECT id FROM " + table + " WHERE v=20");

            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");

            assertQueryEquals(0, "SELECT COUNT(*) FROM " + table);
            Sequence restored = sequence(seq);
            assertNotNull(restored);
            assertEquals(1L, restored.getIncrement());
            assertQueryEquals(1L, "SELECT NEXTVAL('" + seq + "')");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + table);
            dropSequence(seq);
        }
    }

    @Test
    public void autoIncrementColumnResolvesLiveSequenceAfterAlter() {
        String table = "sr7_ai_tab";
        executeUpdate("DROP TABLE IF EXISTS " + table);
        try {
            executeUpdate("CREATE TABLE " + table
                    + "(id BIGINT AUTO_INCREMENT PRIMARY KEY, v INT)");
            ServerSession session = serverSession();
            Table t = publicSchema().findTableOrView(session, table.toUpperCase());
            assertNotNull(t);
            Column idColumn = t.getColumn("ID");
            Sequence staleColumnSequence = idColumn.getSequence();
            assertNotNull(staleColumnSequence);
            String seqName = staleColumnSequence.getName();

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER SEQUENCE " + seqName + " INCREMENT BY 5");
            executeUpdate("INSERT INTO " + table + "(v) VALUES(10)");
            assertQueryEquals(1L, "SELECT id FROM " + table + " WHERE v=10");

            Sequence committed = publicSchema().findSequence(null, seqName.toUpperCase());
            assertNotNull(committed);
            assertEquals("auto-increment INSERT must not promote uncommitted ALTER SEQUENCE",
                    1L, committed.getIncrement());

            // Explicit larger id exercises Column.getIncrement()/modify()/flush() on the stale object.
            executeUpdate("INSERT INTO " + table + "(id, v) VALUES(100, 20)");
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("INSERT INTO " + table + "(v) VALUES(30)");
            assertQueryEquals(105L, "SELECT id FROM " + table + " WHERE v=30");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + table);
        }
    }

    @Test
    public void staleOldReferenceAfterCommitFollowsLiveAndFailsAfterDrop() {
        String seq = "sr7_stale_committed";
        dropSequence(seq);
        try {
            executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1");
            ServerSession session = serverSession();
            Sequence oldReference = publicSchema().findSequence(session, seq.toUpperCase());
            assertNotNull(oldReference);
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 5");
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");

            assertEquals(1L, oldReference.getNext(session));
            assertEquals(6L, oldReference.getNext(session));

            executeUpdate("DROP SEQUENCE " + seq);
            try {
                oldReference.getNext(session);
                fail("stale reference must not operate a dropped sequence");
            } catch (DbException e) {
                assertEquals(ErrorCode.SEQUENCE_NOT_FOUND_1, e.getErrorCode());
            }
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            dropSequence(seq);
        }
    }
}
