/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.aote.SixteenthRoundSession;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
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
import com.lealone.test.TestBase;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionMap;
import com.lealone.transaction.aote.AOTransactionEngine;
import com.lealone.transaction.aote.log.LogSyncService;

/**
 * Round-16 watermark regressions:
 * (1) nextTransactionId must retry when restoreRedoWatermark advances the
 * local/global watermark after the candidate was published;
 * (2) real startup scanning (with the static process watermark reset) restores
 * from base_dir storage chunk/meta and abort sidecar;
 * (3) storage outside base_dir is restored via explicit registerStoragePath or
 * automatically when the first map of that storage root is opened.
 */
public class SixteenthRoundSessionWatermarkScanTest extends TestBase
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

    private static void setRedoEpoch(AOTransactionEngine engine, long epoch) throws Exception {
        Field f = AOTransactionEngine.class.getDeclaredField("redoEpoch");
        f.setAccessible(true);
        ((AtomicLong) f.get(engine)).set(epoch);
    }

    @Test(timeout = 60000)
    public void concurrentRestoreRedoWatermarkForcesAllocationRetry() throws Exception {
        String root = joinDirs("aote", "r16_watermark_race");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        AOTransactionEngine e1 = null;
        try {
            AOTransactionEngine.resetGlobalTransactionIdWatermark(0);
            e1 = newEngine(root + "/e1", "R16WmRaceE1",
                    LogSyncService.LOG_SYNC_TYPE_INSTANT);
            AOTransactionEngine.resetGlobalTransactionIdWatermark(0);

            Field lockField = AOTransactionEngine.class.getDeclaredField("transactionIdLock");
            lockField.setAccessible(true);
            final Object lock = lockField.get(e1);
            final AOTransactionEngine engine = e1;
            final long restored = 1_000_000L;
            final AtomicLong result = new AtomicLong(-1);
            final Throwable[] failure = new Throwable[1];
            final Thread alloc = new Thread(() -> {
                try {
                    result.set(engine.nextTransactionId());
                } catch (Throwable t) {
                    failure[0] = t;
                }
            }, "r16-alloc-race");
            alloc.setDaemon(true);

            synchronized (lock) {
                alloc.start();
                assertTrue("candidate txid must be published",
                        waitUntil(5000,
                                () -> AOTransactionEngine.getGlobalTransactionIdWatermark() >= 1));
                // 分配线程已发布候选tid，正阻塞在最终确认的transactionIdLock上
                Thread.sleep(20);
                assertTrue("allocator should be waiting at final validation", alloc.isAlive());
                engine.restoreRedoWatermark(restored, 0); // 同线程重入
                Thread.sleep(20);
                assertTrue("allocator must still be waiting while lock is held", alloc.isAlive());
            }
            alloc.join(5000);
            assertFalse("allocator hung after restore", alloc.isAlive());
            if (failure[0] != null)
                throw new AssertionError("allocation failed: " + failure[0], failure[0]);
            assertTrue("allocated tid=" + result.get() + " must be > restored watermark "
                    + restored, result.get() > restored);

            // 并发压力下同一进程水位必须保持唯一且单调高于恢复水位
            final int threads = 4;
            final int perThread = 50;
            final Set<Long> tids = Collections.synchronizedSet(new HashSet<Long>());
            final List<Throwable> errors = Collections
                    .synchronizedList(new ArrayList<Throwable>());
            final CountDownLatch done = new CountDownLatch(threads);
            for (int i = 0; i < threads; i++) {
                Thread th = new Thread(() -> {
                    try {
                        for (int j = 0; j < perThread; j++) {
                            long tid = engine.nextTransactionId();
                            if (tid <= restored)
                                errors.add(new AssertionError(
                                        "tid " + tid + " <= restored " + restored));
                            if (!tids.add(tid))
                                errors.add(new AssertionError("duplicate tid " + tid));
                        }
                    } catch (Throwable t) {
                        errors.add(t);
                    } finally {
                        done.countDown();
                    }
                }, "r16-alloc-stress-" + i);
                th.setDaemon(true);
                th.start();
            }
            assertTrue("allocators must finish", done.await(30, TimeUnit.SECONDS));
            if (!errors.isEmpty())
                throw new AssertionError("concurrent allocation failed: " + errors.get(0),
                        errors.get(0));
            assertEquals(threads * perThread, tids.size());
        } finally {
            closeQuietly(null, e1);
        }
    }

    @Test(timeout = 120000)
    public void startupScanRestoresWatermarkFromBaseDirStorageAndSidecar() throws Exception {
        String root = joinDirs("aote", "r16_scan_base");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String mapName = "R16_BASE_SCAN";
        long oldTid;
        long oldEpoch = 9L;
        AOTransactionEngine e1 = null;
        Storage s1 = null;
        try {
            AOTransactionEngine.resetGlobalTransactionIdWatermark(0);
            final AOTransactionEngine ee1 = newEngine(root + "/e1", "R16BaseScanE1",
                    LogSyncService.LOG_SYNC_TYPE_INSTANT);
            e1 = ee1;
            setRedoEpoch(e1, oldEpoch);
            // storage放base_dir之下，验证启动扫描真正扫到chunk header/meta/sidecar
            s1 = openStorage(root + "/e1/storage");
            Transaction t = e1.beginTransaction();
            oldTid = t.getTransactionId();
            TransactionMap<String, String> map = t.openMap(mapName, s1);
            map.put("k", "v");
            t.commit();
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));
        } finally {
            closeQuietly(s1, e1);
        }
        Path mapDir = Paths.get(root, "e1", "storage", mapName);
        assertTrue("chunk save must persist epoch metadata",
                Files.isRegularFile(mapDir.resolve("redo_epoch.meta")));

        // 1) 不重置静态全局水位也能掩盖问题，这里重置后验证chunk/meta真实扫描
        AOTransactionEngine.resetGlobalTransactionIdWatermark(0);
        AOTransactionEngine e2 = null;
        try {
            e2 = newEngine(root + "/e1", "R16BaseScanE2",
                    LogSyncService.LOG_SYNC_TYPE_INSTANT);
            Transaction beforeOpen = e2.beginTransaction();
            long tid = beforeOpen.getTransactionId();
            assertTrue("startup scan must restore chunk/meta watermark: tid=" + tid
                    + ", oldTid=" + oldTid + ", oldEpoch=" + oldEpoch,
                    tid > oldTid && tid > oldEpoch);
            beforeOpen.rollback();
        } finally {
            closeQuietly(null, e2);
        }

        // 2) 写入sidecar高水位marker，重置全局水位后验证启动扫描确实读取sidecar
        Files.createDirectories(mapDir);
        Files.write(mapDir.resolve("redo_abort.markers"),
                (oldEpoch + ":500\n").getBytes(StandardCharsets.US_ASCII));
        AOTransactionEngine.resetGlobalTransactionIdWatermark(0);
        AOTransactionEngine e3 = null;
        try {
            e3 = newEngine(root + "/e1", "R16BaseScanE3",
                    LogSyncService.LOG_SYNC_TYPE_INSTANT);
            Transaction beforeOpen = e3.beginTransaction();
            long tid = beforeOpen.getTransactionId();
            assertTrue("startup scan must restore sidecar watermark: tid=" + tid,
                    tid > 500L);
            beforeOpen.rollback();
        } finally {
            closeQuietly(null, e3);
        }
    }

    @Test(timeout = 120000)
    public void externalStorageRequiresRegistrationOrOpenMapRootScan() throws Exception {
        String root = joinDirs("aote", "r16_scan_external");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String ext = root + "/extdata";
        long oldTid;
        long oldEpoch = 5L;
        AOTransactionEngine e1 = null;
        Storage s1 = null;
        try {
            AOTransactionEngine.resetGlobalTransactionIdWatermark(0);
            final AOTransactionEngine ee1 = newEngine(root + "/e1", "R16ExtScanE1",
                    LogSyncService.LOG_SYNC_TYPE_INSTANT);
            e1 = ee1;
            setRedoEpoch(e1, oldEpoch);
            s1 = openStorage(ext); // 位于base_dir之外
            Transaction t = e1.beginTransaction();
            oldTid = t.getTransactionId();
            TransactionMap<String, String> map = t.openMap("R16_EXT_SCAN", s1);
            map.put("k", "v");
            t.commit();
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));
            closeQuietly(s1, e1);
            s1 = null;
            e1 = null;

            AOTransactionEngine.resetGlobalTransactionIdWatermark(0);
            AOTransactionEngine e2 = null;
            try {
                e2 = newEngine(root + "/e2", "R16ExtScanE2",
                        LogSyncService.LOG_SYNC_TYPE_INSTANT);
                Transaction low = e2.beginTransaction();
                long lowTid = low.getTransactionId();
                low.rollback();
                assertTrue("unregistered external storage cannot be known yet: low=" + lowTid,
                        lowTid <= oldTid);
                e2.registerStoragePath(ext);
                Transaction high = e2.beginTransaction();
                long highTid = high.getTransactionId();
                high.rollback();
                long floor = Math.max(oldTid, oldEpoch);
                assertTrue("registerStoragePath must restore external storage watermark: high="
                        + highTid + ", floor=" + floor, highTid > floor);
            } finally {
                closeQuietly(null, e2);
            }
        } finally {
            closeQuietly(s1, e1);
        }

        // 打开storage中任意一个map后应自动登记整个storage根目录，扫描其他map的marker
        String multiRoot = root + "/extroot";
        AOTransactionEngine m1 = null;
        Storage ms1 = null;
        try {
            AOTransactionEngine.resetGlobalTransactionIdWatermark(0);
            final AOTransactionEngine mm1 = newEngine(root + "/me1", "R16AutoScanE1",
                    LogSyncService.LOG_SYNC_TYPE_INSTANT);
            m1 = mm1;
            setRedoEpoch(m1, 7L);
            ms1 = openStorage(multiRoot);
            Transaction t = m1.beginTransaction();
            TransactionMap<String, String> map = t.openMap("R16_AUTO_A", ms1);
            map.put("a", "1");
            t.commit();
            assertTrue(waitUntil(5000, () -> allCountsZero(mm1)));
        } finally {
            closeQuietly(ms1, m1);
        }
        Path otherDir = Paths.get(multiRoot, "R16_AUTO_OTHER");
        Files.createDirectories(otherDir);
        Files.write(otherDir.resolve("redo_abort.markers"),
                "7:777\n".getBytes(StandardCharsets.US_ASCII));
        copyDir(Paths.get(multiRoot), Paths.get(root, "extroot2"));

        AOTransactionEngine e3 = null;
        Storage s3 = null;
        try {
            AOTransactionEngine.resetGlobalTransactionIdWatermark(0);
            e3 = newEngine(root + "/e3", "R16AutoScanE3",
                    LogSyncService.LOG_SYNC_TYPE_INSTANT);
            s3 = openStorage(root + "/extroot2");
            Transaction tOpen = e3.beginTransaction();
            TransactionMap<String, String> map = tOpen.openMap("R16_AUTO_A", s3);
            assertEquals("1", map.get("a"));
            Transaction after = e3.beginTransaction();
            long tid = after.getTransactionId();
            after.rollback();
            assertTrue("openMap must register the whole storage root and scan other map marker: tid="
                    + tid, tid > 777L);
            tOpen.rollback();
        } finally {
            closeQuietly(s3, e3);
        }
    }
}
