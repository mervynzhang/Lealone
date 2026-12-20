/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db;

import org.junit.Test;

import com.lealone.db.DbObjectType;
import com.lealone.db.LealoneDatabase;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;

/**
 * Round-12 orphan meta cleanup / object-id reservation and Schema.add isGone
 * resource cleanup regressions.
 */
public class TwelfthRoundTdoRound12Test extends DbObjectTestBase {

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

    private static final class RaceResult {
        Table table;
        int id;
    }

    private RaceResult raceCreateThenDropSchema(String schemaName, String tableName,
            String createSqlTail) {
        dropQuietly("DROP SCHEMA IF EXISTS " + schemaName);
        executeUpdate("CREATE SCHEMA " + schemaName);
        ServerSession creator = newSession();
        ServerSession dropper = newSession();
        try {
            creator.setAutoCommit(false);
            creator.executeUpdateLocal("CREATE TABLE " + schemaName + "." + tableName
                    + createSqlTail);
            Table created = db.findSchema(creator, schemaName).findTableOrView(creator, tableName);
            assertNotNull(created);
            RaceResult result = new RaceResult();
            result.table = created;
            result.id = created.getId();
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
            assertNull(db.findSchema(null, schemaName));
            return result;
        } finally {
            closeQuietly(creator);
            closeQuietly(dropper);
        }
    }

    @Test
    public void orphanMetaIdReservationAndCleanup() {
        String schemaName = "R12_ORPH_S";
        String table = "R12_ORPH_T";
        String other = "R12_ORPH_OTHER_T";
        dropQuietly("DROP TABLE IF EXISTS " + other);
        try {
            RaceResult race = raceCreateThenDropSchema(schemaName, table,
                    "(id int primary key, name varchar)");
            Table orphan = race.table;
            int orphanId = race.id;
            assertTrue("orphan table must be invalidated", orphan.isInvalid());
            assertTrue("orphan table data handler must be removed", db.getDataHandler(orphanId) == db);
            assertTrue("object id must stay reserved while orphan meta row is pending",
                    db.isObjectIdEnabled(orphanId));

            ServerSession s = newSession();
            try {
                s.setAutoCommit(true);
                s.executeUpdateLocal("CREATE TABLE " + other + "(id int)");
                Table otherTable = db.findSchema(s, "PUBLIC").findTableOrView(s, other);
                assertNotNull(otherTable);
                assertTrue("new object must not reuse a reserved orphan id",
                        otherTable.getId() != orphanId);
            } finally {
                closeQuietly(s);
            }

            // Force orphan meta cleanup: row removed first, then the reserved id is released.
            db.flushOrphanMetaRows();
            assertNull("orphan meta row must be removed", db.findMeta(session, orphanId));
            assertFalse("orphan id must be released after meta row removal",
                    db.isObjectIdEnabled(orphanId));
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%"
                    + table + "%'"));
            assertNotNull("new object created before orphan cleanup must keep its meta row",
                    db.findMeta(session, db.findSchema(session, "PUBLIC")
                            .findTableOrView(session, other).getId()));
        } finally {
            dropQuietly("DROP TABLE IF EXISTS " + other);
            dropQuietly("DROP SCHEMA IF EXISTS " + schemaName);
        }
    }

    @Test
    public void orphanMetaOwnershipCheckDoesNotDeleteReusedIdRow() {
        String table = "R12_OWN_T";
        dropQuietly("DROP TABLE IF EXISTS " + table);
        executeUpdate("CREATE TABLE " + table + "(id int)");
        Table live = findTable(table);
        assertNotNull(live);
        int id = live.getId();
        try {
            // Simulate a stale orphan entry for an id now owned by a different object.
            db.scheduleOrphanMetaRowRemoval(id, DbObjectType.TABLE_OR_VIEW,
                    "CREATE CACHED TABLE PUBLIC.SOME_OTHER_TABLE(\"x\" INT)", false);
            db.flushOrphanMetaRows();
            assertNotNull("mismatched orphan cleanup must not delete a new object's meta row",
                    db.findMeta(session, id));
            assertNotNull(findTable(table));
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%"
                    + table + "%'"));
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + table);
        }
        assertNull(db.findMeta(session, id));
        assertFalse("normal drop after mismatch must still release the id",
                db.isObjectIdEnabled(id));
    }

    @Test
    public void schemaAddIsGoneCleansChildrenStorageAndLob() {
        String schemaName = "R12_GONE_S";
        String table = "R12_GONE_T";
        RaceResult race = raceCreateThenDropSchema(schemaName, table,
                "(id int auto_increment primary key, v varchar)");
        Table orphan = race.table;
        int id = race.id;
        // Trigger orphan flush via meta access and verify no table/index/constraint/sequence
        // meta rows or data handlers remain for the abandoned schema.
        db.flushOrphanMetaRows();
        assertNull(db.findMeta(session, id));
        assertFalse(db.isObjectIdEnabled(id));
        assertTrue(orphan.isInvalid());
        assertTrue(db.getDataHandler(id) == db);
        assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%"
                + schemaName + "%'"));
        assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE '%"
                + table + "%'"));
    }

    @Test
    public void detachedSchemaCleanupDoesNotAffectRecreatedSchema() {
        String schemaName = "R12_RECREATE_S";
        String oldTable = "R12_RECREATE_OLD";
        String newTable = "R12_RECREATE_NEW";
        dropQuietly("DROP SCHEMA IF EXISTS " + schemaName);
        executeUpdate("CREATE SCHEMA " + schemaName);
        executeUpdate("CREATE TABLE " + schemaName + "." + oldTable + "(id int primary key)");
        Table old = db.findSchema(session, schemaName).findTableOrView(session, oldTable);
        int oldId = old.getId();
        ServerSession rr = newSession();
        ServerSession ddl = newSession();
        try {
            rr.setTransactionIsolationLevel("REPEATABLE_READ");
            rr.setAutoCommit(false);
            rr.getTransaction();
            assertNotNull(db.findSchema(rr, schemaName).findTableOrView(rr, oldTable));

            ddl.setAutoCommit(true);
            assertEquals(0, ddl.executeUpdateLocal("DROP SCHEMA " + schemaName));
            assertEquals(0, ddl.executeUpdateLocal("CREATE SCHEMA " + schemaName));
            assertEquals(0, ddl.executeUpdateLocal("CREATE TABLE " + schemaName + "." + newTable
                    + "(id int)"));
            Table fresh = db.findSchema(session, schemaName).findTableOrView(session, newTable);
            assertNotNull(fresh);
            int freshId = fresh.getId();

            rr.rollback();
            rr.setAutoCommit(true);
            LealoneDatabase.getInstance().gc(db.getTransactionEngine());
            assertTrue("old dropped table must be invalidated", old.isInvalid());
            assertFalse("old dropped table id must be released", db.isObjectIdEnabled(oldId));
            Schema recreated = db.findSchema(session, schemaName);
            assertNotNull(recreated);
            Table freshAfterGc = recreated.findTableOrView(session, newTable);
            assertNotNull("recreated schema table must survive detached gc", freshAfterGc);
            assertEquals(freshId, freshAfterGc.getId());
            assertNotNull(db.findMeta(session, freshId));
            assertTrue(db.isObjectIdEnabled(freshId));
        } finally {
            closeQuietly(rr);
            closeQuietly(ddl);
            dropQuietly("DROP SCHEMA IF EXISTS " + schemaName);
        }
    }
}
