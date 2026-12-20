/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.aote;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.AfterClass;
import org.junit.BeforeClass;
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
 * Round-12 Phase A regressions for instant log sync commit failures:
 * (1) a commit listener exception in instant mode must not hang the blocking
 * commit thread: PendingTransaction.setSynced must still mark synced/count down
 * and propagate the failure to the waiting thread, which rolls the transaction
 * back and closes it;
 * (2) the same failure in async commit must invoke the failure callback
 * exactly once (never hang the scheduler/callback), rollback and close the
 * transaction, and allow the same key to be reused by a later transaction;
 * (3) multiple commit listeners failing after an earlier listener mutated
 * shared state must run rollback compensation in reverse order and rollback
 * the transaction's undo log so the failed transaction leaves no visible data.
 */
public class TwelfthRoundSessionInstantCommitFailureTest extends TestBase
        implements TestBase.EmbeddedTest {

    private static AOTransactionEngine engine;
    private static Storage storage;

    @BeforeClass
    public static void beforeClass() {
        Map<String, String> config = new HashMap<>();
        config.put("base_dir", joinDirs("aote", "r12_instant"));
        config.put("redo_log_dir", "redo_log");
        config.put("log_sync_type", LogSyncService.LOG_SYNC_TYPE_INSTANT);
        config.put("log_sync_service_loop_interval", "10");
        config.put("embedded", "true");
        config.put("plugin_name", "TwelfthRoundSessionInstantCommitFailureEngine");
        engine = new AOTransactionEngine();
        engine.init(config);

        StorageEngine se = StorageEngine.getDefaultStorageEngine();
        StorageBuilder storageBuilder = se.getStorageBuilder();
        storageBuilder.storagePath(joinDirs("aote", "data", "r12_instant"));
        storage = storageBuilder.openStorage();
    }

    @AfterClass
    public static void afterClass() {
        if (engine != null) {
            try {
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

    private static String uniqueMapName(String suffix) {
        return "R12_INSTANT_" + suffix + "_" + System.nanoTime();
    }

    private static void assertKeyAbsent(String mapName, String key) {
        Transaction check = engine.beginTransaction();
        try {
            TransactionMap<String, String> map = check.openMap(mapName, storage);
            assertNull("rolled-back key must not be visible: " + key, map.get(key));
        } finally {
            try {
                check.rollback();
            } catch (Throwable ignore) {
            }
        }
    }

    private static void putKeyAndCommit(String mapName, String key, String value) {
        Transaction t = engine.beginTransaction();
        TransactionMap<String, String> map = t.openMap(mapName, storage);
        map.put(key, value);
        t.commit();
        assertTrue("successful commit must close the transaction", t.isClosed());
        assertEquals(1, t.getStatus(-1));
    }

    private static void assertKeyValue(String mapName, String key, String value) {
        Transaction check = engine.beginTransaction();
        try {
            TransactionMap<String, String> map = check.openMap(mapName, storage);
            assertEquals(value, map.get(key));
        } finally {
            try {
                check.rollback();
            } catch (Throwable ignore) {
            }
        }
    }

    @Test(timeout = 60000)
    public void instantSyncCommitListenerFailureRollsBackWithoutHanging() {
        String mapName = uniqueMapName("sync");
        String key = "k";
        Transaction t = engine.beginTransaction();
        TransactionMap<String, String> map = t.openMap(mapName, storage);
        map.put(key, "v1");
        AtomicInteger listenerRuns = new AtomicInteger();
        t.addCommitListener(() -> {
            listenerRuns.incrementAndGet();
            throw new RuntimeException("r12 instant sync listener failure");
        });

        Throwable caught = null;
        try {
            t.commit();
        } catch (Throwable e) {
            caught = e;
        }
        assertNotNull("commit must fail when a commit listener throws", caught);
        assertTrue("failure must carry listener message: " + caught,
                messageContains(caught, "r12 instant sync listener failure"));
        assertEquals(1, listenerRuns.get());
        assertTrue("failed commit must close the transaction", t.isClosed());
        assertEquals(-1, t.getStatus(-1));
        assertNotNull("failed commit must record the failure", t.getCommitFailure());

        assertKeyAbsent(mapName, key);
        // The log sync service must still be alive and usable, and the rolled
        // back key can be reused by a later transaction.
        putKeyAndCommit(mapName, key, "v2");
        assertKeyValue(mapName, key, "v2");
    }

    @Test(timeout = 60000)
    public void instantAsyncCommitListenerFailureCallsFailureCallback() throws Exception {
        String mapName = uniqueMapName("async");
        String key = "k";
        Transaction t = engine.beginTransaction();
        TransactionMap<String, String> map = t.openMap(mapName, storage);
        map.put(key, "v1");
        AtomicInteger listenerRuns = new AtomicInteger();
        t.addCommitListener(() -> {
            listenerRuns.incrementAndGet();
            throw new RuntimeException("r12 instant async listener failure");
        });

        final CountDownLatch done = new CountDownLatch(1);
        final AtomicInteger successRuns = new AtomicInteger();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        t.asyncCommit(() -> successRuns.incrementAndGet(), e -> {
            failure.set(e);
            done.countDown();
        });
        assertTrue("instant async commit failure callback timed out",
                done.await(20, TimeUnit.SECONDS));
        assertNotNull("failure callback must receive the commit error", failure.get());
        assertTrue("failure must carry listener message: " + failure.get(),
                messageContains(failure.get(), "r12 instant async listener failure"));
        assertEquals("success callback must not run on failure", 0, successRuns.get());
        assertEquals(1, listenerRuns.get());
        assertTrue("failed async commit must close the transaction", t.isClosed());
        assertEquals(-1, t.getStatus(-1));

        assertKeyAbsent(mapName, key);
        putKeyAndCommit(mapName, key, "v2");
        assertKeyValue(mapName, key, "v2");
    }

    @Test(timeout = 60000)
    public void multipleCommitListenersCompensateAndAllowKeyReuse() {
        String mapName = uniqueMapName("multi");
        String key = "multi_key";
        Transaction t = engine.beginTransaction();
        TransactionMap<String, String> map = t.openMap(mapName, storage);
        map.put(key, "v1");
        AtomicInteger applied = new AtomicInteger();
        AtomicInteger compensated = new AtomicInteger();
        AtomicInteger laterApplied = new AtomicInteger();
        t.addCommitListener(() -> applied.incrementAndGet(), () -> compensated.incrementAndGet());
        t.addCommitListener(() -> {
            throw new RuntimeException("r12 multi listener failure");
        }, () -> compensated.incrementAndGet());
        t.addCommitListener(() -> laterApplied.incrementAndGet(),
                () -> compensated.incrementAndGet());

        Throwable caught = null;
        try {
            t.commit();
        } catch (Throwable e) {
            caught = e;
        }
        assertNotNull("commit must fail when a later listener throws", caught);
        assertTrue("failure must carry listener message: " + caught,
                messageContains(caught, "r12 multi listener failure"));
        assertEquals("listener before the failing one must have run", 1, applied.get());
        assertEquals("listeners after the failing one must not run", 0, laterApplied.get());
        assertEquals("applied and failing listeners must be compensated in reverse order", 2,
                compensated.get());
        assertTrue("failed commit must close the transaction", t.isClosed());
        assertEquals(-1, t.getStatus(-1));

        assertKeyAbsent(mapName, key);
        putKeyAndCommit(mapName, key, "v2");
        assertKeyValue(mapName, key, "v2");
    }
}
