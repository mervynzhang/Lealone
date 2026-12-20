/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.junit.Test;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.RunMode;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.index.Index;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.index.hash.UniqueHashIndex;
import com.lealone.db.session.InternalSession;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueString;
import com.lealone.storage.Storage;
import com.lealone.storage.StorageBuilder;
import com.lealone.storage.StorageEngine;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionMap;
import com.lealone.transaction.aote.AOTransactionEngine;
import com.lealone.transaction.aote.log.LogSyncService;

/**
 * Round-13 Phase A HashIndex commit-conflict + instant abort-marker restart
 * regression: a unique hash index commit listener conflict after instant redo
 * fsync must roll back/compensate and persist an abort marker so restart
 * recovery skips the failed transaction's redo while keeping successful ones.
 */
public class ThirteenthRoundSessionHashAbortRestartTest extends TenthRoundDdlTestSupport {

    private Index findIndex(Table t, String name) {
        for (Index i : t.getIndexes()) {
            if (name.equalsIgnoreCase(i.getName())) {
                return i;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private Map<Value, ?> rawRows(HashIndex<?> index) throws Exception {
        Field f = HashIndex.class.getDeclaredField("rows");
        f.setAccessible(true);
        return (Map<Value, ?>) f.get(index);
    }

    private static InternalSession dummySession() {
        return (InternalSession) Proxy.newProxyInstance(
                ThirteenthRoundSessionHashAbortRestartTest.class.getClassLoader(),
                new Class<?>[] { InternalSession.class }, (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        if ("toString".equals(method.getName()))
                            return "R13HashAbortDummySession";
                        if ("hashCode".equals(method.getName()))
                            return Integer.valueOf(0);
                        if ("equals".equals(method.getName()))
                            return Boolean.FALSE;
                    }
                    if ("isRedoLogEnabled".equals(method.getName())
                            || "isAutoCommit".equals(method.getName()))
                        return Boolean.TRUE;
                    Class<?> rt = method.getReturnType();
                    if (rt == boolean.class)
                        return Boolean.FALSE;
                    if (rt == int.class)
                        return Integer.valueOf(0);
                    if (rt == long.class)
                        return Long.valueOf(0L);
                    return null;
                });
    }

    private static void deleteRec(Path p) throws Exception {
        if (!Files.exists(p))
            return;
        try (Stream<Path> walk = Files.walk(p)) {
            walk.sorted(Comparator.reverseOrder()).forEach(x -> {
                try {
                    Files.delete(x);
                } catch (Exception ignore) {
                }
            });
        }
    }

    private static void copyDir(Path src, Path dst) throws Exception {
        try (Stream<Path> walk = Files.walk(src)) {
            walk.forEach(p -> {
                Path target = dst.resolve(src.relativize(p));
                try {
                    if (Files.isDirectory(p))
                        Files.createDirectories(target);
                    else
                        Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
        }
    }

    private static AOTransactionEngine newEngine(String baseDir, String plugin) {
        Map<String, String> config = new HashMap<>();
        config.put("base_dir", baseDir);
        config.put("redo_log_dir", "redo_log");
        config.put("log_sync_type", LogSyncService.LOG_SYNC_TYPE_INSTANT);
        config.put("log_sync_service_loop_interval", "10");
        // 防止后台周期checkpoint与测试copyDir快照并发写chunk造成偶发拷贝到半写状态
        config.put("checkpoint_period", "31536000000");
        config.put("checkpoint_service_loop_interval", "31536000000");
        config.put("embedded", "true");
        config.put("scheduler_count", "2");
        config.put("plugin_name", plugin);
        AOTransactionEngine engine = new AOTransactionEngine();
        engine.init(config);
        return engine;
    }

    private static Storage openStorage(String path) {
        StorageEngine se = StorageEngine.getDefaultStorageEngine();
        StorageBuilder sb = se.getStorageBuilder();
        sb.storagePath(path);
        return sb.openStorage();
    }

    @Test(timeout = 120000)
    public void hashIndexConflictInstantCommitAbortMarkerSkipsRecovery() throws Exception {
        String t = "R13H_ABORT_RESTART";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t
                + "(id int primary key, a varchar(20) NOT NULL, b varchar(20) NOT NULL)");
        executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U1 ON " + t + "(a)");
        executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U2 ON " + t + "(b)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,'conflict','blocked')");
        Table table = table(t);
        UniqueHashIndex u1 = (UniqueHashIndex) findIndex(table, t + "_U1");
        UniqueHashIndex u2 = (UniqueHashIndex) findIndex(table, t + "_U2");
        assertNotNull(u1);
        assertNotNull(u2);

        String storagePath = joinDirs("aote", "data", "r13_hash_abort");
        String restartPath = joinDirs("aote", "data", "r13_hash_abort_restart");
        deleteRec(Paths.get(storagePath).toAbsolutePath());
        deleteRec(Paths.get(restartPath).toAbsolutePath());
        String mapName = "R13_HASH_ABORT_MAP";
        AOTransactionEngine engine = null;
        Storage storage = null;
        try {
            engine = newEngine(joinDirs("aote", "r13_hash_abort_engine"),
                    "ThirteenthRoundHashAbortEngine1");
            storage = openStorage(storagePath);

            Transaction ok = engine.beginTransaction(RunMode.CLIENT_SERVER,
                    Transaction.IL_READ_COMMITTED, null);
            ok.setSession(dummySession());
            ok.openMap(mapName, storage).put("ok", "vok");
            ok.commit();
            assertTrue("successful commit must close transaction", ok.isClosed());
            assertEquals(1, ok.getStatus(-1));

            Transaction tx = engine.beginTransaction(RunMode.CLIENT_SERVER,
                    Transaction.IL_READ_COMMITTED, null);
            tx.setSession(dummySession());

            Map<Value, ?> u1Rows = rawRows(u1);
            Map<Value, ?> u2Rows = rawRows(u2);
            assertEquals(1, u1Rows.size());
            assertEquals(1, u2Rows.size());

            Method getState = HashIndex.class.getDeclaredMethod("getOrCreateTxState",
                    Transaction.class, Supplier.class);
            getState.setAccessible(true);
            Class<?> stateClass = Class
                    .forName("com.lealone.db.index.hash.HashIndex$HashTxState");
            Method recordMutation = HashIndex.class.getDeclaredMethod("recordMutation",
                    com.lealone.db.session.ServerSession.class, stateClass, int.class,
                    Value.class, long.class);
            recordMutation.setAccessible(true);
            Object st1 = getState.invoke(u1, tx, (Supplier<Object>) HashMap::new);
            recordMutation.invoke(u1, null, st1, 1 /* MUTATION_ADD */, ValueString.get("free"), 2L);
            Object st2 = getState.invoke(u2, tx, (Supplier<Object>) HashMap::new);
            // Collides with committed row1's u2 key 'blocked': u1 side effect
            // applies first, then u2 listener fails during instant commit.
            recordMutation.invoke(u2, null, st2, 1 /* MUTATION_ADD */,
                    ValueString.get("blocked"), 2L);
            TransactionMap<String, String> map = tx.openMap(mapName, storage);
            map.put("fail", "vfail");

            Throwable failure = null;
            try {
                tx.commit();
            } catch (Throwable e) {
                failure = e;
            }
            assertNotNull("instant commit must fail with duplicate u2", failure);
            assertTrue("unexpected failure type: " + failure, failure instanceof DbException);
            assertEquals(ErrorCode.DUPLICATE_KEY_1, ((DbException) failure).getErrorCode());
            assertTrue("failed transaction must be closed/rolled back", tx.isClosed());
            assertEquals(-1, tx.getStatus(-1));
            assertEquals("u1 base mutation must be compensated", 1, u1Rows.size());
            assertEquals("u2 base state must be untouched", 1, u2Rows.size());
            assertEquals(0, ((Number) queryObject(
                    "SELECT COUNT(*) FROM " + t + " WHERE a='free'")).intValue());

            Transaction check = engine.beginTransaction(RunMode.CLIENT_SERVER,
                    Transaction.IL_READ_COMMITTED, null);
            check.setSession(dummySession());
            try {
                TransactionMap<String, String> cm = check.openMap(mapName, storage);
                assertNull("failed transaction must not be visible in memory", cm.get("fail"));
                assertEquals("vok", cm.get("ok"));
            } finally {
                check.rollback();
            }

            // Snapshot data dir while failed redo + abort marker are durable.
            copyDir(Paths.get(storagePath).toAbsolutePath(),
                    Paths.get(restartPath).toAbsolutePath());
        } finally {
            try {
                if (storage != null)
                    storage.close();
            } catch (Throwable ignore) {
            }
            try {
                if (engine != null)
                    engine.close(false);
            } catch (Throwable ignore) {
            }
        }
        AOTransactionEngine engine2 = null;
        Storage storage2 = null;
        try {
            engine2 = newEngine(joinDirs("aote", "r13_hash_abort_engine2"),
                    "ThirteenthRoundHashAbortEngine2");
            storage2 = openStorage(restartPath);
            Transaction t2 = engine2.beginTransaction(RunMode.CLIENT_SERVER,
                    Transaction.IL_READ_COMMITTED, null);
            t2.setSession(dummySession());
            try {
                TransactionMap<String, String> map2 = t2.openMap(mapName, storage2);
                engine2.recover(map2.getRawMap(), null);
                assertNull("restart recovery must skip failed hash-conflict transaction redo",
                        map2.get("fail"));
                assertEquals("successful transaction must still be recovered", "vok",
                        map2.get("ok"));
            } finally {
                t2.rollback();
            }
        } finally {
            try {
                if (storage2 != null)
                    storage2.close();
            } catch (Throwable ignore) {
            }
            try {
                if (engine2 != null)
                    engine2.close(false);
            } catch (Throwable ignore) {
            }
            try {
                executeUpdate("SET AUTOCOMMIT TRUE");
                executeUpdate("DROP TABLE IF EXISTS " + t);
            } catch (Throwable ignore) {
            }
        }
    }
}
