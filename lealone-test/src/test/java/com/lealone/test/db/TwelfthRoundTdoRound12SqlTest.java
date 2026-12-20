/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db;

import org.junit.Test;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.DbObjectType;
import com.lealone.db.LealoneDatabase;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.auth.Right;
import com.lealone.db.auth.Role;
import com.lealone.db.auth.User;
import com.lealone.db.result.Result;
import com.lealone.db.schema.Schema;
import com.lealone.db.schema.Sequence;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;

/**
 * Round-12 TDO/Schema/DDL regressions: RR DDL lookups use the latest committed
 * view, DROP SCHEMA races do not lose committed objects or leave orphan meta,
 * and auth rename/drop cascades update metadata in the same transaction.
 */
public class TwelfthRoundTdoRound12SqlTest extends DbObjectTestBase {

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

    private ServerSession newRrSnapshotSession() {
        ServerSession s = newSession();
        s.setTransactionIsolationLevel("REPEATABLE_READ");
        s.setAutoCommit(false);
        s.getTransaction();
        Schema ps = db.findSchema(s, "PUBLIC");
        ps.getAll(s); // materialize the RR TDO snapshot before concurrent commits
        return s;
    }

    @Test
    public void rrDuplicateCreateAndDropConcurrentObjects() {
        String table = "R12_RR_DUP_T";
        String newTable = "R12_RR_NEW_DROP_T";
        String seq = "R12_RR_DROP_S";
        String idx = "R12_RR_DROP_I";
        String view = "R12_RR_DROP_V";
        String schemaName = "R12_RR_DROP_SC";
        String target = "R12_RR_EXIST_T";
        String idxDup = "R12_RR_DUP_I";
        try {
            executeUpdate("DROP TABLE IF EXISTS " + table);
            executeUpdate("DROP TABLE IF EXISTS " + newTable);
            executeUpdate("DROP TABLE IF EXISTS " + target);
            executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
            executeUpdate("DROP VIEW IF EXISTS " + view);
            executeUpdate("DROP SCHEMA IF EXISTS " + schemaName);
            executeUpdate("CREATE TABLE " + target + "(id int primary key, v int)");
            executeUpdate("INSERT INTO " + target + " VALUES(1, 10)");
            executeUpdate("CREATE TABLE " + table + "(id int primary key)");
            ServerSession rr = newRrSnapshotSession();
            ServerSession other = newSession();
            try {
                other.setAutoCommit(true);
                other.executeUpdateLocal("CREATE INDEX " + idxDup + " ON " + target + "(v)");
                other.executeUpdateLocal("CREATE SEQUENCE " + seq);
                other.executeUpdateLocal("CREATE VIEW " + view + " AS SELECT 1 AS X");
                other.executeUpdateLocal("CREATE SCHEMA " + schemaName);
                other.executeUpdateLocal("CREATE INDEX " + idx + " ON " + table + "(id)");
                other.executeUpdateLocal("CREATE TABLE " + newTable + "(id int)");

                assertError(ErrorCode.INDEX_ALREADY_EXISTS_1,
                        () -> rr.executeUpdateLocal("CREATE INDEX " + idxDup + " ON " + target
                                + "(v)"));
                assertError(ErrorCode.SEQUENCE_ALREADY_EXISTS_1,
                        () -> rr.executeUpdateLocal("CREATE SEQUENCE " + seq));
                assertError(ErrorCode.VIEW_ALREADY_EXISTS_1,
                        () -> rr.executeUpdateLocal("CREATE VIEW " + view + " AS SELECT 1 AS X"));
                assertError(ErrorCode.SCHEMA_ALREADY_EXISTS_1,
                        () -> rr.executeUpdateLocal("CREATE SCHEMA " + schemaName));
                assertError(ErrorCode.TABLE_OR_VIEW_ALREADY_EXISTS_1,
                        () -> rr.executeUpdateLocal("CREATE TABLE " + newTable + "(id int)"));

                // Dropping objects committed after the RR snapshot must succeed and
                // remove their meta rows/indexes instead of reporting not found.
                assertEquals(0, rr.executeUpdateLocal("DROP SEQUENCE " + seq));
                assertEquals(0, rr.executeUpdateLocal("DROP VIEW " + view));
                assertEquals(0, rr.executeUpdateLocal("DROP SCHEMA " + schemaName));
                assertEquals(0, rr.executeUpdateLocal("DROP INDEX " + idx));
                assertEquals(0, rr.executeUpdateLocal("DROP INDEX " + idxDup));
                assertEquals(0, rr.executeUpdateLocal("DROP TABLE " + newTable));
                rr.commit();
                rr.setAutoCommit(true);

                assertNull(db.findSchema(session, schemaName));
                assertNull(schema.findSequence(session, seq));
                assertNull(schema.findTableOrView(session, view));
                assertNull(schema.findIndex(session, idx));
                assertNull(schema.findIndex(session, idxDup));
                assertNotNull("pre-existing table must remain", schema.findTableOrView(session, table));
                assertNull("concurrently created table dropped by RR must be gone",
                        schema.findTableOrView(session, newTable));
                assertEquals(1, count("SELECT COUNT(*) FROM " + target));
                assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%"
                        + seq + "%'"));
                assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%"
                        + view + "%'"));
                assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%"
                        + schemaName + "%'"));
                assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%"
                        + idx + "%'"));
                assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%"
                        + newTable + "%'"));
            } finally {
                closeQuietly(rr);
                closeQuietly(other);
            }
        } finally {
            dropQuietly("DROP TABLE IF EXISTS " + table);
            dropQuietly("DROP TABLE IF EXISTS " + newTable);
            dropQuietly("DROP TABLE IF EXISTS " + target);
            dropQuietly("DROP SEQUENCE IF EXISTS " + seq);
            dropQuietly("DROP VIEW IF EXISTS " + view);
            dropQuietly("DROP SCHEMA IF EXISTS " + schemaName);
        }
    }

    @Test
    public void rrCreateTableAndIndexOnConcurrentObjectsAndRenameConflict() {
        String t = "R12_RR_NEW_T";
        String t2 = "R12_RR_NEW_T2";
        String t3 = "R12_RR_NEW_T3";
        String idx = "R12_RR_NEW_I";
        String idx2 = "R12_RR_NEW_I2";
        try {
            executeUpdate("DROP TABLE IF EXISTS " + t);
            executeUpdate("DROP TABLE IF EXISTS " + t2);
            executeUpdate("DROP TABLE IF EXISTS " + t3);
            executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
            ServerSession rr = newRrSnapshotSession();
            ServerSession other = newSession();
            try {
                other.setAutoCommit(true);
                // A concurrent committed duplicate table is rejected with a clean error.
                other.executeUpdateLocal("CREATE TABLE " + t2 + "(id int)");
                assertError(ErrorCode.TABLE_OR_VIEW_ALREADY_EXISTS_1,
                        () -> rr.executeUpdateLocal("CREATE TABLE " + t2 + "(id int)"));
                // RENAME must see the concurrently created name through ForDdl and
                // report ALREADY_EXISTS rather than an internal "object already exists".
                DbException renameConflict = null;
                try {
                    rr.executeUpdateLocal("ALTER TABLE " + t + " RENAME TO " + t2);
                } catch (DbException e) {
                    renameConflict = e;
                }
                assertNotNull("concurrent rename target must fail cleanly", renameConflict);
                assertEquals(ErrorCode.TABLE_OR_VIEW_ALREADY_EXISTS_1,
                        renameConflict.getErrorCode());

                Table live = db.findSchema(session, "PUBLIC").findTableOrView(session, t);
                assertNotNull(live);
                assertEquals(0, rr.executeUpdateLocal("CREATE INDEX " + idx + " ON " + t + "(v)"));
                rr.commit();
                rr.setAutoCommit(true);
                assertNotNull(schema.findIndex(session, idx));

                // A fresh snapshot after index commit: create index on a table created
                // after the snapshot and rename to a free name.
                ServerSession rr2 = newRrSnapshotSession();
                try {
                    other.executeUpdateLocal("CREATE INDEX " + idx2 + " ON " + t + "(id)");
                    assertError(ErrorCode.INDEX_ALREADY_EXISTS_1,
                            () -> rr2.executeUpdateLocal("CREATE INDEX " + idx2 + " ON " + t
                                    + "(id)"));
                    assertEquals(0, rr2.executeUpdateLocal("ALTER TABLE " + t + " RENAME TO " + t3));
                    rr2.commit();
                    rr2.setAutoCommit(true);
                    assertNull(schema.findTableOrView(session, t));
                    Table renamed = schema.findTableOrView(session, t3);
                    assertNotNull(renamed);
                    assertTrue(count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%"
                            + t3 + "%'") >= 1);
                    assertNotNull(schema.findIndex(session, idx));
                    assertNotNull(schema.findIndex(session, idx2));
                } finally {
                    closeQuietly(rr2);
                }
            } finally {
                closeQuietly(rr);
                closeQuietly(other);
            }
        } finally {
            dropQuietly("DROP TABLE IF EXISTS " + t);
            dropQuietly("DROP TABLE IF EXISTS " + t2);
            dropQuietly("DROP TABLE IF EXISTS " + t3);
        }
    }

    @Test
    public void roleDropInSameTransactionRemovesRightsAndMemoryMaps() {
        String role = "R12_ROLE_R";
        String role2 = "R12_ROLE_R2";
        String table = "R12_ROLE_T";
        String user = "R12_ROLE_U";
        dropQuietly("DROP TABLE IF EXISTS " + table);
        dropQuietly("DROP USER IF EXISTS " + user);
        dropQuietly("DROP ROLE IF EXISTS " + role2);
        dropQuietly("DROP ROLE IF EXISTS " + role);
        ServerSession s = newSession();
        try {
            s.setAutoCommit(false);
            s.executeUpdateLocal("CREATE ROLE " + role);
            s.executeUpdateLocal("CREATE ROLE " + role2);
            s.executeUpdateLocal("CREATE USER " + user + " PASSWORD 'abc'");
            s.executeUpdateLocal("CREATE TABLE " + table + "(id int)");
            s.executeUpdateLocal("GRANT SELECT ON " + table + " TO " + role);
            s.executeUpdateLocal("GRANT " + role + " TO " + role2);
            s.executeUpdateLocal("GRANT " + role + " TO " + user);
            Role roleObj = db.findRoleForDdl(s, role);
            Role role2Obj = db.findRoleForDdl(s, role2);
            assertNotNull(roleObj);
            assertNotNull(role2Obj);
            s.executeUpdateLocal("DROP ROLE " + role);
            s.commit();
            s.setAutoCommit(true);

            assertNull(db.findRole(session, role));
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'GRANT%"
                    + role + "%'"));
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_PRIVILEGES WHERE GRANTEE='"
                    + role + "'"));
            assertNull("role2 grantedRoles map must not retain dropped role",
                    role2Obj.getRightForRole(roleObj));
            assertFalse(role2Obj.isRoleGranted(roleObj));
            User u = db.findUser(session, user);
            assertNotNull(u);
            assertNull("user grantedRoles map must not retain dropped role",
                    u.getRightForRole(roleObj));
            for (Right r : db.getAllRights()) {
                assertFalse(r.getGrantee() == roleObj || r.getGrantedRole() == roleObj);
            }
        } finally {
            closeQuietly(s);
            dropQuietly("DROP TABLE IF EXISTS " + table);
            dropQuietly("DROP USER IF EXISTS " + user);
            dropQuietly("DROP ROLE IF EXISTS " + role2);
            dropQuietly("DROP ROLE IF EXISTS " + role);
        }
    }

    @Test
    public void renameCascadeUpdatesRightsMetaInSameTransaction() {
        String table = "R12_RN_T";
        String table2 = "R12_RN_T2";
        String user = "R12_RN_U";
        String user2 = "R12_RN_NEWU";
        String schemaName = "R12_RN_SC";
        dropQuietly("DROP TABLE IF EXISTS " + table);
        dropQuietly("DROP TABLE IF EXISTS " + table2);
        dropQuietly("DROP SCHEMA IF EXISTS " + schemaName);
        dropQuietly("DROP USER IF EXISTS " + user2);
        dropQuietly("DROP USER IF EXISTS " + user);
        ServerSession s = newSession();
        try {
            s.setAutoCommit(false);
            s.executeUpdateLocal("CREATE TABLE " + table + "(id int)");
            s.executeUpdateLocal("CREATE USER " + user + " PASSWORD 'abc' ADMIN");
            s.executeUpdateLocal("CREATE SCHEMA " + schemaName + " AUTHORIZATION " + user);
            s.executeUpdateLocal("GRANT SELECT ON " + table + " TO " + user);
            s.executeUpdateLocal("ALTER TABLE " + table + " RENAME TO " + table2);
            s.executeUpdateLocal("ALTER USER " + user + " RENAME TO " + user2);
            s.commit();
            s.setAutoCommit(true);

            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'GRANT SELECT ON PUBLIC."
                    + table + " TO%'"));
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'GRANT SELECT ON PUBLIC."
                    + table2 + " TO%'"));
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%TO "
                    + user + "%'"));
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%TO "
                    + user2 + "%'"));
            String schemaSql = getString(
                    "SELECT SQL FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'CREATE SCHEMA%"
                            + schemaName + "%'", 1);
            assertNotNull(schemaSql);
            assertTrue("schema owner meta must use renamed user: " + schemaSql,
                    schemaSql.contains(user2));
        } finally {
            closeQuietly(s);
            dropQuietly("DROP TABLE IF EXISTS " + table2);
            dropQuietly("DROP SCHEMA IF EXISTS " + schemaName);
            dropQuietly("DROP USER IF EXISTS " + user2);
        }
    }

    @Test
    public void rrUserRenameUpdatesConcurrentGrantorAndGranteeMeta() {
        String u1 = "R12_RRG_U1";
        String u1x = "R12_RRG_U1X";
        String u2 = "R12_RRG_U2";
        String table = "R12_RRG_T";
        dropQuietly("DROP TABLE IF EXISTS " + table);
        dropQuietly("DROP USER IF EXISTS " + u1x);
        dropQuietly("DROP USER IF EXISTS " + u1);
        dropQuietly("DROP USER IF EXISTS " + u2);
        executeUpdate("CREATE USER " + u1 + " PASSWORD 'abc' ADMIN");
        executeUpdate("CREATE USER " + u2 + " PASSWORD 'abc'");
        executeUpdate("CREATE TABLE " + table + "(id int)");
        ServerSession rr = newRrSnapshotSession();
        ServerSession other = newSession();
        try {
            other.setAutoCommit(true);
            other.executeUpdateLocal("GRANT SELECT ON " + table + " TO " + u2 + " GRANTED BY " + u1);
            assertEquals(0, rr.executeUpdateLocal("ALTER USER " + u1 + " RENAME TO " + u1x));
            rr.commit();
            rr.setAutoCommit(true);

            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%GRANTED BY "
                    + u1 + "'"));
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%GRANTED BY "
                    + u1x + "'"));
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%TO "
                    + u2 + "%'"));
        } finally {
            closeQuietly(rr);
            closeQuietly(other);
            dropQuietly("DROP TABLE IF EXISTS " + table);
            dropQuietly("DROP USER IF EXISTS " + u1x);
            dropQuietly("DROP USER IF EXISTS " + u1);
            dropQuietly("DROP USER IF EXISTS " + u2);
        }
    }

    @Test
    public void droppedSchemaPendingInvalidationIsFlushedByDatabaseGc() {
        String schemaName = "R12_DS_LEAK_S";
        String table = "R12_DS_LEAK_T";
        dropQuietly("DROP SCHEMA IF EXISTS " + schemaName);
        executeUpdate("CREATE SCHEMA " + schemaName);
        executeUpdate("CREATE TABLE " + schemaName + "." + table + "(id int primary key)");
        executeUpdate("INSERT INTO " + schemaName + "." + table + " VALUES(1)");
        Table committed = db.findSchema(session, schemaName).findTableOrView(session, table);
        int tableId = committed.getId();
        ServerSession rr = newRrSnapshotNamed(schemaName, table);
        try {
            assertEquals(0, session.executeUpdateLocal("DROP SCHEMA " + schemaName));
            assertFalse("RR snapshot must defer invalidation", committed.isInvalid());
            assertTrue("object id must stay reserved while RR snapshot exists",
                    db.isObjectIdEnabled(tableId));
            rr.rollback();
            rr.setAutoCommit(true);
            LealoneDatabase.getInstance().gc(db.getTransactionEngine());
            assertTrue("dropped schema table must be invalidated after RR ends",
                    committed.isInvalid());
            assertFalse("dropped schema table id must be released after RR ends",
                    db.isObjectIdEnabled(tableId));
            assertTrue("dropped schema table data handler must be removed",
                    db.getDataHandler(tableId) == db);
            assertNull(db.findSchema(null, schemaName));
            LealoneDatabase.getInstance().gc(db.getTransactionEngine());
            assertFalse("detached schema gc list must be pruned once idle",
                    db.hasDetachedSchemas());
        } finally {
            closeQuietly(rr);
            dropQuietly("DROP SCHEMA IF EXISTS " + schemaName);
        }
    }

    @Test
    public void renameDuringCommittedDropSchemaDoesNotResurrectObject() {
        String schemaName = "R12_RN_DROP_S";
        String table = "R12_RN_DROP_T";
        String table2 = "R12_RN_DROP_T2";
        dropQuietly("DROP SCHEMA IF EXISTS " + schemaName);
        executeUpdate("CREATE SCHEMA " + schemaName);
        executeUpdate("CREATE TABLE " + schemaName + "." + table + "(id int primary key)");
        Table tableObj = db.findSchema(session, schemaName).findTableOrView(session, table);
        int tableId = tableObj.getId();
        ServerSession renamer = newSession();
        ServerSession dropper = newSession();
        try {
            renamer.setAutoCommit(false);
            assertEquals(0, renamer.executeUpdateLocal(
                    "ALTER TABLE " + schemaName + "." + table + " RENAME TO " + table2));
            dropper.setAutoCommit(true);
            assertEquals(0, dropper.executeUpdateLocal("DROP SCHEMA " + schemaName));
            try {
                renamer.commit();
            } catch (Throwable expected) {
                try {
                    renamer.rollback();
                } catch (Throwable ignore) {
                }
            }
            renamer.setAutoCommit(true);
            assertNull(db.findSchema(session, schemaName));
            assertNull(db.findSchema(null, schemaName));
            assertNull(db.findMeta(session, tableId));
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%"
                    + schemaName + "%'"));
            // Recreating the schema must not see the rolled-back/abandoned renamed table.
            executeUpdate("CREATE SCHEMA " + schemaName);
            assertNull(db.findSchema(session, schemaName).findTableOrView(session, table2));
        } finally {
            closeQuietly(renamer);
            closeQuietly(dropper);
            dropQuietly("DROP SCHEMA IF EXISTS " + schemaName);
        }
    }

    @Test
    public void alterSequenceDuringCommittedDropSchemaCleansMeta() {
        String schemaName = "R12_AS_DROP_S";
        String seq = "R12_AS_DROP_Q";
        dropQuietly("DROP SCHEMA IF EXISTS " + schemaName);
        executeUpdate("CREATE SCHEMA " + schemaName);
        executeUpdate("CREATE SEQUENCE " + schemaName + "." + seq);
        Sequence seqObj = db.findSchema(session, schemaName).findSequence(session, seq);
        assertNotNull(seqObj);
        int seqId = seqObj.getId();
        ServerSession alterer = newSession();
        ServerSession dropper = newSession();
        try {
            alterer.setAutoCommit(false);
            assertEquals(0, alterer.executeUpdateLocal(
                    "ALTER SEQUENCE " + schemaName + "." + seq + " INCREMENT BY 2"));
            dropper.setAutoCommit(true);
            assertEquals(0, dropper.executeUpdateLocal("DROP SCHEMA " + schemaName));
            try {
                alterer.commit();
            } catch (Throwable expected) {
                try {
                    alterer.rollback();
                } catch (Throwable ignore) {
                }
            }
            alterer.setAutoCommit(true);
            assertNull(db.findSchema(session, schemaName));
            assertNull(db.findSchema(null, schemaName));
            assertNull(db.findMeta(session, seqId));
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%"
                    + schemaName + "%'"));
        } finally {
            closeQuietly(alterer);
            closeQuietly(dropper);
            dropQuietly("DROP SCHEMA IF EXISTS " + schemaName);
        }
    }

    private ServerSession newRrSnapshotNamed(String schemaName, String table) {
        ServerSession s = newSession();
        s.setTransactionIsolationLevel("REPEATABLE_READ");
        s.setAutoCommit(false);
        s.getTransaction();
        Schema sc = db.findSchema(s, schemaName);
        assertNotNull(sc);
        Table t = sc.findTableOrView(s, table);
        assertNotNull(t);
        return s;
    }

    @Test
    public void dropSchemaConcurrentCreateCommitAndRollbackSemantics() {
        String schemaName = "R12_DS_RACE";
        String tRollback = "R12_DS_RB_T";
        String tCommit = "R12_DS_CM_T";
        String tDropFirst = "R12_DS_DF_T";
        dropQuietly("DROP SCHEMA IF EXISTS " + schemaName);
        executeUpdate("CREATE SCHEMA " + schemaName);
        ServerSession creator = newSession();
        ServerSession dropper = newSession();
        try {
            // Case 1: creator commits while DROP is still uncommitted, then DROP rolls back.
            creator.setAutoCommit(false);
            creator.executeUpdateLocal("CREATE TABLE " + schemaName + "." + tRollback
                    + "(id int primary key)");
            creator.executeUpdateLocal("INSERT INTO " + schemaName + "." + tRollback
                    + " VALUES(7)");
            Table rbTable = db.findSchema(creator, schemaName).findTableOrView(creator, tRollback);
            assertNotNull(rbTable);
            int rbId = rbTable.getId();

            dropper.setAutoCommit(false);
            assertEquals(0, dropper.executeUpdateLocal("DROP SCHEMA " + schemaName));
            creator.commit();
            creator.setAutoCommit(true);
            dropper.rollback();
            dropper.setAutoCommit(true);

            Schema schema = db.findSchema(session, schemaName);
            assertNotNull("DROP rollback must keep schema", schema);
            Table survived = schema.findTableOrView(session, tRollback);
            assertNotNull("committed CREATE must survive DROP rollback", survived);
            assertNotNull(db.findMeta(session, rbId));
            assertEquals(7, count("SELECT id FROM " + schemaName + "." + tRollback));

            // Case 2: creator commits first, then DROP commits -> no orphan meta/storage.
            creator.setAutoCommit(false);
            creator.executeUpdateLocal("CREATE TABLE " + schemaName + "." + tCommit
                    + "(id int primary key)");
            Table cmTable = db.findSchema(creator, schemaName).findTableOrView(creator, tCommit);
            assertNotNull(cmTable);
            int cmId = cmTable.getId();
            dropper.setAutoCommit(false);
            assertEquals(0, dropper.executeUpdateLocal("DROP SCHEMA " + schemaName));
            creator.commit();
            creator.setAutoCommit(true);
            dropper.commit();
            dropper.setAutoCommit(true);

            assertNull(db.findSchema(session, schemaName));
            assertNull(db.findSchema(null, schemaName));
            assertNull("concurrent creator meta row must be removed", db.findMeta(session, cmId));
            assertTrue("concurrent creator data handler must be removed",
                    db.getDataHandler(cmId) == db);
            assertFalse("concurrent creator id must be released",
                    db.isObjectIdEnabled(cmId));
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%"
                    + schemaName + "%'"));

            // Case 3: CREATE starts first, DROP commits first, creator commits later.
            executeUpdate("CREATE SCHEMA " + schemaName);
            creator.setAutoCommit(false);
            creator.executeUpdateLocal("CREATE TABLE " + schemaName + "." + tDropFirst
                    + "(id int primary key)");
            Table dfTable = db.findSchema(creator, schemaName).findTableOrView(creator, tDropFirst);
            assertNotNull(dfTable);
            int dfId = dfTable.getId();
            dropper.setAutoCommit(true);
            assertEquals(0, dropper.executeUpdateLocal("DROP SCHEMA " + schemaName));
            try {
                creator.commit();
            } catch (Throwable expected) {
                try {
                    creator.rollback();
                } catch (Throwable ignore) {
                }
            }
            creator.setAutoCommit(true);
            assertNull(db.findSchema(session, schemaName));
            assertNull("late-committing creator meta row must be removed", db.findMeta(session, dfId));
            assertTrue("late-committing creator data handler must be removed",
                    db.getDataHandler(dfId) == db);
            assertFalse(db.isObjectIdEnabled(dfId));
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%"
                    + schemaName + "%'"));
        } finally {
            closeQuietly(creator);
            closeQuietly(dropper);
            dropQuietly("DROP SCHEMA IF EXISTS " + schemaName);
        }
    }

    private void assertError(int expectedCode, Runnable action) {
        try {
            action.run();
            fail("expected DbException with error code " + expectedCode);
        } catch (DbException e) {
            assertEquals(e.getMessage(), expectedCode, e.getErrorCode());
        }
    }

    private void dropQuietly(String sql) {
        try {
            executeUpdate(sql);
        } catch (Throwable ignore) {
        }
    }
}
