/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.FifteenthRoundDdl;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.Database;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;

/**
 * Subprocess probe for {@link FifteenthRoundDdlHistoryRestartTest}. Must not
 * extend TestBase so it does not override -Dlealone.base.dir or clean test
 * data.
 */
public final class FifteenthRoundDdlHistoryRestartProbe {

    private FifteenthRoundDdlHistoryRestartProbe() {
    }

    private static int queryInt(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getInt(1);
        }
    }

    private static int tableId(Connection c, String schemaName, String tableName) throws Exception {
        ServerSession session = (ServerSession) ((JdbcConnection) c).getSession();
        Database db = session.getDatabase();
        Schema schema = db.getSchema(session, schemaName);
        Table table = schema.getTableOrView(session, tableName);
        return table == null ? -1 : table.getId();
    }

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        String url = "jdbc:lealone:embed:" + args[1] + ";user=root;password=";
        Class.forName("com.lealone.client.jdbc.JdbcDriver");
        if ("phase1".equals(mode)) {
            try (Connection c = DriverManager.getConnection(url);
                    Statement s = c.createStatement()) {
                s.executeUpdate("CREATE SCHEMA R15HR");
                s.executeUpdate("CREATE TABLE R15HR.T(ID INT PRIMARY KEY, A INT)");
                s.executeUpdate("INSERT INTO R15HR.T VALUES(1,10)");
                s.executeUpdate("ALTER TABLE R15HR.T ADD COLUMN B INT DEFAULT 7");
                s.executeUpdate("ALTER TABLE R15HR.T DROP COLUMN A");
                s.executeUpdate("INSERT INTO R15HR.T(ID,B) VALUES(2,20)");
                int oldId = tableId(c, "R15HR", "T");
                int oldRows = queryInt(s, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY "
                        + "WHERE ID=" + oldId);
                s.executeUpdate("DROP SCHEMA R15HR");
                int rowsAfterDrop = queryInt(s,
                        "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY WHERE ID="
                                + oldId);
                s.executeUpdate("CREATE SCHEMA R15HR");
                s.executeUpdate("CREATE TABLE R15HR.T2(ID INT PRIMARY KEY, A INT)");
                int newId = tableId(c, "R15HR", "T2");
                s.executeUpdate("ALTER TABLE R15HR.T2 ADD COLUMN B INT DEFAULT 7");
                s.executeUpdate("ALTER TABLE R15HR.T2 DROP COLUMN A");
                s.executeUpdate("INSERT INTO R15HR.T2(ID,B) VALUES(1,10)");
                int newRows = queryInt(s, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY "
                        + "WHERE ID=" + newId);
                System.out.println("PHASE1_RESULT oldId=" + oldId + " oldRows=" + oldRows
                        + " rowsAfterDrop=" + rowsAfterDrop + " newId=" + newId
                        + " newRows=" + newRows);
            }
            return;
        }
        try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
            int value = queryInt(s, "SELECT ID * 10 + B FROM R15HR.T2 WHERE ID=1");
            int total = queryInt(s, "SELECT COUNT(*) FROM R15HR.T2");
            int histRows = queryInt(s,
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY WHERE VERSION > 0");
            System.out.println("PHASE2_RESULT value=" + value + " total=" + total + " histRows="
                    + histRows);
        }
    }
}
