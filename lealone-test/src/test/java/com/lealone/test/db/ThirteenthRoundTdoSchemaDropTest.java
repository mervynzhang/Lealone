/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db;

import org.junit.Test;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.DbObjectType;
import com.lealone.db.auth.User;
import com.lealone.db.schema.Schema;
import com.lealone.db.schema.Sequence;
import com.lealone.db.service.Service;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;

/**
 * Round-13 Phase A regressions: concurrent ALTER/COMMENT/GRANT with
 * DROP SCHEMA/TABLE, orphan meta/id cleanup, schema/service-level Rights and
 * DROP USER / CREATE SCHEMA AUTHORIZATION commit arbitration.
 */
public class ThirteenthRoundTdoSchemaDropTest extends DbObjectTestBase {

    public ThirteenthRoundTdoSchemaDropTest() {
        super("R13TdoSchemaDropDb");
    }

    public Integer getInt() {
        return 42;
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

    private void assertNoRowsFor(String pattern) {
        assertEquals("leaked meta rows for " + pattern, 0,
                count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%"
                        + pattern + "%'"));
    }

    @Test
    public void alterTableConcurrentDropSchemaCleansMetaAndReservesId() {
        String sc = "R13H1_AT_S";
        String t = "R13H1_AT_T";
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        executeUpdate("CREATE SCHEMA " + sc);
        executeUpdate("CREATE TABLE " + sc + "." + t + "(id int)");
        Table tableObj = db.findSchema(session, sc).findTableOrView(session, t);
        int id = tableObj.getId();
        ServerSession alter = newSession();
        ServerSession dropper = newSession();
        try {
            alter.setAutoCommit(false);
            assertEquals(0,
                    alter.executeUpdateLocal("ALTER TABLE " + sc + "." + t + " ADD COLUMN c INT"));
            dropper.setAutoCommit(true);
            assertEquals(0, dropper.executeUpdateLocal("DROP SCHEMA " + sc));
            // holder still active: object must not be invalidated / id must not be cleared
            assertFalse("locked table must not be invalidated by DROP SCHEMA",
                    tableObj.isInvalid());
            assertTrue("locked table id must stay reserved", db.isObjectIdEnabled(id));
            assertNotNull("locked meta row must stay until holder ends",
                    db.findMeta(session, id));
            try {
                alter.commit();
            } catch (Throwable expected) {
                try {
                    alter.rollback();
                } catch (Throwable ignore) {
                }
            }
            alter.setAutoCommit(true);
            db.flushOrphanMetaRows();
            assertTrue("table must be invalidated after holder commits", tableObj.isInvalid());
            assertNull("orphan meta row must be removed", db.findMeta(session, id));
            assertFalse("orphan id must be released after meta row removal",
                    db.isObjectIdEnabled(id));
            assertNull(db.findSchema(null, sc));
            assertNoRowsFor(sc);
        } finally {
            closeQuietly(alter);
            closeQuietly(dropper);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        }
    }

    @Test
    public void commentOnTableConcurrentDropSchemaCleansMeta() {
        String sc = "R13H1_CM_S";
        String t = "R13H1_CM_T";
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        executeUpdate("CREATE SCHEMA " + sc);
        executeUpdate("CREATE TABLE " + sc + "." + t + "(id int)");
        Table tableObj = db.findSchema(session, sc).findTableOrView(session, t);
        int id = tableObj.getId();
        ServerSession cm = newSession();
        ServerSession dropper = newSession();
        try {
            cm.setAutoCommit(false);
            assertEquals(0, cm.executeUpdateLocal(
                    "COMMENT ON TABLE " + sc + "." + t + " IS 'hello'"));
            dropper.setAutoCommit(true);
            assertEquals(0, dropper.executeUpdateLocal("DROP SCHEMA " + sc));
            try {
                cm.commit();
            } catch (Throwable expected) {
                try {
                    cm.rollback();
                } catch (Throwable ignore) {
                }
            }
            cm.setAutoCommit(true);
            db.flushOrphanMetaRows();
            assertTrue(tableObj.isInvalid());
            assertNull(db.findMeta(session, id));
            assertFalse(db.isObjectIdEnabled(id));
            assertNoRowsFor(sc);
        } finally {
            closeQuietly(cm);
            closeQuietly(dropper);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        }
    }

    @Test
    public void alterTableRollbackConcurrentDropSchemaCleansMetaAndId() {
        String sc = "R13H1_AR_S";
        String t = "R13H1_AR_T";
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        executeUpdate("CREATE SCHEMA " + sc);
        executeUpdate("CREATE TABLE " + sc + "." + t + "(id int)");
        Table tableObj = db.findSchema(session, sc).findTableOrView(session, t);
        int id = tableObj.getId();
        ServerSession alter = newSession();
        ServerSession dropper = newSession();
        try {
            alter.setAutoCommit(false);
            assertEquals(0,
                    alter.executeUpdateLocal("ALTER TABLE " + sc + "." + t + " ADD COLUMN c INT"));
            dropper.setAutoCommit(true);
            assertEquals(0, dropper.executeUpdateLocal("DROP SCHEMA " + sc));
            alter.rollback();
            alter.setAutoCommit(true);
            db.flushOrphanMetaRows();
            assertTrue(tableObj.isInvalid());
            assertNull(db.findMeta(session, id));
            assertFalse(db.isObjectIdEnabled(id));
            assertNoRowsFor(sc);
        } finally {
            closeQuietly(alter);
            closeQuietly(dropper);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        }
    }

    @Test
    public void alterSequenceRollbackConcurrentDropSchemaCleansMetaAndId() {
        String sc = "R13H1_ASR_S";
        String q = "R13H1_ASR_Q";
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        executeUpdate("CREATE SCHEMA " + sc);
        executeUpdate("CREATE SEQUENCE " + sc + "." + q + " START WITH 1 INCREMENT BY 1");
        Sequence seqObj = db.findSchema(session, sc).findSequence(session, q);
        int id = seqObj.getId();
        ServerSession alter = newSession();
        ServerSession dropper = newSession();
        try {
            alter.setAutoCommit(false);
            assertEquals(0, alter.executeUpdateLocal(
                    "ALTER SEQUENCE " + sc + "." + q + " INCREMENT BY 2"));
            dropper.setAutoCommit(true);
            assertEquals(0, dropper.executeUpdateLocal("DROP SCHEMA " + sc));
            alter.rollback();
            alter.setAutoCommit(true);
            db.flushOrphanMetaRows();
            assertTrue(seqObj.isInvalid());
            assertNull(db.findMeta(session, id));
            assertFalse(db.isObjectIdEnabled(id));
            assertNoRowsFor(sc);
        } finally {
            closeQuietly(alter);
            closeQuietly(dropper);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        }
    }

    @Test
    public void alterOneTableConcurrentDropSchemaAlsoCleansOtherTables() {
        String sc = "R13H1_MT_S";
        String t1 = "R13H1_MT_T1";
        String t2 = "R13H1_MT_T2";
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        executeUpdate("CREATE SCHEMA " + sc);
        executeUpdate("CREATE TABLE " + sc + "." + t1 + "(id int primary key)");
        executeUpdate("CREATE TABLE " + sc + "." + t2 + "(id int primary key)");
        Table table1 = db.findSchema(session, sc).findTableOrView(session, t1);
        Table table2 = db.findSchema(session, sc).findTableOrView(session, t2);
        int id1 = table1.getId();
        int id2 = table2.getId();
        ServerSession alter = newSession();
        ServerSession dropper = newSession();
        try {
            alter.setAutoCommit(false);
            assertEquals(0, alter
                    .executeUpdateLocal("ALTER TABLE " + sc + "." + t1 + " ADD COLUMN c INT"));
            dropper.setAutoCommit(true);
            assertEquals(0, dropper.executeUpdateLocal("DROP SCHEMA " + sc));
            try {
                alter.commit();
            } catch (Throwable expected) {
                try {
                    alter.rollback();
                } catch (Throwable ignore) {
                }
            }
            alter.setAutoCommit(true);
            assertTrue(table1.isInvalid());
            assertTrue("other table in same dropped schema must be invalidated promptly",
                    table2.isInvalid());
            db.flushOrphanMetaRows();
            assertNull(db.findMeta(session, id1));
            assertNull(db.findMeta(session, id2));
            assertFalse(db.isObjectIdEnabled(id1));
            assertFalse(db.isObjectIdEnabled(id2));
            assertNoRowsFor(sc);
        } finally {
            closeQuietly(alter);
            closeQuietly(dropper);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        }
    }

    @Test
    public void commentOnSequenceConcurrentDropSchemaRemovesCommentObject() {
        String sc = "R13H1_CS_S";
        String q = "R13H1_CS_Q";
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        executeUpdate("CREATE SCHEMA " + sc);
        executeUpdate("CREATE SEQUENCE " + sc + "." + q + " START WITH 1");
        executeUpdate("COMMENT ON SEQUENCE " + sc + "." + q + " IS 'old'");
        Sequence seqObj = db.findSchema(session, sc).findSequence(session, q);
        int id = seqObj.getId();
        ServerSession cm = newSession();
        ServerSession dropper = newSession();
        try {
            cm.setAutoCommit(false);
            assertEquals(0, cm.executeUpdateLocal(
                    "COMMENT ON SEQUENCE " + sc + "." + q + " IS 'new'"));
            dropper.setAutoCommit(true);
            assertEquals(0, dropper.executeUpdateLocal("DROP SCHEMA " + sc));
            try {
                cm.commit();
            } catch (Throwable expected) {
                try {
                    cm.rollback();
                } catch (Throwable ignore) {
                }
            }
            cm.setAutoCommit(true);
            db.flushOrphanMetaRows();
            assertTrue(seqObj.isInvalid());
            assertNull(db.findMeta(session, id));
            assertFalse(db.isObjectIdEnabled(id));
            assertEquals(0,
                    count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'COMMENT%"
                            + sc + "%'"));
            assertNoRowsFor(sc);
        } finally {
            closeQuietly(cm);
            closeQuietly(dropper);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        }
    }

    @Test
    public void multiAlterSequenceConcurrentDropSchemaUsesLatestSql() {
        String sc = "R13H2_MS_S";
        String q = "R13H2_MS_Q";
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        executeUpdate("CREATE SCHEMA " + sc);
        executeUpdate("CREATE SEQUENCE " + sc + "." + q + " START WITH 1 INCREMENT BY 1");
        Sequence seqObj = db.findSchema(session, sc).findSequence(session, q);
        int id = seqObj.getId();
        ServerSession alter = newSession();
        ServerSession dropper = newSession();
        try {
            alter.setAutoCommit(false);
            assertEquals(0, alter.executeUpdateLocal(
                    "ALTER SEQUENCE " + sc + "." + q + " INCREMENT BY 2"));
            assertEquals(0, alter.executeUpdateLocal(
                    "ALTER SEQUENCE " + sc + "." + q + " INCREMENT BY 3"));
            dropper.setAutoCommit(true);
            assertEquals(0, dropper.executeUpdateLocal("DROP SCHEMA " + sc));
            try {
                alter.commit();
            } catch (Throwable expected) {
                try {
                    alter.rollback();
                } catch (Throwable ignore) {
                }
            }
            alter.setAutoCommit(true);
            db.flushOrphanMetaRows();
            assertNull("consecutive ALTER orphan meta row must be removed",
                    db.findMeta(session, id));
            assertFalse("consecutive ALTER orphan id must be released",
                    db.isObjectIdEnabled(id));
            assertNoRowsFor(sc);
        } finally {
            closeQuietly(alter);
            closeQuietly(dropper);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        }
    }

    @Test
    public void singleAlterSequenceConcurrentDropSchemaReleasesId() {
        String sc = "R13H2_SS_S";
        String q = "R13H2_SS_Q";
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        executeUpdate("CREATE SCHEMA " + sc);
        executeUpdate("CREATE SEQUENCE " + sc + "." + q + " START WITH 1 INCREMENT BY 1");
        Sequence seqObj = db.findSchema(session, sc).findSequence(session, q);
        int id = seqObj.getId();
        ServerSession alter = newSession();
        ServerSession dropper = newSession();
        try {
            alter.setAutoCommit(false);
            assertEquals(0, alter.executeUpdateLocal(
                    "ALTER SEQUENCE " + sc + "." + q + " INCREMENT BY 2"));
            dropper.setAutoCommit(true);
            assertEquals(0, dropper.executeUpdateLocal("DROP SCHEMA " + sc));
            try {
                alter.commit();
            } catch (Throwable expected) {
                try {
                    alter.rollback();
                } catch (Throwable ignore) {
                }
            }
            alter.setAutoCommit(true);
            db.flushOrphanMetaRows();
            assertNull(db.findMeta(session, id));
            assertFalse("single ALTER orphan id must not stay reserved forever",
                    db.isObjectIdEnabled(id));
            int reused = 0;
            for (int i = 0; i < 30; i++) {
                executeUpdate("CREATE SEQUENCE R13H2_SS_N" + i + " START WITH 1");
                Sequence s = db.findSchema(session, "PUBLIC")
                        .findSequence(session, "R13H2_SS_N" + i);
                if (s != null && s.getId() == id) {
                    reused++;
                }
            }
            assertTrue("released id must be reusable by new objects", reused > 0);
            for (int i = 0; i < 30; i++) {
                dropQuietly("DROP SEQUENCE IF EXISTS R13H2_SS_N" + i);
            }
        } finally {
            closeQuietly(alter);
            closeQuietly(dropper);
            for (int i = 0; i < 30; i++) {
                dropQuietly("DROP SEQUENCE IF EXISTS R13H2_SS_N" + i);
            }
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        }
    }

    @Test
    public void orphanIdReuseWithSameSqlPreservesNewMeta() {
        String sc = "R13H2_XS_S";
        String q = "R13H2_XS_Q";
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        executeUpdate("CREATE SCHEMA " + sc);
        executeUpdate("CREATE SEQUENCE " + sc + "." + q + " START WITH 1 INCREMENT BY 1");
        Sequence oldSeq = db.findSchema(session, sc).findSequence(session, q);
        int oldId = oldSeq.getId();
        ServerSession alter = newSession();
        ServerSession dropper = newSession();
        ServerSession recreator = newSession();
        try {
            alter.setAutoCommit(false);
            assertEquals(0, alter.executeUpdateLocal(
                    "ALTER SEQUENCE " + sc + "." + q + " INCREMENT BY 2"));
            dropper.setAutoCommit(true);
            assertEquals(0, dropper.executeUpdateLocal("DROP SCHEMA " + sc));
            recreator.setAutoCommit(true);
            assertEquals(0, recreator.executeUpdateLocal("CREATE SCHEMA " + sc));
            assertEquals(0, recreator.executeUpdateLocal(
                    "CREATE SEQUENCE " + sc + "." + q + " START WITH 1 INCREMENT BY 2"));
            Sequence newSeq = db.findSchema(session, sc).findSequence(session, q);
            assertNotNull(newSeq);
            assertNotEquals("old orphan id must stay reserved until its meta row is removed",
                    oldId, newSeq.getId());
            int newId = newSeq.getId();
            try {
                alter.commit();
            } catch (Throwable expected) {
                try {
                    alter.rollback();
                } catch (Throwable ignore) {
                }
            }
            alter.setAutoCommit(true);
            db.flushOrphanMetaRows();
            assertNotNull("new sequence must survive old orphan cleanup",
                    db.findSchema(session, sc).findSequence(session, q));
            assertNotNull("new object meta must not be deleted by old orphan cleanup",
                    db.findMeta(session, newId));
            assertTrue(db.isObjectIdEnabled(newId));
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%"
                    + q + "%'"));
            assertNull(db.findMeta(session, oldId));
        } finally {
            closeQuietly(alter);
            closeQuietly(dropper);
            closeQuietly(recreator);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        }
    }

    @Test
    public void leakedMetaRowIdReuseCreateGetsFreshMeta() {
        String sc = "R13H2_LR_S";
        String t = "R13H2_LR_T";
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        executeUpdate("CREATE SCHEMA " + sc);
        executeUpdate("CREATE TABLE " + sc + "." + t + "(id int)");
        Table tableObj = db.findSchema(session, sc).findTableOrView(session, t);
        int leakedId = tableObj.getId();
        ServerSession alter = newSession();
        ServerSession dropper = newSession();
        try {
            alter.setAutoCommit(false);
            alter.executeUpdateLocal("ALTER TABLE " + sc + "." + t + " ADD COLUMN c INT");
            dropper.setAutoCommit(true);
            assertEquals(0, dropper.executeUpdateLocal("DROP SCHEMA " + sc));
            try {
                alter.commit();
            } catch (Throwable expected) {
                try {
                    alter.rollback();
                } catch (Throwable ignore) {
                }
            }
            alter.setAutoCommit(true);
            db.flushOrphanMetaRows();
            assertNull(db.findMeta(session, leakedId));
            assertFalse(db.isObjectIdEnabled(leakedId));
            String reusedTable = null;
            for (int i = 0; i < 40; i++) {
                String name = "R13H2_LR_N" + i;
                executeUpdate("CREATE TABLE PUBLIC." + name + "(id int)");
                Table nt = db.findSchema(session, "PUBLIC").findTableOrView(session, name);
                if (nt != null && nt.getId() == leakedId) {
                    reusedTable = name;
                    break;
                }
            }
            assertNotNull("released id should be reused by a new table", reusedTable);
            String sql = getString("SELECT SQL FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE ID="
                    + leakedId, 1);
            assertNotNull(sql);
            assertTrue("new object must get its own metadata SQL, not the leaked old table's",
                    sql.contains(reusedTable));
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE ID="
                    + leakedId));
        } finally {
            closeQuietly(alter);
            closeQuietly(dropper);
            for (int i = 0; i < 40; i++) {
                dropQuietly("DROP TABLE IF EXISTS PUBLIC.R13H2_LR_N" + i);
            }
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        }
    }

    @Test
    public void dropSchemaRemovesSchemaGrantRightAndMembership() {
        String sc = "R13H3_DSG_S";
        String u = "R13H3_DSG_U";
        dropQuietly("DROP USER IF EXISTS " + u);
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        executeUpdate("CREATE USER " + u + " PASSWORD 'abc'");
        executeUpdate("CREATE SCHEMA " + sc);
        executeUpdate("GRANT SELECT ON SCHEMA " + sc + " TO " + u);
        Schema schemaObj = db.findSchema(session, sc);
        assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'GRANT%SCHEMA "
                + sc + "%'"));
        executeUpdate("DROP SCHEMA " + sc);
        db.flushOrphanMetaRows();
        assertTrue(schemaObj.isInvalid());
        assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'GRANT%SCHEMA "
                + sc + "%'"));
        assertEquals(0, db.getAllRights().size());
        User user = db.findUser(session, u);
        assertNotNull(user);
        assertNull("grantee membership right must be revoked",
                user.getRightForObject(schemaObj));
        dropQuietly("DROP USER IF EXISTS " + u);
    }

    @Test
    public void dropSchemaRemovesServiceGrantRightAndMembership() {
        String sc = "R13H3_SVC_S";
        String svc = "R13H3_SVC";
        String u = "R13H3_SVC_U";
        dropQuietly("DROP USER IF EXISTS " + u);
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        executeUpdate("CREATE USER " + u + " PASSWORD 'abc'");
        executeUpdate("CREATE SCHEMA " + sc);
        executeUpdate("CREATE SERVICE " + sc + "." + svc + " (get_int() int) implement by '"
                + ThirteenthRoundTdoSchemaDropTest.class.getName() + "'");
        executeUpdate("GRANT EXECUTE ON SERVICE " + sc + "." + svc + " TO " + u);
        Schema schemaObj = db.findSchema(session, sc);
        Service serviceObj = schemaObj.findService(session, svc);
        int sid = serviceObj.getId();
        assertEquals(1, db.getAllRights().size());
        executeUpdate("DROP SCHEMA " + sc);
        db.flushOrphanMetaRows();
        assertTrue(serviceObj.isInvalid());
        assertEquals(0, db.getAllRights().size());
        assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'GRANT%"
                + sc + "%'"));
        User user = db.findUser(session, u);
        assertNotNull(user);
        assertNull(user.getRightForObject(serviceObj));
        assertNull(db.findMeta(session, sid));
        assertFalse(db.isObjectIdEnabled(sid));
        assertNoRowsFor(sc);
        dropQuietly("DROP USER IF EXISTS " + u);
    }

    @Test
    public void dropServiceRemovesServiceGrantRightAndMembership() {
        String svc = "R13H3_DSVC";
        String u = "R13H3_DSVC_U";
        dropQuietly("DROP SERVICE IF EXISTS " + svc);
        dropQuietly("DROP USER IF EXISTS " + u);
        executeUpdate("CREATE USER " + u + " PASSWORD 'abc'");
        executeUpdate("CREATE SERVICE " + svc + " (get_int() int) implement by '"
                + ThirteenthRoundTdoSchemaDropTest.class.getName() + "'");
        executeUpdate("GRANT EXECUTE ON SERVICE " + svc + " TO " + u);
        Service serviceObj = schema.findService(session, svc);
        int sid = serviceObj.getId();
        assertEquals(1, db.getAllRights().size());
        executeUpdate("DROP SERVICE " + svc);
        db.flushOrphanMetaRows();
        assertTrue(serviceObj.isInvalid());
        assertEquals(0, db.getAllRights().size());
        assertEquals(0, count(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'GRANT%"
                        + svc + "%'"));
        User user = db.findUser(session, u);
        assertNotNull(user);
        assertNull(user.getRightForObject(serviceObj));
        assertNull(db.findMeta(session, sid));
        assertFalse(db.isObjectIdEnabled(sid));
        dropQuietly("DROP USER IF EXISTS " + u);
    }

    @Test
    public void grantConcurrentDropSchemaCleansRight() {
        String sc = "R13H4_GR_S";
        String t = "R13H4_GR_T";
        String u = "R13H4_GR_U";
        dropQuietly("DROP USER IF EXISTS " + u);
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        executeUpdate("CREATE USER " + u + " PASSWORD 'abc'");
        executeUpdate("CREATE SCHEMA " + sc);
        executeUpdate("CREATE TABLE " + sc + "." + t + "(id int)");
        Table tableObj = db.findSchema(session, sc).findTableOrView(session, t);
        int tid = tableObj.getId();
        ServerSession grant = newSession();
        ServerSession dropper = newSession();
        try {
            grant.setAutoCommit(false);
            assertEquals(0, grant.executeUpdateLocal(
                    "GRANT SELECT ON " + sc + "." + t + " TO " + u));
            dropper.setAutoCommit(true);
            assertEquals(0, dropper.executeUpdateLocal("DROP SCHEMA " + sc));
            try {
                grant.commit();
            } catch (Throwable expected) {
                try {
                    grant.rollback();
                } catch (Throwable ignore) {
                }
            }
            grant.setAutoCommit(true);
            db.flushOrphanMetaRows();
            assertTrue(tableObj.isInvalid());
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'GRANT%"
                    + sc + "%'"));
            assertNull(db.findMeta(session, tid));
            assertEquals(0, db.getAllRights().size());
            User user = db.findUser(session, u);
            assertNotNull(user);
            assertNull("dangling membership right must be removed",
                    user.getRightForObject(tableObj));
            assertNoRowsFor(sc);
        } finally {
            closeQuietly(grant);
            closeQuietly(dropper);
            dropQuietly("DROP USER IF EXISTS " + u);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        }
    }

    @Test
    public void grantConcurrentDropTableCleansRight() {
        String t = "R13H4_GT_T";
        String u = "R13H4_GT_U";
        dropQuietly("DROP USER IF EXISTS " + u);
        dropQuietly("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE USER " + u + " PASSWORD 'abc'");
        executeUpdate("CREATE TABLE " + t + "(id int)");
        Table tableObj = schema.findTableOrView(session, t);
        int tid = tableObj.getId();
        ServerSession grant = newSession();
        ServerSession dropper = newSession();
        try {
            grant.setAutoCommit(false);
            assertEquals(0, grant.executeUpdateLocal("GRANT SELECT ON " + t + " TO " + u));
            dropper.setAutoCommit(true);
            assertEquals(0, dropper.executeUpdateLocal("DROP TABLE " + t));
            try {
                grant.commit();
            } catch (Throwable expected) {
                try {
                    grant.rollback();
                } catch (Throwable ignore) {
                }
            }
            grant.setAutoCommit(true);
            db.flushOrphanMetaRows();
            assertTrue(tableObj.isInvalid());
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'GRANT%"
                    + t + "%'"));
            assertNull(db.findMeta(session, tid));
            assertEquals(0, db.getAllRights().size());
            User user = db.findUser(session, u);
            assertNotNull(user);
            assertNull(user.getRightForObject(tableObj));
        } finally {
            closeQuietly(grant);
            closeQuietly(dropper);
            dropQuietly("DROP TABLE IF EXISTS " + t);
            dropQuietly("DROP USER IF EXISTS " + u);
        }
    }

    @Test
    public void commentSchemaConcurrentDropSchemaCleansComment() {
        String sc = "R13H4_CS_S";
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        executeUpdate("CREATE SCHEMA " + sc);
        Schema schemaObj = db.findSchema(session, sc);
        int sid = schemaObj.getId();
        ServerSession cm = newSession();
        ServerSession dropper = newSession();
        try {
            cm.setAutoCommit(false);
            assertEquals(0, cm.executeUpdateLocal(
                    "COMMENT ON SCHEMA " + sc + " IS 'schema comment'"));
            dropper.setAutoCommit(true);
            assertEquals(0, dropper.executeUpdateLocal("DROP SCHEMA " + sc));
            try {
                cm.commit();
            } catch (Throwable expected) {
                try {
                    cm.rollback();
                } catch (Throwable ignore) {
                }
            }
            cm.setAutoCommit(true);
            db.flushOrphanMetaRows();
            assertTrue(schemaObj.isInvalid());
            assertEquals(0,
                    count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'COMMENT%"
                            + sc + "%'"));
            assertNull(db.findMeta(session, sid));
            assertFalse(db.isObjectIdEnabled(sid));
            assertNoRowsFor(sc);
        } finally {
            closeQuietly(cm);
            closeQuietly(dropper);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        }
    }

    @Test
    public void commentOnTableConcurrentDropTableCleansMeta() {
        String t = "R13H4_CT_T";
        dropQuietly("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int)");
        Table tableObj = schema.findTableOrView(session, t);
        int id = tableObj.getId();
        ServerSession cm = newSession();
        ServerSession dropper = newSession();
        try {
            cm.setAutoCommit(false);
            assertEquals(0, cm.executeUpdateLocal("COMMENT ON TABLE " + t + " IS 'hello'"));
            dropper.setAutoCommit(true);
            assertEquals(0, dropper.executeUpdateLocal("DROP TABLE " + t));
            try {
                cm.commit();
            } catch (Throwable expected) {
                try {
                    cm.rollback();
                } catch (Throwable ignore) {
                }
            }
            cm.setAutoCommit(true);
            db.flushOrphanMetaRows();
            assertTrue(tableObj.isInvalid());
            assertNull(db.findMeta(session, id));
            assertFalse(db.isObjectIdEnabled(id));
            assertEquals(0, count(
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%"
                            + t + "%'"));
        } finally {
            closeQuietly(cm);
            closeQuietly(dropper);
            dropQuietly("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void existingGrantConcurrentDropTableCleansRightAndMembership() {
        String t = "R13H4_EG_T";
        String u = "R13H4_EG_U";
        dropQuietly("DROP TABLE IF EXISTS " + t);
        dropQuietly("DROP USER IF EXISTS " + u);
        executeUpdate("CREATE USER " + u + " PASSWORD 'abc'");
        executeUpdate("CREATE TABLE " + t + "(id int)");
        executeUpdate("GRANT SELECT ON " + t + " TO " + u);
        Table tableObj = schema.findTableOrView(session, t);
        int tid = tableObj.getId();
        ServerSession grant = newSession();
        ServerSession dropper = newSession();
        try {
            grant.setAutoCommit(false);
            assertEquals(0, grant.executeUpdateLocal("GRANT INSERT ON " + t + " TO " + u));
            dropper.setAutoCommit(true);
            assertEquals(0, dropper.executeUpdateLocal("DROP TABLE " + t));
            try {
                grant.commit();
            } catch (Throwable expected) {
                try {
                    grant.rollback();
                } catch (Throwable ignore) {
                }
            }
            grant.setAutoCommit(true);
            db.flushOrphanMetaRows();
            assertTrue(tableObj.isInvalid());
            assertEquals(0, db.getAllRights().size());
            assertEquals(0, count(
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'GRANT%"
                            + t + "%'"));
            assertNull(db.findMeta(session, tid));
            assertFalse(db.isObjectIdEnabled(tid));
            User user = db.findUser(session, u);
            assertNotNull(user);
            assertNull(user.getRightForObject(tableObj));
        } finally {
            closeQuietly(grant);
            closeQuietly(dropper);
            dropQuietly("DROP TABLE IF EXISTS " + t);
            dropQuietly("DROP USER IF EXISTS " + u);
        }
    }

    @Test
    public void grantSchemaConcurrentDropSchemaCleansRight() {
        String sc = "R13H4_GS_S";
        String u = "R13H4_GS_U";
        dropQuietly("DROP USER IF EXISTS " + u);
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        executeUpdate("CREATE USER " + u + " PASSWORD 'abc'");
        executeUpdate("CREATE SCHEMA " + sc);
        Schema schemaObj = db.findSchema(session, sc);
        int sid = schemaObj.getId();
        ServerSession grant = newSession();
        ServerSession dropper = newSession();
        try {
            grant.setAutoCommit(false);
            assertEquals(0, grant.executeUpdateLocal(
                    "GRANT SELECT ON SCHEMA " + sc + " TO " + u));
            dropper.setAutoCommit(true);
            assertEquals(0, dropper.executeUpdateLocal("DROP SCHEMA " + sc));
            try {
                grant.commit();
            } catch (Throwable expected) {
                try {
                    grant.rollback();
                } catch (Throwable ignore) {
                }
            }
            grant.setAutoCommit(true);
            db.flushOrphanMetaRows();
            assertTrue(schemaObj.isInvalid());
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'GRANT%"
                    + sc + "%'"));
            assertEquals(0, db.getAllRights().size());
            User user = db.findUser(session, u);
            assertNotNull(user);
            assertNull(user.getRightForObject(schemaObj));
            assertNull(db.findMeta(session, sid));
            assertFalse(db.isObjectIdEnabled(sid));
        } finally {
            closeQuietly(grant);
            closeQuietly(dropper);
            dropQuietly("DROP USER IF EXISTS " + u);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        }
    }

    @Test
    public void sameTransactionCreateGrantCommentConcurrentDropSchemaCleansAttached() {
        String sc = "R13H4_AT_S";
        String t = "R13H4_AT_T";
        String q = "R13H4_AT_Q";
        String u = "R13H4_AT_U";
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        dropQuietly("DROP USER IF EXISTS " + u);
        executeUpdate("CREATE USER " + u + " PASSWORD 'abc'");
        executeUpdate("CREATE SCHEMA " + sc);
        ServerSession creator = newSession();
        ServerSession dropper = newSession();
        try {
            creator.setAutoCommit(false);
            assertEquals(0,
                    creator.executeUpdateLocal("CREATE TABLE " + sc + "." + t + "(id int)"));
            assertEquals(0, creator.executeUpdateLocal(
                    "GRANT SELECT ON " + sc + "." + t + " TO " + u));
            assertEquals(0, creator
                    .executeUpdateLocal("CREATE SEQUENCE " + sc + "." + q + " START WITH 1"));
            assertEquals(0, creator.executeUpdateLocal(
                    "COMMENT ON SEQUENCE " + sc + "." + q + " IS 'seq comment'"));
            dropper.setAutoCommit(true);
            assertEquals(0, dropper.executeUpdateLocal("DROP SCHEMA " + sc));
            try {
                creator.commit();
            } catch (Throwable expected) {
                try {
                    creator.rollback();
                } catch (Throwable ignore) {
                }
            }
            creator.setAutoCommit(true);
            db.flushOrphanMetaRows();
            assertEquals(0, db.getAllRights().size());
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'GRANT%"
                    + sc + "%'"));
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'COMMENT%"
                    + sc + "%'"));
            assertNoRowsFor(sc);
            User user = db.findUser(session, u);
            assertNotNull(user);
            assertNull(user.getRightForObject(null));
        } finally {
            closeQuietly(creator);
            closeQuietly(dropper);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
            dropQuietly("DROP USER IF EXISTS " + u);
        }
    }

    @Test
    public void createSchemaAuthorizationConcurrentDropUserBothCommitOrders() {
        String sc = "R13H5_DU_S";
        String u = "R13H5_DU_U";
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        dropQuietly("DROP USER IF EXISTS " + u);
        executeUpdate("CREATE USER " + u + " PASSWORD 'abc' ADMIN");
        // Case 1: DROP USER commits first, then CREATE SCHEMA commits -> schema discarded
        ServerSession creator = newSession();
        ServerSession dropper = newSession();
        try {
            creator.setAutoCommit(false);
            assertEquals(0, creator
                    .executeUpdateLocal("CREATE SCHEMA " + sc + " AUTHORIZATION " + u));
            dropper.setAutoCommit(true);
            assertEquals(0, dropper.executeUpdateLocal("DROP USER " + u));
            try {
                creator.commit();
            } catch (Throwable expected) {
                try {
                    creator.rollback();
                } catch (Throwable ignore) {
                }
            }
            creator.setAutoCommit(true);
            assertNull("schema with dropped owner must not survive", db.findSchema(session, sc));
            assertNull(db.findSchema(null, sc));
            assertNull(db.findUser(session, u));
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%"
                    + sc + "%' OR SQL LIKE '%" + u + "%'"));
        } finally {
            closeQuietly(creator);
            closeQuietly(dropper);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
            dropQuietly("DROP USER IF EXISTS " + u);
        }
        // Case 2: CREATE SCHEMA commits before DROP USER -> DROP USER commit arbitration
        executeUpdate("CREATE USER " + u + " PASSWORD 'abc' ADMIN");
        creator = newSession();
        dropper = newSession();
        try {
            creator.setAutoCommit(false);
            assertEquals(0, creator
                    .executeUpdateLocal("CREATE SCHEMA " + sc + " AUTHORIZATION " + u));
            dropper.setAutoCommit(false);
            assertEquals(0, dropper.executeUpdateLocal("DROP USER " + u));
            creator.commit();
            creator.setAutoCommit(true);
            Schema created = db.findSchema(session, sc);
            assertNotNull(created);
            try {
                dropper.commit();
            } catch (Throwable expected) {
                try {
                    dropper.rollback();
                } catch (Throwable ignore) {
                }
            }
            dropper.setAutoCommit(true);
            assertNull("schema owned by dropped user must be removed at DROP USER commit",
                    db.findSchema(session, sc));
            assertNull(db.findSchema(null, sc));
            assertNull(db.findUser(session, u));
            assertNull(created.getCreateSQL());
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%"
                    + sc + "%' OR SQL LIKE '%" + u + "%'"));
        } finally {
            closeQuietly(creator);
            closeQuietly(dropper);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
            dropQuietly("DROP USER IF EXISTS " + u);
        }
    }

    @Test
    public void tryAddMetaDuplicateKeyErrorPropagates() {
        String t = "R13H1_TA_T";
        dropQuietly("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int)");
        Table tableObj = schema.findTableOrView(session, t);
        try {
            try {
                db.tryAddMeta(session, tableObj);
                fail("duplicate meta row insert must propagate an error");
            } catch (DbException expected) {
                assertTrue(expected.getMessage() != null);
            }
            assertNotNull(schema.findTableOrView(session, t));
        } finally {
            dropQuietly("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void inPlaceAlterMetaUpdateConflictFailsCleanly() {
        String t = "R13H1_CF_T";
        dropQuietly("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int)");
        ServerSession cm = newSession();
        ServerSession alter = newSession();
        try {
            cm.setAutoCommit(false);
            assertEquals(0, cm.executeUpdateLocal("COMMENT ON TABLE " + t + " IS 'hello'"));
            alter.setAutoCommit(true);
            try {
                alter.executeUpdateLocal("ALTER TABLE " + t + " ADD COLUMN c INT");
                fail("metadata row locked by uncommitted COMMENT must fail ALTER");
            } catch (DbException expected) {
            }
            cm.commit();
            cm.setAutoCommit(true);
            assertEquals("failed ALTER must roll back added column", 1,
                    count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME='"
                            + t + "'"));
            String sql = getString(
                    "SELECT SQL FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%" + t + "%'",
                    1);
            assertNotNull(sql);
            assertTrue("COMMENT update must survive", sql.contains("COMMENT 'hello'"));
        } finally {
            closeQuietly(cm);
            closeQuietly(alter);
            dropQuietly("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void pendingMetaMismatchKeepsLiveRowAndReleasesAfterDrop() {
        String t = "R13H2_MM_T";
        dropQuietly("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int)");
        Table tableObj = schema.findTableOrView(session, t);
        int id = tableObj.getId();
        try {
            db.scheduleOrphanMetaRowRemoval(id, DbObjectType.TABLE_OR_VIEW,
                    "CREATE CACHED TABLE PUBLIC.SOME_OTHER_TABLE(\"x\" INT)", false);
            db.flushOrphanMetaRows();
            assertNotNull("mismatched pending cleanup must not delete a live object's meta row",
                    db.findMeta(session, id));
            assertNotNull(schema.findTableOrView(session, t));
            assertTrue(db.hasPendingOrphanMetaRow(id));
            executeUpdate("DROP TABLE " + t);
            db.flushOrphanMetaRows();
            assertNull(db.findMeta(session, id));
            assertFalse("pending reservation must be released after normal drop",
                    db.isObjectIdEnabled(id));
        } finally {
            dropQuietly("DROP TABLE IF EXISTS " + t);
        }
    }
}
