/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db.SeventeenthRoundTdo;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.Database;
import com.lealone.db.session.ServerSession;

/**
 * Subprocess probe used by SeventeenthRoundTdoRestartTokenTest: after a fresh
 * process restart every meta-restored object id must have a nonzero generation
 * token and token-0 destructive cleanup must be refused.
 */
public final class SeventeenthRoundTdoRestartTokenProbe {

    private static int count(Statement s, String sql) throws Exception {
        try (ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getInt(1) : -1;
        }
    }

    public static void main(String[] args) throws Exception {
        String dir = args[0];
        String url = "jdbc:lealone:embed:" + dir + ";user=root;password=";
        Class.forName("com.lealone.client.jdbc.JdbcDriver");
        boolean tokenOk = false;
        boolean zeroRejected = false;
        boolean cleanupRefused = false;
        int id = -1;
        long token = 0;
        String detail = "";
        try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
            s.executeUpdate("SET QUERY_CACHE_SIZE 0");
            ServerSession ss = (ServerSession) ((JdbcConnection) c).getSession();
            Database db = ss.getDatabase();
            try (ResultSet rs = s.executeQuery(
                    "SELECT ID FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME='R17_RT_T'")) {
                if (rs.next()) {
                    id = rs.getInt(1);
                }
            }
            if (id > 0) {
                token = db.getObjectIdToken(id);
                tokenOk = token != 0L && db.isObjectIdGenerationCurrent(id, token)
                        && db.isObjectIdTokenUnchanged(id, token);
                zeroRejected = !db.isObjectIdGenerationCurrent(id, 0L)
                        && !db.isObjectIdTokenUnchanged(id, 0L);
                int before = count(s,
                        "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY WHERE ID="
                                + id);
                db.getTableAlterHistory().deleteRecordsForCleanup(db, id, 0L);
                int after = count(s,
                        "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY WHERE ID="
                                + id);
                cleanupRefused = before > 0 && after == before;
                detail = "id=" + id + " token=" + token + " before=" + before + " after=" + after;
            }
        }
        System.out.println("TOKEN_RESTART_RESULT tokenOk=" + tokenOk + " zeroRejected="
                + zeroRejected + " cleanupRefused=" + cleanupRefused + " " + detail);
    }
}
