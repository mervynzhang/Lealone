/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.expression;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * PostgreSQL 16 non-decimal/underscore numeric literals and SYSTEM_USER niladic expression.
 */
public class Pg16LiteralAndSystemUserWaveTest extends SqlAssertTestBase {

    @Test
    public void basedNumericLiteralsAndUnderscores() {
        assertQueryEquals(16, "SELECT 0x10");
        assertQueryEquals(255, "SELECT 0XfF");
        assertQueryEquals(15, "SELECT 0o17");
        assertQueryEquals(165, "SELECT 0b1010_0101");
        assertQueryEquals(1000000, "SELECT 1_000_000");
        assertQueryEquals(1234.5, "SELECT 1_234.5");
        assertQueryEquals(100000000000L, "SELECT 1_0e1_0");
        assertQueryEquals(4294967295L, "SELECT 0xFFFF_FFFF");
        assertQueryEquals(new java.math.BigDecimal("18446744073709551615"),
                "SELECT 0xFFFF_FFFF_FFFF_FFFF");
    }

    @Test
    public void invalidLiteralPositionsAreRejected() {
        assertSqlFails("SELECT 0x_FF", ErrorCode.SYNTAX_ERROR_1);
        assertSqlFails("SELECT 0x1_", ErrorCode.SYNTAX_ERROR_1);
        assertSqlFails("SELECT 1__0", ErrorCode.SYNTAX_ERROR_1);
        assertSqlFails("SELECT 1_", ErrorCode.SYNTAX_ERROR_1);
        assertSqlFails("SELECT 1_.0", ErrorCode.SYNTAX_ERROR_1);
        assertSqlFails("SELECT 0b102", ErrorCode.SYNTAX_ERROR_1);
        assertSqlFails("SELECT 0o8", ErrorCode.SYNTAX_ERROR_1);
    }

    @Test
    public void systemUserAliasesCurrentUser() {
        String user = String.valueOf(queryObject("SELECT CURRENT_USER"));
        assertQueryEquals(user, "SELECT SYSTEM_USER");
        assertQueryEquals(user, "SELECT SYSTEM_USER()");
        assertQueryTrue("SELECT SYSTEM_USER = CURRENT_USER");
        assertQueryTrue("SELECT SYSTEM_USER = SESSION_USER");
    }
}
