/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.db;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import com.lealone.common.util.CaseInsensitiveMap;
import com.lealone.db.session.ServerSession;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueNull;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionEngine;

//只存放同一种DbObject的多个实例，支持多版本
//需要配合DbObjectLock使用，只允许一个事务修改
public class TransactionalDbObjects {

    private static final Object REMOVED = new Object();
    private static final Object NOT_FOUND = new Object();
    // 所有TDO实例共享的全局变更序号：命令开始时记录边界，失败回滚/新增清理
    // 时只撤销该命令之后发生的对象map变更。
    private static final AtomicLong CHANGE_SEQUENCE = new AtomicLong();

    public static long getChangeSequence() {
        return CHANGE_SEQUENCE.get();
    }

    private static final class ChangeUndo {
        final long sequence;
        final String name1;
        final String name2;
        final boolean hadObject1;
        final Object oldObject1;
        final boolean hadChange1;
        final Object oldChange1;
        final boolean hadObject2;
        final Object oldObject2;
        final boolean hadChange2;
        final Object oldChange2;
        final DbObject pendingAdded;

        ChangeUndo(long sequence, String name1, String name2, boolean hadObject1,
                Object oldObject1, boolean hadChange1, Object oldChange1, boolean hadObject2,
                Object oldObject2, boolean hadChange2, Object oldChange2,
                DbObject pendingAdded) {
            this.sequence = sequence;
            this.name1 = name1;
            this.name2 = name2;
            this.hadObject1 = hadObject1;
            this.oldObject1 = oldObject1;
            this.hadChange1 = hadChange1;
            this.oldChange1 = oldChange1;
            this.hadObject2 = hadObject2;
            this.oldObject2 = oldObject2;
            this.hadChange2 = hadChange2;
            this.oldChange2 = oldChange2;
            this.pendingAdded = pendingAdded;
        }
    }

    // 保护本实例以及所有已保存快照/历史节点的全部可变状态。
    // 所有外部回调(commit/rollback action、DbObject.invalidate)都在释放锁之后执行。
    private final Object mutex = new Object();

    // 当前视图。没有活动快照时dbObjects与committedDbObjects指向同一份最新已提交map；
    // 有活动快照时dbObjects指向当前快照自己的对象map，不会与其它事务共享可写map。
    private HashMap<String, DbObject> dbObjects;
    private HashMap<String, DbObject> committedDbObjects;
    // 已提交历史快照链，用于可重复读/序列化读与gc。
    // old节点保存提交前的map(dbObjects/committedDbObjects)、该次提交的changes、
    // 提交事务的begin tid(version，兼容白盒断言)、提交时间戳(commitTimestamp)以及
    // 提交序号(commitSeq)。可见性按commitTimestamp判断，不按begin tid。
    private TransactionalDbObjects old;
    private long version;
    private long parentVersion;
    // 当前committedDbObjects对应的版本标记(最近一次提交的时间戳，没有时用事务id)
    private long committedVersion;
    private Transaction owner;
    private boolean needGc;

    // 历史节点专用字段
    private HashMap<String, Object> commitChanges;
    private long commitTimestamp;
    private long commitSeq;
    private long commitSequence;
    // commitTimestamp==0时(引擎无法分配单调提交时间)记录提交时刻仍活跃的
    // 最大RR事务id：只有begin tid大于它的后续RR事务才可见这次提交。
    private long rrBoundaryTid;

    // 提交删除/回滚新增的对象集中到下次get/find/gc时检查是否仍被任何活跃/
    // 已提交/RR快照/历史节点引用，不再被引用才执行invalidate/清id等副作用。
    private ArrayList<PendingInvalidation> pendingInvalidations;
    private boolean settling;

    private static final class PendingInvalidation {
        final DbObject dbObject;
        final Runnable action;
        // 用于在flush时判断是否仍有活跃RR事务可能需要从历史链重建对象
        final TransactionEngine engine;

        PendingInvalidation(DbObject dbObject, Runnable action, TransactionEngine engine) {
            this.dbObject = dbObject;
            this.action = action;
            this.engine = engine;
        }
    }

    private static final int RESULT_NONE = 0;
    private static final int RESULT_COMMITTED = 1;
    private static final int RESULT_ROLLED_BACK = -1;

    // 一个事务(version/owner)对应一份独立对象map快照及自己的待提交/待回滚状态。
    private static final class SnapshotState {
        final long version;
        long parentVersion;
        Transaction owner;
        // 该快照创建时从已提交状态(或父/RR快照)复制出来的物化视图(包含本事务的修改)
        final HashMap<String, DbObject> objects;
        // 本事务相对其base做过的修改: name -> DbObject 或 REMOVED
        final HashMap<String, Object> changes;
        ArrayList<DbObject> pendingAddedObjects;
        ArrayList<Runnable> commitActions;
        ArrayList<Runnable> rollbackActions;
        ArrayList<ChangeUndo> undos;
        int completedResult = RESULT_NONE;

        SnapshotState(long version, long parentVersion, Transaction owner,
                HashMap<String, DbObject> base) {
            this.version = version;
            this.parentVersion = parentVersion;
            this.owner = owner;
            this.objects = base == null ? new CaseInsensitiveMap<>()
                    : new CaseInsensitiveMap<>(base);
            this.changes = new CaseInsensitiveMap<>();
        }
    }

    // 只读/序列化事务在其事务开始时间点(commitTimestamp <= begin tid)的已提交快照。
    private static final class RrSnapshot {
        final long version;
        final Transaction owner;
        final HashMap<String, DbObject> objects;

        RrSnapshot(long version, Transaction owner, HashMap<String, DbObject> objects) {
            this.version = version;
            this.owner = owner;
            this.objects = objects;
        }
    }

    // 锁外执行的外部动作(提交/回滚handler、延迟失效)，保持settle顺序。
    private static final class Actions {
        private ArrayList<Runnable> list;

        void add(Runnable action) {
            if (action == null) {
                return;
            }
            if (list == null) {
                list = new ArrayList<>(2);
            }
            list.add(action);
        }

        void addAll(ArrayList<Runnable> actions) {
            if (actions == null || actions.isEmpty()) {
                return;
            }
            if (list == null) {
                list = new ArrayList<>(actions.size());
            }
            list.addAll(actions);
        }

        void run() {
            ArrayList<Runnable> actions = list;
            list = null;
            if (actions == null || actions.isEmpty()) {
                return;
            }
            RuntimeException first = null;
            for (Runnable action : actions) {
                try {
                    action.run();
                } catch (RuntimeException e) {
                    if (first == null) {
                        first = e;
                    } else {
                        first.addSuppressed(e);
                    }
                }
            }
            if (first != null) {
                throw first;
            }
        }
    }

    // 被切换出去但仍在活跃或尚未结算的快照
    private HashMap<Long, SnapshotState> snapshotStates;
    // 当前加载到视图中的快照，null表示处于已提交视图
    private SnapshotState current;
    // RR只读事务的已物化快照
    private HashMap<Long, RrSnapshot> rrSnapshots;

    // 非事务序列操作会提前释放本次新增的schema/row锁，锁的handler会同步调用
    // commit()。此时事务仍活跃，共享对象快照里可能还包含同一事务未提交的DDL
    // (ALTER SEQUENCE、CREATE TABLE自动生成的隐藏序列等)，不能把整份快照提升为
    // 已提交版本。用线程局部标记区分这种提前释放，避免影响正常的DDL提交handler。
    private static final ThreadLocal<Integer> SEQUENCE_LOCK_RELEASE_DEPTH = new ThreadLocal<>();

    public static void enterSequenceLockRelease() {
        Integer depth = SEQUENCE_LOCK_RELEASE_DEPTH.get();
        SEQUENCE_LOCK_RELEASE_DEPTH.set(depth == null ? 1 : depth + 1);
    }

    public static void exitSequenceLockRelease() {
        Integer depth = SEQUENCE_LOCK_RELEASE_DEPTH.get();
        if (depth == null || depth <= 1)
            SEQUENCE_LOCK_RELEASE_DEPTH.remove();
        else
            SEQUENCE_LOCK_RELEASE_DEPTH.set(depth - 1);
    }

    private static boolean inSequenceLockRelease() {
        Integer depth = SEQUENCE_LOCK_RELEASE_DEPTH.get();
        return depth != null && depth > 0;
    }

    public TransactionalDbObjects() {
        this.committedDbObjects = new CaseInsensitiveMap<>();
        this.dbObjects = this.committedDbObjects;
    }

    // 历史节点只需要保存几个字段，不需要创建额外的空map和ThreadLocal。
    private TransactionalDbObjects(boolean history) {
        this.committedDbObjects = null;
        this.dbObjects = null;
    }

    private void syncViewLocked() {
        if (current == null) {
            version = 0;
            parentVersion = 0;
            owner = null;
            dbObjects = committedDbObjects;
        } else {
            version = current.version;
            parentVersion = current.parentVersion;
            owner = current.owner;
            dbObjects = current.objects;
        }
    }

    private static boolean isRepeatableRead(Transaction transaction) {
        if (transaction == null) {
            return false;
        }
        try {
            int level = transaction.getIsolationLevel();
            return level == Transaction.IL_REPEATABLE_READ
                    || level == Transaction.IL_SERIALIZABLE;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean isReadUncommitted(Transaction transaction) {
        if (transaction == null) {
            return false;
        }
        try {
            return transaction.getIsolationLevel() == Transaction.IL_READ_UNCOMMITTED;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean isTransactionFinished(Transaction transaction) {
        if (transaction == null) {
            return true;
        }
        try {
            return transaction.isClosed();
        } catch (RuntimeException e) {
            return true;
        }
    }

    private static long safeGetCommitTimestamp(Transaction transaction) {
        if (transaction == null) {
            return 0;
        }
        try {
            long ts = transaction.getCommitTimestamp();
            return ts > 0 ? ts : 0;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    // 空事务(例如CREATE GLOBAL TEMPORARY TABLE或直接驱动TDO的测试事务)没有undo log，
    // AOTransaction不会生成commitTimestamp。所有提交路径(同步锁handler和reconcile)
    // 都在提交发生的时刻从同一全局事务id序列分配一个单调递增时间戳，保证与RR
    // 事务begin tid以及其它commitTimestamp可比较。
    private static long allocateCommitTimestamp(Transaction owner) {
        TransactionEngine te = getTransactionEngine(owner);
        if (te == null) {
            return 0;
        }
        try {
            long id = te.nextTransactionId();
            return id > 0 ? id : 0;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static TransactionEngine getTransactionEngine(Transaction owner) {
        if (owner == null) {
            return null;
        }
        try {
            Object session = owner.getSession();
            if (!(session instanceof ServerSession)) {
                return null;
            }
            Database db = ((ServerSession) session).getDatabase();
            return db == null ? null : db.getTransactionEngine();
        } catch (RuntimeException e) {
            return null;
        }
    }

    // commitTimestamp==0时的保守RR边界：记录提交瞬间仍活跃的最大RR事务id，
    // 只有begin tid大于它的后续RR事务才允许看到这次提交。无法判断时返回
    // Long.MAX_VALUE，任何RR事务都不会看到该提交(宁可少看也不看到后提交)。
    private static long computeRrBoundaryTidAtCommit(Transaction owner) {
        TransactionEngine te = getTransactionEngine(owner);
        if (te == null) {
            return Long.MAX_VALUE;
        }
        try {
            List<? extends Transaction> transactions = te.currentTransactions();
            if (transactions == null) {
                return Long.MAX_VALUE;
            }
            long maxRrTid = 0;
            for (Transaction t : transactions) {
                if (t != null && !isTransactionFinished(t) && isRepeatableRead(t)) {
                    long tid = t.getTransactionId();
                    if (tid > maxRrTid) {
                        maxRrTid = tid;
                    }
                }
            }
            return maxRrTid;
        } catch (RuntimeException e) {
            return Long.MAX_VALUE;
        }
    }

    // 读取session当前是否存在且活跃的事务，绝不因已结束的事务懒创建新事务。
    // 说明: ServerSession.getTransaction()在transaction字段指向已关闭事务时会
    // 丢弃旧事务并暗中begin一个新事务；DDL回滚的锁handler执行期间session字段
    // 仍指向刚关闭的事务，直接调用getTransaction()会把新事务留在引擎里并且随后
    // 被endTransaction()丢掉(永久泄漏)。这里先用不改状态的getTransactionId()窥探，
    // 再通过已知快照owner/事务引擎活跃事务表确认旧事务已结束，此时返回null按
    // committed视图处理。字段本来就是null时保持原有懒创建语义(正常执行路径)。
    private Transaction resolveSessionTransactionLocked(ServerSession session) {
        if (session == null) {
            return null;
        }
        long tid = 0;
        boolean hadTransaction = false;
        try {
            Value v = session.getTransactionId();
            if (v != null && v != ValueNull.INSTANCE) {
                String s = v.getString();
                if (s != null) {
                    try {
                        tid = Long.parseLong(s);
                        hadTransaction = tid > 0;
                    } catch (NumberFormatException e) {
                        // ignore
                    }
                }
            }
        } catch (RuntimeException e) {
            // ignore
        }
        if (hadTransaction) {
            SnapshotState known = findStateByTidLocked(tid);
            if (known != null && known.owner != null) {
                Transaction knownOwner = known.owner;
                if (!isTransactionFinished(knownOwner)
                        && knownOwner.getTransactionId() == tid) {
                    return knownOwner;
                }
                // known owner已结束，不要调用session.getTransaction()
                return null;
            }
            if (!isTransactionIdActiveLocked(session, tid)) {
                return null;
            }
        }
        try {
            Transaction t = session.getTransaction();
            if (t == null || isTransactionFinished(t)) {
                return null;
            }
            if (hadTransaction && t.getTransactionId() != tid) {
                // 理论上不会走到这里(只有已结束事务才会被getTransaction替换，
                // 而上面已拦截)；保守返回null，避免把意外创建的事务当作当前事务。
                return null;
            }
            return t;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private boolean isTransactionIdActiveLocked(ServerSession session, long tid) {
        try {
            Database db = session.getDatabase();
            TransactionEngine te = db == null ? null : db.getTransactionEngine();
            if (te != null) {
                List<? extends Transaction> transactions = te.currentTransactions();
                if (transactions != null) {
                    for (Transaction t : transactions) {
                        if (t != null && t.getTransactionId() == tid) {
                            return !isTransactionFinished(t);
                        }
                    }
                    return false;
                }
            }
        } catch (RuntimeException e) {
            // 无法判断时保持原有行为
        }
        return true;
    }

    // 所有无session调用返回committed快照的独立拷贝，绝不暴露current可变map。
    public HashMap<String, DbObject> getDbObjects() {
        Actions actions = new Actions();
        HashMap<String, DbObject> result;
        synchronized (mutex) {
            reconcileLocked(actions);
            flushPendingInvalidationsLocked(actions);
            result = new CaseInsensitiveMap<>(committedDbObjects);
        }
        actions.run();
        return result;
    }

    /**
     * Return a copy of the object map visible to the given session/transaction.
     * The returned map never shares storage with any internal snapshot map.
     */
    public HashMap<String, DbObject> getDbObjects(ServerSession session) {
        Actions actions = new Actions();
        HashMap<String, DbObject> result;
        synchronized (mutex) {
            reconcileLocked(actions);
            flushPendingInvalidationsLocked(actions);
            Transaction transaction = resolveSessionTransactionLocked(session);
            if (transaction != null) {
                result = buildVisibleMapLocked(transaction);
            } else {
                result = new CaseInsensitiveMap<>(committedDbObjects);
            }
        }
        actions.run();
        return result;
    }

    /**
     * DDL view: latest committed map plus only this transaction's (and its
     * parent chain's) uncommitted changes. RR/SERIALIZABLE snapshot reads are
     * deliberately not used here so schema/database-wide destructive DDL sees
     * every object committed before it acquires the DDL locks, including
     * objects committed after an RR snapshot was materialized.
     */
    public HashMap<String, DbObject> getDbObjectsForDdl(ServerSession session) {
        Actions actions = new Actions();
        HashMap<String, DbObject> result;
        synchronized (mutex) {
            reconcileLocked(actions);
            flushPendingInvalidationsLocked(actions);
            Transaction transaction = resolveSessionTransactionLocked(session);
            result = buildLatestPlusOwnMapLocked(transaction);
        }
        actions.run();
        return result;
    }

    public DbObject findForDdl(ServerSession session, String dbObjectName) {
        Actions actions = new Actions();
        DbObject result;
        synchronized (mutex) {
            reconcileLocked(actions);
            flushPendingInvalidationsLocked(actions);
            Transaction transaction = resolveSessionTransactionLocked(session);
            result = findLatestPlusOwnLocked(transaction, dbObjectName);
        }
        actions.run();
        return result;
    }

    public boolean containsKeyForDdl(ServerSession session, String dbObjectName) {
        return findForDdl(session, dbObjectName) != null;
    }

    /**
     * Schedule an invalidation (for example clearing an object id and calling
     * invalidate()) that must only run when no committed/active/RR/history
     * view references the object anymore. Used for committed DROP handlers.
     */
    public void scheduleInvalidation(Transaction owner, DbObject dbObject, Runnable action) {
        Actions actions = new Actions();
        synchronized (mutex) {
            reconcileLocked(actions);
            flushPendingInvalidationsLocked(actions);
            queuePendingInvalidationLocked(dbObject, action, getTransactionEngine(owner));
            flushPendingInvalidationsLocked(actions);
        }
        actions.run();
    }

    /**
     * Schedule an invalidation using an explicit transaction engine reference.
     * Used for objects detached from a dropped schema, where no owning
     * transaction remains but RR/history reachability must still be checked.
     */
    public void scheduleInvalidation(TransactionEngine engine, DbObject dbObject, Runnable action) {
        Actions actions = new Actions();
        synchronized (mutex) {
            reconcileLocked(actions);
            flushPendingInvalidationsLocked(actions);
            queuePendingInvalidationLocked(dbObject, action, engine);
            flushPendingInvalidationsLocked(actions);
        }
        actions.run();
    }

    private void flushPendingInvalidationsLocked(Actions actions) {
        ArrayList<PendingInvalidation> list = pendingInvalidations;
        if (list == null) {
            return;
        }
        pendingInvalidations = null;
        for (PendingInvalidation pending : list) {
            if (pending == null) {
                continue;
            }
            if (pending.dbObject != null && isReferencedLocked(pending)) {
                if (pendingInvalidations == null) {
                    pendingInvalidations = new ArrayList<>(2);
                }
                pendingInvalidations.add(pending);
            } else if (pending.action != null) {
                actions.add(pending.action);
            }
        }
    }

    private boolean isReferencedLocked(PendingInvalidation pending) {
        DbObject obj = pending.dbObject;
        if (obj == null) {
            return false;
        }
        if (isInLiveViewsLocked(obj)) {
            return true;
        }
        // 历史节点只在仍有活跃RR事务(可能尚未物化快照)或无法判断时算引用。
        // 没有活跃RR时，后续新RR事务的begin tid必然大于这次删除提交，不会再
        // 看到该对象，历史节点里的引用不需要阻止invalidate/清id。
        return needsHistoryForRrLocked(pending.engine) && isInHistoryLocked(obj);
    }

    private boolean isInLiveViewsLocked(DbObject obj) {
        if (containsIdentityMap(committedDbObjects, obj)) {
            return true;
        }
        if (current != null && (containsIdentityMap(current.objects, obj)
                || containsIdentityInChanges(current.changes, obj))) {
            return true;
        }
        if (snapshotStates != null && !snapshotStates.isEmpty()) {
            for (SnapshotState state : snapshotStates.values()) {
                if (containsIdentityMap(state.objects, obj)
                        || containsIdentityInChanges(state.changes, obj)) {
                    return true;
                }
            }
        }
        if (rrSnapshots != null && !rrSnapshots.isEmpty()) {
            for (RrSnapshot snapshot : rrSnapshots.values()) {
                if (snapshot != null && containsIdentityMap(snapshot.objects, obj)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isInHistoryLocked(DbObject obj) {
        for (TransactionalDbObjects node = old; node != null; node = node.old) {
            if (containsIdentityMap(node.dbObjects, obj)
                    || containsIdentityInChanges(node.commitChanges, obj)) {
                return true;
            }
        }
        return false;
    }

    private boolean needsHistoryForRrLocked(TransactionEngine engine) {
        if (rrSnapshots != null && !rrSnapshots.isEmpty()) {
            for (RrSnapshot snapshot : rrSnapshots.values()) {
                if (snapshot != null && snapshot.owner != null
                        && !isTransactionFinished(snapshot.owner)) {
                    return true;
                }
            }
        }
        if (engine == null) {
            return true;
        }
        try {
            return engine.containsRepeatableReadTransactions();
        } catch (RuntimeException e) {
            // 无法判断时保守保留
            return true;
        }
    }

    private void queuePendingInvalidationLocked(DbObject obj, Runnable action,
            TransactionEngine engine) {
        if (pendingInvalidations == null) {
            pendingInvalidations = new ArrayList<>(2);
        }
        pendingInvalidations.add(new PendingInvalidation(obj, action, engine));
    }

    public boolean containsKey(ServerSession session, String dbObjectName) {
        return find(session, dbObjectName) != null;
    }

    public DbObject find(ServerSession session, String dbObjectName) {
        Actions actions = new Actions();
        DbObject result;
        synchronized (mutex) {
            reconcileLocked(actions);
            flushPendingInvalidationsLocked(actions);
            Transaction transaction = resolveSessionTransactionLocked(session);
            if (transaction == null) {
                // committed snapshot: never expose another transaction's uncommitted DDL
                result = committedDbObjects.get(dbObjectName);
            } else {
                result = findLocked(transaction, dbObjectName);
            }
        }
        actions.run();
        return result;
    }

    private DbObject findLocked(Transaction transaction, String name) {
        SnapshotState own = findStateLocked(transaction);
        Transaction parent = transaction.getParentTransaction();
        SnapshotState parentState = parent == null ? null : findStateLocked(parent);
        if (own != null) {
            Object local = own.changes.get(name);
            if (local != null) {
                return local == REMOVED ? null : (DbObject) local;
            }
            // 子事务可见父事务未提交的修改
            if (own.parentVersion > 0) {
                Object ancestorChange = lookupAncestorChangesLocked(own.parentVersion, name,
                        own.version, 0);
                if (ancestorChange != NOT_FOUND) {
                    return ancestorChange == REMOVED ? null : (DbObject) ancestorChange;
                }
            }
            // 只有父事务读取自己的子事务(sharding准备SQL等)才跨child；子事务
            // 读取父state时不会看到父事务的其它子事务(兄弟)。
            Object childChange = lookupChildrenChangesLocked(own.version, name, null);
            if (childChange != NOT_FOUND) {
                return childChange == REMOVED ? null : (DbObject) childChange;
            }
            if (isReadUncommitted(transaction)) {
                return lookupReadUncommittedLocked(name);
            }
            if (isRepeatableRead(transaction)) {
                return own.objects.get(name);
            }
            if (parent != null && isRepeatableRead(parent)) {
                if (parentState != null) {
                    return parentState.objects.get(name);
                }
                return getOrCreateRrSnapshotLocked(parent).objects.get(name);
            }
            return committedDbObjects.get(name);
        }
        // 没有自己的state：只能看到父/祖先的修改，不能看到父的其它子事务
        if (parentState != null) {
            Object ancestorLocal = parentState.changes.get(name);
            if (ancestorLocal != null) {
                return ancestorLocal == REMOVED ? null : (DbObject) ancestorLocal;
            }
            if (parentState.parentVersion > 0) {
                Object ancestorChange = lookupAncestorChangesLocked(parentState.parentVersion, name,
                        parentState.version, 0);
                if (ancestorChange != NOT_FOUND) {
                    return ancestorChange == REMOVED ? null : (DbObject) ancestorChange;
                }
            }
        }
        Object childChange = lookupChildrenChangesLocked(transaction.getTransactionId(), name,
                null);
        if (childChange != NOT_FOUND) {
            return childChange == REMOVED ? null : (DbObject) childChange;
        }
        if (isReadUncommitted(transaction)) {
            return lookupReadUncommittedLocked(name);
        }
        if (parent != null && isRepeatableRead(parent)) {
            if (parentState != null) {
                return parentState.objects.get(name);
            }
            return getOrCreateRrSnapshotLocked(parent).objects.get(name);
        }
        if (isRepeatableRead(transaction)) {
            return getOrCreateRrSnapshotLocked(transaction).objects.get(name);
        }
        return committedDbObjects.get(name);
    }

    private Object lookupAncestorChangesLocked(long parentTid, String name, long excludeVersion,
            int depth) {
        if (parentTid <= 0 || depth > 16) {
            return NOT_FOUND;
        }
        SnapshotState p = findStateByTidLocked(parentTid);
        if (p == null || p.version == excludeVersion) {
            return NOT_FOUND;
        }
        Object change = p.changes.get(name);
        if (change != null) {
            return change;
        }
        if (p.parentVersion > 0) {
            return lookupAncestorChangesLocked(p.parentVersion, name, excludeVersion, depth + 1);
        }
        return NOT_FOUND;
    }

    // 查找直接子快照对name的修改；多个子快照时取version最大的(最新创建)那个。
    private Object lookupChildrenChangesLocked(long parentTid, String name, Long excludeVersion) {
        if (parentTid <= 0) {
            return NOT_FOUND;
        }
        SnapshotState best = null;
        Object bestChange = null;
        if (current != null && current.parentVersion == parentTid
                && (excludeVersion == null || current.version != excludeVersion.longValue())) {
            Object change = current.changes.get(name);
            if (change != null) {
                best = current;
                bestChange = change;
            }
        }
        if (snapshotStates != null && !snapshotStates.isEmpty()) {
            for (SnapshotState state : snapshotStates.values()) {
                if (state.parentVersion != parentTid
                        || (excludeVersion != null && state.version == excludeVersion.longValue())) {
                    continue;
                }
                Object change = state.changes.get(name);
                if (change != null && (best == null || state.version > best.version)) {
                    best = state;
                    bestChange = change;
                }
            }
        }
        return best == null ? NOT_FOUND : bestChange;
    }

    private DbObject lookupReadUncommittedLocked(String name) {
        if (current != null) {
            Object local = current.changes.get(name);
            if (local != null) {
                return local == REMOVED ? null : (DbObject) local;
            }
            DbObject value = current.objects.get(name);
            if (value != null) {
                return value;
            }
        }
        if (snapshotStates != null && !snapshotStates.isEmpty()) {
            for (SnapshotState state : snapshotStates.values()) {
                Object local = state.changes.get(name);
                if (local != null) {
                    return local == REMOVED ? null : (DbObject) local;
                }
                DbObject value = state.objects.get(name);
                if (value != null) {
                    return value;
                }
            }
        }
        return committedDbObjects.get(name);
    }

    private SnapshotState findStateLocked(Transaction transaction) {
        if (transaction == null) {
            return null;
        }
        long tid = transaction.getTransactionId();
        if (current != null && (current.owner == transaction || current.version == tid)) {
            return current;
        }
        if (snapshotStates != null) {
            SnapshotState state = snapshotStates.get(tid);
            if (state != null && (state.owner == transaction || state.version == tid)) {
                return state;
            }
        }
        return null;
    }

    private SnapshotState findStateByTidLocked(long tid) {
        if (tid <= 0) {
            return null;
        }
        if (current != null && current.version == tid) {
            return current;
        }
        if (snapshotStates != null) {
            return snapshotStates.get(tid);
        }
        return null;
    }

    /**
     * Committed-only lookup for callers without a session context. Never uses
     * or exposes another session's uncommitted DDL.
     */
    public DbObject findCurrent(String dbObjectName) {
        Actions actions = new Actions();
        DbObject result;
        synchronized (mutex) {
            reconcileLocked(actions);
            flushPendingInvalidationsLocked(actions);
            result = committedDbObjects.get(dbObjectName);
        }
        actions.run();
        return result;
    }

    /**
     * Whether the committed view still contains the given object identity.
     * Does not trigger reconcile/flush side effects (used from cleanup and
     * lock-handler paths).
     */
    public boolean containsCommittedIdentity(DbObject obj) {
        if (obj == null) {
            return false;
        }
        synchronized (mutex) {
            return containsIdentityMap(committedDbObjects, obj);
        }
    }

    /**
     * Session-aware live lookup. Never exposes another transaction's
     * uncommitted DDL. When the session has no active transaction (for example
     * a DDL rollback lock handler after the transaction has closed), only the
     * committed snapshot is returned and no new transaction is created.
     */
    public DbObject findCurrent(ServerSession session, String dbObjectName) {
        if (session == null) {
            Actions actions = new Actions();
            DbObject result;
            synchronized (mutex) {
                reconcileLocked(actions);
                flushPendingInvalidationsLocked(actions);
                result = committedDbObjects.get(dbObjectName);
            }
            actions.run();
            return result;
        }
        Actions actions = new Actions();
        DbObject result;
        synchronized (mutex) {
            reconcileLocked(actions);
            flushPendingInvalidationsLocked(actions);
            Transaction transaction = resolveSessionTransactionLocked(session);
            if (transaction == null) {
                result = committedDbObjects.get(dbObjectName);
            } else {
                result = findLocked(transaction, dbObjectName);
            }
        }
        actions.run();
        return result;
    }

    // 构造某事务当前可见的完整对象map(独立拷贝)，供session-aware枚举使用。
    private HashMap<String, DbObject> buildVisibleMapLocked(Transaction transaction) {
        HashMap<String, DbObject> result = new CaseInsensitiveMap<>();
        SnapshotState own = findStateLocked(transaction);
        Transaction parent = transaction.getParentTransaction();
        SnapshotState parentState = parent == null ? null : findStateLocked(parent);
        // 基底与findLocked一致：父RR快照 > 本事务RR快照 > 最新committed。
        if (parent != null && isRepeatableRead(parent)) {
            result.putAll(getOrCreateRrSnapshotLocked(parent).objects);
        } else if (isRepeatableRead(transaction)) {
            result.putAll(getOrCreateRrSnapshotLocked(transaction).objects);
        } else {
            result.putAll(committedDbObjects);
        }
        // 优先级: 本事务修改 > 父/祖先修改 > 子事务修改(sharding父读子) > 基底。
        // 子事务读取父state时只叠加父/祖先的changes，不会看到父的其它子事务。
        applyChildChangesToMapLocked(result, transaction.getTransactionId());
        if (own != null) {
            applyAncestorChangesToMapLocked(result, own.parentVersion, own.version, 0);
            applyStateChangesToMap(result, own.changes);
        } else if (parentState != null) {
            applyAncestorChangesToMapLocked(result, parentState.parentVersion, parentState.version,
                    0);
            applyStateChangesToMap(result, parentState.changes);
        }
        if (isReadUncommitted(transaction)) {
            applyAllUncommittedChangesToMapLocked(result);
        }
        return result;
    }

    // 最新committed + 本事务(含父链)未提交changes，绝不使用RR读快照或其它事务
    // 的未提交修改；供schema/database级破坏性DDL枚举与元数据刷新使用。
    private HashMap<String, DbObject> buildLatestPlusOwnMapLocked(Transaction transaction) {
        HashMap<String, DbObject> result = new CaseInsensitiveMap<>(committedDbObjects);
        if (transaction == null || isTransactionFinished(transaction)) {
            return result;
        }
        SnapshotState own = findStateLocked(transaction);
        if (own != null) {
            if (own.parentVersion > 0) {
                applyAncestorChangesToMapLocked(result, own.parentVersion, own.version, 0);
            }
            applyStateChangesToMap(result, own.changes);
            return result;
        }
        Transaction parent = transaction.getParentTransaction();
        SnapshotState parentState = parent == null ? null : findStateLocked(parent);
        if (parentState != null) {
            applyAncestorChangesToMapLocked(result, parentState.parentVersion, parentState.version,
                    0);
            applyStateChangesToMap(result, parentState.changes);
        }
        return result;
    }

    private DbObject findLatestPlusOwnLocked(Transaction transaction, String name) {
        if (transaction == null || isTransactionFinished(transaction)) {
            return committedDbObjects.get(name);
        }
        SnapshotState own = findStateLocked(transaction);
        if (own != null) {
            Object local = own.changes.get(name);
            if (local != null) {
                return local == REMOVED ? null : (DbObject) local;
            }
            if (own.parentVersion > 0) {
                Object ancestorChange = lookupAncestorChangesLocked(own.parentVersion, name,
                        own.version, 0);
                if (ancestorChange != NOT_FOUND) {
                    return ancestorChange == REMOVED ? null : (DbObject) ancestorChange;
                }
            }
            return committedDbObjects.get(name);
        }
        Transaction parent = transaction.getParentTransaction();
        SnapshotState parentState = parent == null ? null : findStateLocked(parent);
        if (parentState != null) {
            Object local = parentState.changes.get(name);
            if (local != null) {
                return local == REMOVED ? null : (DbObject) local;
            }
            if (parentState.parentVersion > 0) {
                Object ancestorChange = lookupAncestorChangesLocked(parentState.parentVersion, name,
                        parentState.version, 0);
                if (ancestorChange != NOT_FOUND) {
                    return ancestorChange == REMOVED ? null : (DbObject) ancestorChange;
                }
            }
        }
        return committedDbObjects.get(name);
    }

    private void applyAncestorChangesToMapLocked(HashMap<String, DbObject> map, long parentTid,
            long excludeVersion, int depth) {
        if (parentTid <= 0 || depth > 16) {
            return;
        }
        SnapshotState p = findStateByTidLocked(parentTid);
        if (p == null || p.version == excludeVersion) {
            return;
        }
        if (p.parentVersion > 0) {
            applyAncestorChangesToMapLocked(map, p.parentVersion, excludeVersion, depth + 1);
        }
        applyStateChangesToMap(map, p.changes);
    }

    private void applyChildChangesToMapLocked(HashMap<String, DbObject> map, long parentTid) {
        if (parentTid <= 0) {
            return;
        }
        ArrayList<SnapshotState> children = null;
        if (current != null && current.parentVersion == parentTid) {
            children = new ArrayList<>(2);
            children.add(current);
        }
        if (snapshotStates != null && !snapshotStates.isEmpty()) {
            for (SnapshotState state : snapshotStates.values()) {
                if (state.parentVersion == parentTid) {
                    if (children == null) {
                        children = new ArrayList<>(2);
                    }
                    children.add(state);
                }
            }
        }
        if (children == null) {
            return;
        }
        if (children.size() > 1) {
            children.sort((a, b) -> Long.compare(a.version, b.version));
        }
        for (SnapshotState child : children) {
            applyStateChangesToMap(map, child.changes);
        }
    }

    private void applyAllUncommittedChangesToMapLocked(HashMap<String, DbObject> map) {
        if (current != null) {
            applyStateChangesToMap(map, current.changes);
        }
        if (snapshotStates != null && !snapshotStates.isEmpty()) {
            for (SnapshotState state : snapshotStates.values()) {
                applyStateChangesToMap(map, state.changes);
            }
        }
    }

    private static void applyStateChangesToMap(HashMap<String, DbObject> map,
            Map<String, Object> changes) {
        if (changes == null || changes.isEmpty()) {
            return;
        }
        for (Map.Entry<String, Object> entry : changes.entrySet()) {
            Object value = entry.getValue();
            if (value == REMOVED) {
                map.remove(entry.getKey());
            } else {
                map.put(entry.getKey(), (DbObject) value);
            }
        }
    }

    // 按commitTimestamp判断历史节点对RR事务是否可见。没有commitTimestamp时
    // 使用提交时刻活跃RR的最大begin tid作为保守边界(只有其后开始的RR可见)；
    // 仍无法判断时不允许RR看到该提交，避免看到RR开始后才提交的DDL。
    private static boolean isHistoryVisibleToRr(TransactionalDbObjects node, long rrTid) {
        if (node.commitTimestamp > 0) {
            // 与AOTransaction.TransactionalValue保持一致: rrBeginTid >= commitTimestamp
            return node.commitTimestamp <= rrTid;
        }
        if (node.rrBoundaryTid >= Long.MAX_VALUE) {
            return false;
        }
        return rrTid > node.rrBoundaryTid;
    }

    private HashMap<String, DbObject> buildRepeatableReadMapLocked(long rrTid) {
        TransactionalDbObjects tail = old;
        while (tail != null && tail.old != null) {
            tail = tail.old;
        }
        HashMap<String, DbObject> base = tail != null ? tail.dbObjects : committedDbObjects;
        CaseInsensitiveMap<DbObject> result = new CaseInsensitiveMap<>(base);
        if (old != null) {
            ArrayList<TransactionalDbObjects> nodes = new ArrayList<>();
            for (TransactionalDbObjects node = old; node != null; node = node.old) {
                nodes.add(node);
            }
            for (int i = nodes.size() - 1; i >= 0; i--) {
                TransactionalDbObjects node = nodes.get(i);
                if (isHistoryVisibleToRr(node, rrTid)) {
                    applyStateChangesToMap(result, node.commitChanges);
                }
            }
        }
        return result;
    }

    private RrSnapshot getOrCreateRrSnapshotLocked(Transaction transaction) {
        long tid = transaction.getTransactionId();
        RrSnapshot snapshot = rrSnapshots == null ? null : rrSnapshots.get(tid);
        if (snapshot != null && (snapshot.owner == transaction || snapshot.owner == null)) {
            return snapshot;
        }
        HashMap<String, DbObject> map = buildRepeatableReadMapLocked(tid);
        snapshot = new RrSnapshot(tid, transaction, map);
        if (rrSnapshots == null) {
            rrSnapshots = new HashMap<>(4);
        }
        rrSnapshots.put(tid, snapshot);
        return snapshot;
    }

    private void cleanupFinishedRrSnapshotsLocked() {
        if (rrSnapshots == null || rrSnapshots.isEmpty()) {
            return;
        }
        Iterator<Map.Entry<Long, RrSnapshot>> iterator = rrSnapshots.entrySet().iterator();
        while (iterator.hasNext()) {
            RrSnapshot snapshot = iterator.next().getValue();
            if (snapshot == null || snapshot.owner == null
                    || isTransactionFinished(snapshot.owner)) {
                iterator.remove();
            }
        }
    }

    private void reconcileLocked(Actions actions) {
        if (settling) {
            return;
        }
        settling = true;
        try {
            boolean changed;
            do {
                changed = false;
                if (current != null && isTransactionFinished(current.owner)) {
                    SnapshotState state = current;
                    settleStateLocked(state, state.completedResult, false, actions);
                    changed = true;
                }
                if (snapshotStates != null && !snapshotStates.isEmpty()) {
                    ArrayList<SnapshotState> ready = null;
                    for (SnapshotState state : snapshotStates.values()) {
                        if (state.owner == null || isTransactionFinished(state.owner)) {
                            if (ready == null) {
                                ready = new ArrayList<>(1);
                            }
                            ready.add(state);
                        }
                    }
                    if (ready != null) {
                        for (SnapshotState state : ready) {
                            if (snapshotStates.get(state.version) != state) {
                                continue;
                            }
                            settleStateLocked(state, state.completedResult, false, actions);
                            changed = true;
                        }
                    }
                }
            } while (changed);
            cleanupFinishedRrSnapshotsLocked();
        } finally {
            settling = false;
        }
        flushPendingInvalidationsLocked(actions);
    }

    private static int resolveOwnerResult(Transaction owner) {
        if (owner == null) {
            return RESULT_ROLLED_BACK;
        }
        try {
            // 负savepointId用于查询事务级结果：空事务提交没有undo log，
            // 不能用getStatus(0)判断(0是保存点语义，rollback到保存点0也可能
            // 得到maxCommittedLogId==0)。
            int status = owner.getStatus(-1);
            if (status > 0)
                return RESULT_COMMITTED;
            else if (status < 0)
                return RESULT_ROLLED_BACK;
            else
                return owner.getCommitTimestamp() > 0 ? RESULT_COMMITTED : RESULT_ROLLED_BACK;
        } catch (RuntimeException e) {
            return RESULT_ROLLED_BACK;
        }
    }

    private SnapshotState getOrCreateSnapshotStateLocked(long stateVersion, Transaction stateOwner) {
        if (snapshotStates == null) {
            snapshotStates = new HashMap<>(4);
        }
        SnapshotState state = snapshotStates.get(stateVersion);
        if (state == null) {
            state = new SnapshotState(stateVersion, 0, stateOwner, null);
            snapshotStates.put(stateVersion, state);
        } else if (state.owner == null) {
            state.owner = stateOwner;
        }
        return state;
    }

    // 结算一个快照(提交或回滚)。先摘除状态、发布新的committed视图，再收集外部动作；
    // 外部动作由调用方在释放锁之后执行，避免回调重入死锁。
    private void settleStateLocked(SnapshotState state, int explicitResult, boolean synchronous,
            Actions actions) {
        int result = explicitResult;
        if (result == RESULT_NONE) {
            result = resolveOwnerResult(state.owner);
        }
        boolean wasCurrent = state == current;
        if (wasCurrent) {
            current = null;
        } else if (snapshotStates != null) {
            if (snapshotStates.get(state.version) == state) {
                snapshotStates.remove(state.version);
            }
        }
        if (result == RESULT_COMMITTED) {
            state.completedResult = RESULT_COMMITTED;
            ArrayList<Runnable> deferred = state.commitActions;
            applyCommitLocked(state, synchronous);
            syncViewLocked();
            state.pendingAddedObjects = null;
            state.commitActions = null;
            state.rollbackActions = null;
            state.undos = null;
            state.changes.clear();
            state.objects.clear();
            actions.addAll(deferred);
        } else {
            state.completedResult = RESULT_ROLLED_BACK;
            ArrayList<Runnable> deferred = state.rollbackActions;
            ArrayList<DbObject> pending = state.pendingAddedObjects;
            state.pendingAddedObjects = null;
            state.commitActions = null;
            state.rollbackActions = null;
            state.undos = null;
            state.changes.clear();
            state.objects.clear();
            syncViewLocked();
            queuePendingInvalidationsLocked(pending, state.owner);
            needGc = true;
            actions.addAll(deferred);
        }
    }

    private void applyCommitLocked(SnapshotState state, boolean synchronous) {
        HashMap<String, DbObject> previousCommitted = committedDbObjects;
        long previousCommittedVersion = committedVersion;
        HashMap<String, DbObject> next = new CaseInsensitiveMap<>(
                previousCommitted.size() + state.changes.size());
        next.putAll(previousCommitted);
        for (Map.Entry<String, Object> entry : state.changes.entrySet()) {
            Object value = entry.getValue();
            if (value == REMOVED) {
                next.remove(entry.getKey());
            } else {
                next.put(entry.getKey(), (DbObject) value);
            }
        }
        long commitTs = safeGetCommitTimestamp(state.owner);
        if (commitTs <= 0 && state.owner != null) {
            commitTs = allocateCommitTimestamp(state.owner);
        }
        long rrBoundary = commitTs > 0 ? 0 : computeRrBoundaryTidAtCommit(state.owner);
        long seq = ++commitSequence;
        committedDbObjects = next;
        committedVersion = commitTs > 0 ? commitTs : state.version;

        TransactionalDbObjects history = new TransactionalDbObjects(true);
        history.dbObjects = previousCommitted;
        history.committedDbObjects = previousCommitted;
        history.version = state.version;
        history.parentVersion = state.parentVersion;
        history.committedVersion = previousCommittedVersion;
        history.commitTimestamp = commitTs;
        history.rrBoundaryTid = rrBoundary;
        history.commitSeq = seq;
        history.commitSequence = seq;
        history.commitChanges = new CaseInsensitiveMap<>(state.changes);
        history.old = this.old;
        this.old = history;
        needGc = true;

        // 其它RC/RU快照物化视图同步其它事务已提交的修改(本事务自己改过的名字保留本地状态)
        if (current != null && current != state) {
            syncOtherSnapshotLocked(current, state);
        }
        if (snapshotStates != null && !snapshotStates.isEmpty()) {
            for (SnapshotState other : snapshotStates.values()) {
                if (other != state) {
                    syncOtherSnapshotLocked(other, state);
                }
            }
        }
    }

    private void syncOtherSnapshotLocked(SnapshotState other, SnapshotState committedState) {
        if (other == committedState || isRepeatableRead(other.owner)) {
            return;
        }
        for (Map.Entry<String, Object> entry : committedState.changes.entrySet()) {
            String name = entry.getKey();
            if (other.changes.containsKey(name)) {
                continue;
            }
            Object value = entry.getValue();
            if (value == REMOVED) {
                other.objects.remove(name);
            } else {
                other.objects.put(name, (DbObject) value);
            }
        }
    }

    private void queuePendingInvalidationsLocked(ArrayList<DbObject> pending, Transaction owner) {
        if (pending == null || pending.isEmpty()) {
            return;
        }
        TransactionEngine engine = getTransactionEngine(owner);
        for (final DbObject obj : pending) {
            if (obj == null) {
                continue;
            }
            queuePendingInvalidationLocked(obj, () -> {
                try {
                    if (!obj.isInvalid()) {
                        obj.invalidate();
                    }
                } catch (RuntimeException e) {
                    // best effort cleanup
                }
            }, engine);
        }
    }

    private void settleOtherFinishedStatesLocked(Actions actions) {
        if (settling || snapshotStates == null || snapshotStates.isEmpty()) {
            return;
        }
        settling = true;
        try {
            boolean changed;
            do {
                changed = false;
                ArrayList<SnapshotState> ready = null;
                for (SnapshotState state : snapshotStates.values()) {
                    if (state.owner == null || isTransactionFinished(state.owner)) {
                        if (ready == null) {
                            ready = new ArrayList<>(1);
                        }
                        ready.add(state);
                    }
                }
                if (ready != null) {
                    for (SnapshotState state : ready) {
                        if (snapshotStates.get(state.version) != state) {
                            continue;
                        }
                        settleStateLocked(state, state.completedResult, false, actions);
                        changed = true;
                    }
                }
            } while (changed);
        } finally {
            settling = false;
        }
    }

    private void settleAndSettleOthersLocked(SnapshotState state, int result, boolean synchronous,
            Actions actions) {
        settleStateLocked(state, result, synchronous, actions);
        settleOtherFinishedStatesLocked(actions);
    }

    public void add(DbObject dbObject) {
        Actions actions = new Actions();
        synchronized (mutex) {
            reconcileLocked(actions);
            flushPendingInvalidationsLocked(actions);
            // 无session调用直接修改committed快照，绝不触碰其它事务的current快照
            committedDbObjects.put(dbObject.getName(), dbObject);
        }
        actions.run();
    }

    public void add(ServerSession session, DbObject dbObject) {
        if (session == null) {
            add(dbObject);
            return;
        }
        Actions actions = new Actions();
        synchronized (mutex) {
            reconcileLocked(actions);
            flushPendingInvalidationsLocked(actions);
            Transaction transaction = resolveSessionTransactionLocked(session);
            if (transaction != null) {
                SnapshotState state = copyLocked(session, transaction);
                addToStateLocked(state, dbObject);
            }
        }
        actions.run();
    }

    private void addToStateLocked(SnapshotState state, DbObject dbObject) {
        String name = dbObject.getName();
        recordUndoLocked(state, name, null, dbObject);
        state.objects.put(name, dbObject);
        state.changes.put(name, dbObject);
        if (state.pendingAddedObjects == null) {
            state.pendingAddedObjects = new ArrayList<>(1);
        }
        state.pendingAddedObjects.add(dbObject);
    }

    private void recordUndoLocked(SnapshotState state, String name1, String name2,
            DbObject pendingAdded) {
        if (state.undos == null) {
            state.undos = new ArrayList<>(4);
        }
        boolean hadObject1 = state.objects.containsKey(name1);
        Object oldObject1 = hadObject1 ? state.objects.get(name1) : null;
        boolean hadChange1 = state.changes.containsKey(name1);
        Object oldChange1 = hadChange1 ? state.changes.get(name1) : null;
        boolean hadObject2 = false;
        Object oldObject2 = null;
        boolean hadChange2 = false;
        Object oldChange2 = null;
        if (name2 != null) {
            hadObject2 = state.objects.containsKey(name2);
            oldObject2 = hadObject2 ? state.objects.get(name2) : null;
            hadChange2 = state.changes.containsKey(name2);
            oldChange2 = hadChange2 ? state.changes.get(name2) : null;
        }
        state.undos.add(new ChangeUndo(CHANGE_SEQUENCE.incrementAndGet(), name1, name2,
                hadObject1, oldObject1, hadChange1, oldChange1, hadObject2, oldObject2,
                hadChange2, oldChange2, pendingAdded));
    }

    public void remove(String dbObjectName) {
        Actions actions = new Actions();
        synchronized (mutex) {
            reconcileLocked(actions);
            flushPendingInvalidationsLocked(actions);
            // 无session调用只删除committed快照里的对象，不能删除其它事务未提交对象
            committedDbObjects.remove(dbObjectName);
        }
        actions.run();
    }

    public void remove(ServerSession session, String dbObjectName) {
        if (session == null) {
            remove(dbObjectName);
            return;
        }
        Actions actions = new Actions();
        synchronized (mutex) {
            reconcileLocked(actions);
            flushPendingInvalidationsLocked(actions);
            Transaction transaction = resolveSessionTransactionLocked(session);
            if (transaction != null) {
                SnapshotState state = copyLocked(session, transaction);
                removeFromStateLocked(state, dbObjectName);
            }
        }
        actions.run();
    }

    private void removeFromStateLocked(SnapshotState state, String dbObjectName) {
        recordUndoLocked(state, dbObjectName, null, null);
        state.objects.remove(dbObjectName);
        state.changes.put(dbObjectName, REMOVED);
    }

    /**
     * Remove a local temporary object synchronously without letting a pending
     * create in the same transaction publish it on commit.
     */
    public void removeLocalTempObject(ServerSession session, DbObject expected) {
        if (expected == null) {
            return;
        }
        String dbObjectName = expected.getName();
        if (dbObjectName == null) {
            return;
        }
        Actions actions = new Actions();
        synchronized (mutex) {
            reconcileLocked(actions);
            flushPendingInvalidationsLocked(actions);
            if (committedDbObjects.get(dbObjectName) == expected) {
                committedDbObjects.remove(dbObjectName);
            }
            Transaction transaction = resolveSessionTransactionLocked(session);
            SnapshotState state = findStateLocked(transaction);
            if (state != null) {
                Object existing = state.objects.get(dbObjectName);
                if (existing == expected) {
                    state.objects.remove(dbObjectName);
                    if (state.changes != null && state.changes.get(dbObjectName) == existing) {
                        state.changes.remove(dbObjectName);
                    }
                    if (state.pendingAddedObjects != null) {
                        for (int i = state.pendingAddedObjects.size() - 1; i >= 0; i--) {
                            if (state.pendingAddedObjects.get(i) == expected) {
                                state.pendingAddedObjects.remove(i);
                            }
                        }
                        if (state.pendingAddedObjects.isEmpty()) {
                            state.pendingAddedObjects = null;
                        }
                    }
                }
            }
        }
        actions.run();
    }

    public void copyOnAdd(ServerSession session, DbObject dbObject) {
        Actions actions = new Actions();
        synchronized (mutex) {
            reconcileLocked(actions);
            flushPendingInvalidationsLocked(actions);
            Transaction transaction = resolveSessionTransactionLocked(session);
            if (transaction != null) {
                SnapshotState state = copyLocked(session, transaction);
                addToStateLocked(state, dbObject);
            }
        }
        actions.run();
    }

    public void copyOnRemove(ServerSession session, String dbObjectName) {
        Actions actions = new Actions();
        synchronized (mutex) {
            reconcileLocked(actions);
            flushPendingInvalidationsLocked(actions);
            Transaction transaction = resolveSessionTransactionLocked(session);
            if (transaction != null) {
                SnapshotState state = copyLocked(session, transaction);
                removeFromStateLocked(state, dbObjectName);
            }
        }
        actions.run();
    }

    /**
     * Move an existing object to a new map key inside the current snapshot
     * without treating it as a newly added object (so a rename rollback does
     * not invalidate a committed object).
     */
    public void rename(ServerSession session, String oldName, DbObject dbObject) {
        Actions actions = new Actions();
        String newName = dbObject.getName();
        synchronized (mutex) {
            reconcileLocked(actions);
            flushPendingInvalidationsLocked(actions);
            if (session == null) {
                committedDbObjects.remove(oldName);
                committedDbObjects.put(newName, dbObject);
            } else {
                Transaction transaction = resolveSessionTransactionLocked(session);
                if (transaction != null) {
                    SnapshotState state = copyLocked(session, transaction);
                    recordUndoLocked(state, oldName, newName, null);
                    state.objects.remove(oldName);
                    state.objects.put(newName, dbObject);
                    state.changes.put(oldName, REMOVED);
                    state.changes.put(newName, dbObject);
                }
            }
        }
        actions.run();
    }

    private SnapshotState copyLocked(ServerSession session, Transaction transaction) {
        long tid = transaction.getTransactionId();
        Transaction parent = transaction.getParentTransaction();
        long parentTid = parent != null ? parent.getTransactionId() : 0;
        if (parentTid == tid) {
            parentTid = 0;
        }
        // 如果是当前事务就不需要重复copy了
        if (current != null && current.version == tid
                && (current.owner == null || current.owner == transaction)) {
            current.owner = transaction;
            current.parentVersion = parentTid;
            syncViewLocked();
            return current;
        }
        // 把当前快照整体切到snapshotStates里保存，连同它自己的对象map和延迟动作
        if (current != null) {
            SnapshotState previous = current;
            current = null;
            if (snapshotStates == null) {
                snapshotStates = new HashMap<>(4);
            }
            snapshotStates.put(previous.version, previous);
            syncViewLocked();
        }
        SnapshotState state = snapshotStates == null ? null : snapshotStates.remove(tid);
        if (state == null) {
            // 新快照基于该事务自己的快照点创建独立map：
            // RR事务使用按commitTimestamp构建的快照而不是当前最新committed；
            // 子事务在一致的父快照/committed基础上叠加父事务的未提交changes。
            HashMap<String, DbObject> base = buildBaseForNewSnapshotLocked(transaction, parent);
            state = new SnapshotState(tid, parentTid, transaction, base);
        } else {
            state.owner = transaction;
            state.parentVersion = parentTid;
        }
        current = state;
        syncViewLocked();
        return state;
    }

    private HashMap<String, DbObject> buildBaseForNewSnapshotLocked(Transaction transaction,
            Transaction parent) {
        if (parent != null && isRepeatableRead(parent)) {
            return getOrCreateRrSnapshotLocked(parent).objects;
        }
        if (isRepeatableRead(transaction)) {
            return getOrCreateRrSnapshotLocked(transaction).objects;
        }
        return committedDbObjects;
    }

    /**
     * @deprecated ambiguous when multiple snapshots are active; use
     *             {@link #commitWithResult(long, Transaction)}.
     */
    @Deprecated
    public void commit() {
        commitWithResult();
    }

    /**
     * Commit the current snapshot if it is safe to do so.
     *
     * @return true if the snapshot is committed (or was already committed by
     *         another handler of the same transaction), false if the commit
     *         was deferred because the owning transaction is still active.
     */
    @Deprecated
    public boolean commitWithResult() {
        Actions actions = new Actions();
        boolean result = true;
        synchronized (mutex) {
            reconcileLocked(actions);
            flushPendingInvalidationsLocked(actions);
            // 同一个事务里的多条DDL共用一份快照，但只要提交一次，
            // 重复提交会把旧快照的version改写成0，破坏多版本
            if (current == null) {
                result = true;
            } else if (inSequenceLockRelease() && current.owner != null
                    && !isTransactionFinished(current.owner)) {
                // 非事务序列提前释放锁触发的handler不能提升未提交DDL；
                // 保留当前快照，由事务结束时的剩余锁handler或reconcile提交/回滚。
                result = false;
            } else {
                settleAndSettleOthersLocked(current, RESULT_COMMITTED, true, actions);
                result = true;
            }
        }
        actions.run();
        return result;
    }

    /**
     * Commit a specific snapshot identified by its version/owner. Used by DDL
     * lock handlers so a later copy() by another transaction cannot redirect
     * the commit to the wrong snapshot.
     */
    public boolean commitWithResult(long snapshotVersion, Transaction snapshotOwner) {
        Actions actions = new Actions();
        boolean result = true;
        synchronized (mutex) {
            SnapshotState state;
            if (current != null && snapshotVersion == current.version
                    && (snapshotOwner == null || current.owner == null
                            || current.owner == snapshotOwner)) {
                state = current;
            } else if (snapshotStates != null) {
                SnapshotState candidate = snapshotStates.get(snapshotVersion);
                if (candidate != null && (snapshotOwner == null || candidate.owner == null
                        || candidate.owner == snapshotOwner)) {
                    state = candidate;
                } else {
                    state = null;
                }
            } else {
                state = null;
            }
            if (state == null) {
                result = true;
            } else {
                Transaction stateOwner = state.owner != null ? state.owner : snapshotOwner;
                if (inSequenceLockRelease() && stateOwner != null
                        && !isTransactionFinished(stateOwner)) {
                    result = false;
                } else {
                    settleAndSettleOthersLocked(state, RESULT_COMMITTED, true, actions);
                    result = true;
                }
            }
        }
        actions.run();
        return result;
    }

    /**
     * Register side effects that must run only when the deferred snapshot is
     * really committed or rolled back.
     */
    public void addDeferredActions(Runnable commitAction, Runnable rollbackAction) {
        synchronized (mutex) {
            if (current == null) {
                return;
            }
            addDeferredActionsLocked(current.version, current.owner, commitAction, rollbackAction);
        }
    }

    public void addDeferredActions(long snapshotVersion, Transaction snapshotOwner,
            Runnable commitAction, Runnable rollbackAction) {
        synchronized (mutex) {
            addDeferredActionsLocked(snapshotVersion, snapshotOwner, commitAction,
                    rollbackAction);
        }
    }

    private void addDeferredActionsLocked(long snapshotVersion, Transaction snapshotOwner,
            Runnable commitAction, Runnable rollbackAction) {
        SnapshotState state = findSnapshotStateForUpdateLocked(snapshotVersion);
        if (state == null) {
            state = getOrCreateSnapshotStateLocked(snapshotVersion, snapshotOwner);
        } else if (state.owner == null) {
            state.owner = snapshotOwner;
        }
        if (commitAction != null) {
            if (state.commitActions == null) {
                state.commitActions = new ArrayList<>(1);
            }
            state.commitActions.add(commitAction);
        }
        if (rollbackAction != null) {
            if (state.rollbackActions == null) {
                state.rollbackActions = new ArrayList<>(1);
            }
            state.rollbackActions.add(rollbackAction);
        }
    }

    private SnapshotState findSnapshotStateForUpdateLocked(long snapshotVersion) {
        if (current != null && snapshotVersion == current.version) {
            return current;
        }
        if (snapshotStates != null) {
            return snapshotStates.get(snapshotVersion);
        }
        return null;
    }

    /**
     * Complete a transaction from a lock handler that is guaranteed to stay
     * locked until the transaction really finishes.
     */
    public void finishTransaction(long transactionId, boolean commit) {
        Actions actions = new Actions();
        synchronized (mutex) {
            SnapshotState state = null;
            if (current != null && (current.version == transactionId
                    || (current.owner != null
                            && current.owner.getTransactionId() == transactionId))) {
                state = current;
            } else if (snapshotStates != null) {
                state = snapshotStates.get(transactionId);
            }
            if (state != null) {
                settleAndSettleOthersLocked(state,
                        commit ? RESULT_COMMITTED : RESULT_ROLLED_BACK, commit, actions);
            } else {
                reconcileLocked(actions);
            }
        }
        actions.run();
    }

    /**
     * @deprecated ambiguous when multiple snapshots are active; use
     *             {@link #rollbackSnapshot(long, Transaction)}.
     */
    @Deprecated
    public void rollback() {
        Actions actions = new Actions();
        synchronized (mutex) {
            reconcileLocked(actions);
            flushPendingInvalidationsLocked(actions);
            // 同一个事务里的多条DDL共用一个回滚handler对应的快照，只能回滚一次，
            // 重复回滚会把上一个已提交事务的快照也弹出来，导致对象丢失
            if (current != null) {
                settleAndSettleOthersLocked(current, RESULT_ROLLED_BACK, false, actions);
            }
        }
        actions.run();
    }

    /**
     * Roll back a specific snapshot identified by its version/owner.
     */
    public void rollbackSnapshot(long snapshotVersion, Transaction snapshotOwner) {
        Actions actions = new Actions();
        synchronized (mutex) {
            SnapshotState state;
            if (current != null && snapshotVersion == current.version
                    && (snapshotOwner == null || current.owner == null
                            || current.owner == snapshotOwner)) {
                state = current;
            } else if (snapshotStates != null) {
                SnapshotState candidate = snapshotStates.get(snapshotVersion);
                if (candidate != null && (snapshotOwner == null || candidate.owner == null
                        || candidate.owner == snapshotOwner)) {
                    state = candidate;
                } else {
                    state = null;
                }
            } else {
                state = null;
            }
            if (state == null) {
                reconcileLocked(actions);
            } else {
                settleAndSettleOthersLocked(state, RESULT_ROLLED_BACK, false, actions);
            }
        }
        actions.run();
    }

    private static void restoreMapEntry(HashMap<String, DbObject> map, String name,
            boolean hadValue, Object oldValue) {
        if (hadValue) {
            map.put(name, (DbObject) oldValue);
        } else {
            map.remove(name);
        }
    }

    private static void restoreChangeEntry(HashMap<String, Object> map, String name,
            boolean hadValue, Object oldValue) {
        if (hadValue) {
            map.put(name, oldValue);
        } else {
            map.remove(name);
        }
    }

    /**
     * Undo only the object-map changes of the current transaction that were
     * made after the given command marker. Returns objects that were newly
     * added by the rolled back command and are no longer present in the
     * transaction snapshot so the caller can invalidate/release them.
     */
    public ArrayList<DbObject> rollbackSince(ServerSession session, long marker) {
        Transaction transaction;
        try {
            transaction = session == null ? null : resolveSessionTransactionLocked(session);
        } catch (RuntimeException e) {
            transaction = null;
        }
        return rollbackSince(transaction, marker);
    }

    public ArrayList<DbObject> rollbackSince(Transaction transaction, long marker) {
        ArrayList<DbObject> added = new ArrayList<>();
        Actions actions = new Actions();
        synchronized (mutex) {
            reconcileLocked(actions);
            flushPendingInvalidationsLocked(actions);
            if (transaction != null) {
                SnapshotState state = findStateLocked(transaction);
                if (state != null && state.undos != null && !state.undos.isEmpty()) {
                    ArrayList<DbObject> candidates = null;
                    for (int i = state.undos.size() - 1; i >= 0; i--) {
                        ChangeUndo undo = state.undos.get(i);
                        if (undo.sequence <= marker) {
                            continue;
                        }
                        restoreMapEntry(state.objects, undo.name1, undo.hadObject1,
                                undo.oldObject1);
                        restoreChangeEntry(state.changes, undo.name1, undo.hadChange1,
                                undo.oldChange1);
                        if (undo.name2 != null) {
                            restoreMapEntry(state.objects, undo.name2, undo.hadObject2,
                                    undo.oldObject2);
                            restoreChangeEntry(state.changes, undo.name2, undo.hadChange2,
                                    undo.oldChange2);
                        }
                        if (undo.pendingAdded != null && state.pendingAddedObjects != null) {
                            for (int j = state.pendingAddedObjects.size() - 1; j >= 0; j--) {
                                if (state.pendingAddedObjects.get(j) == undo.pendingAdded) {
                                    state.pendingAddedObjects.remove(j);
                                    break;
                                }
                            }
                            if (candidates == null) {
                                candidates = new ArrayList<>(2);
                            }
                            candidates.add(undo.pendingAdded);
                        }
                        state.undos.remove(i);
                    }
                    if (state.pendingAddedObjects != null && state.pendingAddedObjects.isEmpty()) {
                        state.pendingAddedObjects = null;
                    }
                    if (state.undos.isEmpty()) {
                        state.undos = null;
                    }
                    if (candidates != null) {
                        IdentityHashMap<DbObject, Boolean> seen = new IdentityHashMap<>();
                        for (int i = 0; i < candidates.size(); i++) {
                            DbObject obj = candidates.get(i);
                            if (obj == null || seen.put(obj, Boolean.TRUE) != null) {
                                continue;
                            }
                            if (!containsIdentityInChanges(state.changes, obj)
                                    && !containsIdentityMap(state.objects, obj)
                                    && !isInLiveViewsLocked(obj) && !isInHistoryLocked(obj)) {
                                added.add(obj);
                            }
                        }
                    }
                    syncViewLocked();
                }
            }
        }
        actions.run();
        return added;
    }

    private static boolean containsIdentityMap(HashMap<String, DbObject> map, DbObject obj) {
        if (map == null || map.isEmpty()) {
            return false;
        }
        for (DbObject current : map.values()) {
            if (current == obj) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsIdentityInChanges(Map<String, Object> changes, DbObject obj) {
        if (changes == null || changes.isEmpty()) {
            return false;
        }
        for (Object value : changes.values()) {
            if (value == obj) {
                return true;
            }
        }
        return false;
    }

    /**
     * Compatibility helper for callers that remove a sequence created in the
     * current transaction. A non-transactional sequence operation may commit
     * the shared snapshot mid-transaction; restore the pre-transaction state
     * if the old snapshot is tagged with the rolled-back transaction id.
     */
    public void rollbackCommittedSnapshot(long transactionId) {
        Actions actions = new Actions();
        synchronized (mutex) {
            reconcileLocked(actions);
            flushPendingInvalidationsLocked(actions);
            SnapshotState state = null;
            if (current != null && current.version == transactionId) {
                state = current;
            } else if (snapshotStates != null) {
                SnapshotState candidate = snapshotStates.get(transactionId);
                if (candidate != null && (candidate.owner == null
                        || candidate.owner.getTransactionId() == transactionId)) {
                    state = candidate;
                }
            }
            if (state != null) {
                settleAndSettleOthersLocked(state, RESULT_ROLLED_BACK, false, actions);
            } else if (current == null && old != null && old.version == transactionId) {
                TransactionalDbObjects node = old;
                committedDbObjects = node.dbObjects;
                committedVersion = node.committedVersion;
                old = node.old;
                if (rrSnapshots != null) {
                    rrSnapshots.clear();
                }
                syncViewLocked();
                needGc = true;
            }
        }
        actions.run();
    }

    public void gc(TransactionEngine te) {
        Actions actions = new Actions();
        synchronized (mutex) {
            reconcileLocked(actions);
            Boolean hasRr = queryRepeatableReadTransactions(te);
            if (old != null && Boolean.FALSE.equals(hasRr)) {
                old = null;
            } else if (old != null && Boolean.TRUE.equals(hasRr)) {
                long minTid = findMinRepeatableReadTransactionIdLocked(te);
                if (minTid != Long.MAX_VALUE) {
                    trimHistoryLocked(minTid);
                }
                // 无法定位活跃RR时保守保留历史
            }
            // hasRr == null(无法判断)时保守保留历史，绝不误清
            needGc = false;
            flushPendingInvalidationsLocked(actions);
        }
        actions.run();
    }

    /**
     * Whether this TDO still keeps history or deferred invalidation work that
     * requires a future gc pass. Used to prune detached schema TDOs.
     */
    public boolean hasGcWork() {
        Actions actions = new Actions();
        boolean work;
        synchronized (mutex) {
            reconcileLocked(actions);
            work = old != null
                    || (pendingInvalidations != null && !pendingInvalidations.isEmpty())
                    || current != null
                    || (snapshotStates != null && !snapshotStates.isEmpty())
                    || (rrSnapshots != null && !rrSnapshots.isEmpty());
        }
        actions.run();
        return work;
    }

    // 三态: TRUE/FALSE，无法判断时返回null(调用方保守保留历史)
    private static Boolean queryRepeatableReadTransactions(TransactionEngine te) {
        if (te == null) {
            return null;
        }
        try {
            return Boolean.valueOf(te.containsRepeatableReadTransactions());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private long findMinRepeatableReadTransactionIdLocked(TransactionEngine te) {
        long minTid = Long.MAX_VALUE;
        List<? extends Transaction> transactions = null;
        try {
            transactions = te.currentTransactions();
        } catch (RuntimeException e) {
            transactions = null;
        }
        if (transactions != null) {
            for (Transaction t : transactions) {
                if (t != null && isRepeatableRead(t)) {
                    long tid = t.getTransactionId();
                    if (tid < minTid) {
                        minTid = tid;
                    }
                }
            }
        }
        // 兼容currentTransactions()不可用或未包含某个活跃RR快照的情况
        if (rrSnapshots != null && !rrSnapshots.isEmpty()) {
            for (RrSnapshot snapshot : rrSnapshots.values()) {
                if (snapshot != null && snapshot.owner != null
                        && !isTransactionFinished(snapshot.owner)) {
                    long tid = snapshot.owner.getTransactionId();
                    if (tid < minTid) {
                        minTid = tid;
                    }
                }
            }
        }
        return minTid;
    }

    // 只裁剪历史链尾部(最早应用的提交)中所有活跃/未来RR事务都可见的节点：
    // 这些节点的commitTimestamp <= 最小RR begin tid，所以任何当前或未来RR事务
    // 都必然包含它们；裁剪后新的tail节点保存的beforeMap已经包含被裁剪节点的修改。
    private void trimHistoryLocked(long minRrTid) {
        if (old == null) {
            return;
        }
        ArrayList<TransactionalDbObjects> nodes = new ArrayList<>();
        for (TransactionalDbObjects node = old; node != null; node = node.old) {
            nodes.add(node);
        }
        int tailIndex = nodes.size() - 1;
        int newTailIndex = tailIndex;
        while (newTailIndex >= 0 && isSafeToDropHistoryNode(nodes.get(newTailIndex), minRrTid)) {
            newTailIndex--;
        }
        if (newTailIndex == tailIndex) {
            return;
        }
        if (newTailIndex < 0) {
            old = null;
        } else {
            nodes.get(newTailIndex).old = null;
        }
    }

    private static boolean isSafeToDropHistoryNode(TransactionalDbObjects node, long minRrTid) {
        return node.commitTimestamp > 0 && node.commitTimestamp <= minRrTid;
    }
}
