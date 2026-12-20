/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.TwelfthRoundHash;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.db.index.Index;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.table.Table;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-12 Phase B2 L12 regressions: TRUNCATE must reset/cancel an in-progress
 * hash index build and must validate all hash indexes before clearing any of
 * them, so a multi-index TRUNCATE cannot partially succeed and leave other
 * indexes empty while the table still has rows.
 */
public class TwelfthRoundHashTruncateTest extends TenthRoundDdlTestSupport {

    private int cnt(String sql) {
        return ((Number) queryObject(sql)).intValue();
    }

    private Index findIndex(Table t, String name) {
        for (Index i : t.getIndexes()) {
            if (name.equalsIgnoreCase(i.getName())) {
                return i;
            }
        }
        return null;
    }

    private void cleanup(String table) {
        try (Connection c = getConnection(); Statement s = c.createStatement()) {
            s.execute("SET AUTOCOMMIT TRUE");
            s.executeUpdate("DROP TABLE IF EXISTS " + table);
        } catch (Throwable ignore) {
        }
    }

    @Test
    public void truncateDuringOnlineBuildCancelsRebuildAndClearsKeys() throws Exception {
        String t = "R12H_TR_BUILD";
        try {
            executeUpdate("DROP TABLE IF EXISTS " + t);
            executeUpdate("CREATE TABLE " + t + "(id int primary key, k int NOT NULL)");
            int rows = 30000;
            conn.setAutoCommit(false);
            StringBuilder batch = new StringBuilder();
            for (int i = 1; i <= rows; i++) {
                if (batch.length() > 0) {
                    batch.append(',');
                }
                batch.append('(').append(i).append(',').append(i * 3).append(')');
                if (i % 1000 == 0 || i == rows) {
                    executeUpdate("INSERT INTO " + t + "(id,k) VALUES " + batch);
                    batch.setLength(0);
                }
            }
            conn.commit();
            conn.setAutoCommit(true);
            executeUpdate("CREATE HASH INDEX " + t + "_IDX ON " + t + "(k)");
            Table table = table(t);
            HashIndex<?> index = (HashIndex<?>) findIndex(table, t + "_IDX");
            assertNotNull(index);
            executeUpdate("TRUNCATE TABLE " + t);
            assertFalse("TRUNCATE must reset a building hash index", index.isBuilding());
            // Let any stale periodic rebuild tick run; it must not resurrect rows.
            Thread.sleep(150);
            assertEquals(0, cnt("SELECT COUNT(*) FROM " + t));
            assertEquals(0, cnt("SELECT COUNT(*) FROM " + t + " WHERE k=" + (100 * 3)));
            executeUpdate("INSERT INTO " + t + " VALUES(1,300)");
            assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE k=300"));
            assertEquals(1, cnt("SELECT COUNT(*) FROM " + t));
        } finally {
            cleanup(t);
        }
    }

    @Test
    public void truncateValidatesAllHashIndexesBeforeClearingAny() throws Exception {
        String t = "R12H_TR_ATOMIC";
        try {
            executeUpdate("DROP TABLE IF EXISTS " + t);
            executeUpdate("CREATE TABLE " + t
                    + "(id int primary key, a int NOT NULL, b int NOT NULL)");
            executeUpdate("CREATE HASH INDEX " + t + "_A ON " + t + "(a)");
            executeUpdate("CREATE HASH INDEX " + t + "_B ON " + t + "(b)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,10,20),(2,11,21)");
            Connection c1 = getConnection();
            Connection c2 = getConnection();
            try (Statement s1 = c1.createStatement(); Statement s2 = c2.createStatement()) {
                c2.setAutoCommit(false);
                // Pending state only on the a-index; the b-index is clean.
                s2.executeUpdate("UPDATE " + t + " SET a=12 WHERE id=1");
                boolean rejected = false;
                try {
                    s1.executeUpdate("TRUNCATE TABLE " + t);
                } catch (SQLException e) {
                    rejected = true;
                }
                assertTrue("TRUNCATE must be rejected with active hash state", rejected);
                // Both indexes must still hold their rows; the clean b-index in
                // particular must not have been partially cleared.
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE b=20"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE b=21"));
                assertEquals(2, cnt("SELECT COUNT(*) FROM " + t));
                c2.rollback();
                c2.setAutoCommit(true);
                s1.executeUpdate("TRUNCATE TABLE " + t);
                assertEquals(0, cnt("SELECT COUNT(*) FROM " + t));
                try (ResultSet r = s2.executeQuery(
                        "SELECT COUNT(*) FROM " + t + " WHERE b=20")) {
                    r.next();
                    assertEquals(0, r.getInt(1));
                }
                s2.executeUpdate("INSERT INTO " + t + " VALUES(1,10,20)");
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE a=10"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE b=20"));
            } finally {
                c1.close();
                c2.close();
            }
        } finally {
            cleanup(t);
        }
    }
}
