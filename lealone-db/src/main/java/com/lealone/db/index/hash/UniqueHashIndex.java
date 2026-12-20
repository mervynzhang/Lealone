/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.db.index.hash;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.index.Cursor;
import com.lealone.db.index.IndexColumn;
import com.lealone.db.index.IndexType;
import com.lealone.db.row.Row;
import com.lealone.db.row.SearchRow;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueNull;
import com.lealone.transaction.Transaction;

// 会有多个线程并发读写
public class UniqueHashIndex extends HashIndex<Long> {

    private static final int RESULT_DONE = 0;
    private static final int RESULT_DUPLICATE = 1;
    private static final int RESULT_RETRY = 2;

    // Legacy field name kept for compatibility; all coordination now uses the
    // single inherited txStatesLock (no state <-> mutationLock lock inversion).
    private final ReentrantLock mutationLock = txStatesLock;
    // Which active transaction currently has a pending mutation (add/remove)
    // for a key. Prevents two concurrent transactions from both committing a
    // conflicting unique key while keeping committed data untouched until commit.
    private final ConcurrentHashMap<Value, Transaction> keyReservations = new ConcurrentHashMap<>();
    // Rows whose committed base entry was intentionally dropped by the most
    // recent rekey (hidden/moved by an active overlay during a forward key
    // collapse). A rollback rekey may only merge such rows back from
    // visibleKeys; it must never resurrect arbitrary rows absent from the base
    // map (for example a row deleted by a commit racing the scan).
    private HashSet<Long> lastRekeyDroppedRowKeys = new HashSet<>();
    private HashMap<Long, DroppedKeyInfo> lastRekeyDroppedBaseKeys = new HashMap<>();

    private static final class PendingValue {
        final boolean removed;
        final long rowKey;

        PendingValue(boolean removed, long rowKey) {
            this.removed = removed;
            this.rowKey = rowKey;
        }
    }

    private static final class PendingCheck {
        final int status;
        final Transaction owner;

        PendingCheck(int status, Transaction owner) {
            this.status = status;
            this.owner = owner;
        }
    }

    private static final PendingCheck DONE_CHECK = new PendingCheck(RESULT_DONE, null);
    private static final PendingCheck DUPLICATE_CHECK = new PendingCheck(RESULT_DUPLICATE, null);

    private static PendingCheck retryCheck(Transaction owner) {
        return new PendingCheck(RESULT_RETRY, owner);
    }

    private static final class StateRekey {
        final HashTxState state;
        final ArrayList<HashMutation> ops;
        final HashMap<Value, PendingValue> overlay;

        StateRekey(HashTxState state, ArrayList<HashMutation> ops,
                HashMap<Value, PendingValue> overlay) {
            this.state = state;
            this.ops = ops;
            this.overlay = overlay;
        }
    }

    private static final class UniqueRekeyPlan {
        final HashMap<Value, Long> newRows;
        final HashMap<Long, Value> newIndexed;
        final HashMap<Value, Transaction> newReservations;
        final ArrayList<StateRekey> states;
        final HashMap<Value, Long> sourceRows;
        final HashMap<Long, Value> sourceIndexed;
        final HashSet<Long> droppedRowKeys;
        final HashMap<Long, DroppedKeyInfo> droppedInfos;

        UniqueRekeyPlan(HashMap<Value, Long> newRows, HashMap<Long, Value> newIndexed,
                HashMap<Value, Transaction> newReservations, ArrayList<StateRekey> states,
                HashMap<Value, Long> sourceRows, HashMap<Long, Value> sourceIndexed,
                HashSet<Long> droppedRowKeys, HashMap<Long, DroppedKeyInfo> droppedInfos) {
            this.newRows = newRows;
            this.newIndexed = newIndexed;
            this.newReservations = newReservations;
            this.states = states;
            this.sourceRows = sourceRows;
            this.sourceIndexed = sourceIndexed;
            this.droppedRowKeys = droppedRowKeys;
            this.droppedInfos = droppedInfos;
        }
    }

    private static final class StateRekeyUndo {
        final HashTxState state;
        final ArrayList<HashMutation> ops;
        final HashMap<Value, PendingValue> overlay;

        StateRekeyUndo(HashTxState state, ArrayList<HashMutation> ops,
                HashMap<Value, PendingValue> overlay) {
            this.state = state;
            this.ops = ops;
            this.overlay = overlay;
        }
    }

    private static final class UniqueRekeyUndo {
        final HashMap<Value, Long> rows;
        final HashMap<Long, Value> indexed;
        final HashMap<Value, Transaction> reservations;
        final ArrayList<StateRekeyUndo> states;
        final HashSet<Long> droppedRowKeys;
        final HashMap<Long, DroppedKeyInfo> droppedInfos;

        UniqueRekeyUndo(HashMap<Value, Long> rows, HashMap<Long, Value> indexed,
                HashMap<Value, Transaction> reservations, ArrayList<StateRekeyUndo> states,
                HashSet<Long> droppedRowKeys, HashMap<Long, DroppedKeyInfo> droppedInfos) {
            this.rows = rows;
            this.indexed = indexed;
            this.reservations = reservations;
            this.states = states;
            this.droppedRowKeys = droppedRowKeys;
            this.droppedInfos = droppedInfos;
        }
    }

    private static final class UniqueCommitPlan {
        final ArrayList<Map.Entry<Value, Long>> removals;
        final ArrayList<Map.Entry<Value, Long>> additions;

        UniqueCommitPlan(ArrayList<Map.Entry<Value, Long>> removals,
                ArrayList<Map.Entry<Value, Long>> additions) {
            this.removals = removals;
            this.additions = additions;
        }
    }

    private static final class UniqueCommitUndo {
        final HashMap<Value, Long> previousRows = new HashMap<>();
        final HashMap<Value, Long> appliedRows = new HashMap<>();
        final HashMap<Value, Long> appliedKeyVersions = new HashMap<>();
        final HashMap<Long, Value> previousIndexed = new HashMap<>();
        final HashMap<Long, Value> appliedIndexed = new HashMap<>();
        final HashMap<Long, Long> appliedRowVersions = new HashMap<>();
        final HashMap<Long, Boolean> previousTombstones = new HashMap<>();
        final HashMap<Long, Boolean> appliedTombstones = new HashMap<>();
        final HashMap<Value, Transaction> previousReservations = new HashMap<>();
    }

    public UniqueHashIndex(Table table, int id, String indexName, IndexType indexType,
            IndexColumn[] columns) {
        super(table, id, indexName, indexType, columns);
    }

    @SuppressWarnings("unchecked")
    private static HashMap<Value, PendingValue> overlay(HashTxState state) {
        return (HashMap<Value, PendingValue>) state.overlay;
    }

    private HashTxState getStateLocked(ServerSession session) {
        if (session == null) {
            return null;
        }
        Transaction transaction = session.peekTransaction();
        return transaction == null ? null : getTxStateLocked(transaction);
    }

    @Override
    public boolean ownsRowKey(ServerSession session, Value key, long rowKey) {
        if (key == null) {
            key = ValueNull.INSTANCE;
        }
        txStatesLock.lock();
        try {
            HashTxState state = getStateLocked(session);
            if (state != null) {
                PendingValue pending = overlay(state).get(key);
                if (pending != null) {
                    if (pending.removed) {
                        if (pending.rowKey == rowKey) {
                            return false;
                        }
                        // A pending removal of a different row key (possible
                        // after CHANGE TYPE key collapse) does not hide the
                        // committed row owning this key.
                    } else {
                        return pending.rowKey == rowKey;
                    }
                }
            }
            Long current = rows.get(key);
            return current != null && current.longValue() == rowKey;
        } finally {
            txStatesLock.unlock();
        }
    }

    @Override
    public void add(ServerSession session, Row row, AsyncResultHandler<Integer> handler) {
        if (closedCheck(handler)) {
            return;
        }
        if (!isInTransaction(session) && isBuilding()) {
            addForBuild(session, row, handler);
            return;
        }
        Value key = getIndexKeyForMutation(session, row, "add");
        if (key == null) {
            // Non-transactional legacy/direct call with an invalid layout.
            onComplete(handler);
            return;
        }
        long rowKey = row.getKey();
        if (!isInTransaction(session)) {
            addDirect(key, rowKey, handler);
            return;
        }
        boolean tailConflict = isBuilding() && buildingTailHasKey(session, key, rowKey);
        Transaction transaction = session.peekTransaction();
        int status;
        Transaction owner = null;
        txStatesLock.lock();
        try {
            if (closed) {
                onComplete(handler);
                return;
            }
            HashTxState state = getTxStateLocked(transaction);
            PendingCheck check = addPendingLocked(session, transaction, state, key, rowKey,
                    tailConflict);
            status = check.status;
            owner = check.owner;
        } finally {
            txStatesLock.unlock();
        }
        if (status == RESULT_DUPLICATE) {
            onException(handler, getDuplicateKeyException());
        } else if (status == RESULT_RETRY) {
            onComplete(handler, waitForReservation(owner, session));
        } else {
            onComplete(handler);
        }
    }

    private boolean closedCheck(AsyncResultHandler<Integer> handler) {
        if (closed) {
            onComplete(handler);
            return true;
        }
        return false;
    }

    private void addDirect(Value key, long rowKey, AsyncResultHandler<Integer> handler) {
        txStatesLock.lock();
        try {
            if (closed) {
                onComplete(handler);
                return;
            }
            Long old = rows.get(key);
            if (old != null && old.longValue() != rowKey) {
                onException(handler, getDuplicateKeyException());
                return;
            }
            if (old == null) {
                Transaction owner = keyReservations.get(key);
                if (owner != null && !owner.isClosed()) {
                    // Direct/rebuilder path must never silently overwrite a
                    // reserved unique key.
                    onException(handler, getDuplicateKeyException());
                    return;
                }
                Value previousKey = indexedRowKeys.get(Long.valueOf(rowKey));
                if (previousKey != null && !previousKey.equals(key)) {
                    Long mapped = rows.get(previousKey);
                    if (mapped != null && mapped.longValue() == rowKey) {
                        if (rows.remove(previousKey, mapped)) {
                            nextKeyBaseVersionLocked(previousKey);
                        }
                    }
                    if (indexedRowKeys.remove(Long.valueOf(rowKey), previousKey)) {
                        nextRowBaseVersionLocked(rowKey);
                    }
                }
                rows.put(key, Long.valueOf(rowKey));
                indexedRowKeys.put(Long.valueOf(rowKey), key);
                lastRekeyDroppedRowKeys.remove(Long.valueOf(rowKey));
                nextKeyBaseVersionLocked(key);
                nextRowBaseVersionLocked(rowKey);
                if (isBuilding()) {
                    clearBuildTombstone(rowKey);
                }
            } else {
                Value previous = indexedRowKeys.put(Long.valueOf(rowKey), key);
                if (!key.equals(previous)) {
                    nextRowBaseVersionLocked(rowKey);
                }
            }
        } finally {
            txStatesLock.unlock();
        }
        onComplete(handler);
    }

    @Override
    protected boolean addForBuild(ServerSession session, Row row,
            AsyncResultHandler<Integer> handler) {
        if (closedCheck(handler)) {
            return false;
        }
        if (row == null) {
            onComplete(handler);
            return false;
        }
        long rowKey = row.getKey();
        for (int attempt = 0; attempt < 8; attempt++) {
            Table.LayoutLease lease = null;
            boolean retry = false;
            try {
                // Pin the table layout while reading/replaying the row and
                // computing the key so DROP/ADD/CHANGE TYPE cannot publish a
                // new layout or rekey the base map in between.
                lease = table.acquireLayoutLease(session);
                int layoutVersion = table.getVersion();
                if (closed || !isBuilding()) {
                    onComplete(handler);
                    return false;
                }
                if (hasPendingCommitUndos()) {
                    // A published-but-unfinalized commit can still roll back a
                    // DELETE and make this row visible again. Defer before
                    // reading the row snapshot/visibility.
                    addBuildDeferredRowKey(rowKey);
                    onComplete(handler);
                    return true;
                }
                long pendingEpochAtRead = getPendingCommitEpoch();
                BuildRowResult buildRow = getCommittedRowForBuild(session, rowKey,
                        layoutVersion);
                if (buildRow.deferred) {
                    addBuildDeferredRowKey(rowKey);
                    onComplete(handler);
                    return true;
                }
                Row current = buildRow.row;
                if (current == null || current.getColumns() == null) {
                    // Row was deleted before the builder reached it, or is an
                    // uncommitted insert invisible to the builder. Its committed
                    // mutation (if any) is applied through the transaction overlay.
                    clearBuildDeferredRowKey(rowKey);
                    onComplete(handler);
                    return false;
                }
                Value key = getIndexKeyForMutation(session, current, "build add");
                if (key == null) {
                    onException(handler, DbException.getInternalError(
                            "Invalid row layout for hash index " + getName()
                                    + " during build add"));
                    return false;
                }
                txStatesLock.lock();
                try {
                    if (closed) {
                        onComplete(handler);
                        return false;
                    }
                    if (!isBuildingLocked()) {
                        // TRUNCATE cancelled the online build.
                        onComplete(handler);
                        return false;
                    }
                    if (hasPendingCommitUndos()) {
                        // A published but not yet finalized commit still holds a
                        // conditionally restorable base mapping/tombstone.
                        // Never advance the build watermark past this row.
                        addBuildDeferredRowKey(rowKey);
                        onComplete(handler);
                        return true;
                    }
                    if (pendingEpochAtRead != getPendingCommitEpoch()) {
                        addBuildDeferredRowKey(rowKey);
                        onComplete(handler);
                        return true;
                    }
                    if (table.getVersion() != layoutVersion) {
                        retry = true;
                    } else {
                        if (isBuildTombstoned(rowKey)) {
                            // A committed delete/update happened while the
                            // builder was racing with commit visibility; do not
                            // resurrect the row.
                            clearBuildDeferredRowKey(rowKey);
                            onComplete(handler);
                            return false;
                        }
                        Value indexedKey = indexedKeyOfRow(rowKey);
                        if (indexedKey != null) {
                            // Committed update already rekeyed/indexed this row.
                            clearBuildDeferredRowKey(rowKey);
                            onComplete(handler);
                            return false;
                        }
                        Long existing = rows.get(key);
                        if (existing != null) {
                            if (existing.longValue() == rowKey) {
                                Value previous = indexedRowKeys.put(Long.valueOf(rowKey), key);
                                if (!key.equals(previous)) {
                                    nextRowBaseVersionLocked(rowKey);
                                }
                                clearBuildDeferredRowKey(rowKey);
                                onComplete(handler);
                            } else {
                                onException(handler, getDuplicateKeyException());
                            }
                            return false;
                        }
                        Transaction owner = keyReservations.get(key);
                        if (owner != null) {
                            if (owner.isClosed()) {
                                keyReservations.remove(key, owner);
                                wakeTransactionWaiters(owner);
                            } else {
                                HashTxState ownerState = txStates.get(owner);
                                PendingValue pending = ownerState == null || ownerState.completed
                                        ? null
                                        : overlay(ownerState).get(key);
                                if (pending == null) {
                                    onException(handler, getDuplicateKeyException());
                                    return false;
                                }
                                if (!pending.removed && pending.rowKey != rowKey) {
                                    onException(handler, getDuplicateKeyException());
                                    return false;
                                }
                                // pending.removed: owner is deleting the
                                // committed entry; index the committed row so
                                // rollback still works, and the owner's commit
                                // will remove it again.
                                // pending add same rowKey: idempotent same owner row.
                            }
                        }
                        rows.put(key, Long.valueOf(rowKey));
                        indexedRowKeys.put(Long.valueOf(rowKey), key);
                        lastRekeyDroppedRowKeys.remove(Long.valueOf(rowKey));
                        nextKeyBaseVersionLocked(key);
                        nextRowBaseVersionLocked(rowKey);
                        clearBuildTombstone(rowKey);
                        clearBuildDeferredRowKey(rowKey);
                        onComplete(handler);
                        return false;
                    }
                } finally {
                    txStatesLock.unlock();
                }
            } finally {
                if (lease != null) {
                    table.releaseLayoutLease(lease);
                }
            }
            if (!retry) {
                return false;
            }
        }
        onException(handler, DbException.getInternalError(
                "Table layout changed repeatedly during hash index build add for " + getName()));
        return false;
    }

    private PendingCheck addPendingLocked(ServerSession session, Transaction transaction,
            HashTxState state, Value key, long rowKey, boolean tailConflict) {
        if (state != null) {
            PendingValue existing = overlay(state).get(key);
            if (existing != null) {
                if (!existing.removed) {
                    if (existing.rowKey == rowKey) {
                        return DONE_CHECK;
                    }
                    return DUPLICATE_CHECK;
                }
                // Existing pending removal in this transaction: adding the key
                // again replaces the old pending removal. Reservation ownership
                // may have been merged after CHANGE TYPE; commit validation
                // resolves cross-transaction conflicts without dropping overlay.
                reserveKeyIfAvailable(key, transaction);
                recordMutation(session, state, MUTATION_ADD, key, rowKey);
                return DONE_CHECK;
            }
        }
        Transaction owner = keyReservations.get(key);
        if (owner != null && owner != transaction) {
            if (!owner.isClosed()) {
                return retryCheck(owner);
            }
            if (!keyReservations.remove(key, owner)) {
                Transaction currentOwner = keyReservations.get(key);
                wakeTransactionWaiters(owner);
                if (currentOwner != null && currentOwner != transaction
                        && !currentOwner.isClosed()) {
                    return retryCheck(currentOwner);
                }
            } else {
                wakeTransactionWaiters(owner);
            }
        }
        Long current = rows.get(key);
        if (current != null) {
            if (current.longValue() == rowKey) {
                return DONE_CHECK;
            }
            return DUPLICATE_CHECK;
        }
        if (tailConflict) {
            return DUPLICATE_CHECK;
        }
        if (state == null) {
            state = getOrCreateTxStateLocked(transaction, HashMap::new);
        }
        reserveKeyIfAvailable(key, transaction);
        recordMutation(session, state, MUTATION_ADD, key, rowKey);
        return DONE_CHECK;
    }

    private void reserveKeyIfAvailable(Value key, Transaction transaction) {
        Transaction owner = keyReservations.get(key);
        if (owner == null) {
            Transaction previous = keyReservations.putIfAbsent(key, transaction);
            if (previous != null && previous != transaction) {
                // Lost a reservation race (normally impossible under the index
                // lock; possible after a CHANGE TYPE reservation merge). Commit
                // validation will detect the conflict.
                return;
            }
        }
    }

    @Override
    public void remove(ServerSession session, Row row, Value[] oldColumns, boolean isLockedBySelf,
            AsyncResultHandler<Integer> handler) {
        if (closedCheck(handler)) {
            return;
        }
        Value key = getIndexKeyForMutation(session, oldColumns, "remove");
        if (key == null || row == null) {
            onComplete(handler);
            return;
        }
        long rowKey = row.getKey();
        if (!isInTransaction(session)) {
            removeDirect(key, rowKey, handler);
            return;
        }
        Transaction transaction = session.peekTransaction();
        int status;
        Transaction owner = null;
        txStatesLock.lock();
        try {
            if (closed) {
                onComplete(handler);
                return;
            }
            HashTxState state = getTxStateLocked(transaction);
            PendingCheck check = removePendingLocked(session, transaction, state, key, rowKey);
            status = check.status;
            owner = check.owner;
        } finally {
            txStatesLock.unlock();
        }
        if (status == RESULT_RETRY) {
            onComplete(handler, waitForReservation(owner, session));
        } else {
            onComplete(handler);
        }
    }

    private void removeDirect(Value key, long rowKey, AsyncResultHandler<Integer> handler) {
        txStatesLock.lock();
        try {
            if (closed) {
                onComplete(handler);
                return;
            }
            Long current = rows.get(key);
            if (current != null && current.longValue() == rowKey) {
                if (rows.remove(key, current)) {
                    nextKeyBaseVersionLocked(key);
                }
                if (indexedRowKeys.remove(Long.valueOf(rowKey), key)) {
                    nextRowBaseVersionLocked(rowKey);
                }
            }
            if (isBuilding()) {
                if (!snapshotBuildTombstone(rowKey)) {
                    addBuildTombstone(rowKey);
                    nextRowBaseVersionLocked(rowKey);
                }
            }
        } finally {
            txStatesLock.unlock();
        }
        onComplete(handler);
    }

    private PendingCheck removePendingLocked(ServerSession session, Transaction transaction,
            HashTxState state, Value key, long rowKey) {
        if (state != null) {
            PendingValue existing = overlay(state).get(key);
            if (existing != null) {
                if (existing.removed && existing.rowKey == rowKey) {
                    return DONE_CHECK;
                }
                // Either cancel this transaction's own pending add, replace a
                // pending removal of another row collapsed onto the same new
                // key, or record removal history while keeping a pending add
                // of another row (handled by applyOverlayMutation).
                reserveKeyIfAvailable(key, transaction);
                recordMutation(session, state, MUTATION_REMOVE, key, rowKey);
                return DONE_CHECK;
            }
        }
        Long current = rows.get(key);
        if (current != null) {
            if (current.longValue() != rowKey) {
                return DONE_CHECK;
            }
        } else if (!isBuilding()) {
            return DONE_CHECK;
        }
        // While building, a remove of a not-yet-indexed tail row must still be
        // recorded so the overlay hides it from this transaction and so a
        // racing builder cannot leave a dead committed key behind.
        Transaction owner = keyReservations.get(key);
        if (owner != null && owner != transaction) {
            if (!owner.isClosed()) {
                return retryCheck(owner);
            }
            if (!keyReservations.remove(key, owner)) {
                Transaction currentOwner = keyReservations.get(key);
                wakeTransactionWaiters(owner);
                if (currentOwner != null && currentOwner != transaction
                        && !currentOwner.isClosed()) {
                    return retryCheck(currentOwner);
                }
            } else {
                wakeTransactionWaiters(owner);
            }
        }
        if (state == null) {
            state = getOrCreateTxStateLocked(transaction, HashMap::new);
        }
        reserveKeyIfAvailable(key, transaction);
        recordMutation(session, state, MUTATION_REMOVE, key, rowKey);
        return DONE_CHECK;
    }

    private int waitForReservation(Transaction owner, ServerSession session) {
        if (owner == null || owner.isClosed()) {
            return Transaction.OPERATION_NEED_RETRY;
        }
        int result = owner.addWaitingTransaction(this, session, null);
        return result == Transaction.OPERATION_NEED_WAIT ? Transaction.OPERATION_NEED_WAIT
                : Transaction.OPERATION_NEED_RETRY;
    }

    @Override
    public void update(ServerSession session, Row oldRow, Row newRow, Value[] oldColumns,
            int[] updateColumns, boolean isLockedBySelf, AsyncResultHandler<Integer> handler) {
        Value[] oldCols = oldColumns != null ? oldColumns : oldRow.getColumns();
        Value oldKey = getIndexKeyForMutation(session, oldCols, "update");
        Value newKey = getIndexKeyForMutation(session, newRow, "update");
        if (oldKey == null || newKey == null) {
            onComplete(handler);
            return;
        }
        long oldRowKey = oldRow.getKey();
        long newRowKey = newRow.getKey();
        if (oldRowKey == newRowKey && oldKey.equals(newKey)) {
            onComplete(handler);
            return;
        }
        if (oldKey.equals(newKey)) {
            // Same indexed value, row key changed (primary key update): transfer
            // the unique entry ownership.
            remove(session, oldRow, oldCols, isLockedBySelf, ar -> {
                if (ar.isSucceeded() && !isWaitOrRetry(ar.getResult())) {
                    add(session, newRow, handler);
                } else {
                    handler.handle(ar);
                }
            });
            return;
        }
        // Different keys: add the new key first. If it conflicts with another
        // row the old key stays completely untouched, so a failed statement
        // never needs to reconstruct an already removed old entry.
        add(session, newRow, ar -> {
            if (ar.isSucceeded() && !isWaitOrRetry(ar.getResult())) {
                remove(session, oldRow, oldCols, isLockedBySelf, ar2 -> handler.handle(ar2));
            } else {
                handler.handle(ar);
            }
        });
    }

    private static boolean isWaitOrRetry(Integer result) {
        return result != null && (result == Transaction.OPERATION_NEED_WAIT
                || result == Transaction.OPERATION_NEED_RETRY);
    }

    @Override
    protected void applyMutationToOverlay(HashTxState state, HashMutation mutation) {
        applyOverlayMutation(overlay(state), mutation, rows);
    }

    private static void applyOverlayMutation(HashMap<Value, PendingValue> pending,
            HashMutation mutation, Map<Value, Long> baseRows) {
        PendingValue existing = pending.get(mutation.key);
        if (mutation.type == MUTATION_REMOVE) {
            if (existing != null && !existing.removed && existing.rowKey != mutation.rowKey) {
                // Keep the pending add of the other row; the removal is still
                // retained in ops history so commit replaces the committed row.
                return;
            }
            // A REMOVE after a same-row pending ADD is a real net removal
            // relative to the committed base. Collapsed UPDATE ADD+REMOVE pairs
            // produced by CHANGE TYPE are cancelled during rekey op rebuilding
            // instead of being represented as persistent pending ADDs.
            pending.put(mutation.key, new PendingValue(true, mutation.rowKey));
        } else {
            pending.put(mutation.key, new PendingValue(false, mutation.rowKey));
        }
    }

    @Override
    protected void rebuildOverlayLocked(HashTxState state) {
        HashMap<Value, PendingValue> pending = overlay(state);
        pending.clear();
        for (int i = 0, size = state.ops.size(); i < size; i++) {
            applyOverlayMutation(pending, state.ops.get(i), rows);
        }
    }

    private UniqueCommitPlan buildCommitPlanLocked(HashTxState state) {
        HashMap<Value, PendingValue> pending = overlay(state);
        ArrayList<Map.Entry<Value, Long>> removals = new ArrayList<>();
        ArrayList<Map.Entry<Value, Long>> additions = new ArrayList<>();
        if (pending.isEmpty()) {
            return new UniqueCommitPlan(removals, additions);
        }
        // Record which old row-key ownerships this transaction removed so a
        // collapsed overlay add (delete row1 then insert row2 with the same
        // key, or PK move) can legitimately replace the committed entry.
        HashMap<Value, HashSet<Long>> removedHistory = new HashMap<>();
        for (int i = 0, size = state.ops.size(); i < size; i++) {
            HashMutation mutation = state.ops.get(i);
            if (mutation.type == MUTATION_REMOVE) {
                HashSet<Long> set = removedHistory.get(mutation.key);
                if (set == null) {
                    set = new HashSet<>();
                    removedHistory.put(mutation.key, set);
                }
                set.add(Long.valueOf(mutation.rowKey));
            }
        }
        for (Map.Entry<Value, PendingValue> entry : pending.entrySet()) {
            Value key = entry.getKey();
            PendingValue value = entry.getValue();
            Long baseRow = rows.get(key);
            HashSet<Long> removed = removedHistory.get(key);
            boolean baseRowRemoved = baseRow != null && removed != null && removed.contains(baseRow);
            if (value.removed) {
                removals.add(new java.util.AbstractMap.SimpleImmutableEntry<>(key,
                        Long.valueOf(value.rowKey)));
                if (baseRowRemoved && baseRow.longValue() != value.rowKey) {
                    removals.add(new java.util.AbstractMap.SimpleImmutableEntry<>(key, baseRow));
                }
            } else {
                if (baseRowRemoved && baseRow.longValue() != value.rowKey) {
                    removals.add(new java.util.AbstractMap.SimpleImmutableEntry<>(key, baseRow));
                }
                additions.add(new java.util.AbstractMap.SimpleImmutableEntry<>(key,
                        Long.valueOf(value.rowKey)));
            }
        }
        // Validate the complete plan against base state + reservations before
        // mutating anything. A conflict must never silently overwrite a
        // committed/reserved unique entry. This phase is strictly read-only:
        // keyReservations must not be modified until every check has passed.
        HashMap<Value, Long> simulatedRows = new HashMap<>(rows);
        HashMap<Long, Value> simulatedIndexed = new HashMap<>(indexedRowKeys);
        for (int i = 0; i < removals.size(); i++) {
            Map.Entry<Value, Long> removal = removals.get(i);
            Value key = removal.getKey();
            Long rowKey = removal.getValue();
            Long current = simulatedRows.get(key);
            if (current != null && current.equals(rowKey)) {
                simulatedRows.remove(key);
                Value indexed = simulatedIndexed.get(rowKey);
                if (indexed != null && indexed.equals(key)) {
                    simulatedIndexed.remove(rowKey);
                }
            }
        }
        for (int i = 0; i < additions.size(); i++) {
            Map.Entry<Value, Long> addition = additions.get(i);
            Value key = addition.getKey();
            Long rowKey = addition.getValue();
            Long current = simulatedRows.get(key);
            if (current != null && !current.equals(rowKey)) {
                throw getDuplicateKeyException();
            }
            Value currentKey = simulatedIndexed.get(rowKey);
            if (currentKey != null && !currentKey.equals(key)) {
                throw getDuplicateKeyException();
            }
            simulatedRows.put(key, rowKey);
            simulatedIndexed.put(rowKey, key);
        }
        return new UniqueCommitPlan(removals, additions);
    }

    @Override
    protected void prepareCommitLocked(HashTxState state) {
        // Validate against the currently committed base. Base state is not
        // mutated until the publish phase after every commit listener passed.
        checkPrecheckRekeyEpochLocked(state);
        buildCommitPlanLocked(state);
    }

    @Override
    protected void validateCommitPublishLocked(HashTxState state) {
        checkPrecheckRekeyEpochLocked(state);
        state.commitPlan = buildCommitPlanLocked(state);
        checkPendingCommitUndoOverlapLocked(state, (UniqueCommitPlan) state.commitPlan);
    }

    // A pending published commit still owns a conditional commitUndo over the
    // keys/rows it touched. If another commit touched the same key/row while
    // that undo is pending, both undos would race on the same base version and
    // the second rollback would leave the first undo unable to restore.
    // Serialize by rejecting the overlapping publish with a retryable lock
    // timeout; the caller can retry once the first commit is finalized or has
    // compensated its base mutation.
    private void checkPendingCommitUndoOverlapLocked(HashTxState state, UniqueCommitPlan plan) {
        if (plan.removals.isEmpty() && plan.additions.isEmpty()) {
            return;
        }
        HashSet<Value> keys = new HashSet<>();
        HashSet<Long> rows = new HashSet<>();
        for (int i = 0; i < plan.removals.size(); i++) {
            keys.add(plan.removals.get(i).getKey());
            rows.add(plan.removals.get(i).getValue());
        }
        for (int i = 0; i < plan.additions.size(); i++) {
            keys.add(plan.additions.get(i).getKey());
            rows.add(plan.additions.get(i).getValue());
        }
        ArrayList<HashTxState> pending = getPendingCommitUndoStatesLocked();
        for (int i = 0; i < pending.size(); i++) {
            HashTxState other = pending.get(i);
            if (other == state || !(other.commitUndo instanceof UniqueCommitUndo)) {
                continue;
            }
            UniqueCommitUndo otherUndo = (UniqueCommitUndo) other.commitUndo;
            for (Value key : keys) {
                if (otherUndo.appliedRows.containsKey(key)
                        || otherUndo.previousRows.containsKey(key)) {
                    throw getHashRetryException("a published transaction commit is still pending for key "
                            + key + "; retry the commit");
                }
            }
            for (Long rowKey : rows) {
                if (otherUndo.appliedIndexed.containsKey(rowKey)
                        || otherUndo.previousIndexed.containsKey(rowKey)) {
                    throw getHashRetryException("a published transaction commit is still pending for row "
                            + rowKey + "; retry the commit");
                }
            }
        }
    }

    @Override
    protected void publishCommitStateLocked(HashTxState state) {
        UniqueCommitPlan plan = (UniqueCommitPlan) state.commitPlan;
        if (plan == null) {
            plan = buildCommitPlanLocked(state);
            state.commitPlan = plan;
        }
        checkPendingCommitUndoOverlapLocked(state, plan);
        ArrayList<Map.Entry<Value, Long>> removals = plan.removals;
        ArrayList<Map.Entry<Value, Long>> additions = plan.additions;
        if (removals.isEmpty() && additions.isEmpty()) {
            setCommitUndoLocked(state, null);
            return;
        }
        UniqueCommitUndo undo = new UniqueCommitUndo();
        HashSet<Value> affectedKeys = new HashSet<>();
        HashSet<Long> affectedRows = new HashSet<>();
        for (int i = 0; i < removals.size(); i++) {
            affectedKeys.add(removals.get(i).getKey());
            affectedRows.add(removals.get(i).getValue());
        }
        for (int i = 0; i < additions.size(); i++) {
            affectedKeys.add(additions.get(i).getKey());
            affectedRows.add(additions.get(i).getValue());
        }
        for (Value key : affectedKeys) {
            Long current = rows.get(key);
            undo.previousRows.put(key, current);
            undo.appliedRows.put(key, current);
            undo.appliedKeyVersions.put(key, Long.valueOf(currentKeyBaseVersionLocked(key)));
            undo.previousReservations.put(key, keyReservations.get(key));
        }
        for (Long rowKey : affectedRows) {
            Value current = indexedRowKeys.get(rowKey);
            boolean tombstone = snapshotBuildTombstone(rowKey.longValue());
            undo.previousIndexed.put(rowKey, current);
            undo.appliedIndexed.put(rowKey, current);
            undo.appliedRowVersions.put(rowKey,
                    Long.valueOf(currentRowBaseVersionLocked(rowKey.longValue())));
            undo.previousTombstones.put(rowKey, Boolean.valueOf(tombstone));
            undo.appliedTombstones.put(rowKey, Boolean.valueOf(tombstone));
        }
        setCommitUndoLocked(state, undo);
        // Apply removals first, then additions.
        for (int i = 0; i < removals.size(); i++) {
            Map.Entry<Value, Long> removal = removals.get(i);
            Value key = removal.getKey();
            Long rowKey = removal.getValue();
            boolean keyChanged = false;
            Long current = rows.get(key);
            if (current != null && current.equals(rowKey)) {
                if (rows.remove(key, current)) {
                    keyChanged = true;
                }
            }
            boolean rowChanged = false;
            Value indexed = indexedRowKeys.get(rowKey);
            if (indexed != null && indexed.equals(key)) {
                if (indexedRowKeys.remove(rowKey, key)) {
                    rowChanged = true;
                }
            }
            if (isBuilding()) {
                if (!snapshotBuildTombstone(rowKey.longValue())) {
                    addBuildTombstone(rowKey.longValue());
                    rowChanged = true;
                }
            }
            if (keyChanged) {
                nextKeyBaseVersionLocked(key);
            }
            if (rowChanged) {
                nextRowBaseVersionLocked(rowKey.longValue());
            }
            undo.appliedRows.put(key, rows.get(key));
            undo.appliedKeyVersions.put(key,
                    Long.valueOf(currentKeyBaseVersionLocked(key)));
            undo.appliedIndexed.put(rowKey, indexedRowKeys.get(rowKey));
            undo.appliedRowVersions.put(rowKey,
                    Long.valueOf(currentRowBaseVersionLocked(rowKey.longValue())));
            undo.appliedTombstones.put(rowKey,
                    Boolean.valueOf(snapshotBuildTombstone(rowKey.longValue())));
        }
        for (int i = 0; i < additions.size(); i++) {
            Map.Entry<Value, Long> addition = additions.get(i);
            Value key = addition.getKey();
            Long rowKey = addition.getValue();
            Long previous = rows.put(key, rowKey);
            boolean keyChanged = !rowKey.equals(previous);
            Value oldIndexed = indexedRowKeys.put(rowKey, key);
            boolean rowChanged = !key.equals(oldIndexed);
            if (isBuilding()) {
                if (snapshotBuildTombstone(rowKey.longValue())) {
                    clearBuildTombstone(rowKey.longValue());
                    rowChanged = true;
                }
            }
            if (keyChanged) {
                nextKeyBaseVersionLocked(key);
            }
            if (rowChanged) {
                nextRowBaseVersionLocked(rowKey.longValue());
            }
            undo.appliedRows.put(key, rows.get(key));
            undo.appliedKeyVersions.put(key,
                    Long.valueOf(currentKeyBaseVersionLocked(key)));
            undo.appliedIndexed.put(rowKey, indexedRowKeys.get(rowKey));
            undo.appliedRowVersions.put(rowKey,
                    Long.valueOf(currentRowBaseVersionLocked(rowKey.longValue())));
            undo.appliedTombstones.put(rowKey,
                    Boolean.valueOf(snapshotBuildTombstone(rowKey.longValue())));
        }
        // After a CHANGE TYPE key collapse two active transactions may both
        // have pending overlay entries for this key (only one of them kept the
        // reservation map entry). The first transaction to commit wins: move
        // the reservation away from the other active owner and wake its
        // waiters so they can retry against the committed base entry instead
        // of waiting forever. Reservations owned by this transaction are kept
        // through completePublish and only released in finalizePublish after
        // the logical undo-log commit succeeds (or by failure compensation).
        for (int i = 0; i < additions.size(); i++) {
            Value key = additions.get(i).getKey();
            Transaction owner = keyReservations.get(key);
            if (owner != null && owner != state.transaction) {
                // Wake even when the conditional remove loses to a late
                // expected != owner replacement: waiters registered on the
                // old owner must retry against the current reservation.
                keyReservations.remove(key, owner);
                wakeTransactionWaiters(owner);
            }
        }
    }

    private static boolean sameLong(Long a, Long b) {
        return a == null ? b == null : a.equals(b);
    }

    private static boolean sameValue(Value a, Value b) {
        return a == null ? b == null : a.equals(b);
    }

    @Override
    protected void restoreCommitUndoLocked(HashTxState state, Object undoObj) {
        if (!(undoObj instanceof UniqueCommitUndo)) {
            return;
        }
        UniqueCommitUndo undo = (UniqueCommitUndo) undoObj;
        // Conditionally restore only entries that still carry the version and
        // value applied by this transaction. Any later committed change by
        // another transaction bumps the version and must be preserved.
        for (Map.Entry<Value, Long> entry : undo.appliedRows.entrySet()) {
            Value key = entry.getKey();
            Long appliedVersion = undo.appliedKeyVersions.get(key);
            if (appliedVersion == null
                    || currentKeyBaseVersionLocked(key) != appliedVersion.longValue()) {
                continue;
            }
            Long appliedRow = entry.getValue();
            Long current = rows.get(key);
            if (!sameLong(current, appliedRow)) {
                continue;
            }
            Long oldRow = undo.previousRows.get(key);
            if (oldRow == null) {
                if (current != null) {
                    rows.remove(key, current);
                }
            } else {
                rows.put(key, oldRow);
                lastRekeyDroppedRowKeys.remove(oldRow);
            }
        }
        for (Map.Entry<Long, Value> entry : undo.appliedIndexed.entrySet()) {
            Long rowKey = entry.getKey();
            Long appliedVersion = undo.appliedRowVersions.get(rowKey);
            if (appliedVersion == null || currentRowBaseVersionLocked(rowKey.longValue())
                    != appliedVersion.longValue()) {
                continue;
            }
            Value appliedKey = entry.getValue();
            Value current = indexedRowKeys.get(rowKey);
            if (!sameValue(current, appliedKey)) {
                continue;
            }
            Value oldKey = undo.previousIndexed.get(rowKey);
            if (oldKey == null) {
                if (current != null) {
                    indexedRowKeys.remove(rowKey, current);
                }
            } else {
                Long occupant = rows.get(oldKey);
                if (occupant != null && occupant.longValue() != rowKey.longValue()) {
                    // The old key is now owned by another committed row; do
                    // not create a duplicate index mapping for this row.
                    if (current != null) {
                        indexedRowKeys.remove(rowKey, current);
                    }
                } else {
                    if (current != null && !current.equals(oldKey)) {
                        indexedRowKeys.remove(rowKey, current);
                    }
                    indexedRowKeys.put(rowKey, oldKey);
                    lastRekeyDroppedRowKeys.remove(rowKey);
                }
            }
        }
        for (Map.Entry<Long, Boolean> entry : undo.appliedTombstones.entrySet()) {
            Long rowKey = entry.getKey();
            Long appliedVersion = undo.appliedRowVersions.get(rowKey);
            if (appliedVersion == null || currentRowBaseVersionLocked(rowKey.longValue())
                    != appliedVersion.longValue()) {
                continue;
            }
            boolean applied = entry.getValue().booleanValue();
            if (snapshotBuildTombstone(rowKey.longValue()) != applied) {
                continue;
            }
            Boolean old = undo.previousTombstones.get(rowKey);
            restoreBuildTombstone(rowKey.longValue(),
                    old != null && old.booleanValue());
        }
        // Never overwrite or remove a reservation now owned by another active
        // transaction. Restoring an older active owner is only safe when the
        // slot is free or still owned by this finishing transaction.
        for (Map.Entry<Value, Transaction> entry : undo.previousReservations.entrySet()) {
            Value key = entry.getKey();
            Transaction oldOwner = entry.getValue();
            Transaction currentOwner = keyReservations.get(key);
            if (oldOwner != null) {
                if (currentOwner == null || currentOwner == state.transaction) {
                    keyReservations.put(key, oldOwner);
                    wakeTransactionWaiters(oldOwner);
                }
            } else if (currentOwner == state.transaction) {
                keyReservations.remove(key, state.transaction);
            }
        }
    }

    @Override
    protected void precheckCommit(HashTxState state) {
        if (!isBuilding() || closed || state.transaction == null
                || !(state.transaction.getSession() instanceof ServerSession)) {
            return;
        }
        ServerSession session = (ServerSession) state.transaction.getSession();
        // Hold one layout lease across the overlay snapshot and every tail
        // check. A CHANGE TYPE rekey publishes a new layout/key type only
        // after active layout leases drain, so the snapshotted keys and the
        // replayed tail rows always use the same layout version. If the
        // version still changed before the snapshot (or the snapshot raced
        // with a state change), re-acquire and retry instead of comparing
        // old-type keys against new-layout logical keys.
        for (int attempt = 0; attempt < 8; attempt++) {
            Table.LayoutLease lease = null;
            try {
                lease = table.acquireLayoutLease(session);
                int layoutVersion = table.getVersion();
                if (!isBuilding() || closed) {
                    return;
                }
                ArrayList<Value> keys = new ArrayList<>();
                ArrayList<Long> rowKeys = new ArrayList<>();
                boolean retry = false;
                txStatesLock.lock();
                try {
                    if (state.completed || txStates.get(state.transaction) != state) {
                        return;
                    }
                    if (table.getVersion() != layoutVersion) {
                        retry = true;
                    } else {
                        state.precheckRekeyEpoch = rekeyEpoch;
                        HashMap<Value, PendingValue> pending = overlay(state);
                        for (Map.Entry<Value, PendingValue> entry : pending.entrySet()) {
                            PendingValue value = entry.getValue();
                            if (!value.removed) {
                                keys.add(entry.getKey());
                                rowKeys.add(Long.valueOf(value.rowKey));
                            }
                        }
                    }
                } finally {
                    txStatesLock.unlock();
                }
                if (retry) {
                    continue;
                }
                for (int i = 0; i < keys.size(); i++) {
                    if (buildingTailHasKeyPinned(session, keys.get(i),
                            rowKeys.get(i).longValue(), layoutVersion)) {
                        throw getDuplicateKeyException();
                    }
                }
                return;
            } finally {
                if (lease != null) {
                    table.releaseLayoutLease(lease);
                }
            }
        }
        throw DbException.getInternalError(
                "Table layout changed repeatedly during hash index unique precheck for "
                        + getName());
    }

    @Override
    protected void clearOverlayStateLocked(HashTxState state) {
        overlay(state).clear();
    }

    @Override
    protected void releaseUnusedReservationsLocked(HashTxState state) {
        HashMap<Value, PendingValue> pending = overlay(state);
        boolean removed = false;
        Iterator<Map.Entry<Value, Transaction>> it = keyReservations.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Value, Transaction> entry = it.next();
            if (entry.getValue() == state.transaction && !pending.containsKey(entry.getKey())) {
                it.remove();
                removed = true;
            }
        }
        if (removed) {
            wakeTransactionWaiters(state.transaction);
        }
    }

    @Override
    protected void releaseAllReservationsLocked(HashTxState state) {
        boolean removed = false;
        Iterator<Map.Entry<Value, Transaction>> it = keyReservations.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue() == state.transaction) {
                it.remove();
                removed = true;
            }
        }
        // Also wake waiters that arrived while the reservation was being
        // handed over (expected owner no longer matches) or when nothing was
        // removed because the reservation already moved on.
        if (removed || state.transaction != null) {
            wakeTransactionWaiters(state.transaction);
        }
    }

    @Override
    protected void clearAllReservationsLocked() {
        if (keyReservations.isEmpty()) {
            return;
        }
        java.util.HashSet<Transaction> owners = new java.util.HashSet<>(keyReservations.values());
        keyReservations.clear();
        for (Transaction owner : owners) {
            wakeTransactionWaiters(owner);
        }
    }

    @Override
    protected Object prepareRekey0(Column sourceColumn, Column targetColumn,
            Map<Long, Value> visibleKeys, boolean mergeMissingVisibleRows,
            long ownerTransactionId, boolean rollback, int sourceLayoutVersion) {
        // A published commit that has not finalized its logical undo-log
        // commit still owns a conditional commitUndo over the current base
        // rows/indexed mappings. Rekeying (or clearing version history) now
        // would make that undo restore the wrong key type or fail its version
        // check, losing mappings / leaving dead unique keys. Refuse; the DDL
        // gate can wait for the transaction to finish and retry.
        checkRekeyAllowedLocked();
        // Forward rekey must not trust the scan's visible value for a row that
        // has pending mutations in any active transaction. Only the DDL
        // session's own transaction may hide/move a committed row and let its
        // base entry be dropped; rows touched by any other active transaction
        // keep their committed base-key conversion and are never treated as
        // owner-touched, so an uncommitted UPDATE/DELETE can never make a
        // committed colliding row disappear.
        HashSet<Long> ownerTouchedRows = collectOwnerTouchedRows(ownerTransactionId);
        HashSet<Long> otherTouchedRows = collectOtherActiveTouchedRows(ownerTransactionId);
        // The scan snapshot (visibleKeys) was taken outside txStatesLock. A
        // transaction that published/committed a hash-only mutation during the
        // scan is already reflected in rows/indexedRowKeys but absent from (or
        // stale in) visibleKeys. Never silently drop a committed base row or
        // keep an inconsistent reverse mapping: fail closed with a retryable
        // lock error so the DDL rolls back and retries with a fresh scan.
        validateRekeyBaseLocked(sourceColumn, targetColumn, visibleKeys, ownerTouchedRows,
                otherTouchedRows, rollback);
        HashMap<Value, Long> sourceRows = new HashMap<>(rows);
        HashMap<Long, Value> sourceIndexed = new HashMap<>(indexedRowKeys);
        HashMap<Long, Value> baseCurrentKeysByRow = new HashMap<>();
        HashMap<Long, Value> baseRollbackKeys = new HashMap<>();
        HashMap<Value, ArrayList<Long>> groups = new HashMap<>();
        for (Map.Entry<Value, Long> entry : rows.entrySet()) {
            Long rowKey = entry.getValue();
            Value baseKey = entry.getKey();
            baseCurrentKeysByRow.put(rowKey, baseKey);
            boolean otherTouched = otherTouchedRows.contains(rowKey);
            Value newKey = null;
            if (rollback) {
                if (otherTouched) {
                    newKey = resolveRollbackKeyForOtherActiveRowLocked(rowKey, baseKey,
                            sourceColumn, targetColumn, visibleKeys);
                } else if (ownerTouchedRows.contains(rowKey)) {
                    newKey = findStoredBaseRollbackKeyForRow(rowKey.longValue(), baseKey,
                            targetColumn);
                    if (newKey == null && visibleKeys != null) {
                        newKey = visibleKeys.get(rowKey);
                    }
                } else if (visibleKeys != null) {
                    newKey = visibleKeys.get(rowKey);
                }
                if (newKey == null) {
                    newKey = findStoredRollbackKeyForRow(rowKey.longValue(), targetColumn);
                }
                if (newKey == null) {
                    newKey = convertKeyStrict(targetColumn, baseKey);
                }
            } else {
                if (visibleKeys != null && !ownerTouchedRows.contains(rowKey)
                        && !otherTouched) {
                    Value visibleKey = visibleKeys.get(rowKey);
                    if (visibleKey != null) {
                        newKey = visibleKey;
                    }
                }
                if (newKey == null) {
                    newKey = convertKeyStrict(targetColumn, baseKey);
                }
            }
            baseRollbackKeys.put(rowKey, newKey);
            ArrayList<Long> list = groups.get(newKey);
            if (list == null) {
                list = new ArrayList<>(1);
                groups.put(newKey, list);
            }
            list.add(rowKey);
        }
        HashMap<Value, Long> newRows = new HashMap<>();
        for (Map.Entry<Value, ArrayList<Long>> entry : groups.entrySet()) {
            Value newKey = entry.getKey();
            ArrayList<Long> rowKeys = entry.getValue();
            if (rowKeys.size() == 1) {
                newRows.put(newKey, rowKeys.get(0));
                continue;
            }
            // Only possible when the DDL session's own uncommitted
            // delete/update hides a committed row from the visible-row
            // validation (or the committed state would violate uniqueness).
            // Keep the row that is still visible with the target key; drop
            // rows hidden/moved by the current transaction's overlay.
            if (visibleKeys == null) {
                throw getDuplicateKeyException();
            }
            Long keep = null;
            int matches = 0;
            for (int i = 0; i < rowKeys.size(); i++) {
                Long rowKey = rowKeys.get(i);
                Value visibleKey = visibleKeys.get(rowKey);
                if (visibleKey != null && visibleKey.equals(newKey)) {
                    keep = rowKey;
                    matches++;
                }
            }
            if (matches > 1) {
                throw getDuplicateKeyException();
            }
            // Every row except the single visible winner must be owned by an
            // active overlay that hides/moves it. A committed base row that is
            // not visible-consistent must never be dropped to make the rekey
            // appear unique; fail closed instead.
            for (int i = 0; i < rowKeys.size(); i++) {
                Long rowKey = rowKeys.get(i);
                if (matches == 1 && rowKey.equals(keep)) {
                    continue;
                }
                if (rollback || !isOwnerTouched(ownerTouchedRows, rowKey)) {
                    throw getHashRetryException("committed base row " + rowKey
                            + " collides under CHANGE TYPE target key " + newKey
                            + " without a consistent scan value; retry");
                }
            }
            if (matches == 1) {
                newRows.put(newKey, keep);
            }
            // matches == 0: all colliding rows are hidden/moved by the current
            // transaction; its overlay removes them and adds the new keys.
        }
        if (mergeMissingVisibleRows && visibleKeys != null && !visibleKeys.isEmpty()) {
            // Rollback restoration: transaction undo already restored rows that
            // were hidden/moved when the forward DDL dropped a colliding base
            // entry. Merge rows absent from the base map back using the target
            // key computed from the restored physical rows.
            HashMap<Long, Value> newRowKeys = new HashMap<>();
            for (Map.Entry<Value, Long> entry : newRows.entrySet()) {
                newRowKeys.put(entry.getValue(), entry.getKey());
            }
            for (Map.Entry<Long, Value> entry : visibleKeys.entrySet()) {
                Long rowKey = entry.getKey();
                if (newRowKeys.containsKey(rowKey)) {
                    continue;
                }
                DroppedKeyInfo droppedInfo = lastRekeyDroppedBaseKeys.get(rowKey);
                if (rollback && droppedInfo != null && droppedInfo.baseKey != null) {
                    continue;
                }
                if (!lastRekeyDroppedRowKeys.contains(rowKey)) {
                    // A row absent from the base map that was not dropped by
                    // the forward rekey belongs to an uncommitted/rolled-back
                    // transaction or a committed delete racing this scan. Do
                    // not resurrect it from a stale visible snapshot. While an
                    // online build is still running, committed rows not yet
                    // visited by the builder are legitimate merge rows unless
                    // they carry a build tombstone (committed delete/update).
                    if (!isBuilding() || isBuildTombstoned(rowKey.longValue())) {
                        continue;
                    }
                }
                Value targetKey = entry.getValue();
                if (targetKey == null) {
                    targetKey = ValueNull.INSTANCE;
                }
                Long existing = newRows.get(targetKey);
                if (existing != null && !existing.equals(rowKey)) {
                    throw getDuplicateKeyException();
                }
                newRows.put(targetKey, rowKey);
                newRowKeys.put(rowKey, targetKey);
            }
        }
        if (rollback && !lastRekeyDroppedRowKeys.isEmpty()) {
            // Forward rekey may have dropped a committed row hidden by the DDL
            // session's own uncommitted DELETE/UPDATE. Its exact old key is still
            // recorded in that transaction's mutation key history; restore the
            // base mapping so other sessions keep seeing the committed row.
            HashSet<Long> presentRows = new HashSet<>(newRows.values());
            for (Long droppedRowKey : lastRekeyDroppedRowKeys) {
                if (droppedRowKey == null || presentRows.contains(droppedRowKey)) {
                    continue;
                }
                DroppedKeyInfo info = lastRekeyDroppedBaseKeys.get(droppedRowKey);
                Value oldKey = null;
                if (info != null && info.baseKey != null) {
                    if (info.sourceColumnIdentity != targetColumn.getIdentity()
                            || info.sourceLayoutVersion != sourceLayoutVersion) {
                        // Marker belongs to an outer stacked layout; keep it for
                        // the matching rollback stage.
                        continue;
                    }
                    oldKey = info.baseKey;
                } else {
                    oldKey = findStoredRollbackKeyForRow(droppedRowKey.longValue(), targetColumn);
                }
                if (oldKey != null && oldKey.getType() != targetColumn.getType()) {
                    // The stored key belongs to an earlier stacked layout; keep
                    // the dropped marker for the outermost rollback to restore.
                    continue;
                }
                if (oldKey != null) {
                    oldKey = normalizeHashKey(targetColumn, oldKey);
                }
                if (oldKey == null) {
                    continue;
                }
                Long existing = newRows.get(oldKey);
                if (existing != null && !existing.equals(droppedRowKey)) {
                    throw getDuplicateKeyException();
                }
                newRows.put(oldKey, droppedRowKey);
                presentRows.add(droppedRowKey);
            }
        }
        HashMap<Long, Value> newIndexed = new HashMap<>();
        for (Map.Entry<Value, Long> entry : newRows.entrySet()) {
            Value previous = newIndexed.put(entry.getValue(), entry.getKey());
            if (previous != null && !previous.equals(entry.getKey())) {
                throw getDuplicateKeyException();
            }
        }
        ArrayList<StateRekey> newStates = new ArrayList<>();
        for (Map.Entry<Transaction, HashTxState> entry : txStates.entrySet()) {
            HashTxState state = entry.getValue();
            if (state.completed) {
                continue;
            }
            ArrayList<HashMutation> newOps = new ArrayList<>(state.ops.size());
            for (int i = 0, size = state.ops.size(); i < size; i++) {
                HashMutation op = state.ops.get(i);
                Long boxedRowKey = Long.valueOf(op.rowKey);
                Value baseCurrentKey = rollback ? baseCurrentKeysByRow.get(boxedRowKey) : null;
                Value baseOldKey = rollback ? baseRollbackKeys.get(boxedRowKey) : null;
                HashMutation mutation;
                if (rollback && baseCurrentKey != null && baseOldKey != null
                        && op.type == MUTATION_REMOVE && baseCurrentKey.equals(op.key)) {
                    mutation = rekeyMutationWithBaseRollbackKey(op, sourceColumn, targetColumn,
                            baseOldKey);
                } else {
                    mutation = rekeyMutation(op, sourceColumn, targetColumn, rollback);
                }
                if (!newOps.isEmpty()) {
                    HashMutation last = newOps.get(newOps.size() - 1);
                    if (last.rowKey == mutation.rowKey && last.key.equals(mutation.key)
                            && last.type != mutation.type) {
                        // A collapsed UPDATE (or delete+reinsert) becomes a
                        // same-key ADD+REMOVE pair after rekeying: cancel the
                        // pair so normal overlay semantics (including a later
                        // REMOVE/DELETE) are preserved.
                        newOps.remove(newOps.size() - 1);
                        continue;
                    }
                }
                newOps.add(mutation);
            }
            HashMap<Value, PendingValue> newOverlay = new HashMap<>();
            for (int i = 0, size = newOps.size(); i < size; i++) {
                applyOverlayMutation(newOverlay, newOps.get(i), newRows);
            }
            newStates.add(new StateRekey(state, newOps, newOverlay));
        }
        HashSet<Long> droppedRowKeys = new HashSet<>();
        HashMap<Long, DroppedKeyInfo> droppedInfos = new HashMap<>();
        HashSet<Long> activeTouchedRows = collectActiveTouchedRowKeys();
        Transaction droppedOwner = null;
        for (Transaction t : txStates.keySet()) {
            if (t.getTransactionId() == ownerTransactionId) {
                droppedOwner = t;
                break;
            }
        }
        for (Long droppedRowKey : lastRekeyDroppedRowKeys) {
            if (newIndexed.containsKey(droppedRowKey)) {
                continue;
            }
            // Carry a previous marker only while an active overlay still owns
            // that hidden row. Once the owning transaction finished, a marker
            // for a row that is not in the base map is stale: the row was
            // committed as deleted (or re-added, which newIndexed covers).
            DroppedKeyInfo previousInfo = lastRekeyDroppedBaseKeys.get(droppedRowKey);
            boolean ownerStillNeedsRestore = previousInfo != null
                    && !droppedOwnerCommitted(previousInfo.owner);
            if (activeTouchedRows.contains(droppedRowKey) || (rollback && ownerStillNeedsRestore)) {
                droppedRowKeys.add(droppedRowKey);
                if (previousInfo != null)
                    droppedInfos.put(droppedRowKey, previousInfo);
            }
        }
        for (Long rowKey : sourceRows.values()) {
            if (rowKey != null && !newIndexed.containsKey(rowKey)) {
                droppedRowKeys.add(rowKey);
                DroppedKeyInfo previousInfo = lastRekeyDroppedBaseKeys.get(rowKey);
                Value oldBaseKey = rollback
                        ? (previousInfo == null ? null : previousInfo.baseKey)
                        : baseCurrentKeysByRow.get(rowKey);
                if (oldBaseKey != null) {
                    long sourceIdentity = previousInfo != null && rollback
                            ? previousInfo.sourceColumnIdentity
                            : sourceColumn.getIdentity();
                    int infoLayoutVersion = previousInfo != null && rollback
                            ? previousInfo.sourceLayoutVersion
                            : sourceLayoutVersion;
                    Transaction owner = previousInfo != null && rollback
                            ? previousInfo.owner
                            : (activeTouchedRows.contains(rowKey) ? droppedOwner : null);
                    droppedInfos.put(rowKey,
                            new DroppedKeyInfo(oldBaseKey, sourceIdentity, infoLayoutVersion, owner));
                }
            }
        }
        droppedRowKeys.removeAll(newIndexed.keySet());
        droppedInfos.keySet().retainAll(droppedRowKeys);
        HashMap<Value, Transaction> newReservations = new HashMap<>();
        if (rollback) {
            // Rebuild reservations from the restored overlay keys so a key that
            // was collapsed to a new-type value ('01' and '1' -> 1) regains its
            // exact old-type reservation keys instead of reverse-converting.
            for (int i = 0; i < newStates.size(); i++) {
                StateRekey sr = newStates.get(i);
                for (Value key : sr.overlay.keySet()) {
                    if (!newReservations.containsKey(key)) {
                        newReservations.put(key, sr.state.transaction);
                    }
                }
            }
        } else {
            for (Map.Entry<Value, Transaction> entry : keyReservations.entrySet()) {
                Value newKey = convertKeyStrict(targetColumn, entry.getKey());
                Transaction owner = entry.getValue();
                if (!newReservations.containsKey(newKey)) {
                    newReservations.put(newKey, owner);
                }
                // If two active transactions' old keys collapse to the same
                // new key, the first owner keeps the map entry; commit
                // validation detects the loser's conflict against base or the
                // active owner.
            }
        }
        return new UniqueRekeyPlan(newRows, newIndexed, newReservations, newStates, sourceRows,
                sourceIndexed, droppedRowKeys, droppedInfos);
    }

    private static boolean isOwnerTouched(HashSet<Long> ownerTouchedRows, Long rowKey) {
        return ownerTouchedRows != null && ownerTouchedRows.contains(rowKey);
    }

    @Override
    public boolean isRekeyDroppedRowKey(long rowKey) {
        return getRekeyDroppedSourceLayoutVersion(rowKey) != null;
    }

    @Override
    public Integer getRekeyDroppedSourceLayoutVersion(long rowKey) {
        txStatesLock.lock();
        try {
            Long key = Long.valueOf(rowKey);
            if (!lastRekeyDroppedRowKeys.contains(key)) {
                return null;
            }
            DroppedKeyInfo info = lastRekeyDroppedBaseKeys.get(key);
            return Integer.valueOf(info == null ? -1 : info.sourceLayoutVersion);
        } finally {
            txStatesLock.unlock();
        }
    }

    /**
     * Cross-check the committed base maps against the scan snapshot that the
     * rekey plan is derived from. Must be called with txStatesLock held.
     */
    private void validateRekeyBaseLocked(Column sourceColumn, Column targetColumn,
            Map<Long, Value> visibleKeys, HashSet<Long> ownerTouchedRows,
            HashSet<Long> otherTouchedRows, boolean rollback) {
        // Base map and reverse mapping must describe exactly the same set of
        // committed rows before any key type conversion.
        for (Map.Entry<Value, Long> entry : rows.entrySet()) {
            Value baseKey = entry.getKey();
            Long rowKey = entry.getValue();
            if (rowKey == null) {
                throw getHashRetryException("base hash entry without row key during CHANGE TYPE");
            }
            Value indexedKey = indexedRowKeys.get(rowKey);
            if (indexedKey == null || !indexedKey.equals(baseKey)) {
                throw getHashRetryException("base/reverse hash mapping mismatch for row " + rowKey
                        + " during CHANGE TYPE; retry");
            }
        }
        for (Map.Entry<Long, Value> entry : indexedRowKeys.entrySet()) {
            Long rowKey = entry.getKey();
            Value key = entry.getValue();
            if (rowKey == null || key == null) {
                throw getHashRetryException(
                        "invalid reverse hash mapping during CHANGE TYPE; retry");
            }
            Long owner = rows.get(key);
            if (owner == null || !owner.equals(rowKey)) {
                throw getHashRetryException("reverse hash mapping without base entry for row "
                        + rowKey + " during CHANGE TYPE; retry");
            }
        }
        if (visibleKeys == null) {
            return;
        }
        for (Map.Entry<Value, Long> entry : rows.entrySet()) {
            Value baseKey = entry.getKey();
            Long rowKey = entry.getValue();
            if (rollback && isOwnerTouched(ownerTouchedRows, rowKey)) {
                // The DDL session's own overlay may expose an uncommitted
                // value for this row; never trust that visible value as proof
                // of the exact old-type key during rollback.
                Value stored = findStoredBaseRollbackKeyForRow(rowKey.longValue(), baseKey,
                        targetColumn);
                if (stored != null) {
                    continue;
                }
                // No stored old key (for example an UPDATE executed after the
                // CHANGE TYPE): fall through and validate the rollback plan's
                // visibleKey against the new-typed base key.
            }
            if (!rollback && (isOwnerTouched(ownerTouchedRows, rowKey)
                    || otherTouchedRows.contains(rowKey))) {
                // Rows touched by the DDL session itself or by another active
                // transaction keep the committed base key conversion and move
                // through their rekeyed overlays. Their scan value may be
                // uncommitted, so it is never trusted as the base target key;
                // collision/ownership checks below still prevent dropping a
                // committed row for a non-owner transaction.
                continue;
            }
            Value visibleKey = visibleKeys.get(rowKey);
            if (visibleKey == null) {
                throw getHashRetryException("committed base row " + rowKey
                        + " is not covered by the CHANGE TYPE scan; retry");
            }
            if (rollback) {
                Value forwardKey = convertKeyStrict(sourceColumn, visibleKey);
                Value reverseKey = convertKeyStrict(targetColumn, baseKey);
                if (!forwardKey.equals(baseKey) && !reverseKey.equals(visibleKey)) {
                    throw getHashRetryException("base row " + rowKey
                            + " mapping changed during CHANGE TYPE rollback; retry (base="
                            + baseKey.getSQL() + "/type" + baseKey.getType() + ", visible="
                            + visibleKey.getSQL() + "/type" + visibleKey.getType()
                            + ", forward=" + forwardKey.getSQL() + ", reverse="
                            + reverseKey.getSQL() + ")");
                }
                if (otherTouchedRows.contains(rowKey)) {
                    Value stored = findStoredBaseRollbackKeyForRow(rowKey.longValue(), baseKey,
                            targetColumn);
                    if (stored != null) {
                        if (!stored.equals(visibleKey)) {
                            throw getHashRetryException("base row " + rowKey
                                    + " has an uncommitted value during CHANGE TYPE rollback (stored="
                                    + stored.getSQL() + ", visible=" + visibleKey.getSQL()
                                    + "); retry");
                        }
                    } else if (!reverseKey.equals(visibleKey)) {
                        throw getHashRetryException("base row " + rowKey
                                + " is touched by another active transaction during CHANGE TYPE rollback and its exact old key cannot be proven; retry");
                    }
                }
            } else {
                Value convertedBase = convertKeyStrict(targetColumn, baseKey);
                Value forwardVisible = convertKeyStrict(sourceColumn, visibleKey);
                if (!convertedBase.equals(visibleKey) && !forwardVisible.equals(baseKey)) {
                    throw getHashRetryException("base row " + rowKey
                            + " value changed during CHANGE TYPE scan; retry (base="
                            + baseKey.getSQL() + "/type" + baseKey.getType() + ", visible="
                            + visibleKey.getSQL() + "/type" + visibleKey.getType()
                            + ", convertedBase=" + convertedBase.getSQL() + ", forwardVisible="
                            + forwardVisible.getSQL() + ")");
                }
            }
        }
    }

    private HashSet<Long> collectOwnerTouchedRows(long ownerTransactionId) {
        HashSet<Long> touched = new HashSet<>();
        if (ownerTransactionId < 0) {
            return touched;
        }
        // Only the DDL session's own transaction may hide/move a committed row
        // and have its base entry dropped during a forward key collapse.
        // Other active transactions must never be treated as owner-touched.
        for (Map.Entry<Transaction, HashTxState> entry : txStates.entrySet()) {
            HashTxState state = entry.getValue();
            if (state == null || state.completed) {
                continue;
            }
            Transaction tx = entry.getKey() != null ? entry.getKey() : state.transaction;
            if (tx == null || tx.getTransactionId() != ownerTransactionId) {
                continue;
            }
            for (int i = 0, size = state.ops.size(); i < size; i++) {
                touched.add(Long.valueOf(state.ops.get(i).rowKey));
            }
        }
        return touched;
    }

    private HashSet<Long> collectOtherActiveTouchedRows(long ownerTransactionId) {
        HashSet<Long> touched = new HashSet<>();
        for (Map.Entry<Transaction, HashTxState> entry : txStates.entrySet()) {
            HashTxState state = entry.getValue();
            if (state == null || state.completed) {
                continue;
            }
            Transaction tx = entry.getKey() != null ? entry.getKey() : state.transaction;
            long txId = tx == null ? -1L : tx.getTransactionId();
            if (ownerTransactionId >= 0 && txId == ownerTransactionId) {
                continue;
            }
            if (tx == null || tx.isClosed()) {
                // A rolled-back transaction still has undo state while DDL
                // rollback actions run, but it is no longer another active
                // writer.
                continue;
            }
            for (int i = 0, size = state.ops.size(); i < size; i++) {
                touched.add(Long.valueOf(state.ops.get(i).rowKey));
            }
        }
        return touched;
    }

    /**
     * Resolve the exact old-layout key for a committed base row that is also
     * touched by another active transaction. Only a stored old-type key from a
     * REMOVE of the committed base key, or an exact reverse round-trip matching
     * the scan value, proves the old key; otherwise fail closed with a
     * retryable lock timeout instead of guessing a lossy conversion.
     */
    private Value resolveRollbackKeyForOtherActiveRowLocked(Long rowKey, Value baseKey,
            Column sourceColumn, Column targetColumn, Map<Long, Value> visibleKeys) {
        Value visibleKey = visibleKeys == null ? null : visibleKeys.get(rowKey);
        Value stored = findStoredBaseRollbackKeyForRow(rowKey.longValue(), baseKey, targetColumn);
        if (stored != null) {
            if (visibleKey != null && !visibleKey.equals(stored)) {
                throw getHashRetryException("base row " + rowKey
                        + " has an uncommitted value during CHANGE TYPE rollback (stored="
                        + stored.getSQL() + ", visible=" + visibleKey.getSQL() + "); retry");
            }
            return stored;
        }
        Value reverseKey = convertKeyStrict(targetColumn, baseKey);
        if (reverseKey != null && visibleKey != null && reverseKey.equals(visibleKey)) {
            return reverseKey;
        }
        throw getHashRetryException("base row " + rowKey
                + " is touched by another active transaction during CHANGE TYPE rollback and its exact old key cannot be proven; retry");
    }

    @Override
    protected void clearRekeyStateLocked() {
        lastRekeyDroppedRowKeys.clear();
        lastRekeyDroppedBaseKeys.clear();
    }

    @Override
    protected void pruneRekeyStateLocked() {
        if (lastRekeyDroppedRowKeys.isEmpty()) {
            return;
        }
        HashSet<Long> activeTouchedRows = collectActiveTouchedRowKeys();
        Iterator<Long> it = lastRekeyDroppedRowKeys.iterator();
        while (it.hasNext()) {
            Long rowKey = it.next();
            boolean remove = indexedRowKeys.containsKey(rowKey);
            if (!remove && !activeTouchedRows.contains(rowKey)) {
                DroppedKeyInfo info = lastRekeyDroppedBaseKeys.get(rowKey);
                boolean ownerNeedsRestore = info != null && info.owner != null
                        && !droppedOwnerCommitted(info.owner);
                boolean pendingRestore = table != null && table.hasPendingLayoutRestore();
                remove = !ownerNeedsRestore && !pendingRestore;
            }
            if (remove) {
                it.remove();
                lastRekeyDroppedBaseKeys.remove(rowKey);
            }
        }
    }


    @Override
    protected void applyRekeyPlan0(Object planObj) {
        checkRekeyAllowedLocked();
        @SuppressWarnings("unchecked")
        UniqueRekeyPlan plan = (UniqueRekeyPlan) planObj;
        // The plan was validated against a specific base snapshot. If any
        // committed base row/mapping changed before apply, applying the plan
        // would drop or mis-map it; fail closed and let the DDL retry.
        if (!rows.equals(plan.sourceRows) || !indexedRowKeys.equals(plan.sourceIndexed)) {
            throw getHashRetryException(
                    "base hash state changed between CHANGE TYPE rekey validation and apply; retry");
        }
        advanceRekeyEpochLocked();
        lastRekeyDroppedRowKeys = new HashSet<>(plan.droppedRowKeys);
        lastRekeyDroppedBaseKeys = new HashMap<>(plan.droppedInfos);
        rows.clear();
        rows.putAll(plan.newRows);
        indexedRowKeys.clear();
        indexedRowKeys.putAll(plan.newIndexed);
        clearBaseVersionsAfterRekeyLocked();
        keyReservations.clear();
        keyReservations.putAll(plan.newReservations);
        for (int i = 0; i < plan.states.size(); i++) {
            StateRekey sr = plan.states.get(i);
            sr.state.ops.clear();
            sr.state.ops.addAll(sr.ops);
            sr.state.commitPlan = null;
            HashMap<Value, PendingValue> map = overlay(sr.state);
            map.clear();
            map.putAll(sr.overlay);
        }
    }

    @Override
    protected Object captureRekeyUndo0() {
        HashMap<Value, Long> oldRows = new HashMap<>(rows);
        HashMap<Long, Value> oldIndexed = new HashMap<>(indexedRowKeys);
        HashMap<Value, Transaction> oldReservations = new HashMap<>(keyReservations);
        HashSet<Long> oldDropped = new HashSet<>(lastRekeyDroppedRowKeys);
        HashMap<Long, DroppedKeyInfo> oldDroppedInfos = new HashMap<>(lastRekeyDroppedBaseKeys);
        ArrayList<StateRekeyUndo> oldStates = new ArrayList<>();
        for (HashTxState state : txStates.values()) {
            if (state.completed) {
                continue;
            }
            oldStates.add(new StateRekeyUndo(state, new ArrayList<>(state.ops),
                    new HashMap<>(overlay(state))));
        }
        return new UniqueRekeyUndo(oldRows, oldIndexed, oldReservations, oldStates, oldDropped,
                oldDroppedInfos);
    }

    @Override
    protected void restoreRekeyUndo0(Object undoObj) {
        if (!(undoObj instanceof UniqueRekeyUndo)) {
            return;
        }
        UniqueRekeyUndo undo = (UniqueRekeyUndo) undoObj;
        advanceRekeyEpochLocked();
        lastRekeyDroppedRowKeys = new HashSet<>(undo.droppedRowKeys);
        lastRekeyDroppedBaseKeys = new HashMap<>(undo.droppedInfos);
        rows.clear();
        rows.putAll(undo.rows);
        indexedRowKeys.clear();
        indexedRowKeys.putAll(undo.indexed);
        clearBaseVersionsAfterRekeyLocked();
        keyReservations.clear();
        keyReservations.putAll(undo.reservations);
        for (int i = 0; i < undo.states.size(); i++) {
            StateRekeyUndo su = undo.states.get(i);
            su.state.ops.clear();
            su.state.ops.addAll(su.ops);
            su.state.commitPlan = null;
            HashMap<Value, PendingValue> map = overlay(su.state);
            map.clear();
            map.putAll(su.overlay);
        }
    }

    @Override
    public Cursor find(ServerSession session, SearchRow first, SearchRow last) {
        if (closed) {
            return new UniqueHashCursor(null);
        }
        checkSearchKey(first, last);
        Row row;
        Value key = getIndexKey(first);
        Long rowKey = null;
        boolean pendingHit = false;
        boolean buildingSnapshot = false;
        Long buildingLast = null;
        if (key != null) {
            txStatesLock.lock();
            try {
                HashTxState state = getStateLocked(session);
                if (state != null) {
                    PendingValue pending = overlay(state).get(key);
                    if (pending != null) {
                        if (!pending.removed) {
                            pendingHit = true;
                            rowKey = Long.valueOf(pending.rowKey);
                        } else {
                            Long baseRow = rows.get(key);
                            if (baseRow != null && baseRow.longValue() != pending.rowKey) {
                                rowKey = baseRow;
                            } else {
                                pendingHit = true;
                                rowKey = null;
                            }
                        }
                    } else {
                        rowKey = rows.get(key);
                    }
                } else {
                    rowKey = rows.get(key);
                }
                if (rowKey == null && !pendingHit) {
                    // Capture the base snapshot and the builder's pagination
                    // marker under the same lock. Without this, a builder that
                    // adds row R and advances lastIndexedRowKey between our
                    // base-map read and tail scan would make R invisible.
                    buildingSnapshot = isBuildingLocked();
                    buildingLast = getLastIndexedRowKeyLocked();
                }
            } finally {
                txStatesLock.unlock();
            }
        }
        if (rowKey != null) {
            Row candidate = table.getRow(session, rowKey.longValue());
            // The rowKey was captured before the index lock was released.
            // A concurrent committed update may have moved the row to another
            // key since then; never return a row that no longer matches the
            // queried key (or whose logical layout is still deferred).
            if (candidate != null && indexKeyMatchesRowForRead(session, key, candidate)) {
                row = candidate;
            } else {
                row = null;
            }
        } else if (key != null && !pendingHit && buildingSnapshot) {
            row = findBuildingRow(session, key, buildingLast);
        } else {
            row = null;
        }
        return new UniqueHashCursor(row);
    }

    private Row findBuildingRow(ServerSession session, Value key, Long buildingLast) {
        Table.LayoutLease lease = null;
        try {
            lease = table.acquireLayoutLease(session, false);
            int layoutVersion = table.getVersion();
            Cursor tail = findBuildingTail(session, buildingLast);
            while (tail.next()) {
                Row candidate = tail.get();
                if (candidate == null || candidate.getColumns() == null) {
                    continue;
                }
                long rowKey = candidate.getKey();
                // Replay the logical layout for the pinned version instead of
                // extracting the key from the physical (possibly old layout)
                // tail row.
                BuildRowResult buildRow = getCommittedRowForBuild(session, rowKey,
                        layoutVersion);
                if (buildRow.deferred) {
                    addBuildDeferredRowKey(rowKey);
                    continue;
                }
                Row logical = buildRow.row;
                if (logical == null || logical.getColumns() == null) {
                    continue;
                }
                Value rowKeyValue = getIndexKey(logical);
                if (rowKeyValue != null && key.equals(rowKeyValue)) {
                    return logical;
                }
            }
            return null;
        } finally {
            if (lease != null) {
                table.releaseLayoutLease(lease);
            }
        }
    }

    private static class UniqueHashCursor extends HashCursor {

        private boolean end;

        public UniqueHashCursor(Row row) {
            this.row = row; // 可能为null
        }

        @Override
        public boolean next() {
            if (row == null || end) {
                row = null;
                return false;
            } else {
                end = true;
                return true;
            }
        }
    }
}
