/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.aote;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.db.RunMode;
import com.lealone.db.async.AsyncResult;
import com.lealone.storage.type.StorageDataType;
import com.lealone.storage.type.StorageDataTypeFactory;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionMap;
import com.lealone.transaction.aote.TransactionalValue;

/**
 * Eighth-round audit (Medium): putIfAbsent/addIfAbsent on a SIGHTLESS
 * committed hidden record must be reported as duplicate/conflict instead of an
 * unresolvable NEED_RETRY; only an active uncommitted lock owner should wait.
 */
public class EighthRoundStorageTransactionMapTest extends AoteTestBase {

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

    @Test
    public void sightlessCommittedRecordReportsDuplicateNotRetry() throws Exception {
        String name = mapName + "-er8_sightless_" + System.nanoTime();
        Transaction rr = te.beginTransaction(RunMode.CLIENT_SERVER,
                Transaction.IL_REPEATABLE_READ);
        try {
            TransactionMap<String, String> rrMap = rr.openMap(name, stringType(), stringType(),
                    storage);

            Transaction t = te.beginTransaction();
            TransactionMap<String, String> map = rrMap.getInstance(t);
            map.put("k", "committed");
            t.commit();

            assertNull("RR snapshot must not see later committed insert", rrMap.get("k"));
            AsyncResult<Integer> result = addIfAbsent(rrMap, "k", "mine");
            assertTrue("addIfAbsent callback failed: " + result.getCause(), result.isSucceeded());
            assertEquals("SIGHTLESS committed record must be duplicate/conflict, not NEED_RETRY",
                    Integer.valueOf(Transaction.OPERATION_DATA_DUPLICATE), result.getResult());
            assertNull(rrMap.get("k"));

            try {
                rrMap.putIfAbsent("k", "mine");
                fail("putIfAbsent on hidden committed record must signal conflict");
            } catch (RuntimeException e) {
                String message = e.getMessage();
                assertTrue("unexpected conflict error: " + message,
                        message != null && message.contains("Entry is locked"));
            }
            assertNull(rrMap.get("k"));

            Transaction t2 = te.beginTransaction();
            try {
                TransactionMap<String, String> map2 = rrMap.getInstance(t2);
                assertEquals("committed", map2.get("k"));
            } finally {
                t2.commit();
            }
        } finally {
            rr.rollback();
        }
    }

    @Test
    public void activeUncommittedOwnerStillWaits() throws Exception {
        String name = mapName + "-er8_uncommitted_" + System.nanoTime();
        Transaction t1 = te.beginTransaction();
        Transaction t2 = te.beginTransaction();
        try {
            TransactionMap<String, String> map1 = t1.openMap(name, stringType(), stringType(),
                    storage);
            map1.put("k", "secret");
            TransactionMap<String, String> map2 = map1.getInstance(t2);
            assertNull(map2.get("k"));
            AsyncResult<Integer> result = addIfAbsent(map2, "k", "mine");
            assertTrue("addIfAbsent callback failed: " + result.getCause(), result.isSucceeded());
            assertEquals("active uncommitted owner must still wait",
                    Integer.valueOf(Transaction.OPERATION_NEED_WAIT), result.getResult());
            assertNull(map2.get("k"));
        } finally {
            t2.rollback();
            t1.rollback();
        }
    }
}
