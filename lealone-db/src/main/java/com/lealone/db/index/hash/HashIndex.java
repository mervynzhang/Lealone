/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.db.index.hash;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.index.Cursor;
import com.lealone.db.index.IndexBase;
import com.lealone.db.index.IndexColumn;
import com.lealone.db.index.IndexConditionType;
import com.lealone.db.index.IndexType;
import com.lealone.db.lock.Lock;
import com.lealone.db.result.SortOrder;
import com.lealone.db.row.Row;
import com.lealone.db.row.SearchRow;
import com.lealone.db.session.InternalSession;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueNull;
import com.lealone.transaction.Transaction;

public abstract class HashIndex<T> extends IndexBase {

    protected static final int MUTATION_ADD = 1;
    protected static final int MUTATION_REMOVE = 2;

    protected final ConcurrentHashMap<Value, T> rows = new ConcurrentHashMap<>();

    // Pending (transaction-local) mutations are kept as an overlay instead of
    // mutating the shared map before commit. This keeps uncommitted changes
    // invisible to other transactions and makes rollback a pure discard.
    protected final ConcurrentHashMap<Transaction, HashTxState> txStates = new ConcurrentHashMap<>();
    // Single lock for transaction overlays, reservations, base-map mutations
    // and build/rekey coordination. Acquiring one lock for all of these makes
    // the former mutationLock <-> state ABBA deadlock impossible and lets
    // clear/truncate/rekey/mutate re-check the completed generation under the
    // same lock.
    protected final ReentrantLock txStatesLock = new ReentrantLock();
    // Reverse mapping rowKey -> committed base key. Used by online index builds
    // to avoid indexing a stale row version and by commit validation.
    protected final ConcurrentHashMap<Long, Value> indexedRowKeys = new ConcurrentHashMap<>();
    // Monotonic per-key / per-row base mutation versions. Commit compensation
    // compares the version recorded when this transaction applied its change
    // with the current version so it never overwrites a later committed change
    // made by another transaction in the commit/publish window.
    protected final ConcurrentHashMap<Value, Long> keyBaseVersions = new ConcurrentHashMap<>();
    protected final ConcurrentHashMap<Long, Long> rowBaseVersions = new ConcurrentHashMap<>();
    // States whose published base mutation still carries a commitUndo that may
    // be restored if the logical commit fails. Base versions are only needed
    // while at least one such state is pending; once none remain the version
    // history is cleared so it cannot grow without bound.
    private final ConcurrentHashMap<HashTxState, Boolean> pendingCommitUndos = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong pendingCommitEpoch = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong pendingCommitRollbackEpoch = new java.util.concurrent.atomic.AtomicLong();
    // Row keys removed/updated by committed transactions while an online build
    // is in progress. A builder that races with commit visibility must skip
    // these row keys instead of resurrecting deleted/old-layout keys.
    private final ConcurrentHashMap<Long, Boolean> buildRemovedRowKeys = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Boolean> buildDeferredRowKeys = new ConcurrentHashMap<>();
    // Incremented under txStatesLock whenever a rekey plan is applied or
    // restored (CHANGE TYPE key type/layout change). A unique commit that ran
    // its build tail precheck against an older epoch must not publish a stale
    // result; validateCommitPublishLocked compares it under the same lock.
    protected long rekeyEpoch;
    private volatile boolean building;
    private volatile Long lastIndexedRowKey;
    protected volatile boolean closed;

    protected HashIndex(Table table, int id, String indexName, IndexType indexType,
            IndexColumn[] columns) {
        super(table, id, indexName, indexType, columns);
    }

    protected int getIndexColumnId() {
        int[] ids = columnIds;
        if (ids != null && ids.length > 0) {
            return ids[0];
        }
        Column[] cols = columns;
        if (cols != null && cols.length > 0 && cols[0] != null) {
            return cols[0].getColumnId();
        }
        return -1;
    }

    private int getStoredKeyTypeForMutation(Value key) {
        Column[] cols = columns;
        if (cols != null && cols.length > 0 && cols[0] != null) {
            return cols[0].getType();
        }
        if (key == null || key == ValueNull.INSTANCE) {
            return -1;
        }
        return key.getType();
    }

    // Tolerant key extraction used by query probes. Invalid/short row layouts
    // return null so find() yields an empty cursor instead of an exception.
    protected Value getIndexKey(SearchRow row) {
        if (row == null) {
            return null;
        }
        int indexColumnId = getIndexColumnId();
        if (indexColumnId < 0) {
            return null;
        }
        Value[] columns = row.getColumns();
        if (columns != null) {
            if (indexColumnId >= columns.length) {
                return null;
            }
            return normalizeIndexKey(columns[indexColumnId]);
        } else {
            Value key;
            try {
                if (indexColumnId >= row.getColumnCount()) {
                    return null;
                }
                key = row.getValue(indexColumnId);
            } catch (RuntimeException e) {
                return null;
            }
            return normalizeIndexKey(key);
        }
    }

    protected Value getIndexKey(Value[] columns) {
        int indexColumnId = getIndexColumnId();
        if (columns == null || indexColumnId < 0 || indexColumnId >= columns.length) {
            return null;
        }
        return normalizeIndexKey(columns[indexColumnId]);
    }

    /**
     * Normalize a raw row value to this index's stored key type. CHANGE TYPE
     * eagerly rekeys hash index entries to the new column type, so index
     * probes and new inserts always use the live index column conversion.
     */
    public Value getIndexKeyFromColumns(Value[] columns) {
        return getIndexKey(columns);
    }

    private Value normalizeIndexKey(Value key) {
        if (key == null || key == ValueNull.INSTANCE) {
            return ValueNull.INSTANCE;
        }
        Column[] cols = columns;
        if (cols == null || cols.length == 0 || cols[0] == null) {
            return key;
        }
        Column column = cols[0];
        try {
            return normalizeHashKey(column, key);
        } catch (RuntimeException e) {
            // The value does not conform to the column's stored key type.
            // find() treats this as no match; transactional row maintenance
            // converts this null key into a strict InternalError.
            return null;
        }
    }

    /**
     * Canonical key value for a column type. In addition to type conversion,
     * DECIMAL values are normalized to the column scale so hash map equality
     * matches SQL numeric equality (2.5 and 2.50 are the same key).
     */
    public static Value normalizeHashKey(Column targetColumn, Value value) {
        if (value == null || value == ValueNull.INSTANCE) {
            return ValueNull.INSTANCE;
        }
        if (targetColumn == null) {
            return value;
        }
        Value converted = targetColumn.getType() == value.getType() ? value
                : targetColumn.convert(value);
        if (converted == null || converted == ValueNull.INSTANCE) {
            return ValueNull.INSTANCE;
        }
        if (converted.getType() == Value.DECIMAL) {
            int scale = targetColumn.getScale();
            if (scale >= 0) {
                converted = converted.convertScale(false, scale);
            }
        }
        return converted;
    }

    /**
     * Strict conversion of an existing key or pending value to the target
     * column type. Used by CHANGE TYPE rekeying: conversion failures must fail
     * the DDL atomically instead of silently dropping index entries.
     */
    protected static Value convertKeyStrict(Column targetColumn, Value value) {
        return normalizeHashKey(targetColumn, value);
    }

    /**
     * Strict key extraction for row maintenance (add/remove/update). A row
     * layout that does not contain the indexed column is only tolerable for
     * legacy direct calls outside a transaction; inside a transaction it is an
     * internal error and must never silently skip index maintenance (which
     * would bypass unique constraints).
     */
    protected Value getIndexKeyForMutation(ServerSession session, SearchRow row, String operation) {
        Value key = getIndexKey(row);
        if (key == null) {
            checkInvalidLayout(session, operation, row == null ? null : row.getColumns());
        }
        return key;
    }

    protected Value getIndexKeyForMutation(ServerSession session, Value[] columns,
            String operation) {
        Value key = getIndexKey(columns);
        if (key == null) {
            checkInvalidLayout(session, operation, columns);
        }
        return key;
    }

    private void checkInvalidLayout(ServerSession session, String operation, Value[] columns) {
        if (isInTransaction(session)) {
            throw DbException.getInternalError("Invalid row layout for hash index " + getName()
                    + " during " + operation + ": indexColumnId=" + getIndexColumnId()
                    + ", rowColumnCount=" + (columns == null ? -1 : columns.length));
        }
    }

    protected static boolean isInTransaction(ServerSession session) {
        // Only real statement/DDL maintenance participates in the transaction
        // overlay. Direct low-level index API calls outside a SQL command keep
        // the legacy immediate-mutation behavior (they create a transaction
        // lazily for plain scans in some test helpers).
        return session != null && session.isExecutingStatement()
                && session.peekTransaction() != null;
    }

    @Override
    public void setBuilding(boolean building) {
        txStatesLock.lock();
        try {
            if (closed && building) {
                this.building = false;
                this.lastIndexedRowKey = null;
                buildRemovedRowKeys.clear();
                buildDeferredRowKeys.clear();
                return;
            }
            this.building = building;
            this.lastIndexedRowKey = null;
            buildRemovedRowKeys.clear();
            buildDeferredRowKeys.clear();
        } finally {
            txStatesLock.unlock();
        }
    }

    @Override
    public boolean isBuilding() {
        return building;
    }

    /** Must be called with txStatesLock held. */
    protected final boolean isBuildingLocked() {
        return building;
    }

    /** Must be called with txStatesLock held. */
    protected final Long getLastIndexedRowKeyLocked() {
        return lastIndexedRowKey;
    }

    @Override
    public void setLastIndexedRowKey(Long rowKey) {
        txStatesLock.lock();
        try {
            if (closed || !building) {
                this.lastIndexedRowKey = null;
                return;
            }
            // A deferred row is not part of the completed prefix. Never let
            // the pagination watermark pass the lowest incomplete deferred row,
            // otherwise tail queries/prechecks would skip it.
            if (rowKey != null && !buildDeferredRowKeys.isEmpty()) {
                long minDeferred = minBuildDeferredRowKeyLocked();
                if (rowKey.longValue() >= minDeferred) {
                    if (minDeferred <= 0L) {
                        rowKey = null;
                    } else {
                        rowKey = Long.valueOf(minDeferred - 1);
                    }
                }
            }
            this.lastIndexedRowKey = rowKey;
        } finally {
            txStatesLock.unlock();
        }
    }

    /** Must be called with txStatesLock held. */
    private long minBuildDeferredRowKeyLocked() {
        long min = Long.MAX_VALUE;
        for (Long key : buildDeferredRowKeys.keySet()) {
            if (key != null && key.longValue() < min) {
                min = key.longValue();
            }
        }
        return min;
    }

    @Override
    public Long getLastIndexedRowKey() {
        txStatesLock.lock();
        try {
            return lastIndexedRowKey;
        } finally {
            txStatesLock.unlock();
        }
    }

    @Override
    public boolean isClosed() {
        return closed;
    }

    /**
     * Primary scan over rows after the last row already added by the async
     * index rebuilder. Used by find() to merge the not-yet-indexed tail so
     * queries during index build see the complete result.
     */
    protected Cursor findBuildingTail(ServerSession session) {
        return findBuildingTail(session, lastIndexedRowKey);
    }

    protected Cursor findBuildingTail(ServerSession session, Long last) {
        Row from = null;
        if (last != null) {
            from = table.getTemplateRow();
            from.setKey(last.longValue() + 1);
        }
        return table.getScanIndex(session).find(session, from, null);
    }

    /**
     * During an online build, check the not-yet-indexed committed tail for a
     * row owning the given key (excluding excludeRowKey). Used to enforce
     * unique constraints before the builder reaches those rows; the scan runs
     * with alter suppression so it cannot recurse into layout conversion or
     * acquire the layout lock while the index lock is held.
     */
    protected final boolean buildingTailHasKey(ServerSession session, Value key,
            long excludeRowKey) {
        if (!building || session == null || key == null) {
            return false;
        }
        Table.LayoutLease lease = null;
        try {
            // Pin the table layout while replaying rows so column bindings and
            // layoutVersion stay consistent with the index column positions.
            lease = table.acquireLayoutLease(session);
            int layoutVersion = table.getVersion();
            if (!building) {
                return false;
            }
            return buildingTailHasKeyPinned(session, key, excludeRowKey, layoutVersion);
        } finally {
            if (lease != null) {
                table.releaseLayoutLease(lease);
            }
        }
    }

    /**
     * Tail uniqueness check body for a caller that already holds the table
     * layout lease and captured its version. The caller must keep the lease
     * until every key of the same snapshot was checked so a concurrent CHANGE
     * TYPE rekey cannot change the logical key type between the overlay
     * snapshot and the tail scan.
     */
    protected final boolean buildingTailHasKeyPinned(ServerSession session, Value key,
            long excludeRowKey, int layoutVersion) {
        if (!building || session == null || key == null) {
            return false;
        }
        // Suppress layout materialization during the tail scan: converting
        // a row calls updateSecondaryIndexKeys -> index.add -> this tail
        // precheck again, which would recurse. Rows are replayed logically
        // by getCommittedRowForBuild instead of read via the physical row.
        table.beginAlterSuppression();
        try {
            Cursor tail = findBuildingTail(session);
            while (tail.next()) {
                Row r = tail.get();
                if (r == null || r.getKey() == excludeRowKey) {
                    continue;
                }
                long rowKey = r.getKey();
                // Never extract the key from the physical row: during a
                // lazy layout change the stored row may still have an older
                // layout (and/or be a locked snapshot). Replay the alter
                // history up to the pinned layout version under suppression.
                BuildRowResult buildRow = getCommittedRowForBuild(session, rowKey,
                        layoutVersion);
                if (buildRow.deferred) {
                    // The row cannot be classified yet. Keep it deferred and
                    // conservatively treat it as a possible conflict instead
                    // of reporting "no conflict" and bypassing uniqueness.
                    addBuildDeferredRowKey(rowKey);
                    return true;
                }
                Row logical = buildRow.row;
                if (logical == null || logical.getColumns() == null) {
                    continue;
                }
                Value rowKeyValue = getIndexKey(logical);
                if (rowKeyValue != null && key.equals(rowKeyValue)) {
                    return true;
                }
            }
        } finally {
            table.endAlterSuppression();
        }
        return false;
    }

    protected boolean indexKeyMatchesRow(Value queryKey, Row row) {
        if (row == null) {
            return false;
        }
        Value rowKey = getIndexKey(row);
        return rowKey != null && queryKey.equals(rowKey);
    }

    /**
     * Extract the indexed key from a row returned by getRow() for a read/probe.
     * The physical row may still carry an older layout (lazy ADD/DROP/CHANGE
     * TYPE), so replay the logical layout before extracting the key. Returns
     * null when the indexed column itself is still deferred (unknown key).
     */
    protected final Value getRowKeyForRead(ServerSession session, Row row) {
        if (row == null) {
            return null;
        }
        if (canReadRowKeyWithoutReplay(row)) {
            return getIndexKey(row);
        }
        if (session == null) {
            // Without a session the alter history cannot be replayed. Fail
            // closed instead of reading the physical row with a possibly older
            // layout (which could bind the indexed column to a wrong slot).
            return null;
        }
        try {
            int layoutVersion = table.getVersion();
            Column.AlterValidationContext context = new Column.AlterValidationContext(session);
            context.setTargetColumnCount(table,
                    table.getColumns() == null ? 0 : table.getColumns().length);
            BitSet deferredSlots = new BitSet();
            Value[] logical = table.getRowValuesForBuild(session, row, layoutVersion, context,
                    deferredSlots);
            if (logical == null) {
                return null;
            }
            int indexColumnId = getIndexColumnId();
            if (indexColumnId < 0) {
                return getIndexKey(logical);
            }
            if (indexColumnId >= logical.length || deferredSlots.get(indexColumnId)) {
                return null;
            }
            return getIndexKey(logical);
        } catch (RuntimeException ignore) {
            // Layout replay failed (for example malformed/incomplete alter
            // history). Never fall back to the physical row: it may still carry
            // an older layout and reading the indexed column id from it can
            // return the wrong column or row. Fail closed.
            return null;
        }
    }

    /**
     * Whether the physical row columns are guaranteed to match the current
     * table layout so the indexed key can be read directly without alter
     * history replay. Only two cases are authoritative: no ALTER ever
     * happened (version 0), or the per-row recorded layout version is exactly
     * the current table version and the row is not an active-transaction
     * snapshot (whose visible columns may predate a lazy layout conversion).
     */
    private boolean canReadRowKeyWithoutReplay(Row row) {
        int version = table.getVersion();
        if (version <= 0) {
            return true;
        }
        Lock lock = row.getLock();
        if (lock != null && !lock.isPageLock()) {
            return false;
        }
        return table.isRowLayoutRecordedCurrent(row.getKey(), version);
    }

    protected final boolean indexKeyMatchesRowForRead(ServerSession session, Value queryKey,
            Row row) {
        if (queryKey == null || row == null) {
            return false;
        }
        Value rowKey = getRowKeyForRead(session, row);
        return rowKey != null && queryKey.equals(rowKey);
    }

    protected void checkSearchKey(SearchRow first, SearchRow last) {
        if (first == null || last == null) {
            throw DbException.getInternalError();
        }
        if (first != last) {
            Value firstKey = getIndexKey(first);
            Value lastKey = getIndexKey(last);
            if (firstKey == null || lastKey == null) {
                if (firstKey != lastKey) {
                    throw DbException.getInternalError();
                }
            } else if (!firstKey.equals(lastKey)) {
                throw DbException.getInternalError();
            }
        }
    }

    // ------------------------------------------------------------------
    // Pending transaction state / savepoint rollback infrastructure
    // ------------------------------------------------------------------

    protected static final class HashMutation {
        static final class KeyState {
            final Value value;
            final int type;

            KeyState(Value value, int type) {
                this.value = value;
                this.type = type;
            }
        }

        final int type;
        final Value key;
        final long rowKey;
        final long sequence;
        // Ordered key history across chained CHANGE TYPE rekeys. Each forward
        // rekey pushes the converted key; a rollback rekey pops back to the
        // previous matching edge instead of reverse-converting a lossy key.
        // This distinguishes a single DDL failure rollback (restore the most
        // recent source key) from sequential transaction rollback of several
        // DDLs (each rollback walks one edge back to the original key).
        final ArrayList<KeyState> keyHistory;

        HashMutation(int type, Value key, long rowKey, long sequence, int keyType) {
            this(type, key, rowKey, sequence, newKeyHistory(key, keyType));
        }

        HashMutation(int type, Value key, long rowKey, long sequence,
                ArrayList<KeyState> keyHistory) {
            this.type = type;
            this.key = key;
            this.rowKey = rowKey;
            this.sequence = sequence;
            this.keyHistory = keyHistory;
        }

        private static ArrayList<KeyState> newKeyHistory(Value key, int keyType) {
            ArrayList<KeyState> history = new ArrayList<>(1);
            history.add(new KeyState(key, keyType));
            return history;
        }
    }

    protected static final class HashTxState {
        final Transaction transaction;
        final ArrayList<HashMutation> ops = new ArrayList<>();
        final Object overlay;
        Transaction.SavepointRollbackListener listener;
        Runnable commitListener;
        Runnable commitRollbackListener;
        // Commit phase: prepared between the apply listener phase and the
        // publish phase (or for the legacy direct commit path), then published
        // while the index publish lock is held and the commit timestamp is
        // about to be assigned.
        boolean publishPrepared;
        boolean published;
        Object commitPlan;
        // Undo snapshot of the committed base mutation, valid between the
        // commit listener's apply phase and transaction finalization. If a
        // later commit listener fails, AOTransaction invokes the rollback
        // listener which restores this snapshot.
        Object commitUndo;
        // HashIndex.rekeyEpoch observed when the unique build tail precheck
        // snapshotted this transaction's overlay (-1 when no precheck ran).
        long precheckRekeyEpoch = -1L;
        volatile boolean completed;

        HashTxState(Transaction transaction, Object overlay) {
            this.transaction = transaction;
            this.overlay = overlay;
        }
    }

    private final class HashUndoLock extends Lock {
        private final HashTxState state;
        private final int undoIndex;

        HashUndoLock(HashTxState state, int undoIndex) {
            this.state = state;
            this.undoIndex = undoIndex;
        }

        @Override
        public String getLockType() {
            return "HashIndexUndo";
        }

        @Override
        public void unlock(InternalSession oldSession, boolean succeeded,
                InternalSession newSession) {
            try {
                if (succeeded) {
                    commitTxState(state);
                } else {
                    rollbackTxState(state, undoIndex);
                }
            } finally {
                super.unlock(oldSession, succeeded, newSession);
            }
        }
    }

    /**
     * Must be called with txStatesLock held.
     */
    protected final HashTxState getOrCreateTxStateLocked(Transaction transaction,
            Supplier<Object> overlayFactory) {
        HashTxState state = txStates.get(transaction);
        if (state != null && !state.completed) {
            return state;
        }
        if (state != null) {
            txStates.remove(transaction, state);
        }
        state = new HashTxState(transaction, overlayFactory.get());
        final HashTxState newState = state;
        newState.listener = new Transaction.SavepointRollbackListener() {
            @Override
            public void onRollbackToSavepoint(int savepointToken, int toUndoLogId) {
                rollbackToSideEffectBoundary(newState, -1L);
            }

            @Override
            public void onRollbackToSavepoint(int savepointToken, int toUndoLogId,
                    long sideEffectSequence) {
                rollbackToSideEffectBoundary(newState, sideEffectSequence);
            }
        };
        Transaction.CommitPublisher publisher = new Transaction.CommitPublisher() {
            @Override
            public long getPublishLockOrder() {
                return HashIndex.this.getPublishLockOrder();
            }

            @Override
            public void lockPublish() {
                txStatesLock.lock();
            }

            @Override
            public void unlockPublish() {
                txStatesLock.unlock();
            }

            @Override
            public void run() {
                prepareCommitState(newState);
            }

            @Override
            public void validatePublish() {
                validateCommitPublish(newState);
            }

            @Override
            public void publish() {
                publishCommitState(newState);
            }

            @Override
            public void completePublish() {
                completeCommitPublish(newState);
            }

            @Override
            public void finalizePublish() {
                finalizeCommitPublish(newState);
            }
        };
        newState.commitListener = publisher;
        newState.commitRollbackListener = () -> rollbackCommitTxState(newState);
        txStates.put(transaction, state);
        transaction.addSavepointRollbackListener(newState.listener);
        transaction.addCommitPublisher(publisher, newState.commitRollbackListener);
        return state;
    }

    protected final long getPublishLockOrder() {
        long tableId = table == null ? 0L : table.getId();
        return (tableId << 32) | (getId() & 0xffffffffL);
    }

    protected final HashTxState getOrCreateTxState(Transaction transaction,
            Supplier<Object> overlayFactory) {
        txStatesLock.lock();
        try {
            return getOrCreateTxStateLocked(transaction, overlayFactory);
        } finally {
            txStatesLock.unlock();
        }
    }

    protected final HashTxState peekTxState(ServerSession session) {
        if (session == null) {
            return null;
        }
        Transaction transaction = session.peekTransaction();
        if (transaction == null) {
            return null;
        }
        txStatesLock.lock();
        try {
            HashTxState state = txStates.get(transaction);
            return state != null && !state.completed ? state : null;
        } finally {
            txStatesLock.unlock();
        }
    }

    protected final HashTxState getTxStateLocked(Transaction transaction) {
        HashTxState state = txStates.get(transaction);
        return state != null && !state.completed ? state : null;
    }

    /**
     * Must be called with txStatesLock held and with a live (non-completed)
     * state belonging to the current transaction.
     */
    protected final void recordMutation(ServerSession session, HashTxState state, int type,
            Value key, long rowKey) {
        if (state.completed || txStates.get(state.transaction) != state) {
            throw DbException.getInternalError(
                    "Hash index transaction state was cleared during mutation for " + getName());
        }
        Transaction transaction = state.transaction;
        long sequence = transaction.nextSideEffectSequence();
        int undoIndex = state.ops.size();
        HashMutation mutation = new HashMutation(type, key, rowKey, sequence,
                getStoredKeyTypeForMutation(key));
        state.ops.add(mutation);
        applyMutationToOverlay(state, mutation);
        HashUndoLock lock = new HashUndoLock(state, undoIndex);
        try {
            lock.lockFast(transaction, null, null);
        } catch (RuntimeException e) {
            try {
                session.removeLock(lock);
            } catch (RuntimeException ignore) {
            }
            boolean completed = rollbackTxStateLocked(state, undoIndex);
            if (completed) {
                removeListener(state);
            }
            throw e;
        }
    }

    /**
     * Apply/prepare phase of the hash commit listener. Validates the pending
     * overlay against the committed base while keeping the transaction state,
     * reservations and base map untouched: base mutations are only published
     * later by {@link #publishCommitState(HashTxState)} while the publish
     * lock is held and the commit timestamp is about to become visible.
     */
    protected final void prepareCommitState(HashTxState state) {
        if (state.completed || state.publishPrepared) {
            return;
        }
        // Tail validation for online index builds runs outside txStatesLock:
        // scanning the primary tail may need storage/page operations, and must
        // not invert lock order against DML holding page/row locks while
        // waiting for the index lock.
        precheckCommit(state);
        txStatesLock.lock();
        try {
            if (state.completed || state.publishPrepared
                    || txStates.get(state.transaction) != state) {
                return;
            }
            prepareCommitLocked(state);
            state.publishPrepared = true;
        } finally {
            txStatesLock.unlock();
        }
    }

    protected final void validateCommitPublish(HashTxState state) {
        txStatesLock.lock();
        try {
            if (state.completed || state.published) {
                return;
            }
            if (txStates.get(state.transaction) != state) {
                throw DbException.getInternalError(
                        "Hash index commit state was cleared before publish for " + getName());
            }
            validateCommitPublishLocked(state);
        } finally {
            txStatesLock.unlock();
        }
    }

    protected final void publishCommitState(HashTxState state) {
        txStatesLock.lock();
        try {
            if (state.completed || state.published) {
                return;
            }
            publishCommitStateLocked(state);
            state.published = true;
        } finally {
            txStatesLock.unlock();
        }
    }

    /**
     * Called after commitTimestamp was published, while the publish lock is
     * still held: release reservations, wake waiters and remove the completed
     * transaction state. The conditional commit undo is retained on the state
     * so a later commit failure (for example undoLog.commit failing) can still
     * compensate only the base entries still owned by this transaction.
     */
    protected final void completeCommitPublish(HashTxState state) {
        txStatesLock.lock();
        try {
            if (state.completed) {
                return;
            }
            state.completed = true;
            state.publishPrepared = false;
            state.ops.clear();
            state.commitPlan = null;
            clearOverlayStateLocked(state);
            txStates.remove(state.transaction, state);
            wakeTransactionWaiters(state.transaction);
            pruneBaseVersionsLocked();
        } finally {
            txStatesLock.unlock();
        }
    }

    /**
     * Called after the logical undo-log commit succeeded irreversibly and the
     * transaction entered RESULT_COMMITTED. Until this point key reservations
     * stay held so a concurrent transaction cannot claim a key this transaction
     * may still have to roll back on a commit failure.
     */
    protected final void finalizeCommitPublish(HashTxState state) {
        txStatesLock.lock();
        try {
            if (state.commitUndo != null || pendingCommitUndos.containsKey(state)) {
                state.commitUndo = null;
                if (pendingCommitUndos.remove(state) != null)
                    pendingCommitEpoch.incrementAndGet();
            }
            state.ops.clear();
            state.commitPlan = null;
            releaseAllReservationsLocked(state);
            pruneBaseVersionsLocked();
            pruneRekeyStateLocked();
        } finally {
            txStatesLock.unlock();
        }
        wakeTransactionWaiters(state.transaction);
    }

    /**
     * Legacy direct commit entry point used by HashUndoLock and low-level
     * callers when no AOTransaction publish phase is available. It validates,
     * publishes and completes the state atomically under txStatesLock.
     */
    protected final void commitTxState(HashTxState state) {
        if (state.completed) {
            return;
        }
        if (state.published) {
            completeCommitPublish(state);
            finalizeCommitPublish(state);
            removeListener(state);
            return;
        }
        precheckCommit(state);
        RuntimeException failure = null;
        txStatesLock.lock();
        try {
            if (state.completed || txStates.get(state.transaction) != state) {
                return;
            }
            try {
                validateCommitPublishLocked(state);
                publishCommitStateLocked(state);
                state.published = true;
            } catch (RuntimeException e) {
                failure = e;
                rollbackCommitStateLocked(state);
            }
        } finally {
            txStatesLock.unlock();
        }
        if (failure != null) {
            throw failure;
        }
        completeCommitPublish(state);
        finalizeCommitPublish(state);
        removeListener(state);
    }

    /**
     * Must be called with txStatesLock held. Restores any base mutations
     * recorded in commitUndo (conditionally, so later committed changes are
     * preserved) and cleans the active transaction state. Idempotent.
     */
    protected final void rollbackCommitStateLocked(HashTxState state) {
        Object undo = state.commitUndo;
        if (pendingCommitUndos.remove(state) != null) {
            pendingCommitEpoch.incrementAndGet();
            pendingCommitRollbackEpoch.incrementAndGet();
        } else if (undo != null) {
            pendingCommitRollbackEpoch.incrementAndGet();
        }
        if (undo != null) {
            restoreCommitUndoLocked(state, undo);
            state.commitUndo = null;
        }
        state.completed = true;
        state.publishPrepared = false;
        state.published = false;
        state.ops.clear();
        state.commitPlan = null;
        clearOverlayStateLocked(state);
        releaseAllReservationsLocked(state);
        txStates.remove(state.transaction, state);
        wakeTransactionWaiters(state.transaction);
        pruneBaseVersionsLocked();
    }

    /**
     * Commit listener rollback callback registered through
     * Transaction.addCommitPublisher(publisher, rollback). It is safe to call
     * even if the apply/publish callback threw before mutating anything, safe
     * after the state completed publication, and safe to call more than once.
     */
    protected final void rollbackCommitTxState(HashTxState state) {
        boolean removed = false;
        txStatesLock.lock();
        try {
            Object undo = state.commitUndo;
            boolean active = !state.completed || state.publishPrepared || state.published
                    || txStates.get(state.transaction) == state;
            if (undo == null && !active) {
                return;
            }
            rollbackCommitStateLocked(state);
            removed = true;
        } finally {
            txStatesLock.unlock();
        }
        if (removed) {
            removeListener(state);
            wakeTransactionWaiters(state.transaction);
        }
    }

    /**
     * Optional commit validation hook invoked before acquiring txStatesLock.
     * Implementations may snapshot state under the lock, release it, and run
     * read-only validation; the final commit still rechecks base/reservations
     * under the lock.
     */
    protected void precheckCommit(HashTxState state) {
    }

    protected final void rollbackTxState(HashTxState state, int undoIndex) {
        boolean completed;
        txStatesLock.lock();
        try {
            completed = rollbackTxStateLocked(state, undoIndex);
        } finally {
            txStatesLock.unlock();
        }
        if (completed) {
            removeListener(state);
        }
    }

    protected final boolean rollbackTxStateLocked(HashTxState state, int undoIndex) {
        if (state.completed || txStates.get(state.transaction) != state) {
            return false;
        }
        if (state.ops.size() > undoIndex) {
            for (int i = state.ops.size() - 1; i >= undoIndex; i--) {
                state.ops.remove(i);
            }
            rebuildOverlayLocked(state);
            releaseUnusedReservationsLocked(state);
        }
        if (state.ops.isEmpty()) {
            clearOverlayStateLocked(state);
            releaseAllReservationsLocked(state);
            state.completed = true;
            txStates.remove(state.transaction, state);
            wakeTransactionWaiters(state.transaction);
            return true;
        }
        return false;
    }

    private void rollbackToSideEffectBoundary(HashTxState state, long sideEffectBoundary) {
        boolean completed = false;
        txStatesLock.lock();
        try {
            if (state.completed || txStates.get(state.transaction) != state) {
                return;
            }
            boolean changed = false;
            int i = state.ops.size() - 1;
            while (i >= 0 && state.ops.get(i).sequence > sideEffectBoundary) {
                state.ops.remove(i);
                changed = true;
                i--;
            }
            if (changed) {
                rebuildOverlayLocked(state);
                releaseUnusedReservationsLocked(state);
            }
            if (state.ops.isEmpty()) {
                clearOverlayStateLocked(state);
                releaseAllReservationsLocked(state);
                state.completed = true;
                txStates.remove(state.transaction, state);
                wakeTransactionWaiters(state.transaction);
                completed = true;
            }
        } finally {
            txStatesLock.unlock();
        }
        if (completed) {
            removeListener(state);
        }
    }

    private void removeListener(HashTxState state) {
        try {
            if (state.transaction != null) {
                if (state.listener != null) {
                    state.transaction.removeSavepointRollbackListener(state.listener);
                }
                if (state.commitListener != null) {
                    state.transaction.removeCommitListener(state.commitListener);
                }
            }
        } catch (Throwable ignore) {
            // transaction may already be closed
        }
    }

    /**
     * Prune completed entries only. Active transaction states must never be
     * silently discarded here; truncate/remove/rekey coordinate explicitly.
     */
    protected final void clearAllTxStates() {
        ArrayList<HashTxState> removed = null;
        txStatesLock.lock();
        try {
            Iterator<Map.Entry<Transaction, HashTxState>> it = txStates.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<Transaction, HashTxState> entry = it.next();
                HashTxState state = entry.getValue();
                Transaction t = entry.getKey();
                if (state.completed || (t != null && t.isClosed())) {
                    if (!state.completed) {
                        state.completed = true;
                        state.publishPrepared = false;
                        state.published = false;
                        state.ops.clear();
                        state.commitPlan = null;
                        clearOverlayStateLocked(state);
                        releaseAllReservationsLocked(state);
                    }
                    it.remove();
                    if (removed == null) {
                        removed = new ArrayList<>(2);
                    }
                    removed.add(state);
                }
            }
        } finally {
            txStatesLock.unlock();
        }
        if (removed != null) {
            for (int i = 0; i < removed.size(); i++) {
                HashTxState state = removed.get(i);
                removeListener(state);
                wakeTransactionWaiters(state.transaction);
            }
        }
        txStatesLock.lock();
        try {
            pruneBaseVersionsLocked();
            pruneRekeyStateLocked();
        } finally {
            txStatesLock.unlock();
        }
    }

    private void closeInternal() {
        ArrayList<HashTxState> states;
        txStatesLock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            building = false;
            lastIndexedRowKey = null;
            rows.clear();
            indexedRowKeys.clear();
            buildRemovedRowKeys.clear();
            buildDeferredRowKeys.clear();
            clearBaseVersionsLocked();
            clearRekeyStateLocked();
            HashSet<HashTxState> detached = new HashSet<>();
            // A published commit that has not finalized yet is no longer in
            // txStates but still owns a conditional commitUndo over the base
            // maps. Closing clears the base maps, so neutralize that undo and
            // mark the state completed; otherwise a later commit failure would
            // restore dropped base entries into a closed index.
            for (HashTxState pending : pendingCommitUndos.keySet()) {
                if (pending == null) {
                    continue;
                }
                pending.commitUndo = null;
                pending.completed = true;
                pending.publishPrepared = false;
                pending.published = false;
                pending.ops.clear();
                pending.commitPlan = null;
                clearOverlayStateLocked(pending);
                releaseAllReservationsLocked(pending);
                detached.add(pending);
            }
            pendingCommitUndos.clear();
            states = new ArrayList<>(txStates.values());
            txStates.clear();
            for (int i = 0; i < states.size(); i++) {
                HashTxState state = states.get(i);
                if (!state.completed) {
                    state.completed = true;
                    state.publishPrepared = false;
                    state.published = false;
                    state.ops.clear();
                    state.commitPlan = null;
                    clearOverlayStateLocked(state);
                    releaseAllReservationsLocked(state);
                }
                if (state.commitUndo != null) {
                    state.commitUndo = null;
                }
                detached.remove(state);
            }
            states.addAll(detached);
            clearAllReservationsLocked();
        } finally {
            txStatesLock.unlock();
        }
        for (int i = 0; i < states.size(); i++) {
            removeListener(states.get(i));
            wakeTransactionWaiters(states.get(i).transaction);
        }
    }

    // Subclass overlay operations. All callers hold txStatesLock.
    protected abstract void applyMutationToOverlay(HashTxState state, HashMutation mutation);

    protected abstract void rebuildOverlayLocked(HashTxState state);

    /** Validate/prepare the pending overlay without mutating the base map. */
    protected abstract void prepareCommitLocked(HashTxState state);

    /** Re-validate the commit plan under all publish locks. */
    protected abstract void validateCommitPublishLocked(HashTxState state);

    /** Apply the validated commit plan; record conditional undo in commitUndo. */
    protected abstract void publishCommitStateLocked(HashTxState state);

    protected abstract void restoreCommitUndoLocked(HashTxState state, Object undo);

    protected abstract boolean addForBuild(ServerSession session, Row row,
            AsyncResultHandler<Integer> handler);

    protected abstract void clearOverlayStateLocked(HashTxState state);

    protected abstract void releaseUnusedReservationsLocked(HashTxState state);

    protected abstract void releaseAllReservationsLocked(HashTxState state);

    protected abstract void clearAllReservationsLocked();

    public abstract boolean ownsRowKey(ServerSession session, Value key, long rowKey);

    /** Must be called with txStatesLock held. */
    protected final long nextKeyBaseVersionLocked(Value key) {
        if (key == null) {
            key = ValueNull.INSTANCE;
        }
        if (pendingCommitUndos.isEmpty()) {
            // No pending conditionally-restorable commit needs this history.
            keyBaseVersions.remove(key);
            return 0L;
        }
        Long current = keyBaseVersions.get(key);
        long next = (current == null ? 0L : current.longValue()) + 1L;
        keyBaseVersions.put(key, Long.valueOf(next));
        return next;
    }

    /** Must be called with txStatesLock held. */
    protected final long nextRowBaseVersionLocked(long rowKey) {
        Long boxed = Long.valueOf(rowKey);
        if (pendingCommitUndos.isEmpty()) {
            rowBaseVersions.remove(boxed);
            return 0L;
        }
        Long current = rowBaseVersions.get(boxed);
        long next = (current == null ? 0L : current.longValue()) + 1L;
        rowBaseVersions.put(boxed, Long.valueOf(next));
        return next;
    }

    protected final long currentKeyBaseVersionLocked(Value key) {
        if (key == null) {
            key = ValueNull.INSTANCE;
        }
        Long current = keyBaseVersions.get(key);
        return current == null ? 0L : current.longValue();
    }

    protected final long currentRowBaseVersionLocked(long rowKey) {
        Long current = rowBaseVersions.get(Long.valueOf(rowKey));
        return current == null ? 0L : current.longValue();
    }

    protected final void clearBaseVersionsLocked() {
        keyBaseVersions.clear();
        rowBaseVersions.clear();
    }

    /** Must be called with txStatesLock held. */
    protected final void setCommitUndoLocked(HashTxState state, Object undo) {
        state.commitUndo = undo;
        if (undo != null) {
            if (pendingCommitUndos.put(state, Boolean.TRUE) == null)
                pendingCommitEpoch.incrementAndGet();
        } else {
            if (pendingCommitUndos.remove(state) != null)
                pendingCommitEpoch.incrementAndGet();
        }
    }

    public long getPendingCommitEpoch() {
        return pendingCommitEpoch.get();
    }

    public long getPendingCommitRollbackEpoch() {
        return pendingCommitRollbackEpoch.get();
    }

    /**
     * Must be called with txStatesLock held. Base versions are only required
     * while some published commit still holds a conditional commitUndo.
     */
    protected final void pruneBaseVersionsLocked() {
        if (pendingCommitUndos.isEmpty()) {
            clearBaseVersionsLocked();
        }
    }

    /**
     * Rekey must not discard or reinterpret base maps/version history while a
     * published hash commit still carries a conditional commitUndo. Such a
     * state was already removed from txStates by completeCommitPublish and
     * only waits for its logical undo-log commit to finish (or roll back and
     * restore the base entries). Let the caller fail with a retryable lock
     * timeout; the DDL layout gate can wait for the published transaction
     * instead. Must be called with txStatesLock held.
     */
    protected final void checkRekeyAllowedLocked() {
        if (!pendingCommitUndos.isEmpty()) {
            throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                    "hash index " + getName(),
                    "a published transaction commit is still pending its undo-log commit");
        }
    }

    /**
     * Retryable fail-closed error used by rekey/commit cross-checks when the
     * committed base maps, reverse mappings or published commit state changed
     * underneath an operation that must observe one consistent snapshot.
     */
    protected final DbException getHashRetryException(String detail) {
        return DbException.get(ErrorCode.LOCK_TIMEOUT_1, "hash index " + getName(), detail);
    }

    /**
     * Snapshot of states whose published base mutation still carries a
     * conditional commitUndo. Must be called with txStatesLock held.
     */
    protected final ArrayList<HashTxState> getPendingCommitUndoStatesLocked() {
        return new ArrayList<>(pendingCommitUndos.keySet());
    }

    /**
     * Clear base-version history after a rekey/restore only when no pending
     * published commitUndo still needs it. Must be called with txStatesLock
     * held.
     */
    protected final void clearBaseVersionsAfterRekeyLocked() {
        if (pendingCommitUndos.isEmpty()) {
            clearBaseVersionsLocked();
        }
    }

    /** Must be called with txStatesLock held. */
    protected final void advanceRekeyEpochLocked() {
        rekeyEpoch++;
    }

    /**
     * Must be called with txStatesLock held. Rejects a commit whose unique
     * build tail precheck ran before a CHANGE TYPE rekey changed the key
     * type/layout, so the precheck result can no longer prove the pending
     * overlay keys do not conflict with the not-yet-indexed tail.
     */
    protected final void checkPrecheckRekeyEpochLocked(HashTxState state) {
        if (state.precheckRekeyEpoch >= 0 && state.precheckRekeyEpoch != rekeyEpoch) {
            throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                    "hash index " + getName(),
                    "table layout key type changed after unique precheck; retry commit");
        }
    }

    /**
     * True while some published hash commit still holds a conditionally
     * restorable commitUndo (undoLog.commit not finalized yet). Exposed so DDL
     * layout gates can wait for published-uncommitted transactions.
     */
    public final boolean hasPendingCommitUndos() {
        txStatesLock.lock();
        try {
            return !pendingCommitUndos.isEmpty();
        } finally {
            txStatesLock.unlock();
        }
    }

    /**
     * True when the row was dropped from the committed base by a forward
     * CHANGE TYPE rekey and is only waiting for the outermost rollback to
     * restore its pre-change key.
     */
    public boolean isRekeyDroppedRowKey(long rowKey) {
        return false;
    }

    /**
     * Returns the source layout version for a currently dropped row marker, or
     * null when the row is not marked as dropped by a forward rekey.
     */
    public Integer getRekeyDroppedSourceLayoutVersion(long rowKey) {
        return null;
    }

    protected static final class DroppedKeyInfo {
        final Value baseKey;
        final long sourceColumnIdentity;
        final int sourceLayoutVersion;
        final Transaction owner;

        DroppedKeyInfo(Value baseKey, long sourceColumnIdentity, int sourceLayoutVersion,
                Transaction owner) {
            this.baseKey = baseKey;
            this.sourceColumnIdentity = sourceColumnIdentity;
            this.sourceLayoutVersion = sourceLayoutVersion;
            this.owner = owner;
        }
    }

    protected static boolean droppedOwnerCommitted(Transaction owner) {
        if (owner == null)
            return false;
        try {
            return owner.isClosed() && owner.getStatus(-1) >= 0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // Online build / rekey coordination helpers
    // ------------------------------------------------------------------

    protected static final class BuildRowResult {
        final Row row;
        final boolean deferred;

        BuildRowResult(Row row, boolean deferred) {
            this.row = row;
            this.deferred = deferred;
        }
    }

    private static final BuildRowResult BUILD_ROW_ABSENT = new BuildRowResult(null, false);
    private static final BuildRowResult BUILD_ROW_DEFERRED = new BuildRowResult(null, true);

    protected final BuildRowResult getCommittedRowForBuild(ServerSession session, long rowKey,
            int layoutVersion) {
        if (session == null) {
            // Low-level callers (for example direct index.find(null, ...))
            // have no session for alter-history replay. Only return the row
            // when its physical columns are known to match the pinned layout;
            // otherwise report deferred so the caller skips/defer-validates it
            // instead of extracting a key from an older layout.
            table.beginAlterSuppression();
            try {
                Row row = table.getRow(null, rowKey);
                if (row == null || row.getColumns() == null) {
                    return BUILD_ROW_ABSENT;
                }
                if (layoutVersion <= 0
                        || table.isRowLayoutRecordedCurrent(rowKey, layoutVersion)) {
                    return new BuildRowResult(row, false);
                }
                return BUILD_ROW_DEFERRED;
            } catch (RuntimeException e) {
                return BUILD_ROW_ABSENT;
            } finally {
                table.endAlterSuppression();
            }
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            BuildRowResult result = readCommittedRowForBuild(session, rowKey, layoutVersion);
            if (!result.deferred) {
                return result;
            }
            if (attempt == 0 && table.materializeRowForBuild(session, rowKey)) {
                continue;
            }
            return BUILD_ROW_DEFERRED;
        }
        return BUILD_ROW_DEFERRED;
    }

    private BuildRowResult readCommittedRowForBuild(ServerSession session, long rowKey,
            int layoutVersion) {
        // Read the MVCC visible row under alter suppression, then replay the
        // alter history up to the captured layout version without mutating or
        // relocating to the live page row (an uncommitted update must not leak
        // its live value into the build). This keeps the column
        // positions/types consistent with the index binding even when another
        // DDL (DROP/ADD/CHANGE TYPE) is pending.
        table.beginAlterSuppression();
        try {
            Row row = table.getRow(session, rowKey);
            if (row == null || row.getColumns() == null) {
                return BUILD_ROW_ABSENT;
            }
            Column.AlterValidationContext context = new Column.AlterValidationContext(session);
            context.setTargetColumnCount(table, table.getColumns() == null ? 0
                    : table.getColumns().length);
            BitSet deferredSlots = new BitSet();
            Value[] logical = table.getRowValuesForBuild(session, row, layoutVersion, context,
                    deferredSlots);
            if (logical == null) {
                return BUILD_ROW_ABSENT;
            }
            int targetColumnCount = table.getColumns() == null ? 0
                    : table.getColumns().length;
            if (context.isDeferred() && logical.length != targetColumnCount) {
                return BUILD_ROW_DEFERRED;
            }
            int indexColumnId = getIndexColumnId();
            if (indexColumnId >= 0 && indexColumnId < logical.length
                    && deferredSlots.get(indexColumnId)) {
                return BUILD_ROW_DEFERRED;
            }
            return new BuildRowResult(new Row(rowKey, logical), false);
        } finally {
            table.endAlterSuppression();
        }
    }

    protected final void addBuildDeferredRowKey(long rowKey) {
        txStatesLock.lock();
        try {
            if (closed || !building) {
                return;
            }
            buildDeferredRowKeys.put(Long.valueOf(rowKey), Boolean.TRUE);
            // Keep the completed-prefix watermark strictly before this row so
            // tail queries and uniqueness prechecks keep covering it.
            Long last = lastIndexedRowKey;
            if (last != null && last.longValue() >= rowKey) {
                if (rowKey <= 0L) {
                    lastIndexedRowKey = null;
                } else {
                    lastIndexedRowKey = Long.valueOf(rowKey - 1);
                }
            }
        } finally {
            txStatesLock.unlock();
        }
    }

    protected final void clearBuildDeferredRowKey(long rowKey) {
        txStatesLock.lock();
        try {
            buildDeferredRowKeys.remove(Long.valueOf(rowKey));
        } finally {
            txStatesLock.unlock();
        }
    }

    /**
     * Snapshot the deferred row keys without clearing them. A key is removed
     * only once its build add actually completes (or reports the row absent),
     * so the watermark and tail coverage never transiently lose a deferred row
     * while the rebuilder is retrying them.
     */
    public final long[] snapshotBuildDeferredRowKeys() {
        txStatesLock.lock();
        try {
            if (buildDeferredRowKeys.isEmpty()) {
                return new long[0];
            }
            long[] keys = new long[buildDeferredRowKeys.size()];
            int i = 0;
            for (Long key : buildDeferredRowKeys.keySet()) {
                keys[i++] = key.longValue();
            }
            return keys;
        } finally {
            txStatesLock.unlock();
        }
    }

    public final long[] takeBuildDeferredRowKeys() {
        txStatesLock.lock();
        try {
            if (buildDeferredRowKeys.isEmpty()) {
                return new long[0];
            }
            long[] keys = new long[buildDeferredRowKeys.size()];
            int i = 0;
            for (Long key : buildDeferredRowKeys.keySet()) {
                keys[i++] = key.longValue();
            }
            buildDeferredRowKeys.clear();
            return keys;
        } finally {
            txStatesLock.unlock();
        }
    }

    public final boolean hasBuildDeferredRowKeys() {
        return building && !buildDeferredRowKeys.isEmpty();
    }

    /**
     * Entry point used by IndexRebuilder. Unlike a direct non-transactional
     * add(), a rebuild add must never fall back to the direct mutation path
     * after TRUNCATE cancelled the build.
     */
    public final boolean addForRebuilder(ServerSession session, Row row,
            AsyncResultHandler<Integer> handler) {
        if (closed || !isBuilding()) {
            onComplete(handler);
            return false;
        }
        return addForBuild(session, row, handler);
    }

    protected final boolean isBuildTombstoned(long rowKey) {
        return building && buildRemovedRowKeys.containsKey(rowKey);
    }

    protected final void addBuildTombstone(long rowKey) {
        if (building) {
            buildRemovedRowKeys.put(Long.valueOf(rowKey), Boolean.TRUE);
        }
    }

    protected final void clearBuildTombstone(long rowKey) {
        if (building) {
            buildRemovedRowKeys.remove(Long.valueOf(rowKey));
        }
    }

    protected final boolean snapshotBuildTombstone(long rowKey) {
        return buildRemovedRowKeys.containsKey(Long.valueOf(rowKey));
    }

    protected final void restoreBuildTombstone(long rowKey, boolean present) {
        if (!building) {
            return;
        }
        Long boxed = Long.valueOf(rowKey);
        if (present) {
            buildRemovedRowKeys.put(boxed, Boolean.TRUE);
        } else {
            buildRemovedRowKeys.remove(boxed);
        }
    }

    protected final Value indexedKeyOfRow(long rowKey) {
        return indexedRowKeys.get(Long.valueOf(rowKey));
    }

    protected final void putIndexedRowKey(long rowKey, Value key) {
        indexedRowKeys.put(Long.valueOf(rowKey), key);
    }

    protected final void removeIndexedRowKey(long rowKey, Value key) {
        indexedRowKeys.remove(Long.valueOf(rowKey), key);
    }

    /**
     * Validate a CHANGE TYPE rekey without mutating the index. Throws on
     * conversion errors or committed-key collisions.
     */
    public final void validateRekeyForChangeType(Column sourceColumn, Column targetColumn,
            Map<Long, Value> visibleKeys, long ownerTransactionId, boolean rollback,
            int sourceLayoutVersion) {
        txStatesLock.lock();
        try {
            if (closed) {
                return;
            }
            prepareRekey0(sourceColumn, targetColumn, visibleKeys, false, ownerTransactionId,
                    rollback, sourceLayoutVersion);
        } finally {
            txStatesLock.unlock();
        }
    }

    public final void validateRekeyForChangeType(Column sourceColumn, Column targetColumn,
            Map<Long, Value> visibleKeys, long ownerTransactionId, boolean rollback) {
        validateRekeyForChangeType(sourceColumn, targetColumn, visibleKeys, ownerTransactionId,
                rollback, 0);
    }

    /**
     * Must be called with txStatesLock held (via lockExclusive()).
     */
    public final Object prepareRekeyLocked(Column sourceColumn, Column targetColumn,
            Map<Long, Value> visibleKeys, boolean mergeMissingVisibleRows,
            long ownerTransactionId, boolean rollback, int sourceLayoutVersion) {
        if (closed) {
            return null;
        }
        return prepareRekey0(sourceColumn, targetColumn, visibleKeys, mergeMissingVisibleRows,
                ownerTransactionId, rollback, sourceLayoutVersion);
    }

    public final Object prepareRekeyLocked(Column sourceColumn, Column targetColumn,
            Map<Long, Value> visibleKeys, boolean mergeMissingVisibleRows,
            long ownerTransactionId, boolean rollback) {
        return prepareRekeyLocked(sourceColumn, targetColumn, visibleKeys, mergeMissingVisibleRows,
                ownerTransactionId, rollback, 0);
    }

    /**
     * Must be called with txStatesLock held (via lockExclusive()).
     */
    public final void applyRekeyPlanLocked(Object plan) {
        if (plan == null || closed) {
            return;
        }
        applyRekeyPlan0(plan);
    }

    /**
     * Snapshot this index's mutable rekey state while lockExclusive() is held,
     * so a multi-index rekey apply failure can be rolled back atomically.
     */
    public final Object captureRekeyUndoLocked() {
        return captureRekeyUndo0();
    }

    /**
     * Must be called with lockExclusive() held and with a snapshot returned by
     * captureRekeyUndoLocked().
     */
    public final void restoreRekeyUndoLocked(Object undo) {
        if (undo != null) {
            restoreRekeyUndo0(undo);
        }
    }

    protected abstract Object prepareRekey0(Column sourceColumn, Column targetColumn,
            Map<Long, Value> visibleKeys, boolean mergeMissingVisibleRows,
            long ownerTransactionId, boolean rollback, int sourceLayoutVersion);

    protected abstract void applyRekeyPlan0(Object plan);

    protected abstract Object captureRekeyUndo0();

    protected abstract void restoreRekeyUndo0(Object undo);

    /**
     * Select a previously recorded key for the target column type. Returns
     * null when no exact old-type key was recorded (for example a mutation
     * created after the forward rekey).
     */
    protected static Value selectStoredRollbackKey(HashMutation op, Column targetColumn) {
        ArrayList<HashMutation.KeyState> history = op.keyHistory;
        if (history == null || history.isEmpty()) {
            return null;
        }
        int size = history.size();
        if (size >= 2) {
            HashMutation.KeyState previous = history.get(size - 2);
            if (keyStateMatches(previous, targetColumn)) {
                return previous.value;
            }
        }
        HashMutation.KeyState top = history.get(size - 1);
        if (keyStateMatches(top, targetColumn)) {
            return top.value;
        }
        for (int i = size - 2; i >= 0; i--) {
            HashMutation.KeyState state = history.get(i);
            if (keyStateMatches(state, targetColumn)) {
                return state.value;
            }
        }
        return null;
    }

    private static boolean keyStateMatches(HashMutation.KeyState state, Column targetColumn) {
        if (state == null) {
            return false;
        }
        if (state.type == targetColumn.getType()) {
            return true;
        }
        return state.value == null || state.value == ValueNull.INSTANCE;
    }

    /**
     * Convert a pending mutation key to the target column type while carrying
     * the ordered key history. Forward rekeys convert strictly and push the
     * new state; rollback rekeys pop back to the previous edge whose type
     * matches the restored column, instead of reverse-converting a lossy key.
     */
    protected static HashMutation rekeyMutation(HashMutation op, Column sourceColumn,
            Column targetColumn, boolean rollback) {
        ArrayList<HashMutation.KeyState> history = op.keyHistory;
        ArrayList<HashMutation.KeyState> newHistory = new ArrayList<>(
                (history == null ? 0 : history.size()) + 1);
        Value newKey = null;
        if (rollback && history != null && !history.isEmpty()) {
            int size = history.size();
            if (size >= 2) {
                HashMutation.KeyState previous = history.get(size - 2);
                if (keyStateMatches(previous, targetColumn)) {
                    newKey = previous.value;
                    newHistory.addAll(history.subList(0, size - 1));
                }
            }
            if (newKey == null) {
                int found = -1;
                for (int i = size - 2; i >= 0; i--) {
                    if (keyStateMatches(history.get(i), targetColumn)) {
                        found = i;
                        break;
                    }
                }
                if (found >= 0) {
                    newKey = history.get(found).value;
                    newHistory.addAll(history.subList(0, found + 1));
                } else {
                    HashMutation.KeyState top = history.get(size - 1);
                    if (keyStateMatches(top, targetColumn)) {
                        newKey = top.value;
                        newHistory.addAll(history);
                    }
                }
            }
        }
        if (newKey == null) {
            newKey = convertKeyStrict(targetColumn, op.key);
            if (history != null) {
                newHistory.addAll(history);
            }
            newHistory.add(new HashMutation.KeyState(newKey, targetColumn.getType()));
        }
        return new HashMutation(op.type, newKey, op.rowKey, op.sequence, newHistory);
    }

    /**
     * Find a row's original base key recorded in an active transaction's
     * mutation history. Used by rollback rekey when the row's restored value is
     * not available from the rollback plan (for example a row still hidden by
     * an active overlay).
     */
    protected final Value findStoredRollbackKeyForRow(long rowKey, Column targetColumn) {
        for (HashTxState state : txStates.values()) {
            if (state.completed) {
                continue;
            }
            for (int i = 0, size = state.ops.size(); i < size; i++) {
                HashMutation op = state.ops.get(i);
                if (op.rowKey == rowKey) {
                    Value stored = selectStoredRollbackKey(op, targetColumn);
                    if (stored != null) {
                        return stored;
                    }
                }
            }
        }
        return null;
    }

    /**
     * Find the exact old-layout key recorded by a REMOVE mutation that removes
     * the committed base key of rowKey. An ADD mutation's key history may carry
     * an uncommitted new value, so only the REMOVE of the base key proves the
     * row's committed pre-rekey key. Must be called with txStatesLock held.
     */
    protected final Value findStoredBaseRollbackKeyForRow(long rowKey, Value baseKey,
            Column targetColumn) {
        if (baseKey == null) {
            return null;
        }
        for (HashTxState state : txStates.values()) {
            if (state == null || state.completed) {
                continue;
            }
            for (int i = 0, size = state.ops.size(); i < size; i++) {
                HashMutation op = state.ops.get(i);
                if (op.rowKey == rowKey && op.type == MUTATION_REMOVE
                        && baseKey.equals(op.key)) {
                    Value stored = selectStoredRollbackKey(op, targetColumn);
                    if (stored != null) {
                        return stored;
                    }
                }
            }
        }
        return null;
    }

    protected static boolean hasStoredRollbackKey(HashMutation op, Column targetColumn) {
        ArrayList<HashMutation.KeyState> history = op.keyHistory;
        if (history == null) {
            return false;
        }
        for (int i = 0, size = history.size(); i < size; i++) {
            if (keyStateMatches(history.get(i), targetColumn)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Rollback rekey of a mutation created after the forward CHANGE TYPE. Its
     * key history has no old-type edge, so a REMOVE of the row's committed base
     * key must be mapped to the exact old-layout base key recorded by the
     * rollback plan instead of a lossy reverse conversion ('1' instead of
     * '01'). Other pending values keep the normal reverse conversion.
     */
    protected static HashMutation rekeyMutationWithBaseRollbackKey(HashMutation op,
            Column sourceColumn, Column targetColumn, Value baseOldKey) {
        if (baseOldKey == null || op.type != MUTATION_REMOVE
                || hasStoredRollbackKey(op, targetColumn)) {
            return rekeyMutation(op, sourceColumn, targetColumn, true);
        }
        ArrayList<HashMutation.KeyState> newHistory = new ArrayList<>(
                (op.keyHistory == null ? 0 : op.keyHistory.size()) + 1);
        if (op.keyHistory != null) {
            newHistory.addAll(op.keyHistory);
        }
        newHistory.add(new HashMutation.KeyState(baseOldKey, targetColumn.getType()));
        return new HashMutation(op.type, baseOldKey, op.rowKey, op.sequence, newHistory);
    }

    /**
     * Clear rekey-generation metadata (for example the dropped-row whitelist)
     * when the base map is cleared by TRUNCATE or closed. Must be called with
     * txStatesLock held.
     */
    protected void clearRekeyStateLocked() {
    }

    /**
     * Row keys touched by any active transaction overlay. Used to decide
     * whether a previous rekey's dropped-row marker still belongs to a live
     * owner overlay (and may be restored by its rollback) or is stale state
     * from a finished transaction. Must be called with txStatesLock held.
     */
    protected final HashSet<Long> collectActiveTouchedRowKeys() {
        HashSet<Long> touched = new HashSet<>();
        for (HashTxState state : txStates.values()) {
            if (state == null || state.completed) {
                continue;
            }
            for (int i = 0, size = state.ops.size(); i < size; i++) {
                touched.add(Long.valueOf(state.ops.get(i).rowKey));
            }
        }
        return touched;
    }

    /**
     * Remove rekey-dropped markers that can no longer be restored by an
     * active overlay: the row is present in the committed base map again, or
     * no active transaction overlay touches it after the owning transaction
     * finished. Must be called with txStatesLock held.
     */
    protected void pruneRekeyStateLocked() {
    }

    /**
     * Lock this index for an atomic multi-index rekey. Package-private-ish
     * public because Table coordinates CHANGE TYPE across all affected
     * indexes.
     */
    public final void lockExclusive() {
        txStatesLock.lock();
    }

    public final void unlockExclusive() {
        txStatesLock.unlock();
    }

    @Override
    public void truncate(ServerSession session) {
        ArrayList<HashTxState> stale = null;
        txStatesLock.lock();
        try {
            checkTruncateAllowedLocked();
            Iterator<Map.Entry<Transaction, HashTxState>> it = txStates.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<Transaction, HashTxState> entry = it.next();
                HashTxState state = entry.getValue();
                if (state.completed) {
                    it.remove();
                    if (stale == null) {
                        stale = new ArrayList<>(2);
                    }
                    stale.add(state);
                    continue;
                }
                state.completed = true;
                state.ops.clear();
                clearOverlayStateLocked(state);
                releaseAllReservationsLocked(state);
                it.remove();
                if (stale == null) {
                    stale = new ArrayList<>(2);
                }
                stale.add(state);
            }
            rows.clear();
            indexedRowKeys.clear();
            buildRemovedRowKeys.clear();
            buildDeferredRowKeys.clear();
            clearBaseVersionsLocked();
            pendingCommitUndos.clear();
            clearRekeyStateLocked();
            clearAllReservationsLocked();
            building = false;
            lastIndexedRowKey = null;
        } finally {
            txStatesLock.unlock();
        }
        if (stale != null) {
            for (int i = 0; i < stale.size(); i++) {
                removeListener(stale.get(i));
                wakeTransactionWaiters(stale.get(i).transaction);
            }
        }
    }

    public final void validateTruncate(ServerSession session) {
        txStatesLock.lock();
        try {
            checkTruncateAllowedLocked();
        } finally {
            txStatesLock.unlock();
        }
    }

    private void checkTruncateAllowedLocked() {
        if (!pendingCommitUndos.isEmpty()) {
            throw DbException.get(ErrorCode.CANNOT_TRUNCATE_1,
                    table.getSQL() + " (hash index " + getName()
                            + " has a published commit pending its undo-log commit)");
        }
        for (Transaction t : txStates.keySet()) {
            HashTxState state = txStates.get(t);
            if (state != null && !state.completed && t != null && !t.isClosed()) {
                throw DbException.get(ErrorCode.CANNOT_TRUNCATE_1,
                        table.getSQL() + " (active hash index transaction state)");
            }
        }
    }

    protected final void wakeTransactionWaiters(Transaction owner) {
        if (owner == null) {
            return;
        }
        try {
            InternalSession session = owner.getSession();
            if (session != null) {
                session.wakeUpWaitingSchedulers();
            }
        } catch (RuntimeException ignore) {
        }
    }

    @Override
    public void remove(ServerSession session) {
        closeInternal();
    }

    @Override
    public void close(ServerSession session) {
        closeInternal();
    }

    @Override
    public double getCost(ServerSession session, int[] masks, SortOrder sortOrder) {
        if (masks == null) {
            return Long.MAX_VALUE;
        }
        Column[] cols = columns;
        if (cols == null) {
            return Long.MAX_VALUE;
        }
        for (Column column : cols) {
            int index = column.getColumnId();
            int mask = masks[index];
            if ((mask & IndexConditionType.EQUALITY) != IndexConditionType.EQUALITY) {
                return Long.MAX_VALUE;
            }
        }
        return 2;
    }

    @Override
    public SearchRow findFirstOrLast(ServerSession session, boolean first) {
        throw DbException.getUnsupportedException("HASH");
    }

    @Override
    public boolean canScan() {
        return false;
    }

    @Override
    public boolean needRebuild() {
        return true;
    }

    protected static abstract class HashCursor implements Cursor {

        protected Row row;

        @Override
        public Row get() {
            return row;
        }
    }
}
