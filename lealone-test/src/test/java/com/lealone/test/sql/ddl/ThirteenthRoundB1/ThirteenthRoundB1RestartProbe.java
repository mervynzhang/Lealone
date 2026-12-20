/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.ThirteenthRoundB1;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Subprocess probe for {@link ThirteenthRoundB1RestartTest}. Must not extend
 * TestBase so it does not override -Dlealone.base.dir or clean test data.
 */
public final class ThirteenthRoundB1RestartProbe {

    private ThirteenthRoundB1RestartProbe() {
    }

    private static long queryLong(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getLong(1);
        }
    }

    public static void main(String[] args) throws Exception {
        String url = "jdbc:lealone:embed:" + args[0] + ";user=root;password=";
        Class.forName("com.lealone.client.jdbc.JdbcDriver");
        try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
            long addTotal = queryLong(s, "SELECT COUNT(*) FROM t_add");
            long addX7 = queryLong(s, "SELECT COUNT(*) FROM t_add WHERE x=7");
            String addId2;
            try (ResultSet r = s.executeQuery(
                    "SELECT a, x FROM t_add WHERE id=2")) {
                r.next();
                addId2 = r.getInt(1) + ":" + r.getInt(2);
            }
            String ctId1;
            String ctId2;
            try (ResultSet r = s.executeQuery("SELECT v FROM t_ct WHERE id=1")) {
                r.next();
                Object o = r.getObject(1);
                ctId1 = o + ":" + o.getClass().getSimpleName();
            }
            try (ResultSet r = s.executeQuery("SELECT v FROM t_ct WHERE id=2")) {
                r.next();
                Object o = r.getObject(1);
                ctId2 = o + ":" + o.getClass().getSimpleName();
            }
            long ctV999 = queryLong(s, "SELECT COUNT(*) FROM t_ct WHERE v=999");
            s.executeUpdate("INSERT INTO t_add VALUES(201,201,9)");
            long afterInsert = queryLong(s, "SELECT COUNT(*) FROM t_add");
            System.out.println("RESTART_RESULT addTotal=" + addTotal + " addX7=" + addX7
                    + " addId2=" + addId2 + " ctId1=" + ctId1 + " ctId2=" + ctId2
                    + " ctV999=" + ctV999 + " afterInsert=" + afterInsert);
        }
    }
}
