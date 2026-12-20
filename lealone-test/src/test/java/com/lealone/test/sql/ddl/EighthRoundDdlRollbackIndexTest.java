/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.Database;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.index.Cursor;
import com.lealone.db.index.Index;
import com.lealone.db.index.hash.NonUniqueHashIndex;
import com.lealone.db.row.Row;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueString;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Eighth-round regressions for stacked DROP COLUMN rollback (snapshot column
 * identities), transaction-aware rowMetaVersions cleanup, non-unique hash
 * index direct remove/ownership safety, and Table.sequences dedupe.
 */
public class EighthRoundDdlRollbackIndexTest extends SqlAssertTestBase {

    private ServerSession serverSession() {
        return (ServerSession) ((JdbcConnection) conn).getSession();
    }

    private Table table(String name) {
        ServerSession session = serverSession();
        Database db = session.getDatabase();
        Schema schema = db.getSchema(session, "PUBLIC");
        return schema.getTableOrView(session, name);
    }

    @SuppressWarnings("unchecked")
    private Map<Long, Integer> metaMap(Table t) throws Exception {
        Field field = Table.class.getDeclaredField("rowMetaVersions");
        field.setAccessible(true);
        return (Map<Long, Integer>) field.get(t);
    }

    private List<Row> rowsWithoutAlter(Table t) {
        ServerSession session = serverSession();
        int savedVersion = t.getVersion();
        t.setVersion(0);
        List<Row> rows = new ArrayList<>();
        try {
            Cursor cursor = t.getScanIndex(session).find(session, null, null);
            while (cursor.next()) {
                Row row = cursor.get();
                if (row != null && row.getColumns() != null) {
                    rows.add(row);
                }
            }
        } finally {
            t.setVersion(savedVersion);
        }
        return rows;
    }

    @Test
    public void stackedDropColumnRollbackUsesColumnIdentities() {
        String t = "E8_DROP_RB";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int, b int, c int)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,11,22,33),(2,12,24,36)");
            executeUpdate("SET AUTOCOMMIT FALSE");
            // No read between the two DROPs: the snapshot taken by the second
            // DROP still has the v0 layout [id,a,b,c], while its oldColumns
            // layout is [id,b,c]; snapshot.columns[2] would be b, not c.
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN a");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN c");
            assertQueryEquals(46, "SELECT SUM(b) FROM " + t);
            Table table = table(t);
            for (Row row : rowsWithoutAlter(table)) {
                assertEquals("rows must be materialized to the dropped layout", 2,
                        row.getColumns().length);
            }
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals("11:22:33", "SELECT a || ':' || b || ':' || c FROM " + t
                    + " WHERE id=1");
            assertQueryEquals("12:24:36", "SELECT a || ':' || b || ':' || c FROM " + t
                    + " WHERE id=2");
            assertEquals(4, ((Number) queryObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME='E8_DROP_RB'")).intValue());
            for (Row row : rowsWithoutAlter(table)) {
                assertEquals("rollback must restore the v0 layout", 4,
                        row.getColumns().length);
            }
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void stackedDropRollbackAfterIntermediateMaterialization() {
        String t = "E8_DROP_RB_MID";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int, b int, c int)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,11,22,33),(2,12,24,36)");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN a");
            assertEquals(46, ((Number) queryObject("SELECT SUM(b) FROM " + t)).intValue());
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN c");
            assertEquals(46, ((Number) queryObject("SELECT SUM(b) FROM " + t)).intValue());
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals("11:22:33", "SELECT a || ':' || b || ':' || c FROM " + t
                    + " WHERE id=1");
            assertQueryEquals("12:24:36", "SELECT a || ':' || b || ':' || c FROM " + t
                    + " WHERE id=2");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void stackedDropAddDropRollbackWithReusedColumnName() {
        String t = "E8_DROP_ADD_REUSE";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(20), b int)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'one',11),(2,'two',NULL)");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN b");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN b int DEFAULT 7");
            assertQueryEquals(14, "SELECT SUM(b) FROM " + t);
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN b");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE a IS NOT NULL");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(11, "SELECT b FROM " + t + " WHERE id=1");
            assertQueryNull("SELECT b FROM " + t + " WHERE id=2");
            assertEquals(3, ((Number) queryObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME='E8_DROP_ADD_REUSE'")).intValue());
            Table table = table(t);
            for (Row row : rowsWithoutAlter(table)) {
                assertEquals("reused column identity must restore 3-column layout", 3,
                        row.getColumns().length);
            }
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void rowMetaVersionsRestoreOnTransactionRollback() throws Exception {
        String t = "E8_META_TX_RB";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, v varchar(10))");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'a'),(2,'b')");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN c int DEFAULT 5");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE c=5");
            Table table = table(t);
            Map<Long, Integer> map = metaMap(table);
            assertTrue(map.containsKey(1L));
            assertTrue(map.containsKey(2L));

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("UPDATE " + t + " SET id=10 WHERE id=1");
            assertTrue("new key tracked", map.containsKey(10L));
            assertFalse("old key cleared", map.containsKey(1L));
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertTrue("update rollback restores old key", map.containsKey(1L));
            assertFalse("update rollback removes new key", map.containsKey(10L));
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE c=5");

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("DELETE FROM " + t + " WHERE id=1");
            assertFalse("delete clears map entry", map.containsKey(1L));
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertTrue("delete rollback restores map entry", map.containsKey(1L));
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE c=5");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void rowMetaVersionsSurviveLaterStatementFailure() throws Exception {
        String t = "E8_META_STMT";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, v varchar(10))");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'a'),(2,'b')");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN c int DEFAULT 5");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE c=5");
            Table table = table(t);
            Map<Long, Integer> map = metaMap(table);
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("UPDATE " + t + " SET id=10 WHERE id=1");
            assertTrue(map.containsKey(10L));
            assertFalse(map.containsKey(1L));
            assertSqlFails("UPDATE " + t + " SET id=10 WHERE id=2");
            assertTrue("failed statement must not undo earlier update map entry",
                    map.containsKey(10L));
            assertTrue(map.containsKey(2L));
            assertFalse(map.containsKey(1L));
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE c=5");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE id=10");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void rowMetaVersionsRestoreOnFailedMutatingStatement() throws Exception {
        String t = "E8_META_STMT2";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, c int)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,0),(2,0)");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 5");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE x=5");
            Table table = table(t);
            Map<Long, Integer> map = metaMap(table);
            executeUpdate("SET AUTOCOMMIT FALSE");
            // Row 1 updates its primary key (transferring its meta version)
            // before row 2 fails on division by zero and rolls back the
            // statement.
            assertSqlFails("UPDATE " + t
                    + " SET id = CASE WHEN id=1 THEN 10 ELSE id END, c = 1 / (id - 2)");
            assertTrue(map.containsKey(1L));
            assertTrue(map.containsKey(2L));
            assertFalse(map.containsKey(10L));
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE x=5");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE id=1");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE id=10");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void nonUniqueHashIndexDirectRemoveAndOwnershipApi() throws Exception {
        String t = "E8_HASH";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(s varchar(10))");
            executeUpdate("CREATE HASH INDEX e8_hash_idx ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES('1'),('2')");
            Table table = table(t);
            table.flushIndexOperations();
            NonUniqueHashIndex hashIndex = null;
            for (Index index : table.getIndexes()) {
                if (index instanceof NonUniqueHashIndex) {
                    hashIndex = (NonUniqueHashIndex) index;
                    break;
                }
            }
            assertNotNull(hashIndex);
            List<Row> rows = rowsWithoutAlter(table);
            Row row1 = null;
            for (Row row : rows) {
                if (row.getValue(0).getString().equals("1")) {
                    row1 = row;
                }
            }
            assertNotNull(row1);
            assertTrue(hashIndex.contains(row1.getKey(), row1.getColumns()));
            // Missing key remove must be a no-op rather than an NPE.
            hashIndex.remove(serverSession(), row1,
                    new Value[] { ValueString.get("missing") }, true,
                    AsyncResultHandler.emptyHandler());
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);
            // Direct remove of the actual entry is idempotent and does not
            // touch other rows' entries.
            hashIndex.remove(serverSession(), row1, row1.getColumns(), true,
                    AsyncResultHandler.emptyHandler());
            hashIndex.remove(serverSession(), row1, row1.getColumns(), true,
                    AsyncResultHandler.emptyHandler());
            assertFalse(hashIndex.contains(row1.getKey(), row1.getColumns()));
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE s='1'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='2'");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void sequenceRegistrationsAreDeduplicated() throws Exception {
        String t = "E8_SEQ_TABLE";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("DROP SEQUENCE IF EXISTS e8_seq");
        try {
            executeUpdate("CREATE SEQUENCE e8_seq START WITH 1");
            executeUpdate("CREATE TABLE " + t
                    + "(a int SEQUENCE e8_seq, b int SEQUENCE e8_seq)");
            executeUpdate("INSERT INTO " + t + "(a,b) VALUES(DEFAULT, DEFAULT)");
            Table table = table(t);
            Field field = Table.class.getDeclaredField("sequences");
            field.setAccessible(true);
            List<?> sequences = (List<?>) field.get(table);
            assertEquals("same sequence referenced by two columns must be registered once", 1,
                    sequences.size());
            executeUpdate("DROP TABLE " + t);
            assertEquals(0, ((Number) queryObject(
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SEQUENCES "
                            + "WHERE SEQUENCE_NAME='E8_SEQ'")).intValue());
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
            executeUpdate("DROP SEQUENCE IF EXISTS e8_seq");
        }
    }
}
