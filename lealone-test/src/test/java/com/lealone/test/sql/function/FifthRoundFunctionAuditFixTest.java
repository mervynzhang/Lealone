/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 */
package com.lealone.test.sql.function;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.test.sql.SqlAssertTestBase;

public class FifthRoundFunctionAuditFixTest extends SqlAssertTestBase {

    @Test
    public void pgInputIsValidNumericInfinityTypmodsAndHexFloats() {
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('Infinity', 'numeric(4,2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('-Infinity', 'numeric(4,2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('Inf', 'numeric(4,2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('+Inf', 'numeric(4,2)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('Infinity', 'numeric(1)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('Infinity', 'decimal(2,1)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('NaN', 'numeric(4,2)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('NaN', 'numeric(1)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('Infinity', 'numeric')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('-Infinity', 'decimal')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('Inf', 'numeric')");

        assertQueryTrue("SELECT PG_INPUT_IS_VALID('0x1p0', 'float(24)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('0x1', 'float(24)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('0x.1p4', 'float(24)')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('0x1.8p1', 'double precision')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('+0x1P+2', 'real')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('-0x1p0', 'double precision')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('0x0p0', 'float(24)')");
        assertQueryTrue(
                "SELECT PG_INPUT_IS_VALID('0x1.fffffffffffffp1023', 'double precision')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('0x1p-1074', 'double precision')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('0x1p1024', 'double precision')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('0x1p-1075', 'double precision')");
        assertQueryTrue("SELECT PG_INPUT_IS_VALID('0x1p-149', 'float(24)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('0x1p-150', 'float(24)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('0x1p128', 'float(24)')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('0x', 'double precision')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('0x.p0', 'double precision')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('0x1p', 'double precision')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('0x1p+', 'double precision')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('0x1p0x', 'double precision')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('0x1p 0', 'double precision')");
        assertQueryFalse("SELECT PG_INPUT_IS_VALID('1.5d', 'float(24)')");
    }

    @Test
    public void regexQuotedLiteralsAreQuantifiableAtoms() {
        assertQueryTrue("SELECT REGEXP_LIKE('abbb', '\\Qab\\E*')");
        assertQueryTrue("SELECT REGEXP_LIKE('aa', '\\Qa\\E{2}')");
        assertQueryFalse("SELECT REGEXP_LIKE('aa', '\\Qa\\E{3}')");
        assertQueryTrue("SELECT REGEXP_LIKE('aX', '\\Qa\\E?X')");
        assertQueryTrue("SELECT REGEXP_LIKE('abab', '(?:\\Qab\\E){2}')");
        assertQueryTrue("SELECT REGEXP_LIKE('..', '\\Q.\\E+')");
        assertQueryTrue("SELECT REGEXP_LIKE('a b', '\\Qa b\\E', 'x')");
    }

    @Test
    public void regexConstraintsRespectLookaroundScopingAndGroupNumbering() {
        assertQueryTrue("SELECT REGEXP_LIKE('abb', '(?=(a))a(b)\\1')");
        assertQueryTrue("SELECT REGEXP_LIKE('abb', '(?=((a)))a(b)\\1')");
        assertQueryEquals("b", "SELECT REGEXP_SUBSTR('abb', '(?=((a)))a(b)', 1, 1, '', 1)");
        assertSqlFails("SELECT REGEXP_LIKE('abb', '(?=(a))a(b)\\2')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('aa', '(a)(?=\\1)')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('aa', '(?<=(a)\\1)')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);

        assertSqlFails("SELECT REGEXP_LIKE('a', '^*')", ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('aa', '(?=a)*a')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('aa', '(?!b)+a')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('aa', '(?<=a){1}a')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('a', '\\A+')", ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('a', '\\m?')", ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('a', '\\y+')", ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('a', '\\Z?')", ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('a', '[[:<:]]*a')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('a', '[[:>:]]+')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertQueryTrue("SELECT REGEXP_LIKE('aaa', '(?:a)+')");
        assertQueryTrue("SELECT REGEXP_LIKE('aaa', '(?i:a)+')");
    }

    @Test
    public void regexRepetitionBoundsAreLimitedTo255() {
        assertQueryTrue("SELECT REGEXP_LIKE(REPEAT('a', 255), '^a{255}$')");
        assertQueryTrue("SELECT REGEXP_LIKE(REPEAT('a', 255), '^a{00255}$')");
        assertSqlFails("SELECT REGEXP_LIKE(REPEAT('a', 256), '^a{256}$')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertQueryTrue("SELECT REGEXP_LIKE('', '^a{0,255}$')");
        assertSqlFails("SELECT REGEXP_LIKE('', '^a{0,256}$')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('aaa', 'a{3,2}')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('aa', 'a{ 2 5 6 }', 'x')",
                ErrorCode.LIKE_ESCAPE_ERROR_1);
    }

    @Test
    public void regexScopedAndNegatedInlineOptionsWithFlagStack() {
        assertQueryTrue("SELECT REGEXP_LIKE('Ab', '^(?i:a)b$')");
        assertQueryFalse("SELECT REGEXP_LIKE('AB', '^(?i:a)b$')");
        assertQueryTrue("SELECT REGEXP_LIKE('aB', '^(?-i:a)b$', 'i')");
        assertQueryFalse("SELECT REGEXP_LIKE('AB', '^(?-i:a)b$', 'i')");
        assertQueryFalse("SELECT REGEXP_LIKE('A', '(?-i)a', 'i')");
        assertQueryTrue("SELECT REGEXP_LIKE('aB', '^a(?i:b)$')");
        assertQueryFalse("SELECT REGEXP_LIKE('Ab', '^a(?i:b)$')");
        assertQueryTrue("SELECT REGEXP_LIKE('aB', '^a(?i)b$')");
        assertQueryFalse("SELECT REGEXP_LIKE('Ab', '^a(?i)b$')");
        assertQueryTrue("SELECT REGEXP_LIKE('AbC', '^(?i:a(?-i:b)c)$')");
        assertQueryFalse("SELECT REGEXP_LIKE('ABC', '^(?i:a(?-i:b)c)$')");
        assertQueryTrue("SELECT REGEXP_LIKE('aBc', '^(a(?i)b)c$')");
        assertQueryFalse("SELECT REGEXP_LIKE('aBC', '^(a(?i)b)c$')");
        assertQueryTrue("SELECT REGEXP_LIKE('AAAA', '^(?i:a){4}$')");
        assertQueryEquals("b", "SELECT REGEXP_SUBSTR('Ab', '(?i:a)(b)', 1, 1, '', 1)");

        assertQueryTrue("SELECT REGEXP_LIKE('a' || CHR(10) || 'b', '^(?n:^a$).b$')");
        assertQueryFalse("SELECT REGEXP_LIKE('a' || CHR(10) || 'b', '^(?n:a.b)$')");
        assertQueryFalse("SELECT REGEXP_LIKE('a' || CHR(10) || 'b' || CHR(10), "
                + "'^(?n:a$).b$')");

        assertQueryTrue("SELECT REGEXP_LIKE('ab c', '^(?x:a b) c$')");
        assertQueryFalse("SELECT REGEXP_LIKE('abc', '^(?x:a b) c$')");
        assertQueryTrue("SELECT REGEXP_LIKE('ab c', '^(a(?x) b) c$')");
        assertQueryFalse("SELECT REGEXP_LIKE('abc', '^(a(?x) b) c$')");
        assertQueryTrue("SELECT REGEXP_LIKE('a b', '^ (?-x:a b) $', 'x')");
        assertQueryFalse("SELECT REGEXP_LIKE('ab', '^ (?-x:a b) $', 'x')");
    }
}
