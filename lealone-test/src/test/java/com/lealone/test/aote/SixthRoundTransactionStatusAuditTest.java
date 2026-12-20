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
import com.lealone.transaction.aote.AOTransaction;

/**
 * Sixth-round audit: getStatus(savepointId) must keep undo-log/savepoint
 * semantics even for an empty commit; the explicit transaction result flag is
 * recorded separately for reconciliation and index operation checks.
 */
public class SixthRoundTransactionStatusAuditTest extends AoteTestBase {

    private StorageDataType stringType() {
        return StorageDataTypeFactory.getStringType();
    }

    @Test
    public void emptyCommitDoesNotReportRolledBackSavepointAsCommitted() {
        String name = mapName + "-fr6_status_" + System.nanoTime();
        Transaction t = te.beginTransaction(RunMode.CLIENT_SERVER,
                Transaction.IL_REPEATABLE_READ);
        TransactionMap<String, String> map = t.openMap(name, stringType(), stringType(),
                storage);
        int savepoint = t.getSavepointId();
        assertEquals(0, savepoint);
        assertEquals(0, t.getStatus(savepoint));
        map.put("k", "v");
        t.rollbackToSavepoint(savepoint);
        assertEquals(0, t.getStatus(savepoint));
        // Commit with no remaining undo records: maxCommittedLogId is 0, both
        // the active savepoint status and rolled-back operation status use the
        // same non-negative id, so savepoint 0 must still report rolled back.
        t.commit();
        assertEquals(-1, t.getStatus(savepoint));
        assertEquals(1, t.getStatus(-1));
        assertEquals(1, ((AOTransaction) t).getTransactionResult());
    }

    @Test
    public void committedSavepointAndRolledBackTransactionStatuses() {
        String name = mapName + "-fr6_status_ok_" + System.nanoTime();
        Transaction t = te.beginTransaction();
        TransactionMap<String, String> map = t.openMap(name, stringType(), stringType(),
                storage);
        int savepoint = t.getSavepointId();
        map.put("k", "v");
        t.commit();
        assertEquals(1, t.getStatus(savepoint));
        assertEquals(1, t.getStatus(-1));
        assertEquals(1, ((AOTransaction) t).getTransactionResult());

        Transaction rb = te.beginTransaction();
        TransactionMap<String, String> rbMap = rb.openMap(name + "_rb", stringType(),
                stringType(), storage);
        int rbSavepoint = rb.getSavepointId();
        rbMap.put("k", "v");
        rb.rollback();
        assertEquals(-1, rb.getStatus(rbSavepoint));
        assertEquals(-1, rb.getStatus(-1));
        assertEquals(-1, ((AOTransaction) rb).getTransactionResult());
    }
}
