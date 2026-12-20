/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 */
package com.lealone.test.sql.function;

import java.sql.Timestamp;

import org.junit.Test;

import com.lealone.test.sql.SqlAssertTestBase;

public class Pg1718MiscCompatTest extends SqlAssertTestBase {

    @Test
    public void testToBinAndToOct() {
        assertQueryEquals("1100", "SELECT TO_BIN(12)");
        assertQueryEquals("11111111111111111111111111111111", "SELECT TO_BIN(-1)");
        assertQueryEquals("14", "SELECT TO_OCT(12)");
        assertQueryEquals("1777777777777777777777", "SELECT TO_OCT(-1::BIGINT)");
        assertQueryEquals("1100", "SELECT TO_BIN(12::BIGINT)");
        assertQueryEquals("0", "SELECT TO_BIN(0::BIGINT)");

        assertQueryNull("SELECT TO_BIN(NULL)");
        assertQueryNull("SELECT TO_OCT(NULL)");
    }

    @Test
    public void testUuidFunctions() {
        assertQueryEquals(4, "SELECT UUID_EXTRACT_VERSION(UUIDV4())");
        assertQueryEquals(7, "SELECT UUID_EXTRACT_VERSION(UUIDV7())");
        assertQueryEquals(36, "SELECT CHAR_LENGTH(CAST(UUIDV4() AS VARCHAR))");
        assertQueryEquals(36, "SELECT CHAR_LENGTH(CAST(UUIDV7() AS VARCHAR))");
        assertQueryTrue("SELECT UUID_EXTRACT_TIMESTAMP(UUIDV7()) IS NOT NULL");
        assertQueryFalse("SELECT UUID_EXTRACT_TIMESTAMP(UUIDV4()) IS NOT NULL");

        assertQueryEquals(4,
                "SELECT UUID_EXTRACT_VERSION('550e8400-e29b-41d4-a716-446655440000')");
        assertQueryEquals(1,
                "SELECT UUID_EXTRACT_VERSION('6ba7b810-9dad-11d1-80b4-00c04fd430c8')");
        assertQueryEquals(7,
                "SELECT UUID_EXTRACT_VERSION('00000000-0001-7000-8000-000000000000')");
        assertQueryNull(
                "SELECT UUID_EXTRACT_VERSION('00000000-0000-0000-0000-000000000000')");
        assertQueryNull(
                "SELECT UUID_EXTRACT_TIMESTAMP('00000000-0000-4000-8000-000000000000')");
        assertQueryNull("SELECT UUID_EXTRACT_VERSION(NULL)");
        assertQueryNull("SELECT UUID_EXTRACT_TIMESTAMP(NULL)");

        assertQueryEquals(Timestamp.valueOf("1970-01-01 00:00:00.001"),
                "SELECT UUID_EXTRACT_TIMESTAMP('00000000-0001-7000-8000-000000000000')");
        assertQueryEquals(Timestamp.valueOf("1998-02-04 22:13:53.151182"),
                "SELECT UUID_EXTRACT_TIMESTAMP('6ba7b810-9dad-11d1-80b4-00c04fd430c8')");
    }

    @Test
    public void testMathFunctions() {
        assertApprox(0.8427007929497149, "SELECT ERF(1.0)");
        assertApprox(-0.8427007929497149, "SELECT ERF(-1.0)");
        assertApprox(0.9953222650189527, "SELECT ERF(2.0)");
        assertApprox(0.15729920705028513, "SELECT ERFC(1.0)");
        assertApprox(0.004677734981047265, "SELECT ERFC(2.0)");
        assertApprox(1.842700792949715, "SELECT ERFC(-1.0)");
        assertQueryEquals(0.0, "SELECT ERF(0.0)");
        assertQueryEquals(1.0, "SELECT ERFC(0.0)");

        assertQueryEquals(24.0, "SELECT GAMMA(5.0)");
        assertQueryEquals(1.0, "SELECT GAMMA(1.0)");
        assertApprox(1.7724538509055159, "SELECT GAMMA(0.5)");
        assertApprox(-3.544907701811032, "SELECT GAMMA(-0.5)");
        assertApprox(3.1780538303479458, "SELECT LGAMMA(5.0)");
        assertApprox(0.5723649429247004, "SELECT LGAMMA(0.5)");
        assertQueryEquals(0.0, "SELECT LGAMMA(1.0)");

        assertQueryEquals(5.0, "SELECT RANDOM_NORMAL(5, 0)");
        double z = ((Number) queryObject("SELECT RANDOM_NORMAL()")).doubleValue();
        assertFalse(Double.isNaN(z));
        assertTrue(Double.isFinite(z));

        assertQueryNull("SELECT ERF(NULL)");
        assertQueryNull("SELECT GAMMA(NULL)");
        assertQueryNull("SELECT RANDOM_NORMAL(NULL)");

        assertSqlFails("SELECT GAMMA(0.0)", 22003);
        assertSqlFails("SELECT GAMMA(-1.0)", 22003);
        assertSqlFails("SELECT LGAMMA(0.0)", 22003);
        assertSqlFails("SELECT GAMMA(1000.0)", 22003);
    }

    @Test
    public void testCrcReverseAndCasefold() {
        assertQueryEquals(891568578L, "SELECT CRC32('abc')");
        assertQueryEquals(891568578L, "SELECT CRC32(X'616263')");
        assertQueryEquals(910901175L, "SELECT CRC32C('abc')");
        assertQueryEquals(910901175L, "SELECT CRC32C(X'616263')");
        assertQueryEquals(0L, "SELECT CRC32(X'')");
        assertQueryEquals(0L, "SELECT CRC32C(X'')");
        assertQueryNull("SELECT CRC32(NULL)");
        assertQueryNull("SELECT CRC32C(NULL)");

        assertQueryEquals("cba", "SELECT REVERSE('abc')");
        assertQueryEquals("b\uD83D\uDE00a", "SELECT REVERSE('a\uD83D\uDE00b')");
        assertBytes(new byte[] { 3, 2, 1 }, "SELECT REVERSE(X'010203')");
        assertQueryNull("SELECT REVERSE(NULL)");

        assertQueryEquals("abc", "SELECT CASEFOLD('ABC')");
        assertQueryEquals("strasse", "SELECT CASEFOLD('Stra\u00DFe')");
        assertQueryEquals("ss", "SELECT CASEFOLD('\u1E9E')");
        assertQueryEquals("\u03C3\u03C3\u03C3", "SELECT CASEFOLD('\u03A3\u03C2\u03C3')");
        assertQueryEquals("fi", "SELECT CASEFOLD('\uFB01')");
        assertQueryNull("SELECT CASEFOLD(NULL)");
    }

    @Test
    public void testUnicodeAssignedAndInputIsValid() {
        assertQueryTrue("SELECT UNICODE_ASSIGNED('abc')");
        assertQueryTrue("SELECT UNICODE_ASSIGNED('\uD83D\uDE00')");
        assertQueryFalse("SELECT UNICODE_ASSIGNED('a' || CHAR(888))");
        assertQueryNull("SELECT UNICODE_ASSIGNED(NULL)");

        assertQueryTrue("SELECT PG_INPUT_IS_VALID('123', 'int4')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('abc', 'int4')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('1234567890123', 'int4')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('-1', 'int8')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('1.5', 'numeric')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('abc', 'numeric')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('t', 'boolean')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('2', 'boolean')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('2020-01-01', 'date')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('nope', 'date')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('\\x41', 'bytea')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('\\x4', 'bytea')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('550e8400-e29b-41d4-a716-446655440000', 'uuid')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('not-a-uuid', 'uuid')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('abc', 'varchar(2)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('ab', 'varchar(2)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('anything', 'text')");

        assertQueryNull("SELECT PG_INPUT_IS_VALID(NULL, 'int4')");
        assertQueryNull("SELECT PG_INPUT_IS_VALID('1', NULL)");
        assertSqlFails("SELECT PG_INPUT_IS_VALID('1', 'nosuchtype')");
    }

    private void assertApprox(double expected, String sql) {
        Object actual = queryObject(sql);
        assertTrue("expected number but got " + actual + " for: " + sql, actual instanceof Number);
        assertEquals("unexpected value for: " + sql, expected, ((Number) actual).doubleValue(),
                1e-12);
    }

    private void assertBytes(byte[] expected, String sql) {
        Object actual = queryObject(sql);
        assertTrue("expected byte[] but got " + actual + " for: " + sql, actual instanceof byte[]);
        assertArrayEquals(expected, (byte[]) actual);
    }
}
