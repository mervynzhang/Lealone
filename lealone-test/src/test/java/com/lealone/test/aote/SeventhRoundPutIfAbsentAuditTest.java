/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.aote;

import org.junit.Test;

import com.lealone.db.RunMode;
import com.lealone.storage.type.StorageDataType;
import com.lealone.storage.type.StorageDataTypeFactory;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionMap;

/**
 * Seventh-round audit: putIfAbsent against a live record that is uncommitted or
 * SIGHTLESS for the current transaction must signal wait/retry instead of
 * returning null as if the new value had been inserted.
 */
public class SeventhRoundPutIfAbsentAuditTest extends AoteTestBase {

    private StorageDataType stringType() {
        return StorageDataTypeFactory.getStringType();
    }

    private void assertLocked(Runnable operation) {
        try {
            operation.run();
            fail("expected wait/retry (Entry is locked) for invisible live record");
        } catch (RuntimeException e) {
            String message = e.getMessage();
            assertTrue("unexpected error: " + message,
                    message != null && message.contains("Entry is locked"));
        }
    }

    @Test
    public void putIfAbsentOnUncommittedLiveRecordSignalsLocked() {
        String name = mapName + "-sr7_uncommitted_" + System.nanoTime();
        Transaction t1 = te.beginTransaction();
        Transaction t2 = te.beginTransaction();
        try {
            TransactionMap<String, String> map1 = t1.openMap(name, stringType(), stringType(),
                    storage);
            map1.put("k", "secret");
            TransactionMap<String, String> map2 = map1.getInstance(t2);
            assertNull(map2.get("k"));
            assertLocked(() -> map2.putIfAbsent("k", "mine"));
            assertNull("failed putIfAbsent must not insert the new value", map2.get("k"));
        } finally {
            t2.rollback();
            t1.rollback();
        }
    }

    @Test
    public void putIfAbsentOnSightlessCommittedRecordSignalsLocked() {
        String name = mapName + "-sr7_sightless_" + System.nanoTime();
        Transaction rr = te.beginTransaction(RunMode.CLIENT_SERVER,
                Transaction.IL_REPEATABLE_READ);
        try {
            TransactionMap<String, String> rrMap = rr.openMap(name, stringType(), stringType(),
                    storage);
            Transaction t = te.beginTransaction();
            TransactionMap<String, String> map = rrMap.getInstance(t);
            map.put("k", "committed");
            t.commit();

            assertNull("RR snapshot must not see the later insert", rrMap.get("k"));
            assertLocked(() -> rrMap.putIfAbsent("k", "mine"));
            assertNull(rrMap.get("k"));
        } finally {
            rr.rollback();
        }
    }
}
