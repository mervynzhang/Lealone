/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.aote;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.storage.type.StorageDataType;
import com.lealone.storage.type.StorageDataTypeFactory;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.Transaction.SavepointRollbackListener;
import com.lealone.transaction.TransactionMap;
import com.lealone.transaction.aote.AOTransaction;

/**
 * Tenth-round Phase B API tests for Transaction savepoint rollback listeners:
 * correct target token/resolved undo log id across multiple rollbacks,
 * multiple/idempotent listeners, exception isolation, remove, stale/invalid
 * token silence, and no notification/cleanup on full rollback or commit.
 */
public class TenthRoundSessionSavepointHookTest extends AoteTestBase {

    private StorageDataType stringType() {
        return StorageDataTypeFactory.getStringType();
    }

    private static Object listenerField(Transaction t) throws Exception {
        assertTrue("expected AOTransaction but got " + t.getClass(), t instanceof AOTransaction);
        Field f = AOTransaction.class.getDeclaredField("savepointRollbackListeners");
        f.setAccessible(true);
        return f.get(t);
    }

    private void assertInvalidSavepoint(Runnable action) {
        try {
            action.run();
            fail("stale/invalid savepoint token must be rejected");
        } catch (DbException e) {
            assertEquals(ErrorCode.SAVEPOINT_IS_INVALID_1, e.getErrorCode());
        }
    }

    @Test
    public void listenerReceivesTokenAndResolvedLogIdAcrossMultipleRollbacks() {
        String name = mapName + "-t10_hook_multi_" + System.nanoTime();
        Transaction t = te.beginTransaction();
        try {
            assertFalse(t.hasSavepoints());
            assertEquals(0, t.getCurrentUndoLogId());
            TransactionMap<String, String> map = t.openMap(name, stringType(), stringType(),
                    storage);

            map.put("a", "1");
            int token1 = t.getSavepointId();
            int log1 = t.getCurrentUndoLogId();
            assertEquals(1, token1);
            assertEquals(1, log1);
            t.addSavepoint("sp1");
            assertTrue(t.hasSavepoints());
            map.put("b", "2");

            List<int[]> events = new ArrayList<>();
            SavepointRollbackListener listener = (token, toLogId) -> events.add(new int[] { token,
                    toLogId });
            t.addSavepointRollbackListener(listener);
            // adding the same listener twice is idempotent
            t.addSavepointRollbackListener(listener);

            t.rollbackToSavepoint("sp1");
            assertEquals(1, events.size());
            assertArrayEquals(new int[] { token1, log1 }, events.get(0));
            assertNull(map.get("b"));
            assertEquals("1", map.get("a"));
            assertFalse("rollback to named savepoint removes it", t.hasSavepoints());
            assertEquals(log1, t.getCurrentUndoLogId());
            int tokenAfterRb1 = t.getSavepointId();
            assertTrue("token generation advances after rollback", tokenAfterRb1 > token1);

            // numeric rollbackToSavepoint(int): token was allocated after a rollback epoch
            map.put("c", "3");
            int token2 = t.getSavepointId();
            int log2 = t.getCurrentUndoLogId();
            assertEquals(2, log2);
            map.put("d", "4");
            t.rollbackToSavepoint(token2);
            assertEquals(2, events.size());
            assertArrayEquals(new int[] { token2, log2 }, events.get(1));
            assertNull(map.get("d"));
            assertEquals("3", map.get("c"));
            assertNull(map.get("b"));

            // named rollback after another epoch resolves token -> undo log id
            int token3 = t.getSavepointId();
            int logBeforeNext = t.getCurrentUndoLogId();
            t.addSavepoint("sp2");
            assertTrue(t.hasSavepoints());
            map.put("e", "5");
            t.rollbackToSavepoint("sp2");
            assertEquals(3, events.size());
            assertArrayEquals(new int[] { token3, logBeforeNext }, events.get(2));
            assertNull(map.get("e"));
            assertEquals("3", map.get("c"));
            assertFalse(t.hasSavepoints());

            t.commit();
            assertEquals(0, t.getCurrentUndoLogId());
            assertFalse(t.hasSavepoints());
        } finally {
            if (!t.isClosed())
                t.rollback();
        }
    }

    @Test
    public void listenerExceptionDoesNotBreakRollbackOrOtherListeners() throws Exception {
        String name = mapName + "-t10_hook_ex_" + System.nanoTime();
        Transaction t = te.beginTransaction();
        try {
            TransactionMap<String, String> map = t.openMap(name, stringType(), stringType(),
                    storage);
            map.put("a", "1");
            t.addSavepoint("sp");
            map.put("b", "2");

            List<int[]> goodEvents = new ArrayList<>();
            int[] badCalls = new int[1];
            SavepointRollbackListener bad = (token, toLogId) -> {
                badCalls[0]++;
                throw new RuntimeException("listener boom");
            };
            SavepointRollbackListener good = (token, toLogId) -> goodEvents.add(
                    new int[] { token, toLogId });
            SavepointRollbackListener selfRemoving = new SavepointRollbackListener() {
                @Override
                public void onRollbackToSavepoint(int savepointToken, int toUndoLogId) {
                    goodEvents.add(new int[] { savepointToken, toUndoLogId });
                    t.removeSavepointRollbackListener(this);
                }
            };
            t.addSavepointRollbackListener(bad);
            t.addSavepointRollbackListener(good);
            t.addSavepointRollbackListener(selfRemoving);

            // throwing listener must not break rollback or prevent later listeners
            t.rollbackToSavepoint("sp");
            assertEquals(1, badCalls[0]);
            assertEquals("good and self-removing listeners must both be called", 2,
                    goodEvents.size());
            assertNull(map.get("b"));
            assertEquals("1", map.get("a"));

            // self-removing listener is gone; bad/good are still registered
            map.put("c", "3");
            t.addSavepoint("sp2");
            map.put("d", "4");
            t.rollbackToSavepoint("sp2");
            assertEquals(2, badCalls[0]);
            assertEquals(3, goodEvents.size());
            assertNull(map.get("d"));
            assertEquals("3", map.get("c"));

            // removing listeners (including repeated remove) stops notifications
            t.removeSavepointRollbackListener(good);
            t.removeSavepointRollbackListener(bad);
            t.removeSavepointRollbackListener(good);
            map.put("e", "5");
            t.addSavepoint("sp3");
            map.put("f", "6");
            t.rollbackToSavepoint("sp3");
            assertEquals(2, badCalls[0]);
            assertEquals(3, goodEvents.size());
            assertNull(map.get("f"));
            assertEquals("5", map.get("e"));
            t.commit();
        } finally {
            if (!t.isClosed())
                t.rollback();
        }
    }

    @Test
    public void fullRollbackAndCommitDoNotNotifyAndClearListeners() throws Exception {
        String name = mapName + "-t10_hook_full_" + System.nanoTime();
        Transaction t = te.beginTransaction();
        try {
            TransactionMap<String, String> map = t.openMap(name, stringType(), stringType(),
                    storage);
            map.put("a", "1");
            t.addSavepoint("sp");
            map.put("b", "2");
            List<int[]> events = new ArrayList<>();
            SavepointRollbackListener listener = (token, toLogId) -> events.add(new int[] { token,
                    toLogId });
            t.addSavepointRollbackListener(listener);

            t.rollback();
            assertTrue(t.isClosed());
            assertEquals("full transaction rollback must not notify savepoint listeners", 0,
                    events.size());
            assertNull("endTransaction must clear listener list", listenerField(t));
            assertEquals(0, t.getCurrentUndoLogId());
            assertFalse(t.hasSavepoints());

            // registering/removing on an ended transaction is a safe no-op
            t.addSavepointRollbackListener(listener);
            t.removeSavepointRollbackListener(listener);
            assertNull(listenerField(t));

            Transaction t2 = te.beginTransaction();
            try {
                TransactionMap<String, String> map2 = t2.openMap(name, stringType(), stringType(),
                        storage);
                map2.put("x", "1");
                t2.addSavepointRollbackListener(listener);
                t2.commit();
                assertEquals("commit must not notify savepoint listeners", 0, events.size());
                assertNull("commit must clear listener list", listenerField(t2));
                assertEquals(0, t2.getCurrentUndoLogId());
            } finally {
                if (!t2.isClosed())
                    t2.rollback();
            }
        } finally {
            if (!t.isClosed())
                t.rollback();
        }
    }

    @Test
    public void staleOrDuplicateRollbackDoesNotNotify() {
        String name = mapName + "-t10_hook_stale_" + System.nanoTime();
        Transaction t = te.beginTransaction();
        try {
            TransactionMap<String, String> map = t.openMap(name, stringType(), stringType(),
                    storage);
            map.put("a", "1");
            t.addSavepoint("sp");
            map.put("b", "2");
            // rollback to token 0 makes named savepoint "sp" (token 1) stale
            t.rollbackToSavepoint(0);
            map.put("d", "4");
            map.put("e", "5");
            map.put("f", "6");

            List<int[]> events = new ArrayList<>();
            SavepointRollbackListener listener = (token, toLogId) -> events.add(new int[] { token,
                    toLogId });
            t.addSavepointRollbackListener(listener);

            assertInvalidSavepoint(() -> t.rollbackToSavepoint("sp"));
            assertTrue(events.isEmpty());
            assertInvalidSavepoint(() -> t.rollbackToSavepoint(9999));
            assertTrue(events.isEmpty());

            map.put("g", "7");
            int token = t.getSavepointId();
            int log = t.getCurrentUndoLogId();
            map.put("h", "8");
            t.rollbackToSavepoint(token);
            assertEquals(1, events.size());
            assertArrayEquals(new int[] { token, log }, events.get(0));
            assertNull(map.get("h"));
            assertEquals("7", map.get("g"));
            assertEquals("4", map.get("d"));

            // duplicate rollback of the current generation base token is idempotent
            // and does not perform another undo rollback, so no extra notification
            t.rollbackToSavepoint(token);
            assertEquals(1, events.size());
            assertNull(map.get("h"));
            assertEquals("7", map.get("g"));
            t.commit();
        } finally {
            if (!t.isClosed())
                t.rollback();
        }
    }
}
