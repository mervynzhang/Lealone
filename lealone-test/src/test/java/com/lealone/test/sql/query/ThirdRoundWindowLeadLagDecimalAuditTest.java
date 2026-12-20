package com.lealone.test.sql.query;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;

import org.junit.Test;

import com.lealone.test.sql.SqlAssertTestBase;

public class ThirdRoundWindowLeadLagDecimalAuditTest extends SqlAssertTestBase {

    @Test
    public void leadLagDecimalPrecisionUsesIntegerDigitsPlusScale() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS tr_w");
        executeUpdate("CREATE TABLE tr_w(id int primary key, v decimal(5,2))");
        executeUpdate("INSERT INTO tr_w VALUES(1, 10.00), (2, 20.50), (3, 30.25)");
        try {
            String sql = "SELECT LEAD(v, 1, CAST(12.345 AS DECIMAL(5,3))) OVER (ORDER BY id) "
                    + "FROM tr_w ORDER BY id";
            try (ResultSet rs = stmt.executeQuery(sql)) {
                ResultSetMetaData m = rs.getMetaData();
                // integer digits: max(5-2=3, 5-3=2)=3; scale=max(2,3)=3 => precision 6,
                // displaySize = precision + 2 = 8
                assertEquals("scale", 3, m.getScale(1));
                assertEquals("precision", 6, m.getPrecision(1));
                assertEquals("displaySize", 8, m.getColumnDisplaySize(1));
                assertTrue(rs.next());
                assertEquals(0, new BigDecimal("20.500").compareTo(rs.getBigDecimal(1)));
                assertEquals(3, rs.getBigDecimal(1).scale());
                assertTrue(rs.next());
                assertEquals(0, new BigDecimal("30.250").compareTo(rs.getBigDecimal(1)));
                assertTrue(rs.next());
                assertEquals(0, new BigDecimal("12.345").compareTo(rs.getBigDecimal(1)));
                assertEquals(3, rs.getBigDecimal(1).scale());
                assertFalse(rs.next());
            }
            try (ResultSet rs = stmt.executeQuery(
                    "SELECT LAG(v, 1, 7) OVER (ORDER BY id) FROM tr_w ORDER BY id")) {
                ResultSetMetaData m = rs.getMetaData();
                // integer digits: max(5-2=3, 10-0=10)=10; scale=2 => precision 12, display 14
                assertEquals("scale int default", 2, m.getScale(1));
                assertEquals("precision int default", 12, m.getPrecision(1));
                assertEquals("displaySize int default", 14, m.getColumnDisplaySize(1));
                assertTrue(rs.next());
                BigDecimal fallback = rs.getBigDecimal(1);
                assertEquals(0, new BigDecimal("7.00").compareTo(fallback));
                assertEquals(2, fallback.scale());
            }
        } finally {
            executeUpdate("DROP TABLE IF EXISTS tr_w");
        }
    }
}
