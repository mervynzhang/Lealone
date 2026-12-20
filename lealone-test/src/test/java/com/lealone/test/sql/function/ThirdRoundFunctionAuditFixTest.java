/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 */
package com.lealone.test.sql.function;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.test.sql.SqlAssertTestBase;

public class ThirdRoundFunctionAuditFixTest extends SqlAssertTestBase {

    @Test
    public void regexBracketExpressionsUsePostgresFlatSemantics() {
        assertQueryTrue("SELECT REGEXP_LIKE('&', '[a&b]')");
        assertQueryTrue("SELECT REGEXP_LIKE('&', '[&&]')");
        assertQueryFalse("SELECT REGEXP_LIKE('b', '[a-z&&[^aeiou]]')");
        assertQueryTrue("SELECT REGEXP_LIKE('b]', '[a-z&&[^aeiou]]')");
        assertQueryFalse("SELECT REGEXP_LIKE('5', '[0-9&&[^4]]')");
        assertQueryTrue("SELECT REGEXP_LIKE('5]', '[0-9&&[^4]]')");
        assertQueryTrue("SELECT REGEXP_LIKE('4]', '[0-9&&[^4]]')");

        assertQueryTrue("SELECT REGEXP_LIKE('[', '[[]')");
        assertQueryTrue("SELECT REGEXP_LIKE(']', '[]]')");
        assertQueryFalse("SELECT REGEXP_LIKE(']', '[^]]')");
        assertQueryTrue("SELECT REGEXP_LIKE('a', '[^]]')");
        assertQueryTrue("SELECT REGEXP_LIKE(']', '[^a]')");
        assertQueryFalse("SELECT REGEXP_LIKE('a', '[^a]')");
        assertQueryTrue("SELECT REGEXP_LIKE('[]', '[[]]')");
        assertQueryFalse("SELECT REGEXP_LIKE('[', '[[]]')");
        assertQueryTrue("SELECT REGEXP_LIKE('ab]', '[a[]b]')");
        assertQueryTrue("SELECT REGEXP_LIKE('[b]', '[a[]b]')");
        assertQueryFalse("SELECT REGEXP_LIKE('b', '[a[]b]')");
        assertQueryFalse("SELECT REGEXP_LIKE('b', '[a[b]]')");
        assertQueryTrue("SELECT REGEXP_LIKE('b]', '[a[b]]')");

        assertQueryTrue("SELECT REGEXP_LIKE('-', '[-a]')");
        assertQueryTrue("SELECT REGEXP_LIKE('-', '[a-]')");
        assertQueryTrue("SELECT REGEXP_LIKE('-', '[a\\-z]')");
        assertQueryTrue("SELECT REGEXP_LIKE('m', '[a-z]')");
        assertSqlFails("SELECT REGEXP_LIKE('a', '[z-a]')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('a', '[]')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('a', '[^]')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('a', '[[:bogus:]]')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
    }

    @Test
    public void regexWordBoundaryBracketConstraints() {
        assertQueryTrue("SELECT REGEXP_LIKE('foo bar', '[[:<:]]bar[[:>:]]')");
        assertQueryFalse("SELECT REGEXP_LIKE('foobar', '[[:<:]]bar[[:>:]]')");
        assertQueryTrue("SELECT REGEXP_LIKE('foo', '[[:<:]]foo[[:>:]]')");
        assertQueryFalse("SELECT REGEXP_LIKE('foo', '[[:>:]]foo')");
        assertQueryTrue("SELECT REGEXP_LIKE('_x1', '[[:<:]]_x1[[:>:]]')");
        assertSqlFails("SELECT REGEXP_LIKE('a', '[a[:<:]]')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
    }

    @Test
    public void regexExpandedModePreservesClassWhitespaceAndHash() {
        assertQueryTrue("SELECT REGEXP_LIKE(' ', '[a b#]', 'x')");
        assertQueryTrue("SELECT REGEXP_LIKE('#', '[a b#]', 'x')");
        assertQueryTrue("SELECT REGEXP_LIKE('a', '[a b#]', 'x')");
        assertQueryFalse("SELECT REGEXP_LIKE('x', '[a b#]', 'x')");
        assertQueryTrue("SELECT REGEXP_LIKE('ab', 'a b', 'x')");
        assertQueryFalse("SELECT REGEXP_LIKE('a b', 'a b', 'x')");
        assertQueryFalse("SELECT REGEXP_LIKE('a', 'a # comment' || CHR(10) || 'b', 'x')");
        assertQueryTrue("SELECT REGEXP_LIKE('ab', 'a # comment' || CHR(10) || 'b', 'x')");
        assertQueryFalse("SELECT REGEXP_LIKE('a#b', 'a # comment' || CHR(10) || 'b', 'x')");
    }

    @Test
    public void regexPostgresEscapesAndQuoteHandling() {
        assertQueryTrue("SELECT REGEXP_LIKE('a', 'a\\Z')");
        assertQueryFalse("SELECT REGEXP_LIKE('a' || CHR(10), 'a\\Z')");
        assertQueryTrue("SELECT REGEXP_LIKE(CHR(8), '\\b')");
        assertQueryFalse("SELECT REGEXP_LIKE('b', '\\b')");
        assertQueryTrue("SELECT REGEXP_LIKE(CHR(92), '\\B')");
        assertQueryFalse("SELECT REGEXP_LIKE('B', '\\B')");

        assertQueryTrue("SELECT REGEXP_LIKE('foo', '\\mfoo\\M')");
        assertQueryFalse("SELECT REGEXP_LIKE(' foobar', '\\mbar')");
        assertQueryTrue("SELECT REGEXP_LIKE('foo bar', '\\mbar\\M')");
        assertQueryTrue("SELECT REGEXP_LIKE('foo', '\\yfoo\\y')");
        assertQueryTrue("SELECT REGEXP_LIKE('foo', 'fo\\Yo')");
        assertQueryFalse("SELECT REGEXP_LIKE('foo', 'fo\\yo')");
        assertQueryFalse("SELECT REGEXP_LIKE('foo', '\\Yfoo')");

        assertQueryTrue("SELECT REGEXP_LIKE('5', '[\\d]')");
        assertQueryFalse("SELECT REGEXP_LIKE('5', '[\\D]')");
        assertQueryTrue("SELECT REGEXP_LIKE('a', '[\\w]')");
        assertQueryFalse("SELECT REGEXP_LIKE('a', '[\\W]')");
        assertQueryTrue("SELECT REGEXP_LIKE(CHR(8), '[\\b]')");
        assertQueryTrue("SELECT REGEXP_LIKE(CHR(92), '[\\B]')");

        assertQueryTrue("SELECT REGEXP_LIKE('b', '[a\\Q[b]\\E]')");
        assertQueryTrue("SELECT REGEXP_LIKE(']', '[\\Q]\\E]')");
        assertQueryTrue("SELECT REGEXP_LIKE('[', '\\Q[\\E')");
        assertQueryTrue("SELECT REGEXP_LIKE('a b', '\\Qa b\\E', 'x')");
        assertQueryTrue("SELECT REGEXP_LIKE('#', '\\Q#\\E', 'x')");
    }

    @Test
    public void regexNamedCollatingElements() {
        assertQueryTrue("SELECT REGEXP_LIKE(CHR(10), '[[.newline.]]')");
        assertQueryTrue("SELECT REGEXP_LIKE(CHR(9), '[[.tab.]]')");
        assertQueryTrue("SELECT REGEXP_LIKE('-', '[[.hyphen.]]')");
        assertQueryTrue("SELECT REGEXP_LIKE('-', '[[.hyphen-minus.]]')");
        assertQueryTrue("SELECT REGEXP_LIKE(' ', '[[.space.]]')");
        assertQueryTrue("SELECT REGEXP_LIKE('&', '[[.ampersand.]]')");
        assertQueryTrue("SELECT REGEXP_LIKE('[', '[[.left-square-bracket.]]')");
        assertQueryTrue("SELECT REGEXP_LIKE('m', '[[.a.]-z]')");
        assertQueryTrue("SELECT REGEXP_LIKE('a', '[[=a=]]')");
        assertQueryTrue("SELECT REGEXP_LIKE(CHR(10), '[[=newline=]]')");
        assertSqlFails("SELECT REGEXP_LIKE('a', '[[.bogus.]]')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
    }

    @Test
    public void regexMalformedBracketsFailFastWithoutDeepRecursion() {
        assertSqlFails("SELECT REGEXP_LIKE('a', REPEAT('[', 5000))",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('a', REPEAT('[', 3000) || 'x')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertQueryFalse("SELECT REGEXP_LIKE('a', REPEAT('[', 2000) || REPEAT(']', 2000))");
    }

    @Test
    public void pgInputIsValidStringTypmodsAndModifierValidation() {
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('ab  ', 'varchar(2)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('ab  ', 'char(2)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('ab  ', 'bpchar(2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('ab c', 'varchar(2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('a  b', 'char(2)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('a', 'varchar(2)')");

        assertSqlFails("SELECT PG_INPUT_IS_VALID('', 'varchar(0)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('  ', 'varchar(0)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('a', 'varchar(-1)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('a', 'char(0)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('a', 'varchar(2,3)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('a', 'varchar()')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('a', 'varchar(abc)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('a', 'varchar(2) junk')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('a', 'varchar(10485761)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('a', 'bit(abc)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('a', 'bit(1,2)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
    }

    @Test
    public void pgInputIsValidRejectsUnsupportedTypmodsAndValidatesNumericTypmods() {
        assertSqlFails("SELECT PG_INPUT_IS_VALID('1', 'integer(2)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('1', 'int4(2)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('true', 'boolean(2)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('2020-01-01', 'date(2)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('1.5', 'real(2)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('\\x41', 'bytea(2)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('not-a-uuid', 'uuid(2)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('a', 'name(2)')",
                ErrorCode.INVALID_PARAMETER_VALUE);

        assertQueryTrue("SELECT PG_INPUT_IS_VALID('12.34', 'numeric(4,2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('123.45', 'numeric(4,2)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('1.234', 'numeric(4,2)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('12300', 'numeric(4,-2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('1234567', 'numeric(4,-2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('1', 'numeric(2,3)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('0.001', 'numeric(2,3)')");

        assertSqlFails("SELECT PG_INPUT_IS_VALID('1', 'numeric(0)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('1', 'numeric(1001)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('1', 'numeric(4,1001)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('1', 'numeric(4,-1001)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('1', 'numeric()')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('1', 'numeric(4,)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('1', 'numeric(4,2,1)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('1', 'numeric(abc)')",
                ErrorCode.INVALID_PARAMETER_VALUE);

        assertQueryTrue("SELECT PG_INPUT_IS_VALID('2020-01-01 00:00:00', 'timestamp(3)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('12:34:56', 'time(3)')");
        assertSqlFails("SELECT PG_INPUT_IS_VALID('2020-01-01', 'timestamp(-1)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('1.5', 'float(0)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('1.5', 'float(54)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('1.5', 'float(24)')");
    }
}
