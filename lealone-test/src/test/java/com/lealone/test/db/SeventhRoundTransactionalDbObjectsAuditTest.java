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
import com.lealone.db.value.ValueInt;

/**
 * Seventh-round audit: when a lock handler fires during a mid-transaction
 * sequence lock release, commit() must report false and schema-only side
 * effects must be deferred until the snapshot really commits or rolls back.
 */
public class SeventhRoundTransactionalDbObjectsAuditTest extends DbObjectTestBase {

    private DbObject newConstant(String name) {
        return new Constant(schema, -1, name, ValueInt.get(1));
    }

    @Test
    public void deferredCommitActionsRunOnlyOnRealCommit() {
        TransactionalDbObjects dbObjects = new TransactionalDbObjects();
        dbObjects.add(newConstant("sr7_tdo_base_commit"));
        AtomicInteger commits = new AtomicInteger();
        AtomicInteger rollbacks = new AtomicInteger();

        session.setAutoCommit(false);
        dbObjects.copyOnAdd(session, newConstant("sr7_tdo_pending_commit"));
        TransactionalDbObjects.enterSequenceLockRelease();
        try {
            assertFalse("mid-transaction commit must be deferred",
                    dbObjects.commitWithResult());
            dbObjects.addDeferredActions(commits::incrementAndGet, rollbacks::incrementAndGet);
        } finally {
            TransactionalDbObjects.exitSequenceLockRelease();
        }
        assertNull("committed snapshot must not expose uncommitted object",
                dbObjects.find(null, "sr7_tdo_pending_commit"));
        assertEquals(0, commits.get());
        assertEquals(0, rollbacks.get());

        session.commit();
        session.setAutoCommit(true);
        assertNotNull(dbObjects.find(session, "sr7_tdo_pending_commit"));
        assertEquals(1, commits.get());
        assertEquals(0, rollbacks.get());
    }

    @Test
    public void deferredRollbackActionsRunOnRealRollback() {
        TransactionalDbObjects dbObjects = new TransactionalDbObjects();
        dbObjects.add(newConstant("sr7_tdo_base_rollback"));
        AtomicInteger commits = new AtomicInteger();
        AtomicInteger rollbacks = new AtomicInteger();

        session.setAutoCommit(false);
        dbObjects.copyOnAdd(session, newConstant("sr7_tdo_pending_rollback"));
        TransactionalDbObjects.enterSequenceLockRelease();
        try {
            assertFalse(dbObjects.commitWithResult());
            dbObjects.addDeferredActions(commits::incrementAndGet, rollbacks::incrementAndGet);
        } finally {
            TransactionalDbObjects.exitSequenceLockRelease();
        }

        session.rollback();
        session.setAutoCommit(true);
        assertNull(dbObjects.find(session, "sr7_tdo_pending_rollback"));
        assertEquals(0, commits.get());
        assertEquals(1, rollbacks.get());
    }
}
