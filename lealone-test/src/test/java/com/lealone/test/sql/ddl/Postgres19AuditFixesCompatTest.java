/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import java.sql.ResultSet;
import java.sql.SQLException;

import org.junit.Test;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Regression coverage for DDL/parser/generated-column audit fixes.
 */
public class Postgres19AuditFixesCompatTest extends SqlAssertTestBase {

    private String findSql(String query) {
        try (ResultSet r = stmt.executeQuery(query)) {
            while (r.next()) {
                String s = r.getString(1);
                if (s != null)
                    return s;
            }
        } catch (SQLException e) {
            throw DbException.convert(e);
        }
        return null;
    }

    @Test
    public void addConstraintValidationDefaults() {
        executeUpdate("DROP TABLE IF EXISTS p19af_ck");
        executeUpdate("DROP TABLE IF EXISTS p19af_fk");
        executeUpdate("DROP TABLE IF EXISTS p19af_pk");
        try {
            executeUpdate("CREATE TABLE p19af_ck(a int)");
            executeUpdate("INSERT INTO p19af_ck VALUES(-1)");
            assertSqlFails("ALTER TABLE p19af_ck ADD CONSTRAINT p19af_ck_c1 CHECK (a > 0)",
                    ErrorCode.CHECK_CONSTRAINT_VIOLATED_1);
            assertSqlFails(
                    "ALTER TABLE p19af_ck ADD CONSTRAINT p19af_ck_c2 CHECK (a > 0) ENFORCED",
                    ErrorCode.CHECK_CONSTRAINT_VIOLATED_1);
            executeUpdate(
                    "ALTER TABLE p19af_ck ADD CONSTRAINT p19af_ck_c3 CHECK (a > 0) NOT ENFORCED");
            executeUpdate(
                    "ALTER TABLE p19af_ck ADD CONSTRAINT p19af_ck_c4 CHECK (a > 0) NOCHECK");
            assertQueryEquals(2,
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                            + "WHERE TABLE_NAME = 'P19AF_CK'");

            executeUpdate("CREATE TABLE p19af_pk(id int primary key)");
            executeUpdate("CREATE TABLE p19af_fk(id int, pid int)");
            executeUpdate("INSERT INTO p19af_fk VALUES(1, 999)");
            assertSqlFails("ALTER TABLE p19af_fk ADD CONSTRAINT p19af_fk1 "
                    + "FOREIGN KEY(pid) REFERENCES p19af_pk(id)",
                    ErrorCode.REFERENTIAL_INTEGRITY_VIOLATED_PARENT_MISSING_1);
            executeUpdate("ALTER TABLE p19af_fk ADD CONSTRAINT p19af_fk2 "
                    + "FOREIGN KEY(pid) REFERENCES p19af_pk(id) NOT ENFORCED");
            executeUpdate("INSERT INTO p19af_fk VALUES(2, 888)");
            executeUpdate("ALTER TABLE p19af_fk ADD CONSTRAINT p19af_fk3 "
                    + "FOREIGN KEY(pid) REFERENCES p19af_pk(id) NOCHECK");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS p19af_fk");
            executeUpdate("DROP TABLE IF EXISTS p19af_pk");
            executeUpdate("DROP TABLE IF EXISTS p19af_ck");
        }
    }

    @Test
    public void setExpressionTransactionalVisibility() {
        executeUpdate("DROP TABLE IF EXISTS p19af_expr");
        try {
            executeUpdate("CREATE TABLE p19af_expr(a int, b int)");
            executeUpdate("INSERT INTO p19af_expr VALUES(1, 100), (2, 200)");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE p19af_expr ALTER COLUMN b SET EXPRESSION AS (a * 10)");
            assertQueryEquals(10, "SELECT b FROM p19af_expr WHERE a = 1");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(100, "SELECT b FROM p19af_expr WHERE a = 1");
            executeUpdate("UPDATE p19af_expr SET b = 123 WHERE a = 1");
            assertQueryEquals(123, "SELECT b FROM p19af_expr WHERE a = 1");

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE p19af_expr ALTER COLUMN b SET EXPRESSION AS (a * 10)");
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(10, "SELECT b FROM p19af_expr WHERE a = 1");
            executeUpdate("UPDATE p19af_expr SET a = 5 WHERE a = 1");
            assertQueryEquals(50, "SELECT b FROM p19af_expr WHERE a = 5");

            assertSqlFails(
                    "ALTER TABLE p19af_expr ALTER COLUMN b SET EXPRESSION AS (no_such_col + 1)",
                    ErrorCode.COLUMN_NOT_FOUND_1);
            executeUpdate("INSERT INTO p19af_expr(a) VALUES(3)");
            assertQueryEquals(30, "SELECT b FROM p19af_expr WHERE a = 3");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS p19af_expr");
        }
    }

    @Test
    public void namedNotNullConstraints() {
        executeUpdate("DROP TABLE IF EXISTS p19af_nn");
        executeUpdate("DROP TABLE IF EXISTS p19af_pk_nn");
        try {
            executeUpdate("CREATE TABLE p19af_nn(a int CONSTRAINT p19af_nn_a NOT NULL, b int)");
            assertSqlFails("ALTER TABLE p19af_nn ADD CONSTRAINT p19af_nn_a CHECK (a > 0)",
                    ErrorCode.CONSTRAINT_ALREADY_EXISTS_1);
            executeUpdate("ALTER TABLE p19af_nn ADD CONSTRAINT p19af_nn_b NOT NULL b");
            assertSqlFails("ALTER TABLE p19af_nn ADD CONSTRAINT p19af_nn_b NOT NULL a",
                    ErrorCode.CONSTRAINT_ALREADY_EXISTS_1);
            executeUpdate("ALTER TABLE p19af_nn RENAME CONSTRAINT p19af_nn_b TO p19af_nn_b2");
            assertQueryEquals("P19AF_NN_B2",
                    "SELECT CONSTRAINT_NAME FROM INFORMATION_SCHEMA.CONSTRAINTS "
                            + "WHERE TABLE_NAME = 'P19AF_NN' AND CONSTRAINT_NAME = 'P19AF_NN_B2'");
            executeUpdate("ALTER TABLE p19af_nn DROP CONSTRAINT p19af_nn_b2");
            executeUpdate("INSERT INTO p19af_nn VALUES(1, NULL)");

            executeUpdate("CREATE TABLE p19af_pk_nn(a int PRIMARY KEY "
                    + "CONSTRAINT p19af_pk_nn_a NOT NULL)");
            assertSqlFails("ALTER TABLE p19af_pk_nn DROP CONSTRAINT p19af_pk_nn_a",
                    ErrorCode.COLUMN_IS_PART_OF_INDEX_1);
            assertSqlFails("INSERT INTO p19af_pk_nn VALUES(NULL)",
                    ErrorCode.NULL_NOT_ALLOWED);

            executeUpdate("DROP TABLE IF EXISTS p19af_nn_null");
            executeUpdate("CREATE TABLE p19af_nn_null(a int)");
            executeUpdate("INSERT INTO p19af_nn_null VALUES(NULL)");
            assertSqlFails(
                    "ALTER TABLE p19af_nn_null ADD CONSTRAINT p19af_nn_null_a NOT NULL a",
                    ErrorCode.COLUMN_CONTAINS_NULL_VALUES_1);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS p19af_nn_null");
            executeUpdate("DROP TABLE IF EXISTS p19af_pk_nn");
            executeUpdate("DROP TABLE IF EXISTS p19af_nn");
        }
    }

    @Test
    public void namedColumnConstraintParsing() {
        executeUpdate("DROP TABLE IF EXISTS p19af_pc1");
        executeUpdate("DROP TABLE IF EXISTS p19af_pc2");
        try {
            executeUpdate("CREATE TABLE p19af_pc1(a int CONSTRAINT p19af_c1 NOT NULL "
                    + "CHECK (a > 0))");
            assertQueryEquals(1, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                    + "WHERE TABLE_NAME = 'P19AF_PC1' AND CONSTRAINT_TYPE = 'NOT NULL'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                    + "WHERE TABLE_NAME = 'P19AF_PC1' AND CONSTRAINT_TYPE = 'CHECK'");

            executeUpdate("CREATE TABLE p19af_pc2(a int CONSTRAINT p19af_c2 UNIQUE "
                    + "CHECK (a > 0))");
            assertQueryEquals("UNIQUE", "SELECT CONSTRAINT_TYPE FROM INFORMATION_SCHEMA.CONSTRAINTS "
                    + "WHERE TABLE_NAME = 'P19AF_PC2' AND CONSTRAINT_NAME = 'P19AF_C2'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                    + "WHERE TABLE_NAME = 'P19AF_PC2'");

            executeUpdate(
                    "ALTER TABLE p19af_pc2 ADD COLUMN b int CONSTRAINT p19af_ck_b CHECK (b > 0)");
            assertQueryEquals("CHECK",
                    "SELECT CONSTRAINT_TYPE FROM INFORMATION_SCHEMA.CONSTRAINTS "
                            + "WHERE TABLE_NAME = 'P19AF_PC2' AND CONSTRAINT_NAME = 'P19AF_CK_B'");
            executeUpdate("ALTER TABLE p19af_pc2 ADD COLUMN c int CONSTRAINT p19af_ck_c NOT NULL "
                    + "CHECK (c > 0)");
            assertQueryEquals(2, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                    + "WHERE TABLE_NAME = 'P19AF_PC2' AND CONSTRAINT_NAME IN "
                    + "('P19AF_CK_B', 'P19AF_CK_C')");
            assertSqlFails("ALTER TABLE p19af_pc2 ADD COLUMN d int CONSTRAINT p19af_ck_b "
                    + "CHECK (d > 0)", ErrorCode.CONSTRAINT_ALREADY_EXISTS_1);
            assertQueryEquals(0, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'P19AF_PC2' AND COLUMN_NAME = 'D'");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS p19af_pc2");
            executeUpdate("DROP TABLE IF EXISTS p19af_pc1");
        }
    }

    @Test
    public void grantedByDropsAndRenames() {
        executeUpdate("DROP TABLE IF EXISTS p19af_gb");
        executeUpdate("DROP TABLE IF EXISTS p19af_gb2");
        executeUpdate("DROP USER IF EXISTS p19af_u1");
        executeUpdate("DROP USER IF EXISTS p19af_u2");
        executeUpdate("DROP USER IF EXISTS p19af_u3");
        executeUpdate("DROP ROLE IF EXISTS p19af_r1");
        executeUpdate("DROP ROLE IF EXISTS p19af_r1b");
        try {
            executeUpdate("CREATE TABLE p19af_gb(id int)");
            executeUpdate("CREATE TABLE p19af_gb2(id int)");
            executeUpdate("CREATE USER p19af_u1 PASSWORD 'abc'");
            executeUpdate("CREATE USER p19af_u2 PASSWORD 'abc'");
            executeUpdate("CREATE ROLE p19af_r1");
            executeUpdate("GRANT SELECT ON p19af_gb TO p19af_u2 GRANTED BY p19af_u1");
            executeUpdate("GRANT INSERT ON p19af_gb2 TO p19af_u2 GRANTED BY p19af_r1");
            executeUpdate("ALTER USER p19af_u1 RENAME TO p19af_u3");
            executeUpdate("ALTER ROLE p19af_r1 RENAME TO p19af_r1b");
            assertQueryEquals("P19AF_U3",
                    "SELECT GRANTOR FROM INFORMATION_SCHEMA.TABLE_PRIVILEGES "
                            + "WHERE TABLE_NAME = 'P19AF_GB' AND PRIVILEGE_TYPE = 'SELECT'");
            assertQueryEquals("P19AF_R1B",
                    "SELECT GRANTOR FROM INFORMATION_SCHEMA.TABLE_PRIVILEGES "
                            + "WHERE TABLE_NAME = 'P19AF_GB2' AND PRIVILEGE_TYPE = 'INSERT'");
            executeUpdate("DROP ROLE p19af_r1b");
            assertQueryNull("SELECT GRANTOR FROM INFORMATION_SCHEMA.TABLE_PRIVILEGES "
                    + "WHERE TABLE_NAME = 'P19AF_GB2' AND PRIVILEGE_TYPE = 'INSERT'");
            executeUpdate("DROP USER p19af_u3");
            assertQueryNull("SELECT GRANTOR FROM INFORMATION_SCHEMA.TABLE_PRIVILEGES "
                    + "WHERE TABLE_NAME = 'P19AF_GB' AND PRIVILEGE_TYPE = 'SELECT'");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS p19af_gb");
            executeUpdate("DROP TABLE IF EXISTS p19af_gb2");
            executeUpdate("DROP USER IF EXISTS p19af_u3");
            executeUpdate("DROP USER IF EXISTS p19af_u2");
            executeUpdate("DROP USER IF EXISTS p19af_u1");
            executeUpdate("DROP ROLE IF EXISTS p19af_r1");
            executeUpdate("DROP ROLE IF EXISTS p19af_r1b");
        }
    }

    @Test
    public void alterHistoryCommaReplay() {
        executeUpdate("DROP TABLE IF EXISTS p19af_hist");
        try {
            executeUpdate("CREATE TABLE p19af_hist(a int)");
            executeUpdate("INSERT INTO p19af_hist VALUES(1), (2)");
            executeUpdate("ALTER TABLE p19af_hist ADD (b DECIMAL(10, 2), "
                    + "c int GENERATED ALWAYS AS (COALESCE(a, 0) + 1) STORED)");
            assertQueryEquals(2, "SELECT c FROM p19af_hist WHERE a = 1");
            executeUpdate(
                    "ALTER TABLE p19af_hist ADD COLUMN d int DEFAULT 5 CONSTRAINT p19af_hist_nn_d "
                            + "NOT NULL");
            assertQueryEquals(5, "SELECT d FROM p19af_hist WHERE a = 1");
            executeUpdate(
                    "ALTER TABLE p19af_hist ADD COLUMN e int DEFAULT 1 CONSTRAINT p19af_hist_ck_e "
                            + "CHECK (e IN (1, 2))");
            assertQueryEquals(1, "SELECT e FROM p19af_hist WHERE a = 1");
            executeUpdate(
                    "ALTER TABLE p19af_hist ADD COLUMN f int DEFAULT 1 "
                            + "CHECK (f IS NULL OR f IN (1, 2)) NOT ENFORCED");
            executeUpdate("UPDATE p19af_hist SET e = 2 WHERE a = 1");
            executeUpdate("INSERT INTO p19af_hist(a) VALUES(3)");
            assertQueryEquals(2, "SELECT e FROM p19af_hist WHERE a = 1");
            assertQueryEquals(4, "SELECT c FROM p19af_hist WHERE a = 3");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS p19af_hist");
        }
    }

    @Test
    public void generatedColumnRules() {
        executeUpdate("DROP TABLE IF EXISTS p19af_gen");
        executeUpdate("DROP TABLE IF EXISTS p19af_gen_id");
        try {
            executeUpdate("CREATE TABLE p19af_gen(a int, "
                    + "b int GENERATED ALWAYS AS (a + 1) STORED)");
            executeUpdate("INSERT INTO p19af_gen(a) VALUES(1)");
            assertSqlFails("ALTER TABLE p19af_gen ALTER COLUMN b TYPE bigint");
            assertSqlFails("ALTER TABLE p19af_gen ALTER COLUMN b SET DEFAULT 1");
            assertSqlFails("ALTER TABLE p19af_gen ALTER COLUMN b DROP DEFAULT");
            assertQueryEquals(2, "SELECT b FROM p19af_gen WHERE a = 1");

            executeUpdate("CREATE TABLE p19af_gen_id(a int GENERATED ALWAYS AS IDENTITY)");
            assertSqlFails(
                    "ALTER TABLE p19af_gen_id ALTER COLUMN a SET EXPRESSION AS (a + 1)");
            assertSqlFails("CREATE TABLE p19af_gen_bad(a int IDENTITY AS (a + 1))");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS p19af_gen_bad");
            executeUpdate("DROP TABLE IF EXISTS p19af_gen_id");
            executeUpdate("DROP TABLE IF EXISTS p19af_gen");
        }
    }

    @Test
    public void createIndexNullsNotDistinctRequiresUnique() {
        executeUpdate("DROP TABLE IF EXISTS p19af_idx");
        try {
            executeUpdate("CREATE TABLE p19af_idx(a int)");
            assertSqlFails("CREATE INDEX p19af_idx_i ON p19af_idx(a) NULLS NOT DISTINCT");
            executeUpdate("CREATE UNIQUE INDEX p19af_idx_ui ON p19af_idx(a) NULLS NOT DISTINCT");
            assertTrue(findSql("SELECT SQL FROM INFORMATION_SCHEMA.INDEXES "
                    + "WHERE INDEX_NAME = 'P19AF_IDX_UI'").toUpperCase().contains("NULLS NOT DISTINCT"));
        } finally {
            executeUpdate("DROP TABLE IF EXISTS p19af_idx");
        }
    }

    @Test
    public void createDomainNegativeScaleSentinel() {
        executeUpdate("DROP TABLE IF EXISTS p19af_dom");
        executeUpdate("DROP DOMAIN IF EXISTS p19af_dneg");
        try {
            executeUpdate("CREATE DOMAIN p19af_dneg AS NUMERIC(5, -1)");
            executeUpdate("CREATE TABLE p19af_dom(a p19af_dneg)");
            executeUpdate("INSERT INTO p19af_dom VALUES(123)");
            assertQueryEquals(120, "SELECT a FROM p19af_dom");
            assertQueryEquals(-1, "SELECT NUMERIC_SCALE FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'P19AF_DOM'");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS p19af_dom");
            executeUpdate("DROP DOMAIN IF EXISTS p19af_dneg");
        }
    }

    @Test
    public void repackRejectsViews() {
        executeUpdate("DROP VIEW IF EXISTS p19af_rv");
        executeUpdate("DROP TABLE IF EXISTS p19af_rt");
        try {
            executeUpdate("CREATE TABLE p19af_rt(a int)");
            executeUpdate("CREATE VIEW p19af_rv AS SELECT * FROM p19af_rt");
            assertSqlFails("REPACK p19af_rv", ErrorCode.FEATURE_NOT_SUPPORTED_1);
            assertUpdateCount(0, "REPACK p19af_rt");
        } finally {
            executeUpdate("DROP VIEW IF EXISTS p19af_rv");
            executeUpdate("DROP TABLE IF EXISTS p19af_rt");
        }
    }

    @Test
    public void jsonArrayLeadingNullAndOptions() {
        assertQueryEquals("[null]", "SELECT JSON_ARRAY(NULL)");
        assertQueryEquals("[null, 1]", "SELECT JSON_ARRAY(NULL, 1)");
        assertQueryEquals("[]", "SELECT JSON_ARRAY(ABSENT ON NULL)");
        assertQueryEquals("[]", "SELECT JSON_ARRAY(NULL ON NULL)");
        assertQueryEquals("[1, 2]", "SELECT JSON_ARRAY(1, NULL, 2 ABSENT ON NULL)");
    }
}
