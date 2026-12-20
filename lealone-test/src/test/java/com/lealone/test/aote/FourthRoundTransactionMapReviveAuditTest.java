/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.aote;

import java.lang.reflect.Field;

import org.junit.Test;

import com.lealone.db.RunMode;
import com.lealone.db.lock.Lock;
import com.lealone.db.lock.Lockable;
import com.lealone.storage.StorageMap;
import com.lealone.storage.aose.btree.page.PageLock;
import com.lealone.storage.page.PageListener;
import com.lealone.storage.type.StorageDataType;
import com.lealone.storage.type.StorageDataTypeFactory;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionMap;
import com.lealone.transaction.aote.AOTransaction;
import com.lealone.transaction.aote.AOTransactionMap;
import com.lealone.transaction.aote.log.UndoLog;
import com.lealone.transaction.aote.log.UndoLogRecord;

/**
 * Fourth-round audit: AOTransactionMap.put on a committed tombstone must revive
 * it through add/reviveTombstone, and a failed revive must restore the original
 * PageLock and its PageListener on the tombstone.
 */
public class FourthRoundTransactionMapReviveAuditTest extends AoteTestBase {

    private StorageDataType stringType() {
        return StorageDataTypeFactory.getStringType();
    }

    @Test
    public void putRevivesCommittedTombstone() {
        String name = mapName + "-fr4_put_" + System.nanoTime();
        // Keep a repeatable-read transaction alive so delete leaves a tombstone.
        Transaction rr = te.beginTransaction(RunMode.CLIENT_SERVER,
                Transaction.IL_REPEATABLE_READ);
        try {
            Transaction t = te.beginTransaction();
            TransactionMap<String, String> map = t.openMap(name, stringType(), stringType(),
                    storage);
            map.clear();
            map.put("k", "old");
            t.commit();

            t = te.beginTransaction();
            map = map.getInstance(t);
            map.remove("k");
            t.commit();

            // Before the fix, put on a tombstone took tryUpdateOrRemove and failed as "Entry is locked".
            t = te.beginTransaction();
            map = map.getInstance(t);
            map.put("k", "new");
            t.commit();

            t = te.beginTransaction();
            map = map.getInstance(t);
            assertEquals("new", map.get("k"));
            t.commit();
        } finally {
            rr.rollback();
        }
    }

    @Test
    public void failedReviveRestoresOriginalPageLockAndListener() throws Exception {
        String name = mapName + "-fr4_lock_" + System.nanoTime();
        Transaction rr = te.beginTransaction(RunMode.CLIENT_SERVER,
                Transaction.IL_REPEATABLE_READ);
        try {
            Transaction t = te.beginTransaction();
            TransactionMap<String, String> map = t.openMap(name, stringType(), stringType(),
                    storage);
            map.clear();
            map.put("k", "old");
            t.commit();

            t = te.beginTransaction();
            map = map.getInstance(t);
            map.remove("k");
            t.commit();

            t = te.beginTransaction();
            @SuppressWarnings("unchecked")
            final AOTransactionMap<String, String> am = (AOTransactionMap<String, String>) map
                    .getInstance(t);
            final AOTransaction tx = am.getTransaction();
            final Lockable old = am.getLockableValue("k");
            assertNotNull("expected tombstone entry", old);
            assertNull("entry should be a tombstone", old.getLockedValue());
            final Lock originalLock = old.getLock();
            final PageListener originalListener = old.getPageListener();
            assertTrue("expected original PageLock, got " + originalLock,
                    originalLock instanceof PageLock);
            assertNotNull(originalListener);

            UndoLog failingUndoLog = new UndoLog(tx) {
                @Override
                public UndoLogRecord add(StorageMap<?, ?> map, Object key, Lockable lockable,
                        Object oldValue) {
                    // First add is the discarded insert (oldValue == null); fail the revive add.
                    if (oldValue != null)
                        throw new RuntimeException("injected revive failure");
                    return super.add(map, key, lockable, oldValue);
                }
            };
            Field undoLogField = AOTransaction.class.getDeclaredField("undoLog");
            undoLogField.setAccessible(true);
            undoLogField.set(tx, failingUndoLog);

            try {
                am.put("k", "revived");
                fail("expected injected revive failure");
            } catch (Throwable expected) {
                // expected
            }

            Lockable after = am.getLockableValue("k");
            assertSame(old, after);
            assertNull("tombstone value must be restored", after.getLockedValue());
            assertSame("original PageLock must be restored", originalLock, after.getLock());
            assertSame("original PageListener must be restored", originalListener,
                    after.getPageListener());
            tx.rollback();
        } finally {
            rr.rollback();
        }
    }
}
