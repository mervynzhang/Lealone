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
 * Subprocess probe for {@link FifteenthRoundTdoViewRestartTest}.
 */
public final class FifteenthRoundTdoViewRestartProbe {

    private FifteenthRoundTdoViewRestartProbe() {
    }

    private static String queryString(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            return r.next() ? r.getString(1) : null;
        }
    }

    public static void main(String[] args) throws Exception {
        String base = "jdbc:lealone:embed:" + args[0];
        Class.forName("com.lealone.client.jdbc.JdbcDriver");
        String viewValue;
        String dependentValue;
        String viewSql;
        try (Connection c = DriverManager.getConnection(base + ";user=root;password=");
                Statement s = c.createStatement()) {
            viewValue = queryString(s, "SELECT x FROM R15VR_V");
            dependentValue = queryString(s, "SELECT x FROM R15VR_DV");
            viewSql = queryString(s,
                    "SELECT SQL FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'CREATE %VIEW %R15VR_V%'");
        }
        boolean viewOk = "1".equals(viewValue);
        boolean dependentOk = "1".equals(dependentValue);
        boolean sqlOk = viewSql != null && !viewSql.contains("100");
        System.out.println("VIEW_RESTART_RESULT viewValue=" + viewValue + " dependentValue="
                + dependentValue + " viewOk=" + viewOk + " dependentOk=" + dependentOk
                + " sqlOk=" + sqlOk + " viewSql=" + viewSql);
    }
}
