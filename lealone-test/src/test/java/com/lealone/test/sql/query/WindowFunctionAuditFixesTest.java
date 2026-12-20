/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.query;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Regression tests for window function audit fixes: NTH_VALUE overflow and LEAD/LAG default
 * value type/coercion.
 */
public class WindowFunctionAuditFixesTest extends SqlAssertTestBase {

    @Test
    public void nthValueLargePositionDoesNotOverflowInLaterPartition() {
        executeUpdate("DROP TABLE IF EXISTS wf_audit_fix_t");
        executeUpdate("CREATE TABLE wf_audit_fix_t(id int primary key, k int, v int)");
        executeUpdate("INSERT INTO wf_audit_fix_t VALUES(1, 1, 10), (2, 1, 20), "
                + "(3, 2, 30), (4, 2, 40)");
        try {
            assertQueryNull("SELECT NTH_VALUE(v, 2147483647) OVER (PARTITION BY k ORDER BY id) "
                    + "FROM wf_audit_fix_t WHERE k = 2 AND id = 3");
            assertQueryNull("SELECT NTH_VALUE(v, 2147483647) IGNORE NULLS "
                    + "OVER (PARTITION BY k ORDER BY id) FROM wf_audit_fix_t WHERE k = 2 AND id = 3");
            assertQueryEquals(4L, "SELECT COUNT(*) FROM (SELECT NTH_VALUE(v, 2147483647) "
                    + "OVER (PARTITION BY k ORDER BY id) AS x FROM wf_audit_fix_t) WHERE x IS NULL");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS wf_audit_fix_t");
        }
    }

    @Test
    public void leadLagDefaultIsConvertedToCommonResultType() {
        executeUpdate("DROP TABLE IF EXISTS wf_audit_fix_ll");
        executeUpdate("CREATE TABLE wf_audit_fix_ll(id int primary key, v int, s varchar(10))");
        executeUpdate("INSERT INTO wf_audit_fix_ll VALUES(1, 10, 'a'), (2, 20, 'b'), "
                + "(3, 30, 'c')");
        try {
            // numeric common type: value is widened to decimal and the default is kept as decimal.
            assertQueryEquals(1.5, "SELECT LEAD(v, 1, 1.5) OVER (ORDER BY id) "
                    + "FROM wf_audit_fix_ll WHERE id = 3");
            assertQueryEquals(1.5, "SELECT LAG(v, 1, 1.5) OVER (ORDER BY id) "
                    + "FROM wf_audit_fix_ll WHERE id = 1");
            assertQueryEquals(1.5, "SELECT LAG(v, 1, 1.5) OVER (ORDER BY id) "
                    + "FROM wf_audit_fix_ll WHERE id = 3");
            // PostgreSQL-compatible untyped string literal default is coerced to int.
            assertQueryEquals(7, "SELECT LEAD(v, 1, '7') OVER (ORDER BY id) "
                    + "FROM wf_audit_fix_ll WHERE id = 3");
            assertQueryEquals(7, "SELECT LEAD(v, 1, '7') OVER (ORDER BY id) "
                    + "FROM wf_audit_fix_ll WHERE id = 1");
            // Incompatible default conversion and incompatible typed defaults are rejected.
            assertSqlFails("SELECT LEAD(v, 1, 'bad') OVER (ORDER BY id) FROM wf_audit_fix_ll",
                    ErrorCode.DATA_CONVERSION_ERROR_1);
            assertSqlFails("SELECT LEAD(s, 1, 42) OVER (ORDER BY id) FROM wf_audit_fix_ll");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS wf_audit_fix_ll");
        }
    }
}
