/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.FifteenthRoundDdl;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

import org.junit.Test;

import com.lealone.db.row.Row;
import com.lealone.db.table.Table;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-15 DDL High regression: lazy page conversion with a deferred page
 * metaVersion must persist target-version evidence for converted rows (and
 * replace stale older durable evidence) so an equal-length ADD+DROP layout
 * stays unambiguous after in-memory evidence loss/LRU eviction.
 */
public class FifteenthRoundDdlLayoutDeferredTest extends TenthRoundDdlTestSupport {

    @Test
    public void deferredPageTargetRowEvidenceSurvivesMemoryLoss() throws Exception {
        final String t = "R15DDL_DEFER_LAYOUT";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,11),(2,22),(3,33)");
            try (Connection c1 = getConnection(); Statement s1 = c1.createStatement()) {
                c1.setAutoCommit(false);
                s1.executeUpdate("UPDATE " + t + " SET a=2222 WHERE id=2");
                // Row 2 is locked by c1 and skipped: it keeps durable old-layout
                // evidence. Row 1/3 conversion triggers a deferred page layout.
                executeUpdate("ALTER TABLE " + t + " ADD COLUMN c int DEFAULT 7 BEFORE id");
                executeUpdate("ALTER TABLE " + t + " DROP COLUMN a");
                Table table = table(t);
                assertEquals(2, table.getVersion());

                List<Row> physicalRows = rowsWithoutAlter(table);
                resetLayoutEvidence(table, physicalRows);

                assertEquals("1:7",
                        String.valueOf(queryObject("SELECT id || ':' || c FROM " + t
                                + " WHERE id=1")));
                assertEquals("3:7",
                        String.valueOf(queryObject("SELECT id || ':' || c FROM " + t
                                + " WHERE id=3")));

                c1.commit();
                c1.setAutoCommit(true);

                resetLayoutEvidence(table, rowsWithoutAlter(table));
                assertEquals("2:7",
                        String.valueOf(queryObject("SELECT id || ':' || c FROM " + t
                                + " WHERE id=2")));
                assertEquals(3, count("SELECT COUNT(*) FROM " + t + " WHERE c=7"));

                // The skipped row's durable evidence must have been replaced by
                // target version 2, not left at stale version 0.
                assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY "
                        + "WHERE VERSION < 0"));
                assertEquals("durable target evidence must be version 2",
                        1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY "
                                + "WHERE VERSION < 0 AND COLUMNS LIKE '%:2'"));

                // Simulate LRU eviction/restart evidence loss once more.
                resetLayoutEvidence(table, rowsWithoutAlter(table));
                assertEquals("1:7",
                        String.valueOf(queryObject("SELECT id || ':' || c FROM " + t
                                + " WHERE id=1")));
                assertEquals("2:7",
                        String.valueOf(queryObject("SELECT id || ':' || c FROM " + t
                                + " WHERE id=2")));
                assertEquals("3:7",
                        String.valueOf(queryObject("SELECT id || ':' || c FROM " + t
                                + " WHERE id=3")));
                assertEquals(3, count("SELECT COUNT(*) FROM " + t));
            }
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
