/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.SixteenthRoundHash;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Collection;
import java.util.Map;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.index.Index;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Shared helpers for round-16 hash index rekey/commit-compensation regressions.
 */
public abstract class SixteenthRoundHashTestSupport extends TenthRoundDdlTestSupport {

    protected void cleanup(String table) {
        try (Connection c = getConnection(); Statement s = c.createStatement()) {
            s.execute("SET AUTOCOMMIT TRUE");
            s.executeUpdate("DROP TABLE IF EXISTS " + table);
        } catch (Throwable ignore) {
        }
    }

    protected ServerSession disableRedoLog(Connection c) throws Exception {
        ServerSession sess = (ServerSession) ((JdbcConnection) c).getSession();
        sess.setRedoLogEnabled(false);
        return sess;
    }

    protected HashIndex<?> findHashIndex(Table t) {
        for (Index i : t.getIndexes()) {
            if (i instanceof HashIndex) {
                return (HashIndex<?>) i;
            }
        }
        return null;
    }

    protected void waitBuildDone(HashIndex<?> idx, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (idx.isBuilding() && System.currentTimeMillis() < deadline) {
            Thread.sleep(1);
        }
        assertFalse("hash index build did not finish", idx.isBuilding());
    }

    @SuppressWarnings("unchecked")
    protected Map<Value, ?> rawRows(HashIndex<?> index) throws Exception {
        Field f = HashIndex.class.getDeclaredField("rows");
        f.setAccessible(true);
        return (Map<Value, ?>) f.get(index);
    }

    @SuppressWarnings("unchecked")
    protected Map<Long, Value> rawIndexedRows(HashIndex<?> index) throws Exception {
        Field f = HashIndex.class.getDeclaredField("indexedRowKeys");
        f.setAccessible(true);
        return (Map<Long, Value>) f.get(index);
    }

    /**
     * Assert the committed base map and reverse row mapping are a complete
     * bijection covering exactly expectedTotal rows.
     */
    protected void assertHashIndexBijection(String tableName, HashIndex<?> idx, boolean unique,
            int expectedTotal) throws Exception {
        Map<Value, ?> rows = rawRows(idx);
        Map<Long, Value> indexed = rawIndexedRows(idx);
        assertEquals("base hash index size for " + tableName, expectedTotal, rows.size());
        assertEquals("reverse hash index size for " + tableName, expectedTotal, indexed.size());
        if (unique) {
            for (Map.Entry<Value, ?> e : rows.entrySet()) {
                Long rowKey = (Long) e.getValue();
                assertNotNull("base hash entry without row key: " + e.getKey(), rowKey);
                assertEquals("reverse mapping mismatch for key " + e.getKey(), e.getKey(),
                        indexed.get(rowKey));
            }
            for (Map.Entry<Long, Value> e : indexed.entrySet()) {
                assertEquals("base mapping mismatch for row " + e.getKey(), e.getKey(),
                        rows.get(e.getValue()));
            }
        } else {
            int bucketTotal = 0;
            for (Map.Entry<Value, ?> e : rows.entrySet()) {
                Object bucket = e.getValue();
                assertTrue("non-unique bucket must be a collection", bucket instanceof Collection);
                for (Object o : (Collection<?>) bucket) {
                    Long rowKey = (Long) o;
                    bucketTotal++;
                    assertEquals("reverse mapping mismatch for key " + e.getKey(), e.getKey(),
                            indexed.get(rowKey));
                }
            }
            assertEquals("non-unique bucket row total for " + tableName, expectedTotal,
                    bucketTotal);
            for (Map.Entry<Long, Value> e : indexed.entrySet()) {
                Object bucket = rows.get(e.getValue());
                assertTrue("missing non-unique bucket for key " + e.getValue(),
                        bucket instanceof Collection);
                assertTrue("bucket must contain row " + e.getKey(),
                        ((Collection<?>) bucket).contains(e.getKey()));
            }
        }
    }

    protected void assertUniqueTableConsistent(String tableName, HashIndex<?> idx)
            throws Exception {
        int total = count("SELECT COUNT(*) FROM " + tableName);
        assertEquals("distinct logical values must equal row count for " + tableName, total,
                count("SELECT COUNT(DISTINCT a) FROM " + tableName));
        assertHashIndexBijection(tableName, idx, true, total);
    }
}
