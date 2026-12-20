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
import com.lealone.db.auth.Right;
import com.lealone.db.auth.User;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Fifth round DDL/storage/transaction audit regressions.
 */
public class FifthRoundDdlAuditFixStorageTest extends SqlAssertTestBase {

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

    @Test
    public void explicitRollbackDoesNotResurrectDmlOrCorruptIndexes() {
        executeUpdate("DROP TABLE IF EXISTS f5_rb");
        executeUpdate("DROP TABLE IF EXISTS f5_rb_type");
        try {
            executeUpdate("CREATE TABLE f5_rb(a varchar(20), b int)");
            executeUpdate("CREATE UNIQUE INDEX f5_rb_a ON f5_rb(a)");
            executeUpdate("INSERT INTO f5_rb VALUES('7', 1), ('8', 2)");

            // DML before ADD COLUMN: transaction undo restores a='7'; DDL
            // rollback must not restore the pre-DDL snapshot containing a='9'.
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("UPDATE f5_rb SET a='9' WHERE b=1");
            executeUpdate("ALTER TABLE f5_rb ADD COLUMN c int DEFAULT 5");
            assertQueryEquals(2, "SELECT COUNT(*) FROM f5_rb");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals("7,8", "SELECT GROUP_CONCAT(a ORDER BY b) FROM f5_rb");
            assertEquals(2, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'F5_RB'"));
            assertQueryEquals(1, "SELECT COUNT(*) FROM f5_rb WHERE a='7'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM f5_rb WHERE a='9'");
            assertSqlFails("INSERT INTO f5_rb VALUES('7', 3)", ErrorCode.DUPLICATE_KEY_1);

            // DML after ADD COLUMN: undo restores post-DDL row; DDL rollback
            // must still revert the added layout and indexes.
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE f5_rb ADD COLUMN c int DEFAULT 5");
            executeUpdate("UPDATE f5_rb SET a='9' WHERE b=1");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(1, "SELECT COUNT(*) FROM f5_rb WHERE a='7'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM f5_rb WHERE a='9'");

            // DML before DROP COLUMN.
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("UPDATE f5_rb SET a='9' WHERE b=1");
            executeUpdate("ALTER TABLE f5_rb DROP COLUMN b");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals("7,8", "SELECT GROUP_CONCAT(a ORDER BY b) FROM f5_rb");
            assertQueryEquals(1, "SELECT b FROM f5_rb WHERE a='7'");
            assertSqlFails("INSERT INTO f5_rb VALUES('7', 3)", ErrorCode.DUPLICATE_KEY_1);

            // CHANGE TYPE rollback with index and DML before/after the DDL.
            executeUpdate("CREATE TABLE f5_rb_type(s varchar(20))");
            executeUpdate("CREATE UNIQUE INDEX f5_rb_type_s ON f5_rb_type(s)");
            executeUpdate("INSERT INTO f5_rb_type VALUES('7'), ('8')");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("UPDATE f5_rb_type SET s='9' WHERE s='7'");
            executeUpdate("ALTER TABLE f5_rb_type ALTER COLUMN s INT");
            assertQueryEquals(2, "SELECT COUNT(*) FROM f5_rb_type");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals("7,8", "SELECT GROUP_CONCAT(s ORDER BY s) FROM f5_rb_type");
            assertQueryEquals(1, "SELECT COUNT(*) FROM f5_rb_type WHERE s='7'");
            assertSqlFails("INSERT INTO f5_rb_type VALUES('7')", ErrorCode.DUPLICATE_KEY_1);

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE f5_rb_type ALTER COLUMN s INT");
            executeUpdate("UPDATE f5_rb_type SET s=9 WHERE s=7");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(1, "SELECT COUNT(*) FROM f5_rb_type WHERE s='7'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM f5_rb_type WHERE s='9'");
            assertSqlFails("INSERT INTO f5_rb_type VALUES('7')", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS f5_rb_type");
            executeUpdate("DROP TABLE IF EXISTS f5_rb");
        }
    }

    @Test
    public void failedLazyConversionCanRollbackExplicitly() {
        executeUpdate("DROP TABLE IF EXISTS f5_conv");
        try {
            executeUpdate("CREATE TABLE f5_conv(s varchar(10))");
            executeUpdate("CREATE UNIQUE INDEX f5_conv_s ON f5_conv(s)");
            executeUpdate("INSERT INTO f5_conv VALUES('1'), ('01')");
            executeUpdate("SET AUTOCOMMIT FALSE");
            try {
                executeUpdate("ALTER TABLE f5_conv ALTER COLUMN s INT");
                fail("expected duplicate key conversion failure");
            } catch (RuntimeException expected) {
                // Duplicate keys after conversion must fail CHANGE TYPE without
                // corrupting the target page or leaving half-updated entries.
            }
            assertQueryEquals("01,1", "SELECT GROUP_CONCAT(s ORDER BY s) FROM f5_conv");
            assertQueryEquals(1, "SELECT COUNT(*) FROM f5_conv WHERE s='01'");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals("01,1", "SELECT GROUP_CONCAT(s ORDER BY s) FROM f5_conv");
            assertQueryEquals(1, "SELECT COUNT(*) FROM f5_conv WHERE s='01'");
            assertSqlFails("INSERT INTO f5_conv VALUES('1')", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS f5_conv");
        }
    }

    @Test
    public void addColumnValidationUsesStableTempColumnsAndSelfFkLayout() {
        executeUpdate("DROP TABLE IF EXISTS f5_sf");
        executeUpdate("DROP TABLE IF EXISTS f5_sf2");
        try {
            executeUpdate("CREATE TABLE f5_sf(a int PRIMARY KEY, b int UNIQUE)");
            executeUpdate("INSERT INTO f5_sf VALUES(1, 10), (2, 20)");
            executeUpdate("ALTER TABLE f5_sf ADD COLUMN c int DEFAULT 10 "
                    + "REFERENCES f5_sf(b)");
            assertQueryEquals(10, "SELECT c FROM f5_sf WHERE a=1");
            assertQueryEquals(10, "SELECT b FROM f5_sf WHERE a=1");
            assertQueryEquals(10, "SELECT c FROM f5_sf WHERE a=2");
            assertQueryEquals(20, "SELECT b FROM f5_sf WHERE a=2");
            assertSqlFails("ALTER TABLE f5_sf ADD COLUMN d int DEFAULT 99 "
                    + "REFERENCES f5_sf(b)",
                    ErrorCode.REFERENTIAL_INTEGRITY_VIOLATED_PARENT_MISSING_1);
            assertEquals(3, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'F5_SF'"));
            assertQueryEquals(10, "SELECT c FROM f5_sf WHERE a=1");
            assertQueryEquals(10, "SELECT b FROM f5_sf WHERE a=1");

            // Self-FK whose parent key is the newly added column itself: parent
            // keys must come from synthetic temp-layout rows, not stale rows.
            executeUpdate("CREATE TABLE f5_sf2(a int PRIMARY KEY)");
            executeUpdate("INSERT INTO f5_sf2 VALUES(1)");
            executeUpdate("ALTER TABLE f5_sf2 ADD COLUMN c int DEFAULT 1 UNIQUE "
                    + "REFERENCES f5_sf2(c)");
            assertQueryEquals(1, "SELECT c FROM f5_sf2 WHERE a=1");
            assertEquals(3, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                    + "WHERE TABLE_NAME = 'F5_SF2'"));
        } finally {
            executeUpdate("DROP TABLE IF EXISTS f5_sf2");
            executeUpdate("DROP TABLE IF EXISTS f5_sf");
        }
    }

    @Test
    public void droppedPrimaryKeyFlagIsClearedOnCommitOnly() {
        executeUpdate("DROP TABLE IF EXISTS f5_pk");
        try {
            executeUpdate("CREATE TABLE f5_pk(a int, CONSTRAINT f5_pk_c PRIMARY KEY(a))");
            Table t = table("f5_pk");
            Column a = t.getColumn("A");
            assertTrue(a.isPrimaryKey());

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE f5_pk DROP CONSTRAINT f5_pk_c");
            assertTrue("primaryKey flag must remain while drop is uncommitted",
                    a.isPrimaryKey());
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertTrue(a.isPrimaryKey());

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE f5_pk DROP CONSTRAINT f5_pk_c");
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertFalse("primaryKey flag must be cleared on commit", a.isPrimaryKey());
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.INDEXES "
                    + "WHERE TABLE_NAME = 'F5_PK'"));
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS f5_pk");
        }
    }

    @Test
    public void dropConstraintRollbackRestoresIndexOwnershipFlags() {
        executeUpdate("DROP TABLE IF EXISTS f5_own");
        try {
            executeUpdate("CREATE TABLE f5_own(a int)");
            executeUpdate("INSERT INTO f5_own VALUES(1)");
            executeUpdate("ALTER TABLE f5_own ADD CONSTRAINT f5_u1 UNIQUE(a)");
            executeUpdate("ALTER TABLE f5_own ADD CONSTRAINT f5_u2 UNIQUE(a)");
            int idxBefore = count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.INDEXES "
                    + "WHERE TABLE_NAME = 'F5_OWN'");
            assertEquals(1, idxBefore);

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE f5_own DROP CONSTRAINT f5_u1");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");

            // Dropping u2 must not drop the index still owned by u1.
            executeUpdate("ALTER TABLE f5_own DROP CONSTRAINT f5_u2");
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.INDEXES "
                    + "WHERE TABLE_NAME = 'F5_OWN'"));
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS f5_own");
        }
    }

    @Test
    public void rightGrantorRollbackRestoresGrantorAndClearsStickyFlag() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS f5_gr");
        executeUpdate("DROP USER IF EXISTS f5_gr_u1");
        executeUpdate("DROP USER IF EXISTS f5_gr_u1x");
        executeUpdate("DROP USER IF EXISTS f5_gr_u2");
        try {
            executeUpdate("CREATE TABLE f5_gr(a int)");
            executeUpdate("CREATE USER f5_gr_u1 PASSWORD 'abc'");
            executeUpdate("CREATE USER f5_gr_u2 PASSWORD 'abc'");
            executeUpdate("GRANT SELECT ON f5_gr TO f5_gr_u2 GRANTED BY f5_gr_u1");

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER USER f5_gr_u1 RENAME TO f5_gr_u1x");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");

            ServerSession session = serverSession();
            Database db = session.getDatabase();
            User u2 = db.findUser(session, "F5_GR_U2");
            Right right = u2.getRightForObject(table("f5_gr"));
            assertEquals("F5_GR_U1", right.getGrantor());
            assertTrue(right.getCreateSQL().toUpperCase().contains("GRANTED BY"));

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("GRANT INSERT ON f5_gr TO f5_gr_u2 GRANTED BY f5_gr_u1");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            Right right2 = u2.getRightForObject(table("f5_gr"));
            assertEquals(Right.SELECT, right2.getRightMask());
            assertEquals("F5_GR_U1", right2.getGrantor());
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS f5_gr");
            executeUpdate("DROP USER IF EXISTS f5_gr_u2");
            executeUpdate("DROP USER IF EXISTS f5_gr_u1x");
            executeUpdate("DROP USER IF EXISTS f5_gr_u1");
        }
    }

    @Test
    public void sequenceForecastModelsCycleExhaustionAndCheckIsSideEffectFree() {
        executeUpdate("DROP TABLE IF EXISTS f5_seq");
        executeUpdate("DROP TABLE IF EXISTS f5_seq2");
        executeUpdate("DROP TABLE IF EXISTS f5_seq3");
        executeUpdate("DROP SEQUENCE IF EXISTS f5_s_ex");
        executeUpdate("DROP SEQUENCE IF EXISTS f5_s_cyc");
        executeUpdate("DROP SEQUENCE IF EXISTS f5_s_chk");
        try {
            executeUpdate("CREATE SEQUENCE f5_s_ex START WITH 1 MAXVALUE 2 INCREMENT BY 1");
            executeUpdate("CREATE TABLE f5_seq(a int)");
            executeUpdate("INSERT INTO f5_seq VALUES(1), (2), (3)");
            assertSqlFails("ALTER TABLE f5_seq ADD COLUMN id int DEFAULT NEXTVAL('f5_s_ex')",
                    ErrorCode.SEQUENCE_EXHAUSTED);
            // Failed validation must not consume the sequence.
            assertQueryEquals(1, "SELECT NEXTVAL('f5_s_ex')");
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'F5_SEQ'"));

            executeUpdate("CREATE SEQUENCE f5_s_cyc START WITH 1 MAXVALUE 2 CYCLE");
            executeUpdate("CREATE TABLE f5_seq2(a int)");
            executeUpdate("INSERT INTO f5_seq2 VALUES(1), (2), (3)");
            executeUpdate("ALTER TABLE f5_seq2 ADD COLUMN id int DEFAULT NEXTVAL('f5_s_cyc') "
                    + "CHECK (id <= 2)");
            assertQueryEquals("1,2,1", "SELECT GROUP_CONCAT(id ORDER BY a) FROM f5_seq2");
            assertQueryEquals(2, "SELECT NEXTVAL('f5_s_cyc')");

            executeUpdate("CREATE SEQUENCE f5_s_chk START WITH 1");
            executeUpdate("CREATE TABLE f5_seq3(a int)");
            executeUpdate("INSERT INTO f5_seq3 VALUES(1), (2)");
            executeUpdate("ALTER TABLE f5_seq3 ADD COLUMN x int DEFAULT 0 "
                    + "CHECK (x < NEXTVAL('f5_s_chk'))");
            assertQueryEquals("0,0", "SELECT GROUP_CONCAT(x ORDER BY a) FROM f5_seq3");
            // CHECK side effects must be evaluated exactly once per materialized row.
            assertQueryEquals(3, "SELECT NEXTVAL('f5_s_chk')");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS f5_seq3");
            executeUpdate("DROP TABLE IF EXISTS f5_seq2");
            executeUpdate("DROP TABLE IF EXISTS f5_seq");
            executeUpdate("DROP SEQUENCE IF EXISTS f5_s_chk");
            executeUpdate("DROP SEQUENCE IF EXISTS f5_s_cyc");
            executeUpdate("DROP SEQUENCE IF EXISTS f5_s_ex");
        }
    }

    @Test
    public void sharedSequenceForecastWithPendingAlterHistory() {
        executeUpdate("DROP TABLE IF EXISTS f5_pend");
        executeUpdate("DROP SEQUENCE IF EXISTS f5_s_pend");
        try {
            executeUpdate("CREATE SEQUENCE f5_s_pend START WITH 1");
            executeUpdate("CREATE TABLE f5_pend(a int, z int)");
            executeUpdate("INSERT INTO f5_pend VALUES(1, 10), (2, 20), (3, 30)");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE f5_pend DROP COLUMN z");
            executeUpdate("ALTER TABLE f5_pend ADD COLUMN x int DEFAULT NEXTVAL('f5_s_pend') "
                    + "UNIQUE CHECK (x <= 3)");
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals("1,2,3", "SELECT GROUP_CONCAT(x ORDER BY a) FROM f5_pend");
            assertQueryEquals(4, "SELECT NEXTVAL('f5_s_pend')");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS f5_pend");
            executeUpdate("DROP SEQUENCE IF EXISTS f5_s_pend");
        }
    }
}
