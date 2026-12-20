/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 */
package com.lealone.test.sql.function;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;

import org.junit.Test;

import com.lealone.test.sql.SqlAssertTestBase;

public class Pg19RandomRangeTest extends SqlAssertTestBase {

    @Test
    public void testIntegerAndBigint() {
        assertQueryEquals(7, "SELECT RANDOM(CAST(7 AS INT), CAST(7 AS INT))");
        assertQueryEquals(7L, "SELECT RANDOM(CAST(7 AS BIGINT), CAST(7 AS BIGINT))");

        assertQueryTrue("SELECT RANDOM(CAST(-5 AS INT), CAST(5 AS INT)) "
                + "BETWEEN CAST(-5 AS INT) AND CAST(5 AS INT)");
        assertQueryTrue("SELECT RANDOM(CAST(-5 AS BIGINT), CAST(5000000000 AS BIGINT)) "
                + "BETWEEN CAST(-5 AS BIGINT) AND CAST(5000000000 AS BIGINT)");
        assertQueryFalse("SELECT RANDOM(CAST(3 AS INT), CAST(3 AS INT)) = 4");
    }

    @Test
    public void testNumeric() throws SQLException {
        assertQueryEquals(new BigDecimal("0.00"),
                "SELECT RANDOM(CAST(0.00 AS DECIMAL(5, 2)), CAST(0.00 AS DECIMAL(5, 2)))");
        assertQueryTrue("SELECT RANDOM(CAST(-0.50 AS DECIMAL(5, 2)), "
                + "CAST(0.50 AS DECIMAL(5, 2))) BETWEEN -0.50 AND 0.50");
        assertQueryTrue("SELECT RANDOM(CAST(1 AS DECIMAL(20, 0)), "
                + "CAST(10000000000000000000 AS DECIMAL(20, 0))) "
                + "BETWEEN 1 AND 10000000000000000000");

        try (ResultSet r = stmt.executeQuery(
                "SELECT RANDOM(CAST(1.0 AS DECIMAL(10, 1)), CAST(2.00 AS DECIMAL(10, 2)))")) {
            assertTrue(r.next());
            BigDecimal value = r.getBigDecimal(1);
            assertEquals(2, value.scale());
            assertEquals(0, value.compareTo(BigDecimal.ONE) < 0 ? -1
                    : (value.compareTo(new BigDecimal("2.00")) > 0 ? 1 : 0));
        }
    }

    @Test
    public void testDateAndTimestamp() {
        assertQueryEquals(java.sql.Date.valueOf("2020-01-15"),
                "SELECT RANDOM(DATE '2020-01-15', DATE '2020-01-15')");
        assertQueryTrue("SELECT RANDOM(DATE '2020-01-01', DATE '2020-01-31') "
                + "BETWEEN DATE '2020-01-01' AND DATE '2020-01-31'");

        assertQueryEquals(java.sql.Timestamp.valueOf("2020-01-15 12:34:56.123"),
                "SELECT RANDOM(TIMESTAMP '2020-01-15 12:34:56.123', "
                        + "TIMESTAMP '2020-01-15 12:34:56.123')");
        assertQueryTrue("SELECT RANDOM(TIMESTAMP '2020-01-01 00:00:00', "
                + "TIMESTAMP '2020-01-01 00:00:01') "
                + "BETWEEN TIMESTAMP '2020-01-01 00:00:00' AND TIMESTAMP '2020-01-01 00:00:01'");
    }

    @Test
    public void testResultTypes() throws SQLException {
        String sql = "SELECT RANDOM(CAST(1 AS INT), CAST(2 AS INT)), "
                + "RANDOM(CAST(1 AS BIGINT), CAST(2 AS BIGINT)), "
                + "RANDOM(CAST(1.0 AS DECIMAL(10, 1)), CAST(2.0 AS DECIMAL(10, 1))), "
                + "RANDOM(DATE '2020-01-01', DATE '2020-01-02'), "
                + "RANDOM(TIMESTAMP '2020-01-01 00:00:00', TIMESTAMP '2020-01-02 00:00:00')";
        try (ResultSet r = stmt.executeQuery(sql)) {
            assertTrue(r.next());
            ResultSetMetaData meta = r.getMetaData();
            assertEquals(Types.INTEGER, meta.getColumnType(1));
            assertEquals(Types.BIGINT, meta.getColumnType(2));
            assertEquals(Types.DECIMAL, meta.getColumnType(3));
            assertEquals(1, meta.getScale(3));
            assertEquals(Types.DATE, meta.getColumnType(4));
            assertEquals(Types.TIMESTAMP, meta.getColumnType(5));
        }
    }

    @Test
    public void testInvalidBoundsAndTypes() {
        assertSqlFails("SELECT RANDOM(CAST(2 AS INT), CAST(1 AS INT))", 22023);
        assertSqlFails("SELECT RANDOM(CAST(2 AS BIGINT), CAST(1 AS BIGINT))", 22023);
        assertSqlFails("SELECT RANDOM(CAST(2.0 AS DECIMAL(5, 1)), CAST(1.0 AS DECIMAL(5, 1)))",
                22023);
        assertSqlFails("SELECT RANDOM(DATE '2020-01-02', DATE '2020-01-01')", 22023);
        assertSqlFails(
                "SELECT RANDOM(TIMESTAMP '2020-01-02 00:00:00', TIMESTAMP '2020-01-01 00:00:00')",
                22023);
        assertSqlFails("SELECT RANDOM(CAST(1.0 AS DOUBLE), CAST(2.0 AS DOUBLE))", 22023);
    }
}
