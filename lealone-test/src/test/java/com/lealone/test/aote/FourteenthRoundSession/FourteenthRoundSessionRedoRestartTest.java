/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.aote.FourteenthRoundSession;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import org.junit.Test;

import com.lealone.storage.Storage;
import com.lealone.storage.StorageBuilder;
import com.lealone.storage.StorageEngine;
import com.lealone.storage.StorageMap;
import com.lealone.storage.StorageMap.RedoLogBuffer;
import com.lealone.test.TestBase;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionMap;
import com.lealone.transaction.aote.AOTransaction;
import com.lealone.transaction.aote.AOTransactionEngine;
import com.lealone.transaction.aote.log.LogSyncService;

/**
 * Round-14 Phase A redo/abort regressions:
 * (1) after restart the transaction id/commit timestamp watermark is restored
 * from chunk headers/redo (including abort markers), and redo records plus
 * abort markers carry a run epoch so an old abort marker can never skip a new
 * run's committed transaction even when a txId would be reused;
 * (2) rollback after an Instant asyncCommit was already enqueued must not let
 * redo save/fsync the rolled back transaction, and must append an abort marker
 * so restart recovery skips it;
 * (3) an abort marker write/sync failure on one map (multi-map partial failure)
 * falls back to a durable sidecar marker so recovery still skips the failed
 * transaction on every map instead of silently replaying it.
 */
public class FourteenthRoundSessionRedoRestartTest extends TestBase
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

    private static AOTransactionEngine newEngine(String baseDir, String plugin, String syncType,
            int schedulerCount) {
        // 默认SchedulerFactory在进程内跨engine复用，LogSyncService的waitingSchedulers
        // 数组长度必须与factory实际scheduler数一致；同时保证至少4个scheduler以便
        // 多map场景拥有>=2个redo service。不要修改/重建全局默认factory，避免影响
        // 同一JVM中其他测试或已打开的Database。
        com.lealone.db.scheduler.SchedulerFactory existing = com.lealone.db.scheduler.SchedulerFactory
                .getDefaultSchedulerFactory();
        int effectiveSchedulerCount = existing != null
                ? Math.max(4, existing.getSchedulerCount())
                : Math.max(4, schedulerCount);
        Map<String, String> config = new HashMap<>();
        config.put("base_dir", baseDir);
        config.put("redo_log_dir", "redo_log");
        config.put("log_sync_type", syncType);
        config.put("log_sync_service_loop_interval", "10");
        // 禁止后台自动checkpoint在测试做目录快照时写chunk导致copyDir竞争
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

    private static boolean waitUntil(long timeoutMillis, BooleanSupplier condition)
            throws InterruptedException {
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

    private static Object redoBufferLock(AOTransactionEngine engine, int serviceIndex)
            throws Exception {
        Field f = LogSyncService.class.getDeclaredField("redoLog");
        f.setAccessible(true);
        Object redoLog = f.get(engine.getLogSyncServices()[serviceIndex]);
        Field lockField = redoLog.getClass().getDeclaredField("redoBufferLock");
        lockField.setAccessible(true);
        return lockField.get(redoLog);
    }

    private static final class MapSelection {
        Transaction transaction;
        String nameA;
        String nameB;
        TransactionMap<String, String> a;
        TransactionMap<String, String> b;
        int idxA;
        int idxB;
    }

    private static MapSelection openDistinctMaps(AOTransactionEngine engine, Storage storage,
            Transaction transaction, String prefix) {
        MapSelection s = new MapSelection();
        s.transaction = transaction;
        for (int i = 0; i < 8; i++) {
            String name = prefix + "_" + i;
            TransactionMap<String, String> map = transaction.openMap(name, storage);
            int idx = map.getRawMap().getRedoLogServiceIndex();
            if (s.a == null) {
                s.a = map;
                s.nameA = name;
                s.idxA = idx;
            } else if (idx != s.idxA) {
                s.b = map;
                s.nameB = name;
                s.idxB = idx;
                break;
            }
        }
        assertNotNull("could not open first map", s.a);
        assertNotNull("could not open map on different redo service", s.b);
        return s;
    }

    private static final class RecoveredMap {
        final Transaction transaction;
        final TransactionMap<String, String> map;

        RecoveredMap(Transaction transaction, TransactionMap<String, String> map) {
            this.transaction = transaction;
            this.map = map;
        }
    }

    private static RecoveredMap openAndRecover(AOTransactionEngine engine, Storage storage,
            String mapName) {
        Transaction t = engine.beginTransaction();
        TransactionMap<String, String> map = t.openMap(mapName, storage);
        engine.recover(map.getRawMap(), null);
        return new RecoveredMap(t, map);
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

    @Test(timeout = 120000)
    public void abortMarkerTxIdEpochAndWatermarkSurviveMultipleRestarts() throws Exception {
        String root = joinDirs("aote", "r14_txid_epoch");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String mapName = "R14_TXID_EPOCH_MAP";

        long firstTid;
        long failedTid;
        AOTransactionEngine e1 = null;
        Storage s1 = null;
        try {
            final AOTransactionEngine ee1 = newEngine(root + "/e1", "R14TxEpochE1",
                    LogSyncService.LOG_SYNC_TYPE_INSTANT, SCHEDULER_COUNT);
            e1 = ee1;
            s1 = openStorage(root + "/data1");
            Transaction ok = e1.beginTransaction();
            firstTid = ok.getTransactionId();
            ok.openMap(mapName, s1).put("ok", "vok");
            ok.commit();
            assertTrue(ok.isClosed());
            assertEquals(1, ok.getStatus(-1));
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));

            Transaction fail = e1.beginTransaction();
            failedTid = fail.getTransactionId();
            assertTrue("failed tx must have a higher txId than first tx",
                    failedTid > firstTid);
            fail.openMap(mapName, s1).put("fail", "bad");
            fail.addCommitListener(() -> {
                throw new RuntimeException("r14 txid reuse abort failure");
            });
            Throwable failure = null;
            try {
                fail.commit();
            } catch (Throwable t) {
                failure = t;
            }
            assertNotNull(failure);
            assertTrue(fail.isClosed());
            assertEquals(-1, fail.getStatus(-1));
            assertFalse("rolled back tx must report isCommitted=false",
                    ((AOTransaction) fail).isCommitted());
            assertEquals("rolled back tx must clear commitTimestamp", 0L,
                    fail.getCommitTimestamp());
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));
            copyDir(Paths.get(root, "data1"), Paths.get(root, "data2"));
        } finally {
            closeQuietly(s1, e1);
        }

        long maxOld = Math.max(firstTid, failedTid);
        long lastNewTid = 0;
        AOTransactionEngine e2 = null;
        Storage s2 = null;
        try {
            final AOTransactionEngine ee2 = newEngine(root + "/e2", "R14TxEpochE2",
                    LogSyncService.LOG_SYNC_TYPE_INSTANT, SCHEDULER_COUNT);
            e2 = ee2;
            s2 = openStorage(root + "/data2");
            Transaction check = e2.beginTransaction();
            TransactionMap<String, String> map2 = check.openMap(mapName, s2);
            e2.recover(map2.getRawMap(), null);
            try {
                assertNull("aborted transaction must not be replayed", map2.get("fail"));
                assertEquals("vok", map2.get("ok"));
            } finally {
                check.rollback();
            }

            // 即使旧run有txId=failedTid的abort marker，新run必须从旧水位之后
            // 分配txId/commitTimestamp，并且epoch不同，绝对不能复用旧txId。
            for (int i = 1; i <= 3; i++) {
                Transaction t = e2.beginTransaction();
                long tid = t.getTransactionId();
                assertTrue("new txId " + tid + " must be greater than restored watermark "
                        + maxOld, tid > maxOld);
                assertTrue("new txId must not reuse aborted txId", tid != failedTid);
                t.openMap(mapName, s2).put("new" + i, "v" + i);
                t.commit();
                assertTrue(t.isClosed());
                assertEquals(1, t.getStatus(-1));
                lastNewTid = tid;
                assertTrue(waitUntil(5000, () -> allCountsZero(ee2)));
            }
            copyDir(Paths.get(root, "data2"), Paths.get(root, "data3"));
        } finally {
            closeQuietly(s2, e2);
        }

        AOTransactionEngine e3 = null;
        Storage s3 = null;
        try {
            e3 = newEngine(root + "/e3", "R14TxEpochE3", LogSyncService.LOG_SYNC_TYPE_INSTANT, SCHEDULER_COUNT);
            s3 = openStorage(root + "/data3");
            RecoveredMap recovered = openAndRecover(e3, s3, mapName);
            TransactionMap<String, String> map3 = recovered.map;
            try {
                assertNull("failed row must stay gone after second restart", map3.get("fail"));
                assertEquals("vok", map3.get("ok"));
                assertEquals("v1", map3.get("new1"));
                assertEquals("v2", map3.get("new2"));
                assertEquals("v3", map3.get("new3"));
            } finally {
                recovered.transaction.rollback();
            }
            Transaction next = e3.beginTransaction();
            assertTrue("restart must also restore txId watermark above " + lastNewTid,
                    next.getTransactionId() > lastNewTid);
            next.rollback();
        } finally {
            closeQuietly(s3, e3);
        }
    }

    @Test(timeout = 120000)
    public void rollbackAfterInstantAsyncCommitAppendsAbortMarkerAndSkipsRecovery()
            throws Exception {
        String root = joinDirs("aote", "r14_async_rollback");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String mapName = "R14_ASYNC_ROLLBACK_MAP";

        AOTransactionEngine e1 = null;
        Storage s1 = null;
        try {
            final AOTransactionEngine ee1 = newEngine(root + "/e1", "R14AsyncRbE1",
                    LogSyncService.LOG_SYNC_TYPE_INSTANT, SCHEDULER_COUNT);
            e1 = ee1;
            s1 = openStorage(root + "/data1");
            Transaction setup = e1.beginTransaction();
            setup.openMap(mapName, s1).put("keep", "vkeep");
            setup.commit();
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));

            final Transaction t = e1.beginTransaction();
            TransactionMap<String, String> map = t.openMap(mapName, s1);
            map.put("rolled", "should_not_replay");
            int idx = map.getRawMap().getRedoLogServiceIndex();
            final CountDownLatch asyncDone = new CountDownLatch(1);
            final AtomicReference<Throwable> asyncError = new AtomicReference<>();
            final AtomicInteger successRuns = new AtomicInteger();
            final Object lock = redoBufferLock(e1, idx);

            Thread rollbackThread = new Thread(() -> t.rollback(), "r14-async-rollback");
            rollbackThread.setDaemon(true);
            // 持有redoBufferLock阻止save写redo，保证asyncCommit只入队而未提交，
            // 此时调用rollback一定能命中"redo已入队但事务未提交"的路径。
            synchronized (lock) {
                t.asyncCommit(() -> successRuns.incrementAndGet(), e -> {
                    asyncError.set(e);
                    asyncDone.countDown();
                });
                rollbackThread.start();
                assertTrue("rollback thread should block on redo buffer lock",
                        waitUntil(5000, () -> rollbackThread.isAlive()));
                Thread.sleep(100);
            }
            rollbackThread.join(15000);
            assertFalse("rollback thread hung", rollbackThread.isAlive());
            assertTrue("async commit completion callback must not hang",
                    asyncDone.await(15, TimeUnit.SECONDS));
            assertNotNull("rolled back async commit must report failure callback",
                    asyncError.get());
            assertEquals("success callback must not run for rolled back tx", 0,
                    successRuns.get());
            assertTrue(t.isClosed());
            assertEquals(-1, t.getStatus(-1));
            assertFalse(((AOTransaction) t).isCommitted());
            assertEquals(0L, t.getCommitTimestamp());
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));

            Transaction check = e1.beginTransaction();
            try {
                TransactionMap<String, String> cm = check.openMap(mapName, s1);
                assertNull("rolled back row must not be visible in memory", cm.get("rolled"));
                assertEquals("vkeep", cm.get("keep"));
            } finally {
                check.rollback();
            }
            copyDir(Paths.get(root, "data1"), Paths.get(root, "data2"));
        } finally {
            closeQuietly(s1, e1);
        }

        AOTransactionEngine e2 = null;
        Storage s2 = null;
        try {
            e2 = newEngine(root + "/e2", "R14AsyncRbE2", LogSyncService.LOG_SYNC_TYPE_INSTANT, SCHEDULER_COUNT);
            s2 = openStorage(root + "/data2");
            RecoveredMap recovered = openAndRecover(e2, s2, mapName);
            TransactionMap<String, String> map2 = recovered.map;
            try {
                assertNull("restart must skip rolled back async tx redo", map2.get("rolled"));
                assertEquals("vkeep", map2.get("keep"));
            } finally {
                recovered.transaction.rollback();
            }
        } finally {
            closeQuietly(s2, e2);
        }
    }

    private static final class FailingRedoLogBuffer extends RedoLogBuffer {
        FailingRedoLogBuffer(StorageMap<?, ?> map) {
            super(map);
        }

        @Override
        public int writeRedoLog() {
            throw new RuntimeException("r14 injected abort marker redo write failure");
        }

        @Override
        public void sync() {
            throw new RuntimeException("r14 injected abort marker redo sync failure");
        }
    }

    private static void replaceRedoLogBuffer(TransactionMap<String, String> map,
            RedoLogBuffer replacement) throws Exception {
        StorageMap<?, ?> raw = map.getRawMap();
        Field f = raw.getClass().getDeclaredField("redoLogBuffer");
        f.setAccessible(true);
        f.set(raw, replacement);
    }

    @Test(timeout = 120000)
    public void multiMapAbortMarkerWriteFailureFallsBackToSidecarAndSkipsRecovery()
            throws Exception {
        String root = joinDirs("aote", "r14_marker_fallback");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String prefix = "R14_MARKER_FB";

        String nameA;
        String nameB;
        AOTransactionEngine e1 = null;
        Storage s1 = null;
        try {
            final AOTransactionEngine ee1 = newEngine(root + "/e1", "R14MarkerFbE1",
                    LogSyncService.LOG_SYNC_TYPE_INSTANT, SCHEDULER_COUNT);
            e1 = ee1;
            s1 = openStorage(root + "/data1");
            Transaction setup = e1.beginTransaction();
            MapSelection sel = openDistinctMaps(e1, s1, setup, prefix);
            nameA = sel.nameA;
            nameB = sel.nameB;
            sel.a.put("ok", "vokA");
            sel.b.put("ok", "vokB");
            setup.commit();
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));

            Transaction fail = e1.beginTransaction();
            TransactionMap<String, String> fa = fail.openMap(nameA, s1);
            final TransactionMap<String, String> fb = fail.openMap(nameB, s1);
            fa.put("fail", "badA");
            fb.put("fail", "badB");
            fail.addCommitListener(() -> {
                try {
                    // 模拟commitListener失败后map B的abort marker redo写入失败，
                    // map A仍然能正常写redo abort marker，验证多map部分失败回退。
                    replaceRedoLogBuffer(fb, new FailingRedoLogBuffer(fb.getRawMap()));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                throw new RuntimeException("r14 marker fallback commit failure");
            });
            Throwable failure = null;
            try {
                fail.commit();
            } catch (Throwable t) {
                failure = t;
            }
            assertNotNull(failure);
            assertTrue(fail.isClosed());
            assertEquals(-1, fail.getStatus(-1));
            assertFalse(((AOTransaction) fail).isCommitted());
            assertEquals(0L, fail.getCommitTimestamp());
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));

            File sidecar = new File(new File(root, "data1"), nameB + File.separator
                    + "redo_abort.markers");
            assertTrue("failed redo abort marker must fall back to sidecar file: " + sidecar,
                    sidecar.isFile() && sidecar.length() > 0);
            copyDir(Paths.get(root, "data1"), Paths.get(root, "data2"));
        } finally {
            closeQuietly(s1, e1);
        }

        AOTransactionEngine e2 = null;
        Storage s2 = null;
        try {
            final AOTransactionEngine ee2 = newEngine(root + "/e2", "R14MarkerFbE2",
                    LogSyncService.LOG_SYNC_TYPE_INSTANT, SCHEDULER_COUNT);
            e2 = ee2;
            s2 = openStorage(root + "/data2");
            Transaction check = e2.beginTransaction();
            TransactionMap<String, String> ma = check.openMap(nameA, s2);
            TransactionMap<String, String> mb = check.openMap(nameB, s2);
            e2.recover(ma.getRawMap(), null);
            e2.recover(mb.getRawMap(), null);
            try {
                assertNull("map A aborted record must be skipped", ma.get("fail"));
                assertNull("map B aborted record must be skipped via sidecar", mb.get("fail"));
                assertEquals("vokA", ma.get("ok"));
                assertEquals("vokB", mb.get("ok"));
            } finally {
                check.rollback();
            }
        } finally {
            closeQuietly(s2, e2);
        }
    }

    @Test(timeout = 120000)
    public void clearIdleBuffersConcurrentWithFailedCommitsDoesNotLoseAbortMarkers()
            throws Exception {
        String root = joinDirs("aote", "r14_idle_clear");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String mapName = "R14_IDLE_CLEAR_MAP";

        AOTransactionEngine e1 = null;
        Storage s1 = null;
        try {
            Map<String, String> config = new HashMap<>();
            config.put("base_dir", root + "/e1");
            config.put("redo_log_dir", "redo_log");
            config.put("log_sync_type", LogSyncService.LOG_SYNC_TYPE_INSTANT);
            config.put("log_sync_service_loop_interval", "10");
            config.put("checkpoint_period", "31536000000");
            config.put("checkpoint_service_loop_interval", "31536000000");
            config.put("redo_log_buffer_max_idle_time", "0");
            config.put("embedded", "true");
            com.lealone.db.scheduler.SchedulerFactory existingFactory = com.lealone.db.scheduler.SchedulerFactory
                    .getDefaultSchedulerFactory();
            config.put("scheduler_count", String.valueOf(existingFactory != null
                    ? Math.max(4, existingFactory.getSchedulerCount()) : SCHEDULER_COUNT));
            config.put("plugin_name", "R14IdleClearE1");
            e1 = new AOTransactionEngine();
            e1.init(config);
            s1 = openStorage(root + "/data1");

            final AOTransactionEngine engineRef = e1;
            final AtomicBoolean stopClear = new AtomicBoolean();
            Thread clearer = new Thread(() -> {
                while (!stopClear.get()) {
                    engineRef.getLogSyncService().getRedoLog()
                            .clearIdleBuffers(System.currentTimeMillis() + 1000);
                    Thread.yield();
                }
            }, "r14-idle-clearer");
            clearer.setDaemon(true);
            clearer.start();
            try {
                for (int i = 0; i < 12; i++) {
                    Transaction ok = e1.beginTransaction();
                    ok.openMap(mapName, s1).put("ok" + i, "v" + i);
                    ok.commit();
                    Transaction fail = e1.beginTransaction();
                    fail.openMap(mapName, s1).put("fail" + i, "bad");
                    fail.addCommitListener(() -> {
                        throw new RuntimeException("r14 idle clear fail " + "x");
                    });
                    try {
                        fail.commit();
                    } catch (Throwable expected) {
                    }
                    assertTrue(fail.isClosed());
                    assertEquals(-1, fail.getStatus(-1));
                }
                assertTrue(waitUntil(5000, () -> allCountsZero(engineRef)));
            } finally {
                stopClear.set(true);
                clearer.join(5000);
            }
            copyDir(Paths.get(root, "data1"), Paths.get(root, "data2"));
        } finally {
            closeQuietly(s1, e1);
        }

        AOTransactionEngine e2 = null;
        Storage s2 = null;
        try {
            e2 = newEngine(root + "/e2", "R14IdleClearE2", LogSyncService.LOG_SYNC_TYPE_INSTANT, SCHEDULER_COUNT);
            s2 = openStorage(root + "/data2");
            RecoveredMap recovered = openAndRecover(e2, s2, mapName);
            TransactionMap<String, String> map2 = recovered.map;
            try {
                for (int i = 0; i < 12; i++) {
                    assertEquals("v" + i, map2.get("ok" + i));
                    assertNull("failed row " + i + " must not be replayed",
                            map2.get("fail" + i));
                }
            } finally {
                recovered.transaction.rollback();
            }
        } finally {
            closeQuietly(s2, e2);
        }
    }
}
