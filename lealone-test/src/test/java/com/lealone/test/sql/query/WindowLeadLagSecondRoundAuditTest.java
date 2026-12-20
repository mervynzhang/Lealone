/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.query;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;

import org.junit.Test;

import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Second-round window function audit regressions: BOOLEAN must not be coerced as a numeric
 * LEAD/LAG common type, and DECIMAL defaults/values must be converted with result scale/precision.
 */
public class WindowLeadLagSecondRoundAuditTest extends SqlAssertTestBase {

    @Test
    public void booleanIsNotNumericCoercionForLeadLagDefault() {
        executeUpdate("DROP TABLE IF EXISTS wf_sr_bool");
        executeUpdate("CREATE TABLE wf_sr_bool(id int primary key, b boolean)");
        executeUpdate("INSERT INTO wf_sr_bool VALUES(1, true), (2, false)");
        try {
            assertSqlFails("SELECT LEAD(b, 1, 1) OVER (ORDER BY id) FROM wf_sr_bool");
            assertSqlFails("SELECT LAG(b, 1, 0) OVER (ORDER BY id) FROM wf_sr_bool");
            // Same-type boolean default remains valid.
            assertQueryFalse("SELECT x FROM (SELECT id, LEAD(b, 1, true) OVER (ORDER BY id) x "
                    + "FROM wf_sr_bool) WHERE id = 1");
            assertQueryTrue("SELECT x FROM (SELECT id, LAG(b, 1, true) OVER (ORDER BY id) x "
                    + "FROM wf_sr_bool) WHERE id = 1");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS wf_sr_bool");
        }
    }

    @Test
    public void decimalScalePrecisionAndConversionForLeadLag() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS wf_sr_dec");
        executeUpdate("CREATE TABLE wf_sr_dec(id int primary key, v decimal(5,2))");
        executeUpdate("INSERT INTO wf_sr_dec VALUES(1, 10.00), (2, 20.50), (3, 30.25)");
        String sql = "SELECT LEAD(v, 1, 1.5) OVER (ORDER BY id) FROM wf_sr_dec ORDER BY id";
        try (ResultSet rs = stmt.executeQuery(sql)) {
            ResultSetMetaData m = rs.getMetaData();
            assertEquals("result scale", 2, m.getScale(1));
            assertEquals("result precision", 5, m.getPrecision(1));
            assertTrue(rs.next());
            BigDecimal first = rs.getBigDecimal(1);
            assertEquals(0, new BigDecimal("20.50").compareTo(first));
            assertEquals("value scale", 2, first.scale());
            assertTrue(rs.next());
            assertEquals(0, new BigDecimal("30.25").compareTo(rs.getBigDecimal(1)));
            assertEquals(2, rs.getBigDecimal(1).scale());
            assertTrue(rs.next());
            BigDecimal fallback = rs.getBigDecimal(1);
            assertEquals(0, new BigDecimal("1.50").compareTo(fallback));
            assertEquals("fallback scale", 2, fallback.scale());
            assertFalse(rs.next());
        }
        // Integer default and untyped string literal default are also converted to DECIMAL(5,2).
        try (ResultSet rs = stmt.executeQuery(
                "SELECT LAG(v, 1, 7) OVER (ORDER BY id) FROM wf_sr_dec WHERE id = 1")) {
            assertTrue(rs.next());
            BigDecimal v = rs.getBigDecimal(1);
            assertEquals(0, new BigDecimal("7.00").compareTo(v));
            assertEquals(2, v.scale());
        }
        try (ResultSet rs = stmt.executeQuery(
                "SELECT LEAD(v, 1, '1.5') OVER (ORDER BY id) FROM wf_sr_dec WHERE id = 3")) {
            assertTrue(rs.next());
            BigDecimal v = rs.getBigDecimal(1);
            assertEquals(0, new BigDecimal("1.50").compareTo(v));
            assertEquals(2, v.scale());
        } finally {
            executeUpdate("DROP TABLE IF EXISTS wf_sr_dec");
        }
    }
}
