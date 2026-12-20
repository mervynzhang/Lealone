/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Subprocess probe for {@link FourteenthRoundTdoInPlaceRestartTest}. Must not
 * extend TestBase so it does not override -Dlealone.base.dir or clean data.
 */
public final class FourteenthRoundTdoInPlaceRestartProbe {

    private FourteenthRoundTdoInPlaceRestartProbe() {
    }

    private static String queryString(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            return r.next() ? r.getString(1) : null;
        }
    }

    private static boolean canConnect(String url) {
        try (Connection c = DriverManager.getConnection(url)) {
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static void main(String[] args) throws Exception {
        String base = "jdbc:lealone:embed:" + args[0];
        Class.forName("com.lealone.client.jdbc.JdbcDriver");
        String tableSql;
        String columnSql;
        String tableRemark;
        String columnRemark;
        try (Connection c = DriverManager.getConnection(base + ";user=root;password=");
                Statement s = c.createStatement()) {
            tableSql = queryString(s,
                    "SELECT SQL FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'CREATE CACHED TABLE%R14RESTART_T%'");
            columnSql = queryString(s,
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME='R14RESTART_T' AND COLUMN_NAME='C' AND REMARKS='oldc'");
            tableRemark = queryString(s,
                    "SELECT REMARKS FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME='R14RESTART_T'");
            columnRemark = queryString(s,
                    "SELECT REMARKS FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME='R14RESTART_T' AND COLUMN_NAME='C'");
        }
        boolean tableSqlOk = tableSql != null && tableSql.contains("'old'")
                && tableSql.contains("'oldc'") && !tableSql.contains("'new'")
                && !tableSql.contains("'newc'");
        boolean columnSqlOk = "1".equals(columnSql);
        boolean adminOk = "false".equals(queryStringUserAdmin(base));
        boolean p1Ok = canConnect(base + ";user=R14RESTART_U;password=p1");
        boolean p2Rejected = !canConnect(base + ";user=R14RESTART_U;password=p2");
        System.out.println("RESTART_RESULT tableSqlOk=" + tableSqlOk + " columnSqlOk="
                + columnSqlOk + " tableRemark=" + tableRemark + " columnRemark=" + columnRemark
                + " adminOk=" + adminOk + " p1Ok=" + p1Ok
                + " p2Rejected=" + p2Rejected);
    }

    private static String queryStringUserAdmin(String base) {
        try (Connection c = DriverManager.getConnection(base + ";user=root;password=");
                Statement s = c.createStatement()) {
            return queryString(s,
                    "SELECT ADMIN FROM INFORMATION_SCHEMA.USERS WHERE NAME='R14RESTART_U'");
        } catch (Throwable t) {
            return "error:" + t.getMessage();
        }
    }
}
