/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.db.DbObject;
import com.lealone.db.TransactionalDbObjects;
import com.lealone.db.schema.Constant;
import com.lealone.db.session.ServerSession;
import com.lealone.db.value.ValueInt;
import com.lealone.transaction.Transaction;

/**
 * Tenth-round audit regressions for TransactionalDbObjects: committed-only
 * enumeration/copies, instance synchronization, commitTimestamp based RR
 * snapshots, parent/child snapshot visibility, closed-transaction lookup
 * safety and gc flag handling.
 */
public class TenthRoundTdoTransactionalDbObjectsTest extends DbObjectTestBase {

    private DbObject newConstant(String name) {
        return new Constant(schema, -1, name, ValueInt.get(1));
    }

    private ServerSession newManualSession() {
        ServerSession s = createSession();
        s.setAutoCommit(false);
        return s;
    }

    private ServerSession newRepeatableReadSession() {
        ServerSession s = createSession();
        s.setTransactionIsolationLevel("REPEATABLE_READ");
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

    private void commitAndAuto(ServerSession s) {
        s.commit();
        s.setAutoCommit(true);
    }

    private static int activeTransactionCount(ServerSession s) {
        int n = 0;
        for (Transaction t : s.getDatabase().getTransactionEngine().currentTransactions()) {
            if (t != null && !t.isClosed()) {
                n++;
            }
        }
        return n;
    }

    private static TransactionalDbObjects oldOf(TransactionalDbObjects tdo) throws Exception {
        Field f = TransactionalDbObjects.class.getDeclaredField("old");
        f.setAccessible(true);
        return (TransactionalDbObjects) f.get(tdo);
    }

    private static boolean needGcOf(TransactionalDbObjects tdo) throws Exception {
        Field f = TransactionalDbObjects.class.getDeclaredField("needGc");
        f.setAccessible(true);
        return f.getBoolean(tdo);
    }

    private static long currentStateParentVersion(TransactionalDbObjects tdo) throws Exception {
        Field curF = TransactionalDbObjects.class.getDeclaredField("current");
        curF.setAccessible(true);
        Object current = curF.get(tdo);
        assertNotNull("current snapshot missing", current);
        Field pvF = current.getClass().getDeclaredField("parentVersion");
        pvF.setAccessible(true);
        return pvF.getLong(current);
    }

    @Test
    public void noSessionCallsUseCommittedSnapshotAndNeverMutateOtherSnapshots() {
        TransactionalDbObjects tdo = new TransactionalDbObjects();
        tdo.add(newConstant("R10_TDO_BASE"));
        ServerSession s1 = newManualSession();
        ServerSession s2 = newManualSession();
        try {
            tdo.copyOnAdd(s1, newConstant("R10_TDO_UNCOMMITTED"));

            assertNull(tdo.find(s2, "R10_TDO_UNCOMMITTED"));
            HashMap<String, DbObject> noSession = tdo.getDbObjects();
            assertNull("getDbObjects() must not expose uncommitted current snapshot",
                    noSession.get("R10_TDO_UNCOMMITTED"));
            assertNotNull(noSession.get("R10_TDO_BASE"));

            // returned map is an isolated copy: mutating it cannot alter internal state
            noSession.put("R10_TDO_INJECTED", newConstant("R10_TDO_INJECTED"));
            noSession.remove("R10_TDO_BASE");
            assertNull(tdo.find(null, "R10_TDO_INJECTED"));
            assertNotNull(tdo.find(null, "R10_TDO_BASE"));

            // session-aware enumeration sees own uncommitted changes only for owner
            assertNotNull(tdo.getDbObjects(s1).get("R10_TDO_UNCOMMITTED"));
            assertNull(tdo.getDbObjects(s2).get("R10_TDO_UNCOMMITTED"));
            assertNotNull(tdo.getDbObjects(s1).get("R10_TDO_BASE"));

            // no-session findCurrent uses the last session-aware read context on
            // this thread; the context here belongs to s2, not s1's snapshot
            assertNull(tdo.find(s2, "R10_TDO_UNCOMMITTED"));
            assertNull("findCurrent() must not expose another transaction's uncommitted DDL",
                    tdo.findCurrent("R10_TDO_UNCOMMITTED"));
            assertNotNull("session-aware findCurrent sees own uncommitted change",
                    tdo.findCurrent(s1, "R10_TDO_UNCOMMITTED"));

            // no-session remove/add operate on committed snapshot only
            tdo.remove("R10_TDO_UNCOMMITTED");
            assertNotNull("no-session remove must not delete another transaction's uncommitted object",
                    tdo.find(s1, "R10_TDO_UNCOMMITTED"));
            assertNull(tdo.find(null, "R10_TDO_UNCOMMITTED"));
        } finally {
            closeQuietly(s1);
            closeQuietly(s2);
        }
    }

    @Test
    public void concurrentCommitsDoNotLoseUpdatesOrThrow() throws Exception {
        ServerSession s1 = newManualSession();
        ServerSession s2 = newManualSession();
        int iterations = 300;
        AtomicInteger lost = new AtomicInteger();
        AtomicInteger errors = new AtomicInteger();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Transaction tx1 = s1.getTransaction();
            Transaction tx2 = s2.getTransaction();
            long tid1 = tx1.getTransactionId();
            long tid2 = tx2.getTransactionId();
            for (int i = 0; i < iterations; i++) {
                final TransactionalDbObjects tdo = new TransactionalDbObjects();
                for (int k = 0; k < 20; k++) {
                    tdo.add(newConstant("R10_CONC_P" + i + "_" + k));
                }
                final String a = "R10_CONC_A" + i;
                final String b = "R10_CONC_B" + i;
                tdo.copyOnAdd(s1, newConstant(a));
                tdo.copyOnAdd(s2, newConstant(b));
                final CyclicBarrier barrier = new CyclicBarrier(2);
                final AtomicReference<Throwable> err1 = new AtomicReference<>();
                final AtomicReference<Throwable> err2 = new AtomicReference<>();
                Future<?> f1 = executor.submit(() -> {
                    try {
                        barrier.await(5, TimeUnit.SECONDS);
                        tdo.commitWithResult(tid1, tx1);
                    } catch (Throwable t) {
                        err1.set(t);
                    }
                });
                Future<?> f2 = executor.submit(() -> {
                    try {
                        barrier.await(5, TimeUnit.SECONDS);
                        tdo.commitWithResult(tid2, tx2);
                    } catch (Throwable t) {
                        err2.set(t);
                    }
                });
                f1.get(10, TimeUnit.SECONDS);
                f2.get(10, TimeUnit.SECONDS);
                if (err1.get() != null || err2.get() != null) {
                    errors.incrementAndGet();
                } else if (tdo.find(null, a) == null || tdo.find(null, b) == null
                        || !tdo.getDbObjects().containsKey(a)
                        || !tdo.getDbObjects().containsKey(b)) {
                    lost.incrementAndGet();
                }
            }
        } finally {
            executor.shutdownNow();
            closeQuietly(s1);
            closeQuietly(s2);
        }
        assertEquals("concurrent commits must not throw", 0, errors.get());
        assertEquals("concurrent commits must not lose updates", 0, lost.get());
    }

    @Test
    public void repeatableReadUsesCommitTimestampNotBeginTid() {
        // 1) DDL transaction begins before RR transaction, commits after RR begins:
        // RR read-only must not see it, and first copy base must be the RR snapshot.
        TransactionalDbObjects tdo = new TransactionalDbObjects();
        tdo.add(newConstant("R10_RR_BASE"));
        ServerSession ddl = newManualSession();
        ServerSession rr = newRepeatableReadSession();
        try {
            long ddlTid = ddl.getTransaction().getTransactionId();
            tdo.copyOnAdd(ddl, newConstant("R10_RR_D1"));
            long rrTid = rr.getTransaction().getTransactionId();
            assertTrue(rrTid > ddlTid);
            assertNull(tdo.find(rr, "R10_RR_D1"));
            commitAndAuto(ddl);
            assertNotNull(tdo.find(null, "R10_RR_D1"));
            assertNull("RR read-only must not see DDL committed after RR began",
                    tdo.find(rr, "R10_RR_D1"));
            assertNull(tdo.findCurrent(rr, "R10_RR_D1"));

            tdo.copyOnAdd(rr, newConstant("R10_RR_OWN"));
            assertNull("RR first copy base must come from RR snapshot, not latest committed",
                    tdo.find(rr, "R10_RR_D1"));
            assertNotNull(tdo.find(rr, "R10_RR_OWN"));
            assertNull(tdo.getDbObjects(rr).get("R10_RR_D1"));
            assertNotNull(tdo.getDbObjects(rr).get("R10_RR_OWN"));
            assertNotNull(tdo.find(null, "R10_RR_D1"));
        } finally {
            closeQuietly(rr);
            closeQuietly(ddl);
        }

        // 2) DDL commits before RR transaction begins: RR must see the committed object.
        TransactionalDbObjects tdo2 = new TransactionalDbObjects();
        tdo2.add(newConstant("R10_RR2_BASE"));
        ServerSession ddl2 = newManualSession();
        ServerSession rr2 = newRepeatableReadSession();
        try {
            tdo2.copyOnAdd(ddl2, newConstant("R10_RR2_D2"));
            commitAndAuto(ddl2);
            rr2.getTransaction();
            assertNotNull("RR starting after commit must see committed DDL",
                    tdo2.find(rr2, "R10_RR2_D2"));
        } finally {
            closeQuietly(rr2);
            closeQuietly(ddl2);
        }

        // 3) DROP/remove reverse: RR keeps the pre-drop object, new RR after commit does not.
        TransactionalDbObjects tdo3 = new TransactionalDbObjects();
        tdo3.add(newConstant("R10_RR3_KEEP"));
        ServerSession ddl3 = newManualSession();
        ServerSession rr3 = newRepeatableReadSession();
        ServerSession rr4 = newRepeatableReadSession();
        try {
            rr3.getTransaction();
            assertNotNull(tdo3.find(rr3, "R10_RR3_KEEP"));
            tdo3.copyOnRemove(ddl3, "R10_RR3_KEEP");
            commitAndAuto(ddl3);
            assertNull(tdo3.find(null, "R10_RR3_KEEP"));
            assertNotNull("RR must not see object removed after its snapshot",
                    tdo3.find(rr3, "R10_RR3_KEEP"));
            rr4.getTransaction();
            assertNull("new RR after commit must not see removed object",
                    tdo3.find(rr4, "R10_RR3_KEEP"));
        } finally {
            closeQuietly(rr3);
            closeQuietly(rr4);
            closeQuietly(ddl3);
        }
    }

    @Test
    public void outOfOrderCommitsUseCommitTimestampOrdering() {
        executeUpdate("DROP TABLE IF EXISTS R10_TDO_TX_T");
        executeUpdate("CREATE TABLE R10_TDO_TX_T(id int primary key)");
        ServerSession s1 = createSession();
        ServerSession s2 = createSession();
        ServerSession rr = newRepeatableReadSession();
        ServerSession rrLate = newRepeatableReadSession();
        try {
            s1.setAutoCommit(false);
            s2.setAutoCommit(false);
            // give both transactions a non-empty undo log so commitTimestamp is generated
            s1.executeUpdateLocal("INSERT INTO R10_TDO_TX_T VALUES(1)");
            s2.executeUpdateLocal("INSERT INTO R10_TDO_TX_T VALUES(2)");
            Transaction tx1 = s1.getTransaction();
            Transaction tx2 = s2.getTransaction();
            long tid1 = tx1.getTransactionId();
            long tid2 = tx2.getTransactionId();
            TransactionalDbObjects tdo = new TransactionalDbObjects();
            tdo.add(newConstant("R10_ORD_BASE"));
            tdo.copyOnAdd(s1, newConstant("R10_ORD_LATE"));
            tdo.copyOnAdd(s2, newConstant("R10_ORD_EARLY"));

            // s2 commits first (allocates commitTimestamp early)
            s2.commit();
            s2.setAutoCommit(true);
            long earlyTs = tx2.getCommitTimestamp();
            assertTrue(earlyTs > 0);

            // RR transaction starts after s2's commit but before s1's commit
            long rrTid = rr.getTransaction().getTransactionId();
            assertTrue(rrTid > earlyTs);

            // s1 commits later (commitTimestamp > rrTid)
            s1.commit();
            s1.setAutoCommit(true);
            long lateTs = tx1.getCommitTimestamp();
            assertTrue(lateTs > rrTid);

            // apply s1 (later timestamp) to TDO before s2 (out-of-order apply)
            assertTrue(tdo.commitWithResult(tid1, tx1));
            assertNull(tdo.find(rr, "R10_ORD_LATE"));
            assertTrue(tdo.commitWithResult(tid2, tx2));
            assertNotNull(tdo.find(null, "R10_ORD_LATE"));
            assertNotNull(tdo.find(null, "R10_ORD_EARLY"));

            // RR must see only the commit whose timestamp <= its begin tid
            assertNotNull("RR should see commit before its begin tid", tdo.find(rr, "R10_ORD_EARLY"));
            assertNull("RR must not see commit after its begin tid", tdo.find(rr, "R10_ORD_LATE"));
            assertNotNull(tdo.getDbObjects(rr).get("R10_ORD_EARLY"));
            assertNull(tdo.getDbObjects(rr).get("R10_ORD_LATE"));

            rrLate.getTransaction();
            assertNotNull(tdo.find(rrLate, "R10_ORD_EARLY"));
            assertNotNull(tdo.find(rrLate, "R10_ORD_LATE"));
        } finally {
            closeQuietly(rr);
            closeQuietly(rrLate);
            closeQuietly(s1);
            closeQuietly(s2);
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS R10_TDO_TX_T");
        }
    }

    @Test
    public void parentAndChildSnapshotsAreMutuallyVisibleAndIsolated() throws Exception {
        TransactionalDbObjects tdo = new TransactionalDbObjects();
        tdo.add(newConstant("R10_PC_BASE"));
        ServerSession parent = session;
        ServerSession unrelated = newManualSession();
        ServerSession child = null;
        try {
            parent.setAutoCommit(false);
            parent.getTransaction();
            child = parent.createNestedSession();
            child.getTransaction();
            Transaction parentTx = parent.getTransaction();
            Transaction childTx = child.getTransaction();
            assertSame("nested session transaction must bind parent transaction", parentTx,
                    childTx.getParentTransaction());
            assertTrue(childTx.getParentTransaction() != null);

            tdo.copyOnAdd(parent, newConstant("R10_PC_PARENT"));
            // child sees parent's uncommitted change even before its own copy
            assertNotNull("child must see parent's uncommitted change",
                    tdo.find(child, "R10_PC_PARENT"));
            tdo.copyOnAdd(child, newConstant("R10_PC_CHILD"));

            assertNotNull(tdo.find(child, "R10_PC_PARENT"));
            assertNotNull(tdo.find(child, "R10_PC_CHILD"));
            assertNotNull(tdo.find(parent, "R10_PC_PARENT"));
            assertNotNull("parent must read child's uncommitted DDL",
                    tdo.find(parent, "R10_PC_CHILD"));
            assertNotNull(tdo.findCurrent(parent, "R10_PC_CHILD"));
            assertNotNull(tdo.getDbObjects(child).get("R10_PC_PARENT"));
            assertNotNull(tdo.getDbObjects(parent).get("R10_PC_CHILD"));

            // unrelated point-in-time transaction must not match by tid ranges
            assertNull(tdo.find(unrelated, "R10_PC_PARENT"));
            assertNull(tdo.find(unrelated, "R10_PC_CHILD"));
            assertNull(tdo.findCurrent(unrelated, "R10_PC_PARENT"));
            assertNull(tdo.findCurrent(unrelated, "R10_PC_CHILD"));
            assertNull(tdo.getDbObjects(unrelated).get("R10_PC_PARENT"));
            assertNull(tdo.getDbObjects(unrelated).get("R10_PC_CHILD"));

            assertEquals("SnapshotState.parentVersion must record parent transaction id",
                    parentTx.getTransactionId(), currentStateParentVersion(tdo));
        } finally {
            if (child != null) {
                closeQuietly(child);
            }
            try {
                if (!parent.isAutoCommit())
                    parent.rollback();
            } catch (Throwable ignore) {
            }
            parent.setAutoCommit(true);
            closeQuietly(unrelated);
        }
    }

    @Test
    public void closedTransactionRollbackLookupDoesNotCreateTransaction() throws Exception {
        TransactionalDbObjects tdo = new TransactionalDbObjects();
        tdo.add(newConstant("R10_CLOSED_BASE"));
        ServerSession s = newManualSession();
        try {
            tdo.copyOnAdd(s, newConstant("R10_CLOSED_A"));
            Transaction closed = s.getTransaction();
            s.rollback();
            // Simulate the DDL rollback lock handler window: ServerSession.transaction
            // still points at the closed transaction while handlers run.
            Field field = ServerSession.class.getDeclaredField("transaction");
            field.setAccessible(true);
            field.set(s, closed);
            try {
                int before = activeTransactionCount(s);
                assertNull(tdo.find(s, "R10_CLOSED_A"));
                assertNull(tdo.findCurrent(s, "R10_CLOSED_A"));
                assertEquals("lookup on a closed transaction must not lazily create a new transaction",
                        before, activeTransactionCount(s));
                assertSame("closed transaction field must not be replaced", closed,
                        field.get(s));
            } finally {
                field.set(s, null);
            }
        } finally {
            s.setAutoCommit(true);
            s.close();
        }
    }

    @Test
    public void gcClearsHistoryAndResetsNeedGcWhilePreservingActiveRepeatableRead() throws Exception {
        TransactionalDbObjects tdo = new TransactionalDbObjects();
        tdo.add(newConstant("R10_GC_BASE"));
        ServerSession s = newManualSession();
        ServerSession rr = newRepeatableReadSession();
        try {
            // no active RR: gc clears history and resets needGc
            tdo.copyOnAdd(s, newConstant("R10_GC_A"));
            commitAndAuto(s);
            assertNotNull(tdo.find(null, "R10_GC_A"));
            assertNotNull(oldOf(tdo));
            assertTrue(needGcOf(tdo));
            tdo.gc(db.getTransactionEngine());
            assertNull("gc without RR transactions must clear history", oldOf(tdo));
            assertFalse("gc must reset needGc flag", needGcOf(tdo));
            tdo.gc(db.getTransactionEngine());
            assertFalse(needGcOf(tdo));

            // active RR keeps its snapshot correct across gc
            s.setAutoCommit(false);
            rr.getTransaction();
            assertNotNull(tdo.find(rr, "R10_GC_A"));
            tdo.copyOnAdd(s, newConstant("R10_GC_LATE"));
            commitAndAuto(s);
            assertNotNull(tdo.find(null, "R10_GC_LATE"));
            tdo.gc(db.getTransactionEngine());
            assertNull("RR must keep old snapshot across gc", tdo.find(rr, "R10_GC_LATE"));
            assertNotNull(tdo.find(rr, "R10_GC_A"));
            assertNotNull(tdo.find(null, "R10_GC_LATE"));

            rr.rollback();
            rr.setAutoCommit(true);
            tdo.gc(db.getTransactionEngine());
            assertNull("gc after RR ends must clear history", oldOf(tdo));
            assertFalse(needGcOf(tdo));
        } finally {
            closeQuietly(rr);
            try {
                if (!s.isAutoCommit())
                    s.rollback();
            } catch (Throwable ignore) {
            }
            s.setAutoCommit(true);
            s.close();
        }
    }
}
