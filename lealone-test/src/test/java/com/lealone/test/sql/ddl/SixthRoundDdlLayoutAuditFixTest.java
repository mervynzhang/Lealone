/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import java.lang.reflect.Method;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.Database;
import com.lealone.db.index.Cursor;
import com.lealone.db.index.Index;
import com.lealone.db.row.Row;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Sixth-round audit regressions: mixed-version pages, split relocation during
 * validation, hash index conversion/rollback, exact CHANGE TYPE rollback and
 * primary key flag handling when a PK is rebuilt in the same transaction.
 */
public class SixthRoundDdlLayoutAuditFixTest extends SqlAssertTestBase {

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

    private void assertPhysicalRows(String tableName, int expectedColumns) {
        ServerSession session = serverSession();
        Table t = table(tableName);
        int savedVersion = t.getVersion();
        t.setVersion(0);
        try {
            Index scan = t.getScanIndex(session);
            Cursor cursor = scan.find(session, null, null);
            int rows = 0;
            while (cursor.next()) {
                Row row = cursor.get();
                if (row == null || row.getColumns() == null) {
                    continue;
                }
                assertEquals("physical column count for " + tableName + " key=" + row.getKey(),
                        expectedColumns, row.getColumns().length);
                rows++;
            }
            assertTrue("expected rows in " + tableName, rows > 0);
        } finally {
            t.setVersion(savedVersion);
        }
    }

    @Test
    public void mixedVersionPageInsertSkipsNewLayoutRow() {
        executeUpdate("DROP TABLE IF EXISTS sr6_mixed_drop");
        executeUpdate("DROP TABLE IF EXISTS sr6_mixed_type");
        try {
            executeUpdate("CREATE TABLE sr6_mixed_drop(id int primary key, a varchar(20), b varchar(20))");
            executeUpdate("INSERT INTO sr6_mixed_drop VALUES(1,'one','x'),(2,'two','y')");
            executeUpdate("ALTER TABLE sr6_mixed_drop DROP COLUMN b");
            // The insert callback into the old-version leaf must convert the
            // old rows without replaying DROP COLUMN on the new row.
            executeUpdate("INSERT INTO sr6_mixed_drop VALUES(3,'three')");
            assertQueryEquals("1:one,2:two,3:three",
                    "SELECT GROUP_CONCAT(id || ':' || a ORDER BY id) FROM sr6_mixed_drop");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertPhysicalRows("sr6_mixed_drop", 2);
            assertQueryEquals(3, "SELECT COUNT(*) FROM sr6_mixed_drop");

            executeUpdate("CREATE TABLE sr6_mixed_type(id int primary key, s varchar(10))");
            executeUpdate("INSERT INTO sr6_mixed_type VALUES(1,'01'),(2,'02')");
            executeUpdate("ALTER TABLE sr6_mixed_type ALTER COLUMN s INT");
            executeUpdate("INSERT INTO sr6_mixed_type VALUES(3,3)");
            assertQueryEquals("1,2,3",
                    "SELECT GROUP_CONCAT(s ORDER BY id) FROM sr6_mixed_type");
            assertPhysicalRows("sr6_mixed_type", 2);
            assertQueryEquals(6, "SELECT SUM(s) FROM sr6_mixed_type");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS sr6_mixed_type");
            executeUpdate("DROP TABLE IF EXISTS sr6_mixed_drop");
        }
    }

    @Test
    public void mixedVersionPageSplitStillConvertsOldRows() {
        executeUpdate("DROP TABLE IF EXISTS sr6_split_mix");
        try {
            executeUpdate("CREATE TABLE sr6_split_mix(id int primary key, a varchar(120), b int) "
                    + "PARAMETERS(page_size='4k')");
            StringBuilder sql = new StringBuilder("INSERT INTO sr6_split_mix VALUES");
            for (int i = 0; i < 1200; i++) {
                if (i > 0) {
                    sql.append(',');
                }
                sql.append('(').append(i).append(",'pad").append(i)
                        .append("0123456789012345678901234567890123456789',").append(i).append(')');
            }
            executeUpdate(sql.toString());
            executeUpdate("ALTER TABLE sr6_split_mix DROP COLUMN b");
            // Inserting after the lazy DROP can split the old leaf before the
            // insert callback runs alterRowsIfNeeded.
            executeUpdate("INSERT INTO sr6_split_mix VALUES(2000,'new-row')");
            assertQueryEquals(1201, "SELECT COUNT(*) FROM sr6_split_mix");
            assertQueryEquals(1, "SELECT COUNT(*) FROM sr6_split_mix WHERE id=2000 AND a='new-row'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM sr6_split_mix WHERE a LIKE 'pad%' "
                    + "AND a <> 'pad' || CAST(id AS VARCHAR) "
                    + "|| '0123456789012345678901234567890123456789'");
            assertPhysicalRows("sr6_split_mix", 2);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS sr6_split_mix");
        }
    }

    @Test
    public void validationAfterSplitDoesNotReplayAppliedHistory() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS sr6_val_split");
        try {
            executeUpdate("CREATE TABLE sr6_val_split(id int primary key, s varchar(120)) "
                    + "PARAMETERS(page_size='4k')");
            StringBuilder sql = new StringBuilder("INSERT INTO sr6_val_split VALUES");
            for (int i = 0; i < 1200; i++) {
                if (i > 0) {
                    sql.append(',');
                }
                sql.append('(').append(i).append(",'v").append(i)
                        .append("0123456789012345678901234567890123456789')");
            }
            executeUpdate(sql.toString());
            executeUpdate("ALTER TABLE sr6_val_split ADD COLUMN c int DEFAULT 5");
            assertQueryEquals(1200, "SELECT COUNT(*) FROM sr6_val_split WHERE c = 5");

            ServerSession session = serverSession();
            session.getDatabase().checkpoint(true);
            Object raw = ((com.lealone.db.index.standard.StandardPrimaryIndex) table("sr6_val_split")
                    .getScanIndex(session)).getDataMap().getRawMap();
            Method fullGc = raw.getClass().getMethod("fullGc");
            fullGc.invoke(raw);

            StringBuilder more = new StringBuilder("INSERT INTO sr6_val_split VALUES");
            for (int i = 0; i < 400; i++) {
                if (i > 0) {
                    more.append(',');
                }
                more.append('(').append(5000 + i).append(",'x").append(i)
                        .append("0123456789012345678901234567890123456789',5)");
            }
            executeUpdate(more.toString());

            // Validation of the second ADD COLUMN scans rows whose locks still
            // point at split predecessor pages; it must not replay ADD c.
            executeUpdate("ALTER TABLE sr6_val_split ADD COLUMN d int DEFAULT 9");
            assertQueryEquals(1600, "SELECT COUNT(*) FROM sr6_val_split WHERE c = 5 AND d = 9");
            assertPhysicalRows("sr6_val_split", 4);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS sr6_val_split");
        }
    }

    @Test
    public void hashIndexConversionAndRollbackKeepKeys() {
        executeUpdate("DROP TABLE IF EXISTS sr6_hash");
        try {
            executeUpdate("CREATE TABLE sr6_hash(s varchar(10))");
            executeUpdate("CREATE HASH INDEX sr6_hash_idx ON sr6_hash(s)");
            executeUpdate("INSERT INTO sr6_hash VALUES('1'),('1'),('2')");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE sr6_hash ALTER COLUMN s INT");
            // Materialize and verify the hash index was converted (added new
            // integer keys and removed old string keys).
            assertQueryEquals(3, "SELECT COUNT(s) FROM sr6_hash");
            assertQueryEquals(2, "SELECT COUNT(*) FROM sr6_hash WHERE s = 1");
            assertQueryEquals(1, "SELECT COUNT(*) FROM sr6_hash WHERE s = 2");
            assertQueryEquals(0, "SELECT COUNT(*) FROM sr6_hash WHERE s = 3");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(2, "SELECT COUNT(*) FROM sr6_hash WHERE s = '1'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM sr6_hash WHERE s = '2'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM sr6_hash WHERE s = '9'");
            assertQueryEquals(3, "SELECT COUNT(*) FROM sr6_hash");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS sr6_hash");
        }
    }

    @Test
    public void uniqueHashIndexConversionAndFailedRollbackKeepKeys() {
        executeUpdate("DROP TABLE IF EXISTS sr6_uhash");
        executeUpdate("DROP TABLE IF EXISTS sr6_uhash_fail");
        try {
            executeUpdate("CREATE TABLE sr6_uhash(s varchar(10))");
            executeUpdate("CREATE UNIQUE HASH INDEX sr6_uhash_idx ON sr6_uhash(s)");
            executeUpdate("INSERT INTO sr6_uhash VALUES('01'),('02')");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE sr6_uhash ALTER COLUMN s INT");
            assertQueryEquals(2, "SELECT COUNT(s) FROM sr6_uhash");
            assertQueryEquals(1, "SELECT COUNT(*) FROM sr6_uhash WHERE s = 1");
            assertQueryEquals(1, "SELECT COUNT(*) FROM sr6_uhash WHERE s = 2");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(2, "SELECT COUNT(*) FROM sr6_uhash WHERE s IN ('01','02')");
            assertQueryEquals(1, "SELECT COUNT(*) FROM sr6_uhash WHERE s = '01'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM sr6_uhash WHERE s = '1'");
            assertSqlFails("INSERT INTO sr6_uhash VALUES('01')",
                    com.lealone.db.api.ErrorCode.DUPLICATE_KEY_1);

            executeUpdate("CREATE TABLE sr6_uhash_fail(s varchar(10))");
            executeUpdate("CREATE UNIQUE HASH INDEX sr6_uhash_fail_idx ON sr6_uhash_fail(s)");
            executeUpdate("INSERT INTO sr6_uhash_fail VALUES('1'),('01')");
            executeUpdate("SET AUTOCOMMIT FALSE");
            try {
                executeUpdate("ALTER TABLE sr6_uhash_fail ALTER COLUMN s INT");
                fail("expected duplicate conversion failure");
            } catch (RuntimeException expected) {
                // duplicate converted keys must fail CHANGE TYPE cleanly, also
                // in an explicit transaction
            }
            assertQueryEquals(2, "SELECT COUNT(*) FROM sr6_uhash_fail");
            assertQueryEquals(1, "SELECT COUNT(*) FROM sr6_uhash_fail WHERE s = '1'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM sr6_uhash_fail WHERE s = '01'");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(2, "SELECT COUNT(*) FROM sr6_uhash_fail");
            assertQueryEquals(1, "SELECT COUNT(*) FROM sr6_uhash_fail WHERE s = '1'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM sr6_uhash_fail WHERE s = '01'");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS sr6_uhash_fail");
            executeUpdate("DROP TABLE IF EXISTS sr6_uhash");
        }
    }

    @Test
    public void typeChangeRollbackRestoresExactSnapshotValuesAndIndexes() {
        executeUpdate("DROP TABLE IF EXISTS sr6_type_exact");
        try {
            executeUpdate("CREATE TABLE sr6_type_exact(s varchar(10))");
            executeUpdate("CREATE UNIQUE INDEX sr6_type_exact_s ON sr6_type_exact(s)");
            executeUpdate("INSERT INTO sr6_type_exact VALUES('01'),('02')");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE sr6_type_exact ALTER COLUMN s INT");
            assertQueryEquals("1,2", "SELECT GROUP_CONCAT(s ORDER BY s) FROM sr6_type_exact");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals("01,02",
                    "SELECT GROUP_CONCAT(s ORDER BY s) FROM sr6_type_exact");
            assertQueryEquals(1, "SELECT COUNT(*) FROM sr6_type_exact WHERE s = '01'");
            assertSqlFails("INSERT INTO sr6_type_exact VALUES('01')",
                    com.lealone.db.api.ErrorCode.DUPLICATE_KEY_1);

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE sr6_type_exact ALTER COLUMN s INT");
            executeUpdate("UPDATE sr6_type_exact SET s = 9 WHERE s = 1");
            assertQueryEquals(2, "SELECT COUNT(*) FROM sr6_type_exact");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals("01,02",
                    "SELECT GROUP_CONCAT(s ORDER BY s) FROM sr6_type_exact");
            assertSqlFails("INSERT INTO sr6_type_exact VALUES('01')",
                    com.lealone.db.api.ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS sr6_type_exact");
        }
    }

    @Test
    public void droppingPrimaryKeyAndRebuildingSameTransactionKeepsFlag() {
        executeUpdate("DROP TABLE IF EXISTS sr6_pk_rebuild");
        try {
            executeUpdate("CREATE TABLE sr6_pk_rebuild(a int, "
                    + "CONSTRAINT sr6_pk_rebuild_c PRIMARY KEY(a))");
            Table t = table("SR6_PK_REBUILD");
            Column a = t.getColumn("A");
            assertTrue(a.isPrimaryKey());
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE sr6_pk_rebuild DROP CONSTRAINT sr6_pk_rebuild_c");
            executeUpdate("ALTER TABLE sr6_pk_rebuild ADD CONSTRAINT sr6_pk_rebuild_c2 "
                    + "PRIMARY KEY(a)");
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertTrue("primaryKey must stay true when PK is rebuilt in same txn",
                    a.isPrimaryKey());
            assertNotNull(t.findPrimaryKey());
            executeUpdate("INSERT INTO sr6_pk_rebuild VALUES(1)");
            assertSqlFails("INSERT INTO sr6_pk_rebuild VALUES(1)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM sr6_pk_rebuild");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS sr6_pk_rebuild");
        }
    }
}
