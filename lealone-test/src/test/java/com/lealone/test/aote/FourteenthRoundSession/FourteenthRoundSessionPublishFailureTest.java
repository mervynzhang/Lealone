/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.aote.FourteenthRoundSession;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.Map;

import org.junit.Test;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.lock.Lockable;
import com.lealone.db.session.InternalSession;
import com.lealone.storage.Storage;
import com.lealone.storage.StorageBuilder;
import com.lealone.storage.StorageEngine;
import com.lealone.test.TestBase;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionMap;
import com.lealone.transaction.aote.AOTransaction;
import com.lealone.transaction.aote.AOTransactionEngine;
import com.lealone.transaction.aote.lock.RowLock;
import com.lealone.transaction.aote.log.LogSyncService;
import com.lealone.transaction.aote.log.UndoLog;
import com.lealone.transaction.aote.log.UndoLogRecord;

/**
 * Round-14 Phase A post-publish commit cleanup regressions:
 * (1) a failure after commitTimestamp/hash/index publication (undoLog.commit
 * throwing, including after committing part of the undo log logically) must
 * transition to RESULT_ROLLED_BACK, clear commitTimestamp, report
 * isCommitted()=false and restore the primary table values (delete/update/
 * insert all still reversible because irreversible page deletion is deferred
 * until after the COMMITTED point);
 * (2) a failure in endTransaction cleanup after the transaction entered the
 * COMMITTED point must NOT roll back the primary table or compensate index
 * state; the transaction stays committed/consistent and the cleanup error is
 * still reported.
 */
public class FourteenthRoundSessionPublishFailureTest extends TestBase
        implements TestBase.EmbeddedTest {

    private static AOTransactionEngine newEngine(String baseDir, String plugin) {
        com.lealone.db.scheduler.SchedulerFactory existing = com.lealone.db.scheduler.SchedulerFactory
                .getDefaultSchedulerFactory();
        int schedulerCount = existing != null ? Math.max(4, existing.getSchedulerCount()) : 4;
        Map<String, String> config = new HashMap<>();
        config.put("base_dir", baseDir);
        config.put("redo_log_dir", "redo_log");
        config.put("log_sync_type", LogSyncService.LOG_SYNC_TYPE_INSTANT);
        config.put("log_sync_service_loop_interval", "10");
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

    private static void setUndoLog(AOTransaction tx, UndoLog undoLog) throws Exception {
        Field f = AOTransaction.class.getDeclaredField("undoLog");
        f.setAccessible(true);
        f.set(tx, undoLog);
    }

    private static UndoLog failingCommitUndoLog(Transaction tx, String message) {
        return new UndoLog((AOTransaction) tx) {
            @Override
            public int commit(AOTransactionEngine te) {
                throw DbException.get(ErrorCode.GENERAL_ERROR_1, message);
            }
        };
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

    private static String value(AOTransactionEngine engine, Storage storage, String mapName,
            String key) {
        Transaction t = engine.beginTransaction();
        try {
            return (String) t.openMap(mapName, storage).get(key);
        } finally {
            t.rollback();
        }
    }

    @Test(timeout = 60000)
    public void postPublishUndoLogCommitFailureClearsVisibilityAndRestoresPrimary()
            throws Exception {
        String root = joinDirs("aote", "r14_publish_fail");
        AOTransactionEngine engine = null;
        Storage storage = null;
        try {
            engine = newEngine(root + "/engine", "R14PublishFailEngine");
            storage = openStorage(root + "/data");
            String mapName = "R14_PUBLISH_FAIL_MAP";

            Transaction setup = engine.beginTransaction();
            TransactionMap<String, String> sm = setup.openMap(mapName, storage);
            sm.put("upd", "old_upd");
            sm.put("del", "old_del");
            setup.commit();

            // update：发布后undoLog.commit抛错
            Transaction tu = engine.beginTransaction();
            final AOTransaction txu = (AOTransaction) tu;
            setUndoLog(txu, failingCommitUndoLog(txu, "r14 update commit failure"));
            txu.openMap(mapName, storage).put("upd", "new_upd");
            Throwable updateError = null;
            try {
                txu.commit();
            } catch (Throwable t) {
                updateError = t;
            }
            assertNotNull(updateError);
            assertTrue(messageContains(updateError, "r14 update commit failure"));
            assertTrue(txu.isClosed());
            assertEquals(-1, txu.getStatus(-1));
            assertFalse("RESULT_ROLLED_BACK must make isCommitted() false", txu.isCommitted());
            assertEquals("RESULT_ROLLED_BACK must clear published commitTimestamp", 0L,
                    txu.getCommitTimestamp());
            assertEquals("old_upd", value(engine, storage, mapName, "upd"));

            // delete：发布后undoLog.commit抛错，物理删除必须在COMMITTED之后才发生，
            // 回滚时key和旧值都必须完整恢复
            Transaction td = engine.beginTransaction();
            final AOTransaction txd = (AOTransaction) td;
            setUndoLog(txd, failingCommitUndoLog(txd, "r14 delete commit failure"));
            txd.openMap(mapName, storage).remove("del");
            Throwable deleteError = null;
            try {
                txd.commit();
            } catch (Throwable t) {
                deleteError = t;
            }
            assertNotNull(deleteError);
            assertTrue(messageContains(deleteError, "r14 delete commit failure"));
            assertTrue(txd.isClosed());
            assertEquals(-1, txd.getStatus(-1));
            assertFalse(txd.isCommitted());
            assertEquals(0L, txd.getCommitTimestamp());
            assertEquals("old_del", value(engine, storage, mapName, "del"));

            // insert：发布后undoLog.commit抛错
            Transaction ti = engine.beginTransaction();
            final AOTransaction txi = (AOTransaction) ti;
            setUndoLog(txi, failingCommitUndoLog(txi, "r14 insert commit failure"));
            txi.openMap(mapName, storage).put("ins", "new_ins");
            Throwable insertError = null;
            try {
                txi.commit();
            } catch (Throwable t) {
                insertError = t;
            }
            assertNotNull(insertError);
            assertTrue(messageContains(insertError, "r14 insert commit failure"));
            assertTrue(txi.isClosed());
            assertEquals(-1, txi.getStatus(-1));
            assertFalse(txi.isCommitted());
            assertEquals(0L, txi.getCommitTimestamp());
            assertNull(value(engine, storage, mapName, "ins"));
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

    @Test(timeout = 60000)
    public void partialLogicalUndoLogCommitFailureRollsBackCommittedRecords() throws Exception {
        String root = joinDirs("aote", "r14_partial_logical");
        AOTransactionEngine engine = null;
        Storage storage = null;
        try {
            engine = newEngine(root + "/engine", "R14PartialLogicalEngine");
            storage = openStorage(root + "/data");
            String mapName = "R14_PARTIAL_LOGICAL_MAP";
            Transaction setup = engine.beginTransaction();
            TransactionMap<String, String> sm = setup.openMap(mapName, storage);
            sm.put("k1", "v1");
            sm.put("k2", "v2");
            setup.commit();

            Transaction t = engine.beginTransaction();
            final AOTransaction tx = (AOTransaction) t;
            UndoLog partial = new UndoLog(tx) {
                @Override
                public int commit(AOTransactionEngine te) {
                    UndoLogRecord first = getFirst();
                    first.preCommit(te);
                    first.commit(te); // 第一条logical commit成功
                    throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                            "r14 partial logical commit failure");
                }
            };
            setUndoLog(tx, partial);
            TransactionMap<String, String> map = tx.openMap(mapName, storage);
            map.put("k1", "n1");
            map.put("k2", "n2");
            Throwable error = null;
            try {
                tx.commit();
            } catch (Throwable e) {
                error = e;
            }
            assertNotNull(error);
            assertTrue(messageContains(error, "r14 partial logical commit failure"));
            assertTrue(tx.isClosed());
            assertEquals(-1, tx.getStatus(-1));
            assertFalse(tx.isCommitted());
            assertEquals(0L, tx.getCommitTimestamp());
            assertEquals("first logically committed record must roll back", "v1",
                    value(engine, storage, mapName, "k1"));
            assertEquals("second uncommitted record must roll back", "v2",
                    value(engine, storage, mapName, "k2"));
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

    private static final class FailingUnlockRowLock extends RowLock {
        FailingUnlockRowLock() {
            super((Lockable) null);
        }

        @Override
        public void unlock(InternalSession oldSession, boolean succeeded,
                InternalSession newSession) {
            throw new RuntimeException("r14 injected endTransaction unlock failure");
        }
    }

    private static void addFailingUnlockLock(AOTransaction tx) throws Exception {
        Field f = AOTransaction.class.getDeclaredField("locks");
        f.setAccessible(true);
        @SuppressWarnings("unchecked")
        LinkedList<RowLock> locks = (LinkedList<RowLock>) f.get(tx);
        if (locks == null) {
            locks = new LinkedList<>();
            f.set(tx, locks);
        }
        locks.add(new FailingUnlockRowLock());
    }

    @Test(timeout = 60000)
    public void endTransactionFailureAfterCommitPointDoesNotRollbackOrCompensate()
            throws Exception {
        String root = joinDirs("aote", "r14_end_tx_fail");
        AOTransactionEngine engine = null;
        Storage storage = null;
        try {
            engine = newEngine(root + "/engine", "R14EndTxFailEngine");
            storage = openStorage(root + "/data");
            String mapName = "R14_END_TX_FAIL_MAP";

            Transaction t = engine.beginTransaction();
            final AOTransaction tx = (AOTransaction) t;
            tx.openMap(mapName, storage).put("committed", "v1");
            addFailingUnlockLock(tx);
            Throwable error = null;
            try {
                tx.commit();
            } catch (Throwable e) {
                error = e;
            }
            assertNotNull("endTransaction cleanup failure must still be reported", error);
            assertTrue(messageContains(error, "r14 injected endTransaction unlock failure"));
            assertTrue("transaction must still be closed", tx.isClosed());
            assertEquals("post-commit cleanup failure must not turn status into rollback", 1,
                    tx.getStatus(-1));
            assertTrue("transaction remains committed", tx.isCommitted());
            assertTrue("published commitTimestamp must remain", tx.getCommitTimestamp() > 0);
            assertEquals("primary table value must stay committed", "v1",
                    value(engine, storage, mapName, "committed"));
            assertTrue("transaction must have been removed from manager",
                    engine.currentTransactions().isEmpty());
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
}
