/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db.TwelfthRoundHash;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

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
 * Round-12 Phase B2 M8 instant-log-sync regression: a unique hash index commit
 * listener that throws in instant mode must fail/rollback the transaction
 * without hanging, and the AOTransaction rollback compensation must restore
 * every earlier hash index's base/reservation state so the key is reusable.
 */
public class TwelfthRoundHashInstantCommitTest extends TenthRoundDdlTestSupport {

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
                TwelfthRoundHashInstantCommitTest.class.getClassLoader(),
                new Class<?>[] { InternalSession.class }, (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        if ("toString".equals(method.getName())) {
                            return "R12HashDummySession";
                        }
                        if ("hashCode".equals(method.getName())) {
                            return Integer.valueOf(0);
                        }
                        if ("equals".equals(method.getName())) {
                            return Boolean.FALSE;
                        }
                    }
                    Class<?> rt = method.getReturnType();
                    if (rt == boolean.class) {
                        return Boolean.FALSE;
                    }
                    if (rt == int.class) {
                        return Integer.valueOf(0);
                    }
                    if (rt == long.class) {
                        return Long.valueOf(0L);
                    }
                    return null;
                });
    }

    @Test
    public void instantModeMultiUniqueConflictCompensatesAndReusesFirstKey() throws Exception {
        String t = "R12H_INST_M8";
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

        Map<String, String> config = new HashMap<>();
        config.put("base_dir", joinDirs("aote", "r12_hash_instant"));
        config.put("redo_log_dir", "redo_log");
        config.put("log_sync_type", LogSyncService.LOG_SYNC_TYPE_INSTANT);
        config.put("log_sync_service_loop_interval", "10");
        config.put("embedded", "true");
        config.put("scheduler_count", "2");
        // Use a unique plugin name so init/close of this isolated engine never
        // overwrites or deregisters the JVM-wide default AOTE plugin.
        config.put("plugin_name", "TwelfthRoundHashInstantCommitEngine");
        AOTransactionEngine engine = new AOTransactionEngine();
        engine.init(config);
        StorageEngine se = StorageEngine.getDefaultStorageEngine();
        StorageBuilder sb = se.getStorageBuilder();
        sb.storagePath(joinDirs("aote", "data", "r12_hash_instant"));
        Storage storage = sb.openStorage();
        Transaction tx = engine.beginTransaction(RunMode.CLIENT_SERVER,
                Transaction.IL_READ_COMMITTED, null);
        tx.setSession(dummySession());
        try {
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
            // Collides with committed row1's u2 key 'blocked', so the second
            // listener fails after u1's listener has already applied 'free'.
            recordMutation.invoke(u2, null, st2, 1 /* MUTATION_ADD */,
                    ValueString.get("blocked"), 2L);

            // Give the instant-sync transaction a real undo log/redo record so
            // commitSideEffects runs through the instant LogSyncService path.
            TransactionMap<String, String> map = tx.openMap("R12_HASH_INSTANT_MAP", storage);
            map.put("k", "v");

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
            // Reuse the first index's key through normal SQL.
            executeUpdate("INSERT INTO " + t + " VALUES(3,'free','other')");
            assertEquals(1, ((Number) queryObject(
                    "SELECT COUNT(*) FROM " + t + " WHERE a='free'")).intValue());
            assertEquals(2, ((Number) queryObject("SELECT COUNT(*) FROM " + t)).intValue());
        } finally {
            try {
                tx.rollback();
            } catch (Throwable ignore) {
            }
            try {
                storage.close();
            } catch (Throwable ignore) {
            }
            try {
                engine.close(false);
            } catch (Throwable ignore) {
            }
            try (Connection c = getConnection(); Statement s = c.createStatement()) {
                s.execute("SET AUTOCOMMIT TRUE");
                s.executeUpdate("DROP TABLE IF EXISTS " + t);
            } catch (Throwable ignore) {
            }
        }
    }
}
