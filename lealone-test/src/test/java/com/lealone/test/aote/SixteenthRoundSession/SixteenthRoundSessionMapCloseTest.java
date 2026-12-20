/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.aote.SixteenthRoundSession;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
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
import com.lealone.storage.StorageMap.RedoLogBuffer;
import com.lealone.test.TestBase;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionMap;
import com.lealone.transaction.aote.AOTransaction;
import com.lealone.transaction.aote.AOTransactionEngine;
import com.lealone.transaction.aote.log.LogSyncService;

/**
 * Round-16 map-close regressions:
 * (1) closed StorageMap.writeRedoLog/sync must report failure instead of
 * silently skipping, and RedoLogBuffer must not clear/return success;
 * (2) if a map closes after appendAbortMarker's initial isClosed check (during
 * write or sync, or right after sync) the abort marker must fall back to the
 * fsynced sidecar so restart skips the failed transaction;
 * (3) a RedoLog.save write/sync failure must mark the PendingTransaction failed
 * (commit throws and rolls back) instead of silently setSynced.
 */
public class SixteenthRoundSessionMapCloseTest extends TestBase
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
        ByteBuffer b = raw.readRedoLog();
        return b != null && b.remaining() > 0;
    }

    private static void setBTreeStorageClosed(StorageMap<?, ?> rawMap) {
        try {
            Method get = rawMap.getClass().getMethod("getBTreeStorage");
            Object storage = get.invoke(rawMap);
            Field f = storage.getClass().getDeclaredField("closed");
            f.setAccessible(true);
            f.setBoolean(storage, true);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static void replaceRedoLogBuffer(StorageMap<?, ?> rawMap, RedoLogBuffer buffer) {
        try {
            Field f = rawMap.getClass().getDeclaredField("redoLogBuffer");
            f.setAccessible(true);
            f.set(rawMap, buffer);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static final class CloseOnWriteBuffer extends RedoLogBuffer {
        private final StorageMap<?, ?> rawMap;

        CloseOnWriteBuffer(StorageMap<?, ?> rawMap) {
            super(rawMap);
            this.rawMap = rawMap;
        }

        @Override
        public int writeRedoLog() {
            // 模拟appendAbortMarker初始isClosed检查通过之后、真正写redo之前map被关闭
            setBTreeStorageClosed(rawMap);
            return super.writeRedoLog();
        }
    }

    private static final class CloseAfterSyncBuffer extends RedoLogBuffer {
        private final StorageMap<?, ?> rawMap;

        CloseAfterSyncBuffer(StorageMap<?, ?> rawMap) {
            super(rawMap);
            this.rawMap = rawMap;
        }

        @Override
        public void sync() {
            super.sync();
            // 模拟sync成功返回之后map才关闭：appendAbortMarker必须复核closed并写sidecar
            setBTreeStorageClosed(rawMap);
        }
    }

    private static final class CloseBeforeSyncBuffer extends RedoLogBuffer {
        private final StorageMap<?, ?> rawMap;

        CloseBeforeSyncBuffer(StorageMap<?, ?> rawMap) {
            super(rawMap);
            this.rawMap = rawMap;
        }

        @Override
        public void sync() {
            // 模拟write已把redo写进chunk文件、sync前map被关闭：sync必须抛ERROR_CLOSED
            setBTreeStorageClosed(rawMap);
            super.sync();
        }
    }

    @Test(timeout = 60000)
    public void closedMapWriteAndSyncReportClosedError() throws Exception {
        String root = joinDirs("aote", "r16_closed_api");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        AOTransactionEngine e1 = null;
        Storage s1 = null;
        try {
            final AOTransactionEngine ee1 = newEngine(root + "/e1", "R16ClosedApiE1",
                    LogSyncService.LOG_SYNC_TYPE_INSTANT);
            e1 = ee1;
            s1 = openStorage(root + "/data1");
            Transaction t = e1.beginTransaction();
            TransactionMap<String, String> map = t.openMap("R16_CLOSED_API", s1);
            map.put("k", "v");
            t.commit();
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));
            StorageMap<?, ?> raw = (StorageMap<?, ?>) map.getRawMap();
            raw.close();
            try {
                raw.writeRedoLog(ByteBuffer.allocate(4));
                fail("closed map writeRedoLog must throw ERROR_CLOSED");
            } catch (RuntimeException e) {
                assertTrue("expected closed error, got: " + e,
                        String.valueOf(e.getMessage()).toLowerCase().contains("closed"));
            }
            try {
                raw.sync();
                fail("closed map sync must throw ERROR_CLOSED");
            } catch (RuntimeException e) {
                assertTrue("expected closed error, got: " + e,
                        String.valueOf(e.getMessage()).toLowerCase().contains("closed"));
            }
            RedoLogBuffer buffer = new RedoLogBuffer(raw);
            buffer.getLog().putInt(1);
            try {
                buffer.writeRedoLog();
                fail("RedoLogBuffer must not report success when map is closed");
            } catch (RuntimeException e) {
                assertTrue("expected closed error, got: " + e,
                        String.valueOf(e.getMessage()).toLowerCase().contains("closed"));
            }
        } finally {
            closeQuietly(s1, e1);
        }
    }

    private void runAbortMarkerCloseFallback(boolean closeAfterSync) throws Exception {
        String scenario = closeAfterSync ? "after_sync" : "on_write";
        String root = joinDirs("aote", "r16_abort_close_" + scenario);
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String mapName = "R16_ABORT_CLOSE_" + scenario.toUpperCase();
        AOTransactionEngine e1 = null;
        Storage s1 = null;
        long failTid;
        try {
            final AOTransactionEngine ee1 = newEngine(root + "/e1", "R16AbortCloseE1" + scenario,
                    LogSyncService.LOG_SYNC_TYPE_INSTANT);
            e1 = ee1;
            s1 = openStorage(root + "/data1");
            Transaction setup = e1.beginTransaction();
            TransactionMap<String, String> sm = setup.openMap(mapName, s1);
            sm.put("keep", "ok");
            setup.commit();
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));
            assertTrue(waitUntil(5000, () -> hasRedoBytes(sm.getRawMap())));

            Transaction fail = e1.beginTransaction();
            failTid = fail.getTransactionId();
            TransactionMap<String, String> fm = fail.openMap(mapName, s1);
            fm.put("bad", "should_not_replay");
            final StorageMap<?, ?> raw = (StorageMap<?, ?>) fm.getRawMap();
            fail.addCommitListener(() -> {
                RedoLogBuffer replacement = closeAfterSync
                        ? new CloseAfterSyncBuffer(raw)
                        : new CloseOnWriteBuffer(raw);
                replaceRedoLogBuffer(raw, replacement);
                throw new RuntimeException("injected commit side effect failure");
            });
            Throwable failure = null;
            try {
                fail.commit();
            } catch (Throwable t) {
                failure = t;
            }
            assertNotNull("commit must fail instead of silently dropping abort marker",
                    failure);
            assertTrue(fail.isClosed());
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));

            Path sidecar = Paths.get(root, "data1", mapName, "redo_abort.markers");
            assertTrue("abort sidecar must be written after map close", Files.isRegularFile(sidecar));
            String content = new String(Files.readAllBytes(sidecar), StandardCharsets.US_ASCII);
            assertTrue("sidecar must contain failed txid " + failTid + ", content=" + content,
                    content.contains(":" + failTid));
            copyDir(Paths.get(root, "data1"), Paths.get(root, "data2"));
        } finally {
            closeQuietly(s1, e1);
        }

        AOTransactionEngine e2 = null;
        Storage s2 = null;
        try {
            e2 = newEngine(root + "/e2", "R16AbortCloseE2" + scenario,
                    LogSyncService.LOG_SYNC_TYPE_INSTANT);
            s2 = openStorage(root + "/data2");
            Transaction t2 = e2.beginTransaction();
            try {
                TransactionMap<String, String> m2 = t2.openMap(mapName, s2);
                e2.recover(m2.getRawMap(), null);
                assertNull("failed tx redo must not replay after map close", m2.get("bad"));
                assertEquals("ok", m2.get("keep"));
            } finally {
                t2.rollback();
            }
        } finally {
            closeQuietly(s2, e2);
        }
    }

    @Test(timeout = 120000)
    public void abortMarkerFallsBackWhenMapClosesAfterCheckOnWrite() throws Exception {
        runAbortMarkerCloseFallback(false);
    }

    @Test(timeout = 120000)
    public void abortMarkerFallsBackWhenMapClosesRightAfterSync() throws Exception {
        runAbortMarkerCloseFallback(true);
    }

    private void runSaveFailureFallback(boolean failOnSync) throws Exception {
        String scenario = failOnSync ? "sync" : "write";
        String root = joinDirs("aote", "r16_save_failure_" + scenario);
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String mapName = "R16_SAVE_FAILURE_" + scenario.toUpperCase();
        AOTransactionEngine e1 = null;
        Storage s1 = null;
        long failTid;
        try {
            final AOTransactionEngine ee1 = newEngine(root + "/e1",
                    "R16SaveFailE1" + scenario,
                    LogSyncService.LOG_SYNC_TYPE_INSTANT);
            e1 = ee1;
            s1 = openStorage(root + "/data1");
            Transaction setup = e1.beginTransaction();
            TransactionMap<String, String> sm = setup.openMap(mapName, s1);
            sm.put("keep", "ok");
            setup.commit();
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));
            assertTrue(waitUntil(5000, () -> hasRedoBytes(sm.getRawMap())));

            StorageMap<?, ?> raw = (StorageMap<?, ?>) sm.getRawMap();
            // 事务redo在RedoLog.save真正写map时触发map关闭；save必须mark failed并抛错
            replaceRedoLogBuffer(raw,
                    failOnSync ? new CloseBeforeSyncBuffer(raw) : new CloseOnWriteBuffer(raw));

            Transaction fail = e1.beginTransaction();
            failTid = fail.getTransactionId();
            TransactionMap<String, String> fm = fail.openMap(mapName, s1);
            fm.put("bad", "should_not_replay");
            Throwable failure = null;
            try {
                fail.commit();
            } catch (Throwable t) {
                failure = t;
            }
            assertNotNull("commit must fail when redo log write fails", failure);
            assertTrue("failed transaction must be closed", fail.isClosed());
            assertFalse("failed transaction must not be committed",
                    ((AOTransaction) fail).isCommitted());
            assertTrue("pending redo count must be reconciled",
                    waitUntil(5000, () -> allCountsZero(ee1)));

            Path sidecar = Paths.get(root, "data1", mapName, "redo_abort.markers");
            assertTrue("abort marker sidecar must exist for failed tx " + failTid,
                    Files.isRegularFile(sidecar));
            if (failOnSync) {
                // write已在sync失败前把失败事务的redo写进chunk文件，重启必须靠sidecar跳过
                assertTrue("sync failure path should have written redo before failing",
                        hasRedoBytes(sm.getRawMap()));
            }
            copyDir(Paths.get(root, "data1"), Paths.get(root, "data2"));
        } finally {
            closeQuietly(s1, e1);
        }

        AOTransactionEngine e2 = null;
        Storage s2 = null;
        try {
            e2 = newEngine(root + "/e2", "R16SaveFailE2" + scenario,
                    LogSyncService.LOG_SYNC_TYPE_INSTANT);
            s2 = openStorage(root + "/data2");
            Transaction t2 = e2.beginTransaction();
            try {
                TransactionMap<String, String> m2 = t2.openMap(mapName, s2);
                e2.recover(m2.getRawMap(), null);
                assertNull("failed tx must not replay after save failure", m2.get("bad"));
                assertEquals("ok", m2.get("keep"));
            } finally {
                t2.rollback();
            }
        } finally {
            closeQuietly(s2, e2);
        }
    }

    @Test(timeout = 120000)
    public void saveWriteFailureMarksTransactionFailedAndDoesNotReplay() throws Exception {
        runSaveFailureFallback(false);
    }

    @Test(timeout = 120000)
    public void saveSyncFailureMarksTransactionFailedAndDoesNotReplay() throws Exception {
        runSaveFailureFallback(true);
    }
}
