/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.lealone.db.Database;
import com.lealone.db.DbObject;
import com.lealone.db.LealoneDatabase;
import com.lealone.db.TransactionalDbObjects;
import com.lealone.db.schema.Constant;
import com.lealone.db.session.ServerSession;
import com.lealone.db.value.ValueInt;

/**
 * Round-11 TDO regressions: ThreadLocal compatibility context removal,
 * RC-child-under-RR-parent visibility, sibling isolation, reference-checked
 * deferred invalidation, empty-transaction RR boundary, conservative gc and
 * full Map delegation of the database registry facade.
 */
public class TenthRoundTdoRound11Test extends DbObjectTestBase {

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

    @Test
    public void noThreadLocalContextAndSameThreadCrossSessionIsolation() {
        for (String field : new String[] { "lastReadTransaction", "lastSessionTransaction",
                "deferredInvalidations" }) {
            try {
                TransactionalDbObjects.class.getDeclaredField(field);
                fail("ThreadLocal/legacy compatibility field must be removed: " + field);
            } catch (NoSuchFieldException expected) {
            }
        }
        TransactionalDbObjects tdo = new TransactionalDbObjects();
        tdo.add(newConstant("R11_TDO_BASE"));
        ServerSession s1 = newManualSession();
        ServerSession s2 = newManualSession();
        try {
            tdo.copyOnAdd(s1, newConstant("R11_TDO_UNCOMMITTED"));
            // Own uncommitted change is visible through explicit session-aware calls.
            assertNotNull(tdo.find(s1, "R11_TDO_UNCOMMITTED"));
            assertNotNull(tdo.getDbObjects(s1).get("R11_TDO_UNCOMMITTED"));
            assertNotNull(tdo.findCurrent(s1, "R11_TDO_UNCOMMITTED"));
            // Same thread, no session: committed-only; must not reuse s1 as thread context.
            assertNull(tdo.findCurrent("R11_TDO_UNCOMMITTED"));
            assertNull(tdo.getDbObjects().get("R11_TDO_UNCOMMITTED"));
            assertNotNull(tdo.getDbObjects().get("R11_TDO_BASE"));
            // Session-aware read for s1 must not leak into s2 on the same thread.
            assertNull(tdo.find(s2, "R11_TDO_UNCOMMITTED"));
            assertNull(tdo.findCurrent(s2, "R11_TDO_UNCOMMITTED"));
            assertNull(tdo.getDbObjects(s2).get("R11_TDO_UNCOMMITTED"));
        } finally {
            closeQuietly(s1);
            closeQuietly(s2);
        }
    }

    @Test
    public void rcChildOfRrParentMapMatchesFind() {
        TransactionalDbObjects tdo = new TransactionalDbObjects();
        tdo.add(newConstant("R11_CR_BASE"));
        ServerSession committer = newManualSession();
        ServerSession parent = newRepeatableReadSession();
        ServerSession child = null;
        try {
            tdo.copyOnAdd(committer, newConstant("R11_CR_LATE"));
            parent.getTransaction();
            // Materialize parent's RR snapshot before the concurrent commit.
            assertNull(tdo.find(parent, "R11_CR_LATE"));
            committer.commit();
            committer.setAutoCommit(true);
            assertNotNull("late commit is visible in committed snapshot",
                    tdo.find(null, "R11_CR_LATE"));

            child = parent.createNestedSession();
            child.getTransaction();
            // Child is RC but its base must still be the parent RR snapshot.
            assertNull("RC child of RR parent must not see late commit via find",
                    tdo.find(child, "R11_CR_LATE"));
            assertNull("RC child of RR parent must not see late commit via map",
                    tdo.getDbObjects(child).get("R11_CR_LATE"));

            tdo.copyOnAdd(parent, newConstant("R11_CR_PARENT"));
            tdo.copyOnAdd(child, newConstant("R11_CR_CHILD"));
            assertNull(tdo.find(child, "R11_CR_LATE"));
            assertNull("getDbObjects(child) after copy must match find",
                    tdo.getDbObjects(child).get("R11_CR_LATE"));
            assertNotNull(tdo.find(child, "R11_CR_PARENT"));
            assertNotNull(tdo.getDbObjects(child).get("R11_CR_PARENT"));
            assertNotNull(tdo.find(child, "R11_CR_CHILD"));
            assertNotNull(tdo.getDbObjects(child).get("R11_CR_CHILD"));
        } finally {
            closeQuietly(child);
            closeQuietly(parent);
            closeQuietly(committer);
        }
    }

    @Test
    public void siblingChildrenDoNotSeeEachOtherButParentSeesDirectChildren() {
        TransactionalDbObjects tdo = new TransactionalDbObjects();
        tdo.add(newConstant("R11_SIB_BASE"));
        ServerSession parent = newManualSession();
        ServerSession child1 = null;
        ServerSession child2 = null;
        try {
            parent.getTransaction();
            child1 = parent.createNestedSession();
            child2 = parent.createNestedSession();
            child1.getTransaction();
            child2.getTransaction();

            tdo.copyOnAdd(child1, newConstant("R11_SIB_C1"));
            // child2 has no own SnapshotState yet; must not see sibling via parent state.
            assertNull(tdo.find(child2, "R11_SIB_C1"));
            assertNull(tdo.getDbObjects(child2).get("R11_SIB_C1"));

            tdo.copyOnAdd(child2, newConstant("R11_SIB_C2"));
            assertNull(tdo.find(child2, "R11_SIB_C1"));
            assertNull(tdo.getDbObjects(child2).get("R11_SIB_C1"));
            assertNotNull(tdo.find(child2, "R11_SIB_C2"));
            assertNotNull(tdo.getDbObjects(child2).get("R11_SIB_C2"));

            assertNull(tdo.find(child1, "R11_SIB_C2"));
            assertNull(tdo.getDbObjects(child1).get("R11_SIB_C2"));

            // Parent may read both direct children (sharding parent SQL preparation).
            assertNotNull(tdo.find(parent, "R11_SIB_C1"));
            assertNotNull(tdo.find(parent, "R11_SIB_C2"));
            assertNotNull(tdo.getDbObjects(parent).get("R11_SIB_C1"));
            assertNotNull(tdo.getDbObjects(parent).get("R11_SIB_C2"));
        } finally {
            closeQuietly(child1);
            closeQuietly(child2);
            closeQuietly(parent);
        }
    }

    @Test
    public void deferredInvalidationWaitsForRrSnapshotThenRuns() {
        TransactionalDbObjects tdo = new TransactionalDbObjects();
        DbObject obj = newConstant("R11_DEFER_DROP");
        tdo.add(newConstant("R11_DEFER_BASE"));
        tdo.add(obj);
        ServerSession rr = newRepeatableReadSession();
        ServerSession dropper = newManualSession();
        AtomicInteger invalidated = new AtomicInteger();
        try {
            rr.getTransaction();
            assertSame("RR snapshot references the shared object",
                    obj, tdo.find(rr, "R11_DEFER_DROP"));

            dropper.getTransaction();
            tdo.copyOnRemove(dropper, "R11_DEFER_DROP");
            assertTrue(tdo.commitWithResult(dropper.getTransaction().getTransactionId(),
                    dropper.getTransaction()));
            tdo.scheduleInvalidation(dropper.getTransaction(), obj, invalidated::incrementAndGet);
            assertEquals("active RR snapshot must defer invalidation", 0, invalidated.get());
            assertNotNull("RR still sees the object", tdo.find(rr, "R11_DEFER_DROP"));

            rr.rollback();
            rr.setAutoCommit(true);
            // Any TDO access reconciles finished RR snapshots and flushes pending invalidations.
            assertNull(tdo.find(null, "R11_DEFER_DROP"));
            assertEquals("invalidation runs after last RR snapshot ends", 1, invalidated.get());
        } finally {
            closeQuietly(rr);
            closeQuietly(dropper);
        }
    }

    @Test
    public void emptyTransactionReconcileUsesCommitOrderBoundary() {
        TransactionalDbObjects tdo = new TransactionalDbObjects();
        tdo.add(newConstant("R11_EMPTY_BASE"));
        ServerSession committer = newManualSession();
        ServerSession rrBefore = newRepeatableReadSession();
        ServerSession rrAfter = newRepeatableReadSession();
        try {
            rrBefore.getTransaction();
            tdo.copyOnAdd(committer, newConstant("R11_EMPTY_LATE"));
            committer.commit();
            committer.setAutoCommit(true);

            // Reconcile commits the empty transaction only at this first access. The
            // RR transaction already started before it must not see the commit.
            assertNull("RR started before a lazily reconciled empty commit must not see it",
                    tdo.find(rrBefore, "R11_EMPTY_LATE"));
            // Commit was already reconciled/ordered, so a later RR transaction sees it.
            rrAfter.getTransaction();
            assertNotNull("RR started after the commit must see it",
                    tdo.find(rrAfter, "R11_EMPTY_LATE"));
        } finally {
            closeQuietly(rrBefore);
            closeQuietly(rrAfter);
            closeQuietly(committer);
        }
    }

    @Test
    public void gcIsConservativeWhenEngineUnknownAndResetsNeedGc() throws Exception {
        TransactionalDbObjects tdo = new TransactionalDbObjects();
        tdo.add(newConstant("R11_GC_BASE"));
        ServerSession s = newManualSession();
        try {
            tdo.copyOnAdd(s, newConstant("R11_GC_A"));
            s.commit();
            s.setAutoCommit(true);
            assertNotNull(tdo.find(null, "R11_GC_A"));
            assertNotNull(oldOf(tdo));
            assertTrue(needGcOf(tdo));

            // Unknown engine: must keep history conservatively and still reset needGc.
            tdo.gc(null);
            assertNotNull("gc must not clear history when RR presence is unknown", oldOf(tdo));
            assertFalse(needGcOf(tdo));

            // Known engine without active RR: history can be cleared, needGc stays false.
            tdo.gc(db.getTransactionEngine());
            assertNull(oldOf(tdo));
            assertFalse(needGcOf(tdo));
        } finally {
            closeQuietly(s);
        }
    }

    @Test
    public void noArgCommitOnlyTargetsCurrentSnapshotAndLeavesOthersActive() {
        TransactionalDbObjects tdo = new TransactionalDbObjects();
        tdo.add(newConstant("R11_NOARG_BASE"));
        ServerSession s1 = newManualSession();
        ServerSession s2 = newManualSession();
        try {
            tdo.copyOnAdd(s1, newConstant("R11_NOARG_A"));
            tdo.copyOnAdd(s2, newConstant("R11_NOARG_B"));
            // Current snapshot is s2; no-arg commitWithResult commits only current.
            assertTrue(tdo.commitWithResult());
            assertNull("other active snapshot must stay uncommitted", tdo.find(null, "R11_NOARG_A"));
            assertNotNull(tdo.find(null, "R11_NOARG_B"));
            assertNotNull("s1 snapshot must remain active and visible", tdo.find(s1, "R11_NOARG_A"));
            s1.rollback();
            s1.setAutoCommit(true);
            assertNull(tdo.find(null, "R11_NOARG_A"));
            assertNotNull(tdo.find(null, "R11_NOARG_B"));
        } finally {
            closeQuietly(s1);
            closeQuietly(s2);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void dbObjectRegistryMapDelegatesFullMapContract() throws Exception {
        Method m = LealoneDatabase.class.getDeclaredMethod("getDatabasesMap");
        m.setAccessible(true);
        Map<String, Database> registry = (Map<String, Database>) m
                .invoke(LealoneDatabase.getInstance());
        assertNotNull(registry);
        assertEquals(registry.size(), registry.keySet().size());
        assertEquals(registry.size(), registry.entrySet().size());
        assertEquals(registry.size(), registry.values().size());
        AtomicInteger visited = new AtomicInteger();
        registry.forEach((k, v) -> {
            assertNotNull(k);
            assertNotNull(v);
            assertNotNull(registry.get(k));
            assertTrue(registry.containsKey(k));
            assertSame(v, registry.getOrDefault(k, null));
            visited.incrementAndGet();
        });
        assertEquals(registry.size(), visited.get());
        Database missing = null;
        assertSame(missing, registry.getOrDefault("R11_TDO_NO_SUCH_DB", missing));
        assertFalse(registry.containsKey("R11_TDO_NO_SUCH_DB"));
        HashMap<String, Database> copy = new HashMap<>(registry);
        assertEquals(copy, registry);
        assertEquals(copy.hashCode(), registry.hashCode());
        assertFalse(registry.toString().isEmpty());
        if (!registry.isEmpty()) {
            Database any = registry.values().iterator().next();
            assertTrue(registry.containsValue(any));
        }
    }
}
