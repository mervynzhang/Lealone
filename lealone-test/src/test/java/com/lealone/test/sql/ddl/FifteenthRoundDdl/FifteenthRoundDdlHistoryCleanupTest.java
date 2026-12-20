/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.FifteenthRoundDdl;

import org.junit.Test;

import com.lealone.db.Database;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-15 DDL Critical regression: every table removal path must delete its
 * TABLE_ALTER_HISTORY rows (including negative deferred evidence rows) before
 * the table id can be reused. DROP SCHEMA previously left the history behind,
 * so a new table reusing the same id failed its ALTER history insert silently
 * and read wrong columns after restart.
 */
public class FifteenthRoundDdlHistoryCleanupTest extends TenthRoundDdlTestSupport {

    private Table tableInSchema(String schemaName, String tableName) {
        ServerSession session = serverSession();
        Database db = session.getDatabase();
        Schema schema = db.getSchema(session, schemaName);
        return schema.getTableOrView(session, tableName);
    }

    private int historyRows(int id) {
        return count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY WHERE ID="
                + id);
    }

    @Test
    public void dropSchemaCleansAlterHistoryAndIdReuseWorks() throws Exception {
        executeUpdate("DROP SCHEMA IF EXISTS R15HC");
        try {
            executeUpdate("CREATE SCHEMA R15HC");
            executeUpdate("CREATE TABLE R15HC.T(ID INT PRIMARY KEY, A INT)");
            executeUpdate("INSERT INTO R15HC.T VALUES(1,10)");
            executeUpdate("ALTER TABLE R15HC.T ADD COLUMN B INT DEFAULT 7");
            executeUpdate("ALTER TABLE R15HC.T DROP COLUMN A");
            executeUpdate("INSERT INTO R15HC.T(ID,B) VALUES(2,20)");
            Table oldTable = tableInSchema("R15HC", "T");
            int oldId = oldTable.getId();
            assertTrue("expected positive table id", oldId > 0);
            assertTrue("expected alter history rows before DROP SCHEMA", historyRows(oldId) >= 2);

            executeUpdate("DROP SCHEMA R15HC");
            assertEquals("DROP SCHEMA must remove all alter history rows for the table",
                    0, historyRows(oldId));

            executeUpdate("CREATE SCHEMA R15HC");
            executeUpdate("CREATE TABLE R15HC.T2(ID INT PRIMARY KEY, A INT)");
            Table newTable = tableInSchema("R15HC", "T2");
            int newId = newTable.getId();
            // Lowest free object id is reused in this database.
            assertEquals("new table should reuse the freed id", oldId, newId);
            executeUpdate("ALTER TABLE R15HC.T2 ADD COLUMN B INT DEFAULT 7");
            executeUpdate("ALTER TABLE R15HC.T2 DROP COLUMN A");
            executeUpdate("INSERT INTO R15HC.T2(ID,B) VALUES(1,10)");
            assertEquals("1:10",
                    String.valueOf(queryObject("SELECT ID || ':' || B FROM R15HC.T2 WHERE ID=1")));
            assertTrue(historyRows(oldId) >= 2);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP SCHEMA IF EXISTS R15HC");
        }
    }

    @Test
    public void dropTableCleansAlterHistoryAndReusedIdAlterSucceeds() throws Exception {
        final String t1 = "R15HC_DROP_T1";
        final String t2 = "R15HC_DROP_T2";
        final String t3 = "R15HC_DROP_T3";
        executeUpdate("DROP TABLE IF EXISTS " + t2);
        executeUpdate("DROP TABLE IF EXISTS " + t1);
        executeUpdate("DROP TABLE IF EXISTS " + t3);
        try {
            executeUpdate("CREATE TABLE " + t1 + "(id int primary key, a int)");
            executeUpdate("INSERT INTO " + t1 + " VALUES(1,10),(2,20)");
            // Generate a durable negative deferred row by skipping row 2 while
            // another transaction holds its lock.
            try (java.sql.Connection c1 = getConnection();
                    java.sql.Statement s1 = c1.createStatement()) {
                c1.setAutoCommit(false);
                s1.executeUpdate("UPDATE " + t1 + " SET a=2222 WHERE id=2");
                executeUpdate("ALTER TABLE " + t1 + " ADD COLUMN b int DEFAULT 7");
                c1.commit();
                c1.setAutoCommit(true);
            }
            executeUpdate("ALTER TABLE " + t1 + " DROP COLUMN a");
            int oldId = table(t1).getId();
            assertTrue(historyRows(oldId) >= 2);
            assertTrue("expected a negative deferred evidence row", count(
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY WHERE ID="
                            + oldId + " AND VERSION < 0") >= 1);
            executeUpdate("DROP TABLE " + t1);
            assertEquals("DROP TABLE must remove alter history rows", 0, historyRows(oldId));

            executeUpdate("CREATE TABLE " + t2 + "(id int primary key, a int)");
            int newId = table(t2).getId();
            assertEquals("new table should reuse freed id", oldId, newId);
            executeUpdate("ALTER TABLE " + t2 + " ADD COLUMN b int DEFAULT 7");
            executeUpdate("ALTER TABLE " + t2 + " DROP COLUMN a");
            executeUpdate("INSERT INTO " + t2 + " VALUES(1,10)");
            assertEquals("1:10",
                    String.valueOf(queryObject("SELECT id || ':' || b FROM " + t2 + " WHERE id=1")));

            // Schema/Database orphan-cleanup path without a caller session:
            // Schema.remove(null, table, null) runs removeChildrenAndResources(null, null).
            executeUpdate("CREATE TABLE " + t3 + "(id int primary key, a int)");
            executeUpdate("INSERT INTO " + t3 + " VALUES(1,10)");
            executeUpdate("ALTER TABLE " + t3 + " ADD COLUMN b int DEFAULT 7");
            executeUpdate("ALTER TABLE " + t3 + " DROP COLUMN a");
            Table orphan = table(t3);
            int orphanId = orphan.getId();
            assertTrue(historyRows(orphanId) >= 2);
            orphan.getSchema().remove(null, orphan, null);
            assertEquals("orphan cleanup without session must remove alter history",
                    0, historyRows(orphanId));
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t2);
            executeUpdate("DROP TABLE IF EXISTS " + t1);
            try {
                executeUpdate("DROP TABLE IF EXISTS " + t3);
            } catch (Throwable ignore) {
            }
        }
    }
    @Test
    public void concurrentDropSchemaAlterCommitCleansHistoryAndReuseWorks() throws Exception {
        final String schema = "R15HC_CS";
        final String t1 = "R15HC_CS_T1";
        final String t2 = "R15HC_CS_T2";
        final String t3 = "R15HC_CS_T3";
        executeUpdate("DROP SCHEMA IF EXISTS " + schema);
        try {
            executeUpdate("CREATE SCHEMA " + schema);
            executeUpdate("CREATE TABLE " + schema + "." + t1 + "(id int primary key)");
            executeUpdate("CREATE TABLE " + schema + "." + t2 + "(id int primary key)");
            Table table1 = tableInSchema(schema, t1);
            Table table2 = tableInSchema(schema, t2);
            int id1 = table1.getId();
            int id2 = table2.getId();
            try (java.sql.Connection alterConn = getConnection();
                    java.sql.Connection dropConn = getConnection();
                    java.sql.Statement as = alterConn.createStatement();
                    java.sql.Statement ds = dropConn.createStatement()) {
                alterConn.setAutoCommit(false);
                as.executeUpdate("ALTER TABLE " + schema + "." + t1 + " ADD COLUMN c INT");
                ds.executeUpdate("DROP SCHEMA " + schema);
                try {
                    alterConn.commit();
                } catch (Throwable expected) {
                    alterConn.rollback();
                }
                alterConn.setAutoCommit(true);
                dropConn.setAutoCommit(true);
            }
            assertTrue(table1.isInvalid());
            assertTrue("other table in dropped schema must be invalidated", table2.isInvalid());
            long deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline
                    && (historyRows(id1) > 0 || historyRows(id2) > 0)) {
                Thread.sleep(20);
            }
            assertEquals("deferred history cleanup for t1 must complete", 0, historyRows(id1));
            assertEquals("deferred history cleanup for t2 must complete", 0, historyRows(id2));

            // Reusing the schema / table id must not inherit old history rows.
            executeUpdate("CREATE SCHEMA " + schema);
            executeUpdate("CREATE TABLE " + schema + "." + t3 + "(id int primary key, a int)");
            executeUpdate("ALTER TABLE " + schema + "." + t3 + " ADD COLUMN b int DEFAULT 7");
            executeUpdate("ALTER TABLE " + schema + "." + t3 + " DROP COLUMN a");
            executeUpdate("INSERT INTO " + schema + "." + t3 + " VALUES(1,10)");
            assertEquals("1:10", String.valueOf(
                    queryObject("SELECT id || ':' || b FROM " + schema + "." + t3 + " WHERE id=1")));
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            try {
                executeUpdate("DROP SCHEMA IF EXISTS " + schema);
            } catch (Throwable ignore) {
            }
        }
    }
}
