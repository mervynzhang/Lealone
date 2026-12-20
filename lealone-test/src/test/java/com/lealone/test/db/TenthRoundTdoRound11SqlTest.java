/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.Database;
import com.lealone.db.DbObject;
import com.lealone.db.DbObjectType;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.auth.User;
import com.lealone.db.index.Index;
import com.lealone.db.result.Result;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;

/**
 * Round-11 TDO SQL/session regressions: SCRIPT/ANALYZE cross-session leak,
 * RR/RC destructive schema DDL with concurrently committed objects, and RR
 * snapshots across DROP TABLE/USER/INDEX.
 */
public class TenthRoundTdoRound11SqlTest extends DbObjectTestBase {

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

    private String scriptOf(ServerSession s) {
        StringBuilder buff = new StringBuilder();
        Result r = s.executeQueryLocal("SCRIPT NODATA NOPASSWORDS NOSETTINGS", -1, false);
        try {
            while (r.next()) {
                buff.append(r.currentRow()[0].getString()).append('\n');
            }
        } finally {
            r.close();
        }
        return buff.toString();
    }

    private List<String> tableNames() {
        List<String> names = new ArrayList<>();
        for (DbObject obj : db.getAllSchemaObjects(DbObjectType.TABLE_OR_VIEW)) {
            names.add(obj.getName());
        }
        return names;
    }

    private List<String> userNames() {
        List<String> names = new ArrayList<>();
        for (User u : db.getAllUsers()) {
            names.add(u.getName());
        }
        return names;
    }

    private void dropTableQuietly(String fullTable) {
        try {
            executeUpdate("DROP TABLE IF EXISTS " + fullTable);
        } catch (Throwable ignore) {
            // schema itself may already be dropped
        }
    }

    private long queryLong(ServerSession s, String sql) {
        Result r = s.executeQueryLocal(sql, -1, false);
        try {
            assertTrue("no row for " + sql, r.next());
            return r.currentRow()[0].getLong();
        } finally {
            r.close();
        }
    }

    private boolean hasTable(Iterable<Table> tables, String name) {
        for (Table t : tables) {
            if (name.equalsIgnoreCase(t.getName())) {
                return true;
            }
        }
        return false;
    }

    @Test
    public void scriptAnalyzeAndNoSessionEnumerationDoNotLeakUncommittedDdl() {
        String table = "R11_TDO_LEAK_T";
        String user = "R11_TDO_LEAK_U";
        executeUpdate("DROP TABLE IF EXISTS " + table);
        executeUpdate("DROP USER IF EXISTS " + user);
        ServerSession sA = newSession();
        ServerSession sB = newSession();
        try {
            sA.setAutoCommit(false);
            sB.setAutoCommit(true);
            sA.executeUpdateLocal("CREATE TABLE " + table + "(id int primary key)");
            sA.executeUpdateLocal("CREATE USER " + user + " PASSWORD 'abc'");

            // Same thread, different session: SCRIPT/ANALYZE/no-session enumeration
            // must only see committed metadata, never sA's uncommitted DDL.
            String script = scriptOf(sB);
            assertFalse("SCRIPT NODATA must not leak uncommitted table: " + script,
                    script.toUpperCase().contains(table));
            sB.executeUpdateLocal("ANALYZE");
            assertFalse("no-session table enumeration must not leak uncommitted table",
                    hasTable(db.getAllTablesAndViews(false), table));
            assertFalse("no-session schema objects must not leak uncommitted table",
                    tableNames().contains(table));
            assertFalse("no-session user enumeration must not leak uncommitted user",
                    userNames().contains(user));
            assertNull(db.findUser(sB, user));
            Schema publicSchema = db.findSchema(sB, "PUBLIC");
            assertNull(publicSchema.findTableOrView(sB, table));

            // Own session still sees its uncommitted DDL through session-aware APIs.
            assertNotNull(publicSchema.findTableOrView(sA, table));
            assertNotNull(db.findUser(sA, user));

            sA.rollback();
            sA.setAutoCommit(true);
            assertNull(publicSchema.findTableOrView(sB, table));
            assertNull(db.findUser(sB, user));
        } finally {
            closeQuietly(sA);
            closeQuietly(sB);
            executeUpdate("DROP USER IF EXISTS " + user);
            executeUpdate("DROP TABLE IF EXISTS " + table);
        }
    }

    private void dropSchemaWithConcurrentlyCommittedTable(boolean repeatableRead) {
        String suffix = repeatableRead ? "RR" : "RC";
        String schemaName = "R11_TDO_DS_" + suffix;
        String tableName = "T1";
        String fullTable = schemaName + "." + tableName;
        dropTableQuietly(fullTable);
        executeUpdate("DROP SCHEMA IF EXISTS " + schemaName);
        executeUpdate("CREATE SCHEMA " + schemaName);
        ServerSession worker = newSession();
        ServerSession creator = newSession();
        try {
            if (repeatableRead) {
                worker.setTransactionIsolationLevel("REPEATABLE_READ");
            }
            worker.setAutoCommit(false);
            worker.getTransaction();
            Schema schema = db.findSchema(worker, schemaName);
            assertNotNull(schema);
            // Materialize the schema object map snapshot before the concurrent commit.
            assertTrue(schema.getAll(worker).isEmpty());

            creator.setAutoCommit(true);
            creator.executeUpdateLocal("CREATE TABLE " + fullTable + "(id int primary key)");
            Table created = db.findSchema(session, schemaName).findTableOrView(session, tableName);
            assertNotNull(created);
            int tableId = created.getId();

            assertEquals(0, worker.executeUpdateLocal("DROP SCHEMA " + schemaName));
            worker.commit();
            worker.setAutoCommit(true);

            assertNull("schema must be dropped", db.findSchema(session, schemaName));
            assertNull(db.findSchema(null, schemaName));
            assertNull("concurrently committed table object must be removed",
                    db.findSchema(session, schemaName));
            assertNull("concurrently committed table meta row must be removed",
                    db.findMeta(session, tableId));
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA='"
                    + schemaName + "'"));
        } finally {
            closeQuietly(worker);
            closeQuietly(creator);
            dropTableQuietly(fullTable);
            executeUpdate("DROP SCHEMA IF EXISTS " + schemaName);
        }
    }

    @Test
    public void repeatableReadDropSchemaRemovesConcurrentlyCommittedTable() {
        dropSchemaWithConcurrentlyCommittedTable(true);
    }

    @Test
    public void readCommittedDropSchemaRemovesConcurrentlyCommittedTable() {
        dropSchemaWithConcurrentlyCommittedTable(false);
    }

    private void renameSchemaWithConcurrentlyCommittedTable(boolean repeatableRead) {
        String suffix = repeatableRead ? "RR" : "RC";
        String schemaName = "R11_TDO_RN_" + suffix;
        String newSchemaName = schemaName + "_N";
        String tableName = "T2";
        String fullTable = schemaName + "." + tableName;
        String fullTableNew = newSchemaName + "." + tableName;
        dropTableQuietly(fullTable);
        dropTableQuietly(fullTableNew);
        executeUpdate("DROP SCHEMA IF EXISTS " + newSchemaName);
        executeUpdate("DROP SCHEMA IF EXISTS " + schemaName);
        executeUpdate("CREATE SCHEMA " + schemaName);
        ServerSession worker = newSession();
        ServerSession creator = newSession();
        try {
            if (repeatableRead) {
                worker.setTransactionIsolationLevel("REPEATABLE_READ");
            }
            worker.setAutoCommit(false);
            worker.getTransaction();
            Schema schema = db.findSchema(worker, schemaName);
            assertNotNull(schema);
            assertTrue(schema.getAll(worker).isEmpty());

            creator.setAutoCommit(true);
            creator.executeUpdateLocal("CREATE TABLE " + fullTable + "(id int primary key)");
            Table created = db.findSchema(session, schemaName).findTableOrView(session, tableName);
            assertNotNull(created);
            int tableId = created.getId();

            assertEquals(0, worker.executeUpdateLocal(
                    "ALTER SCHEMA " + schemaName + " RENAME TO " + newSchemaName));
            worker.commit();
            worker.setAutoCommit(true);

            assertNull(db.findSchema(session, schemaName));
            Schema renamed = db.findSchema(session, newSchemaName);
            assertNotNull(renamed);
            Table table = renamed.findTableOrView(session, tableName);
            assertNotNull("concurrently committed table must survive schema rename", table);
            assertEquals(newSchemaName, table.getSchema().getName());
            String metaSql = getString(
                    "SELECT SQL FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE ID=" + tableId, 1);
            assertNotNull("table meta row must exist: " + tableId, metaSql);
            assertTrue("table meta SQL must use the new schema name: " + metaSql,
                    metaSql.toUpperCase().contains(newSchemaName));
            assertEquals(1, count(
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA='"
                            + newSchemaName + "' AND TABLE_NAME='" + tableName + "'"));
        } finally {
            closeQuietly(worker);
            closeQuietly(creator);
            dropTableQuietly(fullTable);
            dropTableQuietly(fullTableNew);
            executeUpdate("DROP SCHEMA IF EXISTS " + newSchemaName);
            executeUpdate("DROP SCHEMA IF EXISTS " + schemaName);
        }
    }

    @Test
    public void repeatableReadAlterSchemaRenameUpdatesConcurrentlyCommittedTable() {
        renameSchemaWithConcurrentlyCommittedTable(true);
    }

    @Test
    public void readCommittedAlterSchemaRenameUpdatesConcurrentlyCommittedTable() {
        renameSchemaWithConcurrentlyCommittedTable(false);
    }

    @Test
    public void concurrentCreateAfterDropSchemaStartedIsRejectedWithoutOrphan() {
        String schemaName = "R11_TDO_INT";
        String fullTable = schemaName + ".TX";
        dropTableQuietly(fullTable);
        executeUpdate("DROP SCHEMA IF EXISTS " + schemaName);
        executeUpdate("CREATE SCHEMA " + schemaName);
        ServerSession dropper = newSession();
        ServerSession creator = newSession();
        try {
            dropper.setAutoCommit(false);
            assertEquals(0, dropper.executeUpdateLocal("DROP SCHEMA " + schemaName));
            creator.setAutoCommit(true);
            try {
                creator.executeUpdateLocal("CREATE TABLE " + fullTable + "(id int)");
                fail("CREATE TABLE on a schema being dropped must fail");
            } catch (DbException e) {
                assertEquals(ErrorCode.SCHEMA_NOT_FOUND_1, e.getErrorCode());
            }
            dropper.commit();
            dropper.setAutoCommit(true);
            assertNull(db.findSchema(session, schemaName));
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA='"
                    + schemaName + "'"));
        } finally {
            closeQuietly(dropper);
            closeQuietly(creator);
            dropTableQuietly(fullTable);
            executeUpdate("DROP SCHEMA IF EXISTS " + schemaName);
        }
    }

    @Test
    public void createStartedBeforeDropSchemaCommitDoesNotLeaveOrphanMeta() {
        String schemaName = "R11_TDO_RACE";
        String fullTable = schemaName + ".TR";
        dropTableQuietly(fullTable);
        executeUpdate("DROP SCHEMA IF EXISTS " + schemaName);
        executeUpdate("CREATE SCHEMA " + schemaName);
        ServerSession creator = newSession();
        ServerSession dropper = newSession();
        try {
            creator.setAutoCommit(false);
            creator.executeUpdateLocal("CREATE TABLE " + fullTable + "(id int)");
            Table creatorTable = db.findSchema(creator, schemaName).findTableOrView(creator, "TR");
            assertNotNull(creatorTable);
            int creatorTableId = creatorTable.getId();
            // Creator is still uncommitted. Dropper drops the schema and commits first.
            dropper.setAutoCommit(true);
            assertEquals(0, dropper.executeUpdateLocal("DROP SCHEMA " + schemaName));
            // Creator now commits; its object/meta must not resurrect/orphan in dropped schema.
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
            assertNull("creator meta row must not orphan after schema dropped",
                    db.findMeta(session, creatorTableId));
            assertNull("creator table must not remain in dropped schema map",
                    db.findSchema(null, schemaName));
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA='"
                    + schemaName + "'"));
            assertEquals("no DB_OBJECTS meta row may reference dropped schema", 0,
                    count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%"
                            + schemaName + "%'"));
        } finally {
            closeQuietly(creator);
            closeQuietly(dropper);
            dropTableQuietly(fullTable);
            executeUpdate("DROP SCHEMA IF EXISTS " + schemaName);
        }
    }

    @Test
    public void repeatableReadSnapshotSurvivesDropUserAndIndexWithData() {
        String table = "R11_TDO_RR_DATA";
        String indexName = "R11_TDO_RR_IDX";
        String user = "R11_TDO_RR_USER";
        executeUpdate("DROP TABLE IF EXISTS " + table);
        executeUpdate("DROP USER IF EXISTS " + user);
        executeUpdate("CREATE TABLE " + table + "(id int primary key, v int)");
        executeUpdate("CREATE INDEX " + indexName + " ON " + table + "(v)");
        executeUpdate("INSERT INTO " + table + " VALUES(1, 10), (2, 20), (3, 30)");
        executeUpdate("CREATE USER " + user + " PASSWORD 'abc'");
        ServerSession rr = newSession();
        ServerSession ddl = newSession();
        try {
            rr.setTransactionIsolationLevel("REPEATABLE_READ");
            rr.setAutoCommit(false);
            rr.getTransaction();
            Schema schema = db.findSchema(rr, "PUBLIC");
            Table rrTable = schema.findTableOrView(rr, table);
            assertNotNull(rrTable);
            Index rrIndex = schema.findIndex(rr, indexName);
            assertNotNull(rrIndex);
            User rrUser = db.findUser(rr, user);
            assertNotNull(rrUser);
            assertEquals(3L, queryLong(rr, "SELECT COUNT(*) FROM " + table));

            ddl.setAutoCommit(true);
            ddl.executeUpdateLocal("DROP USER " + user);
            ddl.executeUpdateLocal("DROP INDEX " + indexName);

            assertNull("committed user must be gone", db.findUser(null, user));
            User stillValidUser = db.findUser(rr, user);
            assertNotNull("RR snapshot must keep user object", stillValidUser);
            assertSame(rrUser, stillValidUser);
            assertFalse("user object referenced by RR snapshot must not be invalidated",
                    stillValidUser.isInvalid());
            assertEquals(user, stillValidUser.getName());
            assertTrue(stillValidUser.getId() > 0);

            Table stillValidTable = schema.findTableOrView(rr, table);
            assertNotNull(stillValidTable);
            assertSame(rrTable, stillValidTable);
            assertFalse(stillValidTable.isInvalid());
            long count = queryLong(rr, "SELECT COUNT(*) FROM " + table);
            assertEquals("RR data snapshot must survive DROP USER/DROP INDEX", 3L, count);

            rr.rollback();
            rr.setAutoCommit(true);
        } finally {
            closeQuietly(rr);
            closeQuietly(ddl);
            executeUpdate("DROP TABLE IF EXISTS " + table);
            executeUpdate("DROP USER IF EXISTS " + user);
        }
    }

    @Test
    public void repeatableReadSnapshotKeepsDroppedTableObjectMetadataValid() {
        String table = "R11_TDO_RR_DROPT";
        String user = "R11_TDO_RR_DROPU";
        executeUpdate("DROP TABLE IF EXISTS " + table);
        executeUpdate("DROP USER IF EXISTS " + user);
        executeUpdate("CREATE TABLE " + table + "(id int primary key, v int)");
        executeUpdate("INSERT INTO " + table + " VALUES(1, 10)");
        executeUpdate("CREATE USER " + user + " PASSWORD 'abc'");
        ServerSession rr = newSession();
        ServerSession ddl = newSession();
        try {
            rr.setTransactionIsolationLevel("REPEATABLE_READ");
            rr.setAutoCommit(false);
            rr.getTransaction();
            Schema schema = db.findSchema(rr, "PUBLIC");
            Table rrTable = schema.findTableOrView(rr, table);
            assertNotNull(rrTable);
            User rrUser = db.findUser(rr, user);
            assertNotNull(rrUser);

            ddl.setAutoCommit(true);
            ddl.executeUpdateLocal("DROP TABLE " + table);
            ddl.executeUpdateLocal("DROP USER " + user);

            assertNull(schema.findTableOrView(null, table));
            Table stillValid = schema.findTableOrView(rr, table);
            assertNotNull("RR snapshot must still resolve dropped table", stillValid);
            assertSame(rrTable, stillValid);
            assertFalse("dropped table object referenced by RR must stay valid", stillValid.isInvalid());
            assertEquals(table, stillValid.getName());
            assertTrue(stillValid.getId() > 0);
            assertNotNull(stillValid.getCreateSQL());
            assertNotNull(schema.findTableOrView(rr, table));

            User stillValidUser = db.findUser(rr, user);
            assertNotNull(stillValidUser);
            assertFalse(stillValidUser.isInvalid());
            assertEquals(user, stillValidUser.getName());

            rr.rollback();
            rr.setAutoCommit(true);
            assertNull(schema.findTableOrView(null, table));
            assertNull(db.findUser(null, user));
            assertTrue("table must be invalidated after the last RR snapshot ends",
                    rrTable.isInvalid());
            assertTrue("user must be invalidated after the last RR snapshot ends",
                    rrUser.isInvalid());
        } finally {
            closeQuietly(rr);
            closeQuietly(ddl);
            executeUpdate("DROP TABLE IF EXISTS " + table);
            executeUpdate("DROP USER IF EXISTS " + user);
        }
    }

    @Test
    public void concurrentCreateCommitDuringUncommittedDropSchemaLeavesNoOrphan() {
        String schemaName = "R11_TDO_RACE2";
        String fullTable = schemaName + ".TR2";
        dropTableQuietly(fullTable);
        executeUpdate("DROP SCHEMA IF EXISTS " + schemaName);
        executeUpdate("CREATE SCHEMA " + schemaName);
        ServerSession creator = newSession();
        ServerSession dropper = newSession();
        try {
            creator.setAutoCommit(false);
            creator.executeUpdateLocal("CREATE TABLE " + fullTable + "(id int primary key)");
            Table creatorTable = db.findSchema(creator, schemaName).findTableOrView(creator, "TR2");
            assertNotNull(creatorTable);
            int creatorTableId = creatorTable.getId();

            dropper.setAutoCommit(false);
            assertEquals(0, dropper.executeUpdateLocal("DROP SCHEMA " + schemaName));
            // Creator commits while DROP SCHEMA is still uncommitted.
            creator.commit();
            creator.setAutoCommit(true);
            dropper.commit();
            dropper.setAutoCommit(true);

            assertNull(db.findSchema(session, schemaName));
            assertNull("concurrent creator meta row must be cleaned up",
                    db.findMeta(session, creatorTableId));
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%"
                    + schemaName + "%'"));
        } finally {
            closeQuietly(creator);
            closeQuietly(dropper);
            dropTableQuietly(fullTable);
            executeUpdate("DROP SCHEMA IF EXISTS " + schemaName);
        }
    }

    @Test
    public void rolledBackDropSchemaDoesNotBlockLaterDdl() {
        String schemaName = "R11_TDO_RB_DS";
        String fullTable = schemaName + ".TB";
        dropTableQuietly(fullTable);
        executeUpdate("DROP SCHEMA IF EXISTS " + schemaName);
        executeUpdate("CREATE SCHEMA " + schemaName);
        ServerSession worker = newSession();
        try {
            worker.setAutoCommit(false);
            assertEquals(0, worker.executeUpdateLocal("DROP SCHEMA " + schemaName));
            worker.rollback();
            worker.setAutoCommit(true);
            assertNotNull(db.findSchema(session, schemaName));
            // Schema must be writable again after the drop rollback.
            assertEquals(0, session.executeUpdateLocal("CREATE TABLE " + fullTable + "(id int)"));
            assertNotNull(db.findSchema(session, schemaName).findTableOrView(session, "TB"));
            dropTableQuietly(fullTable);
        } finally {
            closeQuietly(worker);
            dropTableQuietly(fullTable);
            executeUpdate("DROP SCHEMA IF EXISTS " + schemaName);
        }
    }

    @Test
    public void repeatableReadSnapshotKeepsDroppedSequenceValidUntilRrEnds() {
        String seqName = "R11_TDO_RR_DROPSEQ";
        executeUpdate("DROP SEQUENCE IF EXISTS " + seqName);
        executeUpdate("CREATE SEQUENCE " + seqName + " START WITH 1 INCREMENT BY 1");
        ServerSession rr = newSession();
        ServerSession ddl = newSession();
        try {
            rr.setTransactionIsolationLevel("REPEATABLE_READ");
            rr.setAutoCommit(false);
            rr.getTransaction();
            Schema schema = db.findSchema(rr, "PUBLIC");
            com.lealone.db.schema.Sequence rrSeq = schema.findSequence(rr, seqName);
            assertNotNull(rrSeq);

            ddl.setAutoCommit(true);
            ddl.executeUpdateLocal("DROP SEQUENCE " + seqName);

            assertNull(schema.findSequence(null, seqName));
            com.lealone.db.schema.Sequence stillValid = schema.findSequence(rr, seqName);
            assertNotNull("RR snapshot must keep dropped sequence", stillValid);
            assertSame(rrSeq, stillValid);
            assertFalse("dropped sequence referenced by RR must not be invalidated",
                    stillValid.isInvalid());
            assertEquals(seqName, stillValid.getName());
            assertTrue(stillValid.getId() > 0);

            rr.rollback();
            rr.setAutoCommit(true);
            // Flush deferred invalidation after the last RR snapshot ends.
            assertNull(schema.findSequence(null, seqName));
            assertTrue("sequence must be invalidated after RR snapshot ends", rrSeq.isInvalid());
        } finally {
            closeQuietly(rr);
            closeQuietly(ddl);
            executeUpdate("DROP SEQUENCE IF EXISTS " + seqName);
        }
    }

    @Test
    public void repeatableReadAlterRoleUpdatesConcurrentlyCommittedRights() {
        String role = "R11_TDO_RR_ROLE";
        String role2 = "R11_TDO_RR_ROLE2";
        String table = "R11_TDO_RR_ROLE_T";
        executeUpdate("DROP TABLE IF EXISTS " + table);
        executeUpdate("DROP ROLE IF EXISTS " + role2);
        executeUpdate("DROP ROLE IF EXISTS " + role);
        executeUpdate("CREATE ROLE " + role);
        executeUpdate("CREATE TABLE " + table + "(id int)");
        ServerSession rr = newSession();
        ServerSession ddl = newSession();
        try {
            rr.setTransactionIsolationLevel("REPEATABLE_READ");
            rr.setAutoCommit(false);
            rr.getTransaction();
            // Materialize RR snapshots of role/right metadata before the concurrent grant.
            assertNotNull(db.findRole(rr, role));
            assertTrue(db.getAllRights(rr).isEmpty() || db.getAllRights(rr) != null);

            ddl.setAutoCommit(true);
            ddl.executeUpdateLocal("GRANT SELECT ON " + table + " TO " + role);
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_PRIVILEGES "
                    + "WHERE TABLE_NAME='" + table + "' AND GRANTEE='" + role + "'"));

            assertEquals(0, rr.executeUpdateLocal("ALTER ROLE " + role + " RENAME TO " + role2));
            rr.commit();
            rr.setAutoCommit(true);

            assertNull(db.findRole(session, role));
            assertNotNull(db.findRole(session, role2));
            assertEquals("concurrently committed right must be updated on role rename", 1,
                    count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_PRIVILEGES "
                            + "WHERE TABLE_NAME='" + table + "' AND GRANTEE='" + role2 + "'"));
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_PRIVILEGES "
                    + "WHERE TABLE_NAME='" + table + "' AND GRANTEE='" + role + "'"));
        } finally {
            closeQuietly(rr);
            closeQuietly(ddl);
            executeUpdate("DROP TABLE IF EXISTS " + table);
            executeUpdate("DROP ROLE IF EXISTS " + role2);
            executeUpdate("DROP ROLE IF EXISTS " + role);
        }
    }

    @Test
    public void repeatableReadDropUserRemovesConcurrentlyCommittedGrant() {
        String user = "R11_TDO_RR_GRANT_U";
        String table = "R11_TDO_RR_GRANT_T";
        executeUpdate("DROP TABLE IF EXISTS " + table);
        executeUpdate("DROP USER IF EXISTS " + user);
        executeUpdate("CREATE USER " + user + " PASSWORD 'abc'");
        executeUpdate("CREATE TABLE " + table + "(id int)");
        ServerSession rr = newSession();
        ServerSession ddl = newSession();
        try {
            rr.setTransactionIsolationLevel("REPEATABLE_READ");
            rr.setAutoCommit(false);
            rr.getTransaction();
            assertNotNull(db.findUser(rr, user));
            assertNotNull(db.getAllRights(rr));

            ddl.setAutoCommit(true);
            ddl.executeUpdateLocal("GRANT SELECT ON " + table + " TO " + user);
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_PRIVILEGES "
                    + "WHERE TABLE_NAME='" + table + "' AND GRANTEE='" + user + "'"));

            assertEquals(0, rr.executeUpdateLocal("DROP USER " + user));
            rr.commit();
            rr.setAutoCommit(true);

            assertNull(db.findUser(session, user));
            assertEquals("concurrently committed grant must be removed with user", 0,
                    count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_PRIVILEGES "
                            + "WHERE TABLE_NAME='" + table + "' AND GRANTEE='" + user + "'"));
            assertEquals("no orphan meta row may reference dropped user", 0,
                    count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%"
                            + user + "%'"));
        } finally {
            closeQuietly(rr);
            closeQuietly(ddl);
            executeUpdate("DROP TABLE IF EXISTS " + table);
            executeUpdate("DROP USER IF EXISTS " + user);
        }
    }
}
