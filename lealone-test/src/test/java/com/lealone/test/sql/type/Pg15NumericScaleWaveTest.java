/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.type;

import java.sql.ResultSet;
import java.sql.SQLException;

import org.junit.Test;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * PostgreSQL 15 NUMERIC scale rules: negative scale and scale greater than precision.
 */
public class Pg15NumericScaleWaveTest extends SqlAssertTestBase {

    @Test
    public void numericCastNegativeAndLargeScale() throws Exception {
        assertQueryEquals(1200, "SELECT CAST(1234.5678 AS NUMERIC(5,-2))");
        assertQueryEquals(-1200, "SELECT CAST(-1234.5 AS NUMERIC(5,-2))");
        assertQueryEquals(2, "SELECT CAST(1.5 AS NUMERIC(2,0))");
        assertQueryEquals(-2, "SELECT CAST(-1.5 AS NUMERIC(2,0))");
        assertQueryEquals(1234600, "SELECT CAST(1234567.89 AS NUMERIC(5,-2))");
        assertSqlFails("SELECT CAST(12345678.9 AS NUMERIC(5,-2))", ErrorCode.NUMERIC_VALUE_OUT_OF_RANGE_1);
        assertQueryEquals(0.00123, "SELECT CAST(0.00123 AS NUMERIC(3,5))");
        assertSqlFails("SELECT CAST(0.0123 AS NUMERIC(3,5))", ErrorCode.NUMERIC_VALUE_OUT_OF_RANGE_1);

        try (ResultSet r = stmt.executeQuery("SELECT CAST(1234.5678 AS NUMERIC(5,-2))")) {
            assertTrue(r.next());
            assertEquals(5, r.getMetaData().getPrecision(1));
            assertEquals(-2, r.getMetaData().getScale(1));
        }
    }

    @Test
    public void numericDdlStoresNegativeAndLargeScale() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS pg15_num");
        try {
            executeUpdate("CREATE TABLE pg15_num(a NUMERIC(5,-2), b NUMERIC(3,5))");
            executeUpdate("INSERT INTO pg15_num VALUES(1234.5678, 0.00123)");
            assertQueryEquals(1200, "SELECT a FROM pg15_num");
            assertQueryEquals(0.00123, "SELECT b FROM pg15_num");
            executeUpdate("INSERT INTO pg15_num VALUES(0, 0.00999)");
            assertSqlFails("INSERT INTO pg15_num VALUES(12345678.9, 0.00123)",
                    ErrorCode.VALUE_TOO_LONG_2);
            assertSqlFails("INSERT INTO pg15_num VALUES(1, 0.0123)", ErrorCode.VALUE_TOO_LONG_2);

            try (ResultSet r = stmt.executeQuery(
                    "SELECT NUMERIC_PRECISION, NUMERIC_SCALE FROM INFORMATION_SCHEMA.COLUMNS "
                            + "WHERE TABLE_NAME = 'PG15_NUM' ORDER BY ORDINAL_POSITION")) {
                assertTrue(r.next());
                assertEquals(5, r.getInt(1));
                assertEquals(-2, r.getInt(2));
                assertTrue(r.next());
                assertEquals(3, r.getInt(1));
                assertEquals(5, r.getInt(2));
            }

            String ddl = null;
            try (ResultSet r = stmt.executeQuery(
                    "SELECT SQL FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME = 'PG15_NUM'")) {
                if (r.next())
                    ddl = r.getString(1);
            }
            assertNotNull(ddl);
            assertTrue(ddl, ddl.toUpperCase().contains("NUMERIC(5, -2)"));
            assertTrue(ddl, ddl.toUpperCase().contains("NUMERIC(3, 5)"));
            executeUpdate("DROP TABLE pg15_num");
            executeUpdate(ddl);
            executeUpdate("INSERT INTO pg15_num VALUES(1234.5678, 0.00123)");
            assertQueryEquals(1200, "SELECT a FROM pg15_num");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS pg15_num");
        }
    }
}
