/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.EleventhRoundHash;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.db.Database;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.index.Cursor;
import com.lealone.db.index.Index;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.index.hash.NonUniqueHashIndex;
import com.lealone.db.index.hash.UniqueHashIndex;
import com.lealone.db.row.Row;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueInt;
import com.lealone.db.value.ValueString;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-11 Phase B2 I5 regressions: online hash index rebuild must coordinate
 * with transaction overlays/reservations/tail deletes and clean up on failure
 * or cancellation.
 */
public class EleventhRoundHashBuildTest extends TenthRoundDdlTestSupport {

    private static long queryLong(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getLong(1);
        }
    }

    private Index findIndex(Table t, String name) {
        for (Index index : t.getIndexes()) {
            if (name.equalsIgnoreCase(index.getName())) {
                return index;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private Map<Value, ?> rawRows(HashIndex<?> index) throws Exception {
        Field field = HashIndex.class.getDeclaredField("rows");
        field.setAccessible(true);
        return (Map<Value, ?>) field.get(index);
    }

    private void clearBuildState(HashIndex<?> index) throws Exception {
        rawRows(index).clear();
        Field field = HashIndex.class.getDeclaredField("indexedRowKeys");
        field.setAccessible(true);
        ((Map<?, ?>) field.get(index)).clear();
        Field tomb = HashIndex.class.getDeclaredField("buildRemovedRowKeys");
        tomb.setAccessible(true);
        ((Map<?, ?>) tomb.get(index)).clear();
        index.setBuilding(true);
    }

    private void simulateBuilderScan(Table table, HashIndex<?>... indexes) {
        ServerSession builder = builderSession(table);
        try {
            Cursor cursor = table.getScanIndex(builder).find(builder, null, null);
            while (cursor.next()) {
                Row row = cursor.get();
                if (row == null || row.getColumns() == null) {
                    continue;
                }
                for (HashIndex<?> index : indexes) {
                    index.add(builder, row, AsyncResultHandler.emptyHandler());
                }
            }
        } finally {
            builder.rollback();
            builder.close();
        }
    }

    private ServerSession builderSession(Table t) {
        Database db = t.getDatabase();
        return db.createSession(db.getSystemUser(), serverSession().getScheduler());
    }

    private void waitForBuild(HashIndex<?> index) throws Exception {
        long deadline = System.currentTimeMillis() + 10000;
        while (index.isBuilding() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertFalse("index build did not finish", index.isBuilding());
    }

    @Test
    public void uniqueBuildDeleteTailLeavesNoDeadKey() throws Exception {
        String t = "R11B2_BUILD_DEL_U";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,50)");
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_build_del_u_idx ON " + t + "(a)");
            Table table = table(t);
            UniqueHashIndex index = (UniqueHashIndex) findIndex(table, "R11B2_BUILD_DEL_U_IDX");
            assertNotNull(index);
            waitForBuild(index);
            Map<Value, ?> raw = rawRows(index);
            raw.clear();
            index.setBuilding(true);
            Connection c2 = getConnection();
            try {
                c2.setAutoCommit(false);
                Statement s2 = c2.createStatement();
                // Delete a row before the builder reaches/indexes it.
                s2.executeUpdate("DELETE FROM " + t + " WHERE id=1");
                c2.commit();
            } finally {
                c2.close();
            }
            ServerSession builder = builderSession(table);
            try {
                index.add(builder, new Row(1L, new Value[] { ValueInt.get(1), ValueInt.get(50) }),
                        AsyncResultHandler.emptyHandler());
            } finally {
                builder.rollback();
                builder.close();
            }
            index.setBuilding(false);
            assertNull("stale row must not be added to unique index", raw.get(ValueInt.get(50)));
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t);
            executeUpdate("INSERT INTO " + t + " VALUES(2,50)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=50");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void nonUniqueBuildDeleteTailLeavesNoStaleBucket() throws Exception {
        String t = "R11B2_BUILD_DEL_N";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(10))");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'x')");
            executeUpdate("CREATE HASH INDEX r11b2_build_del_n_idx ON " + t + "(s)");
            Table table = table(t);
            NonUniqueHashIndex index = (NonUniqueHashIndex) findIndex(table,
                    "R11B2_BUILD_DEL_N_IDX");
            assertNotNull(index);
            waitForBuild(index);
            Map<Value, ?> raw = rawRows(index);
            raw.clear();
            index.setBuilding(true);
            Connection c2 = getConnection();
            try {
                c2.setAutoCommit(false);
                Statement s2 = c2.createStatement();
                s2.executeUpdate("DELETE FROM " + t + " WHERE id=1");
                c2.commit();
            } finally {
                c2.close();
            }
            ServerSession builder = builderSession(table);
            try {
                index.add(builder, new Row(1L,
                        new Value[] { ValueInt.get(1), ValueString.get("x") }),
                        AsyncResultHandler.emptyHandler());
            } finally {
                builder.rollback();
                builder.close();
            }
            index.setBuilding(false);
            assertTrue("stale bucket must be removed: " + raw, raw.isEmpty());
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'y')");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='y'");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void uniqueBuildDoesNotOverwriteActiveReservation() throws Exception {
        String t = "R11B2_BUILD_RES";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_build_res_idx ON " + t + "(a)");
            Table table = table(t);
            UniqueHashIndex index = (UniqueHashIndex) findIndex(table, "R11B2_BUILD_RES_IDX");
            assertNotNull(index);
            waitForBuild(index);
            Map<Value, ?> raw = rawRows(index);
            index.setBuilding(true);
            Connection c2 = getConnection();
            try {
                c2.setAutoCommit(false);
                Statement s2 = c2.createStatement();
                s2.executeUpdate("INSERT INTO " + t + " VALUES(2,50)");
                ServerSession builder = builderSession(table);
                try {
                    // Stale builder callback for row 1 (no longer in the table)
                    // must never overwrite T2's reserved unique key.
                    index.add(builder,
                            new Row(1L, new Value[] { ValueInt.get(1), ValueInt.get(50) }),
                            AsyncResultHandler.emptyHandler());
                } finally {
                    builder.rollback();
                    builder.close();
                }
                assertNull("builder must not overwrite reservation", raw.get(ValueInt.get(50)));
                c2.commit();
                c2.setAutoCommit(true);
                assertEquals(Long.valueOf(2L), raw.get(ValueInt.get(50)));
                assertFalse(index.ownsRowKey(serverSession(), ValueInt.get(50), 1L));
                assertTrue(index.ownsRowKey(serverSession(), ValueInt.get(50), 2L));
            } finally {
                c2.close();
            }
            index.setBuilding(false);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=50");
            assertQueryEquals(2, "SELECT id FROM " + t + " WHERE a=50");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void uniqueInsertDuringBuildRejectsCommittedTailDuplicate() throws Exception {
        String t = "R11B2_BUILD_FAIL";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            final int rows = 2000;
            for (int base = 0; base < rows; base += 250) {
                StringBuilder sql = new StringBuilder("INSERT INTO " + t + " VALUES");
                for (int i = base; i < base + 250; i++) {
                    if (i > base) {
                        sql.append(',');
                    }
                    int a = i == rows - 1 ? 50 : 10000 + i;
                    sql.append('(').append(i).append(',').append(a).append(')');
                }
                executeUpdate(sql.toString());
            }
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_build_fail_idx ON " + t + "(a)");
            Table table = table(t);
            UniqueHashIndex index = (UniqueHashIndex) findIndex(table,
                    "R11B2_BUILD_FAIL_IDX");
            assertNotNull(index);
            // The committed row with a=50 is still in the not-yet-indexed tail;
            // a concurrent duplicate insert must be rejected by tail validation
            // (and by commit validation if it races past the statement check).
            try {
                executeUpdate("INSERT INTO " + t + " VALUES(5000,50)");
                fail("duplicate committed tail key must be rejected during build");
            } catch (RuntimeException e) {
                assertTrue(String.valueOf(e),
                        e.getMessage() != null && e.getMessage().contains("23505"));
            }
            waitForBuild(index);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=50");
            assertQueryEquals(rows, "SELECT COUNT(*) FROM " + t);
            assertSqlFails("INSERT INTO " + t + " VALUES(5000,50)",
                    ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void builderConflictCleansUpFailedIndex() throws Exception {
        String t = "R11B2_BUILD_FAIL_CLEANUP";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            final int rows = 2000;
            StringBuilder sql = new StringBuilder("INSERT INTO " + t + " VALUES");
            for (int i = 0; i < rows; i++) {
                if (i > 0) {
                    sql.append(',');
                }
                int a = i == rows - 1 ? 50 : 10000 + i;
                sql.append('(').append(i).append(',').append(a).append(')');
            }
            executeUpdate(sql.toString());
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_build_cleanup_idx ON " + t + "(a)");
            Table table = table(t);
            UniqueHashIndex index = (UniqueHashIndex) findIndex(table,
                    "R11B2_BUILD_CLEANUP_IDX");
            assertNotNull(index);
            // Simulate a conflicting committed base entry that the builder hits
            // later (e.g. a stale rekey/builder entry). The builder must fail,
            // remove the partial index and stop its periodic task.
            @SuppressWarnings("unchecked")
            Map<Value, Long> raw = (Map<Value, Long>) rawRows(index);
            raw.put(ValueInt.get(50), Long.valueOf(99999L));
            long deadline = System.currentTimeMillis() + 10000;
            while (findIndex(table(t), "R11B2_BUILD_CLEANUP_IDX") != null
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertNull("failed index must be removed from table",
                    findIndex(table(t), "R11B2_BUILD_CLEANUP_IDX"));
            assertTrue("failed index must be closed", index.isClosed());
            assertFalse("failed index must stop building", index.isBuilding());
            assertTrue("failed index rows must be cleared", rawRows(index).isEmpty());
            assertQueryEquals(rows, "SELECT COUNT(*) FROM " + t);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=50");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void concurrentInsertUpdateDeleteDuringOnlineBuild() throws Exception {
        String t = "R11B2_BUILD_ONLINE";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL, s varchar(10))");
            final int rows = 1200;
            StringBuilder sql = new StringBuilder("INSERT INTO " + t + " VALUES");
            for (int i = 0; i < rows; i++) {
                if (i > 0) {
                    sql.append(',');
                }
                sql.append('(').append(i).append(',').append(1000 + i).append(",'v')");
            }
            executeUpdate(sql.toString());
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_build_online_u ON " + t + "(a)");
            executeUpdate("CREATE HASH INDEX r11b2_build_online_n ON " + t + "(s)");
            Table table = table(t);
            UniqueHashIndex unique = (UniqueHashIndex) findIndex(table,
                    "R11B2_BUILD_ONLINE_U");
            NonUniqueHashIndex nonUnique = (NonUniqueHashIndex) findIndex(table,
                    "R11B2_BUILD_ONLINE_N");
            assertNotNull(unique);
            assertNotNull(nonUnique);

            Connection c2 = getConnection();
            try {
                c2.setAutoCommit(false);
                Statement s2 = c2.createStatement();
                s2.executeUpdate("INSERT INTO " + t + " VALUES(5000,99999,'tail')");
                s2.executeUpdate("UPDATE " + t + " SET a=88888, s='moved' WHERE id=1199");
                s2.executeUpdate("DELETE FROM " + t + " WHERE id=1198");
                c2.commit();
                c2.setAutoCommit(true);
            } finally {
                c2.close();
            }
            waitForBuild(unique);
            waitForBuild(nonUnique);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=99999");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=88888");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE a=2199");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='tail'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='moved'");
            assertQueryEquals(rows, "SELECT COUNT(*) FROM " + t);
            assertSqlFails("INSERT INTO " + t + " VALUES(6000,88888,'z')",
                    ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + t + " VALUES(6000,77777,'z')");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=77777");
            // Reuse moved/deleted old keys must not be blocked by stale entries.
            executeUpdate("INSERT INTO " + t + " VALUES(6001,2199,'z2')");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=2199");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void concurrentRollbackDuringOnlineBuildLeavesNoStaleEntries() throws Exception {
        String t = "R11B2_BUILD_RB";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            final int rows = 1200;
            StringBuilder sql = new StringBuilder("INSERT INTO " + t + " VALUES");
            for (int i = 0; i < rows; i++) {
                if (i > 0) {
                    sql.append(',');
                }
                sql.append('(').append(i).append(',').append(2000 + i).append(')');
            }
            executeUpdate(sql.toString());
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_build_rb_u ON " + t + "(a)");
            Table table = table(t);
            UniqueHashIndex unique = (UniqueHashIndex) findIndex(table, "R11B2_BUILD_RB_U");
            assertNotNull(unique);
            Connection c2 = getConnection();
            try {
                c2.setAutoCommit(false);
                Statement s2 = c2.createStatement();
                s2.executeUpdate("INSERT INTO " + t + " VALUES(5000,55555)");
                s2.executeUpdate("UPDATE " + t + " SET a=44444 WHERE id=1199");
                s2.executeUpdate("DELETE FROM " + t + " WHERE id=1198");
                s2.executeUpdate("SAVEPOINT sp");
                s2.executeUpdate("INSERT INTO " + t + " VALUES(5001,66666)");
                s2.executeUpdate("ROLLBACK TO SAVEPOINT sp");
                c2.rollback();
                c2.setAutoCommit(true);
            } finally {
                c2.close();
            }
            waitForBuild(unique);
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE a=55555");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE a=66666");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE a=44444");
            // Original row 1199 value must still be indexed after rollback.
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=" + (2000 + 1199));
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=" + (2000 + 1198));
            assertQueryEquals(rows, "SELECT COUNT(*) FROM " + t);
            assertSqlFails("INSERT INTO " + t + " VALUES(6000," + (2000 + 1198) + ")",
                    ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void uniqueCommitValidatesBaseConflictWithoutOverwrite() throws Exception {
        String t = "R11B2_BUILD_COMMIT_CONFLICT";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_build_cc_u ON " + t + "(a)");
            Table table = table(t);
            UniqueHashIndex index = (UniqueHashIndex) findIndex(table, "R11B2_BUILD_CC_U");
            assertNotNull(index);
            waitForBuild(index);
            Map<Value, ?> raw = rawRows(index);
            Connection c2 = getConnection();
            try {
                c2.setAutoCommit(false);
                Statement s2 = c2.createStatement();
                s2.executeUpdate("INSERT INTO " + t + " VALUES(2,50)");
                // Simulate a stale committed entry in the base map (e.g. a
                // broken builder) while T2 holds the reservation for key 50.
                @SuppressWarnings("unchecked")
                Map<Value, Long> typed = (Map<Value, Long>) raw;
                typed.put(ValueInt.get(50), Long.valueOf(1L));
                try {
                    c2.commit();
                    fail("commit must detect base conflict instead of overwriting");
                } catch (SQLException e) {
                    assertTrue(e.getMessage(), e.getErrorCode() == ErrorCode.DUPLICATE_KEY_1
                            || e.getErrorCode() == ErrorCode.LOCK_TIMEOUT_1);
                    c2.rollback();
                }
                c2.setAutoCommit(true);
                assertEquals("base entry must not be overwritten by conflicting commit",
                        Long.valueOf(1L), raw.get(ValueInt.get(50)));
            } finally {
                c2.close();
            }
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void cancelOrDropDuringBuildStopsRebuilder() throws Exception {
        String t = "R11B2_BUILD_DROP";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            final int rows = 2000;
            StringBuilder sql = new StringBuilder("INSERT INTO " + t + " VALUES");
            for (int i = 0; i < rows; i++) {
                if (i > 0) {
                    sql.append(',');
                }
                sql.append('(').append(i).append(',').append(3000 + i).append(')');
            }
            executeUpdate(sql.toString());
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_build_drop_idx ON " + t + "(a)");
            Table table = table(t);
            Index index = findIndex(table, "R11B2_BUILD_DROP_IDX");
            assertNotNull(index);
            assertTrue(index instanceof HashIndex);
            HashIndex<?> hashIndex = (HashIndex<?>) index;
            executeUpdate("DROP INDEX r11b2_build_drop_idx");
            long deadline = System.currentTimeMillis() + 10000;
            while ((!hashIndex.isClosed() || hashIndex.isBuilding())
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertTrue("dropped hash index must be closed", hashIndex.isClosed());
            assertFalse("dropped hash index must stop building", hashIndex.isBuilding());
            assertQueryEquals(rows, "SELECT COUNT(*) FROM " + t);
            // The table and index name can be reused cleanly.
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_build_drop_idx ON " + t + "(a)");
            Index recreated = findIndex(table(t), "R11B2_BUILD_DROP_IDX");
            assertNotNull(recreated);
            waitForBuild((HashIndex<?>) recreated);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=3999");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void changeTypeWhileHashIndexBuildingKeepsBuildConsistent() throws Exception {
        String t = "R11B2_BUILD_REKEY";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            final int rows = 2000;
            StringBuilder sql = new StringBuilder("INSERT INTO " + t + " VALUES");
            for (int i = 0; i < rows; i++) {
                if (i > 0) {
                    sql.append(',');
                }
                sql.append('(').append(i).append(',').append(5000 + i).append(')');
            }
            executeUpdate(sql.toString());
            executeUpdate("CREATE UNIQUE HASH INDEX r11b2_build_rekey_u ON " + t + "(a)");
            executeUpdate("CREATE HASH INDEX r11b2_build_rekey_n ON " + t + "(a)");
            // ALTER may run before or while the async rebuild is still active.
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a VARCHAR(20)");
            Table table = table(t);
            HashIndex<?> unique = (HashIndex<?>) findIndex(table, "R11B2_BUILD_REKEY_U");
            HashIndex<?> nonUnique = (HashIndex<?>) findIndex(table, "R11B2_BUILD_REKEY_N");
            assertNotNull(unique);
            assertNotNull(nonUnique);
            waitForBuild(unique);
            waitForBuild(nonUnique);
            assertQueryEquals(rows, "SELECT COUNT(*) FROM " + t);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a='5000'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a='6999'");
            assertSqlFails("INSERT INTO " + t + " VALUES(9999,'5000')",
                    ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + t + " VALUES(9999,'abc')");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a='abc'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a='6999'");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void tailUpdateInsertDeleteDuringManualBuildCommitAndRollback() throws Exception {
        for (boolean commit : new boolean[] { true, false }) {
            String t = "R11B2_BUILD_TAIL_" + (commit ? "C" : "R");
            executeUpdate("DROP TABLE IF EXISTS " + t);
            try {
                executeUpdate("CREATE TABLE " + t
                        + "(id int primary key, a int NOT NULL, s varchar(10))");
                executeUpdate("INSERT INTO " + t + " VALUES(1,10,'x'),(2,20,'y')");
                executeUpdate("CREATE UNIQUE HASH INDEX r11b2_build_tail_u ON " + t + "(a)");
                executeUpdate("CREATE HASH INDEX r11b2_build_tail_n ON " + t + "(s)");
                Table table = table(t);
                UniqueHashIndex unique = (UniqueHashIndex) findIndex(table,
                        "R11B2_BUILD_TAIL_U");
                NonUniqueHashIndex nonUnique = (NonUniqueHashIndex) findIndex(table,
                        "R11B2_BUILD_TAIL_N");
                assertNotNull(unique);
                assertNotNull(nonUnique);
                waitForBuild(unique);
                waitForBuild(nonUnique);
                // Simulate an in-progress build: committed rows are still in
                // the not-yet-indexed tail.
                clearBuildState(unique);
                clearBuildState(nonUnique);
                Connection c2 = getConnection();
                try {
                    c2.setAutoCommit(false);
                    Statement s2 = c2.createStatement();
                    s2.executeUpdate("UPDATE " + t + " SET a=15, s='z' WHERE id=1");
                    s2.executeUpdate("INSERT INTO " + t + " VALUES(3,30,'x')");
                    s2.executeUpdate("DELETE FROM " + t + " WHERE id=2");
                    // Own transaction sees transformed overlay over empty base.
                    assertEquals(1, queryLong(s2, "SELECT COUNT(*) FROM " + t + " WHERE a=15"));
                    assertEquals(0, queryLong(s2, "SELECT COUNT(*) FROM " + t + " WHERE a=10"));
                    assertEquals(1, queryLong(s2, "SELECT COUNT(*) FROM " + t + " WHERE s='x'"));
                    assertEquals(0, queryLong(s2, "SELECT COUNT(*) FROM " + t + " WHERE s='y'"));
                    if (commit) {
                        c2.commit();
                    } else {
                        c2.rollback();
                    }
                    c2.setAutoCommit(true);
                } finally {
                    c2.close();
                }
                simulateBuilderScan(table, unique, nonUnique);
                unique.setBuilding(false);
                nonUnique.setBuilding(false);
                if (commit) {
                    assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);
                    assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=15");
                    assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=30");
                    assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE a=10");
                    assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE a=20");
                    assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
                    assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='z'");
                    assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE s='y'");
                } else {
                    assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);
                    assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=10");
                    assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=20");
                    assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE a=15");
                    assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
                    assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='y'");
                }
            } finally {
                executeUpdate("SET AUTOCOMMIT TRUE");
                executeUpdate("DROP TABLE IF EXISTS " + t);
            }
        }
    }
}
