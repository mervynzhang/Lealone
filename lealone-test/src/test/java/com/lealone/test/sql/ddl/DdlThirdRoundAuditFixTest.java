/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.DbObjectType;
import com.lealone.db.Database;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.auth.Right;
import com.lealone.db.auth.User;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Third round DDL/auth/parser audit regressions.
 */
public class DdlThirdRoundAuditFixTest extends SqlAssertTestBase {

    private int count(String sql) {
        return ((Number) queryObject(sql)).intValue();
    }

    private ServerSession serverSession() {
        return (ServerSession) ((JdbcConnection) conn).getSession();
    }

    @Test
    public void explicitRollbackAddColumnUndoesAllArtifacts() {
        executeUpdate("DROP TABLE IF EXISTS r3_rb");
        executeUpdate("DROP SEQUENCE IF EXISTS r3_rb_seq");
        try {
            executeUpdate("CREATE TABLE r3_rb(a int)");
            executeUpdate("INSERT INTO r3_rb VALUES(1), (2)");
            int histBefore = count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY h "
                    + "WHERE h.ID = (SELECT ID FROM INFORMATION_SCHEMA.TABLES "
                    + "WHERE TABLE_NAME = 'R3_RB')");
            int seqBefore = count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SEQUENCES");
            int indexBefore = count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.INDEXES "
                    + "WHERE TABLE_NAME = 'R3_RB'");

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("CREATE SEQUENCE r3_rb_seq");
            executeUpdate("ALTER TABLE r3_rb ADD COLUMN id int AUTO_INCREMENT PRIMARY KEY");
            executeUpdate("ALTER TABLE r3_rb ADD COLUMN b int DEFAULT 5");
            executeUpdate("ALTER TABLE r3_rb ADD COLUMN c int DEFAULT NEXTVAL('r3_rb_seq')");
            executeUpdate("ALTER TABLE r3_rb ADD COLUMN u int UNIQUE");
            assertEquals(5, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'R3_RB'"));
            assertEquals(2, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                    + "WHERE TABLE_NAME = 'R3_RB'"));
            assertEquals(histBefore + 4, count(
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY h WHERE h.ID = "
                            + "(SELECT ID FROM INFORMATION_SCHEMA.TABLES "
                            + "WHERE TABLE_NAME = 'R3_RB')"));
            // Reading rows inside the transaction also exercises eager row
            // materialization and the created/used sequences.
            assertQueryEquals(2, "SELECT COUNT(*) FROM r3_rb");
            assertQueryEquals("1,2", "SELECT GROUP_CONCAT(c ORDER BY a) FROM r3_rb");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");

            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'R3_RB'"));
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                    + "WHERE TABLE_NAME = 'R3_RB'"));
            assertEquals(indexBefore, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.INDEXES "
                    + "WHERE TABLE_NAME = 'R3_RB'"));
            assertEquals(histBefore, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY h "
                    + "WHERE h.ID = (SELECT ID FROM INFORMATION_SCHEMA.TABLES "
                    + "WHERE TABLE_NAME = 'R3_RB')"));
            assertEquals(seqBefore, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SEQUENCES"));
            assertQueryEquals(2, "SELECT COUNT(*) FROM r3_rb");
            assertQueryEquals(3, "SELECT SUM(a) FROM r3_rb");
            executeUpdate("INSERT INTO r3_rb VALUES(3)");
            assertQueryEquals(3, "SELECT COUNT(*) FROM r3_rb");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS r3_rb");
            executeUpdate("DROP SEQUENCE IF EXISTS r3_rb_seq");
        }
    }

    @Test
    public void addColumnValidationIsSideEffectFree() {
        executeUpdate("DROP TABLE IF EXISTS r3_v1");
        executeUpdate("DROP TABLE IF EXISTS r3_v2");
        executeUpdate("DROP TABLE IF EXISTS r3_v3");
        executeUpdate("DROP TABLE IF EXISTS r3_v4");
        executeUpdate("DROP SEQUENCE IF EXISTS r3_seq_bad");
        executeUpdate("DROP SEQUENCE IF EXISTS r3_seq_ok");
        try {
            executeUpdate("CREATE TABLE r3_v1(a int)");
            executeUpdate("INSERT INTO r3_v1 VALUES(1), (2)");
            assertSqlFails("ALTER TABLE r3_v1 ADD COLUMN c int NOT NULL",
                    ErrorCode.COLUMN_CONTAINS_NULL_VALUES_1);
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'R3_V1'"));

            assertSqlFails("ALTER TABLE r3_v1 ADD COLUMN d int DEFAULT -1 CHECK (d > 0)",
                    ErrorCode.CHECK_CONSTRAINT_VIOLATED_1);
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'R3_V1'"));

            executeUpdate("CREATE TABLE r3_v2(a int)");
            executeUpdate("INSERT INTO r3_v2 VALUES(1), (2)");
            assertSqlFails(
                    "ALTER TABLE r3_v2 ADD COLUMN b int GENERATED ALWAYS AS (a - 10) STORED "
                            + "CHECK (b > 0)",
                    ErrorCode.CHECK_CONSTRAINT_VIOLATED_1);
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'R3_V2'"));
            executeUpdate(
                    "ALTER TABLE r3_v2 ADD COLUMN b int GENERATED ALWAYS AS (a * 2) STORED CHECK (b > 0)");
            assertQueryEquals("2,4", "SELECT GROUP_CONCAT(b ORDER BY a) FROM r3_v2");

            executeUpdate("CREATE SEQUENCE r3_seq_bad START WITH -10");
            executeUpdate("CREATE TABLE r3_v3(a int)");
            executeUpdate("INSERT INTO r3_v3 VALUES(1), (2)");
            assertSqlFails(
                    "ALTER TABLE r3_v3 ADD COLUMN id int DEFAULT NEXTVAL('r3_seq_bad') CHECK (id > 0)",
                    ErrorCode.CHECK_CONSTRAINT_VIOLATED_1);
            // Failed validation must not consume the sequence.
            assertQueryEquals(-10, "SELECT NEXTVAL('r3_seq_bad')");
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'R3_V3'"));

            executeUpdate("CREATE SEQUENCE r3_seq_ok START WITH 1");
            executeUpdate("CREATE TABLE r3_v4(a int)");
            executeUpdate("INSERT INTO r3_v4 VALUES(1), (2), (3)");
            executeUpdate(
                    "ALTER TABLE r3_v4 ADD COLUMN id int DEFAULT NEXTVAL('r3_seq_ok') CHECK (id > 0)");
            assertQueryEquals("1,2,3", "SELECT GROUP_CONCAT(id ORDER BY a) FROM r3_v4");
            // Sequence defaults must be evaluated exactly once per existing row.
            assertQueryEquals(4, "SELECT NEXTVAL('r3_seq_ok')");

            executeUpdate("CREATE TABLE r3_auto(a int)");
            executeUpdate("INSERT INTO r3_auto VALUES(1), (2), (3)");
            executeUpdate("ALTER TABLE r3_auto ADD COLUMN id int AUTO_INCREMENT PRIMARY KEY");
            assertQueryEquals("1,2,3", "SELECT GROUP_CONCAT(id ORDER BY a) FROM r3_auto");
            executeUpdate("INSERT INTO r3_auto(a) VALUES(4)");
            assertQueryEquals(4, "SELECT id FROM r3_auto WHERE a = 4");
            executeUpdate("DROP TABLE r3_auto");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS r3_auto");
            executeUpdate("DROP TABLE IF EXISTS r3_v4");
            executeUpdate("DROP TABLE IF EXISTS r3_v3");
            executeUpdate("DROP TABLE IF EXISTS r3_v2");
            executeUpdate("DROP TABLE IF EXISTS r3_v1");
            executeUpdate("DROP SEQUENCE IF EXISTS r3_seq_ok");
            executeUpdate("DROP SEQUENCE IF EXISTS r3_seq_bad");
        }
    }

    @Test
    public void tempTableConstraintValidationUsesCurrentSession() {
        executeUpdate("DROP TABLE IF EXISTS r3_tp");
        executeUpdate("DROP TABLE IF EXISTS r3_tc1");
        executeUpdate("DROP TABLE IF EXISTS r3_tc2");
        executeUpdate("DROP TABLE IF EXISTS r3_tn1");
        executeUpdate("DROP TABLE IF EXISTS r3_tn2");
        try {
            executeUpdate("CREATE LOCAL TEMPORARY TABLE r3_tp(id int primary key)");
            executeUpdate("INSERT INTO r3_tp VALUES(1)");
            executeUpdate("CREATE LOCAL TEMPORARY TABLE r3_tc1(id int, pid int)");
            executeUpdate("INSERT INTO r3_tc1 VALUES(1, 1)");
            executeUpdate("ALTER TABLE r3_tc1 ADD CONSTRAINT r3_tc1_fk FOREIGN KEY(pid) "
                    + "REFERENCES r3_tp(id)");

            executeUpdate("CREATE LOCAL TEMPORARY TABLE r3_tc2(id int, pid int)");
            executeUpdate("INSERT INTO r3_tc2 VALUES(1, 99)");
            assertSqlFails("ALTER TABLE r3_tc2 ADD CONSTRAINT r3_tc2_fk FOREIGN KEY(pid) "
                    + "REFERENCES r3_tp(id)",
                    ErrorCode.REFERENTIAL_INTEGRITY_VIOLATED_PARENT_MISSING_1);

            executeUpdate("CREATE LOCAL TEMPORARY TABLE r3_tn1(a int)");
            executeUpdate("INSERT INTO r3_tn1 VALUES(1), (NULL)");
            assertSqlFails("ALTER TABLE r3_tn1 ADD CONSTRAINT r3_tn1_nn NOT NULL a",
                    ErrorCode.COLUMN_CONTAINS_NULL_VALUES_1);

            executeUpdate("CREATE LOCAL TEMPORARY TABLE r3_tn2(a int)");
            executeUpdate("INSERT INTO r3_tn2 VALUES(NULL)");
            assertSqlFails("ALTER TABLE r3_tn2 ALTER COLUMN a SET NOT NULL",
                    ErrorCode.COLUMN_CONTAINS_NULL_VALUES_1);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS r3_tn2");
            executeUpdate("DROP TABLE IF EXISTS r3_tn1");
            executeUpdate("DROP TABLE IF EXISTS r3_tc2");
            executeUpdate("DROP TABLE IF EXISTS r3_tc1");
            executeUpdate("DROP TABLE IF EXISTS r3_tp");
        }
    }

    @Test
    public void multipleColumnChecksKeepPerCheckEnforcement() {
        executeUpdate("DROP TABLE IF EXISTS r3_ck1");
        executeUpdate("DROP TABLE IF EXISTS r3_ck2");
        try {
            executeUpdate("CREATE TABLE r3_ck1(a int CHECK (a > 0) CHECK (a < 10) NOT ENFORCED)");
            executeUpdate("INSERT INTO r3_ck1 VALUES(20)");
            assertQueryEquals(20, "SELECT a FROM r3_ck1");
            assertSqlFails("INSERT INTO r3_ck1 VALUES(-5)",
                    ErrorCode.CHECK_CONSTRAINT_VIOLATED_1);

            executeUpdate(
                    "CREATE TABLE r3_ck2(b int CHECK (b > 0) NOT ENFORCED CHECK (b < 10))");
            executeUpdate("INSERT INTO r3_ck2 VALUES(-5)");
            assertQueryEquals(-5, "SELECT b FROM r3_ck2");
            assertSqlFails("INSERT INTO r3_ck2 VALUES(20)",
                    ErrorCode.CHECK_CONSTRAINT_VIOLATED_1);

            executeUpdate("ALTER TABLE r3_ck1 RENAME COLUMN a TO a2");
            executeUpdate("ALTER TABLE r3_ck2 RENAME COLUMN b TO b2");
            String ddl1 = String
                    .valueOf(queryObject("SELECT SQL FROM INFORMATION_SCHEMA.TABLES "
                            + "WHERE TABLE_NAME = 'R3_CK1'"));
            String ddl2 = String
                    .valueOf(queryObject("SELECT SQL FROM INFORMATION_SCHEMA.TABLES "
                            + "WHERE TABLE_NAME = 'R3_CK2'"));
            assertTrue(ddl1, ddl1.contains("A2 > 0") && ddl1.contains("A2 < 10"));
            assertTrue(ddl1, ddl1.contains("NOT ENFORCED"));
            assertTrue(ddl2, ddl2.contains("B2 > 0") && ddl2.contains("B2 < 10"));
            assertTrue(ddl2, ddl2.contains("NOT ENFORCED"));
            executeUpdate("INSERT INTO r3_ck1 VALUES(20)");
            assertSqlFails("INSERT INTO r3_ck1 VALUES(-5)",
                    ErrorCode.CHECK_CONSTRAINT_VIOLATED_1);
            executeUpdate("INSERT INTO r3_ck2 VALUES(-5)");
            assertSqlFails("INSERT INTO r3_ck2 VALUES(20)",
                    ErrorCode.CHECK_CONSTRAINT_VIOLATED_1);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS r3_ck2");
            executeUpdate("DROP TABLE IF EXISTS r3_ck1");
        }
    }

    @Test
    public void expressionRollbackSnapshotUsesStableIdentity() {
        executeUpdate("DROP TABLE IF EXISTS r3_ex1");
        executeUpdate("DROP TABLE IF EXISTS r3_ex2");
        executeUpdate("DROP TABLE IF EXISTS r3_ex3");
        try {
            executeUpdate("CREATE TABLE r3_ex1(a int, b int)");
            executeUpdate("INSERT INTO r3_ex1 VALUES(1, 7)");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE r3_ex1 ALTER COLUMN b SET EXPRESSION AS (a * 10)");
            executeUpdate("ALTER TABLE r3_ex1 RENAME COLUMN b TO c");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(7, "SELECT b FROM r3_ex1 WHERE a = 1");
            executeUpdate("UPDATE r3_ex1 SET b = 55 WHERE a = 1");
            assertQueryEquals(55, "SELECT b FROM r3_ex1 WHERE a = 1");

            executeUpdate("CREATE TABLE r3_ex2(a int, b int)");
            executeUpdate("INSERT INTO r3_ex2 VALUES(1, 9)");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE r3_ex2 ALTER COLUMN b SET EXPRESSION AS (a * 10)");
            executeUpdate("ALTER TABLE r3_ex2 ADD COLUMN c int DEFAULT 5");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(9, "SELECT b FROM r3_ex2 WHERE a = 1");
            executeUpdate("UPDATE r3_ex2 SET b = 33 WHERE a = 1");
            assertQueryEquals(33, "SELECT b FROM r3_ex2 WHERE a = 1");

            executeUpdate("CREATE TABLE r3_ex3(a int, b int)");
            executeUpdate("INSERT INTO r3_ex3 VALUES(1, 7)");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE r3_ex3 ALTER COLUMN b SET EXPRESSION AS (a * 10)");
            executeUpdate("ALTER TABLE r3_ex3 DROP COLUMN b");
            executeUpdate("ALTER TABLE r3_ex3 ADD COLUMN b int DEFAULT 8");
            assertQueryEquals(8, "SELECT b FROM r3_ex3 WHERE a = 1");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            // DROP/ADD COLUMN rollback must restore the original column layout
            // and the old column's non-generated state/value.
            assertEquals(2, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'R3_EX3'"));
            assertQueryEquals(7, "SELECT b FROM r3_ex3 WHERE a = 1");
            executeUpdate("UPDATE r3_ex3 SET b = 44 WHERE a = 1");
            assertQueryEquals(44, "SELECT b FROM r3_ex3 WHERE a = 1");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS r3_ex3");
            executeUpdate("DROP TABLE IF EXISTS r3_ex2");
            executeUpdate("DROP TABLE IF EXISTS r3_ex1");
        }
    }

    @Test
    public void transactionalLookupAndAuthCurrentState() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS r3_auth_t");
        executeUpdate("DROP TABLE IF EXISTS r3_auth_t2");
        executeUpdate("DROP USER IF EXISTS r3_iso1");
        executeUpdate("DROP USER IF EXISTS r3_iso2");
        executeUpdate("DROP USER IF EXISTS r3_auth_u1");
        executeUpdate("DROP USER IF EXISTS r3_auth_u2");
        executeUpdate("DROP ROLE IF EXISTS r3_auth_r1");
        executeUpdate("DROP ROLE IF EXISTS r3_auth_r1b");
        try {
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("CREATE USER r3_iso1 PASSWORD 'abc'");
            ServerSession session = serverSession();
            Database db = session.getDatabase();
            // Committed-snapshot lookup must not expose uncommitted DDL.
            assertNull(db.findUser(null, "R3_ISO1"));
            // Own-transaction/current lookup must see it.
            assertNotNull(db.findUser(session, "R3_ISO1"));
            assertNull("no-session findCurrent must stay committed-only",
                    db.getTransactionalDbObjectsArray()[DbObjectType.USER.value]
                            .findCurrent("R3_ISO1"));
            assertNotNull(db.getTransactionalDbObjectsArray()[DbObjectType.USER.value]
                    .findCurrent(session, "R3_ISO1"));
            executeUpdate("COMMIT");
            assertNotNull(db.findUser(null, "R3_ISO1"));

            executeUpdate("CREATE TABLE r3_auth_t(id int)");
            executeUpdate("CREATE TABLE r3_auth_t2(id int)");
            executeUpdate("CREATE USER r3_auth_u1 PASSWORD 'abc'");
            executeUpdate("CREATE USER r3_auth_u2 PASSWORD 'abc'");
            executeUpdate("CREATE ROLE r3_auth_r1");
            executeUpdate("GRANT SELECT ON r3_auth_t TO r3_auth_u2 GRANTED BY r3_auth_u1");
            executeUpdate("GRANT INSERT ON r3_auth_t2 TO r3_auth_u2 GRANTED BY r3_auth_r1");

            // Uncommitted role rename + role-mode GRANT must use current state.
            executeUpdate("ALTER ROLE r3_auth_r1 RENAME TO r3_auth_r1b");
            executeUpdate("GRANT r3_auth_r1b TO r3_auth_u1");
            executeUpdate("REVOKE r3_auth_r1b FROM r3_auth_u1");
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");

            Schema schema = db.getSchema(session, "PUBLIC");
            Table table = schema.getTableOrView(session, "R3_AUTH_T");
            Table table2 = schema.getTableOrView(session, "R3_AUTH_T2");
            User u2 = db.findUser(session, "R3_AUTH_U2");
            Right right = u2.getRightForObject(table);
            assertNotNull(right);
            assertEquals("R3_AUTH_U1", right.getGrantor());
            String sql = right.getCreateSQL();
            assertTrue(sql, sql.toUpperCase().contains("GRANTED BY"));
            assertTrue(sql, sql.toUpperCase().contains("R3_AUTH_U1"));
            Right right2 = u2.getRightForObject(table2);
            assertNotNull(right2);
            assertEquals("R3_AUTH_R1B", right2.getGrantor());
            String sql2 = right2.getCreateSQL();
            assertTrue(sql2, sql2.toUpperCase().contains("R3_AUTH_R1B"));
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS r3_auth_t2");
            executeUpdate("DROP TABLE IF EXISTS r3_auth_t");
            executeUpdate("DROP ROLE IF EXISTS r3_auth_r1b");
            executeUpdate("DROP ROLE IF EXISTS r3_auth_r1");
            executeUpdate("DROP USER IF EXISTS r3_auth_u2");
            executeUpdate("DROP USER IF EXISTS r3_auth_u1");
            executeUpdate("DROP USER IF EXISTS r3_iso2");
            executeUpdate("DROP USER IF EXISTS r3_iso1");
        }
    }

    @Test
    public void duplicatePrevalidationAndParserRejectIdentityConflicts() {
        executeUpdate("DROP TABLE IF EXISTS r3_dup");
        executeUpdate("DROP SEQUENCE IF EXISTS r3_pseq");
        try {
            executeUpdate("CREATE LOCAL TEMPORARY TABLE r3_dup(a int, b varchar)");
            executeUpdate("INSERT INTO r3_dup VALUES(1, 'x'), (1, 'x'), (2, 'y')");
            assertSqlFails("CREATE UNIQUE INDEX r3_dup_i ON r3_dup(a, b)",
                    ErrorCode.DUPLICATE_KEY_1);
            assertSqlFails("ALTER TABLE r3_dup ADD CONSTRAINT r3_dup_u UNIQUE(a, b)",
                    ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("DROP TABLE r3_dup");

            executeUpdate("CREATE TABLE r3_dup(a int, b varchar)");
            executeUpdate("INSERT INTO r3_dup VALUES(1, 'x'), (1, 'x'), (2, 'y')");
            assertSqlFails("ALTER TABLE r3_dup ADD COLUMN c int DEFAULT 5 UNIQUE",
                    ErrorCode.DUPLICATE_KEY_1);
            assertEquals(2, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'R3_DUP'"));
            executeUpdate("DELETE FROM r3_dup WHERE a = 1");
            executeUpdate("ALTER TABLE r3_dup ADD COLUMN c int DEFAULT 5 UNIQUE");
            assertQueryEquals(5, "SELECT c FROM r3_dup WHERE a = 2");

            executeUpdate("CREATE SEQUENCE r3_pseq");
            assertSqlFails("CREATE TABLE r3_p1(a int AUTO_INCREMENT SEQUENCE r3_pseq)");
            assertSqlFails(
                    "CREATE TABLE r3_p2(a int SEQUENCE r3_pseq PRIMARY KEY AUTO_INCREMENT)");
            assertSqlFails(
                    "CREATE TABLE r3_p3(a int GENERATED ALWAYS AS IDENTITY SEQUENCE r3_pseq)");
            assertSqlFails(
                    "CREATE TABLE r3_p4(a int GENERATED ALWAYS AS (a + 1) STORED SEQUENCE r3_pseq)");
            assertSqlFails("CREATE TABLE r3_p5(a int SEQUENCE r3_pseq SEQUENCE r3_pseq)");
            assertSqlFails("CREATE TABLE r3_p6(a int PRIMARY KEY AUTO_INCREMENT AUTO_INCREMENT)");
            assertSqlFails("CREATE TABLE r3_p7(a int PRIMARY KEY PRIMARY KEY)");
            assertSqlFails("CREATE TABLE r3_p8(a int IDENTITY PRIMARY KEY)");
            assertSqlFails(
                    "ALTER TABLE r3_dup ADD COLUMN d int PRIMARY KEY AUTO_INCREMENT SEQUENCE r3_pseq");
            executeUpdate("DROP TABLE IF EXISTS r3_ok_auto");
            executeUpdate("CREATE TABLE r3_ok_auto(a int PRIMARY KEY AUTO_INCREMENT)");
            executeUpdate("INSERT INTO r3_ok_auto(a) VALUES(NULL)");
            assertQueryEquals(1, "SELECT a FROM r3_ok_auto");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS r3_ok_auto");
            executeUpdate("DROP TABLE IF EXISTS r3_p1");
            executeUpdate("DROP TABLE IF EXISTS r3_p2");
            executeUpdate("DROP TABLE IF EXISTS r3_p3");
            executeUpdate("DROP TABLE IF EXISTS r3_p4");
            executeUpdate("DROP TABLE IF EXISTS r3_p5");
            executeUpdate("DROP TABLE IF EXISTS r3_p6");
            executeUpdate("DROP TABLE IF EXISTS r3_p7");
            executeUpdate("DROP TABLE IF EXISTS r3_p8");
            executeUpdate("DROP TABLE IF EXISTS r3_dup");
            executeUpdate("DROP SEQUENCE IF EXISTS r3_pseq");
        }
    }
}
