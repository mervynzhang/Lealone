/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.TwelfthRoundHash;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.db.Database;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.index.Index;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.row.Row;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;
import com.lealone.transaction.Transaction;

/**
 * Round-12 Phase B2 online hash index build regressions:
 * (1) find() must capture the base snapshot and lastIndexedRowKey together so
 * rows indexed concurrently are never missed by queries;
 * (2) build add must replay the row layout to the captured layout version while
 * holding a table layout lease, so DROP/ADD BEFORE/CHANGE TYPE during an online
 * build cannot compute keys from stale column positions/types.
 */
public class TwelfthRoundHashBuildTest extends TenthRoundDdlTestSupport {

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

    private void restoreQueryCacheSize() {
        try {
            executeUpdate("SET QUERY_CACHE_SIZE 8");
        } catch (Throwable ignore) {
        }
    }

    private ServerSession builderSession(Table table) {
        Database db = table.getDatabase();
        ServerSession session = db.createSession(db.getSystemUser(),
                serverSession().getScheduler());
        session.setFastPath(true);
        return session;
    }

    private Object addForBuild(HashIndex<?> index, ServerSession builder, long rowKey) {
        final Object[] result = new Object[1];
        Row staleRow = new Row(rowKey, new Value[] { null, null, null });
        index.add(builder, staleRow, new AsyncResultHandler<Integer>() {
            @Override
            public void handle(AsyncResult<Integer> ar) {
                result[0] = ar.isSucceeded() ? ar.getResult() : ar.getCause();
            }
        });
        return result[0];
    }

    private void waitUntilBuilt(HashIndex<?> index, long deadlineMs) throws Exception {
        long deadline = System.currentTimeMillis() + deadlineMs;
        while (index.isBuilding() && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        assertFalse("index build did not finish in time: " + index.getName(), index.isBuilding());
    }

    private void insertGeneratedRows(String table, int rows, boolean withX, boolean stringKeys)
            throws Exception {
        conn.setAutoCommit(false);
        StringBuilder batch = new StringBuilder();
        for (int i = 1; i <= rows; i++) {
            if (batch.length() > 0) {
                batch.append(',');
            }
            batch.append('(').append(i).append(',');
            if (stringKeys) {
                batch.append('\'').append(String.format("%03d", i + 500)).append('\'');
            } else {
                batch.append(withX ? (i * 7) + "," + (i * 3) : (i * 3));
            }
            batch.append(')');
            if (i % 1000 == 0 || i == rows) {
                if (withX) {
                    executeUpdate("INSERT INTO " + table + "(id,x,a) VALUES " + batch);
                } else if (stringKeys) {
                    executeUpdate("INSERT INTO " + table + "(id,s) VALUES " + batch);
                } else {
                    executeUpdate("INSERT INTO " + table + "(id,k) VALUES " + batch);
                }
                batch.setLength(0);
            }
        }
        conn.commit();
        conn.setAutoCommit(true);
    }

    @Test
    public void dropColumnDuringBuildReplaysLogicalRowLayout() throws Exception {
        String t = "R12H_BD_DROP";
        try {
            executeUpdate("DROP TABLE IF EXISTS " + t);
            executeUpdate("CREATE TABLE " + t + "(id int primary key, x int, a int NOT NULL)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,999,7)");
            executeUpdate("CREATE HASH INDEX " + t + "_IDX ON " + t + "(a)");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN x");
            Table table = table(t);
            HashIndex<?> index = (HashIndex<?>) findIndex(table, t + "_IDX");
            assertNotNull(index);
            // Force the index into building with an empty base map, then feed
            // it the committed row while the physical row still has the old
            // three-column layout (id,x,a). The old builder code read columnId
            // 1 (x=999 or out of bounds) instead of replaying DROP COLUMN.
            index.truncate(serverSession());
            index.setBuilding(true);
            ServerSession builder = builderSession(table);
            try {
                Object result = addForBuild(index, builder, 1L);
                assertEquals(Integer.valueOf(Transaction.OPERATION_COMPLETE), result);
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE a=7"));
                assertEquals(0, cnt("SELECT COUNT(*) FROM " + t + " WHERE a=999"));
            } finally {
                index.setBuilding(false);
                builder.close();
            }
        } finally {
            cleanup(t);
        }
    }

    @Test
    public void addColumnBeforeDuringBuildReplaysLogicalRowLayout() throws Exception {
        String t = "R12H_BD_ADD";
        try {
            executeUpdate("DROP TABLE IF EXISTS " + t);
            executeUpdate("CREATE TABLE " + t + "(id int primary key, x int, a int NOT NULL)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,999,7)");
            executeUpdate("CREATE HASH INDEX " + t + "_IDX ON " + t + "(a)");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN b int DEFAULT 0 BEFORE a");
            Table table = table(t);
            HashIndex<?> index = (HashIndex<?>) findIndex(table, t + "_IDX");
            assertNotNull(index);
            index.truncate(serverSession());
            index.setBuilding(true);
            ServerSession builder = builderSession(table);
            try {
                Object result = addForBuild(index, builder, 1L);
                assertEquals(Integer.valueOf(Transaction.OPERATION_COMPLETE), result);
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE a=7"));
                assertEquals(0, cnt("SELECT COUNT(*) FROM " + t + " WHERE b=7"));
            } finally {
                index.setBuilding(false);
                builder.close();
            }
        } finally {
            cleanup(t);
        }
    }

    @Test
    public void changeTypeDuringBuildComputesNewTypeKey() throws Exception {
        String t = "R12H_BD_CT";
        try {
            executeUpdate("DROP TABLE IF EXISTS " + t);
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(20) NOT NULL)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'01')");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(s)");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            Table table = table(t);
            HashIndex<?> index = (HashIndex<?>) findIndex(table, t + "_U");
            assertNotNull(index);
            index.truncate(serverSession());
            index.setBuilding(true);
            ServerSession builder = builderSession(table);
            try {
                Object result = addForBuild(index, builder, 1L);
                assertEquals(Integer.valueOf(Transaction.OPERATION_COMPLETE), result);
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s=1"));
                assertSqlFails("INSERT INTO " + t + " VALUES(2,1)",
                        com.lealone.db.api.ErrorCode.DUPLICATE_KEY_1);
            } finally {
                index.setBuilding(false);
                builder.close();
            }
        } finally {
            cleanup(t);
        }
    }

    @Test
    public void concurrentQueriesDuringUniqueHashBuildNeverMissRows() throws Exception {
        String t = "R12H_BD_SCAN_U";
        try {
            executeUpdate("SET QUERY_CACHE_SIZE 0");
            executeUpdate("DROP TABLE IF EXISTS " + t);
            executeUpdate("CREATE TABLE " + t + "(id int primary key, k int NOT NULL)");
            int rows = 20000;
            insertGeneratedRows(t, rows, false, false);
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(k)");
            Table table = table(t);
            HashIndex<?> index = (HashIndex<?>) findIndex(table, t + "_U");
            assertNotNull(index);
            runQueryStress(t, index, rows, 3, 2500, true);
            assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE k=" + (100 * 3)));
            assertSqlFails("INSERT INTO " + t + " VALUES(30001,300)",
                    com.lealone.db.api.ErrorCode.DUPLICATE_KEY_1);
        } finally {
            restoreQueryCacheSize();
            cleanup(t);
        }
    }

    @Test
    public void concurrentQueriesDuringNonUniqueHashBuildNeverMissRows() throws Exception {
        String t = "R12H_BD_SCAN_N";
        try {
            executeUpdate("SET QUERY_CACHE_SIZE 0");
            executeUpdate("DROP TABLE IF EXISTS " + t);
            executeUpdate("CREATE TABLE " + t + "(id int primary key, k int NOT NULL)");
            int rows = 20000;
            insertGeneratedRows(t, rows, false, false);
            executeUpdate("CREATE HASH INDEX " + t + "_N ON " + t + "(k)");
            Table table = table(t);
            HashIndex<?> index = (HashIndex<?>) findIndex(table, t + "_N");
            assertNotNull(index);
            runQueryStress(t, index, rows, 3, 1500, false);
            // k = (i*3), 3 divides many ids; pick k=3000 -> ids 1000..? i*3=3000 => i=1000 only within 20000? wait i=1000 gives 3000, i=?
            // Actually i*3 is unique per i, so non-unique index still has unique k;
            // query a repeated value inserted separately below.
            assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE k=3000"));
            executeUpdate("INSERT INTO " + t + " VALUES(30001,3000)");
            assertEquals(2, cnt("SELECT COUNT(*) FROM " + t + " WHERE k=3000"));
        } finally {
            restoreQueryCacheSize();
            cleanup(t);
        }
    }

    private void runQueryStress(String t, HashIndex<?> index, int rows, int threads,
            int queriesPerThread, boolean unique) throws Exception {
        AtomicReference<Throwable> error = new AtomicReference<>();
        AtomicInteger queries = new AtomicInteger();
        ExecutorService ex = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        for (int th = 0; th < threads; th++) {
            final int seed = th + 1;
            ex.submit(() -> {
                try (Connection c = getConnection(); Statement s = c.createStatement()) {
                    start.await();
                    java.util.Random rnd = new java.util.Random(seed);
                    for (int i = 0; i < queriesPerThread; i++) {
                        int id = rnd.nextInt(rows) + 1;
                        int key = id * 3;
                        try (ResultSet r = s.executeQuery(
                                "SELECT COUNT(*) FROM " + t + " WHERE k=" + key)) {
                            r.next();
                            int got = r.getInt(1);
                            queries.incrementAndGet();
                            if (got != 1) {
                                throw new AssertionError(
                                        "key=" + key + " expected 1 got " + got);
                            }
                        }
                    }
                } catch (Throwable e) {
                    error.compareAndSet(null, e);
                }
            });
        }
        start.countDown();
        waitUntilBuilt(index, 30000);
        ex.shutdown();
        assertTrue("query threads did not finish", ex.awaitTermination(30, TimeUnit.SECONDS));
        if (error.get() != null) {
            throw new AssertionError("concurrent query failed after " + queries.get()
                    + " queries", error.get());
        }
        assertTrue("expected concurrent queries during build", queries.get() > 0);
    }

    @Test
    public void concurrentDropAndAddBeforeDuringOnlineBuildKeepIndexCorrect() throws Exception {
        String t = "R12H_BD_DDL";
        try {
            executeUpdate("DROP TABLE IF EXISTS " + t);
            executeUpdate("CREATE TABLE " + t + "(id int primary key, x int, a int NOT NULL)");
            int rows = 15000;
            insertGeneratedRows(t, rows, true, false);
            executeUpdate("CREATE HASH INDEX " + t + "_IDX ON " + t + "(a)");
            Table table = table(t);
            HashIndex<?> index = (HashIndex<?>) findIndex(table, t + "_IDX");
            assertNotNull(index);
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN x");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN b int DEFAULT 0 BEFORE a");
            waitUntilBuilt(index, 30000);
            assertEquals(rows, cnt("SELECT COUNT(*) FROM " + t));
            assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE a=" + (100 * 3)));
            assertEquals(0, cnt("SELECT COUNT(*) FROM " + t + " WHERE b=" + (100 * 3)));
            executeUpdate("INSERT INTO " + t + "(id,a) VALUES(" + (rows + 1) + ",99999)");
            assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE a=99999"));
        } finally {
            cleanup(t);
        }
    }

    @Test
    public void concurrentChangeTypeDuringOnlineBuildKeepsIndexCorrect() throws Exception {
        String t = "R12H_BD_CT2";
        try {
            executeUpdate("DROP TABLE IF EXISTS " + t);
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(20) NOT NULL)");
            int rows = 10000;
            insertGeneratedRows(t, rows, false, true);
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(s)");
            Table table = table(t);
            HashIndex<?> index = (HashIndex<?>) findIndex(table, t + "_U");
            assertNotNull(index);
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            waitUntilBuilt(index, 30000);
            int key = 501;
            assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s=" + key));
            assertEquals(rows, cnt("SELECT COUNT(*) FROM " + t));
            assertSqlFails("INSERT INTO " + t + " VALUES(" + (rows + 1) + "," + key + ")",
                    com.lealone.db.api.ErrorCode.DUPLICATE_KEY_1);
        } finally {
            cleanup(t);
        }
    }
}
