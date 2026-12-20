/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.aote;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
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
import com.lealone.transaction.PendingTransaction;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionMap;
import com.lealone.transaction.aote.AOTransactionEngine;
import com.lealone.transaction.aote.log.LogSyncService;
import com.lealone.transaction.aote.log.RedoLog;

/**
 * Round-13 Phase A multi-log-service redo regressions:
 * (1) with scheduler_count >= 4 there are multiple LogSyncServices; a
 * transaction touching maps owned by different services must only become
 * synced/visible after every service wrote/fsynced its redo, and every
 * service's redoLogRecordCount must return to zero;
 * (2) periodic commits must still coordinate all services and recover all maps
 * after restart;
 * (3) instant commit failures (listener sync/async) must persist an abort
 * marker and restart recovery must skip the failed transaction's redo while
 * preserving successful transactions (single-map and multi-map);
 * (4) concurrent multi-service transaction enqueue/completion must not leak
 * or underflow redoLogRecordCount.
 */
public class ThirteenthRoundSessionMultiServiceRedoTest extends TestBase
        implements TestBase.EmbeddedTest {

    private static final int SCHEDULER_COUNT = 8;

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
        Map<String, String> config = new HashMap<>();
        config.put("base_dir", baseDir);
        config.put("redo_log_dir", "redo_log");
        config.put("log_sync_type", syncType);
        config.put("log_sync_service_loop_interval", "10");
        // 防止后台周期checkpoint与测试copyDir快照并发写chunk造成偶发拷贝到半写状态
        config.put("checkpoint_period", "31536000000");
        config.put("checkpoint_service_loop_interval", "31536000000");
        config.put("embedded", "true");
        config.put("scheduler_count", String.valueOf(schedulerCount));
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

    private static boolean hasRedo(TransactionMap<String, String> map) {
        try {
            ByteBuffer buffer = map.getRawMap().readRedoLog();
            return buffer != null && buffer.remaining() > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private static Object redoBufferLock(AOTransactionEngine engine, int serviceIndex)
            throws Exception {
        Field f = RedoLog.class.getDeclaredField("redoBufferLock");
        f.setAccessible(true);
        return f.get(engine.getLogSyncServices()[serviceIndex].getRedoLog());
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
        assertNotNull("could not open a map on a different redo log service (idxA=" + s.idxA
                + ")", s.b);
        assertTrue("redo log service index must be valid: " + s.idxA, s.idxA >= 0);
        assertTrue("redo log service index must be valid: " + s.idxB, s.idxB >= 0);
        return s;
    }

    private static String valueInMap(Transaction t, Storage storage, String mapName, String key) {
        TransactionMap<String, String> map = t.openMap(mapName, storage);
        return map.get(key);
    }

    private static void assertRecovered(AOTransactionEngine engine, Storage storage,
            String mapName, String key, String expected) {
        Transaction t = engine.beginTransaction();
        try {
            TransactionMap<String, String> map = t.openMap(mapName, storage);
            engine.recover(map.getRawMap(), null);
            assertEquals("recovered value for map " + mapName + " key " + key, expected,
                    map.get(key));
        } finally {
            try {
                t.rollback();
            } catch (Throwable ignore) {
            }
        }
    }

    @Test(timeout = 120000)
    public void instantMultiServiceCommitWaitsForAllServicesAndRestartRecovers() throws Exception {
        String root = joinDirs("aote", "r13_ms_instant");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String mapPrefix = "R13_MS_INST";
        String nameA;
        String nameB;
        final AOTransactionEngine engine = newEngine(root + "/engine1", "R13MsInstantEngine",
                LogSyncService.LOG_SYNC_TYPE_INSTANT, SCHEDULER_COUNT);
        final Storage storage = openStorage(root + "/data1");
        try {
            assertTrue("expected multiple log sync services",
                    engine.getLogSyncServices().length >= 2);
            Transaction t = engine.beginTransaction();
            MapSelection sel = openDistinctMaps(engine, storage, t, mapPrefix);
            nameA = sel.nameA;
            nameB = sel.nameB;
            sel.a.put("ka", "va");
            sel.b.put("kb", "vb");

            Object lockB = redoBufferLock(engine, sel.idxB);
            AtomicReference<Throwable> commitError = new AtomicReference<>();
            Thread commitThread = new Thread(() -> {
                try {
                    t.commit();
                } catch (Throwable e) {
                    commitError.set(e);
                }
            }, "r13-ms-instant-commit");
            commitThread.setDaemon(true);
            synchronized (lockB) {
                commitThread.start();
                assertTrue("service A should write its redo log while service B is blocked",
                        waitUntil(5000, () -> hasRedo(sel.a)));
                Thread.sleep(250);
                assertTrue("instant commit must wait for all redo services, not just the first",
                        commitThread.isAlive());
                assertFalse("transaction must not be closed before all services finish",
                        t.isClosed());
                assertEquals("commitTimestamp must not be published before all services finish",
                        0L, t.getCommitTimestamp());
            }
            commitThread.join(10000);
            assertFalse("commit thread hung", commitThread.isAlive());
            assertNull("commit must succeed after service B finishes: " + commitError.get(),
                    commitError.get());
            assertTrue("committed transaction must be closed", t.isClosed());
            assertEquals(1, t.getStatus(-1));
            assertTrue("commitTimestamp must be assigned", t.getCommitTimestamp() > 0);
            assertTrue("redoLogRecordCount of all services must return to zero",
                    waitUntil(5000, () -> allCountsZero(engine)));
            Transaction check = engine.beginTransaction();
            try {
                assertEquals("va", valueInMap(check, storage, nameA, "ka"));
                assertEquals("vb", valueInMap(check, storage, nameB, "kb"));
            } finally {
                check.rollback();
            }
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
        final AOTransactionEngine engine2 = newEngine(root + "/engine2", "R13MsInstantEngine2",
                LogSyncService.LOG_SYNC_TYPE_INSTANT, SCHEDULER_COUNT);
        final Storage storage2 = openStorage(root + "/data1");
        try {
            assertRecovered(engine2, storage2, nameA, "ka", "va");
            assertRecovered(engine2, storage2, nameB, "kb", "vb");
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
        }
    }

    @Test(timeout = 120000)
    public void periodicMultiServiceCommitCoordinatesRedoAndRestartRecovers() throws Exception {
        String root = joinDirs("aote", "r13_ms_periodic");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String mapPrefix = "R13_MS_PERI";
        String nameA;
        String nameB;
        final AOTransactionEngine engine = newEngine(root + "/engine1", "R13MsPeriodicEngine",
                LogSyncService.LOG_SYNC_TYPE_PERIODIC, SCHEDULER_COUNT);
        final Storage storage = openStorage(root + "/data1");
        try {
            assertTrue("expected multiple log sync services",
                    engine.getLogSyncServices().length >= 2);
            Transaction t = engine.beginTransaction();
            MapSelection sel = openDistinctMaps(engine, storage, t, mapPrefix);
            nameA = sel.nameA;
            nameB = sel.nameB;
            sel.a.put("ka", "pva");
            sel.b.put("kb", "pvb");

            Object lockB = redoBufferLock(engine, sel.idxB);
            synchronized (lockB) {
                t.commit();
                assertTrue("service A should write its redo log while service B is blocked",
                        waitUntil(5000, () -> hasRedo(sel.a)));
                Thread.sleep(150);
            }
            assertTrue("service B must still write its redo after service A finished",
                    waitUntil(5000, () -> hasRedo(sel.b)));
            assertTrue("redoLogRecordCount of all services must return to zero",
                    waitUntil(5000, () -> allCountsZero(engine)));
            assertTrue("periodic transaction must be committed", t.isClosed());
            assertEquals(1, t.getStatus(-1));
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
        final AOTransactionEngine engine2 = newEngine(root + "/engine2", "R13MsPeriodicEngine2",
                LogSyncService.LOG_SYNC_TYPE_PERIODIC, SCHEDULER_COUNT);
        final Storage storage2 = openStorage(root + "/data1");
        try {
            assertRecovered(engine2, storage2, nameA, "ka", "pva");
            assertRecovered(engine2, storage2, nameB, "kb", "pvb");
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
        }
    }

    @Test(timeout = 120000)
    public void instantMultiServiceFailedCommitAbortMarkerSkipsRecovery() throws Exception {
        String root = joinDirs("aote", "r13_ms_abort");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String mapPrefix = "R13_MS_ABORT";
        String nameA;
        String nameB;
        final AOTransactionEngine engine = newEngine(root + "/engine1", "R13MsAbortEngine",
                LogSyncService.LOG_SYNC_TYPE_INSTANT, SCHEDULER_COUNT);
        final Storage storage = openStorage(root + "/data1");
        try {
            Transaction setup = engine.beginTransaction();
            MapSelection sel = openDistinctMaps(engine, storage, setup, mapPrefix);
            nameA = sel.nameA;
            nameB = sel.nameB;

            // Successful transaction before the failures.
            sel.a.put("ok1", "v1");
            sel.b.put("ok1", "v1");
            setup.commit();
            assertTrue(setup.isClosed());
            assertTrue(waitUntil(5000, () -> allCountsZero(engine)));

            // Sync commit listener failure: redo is already fsynced in instant mode.
            Transaction tSync = engine.beginTransaction();
            TransactionMap<String, String> sa = tSync.openMap(nameA, storage);
            TransactionMap<String, String> sb = tSync.openMap(nameB, storage);
            sa.put("sync_fail", "bad");
            sb.put("sync_fail", "bad");
            tSync.addCommitListener(() -> {
                throw new RuntimeException("r13 ms sync abort failure");
            });
            Throwable syncError = null;
            try {
                tSync.commit();
            } catch (Throwable e) {
                syncError = e;
            }
            assertNotNull("instant sync commit failure must be thrown", syncError);
            assertTrue("failure must carry listener message: " + syncError,
                    messageContains(syncError, "r13 ms sync abort failure"));
            assertTrue("failed sync transaction must be closed", tSync.isClosed());
            assertEquals(-1, tSync.getStatus(-1));
            assertTrue("counts must be reconciled after failed sync commit",
                    waitUntil(5000, () -> allCountsZero(engine)));

            // Async commit failure on the same multi-service maps.
            Transaction tAsync = engine.beginTransaction();
            TransactionMap<String, String> aa = tAsync.openMap(nameA, storage);
            TransactionMap<String, String> ab = tAsync.openMap(nameB, storage);
            aa.put("async_fail", "bad");
            ab.put("async_fail", "bad");
            tAsync.addCommitListener(() -> {
                throw new RuntimeException("r13 ms async abort failure");
            });
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Throwable> asyncError = new AtomicReference<>();
            AtomicInteger successRuns = new AtomicInteger();
            tAsync.asyncCommit(() -> successRuns.incrementAndGet(), e -> {
                asyncError.set(e);
                done.countDown();
            });
            assertTrue("async failed commit callback timed out",
                    done.await(20, TimeUnit.SECONDS));
            assertNotNull("async failure callback must receive error", asyncError.get());
            assertTrue("failure must carry listener message: " + asyncError.get(),
                    messageContains(asyncError.get(), "r13 ms async abort failure"));
            assertEquals("success callback must not run on failure", 0, successRuns.get());
            assertTrue("failed async transaction must be closed", tAsync.isClosed());
            assertEquals(-1, tAsync.getStatus(-1));
            assertTrue("counts must be reconciled after failed async commit",
                    waitUntil(5000, () -> allCountsZero(engine)));

            // Failed transaction rows must not be visible in memory.
            Transaction check = engine.beginTransaction();
            try {
                assertNull(valueInMap(check, storage, nameA, "sync_fail"));
                assertNull(valueInMap(check, storage, nameB, "sync_fail"));
                assertNull(valueInMap(check, storage, nameA, "async_fail"));
                assertNull(valueInMap(check, storage, nameB, "async_fail"));
            } finally {
                check.rollback();
            }

            // Successful transaction after the failures must be recoverable.
            Transaction tOk2 = engine.beginTransaction();
            tOk2.openMap(nameA, storage).put("ok2", "v2");
            tOk2.openMap(nameB, storage).put("ok2", "v2");
            tOk2.commit();
            assertTrue(tOk2.isClosed());
            assertTrue(waitUntil(5000, () -> allCountsZero(engine)));

            // Snapshot the data directory right after failures/commit while
            // redo log + abort markers are durable; a checkpoint during engine
            // close must not be the reason recovery hides the failed rows.
            copyDir(Paths.get(root, "data1"), Paths.get(root, "data2"));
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
        final AOTransactionEngine engine2 = newEngine(root + "/engine2", "R13MsAbortEngine2",
                LogSyncService.LOG_SYNC_TYPE_INSTANT, SCHEDULER_COUNT);
        final Storage storage2 = openStorage(root + "/data2");
        try {
            assertRecovered(engine2, storage2, nameA, "ok1", "v1");
            assertRecovered(engine2, storage2, nameB, "ok1", "v1");
            assertRecovered(engine2, storage2, nameA, "ok2", "v2");
            assertRecovered(engine2, storage2, nameB, "ok2", "v2");
            assertRecovered(engine2, storage2, nameA, "sync_fail", null);
            assertRecovered(engine2, storage2, nameB, "sync_fail", null);
            assertRecovered(engine2, storage2, nameA, "async_fail", null);
            assertRecovered(engine2, storage2, nameB, "async_fail", null);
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
        }
    }

    @Test(timeout = 120000)
    public void instantSingleMapFailedCommitAbortMarkerSkipsRecovery() throws Exception {
        String root = joinDirs("aote", "r13_single_abort");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String mapName = "R13_SINGLE_ABORT_MAP";
        final AOTransactionEngine engine = newEngine(root + "/engine1", "R13SingleAbortEngine",
                LogSyncService.LOG_SYNC_TYPE_INSTANT, 2);
        final Storage storage = openStorage(root + "/data1");
        try {
            Transaction tOk = engine.beginTransaction();
            tOk.openMap(mapName, storage).put("ok1", "v1");
            tOk.commit();
            assertTrue(tOk.isClosed());
            assertTrue(waitUntil(5000, () -> allCountsZero(engine)));

            Transaction tFail = engine.beginTransaction();
            tFail.openMap(mapName, storage).put("fail1", "bad");
            tFail.addCommitListener(() -> {
                throw new RuntimeException("r13 single sync abort failure");
            });
            Throwable syncError = null;
            try {
                tFail.commit();
            } catch (Throwable e) {
                syncError = e;
            }
            assertNotNull(syncError);
            assertTrue(messageContains(syncError, "r13 single sync abort failure"));
            assertTrue(tFail.isClosed());
            assertEquals(-1, tFail.getStatus(-1));
            assertTrue(waitUntil(5000, () -> allCountsZero(engine)));

            Transaction tAsync = engine.beginTransaction();
            tAsync.openMap(mapName, storage).put("fail2", "bad");
            tAsync.addCommitListener(() -> {
                throw new RuntimeException("r13 single async abort failure");
            });
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Throwable> asyncError = new AtomicReference<>();
            tAsync.asyncCommit(() -> {
            }, e -> {
                asyncError.set(e);
                done.countDown();
            });
            assertTrue(done.await(20, TimeUnit.SECONDS));
            assertNotNull(asyncError.get());
            assertTrue(messageContains(asyncError.get(), "r13 single async abort failure"));
            assertTrue(tAsync.isClosed());
            assertTrue(waitUntil(5000, () -> allCountsZero(engine)));

            Transaction tOk2 = engine.beginTransaction();
            tOk2.openMap(mapName, storage).put("ok2", "v2");
            tOk2.commit();
            assertTrue(tOk2.isClosed());
            assertTrue(waitUntil(5000, () -> allCountsZero(engine)));

            copyDir(Paths.get(root, "data1"), Paths.get(root, "data2"));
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
        final AOTransactionEngine engine2 = newEngine(root + "/engine2", "R13SingleAbortEngine2",
                LogSyncService.LOG_SYNC_TYPE_INSTANT, 2);
        final Storage storage2 = openStorage(root + "/data2");
        try {
            assertRecovered(engine2, storage2, mapName, "ok1", "v1");
            assertRecovered(engine2, storage2, mapName, "ok2", "v2");
            assertRecovered(engine2, storage2, mapName, "fail1", null);
            assertRecovered(engine2, storage2, mapName, "fail2", null);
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
        }
    }

    @Test(timeout = 120000)
    public void concurrentMultiServiceEnqueueCountsStayConsistent() throws Exception {
        String root = joinDirs("aote", "r13_ms_concurrent");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        final AOTransactionEngine engine = newEngine(root + "/engine1", "R13MsConcurrentEngine",
                LogSyncService.LOG_SYNC_TYPE_INSTANT, SCHEDULER_COUNT);
        final Storage storage = openStorage(root + "/data1");
        try {
            Transaction setup = engine.beginTransaction();
            MapSelection sel = openDistinctMaps(engine, storage, setup, "R13_MS_CONC");
            String nameA = sel.nameA;
            String nameB = sel.nameB;
            setup.rollback();

            final int threads = 4;
            final int iterations = 8;
            CountDownLatch start = new CountDownLatch(1);
            AtomicReference<Throwable> error = new AtomicReference<>();
            Thread[] workers = new Thread[threads];
            for (int ti = 0; ti < threads; ti++) {
                final int tid = ti;
                workers[ti] = new Thread(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < iterations; i++) {
                            Transaction t = engine.beginTransaction();
                            String key = "k_" + tid + "_" + i;
                            t.openMap(nameA, storage).put(key, "a" + key);
                            t.openMap(nameB, storage).put(key, "b" + key);
                            t.commit();
                            if (!t.isClosed() || t.getStatus(-1) != 1)
                                throw new AssertionError("commit did not finish: " + key);
                        }
                    } catch (Throwable e) {
                        error.compareAndSet(null, e);
                    }
                }, "r13-ms-worker-" + ti);
                workers[ti].start();
            }
            start.countDown();
            for (Thread w : workers)
                w.join(60000);
            for (Thread w : workers)
                assertFalse("worker hung", w.isAlive());
            if (error.get() != null)
                throw new AssertionError(error.get().toString(), error.get());
            assertTrue("concurrent multi-service commits must not leak/underflow counts",
                    waitUntil(10000, () -> allCountsZero(engine)));
            Transaction check = engine.beginTransaction();
            try {
                for (int ti = 0; ti < threads; ti++) {
                    for (int i = 0; i < iterations; i++) {
                        String key = "k_" + ti + "_" + i;
                        assertEquals("a" + key, valueInMap(check, storage, nameA, key));
                        assertEquals("b" + key, valueInMap(check, storage, nameB, key));
                    }
                }
            } finally {
                check.rollback();
            }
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
    }

    private static boolean messageContains(Throwable t, String expected) {
        Throwable current = t;
        while (current != null) {
            if (current.getMessage() != null && current.getMessage().contains(expected))
                return true;
            Throwable next = current.getCause();
            if (next == current)
                break;
            current = next;
        }
        return false;
    }

    @Test(timeout = 30000)
    public void pendingTransactionSetSyncedFalseRespectsArgument() {
        Transaction tx = (Transaction) Proxy.newProxyInstance(
                ThirteenthRoundSessionMultiServiceRedoTest.class.getClassLoader(),
                new Class<?>[] { Transaction.class }, (proxy, method, args) -> {
                    Class<?> rt = method.getReturnType();
                    if (rt == boolean.class)
                        return Boolean.FALSE;
                    if (rt == int.class)
                        return Integer.valueOf(0);
                    if (rt == long.class)
                        return Long.valueOf(0L);
                    return null;
                });
        PendingTransaction pt = new PendingTransaction(tx, null, 1L);
        pt.setSynced(true);
        assertTrue(pt.isSynced());
        pt.setSynced(false);
        assertFalse("setSynced(false) must assign synced=false instead of ignoring the argument",
                pt.isSynced());
    }

    private static final class FailingRedoLogBuffer extends RedoLogBuffer {

        FailingRedoLogBuffer(StorageMap<?, ?> map) {
            super(map);
        }

        @Override
        public int writeRedoLog() {
            throw new RuntimeException("r13 injected redo write failure");
        }

        @Override
        public void sync() {
            throw new RuntimeException("r13 injected redo sync failure");
        }
    }

    private static RedoLogBuffer replaceRedoLogBuffer(TransactionMap<String, String> map,
            RedoLogBuffer replacement) throws Exception {
        StorageMap<?, ?> raw = map.getRawMap();
        Field f = raw.getClass().getDeclaredField("redoLogBuffer");
        f.setAccessible(true);
        RedoLogBuffer old = (RedoLogBuffer) f.get(raw);
        f.set(raw, replacement);
        return old;
    }

    @Test(timeout = 120000)
    public void redoWriteFailureReconcilesMultiServiceCountsAndPropagatesError() throws Exception {
        String root = joinDirs("aote", "r13_ms_write_fail");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        final AOTransactionEngine engine = newEngine(root + "/engine1",
                "R13MsWriteFailEngine", LogSyncService.LOG_SYNC_TYPE_INSTANT, SCHEDULER_COUNT);
        final Storage storage = openStorage(root + "/data1");
        try {
            Transaction setup = engine.beginTransaction();
            MapSelection sel = openDistinctMaps(engine, storage, setup, "R13_MS_WFAIL");
            String nameA = sel.nameA;
            String nameB = sel.nameB;
            setup.rollback();

            // Make one service's map redo buffer throw during flush. The
            // transaction spans two services, so the other service may already
            // have processed/decremented its own count when the failure hits.
            RedoLogBuffer failing = new FailingRedoLogBuffer(sel.a.getRawMap());
            RedoLogBuffer oldBuffer = replaceRedoLogBuffer(sel.a, failing);
            Transaction t = engine.beginTransaction();
            t.openMap(nameA, storage).put("kfail", "v");
            t.openMap(nameB, storage).put("kfail", "v");
            Throwable caught = null;
            try {
                t.commit();
            } catch (Throwable e) {
                caught = e;
            } finally {
                replaceRedoLogBuffer(sel.a, oldBuffer);
            }
            assertNotNull("redo write failure must fail commit", caught);
            assertTrue("commit failure must prepare rollback/closed state",
                    t.isClosed() || t.getStatus(-1) == -1);
            // Give the service thread a chance; the counts must be reconciled
            // across all involved services instead of leaking/hanging/negative.
            assertTrue("redoLogRecordCount must return to zero on every service after failure",
                    waitUntil(5000, () -> allCountsZero(engine)));
            for (LogSyncService service : engine.getLogSyncServices()) {
                assertTrue("redoLogRecordCount must never be negative",
                        service.getRedoLogRecordCount().get() >= 0);
            }

            // Restored buffer: subsequent transactions must still commit normally.
            Transaction ok = engine.beginTransaction();
            ok.openMap(nameA, storage).put("kfail", "recovered");
            ok.openMap(nameB, storage).put("kfail", "recovered");
            ok.commit();
            assertTrue(ok.isClosed());
            assertEquals(1, ok.getStatus(-1));
            assertTrue(waitUntil(5000, () -> allCountsZero(engine)));
            Transaction check = engine.beginTransaction();
            try {
                assertEquals("recovered", valueInMap(check, storage, nameA, "kfail"));
                assertEquals("recovered", valueInMap(check, storage, nameB, "kfail"));
            } finally {
                check.rollback();
            }
        } finally {
            try {
                storage.close();
            } catch (Throwable ignore) {
            }
            try {
                engine.close(false);
            } catch (Throwable ignore) {
            }
        }
    }
}
