/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.aote;

import org.junit.Test;

import com.lealone.storage.type.StorageDataType;
import com.lealone.storage.type.StorageDataTypeFactory;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionMap;

/**
 * Sixth-round audit: getOldUnwrappedValue must only return values visible to
 * the current transaction; an uncommitted/SIGHTLESS record must not leak its
 * raw locked value through putIfAbsent's returned old value.
 */
public class SixthRoundTransactionMapVisibilityAuditTest extends AoteTestBase {

    private StorageDataType stringType() {
        return StorageDataTypeFactory.getStringType();
    }

    @Test
    public void putIfAbsentDoesNotLeakUncommittedValue() {
        String name = mapName + "-fr6_leak_" + System.nanoTime();
        Transaction t1 = te.beginTransaction();
        Transaction t2 = te.beginTransaction();
        try {
            TransactionMap<String, String> map1 = t1.openMap(name, stringType(), stringType(),
                    storage);
            map1.clear();
            map1.put("k", "secret");
            // t1's insert is still uncommitted and invisible to t2 (READ_COMMITTED).
            TransactionMap<String, String> map2 = map1.getInstance(t2);
            assertNull(map2.get("k"));
            // Seventh-round audit: an invisible/uncommitted live record must
            // signal wait/retry instead of silently discarding the new value.
            try {
                map2.putIfAbsent("k", "mine");
                fail("putIfAbsent must signal locked/wait for an uncommitted live record");
            } catch (RuntimeException e) {
                assertTrue(e.getMessage() != null && e.getMessage().contains("Entry is locked"));
            }
            assertNull(map2.get("k"));
        } finally {
            t2.rollback();
            t1.rollback();
        }

        Transaction t3 = te.beginTransaction();
        Transaction t4 = te.beginTransaction();
        try {
            TransactionMap<String, String> map3 = t3.openMap(name, stringType(), stringType(),
                    storage);
            map3.put("k", "committed");
            t3.commit();

            TransactionMap<String, String> map4 = map3.getInstance(t4);
            assertEquals("committed", map4.putIfAbsent("k", "ignored"));
            assertEquals("committed", map4.get("k"));
        } finally {
            t4.rollback();
        }
    }
}
