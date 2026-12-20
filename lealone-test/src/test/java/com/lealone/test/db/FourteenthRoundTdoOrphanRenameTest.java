/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db;

import java.lang.reflect.Field;
import java.util.Map;

import org.junit.Test;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.Database;
import com.lealone.db.DbObjectType;
import com.lealone.db.LealoneDatabase;
import com.lealone.db.schema.Schema;
import com.lealone.db.schema.Sequence;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;

/**
 * Round-14 Phase A regressions: orphan meta cleanup/id release with an active
 * RR snapshot, in-place DDL + DROP SCHEMA + id reuse, concurrent COMMENT
 * failing schema rename without committing a stale COMMENT TDO snapshot, and
 * ALTER SCHEMA RENAME not touching unrelated schema metadata rows.
 */
public class FourteenthRoundTdoOrphanRenameTest extends DbObjectTestBase {

    public FourteenthRoundTdoOrphanRenameTest() {
        super("R14TdoOrphanRenameDb");
    }

    private ServerSession newSession() {
        return createSession();
    }

    private void closeQuietly(ServerSession s) {
        if (s != null) {
            try {
                if (!s.isAutoCommit())
                    s.rollback();
            } catch (Throwable ignore) {
            }
            try {
                s.setAutoCommit(true);
            } catch (Throwable ignore) {
            }
            try {
                s.close();
            } catch (Throwable ignore) {
            }
        }
    }

    private void dropQuietly(String sql) {
        try {
            executeUpdate(sql);
        } catch (Throwable ignore) {
        }
    }

    @Test
    public void inPlaceDdlDropSchemaWithRrKeepsIdUntilInvalidated() {
        String sc = "R14H1_S";
        String q = "R14H1_Q";
        String probe = "R14H1_PUB_T";
        dropQuietly("DROP TABLE IF EXISTS " + probe);
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        executeUpdate("CREATE SCHEMA " + sc);
        executeUpdate("CREATE SEQUENCE " + sc + "." + q + " START WITH 1 INCREMENT BY 1");
        Schema scObj = db.findSchema(session, sc);
        assertNotNull(scObj);
        Sequence seq = scObj.findSequence(session, q);
        assertNotNull(seq);
        int seqId = seq.getId();
        String seqSql = seq.getCreateSQL();

        ServerSession rr = newSession();
        ServerSession alter = newSession();
        ServerSession dropper = newSession();
        try {
            rr.setTransactionIsolationLevel("REPEATABLE_READ");
            rr.setAutoCommit(false);
            rr.getTransaction();
            assertNotNull("materialize RR snapshot",
                    db.findSchema(rr, sc).findSequence(rr, q));

            alter.setAutoCommit(false);
            assertEquals(0,
                    alter.executeUpdateLocal("ALTER SEQUENCE " + sc + "." + q + " INCREMENT BY 5"));
            dropper.setAutoCommit(true);
            assertEquals(0, dropper.executeUpdateLocal("DROP SCHEMA " + sc));

            alter.rollback();
            alter.setAutoCommit(true);
            db.flushOrphanMetaRows();
            assertNull("orphan meta row must be removed", db.findMeta(session, seqId));
            assertFalse("RR snapshot must defer sequence invalidation", seq.isInvalid());
            assertTrue("id must stay reserved while delayed invalidation is pending",
                    db.isObjectIdEnabled(seqId));
            assertTrue("pending rowRemoved entry must stay until invalidation",
                    db.hasPendingOrphanMetaRow(seqId));

            // 行已删除pending(rowRemoved=true)期间再次调度同id不得重置rowRemoved或提前释放id
            db.scheduleOrphanMetaRowRemoval(seqId, DbObjectType.SEQUENCE, seqSql, true, seq, null);
            db.flushOrphanMetaRows();
            assertFalse("late schedule must not invalidate sequence early", seq.isInvalid());
            assertTrue("late schedule must not release reserved id early",
                    db.isObjectIdEnabled(seqId));

            // Create a new PUBLIC table while old id is still reserved.
            executeUpdate("CREATE TABLE " + probe + "(id int)");
            Table probeObj = schema.findTableOrView(session, probe);
            assertNotNull(probeObj);
            int probeId = probeObj.getId();
            assertTrue("new table must not reuse reserved orphan id", probeId != seqId);
            assertNotNull(db.findMeta(session, probeId));
            assertTrue(db.isObjectIdEnabled(probeId));

            rr.rollback();
            rr.setAutoCommit(true);
            LealoneDatabase.getInstance().gc(db.getTransactionEngine());
            db.flushOrphanMetaRows();
            assertTrue("old sequence must be invalidated after RR ends", seq.isInvalid());
            assertFalse("old id must be released only after invalidation",
                    db.isObjectIdEnabled(seqId));
            assertFalse("pending must be removed after delayed invalidation",
                    db.hasPendingOrphanMetaRow(seqId));
            assertFalse("new live table must not be invalidated by old cleanup",
                    probeObj.isInvalid());
            assertTrue("new live table id must remain enabled", db.isObjectIdEnabled(probeId));
            assertNotNull("new live table meta must survive old cleanup",
                    db.findMeta(session, probeId));
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE ID="
                    + probeId));
        } finally {
            closeQuietly(rr);
            closeQuietly(alter);
            closeQuietly(dropper);
            dropQuietly("DROP TABLE IF EXISTS " + probe);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        }
    }

    @Test
    public void inPlaceDdlCommitDropSchemaWithRrKeepsIdUntilInvalidated() {
        String sc = "R14H1C_S";
        String q = "R14H1C_Q";
        String probe = "R14H1C_PUB_T";
        dropQuietly("DROP TABLE IF EXISTS " + probe);
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        executeUpdate("CREATE SCHEMA " + sc);
        executeUpdate("CREATE SEQUENCE " + sc + "." + q + " START WITH 1 INCREMENT BY 1");
        Schema scObj = db.findSchema(session, sc);
        assertNotNull(scObj);
        Sequence seq = scObj.findSequence(session, q);
        assertNotNull(seq);
        int seqId = seq.getId();
        ServerSession rr = newSession();
        ServerSession alter = newSession();
        ServerSession dropper = newSession();
        try {
            rr.setTransactionIsolationLevel("REPEATABLE_READ");
            rr.setAutoCommit(false);
            rr.getTransaction();
            assertNotNull(db.findSchema(rr, sc).findSequence(rr, q));
            alter.setAutoCommit(false);
            assertEquals(0,
                    alter.executeUpdateLocal("ALTER SEQUENCE " + sc + "." + q + " INCREMENT BY 7"));
            dropper.setAutoCommit(true);
            assertEquals(0, dropper.executeUpdateLocal("DROP SCHEMA " + sc));
            alter.commit();
            alter.setAutoCommit(true);
            db.flushOrphanMetaRows();
            assertNull(db.findMeta(session, seqId));
            assertFalse("RR snapshot must defer sequence invalidation after commit path",
                    seq.isInvalid());
            assertTrue("id must stay reserved after commit path",
                    db.isObjectIdEnabled(seqId));
            executeUpdate("CREATE TABLE " + probe + "(id int)");
            Table probeObj = schema.findTableOrView(session, probe);
            assertNotNull(probeObj);
            int probeId = probeObj.getId();
            assertTrue(probeId != seqId);
            rr.rollback();
            rr.setAutoCommit(true);
            LealoneDatabase.getInstance().gc(db.getTransactionEngine());
            db.flushOrphanMetaRows();
            assertTrue(seq.isInvalid());
            assertFalse(db.isObjectIdEnabled(seqId));
            assertFalse(probeObj.isInvalid());
            assertTrue(db.isObjectIdEnabled(probeId));
            assertNotNull(db.findMeta(session, probeId));
        } finally {
            closeQuietly(rr);
            closeQuietly(alter);
            closeQuietly(dropper);
            dropQuietly("DROP TABLE IF EXISTS " + probe);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        }
    }

    @Test
    public void schemaRenameFailureUnderConcurrentCommentDoesNotCommitBadSnapshot() {
        String sc = "R14H2_S";
        String sc2 = "R14H2_S2";
        String table = "R14H2_T";
        dropQuietly("DROP SCHEMA IF EXISTS " + sc2);
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        executeUpdate("CREATE SCHEMA " + sc);
        executeUpdate("CREATE TABLE " + sc + "." + table + "(id int)");
        executeUpdate("COMMENT ON SCHEMA " + sc + " IS 'c1'");

        ServerSession cm = newSession();
        ServerSession ren = newSession();
        try {
            cm.setAutoCommit(false);
            assertEquals(0, cm.executeUpdateLocal("COMMENT ON SCHEMA " + sc + " IS 'c2'"));

            ren.setAutoCommit(true);
            try {
                ren.executeUpdateLocal("ALTER SCHEMA " + sc + " RENAME TO " + sc2);
                fail("rename must fail while COMMENT meta row is locked");
            } catch (DbException expected) {
            }
            // 下一条成功语句提交同一session事务：不得提交失败rename残留的COMMENT TDO快照
            String probe = "R14H2_PROBE";
            dropQuietly("DROP TABLE IF EXISTS " + probe);
            assertEquals(0, ren.executeUpdateLocal("CREATE TABLE " + probe + "(id int)"));

            Schema original = db.findSchema(session, sc);
            assertNotNull("schema must keep original name after failed rename", original);
            assertNull(db.findSchema(session, sc2));
            assertEquals("exactly one comment meta row for original key", 1,
                    count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'COMMENT ON SCHEMA "
                            + sc + " %'"));
            assertEquals(0,
                    count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'COMMENT ON SCHEMA "
                            + sc2 + " %'"));
            assertNotNull("comment must still be findable by original key",
                    db.findCommentForDdl(session, original));
            String commentSql = getString(
                    "SELECT SQL FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'COMMENT ON SCHEMA "
                            + sc + " %'",
                    1);
            assertNotNull(commentSql);
            assertTrue(commentSql.contains("c1"));

            cm.commit();
            cm.setAutoCommit(true);
            assertNotNull("comment set in cm must be visible after failed rename",
                    db.findCommentForDdl(session, original));
            assertEquals("c2", db.findCommentForDdl(session, original).getCommentText());
            assertEquals(1,
                    count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'COMMENT ON SCHEMA "
                            + sc + " %'"));

            // Successful rename must still re-key the comment exactly once.
            assertEquals(0, ren.executeUpdateLocal("ALTER SCHEMA " + sc + " RENAME TO " + sc2));
            Schema renamed = db.findSchema(session, sc2);
            assertNotNull(renamed);
            assertNull(db.findSchema(session, sc));
            assertNotNull(db.findCommentForDdl(session, renamed));
            assertEquals(1,
                    count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'COMMENT ON SCHEMA "
                            + sc2 + " %'"));
            assertEquals(0,
                    count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'COMMENT ON SCHEMA "
                            + sc + " %'"));
            dropQuietly("DROP TABLE IF EXISTS " + probe);
        } finally {
            closeQuietly(cm);
            closeQuietly(ren);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc2);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        }
    }

    @Test
    public void schemaRenameDoesNotWaitOnUnrelatedSchemaTableDdl() {
        String sc = "R14H3_S";
        String sc2 = "R14H3_S2";
        String pubTable = "R14H3_PUB_T";
        dropQuietly("DROP TABLE IF EXISTS " + pubTable);
        dropQuietly("DROP SCHEMA IF EXISTS " + sc2);
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        executeUpdate("CREATE SCHEMA " + sc);
        executeUpdate("CREATE SEQUENCE " + sc + ".R14H3_Q START WITH 1");
        executeUpdate("CREATE TABLE " + pubTable + "(id int)");

        ServerSession alter = newSession();
        ServerSession ren = newSession();
        try {
            alter.setAutoCommit(false);
            assertEquals(0, alter.executeUpdateLocal(
                    "ALTER TABLE " + pubTable + " ADD COLUMN c INT"));
            ren.setAutoCommit(true);
            assertEquals(0, ren.executeUpdateLocal("ALTER SCHEMA " + sc + " RENAME TO " + sc2));
            assertNotNull(db.findSchema(session, sc2));
            assertNull(db.findSchema(session, sc));
            assertEquals(1,
                    count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'CREATE SEQUENCE "
                            + sc2 + ".%'"));
            alter.commit();
            alter.setAutoCommit(true);
            assertEquals(2,
                    count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME='"
                            + pubTable + "'"));
        } finally {
            closeQuietly(alter);
            closeQuietly(ren);
            dropQuietly("DROP TABLE IF EXISTS " + pubTable);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc2);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        }
    }

    @Test
    public void objectIdOwnerMapReleasesInvalidatedObjects() throws Exception {
        String table = "R14OWN_T";
        dropQuietly("DROP TABLE IF EXISTS " + table);
        executeUpdate("CREATE TABLE " + table + "(id int)");
        Table obj = schema.findTableOrView(session, table);
        assertNotNull(obj);
        int id = obj.getId();
        Field field = Database.class.getDeclaredField("objectIdOwners");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<Integer, Object> owners = (Map<Integer, Object>) field.get(db);
        executeUpdate("DROP TABLE " + table);
        db.flushOrphanMetaRows();
        assertTrue(obj.isInvalid());
        assertFalse(db.isObjectIdEnabled(id));
        assertFalse("objectIdOwners must not strongly retain invalidated object",
                owners.containsKey(id));
    }
}
