/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.EleventhRoundHash;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Subprocess probe for {@link EleventhRoundHashRestartTest}. Must not extend
 * TestBase so it does not override -Dlealone.base.dir or clean test data.
 */
public final class EleventhRoundHashRestartProbe {

    private EleventhRoundHashRestartProbe() {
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
            long total = queryLong(s, "SELECT COUNT(*) FROM t");
            long s2050 = queryLong(s, "SELECT COUNT(*) FROM t WHERE s=2050");
            long s5000 = queryLong(s, "SELECT COUNT(*) FROM t WHERE s=5000");
            long s2010 = queryLong(s, "SELECT COUNT(*) FROM t WHERE s=2010");
            long a9999 = queryLong(s, "SELECT COUNT(*) FROM t WHERE a=9999");
            long a1000 = queryLong(s, "SELECT COUNT(*) FROM t WHERE a=1000");
            boolean duplicateRejected = false;
            try {
                s.executeUpdate("INSERT INTO t VALUES(400,1400,5000)");
            } catch (SQLException e) {
                duplicateRejected = true;
            }
            s.executeUpdate("INSERT INTO t VALUES(400,1400,6000)");
            long s6000 = queryLong(s, "SELECT COUNT(*) FROM t WHERE s=6000");
            long afterInsert = queryLong(s, "SELECT COUNT(*) FROM t");
            System.out.println("RESTART_RESULT total=" + total + " s2050=" + s2050 + " s5000="
                    + s5000 + " s2010=" + s2010 + " a9999=" + a9999 + " a1000=" + a1000
                    + " duplicateRejected=" + duplicateRejected + " s6000=" + s6000
                    + " afterInsert=" + afterInsert);
        }
    }
}
