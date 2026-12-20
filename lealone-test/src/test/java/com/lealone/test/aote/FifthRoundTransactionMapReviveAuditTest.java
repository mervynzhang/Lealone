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
 * Fifth-round audit: put/putIfAbsent on a tombstone revive must return the
 * logical previous value (null for a deleted entry), never the internal
 * Lockable wrapper, while putIfAbsent on a live entry must return the old
 * unwrapped value without overwriting it.
 */
public class FifthRoundTransactionMapReviveAuditTest extends AoteTestBase {

    private StorageDataType stringType() {
        return StorageDataTypeFactory.getStringType();
    }

    @Test
    public void putAndPutIfAbsentReturnLogicalValuesOnLiveAndTombstoneEntries() {
        String name = mapName + "-fr5_ret_" + System.nanoTime();
        Transaction rr = te.beginTransaction(RunMode.CLIENT_SERVER,
                Transaction.IL_REPEATABLE_READ);
        try {
            Transaction t = te.beginTransaction();
            TransactionMap<String, String> map = t.openMap(name, stringType(), stringType(),
                    storage);
            map.clear();
            map.put("k", "old");
            t.commit();

            // put on a live entry returns the unwrapped previous value.
            t = te.beginTransaction();
            map = map.getInstance(t);
            assertEquals("old", map.put("k", "new"));
            assertEquals("new", map.get("k"));
            t.commit();

            // putIfAbsent on a live entry returns old logical value and must not overwrite.
            t = te.beginTransaction();
            map = map.getInstance(t);
            assertEquals("new", map.putIfAbsent("k", "ignored"));
            assertEquals("new", map.get("k"));
            t.commit();

            // Delete leaves a committed tombstone while the RR transaction is alive.
            t = te.beginTransaction();
            map = map.getInstance(t);
            map.remove("k");
            t.commit();

            // putIfAbsent on a deleted tombstone logically inserts and returns null.
            t = te.beginTransaction();
            map = map.getInstance(t);
            assertNull(map.putIfAbsent("k", "revived1"));
            assertEquals("revived1", map.get("k"));
            t.commit();

            // Delete again, then put on the tombstone returns null (deleted old value).
            t = te.beginTransaction();
            map = map.getInstance(t);
            map.remove("k");
            t.commit();

            t = te.beginTransaction();
            map = map.getInstance(t);
            assertNull(map.put("k", "revived2"));
            assertEquals("revived2", map.get("k"));
            t.commit();

            t = te.beginTransaction();
            map = map.getInstance(t);
            assertEquals("revived2", map.get("k"));
            t.commit();
        } finally {
            rr.rollback();
        }
    }
}
