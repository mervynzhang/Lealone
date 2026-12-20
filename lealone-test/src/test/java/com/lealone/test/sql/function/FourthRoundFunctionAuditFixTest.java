/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 */
package com.lealone.test.sql.function;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.test.sql.SqlAssertTestBase;

public class FourthRoundFunctionAuditFixTest extends SqlAssertTestBase {

    @Test
    public void regexDigitEscapesDisambiguateBackreferencesAndOctal() {
        assertQueryTrue("SELECT REGEXP_LIKE('A', '\\101')");
        assertQueryTrue("SELECT REGEXP_LIKE(CHR(10), '\\12')");
        assertQueryTrue("SELECT REGEXP_LIKE(CHR(10), '\\012')");
        assertQueryTrue("SELECT REGEXP_LIKE('aa', '(a)\\1')");
        assertQueryFalse("SELECT REGEXP_LIKE('ab', '(a)\\1')");
        assertQueryTrue("SELECT REGEXP_LIKE('abcdefghijj', "
                + "'(a)(b)(c)(d)(e)(f)(g)(h)(i)(j)\\10')");
        assertQueryTrue("SELECT REGEXP_LIKE('a' || CHR(8), '(a)\\10')");
        assertQueryTrue("SELECT REGEXP_LIKE(CHR(1) || '8', '\\18')");

        assertSqlFails("SELECT REGEXP_LIKE('1', '\\1')", ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('9', '\\9')", ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('aa', '(a\\1)')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('aa', '(?:a)\\1')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('81', '\\81')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);

        assertQueryTrue("SELECT REGEXP_LIKE('A', '[\\101]')");
        assertQueryTrue("SELECT REGEXP_LIKE(CHR(10), '[\\12]')");
        assertSqlFails("SELECT REGEXP_LIKE('1', '[\\1]')", ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('a1', '(a)[\\1]')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
    }

    @Test
    public void regexHexEscapesOnlyConsumeConsecutiveHexDigits() {
        assertQueryTrue("SELECT REGEXP_LIKE('A', '\\x41')");
        assertQueryTrue("SELECT REGEXP_LIKE(CHR(4), '\\x4')");
        assertQueryTrue("SELECT REGEXP_LIKE(CHR(16706), '\\x4142')");
        assertQueryFalse("SELECT REGEXP_LIKE('AB', '\\x4142')");
        assertSqlFails("SELECT REGEXP_LIKE('A', '\\x{41}')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('A', '\\x{}')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('A', '\\x')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
    }

    @Test
    public void regexNewlineSensitiveBracketClassesKeepNormalSemantics() {
        assertQueryTrue("SELECT REGEXP_LIKE(CHR(10), '[\\D]', 'n')");
        assertQueryTrue("SELECT REGEXP_LIKE(CHR(10), '[\\W]', 'n')");
        assertQueryTrue("SELECT REGEXP_LIKE(CHR(10), '[\\s]', 'n')");
        assertQueryTrue("SELECT REGEXP_LIKE(CHR(10), '[\\D]', 'p')");
        assertQueryFalse("SELECT REGEXP_LIKE(CHR(10), '[^a]', 'n')");
        assertQueryFalse("SELECT REGEXP_LIKE(CHR(10), '[^\\D]', 'n')");
        assertQueryFalse("SELECT REGEXP_LIKE(CHR(10), '[^a\\D]', 'n')");
    }

    @Test
    public void regexExpandedModeUsesPostgresLexerRules() {
        String crPattern = "'^(?:a#comment' || CHR(13) || 'b' || CHR(10) || ')$'";
        assertQueryTrue("SELECT REGEXP_LIKE('a', " + crPattern + ", 'x')");
        assertQueryFalse("SELECT REGEXP_LIKE('ab', " + crPattern + ", 'x')");
        String lfPattern = "'^(?:a#comment' || CHR(10) || 'b)$'";
        assertQueryTrue("SELECT REGEXP_LIKE('ab', " + lfPattern + ", 'x')");
        assertQueryFalse("SELECT REGEXP_LIKE('a', " + lfPattern + ", 'x')");

        // Whitespace and comments are allowed inside repetition bounds.
        assertQueryTrue("SELECT REGEXP_LIKE('aa', 'a{ 2 }', 'x')");
        assertQueryTrue("SELECT REGEXP_LIKE('aaa', 'a{ 2 , 3 }', 'x')");
        assertQueryTrue("SELECT REGEXP_LIKE('aaaaaaaaaaaa', 'a{ 1 2 }', 'x')");
        assertQueryTrue("SELECT REGEXP_LIKE('aa', 'a{ 2 # comment' || CHR(10) || ' }', 'x')");
        assertQueryTrue("SELECT REGEXP_LIKE('a{ 2 }', 'a{ 2 }')");

        // Whitespace inside multi-character constructs is not skipped.
        assertSqlFails("SELECT REGEXP_LIKE('a', '(? :a)', 'x')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('a', '( ?:a)', 'x')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('a', '(?< =a)a', 'x')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('aaa', 'a* ?', 'x')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('aaa', 'a*#c' || CHR(10) || '?', 'x')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('aaa', 'a{2,3} ?', 'x')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('a', '[[: alpha:]]', 'x')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('A', '\\x 41', 'x')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);

        // Constructs that stay valid in expanded mode.
        assertQueryTrue("SELECT REGEXP_LIKE('a', '(?= a)a', 'x')");
        assertQueryTrue("SELECT REGEXP_LIKE('aaa', 'a*?', 'x')");
        assertQueryTrue("SELECT REGEXP_LIKE('aa', 'a{2}?', 'x')");
        assertQueryTrue("SELECT REGEXP_LIKE(' ', '[a b#]', 'x')");
        assertQueryTrue("SELECT REGEXP_LIKE('#', '[a b#]', 'x')");
        assertQueryTrue("SELECT REGEXP_LIKE('a b', '\\Qa b\\E', 'x')");
        assertQueryTrue("SELECT REGEXP_LIKE('#', '\\Q#\\E', 'x')");
        assertQueryTrue("SELECT REGEXP_LIKE('ab', 'a(?#comment)b', 'x')");

        // Inline options share the same lexer behavior.
        String inlineCr = "'(?x)^(?:a#comment' || CHR(13) || 'b' || CHR(10) || ')$'";
        assertQueryTrue("SELECT REGEXP_LIKE('a', " + inlineCr + ")");
        assertQueryFalse("SELECT REGEXP_LIKE('ab', " + inlineCr + ")");
        assertQueryTrue("SELECT REGEXP_LIKE('aa', '(?x)a{ 2 }')");
        assertSqlFails("SELECT REGEXP_LIKE('a', '(?x)(? :a)')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
    }

    @Test
    public void pgInputIsValidNumericFloatBitAndTimeTypmods() {
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('Infinity', 'numeric(4,2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('-Infinity', 'numeric(4,2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('Inf', 'numeric(4,2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('+Inf', 'numeric(4,2)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('NaN', 'numeric(4,2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('  Infinity  ', 'numeric(4,2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('Infinity', 'decimal(2,1)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('Infinity', 'numeric')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('-Infinity', 'decimal')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('NaN', 'numeric')");

        assertQueryFalse("SELECT PG_INPUT_IS_VALID('1e39', 'float(24)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('1e39', 'float(25)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('1e39', 'real')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('1e39', 'double precision')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('1e400', 'float(25)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('1e-400', 'float(25)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('1e-50', 'float(24)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('1e-40', 'float(24)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('Infinity', 'float(24)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('inf', 'float(24)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('NaN', 'float(24)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('1.5d', 'float(24)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('1e39', 'float')");
        assertSqlFails("SELECT PG_INPUT_IS_VALID('1', 'float(0)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('1', 'float(54)')",
                ErrorCode.INVALID_PARAMETER_VALUE);

        assertQueryFalse("SELECT PG_INPUT_IS_VALID('1', 'bit(83886080)')");
        assertSqlFails("SELECT PG_INPUT_IS_VALID('1', 'bit(83886081)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('1', 'varbit(83886081)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('1', 'bit varying(83886081)')",
                ErrorCode.INVALID_PARAMETER_VALUE);

        assertQueryTrue("SELECT PG_INPUT_IS_VALID('2020-01-01 00:00:00', 'timestamp(0)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('2020-01-01 00:00:00', 'timestamp(6)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('12:00:00', 'time(6)')");
        assertSqlFails("SELECT PG_INPUT_IS_VALID('2020-01-01 00:00:00', 'timestamp(7)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('12:00:00', 'time(7)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('2020-01-01 00:00:00+00', "
                + "'timestamp(7) with time zone')", ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('12:00:00+00', 'time(7) with time zone')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('2020-01-01 00:00:00+00', 'timestamptz(7)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
        assertSqlFails("SELECT PG_INPUT_IS_VALID('12:00:00+00', 'timetz(7)')",
                ErrorCode.INVALID_PARAMETER_VALUE);
    }
}
