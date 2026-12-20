/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.common.exceptions.DbException;
import com.lealone.db.Constants;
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
 * Second round DDL audit regressions: atomic ALTER ADD rollback, expression
 * rollback snapshots, identity/default validation, GRANTED BY current-state
 * lookup, alter-history column parsing, REPACK locking/transaction rules,
 * unique duplicate validation, and temp/permanent constraint name uniqueness.
 */
public class DdlSecondRoundAuditFixTest extends SqlAssertTestBase {

    private int count(String sql) {
        return ((Number) queryObject(sql)).intValue();
    }

    @Test
    public void alterTableAddRollbackIsAtomic() {
        executeUpdate("DROP TABLE IF EXISTS r2_add_atomic");
        try {
            executeUpdate("CREATE TABLE r2_add_atomic(a int)");
            int historyBefore = count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY");

            assertSqlFails("ALTER TABLE r2_add_atomic ADD COLUMN b int "
                    + "CONSTRAINT r2_ck_bad CHECK (no_such > 0)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'R2_ADD_ATOMIC'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                    + "WHERE TABLE_NAME = 'R2_ADD_ATOMIC'");
            assertQueryEquals(historyBefore,
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY");
            executeUpdate("INSERT INTO r2_add_atomic VALUES(1)");

            assertSqlFails("ALTER TABLE r2_add_atomic ADD ("
                    + "b int CONSTRAINT r2_ck1 CHECK (b > 0), "
                    + "c int CONSTRAINT r2_ck2 CHECK (no_such > 0))");
            assertQueryEquals(1, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'R2_ADD_ATOMIC'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                    + "WHERE TABLE_NAME = 'R2_ADD_ATOMIC'");
            assertQueryEquals(historyBefore,
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY");
            executeUpdate("INSERT INTO r2_add_atomic VALUES(2)");

            assertSqlFails("ALTER TABLE r2_add_atomic ADD COLUMN b int DEFAULT -1 "
                    + "CONSTRAINT r2_ck_default CHECK (b > 0)",
                    ErrorCode.CHECK_CONSTRAINT_VIOLATED_1);
            assertQueryEquals(1, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'R2_ADD_ATOMIC'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                    + "WHERE TABLE_NAME = 'R2_ADD_ATOMIC'");
            assertQueryEquals(historyBefore,
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY");
            assertQueryEquals(2, "SELECT COUNT(*) FROM r2_add_atomic");
            executeUpdate("INSERT INTO r2_add_atomic VALUES(3)");
            assertQueryEquals(3, "SELECT COUNT(*) FROM r2_add_atomic");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS r2_add_atomic");
        }
    }

    @Test
    public void setDropExpressionRollbackLifoAndCurrentColumn() {
        executeUpdate("DROP TABLE IF EXISTS r2_expr");
        executeUpdate("DROP TABLE IF EXISTS r2_expr_clone");
        try {
            executeUpdate("CREATE TABLE r2_expr(a int, b int)");
            executeUpdate("INSERT INTO r2_expr VALUES(1, 7), (2, 8)");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE r2_expr ALTER COLUMN b SET EXPRESSION AS (a * 10)");
            assertQueryEquals(10, "SELECT b FROM r2_expr WHERE a = 1");
            executeUpdate("ALTER TABLE r2_expr ALTER COLUMN b SET EXPRESSION AS (a * 100)");
            assertQueryEquals(100, "SELECT b FROM r2_expr WHERE a = 1");
            executeUpdate("ALTER TABLE r2_expr ALTER COLUMN b DROP EXPRESSION");
            assertQueryEquals(100, "SELECT b FROM r2_expr WHERE a = 1");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(7, "SELECT b FROM r2_expr WHERE a = 1");
            assertQueryEquals(8, "SELECT b FROM r2_expr WHERE a = 2");
            executeUpdate("UPDATE r2_expr SET b = 55 WHERE a = 1");
            assertQueryEquals(55, "SELECT b FROM r2_expr WHERE a = 1");

            // SET EXPRESSION followed by ADD COLUMN replaces the Column object in
            // the table with a clone; rollback must restore the current object.
            executeUpdate("CREATE TABLE r2_expr_clone(a int, b int)");
            executeUpdate("INSERT INTO r2_expr_clone VALUES(1, 9)");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE r2_expr_clone ALTER COLUMN b SET EXPRESSION AS (a * 10)");
            executeUpdate("ALTER TABLE r2_expr_clone ADD COLUMN c int DEFAULT 5");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(9, "SELECT b FROM r2_expr_clone WHERE a = 1");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS r2_expr_clone");
            executeUpdate("DROP TABLE IF EXISTS r2_expr");
        }
    }

    @Test
    public void defaultRejectsIdentityAndParserRejectsCombinations() {
        executeUpdate("DROP TABLE IF EXISTS r2_identity");
        executeUpdate("DROP TABLE IF EXISTS r2_seqcol");
        executeUpdate("DROP SEQUENCE IF EXISTS r2_dseq");
        try {
            executeUpdate("CREATE TABLE r2_identity(a int GENERATED ALWAYS AS IDENTITY)");
            assertSqlFails("ALTER TABLE r2_identity ALTER COLUMN a SET DEFAULT 1");
            assertSqlFails("ALTER TABLE r2_identity ALTER COLUMN a DROP DEFAULT");

            executeUpdate("CREATE SEQUENCE r2_dseq");
            executeUpdate("CREATE TABLE r2_seqcol(a int SEQUENCE r2_dseq)");
            assertSqlFails("ALTER TABLE r2_seqcol ALTER COLUMN a SET DEFAULT 1");
            assertSqlFails("ALTER TABLE r2_seqcol ALTER COLUMN a DROP DEFAULT");

            assertSqlFails("CREATE TABLE r2_bad1(a int DEFAULT 1 AUTO_INCREMENT)");
            assertSqlFails(
                    "CREATE TABLE r2_bad2(a int GENERATED ALWAYS AS (a + 1) STORED AUTO_INCREMENT)");
            assertSqlFails("CREATE TABLE r2_bad3(a int GENERATED ALWAYS AS IDENTITY AUTO_INCREMENT)");
            assertSqlFails("CREATE TABLE r2_bad4(a int GENERATED ALWAYS AS IDENTITY IDENTITY)");
            assertSqlFails("CREATE TABLE r2_bad5(a int IDENTITY DEFAULT 1)");
            assertSqlFails("CREATE TABLE r2_bad6(a int DEFAULT 1 IDENTITY)");
            assertSqlFails("CREATE TABLE r2_bad7(a int PRIMARY KEY AUTO_INCREMENT AUTO_INCREMENT)");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS r2_bad1");
            executeUpdate("DROP TABLE IF EXISTS r2_bad2");
            executeUpdate("DROP TABLE IF EXISTS r2_bad3");
            executeUpdate("DROP TABLE IF EXISTS r2_bad4");
            executeUpdate("DROP TABLE IF EXISTS r2_bad5");
            executeUpdate("DROP TABLE IF EXISTS r2_bad6");
            executeUpdate("DROP TABLE IF EXISTS r2_bad7");
            executeUpdate("DROP TABLE IF EXISTS r2_seqcol");
            executeUpdate("DROP SEQUENCE IF EXISTS r2_dseq");
            executeUpdate("DROP TABLE IF EXISTS r2_identity");
        }
    }

    @Test
    public void grantedByUsesCurrentStateAndRepairsMetadata() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS r2_gb1");
        executeUpdate("DROP TABLE IF EXISTS r2_gb2");
        executeUpdate("DROP USER IF EXISTS r2_gb_u1");
        executeUpdate("DROP USER IF EXISTS r2_gb_u2");
        executeUpdate("DROP USER IF EXISTS r2_gb_u3");
        executeUpdate("DROP ROLE IF EXISTS r2_gb_r1");
        executeUpdate("DROP ROLE IF EXISTS r2_gb_r2");
        try {
            executeUpdate("CREATE TABLE r2_gb1(id int)");
            executeUpdate("CREATE TABLE r2_gb2(id int)");
            executeUpdate("CREATE USER r2_gb_u1 PASSWORD 'abc'");
            executeUpdate("CREATE USER r2_gb_u2 PASSWORD 'abc'");
            executeUpdate("CREATE ROLE r2_gb_r1");
            executeUpdate("GRANT SELECT ON r2_gb1 TO r2_gb_u2 GRANTED BY r2_gb_u1");
            executeUpdate("GRANT INSERT ON r2_gb2 TO r2_gb_u2 GRANTED BY r2_gb_r1");

            ServerSession session = (ServerSession) ((JdbcConnection) conn).getSession();
            Database db = session.getDatabase();
            Schema schema = db.getSchema(session, Constants.SCHEMA_MAIN);
            Table t1 = schema.findTableOrView(session, "R2_GB1");
            Table t2 = schema.findTableOrView(session, "R2_GB2");
            User u2 = db.findUser(session, "R2_GB_U2");
            Right right1 = u2.getRightForObject(t1);
            Right right2 = u2.getRightForObject(t2);
            assertNotNull(right1);
            assertNotNull(right2);

            executeUpdate("ALTER USER r2_gb_u1 RENAME TO r2_gb_u3");
            assertEquals("R2_GB_U3", right1.getGrantor());
            String sql1 = right1.getCreateSQL();
            assertTrue(sql1, sql1.toUpperCase().contains("GRANTED BY"));
            assertTrue(sql1, sql1.toUpperCase().contains("R2_GB_U3"));
            assertFalse(sql1, sql1.toUpperCase().contains("R2_GB_U1"));
            assertQueryEquals("R2_GB_U3",
                    "SELECT GRANTOR FROM INFORMATION_SCHEMA.TABLE_PRIVILEGES "
                            + "WHERE TABLE_NAME = 'R2_GB1' AND GRANTEE = 'R2_GB_U2' "
                            + "AND PRIVILEGE_TYPE = 'SELECT'");

            executeUpdate("ALTER ROLE r2_gb_r1 RENAME TO r2_gb_r2");
            assertEquals("R2_GB_R2", right2.getGrantor());
            String sql2 = right2.getCreateSQL();
            assertTrue(sql2, sql2.toUpperCase().contains("R2_GB_R2"));

            executeUpdate("DROP ROLE r2_gb_r2");
            assertNull(right2.getGrantor());
            assertFalse(right2.getCreateSQL().toUpperCase().contains("GRANTED BY"));
            assertQueryNull("SELECT GRANTOR FROM INFORMATION_SCHEMA.TABLE_PRIVILEGES "
                    + "WHERE TABLE_NAME = 'R2_GB2' AND GRANTEE = 'R2_GB_U2' "
                    + "AND PRIVILEGE_TYPE = 'INSERT'");

            executeUpdate("DROP USER r2_gb_u3");
            assertNull(right1.getGrantor());
            assertFalse(right1.getCreateSQL().toUpperCase().contains("GRANTED BY"));
            assertQueryNull("SELECT GRANTOR FROM INFORMATION_SCHEMA.TABLE_PRIVILEGES "
                    + "WHERE TABLE_NAME = 'R2_GB1' AND GRANTEE = 'R2_GB_U2' "
                    + "AND PRIVILEGE_TYPE = 'SELECT'");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS r2_gb1");
            executeUpdate("DROP TABLE IF EXISTS r2_gb2");
            executeUpdate("DROP USER IF EXISTS r2_gb_u3");
            executeUpdate("DROP USER IF EXISTS r2_gb_u1");
            executeUpdate("DROP USER IF EXISTS r2_gb_u2");
            executeUpdate("DROP ROLE IF EXISTS r2_gb_r2");
            executeUpdate("DROP ROLE IF EXISTS r2_gb_r1");
        }
    }

    @Test
    public void namedNotNullHistoryParserConsumesTrailingClauses() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS r2_hist");
        executeUpdate("DROP SEQUENCE IF EXISTS r2_hseq");
        try {
            executeUpdate("CREATE SEQUENCE r2_hseq");
            ServerSession session = (ServerSession) ((JdbcConnection) conn).getSession();
            String columnSql = "a INTEGER CONSTRAINT r2_hist_nn NOT NULL NULL_TO_DEFAULT "
                    + "SEQUENCE r2_hseq SELECTIVITY 50 COMMENT 'hist comment' CHECK (a > 0)";
            Column parsed = (Column) session.createParser().parseColumnForTable(columnSql);
            assertEquals("R2_HIST_NN", parsed.getNotNullConstraintName());
            assertFalse(parsed.isNullable());
            assertNotNull(parsed.getSequence());
            assertEquals(50, parsed.getSelectivity());
            assertEquals("hist comment", parsed.getComment());
            assertNotNull(parsed.getCheckConstraint(session, "A"));
            String ddl = parsed.getCreateSQL();
            assertTrue(ddl, ddl.contains("R2_HIST_NN"));
            assertTrue(ddl, ddl.contains("NULL_TO_DEFAULT"));
            assertTrue(ddl, ddl.contains("SELECTIVITY 50"));
            assertTrue(ddl, ddl.contains("COMMENT 'hist comment'"));
            assertTrue(ddl, ddl.contains("CHECK"));

            try {
                session.createParser().parseColumnForTable(
                        "a INTEGER CONSTRAINT r2_bad_nn NOT NULL BOGUS_TOKEN");
                fail("trailing garbage must be rejected");
            } catch (DbException e) {
                assertException(e, ErrorCode.SYNTAX_ERROR_1);
            }

            executeUpdate("CREATE TABLE r2_hist(a int)");
            executeUpdate("INSERT INTO r2_hist VALUES(1)");
            executeUpdate("ALTER TABLE r2_hist ADD COLUMN b int DEFAULT 5 NULL_TO_DEFAULT "
                    + "SELECTIVITY 50 COMMENT 'hist b' CONSTRAINT r2_hist_b NOT NULL CHECK (b > 0)");
            assertQueryEquals(5, "SELECT b FROM r2_hist WHERE a = 1");
            executeUpdate("INSERT INTO r2_hist(a) VALUES(2)");
            assertQueryEquals(5, "SELECT b FROM r2_hist WHERE a = 2");
            executeUpdate("UPDATE r2_hist SET b = NULL WHERE a = 1");
            assertQueryEquals(5, "SELECT b FROM r2_hist WHERE a = 1");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS r2_hist");
            executeUpdate("DROP SEQUENCE IF EXISTS r2_hseq");
        }
    }

    @Test
    public void repackRejectsTransactionAndKeepsLocks() {
        executeUpdate("DROP TABLE IF EXISTS r2_repack");
        try {
            executeUpdate("CREATE TABLE r2_repack(a int)");
            executeUpdate("INSERT INTO r2_repack VALUES(1), (2)");
            executeUpdate("SET AUTOCOMMIT FALSE");
            assertSqlFails("REPACK r2_repack", ErrorCode.COMMIT_ROLLBACK_NOT_ALLOWED);
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertUpdateCount(0, "REPACK r2_repack");
            assertQueryEquals(2, "SELECT COUNT(*) FROM r2_repack");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS r2_repack");
        }
    }

    @Test
    public void uniqueIndexAndConstraintValidateExistingDuplicates() {
        executeUpdate("DROP TABLE IF EXISTS r2_u1");
        executeUpdate("DROP TABLE IF EXISTS r2_u2");
        executeUpdate("DROP TABLE IF EXISTS r2_u3");
        executeUpdate("DROP TABLE IF EXISTS r2_u4");
        try {
            executeUpdate("CREATE TABLE r2_u1(a int, b int)");
            executeUpdate("INSERT INTO r2_u1 VALUES(1, 1), (1, 2)");
            assertSqlFails("CREATE UNIQUE INDEX r2_u1_i ON r2_u1(a)",
                    ErrorCode.DUPLICATE_KEY_1);
            assertQueryEquals(0, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.INDEXES "
                    + "WHERE INDEX_NAME = 'R2_U1_I'");
            assertSqlFails("ALTER TABLE r2_u1 ADD CONSTRAINT r2_u1_c UNIQUE(a)",
                    ErrorCode.DUPLICATE_KEY_1);
            assertQueryEquals(0, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                    + "WHERE CONSTRAINT_NAME = 'R2_U1_C'");
            executeUpdate("INSERT INTO r2_u1 VALUES(2, 3)");

            executeUpdate("CREATE TABLE r2_u2(a int, b int)");
            executeUpdate("INSERT INTO r2_u2 VALUES(1, NULL), (1, NULL)");
            assertSqlFails("CREATE UNIQUE INDEX r2_u2_i ON r2_u2(a, b) NULLS NOT DISTINCT",
                    ErrorCode.DUPLICATE_KEY_1);
            assertSqlFails("ALTER TABLE r2_u2 ADD CONSTRAINT r2_u2_c "
                    + "UNIQUE NULLS NOT DISTINCT (a, b)", ErrorCode.DUPLICATE_KEY_1);
            assertQueryEquals(0, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                    + "WHERE CONSTRAINT_NAME = 'R2_U2_C'");

            executeUpdate("CREATE TABLE r2_u3(a int)");
            executeUpdate("INSERT INTO r2_u3 VALUES(NULL), (NULL)");
            executeUpdate("CREATE UNIQUE INDEX r2_u3_ok ON r2_u3(a)");
            assertSqlFails("CREATE UNIQUE INDEX r2_u3_bad ON r2_u3(a) NULLS NOT DISTINCT",
                    ErrorCode.DUPLICATE_KEY_1);
            assertSqlFails("ALTER TABLE r2_u3 ADD CONSTRAINT r2_u3_bad_c "
                    + "UNIQUE NULLS NOT DISTINCT (a)", ErrorCode.DUPLICATE_KEY_1);
            assertQueryEquals(0, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.INDEXES "
                    + "WHERE INDEX_NAME = 'R2_U3_BAD'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                    + "WHERE CONSTRAINT_NAME = 'R2_U3_BAD_C'");
            executeUpdate("ALTER TABLE r2_u3 ADD CONSTRAINT r2_u3_ok_c UNIQUE(a)");

            executeUpdate("CREATE TABLE r2_u4(a int, b int)");
            executeUpdate("INSERT INTO r2_u4 VALUES(1, 7), (2, 7)");
            assertSqlFails("ALTER TABLE r2_u4 ADD COLUMN c int DEFAULT 9 UNIQUE",
                    ErrorCode.DUPLICATE_KEY_1);
            assertQueryEquals(2, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'R2_U4'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                    + "WHERE TABLE_NAME = 'R2_U4'");

            executeUpdate("CREATE LOCAL TEMPORARY TABLE r2_tmp_u(a int)");
            executeUpdate("INSERT INTO r2_tmp_u VALUES(1), (1)");
            assertSqlFails("CREATE UNIQUE INDEX r2_tmp_u_i ON r2_tmp_u(a)",
                    ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("DROP TABLE r2_tmp_u");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS r2_u4");
            executeUpdate("DROP TABLE IF EXISTS r2_u3");
            executeUpdate("DROP TABLE IF EXISTS r2_u2");
            executeUpdate("DROP TABLE IF EXISTS r2_u1");
            executeUpdate("DROP TABLE IF EXISTS r2_tmp_u");
        }
    }

    @Test
    public void namedConstraintUniquenessAcrossTemporaryTables() {
        executeUpdate("DROP TABLE IF EXISTS r2_perm1");
        executeUpdate("DROP TABLE IF EXISTS r2_perm2");
        executeUpdate("DROP TABLE IF EXISTS r2_perm3");
        executeUpdate("DROP TABLE IF EXISTS r2_perm4");
        executeUpdate("DROP TABLE IF EXISTS r2_tmp1");
        executeUpdate("DROP TABLE IF EXISTS r2_tmp2");
        executeUpdate("DROP TABLE IF EXISTS r2_tmp3");
        try {
            executeUpdate("CREATE TABLE r2_perm1(a int CONSTRAINT r2_dup_nn NOT NULL, "
                    + "CONSTRAINT r2_dup_ck CHECK (a > 0))");
            executeUpdate("CREATE LOCAL TEMPORARY TABLE r2_tmp1(a int)");
            assertSqlFails("ALTER TABLE r2_tmp1 ADD CONSTRAINT r2_dup_ck CHECK (a > 0)",
                    ErrorCode.CONSTRAINT_ALREADY_EXISTS_1);
            assertSqlFails("ALTER TABLE r2_tmp1 ADD CONSTRAINT r2_dup_nn CHECK (a > 0)",
                    ErrorCode.CONSTRAINT_ALREADY_EXISTS_1);

            executeUpdate("CREATE LOCAL TEMPORARY TABLE r2_tmp2(a int CONSTRAINT r2_dup2_nn NOT NULL)");
            assertSqlFails("CREATE TABLE r2_perm2(a int CONSTRAINT r2_dup2_nn NOT NULL)",
                    ErrorCode.CONSTRAINT_ALREADY_EXISTS_1);

            executeUpdate("CREATE LOCAL TEMPORARY TABLE r2_tmp3(a int)");
            executeUpdate("ALTER TABLE r2_tmp3 ADD CONSTRAINT r2_dup3_ck CHECK (a > 0)");
            assertSqlFails("CREATE TABLE r2_perm3(a int CONSTRAINT r2_dup3_ck NOT NULL)",
                    ErrorCode.CONSTRAINT_ALREADY_EXISTS_1);
            assertSqlFails("CREATE TABLE r2_perm4(a int, CONSTRAINT r2_dup3_ck CHECK (a > 0))",
                    ErrorCode.CONSTRAINT_ALREADY_EXISTS_1);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS r2_perm4");
            executeUpdate("DROP TABLE IF EXISTS r2_perm3");
            executeUpdate("DROP TABLE IF EXISTS r2_perm2");
            executeUpdate("DROP TABLE IF EXISTS r2_perm1");
            executeUpdate("DROP TABLE IF EXISTS r2_tmp3");
            executeUpdate("DROP TABLE IF EXISTS r2_tmp2");
            executeUpdate("DROP TABLE IF EXISTS r2_tmp1");
        }
    }
}
