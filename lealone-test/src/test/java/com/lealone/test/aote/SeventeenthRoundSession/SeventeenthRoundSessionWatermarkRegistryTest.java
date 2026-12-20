/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.aote.SeventeenthRoundSession;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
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
import com.lealone.transaction.aote.log.RedoLog;

/**
 * Round-17 session integration regressions:
 * (1) nextTransactionId must be strictly greater than the restored tx/epoch
 * watermark even when a concurrent restore equals the published candidate;
 * (2) registerStoragePath only records a path after a successful scan, retries
 * after failure, avoids duplicate base_dir registration and stays bounded;
 * (3) sidecarNextCompactAt is cleaned when a map is cleared/removed.
 */
public class SeventeenthRoundSessionWatermarkRegistryTest extends TestBase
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

    private static AOTransactionEngine newEngine(String baseDir, String plugin) {
        com.lealone.db.scheduler.SchedulerFactory existing = com.lealone.db.scheduler.SchedulerFactory
                .getDefaultSchedulerFactory();
        int effectiveSchedulerCount = existing != null
                ? Math.max(4, existing.getSchedulerCount())
                : SCHEDULER_COUNT;
        Map<String, String> config = new HashMap<>();
        config.put("base_dir", baseDir);
        config.put("redo_log_dir", "redo_log");
        config.put("log_sync_type", LogSyncService.LOG_SYNC_TYPE_INSTANT);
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

    @SuppressWarnings("unchecked")
    private static Map<String, Boolean> storagePaths(AOTransactionEngine engine) throws Exception {
        Field f = AOTransactionEngine.class.getDeclaredField("storagePaths");
        f.setAccessible(true);
        return (Map<String, Boolean>) f.get(engine);
    }

    private static boolean isRegistered(AOTransactionEngine engine, String path) throws Exception {
        String canonical = new java.io.File(path).getCanonicalPath();
        synchronized (engine) {
            return storagePaths(engine).containsKey(canonical);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Long> sidecarCompactMap() throws Exception {
        Field f = RedoLog.class.getDeclaredField("sidecarNextCompactAt");
        f.setAccessible(true);
        return (Map<String, Long>) f.get(null);
    }

    private static long allocateWhileRestoreHeld(AOTransactionEngine engine, long restoreTx,
            long restoreEpoch) throws Exception {
        Field lockField = AOTransactionEngine.class.getDeclaredField("transactionIdLock");
        lockField.setAccessible(true);
        final Object lock = lockField.get(engine);
        final AtomicLong result = new AtomicLong(-1);
        final Throwable[] failure = new Throwable[1];
        final Thread alloc = new Thread(() -> {
            try {
                result.set(engine.nextTransactionId());
            } catch (Throwable t) {
                failure[0] = t;
            }
        }, "r17-alloc-race");
        alloc.setDaemon(true);
        synchronized (lock) {
            alloc.start();
            assertTrue("candidate txid must be published before final confirm",
                    waitUntil(5000,
                            () -> AOTransactionEngine.getGlobalTransactionIdWatermark() >= 1));
            Thread.sleep(20);
            assertTrue("allocator should wait at final validation", alloc.isAlive());
            engine.restoreRedoWatermark(restoreTx, restoreEpoch);
        }
        alloc.join(5000);
        assertFalse("allocator hung", alloc.isAlive());
        if (failure[0] != null)
            throw new AssertionError("allocation failed", failure[0]);
        return result.get();
    }

    @Test(timeout = 60000)
    public void watermarkEqualityEqualityAndEpochRestoreAreStrict() throws Exception {
        AOTransactionEngine.resetGlobalTransactionIdWatermark(0);
        AOTransactionEngine e1 = new AOTransactionEngine();
        long tid1 = allocateWhileRestoreHeld(e1, 1, 0);
        assertTrue("tid must be strictly greater than restored tx watermark: " + tid1, tid1 > 1);

        AOTransactionEngine.resetGlobalTransactionIdWatermark(0);
        AOTransactionEngine e2 = new AOTransactionEngine();
        long tid2 = allocateWhileRestoreHeld(e2, 0, 1);
        assertTrue("tid must be strictly greater than restored epoch watermark: " + tid2,
                tid2 > 1);

        // restore水位只能单调上升；较小值不能把水位降回去
        AOTransactionEngine.resetGlobalTransactionIdWatermark(0);
        AOTransactionEngine e3 = new AOTransactionEngine();
        e3.restoreRedoWatermark(100, 0);
        e3.restoreRedoWatermark(10, 0);
        long tid3 = e3.nextTransactionId();
        assertTrue("restored watermark must be monotonic: " + tid3, tid3 > 100);

        // 并发压力：唯一且都大于恢复水位
        final AOTransactionEngine engine = new AOTransactionEngine();
        engine.restoreRedoWatermark(5000, 5000);
        final int threads = 4;
        final int perThread = 100;
        final Set<Long> tids = Collections.synchronizedSet(new HashSet<Long>());
        final List<Throwable> errors = Collections.synchronizedList(new ArrayList<Throwable>());
        final CountDownLatch done = new CountDownLatch(threads);
        for (int i = 0; i < threads; i++) {
            Thread th = new Thread(() -> {
                try {
                    for (int j = 0; j < perThread; j++) {
                        long tid = engine.nextTransactionId();
                        if (tid <= 5000)
                            errors.add(new AssertionError("tid <= restored: " + tid));
                        if (!tids.add(tid))
                            errors.add(new AssertionError("duplicate tid: " + tid));
                    }
                } catch (Throwable t) {
                    errors.add(t);
                } finally {
                    done.countDown();
                }
            }, "r17-alloc-stress-" + i);
            th.setDaemon(true);
            th.start();
        }
        assertTrue("allocators must finish", done.await(30, TimeUnit.SECONDS));
        if (!errors.isEmpty())
            throw new AssertionError("concurrent allocation failed: " + errors.get(0),
                    errors.get(0));
        assertEquals(threads * perThread, tids.size());
    }

    @Test(timeout = 120000)
    public void registerStoragePathRetriesAfterFailureAndCleansUp() throws Exception {
        String root = joinDirs("aote", "r17_register_path");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String base = root + "/base";
        Files.createDirectories(Paths.get(base));
        AOTransactionEngine engine = null;
        Storage baseStorage = null;
        Storage extStorage = null;
        try {
            AOTransactionEngine.resetGlobalTransactionIdWatermark(0);
            engine = newEngine(base, "R17RegE1");

            // 1) scan失败(路径是普通文件)不能加入已处理集合；修复后可重试成功
            String ext = root + "/extretry";
            Files.write(Paths.get(ext), "not-a-dir".getBytes(StandardCharsets.US_ASCII));
            engine.registerStoragePath(ext);
            assertFalse("failed scan must not be marked as scanned", isRegistered(engine, ext));
            Files.delete(Paths.get(ext));
            Path extMap = Paths.get(ext, "R17_EXT_MAP");
            Files.createDirectories(extMap);
            Files.write(extMap.resolve("redo_abort.markers"),
                    "7:777\n".getBytes(StandardCharsets.US_ASCII));
            engine.registerStoragePath(ext);
            assertTrue("successful retry must be registered", isRegistered(engine, ext));
            long tid = engine.nextTransactionId();
            assertTrue("retried scan must restore external watermark: tid=" + tid, tid > 777);

            // 2) base_dir已初始扫描，afterStorageMapOpen打开其下storage不得重复登记子路径
            String baseStoragePath = base + "/storage";
            baseStorage = openStorage(baseStoragePath);
            Transaction t = engine.beginTransaction();
            TransactionMap<String, String> m = t.openMap("R17_BASE_MAP", baseStorage);
            m.put("k", "v");
            t.commit();
            String baseCanonical = new java.io.File(base).getCanonicalPath();
            String subCanonical = new java.io.File(baseStoragePath).getCanonicalPath();
            assertTrue("base_dir should be marked as scanned",
                    isRegistered(engine, baseCanonical));
            assertTrue("storage opened under base_dir must be scanned and registered",
                    isRegistered(engine, baseStoragePath));

            // 3) 外部storage关闭/移除map后清理已登记路径
            String extLive = root + "/extlive";
            extStorage = openStorage(extLive);
            Transaction t2 = engine.beginTransaction();
            TransactionMap<String, String> m2 = t2.openMap("R17_EXT_LIVE", extStorage);
            m2.put("a", "1");
            t2.commit();
            assertTrue(isRegistered(engine, extLive));
            extStorage.close();
            extStorage = null;
            assertFalse("external storage path must be cleaned after maps close",
                    isRegistered(engine, extLive));

            // 4) 大量登记时storagePaths保持有界
            Path dummies = Paths.get(root, "dummies");
            for (int i = 0; i < 300; i++) {
                Path d = dummies.resolve("d" + i);
                Files.createDirectories(d);
                engine.registerStoragePath(d.toString());
            }
            int size;
            synchronized (engine) {
                size = storagePaths(engine).size();
            }
            assertTrue("storagePaths must stay bounded, size=" + size, size <= 256);
        } finally {
            closeQuietly(baseStorage, null);
            closeQuietly(extStorage, null);
            closeQuietly(null, engine);
        }
    }

    @Test(timeout = 120000)
    public void sidecarNextCompactAtCleanedOnClearAndRemove() throws Exception {
        String root = joinDirs("aote", "r17_sidecar_cleanup");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        AOTransactionEngine engine = null;
        Storage storage = null;
        Path key1 = null;
        Path key2 = null;
        try {
            engine = newEngine(root + "/e1", "R17SidecarE1");
            storage = openStorage(root + "/data1");
            Transaction t = engine.beginTransaction();
            TransactionMap<String, String> map = t.openMap("R17_SIDECAR_CLEAR", storage);
            StorageMap<?, ?> raw = map.getRawMap();
            t.rollback();

            // 强制走sidecar fallback以填充sidecarNextCompactAt
            Field bufferField = raw.getClass().getDeclaredField("redoLogBuffer");
            bufferField.setAccessible(true);
            bufferField.set(raw, null);
            RedoLog redoLog = engine.getLogSyncService().getRedoLog();
            redoLog.appendAbortMarker(3L, 1000L, Collections.singletonList(raw));
            key1 = Paths.get(root, "data1", "R17_SIDECAR_CLEAR", "redo_abort.markers");
            assertTrue(Files.isRegularFile(key1));
            String key1Str = key1.toFile().getAbsolutePath();
            assertTrue("sidecar compact threshold entry should exist",
                    sidecarCompactMap().containsKey(key1Str));

            // AOTransactionMap.clear -> BTreeStorage.clear + cleanup static state
            map.clear();
            assertFalse("sidecar must be deleted by clear", Files.exists(key1));
            assertFalse("sidecarNextCompactAt entry must be cleaned by clear",
                    sidecarCompactMap().containsKey(key1Str));

            // map.remove()同样要清理
            Transaction t2 = engine.beginTransaction();
            TransactionMap<String, String> map2 = t2.openMap("R17_SIDECAR_REMOVE", storage);
            StorageMap<?, ?> raw2 = map2.getRawMap();
            t2.rollback();
            Field bufferField2 = raw2.getClass().getDeclaredField("redoLogBuffer");
            bufferField2.setAccessible(true);
            bufferField2.set(raw2, null);
            redoLog.appendAbortMarker(4L, 2000L, Collections.singletonList(raw2));
            key2 = Paths.get(root, "data1", "R17_SIDECAR_REMOVE", "redo_abort.markers");
            assertTrue(Files.isRegularFile(key2));
            String key2Str = key2.toFile().getAbsolutePath();
            assertTrue(sidecarCompactMap().containsKey(key2Str));
            map2.remove();
            assertFalse("map.remove must clean sidecarNextCompactAt entry",
                    sidecarCompactMap().containsKey(key2Str));
        } finally {
            closeQuietly(storage, engine);
        }
    }
}
