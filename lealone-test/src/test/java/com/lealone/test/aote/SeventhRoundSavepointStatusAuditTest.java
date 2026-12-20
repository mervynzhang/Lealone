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
 * Seventh-round audit: getStatus(savepointId) must not misclassify a rolled-back
 * savepoint operation as committed after the undo log reuses the same log id.
 */
public class SeventhRoundSavepointStatusAuditTest extends AoteTestBase {

    private StorageDataType stringType() {
        return StorageDataTypeFactory.getStringType();
    }

    @Test
    public void rolledBackSavepointStaysRolledBackAfterLogIdReuse() {
        String name = mapName + "-sr7_reuse_" + System.nanoTime();
        Transaction t = te.beginTransaction();
        try {
            TransactionMap<String, String> map = t.openMap(name, stringType(), stringType(),
                    storage);
            int initial = t.getSavepointId();
            map.put("a", "1");
            int rolledBackSavepoint = t.getSavepointId();
            map.put("b", "2");
            t.rollbackToSavepoint(rolledBackSavepoint);
            // While the transaction is active an uncommitted savepoint reports 0.
            assertEquals(0, t.getStatus(rolledBackSavepoint));

            // Reuse the same undo-log position with a later operation.
            map.put("c", "3");
            t.commit();

            assertEquals("rolled-back savepoint op must stay rolled back after log id reuse",
                    -1, t.getStatus(rolledBackSavepoint));
            assertEquals(1, t.getStatus(initial));
            assertEquals("1", map.get("a"));
            assertNull(map.get("b"));
            assertEquals("3", map.get("c"));
        } finally {
            if (!t.isClosed())
                t.rollback();
        }
    }

    @Test
    public void newlyCapturedSavepointAfterReuseStillCommits() {
        String name = mapName + "-sr7_reuse_new_" + System.nanoTime();
        Transaction t = te.beginTransaction();
        try {
            TransactionMap<String, String> map = t.openMap(name, stringType(), stringType(),
                    storage);
            int initial = t.getSavepointId();
            map.put("a", "1");
            int rolledBackSavepoint = t.getSavepointId();
            map.put("b", "2");
            t.rollbackToSavepoint(rolledBackSavepoint);

            int afterRollback = t.getSavepointId();
            map.put("c", "3");
            t.commit();

            assertEquals(-1, t.getStatus(rolledBackSavepoint));
            assertEquals(1, t.getStatus(initial));
            assertEquals(1, t.getStatus(afterRollback));
        } finally {
            if (!t.isClosed())
                t.rollback();
        }
    }
}
