/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.function;

import org.junit.Test;

import com.lealone.test.sql.SqlAssertTestBase;

public class StringFunctionOctetLengthTest extends SqlAssertTestBase {

    @Test
    public void testClobOctetAndBitLength() {
        assertQueryEquals(3000L, "SELECT OCTET_LENGTH(CAST(REPEAT('中', 1000) AS CLOB))");
        assertQueryEquals(24000L, "SELECT BIT_LENGTH(CAST(REPEAT('中', 1000) AS CLOB))");
    }

    @Test
    public void testJavaObjectOctetAndBitLength() {
        assertQueryEquals(3L,
                "SELECT OCTET_LENGTH(CAST(CAST(X'010203' AS BINARY) AS JAVA_OBJECT))");
        assertQueryEquals(24L,
                "SELECT BIT_LENGTH(CAST(CAST(X'010203' AS BINARY) AS JAVA_OBJECT))");
    }
}
