/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test;

import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.Database;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.schema.Schema;
import com.lealone.db.schema.Sequence;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Eighth-round audit (High 6): stale Sequence references must follow the
 * committed live sequence via an explicit volatile alias link (no ThreadLocal
 * redirect leak), rollback must not leave a stale redirect, and dependency
 * checks must treat old references as live sequence aliases.
 */
public class EighthRoundStorageSequenceAliasTest extends SqlAssertTestBase {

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
        executeUpdate("SET AUTOCOMMIT TRUE");
        executeUpdate("DROP SEQUENCE IF EXISTS " + name);
    }

    @Test
    public void staleGettersAndSettersFollowCommittedLiveAcrossThreads() throws Exception {
        String seq = "er8_alias_live";
        dropSequence(seq);
        try {
            executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1 CACHE 1");
            ServerSession session = serverSession();
            Sequence old = publicSchema().findSequence(session, seq.toUpperCase());
            assertNotNull(old);

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER SEQUENCE " + seq
                    + " INCREMENT BY 5 CACHE 10 MINVALUE 1 MAXVALUE 1000 CYCLE");
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");

            Sequence live = sequence(seq);
            assertNotNull(live);
            assertNotSame(old, live);
            assertEquals(5L, live.getIncrement());
            assertEquals(10L, live.getCacheSize());
            assertEquals(1000L, live.getMaxValue());
            assertTrue(live.getCycle());

            // Getter calls from another thread used to observe the old config
            // because the redirect was stored in a ThreadLocal.
            AtomicReference<Throwable> error = new AtomicReference<>();
            Thread reader = new Thread(() -> {
                try {
                    assertEquals(5L, old.getIncrement());
                    assertEquals(10L, old.getCacheSize());
                    assertEquals(1L, old.getMinValue());
                    assertEquals(1000L, old.getMaxValue());
                    assertTrue(old.getCycle());
                    old.setCacheSize(77);
                    assertTrue(old.getCycle());
                } catch (Throwable t) {
                    error.set(t);
                }
            }, "er8-seq-alias-reader");
            reader.start();
            reader.join(10000);
            assertFalse("reader thread did not finish", reader.isAlive());
            assertNull("stale sequence getter/setter failed: " + error.get(), error.get());
            assertEquals("setter on stale alias must update live sequence",
                    77L, live.getCacheSize());
            assertEquals(77L, old.getCacheSize());

            executeUpdate("DROP SEQUENCE " + seq);
            try {
                old.getNext(session);
                fail("stale alias after drop must report sequence not found");
            } catch (com.lealone.common.exceptions.DbException e) {
                assertEquals(ErrorCode.SEQUENCE_NOT_FOUND_1, e.getErrorCode());
            }
        } finally {
            dropSequence(seq);
        }
    }

    @Test
    public void alterSequenceRollbackDoesNotLeaveStaleRedirect() throws Exception {
        String seq = "er8_alias_rb";
        dropSequence(seq);
        try {
            executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1 CACHE 1");
            ServerSession session = serverSession();
            Sequence old = publicSchema().findSequence(session, seq.toUpperCase());
            assertNotNull(old);
            assertEquals(1L, old.getIncrement());
            assertEquals(1L, old.getCacheSize());

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 5 CACHE 10");
            Sequence txLive = sequence(seq);
            assertNotNull(txLive);
            assertNotSame(old, txLive);
            assertEquals(5L, txLive.getIncrement());
            // Same transaction: stale reference must operate on the uncommitted live sequence.
            assertEquals(1L, old.getNext(session));

            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");

            // After rollback the old reference must show restored config in every thread.
            AtomicReference<Throwable> error = new AtomicReference<>();
            Thread reader = new Thread(() -> {
                try {
                    assertEquals(1L, old.getIncrement());
                    assertEquals(1L, old.getCacheSize());
                } catch (Throwable t) {
                    error.set(t);
                }
            }, "er8-seq-alias-rb-reader");
            reader.start();
            reader.join(10000);
            assertFalse(reader.isAlive());
            assertNull("rollback left stale sequence redirect: " + error.get(), error.get());
            assertEquals(1L, old.getIncrement());
            // Rolled-back NEXTVAL on the uncommitted ALTER copy must not survive.
            assertEquals(1L, old.getNext(session));
            assertEquals(2L, old.getNext(session));
        } finally {
            dropSequence(seq);
        }
    }

    @Test
    public void dependencyCheckTreatsStaleSequenceReferenceAsLiveAlias() {
        String seq = "er8_alias_dep";
        String seq2 = "er8_alias_dep2";
        String table = "er8_alias_dep_t";
        String table2 = "er8_alias_dep_t2";
        executeUpdate("DROP TABLE IF EXISTS " + table);
        executeUpdate("DROP TABLE IF EXISTS " + table2);
        dropSequence(seq);
        dropSequence(seq2);
        try {
            executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1");
            executeUpdate("CREATE SEQUENCE " + seq2 + " START WITH 1 INCREMENT BY 1");
            executeUpdate("CREATE TABLE " + table + "(id BIGINT DEFAULT NEXT VALUE FOR " + seq + ")");
            executeUpdate("CREATE TABLE " + table2 + "(id BIGINT SEQUENCE " + seq2 + ")");

            ServerSession session = serverSession();
            Database db = session.getDatabase();
            Table t = publicSchema().findTableOrView(session, table.toUpperCase());
            Table t2 = publicSchema().findTableOrView(session, table2.toUpperCase());
            assertNotNull(t);
            assertNotNull(t2);
            Column column2 = t2.getColumn("ID");
            Sequence oldRef = column2.getSequence();
            assertNotNull(oldRef);

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 5");
            executeUpdate("ALTER SEQUENCE " + seq2 + " INCREMENT BY 5");
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");

            Sequence live1 = sequence(seq);
            Sequence live2 = sequence(seq2);
            assertNotNull(live1);
            assertNotNull(live2);
            assertNotSame(oldRef, live2);
            assertSame("old column reference must resolve to dependent table",
                    t2, db.getDependentTable(oldRef, null));
            assertSame("live sequence must resolve to table holding stale reference",
                    t2, db.getDependentTable(live2, null));

            assertSqlFails("DROP SEQUENCE " + seq, ErrorCode.CANNOT_DROP_2);
            assertSqlFails("DROP SEQUENCE " + seq2, ErrorCode.CANNOT_DROP_2);
            executeUpdate("DROP TABLE " + table2);
            executeUpdate("DROP TABLE " + table);
            // seq2 is attached to table2 via the column SEQUENCE clause and is
            // dropped with the table; seq is only referenced by a DEFAULT
            // expression and must still exist until explicitly dropped.
            assertNotNull(sequence(seq));
            executeUpdate("DROP SEQUENCE " + seq);
            assertQueryEquals(0, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SEQUENCES "
                    + "WHERE SEQUENCE_NAME IN ('" + seq.toUpperCase() + "','"
                    + seq2.toUpperCase() + "')");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + table2);
            executeUpdate("DROP TABLE IF EXISTS " + table);
            dropSequence(seq);
            dropSequence(seq2);
        }
    }
}
