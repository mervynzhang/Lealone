/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.Database;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.index.Cursor;
import com.lealone.db.index.Index;
import com.lealone.db.row.Row;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueString;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Seventh-round audit regressions for split page meta versions, inference,
 * relocation evidence, primary key rollback, stacked CHANGE TYPE rollback,
 * hash index idempotence and row-version tracking cleanup.
 */
public class SeventhRoundDdlLayoutAuditFixTest extends SqlAssertTestBase {

    private int count(String sql) {
        return ((Number) queryObject(sql)).intValue();
    }

    private ServerSession serverSession() {
        return (ServerSession) ((JdbcConnection) conn).getSession();
    }

    private Table table(String name) {
        ServerSession session = serverSession();
        Database db = session.getDatabase();
        Schema schema = db.getSchema(session, "PUBLIC");
        return schema.getTableOrView(session, name);
    }

    private Map<String, Long> rowKeysByStringColumn(String tableName) {
        ServerSession session = serverSession();
        Table t = table(tableName);
        Map<String, Long> keys = new HashMap<>();
        Index scan = t.getScanIndex(session);
        Cursor cursor = scan.find(session, null, null);
        while (cursor.next()) {
            Row row = cursor.get();
            if (row == null || row.getColumns() == null) {
                continue;
            }
            Value v = row.getValue(0);
            if (v == null) {
                continue;
            }
            keys.put(v.getString(), Long.valueOf(row.getKey()));
        }
        return keys;
    }

    private void checkpointAndGc(String tableName) throws Exception {
        ServerSession session = serverSession();
        session.getDatabase().checkpoint(true);
        Object raw = ((com.lealone.db.index.standard.StandardPrimaryIndex) table(tableName)
                .getScanIndex(session)).getDataMap().getRawMap();
        Method fullGc = raw.getClass().getMethod("fullGc");
        fullGc.invoke(raw);
    }

    @Test
    public void splitPagesPropagateLayoutVersionAndInferTargetVersion() throws Exception {
        String t = "sr7_split_meta";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t
                    + "(id int primary key, s varchar(120)) PARAMETERS(page_size='4k')");
            StringBuilder sql = new StringBuilder("INSERT INTO " + t + " VALUES");
            for (int i = 0; i < 1200; i++) {
                if (i > 0) {
                    sql.append(',');
                }
                sql.append('(').append(i).append(",'v").append(i)
                        .append("0123456789012345678901234567890123456789')");
            }
            executeUpdate(sql.toString());
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN c int DEFAULT 5 AFTER id");
            assertQueryEquals(1200, "SELECT COUNT(*) FROM " + t + " WHERE c = 5");
            ServerSession session = serverSession();
            session.getDatabase().checkpoint(true);
            StringBuilder more = new StringBuilder("INSERT INTO " + t + " VALUES");
            for (int i = 0; i < 300; i++) {
                if (i > 0) {
                    more.append(',');
                }
                more.append('(').append(5000 + i).append(",5,'x").append(i)
                        .append("0123456789012345678901234567890123456789')");
            }
            executeUpdate(more.toString());
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN d int DEFAULT 9");
            assertQueryEquals(1500, "SELECT COUNT(*) FROM " + t + " WHERE c = 5 AND d = 9");
            assertQueryEquals(300, "SELECT COUNT(*) FROM " + t + " WHERE s LIKE 'x%'");
            assertQueryEquals("x00123456789012345678901234567890123456789",
                    "SELECT s FROM " + t + " WHERE id = 5000");
            checkpointAndGc(t);
            assertQueryEquals(1500, "SELECT COUNT(*) FROM " + t + " WHERE c = 5 AND d = 9");
            assertQueryEquals(300, "SELECT COUNT(*) FROM " + t + " WHERE s LIKE 'x%'");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void relocationPreservesRowVersionEvidenceAcrossRollback() {
        String t = "sr7_stale_meta";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(10))");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'one')");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN b int DEFAULT 7");
            executeUpdate("INSERT INTO " + t + " VALUES(2,'two',9)");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t);
            executeUpdate("INSERT INTO " + t + " VALUES(2,'two')");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN b int DEFAULT 7");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE b = 7");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void primaryKeyFlagRestoredOnRollbackAfterDropAndAdd() {
        String t = "sr7_pk_rb";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(a int, CONSTRAINT sr7_pk_rb_c PRIMARY KEY(a))");
            executeUpdate("INSERT INTO " + t + " VALUES(1)");
            Table table = table(t);
            Column a = table.getColumn("A");
            assertTrue(a.isPrimaryKey());
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE " + t + " DROP CONSTRAINT sr7_pk_rb_c");
            executeUpdate("ALTER TABLE " + t + " ADD CONSTRAINT sr7_pk_rb_c2 PRIMARY KEY(a)");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertTrue("primaryKey flag must be restored on rollback",
                    table.getColumn("A").isPrimaryKey());
            assertTrue(a.isPrimaryKey());
            assertNotNull(table.findPrimaryKey());
            assertSqlFails("INSERT INTO " + t + " VALUES(1)", ErrorCode.DUPLICATE_KEY_1);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void stackedChangeTypeRollbackMapsSnapshotsByColumnIdentity() {
        String t = "sr7_type_stack";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(a varchar(10), b varchar(10))");
            executeUpdate("INSERT INTO " + t + " VALUES('01','keep')");

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN b");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t);
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals("01", "SELECT a FROM " + t);
            assertQueryEquals("keep", "SELECT b FROM " + t);

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN b");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t);
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals("01", "SELECT a FROM " + t);
            assertQueryEquals("keep", "SELECT b FROM " + t);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a = '01' AND b = 'keep'");

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN c int DEFAULT 5 BEFORE a");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
            assertQueryEquals(1,
                    "SELECT COUNT(*) FROM " + t + " WHERE c = 5 AND a = 1 AND b = 'keep'");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals("01", "SELECT a FROM " + t);
            assertQueryEquals("keep", "SELECT b FROM " + t);
            assertQueryEquals(0, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'SR7_TYPE_STACK' AND COLUMN_NAME = 'C'");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void hashIndexUpdatesAreIdempotentOwnedAndNullSafe() {
        String t = "sr7_hash_idem";
        String u = "sr7_hash_own";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("DROP TABLE IF EXISTS " + u);
        try {
            executeUpdate("CREATE TABLE " + t + "(s varchar(10))");
            executeUpdate("CREATE HASH INDEX sr7_hash_idem_idx ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES('1'),('2')");
            Table table = table(t);
            Map<String, Long> keys = rowKeysByStringColumn(t);
            long key1 = keys.get("1").longValue();
            ServerSession session = serverSession();
            Value v1 = ValueString.get("1");
            Value v2 = ValueString.get("2");
            Value missing = ValueString.get("missing");

            // Missing remove key must not NPE.
            table.updateSecondaryIndexKeys(session, key1, new Value[] { missing },
                    new Value[] { v1 }, false);
            // Repeated add of the same row/key must not ingest duplicates, and
            // another row's key must not be removed.
            table.updateSecondaryIndexKeys(session, key1, new Value[] { v2 },
                    new Value[] { v1 }, false);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s = '1'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s = '2'");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);

            // Removing a key twice stays idempotent and null-safe.
            table.updateSecondaryIndexKeys(session, key1, new Value[] { v1 }, null, false);
            table.updateSecondaryIndexKeys(session, key1, new Value[] { v1 }, null, false);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s = '2'");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);

            executeUpdate("CREATE TABLE " + u + "(s varchar(10))");
            executeUpdate("CREATE UNIQUE HASH INDEX sr7_hash_own_idx ON " + u + "(s)");
            executeUpdate("INSERT INTO " + u + " VALUES('1'),('2')");
            Table uniqueTable = table(u);
            Map<String, Long> uniqueKeys = rowKeysByStringColumn(u);
            long uniqueKey1 = uniqueKeys.get("1").longValue();
            // Row 1 must not be allowed to remove row 2's unique hash entry.
            uniqueTable.updateSecondaryIndexKeys(session, uniqueKey1,
                    new Value[] { v2 }, null, false);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + u + " WHERE s = '2'");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + u);
            assertSqlFails("INSERT INTO " + u + " VALUES('2')", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + u);
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void fkAddColumnValidationUsesPerTableTargetColumnCount() throws Exception {
        String p = "sr7_fk_p";
        String c = "sr7_fk_c";
        executeUpdate("DROP TABLE IF EXISTS " + c);
        executeUpdate("DROP TABLE IF EXISTS " + p);
        try {
            executeUpdate("CREATE TABLE " + p
                    + "(a int, id varchar(20) primary key, s varchar(120)) PARAMETERS(page_size='4k')");
            String pad = "0123456789012345678901234567890123456789";
            StringBuilder sql = new StringBuilder("INSERT INTO " + p + " VALUES");
            for (int i = 0; i < 300; i++) {
                if (i > 0) {
                    sql.append(',');
                }
                sql.append("(1,'k").append(10000 + i).append("','v").append(i).append(pad)
                        .append("')");
            }
            executeUpdate(sql.toString());
            executeUpdate("ALTER TABLE " + p + " DROP COLUMN a");
            assertQueryEquals(300, "SELECT COUNT(*) FROM " + p);
            ServerSession session = serverSession();
            session.getDatabase().checkpoint(true);
            StringBuilder more = new StringBuilder("INSERT INTO " + p + " VALUES");
            for (int i = 0; i < 100; i++) {
                if (i > 0) {
                    more.append(',');
                }
                more.append("('k").append(50000 + i).append("','x").append(i).append(pad)
                        .append("')");
            }
            executeUpdate(more.toString());
            checkpointAndGc(p);
            executeUpdate("CREATE TABLE " + c + "(a int)");
            executeUpdate("INSERT INTO " + c + " VALUES(1)");
            executeUpdate("ALTER TABLE " + c
                    + " ADD COLUMN r varchar(20) DEFAULT 'k50000' REFERENCES " + p + "(id)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + c + " WHERE r = 'k50000'");
            assertQueryEquals(400, "SELECT COUNT(*) FROM " + p);
            assertQueryEquals(100, "SELECT COUNT(*) FROM " + p + " WHERE s LIKE 'x%'");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + c);
            executeUpdate("DROP TABLE IF EXISTS " + p);
        }
    }

    @Test
    public void rowMetaVersionsMapIsBoundedAndCleanedUp() throws Exception {
        String t = "sr7_meta_map";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, v varchar(10))");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'a'),(2,'b')");
            Table table = table(t);
            Field field = Table.class.getDeclaredField("rowMetaVersions");
            field.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<Long, Integer> map = (Map<Long, Integer>) field.get(table);
            assertTrue("version 0 rows must not populate rowMetaVersions", map.isEmpty());

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN c int DEFAULT 5");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);
            assertFalse("materialized rows should be tracked", map.isEmpty());
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertTrue("rollback must clean converted row versions", map.isEmpty());

            executeUpdate("ALTER TABLE " + t + " ADD COLUMN c int DEFAULT 5");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);
            assertFalse(map.isEmpty());
            executeUpdate("DELETE FROM " + t + " WHERE id = 1");
            assertTrue("delete must clean deleted row version", !map.containsKey(1L));
            executeUpdate("DELETE FROM " + t);
            assertTrue("delete must clean all deleted row versions", map.isEmpty());

            Method record = Table.class.getDeclaredMethod("recordRowMetaVersion", long.class,
                    int.class);
            record.setAccessible(true);
            for (int i = 0; i < 20000; i++) {
                record.invoke(table, Long.valueOf(1000000L + i), Integer.valueOf(1));
            }
            assertTrue("rowMetaVersions must be bounded, size=" + map.size(),
                    map.size() <= 16384);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void rowMetaVersionsTransferOnPrimaryKeyChange() throws Exception {
        String t = "sr7_meta_key";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, v varchar(10))");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'a')");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN c int DEFAULT 5");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE c = 5");
            Table table = table(t);
            Field field = Table.class.getDeclaredField("rowMetaVersions");
            field.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<Long, Integer> map = (Map<Long, Integer>) field.get(table);
            assertTrue(map.containsKey(1L));
            executeUpdate("UPDATE " + t + " SET id = 10 WHERE id = 1");
            assertFalse("old row key version entry must be removed", map.containsKey(1L));
            assertTrue("new row key version entry must be transferred", map.containsKey(10L));
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE id = 10 AND c = 5");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
