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
 * Eighth-round audit (Medium): a stale/invalidated savepoint token must not
 * roll back operations of a new undo-log generation after log ids are reused.
 */
public class EighthRoundStorageSavepointTest extends AoteTestBase {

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
    public void staleTokenCannotRollbackNewGenerationOperations() {
        String name = mapName + "-er8_stale_" + System.nanoTime();
        Transaction t = te.beginTransaction();
        try {
            TransactionMap<String, String> map = t.openMap(name, stringType(), stringType(),
                    storage);
            int sp0 = t.getSavepointId();
            map.put("a", "1");
            int sp1 = t.getSavepointId();
            map.put("b", "2");
            t.rollbackToSavepoint(sp0);

            // Reuse undo-log ids with a new generation.
            map.put("c", "3");
            assertInvalidSavepoint(() -> t.rollbackToSavepoint(sp1));
            assertInvalidSavepoint(() -> t.rollbackToSavepoint(sp0));
            assertNull("stale rollback must not undo old op a", map.get("a"));
            assertNull("stale rollback must not undo old op b", map.get("b"));
            assertEquals("stale rollback must not undo new generation op c", "3", map.get("c"));

            // A token captured in the current generation still works.
            int current = t.getSavepointId();
            map.put("d", "4");
            t.rollbackToSavepoint(current);
            assertNull(map.get("d"));
            assertEquals("3", map.get("c"));
            t.commit();
            assertEquals("3", map.get("c"));
        } finally {
            if (!t.isClosed())
                t.rollback();
        }
    }

    @Test
    public void fullRollbackStillWorksAfterRowRetryInvalidatedTokenZero() {
        String name = mapName + "-er8_full_rb_" + System.nanoTime();
        Transaction t = te.beginTransaction();
        try {
            TransactionMap<String, String> map = t.openMap(name, stringType(), stringType(),
                    storage);
            map.put("a", "1");
            t.rollbackToSavepoint(0);
            map.put("b", "2");
            // Full rollback must not be blocked by token 0 being invalidated.
            t.rollback();
            assertTrue(t.isClosed());
        } catch (RuntimeException e) {
            if (!t.isClosed())
                t.rollback();
            throw e;
        }
        Transaction check = te.beginTransaction();
        try {
            TransactionMap<String, String> map = check.openMap(name, stringType(), stringType(),
                    storage);
            assertNull(map.get("b"));
        } finally {
            check.commit();
        }
    }

    @Test
    public void namedSavepointStillWorksAfterInternalRetryInvalidatedSameToken() {
        String name = mapName + "-er8_named_" + System.nanoTime();
        Transaction t = te.beginTransaction();
        try {
            TransactionMap<String, String> map = t.openMap(name, stringType(), stringType(),
                    storage);
            t.addSavepoint("sp");
            map.put("a", "1");
            // Simulate a row-level retry rolling back to the same token as the named savepoint.
            t.rollbackToSavepoint(0);
            assertNull(map.get("a"));
            map.put("c", "3");
            t.rollbackToSavepoint("sp");
            assertNull("named savepoint must roll back state to its base token", map.get("c"));
            assertInvalidSavepoint(() -> t.rollbackToSavepoint("sp"));
            map.put("d", "4");
            t.commit();
            assertEquals("4", map.get("d"));
        } finally {
            if (!t.isClosed())
                t.rollback();
        }
    }
}
