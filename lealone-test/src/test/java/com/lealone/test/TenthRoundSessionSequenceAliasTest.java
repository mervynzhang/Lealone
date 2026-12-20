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
import com.lealone.transaction.Transaction;

/**
 * Tenth-round session/sequence regressions:
 * (1) RR/SERIALIZABLE snapshot sessions must resolve a sequence alias to the
 * latest committed live sequence, so NEXTVAL and DEFAULT NEXT VALUE FOR use a
 * single counter and never produce duplicate keys after a concurrent ALTER;
 * (2) ALTER SEQUENCE committed from an RR snapshot must append the new object
 * to the tail of the existing live alias chain instead of overwriting the old
 * snapshot object's link and orphaning intermediate committed objects;
 * (3) rollback of an RR ALTER must not publish a live redirect;
 * (4) a dropped live alias must report SEQUENCE_NOT_FOUND instead of reusing
 * the old snapshot sequence;
 * (5) Column sequence maintenance in an RR snapshot must follow the live alias.
 */
public class TenthRoundSessionSequenceAliasTest extends SqlAssertTestBase {

    public TenthRoundSessionSequenceAliasTest() {
        addConnectionParameter(ConnectionSetting.IS_SHARED, "false");
    }

    private ServerSession session() {
        return (ServerSession) ((JdbcConnection) conn).getSession();
    }

    private static ServerSession session(Connection c) {
        return (ServerSession) ((JdbcConnection) c).getSession();
    }

    private static Schema publicSchema(ServerSession s) {
        Database db = s.getDatabase();
        return db.findSchema(null, "PUBLIC");
    }

    private static Sequence findSequence(ServerSession s, String name) {
        return publicSchema(s).findSequence(s, name.toUpperCase());
    }

    // 直接调用schema.findSequence会创建空事务；在autocommit会话里结束它，
    // 避免后续SQL复用这个旧事务id做DDL。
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

    private void dropTable(String name) {
        executeUpdate("SET AUTOCOMMIT TRUE");
        executeUpdate("DROP TABLE IF EXISTS " + name);
    }

    private void dropSequence(String name) {
        executeUpdate("SET AUTOCOMMIT TRUE");
        executeUpdate("DROP SEQUENCE IF EXISTS " + name);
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

    private Connection openSnapshotConnection(int isolationLevel) throws Exception {
        Connection c = getConnection();
        c.setAutoCommit(false);
        try (Statement st = c.createStatement()) {
            st.executeUpdate("SET TRANSACTION_ISOLATION_LEVEL " + isolationLevel);
        }
        return c;
    }

    private static void pinSnapshot(Statement st, String seq) throws SQLException {
        // 启动RR/SERIALIZABLE事务，确保随后并发ALTER提交时本事务仍看到旧快照对象
        try (ResultSet rs = st.executeQuery(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SEQUENCES WHERE SEQUENCE_NAME='"
                        + seq.toUpperCase() + "'")) {
            assertTrue(rs.next());
        }
    }

    private static void assertContains(String sql, String... parts) {
        assertNotNull(sql);
        for (String part : parts) {
            assertTrue("expected " + part + " in: " + sql, sql.contains(part));
        }
    }

    private void runRepeatableReadCounterTest(String seq, String table, int isolationLevel)
            throws Exception {
        dropTable(table);
        dropSequence(seq);
        Connection c2 = null;
        try {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1 CACHE 1");
            executeUpdate("CREATE TABLE " + table
                    + "(id BIGINT DEFAULT NEXT VALUE FOR " + seq + " PRIMARY KEY, v INT)");

            c2 = openSnapshotConnection(isolationLevel);
            Statement s2 = c2.createStatement();
            pinSnapshot(s2, seq);

            // c1 alters the sequence and commits while c2 still holds the old snapshot S0.
            executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 2");

            // Both sessions must consume the single live S1 counter: 1, 3, 5.
            assertEquals(1L, queryLong(stmt, "SELECT NEXTVAL('" + seq + "')"));
            assertEquals("snapshot session must follow live alias instead of old counter S0",
                    3L, queryLong(s2, "SELECT NEXTVAL('" + seq + "')"));
            assertEquals(5L, queryLong(stmt, "SELECT NEXTVAL('" + seq + "')"));

            // DEFAULT NEXT VALUE FOR primary key from both sessions must not collide (23505).
            executeUpdate("INSERT INTO " + table + "(v) VALUES(100)");
            s2.executeUpdate("INSERT INTO " + table + "(v) VALUES(200)");
            assertEquals(7L, queryLong(stmt, "SELECT id FROM " + table + " WHERE v=100"));
            assertEquals("snapshot session insert must use the live sequence counter",
                    9L, queryLong(s2, "SELECT id FROM " + table + " WHERE v=200"));

            c2.commit();
            assertEquals(2L, queryLong(stmt, "SELECT COUNT(*) FROM " + table));
            assertEquals(2L, queryLong(stmt,
                    "SELECT COUNT(*) FROM " + table + " WHERE id IN (7, 9)"));
            assertEquals(11L, queryLong(stmt, "SELECT NEXTVAL('" + seq + "')"));
        } finally {
            closeQuietly(c2);
            resetBaseTransaction();
            dropTable(table);
            dropSequence(seq);
        }
    }

    @Test(timeout = 60000)
    public void repeatableReadNextvalAndDefaultInsertUseLiveCounter() throws Exception {
        runRepeatableReadCounterTest("T10_SEQ_RR", "T10_SEQ_RR_T", 4);
    }

    @Test(timeout = 60000)
    public void serializableNextvalAndDefaultInsertUseLiveCounter() throws Exception {
        runRepeatableReadCounterTest("T10_SEQ_SER", "T10_SEQ_SER_T", 8);
    }

    private void runRrAlterChainTest(String seq, int isolationLevel) throws Exception {
        dropSequence(seq);
        Connection c2 = null;
        Connection c2b = null;
        try {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1 CACHE 1");
            Sequence s0 = liveSequence(seq);
            assertNotNull(s0);
            assertEquals(1L, s0.getIncrement());

            // c2 starts an RR/SERIALIZABLE transaction pinned at S0.
            c2 = openSnapshotConnection(isolationLevel);
            Statement s2 = c2.createStatement();
            pinSnapshot(s2, seq);

            // c1 commits S1: S0 -> S1.
            executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 5 CACHE 10");
            Sequence s1 = liveSequence(seq);
            assertNotNull(s1);
            assertNotSame(s0, s1);
            assertSame(s1, s0.getLiveAlias());
            assertContains(s0.getCreateSQL(), " INCREMENT BY 5 ", " CACHE 10 ");

            // c2 (whose snapshot still contains S0) ALTERs and commits S2.
            // S1 must remain reachable from S0 and point to S2, not be orphaned.
            s2.executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 7 CACHE 12");
            c2.commit();
            Sequence s2seq = liveSequence(seq);
            assertNotNull(s2seq);
            assertNotSame(s1, s2seq);
            assertSame("old snapshot alias must reach the newest committed sequence", s2seq,
                    s0.getLiveAlias());
            assertSame("intermediate committed alias must not be orphaned", s2seq,
                    s1.getLiveAlias());
            assertEquals(7L, s1.getIncrement());
            assertEquals(12L, s1.getCacheSize());
            assertEquals(7L, s0.getIncrement());
            assertEquals(12L, s0.getCacheSize());
            assertContains(s1.getCreateSQL(), " INCREMENT BY 7 ", " CACHE 12 ");
            Sequence copied = s1.copy();
            assertNotSame(s2seq, copied);
            assertEquals(7L, copied.getIncrement());
            assertEquals(12L, copied.getCacheSize());
            // single shared counter with increment 7
            assertEquals(1L, queryLong(stmt, "SELECT NEXTVAL('" + seq + "')"));
            assertEquals(8L, queryLong(stmt, "SELECT NEXTVAL('" + seq + "')"));

            // more commits: S2 -> S3
            executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 3 CACHE 4");
            Sequence s3 = liveSequence(seq);
            assertNotSame(s2seq, s3);
            assertSame(s3, s2seq.getLiveAlias());
            assertSame(s3, s1.getLiveAlias());
            assertSame(s3, s0.getLiveAlias());
            assertContains(s2seq.getCreateSQL(), " INCREMENT BY 3 ", " CACHE 4 ");

            // two ALTERs in one transaction must extend the chain to the final object.
            c2b = openSnapshotConnection(isolationLevel);
            Statement s2b = c2b.createStatement();
            s2b.executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 9 CACHE 8");
            s2b.executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 11 CACHE 6");
            c2b.commit();
            Sequence latest = liveSequence(seq);
            assertNotSame(s3, latest);
            assertSame("all old aliases must reach latest after multi-ALTER commit", latest,
                    s0.getLiveAlias());
            assertSame(latest, s1.getLiveAlias());
            assertSame(latest, s2seq.getLiveAlias());
            assertSame(latest, s3.getLiveAlias());
            assertEquals(11L, latest.getIncrement());
            assertEquals(6L, latest.getCacheSize());
            assertContains(s0.getCreateSQL(), " INCREMENT BY 11 ", " CACHE 6 ");
            assertContains(s3.getCreateSQL(), " INCREMENT BY 11 ", " CACHE 6 ");
            assertEquals(11L, s1.copy().getIncrement());

            // rollback of an RR ALTER must not publish a live redirect.
            s2b.executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 13 CACHE 2");
            Sequence uncommitted = findSequence(session(c2b), seq);
            assertNotNull(uncommitted);
            assertNotSame(latest, uncommitted);
            assertEquals(13L, uncommitted.getIncrement());
            c2b.rollback();
            assertSame("rolled-back ALTER must not set live replacement", latest,
                    latest.getLiveAlias());
            assertSame(latest, s0.getLiveAlias());
            assertSame(latest, s1.getLiveAlias());
            assertEquals(11L, latest.getIncrement());
            assertEquals(6L, latest.getCacheSize());
            assertContains(s0.getCreateSQL(), " INCREMENT BY 11 ", " CACHE 6 ");
            // next values follow latest config (increment 11), unaffected by rollback
            // value stayed at 15 after the two earlier NEXTVAL calls (1, 8 -> next 15)
            assertEquals(15L, queryLong(stmt, "SELECT NEXTVAL('" + seq + "')"));
            assertEquals(26L, queryLong(stmt, "SELECT NEXTVAL('" + seq + "')"));
        } finally {
            closeQuietly(c2b);
            closeQuietly(c2);
            resetBaseTransaction();
            dropSequence(seq);
        }
    }

    @Test(timeout = 60000)
    public void repeatableReadAlterSequenceKeepsLiveAliasChainIntact() throws Exception {
        runRrAlterChainTest("T10_SEQ_RR_CHAIN", 4);
    }

    @Test(timeout = 60000)
    public void serializableAlterSequenceKeepsLiveAliasChainIntact() throws Exception {
        runRrAlterChainTest("T10_SEQ_SER_CHAIN", 8);
    }

    @Test(timeout = 60000)
    public void droppedLiveAliasIsSequenceNotFoundForSnapshotSession() throws Exception {
        String seq = "T10_SEQ_DROP";
        dropSequence(seq);
        Connection c2 = null;
        try {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1 CACHE 1");
            Sequence s0 = liveSequence(seq);
            assertNotNull(s0);

            c2 = openSnapshotConnection(4);
            Statement s2 = c2.createStatement();
            pinSnapshot(s2, seq);

            executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 5");
            executeUpdate("DROP SEQUENCE " + seq);

            ServerSession s = session(c2);
            try {
                s0.getNext(s);
                fail("dropped live alias must not fall back to old snapshot sequence");
            } catch (DbException e) {
                assertEquals(ErrorCode.SEQUENCE_NOT_FOUND_1, e.getErrorCode());
            }
            try {
                s2.executeQuery("SELECT NEXTVAL('" + seq + "')");
                fail("NEXTVAL on dropped sequence must fail in RR snapshot");
            } catch (SQLException e) {
                assertEquals(ErrorCode.SEQUENCE_NOT_FOUND_1, e.getErrorCode());
            }
            // snapshot transaction remains usable and can be rolled back cleanly
            assertEquals(1L, queryLong(s2, "SELECT 1"));
            c2.rollback();
        } finally {
            closeQuietly(c2);
            resetBaseTransaction();
            dropSequence(seq);
        }
    }

    @Test(timeout = 60000)
    public void columnSequenceUpdateInSnapshotFollowsLiveAlias() throws Exception {
        String seq = "T10_COL_SEQ";
        String table = "T10_COL_T";
        dropTable(table);
        dropSequence(seq);
        Connection c2 = null;
        try {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1 CACHE 1");
            executeUpdate("CREATE TABLE " + table + "(id BIGINT SEQUENCE " + seq
                    + " PRIMARY KEY, v INT)");
            Sequence s0 = liveSequence(seq);
            assertNotNull(s0);

            c2 = openSnapshotConnection(4);
            Statement s2 = c2.createStatement();
            pinSnapshot(s2, seq);

            executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 2");
            Sequence s1 = liveSequence(seq);
            assertNotSame(s0, s1);
            assertSame(s1, s0.getLiveAlias());

            // Explicit higher id makes Column.updateSequenceIfRequired advance the
            // live sequence to id + live increment (100 + 2 = 102), not S0's old 101.
            s2.executeUpdate("INSERT INTO " + table + " VALUES(100, 1)");
            c2.commit();

            assertEquals("column sequence update must use live increment and live object",
                    102L, queryLong(stmt, "SELECT NEXTVAL('" + seq + "')"));
            assertSame(s1, s0.getLiveAlias());
            assertEquals(2L, s0.getIncrement());
            assertEquals(1L, queryLong(stmt, "SELECT COUNT(*) FROM " + table + " WHERE id=100"));
        } finally {
            closeQuietly(c2);
            resetBaseTransaction();
            dropTable(table);
            dropSequence(seq);
        }
    }
}
