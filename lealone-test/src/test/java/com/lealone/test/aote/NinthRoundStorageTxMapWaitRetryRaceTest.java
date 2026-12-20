/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.aote;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.db.RunMode;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.lock.Lock;
import com.lealone.db.lock.LockOwner;
import com.lealone.db.lock.Lockable;
import com.lealone.db.lock.SimpleLockOwner;
import com.lealone.db.session.InternalSession;
import com.lealone.storage.StorageMap;
import com.lealone.storage.type.StorageDataType;
import com.lealone.storage.type.StorageDataTypeFactory;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionMap;
import com.lealone.transaction.aote.TransactionalValue;

/**
 * Ninth-round audit (Medium): when addWaitingTransaction returns NEED_RETRY
 * because the owner committed/rolled back between the owner check and wait
 * registration, putIfAbsent/addIfAbsent must re-check the current record.
 * A rolled-back owner means retry (the key may be free), only a committed
 * hidden record means duplicate.
 */
public class NinthRoundStorageTxMapWaitRetryRaceTest extends AoteTestBase {

    private StorageDataType stringType() {
        return StorageDataTypeFactory.getStringType();
    }

    private AsyncResult<Integer> addIfAbsent(TransactionMap<String, String> map, String key,
            String value) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<AsyncResult<Integer>> resultRef = new AtomicReference<>();
        map.addIfAbsent(key, new TransactionalValue(value), ar -> {
            resultRef.set(ar);
            latch.countDown();
        });
        assertTrue("addIfAbsent callback did not complete", latch.await(5, TimeUnit.SECONDS));
        return resultRef.get();
    }

    private Lock raceLock(Transaction owner, Runnable onWait, AtomicInteger waitCalls,
            int waitCallLimit) {
        return new Lock() {
            @Override
            public String getLockType() {
                return "NR9RaceLock";
            }

            @Override
            public Transaction getTransaction() {
                return owner;
            }

            @Override
            public LockOwner getLockOwner() {
                return new SimpleLockOwner(owner);
            }

            @Override
            public int addWaitingTransaction(Object lockedObject, Transaction lockedByTransaction,
                    InternalSession session) {
                int call = waitCalls.incrementAndGet();
                if (call <= waitCallLimit) {
                    if (onWait != null) {
                        onWait.run();
                    }
                    return Transaction.OPERATION_NEED_RETRY;
                }
                return Transaction.OPERATION_NEED_WAIT;
            }
        };
    }

    @SuppressWarnings("unchecked")
    @Test
    public void ownerRollbackDuringWaitRegistrationReturnsRetryThenInsertSucceeds()
            throws Exception {
        String name = mapName + "-nr9_race_rb_" + System.nanoTime();
        Transaction setup = te.beginTransaction();
        Transaction owner = te.beginTransaction();
        Transaction t2 = te.beginTransaction();
        try {
            TransactionMap<String, String> map = t2.openMap(name, stringType(), stringType(),
                    storage);
            TransactionMap<String, String> setupMap = map.getInstance(setup);
            setupMap.put("k", "secret");
            setup.commit();

            assertNotNull(map.getLockableValue("k"));
            StorageMap<String, Lockable> raw = (StorageMap<String, Lockable>) map.getRawMap();
            AtomicInteger waits = new AtomicInteger();
            Lock lock = raceLock(owner, () -> {
                owner.rollback();
                raw.remove("k");
            }, waits, 1);
            Lockable old = map.getLockableValue("k");
            old.setLock(lock);
            assertNull("record owned by active owner must be hidden", map.get("k"));

            AsyncResult<Integer> first = addIfAbsent(map, "k", "mine");
            assertTrue("first callback failed: " + first.getCause(), first.isSucceeded());
            assertEquals("owner rollback during wait registration must return NEED_RETRY",
                    Integer.valueOf(Transaction.OPERATION_NEED_RETRY), first.getResult());
            assertEquals(1, waits.get());

            AsyncResult<Integer> second = addIfAbsent(map, "k", "mine");
            assertTrue("retry callback failed: " + second.getCause(), second.isSucceeded());
            assertEquals(Integer.valueOf(Transaction.OPERATION_COMPLETE), second.getResult());
            assertEquals("mine", map.get("k"));
            assertEquals(1, waits.get());
        } finally {
            if (!t2.isClosed())
                t2.rollback();
            if (!owner.isClosed())
                owner.rollback();
            if (!setup.isClosed())
                setup.rollback();
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    public void activeOwnerAfterRetryStillReturnsWait() throws Exception {
        String name = mapName + "-nr9_race_wait_" + System.nanoTime();
        Transaction setup = te.beginTransaction();
        Transaction owner = te.beginTransaction();
        Transaction t2 = te.beginTransaction();
        try {
            TransactionMap<String, String> map = t2.openMap(name, stringType(), stringType(),
                    storage);
            TransactionMap<String, String> setupMap = map.getInstance(setup);
            setupMap.put("k", "secret");
            setup.commit();

            StorageMap<String, Lockable> raw = (StorageMap<String, Lockable>) map.getRawMap();
            AtomicInteger waits = new AtomicInteger();
            // first registration loses race and returns NEED_RETRY while owner
            // is still active; recheck must register wait again and get NEED_WAIT.
            Lock lock = raceLock(owner, null, waits, 1);
            Lockable old = map.getLockableValue("k");
            old.setLock(lock);
            assertNull(map.get("k"));

            AsyncResult<Integer> result = addIfAbsent(map, "k", "mine");
            assertTrue("callback failed: " + result.getCause(), result.isSucceeded());
            assertEquals("active uncommitted owner must still wait",
                    Integer.valueOf(Transaction.OPERATION_NEED_WAIT), result.getResult());
            assertEquals(2, waits.get());
            assertNotNull(raw.get("k"));
        } finally {
            if (!t2.isClosed())
                t2.rollback();
            if (!owner.isClosed())
                owner.rollback();
            if (!setup.isClosed())
                setup.rollback();
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    public void committedHiddenRecordAfterRetryStillReturnsDuplicate() throws Exception {
        String name = mapName + "-nr9_race_dup_" + System.nanoTime();
        Transaction rr = te.beginTransaction(RunMode.CLIENT_SERVER,
                Transaction.IL_REPEATABLE_READ);
        Transaction setup = te.beginTransaction();
        Transaction owner = te.beginTransaction();
        try {
            TransactionMap<String, String> map = rr.openMap(name, stringType(), stringType(),
                    storage);
            TransactionMap<String, String> setupMap = map.getInstance(setup);
            setupMap.put("k", "secret");
            setup.commit();
            assertNull("RR snapshot must not see later committed insert", map.get("k"));

            StorageMap<String, Lockable> raw = (StorageMap<String, Lockable>) map.getRawMap();
            AtomicInteger waits = new AtomicInteger();
            // Simulate the owner becoming committed during wait registration.
            Lock lock = raceLock(owner, owner::commit, waits, 1);
            Lockable old = map.getLockableValue("k");
            old.setLock(lock);

            AsyncResult<Integer> result = addIfAbsent(map, "k", "mine");
            assertTrue("callback failed: " + result.getCause(), result.isSucceeded());
            assertEquals("committed hidden record must be duplicate",
                    Integer.valueOf(Transaction.OPERATION_DATA_DUPLICATE), result.getResult());
            assertEquals(1, waits.get());
            assertNotNull(raw.get("k"));
            assertNull(map.get("k"));
        } finally {
            if (!rr.isClosed())
                rr.rollback();
            if (!owner.isClosed())
                owner.rollback();
            if (!setup.isClosed())
                setup.rollback();
        }
    }
}
