/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.aote;

import java.lang.reflect.Field;
import java.util.Map;

import org.junit.Test;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.storage.type.StorageDataType;
import com.lealone.storage.type.StorageDataTypeFactory;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionMap;

/**
 * Round-11 Phase A transaction savepoint cleanup/API regressions:
 * (1) numeric/internal rollback removes named savepoints whose token lies
 * past the rollback target so hasSavepoints/DDL guard no longer stay stuck,
 * while a named savepoint at the target token keeps normal rollback semantics;
 * (2) rollbackToCommandStart resolves a token invalidated by a nested rollback
 * to the generation base of the truncation containing the command-start token
 * (not simply the latest truncation) and removes command-created savepoints;
 * (3) closed transactions reject addSavepoint/rollbackToSavepoint(name);
 * (4) rollback-only transactions reject commit until explicitly rolled back.
 */
public class EleventhRoundSessionSavepointCleanupTest extends AoteTestBase {

    private StorageDataType stringType() {
        return StorageDataTypeFactory.getStringType();
    }

    private void assertInvalidSavepoint(Runnable action) {
        try {
            action.run();
            fail("stale/invalid savepoint token must be rejected");
        } catch (DbException e) {
            assertEquals(ErrorCode.SAVEPOINT_IS_INVALID_1, e.getErrorCode());
        }
    }

    private static Object field(Transaction t, String name) throws Exception {
        assertTrue("expected AOTransaction", t instanceof com.lealone.transaction.aote.AOTransaction);
        Field f = t.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(t);
    }

    private void assertClosedRejected(Transaction t) {
        try {
            t.addSavepoint("closed_sp");
            fail("addSavepoint on closed transaction must fail");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("Transaction is closed"));
        }
        try {
            t.rollbackToSavepoint("closed_sp");
            fail("rollbackToSavepoint(name) on closed transaction must fail");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("Transaction is closed"));
        }
    }

    @Test
    public void numericRollbackCleansNamedSavepointsAndSideEffectEntries() throws Exception {
        String name = mapName + "-r11_clean_" + System.nanoTime();
        Transaction t = te.beginTransaction();
        try {
            TransactionMap<String, String> map = t.openMap(name, stringType(), stringType(),
                    storage);
            map.put("a", "1");
            t.addSavepoint("sp1");
            map.put("b", "2");
            t.addSavepoint("sp2");
            map.put("c", "3");
            // rollback past both named savepoints
            t.rollbackToSavepoint(0);
            assertFalse("named savepoints past the rollback target must be removed",
                    t.hasSavepoints());
            assertInvalidSavepoint(() -> t.rollbackToSavepoint("sp1"));
            assertInvalidSavepoint(() -> t.rollbackToSavepoint("sp2"));
            assertNull(map.get("a"));
            assertNull(map.get("b"));
            assertNull(map.get("c"));
            Object sideEffects = field(t, "savepointSideEffectSequences");
            if (sideEffects != null) {
                assertTrue("side-effect savepoint entries must be cleaned with the savepoints",
                        ((Map<?, ?>) sideEffects).isEmpty());
            }

            // A named savepoint at the rollback target token still works.
            map.put("d", "4");
            int target = t.getSavepointId();
            t.addSavepoint("kept");
            map.put("e", "5");
            t.rollbackToSavepoint(target);
            assertTrue("savepoint at the target token remains usable", t.hasSavepoints());
            assertNull(map.get("e"));
            assertEquals("4", map.get("d"));
            t.rollbackToSavepoint("kept");
            assertFalse("rollback to named savepoint removes it", t.hasSavepoints());
            assertEquals("4", map.get("d"));
            assertNull(map.get("e"));

            t.commit();
            assertEquals("4", map.get("d"));
            assertNull(map.get("e"));
        } finally {
            if (!t.isClosed())
                t.rollback();
        }
    }

    @Test
    public void rollbackToCommandStartResolvesTruncatedTokenAndRemovesCommandSavepoints()
            throws Exception {
        String name = mapName + "-r11_cmd_rb_" + System.nanoTime();
        Transaction t = te.beginTransaction();
        try {
            TransactionMap<String, String> map = t.openMap(name, stringType(), stringType(),
                    storage);
            map.put("a", "1");
            t.addSavepoint("sp");
            map.put("b", "2");
            int commandToken = t.getSavepointId();
            int startLogId = t.getCurrentUndoLogId();
            long watermark = t.getSavepointCreationWatermark();

            map.put("c", "3");
            // Nested rollback truncates commandToken (2) to the generation base log1.
            t.rollbackToSavepoint("sp");
            assertNull(map.get("b"));
            assertNull(map.get("c"));
            // writes after the nested rollback are still within the failed command
            map.put("d", "4");
            t.addSavepoint("sp2");
            map.put("e", "5");
            int tokenBefore = t.getSavepointId();
            assertTrue(t.hasSavepoints());

            t.rollbackToCommandStart(commandToken, startLogId, 0L, watermark);
            assertEquals("1", map.get("a"));
            assertNull(map.get("b"));
            assertNull(map.get("c"));
            assertNull(map.get("d"));
            assertNull("writes after nested rollback must be undone", map.get("e"));
            assertEquals(1, t.getCurrentUndoLogId());
            assertFalse("savepoint created during failed command must be removed",
                    t.hasSavepoints());
            assertTrue("token generation advances after command rollback",
                    t.getSavepointId() > tokenBefore);
            // The old command token is not a public generation-base alias: a
            // direct numeric rollback with it must still be rejected.
            assertInvalidSavepoint(() -> t.rollbackToSavepoint(commandToken));
            t.commit();
            assertEquals("1", map.get("a"));
            assertNull(map.get("e"));
        } finally {
            if (!t.isClosed())
                t.rollback();
        }
    }

    @Test
    public void rollbackToCommandStartUsesEarliestTruncationContainingCommandToken()
            throws Exception {
        String name = mapName + "-r11_cmd_multi_" + System.nanoTime();
        Transaction t = te.beginTransaction();
        try {
            TransactionMap<String, String> map = t.openMap(name, stringType(), stringType(),
                    storage);
            map.put("a", "1");
            t.addSavepoint("pre");
            int commandToken = t.getSavepointId();
            int startLogId = t.getCurrentUndoLogId();
            long watermark = t.getSavepointCreationWatermark();

            map.put("b", "2");
            // truncation #1 contains commandToken (target token1, base log1)
            t.rollbackToSavepoint("pre");
            map.put("c", "3");
            t.addSavepoint("sp2");
            map.put("d", "4");
            // truncation #2 (target token4, base log2) is later but does NOT
            // contain commandToken; it must not become the command boundary
            t.rollbackToSavepoint("sp2");
            map.put("e", "5");

            t.rollbackToCommandStart(commandToken, startLogId, 0L, watermark);
            assertEquals("1", map.get("a"));
            assertNull(map.get("b"));
            assertNull("write before later inner savepoint must also be undone", map.get("c"));
            assertNull(map.get("d"));
            assertNull(map.get("e"));
            assertEquals(1, t.getCurrentUndoLogId());
            assertFalse(t.hasSavepoints());
            t.commit();
            assertEquals("1", map.get("a"));
            assertNull(map.get("c"));
            assertNull(map.get("e"));
        } finally {
            if (!t.isClosed())
                t.rollback();
        }
    }

    @Test
    public void rollbackToCommandStartRejectsUnresolvableToken() {
        String name = mapName + "-r11_cmd_bad_" + System.nanoTime();
        Transaction t = te.beginTransaction();
        try {
            TransactionMap<String, String> map = t.openMap(name, stringType(), stringType(),
                    storage);
            map.put("a", "1");
            assertInvalidSavepoint(() -> t.rollbackToCommandStart(9999, 1, 0L, 0L));
            assertEquals("1", map.get("a"));
            t.commit();
        } finally {
            if (!t.isClosed())
                t.rollback();
        }
    }

    @Test
    public void closedTransactionRejectsAddAndNamedRollback() {
        Transaction t1 = te.beginTransaction();
        t1.commit();
        assertClosedRejected(t1);

        Transaction t2 = te.beginTransaction();
        t2.rollback();
        assertClosedRejected(t2);
    }

    @Test
    public void rollbackOnlyTransactionRejectsCommitUntilRollback() {
        String name = mapName + "-r11_ro_" + System.nanoTime();
        Transaction t = te.beginTransaction();
        try {
            TransactionMap<String, String> map = t.openMap(name, stringType(), stringType(),
                    storage);
            map.put("a", "1");
            t.setRollbackOnly();
            assertTrue(t.isRollbackOnly());
            try {
                t.commit();
                fail("commit of rollback-only transaction must fail");
            } catch (DbException e) {
                assertEquals(ErrorCode.GENERAL_ERROR_1, e.getErrorCode());
                assertTrue(e.getMessage().contains("rollback-only"));
            }
            assertFalse("failed commit must not close the transaction", t.isClosed());
            t.rollback();
            assertTrue(t.isClosed());
        } finally {
            if (!t.isClosed())
                t.rollback();
        }
        Transaction check = te.beginTransaction();
        try {
            TransactionMap<String, String> map = check.openMap(name, stringType(), stringType(),
                    storage);
            assertNull(map.get("a"));
        } finally {
            check.commit();
        }
    }

    @Test
    public void emptyCommittedTransactionPublishesCommitTimestamp() {
        Transaction t = te.beginTransaction();
        long beginTid = t.getTransactionId();
        assertFalse(t.isClosed());
        t.commit();
        assertTrue(t.isClosed());
        long commitTs = t.getCommitTimestamp();
        assertTrue("empty committed transaction must publish commitTimestamp > begin tid, was "
                + commitTs, commitTs > beginTid);

        Transaction next = te.beginTransaction();
        try {
            assertTrue("subsequent transaction begin tid must be after commitTimestamp",
                    next.getTransactionId() > commitTs);
            assertTrue("empty transaction commitTimestamp must be positive before end",
                    next.getTransactionId() > 0);
        } finally {
            if (!next.isClosed())
                next.rollback();
        }

        Transaction async = te.beginTransaction();
        long asyncBeginTid = async.getTransactionId();
        final boolean[] completed = new boolean[1];
        async.asyncCommit(() -> completed[0] = true);
        assertTrue("empty async commit callback must complete", completed[0]);
        assertTrue(async.isClosed());
        assertTrue("empty async committed transaction must publish commitTimestamp",
                async.getCommitTimestamp() > asyncBeginTid);
    }
}
