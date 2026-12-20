/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.query;

import java.sql.PreparedStatement;
import java.sql.Types;

import org.junit.Test;

import com.lealone.test.sql.SqlAssertTestBase;

public class SqlReviewRegressionTest extends SqlAssertTestBase {

    @Test
    public void inOnValuesAndRangeReturnsAllRows() {
        assertQueryEquals(2L,
                "SELECT COUNT(*) FROM (VALUES (1), (2)) t(x) WHERE x IN (1, 2)");
        assertQueryEquals(2L,
                "SELECT COUNT(*) FROM SYSTEM_RANGE(1, 3) WHERE X IN (2, 3)");
    }

    @Test
    public void derivedColumnAliasesSurviveInViews() {
        executeUpdate("DROP VIEW IF EXISTS v_review_values");
        try {
            executeUpdate("CREATE VIEW v_review_values AS "
                    + "SELECT t.a, t.b FROM (VALUES (1, 2)) t(a, b)");
            assertQueryEquals(1, "SELECT a FROM v_review_values");
            assertQueryEquals(2, "SELECT b FROM v_review_values");
            assertQueryEquals(4,
                    "SELECT b FROM TABLE(ID INT=(1, 2), V INT=(3, 4)) t(a, b) WHERE a = 2");
        } finally {
            executeUpdate("DROP VIEW IF EXISTS v_review_values");
        }
    }

    @Test
    public void recursiveWithAllowsNonRecursiveCtes() {
        assertQueryEquals(1,
                "WITH RECURSIVE a(x) AS (SELECT 1), b AS (SELECT 2) SELECT x FROM a");
        assertQueryEquals(2,
                "WITH RECURSIVE a(x) AS (SELECT 1), b AS (SELECT 2) SELECT * FROM b");
        assertQueryEquals(5L, "WITH RECURSIVE r(n) AS "
                + "(SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n < 5) SELECT COUNT(*) FROM r");
    }

    @Test
    public void windowInOuterJoinOnIsRejected() {
        executeUpdate("DROP TABLE IF EXISTS wr_a");
        executeUpdate("DROP TABLE IF EXISTS wr_b");
        try {
            executeUpdate("CREATE TABLE wr_a(id int)");
            executeUpdate("CREATE TABLE wr_b(id int)");
            assertSqlFails("SELECT * FROM wr_a LEFT JOIN wr_b "
                    + "ON wr_a.id = wr_b.id AND RANK() OVER () = 1");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS wr_a");
            executeUpdate("DROP TABLE IF EXISTS wr_b");
        }
    }

    @Test
    public void unionSubqueryInConditionDoesNotCorruptLeftFilters() {
        executeUpdate("DROP TABLE IF EXISTS wr_u");
        try {
            executeUpdate("CREATE TABLE wr_u(id int primary key)");
            executeUpdate("INSERT INTO wr_u VALUES(1)");
            executeUpdate("INSERT INTO wr_u VALUES(2)");
            executeUpdate("INSERT INTO wr_u VALUES(3)");
            String sql = "SELECT COUNT(*) FROM wr_u WHERE id IN (SELECT 1 UNION SELECT 2)";
            assertQueryEquals(2L, sql);
            assertQueryEquals(2L, sql);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS wr_u");
        }
    }

    @Test
    public void executeServiceMetadataUsesDeclaredReturnType() throws Exception {
        executeUpdate("DROP SERVICE IF EXISTS review_meta_service");
        try {
            executeUpdate("CREATE SERVICE IF NOT EXISTS review_meta_service (get_int() int) "
                    + "implement by '" + SqlReviewRegressionTest.class.getName() + "'");
            try (PreparedStatement ps = conn
                    .prepareStatement("EXECUTE SERVICE review_meta_service get_int()")) {
                assertEquals(Types.INTEGER, ps.getMetaData().getColumnType(1));
            }
            assertQueryEquals(42, "EXECUTE SERVICE review_meta_service get_int()");
        } finally {
            executeUpdate("DROP SERVICE IF EXISTS review_meta_service");
        }
    }

    public Integer getInt() {
        return 42;
    }
}
