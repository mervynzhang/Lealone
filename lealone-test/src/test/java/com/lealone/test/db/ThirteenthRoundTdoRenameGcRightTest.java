/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import org.junit.Test;

import com.lealone.db.Database;
import com.lealone.db.DbObjectType;
import com.lealone.db.LealoneDatabase;
import com.lealone.db.auth.Right;
import com.lealone.db.auth.Role;
import com.lealone.db.auth.User;
import com.lealone.db.schema.Schema;
import com.lealone.db.schema.Sequence;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;

/**
 * Round-13 Phase A regressions: rename rights/comment metadata cascade, GC
 * retry of pending invalidations after RR ends, Right rollback states
 * isolated per transaction/database (and cleaned for null lock), and
 * concurrent orphan-meta flush/schedule/clear safety.
 */
public class ThirteenthRoundTdoRenameGcRightTest extends DbObjectTestBase {

    public ThirteenthRoundTdoRenameGcRightTest() {
        super("R13TdoRenameGcRightDb");
    }

    private ServerSession newSession() {
        return createSession();
    }

    private ServerSession newSession(String dbName) {
        return createServerSession(getURL(dbName));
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

    private ServerSession newRrSnapshotSession(String schemaName, String tableName) {
        ServerSession s = newSession();
        s.setTransactionIsolationLevel("REPEATABLE_READ");
        s.setAutoCommit(false);
        s.getTransaction();
        Schema sc = db.findSchema(s, schemaName);
        assertNotNull(sc);
        if (tableName != null) {
            assertNotNull(sc.findTableOrView(s, tableName));
        }
        return s;
    }

    @Test
    public void renameSchemaUpdatesRightsAndComments() {
        String sc = "R13R6_S";
        String sc2 = "R13R6_S2";
        String t = "R13R6_T";
        String q = "R13R6_Q";
        String u = "R13R6_U";
        dropQuietly("DROP USER IF EXISTS " + u);
        dropQuietly("DROP SCHEMA IF EXISTS " + sc2);
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        executeUpdate("CREATE USER " + u + " PASSWORD 'abc'");
        executeUpdate("CREATE SCHEMA " + sc);
        executeUpdate("CREATE TABLE " + sc + "." + t + "(id int)");
        executeUpdate("CREATE SEQUENCE " + sc + "." + q + " START WITH 1");
        executeUpdate("GRANT SELECT ON " + sc + "." + t + " TO " + u);
        executeUpdate("COMMENT ON SCHEMA " + sc + " IS 'sc comment'");
        executeUpdate("COMMENT ON SEQUENCE " + sc + "." + q + " IS 'seq comment'");
        assertEquals(0, executeUpdate("ALTER SCHEMA " + sc + " RENAME TO " + sc2));
        assertNull(db.findSchema(session, sc));
        Schema renamed = db.findSchema(session, sc2);
        assertNotNull(renamed);
        assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'GRANT%"
                + sc + ".%'"));
        assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'GRANT%"
                + sc2 + ".%'"));
        assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_PRIVILEGES WHERE TABLE_NAME='"
                + t + "'"));
        assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'COMMENT ON SCHEMA "
                + sc + " %'"));
        String scCommentSql = getString(
                "SELECT SQL FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'COMMENT ON SCHEMA "
                        + sc2 + " %'",
                1);
        assertNotNull(scCommentSql);
        assertTrue(scCommentSql.contains(sc2));
        assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'COMMENT ON SEQUENCE "
                + sc + ".%'"));
        String seqCommentSql = getString(
                "SELECT SQL FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'COMMENT ON SEQUENCE "
                        + sc2 + ".%'",
                1);
        assertNotNull(seqCommentSql);
        assertTrue(seqCommentSql.contains(sc2));
        assertNotNull("comment must be found by new schema key",
                db.findCommentForDdl(session, renamed));
        Sequence seq = renamed.findSequence(session, q);
        assertNotNull(seq);
        assertNotNull("comment on schema object must be found by new key",
                db.findCommentForDdl(session, seq));
        String tableSql = getString(
                "SELECT SQL FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'CREATE CACHED TABLE%"
                        + t + "%'",
                1);
        assertNotNull(tableSql);
        assertTrue(tableSql.contains(sc2));
        dropQuietly("DROP SCHEMA IF EXISTS " + sc2);
        dropQuietly("DROP USER IF EXISTS " + u);
        assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%"
                + sc + "%' OR SQL LIKE '%" + sc2 + "%'"));
    }

    @Test
    public void renameRoleUpdatesCommentsAndGrantSql() {
        String r = "R13R7_R";
        String r2 = "R13R7_R2";
        String u = "R13R7_U";
        String t = "R13R7_T";
        dropQuietly("DROP TABLE IF EXISTS " + t);
        dropQuietly("DROP USER IF EXISTS " + u);
        dropQuietly("DROP ROLE IF EXISTS " + r2);
        dropQuietly("DROP ROLE IF EXISTS " + r);
        executeUpdate("CREATE USER " + u + " PASSWORD 'abc'");
        executeUpdate("CREATE TABLE " + t + "(id int)");
        executeUpdate("CREATE ROLE " + r);
        executeUpdate("GRANT SELECT ON " + t + " TO " + r);
        executeUpdate("GRANT " + r + " TO " + u);
        executeUpdate("COMMENT ON ROLE " + r + " IS 'role comment'");
        assertEquals(0, executeUpdate("ALTER ROLE " + r + " RENAME TO " + r2));
        assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'COMMENT ON ROLE "
                + r + " %'"));
        String commentSql = getString(
                "SELECT SQL FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'COMMENT ON ROLE "
                        + r2 + " %'",
                1);
        assertNotNull(commentSql);
        assertTrue(commentSql.contains(r2));
        assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'GRANT% TO "
                + r + "'"));
        assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'GRANT% TO "
                + r2 + "'"));
        assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'GRANT "
                + r + " TO%'"));
        assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'GRANT "
                + r2 + " TO%'"));
        Role role = db.findRole(session, r2);
        assertNotNull(role);
        assertNull(db.findRole(session, r));
        assertNotNull("comment must be found by renamed role key",
                db.findCommentForDdl(session, role));
        dropQuietly("DROP ROLE IF EXISTS " + r2);
        dropQuietly("DROP TABLE IF EXISTS " + t);
        dropQuietly("DROP USER IF EXISTS " + u);
    }

    @Test
    public void renameUserUpdatesCommentsGrantsAndGrantor() {
        String u1 = "R13R8_U1";
        String u1b = "R13R8_U1B";
        String u2 = "R13R8_U2";
        String t = "R13R8_T";
        dropQuietly("DROP TABLE IF EXISTS " + t);
        dropQuietly("DROP USER IF EXISTS " + u2);
        dropQuietly("DROP USER IF EXISTS " + u1b);
        dropQuietly("DROP USER IF EXISTS " + u1);
        executeUpdate("CREATE USER " + u1 + " PASSWORD 'abc'");
        executeUpdate("CREATE USER " + u2 + " PASSWORD 'abc'");
        executeUpdate("CREATE TABLE " + t + "(id int)");
        executeUpdate("GRANT SELECT ON " + t + " TO " + u1);
        executeUpdate("GRANT SELECT ON " + t + " TO " + u2 + " GRANTED BY " + u1);
        executeUpdate("COMMENT ON USER " + u1 + " IS 'user comment'");
        assertEquals(0, executeUpdate("ALTER USER " + u1 + " RENAME TO " + u1b));
        assertNull(db.findUser(session, u1));
        User renamed = db.findUser(session, u1b);
        assertNotNull(renamed);
        assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'COMMENT ON USER "
                + u1 + " %'"));
        assertEquals("user comment", renamed.getComment());
        assertNotNull(db.findMeta(session, renamed.getId()));
        assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'GRANT% TO "
                + u1 + "'"));
        assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'GRANT% TO "
                + u1b + "'"));
        String grantorSql = getString(
                "SELECT SQL FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'GRANT% TO " + u2 + "%'", 1);
        assertNotNull(grantorSql);
        assertTrue("GRANTED BY must follow renamed grantor: " + grantorSql,
                grantorSql.contains(u1b) && !grantorSql.contains(u1 + " "));
        dropQuietly("DROP TABLE IF EXISTS " + t);
        dropQuietly("DROP USER IF EXISTS " + u2);
        dropQuietly("DROP USER IF EXISTS " + u1b);
    }

    @Test
    public void renameRollbackRestoresCommentKeyAndMetadata() {
        String sc = "R13R9_S";
        String sc2 = "R13R9_S2";
        dropQuietly("DROP SCHEMA IF EXISTS " + sc2);
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        executeUpdate("CREATE SCHEMA " + sc);
        executeUpdate("COMMENT ON SCHEMA " + sc + " IS 'rollback comment'");
        Schema original = db.findSchema(session, sc);
        assertNotNull(db.findCommentForDdl(session, original));
        ServerSession alter = newSession();
        try {
            alter.setAutoCommit(false);
            assertEquals(0, alter.executeUpdateLocal("ALTER SCHEMA " + sc + " RENAME TO " + sc2));
            alter.rollback();
            alter.setAutoCommit(true);
            assertNotNull("rollback must restore schema name", db.findSchema(session, sc));
            assertNull(db.findSchema(session, sc2));
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'COMMENT ON SCHEMA "
                    + sc + " %'"));
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'COMMENT ON SCHEMA "
                    + sc2 + " %'"));
            assertNotNull("comment must be found by old key after rollback",
                    db.findCommentForDdl(session, original));
            String sql = getString(
                    "SELECT SQL FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'COMMENT ON SCHEMA "
                            + sc + " %'",
                    1);
            assertNotNull(sql);
            assertTrue(sql.contains("rollback comment"));
        } finally {
            closeQuietly(alter);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc2);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        }
    }

    @Test
    public void gcFlushesPendingInvalidationAfterRrEnds() {
        String sc = "R13R10_S";
        String t = "R13R10_T";
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        executeUpdate("CREATE SCHEMA " + sc);
        executeUpdate("CREATE TABLE " + sc + "." + t + "(id int primary key)");
        executeUpdate("INSERT INTO " + sc + "." + t + " VALUES(1)");
        Table committed = db.findSchema(session, sc).findTableOrView(session, t);
        int tableId = committed.getId();
        ServerSession rr = newRrSnapshotSession(sc, t);
        try {
            assertEquals(0, session.executeUpdateLocal("DROP SCHEMA " + sc));
            assertFalse("RR snapshot must defer invalidation", committed.isInvalid());
            assertTrue(db.isObjectIdEnabled(tableId));
            LealoneDatabase.getInstance().gc(db.getTransactionEngine());
            assertFalse(committed.isInvalid());
            rr.rollback();
            rr.setAutoCommit(true);
            LealoneDatabase.getInstance().gc(db.getTransactionEngine());
            assertTrue("pending invalidation must be retried by gc even if meta id unchanged",
                    committed.isInvalid());
            assertFalse("id must be released after pending invalidation runs",
                    db.isObjectIdEnabled(tableId));
            assertNull(db.findSchema(null, sc));
            LealoneDatabase.getInstance().gc(db.getTransactionEngine());
            assertFalse("detached schema list must be pruned once idle",
                    db.hasDetachedSchemas());
        } finally {
            closeQuietly(rr);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        }
    }

    @Test
    public void concurrentOrphanFlushScheduleAndClearAreSafe() throws Exception {
        String sc = "R13R11_S";
        String t = "R13R11_T";
        String liveTable = "R13R11_LIVE";
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        dropQuietly("DROP TABLE IF EXISTS " + liveTable);
        executeUpdate("CREATE SCHEMA " + sc);
        executeUpdate("CREATE TABLE " + sc + "." + t + "(id int)");
        executeUpdate("CREATE TABLE " + liveTable + "(id int)");
        Table droppedObj = db.findSchema(session, sc).findTableOrView(session, t);
        int droppedId = droppedObj.getId();
        Table liveObj = schema.findTableOrView(session, liveTable);
        int liveId = liveObj.getId();
        String liveSql = getString(
                "SELECT SQL FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE ID=" + liveId, 1);
        assertNotNull(liveSql);
        ServerSession alter = newSession();
        ServerSession dropper = newSession();
        try {
            alter.setAutoCommit(false);
            assertEquals(0,
                    alter.executeUpdateLocal("ALTER TABLE " + sc + "." + t + " ADD COLUMN c INT"));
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
            // pending orphan for droppedId exists; liveId gets concurrent schedule/clear/flush
            final List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
            CountDownLatch start = new CountDownLatch(1);
            int workerCount = 4;
            Thread[] threads = new Thread[workerCount];
            for (int i = 0; i < workerCount; i++) {
                final int worker = i;
                threads[i] = new Thread(() -> {
                    try {
                        start.await();
                        for (int j = 0; j < 40; j++) {
                            db.flushOrphanMetaRows();
                            if (worker % 2 == 0) {
                                db.scheduleOrphanMetaRowRemoval(liveId,
                                        DbObjectType.TABLE_OR_VIEW, liveSql, true);
                            } else {
                                db.clearObjectId(liveId);
                            }
                        }
                    } catch (Throwable t2) {
                        errors.add(t2);
                    }
                });
                threads[i].start();
            }
            start.countDown();
            for (Thread thread : threads) {
                thread.join(30000);
                assertFalse(thread.isAlive());
            }
            assertTrue("concurrent orphan maintenance failed: " + errors, errors.isEmpty());
            db.flushOrphanMetaRows();
            assertTrue("dropped object must be invalidated", droppedObj.isInvalid());
            assertNull(db.findMeta(session, droppedId));
            assertFalse(db.isObjectIdEnabled(droppedId));
            assertFalse(db.hasPendingOrphanMetaRow(droppedId));
            // live object/meta must survive concurrent bogus schedule/clear/flush
            assertNotNull(schema.findTableOrView(session, liveTable));
            assertNotNull(db.findMeta(session, liveId));
            executeUpdate("DROP TABLE " + liveTable);
            db.flushOrphanMetaRows();
            assertNull(db.findMeta(session, liveId));
            assertFalse(db.isObjectIdEnabled(liveId));
            assertFalse(db.hasPendingOrphanMetaRows());
        } finally {
            closeQuietly(alter);
            closeQuietly(dropper);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
            dropQuietly("DROP TABLE IF EXISTS " + liveTable);
        }
    }

    @Test
    public void rightRollbackStateWithNullLockAndCommitCleanup() {
        String u = "R13R12_U";
        String t = "R13R12_T";
        dropQuietly("DROP TABLE IF EXISTS " + t);
        dropQuietly("DROP USER IF EXISTS " + u);
        executeUpdate("CREATE USER " + u + " PASSWORD 'abc'");
        executeUpdate("CREATE TABLE " + t + "(id int)");
        executeUpdate("GRANT SELECT ON " + t + " TO " + u);
        ServerSession s = newSession();
        try {
            s.setAutoCommit(false);
            User user = db.findUser(s, u);
            Table table = db.findSchema(s, "PUBLIC").findTableOrView(s, t);
            Right right = user.getRightForObject(table);
            assertNotNull(right);
            assertNull(right.getGrantor());
            Right.snapshotBeforeChange(s, null, right);
            right.setGrantorFromCurrentTransaction("GHOST");
            s.rollback();
            s.setAutoCommit(true);
            assertNull("null-lock rollback must restore grantor", right.getGrantor());
            assertEquals(Right.SELECT, right.getRightMask());
            // commit path cleans sticky flag even without an explicit lock
            s.setAutoCommit(false);
            Right.snapshotBeforeChange(s, null, right);
            right.setGrantorFromCurrentTransaction("GHOST2");
            s.commit();
            s.setAutoCommit(true);
            assertEquals("GHOST2", right.getGrantor());
            assertFalse("commit must clear current-transaction grantor flag",
                    right.getCreateSQL().contains("GRANTED BY"));
        } finally {
            closeQuietly(s);
            dropQuietly("DROP TABLE IF EXISTS " + t);
            dropQuietly("DROP USER IF EXISTS " + u);
        }
    }

    @Test
    public void rightRollbackStatesIsolatedAcrossDatabases() {
        String dbA = "R13TdoRightDbA";
        String dbB = "R13TdoRightDbB";
        String u = "R13R13_U";
        String t = "R13R13_T";
        ServerSession sa = newSession(dbA);
        ServerSession sb = newSession(dbB);
        try {
            for (ServerSession s : new ServerSession[] { sa, sb }) {
                s.setAutoCommit(true);
                s.executeUpdateLocal("DROP TABLE IF EXISTS " + t);
                s.executeUpdateLocal("DROP USER IF EXISTS " + u);
                s.executeUpdateLocal("CREATE USER " + u + " PASSWORD 'abc'");
                s.executeUpdateLocal("CREATE TABLE " + t + "(id int)");
                s.executeUpdateLocal("GRANT SELECT ON " + t + " TO " + u);
            }
            sa.setAutoCommit(false);
            sb.setAutoCommit(false);
            Database da = sa.getDatabase();
            Database db2 = sb.getDatabase();
            Right ra = da.findUser(sa, u).getRightForObject(
                    da.findSchema(sa, "PUBLIC").findTableOrView(sa, t));
            Right rb = db2.findUser(sb, u).getRightForObject(
                    db2.findSchema(sb, "PUBLIC").findTableOrView(sb, t));
            assertNotNull(ra);
            assertNotNull(rb);
            Right.snapshotBeforeChange(sa, null, ra);
            Right.snapshotBeforeChange(sb, null, rb);
            ra.setGrantorFromCurrentTransaction("GA");
            rb.setGrantorFromCurrentTransaction("GB");
            sa.rollback();
            sa.setAutoCommit(true);
            assertNull("database A rollback must restore A right", ra.getGrantor());
            assertEquals("database B active transaction state must not be touched by A rollback",
                    "GB", rb.getGrantor());
            sb.rollback();
            sb.setAutoCommit(true);
            assertNull("database B rollback must restore B right", rb.getGrantor());
        } finally {
            closeQuietly(sa);
            closeQuietly(sb);
            try {
                sa = newSession(dbA);
                sa.setAutoCommit(true);
                sa.executeUpdateLocal("DROP TABLE IF EXISTS " + t);
                sa.executeUpdateLocal("DROP USER IF EXISTS " + u);
                closeQuietly(sa);
            } catch (Throwable ignore) {
            }
            try {
                sb = newSession(dbB);
                sb.setAutoCommit(true);
                sb.executeUpdateLocal("DROP TABLE IF EXISTS " + t);
                sb.executeUpdateLocal("DROP USER IF EXISTS " + u);
                closeQuietly(sb);
            } catch (Throwable ignore) {
            }
        }
    }
}
