/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 */
package com.lealone.test.sql.function;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;

import org.junit.Test;

import com.lealone.test.sql.SqlAssertTestBase;

public class Pg19ErrorOnNullTest extends SqlAssertTestBase {

    @Test
    public void testReturnsNonNullValueUnchanged() {
        assertQueryEquals(42, "SELECT ERROR_ON_NULL(42)");
        assertQueryEquals("abc", "SELECT ERROR_ON_NULL('abc')");
        assertQueryEquals(Boolean.TRUE, "SELECT ERROR_ON_NULL(TRUE)");

        Object bytes = queryObject("SELECT ERROR_ON_NULL(X'0102')");
        assertTrue(bytes instanceof byte[]);
        assertArrayEquals(new byte[] { 1, 2 }, (byte[]) bytes);
    }

    @Test
    public void testErrorsOnNull() {
        assertSqlFails("SELECT ERROR_ON_NULL(NULL)", 22004);
        assertSqlFails("SELECT ERROR_ON_NULL(CAST(NULL AS VARCHAR))", 22004);
        assertSqlFails("SELECT ERROR_ON_NULL(CASE WHEN 1 = 0 THEN 1 END)", 22004);
    }

    @Test
    public void testResultTypeMatchesArgumentType() throws SQLException {
        String sql = "SELECT ERROR_ON_NULL(CAST(1 AS INT)), "
                + "ERROR_ON_NULL(CAST(1 AS BIGINT)), "
                + "ERROR_ON_NULL(CAST(1.25 AS DECIMAL(10, 2))), "
                + "ERROR_ON_NULL(CAST('abc' AS VARCHAR))";
        try (ResultSet r = stmt.executeQuery(sql)) {
            assertTrue(r.next());
            ResultSetMetaData meta = r.getMetaData();
            assertEquals(Types.INTEGER, meta.getColumnType(1));
            assertEquals(Types.BIGINT, meta.getColumnType(2));
            assertEquals(Types.DECIMAL, meta.getColumnType(3));
            assertEquals(2, meta.getScale(3));
            assertEquals(Types.VARCHAR, meta.getColumnType(4));
        }
    }
}
