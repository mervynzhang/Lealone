/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.aote.SixteenthRoundSession;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.Test;

import com.lealone.storage.Storage;
import com.lealone.storage.StorageBuilder;
import com.lealone.storage.StorageEngine;
import com.lealone.storage.StorageMap;
import com.lealone.test.TestBase;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionMap;
import com.lealone.transaction.aote.AOTransactionEngine;
import com.lealone.transaction.aote.log.LogSyncService;

/**
 * Round-16 session/redo regressions:
 * epoch-aware validateRedoLog must verify the epoch even after a checkpoint/close
 * rewrote the chunk header, and the epoch metadata must keep multi-map recovery
 * consistent with close/reopen.
 */
public class SixteenthRoundSessionRedoEpochTest extends TestBase
        implements TestBase.EmbeddedTest {

    private static final int SCHEDULER_COUNT = 4;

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

    private static AOTransactionEngine newEngine(String baseDir, String plugin, String syncType) {
        com.lealone.db.scheduler.SchedulerFactory existing = com.lealone.db.scheduler.SchedulerFactory
                .getDefaultSchedulerFactory();
        int effectiveSchedulerCount = existing != null
                ? Math.max(4, existing.getSchedulerCount())
                : SCHEDULER_COUNT;
        Map<String, String> config = new HashMap<>();
        config.put("base_dir", baseDir);
        config.put("redo_log_dir", "redo_log");
        config.put("log_sync_type", syncType);
        config.put("log_sync_service_loop_interval", "10");
        config.put("checkpoint_period", "31536000000");
        config.put("checkpoint_service_loop_interval", "31536000000");
        config.put("embedded", "true");
        config.put("scheduler_count", String.valueOf(effectiveSchedulerCount));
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

    private static void closeQuietly(Storage storage, AOTransactionEngine engine) {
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

    private static boolean waitUntil(long timeoutMillis,
            java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean())
                return true;
            Thread.sleep(10);
        }
        return condition.getAsBoolean();
    }

    private static boolean allCountsZero(AOTransactionEngine engine) {
        LogSyncService[] services = engine.getLogSyncServices();
        if (services == null)
            return true;
        for (LogSyncService service : services) {
            if (service != null && service.getRedoLogRecordCount().get() != 0)
                return false;
        }
        return true;
    }

    private static boolean hasRedoBytes(Object rawMap) {
        StorageMap<?, ?> raw = (StorageMap<?, ?>) rawMap;
        java.nio.ByteBuffer b = raw.readRedoLog();
        return b != null && b.remaining() > 0;
    }

    private static boolean validateEpoch(Object rawMap, long epoch, long txid) throws Exception {
        Method get = rawMap.getClass().getMethod("getBTreeStorage");
        Object storage = get.invoke(rawMap);
        Method validate = storage.getClass().getMethod("validateRedoLog", long.class, long.class);
        return ((Boolean) validate.invoke(storage, epoch, txid)).booleanValue();
    }

    private static boolean validateBare(Object rawMap, long txid) throws Exception {
        Method validate = rawMap.getClass().getMethod("validateRedoLog", long.class);
        return ((Boolean) validate.invoke(rawMap, txid)).booleanValue();
    }

    @Test(timeout = 120000)
    public void epochAwareValidateAfterCloseReopenAndLegacyBareReload() throws Exception {
        String root = joinDirs("aote", "r16_epoch_close");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String mapName = "R16_EPOCH_CLOSE";
        long oldTid;
        long epoch;

        AOTransactionEngine e1 = null;
        Storage s1 = null;
        try {
            final AOTransactionEngine ee1 = newEngine(root + "/e1", "R16EpochE1",
                    LogSyncService.LOG_SYNC_TYPE_INSTANT);
            e1 = ee1;
            s1 = openStorage(root + "/data1");
            Transaction t = e1.beginTransaction();
            oldTid = t.getTransactionId();
            epoch = e1.getRedoEpoch();
            TransactionMap<String, String> map = t.openMap(mapName, s1);
            map.put("k", "v");
            t.commit();
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));
            assertTrue(waitUntil(5000, () -> hasRedoBytes(map.getRawMap())));
            assertTrue(validateEpoch(map.getRawMap(), epoch, oldTid));
            assertFalse("different epoch must not validate before close",
                    validateEpoch(map.getRawMap(), epoch + 1, oldTid));
        } finally {
            closeQuietly(s1, e1);
        }
        copyDir(Paths.get(root, "data1"), Paths.get(root, "data2"));
        copyDir(Paths.get(root, "data1"), Paths.get(root, "data3"));

        AOTransactionEngine e2 = null;
        Storage s2 = null;
        try {
            e2 = newEngine(root + "/e2", "R16EpochE2", LogSyncService.LOG_SYNC_TYPE_INSTANT);
            s2 = openStorage(root + "/data2");
            Transaction t2 = e2.beginTransaction();
            try {
                TransactionMap<String, String> m2 = t2.openMap(mapName, s2);
                Object raw2 = m2.getRawMap();
                assertFalse("epoch+1 must be rejected after close/reopen",
                        validateEpoch(raw2, epoch + 1, oldTid));
                assertTrue("same epoch must validate after close/reopen",
                        validateEpoch(raw2, epoch, oldTid));
                assertTrue("bare txid header fast path must stay compatible",
                        validateBare(raw2, oldTid));
                assertFalse("newer txid than chunk header must not validate",
                        validateEpoch(raw2, epoch, oldTid + 1));
                e2.recover(m2.getRawMap(), null);
                assertEquals("v", m2.get("k"));
            } finally {
                t2.rollback();
            }
        } finally {
            closeQuietly(s2, e2);
        }

        // 缺少 epoch sidecar 时由原子写入 chunk header 的 epoch 提供权威依据
        Files.deleteIfExists(Paths.get(root, "data3", mapName, "redo_epoch.meta"));
        AOTransactionEngine e3 = null;
        Storage s3 = null;
        try {
            e3 = newEngine(root + "/e3", "R16EpochE3", LogSyncService.LOG_SYNC_TYPE_INSTANT);
            s3 = openStorage(root + "/data3");
            Transaction t3 = e3.beginTransaction();
            try {
                TransactionMap<String, String> m3 = t3.openMap(mapName, s3);
                Object raw3 = m3.getRawMap();
                assertTrue("chunk header epoch must validate even without sidecar metadata",
                        validateEpoch(raw3, epoch, oldTid));
                assertFalse("chunk header epoch must reject mismatched epoch",
                        validateEpoch(raw3, epoch + 1, oldTid));
                assertTrue("legacy bare txid reload must still validate",
                        validateBare(raw3, oldTid));
                assertEquals("v", m3.get("k"));
            } finally {
                t3.rollback();
            }
        } finally {
            closeQuietly(s3, e3);
        }
    }

    @Test(timeout = 120000)
    public void epochAwareValidateConsistentAcrossMapsDuringRecovery() throws Exception {
        String root = joinDirs("aote", "r16_epoch_multimap");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String nameA = "R16_EPOCH_MA";
        String nameB = "R16_EPOCH_MB";
        long oldTid;
        long epoch;

        AOTransactionEngine e1 = null;
        Storage s1 = null;
        try {
            final AOTransactionEngine ee1 = newEngine(root + "/e1", "R16EpochMmE1",
                    LogSyncService.LOG_SYNC_TYPE_INSTANT);
            e1 = ee1;
            s1 = openStorage(root + "/data1");
            Transaction t = e1.beginTransaction();
            oldTid = t.getTransactionId();
            epoch = e1.getRedoEpoch();
            TransactionMap<String, String> mapA = t.openMap(nameA, s1);
            TransactionMap<String, String> mapB = t.openMap(nameB, s1);
            mapA.put("ka", "va");
            mapB.put("kb", "vb");
            t.commit();
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));
            assertTrue(waitUntil(5000,
                    () -> hasRedoBytes(mapA.getRawMap()) && hasRedoBytes(mapB.getRawMap())));
            assertTrue(validateEpoch(mapA.getRawMap(), epoch, oldTid));
            assertTrue(validateEpoch(mapB.getRawMap(), epoch, oldTid));
            assertFalse(validateEpoch(mapA.getRawMap(), epoch + 1, oldTid));
            assertFalse(validateEpoch(mapB.getRawMap(), epoch + 1, oldTid));
            // 在redo tail仍存在时复制，验证跨map epoch-aware校验驱动的恢复
            copyDir(Paths.get(root, "data1"), Paths.get(root, "data2"));
        } finally {
            closeQuietly(s1, e1);
        }

        AOTransactionEngine e2 = null;
        Storage s2 = null;
        try {
            e2 = newEngine(root + "/e2", "R16EpochMmE2", LogSyncService.LOG_SYNC_TYPE_INSTANT);
            s2 = openStorage(root + "/data2");
            Transaction t2 = e2.beginTransaction();
            try {
                TransactionMap<String, String> mapA = t2.openMap(nameA, s2);
                TransactionMap<String, String> mapB = t2.openMap(nameB, s2);
                assertTrue(validateEpoch(mapA.getRawMap(), epoch, oldTid));
                assertTrue(validateEpoch(mapB.getRawMap(), epoch, oldTid));
                assertFalse(validateEpoch(mapA.getRawMap(), epoch + 1, oldTid));
                assertFalse(validateEpoch(mapB.getRawMap(), epoch + 1, oldTid));
                e2.recover(mapA.getRawMap(), null);
                e2.recover(mapB.getRawMap(), null);
                assertEquals("va", mapA.get("ka"));
                assertEquals("vb", mapB.get("kb"));
            } finally {
                t2.rollback();
            }
        } finally {
            closeQuietly(s2, e2);
        }
    }
}
