/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 */
package com.lealone.test.sql.function;

import java.util.List;

import org.junit.Test;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.sql.expression.function.JsonFunctionSupport;
import com.lealone.test.sql.SqlAssertTestBase;

public class SecondRoundFunctionAuditFixTest extends SqlAssertTestBase {

    @Test
    public void pgInputIsValidStringTypmodsTrailingSpacesAndTextRejection() {
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('ab  ', 'varchar(2)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('ab  ', 'character varying(2)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('ab  ', 'char(2)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('ab  ', 'bpchar(2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('ab c', 'varchar(2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('a  b', 'char(2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('ab   c', 'bpchar(2)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('a', 'varchar(2)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('anything', 'text')");

        assertSqlFails("SELECT PG_INPUT_IS_VALID('ab', 'text(2)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('ab', 'clob(2)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
    }

    @Test
    public void pgInputIsValidBitAndVarbitPrefixesAndLengthZero() {
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('B101', 'bit(3)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('b10', 'bit(2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('B101', 'bit(2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('B102', 'bit(3)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('X1F', 'bit(8)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('x1f', 'varbit(8)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('X1F', 'varbit(7)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('X1F', 'bit(4)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('X1G', 'bit(8)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('B', 'bit')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('B1', 'bit')");

        assertSqlFails("SELECT PG_INPUT_IS_VALID('1', 'bit(0)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('1', 'varbit(0)')",
                ErrorCode.INVALID_PARAMETER_VALUE);

        // Numeric typmod and boolean prefix behavior must be preserved.
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('12.34', 'numeric(4,2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('123.45', 'numeric(4,2)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('tr', 'boolean')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('o', 'boolean')");
    }

    @Test
    public void regexPosixNestedIntersectionEscapesAndNewlineModes() {
        assertQueryTrue("SELECT REGEXP_LIKE('abc', '[[:alpha:]]+')");
        assertQueryFalse("SELECT REGEXP_LIKE('123', '[[:alpha:]]')");
        assertQueryTrue("SELECT REGEXP_LIKE('123', '[[:digit:]]+')");
        assertQueryTrue("SELECT REGEXP_LIKE('abc123', '[[:alpha:][:digit:]]+')");
        assertQueryTrue("SELECT REGEXP_LIKE('_', '[[:word:]]')");
        assertQueryTrue("SELECT REGEXP_LIKE('5', '[[:^alpha:]]')");
        assertQueryFalse("SELECT REGEXP_LIKE('a', '[[:^alpha:]]')");

        // PostgreSQL bracket expressions are flat sets, not Java intersection or nested
        // character classes. '&', '[' and '^' are ordinary bracket characters.
        assertQueryFalse("SELECT REGEXP_LIKE('b', '[a-z&&[^aeiou]]')");
        assertQueryTrue("SELECT REGEXP_LIKE('b]', '[a-z&&[^aeiou]]')");
        assertQueryFalse("SELECT REGEXP_LIKE('a', '[a-z&&[^aeiou]]')");
        assertQueryFalse("SELECT REGEXP_LIKE('5', '[0-9&&[^4]]')");
        assertQueryTrue("SELECT REGEXP_LIKE('5]', '[0-9&&[^4]]')");
        assertQueryTrue("SELECT REGEXP_LIKE('4]', '[0-9&&[^4]]')");
        assertQueryTrue("SELECT REGEXP_LIKE('&', '[a&b]')");
        assertQueryTrue("SELECT REGEXP_LIKE(']', '[\\]]')");
        assertQueryTrue("SELECT REGEXP_LIKE('[', '[[]')");
        assertQueryTrue("SELECT REGEXP_LIKE('[', '[\\[]')");
        assertQueryTrue("SELECT REGEXP_LIKE('-', '[a\\-z]')");
        assertQueryFalse("SELECT REGEXP_LIKE('b', '[a[b]]')");
        assertQueryTrue("SELECT REGEXP_LIKE('b]', '[a[b]]')");
        assertQueryTrue("SELECT REGEXP_LIKE('[]', '[[]]')");
        assertQueryFalse("SELECT REGEXP_LIKE('[', '[[]]')");
        assertQueryTrue("SELECT REGEXP_LIKE('ab]', '[a[]b]')");
        assertQueryFalse("SELECT REGEXP_LIKE('b', '[a[]b]')");

        String nl = "'a' || CHR(10) || 'b'";
        assertQueryTrue("SELECT REGEXP_LIKE(" + nl + ", 'a[^[:alpha:]]b')");
        assertQueryFalse("SELECT REGEXP_LIKE(" + nl + ", 'a[^[:alpha:]]b', 'n')");
        assertQueryFalse("SELECT REGEXP_LIKE(" + nl + ", 'a[^[:alpha:]]b', 'p')");
        assertQueryTrue("SELECT REGEXP_LIKE(" + nl + ", 'a[^[:alpha:]]b', 'w')");
        assertQueryFalse("SELECT REGEXP_LIKE(" + nl + ", 'a[[:^alpha:]]b', 'n')");
        assertQueryFalse("SELECT REGEXP_LIKE(" + nl + ", 'a[[:^alpha:]]b', 'p')");
        assertQueryFalse("SELECT REGEXP_LIKE(" + nl + ", 'a[[:^alpha:]]b', 'm')");
        assertQueryTrue("SELECT REGEXP_LIKE(" + nl + ", 'a[[:^alpha:]]b', 'w')");
        assertQueryTrue("SELECT REGEXP_LIKE(" + nl + ", 'a[[:space:]]b', 'n')");

        assertSqlFails("SELECT REGEXP_LIKE('a', '[[:bogus:]]')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        // Malformed pattern with many '[' must fail fast without quadratic rescanning.
        assertSqlFails("SELECT REGEXP_LIKE('a', REPEAT('[', 5000))",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
    }

    @Test
    public void jsonMergeSplittersAreStrict() {
        List<String> array = JsonFunctionSupport.splitJsonArray("[1, \"a,b\", {\"x\": [2,3]}, null]");
        assertEquals(4, array.size());
        assertEquals("1", array.get(0));
        assertEquals("\"a,b\"", array.get(1));
        assertEquals("{\"x\": [2,3]}", array.get(2));
        assertEquals("null", array.get(3));
        assertEquals(0, JsonFunctionSupport.splitJsonArray(" [] ").size());

        List<String[]> object = JsonFunctionSupport
                .splitJsonObject("{\"a\\\"b\" : 1, \"\\u0041\" : {\"d\": [1,2]}}");
        assertEquals(2, object.size());
        assertEquals("a\"b", object.get(0)[0]);
        assertEquals("1", object.get(0)[1]);
        assertEquals("A", object.get(1)[0]);
        assertEquals("{\"d\": [1,2]}", object.get(1)[1]);
        assertEquals(0, JsonFunctionSupport.splitJsonObject(" {} ").size());

        assertJsonFails("[1,]", true);
        assertJsonFails("[,1]", true);
        assertJsonFails("[1,,2]", true);
        assertJsonFails("[1, [2]", true);
        assertJsonFails("[1]]", true);
        assertJsonFails("[01]", true);
        assertJsonFails("[+1]", true);
        assertJsonFails("[truex]", true);
        assertJsonFails("[foo]", true);
        assertJsonFails("[\"\\q\"]", true);
        assertJsonFails("[\"\\u12G4\"]", true);

        assertJsonFails("{\"a\":1,}", false);
        assertJsonFails("{,}", false);
        assertJsonFails("{\"a\":}", false);
        assertJsonFails("{\"a\" 1}", false);
        assertJsonFails("{\"\\u123\":1}", false);
        assertJsonFails("{\"\\q\":1}", false);
        assertJsonFails("{\"a\": [1,2}", false);
        assertJsonFails("{\"a\": 01}", false);
    }

    private void assertJsonFails(String text, boolean array) {
        try {
            if (array) {
                JsonFunctionSupport.splitJsonArray(text);
            } else {
                JsonFunctionSupport.splitJsonObject(text);
            }
            fail("expected invalid JSON to be rejected: " + text);
        } catch (DbException e) {
            assertEquals("error code for: " + text, ErrorCode.DATA_CONVERSION_ERROR_1,
                    e.getErrorCode());
        }
    }

    @Test
    public void randomNormalRejectsNonFiniteArguments() {
        assertQueryEquals(5.0, "SELECT RANDOM_NORMAL(5, 0)");
        assertSqlFails("SELECT RANDOM_NORMAL(0, -1)", ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT RANDOM_NORMAL(CAST('NaN' AS DOUBLE), 1)",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT RANDOM_NORMAL(0, CAST('NaN' AS DOUBLE))",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT RANDOM_NORMAL(CAST('Infinity' AS DOUBLE), 1)",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT RANDOM_NORMAL(CAST('-Infinity' AS DOUBLE), 1)",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT RANDOM_NORMAL(0, CAST('Infinity' AS DOUBLE))",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT RANDOM_NORMAL(0, CAST('-Infinity' AS DOUBLE))",
                ErrorCode.INVALID_PARAMETER_VALUE);
    }
}
