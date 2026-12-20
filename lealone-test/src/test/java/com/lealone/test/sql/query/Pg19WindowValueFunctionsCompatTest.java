/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.query;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.session.ServerSession;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueInt;
import com.lealone.db.value.ValueNull;
import com.lealone.sql.expression.Expression;
import com.lealone.sql.expression.WindowFunction;
import com.lealone.sql.query.Select;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * PostgreSQL 19 window value functions: LEAD/LAG/FIRST_VALUE/LAST_VALUE/NTH_VALUE,
 * NULL treatment, default frame semantics, hidden columns and resumable computation.
 */
public class Pg19WindowValueFunctionsCompatTest extends SqlAssertTestBase {

    private void initLeadLagTable() {
        executeUpdate("DROP TABLE IF EXISTS pg19_wf_ll");
        executeUpdate("CREATE TABLE pg19_wf_ll(id int primary key, k int, v int)");
        executeUpdate("INSERT INTO pg19_wf_ll VALUES(1, 1, 10)");
        executeUpdate("INSERT INTO pg19_wf_ll VALUES(2, 1, NULL)");
        executeUpdate("INSERT INTO pg19_wf_ll VALUES(3, 1, 30)");
        executeUpdate("INSERT INTO pg19_wf_ll VALUES(4, 2, NULL)");
        executeUpdate("INSERT INTO pg19_wf_ll VALUES(5, 2, 50)");
        executeUpdate("INSERT INTO pg19_wf_ll VALUES(6, 2, 60)");
    }

    private List<Object[]> rows(String sql) {
        List<Object[]> list = new ArrayList<>();
        try (ResultSet r = stmt.executeQuery(sql)) {
            int count = r.getMetaData().getColumnCount();
            while (r.next()) {
                Object[] row = new Object[count];
                for (int i = 0; i < count; i++) {
                    row[i] = r.getObject(i + 1);
                    if (r.wasNull()) {
                        row[i] = null;
                    }
                }
                list.add(row);
            }
        } catch (SQLException e) {
            throw DbException.convert(e);
        }
        return list;
    }

    private List<Object> column(String sql) {
        List<Object> list = new ArrayList<>();
        for (Object[] row : rows(sql)) {
            list.add(row[0]);
        }
        return list;
    }

    private void assertColumnEquals(List<Object> expected, String sql) {
        List<Object> actual = column(sql);
        if (expected.size() != actual.size()) {
            fail("row count mismatch for " + sql + ": expected " + expected + " got " + actual);
        }
        for (int i = 0; i < expected.size(); i++) {
            assertValueEquals(sql + " row " + i, expected.get(i), actual.get(i));
        }
    }

    @Test
    public void leadLagDefaultOffsetDefaultAndPartitions() {
        initLeadLagTable();
        assertColumnEquals(Arrays.asList(null, 30, null, 50, 60, null),
                "SELECT LEAD(v) OVER (PARTITION BY k ORDER BY id) FROM pg19_wf_ll ORDER BY id");
        assertColumnEquals(Arrays.asList(null, 10, null, null, null, 50),
                "SELECT LAG(v) OVER (PARTITION BY k ORDER BY id) FROM pg19_wf_ll ORDER BY id");
        assertColumnEquals(Arrays.asList(30, -1, -1, 60, -1, -1),
                "SELECT LEAD(v, 2, -1) OVER (PARTITION BY k ORDER BY id) FROM pg19_wf_ll ORDER BY id");
        assertColumnEquals(Arrays.asList(-1, -1, 10, -1, -1, null),
                "SELECT LAG(v, 2, -1) OVER (PARTITION BY k ORDER BY id) FROM pg19_wf_ll ORDER BY id");
        // PostgreSQL: a NULL offset returns NULL even when a default is provided.
        assertColumnEquals(Arrays.asList(null, null, null, null, null, null),
                "SELECT LEAD(v, NULL, -1) OVER (PARTITION BY k ORDER BY id) FROM pg19_wf_ll ORDER BY id");
        // Negative offset reverses direction.
        assertColumnEquals(Arrays.asList(-1, 10, null, -1, null, 50),
                "SELECT LEAD(v, -1, -1) OVER (PARTITION BY k ORDER BY id) FROM pg19_wf_ll ORDER BY id");
    }

    @Test
    public void leadLagIgnoreAndRespectNulls() {
        initLeadLagTable();
        assertColumnEquals(Arrays.asList(30, 30, null, 50, 60, null),
                "SELECT LEAD(v) IGNORE NULLS OVER (PARTITION BY k ORDER BY id) FROM pg19_wf_ll ORDER BY id");
        assertColumnEquals(Arrays.asList(null, 10, 10, null, null, 50),
                "SELECT LAG(v) IGNORE NULLS OVER (PARTITION BY k ORDER BY id) FROM pg19_wf_ll ORDER BY id");
        assertColumnEquals(Arrays.asList(-1, -1, -1, 60, -1, -1),
                "SELECT LEAD(v, 2, -1) IGNORE NULLS OVER (PARTITION BY k ORDER BY id) FROM pg19_wf_ll ORDER BY id");
        // Explicit RESPECT NULLS is the default behavior.
        assertColumnEquals(Arrays.asList(null, 30, null, 50, 60, null),
                "SELECT LEAD(v) RESPECT NULLS OVER (PARTITION BY k ORDER BY id) FROM pg19_wf_ll ORDER BY id");
        // Standard placement of null treatment inside the argument list is also accepted.
        assertQueryEquals(30, "SELECT LEAD(v IGNORE NULLS) OVER (PARTITION BY k ORDER BY id) "
                + "FROM pg19_wf_ll WHERE k = 1 ORDER BY id LIMIT 1");
    }

    @Test
    public void firstLastNthDefaultFrameAndNullTreatment() {
        executeUpdate("DROP TABLE IF EXISTS pg19_wf_frame");
        executeUpdate("CREATE TABLE pg19_wf_frame(id int primary key, k int, v int)");
        executeUpdate("INSERT INTO pg19_wf_frame VALUES(1, 1, 10)");
        executeUpdate("INSERT INTO pg19_wf_frame VALUES(2, 1, 20)");
        executeUpdate("INSERT INTO pg19_wf_frame VALUES(3, 1, 20)");
        executeUpdate("INSERT INTO pg19_wf_frame VALUES(4, 1, 30)");
        try {
            assertColumnEquals(Arrays.asList(10, 10, 10, 10),
                    "SELECT FIRST_VALUE(v) OVER (PARTITION BY k ORDER BY v) FROM pg19_wf_frame ORDER BY id");
            // Default frame ends at the last peer of the current row.
            assertColumnEquals(Arrays.asList(10, 20, 20, 30),
                    "SELECT LAST_VALUE(v) OVER (PARTITION BY k ORDER BY v) FROM pg19_wf_frame ORDER BY id");
            assertColumnEquals(Arrays.asList(null, 20, 20, 20),
                    "SELECT NTH_VALUE(v, 2) OVER (PARTITION BY k ORDER BY v) FROM pg19_wf_frame ORDER BY id");
            assertColumnEquals(Arrays.asList(null, null, null, 30),
                    "SELECT NTH_VALUE(v, 4) OVER (PARTITION BY k ORDER BY v) FROM pg19_wf_frame ORDER BY id");
            // Without ORDER BY the frame is the whole partition.
            assertColumnEquals(Arrays.asList(30, 30, 30, 30),
                    "SELECT LAST_VALUE(v) OVER (PARTITION BY k) FROM pg19_wf_frame ORDER BY id");
            assertColumnEquals(Arrays.asList(20, 20, 20, 20),
                    "SELECT NTH_VALUE(v, 2) OVER (PARTITION BY k) FROM pg19_wf_frame ORDER BY id");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS pg19_wf_frame");
        }

        executeUpdate("DROP TABLE IF EXISTS pg19_wf_nulls");
        executeUpdate("CREATE TABLE pg19_wf_nulls(id int primary key, v int)");
        executeUpdate("INSERT INTO pg19_wf_nulls VALUES(1, NULL)");
        executeUpdate("INSERT INTO pg19_wf_nulls VALUES(2, 10)");
        executeUpdate("INSERT INTO pg19_wf_nulls VALUES(3, NULL)");
        executeUpdate("INSERT INTO pg19_wf_nulls VALUES(4, 20)");
        try {
            assertColumnEquals(Arrays.asList(null, 10, 10, 10),
                    "SELECT FIRST_VALUE(v) IGNORE NULLS OVER (ORDER BY id) FROM pg19_wf_nulls ORDER BY id");
            assertColumnEquals(Arrays.asList(null, 10, 10, 20),
                    "SELECT LAST_VALUE(v) IGNORE NULLS OVER (ORDER BY id) FROM pg19_wf_nulls ORDER BY id");
            assertColumnEquals(Arrays.asList(null, null, null, 20),
                    "SELECT NTH_VALUE(v, 2) IGNORE NULLS OVER (ORDER BY id) FROM pg19_wf_nulls ORDER BY id");
            assertQueryNull("SELECT NTH_VALUE(v, NULL) OVER () FROM pg19_wf_nulls LIMIT 1");
            assertSqlFails("SELECT NTH_VALUE(v, 0) OVER () FROM pg19_wf_nulls",
                    ErrorCode.INVALID_VALUE_2);
            assertSqlFails("SELECT NTH_VALUE(v, -1) OVER () FROM pg19_wf_nulls",
                    ErrorCode.INVALID_VALUE_2);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS pg19_wf_nulls");
        }
    }

    @Test
    public void unsupportedFramesRejectedAndSQLPrinted() {
        initLeadLagTable();
        try {
            String sql = "SELECT LEAD(v) OVER (ORDER BY id ROWS BETWEEN UNBOUNDED PRECEDING "
                    + "AND CURRENT ROW) FROM pg19_wf_ll";
            SQLException e = assertSqlFails(sql);
            assertTrue(e.getMessage(), e.getMessage().toUpperCase().contains("NOT SUPPORTED"));
            String explain = explain("SELECT LEAD(v, 2, 0) IGNORE NULLS "
                    + "OVER (PARTITION BY k ORDER BY id) FROM pg19_wf_ll");
            assertTrue(explain, explain.contains("LEAD(V, 2, 0) IGNORE NULLS OVER "
                    + "(PARTITION BY K ORDER BY ID)"));
            explain = explain("SELECT NTH_VALUE(v, 2) RESPECT NULLS "
                    + "OVER (PARTITION BY k ORDER BY id) FROM pg19_wf_ll");
            assertTrue(explain, explain.contains("NTH_VALUE(V, 2) OVER "
                    + "(PARTITION BY K ORDER BY ID)"));
        } finally {
            executeUpdate("DROP TABLE IF EXISTS pg19_wf_ll");
        }
    }

    @Test
    public void valueFunctionsUseHiddenColumnsAndResumableComputation() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS pg19_wf_resume");
        executeUpdate("CREATE TABLE pg19_wf_resume(id int primary key, v int)");
        executeUpdate("INSERT INTO pg19_wf_resume VALUES(1, NULL)");
        executeUpdate("INSERT INTO pg19_wf_resume VALUES(2, 10)");
        executeUpdate("INSERT INTO pg19_wf_resume VALUES(3, NULL)");
        executeUpdate("INSERT INTO pg19_wf_resume VALUES(4, 20)");
        try {
            ServerSession session = (ServerSession) ((JdbcConnection) conn).getSession();
            String sql = "SELECT id, LEAD(v, 2, -1) IGNORE NULLS OVER (ORDER BY id) "
                    + "FROM pg19_wf_resume";
            Select select = (Select) session.prepareStatement(sql);
            // hidden columns: V, offset 2, default -1 (ID is reused as the visible/order column)
            assertTrue(select.getExpressions().size() >= 5);
            ArrayList<Value[]> rows = new ArrayList<>();
            int[][] data = { { 1, -1 }, { 2, 10 }, { 3, -1 }, { 4, 20 } };
            for (int[] d : data) {
                Value[] row = new Value[select.getExpressions().size()];
                for (int i = 0; i < row.length; i++) {
                    Expression e = select.getExpressions().get(i);
                    String s = e.getSQL();
                    if ("ID".equals(s)) {
                        row[i] = ValueInt.get(d[0]);
                    } else if ("V".equals(s)) {
                        row[i] = d[1] < 0 ? ValueNull.INSTANCE : ValueInt.get(d[1]);
                    } else if ("2".equals(s)) {
                        row[i] = ValueInt.get(2);
                    } else if ("-1".equals(s)) {
                        row[i] = ValueInt.get(-1);
                    } else {
                        row[i] = ValueNull.INSTANCE;
                    }
                }
                rows.add(row);
            }
            final int[] yields = { 0 };
            WindowFunction.YieldController yielding = rowNumber -> {
                yields[0]++;
                return yields[0] % 3 == 0;
            };
            WindowFunction.WindowComputation computation = select.createWindowComputation(rows,
                    yielding);
            int steps = 0;
            while (!computation.step()) {
                steps++;
                assertTrue("window computation did not make progress", steps < 10000);
            }
            assertTrue("expected resumable steps, got " + steps, steps > 1);
            assertTrue("yieldIfNeeded was not called", yields[0] >= 4);
            // rows: (1,null),(2,10),(3,null),(4,20)
            // LEAD(v,2,-1) IGNORE NULLS: id1 -> 20, others -> -1
            assertEquals(20, rows.get(0)[1].getInt());
            assertEquals(-1, rows.get(1)[1].getInt());
            assertEquals(-1, rows.get(2)[1].getInt());
            assertEquals(-1, rows.get(3)[1].getInt());
        } finally {
            executeUpdate("DROP TABLE IF EXISTS pg19_wf_resume");
        }
    }
}
