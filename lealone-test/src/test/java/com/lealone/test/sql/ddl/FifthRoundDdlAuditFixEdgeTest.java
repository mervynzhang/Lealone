/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.Database;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.index.Cursor;
import com.lealone.db.index.Index;
import com.lealone.db.index.standard.StandardPrimaryIndex;
import com.lealone.db.row.Row;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Additional fifth-round DDL rollback/layout/index/constraint validation edge
 * cases.
 */
public class FifthRoundDdlAuditFixEdgeTest extends SqlAssertTestBase {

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

    private void assertPhysicalColumnCount(String tableName, int expected) {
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
                if (row != null && row.getColumns() != null) {
                    assertEquals("physical column count for " + tableName + " key=" + row.getKey(),
                            expected, row.getColumns().length);
                    rows++;
                }
            }
            assertTrue("expected at least one row for " + tableName, rows > 0);
        } finally {
            t.setVersion(savedVersion);
        }
    }

    @Test
    public void repeatedDdlRollbacksKeepPhysicalLayoutAndIndexes() {
        executeUpdate("DROP TABLE IF EXISTS f5e_rb");
        try {
            executeUpdate("CREATE TABLE f5e_rb(a varchar(20), b int)");
            executeUpdate("CREATE UNIQUE INDEX f5e_rb_a ON f5e_rb(a)");
            executeUpdate("INSERT INTO f5e_rb VALUES('7', 1), ('8', 2)");

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("UPDATE f5e_rb SET a='9' WHERE b=1");
            executeUpdate("ALTER TABLE f5e_rb ADD COLUMN c int DEFAULT 5");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertPhysicalColumnCount("f5e_rb", 2);
            assertQueryEquals("7,8", "SELECT GROUP_CONCAT(a ORDER BY b) FROM f5e_rb");

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE f5e_rb ADD COLUMN c int DEFAULT 5");
            executeUpdate("UPDATE f5e_rb SET a='9' WHERE b=1");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertPhysicalColumnCount("f5e_rb", 2);
            assertQueryEquals(1, "SELECT COUNT(*) FROM f5e_rb WHERE a='7'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM f5e_rb WHERE a='9'");
            assertSqlFails("INSERT INTO f5e_rb VALUES('7', 3)", ErrorCode.DUPLICATE_KEY_1);

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("UPDATE f5e_rb SET a='9' WHERE b=1");
            executeUpdate("ALTER TABLE f5e_rb DROP COLUMN b");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertPhysicalColumnCount("f5e_rb", 2);
            assertQueryEquals("7,8", "SELECT GROUP_CONCAT(a ORDER BY b) FROM f5e_rb");
            assertSqlFails("INSERT INTO f5e_rb VALUES('7', 3)", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS f5e_rb");
        }
    }

    @Test
    public void failedTypeConversionKeepsExistingIndexKeys() {
        executeUpdate("DROP TABLE IF EXISTS f5e_conv");
        try {
            executeUpdate("CREATE TABLE f5e_conv(s varchar(10))");
            executeUpdate("CREATE UNIQUE INDEX f5e_conv_s ON f5e_conv(s)");
            executeUpdate("INSERT INTO f5e_conv VALUES('01'), ('1'), ('2')");
            executeUpdate("SET AUTOCOMMIT FALSE");
            try {
                executeUpdate("ALTER TABLE f5e_conv ALTER COLUMN s INT");
                fail("expected duplicate key conversion failure");
            } catch (RuntimeException expected) {
                // Converting '01' and '1' both to INT 1 violates the unique
                // index, so CHANGE TYPE is rejected even in an explicit
                // transaction instead of deferring the conflict to a read.
            }
            assertQueryEquals("01,1,2",
                    "SELECT GROUP_CONCAT(s ORDER BY s) FROM f5e_conv");
            assertQueryEquals(1, "SELECT COUNT(*) FROM f5e_conv WHERE s='01'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM f5e_conv WHERE s='1'");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals("01,1,2",
                    "SELECT GROUP_CONCAT(s ORDER BY s) FROM f5e_conv");
            assertQueryEquals(1, "SELECT COUNT(*) FROM f5e_conv WHERE s='01'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM f5e_conv WHERE s='1'");
            assertSqlFails("INSERT INTO f5e_conv VALUES('1')", ErrorCode.DUPLICATE_KEY_1);
            assertSqlFails("INSERT INTO f5e_conv VALUES('01')", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS f5e_conv");
        }
    }

    @Test
    public void typeChangeRollbackWithDmlBeforeAndAfterKeepsIndexConsistent() {
        executeUpdate("DROP TABLE IF EXISTS f5e_type");
        try {
            executeUpdate("CREATE TABLE f5e_type(s varchar(20))");
            executeUpdate("CREATE UNIQUE INDEX f5e_type_s ON f5e_type(s)");
            executeUpdate("INSERT INTO f5e_type VALUES('1'), ('2')");

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("UPDATE f5e_type SET s='9' WHERE s='1'");
            executeUpdate("ALTER TABLE f5e_type ALTER COLUMN s INT");
            assertQueryEquals(2, "SELECT COUNT(*) FROM f5e_type");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals("1,2", "SELECT GROUP_CONCAT(s ORDER BY s) FROM f5e_type");
            assertQueryEquals(1, "SELECT COUNT(*) FROM f5e_type WHERE s='1'");
            assertSqlFails("INSERT INTO f5e_type VALUES('1')", ErrorCode.DUPLICATE_KEY_1);

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE f5e_type ALTER COLUMN s INT");
            executeUpdate("UPDATE f5e_type SET s=9 WHERE s=1");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals("1,2", "SELECT GROUP_CONCAT(s ORDER BY s) FROM f5e_type");
            assertSqlFails("INSERT INTO f5e_type VALUES('1')", ErrorCode.DUPLICATE_KEY_1);

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("UPDATE f5e_type SET s='9' WHERE s='1'");
            executeUpdate("ALTER TABLE f5e_type ALTER COLUMN s INT");
            executeUpdate("UPDATE f5e_type SET s=8 WHERE s=9");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals("1,2", "SELECT GROUP_CONCAT(s ORDER BY s) FROM f5e_type");
            assertQueryEquals(1, "SELECT COUNT(*) FROM f5e_type WHERE s='1'");
            assertSqlFails("INSERT INTO f5e_type VALUES('1')", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS f5e_type");
        }
    }

    @Test
    public void selfFkAddColumnUsesSyntheticLayoutAndTempColumnIds() {
        executeUpdate("DROP TABLE IF EXISTS f5e_sf");
        executeUpdate("DROP SEQUENCE IF EXISTS f5e_sf_seq");
        try {
            executeUpdate("CREATE TABLE f5e_sf(a int PRIMARY KEY)");
            executeUpdate("INSERT INTO f5e_sf VALUES(10), (20)");
            executeUpdate("CREATE SEQUENCE f5e_sf_seq START WITH 1");
            executeUpdate("ALTER TABLE f5e_sf ADD COLUMN c int DEFAULT NEXTVAL('f5e_sf_seq') "
                    + "UNIQUE REFERENCES f5e_sf(c)");
            assertQueryEquals("1,2", "SELECT GROUP_CONCAT(c ORDER BY a) FROM f5e_sf");
            assertQueryEquals(3, "SELECT NEXTVAL('f5e_sf_seq')");
            assertEquals(2, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'F5E_SF'"));

            executeUpdate("DROP TABLE IF EXISTS f5e_sf2");
            executeUpdate("CREATE TABLE f5e_sf2(a int, b int)");
            executeUpdate("INSERT INTO f5e_sf2 VALUES(1, 2), (3, 4)");
            Table t = table("f5e_sf2");
            Column a = t.getColumn("A");
            Column b = t.getColumn("B");
            int idA = a.getColumnId();
            int idB = b.getColumnId();
            assertSqlFails("ALTER TABLE f5e_sf2 ADD COLUMN x int DEFAULT 5 UNIQUE "
                    + "REFERENCES f5e_sf2(x)", ErrorCode.DUPLICATE_KEY_1);
            assertSame(a, t.getColumn("A"));
            assertSame(b, t.getColumn("B"));
            assertEquals(idA, t.getColumn("A").getColumnId());
            assertEquals(idB, t.getColumn("B").getColumnId());
            assertEquals(2, count("SELECT COUNT(*) FROM f5e_sf2"));
        } finally {
            executeUpdate("DROP TABLE IF EXISTS f5e_sf2");
            executeUpdate("DROP TABLE IF EXISTS f5e_sf");
            executeUpdate("DROP SEQUENCE IF EXISTS f5e_sf_seq");
        }
    }


    @Test
    public void addColumnMaterializesAllRowsAcrossSplitPages() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS f5e_split");
        try {
            executeUpdate("CREATE TABLE f5e_split(id int primary key, v varchar(100)) "
                    + "PARAMETERS(page_size='4k')");
            StringBuilder sql = new StringBuilder("INSERT INTO f5e_split VALUES");
            String pad = "0123456789012345678901234567890123456789";
            for (int i = 0; i < 3000; i++) {
                if (i > 0) {
                    sql.append(',');
                }
                sql.append('(').append(i).append(",'").append(pad).append(i).append("')");
            }
            executeUpdate(sql.toString());
            executeUpdate("ALTER TABLE f5e_split ADD COLUMN c int DEFAULT 7");
            assertEquals(3000, count("SELECT COUNT(*) FROM f5e_split"));
            assertEquals(0, count("SELECT COUNT(*) FROM f5e_split WHERE c <> 7"));
            assertQueryEquals(21000L, "SELECT SUM(c) FROM f5e_split");
            assertPhysicalColumnCount("f5e_split", 3);
            // A second scan must not apply the alter-history record again.
            assertQueryEquals(21000L, "SELECT SUM(c) FROM f5e_split");
            assertPhysicalColumnCount("f5e_split", 3);

            ServerSession session = serverSession();
            session.getDatabase().checkpoint(true);
            Object raw = ((StandardPrimaryIndex) table("f5e_split").getScanIndex(session)).getDataMap().getRawMap();
            raw.getClass().getMethod("fullGc").invoke(raw);
            executeUpdate("ALTER TABLE f5e_split ADD COLUMN d int DEFAULT 9");
            assertEquals(0, count("SELECT COUNT(*) FROM f5e_split WHERE d <> 9"));
            assertQueryEquals(27000L, "SELECT SUM(d) FROM f5e_split");
            assertPhysicalColumnCount("f5e_split", 4);
            assertQueryEquals(21000L, "SELECT SUM(c) FROM f5e_split");

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("UPDATE f5e_split SET v='changed' WHERE id=0");
            executeUpdate("ALTER TABLE f5e_split DROP COLUMN c");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertPhysicalColumnCount("f5e_split", 4);
            assertEquals(0, count("SELECT COUNT(*) FROM f5e_split WHERE c <> 7"));
            assertEquals(0, count("SELECT COUNT(*) FROM f5e_split WHERE v='changed'"));
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS f5e_split");
        }
    }


    @Test
    public void lazyConversionInLaterTransactionRollbackSurvives() {
        executeUpdate("DROP TABLE IF EXISTS f5e_lazy");
        try {
            executeUpdate("CREATE TABLE f5e_lazy(s varchar(10))");
            executeUpdate("CREATE UNIQUE INDEX f5e_lazy_s ON f5e_lazy(s)");
            executeUpdate("INSERT INTO f5e_lazy VALUES('1'), ('2')");
            executeUpdate("ALTER TABLE f5e_lazy ALTER COLUMN s INT");
            executeUpdate("SET AUTOCOMMIT FALSE");
            assertQueryEquals("1,2", "SELECT GROUP_CONCAT(s ORDER BY s) FROM f5e_lazy");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals("1,2", "SELECT GROUP_CONCAT(s ORDER BY s) FROM f5e_lazy");
            assertSqlFails("INSERT INTO f5e_lazy VALUES(1)", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS f5e_lazy");
        }
    }

    @Test
    public void sequenceForecastHandlesNegativeCycleAndComplexDefault() {
        executeUpdate("DROP TABLE IF EXISTS f5e_neg");
        executeUpdate("DROP TABLE IF EXISTS f5e_cplx");
        executeUpdate("DROP SEQUENCE IF EXISTS f5e_neg_seq");
        executeUpdate("DROP SEQUENCE IF EXISTS f5e_cplx_seq");
        try {
            executeUpdate("CREATE SEQUENCE f5e_neg_seq START WITH 5 INCREMENT BY -2 "
                    + "MINVALUE 1 MAXVALUE 5 CYCLE");
            executeUpdate("CREATE TABLE f5e_neg(a int)");
            executeUpdate("INSERT INTO f5e_neg VALUES(1), (2), (3), (4), (5)");
            executeUpdate("ALTER TABLE f5e_neg ADD COLUMN id int DEFAULT "
                    + "NEXTVAL('f5e_neg_seq') CHECK (id >= 1 AND id <= 5)");
            assertQueryEquals("5,3,1,5,3",
                    "SELECT GROUP_CONCAT(id ORDER BY a) FROM f5e_neg");
            assertQueryEquals(1, "SELECT NEXTVAL('f5e_neg_seq')");

            executeUpdate("CREATE SEQUENCE f5e_cplx_seq START WITH 1");
            executeUpdate("CREATE TABLE f5e_cplx(a int)");
            executeUpdate("INSERT INTO f5e_cplx VALUES(1), (2)");
            executeUpdate("ALTER TABLE f5e_cplx ADD COLUMN x int DEFAULT "
                    + "NEXTVAL('f5e_cplx_seq') + 10 CHECK (x <= 12)");
            assertQueryEquals("11,12",
                    "SELECT GROUP_CONCAT(x ORDER BY a) FROM f5e_cplx");
            assertQueryEquals(3, "SELECT NEXTVAL('f5e_cplx_seq')");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS f5e_cplx");
            executeUpdate("DROP TABLE IF EXISTS f5e_neg");
            executeUpdate("DROP SEQUENCE IF EXISTS f5e_cplx_seq");
            executeUpdate("DROP SEQUENCE IF EXISTS f5e_neg_seq");
        }
    }
}
