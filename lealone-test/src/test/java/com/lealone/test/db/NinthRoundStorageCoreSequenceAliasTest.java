/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db;

import java.lang.reflect.Field;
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
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueInt;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Ninth-round storage core regressions for Sequence aliases:
 * getCreateSQL/copy/modify/close must follow the committed live alias so a
 * later ALTER TABLE RENAME cannot overwrite newer sequence metadata;
 * getLiveAlias must reach the terminal alias after >1024 ALTERs and compress
 * the chain; isSameSequenceAlias must not match an invalidated alias by stale
 * name; and Column sequence updates must release non-transactional locks on
 * failure.
 */
public class NinthRoundStorageCoreSequenceAliasTest extends SqlAssertTestBase {

    public NinthRoundStorageCoreSequenceAliasTest() {
        addConnectionParameter(ConnectionSetting.IS_SHARED, "false");
    }

    private ServerSession session() {
        return (ServerSession) ((JdbcConnection) conn).getSession();
    }

    private Schema publicSchema() {
        Database db = session().getDatabase();
        return db.findSchema(null, "PUBLIC");
    }

    private Sequence sequence(String name) {
        return publicSchema().findSequence(session(), name.toUpperCase());
    }

    private String metaSql(int id) {
        return String.valueOf(
                queryObject("SELECT SQL FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE ID=" + id));
    }

    private void dropSequence(String name) {
        executeUpdate("SET AUTOCOMMIT TRUE");
        executeUpdate("DROP SEQUENCE IF EXISTS " + name);
    }

    private void dropTable(String name) {
        executeUpdate("SET AUTOCOMMIT TRUE");
        executeUpdate("DROP TABLE IF EXISTS " + name);
    }

    private static void assertSequenceConfig(String sql, long increment, long cache) {
        assertNotNull(sql);
        assertTrue("expected INCREMENT BY " + increment + " in: " + sql,
                sql.contains(" INCREMENT BY " + increment + " "));
        assertTrue("expected CACHE " + cache + " in: " + sql, sql.contains(" CACHE " + cache + " "));
        if (increment != 1) {
            assertFalse("stale INCREMENT BY 1 in: " + sql, sql.contains(" INCREMENT BY 1 "));
        }
        if (cache != 1) {
            assertFalse("stale CACHE 1 in: " + sql, sql.contains(" CACHE 1 "));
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

    @Test(timeout = 60000)
    public void staleAliasMetadataFollowsLiveAcrossAlterRenameAndReopen() throws Exception {
        String seq = "N9_SEQ_META";
        String t = "N9_SEQ_META_T";
        String t2 = "N9_SEQ_META_T2";
        dropTable(t);
        dropTable(t2);
        dropSequence(seq);
        try {
            executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1 CACHE 1");
            executeUpdate("CREATE TABLE " + t + "(id BIGINT SEQUENCE " + seq + ")");
            Table table = publicSchema().findTableOrView(session(), t);
            assertNotNull(table);
            Sequence oldRef = table.getColumn("ID").getSequence();
            assertNotNull(oldRef);
            assertTrue(oldRef.getCreateSQL().contains(" CACHE 1 "));

            executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 5 CACHE 10");
            assertSequenceConfig(metaSql(oldRef.getId()), 5, 10);
            executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 7 CACHE 12");
            Sequence live = sequence(seq);
            assertNotNull(live);
            assertNotSame(oldRef, live);
            assertSequenceConfig(metaSql(live.getId()), 7, 12);

            // A stale reference must resolve getters, getCreateSQL() and copy() to live.
            assertEquals(7L, oldRef.getIncrement());
            assertEquals(12L, oldRef.getCacheSize());
            String oldSql = oldRef.getCreateSQL();
            assertSequenceConfig(oldSql, 7, 12);
            Sequence copied = oldRef.copy();
            assertNotSame(live, copied);
            assertEquals(7L, copied.getIncrement());
            assertEquals(12L, copied.getCacheSize());

            // ALTER TABLE RENAME updates first-level children metadata, including
            // sequences held as stale references by Table.sequences.
            executeUpdate("ALTER TABLE " + t + " RENAME TO " + t2);
            String metaAfterRename = metaSql(live.getId());
            assertSequenceConfig(metaAfterRename, 7, 12);
            assertSequenceConfig(oldRef.getCreateSQL(), 7, 12);
            assertQueryEquals(7L, "SELECT INCREMENT FROM INFORMATION_SCHEMA.SEQUENCES "
                    + "WHERE SEQUENCE_NAME='" + seq + "'");
            assertQueryEquals(12L, "SELECT CACHE FROM INFORMATION_SCHEMA.SEQUENCES "
                    + "WHERE SEQUENCE_NAME='" + seq + "'");

            // A new session must see the same metadata, SYS SQL and sequence config.
            try (Connection c2 = getConnection(); Statement s2 = c2.createStatement()) {
                try (ResultSet rs = s2.executeQuery("SELECT INCREMENT, CACHE FROM "
                        + "INFORMATION_SCHEMA.SEQUENCES WHERE SEQUENCE_NAME='" + seq + "'")) {
                    assertTrue(rs.next());
                    assertEquals(7L, rs.getLong(1));
                    assertEquals(12L, rs.getLong(2));
                }
                try (ResultSet rs = s2.executeQuery(
                        "SELECT SQL FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE ID=" + live.getId())) {
                    assertTrue(rs.next());
                    assertSequenceConfig(rs.getString(1), 7, 12);
                }
                try (ResultSet rs = s2.executeQuery("SELECT NEXTVAL('" + seq + "')")) {
                    assertTrue(rs.next());
                    assertEquals(1L, rs.getLong(1));
                }
                try (ResultSet rs = s2.executeQuery("SELECT NEXTVAL('" + seq + "')")) {
                    assertTrue(rs.next());
                    assertEquals(8L, rs.getLong(1));
                }
            }
        } finally {
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t2);
            executeUpdate("DROP TABLE IF EXISTS " + t);
            executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
        }
    }

    @Test(timeout = 30000)
    public void uncommittedAlterRenameMetaUsesLiveAndRollbackRestoresOld() throws Exception {
        String seq = "N9_SEQ_RB";
        String t = "N9_SEQ_RB_T";
        String t2 = "N9_SEQ_RB_T2";
        dropTable(t);
        dropTable(t2);
        dropSequence(seq);
        try {
            executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1 CACHE 1");
            executeUpdate("CREATE TABLE " + t + "(id BIGINT SEQUENCE " + seq + ")");
            Sequence oldRef = publicSchema().findTableOrView(session(), t).getColumn("ID")
                    .getSequence();
            assertNotNull(oldRef);
            assertEquals(1L, oldRef.getIncrement());
            assertEquals(1L, oldRef.getCacheSize());

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 5 CACHE 10");
            Sequence uncommitted = sequence(seq);
            assertNotNull(uncommitted);
            assertNotSame(oldRef, uncommitted);
            assertEquals(5L, uncommitted.getIncrement());
            assertEquals(10L, uncommitted.getCacheSize());
            // ALTER SEQUENCE itself must already persist the new config to SYS.
            assertSequenceConfig(metaSql(uncommitted.getId()), 5, 10);

            // Same transaction: Table.sequences still points at oldRef, but the
            // session snapshot has the uncommitted ALTER copy; rename metadata
            // must not overwrite it with old config.
            executeUpdate("ALTER TABLE " + t + " RENAME TO " + t2);
            String metaDuringTxn = metaSql(uncommitted.getId());
            assertSequenceConfig(metaDuringTxn, 5, 10);

            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");

            assertNotNull(publicSchema().findTableOrView(session(), t));
            assertQueryEquals(0, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES "
                    + "WHERE TABLE_NAME='" + t2 + "'");
            assertEquals(1L, oldRef.getIncrement());
            assertEquals(1L, oldRef.getCacheSize());
            String restoredSql = oldRef.getCreateSQL();
            assertTrue("rollback must restore old CACHE 1: " + restoredSql,
                    restoredSql.contains(" CACHE 1 "));
            assertFalse("rolled-back config leaked into SQL: " + restoredSql,
                    restoredSql.contains(" INCREMENT BY 5 "));
            String metaAfterRollback = metaSql(oldRef.getId());
            assertTrue("rollback must restore sequence meta SQL: " + metaAfterRollback,
                    metaAfterRollback.contains(" CACHE 1 "));
            assertFalse("rolled-back config leaked into SYS: " + metaAfterRollback,
                    metaAfterRollback.contains(" INCREMENT BY 5 "));
            assertQueryEquals(1L, "SELECT INCREMENT FROM INFORMATION_SCHEMA.SEQUENCES "
                    + "WHERE SEQUENCE_NAME='" + seq + "'");
            assertQueryEquals(1L, "SELECT CACHE FROM INFORMATION_SCHEMA.SEQUENCES "
                    + "WHERE SEQUENCE_NAME='" + seq + "'");
        } finally {
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t2);
            executeUpdate("DROP TABLE IF EXISTS " + t);
            executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
        }
    }

    @Test(timeout = 30000)
    public void dependencyAliasDoesNotMatchInvalidatedSequenceByName() {
        String seq = "N9_SEQ_DEP";
        String t2 = "N9_SEQ_DEP_T";
        dropTable(t2);
        dropSequence(seq);
        try {
            executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1");
            Sequence oldRef = sequence(seq);
            assertNotNull(oldRef);
            executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 5");
            executeUpdate("DROP SEQUENCE " + seq);
            executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 2");
            executeUpdate("CREATE TABLE " + t2 + "(a int DEFAULT NEXT VALUE FOR " + seq + ")");
            Table table2 = publicSchema().findTableOrView(session(), t2);
            assertNotNull(table2);
            Sequence recreated = sequence(seq);
            assertNotNull(recreated);
            assertNotSame(oldRef, recreated);
            assertTrue("old alias' live replacement was invalidated by DROP SEQUENCE",
                    oldRef.getLiveAlias().isInvalid());

            Database db = session().getDatabase();
            assertNull("invalid alias must not match recreated same-name sequence",
                    db.getDependentTable(oldRef, null));
            assertSame("recreated live sequence must find its dependent table", table2,
                    db.getDependentTable(recreated, null));
            assertSqlFails("DROP SEQUENCE " + seq, ErrorCode.CANNOT_DROP_2);

            // Valid same-name live objects (uncommitted ALTER copy vs table's
            // committed reference) may still fall back to name comparison.
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 9");
            Sequence uncommitted = sequence(seq);
            assertNotNull(uncommitted);
            assertNotSame(recreated, uncommitted);
            assertFalse(uncommitted.isInvalid());
            assertSame("valid same-name uncommitted ALTER copy must find dependent table",
                    table2, db.getDependentTable(uncommitted, null));
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");

            assertNull("rolled-back state must still reject invalid alias match",
                    db.getDependentTable(oldRef, null));
        } finally {
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t2);
            executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
        }
    }

    @Test(timeout = 30000)
    public void liveAliasChainOver1024AltersAndCycleSafety() throws Exception {
        Schema schema = publicSchema();
        int n = 1200;
        Sequence[] chain = new Sequence[n + 1];
        for (int i = 0; i <= n; i++) {
            chain[i] = new Sequence(schema, 999, "N9_CHAIN_" + i, 1L, 1L);
        }
        Field liveReplacement = Sequence.class.getDeclaredField("liveReplacement");
        liveReplacement.setAccessible(true);
        for (int i = 0; i < n; i++) {
            liveReplacement.set(chain[i], chain[i + 1]);
        }
        chain[n].modify(null, 1L, 1000L, 5L);
        assertSame("chain must reach the true terminal alias after >1024 links",
                chain[n], chain[0].getLiveAlias());
        assertEquals(5L, chain[0].getIncrement());
        assertEquals(1000L, chain[0].getMaxValue());
        assertSame("lookup must compress the stale reference to the terminal alias",
                chain[n], liveReplacement.get(chain[0]));

        // Defensive cycle handling: self-cycle and a cycle not containing the
        // starting alias must both terminate.
        Sequence self = new Sequence(schema, 998, "N9_CHAIN_SELF", 1L, 1L);
        liveReplacement.set(self, self);
        assertSame(self, self.getLiveAlias());
        Sequence a = new Sequence(schema, 997, "N9_CHAIN_A", 1L, 1L);
        Sequence b = new Sequence(schema, 996, "N9_CHAIN_B", 1L, 1L);
        Sequence c = new Sequence(schema, 995, "N9_CHAIN_C", 1L, 1L);
        liveReplacement.set(a, b);
        liveReplacement.set(b, c);
        liveReplacement.set(c, b);
        Sequence resolved = a.getLiveAlias();
        assertTrue("cyclic alias must resolve to a stable node in the cycle",
                resolved == b || resolved == c);
    }

    @Test(timeout = 30000)
    public void staleAliasCopyModifyCloseFollowLive() {
        String seq = "N9_SEQ_MUT";
        String t = "N9_SEQ_MUT_T";
        dropTable(t);
        dropSequence(seq);
        try {
            executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1 CACHE 1");
            executeUpdate("CREATE TABLE " + t + "(id BIGINT SEQUENCE " + seq + ")");
            Sequence oldRef = publicSchema().findTableOrView(session(), t).getColumn("ID")
                    .getSequence();
            assertNotNull(oldRef);
            executeUpdate("ALTER SEQUENCE " + seq + " INCREMENT BY 5 CACHE 10");
            Sequence live = sequence(seq);
            assertNotSame(oldRef, live);

            Sequence copied = oldRef.copy();
            assertEquals(5L, copied.getIncrement());
            assertEquals(10L, copied.getCacheSize());

            oldRef.modify(null, 1L, 1000L, 7L);
            assertEquals(7L, live.getIncrement());
            assertEquals(1000L, live.getMaxValue());
            String sql = oldRef.getCreateSQL();
            assertTrue("stale modify must update live SQL: " + sql,
                    sql.contains(" INCREMENT BY 7 ") && sql.contains(" MAXVALUE 1000 "));

            oldRef.close();
            assertEquals(7L, live.getIncrement());
            assertEquals(1000L, live.getMaxValue());
        } finally {
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
            executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
        }
    }

    @Test(timeout = 30000)
    public void columnSequenceUpdateReleasesLockOnException() throws Exception {
        String seq = "N9_COL_LOCK_SEQ";
        String t = "N9_COL_LOCK_T";
        dropTable(t);
        dropSequence(seq);
        Connection c2 = null;
        try {
            executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1 MAXVALUE 100");
            executeUpdate("CREATE TABLE " + t + "(a int SEQUENCE " + seq + ")");
            ServerSession session = session();
            Table table = publicSchema().findTableOrView(session, t);
            assertNotNull(table);
            Column column = table.getColumn("A");
            assertNotNull(column);
            assertNotNull(column.getSequence());

            executeUpdate("SET AUTOCOMMIT FALSE");
            int locksBefore = session.getLocks().length;
            DbException caught = null;
            try {
                // Explicit 1000 > MAXVALUE 100 makes modify() throw after tryLock().
                column.validateConvertUpdateSequence(session, ValueInt.get(1000));
            } catch (DbException e) {
                caught = e;
            }
            assertNotNull("expected sequence attribute validation failure", caught);
            assertEquals(ErrorCode.SEQUENCE_ATTRIBUTES_INVALID, caught.getErrorCode());
            assertEquals("failed sequence update must not leak its locks", locksBefore,
                    session.getLocks().length);

            // Another session must be able to use the non-transactional sequence.
            c2 = getConnection();
            Statement s2 = c2.createStatement();
            s2.executeUpdate("SET LOCK_TIMEOUT 1000");
            try (ResultSet rs = s2.executeQuery("SELECT NEXTVAL('" + seq + "')")) {
                assertTrue(rs.next());
                assertEquals(1L, rs.getLong(1));
            }

            Value valid = column.validateConvertUpdateSequence(session, ValueInt.get(5));
            assertEquals(5, valid.getInt());
            assertEquals("successful sequence update must also release its locks", locksBefore,
                    session.getLocks().length);
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
        } finally {
            if (c2 != null) {
                try {
                    if (!c2.getAutoCommit()) {
                        c2.rollback();
                    }
                } catch (Throwable ignore) {
                }
                try {
                    c2.close();
                } catch (Throwable ignore) {
                }
            }
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
            executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
        }
    }
}
