/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 */
package com.lealone.test.sql.function;

import org.junit.Test;

import com.lealone.test.sql.SqlAssertTestBase;

public class Pg15RegexpCompatTest extends SqlAssertTestBase {

    @Test
    public void testRegexpCount() {
        assertQueryEquals(1, "SELECT REGEXP_COUNT('foobarbequebaz', 'bar')");
        assertQueryEquals(2, "SELECT REGEXP_COUNT('abcabc', 'abc')");
        assertQueryEquals(2, "SELECT REGEXP_COUNT('ABCabc', 'abc', 1, 'i')");
        assertQueryEquals(1, "SELECT REGEXP_COUNT('foobarbequebaz', 'bar', 2)");
        assertQueryEquals(0, "SELECT REGEXP_COUNT('foobarbequebaz', 'bar', 6)");
        assertQueryEquals(4, "SELECT REGEXP_COUNT('abc', '')");
        assertQueryEquals(3, "SELECT REGEXP_COUNT('aaa', 'a')");

        assertQueryNull("SELECT REGEXP_COUNT(NULL, 'a')");
        assertQueryNull("SELECT REGEXP_COUNT('a', NULL)");
        assertQueryNull("SELECT REGEXP_COUNT('a', 'a', NULL)");
        assertQueryNull("SELECT REGEXP_COUNT('a', 'a', 1, NULL)");

        assertSqlFails("SELECT REGEXP_COUNT('abc', 'a', 0)", 22023);
        assertSqlFails("SELECT REGEXP_COUNT('abc', 'a', -1)", 22023);
        assertSqlFails("SELECT REGEXP_COUNT('abc', 'a', 1, 'g')", 22023);
        assertSqlFails("SELECT REGEXP_COUNT('abc', 'a', 1, 'z')", 22023);
        assertSqlFails("SELECT REGEXP_COUNT('abc')");
    }

    @Test
    public void testRegexpInstr() {
        assertQueryEquals(4, "SELECT REGEXP_INSTR('foobarbequebaz', 'barbeque')");
        assertQueryEquals(2, "SELECT REGEXP_INSTR('foobar', 'o')");
        assertQueryEquals(5, "SELECT REGEXP_INSTR('banana', 'na', 1, 2)");
        assertQueryEquals(7, "SELECT REGEXP_INSTR('banana', 'na', 1, 2, 1)");
        assertQueryEquals(4, "SELECT REGEXP_INSTR('foobar', '(o+)(b)', 1, 1, 0, '', 2)");
        assertQueryEquals(0, "SELECT REGEXP_INSTR('foobar', 'xyz')");
        assertQueryEquals(0, "SELECT REGEXP_INSTR('foobar', 'o', 1, 10)");

        assertQueryNull("SELECT REGEXP_INSTR(NULL, 'a')");
        assertQueryNull("SELECT REGEXP_INSTR('a', NULL)");

        assertSqlFails("SELECT REGEXP_INSTR('abc', 'a', 0)", 22023);
        assertSqlFails("SELECT REGEXP_INSTR('abc', 'a', 1, 0)", 22023);
        assertSqlFails("SELECT REGEXP_INSTR('abc', 'a', 1, 1, 2)", 22023);
        assertSqlFails("SELECT REGEXP_INSTR('abc', 'a', 1, 1, 0, '', -1)", 22023);
        assertSqlFails("SELECT REGEXP_INSTR('abc', 'a', 1, 1, 0, 'g')", 22023);
    }

    @Test
    public void testRegexpLike() {
        assertQueryTrue("SELECT REGEXP_LIKE('foobar', '^foo')");
        assertQueryFalse("SELECT REGEXP_LIKE('foobar', '^bar')");
        assertQueryTrue("SELECT REGEXP_LIKE('BAR', 'bar', 'i')");
        assertQueryFalse("SELECT REGEXP_LIKE('BAR', 'bar')");
        assertQueryTrue("SELECT REGEXP_LIKE('a+b', 'a+b', 'q')");
        assertQueryFalse("SELECT REGEXP_LIKE('a+b', 'a+b')");
        assertQueryTrue("SELECT REGEXP_LIKE('foo' || CHAR(10) || 'bar', 'foo.bar')");
        assertQueryFalse("SELECT REGEXP_LIKE('foo' || CHAR(10) || 'bar', 'foo.bar', 'n')");

        assertQueryNull("SELECT REGEXP_LIKE(NULL, 'a')");
        assertQueryNull("SELECT REGEXP_LIKE('a', NULL)");
        assertQueryNull("SELECT REGEXP_LIKE('a', 'a', NULL)");

        assertSqlFails("SELECT REGEXP_LIKE('a', 'a', 'g')", 22023);
        assertSqlFails("SELECT REGEXP_LIKE('a', 'a', 'z')", 22023);
        assertSqlFails("SELECT REGEXP_LIKE('a')");
    }

    @Test
    public void testRegexpSubstr() {
        assertQueryEquals("barbeque", "SELECT REGEXP_SUBSTR('foobarbequebaz', 'barbeque')");
        assertQueryEquals("oo", "SELECT REGEXP_SUBSTR('foobar', 'o+')");
        assertQueryEquals("oob", "SELECT REGEXP_SUBSTR('foobar', '(o+)(b)')");
        assertQueryEquals("oo", "SELECT REGEXP_SUBSTR('foobar', '(o+)(b)', 1, 1, '', 1)");
        assertQueryEquals("b", "SELECT REGEXP_SUBSTR('foobar', '(o+)(b)', 1, 1, '', 2)");
        assertQueryEquals("abc", "SELECT REGEXP_SUBSTR('abcabc', 'abc', 4)");
        assertQueryEquals("bc", "SELECT REGEXP_SUBSTR('abcabc', 'bc', 2, 1)");
        assertQueryNull("SELECT REGEXP_SUBSTR('foobar', 'xyz')");
        assertQueryNull("SELECT REGEXP_SUBSTR('foobar', 'o', 1, 10)");
        assertQueryNull("SELECT REGEXP_SUBSTR('foobar', '(o+)(b)', 1, 1, '', 3)");

        assertQueryNull("SELECT REGEXP_SUBSTR(NULL, 'a')");
        assertQueryNull("SELECT REGEXP_SUBSTR('a', NULL)");

        assertSqlFails("SELECT REGEXP_SUBSTR('abc', 'a', 0)", 22023);
        assertSqlFails("SELECT REGEXP_SUBSTR('abc', 'a', 1, 0)", 22023);
        assertSqlFails("SELECT REGEXP_SUBSTR('abc', 'a', 1, 1, 'g')", 22023);
        assertSqlFails("SELECT REGEXP_SUBSTR('abc', 'a', 1, 1, '', -1)", 22023);
    }

    @Test
    public void testRegexpReplaceExtended() {
        assertQueryEquals("aXc", "SELECT REGEXP_REPLACE('abc', 'b', 'X')");
        assertQueryEquals("fooXbaz", "SELECT REGEXP_REPLACE('foobarbaz', 'b..', 'X')");
        assertQueryEquals("fooXX", "SELECT REGEXP_REPLACE('foobarbaz', 'b..', 'X', 'g')");
        assertQueryEquals("fooXarYXazY",
                "SELECT REGEXP_REPLACE('foobarbaz', 'b(..)', 'X\\1Y', 'g')");
        assertQueryEquals("fooXbarYbaz",
                "SELECT REGEXP_REPLACE('foobarbaz', 'b(..)', 'X\\&Y')");
        assertQueryEquals("foobarX", "SELECT REGEXP_REPLACE('foobarbaz', 'b..', 'X', 1, 2)");
        assertQueryEquals("foobarX", "SELECT REGEXP_REPLACE('foobarbaz', 'b..', 'X', 6)");
        assertQueryEquals("fooXX", "SELECT REGEXP_REPLACE('foobarbaz', 'b..', 'X', 1, 0)");
        assertQueryEquals("foobarXazY",
                "SELECT REGEXP_REPLACE('foobarbaz', 'b(..)', 'X\\1Y', 1, 2, 'g')");
        assertQueryEquals("f<oo>bar", "SELECT REGEXP_REPLACE('foobar', '(o+)', '<\\1>')");

        assertQueryNull("SELECT REGEXP_REPLACE(NULL, 'a', 'b')");
        assertQueryNull("SELECT REGEXP_REPLACE('a', NULL, 'b')");
        assertQueryNull("SELECT REGEXP_REPLACE('a', 'a', NULL)");
        assertQueryNull("SELECT REGEXP_REPLACE('a', 'a', 'b', NULL)");

        assertSqlFails("SELECT REGEXP_REPLACE('a', 'a', 'b', 0)", 22023);
        assertSqlFails("SELECT REGEXP_REPLACE('a', 'a', 'b', 1, -1)", 22023);
        assertSqlFails("SELECT REGEXP_REPLACE('a', 'a', 'b', 'z')", 22023);
        assertSqlFails("SELECT REGEXP_REPLACE('a', 'a', 'b', '1')", 22023);
    }

    @Test
    public void testInvalidPattern() {
        assertSqlFails("SELECT REGEXP_COUNT('abc', '[')", 22025);
        assertSqlFails("SELECT REGEXP_LIKE('abc', '[')", 22025);
        assertSqlFails("SELECT REGEXP_SUBSTR('abc', '[')", 22025);
        assertSqlFails("SELECT REGEXP_REPLACE('abc', '[', 'x')", 22025);
    }
}
