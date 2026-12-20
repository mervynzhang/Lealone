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
 * Ninth-round audit (High): each transaction/snapshot must own an isolated
 * object map. A committed transaction's objects must not disappear when a
 * later transaction rolls back, and rolled-back objects must not leak into
 * active or committed snapshots.
 */
public class NinthRoundStorageTxTransactionalDbObjectsTest extends DbObjectTestBase {

    private DbObject newConstant(String name) {
        return new Constant(schema, -1, name, ValueInt.get(1));
    }

    private ServerSession newManualSession() {
        ServerSession s = createSession();
        s.setAutoCommit(false);
        return s;
    }

    private void closeQuietly(ServerSession s) {
        if (s != null) {
            try {
                if (!s.isAutoCommit())
                    s.rollback();
            } catch (Throwable ignore) {
            }
            try {
                s.setAutoCommit(true);
            } catch (Throwable ignore) {
            }
            try {
                s.close();
            } catch (Throwable ignore) {
            }
        }
    }

    @Test
    public void committedObjectSurvivesOtherTransactionRollback() {
        TransactionalDbObjects dbObjects = new TransactionalDbObjects();
        dbObjects.add(newConstant("NR9_TDO_BASE"));
        ServerSession s1 = session;
        ServerSession s2 = newManualSession();
        try {
            s1.setAutoCommit(false);
            dbObjects.copyOnAdd(s1, newConstant("NR9_TDO_A"));
            dbObjects.copyOnAdd(s2, newConstant("NR9_TDO_B"));

            // Neither transaction may see the other's uncommitted object.
            assertNotNull(dbObjects.find(s1, "NR9_TDO_A"));
            assertNull("T2 must not see T1 uncommitted object",
                    dbObjects.find(s2, "NR9_TDO_A"));
            assertNull("findCurrent(s2) must not expose T1 uncommitted object",
                    dbObjects.findCurrent(s2, "NR9_TDO_A"));
            assertNotNull(dbObjects.find(s2, "NR9_TDO_B"));
            assertNull("T1 must not see T2 uncommitted object",
                    dbObjects.find(s1, "NR9_TDO_B"));
            assertNull("committed snapshot must not expose uncommitted object",
                    dbObjects.find(null, "NR9_TDO_A"));
            assertNull(dbObjects.find(null, "NR9_TDO_B"));

            // T1 commits while T2 is still active: A becomes visible in the
            // committed snapshot and through READ_COMMITTED lookups.
            s1.commit();
            s1.setAutoCommit(true);
            assertNotNull(dbObjects.find(null, "NR9_TDO_A"));
            assertNull(dbObjects.find(null, "NR9_TDO_B"));
            assertNotNull(dbObjects.find(s2, "NR9_TDO_A"));
            assertNotNull(dbObjects.findCurrent(s2, "NR9_TDO_A"));
            assertNotNull(dbObjects.findCurrent("NR9_TDO_A"));
            assertNotNull(dbObjects.findCurrent(s2, "NR9_TDO_B"));

            // T2 rolls back only its own object; T1's committed A must survive.
            s2.rollback();
            s2.setAutoCommit(true);
            assertNotNull("T1 committed object must survive T2 rollback",
                    dbObjects.find(null, "NR9_TDO_A"));
            assertNull("T2 rolled-back object must disappear", dbObjects.find(null, "NR9_TDO_B"));
            assertNotNull(dbObjects.find(s1, "NR9_TDO_A"));
            assertNotNull(dbObjects.find(s2, "NR9_TDO_A"));
            assertNull(dbObjects.find(s2, "NR9_TDO_B"));
            assertNull(dbObjects.findCurrent("NR9_TDO_B"));
            assertNotNull(dbObjects.findCurrent("NR9_TDO_A"));
        } finally {
            try {
                if (!s1.isAutoCommit())
                    s1.rollback();
            } catch (Throwable ignore) {
            }
            s1.setAutoCommit(true);
            closeQuietly(s2);
        }
    }

    @Test
    public void rolledBackObjectDoesNotLeakIntoActiveOrCommittedSnapshot() {
        TransactionalDbObjects dbObjects = new TransactionalDbObjects();
        dbObjects.add(newConstant("NR9_TDO_RB_BASE"));
        ServerSession s1 = session;
        ServerSession s2 = newManualSession();
        try {
            s1.setAutoCommit(false);
            dbObjects.copyOnAdd(s1, newConstant("NR9_TDO_RB_A"));
            dbObjects.copyOnAdd(s2, newConstant("NR9_TDO_RB_B"));

            s1.rollback();
            s1.setAutoCommit(true);

            assertNull("rolled-back object must not leak into active T2 find",
                    dbObjects.find(s2, "NR9_TDO_RB_A"));
            assertNull("rolled-back object must not leak into findCurrent(s2)",
                    dbObjects.findCurrent(s2, "NR9_TDO_RB_A"));
            assertNull("rolled-back object must not leak into live map",
                    dbObjects.findCurrent("NR9_TDO_RB_A"));
            assertNull(dbObjects.find(null, "NR9_TDO_RB_A"));
            assertNotNull(dbObjects.find(s2, "NR9_TDO_RB_B"));
            assertNotNull(dbObjects.findCurrent(s2, "NR9_TDO_RB_B"));

            s2.commit();
            s2.setAutoCommit(true);
            assertNull("committed snapshot must not contain rolled-back object",
                    dbObjects.find(null, "NR9_TDO_RB_A"));
            assertNotNull(dbObjects.find(null, "NR9_TDO_RB_B"));
            assertNotNull(dbObjects.find(s1, "NR9_TDO_RB_B"));
            assertNull(dbObjects.find(s1, "NR9_TDO_RB_A"));
        } finally {
            try {
                if (!s1.isAutoCommit())
                    s1.rollback();
            } catch (Throwable ignore) {
            }
            s1.setAutoCommit(true);
            closeQuietly(s2);
        }
    }

    @Test
    public void independentCommitsMergeIntoCommittedSnapshot() {
        TransactionalDbObjects dbObjects = new TransactionalDbObjects();
        dbObjects.add(newConstant("NR9_TDO_MERGE_BASE"));
        ServerSession s1 = session;
        ServerSession s2 = newManualSession();
        try {
            s1.setAutoCommit(false);
            dbObjects.copyOnAdd(s1, newConstant("NR9_TDO_MERGE_A"));
            dbObjects.copyOnAdd(s2, newConstant("NR9_TDO_MERGE_B"));

            s1.commit();
            s1.setAutoCommit(true);
            s2.commit();
            s2.setAutoCommit(true);

            assertNotNull(dbObjects.find(null, "NR9_TDO_MERGE_BASE"));
            assertNotNull(dbObjects.find(null, "NR9_TDO_MERGE_A"));
            assertNotNull(dbObjects.find(null, "NR9_TDO_MERGE_B"));
            assertNotNull(dbObjects.findCurrent("NR9_TDO_MERGE_A"));
            assertNotNull(dbObjects.findCurrent("NR9_TDO_MERGE_B"));
        } finally {
            try {
                if (!s1.isAutoCommit())
                    s1.rollback();
            } catch (Throwable ignore) {
            }
            s1.setAutoCommit(true);
            closeQuietly(s2);
        }
    }

    @Test
    public void repeatableReadSnapshotStaysIsolatedFromLaterCommit() {
        TransactionalDbObjects dbObjects = new TransactionalDbObjects();
        dbObjects.add(newConstant("NR9_TDO_RR_BASE"));
        ServerSession s1 = session;
        ServerSession s2 = newManualSession();
        try {
            s2.setTransactionIsolationLevel("REPEATABLE_READ");
            s1.setAutoCommit(false);
            dbObjects.copyOnAdd(s1, newConstant("NR9_TDO_RR_A"));
            dbObjects.copyOnAdd(s2, newConstant("NR9_TDO_RR_B"));

            s1.commit();
            s1.setAutoCommit(true);
            assertNotNull(dbObjects.find(null, "NR9_TDO_RR_A"));
            assertNull("RR snapshot must not see T1's later commit",
                    dbObjects.find(s2, "NR9_TDO_RR_A"));
            assertNull("findCurrent(s2) must keep RR snapshot isolation",
                    dbObjects.findCurrent(s2, "NR9_TDO_RR_A"));
            assertNull("getDbObjects(s2) must keep RR snapshot isolation",
                    dbObjects.getDbObjects(s2).get("NR9_TDO_RR_A"));
            assertNotNull("no-session findCurrent is committed-only",
                    dbObjects.findCurrent("NR9_TDO_RR_A"));
            assertNotNull(dbObjects.find(s2, "NR9_TDO_RR_B"));

            s2.commit();
            s2.setAutoCommit(true);
            assertNotNull(dbObjects.find(null, "NR9_TDO_RR_A"));
            assertNotNull("T2 commit must merge only its own change onto latest committed",
                    dbObjects.find(null, "NR9_TDO_RR_B"));
        } finally {
            try {
                if (!s1.isAutoCommit())
                    s1.rollback();
            } catch (Throwable ignore) {
            }
            s1.setAutoCommit(true);
            closeQuietly(s2);
        }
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
    public void deferredActionsRemainBoundToOriginalSnapshot() {
        TransactionalDbObjects dbObjects = new TransactionalDbObjects();
        dbObjects.add(newConstant("NR9_TDO_ACT_BASE"));
        ServerSession s1 = session;
        ServerSession s2 = newManualSession();
        AtomicInteger c1 = new AtomicInteger();
        AtomicInteger r1 = new AtomicInteger();
        AtomicInteger c2 = new AtomicInteger();
        AtomicInteger r2 = new AtomicInteger();
        try {
            s1.setAutoCommit(false);
            dbObjects.copyOnAdd(s1, newConstant("NR9_TDO_ACT_A"));
            deferActions(dbObjects, c1, r1);
            dbObjects.copyOnAdd(s2, newConstant("NR9_TDO_ACT_B"));
            deferActions(dbObjects, c2, r2);

            // T2 commits first, then T1 rolls back.
            s2.commit();
            s2.setAutoCommit(true);
            dbObjects.find(null, "NR9_TDO_ACT_B");
            assertEquals(1, c2.get());
            assertEquals(0, r2.get());
            assertEquals(0, c1.get());
            assertEquals(0, r1.get());
            assertNotNull(dbObjects.find(null, "NR9_TDO_ACT_B"));
            assertNull(dbObjects.find(null, "NR9_TDO_ACT_A"));

            s1.rollback();
            s1.setAutoCommit(true);
            dbObjects.find(null, "NR9_TDO_ACT_A");
            assertEquals(1, r1.get());
            assertEquals(0, c1.get());
            assertEquals(1, c2.get());
            assertEquals(0, r2.get());
            assertNotNull(dbObjects.find(null, "NR9_TDO_ACT_B"));
            assertNull(dbObjects.find(null, "NR9_TDO_ACT_A"));
        } finally {
            try {
                if (!s1.isAutoCommit())
                    s1.rollback();
            } catch (Throwable ignore) {
            }
            s1.setAutoCommit(true);
            closeQuietly(s2);
        }
    }
}
