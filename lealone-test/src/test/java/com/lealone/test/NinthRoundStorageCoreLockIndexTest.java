/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.ConnectionSetting;
import com.lealone.db.Database;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Ninth-round storage core regressions:
 * (1) ServerSession.currentCommandLockIndex must point at the start of the
 * current command's newly acquired locks, so a failed statement never unlocks
 * locks held by earlier successful DML/DDL statements in a manual transaction;
 * (2) removing Table.RowMetaVersionLock's guard lock keeps rowMetaVersions
 * correct across consecutive failed statements, statement rollback and full
 * transaction/DDL rollback.
 */
public class NinthRoundStorageCoreLockIndexTest extends SqlAssertTestBase {

    public NinthRoundStorageCoreLockIndexTest() {
        addConnectionParameter(ConnectionSetting.IS_SHARED, "false");
    }

    private static ServerSession serverSession(Connection c) {
        return (ServerSession) ((JdbcConnection) c).getSession();
    }

    private static void closeQuietly(Connection c) {
        if (c != null) {
            try {
                if (!c.getAutoCommit()) {
                    c.rollback();
                }
            } catch (Throwable ignore) {
            }
            try {
                c.close();
            } catch (Throwable ignore) {
            }
        }
    }

    private void resetBaseTransaction() {
        try {
            executeUpdate("ROLLBACK");
        } catch (Throwable ignore) {
        }
        try {
            executeUpdate("SET AUTOCOMMIT TRUE");
        } catch (Throwable ignore) {
        }
    }

    private static long queryLong(Statement st, String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            assertTrue("no row for: " + sql, rs.next());
            return rs.getLong(1);
        }
    }

    private static String queryString(Statement st, String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            assertTrue("no row for: " + sql, rs.next());
            return rs.getString(1);
        }
    }

    private Table table(String name) {
        return table(serverSession(conn), name);
    }

    private Table table(ServerSession session, String name) {
        Database db = session.getDatabase();
        Schema schema = db.getSchema(session, "PUBLIC");
        return schema.getTableOrView(session, name.toUpperCase());
    }

    @SuppressWarnings("unchecked")
    private Map<Long, Integer> metaMap(Table t) throws Exception {
        Field field = Table.class.getDeclaredField("rowMetaVersions");
        field.setAccessible(true);
        return (Map<Long, Integer>) field.get(t);
    }

    @Test(timeout = 30000)
    public void failedStatementsKeepPreviousDmlLocksAndIsolation() throws Exception {
        String t = "N9_LOCK_DML";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection c1 = null;
        Connection c2 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, 10), (2, 20)");

            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            s1.executeUpdate("UPDATE " + t + " SET v = 11 WHERE id = 1");

            ServerSession session = serverSession(c1);
            int locksAfterSuccess = session.getLocks().length;
            assertTrue("successful UPDATE must hold a row lock", locksAfterSuccess > 0);
            assertEquals("RowLock", session.getLocks()[0].getLockType());

            for (int i = 0; i < 3; i++) {
                try {
                    s1.executeUpdate("UPDATE " + t + " SET v = 1 / 0 WHERE id = 2");
                    fail("expected division by zero");
                } catch (SQLException expected) {
                }
                assertEquals("failed statement #" + i
                        + " must not unlock the previous statement's row lock",
                        locksAfterSuccess, session.getLocks().length);
                assertTrue(session.getLocks().length > 0);
            }

            c2 = getConnection();
            Statement s2 = c2.createStatement();
            assertEquals("other connection must not see uncommitted update", 10L,
                    queryLong(s2, "SELECT v FROM " + t + " WHERE id = 1"));

            s2.executeUpdate("SET LOCK_TIMEOUT 300");
            try {
                s2.executeUpdate("UPDATE " + t + " SET v = 99 WHERE id = 1");
                fail("row lock from successful statement must still block other connections");
            } catch (SQLException e) {
                assertEquals(ErrorCode.LOCK_TIMEOUT_1, e.getErrorCode());
            }
            assertEquals("other connection still must not see uncommitted update", 10L,
                    queryLong(s2, "SELECT v FROM " + t + " WHERE id = 1"));

            c1.commit();
            assertEquals("committed update becomes visible", 11L,
                    queryLong(s2, "SELECT v FROM " + t + " WHERE id = 1"));
            s2.executeUpdate("UPDATE " + t + " SET v = 99 WHERE id = 1");
            assertEquals(99L, queryLong(s2, "SELECT v FROM " + t + " WHERE id = 1"));
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 30000)
    public void failedStatementsKeepPreviousDdlLocksAndDdlState() throws Exception {
        String t = "N9_LOCK_DDL";
        String t2 = "N9_LOCK_DDL2";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("DROP TABLE IF EXISTS " + t2);
        Connection c1 = null;
        Connection c2 = null;
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, 10), (2, 20)");

            c1 = getConnection();
            c1.setAutoCommit(false);
            Statement s1 = c1.createStatement();
            s1.executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
            s1.executeUpdate("ALTER TABLE " + t + " RENAME TO " + t2);

            ServerSession session = serverSession(c1);
            int locksAfterDdl = session.getLocks().length;
            assertTrue("DDL must hold its schema/table/meta locks", locksAfterDdl >= 4);
            Table renamed = table(session, t2);
            assertNotNull(renamed);

            for (int i = 0; i < 12; i++) {
                try {
                    s1.executeUpdate("UPDATE " + t2 + " SET v = 1 / 0 WHERE id = 1");
                    fail("expected division by zero");
                } catch (SQLException expected) {
                }
                assertEquals("failed statement #" + i
                        + " must not peel off a previous DDL statement's lock",
                        locksAfterDdl, session.getLocks().length);
            }

            // DDL handlers must not have been rolled back by the failed statements.
            assertEquals(7L, queryLong(s1, "SELECT x FROM " + t2 + " WHERE id = 1"));
            assertEquals(1L, queryLong(s1,
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME='" + t2
                            + "' AND COLUMN_NAME='X'"));
            String metaSql = queryString(s1,
                    "SELECT SQL FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE ID=" + renamed.getId());
            assertTrue("renamed table meta SQL must be kept: " + metaSql,
                    metaSql.contains(t2) && metaSql.contains("X"));
            assertEquals("old table name must stay renamed", 0L, queryLong(s1,
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME='" + t + "'"));

            // The DDL locks remain held: other connections cannot run DDL on the table.
            c2 = getConnection();
            Statement s2 = c2.createStatement();
            s2.executeUpdate("SET LOCK_TIMEOUT 300");
            try {
                // t2 is an uncommitted rename invisible to c2; c2 sees the old
                // name t but must still wait on c1's retained DDL locks.
                s2.executeUpdate("ALTER TABLE " + t + " ADD COLUMN y int");
                fail("DDL locks from successful DDL must still block other connections");
            } catch (SQLException e) {
                assertEquals(ErrorCode.LOCK_TIMEOUT_1, e.getErrorCode());
            }

            c1.commit();
            assertEquals(7L, queryLong(s2, "SELECT x FROM " + t2 + " WHERE id = 1"));
            s2.executeUpdate("ALTER TABLE " + t2 + " ADD COLUMN y int DEFAULT 3");
            assertEquals(3L, queryLong(s2, "SELECT y FROM " + t2 + " WHERE id = 1"));
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t2);
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    private Table prepareMetaTable(String t) {
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, v varchar(10))");
        executeUpdate("INSERT INTO " + t + " VALUES(1, 'a'), (2, 'b')");
        executeUpdate("ALTER TABLE " + t + " ADD COLUMN c int DEFAULT 5");
        assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE c = 5");
        return table(t);
    }

    private static void assertMetaEntries(Map<Long, Integer> map, long k1, long k2, int expected)
            throws Exception {
        assertEquals("rowMetaVersions entry count", 2, map.size());
        assertTrue("missing row key " + k1 + " in " + map, map.containsKey(k1));
        assertTrue("missing row key " + k2 + " in " + map, map.containsKey(k2));
        assertEquals(Integer.valueOf(expected), map.get(k1));
        assertEquals(Integer.valueOf(expected), map.get(k2));
    }

    @Test(timeout = 30000)
    public void rowMetaVersionsSurviveConsecutiveFailedStatements() throws Exception {
        String t = "N9_META_CONSEC";
        try {
            Table table = prepareMetaTable(t);
            Map<Long, Integer> map = metaMap(table);
            assertMetaEntries(map, 1L, 2L, 1);

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("UPDATE " + t + " SET id = 10 WHERE id = 1");
            assertMetaEntries(map, 2L, 10L, 1);
            assertFalse(map.containsKey(1L));

            // The failed UPDATE mutates rowMetaVersions (row 2 -> 10) before the
            // duplicate-key failure rolls the statement back.
            assertSqlFails("UPDATE " + t + " SET id = 10 WHERE id = 2");
            assertMetaEntries(map, 2L, 10L, 1);
            assertFalse("failed statement #1 must not restore the old row key",
                    map.containsKey(1L));

            assertSqlFails("UPDATE " + t + " SET id = 10 WHERE id = 2");
            assertMetaEntries(map, 2L, 10L, 1);
            assertFalse("failed statement #2 must not roll back the earlier successful UPDATE",
                    map.containsKey(1L));

            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertMetaEntries(map, 2L, 10L, 1);
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE c = 5");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE id = 10");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE id = 1");
        } finally {
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 30000)
    public void rowMetaVersionsRollbackSemanticsWithoutGuardLock() throws Exception {
        String t = "N9_META_RB";
        try {
            Table table = prepareMetaTable(t);
            Map<Long, Integer> map = metaMap(table);
            assertMetaEntries(map, 1L, 2L, 1);

            // Full transaction rollback restores rowMetaVersions even after a
            // failed statement was rolled back in the middle of the transaction.
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("UPDATE " + t + " SET id = 10 WHERE id = 1");
            assertMetaEntries(map, 2L, 10L, 1);
            assertSqlFails("UPDATE " + t + " SET id = 10 WHERE id = 2");
            assertMetaEntries(map, 2L, 10L, 1);
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertMetaEntries(map, 1L, 2L, 1);
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE c = 5");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE id = 1");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE id = 2");

            // Autocommit single-statement rollback: row 1 is updated (its key
            // transferred in rowMetaVersions) before row 2 fails.
            assertSqlFails("UPDATE " + t
                    + " SET id = CASE WHEN id = 1 THEN 10 ELSE id END, c = 1 / (id - 2)");
            assertMetaEntries(map, 1L, 2L, 1);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE id = 1");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE id = 10");

            // DDL transaction rollback restores both the map entries and their
            // pre-ALTER versions.
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN d int DEFAULT 9");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE d = 9");
            assertTrue("ALTER materialization must update rowMetaVersions",
                    map.get(1L).intValue() > 1 && map.get(2L).intValue() > 1);
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertMetaEntries(map, 1L, 2L, 1);
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE c = 5");
            assertQueryEquals(0, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME='" + t + "' AND COLUMN_NAME='D'");
        } finally {
            resetBaseTransaction();
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
