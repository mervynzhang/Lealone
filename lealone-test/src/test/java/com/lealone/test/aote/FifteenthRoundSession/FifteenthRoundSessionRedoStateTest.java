/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.aote.FifteenthRoundSession;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import org.junit.Test;

import com.lealone.db.RunMode;
import com.lealone.db.scheduler.InternalScheduler;
import com.lealone.storage.Storage;
import com.lealone.storage.StorageBuilder;
import com.lealone.storage.StorageEngine;
import com.lealone.test.TestBase;
import com.lealone.transaction.PendingTransaction;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionMap;
import com.lealone.transaction.aote.AOTransaction;
import com.lealone.transaction.aote.AOTransactionEngine;
import com.lealone.transaction.aote.log.LogSyncService;
import com.lealone.transaction.aote.tm.ConcurrentTransactionManager;

/**
 * Round-15 Phase A session/redo regressions:
 * (1) isRedoLogInvalidated must not tear between transactionResult and
 * isClosed(): a committed+closed Periodic transaction still needs its redo;
 * (2) onSynced()/PendingTransaction must surface RESULT_ROLLED_BACK and a
 * sync commit racing with rollback must fail instead of reporting success;
 * (3) epoch-aware multi-map validation + startup watermark before openMap;
 * (4) closed map abort markers fall back to the sidecar and the sidecar is
 * compacted on recovery.
 */
public class FifteenthRoundSessionRedoStateTest extends TestBase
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

    private static AOTransaction newCustomTransaction(AOTransactionEngine engine,
            InternalScheduler scheduler, ConcurrentTransactionManager tm) {
        AOTransaction t = new AOTransaction(engine, engine.nextTransactionId(),
                RunMode.CLIENT_SERVER, Transaction.IL_READ_COMMITTED);
        t.setScheduler(scheduler);
        t.setTransactionManager(tm);
        tm.addTransaction(t);
        return t;
    }

    // Simulates the old torn-read interleaving: isClosed() is read first and
    // blocks until the concurrent commit has published COMMITTED and closed
    // the transaction. The old code read transactionResult first (NONE) then
    // observed closed=true and wrongly invalidated the committed redo.
    private static final class TornCheckTransaction extends AOTransaction {
        volatile Thread checkThread;
        volatile CountDownLatch commitDone;

        TornCheckTransaction(AOTransactionEngine engine, long tid) {
            super(engine, tid, RunMode.CLIENT_SERVER, Transaction.IL_READ_COMMITTED);
        }

        @Override
        public boolean isClosed() {
            if (Thread.currentThread() == checkThread && commitDone != null) {
                try {
                    commitDone.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return super.isClosed();
        }
    }

    private static final class RollbackOnSyncedTransaction extends AOTransaction {
        private final AtomicBoolean triggered = new AtomicBoolean();

        RollbackOnSyncedTransaction(AOTransactionEngine engine, long tid) {
            super(engine, tid, RunMode.CLIENT_SERVER, Transaction.IL_READ_COMMITTED);
        }

        @Override
        public void onSynced() {
            super.onSynced();
            if (triggered.compareAndSet(false, true)) {
                Thread rb = new Thread(() -> rollback(), "r15-rollback-on-synced");
                rb.setDaemon(true);
                rb.start();
                try {
                    rb.join(15000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    // Deterministic Periodic slow-commit regression: the redo save thread
    // blocks inside isClosed() until the committing thread has published
    // COMMITTED and cleared undoLog. A torn-result-first implementation reads
    // RESULT_NONE then closed=true and drops the committed redo.
    private static final class SlowSaveTornTransaction extends AOTransaction {
        volatile Thread commitThread;
        volatile CountDownLatch commitDone;
        volatile CountDownLatch saveEnteredIsClosed;

        SlowSaveTornTransaction(AOTransactionEngine engine, long tid) {
            super(engine, tid, RunMode.CLIENT_SERVER, Transaction.IL_READ_COMMITTED);
        }

        @Override
        public boolean isClosed() {
            if (Thread.currentThread() != commitThread && commitDone != null) {
                if (saveEnteredIsClosed != null)
                    saveEnteredIsClosed.countDown();
                try {
                    commitDone.await(15, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return super.isClosed();
        }
    }

    @Test(timeout = 120000)
    public void periodicSlowCommitStillWritesCommittedRedo() throws Exception {
        String root = joinDirs("aote", "r15_periodic_slow_commit");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String mapName = "R15_PERIODIC_SLOW_COMMIT";

        AOTransactionEngine e1 = null;
        Storage s1 = null;
        try {
            final AOTransactionEngine ee1 = newEngine(root + "/e1", "R15PeriodicSlowE1",
                    LogSyncService.LOG_SYNC_TYPE_PERIODIC);
            e1 = ee1;
            s1 = openStorage(root + "/data1");
            Transaction dummy = e1.beginTransaction();
            InternalScheduler scheduler = ((AOTransaction) dummy).getScheduler();
            CountDownLatch saveEntered = new CountDownLatch(1);
            // Hold commitFinal at removeTransaction until the save thread is
            // already inside isClosed(), guaranteeing the torn-read window.
            ConcurrentTransactionManager tm = new ConcurrentTransactionManager(e1) {
                @Override
                public AOTransaction removeTransaction(long tid, int bitIndex) {
                    try {
                        saveEntered.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return super.removeTransaction(tid, bitIndex);
                }
            };
            SlowSaveTornTransaction tx = new SlowSaveTornTransaction(e1,
                    e1.nextTransactionId());
            tx.setScheduler(scheduler);
            tx.setTransactionManager(tm);
            tm.addTransaction(tx);
            TransactionMap<String, String> map = tx.openMap(mapName, s1);
            map.put("keep", "periodic");
            CountDownLatch commitDone = new CountDownLatch(1);
            tx.saveEnteredIsClosed = saveEntered;
            tx.commitDone = commitDone;
            Throwable[] commitError = new Throwable[1];
            Thread committer = new Thread(() -> {
                try {
                    tx.commitThread = Thread.currentThread();
                    tx.commit();
                } catch (Throwable t) {
                    commitError[0] = t;
                } finally {
                    commitDone.countDown();
                }
            }, "r15-periodic-committer");
            committer.setDaemon(true);
            committer.start();
            committer.join(15000);
            assertFalse("committer hung", committer.isAlive());
            assertNull("Periodic commit failed: " + commitError[0], commitError[0]);
            assertTrue("Periodic commit must finish closed/committed",
                    tx.isClosed() && tx.getStatus(-1) == 1);
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));
            // 等save线程真正把redo buffer写进chunk文件后再做目录快照(Periodic
            // 的计数在写buffer之前扣减，直接copy会与写入竞争)。
            final TransactionMap<String, String> rawMapRef = map;
            assertTrue("redo record must be written to map chunk",
                    waitUntil(5000, () -> {
                        java.nio.ByteBuffer b = rawMapRef.getRawMap().readRedoLog();
                        return b != null && b.remaining() > 0;
                    }));
            Thread.sleep(50);
            dummy.rollback();
            copyDir(Paths.get(root, "data1"), Paths.get(root, "data2"));
        } finally {
            closeQuietly(s1, e1);
        }

        AOTransactionEngine e2 = null;
        Storage s2 = null;
        try {
            e2 = newEngine(root + "/e2", "R15PeriodicSlowE2",
                    LogSyncService.LOG_SYNC_TYPE_PERIODIC);
            s2 = openStorage(root + "/data2");
            Transaction t2 = e2.beginTransaction();
            try {
                TransactionMap<String, String> m2 = t2.openMap(mapName, s2);
                e2.recover(m2.getRawMap(), null);
                assertEquals("committed Periodic redo must not be dropped",
                        "periodic", m2.get("keep"));
            } finally {
                t2.rollback();
            }
        } finally {
            closeQuietly(s2, e2);
        }
    }

    @Test(timeout = 60000)
    public void tornInvalidatedCheckKeepsCommittedPeriodicRedo() throws Exception {
        String root = joinDirs("aote", "r15_torn_invalidated");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        AOTransactionEngine engine = null;
        try {
            engine = newEngine(root + "/e1", "R15TornE1", LogSyncService.LOG_SYNC_TYPE_PERIODIC);
            Transaction dummy = engine.beginTransaction();
            InternalScheduler scheduler = ((AOTransaction) dummy).getScheduler();
            ConcurrentTransactionManager tm = new ConcurrentTransactionManager(engine);
            TornCheckTransaction tx = new TornCheckTransaction(engine,
                    engine.nextTransactionId());
            tx.setScheduler(scheduler);
            tx.setTransactionManager(tm);
            tm.addTransaction(tx);

            CountDownLatch done = new CountDownLatch(1);
            tx.checkThread = Thread.currentThread();
            tx.commitDone = done;
            Throwable[] commitError = new Throwable[1];
            Thread committer = new Thread(() -> {
                try {
                    tx.commit();
                } catch (Throwable t) {
                    commitError[0] = t;
                } finally {
                    done.countDown();
                }
            }, "r15-torn-committer");
            committer.setDaemon(true);
            committer.start();
            // isClosed() blocks until commit has set COMMITTED and cleared undoLog.
            boolean invalidated = tx.isRedoLogInvalidated();
            committer.join(10000);
            assertFalse("committer hung", committer.isAlive());
            assertNull("commit failed: " + commitError[0], commitError[0]);
            assertFalse("committed+closed tx must keep redo valid", invalidated);
            assertTrue(tx.isClosed());
            assertEquals(1, tx.getStatus(-1));
            assertTrue(tx.isCommitted());
            assertFalse(tx.isRedoLogInvalidated());
            dummy.rollback();

            // Basic state matrix.
            Transaction active = engine.beginTransaction();
            assertFalse(((AOTransaction) active).isRedoLogInvalidated());
            active.setRollbackOnly();
            assertTrue("rollbackOnly non-committed tx invalidates redo",
                    ((AOTransaction) active).isRedoLogInvalidated());
            active.rollback();
            assertTrue("rolled back tx invalidates redo",
                    ((AOTransaction) active).isRedoLogInvalidated());

            Transaction rolled = engine.beginTransaction();
            rolled.rollback();
            assertTrue(((AOTransaction) rolled).isRedoLogInvalidated());
            // Commit after rollback must fail, not silently succeed via null removeTransaction.
            Throwable commitAfterRollback = null;
            try {
                rolled.commit();
            } catch (Throwable t) {
                commitAfterRollback = t;
            }
            assertNotNull("commit after rollback must throw", commitAfterRollback);

            // onSynced on rolled back transaction must throw and PendingTransaction must record it.
            Throwable onSyncedError = null;
            try {
                ((AOTransaction) rolled).onSynced();
            } catch (Throwable t) {
                onSyncedError = t;
            }
            assertNotNull("onSynced on rolled back tx must throw", onSyncedError);
            PendingTransaction pt = new PendingTransaction(rolled, new Object(), 1L);
            Throwable setSyncedError = null;
            try {
                pt.setSynced(true);
            } catch (Throwable t) {
                setSyncedError = t;
            }
            assertNotNull("setSynced must propagate onSynced failure", setSyncedError);
            assertTrue(pt.isSynced());
            assertTrue(pt.isFailed());
            assertNotNull(pt.getError());

            // Double commit of an already committed tx stays idempotent.
            Transaction ok = engine.beginTransaction();
            ok.commit();
            ok.commit();
            assertTrue(ok.isClosed());
            assertEquals(1, ok.getStatus(-1));
        } finally {
            closeQuietly(null, engine);
        }
    }

    @Test(timeout = 120000)
    public void instantSyncCommitRacingWithRollbackFailsAndSkipsRedo() throws Exception {
        String root = joinDirs("aote", "r15_instant_sync_rollback");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String mapName = "R15_INSTANT_SYNC_ROLLBACK";

        AOTransactionEngine e1 = null;
        Storage s1 = null;
        try {
            final AOTransactionEngine ee1 = newEngine(root + "/e1", "R15SyncRbE1",
                    LogSyncService.LOG_SYNC_TYPE_INSTANT);
            e1 = ee1;
            s1 = openStorage(root + "/data1");
            Transaction setup = e1.beginTransaction();
            setup.openMap(mapName, s1).put("keep", "ok");
            setup.commit();
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));

            Transaction dummy = e1.beginTransaction();
            InternalScheduler scheduler = ((AOTransaction) dummy).getScheduler();
            ConcurrentTransactionManager tm = new ConcurrentTransactionManager(e1);
            RollbackOnSyncedTransaction tx = new RollbackOnSyncedTransaction(e1,
                    e1.nextTransactionId());
            tx.setScheduler(scheduler);
            tx.setTransactionManager(tm);
            tm.addTransaction(tx);
            TransactionMap<String, String> map = tx.openMap(mapName, s1);
            map.put("rolled", "should_not_commit");
            Throwable failure = null;
            try {
                tx.commit();
            } catch (Throwable t) {
                failure = t;
            }
            assertNotNull("sync commit must fail when rolled back concurrently", failure);
            assertTrue(tx.isClosed());
            assertEquals(-1, tx.getStatus(-1));
            assertFalse("rolled back sync commit must not report committed",
                    ((AOTransaction) tx).isCommitted());
            assertEquals(0L, tx.getCommitTimestamp());
            dummy.rollback();
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));

            Transaction check = e1.beginTransaction();
            try {
                TransactionMap<String, String> cm = check.openMap(mapName, s1);
                assertNull("rolled back row must not be visible in memory", cm.get("rolled"));
                assertEquals("ok", cm.get("keep"));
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
            e2 = newEngine(root + "/e2", "R15SyncRbE2", LogSyncService.LOG_SYNC_TYPE_INSTANT);
            s2 = openStorage(root + "/data2");
            Transaction t2 = e2.beginTransaction();
            try {
                TransactionMap<String, String> m2 = t2.openMap(mapName, s2);
                e2.recover(m2.getRawMap(), null);
                assertNull("rolled back sync commit redo must be skipped after restart",
                        m2.get("rolled"));
                assertEquals("ok", m2.get("keep"));
            } finally {
                t2.rollback();
            }
        } finally {
            closeQuietly(s2, e2);
        }
    }

    @Test(timeout = 120000)
    public void closedMapAbortMarkerFallsBackToSidecarAndSkipsRecovery() throws Exception {
        String root = joinDirs("aote", "r15_closed_map_sidecar");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String mapName = "R15_CLOSED_MAP_SIDECAR";
        long failedTid;

        AOTransactionEngine e1 = null;
        Storage s1 = null;
        try {
            final AOTransactionEngine ee1 = newEngine(root + "/e1", "R15ClosedMapE1",
                    LogSyncService.LOG_SYNC_TYPE_INSTANT);
            e1 = ee1;
            s1 = openStorage(root + "/data1");
            Transaction setup = e1.beginTransaction();
            setup.openMap(mapName, s1).put("keep", "ok");
            setup.commit();
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));

            Transaction fail = e1.beginTransaction();
            failedTid = fail.getTransactionId();
            TransactionMap<String, String> fm = fail.openMap(mapName, s1);
            fm.put("blocked", "bad");
            final TransactionMap<String, String> fmRef = fm;
            fail.addCommitListener(() -> {
                try {
                    // 模拟commit失败时map已经关闭：appendAbortMarkers不能提前跳过
                    // closed map，必须交给RedoLog走sidecar fallback。
                    setBTreeStorageClosed(fmRef.getRawMap());
                } catch (Throwable t) {
                    throw new RuntimeException(t);
                }
                throw new RuntimeException("r15 closed map commit failure");
            });
            Throwable failure = null;
            try {
                fail.commit();
            } catch (Throwable t) {
                failure = t;
            }
            assertNotNull("closed map commit must fail", failure);
            assertTrue(fail.isClosed());
            assertEquals(-1, fail.getStatus(-1));
            assertFalse(((AOTransaction) fail).isCommitted());
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));

            File sidecar = new File(new File(root, "data1"), mapName + File.separator
                    + "redo_abort.markers");
            assertTrue("closed map abort marker must fall back to sidecar: " + sidecar,
                    sidecar.isFile() && sidecar.length() > 0);
            String content = new String(Files.readAllBytes(sidecar.toPath()),
                    StandardCharsets.US_ASCII);
            assertTrue("sidecar must contain failed transaction id " + failedTid + ": " + content,
                    content.contains(":" + failedTid));
            copyDir(Paths.get(root, "data1"), Paths.get(root, "data2"));
        } finally {
            closeQuietly(s1, e1);
        }

        AOTransactionEngine e2 = null;
        Storage s2 = null;
        try {
            e2 = newEngine(root + "/e2", "R15ClosedMapE2", LogSyncService.LOG_SYNC_TYPE_INSTANT);
            s2 = openStorage(root + "/data2");
            Transaction t2 = e2.beginTransaction();
            try {
                TransactionMap<String, String> m2 = t2.openMap(mapName, s2);
                e2.recover(m2.getRawMap(), null);
                assertNull("closed map failed row must be skipped via sidecar", m2.get("blocked"));
                assertEquals("ok", m2.get("keep"));
            } finally {
                t2.rollback();
            }
        } finally {
            closeQuietly(s2, e2);
        }
    }

    @Test(timeout = 120000)
    public void abortSidecarCompactsStaleEntriesAndKeepsWatermark() throws Exception {
        String root = joinDirs("aote", "r15_sidecar_compact");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String mapName = "R15_SIDECAR_COMPACT";

        AOTransactionEngine e1 = null;
        Storage s1 = null;
        try {
            final AOTransactionEngine ee1 = newEngine(root + "/e1", "R15SidecarE1",
                    LogSyncService.LOG_SYNC_TYPE_INSTANT);
            e1 = ee1;
            s1 = openStorage(root + "/data1");
            Transaction setup = e1.beginTransaction();
            setup.openMap(mapName, s1).put("keep", "ok");
            setup.commit();
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));
            copyDir(Paths.get(root, "data1"), Paths.get(root, "data2"));
        } finally {
            closeQuietly(s1, e1);
        }

        Path sidecar = Paths.get(root, "data2", mapName, "redo_abort.markers");
        Files.write(sidecar, "1:900001\n2:900002\n3:900003\n".getBytes(StandardCharsets.US_ASCII));

        AOTransactionEngine e2 = null;
        Storage s2 = null;
        try {
            e2 = newEngine(root + "/e2", "R15SidecarE2", LogSyncService.LOG_SYNC_TYPE_INSTANT);
            s2 = openStorage(root + "/data2");
            Transaction t2 = e2.beginTransaction();
            try {
                TransactionMap<String, String> m2 = t2.openMap(mapName, s2);
                e2.recover(m2.getRawMap(), null);
                assertEquals("ok", m2.get("keep"));
            } finally {
                t2.rollback();
            }
            List<String> lines = Files.readAllLines(sidecar, StandardCharsets.US_ASCII);
            assertTrue("stale sidecar entries must be compacted, lines=" + lines,
                    lines.size() <= 2);
            String compacted = String.join("\n", lines);
            assertFalse("stale txid 900001 must be removed: " + compacted,
                    compacted.contains("900001"));
            assertFalse("stale txid 900002 must be removed: " + compacted,
                    compacted.contains("900002"));
            assertTrue("highest watermark entry must be kept: " + compacted,
                    compacted.contains("900003"));
            Transaction next = e2.beginTransaction();
            assertTrue("watermark must stay above compacted max txid: "
                    + next.getTransactionId(), next.getTransactionId() > 900003L);
            next.rollback();
        } finally {
            closeQuietly(s2, e2);
        }
    }

    @Test(timeout = 120000)
    public void epochAwareValidateRedoLogAndLazyWatermarkBeforeOpenMap() throws Exception {
        String root = joinDirs("aote", "r15_epoch_watermark");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String mapName = "R15_EPOCH_WATERMARK";
        long oldTid;
        long recordEpoch;

        AOTransactionEngine e1 = null;
        Storage s1 = null;
        try {
            final AOTransactionEngine ee1 = newEngine(root + "/e1", "R15EpochE1",
                    LogSyncService.LOG_SYNC_TYPE_INSTANT);
            e1 = ee1;
            s1 = openStorage(root + "/data1");
            Transaction t = e1.beginTransaction();
            oldTid = t.getTransactionId();
            recordEpoch = e1.getRedoEpoch();
            TransactionMap<String, String> map = t.openMap(mapName, s1);
            map.put("k", "v");
            t.commit();
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));
            assertTrue("map redo log must contain (epoch,txid)",
                    validateRawMapRedoLog(map.getRawMap(), recordEpoch, oldTid));
            assertFalse("same txid with a different epoch must not validate",
                    validateRawMapRedoLog(map.getRawMap(), recordEpoch + 1, oldTid));
            copyDir(Paths.get(root, "data1"), Paths.get(root, "data2"));
        } finally {
            closeQuietly(s1, e1);
        }

        AOTransactionEngine e2 = null;
        Storage s2 = null;
        try {
            e2 = newEngine(root + "/e2", "R15EpochE2", LogSyncService.LOG_SYNC_TYPE_INSTANT);
            s2 = openStorage(root + "/data2");
            // beginTransaction BEFORE any openMap/recover: must not reuse old txid.
            Transaction beforeOpen = e2.beginTransaction();
            assertTrue("lazy watermark must restore before first tx allocation: "
                    + beforeOpen.getTransactionId() + " <= " + oldTid,
                    beforeOpen.getTransactionId() > oldTid);
            assertTrue(beforeOpen.getTransactionId() != oldTid);
            try {
                TransactionMap<String, String> m2 = beforeOpen.openMap(mapName, s2);
                e2.recover(m2.getRawMap(), null);
                assertEquals("v", m2.get("k"));
            } finally {
                beforeOpen.rollback();
            }
        } finally {
            closeQuietly(s2, e2);
        }
    }

    private static void setBTreeStorageClosed(Object rawMap) throws Exception {
        Method get = rawMap.getClass().getMethod("getBTreeStorage");
        Object storage = get.invoke(rawMap);
        Field f = storage.getClass().getDeclaredField("closed");
        f.setAccessible(true);
        f.setBoolean(storage, true);
    }

    private static boolean validateRawMapRedoLog(Object rawMap, long epoch, long txid)
            throws Exception {
        Method get = rawMap.getClass().getMethod("getBTreeStorage");
        Object storage = get.invoke(rawMap);
        Method validate = storage.getClass().getMethod("validateRedoLog", long.class, long.class);
        return ((Boolean) validate.invoke(storage, epoch, txid)).booleanValue();
    }
}
