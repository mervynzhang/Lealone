/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 */
package com.lealone.test.sql.function;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;

import org.junit.Test;

import com.lealone.test.sql.SqlAssertTestBase;

public class PgAuditRemediationCompatTest extends SqlAssertTestBase {

    @Test
    public void decodeTwoArgOnlyAppliesToDecode() {
        assertQueryEquals("abc", "SELECT COALESCE(NULL, 'abc')");
        assertQueryEquals("x", "SELECT IFNULL(NULL, 'x')");
        assertQueryEquals(1, "SELECT LEAST(1, 2)");
        assertQueryEquals(2, "SELECT GREATEST(1, 2)");
        assertQueryEquals(1, "SELECT NULLIF(1, 2)");
        Object bytes = queryObject("SELECT DECODE('6869', 'hex')");
        assertTrue(bytes instanceof byte[]);
        assertArrayEquals(new byte[] { 'h', 'i' }, (byte[]) bytes);
        assertQueryEquals("two", "SELECT DECODE(2, 1, 'one', 2, 'two', 'other')");
    }

    @Test
    public void decodeResultTypesNotHijackedByTwoArgDecodeBranch() throws SQLException {
        try (ResultSet r = stmt.executeQuery(
                "SELECT COALESCE(NULL, 'abc'), LEAST(1, 2), GREATEST(1, 2), IFNULL(NULL, 1), "
                        + "DECODE('6869', 'hex')")) {
            assertTrue(r.next());
            ResultSetMetaData meta = r.getMetaData();
            assertEquals(Types.VARCHAR, meta.getColumnType(1));
            assertEquals(Types.INTEGER, meta.getColumnType(2));
            assertEquals(Types.INTEGER, meta.getColumnType(3));
            assertEquals(Types.INTEGER, meta.getColumnType(4));
            assertEquals(Types.VARBINARY, meta.getColumnType(5));
        }
    }

    @Test
    public void regexFlagsAnchorsNewlinesAndClasses() {
        String nl = "'a' || CHR(10) || 'b'";
        // PostgreSQL default is non-newline-sensitive and anchors are strict.
        assertQueryFalse("SELECT REGEXP_LIKE('a' || CHR(10), 'a$')");
        assertQueryTrue("SELECT REGEXP_LIKE(" + nl + ", 'a.b')");
        assertQueryTrue("SELECT REGEXP_LIKE(" + nl + ", 'a[^x]b')");
        assertQueryFalse("SELECT REGEXP_LIKE(" + nl + ", '^b')");

        // n: newline-sensitive anchors, dot, and negated bracket expressions.
        assertQueryTrue("SELECT REGEXP_LIKE(" + nl + ", '^b', 'n')");
        assertQueryTrue("SELECT REGEXP_LIKE('a' || CHR(10), 'a$', 'n')");
        assertQueryFalse("SELECT REGEXP_LIKE(" + nl + ", 'a.b', 'n')");
        assertQueryFalse("SELECT REGEXP_LIKE(" + nl + ", 'a[^x]b', 'n')");

        // p: partial newline-sensitive (dot/class only).
        assertQueryFalse("SELECT REGEXP_LIKE(" + nl + ", '^b', 'p')");
        assertQueryFalse("SELECT REGEXP_LIKE(" + nl + ", 'a.b', 'p')");
        assertQueryFalse("SELECT REGEXP_LIKE(" + nl + ", 'a[^x]b', 'p')");

        // w: inverse partial newline-sensitive (anchors only).
        assertQueryTrue("SELECT REGEXP_LIKE(" + nl + ", '^b', 'w')");
        assertQueryTrue("SELECT REGEXP_LIKE(" + nl + ", 'a.b', 'w')");
        assertQueryTrue("SELECT REGEXP_LIKE(" + nl + ", 'a[^x]b', 'w')");

        // b (BRE) is rejected clearly instead of silently treated as an ERE.
        assertSqlFails("SELECT REGEXP_LIKE('abc', 'abc', 'b')", 22023);
    }

    @Test
    public void regexStreamingAndCodepointOffsets() {
        assertQueryEquals(100000, "SELECT REGEXP_COUNT(REPEAT('a', 100000), 'a')");
        assertQueryEquals(3, "SELECT REGEXP_INSTR('\uD83D\uDE00ab', 'b')");
        assertQueryEquals("ab", "SELECT REGEXP_SUBSTR('\uD83D\uDE00ab', 'a.')");
        assertQueryEquals("\uD83D\uDE00aX", "SELECT REGEXP_REPLACE('\uD83D\uDE00ab', 'b', 'X')");
        assertQueryEquals(3, "SELECT REGEXP_INSTR('a\uD83D\uDE00b', 'b')");
        assertQueryEquals("aX\nb",
                "SELECT REGEXP_REPLACE('a' || CHR(10) || 'b', '$', 'X', 'n')");
        assertQueryEquals(2, "SELECT REGEXP_COUNT('aaa', 'a*')");
    }

    @Test
    public void casefoldCherokeeUsesFullFoldingIdentity() {
        assertQueryEquals("\u13A0", "SELECT CASEFOLD('\u13A0')");
        assertQueryEquals("\u13EF", "SELECT CASEFOLD('\u13EF')");
        assertQueryEquals("\u13F0", "SELECT CASEFOLD('\u13F0')");
        assertQueryEquals("\u13F5", "SELECT CASEFOLD('\u13F5')");
        assertQueryEquals("\u13A0", "SELECT CASEFOLD('\uAB70')");
        assertQueryEquals("\u13F0", "SELECT CASEFOLD('\u13F8')");
    }

    @Test
    public void uuidV1TimestampKeepsMicroseconds() {
        // 2020-01-02 03:04:05.123456 UTC with a 100ns value of ...567 (PG keeps microseconds).
        assertQueryEquals(Timestamp.valueOf("2020-01-02 03:04:05.123456"),
                "SELECT UUID_EXTRACT_TIMESTAMP('89199707-2d0c-11ea-80b4-00c04fd430c8')");
        assertQueryEquals(Timestamp.valueOf("1998-02-04 22:13:53.151182"),
                "SELECT UUID_EXTRACT_TIMESTAMP('6ba7b810-9dad-11d1-80b4-00c04fd430c8')");
    }

    @Test
    public void base32hexValidatesCountsPaddingAndPaddingBits() {
        assertBytes("foo".getBytes(), "SELECT DECODE('CPNMU===', 'base32hex')");
        assertBytes(new byte[] { 0 }, "SELECT DECODE('00======', 'base32hex')");
        assertBytes("ab".getBytes(), "SELECT DECODE('C5H0====', 'base32hex')");
        assertSqlFails("SELECT DECODE('CPNMU==', 'base32hex')", 22023);
        assertSqlFails("SELECT DECODE('D1IMOR3', 'base32hex')", 22023);
        assertSqlFails("SELECT DECODE('D1IMOR3F=', 'base32hex')", 22023);
        assertSqlFails("SELECT DECODE('ABC=====', 'base32hex')", 22023);
        assertSqlFails("SELECT DECODE('CPNMV===', 'base32hex')", 22023);
        assertSqlFails("SELECT DECODE('CPNMU=A=', 'base32hex')", 22023);
    }

    @Test
    public void pgInputIsValidTypmodsBitAndBooleanPrefixes() {
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('ab', 'character varying(2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('abc', 'character varying(2)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('ab', 'char(2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('abc', 'char(2)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('ab', 'bpchar(2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('abc', 'bpchar(2)')");

        assertQueryTrue("SELECT PG_INPUT_IS_VALID('12.34', 'numeric(4,2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('123.45', 'numeric(4,2)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('1.234', 'numeric(4,2)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('0.99', 'numeric(2,2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('1.0', 'numeric(2,2)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('999', 'decimal(3)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('1000', 'decimal(3)')");

        assertQueryTrue("SELECT PG_INPUT_IS_VALID('01', 'bit(2)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('10', 'bit(2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('010', 'bit(2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('1', 'bit(2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('true', 'bit')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('1', 'bit')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('10', 'bit')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('101', 'varbit(3)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('10', 'varbit(3)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('1010', 'varbit(3)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('010101', 'bit varying')");

        assertQueryTrue("SELECT PG_INPUT_IS_VALID('t', 'boolean')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('tr', 'boolean')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('tru', 'boolean')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('fals', 'boolean')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('ye', 'boolean')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('of', 'boolean')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('off', 'boolean')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('o', 'boolean')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('trux', 'boolean')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('01', 'boolean')");
    }

    @Test
    public void jsonNonFiniteNumbersAreQuotedLikePostgres() {
        assertQueryEquals("[\"NaN\", \"Infinity\", \"-Infinity\"]",
                "SELECT JSON_ARRAY(CAST('NaN' AS DOUBLE), CAST('Infinity' AS DOUBLE), "
                        + "CAST('-Infinity' AS DOUBLE))");
        assertQueryEquals("{\"a\" : \"NaN\"}",
                "SELECT JSON_OBJECT('a' VALUE CAST('NaN' AS DOUBLE))");
        assertQueryEquals("[\"Infinity\"]",
                "SELECT JSON_ARRAY(CAST('Infinity' AS REAL))");
    }

    @Test
    public void randomNormalRejectsNegativeAndNaNParameters() {
        assertQueryEquals(5.0, "SELECT RANDOM_NORMAL(5, 0)");
        assertSqlFails("SELECT RANDOM_NORMAL(0, -1)", 22023);
        assertSqlFails("SELECT RANDOM_NORMAL(CAST('NaN' AS DOUBLE), 1)", 22023);
        assertSqlFails("SELECT RANDOM_NORMAL(0, CAST('NaN' AS DOUBLE))", 22023);
    }

    @Test
    public void anyValueDistinctStillReturnsNonNull() {
        executeUpdate("DROP TABLE IF EXISTS AUDIT_ANY_VALUE");
        try {
            executeUpdate("CREATE TABLE AUDIT_ANY_VALUE(v INT)");
            executeUpdate("INSERT INTO AUDIT_ANY_VALUE VALUES(NULL), (7), (7)");
            assertQueryEquals(7, "SELECT ANY_VALUE(DISTINCT v) FROM AUDIT_ANY_VALUE");
            assertQueryNull("SELECT ANY_VALUE(DISTINCT v) FROM AUDIT_ANY_VALUE WHERE v IS NULL");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS AUDIT_ANY_VALUE");
        }
    }

    @Test
    public void jsonAggregatesEmptyAndAbsentOnNullSemantics() {
        executeUpdate("DROP TABLE IF EXISTS AUDIT_JSON_AGG");
        executeUpdate("DROP TABLE IF EXISTS AUDIT_JSON_NULLS");
        try {
            executeUpdate("CREATE TABLE AUDIT_JSON_AGG(k VARCHAR(10), v INT)");
            executeUpdate("CREATE TABLE AUDIT_JSON_NULLS(k VARCHAR(10), v INT)");
            executeUpdate("INSERT INTO AUDIT_JSON_NULLS VALUES('a', NULL), ('b', NULL)");
            assertQueryNull("SELECT JSON_ARRAYAGG(v) FROM AUDIT_JSON_AGG");
            assertQueryNull("SELECT JSON_OBJECTAGG(k VALUE v) FROM AUDIT_JSON_AGG");
            assertQueryEquals("[]",
                    "SELECT JSON_ARRAYAGG(v ABSENT ON NULL) FROM AUDIT_JSON_NULLS");
            assertQueryEquals("{}",
                    "SELECT JSON_OBJECTAGG(k VALUE v ABSENT ON NULL) FROM AUDIT_JSON_NULLS");
            assertQueryEquals("[null, null]",
                    "SELECT JSON_ARRAYAGG(v) FROM AUDIT_JSON_NULLS");
            assertQueryEquals("{\"a\" : null, \"b\" : null}",
                    "SELECT JSON_OBJECTAGG(k VALUE v) FROM AUDIT_JSON_NULLS");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS AUDIT_JSON_AGG");
            executeUpdate("DROP TABLE IF EXISTS AUDIT_JSON_NULLS");
        }
    }

    @Test
    public void jsonObjectValidatesKeyBeforeAbsentSkip() {
        assertSqlFails("SELECT JSON_OBJECT(CAST(NULL AS VARCHAR) VALUE CAST(NULL AS INT) "
                + "ABSENT ON NULL)");
        executeUpdate("DROP TABLE IF EXISTS AUDIT_JSON_KEY");
        try {
            executeUpdate("CREATE TABLE AUDIT_JSON_KEY(k VARCHAR(10), v INT)");
            executeUpdate("INSERT INTO AUDIT_JSON_KEY VALUES(NULL, NULL)");
            assertSqlFails("SELECT JSON_OBJECTAGG(k VALUE v ABSENT ON NULL) "
                    + "FROM AUDIT_JSON_KEY");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS AUDIT_JSON_KEY");
        }
    }

    private void assertBytes(byte[] expected, String sql) {
        Object actual = queryObject(sql);
        assertTrue("expected byte[] but got " + actual + " for: " + sql, actual instanceof byte[]);
        assertArrayEquals(expected, (byte[]) actual);
    }
}
