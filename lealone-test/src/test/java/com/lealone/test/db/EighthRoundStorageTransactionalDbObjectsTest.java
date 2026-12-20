/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.lealone.db.DbObject;
import com.lealone.db.TransactionalDbObjects;
import com.lealone.db.schema.Constant;
import com.lealone.db.session.ServerSession;
import com.lealone.db.value.ValueInt;

/**
 * Eighth-round audit (Medium): copy() by another transaction must not clear
 * deferred commit/rollback actions still owned by the previous snapshot;
 * deferred actions are bound to snapshot owner/version.
 */
public class EighthRoundStorageTransactionalDbObjectsTest extends DbObjectTestBase {

    private DbObject newConstant(String name) {
        return new Constant(schema, -1, name, ValueInt.get(1));
    }

    private void deferActions(TransactionalDbObjects dbObjects, AtomicInteger commits,
            AtomicInteger rollbacks) {
        TransactionalDbObjects.enterSequenceLockRelease();
        try {
            assertFalse("mid-transaction commit must be deferred",
                    dbObjects.commitWithResult());
            dbObjects.addDeferredActions(commits::incrementAndGet, rollbacks::incrementAndGet);
        } finally {
            TransactionalDbObjects.exitSequenceLockRelease();
        }
    }

    @Test
    public void copyByAnotherTransactionPreservesDeferredActions() {
        TransactionalDbObjects dbObjects = new TransactionalDbObjects();
        dbObjects.add(newConstant("ER8_TDO_BASE"));
        ServerSession s1 = session;
        ServerSession s2 = createSession();
        AtomicInteger c1 = new AtomicInteger();
        AtomicInteger r1 = new AtomicInteger();
        AtomicInteger c2 = new AtomicInteger();
        AtomicInteger r2 = new AtomicInteger();
        try {
            s1.setAutoCommit(false);
            s2.setAutoCommit(false);
            dbObjects.copyOnAdd(s1, newConstant("ER8_TDO_A"));
            deferActions(dbObjects, c1, r1);

            // T2 copies the same TransactionalDbObjects while T1 is still active.
            dbObjects.copyOnAdd(s2, newConstant("ER8_TDO_B"));
            deferActions(dbObjects, c2, r2);

            // T1 commits: its deferred commit action must still run even though
            // the current snapshot now belongs to T2.
            s1.commit();
            s1.setAutoCommit(true);
            dbObjects.find(null, "ER8_TDO_A");
            assertEquals(1, c1.get());
            assertEquals(0, r1.get());
            assertEquals("T2 actions must not run before T2 finishes", 0, c2.get());
            assertEquals(0, r2.get());

            // T2 rolls back: its own deferred rollback action runs.
            s2.rollback();
            s2.setAutoCommit(true);
            dbObjects.find(null, "ER8_TDO_B");
            assertEquals(0, c2.get());
            assertEquals(1, r2.get());
            assertEquals(1, c1.get());
            assertEquals(0, r1.get());
        } finally {
            try {
                s1.rollback();
            } catch (Throwable ignore) {
            }
            try {
                s2.rollback();
            } catch (Throwable ignore) {
            }
            s1.setAutoCommit(true);
            s2.setAutoCommit(true);
            s2.close();
        }
    }

    @Test
    public void copyPreservesRollbackActionOfPreviousTransaction() {
        TransactionalDbObjects dbObjects = new TransactionalDbObjects();
        dbObjects.add(newConstant("ER8_TDO_RB_BASE"));
        ServerSession s1 = session;
        ServerSession s2 = createSession();
        AtomicInteger c1 = new AtomicInteger();
        AtomicInteger r1 = new AtomicInteger();
        AtomicInteger c2 = new AtomicInteger();
        AtomicInteger r2 = new AtomicInteger();
        try {
            s1.setAutoCommit(false);
            s2.setAutoCommit(false);
            dbObjects.copyOnAdd(s1, newConstant("ER8_TDO_RB_A"));
            deferActions(dbObjects, c1, r1);
            dbObjects.copyOnAdd(s2, newConstant("ER8_TDO_RB_B"));
            deferActions(dbObjects, c2, r2);

            s1.rollback();
            s1.setAutoCommit(true);
            dbObjects.find(null, "ER8_TDO_RB_A");
            assertEquals(0, c1.get());
            assertEquals(1, r1.get());
            assertEquals(0, c2.get());
            assertEquals(0, r2.get());

            s2.commit();
            s2.setAutoCommit(true);
            dbObjects.find(null, "ER8_TDO_RB_B");
            assertEquals(1, c2.get());
            assertEquals(0, r2.get());
            assertEquals(1, r1.get());
        } finally {
            try {
                s1.rollback();
            } catch (Throwable ignore) {
            }
            try {
                s2.rollback();
            } catch (Throwable ignore) {
            }
            s1.setAutoCommit(true);
            s2.setAutoCommit(true);
            s2.close();
        }
    }
}
