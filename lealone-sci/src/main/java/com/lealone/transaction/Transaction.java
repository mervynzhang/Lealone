/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.transaction;

import java.sql.Connection;
import java.util.Map;

import com.lealone.db.async.AsyncHandler;
import com.lealone.db.scheduler.InternalScheduler;
import com.lealone.db.session.InternalSession;
import com.lealone.db.session.SessionStatus;
import com.lealone.storage.Storage;
import com.lealone.storage.type.StorageDataType;

public interface Transaction {

    public static final int IL_READ_UNCOMMITTED = Connection.TRANSACTION_READ_UNCOMMITTED;

    public static final int IL_READ_COMMITTED = Connection.TRANSACTION_READ_COMMITTED;

    public static final int IL_REPEATABLE_READ = Connection.TRANSACTION_REPEATABLE_READ;

    public static final int IL_SERIALIZABLE = Connection.TRANSACTION_SERIALIZABLE;

    public static final int OPERATION_COMPLETE = 1;

    public static final int OPERATION_NEED_RETRY = 2;

    public static final int OPERATION_NEED_WAIT = 3;

    public static final int OPERATION_DATA_DUPLICATE = 4;

    String getTransactionName();

    boolean isClosed();

    boolean isWaiting();

    int getIsolationLevel();

    default boolean isRepeatableRead() {
        return getIsolationLevel() >= Transaction.IL_REPEATABLE_READ;
    }

    long getTransactionId();

    void onSynced();

    /**
     * Record a commit failure that was detected outside the thread driving the
     * commit (for example by the redo-log sync service, or by a commit side
     * effect). The transaction must not become committed; the commit
     * completion path rolls it back and reports the failure to the waiting
     * caller/callback. Implementations may also mark the transaction
     * rollback-only so it cannot be committed afterwards.
     */
    default void onCommitFailure(Throwable cause) {
    }

    /**
     * The first commit failure recorded for this transaction, or null when no
     * commit failure occurred.
     */
    default Throwable getCommitFailure() {
        return null;
    }

    boolean isAutoCommit();

    void setAutoCommit(boolean autoCommit);

    boolean isLocal();

    void setSession(InternalSession session);

    InternalSession getSession();

    InternalScheduler getScheduler();

    void setScheduler(InternalScheduler scheduler);

    /**
     * Open a data map.
     *
     * @param <K> the key type
     * @param <V> the value type
     * @param name the name of the map
     * @return the transaction map
     */
    <K, V> TransactionMap<K, V> openMap(String name, Storage storage);

    /**
     * Open the map to store the data.
     *
     * @param <K> the key type
     * @param <V> the value type
     * @param name the name of the map
     * @param keyType the key data type
     * @param valueType the value data type
     * @return the transaction map
     */
    <K, V> TransactionMap<K, V> openMap(String name, StorageDataType keyType, StorageDataType valueType,
            Storage storage);

    <K, V> TransactionMap<K, V> openMap(String name, StorageDataType keyType, StorageDataType valueType,
            Storage storage, Map<String, String> parameters);

    void addSavepoint(String name);

    int getSavepointId();

    /**
     * Whether this transaction currently has active (named) savepoints.
     */
    default boolean hasSavepoints() {
        return false;
    }

    /**
     * Get the current undo log position of this transaction, or 0 if the
     * transaction has no undo log (closed/empty).
     */
    default int getCurrentUndoLogId() {
        return 0;
    }

    /**
     * Monotonic watermark used to identify named savepoints created after a
     * point in time (for example after a command started). Named savepoints
     * created with a serial at or after the returned watermark can be removed
     * when a failed command is rolled back. Transactions that do not track
     * named savepoint creation return 0.
     */
    default long getSavepointCreationWatermark() {
        return 0;
    }

    /**
     * Roll back the boundary captured when the current command started.
     * Unlike {@link #rollbackToSavepoint(int, long)}, a token that was
     * invalidated by a nested {@code ROLLBACK TO SAVEPOINT} inside the same
     * command is resolved to the generation base established by that nested
     * rollback, so the failed command's writes are still undone to the state
     * the nested rollback produced. Named savepoints created during the
     * command (creation watermark at or after
     * <code>savepointCreationWatermark</code>) are removed as part of the
     * failed command's cleanup.
     */
    default void rollbackToCommandStart(int savepointToken, int startUndoLogId,
            long sideEffectBoundary, long savepointCreationWatermark) {
        rollbackToSavepoint(savepointToken, sideEffectBoundary);
    }

    /**
     * Mark this transaction as rollback-only. A rollback-only transaction must
     * never make its (possibly partially rolled back) changes durable; commit
     * attempts fail until the transaction is rolled back.
     */
    default void setRollbackOnly() {
    }

    default boolean isRollbackOnly() {
        return false;
    }

    /**
     * Listener notified after a savepoint rollback has been performed.
     * Full transaction rollback does not notify listeners.
     */
    interface SavepointRollbackListener {
        void onRollbackToSavepoint(int savepointToken, int toUndoLogId);

        /**
         * Extended notification carrying the transaction-local side-effect
         * sequence boundary of the savepoint target. Side effects that are not
         * recorded in the storage undo log (hash index pending changes and the
         * rowMetaVersions cache) use this boundary to roll back precisely.
         * Transactions that do not track side-effect sequences keep the
         * default delegation to the two-argument callback.
         */
        default void onRollbackToSavepoint(int savepointToken, int toUndoLogId,
                long sideEffectSequence) {
            onRollbackToSavepoint(savepointToken, toUndoLogId);
        }
    }

    /**
     * Register a listener notified after savepoint rollback. Adding the same
     * listener more than once is idempotent.
     */
    default void addSavepointRollbackListener(SavepointRollbackListener listener) {
    }

    /**
     * Remove a previously registered savepoint rollback listener.
     */
    default void removeSavepointRollbackListener(SavepointRollbackListener listener) {
    }

    /**
     * Register a side effect that must be applied before this transaction
     * becomes visible to other transactions (before commitTimestamp/result is
     * published). In-memory index commits use this so a row can never be
     * visible through the primary table while its secondary/hash key is still
     * missing.
     */
    default void addCommitListener(Runnable listener) {
    }

    /**
     * Register a commit side effect together with a compensation callback.
     * <p>
     * Listeners run in registration order. If a listener throws, the
     * transaction fails to commit and every listener attempted in this commit
     * (including the failing one) is compensated in reverse registration
     * order by invoking its rollback callback (when non-null). The rollback
     * callback must be idempotent and safe to call even if the corresponding
     * apply callback failed before mutating shared state. Single-argument
     * listeners have no compensation callback; new listeners that mutate
     * shared state non-transactionally should use this overload.
     */
    default void addCommitListener(Runnable listener, Runnable rollbackListener) {
        addCommitListener(listener);
    }

    /**
     * A commit side effect that participates in the transaction publish phase.
     * <p>
     * {@link #run()} is the apply/prepare callback and runs in registration
     * order together with regular commit listeners (before any commit
     * timestamp is published). After every listener has succeeded, the
     * transaction sorts all registered publishers by
     * {@link #getPublishLockOrder()}, acquires every publish lock in that
     * order, runs {@link #validatePublish()} on every publisher and then
     * {@link #publish()} on every publisher while still holding all locks.
     * The commit timestamp is assigned immediately afterwards, still under
     * the publish locks, then {@link #completePublish()} runs for each
     * publisher and the locks are released in reverse order.
     * <p>
     * This lets in-memory secondary indexes switch their committed base state
     * and the primary row visibility at the same publication point without a
     * window where uncommitted index changes are visible to other
     * transactions. If a publisher callback throws, every attempted listener's
     * rollback callback is invoked (in reverse order) before the locks are
     * released.
     */
    interface CommitPublisher extends Runnable {

        /** Lock ordering key; publishers with a lower order are locked first. */
        default long getPublishLockOrder() {
            return Long.MAX_VALUE;
        }

        /** Acquire this publisher's publish lock (called in ascending order). */
        default void lockPublish() {
        }

        /** Release this publisher's publish lock (called in reverse order). */
        default void unlockPublish() {
        }

        /**
         * Re-validate the staged commit under all publish locks, before any
         * publisher mutates shared state.
         */
        default void validatePublish() {
        }

        /** Apply the staged commit while all publish locks are held. */
        default void publish() {
        }

        /**
         * Called after the commit timestamp has been published, while all
         * publish locks are still held. Release reservations and wake waiters
         * here so they observe the published state when they retry.
         */
        default void completePublish() {
        }

        /**
         * Called after the logical undo-log commit succeeded and the
         * transaction entered the irreversible committed point. Publishers
         * that must keep reservations/locks across the commit-failure rollback
         * window release them here. Must be idempotent and must not throw.
         */
        default void finalizePublish() {
        }
    }

    /**
     * Register a publish-aware commit side effect. The apply phase still uses
     * the standard commit listener order so later listeners continue to run
     * after earlier hash/index listeners have staged their changes.
     */
    default void addCommitPublisher(CommitPublisher publisher, Runnable rollbackListener) {
        addCommitListener(publisher, rollbackListener);
    }

    /**
     * Remove a previously registered commit listener.
     */
    default void removeCommitListener(Runnable listener) {
    }

    /**
     * Register a callback invoked when the transaction rolls back (including a
     * commit failure rollback). Used for in-place side effects on temporary
     * objects that do not go through the transaction undo log/schema TDO.
     * The callback runs in reverse registration order and must be idempotent.
     */
    default void addRollbackListener(Runnable listener) {
    }

    /**
     * Apply all registered commit side effects. May be called more than once
     * (idempotent listeners); implementations must run the listeners before
     * publishing commitTimestamp or the committed result.
     */
    default void commitSideEffects() {
    }

    /**
     * Current value of the transaction-local side-effect sequence counter.
     * Mutations that are not represented in the storage undo log allocate a
     * fresh sequence number with {@link #nextSideEffectSequence()} so that
     * savepoint rollback can order them relative to savepoint creation and to
     * regular undo-log records.
     */
    default long getSideEffectSequence() {
        return 0;
    }

    /**
     * Allocate a fresh, strictly increasing side-effect sequence number.
     */
    default long nextSideEffectSequence() {
        return 0;
    }

    /**
     * Mark the side-effect state at the current undo-log/savepoint token as
     * complete. Called after a logical operation (for example one row
     * add/update/remove batch) so a later numeric savepoint captured on the
     * same token keeps those side effects.
     */
    default void markSideEffectStateCurrent() {
    }

    default void addLobTask(Runnable lobTask) {
    }

    default void asyncCommit() {
        asyncCommit(null);
    }

    void asyncCommit(Runnable asyncTask);

    /**
     * Asynchronous commit with an explicit failure callback. On success
     * {@code asyncTask} is invoked exactly once; on commit failure
     * {@code failureHandler} is invoked exactly once instead and
     * {@code asyncTask} is not invoked. Implementations that do not support
     * failure reporting fall back to {@link #asyncCommit(Runnable)}.
     */
    default void asyncCommit(Runnable asyncTask, AsyncHandler<Throwable> failureHandler) {
        asyncCommit(asyncTask);
    }

    void asyncCommitComplete();

    void commit();

    void rollback();

    void rollbackToSavepoint(String name);

    void rollbackToSavepoint(int savepointId);

    /**
     * Roll back to a numeric savepoint using an explicit side-effect boundary
     * captured when the savepoint token was obtained.
     */
    default void rollbackToSavepoint(int savepointId, long sideEffectBoundary) {
        rollbackToSavepoint(savepointId);
    }

    int addWaitingTransaction(Object lockedObject, InternalSession session,
            AsyncHandler<SessionStatus> asyncHandler);

    Transaction getParentTransaction();

    void setParentTransaction(Transaction parentTransaction);

    // 0：未提交，1：已提交，-1: 已回滚
    int getStatus(int savepointId);

    long getCommitTimestamp();
}
