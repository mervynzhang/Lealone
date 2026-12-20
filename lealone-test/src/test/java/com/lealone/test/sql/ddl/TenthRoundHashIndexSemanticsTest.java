/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import java.lang.reflect.Field;
import java.util.Map;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.index.Index;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.index.hash.NonUniqueHashIndex;
import com.lealone.db.index.hash.UniqueHashIndex;
import com.lealone.db.row.Row;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;

/**
 * Tenth-round Phase B hash index semantics: NULL key handling, strict
 * maintenance layout checks, O(1) non-unique bucket operations on
 * low-cardinality columns/rebuild, and transaction interaction with mixed
 * sync/async secondary indexes.
 */
public class TenthRoundHashIndexSemanticsTest extends TenthRoundDdlTestSupport {

    @Override
    protected ServerSession serverSession() {
        return (ServerSession) ((JdbcConnection) conn).getSession();
    }

    private Index findIndex(Table t, String name) {
        for (Index index : t.getIndexes()) {
            if (name.equalsIgnoreCase(index.getName())) {
                return index;
            }
        }
        fail("index not found: " + name);
        return null;
    }

    @SuppressWarnings("unchecked")
    private Map<Value, ?> rawRows(HashIndex<?> index) throws Exception {
        Field field = HashIndex.class.getDeclaredField("rows");
        field.setAccessible(true);
        return (Map<Value, ?>) field.get(index);
    }

    @Test
    public void uniqueHashNullsNotDistinctTransactionRollback() {
        String t = "T10_HS_NULL_ND";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(10))");
            executeUpdate("CREATE UNIQUE HASH INDEX t10_hs_nd_idx ON " + t
                    + "(s) NULLS NOT DISTINCT");
            executeUpdate("INSERT INTO " + t + " VALUES(1,NULL),(2,'a')");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s IS NULL");
            assertSqlFails("INSERT INTO " + t + " VALUES(3,NULL)", ErrorCode.DUPLICATE_KEY_1);
            assertSqlFails("INSERT INTO " + t + " VALUES(3,'a')", ErrorCode.DUPLICATE_KEY_1);

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("UPDATE " + t + " SET s='x' WHERE id=1");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE s IS NULL");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s IS NULL");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertSqlFails("INSERT INTO " + t + " VALUES(3,NULL)", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("DELETE FROM " + t + " WHERE id=1");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE s IS NULL");
            executeUpdate("INSERT INTO " + t + " VALUES(3,NULL)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s IS NULL");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void uniqueHashNullableNullsDistinctFallbackKeepsNullSemantics() {
        String t = "T10_HS_NULL_D";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(10))");
            executeUpdate("CREATE UNIQUE HASH INDEX t10_hs_d_idx ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,NULL),(2,NULL),(3,'a')");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE s IS NULL");
            assertSqlFails("INSERT INTO " + t + " VALUES(4,'a')", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + t + " VALUES(4,'b')");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='b'");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE s IS NOT NULL");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void nonUniqueHashNullKeyTransactionRollback() {
        String t = "T10_HS_NULL_NU";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(10))");
            executeUpdate("CREATE HASH INDEX t10_hs_nu_idx ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,NULL),(2,NULL),(3,'a')");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE s IS NULL");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("UPDATE " + t + " SET s='b' WHERE id=1");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s IS NULL");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='b'");
            executeUpdate("DELETE FROM " + t + " WHERE id=2");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE s IS NULL");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE s IS NULL");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE s='b'");
            executeUpdate("DELETE FROM " + t + " WHERE s IS NULL");
            executeUpdate("INSERT INTO " + t + " VALUES(4,NULL)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s IS NULL");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void maintenanceRejectsInvalidLayoutInsideStatement() throws Exception {
        String t = "T10_HS_STRICT";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX t10_hs_strict_u ON " + t + "(a)");
            executeUpdate("CREATE HASH INDEX t10_hs_strict_n ON " + t + "(a)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
            Table table = table(t);
            Index rawUnique = findIndex(table, "T10_HS_STRICT_U");
            Index rawNonUnique = findIndex(table, "T10_HS_STRICT_N");
            assertTrue(rawUnique instanceof UniqueHashIndex);
            assertTrue(rawNonUnique instanceof NonUniqueHashIndex);
            ServerSession session = serverSession();
            Field field = ServerSession.class.getDeclaredField("executingStatements");
            field.setAccessible(true);
            short old = field.getShort(session);
            session.getTransaction(); // ensure an active transaction exists
            field.setShort(session, (short) 1);
            try {
                AsyncResultHandler<Integer> handler = AsyncResultHandler.emptyHandler();
                Row malformed = new Row(9999L, new Value[0]);
                try {
                    rawUnique.add(session, malformed, handler);
                    fail("unique hash add with invalid layout inside a statement must fail");
                } catch (RuntimeException e) {
                    assertTrue(e.getMessage().contains("Invalid row layout"));
                }
                try {
                    rawNonUnique.add(session, malformed, handler);
                    fail("non-unique hash add with invalid layout inside a statement must fail");
                } catch (RuntimeException e) {
                    assertTrue(e.getMessage().contains("Invalid row layout"));
                }
                try {
                    rawUnique.remove(session, malformed, null, true, handler);
                    fail("unique hash remove with invalid layout inside a statement must fail");
                } catch (RuntimeException e) {
                    assertTrue(e.getMessage().contains("Invalid row layout"));
                }
            } finally {
                session.rollback();
                field.setShort(session, old);
            }
            // Outside statement execution the direct legacy API remains a
            // tolerant no-op for malformed arrays (existing regression contract).
            AsyncResultHandler<Integer> handler = AsyncResultHandler.emptyHandler();
            rawUnique.add(session, new Row(9998L, new Value[0]), handler);
            rawNonUnique.remove(session, new Row(9997L, null), null, true, handler);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=10");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void nonUniqueHashLowCardinalityRebuildAndBulkDelete() throws Exception {
        String t = "T10_HS_LOW";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(10))");
            final int rows = 800;
            for (int base = 0; base < rows; base += 200) {
                StringBuilder sql = new StringBuilder("INSERT INTO " + t + " VALUES");
                for (int i = base; i < base + 200; i++) {
                    if (i > base) {
                        sql.append(',');
                    }
                    sql.append('(').append(i).append(",'same')");
                }
                executeUpdate(sql.toString());
            }
            assertQueryEquals(rows, "SELECT COUNT(*) FROM " + t + " WHERE s='same'");
            executeUpdate("CREATE HASH INDEX t10_hs_low_idx ON " + t + "(s)");
            Table table = table(t);
            Index raw = findIndex(table, "T10_HS_LOW_IDX");
            assertTrue(raw instanceof NonUniqueHashIndex);
            @SuppressWarnings("unchecked")
            Map<Value, ?> rawMap = rawRows((HashIndex<?>) raw);
            waitForIndexBuilt((HashIndex<?>) raw, rawMap);
            waitForCount("SELECT COUNT(*) FROM " + t + " WHERE s='same'", rows);
            assertEquals(1, rawMap.size());

            executeUpdate("DELETE FROM " + t + " WHERE id < 400");
            assertQueryEquals(rows - 400, "SELECT COUNT(*) FROM " + t + " WHERE s='same'");
            assertQueryEquals(rows - 400, "SELECT COUNT(*) FROM " + t);
            executeUpdate("UPDATE " + t + " SET s='other' WHERE id >= 700");
            assertQueryEquals(300, "SELECT COUNT(*) FROM " + t + " WHERE s='same'");
            assertQueryEquals(100, "SELECT COUNT(*) FROM " + t + " WHERE s='other'");
            executeUpdate("DELETE FROM " + t + " WHERE s='same'");
            assertQueryEquals(100, "SELECT COUNT(*) FROM " + t);
            assertQueryEquals(100, "SELECT COUNT(*) FROM " + t + " WHERE s='other'");
            executeUpdate("DELETE FROM " + t + " WHERE s='other'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t);
            // Empty key buckets are reclaimed from the raw map.
            assertTrue(rawMap.isEmpty());

            // Rebuild low-cardinality index after re-inserting rows.
            StringBuilder sql = new StringBuilder("INSERT INTO " + t + " VALUES");
            for (int i = 0; i < 300; i++) {
                if (i > 0) {
                    sql.append(',');
                }
                sql.append('(').append(i).append(",'low')");
            }
            executeUpdate(sql.toString());
            executeUpdate("DROP INDEX t10_hs_low_idx");
            executeUpdate("CREATE HASH INDEX t10_hs_low_idx ON " + t + "(s)");
            raw = findIndex(table, "T10_HS_LOW_IDX");
            @SuppressWarnings("unchecked")
            Map<Value, ?> rawMap2 = rawRows((HashIndex<?>) raw);
            waitForIndexBuilt((HashIndex<?>) raw, rawMap2);
            waitForCount("SELECT COUNT(*) FROM " + t + " WHERE s='low'", 300);
            executeUpdate("DELETE FROM " + t + " WHERE id >= 100");
            assertQueryEquals(100, "SELECT COUNT(*) FROM " + t + " WHERE s='low'");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    private void waitForCount(String sql, int expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        int actual = -1;
        while (System.currentTimeMillis() < deadline) {
            actual = ((Number) queryObject(sql)).intValue();
            if (actual == expected) {
                return;
            }
            Thread.sleep(20);
        }
        assertEquals(expected, actual);
    }

    private void waitForIndexBuilt(HashIndex<?> index, Map<Value, ?> rawMap)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            if (!index.isBuilding() && !rawMap.isEmpty()) {
                return;
            }
            Thread.sleep(20);
        }
        fail("index rebuild did not finish");
    }

    @Test
    public void mixedHashAndAsyncStandardIndexTransactionRollback() {
        String t = "T10_HS_MIXED";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(10), n int)");
            executeUpdate("CREATE HASH INDEX t10_hs_mixed_h ON " + t + "(s)");
            executeUpdate("CREATE INDEX t10_hs_mixed_s ON " + t + "(n)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'x',1),(2,'x',2)");

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("DELETE FROM " + t + " WHERE id=1");
            // Probe both the hash index and the async standard index in the same tx.
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE n=2");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE n=1");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE n=2");

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("DELETE FROM " + t + " WHERE id=1");
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE n=1");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE n=2");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void uniqueHashIndexRebuildOnNonEmptyTable() throws Exception {
        String t = "T10_HS_UREBUILD";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
            final int rows = 1500;
            for (int base = 0; base < rows; base += 300) {
                StringBuilder sql = new StringBuilder("INSERT INTO " + t + " VALUES");
                for (int i = base; i < base + 300; i++) {
                    if (i > base) {
                        sql.append(',');
                    }
                    sql.append('(').append(i).append(',').append(i + 1000).append(')');
                }
                executeUpdate(sql.toString());
            }
            executeUpdate("CREATE UNIQUE HASH INDEX t10_hs_ureb_idx ON " + t + "(a)");
            // Query immediately while the unique hash index rebuild may still
            // be in progress: the not-yet-indexed primary tail must be merged.
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=1777");
            Table table = table(t);
            Index raw = findIndex(table, "T10_HS_UREB_IDX");
            assertTrue(raw instanceof UniqueHashIndex);
            long deadline = System.currentTimeMillis() + 5000;
            while (((HashIndex<?>) raw).isBuilding() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertFalse(((HashIndex<?>) raw).isBuilding());
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=1777");
            assertQueryEquals(rows, "SELECT COUNT(*) FROM " + t);
            assertSqlFails("INSERT INTO " + t + " VALUES(9999,1777)",
                    ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + t + " VALUES(9999,5000)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=5000");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<?, ?> txStates(HashIndex<?> index) throws Exception {
        Field field = HashIndex.class.getDeclaredField("txStates");
        field.setAccessible(true);
        return (Map<?, ?>) field.get(index);
    }

    @SuppressWarnings("unchecked")
    private Map<?, ?> reservations(UniqueHashIndex index) throws Exception {
        Field field = UniqueHashIndex.class.getDeclaredField("keyReservations");
        field.setAccessible(true);
        return (Map<?, ?>) field.get(index);
    }

    @Test
    public void transactionStateCleanedAfterCommitRollbackAndFailure() throws Exception {
        String t = "T10_HS_CLEAN";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL, s varchar(10))");
            executeUpdate("CREATE UNIQUE HASH INDEX t10_hs_clean_u ON " + t + "(a)");
            executeUpdate("CREATE HASH INDEX t10_hs_clean_n ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,10,'x'),(2,20,'x')");
            Table table = table(t);
            UniqueHashIndex unique = (UniqueHashIndex) findIndex(table, "T10_HS_CLEAN_U");
            NonUniqueHashIndex nonUnique = (NonUniqueHashIndex) findIndex(table, "T10_HS_CLEAN_N");
            assertTrue(txStates(unique).isEmpty());
            assertTrue(txStates(nonUnique).isEmpty());
            assertTrue(reservations(unique).isEmpty());

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("SAVEPOINT sp");
            executeUpdate("UPDATE " + t + " SET a=30, s='y' WHERE id=1");
            assertFalse(txStates(unique).isEmpty());
            assertFalse(txStates(nonUnique).isEmpty());
            assertFalse(reservations(unique).isEmpty());
            executeUpdate("ROLLBACK TO SAVEPOINT sp");
            assertTrue("savepoint rollback clears side-effect state",
                    txStates(unique).isEmpty());
            assertTrue(txStates(nonUnique).isEmpty());
            assertTrue("savepoint rollback releases unique reservations",
                    reservations(unique).isEmpty());
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertTrue(txStates(unique).isEmpty());
            assertTrue(txStates(nonUnique).isEmpty());
            assertTrue(reservations(unique).isEmpty());

            // Failed statement in autocommit clears state/reservations too.
            assertSqlFails("INSERT INTO " + t + " VALUES(3,10,'bad')",
                    ErrorCode.DUPLICATE_KEY_1);
            assertTrue(txStates(unique).isEmpty());
            assertTrue(txStates(nonUnique).isEmpty());
            assertTrue(reservations(unique).isEmpty());

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("UPDATE " + t + " SET a=40, s='z' WHERE id=1");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertTrue(txStates(unique).isEmpty());
            assertTrue(txStates(nonUnique).isEmpty());
            assertTrue(reservations(unique).isEmpty());
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a=10");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
