/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.aote.SixteenthRoundSession;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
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
import java.util.concurrent.atomic.AtomicReference;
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
 * Round-16 abort-marker sidecar regressions:
 * (1) concurrent compact/append must share one lock, use unique temp files,
 * re-read/merge the sidecar before rename and never lose an appended marker;
 * (2) a long-running fallback sidecar must compact at a threshold instead of
 * growing without bound, while keeping the highest watermark entry.
 */
public class SixteenthRoundSessionSidecarTest extends TestBase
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

    private static Object newAbortKey(long epoch, long txid) throws Exception {
        Class<?> c = Class.forName("com.lealone.transaction.aote.log.RedoLog$AbortKey");
        Constructor<?> ctor = c.getDeclaredConstructor(long.class, long.class);
        ctor.setAccessible(true);
        return ctor.newInstance(epoch, txid);
    }

    private static void invokeAppendSidecar(StorageMap<?, ?> raw, long epoch, long txid)
            throws Exception {
        Method m = RedoLog.class.getDeclaredMethod("appendSidecarAbortMarker", StorageMap.class,
                long.class, long.class);
        m.setAccessible(true);
        m.invoke(null, raw, epoch, txid);
    }

    private static void invokeCompactSidecar(StorageMap<?, ?> raw, Set<Object> snapshot,
            Set<Object> recordKeys) throws Exception {
        Method m = RedoLog.class.getDeclaredMethod("compactSidecar", StorageMap.class, Set.class,
                Set.class);
        m.setAccessible(true);
        m.invoke(null, raw, snapshot, recordKeys);
    }

    private static Set<String> readSidecarLines(Path sidecar) throws Exception {
        Set<String> entries = new HashSet<>();
        if (!Files.isRegularFile(sidecar))
            return entries;
        for (String line : Files.readAllLines(sidecar, StandardCharsets.US_ASCII)) {
            line = line.trim();
            if (!line.isEmpty())
                entries.add(line);
        }
        return entries;
    }

    private static String keyLine(long epoch, long txid) {
        return epoch + ":" + txid;
    }

    @Test(timeout = 120000)
    public void concurrentSidecarCompactAndAppendDoesNotLoseMarkers() throws Exception {
        String root = joinDirs("aote", "r16_sidecar_concurrent");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String mapName = "R16_SIDECAR_CONC";
        AOTransactionEngine e1 = null;
        Storage s1 = null;
        try {
            e1 = newEngine(root + "/e1", "R16SidecarConcE1",
                    LogSyncService.LOG_SYNC_TYPE_INSTANT);
            s1 = openStorage(root + "/data1");
            Transaction t = e1.beginTransaction();
            TransactionMap<String, String> tm = t.openMap(mapName, s1);
            StorageMap<?, ?> raw = (StorageMap<?, ?>) tm.getRawMap();
            t.rollback();

            Path mapDir = Paths.get(root, "data1", mapName);
            Files.createDirectories(mapDir);
            Path sidecar = mapDir.resolve("redo_abort.markers");
            StringBuilder initialContent = new StringBuilder();
            Set<Object> initialSnapshot = new HashSet<>();
            for (int i = 0; i < 40; i++) {
                long txid = 100 + i;
                initialSnapshot.add(newAbortKey(1L, txid));
                initialContent.append(keyLine(1L, txid)).append('\n');
            }
            Files.write(sidecar, initialContent.toString().getBytes(StandardCharsets.US_ASCII));
            Set<Object> recordKeys = new HashSet<>(initialSnapshot);

            final int appendThreads = 4;
            final int keysPerThread = 40;
            final int compactThreads = 2;
            final int compactionsPerThread = 30;
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(appendThreads + compactThreads);
            List<Throwable> errors = Collections.synchronizedList(new ArrayList<Throwable>());

            for (int i = 0; i < appendThreads; i++) {
                final int threadIndex = i;
                Thread th = new Thread(() -> {
                    try {
                        start.await(10, TimeUnit.SECONDS);
                        long base = 1000L + threadIndex * 1000L;
                        for (int j = 0; j < keysPerThread; j++) {
                            invokeAppendSidecar(raw, 1L, base + j);
                        }
                    } catch (Throwable e) {
                        errors.add(e);
                    } finally {
                        done.countDown();
                    }
                }, "r16-sidecar-append-" + i);
                th.setDaemon(true);
                th.start();
            }
            for (int i = 0; i < compactThreads; i++) {
                Thread th = new Thread(() -> {
                    try {
                        start.await(10, TimeUnit.SECONDS);
                        for (int j = 0; j < compactionsPerThread; j++) {
                            invokeCompactSidecar(raw, initialSnapshot, recordKeys);
                            Thread.yield();
                        }
                    } catch (Throwable e) {
                        errors.add(e);
                    } finally {
                        done.countDown();
                    }
                }, "r16-sidecar-compact-" + i);
                th.setDaemon(true);
                th.start();
            }
            start.countDown();
            assertTrue("sidecar workers must finish", done.await(60, TimeUnit.SECONDS));
            if (!errors.isEmpty()) {
                Throwable first = errors.get(0);
                throw new AssertionError("sidecar concurrent worker failed: " + first, first);
            }

            Set<String> actual = readSidecarLines(sidecar);
            for (int i = 0; i < 40; i++) {
                String expected = keyLine(1L, 100 + i);
                assertTrue("initial marker lost after concurrent compaction: " + expected,
                        actual.contains(expected));
            }
            for (int i = 0; i < appendThreads; i++) {
                long base = 1000L + i * 1000L;
                for (int j = 0; j < keysPerThread; j++) {
                    String expected = keyLine(1L, base + j);
                    assertTrue("appended marker lost during concurrent compaction: " + expected,
                            actual.contains(expected));
                }
            }
            File[] leftovers = mapDir.toFile().listFiles((d, name) -> name.endsWith(".tmp"));
            assertTrue("no temp sidecar files should remain",
                    leftovers == null || leftovers.length == 0);
        } finally {
            closeQuietly(s1, e1);
        }
    }

    @Test(timeout = 120000)
    public void sidecarCompactsAtThresholdInsteadOfGrowingUnbounded() throws Exception {
        String root = joinDirs("aote", "r16_sidecar_threshold");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String mapName = "R16_SIDECAR_THRESHOLD";
        AOTransactionEngine e1 = null;
        Storage s1 = null;
        Field thresholdField = RedoLog.class.getDeclaredField("sidecarCompactByteThreshold");
        thresholdField.setAccessible(true);
        long oldThreshold = thresholdField.getLong(null);
        try {
            thresholdField.setLong(null, 128L);
            e1 = newEngine(root + "/e1", "R16SidecarThrE1",
                    LogSyncService.LOG_SYNC_TYPE_INSTANT);
            s1 = openStorage(root + "/data1");
            Transaction t = e1.beginTransaction();
            TransactionMap<String, String> tm = t.openMap(mapName, s1);
            StorageMap<?, ?> raw = (StorageMap<?, ?>) tm.getRawMap();
            t.rollback();
            // 没有redo buffer，强制appendAbortMarker走sidecar fallback
            Field bufferField = raw.getClass().getDeclaredField("redoLogBuffer");
            bufferField.setAccessible(true);
            bufferField.set(raw, null);

            int total = 150;
            long maxTx = 1000L + total - 1;
            RedoLog redoLog = e1.getLogSyncService().getRedoLog();
            for (int i = 0; i < total; i++) {
                redoLog.appendAbortMarker(3L, 1000L + i, Collections.singletonList(raw));
            }

            Path sidecar = Paths.get(root, "data1", mapName, "redo_abort.markers");
            Set<String> lines = readSidecarLines(sidecar);
            assertTrue("sidecar must be compacted below threshold, lines=" + lines.size(),
                    lines.size() < 40);
            assertTrue("highest watermark marker must be kept: " + keyLine(3L, maxTx),
                    lines.contains(keyLine(3L, maxTx)));
            assertTrue("sidecar file must stay bounded, len=" + Files.size(sidecar),
                    Files.size(sidecar) < 1024);
        } finally {
            thresholdField.setLong(null, oldThreshold);
            closeQuietly(s1, e1);
        }
    }
}
