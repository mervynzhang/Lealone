/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import java.util.List;

import org.junit.Test;

import com.lealone.db.row.Row;
import com.lealone.db.table.Table;

/**
 * Tenth-round snapshot/rollback regressions: snapshotRows must infer the
 * current layout after evidence loss, and DDL rollback must restore rows and
 * schema atomically instead of swallowing mapping failures.
 */
public class TenthRoundDdlSnapshotRollbackTest extends TenthRoundDdlTestSupport {

    @Test
    public void evidenceLostDirectDropColumnInfersLayout() throws Exception {
        String t = "T10_EVID_DROP";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int, b int)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,11,22),(2,12,24)");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
            checkpointAndFullGc(t);
            Table table = table(t);
            List<Row> rows = rowsWithoutAlter(table);
            resetLayoutEvidence(table, rows);
            table.setModified();

            // No SELECT between evidence reset and DROP COLUMN.
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN b");
            assertQueryEquals("1:11:7", "SELECT id || ':' || a || ':' || x FROM " + t
                    + " WHERE id=1");
            assertQueryEquals("2:12:7", "SELECT id || ':' || a || ':' || x FROM " + t
                    + " WHERE id=2");
            assertEquals(3, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME='" + t + "'"));
            for (Row row : rowsWithoutAlter(table)) {
                assertEquals("rows must be materialized to [id,a,x]", 3,
                        row.getColumns().length);
            }
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void dropThenMaterializeThenRollbackAfterEvidenceLoss() throws Exception {
        String t = "T10_DROP_RB";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int, b int)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,11,22),(2,12,24)");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
            executeUpdate("UPDATE " + t + " SET x=9 WHERE id=1");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN b");
            checkpointAndFullGc(t);
            Table table = table(t);
            List<Row> rows = rowsWithoutAlter(table);
            resetLayoutEvidence(table, rows);
            table.setModified();

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN x");
            // Trigger row materialization inside the transaction before rollback.
            assertQueryEquals("1:11", "SELECT id || ':' || a FROM " + t + " WHERE id=1");
            assertQueryEquals("2:12", "SELECT id || ':' || a FROM " + t + " WHERE id=2");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");

            // ROLLBACK restores the 3-column [id,a,x] layout and all physical
            // row values (no half-restored 3-column schema + 2-column rows).
            assertEquals(3, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME='" + t + "'"));
            assertQueryEquals("1:11:9", "SELECT id || ':' || a || ':' || x FROM " + t
                    + " WHERE id=1");
            assertQueryEquals("2:12:7", "SELECT id || ':' || a || ':' || x FROM " + t
                    + " WHERE id=2");
            table = table(t);
            for (Row row : rowsWithoutAlter(table)) {
                assertEquals("rollback must restore physical [id,a,x] rows", 3,
                        row.getColumns().length);
            }
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
