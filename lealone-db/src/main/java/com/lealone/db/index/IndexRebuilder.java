/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.db.index;

import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import com.lealone.common.exceptions.DbException;
import com.lealone.common.trace.TraceModuleType;
import com.lealone.common.util.MathUtils;
import com.lealone.db.Database;
import com.lealone.db.DbObjectType;
import com.lealone.db.api.DatabaseEventListener;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.index.standard.StandardSecondaryIndex;
import com.lealone.db.async.AsyncPeriodicTask;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.row.Row;
import com.lealone.db.scheduler.SchedulerThread;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.transaction.Transaction;

public class IndexRebuilder implements Runnable {

    private static final ThreadLocal<Consumer<Index>> BUILD_OBSERVER = new ThreadLocal<>();
    private static final ThreadLocal<Object> BUILD_OBSERVER_OWNER = new ThreadLocal<>();

    public static Consumer<Index> setBuildObserver(Consumer<Index> observer, Object owner) {
        Consumer<Index> old = BUILD_OBSERVER.get();
        if (observer == null) {
            BUILD_OBSERVER.remove();
            BUILD_OBSERVER_OWNER.remove();
        } else {
            BUILD_OBSERVER.set(observer);
            BUILD_OBSERVER_OWNER.set(owner != null ? owner : Boolean.TRUE);
        }
        return old;
    }

    public static Object getBuildObserverOwner() {
        return BUILD_OBSERVER_OWNER.get();
    }

    public static void restoreBuildObserver(Consumer<Index> observer, Object owner) {
        if (observer == null) {
            BUILD_OBSERVER.remove();
            BUILD_OBSERVER_OWNER.remove();
        } else {
            BUILD_OBSERVER.set(observer);
            BUILD_OBSERVER_OWNER.set(owner);
        }
    }

    private final ServerSession session;
    private final Table table;
    private final Index index;
    private final boolean synchronous;
    private final boolean ownsSession;
    private Transaction buildOwnerTransaction;
    private final AtomicReference<Throwable> error = new AtomicReference<>();

    private int rowCount;
    private Cursor cursor;
    private AsyncPeriodicTask task;
    private Throwable failure;
    private boolean mainCompleted;
    private long lastProcessedKey = Long.MIN_VALUE;
    private Cursor tailCursor;
    private long scanPendingEpoch = -1L;
    private boolean needRestart;
    private Row tailRetryRow;
    private ArrayList<Transaction> initialActiveWriters = new ArrayList<>();

    public IndexRebuilder(ServerSession session, Table table, Index index) {
        this(session, table, index, false);
    }

    public IndexRebuilder(ServerSession session, Table table, Index index, boolean synchronous) {
        this.table = table;
        this.index = index;
        this.synchronous = synchronous;
        if (synchronous) {
            // Explicit transaction: build inside the owning transaction so its
            // uncommitted rows are visible and index entries commit/rollback
            // together with the DDL transaction.
            this.session = session;
            this.ownsSession = false;
            try {
                this.buildOwnerTransaction = session.peekTransaction();
            } catch (RuntimeException e) {
                this.buildOwnerTransaction = null;
            }
        } else {
            // 在新的session中执行
            Database db = table.getDatabase();
            this.session = db.createSession(db.getSystemUser(), session.getScheduler());
            this.session.setFastPath(true);
            this.ownsSession = true;
        }
    }

    public void rebuild() {
        index.setBuilding(true);
        Consumer<Index> observer = BUILD_OBSERVER.get();
        if (observer != null) {
            Object owner = BUILD_OBSERVER_OWNER.get();
            Object current = SchedulerThread.currentSession();
            if (current == null || current == owner) {
                observer.accept(index);
            }
        }
        try {
            if (index instanceof StandardSecondaryIndex && (table.getSchema() == null
                    || !"INFORMATION_SCHEMA".equals(table.getSchema().getName()))) {
                try {
                    ((StandardSecondaryIndex) index).getStorageMap().clear();
                } catch (Throwable ignore) {
                }
            }
            Index scan = table.getScanIndex(session);
            initialActiveWriters = table.snapshotActiveWriteTransactions();
            if (synchronous && buildOwnerTransaction != null) {
                for (int i = initialActiveWriters.size() - 1; i >= 0; i--) {
                    Transaction writer = initialActiveWriters.get(i);
                    boolean same = writer == buildOwnerTransaction;
                    boolean active;
                    try {
                        active = writer != null && !writer.isClosed();
                    } catch (RuntimeException e) {
                        active = false;
                    }
                    if (same || !active) {
                        initialActiveWriters.remove(i);
                    }
                }
            }
            rowCount = MathUtils.convertLongToInt(table.getRowCount(session));
            cursor = scan.find(session, null, null);
            scanPendingEpoch = index instanceof HashIndex
                    ? ((HashIndex<?>) index).getPendingCommitRollbackEpoch()
                    : -1L;
            if (!synchronous) {
                task = new AsyncPeriodicTask(0, 100, this);
                task.setPrompt(true);
                session.getScheduler().addPeriodicTask(task);
            }
        } catch (RuntimeException e) {
            index.setBuilding(false);
            if (ownsSession) {
                try {
                    session.close();
                } catch (Throwable ignore) {
                }
            }
            throw e;
        }
        if (synchronous) {
            boolean oldFastPath = session.isFastPath();
            session.setFastPath(true);
            try {
                runSynchronous();
            } finally {
                session.setFastPath(oldFastPath);
            }
        }
    }

    private void runSynchronous() {
        int spins = 0;
        while (index.isBuilding() && !index.isClosed() && !index.isInvalid()) {
            if (failure != null) {
                break;
            }
            run();
            if (!index.isBuilding() || index.isClosed() || index.isInvalid()) {
                break;
            }
            if (failure != null) {
                break;
            }
            if (++spins > 1_000_000) {
                index.setBuilding(false);
                throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                        "index build did not converge: " + index.getName());
            }
            Thread.yield();
        }
    }

    private void onComplete() {
        index.setBuilding(false);
        index.setLastIndexedRowKey(null);
        if (task != null) {
            task.cancel();
            session.getScheduler().removePeriodicTask(task);
            task = null;
        }
        if (ownsSession) {
            try {
                session.close();
            } catch (Throwable ignore) {
            }
        }
    }

    private void checkError() {
        Throwable t = error.get();
        if (t != null) {
            if (t instanceof DbException)
                throw (DbException) t;
            throw DbException.convert(t);
        }
    }

    private void restartScan() {
        mainCompleted = false;
        tailCursor = null;
        tailRetryRow = null;
        lastProcessedKey = Long.MIN_VALUE;
        index.setLastIndexedRowKey(null);
        cursor = table.getScanIndex(session).find(session, null, null);
        scanPendingEpoch = index instanceof HashIndex
                ? ((HashIndex<?>) index).getPendingCommitRollbackEpoch()
                : -1L;
    }

    private static boolean isRetryableBuildError(Throwable e) {
        return e instanceof DbException
                && ((DbException) e).getErrorCode() == ErrorCode.LOCK_TIMEOUT_1;
    }

    private void processRow(Row row) {
        AsyncResultHandler<Integer> handler = ar -> {
            if (ar.isSucceeded()) {
                Integer result = ar.getResult();
                if (result != null && result == Transaction.OPERATION_DATA_DUPLICATE) {
                    error.compareAndSet(null, DbException.get(ErrorCode.DUPLICATE_KEY_1,
                            index.getName()));
                }
            } else {
                error.compareAndSet(null, ar.getCause());
            }
        };
        boolean deferred = false;
        if (index instanceof HashIndex) {
            deferred = ((HashIndex<?>) index).addForRebuilder(session, row, handler);
        } else if (index instanceof StandardSecondaryIndex) {
            StandardSecondaryIndex si = (StandardSecondaryIndex) index;
            synchronized (si.getBuildLock()) {
                if (!index.isBuilding()) {
                    return;
                }
                index.add(session, row, handler);
            }
        } else {
            index.add(session, row, handler);
        }
        checkError();
        // Deferred rows are not part of the completed indexed prefix. Do not
        // advance the pagination watermark past them; the hash index also caps
        // the watermark at the lowest pending deferred row key.
        if (!deferred) {
            Long previousLast = index.getLastIndexedRowKey();
            if (previousLast == null || row.getKey() > previousLast.longValue()) {
                index.setLastIndexedRowKey(row.getKey());
            }
        }
        if (row.getKey() > lastProcessedKey) {
            lastProcessedKey = row.getKey();
        }
    }

    @Override
    public void run() {
        if (index.isClosed() || index.isInvalid() || isSessionClosed()) {
            onComplete();
            return;
        }
        if (failure != null) {
            // 上一次失败时还没拿到schema锁，保留periodic任务在下次tick重试清理
            cleanupFailedIndex();
            return;
        }
        if (!index.isBuilding()) {
            // The build was cancelled/reset (for example TRUNCATE cleared a
            // hash index): stop the periodic task without touching the index.
            onComplete();
            return;
        }
        if (needRestart) {
            try {
                restartScan();
                needRestart = false;
            } catch (DbException e) {
                if (isRetryableBuildError(e)) {
                    return;
                }
                handleFailure(e);
                return;
            } catch (RuntimeException e) {
                handleFailure(e);
                return;
            }
        }
        HashIndex<?> pendingHashIndex = index instanceof HashIndex ? (HashIndex<?>) index : null;
        try {
            if (pendingHashIndex != null) {
                if (pendingHashIndex.getPendingCommitRollbackEpoch() != scanPendingEpoch) {
                    restartScan();
                } else if (pendingHashIndex.hasPendingCommitUndos()) {
                    return;
                }
            }
            long i = 0;
            String n = table.getName() + ":" + index.getName();
            Database database = table.getSchema().getDatabase();
            while (!mainCompleted && !index.isClosed() && index.isBuilding() && cursor.next()) {
                checkError();
                Row row = cursor.get();
                processRow(row);
                if ((++i & 127) == 0) {
                    database.setProgress(DatabaseEventListener.STATE_CREATE_INDEX, n,
                            MathUtils.convertLongToInt(i), rowCount);
                    if (!synchronous && session.getScheduler().yieldIfNeeded(null))
                        return;
                }
            }
            checkError();
            if (!index.isClosed() && index.isBuilding()) {
                if (!mainCompleted) {
                    mainCompleted = true;
                    cursor = null;
                }
                // Retry rows whose old layout needed materialization or whose
                // index column was deferred by a side-effecting ADD COLUMN.
                if (index instanceof HashIndex) {
                    HashIndex<?> hashIndex = (HashIndex<?>) index;
                    long[] deferred = hashIndex.snapshotBuildDeferredRowKeys();
                    if (deferred.length > 0) {
                        for (int j = 0; j < deferred.length; j++) {
                            if (index.isClosed() || !index.isBuilding()) {
                                onComplete();
                                return;
                            }
                            processRow(new Row(deferred[j], null));
                        }
                        if (hashIndex.hasBuildDeferredRowKeys()) {
                            // A row is still locked by another active writer;
                            // try again on the next periodic tick instead of
                            // failing and deleting the index.
                            return;
                        }
                    }
                }
                // Second pass over the not-yet-scanned tail to catch rows
                // committed while the main cursor was running.
                if (tailCursor == null) {
                    Row from = null;
                    if (lastProcessedKey != Long.MIN_VALUE) {
                        from = table.getTemplateRow();
                        from.setKey(lastProcessedKey + 1);
                    }
                    tailCursor = table.getScanIndex(session).find(session, from, null);
                }
                long tailCount = 0;
                while (!index.isClosed() && index.isBuilding()) {
                    Row row;
                    if (tailRetryRow != null) {
                        row = tailRetryRow;
                        tailRetryRow = null;
                    } else {
                        if (!tailCursor.next()) {
                            break;
                        }
                        row = tailCursor.get();
                    }
                    checkError();
                    if (row != null) {
                        try {
                            processRow(row);
                        } catch (DbException e) {
                            if (isRetryableBuildError(e)) {
                                tailRetryRow = row;
                            }
                            throw e;
                        }
                    }
                    if ((++tailCount & 127) == 0) {
                        database.setProgress(DatabaseEventListener.STATE_CREATE_INDEX, n,
                                MathUtils.convertLongToInt(tailCount), rowCount);
                        if (!synchronous && session.getScheduler().yieldIfNeeded(null))
                            return;
                    }
                }
                checkError();
                tailCursor = null;
                if (pendingHashIndex != null) {
                    if (pendingHashIndex.getPendingCommitRollbackEpoch() != scanPendingEpoch) {
                        restartScan();
                        return;
                    }
                    if (pendingHashIndex.hasPendingCommitUndos()) {
                        return;
                    }
                }
                if (index instanceof HashIndex
                        && ((HashIndex<?>) index).hasBuildDeferredRowKeys()) {
                    return;
                }
            }
            if (!(index instanceof HashIndex)
                    && table.hasActiveWriterChanges(session, initialActiveWriters)) {
                // Standard secondary indexes built while an older transaction
                // still has uncommitted changes cannot safely finish: that
                // transaction's DML did not know this index. Hand the index to
                // the table for a synchronous reconcile once writers quiesce.
                if (!index.isClosed() && !index.isInvalid() && index.isBuilding()) {
                    table.addPendingStandardIndexReconcile(index);
                }
                onComplete();
                return;
            }
            if (index instanceof StandardSecondaryIndex && !index.isClosed()
                    && !index.isInvalid() && index.isBuilding()) {
                ((StandardSecondaryIndex) index).writeBuildCompletionMarker();
            }
            onComplete();
        } catch (DbException e) {
            if (isSessionClosed()) {
                onComplete();
                return;
            }
            if (isRetryableBuildError(e)) {
                Throwable recorded = error.get();
                if (recorded != null && isRetryableBuildError(recorded)) {
                    error.compareAndSet(recorded, null);
                }
                if (mainCompleted) {
                    // Main scan already completed; keep the indexed prefix and
                    // tail cursor so the next tick resumes the tail scan
                    // without re-adding duplicate entries.
                    cursor = null;
                    if (tailRetryRow == null) {
                        // The failure may have come from tailCursor.next()
                        // after the cursor advanced; rebuild the tail cursor
                        // from the last successfully processed key.
                        tailCursor = null;
                    }
                } else {
                    mainCompleted = false;
                    cursor = null;
                    tailCursor = null;
                    tailRetryRow = null;
                    needRestart = true;
                }
                return;
            }
            if (handleFailure(e)) {
                return;
            }
            throw e;
        } catch (RuntimeException e) {
            if (isSessionClosed()) {
                onComplete();
                return;
            }
            if (handleFailure(e)) {
                return;
            }
            throw e;
        }
    }

    private boolean isSessionClosed() {
        try {
            return session.isClosed();
        } catch (Throwable ignore) {
            return true;
        }
    }

    private boolean handleFailure(Throwable e) {
        if (synchronous) {
            // Explicit-transaction synchronous builds cannot hand failures to
            // the pending-reconcile channel (the index is not published yet).
            // Propagate so CREATE INDEX/ADD CONSTRAINT fails and rolls back.
            index.setBuilding(false);
            index.setLastIndexedRowKey(null);
            failure = e;
            if (e instanceof DbException) {
                throw (DbException) e;
            }
            throw DbException.convert(e);
        }
        if (table.isPendingStandardIndexReconcileError(e)) {
            // Another pending index's reconcile error surfaced through
            // getScanIndex(); do not blame/delete this builder's own index.
            if (index.isClosed() || index.isInvalid() || isSessionClosed()) {
                onComplete();
                return true;
            }
            mainCompleted = false;
            cursor = null;
            tailCursor = null;
            tailRetryRow = null;
            needRestart = true;
            return true;
        }
        Throwable ownError = error.get();
        if (ownError == e && index instanceof StandardSecondaryIndex
                && ((StandardSecondaryIndex) index).getIndexType().isUnique()
                && e instanceof DbException
                && ((DbException) e).getErrorCode() == ErrorCode.DUPLICATE_KEY_1) {
            DbException duplicate = DbException.convert(e);
            try {
                ((StandardSecondaryIndex) index).getStorageMap().clear();
            } catch (Throwable ignore) {
            }
            table.markPendingStandardIndexReconcileFailure(index, duplicate);
            onComplete();
            return true;
        }
        failure = e;
        cleanupFailedIndex();
        return false;
    }

    // 清理失败索引前必须先拿schema锁，拿到锁之前不能改table/schema/uniqueName等任何状态；
    // 拿不到锁(比如DDL锁还短暂被占用)就返回false，由periodic任务下次重试。
    // 重试期间必须保留periodic任务和session，不能调用onComplete把这些状态提前关掉。
    private boolean cleanupFailedIndex() {
        DbObjectLock lock;
        try {
            lock = table.getSchema().tryExclusiveLock(DbObjectType.INDEX, session);
        } catch (Throwable e2) {
            // 加锁本身失败(例如环境暂时不可用)也保留任务下次再试，不能误关session
            logCleanupError(e2);
            return false;
        }
        if (lock == null)
            return false;
        try {
            boolean localTemp = table.isTemporary() && !table.isGlobalTemporary();
            if (localTemp) {
                table.removeIndex(index);
                index.remove(session);
            }
            table.getSchema().remove(session, index, lock);
            if (!synchronous) {
                session.commit();
            }
        } catch (Throwable e2) {
            // this could happen, for example on failure in the storage
            // but if that is not the case it means
            // there is something wrong with the database
            try {
                session.rollback();
            } catch (Throwable ignore) {
            }
            releaseSchemaLock(lock);
            index.setBuilding(true);
            logCleanupError(e2);
            // 清理/提交没有真正成功: 保持failure、periodic task、session和building状态，
            // 由下一次periodic tick重试清理；不能onComplete或把failure清掉。
            return false;
        }
        if (task != null || synchronous) {
            onComplete();
        } else {
            index.setBuilding(false);
            index.setLastIndexedRowKey(null);
            if (ownsSession) {
                session.close();
            }
        }
        failure = null;
        return true;
    }

    private void releaseSchemaLock(DbObjectLock lock) {
        try {
            for (com.lealone.db.lock.Lock l : session.getLocks()) {
                if (l == lock) {
                    session.removeLock(lock);
                    lock.unlock(session, false, null);
                    break;
                }
            }
        } catch (Throwable ignore) {
        }
    }

    private void logCleanupError(Throwable e) {
        try {
            session.getTrace().setType(TraceModuleType.TABLE).error(e, "could not remove index");
        } catch (Throwable ignore) {
        }
    }
}
