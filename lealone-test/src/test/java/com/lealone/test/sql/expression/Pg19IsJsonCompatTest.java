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
 * PostgreSQL 19 SQL/JSON IS [NOT] JSON predicate.
 */
public class Pg19IsJsonCompatTest extends SqlAssertTestBase {

    @Test
    public void basicJsonTypesAndNullSemantics() {
        assertQueryTrue("SELECT '{\"a\": 1}' IS JSON");
        assertQueryTrue("SELECT '[1, true, null, \"x\"]' IS JSON");
        assertQueryTrue("SELECT '123' IS JSON");
        assertQueryTrue("SELECT '\"abc\"' IS JSON");
        assertQueryTrue("SELECT 'true' IS JSON");
        assertQueryTrue("SELECT 'null' IS JSON");
        assertQueryFalse("SELECT 'abc' IS JSON");
        assertQueryFalse("SELECT '' IS JSON");
        assertQueryFalse("SELECT '{a:1}' IS JSON");

        assertQueryTrue("SELECT '123' IS JSON VALUE");
        assertQueryTrue("SELECT '123' IS JSON SCALAR");
        assertQueryFalse("SELECT '123' IS JSON ARRAY");
        assertQueryFalse("SELECT '123' IS JSON OBJECT");
        assertQueryTrue("SELECT '[1,2]' IS JSON ARRAY");
        assertQueryFalse("SELECT '[1,2]' IS JSON SCALAR");
        assertQueryTrue("SELECT '{\"a\":1}' IS JSON OBJECT");
        assertQueryFalse("SELECT '{\"a\":1}' IS JSON ARRAY");

        assertQueryTrue("SELECT 'abc' IS NOT JSON");
        assertQueryFalse("SELECT '[1,2]' IS NOT JSON ARRAY");
        assertQueryTrue("SELECT '[1,2]' IS NOT JSON OBJECT");

        // SQL NULL makes both IS JSON and IS NOT JSON return NULL.
        assertQueryNull("SELECT CAST(NULL AS VARCHAR) IS JSON");
        assertQueryNull("SELECT CAST(NULL AS VARCHAR) IS NOT JSON");
        assertQueryNull("SELECT CAST(NULL AS VARCHAR) IS JSON OBJECT");
    }

    @Test
    public void jsonValidatorEdgeCases() {
        assertQueryTrue("SELECT '-0' IS JSON");
        assertQueryTrue("SELECT '0.0e+10' IS JSON");
        assertQueryTrue("SELECT '  { \"a\" : [ 1 , 2 ] }  ' IS JSON");
        assertQueryTrue("SELECT '\"line\\nbreak\\u0041\"' IS JSON");
        assertQueryFalse("SELECT '01' IS JSON");
        assertQueryFalse("SELECT '.5' IS JSON");
        assertQueryFalse("SELECT '1.' IS JSON");
        assertQueryFalse("SELECT '1e' IS JSON");
        assertQueryFalse("SELECT '+1' IS JSON");
        assertQueryFalse("SELECT '[1,]' IS JSON");
        assertQueryFalse("SELECT '{\"a\":1,}' IS JSON");
        assertQueryFalse("SELECT '{a:1}' IS JSON");
        assertQueryFalse("SELECT 'tru' IS JSON");
        assertQueryFalse("SELECT 'true false' IS JSON");
        assertQueryFalse("SELECT '\"bad\\xescape\"' IS JSON");
        assertQueryFalse("SELECT '\"unterminated' IS JSON");
        assertQueryFalse("SELECT '[1,2' IS JSON");
        assertQueryFalse("SELECT '{\"a\" 1}' IS JSON");
        // Unescaped control character inside a JSON string is invalid.
        assertQueryFalse("SELECT CHAR(10) || '\"a' || CHAR(10) || 'b\"' IS JSON");
    }

    @Test
    public void uniqueKeysSemantics() {
        assertQueryTrue("SELECT '{\"a\":1,\"a\":2}' IS JSON");
        assertQueryFalse("SELECT '{\"a\":1,\"a\":2}' IS JSON WITH UNIQUE KEYS");
        assertQueryTrue("SELECT '{\"a\":1,\"a\":2}' IS JSON WITHOUT UNIQUE KEYS");
        assertQueryTrue("SELECT '{\"a\":1,\"b\":2}' IS JSON WITH UNIQUE KEYS");
        // Optional KEYS keyword (PostgreSQL also allows WITH UNIQUE).
        assertQueryTrue("SELECT '{\"a\":1,\"b\":2}' IS JSON WITH UNIQUE");
        assertQueryFalse("SELECT '{\"a\":1,\"b\":2,\"a\":3}' IS JSON OBJECT WITH UNIQUE KEYS");
        // Duplicate keys at any nesting level, including escaped equivalent keys.
        assertQueryFalse("SELECT '[{\"a\":1},{\"b\":2,\"b\":3}]' IS JSON ARRAY WITH UNIQUE KEYS");
        assertQueryTrue("SELECT '[{\"a\":1},{\"b\":2,\"b\":3}]' IS JSON ARRAY WITHOUT UNIQUE KEYS");
        assertQueryFalse("SELECT '{\"a\":1,\"\\u0061\":2}' IS JSON OBJECT WITH UNIQUE KEYS");
        assertQueryFalse("SELECT '{\"outer\":{\"x\":1,\"x\":2}}' IS JSON WITH UNIQUE KEYS");
        // Unique keys option on scalars/arrays is vacuously true.
        assertQueryTrue("SELECT '42' IS JSON SCALAR WITH UNIQUE KEYS");
        assertQueryTrue("SELECT '[1,2]' IS JSON ARRAY WITH UNIQUE KEYS");
    }

    @Test
    public void tableColumnsByteaClobAndDomains() {
        executeUpdate("DROP DOMAIN IF EXISTS pg19_json_text_domain");
        executeUpdate("DROP DOMAIN IF EXISTS pg19_json_bytea_domain");
        executeUpdate("DROP TABLE IF EXISTS pg19_json_pred");
        executeUpdate("CREATE DOMAIN pg19_json_text_domain AS VARCHAR(200)");
        executeUpdate("CREATE DOMAIN pg19_json_bytea_domain AS BYTEA");
        executeUpdate("CREATE TABLE pg19_json_pred(id int primary key, "
                + "vc varchar(200), txt clob, bin bytea, dom pg19_json_text_domain, "
                + "bd pg19_json_bytea_domain)");
        try {
            executeUpdate("INSERT INTO pg19_json_pred VALUES(1, '{\"a\":1}', "
                    + "CAST('[1,2]' AS CLOB), X'7B2261223A317D', 'true', X'5B315D')");
            executeUpdate("INSERT INTO pg19_json_pred VALUES(2, '{bad', "
                    + "CAST('not json' AS CLOB), X'7B', '{\"x\":1,\"x\":2}', X'7B7D')");
            executeUpdate("INSERT INTO pg19_json_pred VALUES(3, NULL, NULL, NULL, NULL, NULL)");

            assertQueryTrue("SELECT vc IS JSON FROM pg19_json_pred WHERE id = 1");
            assertQueryFalse("SELECT vc IS JSON FROM pg19_json_pred WHERE id = 2");
            assertQueryNull("SELECT vc IS JSON FROM pg19_json_pred WHERE id = 3");
            assertQueryTrue("SELECT txt IS JSON ARRAY FROM pg19_json_pred WHERE id = 1");
            assertQueryFalse("SELECT txt IS JSON FROM pg19_json_pred WHERE id = 2");
            assertQueryTrue("SELECT bin IS JSON OBJECT FROM pg19_json_pred WHERE id = 1");
            assertQueryFalse("SELECT bin IS JSON FROM pg19_json_pred WHERE id = 2");
            assertQueryTrue("SELECT dom IS JSON FROM pg19_json_pred WHERE id = 1");
            assertQueryFalse("SELECT dom IS JSON WITH UNIQUE KEYS FROM pg19_json_pred WHERE id = 2");
            assertQueryTrue("SELECT bd IS JSON ARRAY FROM pg19_json_pred WHERE id = 1");
            assertQueryTrue("SELECT bd IS JSON OBJECT FROM pg19_json_pred WHERE id = 2");

            assertQueryEquals(1L, "SELECT COUNT(*) FROM pg19_json_pred "
                    + "WHERE vc IS JSON OBJECT WITHOUT UNIQUE KEYS");
            assertQueryTrue("SELECT X'7B7D' IS JSON");
            assertQueryTrue("SELECT X'7B2261223A317D' IS JSON OBJECT");
            assertQueryTrue("SELECT CAST('{\"a\":1}' AS CLOB) IS JSON");
            assertQueryTrue("SELECT CAST('{\"a\":1}' AS TEXT) IS JSON");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS pg19_json_pred");
            executeUpdate("DROP DOMAIN IF EXISTS pg19_json_text_domain");
            executeUpdate("DROP DOMAIN IF EXISTS pg19_json_bytea_domain");
        }
    }

    @Test
    public void nonStringExpressionIsRejected() {
        assertSqlFails("SELECT 1 IS JSON", ErrorCode.DATA_CONVERSION_ERROR_1);
        assertSqlFails("SELECT TRUE IS JSON OBJECT", ErrorCode.DATA_CONVERSION_ERROR_1);
    }
}
