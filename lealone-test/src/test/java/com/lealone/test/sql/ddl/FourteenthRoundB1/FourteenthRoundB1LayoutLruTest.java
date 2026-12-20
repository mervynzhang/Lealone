/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.FourteenthRoundB1;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

import org.junit.Test;

import com.lealone.db.row.Row;
import com.lealone.db.table.Table;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-14 Phase B1 Critical regression for large tables: the bounded in-memory
 * row layout evidence map (16384 entries) evicts entries for skipped rows, so
 * the exact physical layout version of a row skipped by lazy ADD COLUMN must
 * be persisted durably. After evidence loss, an equal-length DROP COLUMN must
 * still map the old row to the new layout instead of reading stale column
 * values.
 */
public class FourteenthRoundB1LayoutLruTest extends TenthRoundDdlTestSupport {

    @Test
    public void lruEvictionKeepsSkippedRowLayoutEvidence() throws Exception {
        final String t = "R14B1_LRU_ADD_DROP";
        final int rows = 17000;
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int)");
            for (int base = 0; base < rows; base += 2000) {
                int end = Math.min(rows, base + 2000);
                StringBuilder sb = new StringBuilder("INSERT INTO " + t + " VALUES");
                for (int i = base; i < end; i++) {
                    if (i > base) {
                        sb.append(',');
                    }
                    sb.append('(').append(i + 1).append(',').append(i + 1).append(')');
                }
                executeUpdate(sb.toString());
            }
            try (Connection c1 = getConnection(); Statement s1 = c1.createStatement()) {
                c1.setAutoCommit(false);
                s1.executeUpdate("UPDATE " + t + " SET a=2222 WHERE id=2");
                executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
                c1.commit();
                c1.setAutoCommit(true);
            }
            Table table = table(t);
            assertTrue("bounded in-memory row evidence map must stay bounded",
                    metaMap(table).size() <= 16384);
            // The skipped row's physical version must be persisted in the alter
            // history table (negative deferred version slot).
            assertTrue("skipped row layout evidence must be durable",
                    count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY "
                            + "WHERE VERSION < 0") >= 1);
            List<Row> physicalRows = rowsWithoutAlter(table);
            resetLayoutEvidence(table, physicalRows);
            table.setModified();

            executeUpdate("ALTER TABLE " + t + " DROP COLUMN a");
            assertEquals("2:7", String.valueOf(queryObject(
                    "SELECT id || ':' || x FROM " + t + " WHERE id=2")));
            assertEquals(rows, count("SELECT COUNT(*) FROM " + t));
            assertEquals(rows, count("SELECT COUNT(*) FROM " + t + " WHERE x=7"));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE id=2 AND x=7"));
            assertEquals("updated durable evidence must replace the old slot",
                    1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY "
                            + "WHERE VERSION < 0"));
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
