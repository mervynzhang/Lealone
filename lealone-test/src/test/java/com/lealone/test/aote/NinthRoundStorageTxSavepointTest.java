/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.aote;

import org.junit.Test;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.storage.type.StorageDataType;
import com.lealone.storage.type.StorageDataTypeFactory;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionMap;

/**
 * Ninth-round audit (High/Medium): duplicate rollback of the current-generation
 * base token must be idempotent even without STATEMENT_COMPLETED status, while
 * a stale token from an older generation must not hit a base token after log
 * id reuse.
 */
public class NinthRoundStorageTxSavepointTest extends AoteTestBase {

    private StorageDataType stringType() {
        return StorageDataTypeFactory.getStringType();
    }

    private void assertInvalidSavepoint(Runnable action) {
        try {
            action.run();
            fail("stale/invalidated savepoint token must be rejected");
        } catch (DbException e) {
            assertEquals(ErrorCode.SAVEPOINT_IS_INVALID_1, e.getErrorCode());
        }
    }

    @Test
    public void reviewerReproStaleNamedSavepointRejectedAfterLogIdReuse() {
        String name = mapName + "-nr9_stale_sp_" + System.nanoTime();
        Transaction t = te.beginTransaction();
        try {
            TransactionMap<String, String> map = t.openMap(name, stringType(), stringType(),
                    storage);
            map.put("a", "1");
            map.put("b", "2");
            t.rollbackToSavepoint(1);
            assertEquals("1", map.get("a"));
            assertNull(map.get("b"));
            t.addSavepoint("sp");
            map.put("c", "3");
            t.rollbackToSavepoint(0);
            assertNull(map.get("a"));
            assertNull(map.get("c"));
            map.put("d", "4");
            map.put("e", "5");
            map.put("f", "6");

            // "sp" pointed to logId 1 in an old generation; after the rollback
            // to 0 the logId 1 was reused by "d". It must remain invalid and
            // must not modify data.
            assertInvalidSavepoint(() -> t.rollbackToSavepoint("sp"));
            assertNull(map.get("a"));
            assertNull(map.get("b"));
            assertNull(map.get("c"));
            assertEquals("4", map.get("d"));
            assertEquals("5", map.get("e"));
            assertEquals("6", map.get("f"));
            t.commit();
            assertNull(map.get("a"));
            assertNull(map.get("b"));
            assertNull(map.get("c"));
            assertEquals("4", map.get("d"));
            assertEquals("5", map.get("e"));
            assertEquals("6", map.get("f"));
        } finally {
            if (!t.isClosed())
                t.rollback();
        }
    }

    @Test
    public void duplicateRollbackOfBaseTokenIsIdempotentWithoutSessionStatus() {
        String name = mapName + "-nr9_dup_rb_" + System.nanoTime();
        Transaction t = te.beginTransaction();
        try {
            TransactionMap<String, String> map = t.openMap(name, stringType(), stringType(),
                    storage);
            int rowSavepoint = t.getSavepointId();
            map.put("a", "1");
            // First rollback (as done by IndexBatchState.finish) invalidates the token.
            t.rollbackToSavepoint(rowSavepoint);
            assertNull(map.get("a"));
            // Second rollback of the same token (as done by Update/MerSert/Delete
            // rollbackRowSavepoint) must be idempotent; there is no session status
            // STATEMENT_COMPLETED here.
            t.rollbackToSavepoint(rowSavepoint);
            assertNull(map.get("a"));

            map.put("b", "2");
            assertEquals("2", map.get("b"));
            t.commit();
            assertNull(map.get("a"));
            assertEquals("2", map.get("b"));
        } finally {
            if (!t.isClosed())
                t.rollback();
        }
    }
}
