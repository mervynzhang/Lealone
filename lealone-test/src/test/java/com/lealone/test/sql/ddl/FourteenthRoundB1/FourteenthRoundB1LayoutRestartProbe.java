/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.FourteenthRoundB1;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Subprocess probe for {@link FourteenthRoundB1LayoutRestartTest}. Must not
 * extend TestBase so it does not override -Dlealone.base.dir or clean test
 * data.
 */
public final class FourteenthRoundB1LayoutRestartProbe {

    private FourteenthRoundB1LayoutRestartProbe() {
    }

    private static long queryLong(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getLong(1);
        }
    }

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        String url = "jdbc:lealone:embed:" + args[1] + ";user=root;password=";
        Class.forName("com.lealone.client.jdbc.JdbcDriver");
        if ("phase1".equals(mode)) {
            try (Connection c = DriverManager.getConnection(url);
                    Statement s = c.createStatement()) {
                StringBuilder hist = new StringBuilder();
                try (ResultSet r = s.executeQuery(
                        "SELECT id, version, alter_type, columns FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY ORDER BY id, version")) {
                    while (r.next()) {
                        hist.append('[').append(r.getInt(1)).append(',').append(r.getInt(2))
                                .append(',').append(r.getInt(3)).append(',')
                                .append(r.getString(4)).append(']');
                    }
                } catch (SQLException ignore) {
                }
                System.out.println("PHASE1_DEBUG hist=" + hist);
                long before = queryLong(s, "SELECT COUNT(*) FROM t_add");
                s.executeUpdate("ALTER TABLE t_add DROP COLUMN a");
                long after = queryLong(s, "SELECT COUNT(*) FROM t_add");
                Object ct;
                try (ResultSet r = s.executeQuery("SELECT v FROM t_ct WHERE id=1")) {
                    r.next();
                    Object o = r.getObject(1);
                    ct = o + ":" + o.getClass().getSimpleName();
                }
                Object ct2;
                try (ResultSet r = s.executeQuery("SELECT v FROM t_ct2 WHERE id=1")) {
                    r.next();
                    Object o = r.getObject(1);
                    ct2 = o + ":" + o.getClass().getSimpleName();
                }
                System.out.println("PHASE1_RESULT before=" + before + " after=" + after
                        + " ct=" + ct + " ct2=" + ct2);
            }
            return;
        }
        try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
            long total = queryLong(s, "SELECT COUNT(*) FROM t_add");
            long x7 = queryLong(s, "SELECT COUNT(*) FROM t_add WHERE x=7");
            String id2;
            try (ResultSet r = s.executeQuery("SELECT id, x FROM t_add WHERE id=2")) {
                r.next();
                id2 = r.getInt(1) + ":" + r.getInt(2);
            }
            String ct;
            try (ResultSet r = s.executeQuery("SELECT v FROM t_ct WHERE id=1")) {
                r.next();
                Object o = r.getObject(1);
                ct = o + ":" + o.getClass().getSimpleName();
            }
            String ct2;
            try (ResultSet r = s.executeQuery("SELECT v FROM t_ct2 WHERE id=1")) {
                r.next();
                Object o = r.getObject(1);
                ct2 = o + ":" + o.getClass().getSimpleName();
            }
            System.out.println("PHASE2_RESULT total=" + total + " x7=" + x7 + " id2=" + id2
                    + " ct=" + ct + " ct2=" + ct2);
        }
    }
}
