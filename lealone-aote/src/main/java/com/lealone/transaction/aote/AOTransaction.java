/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.transaction.aote;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import com.lealone.agent.SystemOutline;
import com.lealone.agent.SystemOutlineNode;
import com.lealone.common.exceptions.DbException;
import com.lealone.common.logging.Logger;
import com.lealone.common.logging.LoggerFactory;
import com.lealone.common.util.DataUtils;
import com.lealone.db.RunMode;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.AsyncHandler;
import com.lealone.db.lock.Lockable;
import com.lealone.db.scheduler.InternalScheduler;
import com.lealone.db.session.InternalSession;
import com.lealone.db.session.SessionStatus;
import com.lealone.storage.Storage;
import com.lealone.storage.StorageMap;
import com.lealone.storage.StorageSetting;
import com.lealone.storage.type.StorageDataType;
import com.lealone.storage.type.StorageDataTypeFactory;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionMap;
import com.lealone.transaction.aote.lock.RowLock;
import com.lealone.transaction.aote.log.LogSyncService;
import com.lealone.transaction.aote.log.RedoLogRecord;
import com.lealone.transaction.aote.log.RedoLogRecord.LobSave;
import com.lealone.transaction.aote.log.RedoLogRecord.LocalTransactionRLR;
import com.lealone.transaction.aote.log.UndoLog;
import com.lealone.transaction.aote.tm.TransactionManager;

public class AOTransaction implements Transaction {

    private static final Logger logger = LoggerFactory.getLogger(AOTransaction.class);

    // 以下几个public或包级别的字段是在其他地方频繁使用的，
    // 为了使用方便或节省一点点性能开销就不通过getter方法访问了
    public final AOTransactionEngine transactionEngine;
    public final long transactionId;
    public final String transactionName;
    public final LogSyncService logSyncService;
    protected volatile long commitTimestamp;

    protected volatile UndoLog undoLog = new UndoLog(this);
    final RunMode runMode;

    private HashMap<String, Integer> savepoints;
    // Named savepoint -> side-effect sequence at savepoint creation. Distinct
    // names can map to the same undo token when only non-undo-log side effects
    // happened in between, so named savepoints need their own boundary.
    private HashMap<String, Long> savepointSideEffectSequences;
    // Named savepoint -> monotonically increasing creation serial. Used to
    // remove savepoints created inside a failed command even when they share
    // the command-start undo token (SAVEPOINT does not allocate an undo token).
    private HashMap<String, Long> savepointCreationSerials;
    private long savepointCreationCounter;
    // Undo/savepoint token -> side-effect sequence boundary of that token.
    private HashMap<Integer, Long> tokenSideEffectSequences;
    private final java.util.concurrent.atomic.AtomicLong sideEffectSequence = new java.util.concurrent.atomic.AtomicLong();
    private final Object savepointListenerLock = new Object();
    private CopyOnWriteArrayList<SavepointRollbackListener> savepointRollbackListeners;
    private CopyOnWriteArrayList<CommitListenerEntry> commitListeners;
    private InternalSession session;
    private final int isolationLevel;
    private boolean autoCommit;

    private TransactionManager transactionManager;

    // 仅用于测试
    private LinkedList<RowLock> locks; // 行锁
    private int maxCommittedLogId = -1;

    // savepointId对上层保持单调递增，undo log回滚重用logId后旧操作仍能被识别为已回滚。
    private volatile int currentSavepointToken;
    private volatile int committedSavepointToken = -1;
    // tokenBase -> undo log logId，只在回滚产生新generation时记录
    private java.util.ArrayList<int[]> rollbackEpochs;
    // 允许作为"generation base别名"的token -> 其对应的undo log位置。
    // 只有真正被作为回滚目标(或与被回滚到的base处于同一前缀)的token才会进入，
    // 并且在后续回滚截断到更小logId时丢弃那些指向已被截断后缀的token，
    // 避免旧generation普通token在logId复用后误命中新的base。
    private HashMap<Integer, Integer> generationBaseTokens;
    // 已回滚token区间(start -> end)，用不可变数组发布给getStatus并发读取
    private java.util.TreeMap<Integer, Integer> invalidSavepointIntervals;
    private volatile int[] invalidSavepointRanges;
    // 每次回滚截断的token区间及截断到的undo log位置：[fromToken, toToken, baseLogId]。
    // 嵌套ROLLBACK TO SAVEPOINT可能使外层命令开始时的token失效；命令失败回滚
    // 需要把这个旧token解析到截断后的generation base状态，不能直接丢弃部分写入。
    private java.util.ArrayList<int[]> rollbackTruncations;
    private volatile boolean rollbackOnly;

    // Guards commit side effects, commit failure state and async commit
    // callback delivery. onSynced() may be called from an fsync/scheduler
    // thread while the session thread rolls back or completes the commit.
    private final Object commitLock = new Object();
    private ArrayList<CommitListenerEntry> attemptedCommitListeners;
    private CopyOnWriteArrayList<Runnable> rollbackListeners;
    private boolean commitSideEffectsAttempted;
    private boolean commitSideEffectsCompensated;
    private boolean commitPublishAttempted;
    private volatile Throwable commitFailure;
    private Runnable asyncTask;
    private AsyncHandler<Throwable> asyncFailureHandler;
    private boolean asyncTaskDispatched;
    // redo日志已经交给LogSyncService(可能已fsync)，提交失败回滚时必须为它追加abort marker。
    private volatile boolean redoLogSubmitted;
    // 本事务已经开始尝试写redo日志(在调用LogSyncService之前置位)，
    // 即使redoLogSubmitted还没及时置位，并发rollback也必须认为redo可能已经写出。
    private volatile boolean redoLogWriteStarted;
    private volatile boolean rollingBack;

    private static final class CommitListenerEntry {
        final Runnable listener;
        final Runnable rollbackListener;

        CommitListenerEntry(Runnable listener, Runnable rollbackListener) {
            this.listener = listener;
            this.rollbackListener = rollbackListener;
        }
    }

    // 显式记录事务的最终结果。空事务没有undo log，commitTimestamp会保持0，
    // 仅靠maxCommittedLogId无法区分“空事务已提交”和“已回滚”。
    private static final int RESULT_NONE = 0;
    private static final int RESULT_COMMITTED = 1;
    private static final int RESULT_ROLLED_BACK = -1;
    private volatile int transactionResult = RESULT_NONE;

    public AOTransaction(AOTransactionEngine engine, long tid, RunMode runMode, int level) {
        this(engine, tid, runMode, level, null);
    }

    public AOTransaction(AOTransactionEngine engine, long tid, RunMode runMode, int level,
            String hostAndPort) {
        transactionEngine = engine;
        transactionId = tid;
        transactionName = getTransactionName(hostAndPort, tid);
        isolationLevel = level;
        logSyncService = engine.getLogSyncService();
        this.runMode = runMode;
    }

    public AOTransactionEngine getTransactionEngine() {
        return transactionEngine;
    }

    public UndoLog getUndoLog() {
        return undoLog;
    }

    public void addLock(RowLock lock) {
        if (locks == null)
            locks = new LinkedList<>();
        locks.add(lock);
    }

    public void removeLock(RowLock lock) {
        if (locks != null)
            locks.remove(lock);
    }

    // 无论是提交还是回滚都需要解锁
    private void unlock() {
        LinkedList<RowLock> list = locks;
        locks = null;
        if (list != null) {
            Throwable failure = null;
            for (RowLock lock : list) {
                try {
                    lock.unlock(getSession(), true, null);
                } catch (Throwable t) {
                    if (failure == null)
                        failure = t;
                    else if (failure != t)
                        failure.addSuppressed(t);
                }
            }
            if (failure != null)
                throw toRuntime(failure);
        }
    }

    @Override
    public String getTransactionName() {
        return transactionName;
    }

    @Override
    public void setSession(InternalSession session) {
        this.session = session;
        autoCommit = session.isAutoCommit();
    }

    @Override
    public InternalSession getSession() {
        return session;
    }

    public boolean isUpdateCommand() {
        return session != null && !session.isQueryCommand();
    }

    public boolean isCommitted() {
        int result = transactionResult;
        if (result == RESULT_COMMITTED)
            return true;
        if (result == RESULT_ROLLED_BACK)
            return false;
        return commitTimestamp > 0;
    }

    /**
     * redo日志入队/写入前检查事务是否已经回滚或正在回滚。RedoLog.save在写
     * 记录前调用，避免已回滚事务的redo被fsync后再被重启重放。
     * 注意Periodic模式下已正常提交的事务在后台写完redo前就已经closed且
     * transactionResult=COMMITTED，这种事务仍然必须写redo。
     */
    public boolean isRedoLogInvalidated() {
        // 必须先读isClosed()再读volatile transactionResult，保证不会读到
        // "result还是NONE，但undoLog已经被提交线程清空"的撕裂状态。
        // 提交路径先写RESULT_COMMITTED再把undoLog置null，回滚路径先写
        // RESULT_ROLLED_BACK再置null，因此看到closed时再读result必然能看到终态。
        boolean closed = isClosed();
        int result = transactionResult;
        if (result == RESULT_COMMITTED)
            return false;
        if (result == RESULT_ROLLED_BACK)
            return true;
        if (closed) {
            // 防御性复读一次；closed且没有COMMITTED结果的事务不可再提交。
            result = transactionResult;
            if (result == RESULT_COMMITTED)
                return false;
            if (result == RESULT_ROLLED_BACK)
                return true;
            return true;
        }
        // 只有未提交的rollingBack/rollbackOnly才使redo失效；
        // 已提交事务即使之后被标rollbackOnly也必须保留redo。
        return rollingBack || rollbackOnly;
    }

    public boolean isRedoLogSubmitted() {
        return redoLogSubmitted;
    }

    public int getTransactionResult() {
        return transactionResult;
    }

    @Override
    public boolean isClosed() {
        return undoLog == null;
    }

    @Override
    public boolean isWaiting() {
        return session != null && (session.getStatus() == SessionStatus.WAITING);
    }

    @Override
    public int getIsolationLevel() {
        return isolationLevel;
    }

    @Override
    public long getTransactionId() {
        return transactionId;
    }

    @Override
    public boolean isAutoCommit() {
        return autoCommit;
    }

    @Override
    public void setAutoCommit(boolean autoCommit) {
        this.autoCommit = autoCommit;
    }

    @Override
    public boolean isLocal() {
        return true;
    }

    @Override
    public <K, V> TransactionMap<K, V> openMap(String name, Storage storage) {
        return openMap(name, null, null, storage);
    }

    @Override
    public <K, V> AOTransactionMap<K, V> openMap(String name, StorageDataType keyType,
            StorageDataType valueType, Storage storage) {
        return openMap(name, keyType, valueType, storage, null);
    }

    @Override
    public <K, V> AOTransactionMap<K, V> openMap(String name, StorageDataType keyType,
            StorageDataType valueType, Storage storage, Map<String, String> parameters) {
        checkNotClosed();
        if (keyType == null)
            keyType = StorageDataTypeFactory.getObjectType();
        if (valueType == null)
            valueType = StorageDataTypeFactory.getObjectType();
        valueType = new TransactionalValueType(valueType, storage.isByteStorage());

        if (parameters == null)
            parameters = new HashMap<>(1);
        if (runMode == RunMode.SHARDING && !parameters.containsKey(StorageSetting.RUN_MODE.name()))
            parameters.put(StorageSetting.RUN_MODE.name(), runMode.name());

        storage.registerEventListener(transactionEngine);
        StorageMap<K, Lockable> map = storage.openMap(name, keyType, valueType, parameters);
        return createTransactionMap(map, parameters);
    }

    protected <K, V> AOTransactionMap<K, V> createTransactionMap(StorageMap<K, Lockable> map,
            Map<String, String> parameters) {
        return new AOTransactionMap<>(this, map);
    }

    @Override
    public void addSavepoint(String name) {
        checkNotClosed();
        if (savepoints == null)
            savepoints = new HashMap<>();

        int token = getSavepointId();
        savepoints.put(name, token);
        if (savepointSideEffectSequences == null)
            savepointSideEffectSequences = new HashMap<>();
        savepointSideEffectSequences.put(name, Long.valueOf(sideEffectSequence.get()));
        if (savepointCreationSerials == null)
            savepointCreationSerials = new HashMap<>();
        savepointCreationSerials.put(name, Long.valueOf(savepointCreationCounter++));
    }

    @Override
    public int getSavepointId() {
        UndoLog ul = undoLog;
        if (ul == null)
            return 0;
        else
            return currentSavepointToken;
    }

    @Override
    public boolean hasSavepoints() {
        HashMap<String, Integer> sp = savepoints;
        return sp != null && !sp.isEmpty();
    }

    @Override
    public int getCurrentUndoLogId() {
        UndoLog ul = undoLog;
        return ul != null ? ul.getLogId() : 0;
    }

    @Override
    public long getSavepointCreationWatermark() {
        return savepointCreationCounter;
    }

    @Override
    public void setRollbackOnly() {
        rollbackOnly = true;
    }

    @Override
    public boolean isRollbackOnly() {
        return rollbackOnly;
    }

    @Override
    public long getSideEffectSequence() {
        return sideEffectSequence.get();
    }

    @Override
    public long nextSideEffectSequence() {
        if (undoLog == null || isClosed())
            return 0;
        return sideEffectSequence.incrementAndGet();
    }

    @Override
    public void markSideEffectStateCurrent() {
        if (undoLog == null || isClosed())
            return;
        putTokenSideEffectSequence(currentSavepointToken, sideEffectSequence.get());
    }

    private void putTokenSideEffectSequence(int token, long sequence) {
        if (tokenSideEffectSequences == null)
            tokenSideEffectSequences = new HashMap<>();
        tokenSideEffectSequences.put(Integer.valueOf(token), Long.valueOf(sequence));
    }

    private long resolveTokenSideEffectSequence(int token) {
        Long sequence = tokenSideEffectSequences == null ? null
                : tokenSideEffectSequences.get(Integer.valueOf(token));
        // Token 0 is the transaction start state (sequence 0). Any other
        // token is created either by an undo-log record or by a rollback,
        // both of which record the current side-effect sequence.
        return sequence != null ? sequence.longValue() : 0L;
    }

    @Override
    public void addSavepointRollbackListener(SavepointRollbackListener listener) {
        if (listener == null)
            return;
        synchronized (savepointListenerLock) {
            if (isClosed())
                return;
            CopyOnWriteArrayList<SavepointRollbackListener> listeners = savepointRollbackListeners;
            if (listeners == null) {
                listeners = new CopyOnWriteArrayList<>();
                savepointRollbackListeners = listeners;
            }
            listeners.addIfAbsent(listener);
        }
    }

    @Override
    public void removeSavepointRollbackListener(SavepointRollbackListener listener) {
        if (listener == null)
            return;
        synchronized (savepointListenerLock) {
            CopyOnWriteArrayList<SavepointRollbackListener> listeners = savepointRollbackListeners;
            if (listeners != null)
                listeners.remove(listener);
        }
    }

    @Override
    public void addCommitListener(Runnable listener) {
        addCommitListener(listener, null);
    }

    @Override
    public void addCommitListener(Runnable listener, Runnable rollbackListener) {
        if (listener == null)
            return;
        synchronized (savepointListenerLock) {
            if (isClosed())
                return;
            CopyOnWriteArrayList<CommitListenerEntry> listeners = commitListeners;
            if (listeners == null) {
                listeners = new CopyOnWriteArrayList<>();
                commitListeners = listeners;
            }
            for (CommitListenerEntry entry : listeners) {
                if (entry.listener == listener || entry.listener.equals(listener)) {
                    if (entry.rollbackListener == rollbackListener)
                        return;
                    listeners.remove(entry);
                    break;
                }
            }
            listeners.add(new CommitListenerEntry(listener, rollbackListener));
        }
    }

    @Override
    public void removeCommitListener(Runnable listener) {
        if (listener == null)
            return;
        synchronized (savepointListenerLock) {
            CopyOnWriteArrayList<CommitListenerEntry> listeners = commitListeners;
            if (listeners != null) {
                for (CommitListenerEntry entry : listeners) {
                    if (entry.listener == listener || entry.listener.equals(listener))
                        listeners.remove(entry);
                }
            }
        }
    }

    @Override
    public void addRollbackListener(Runnable listener) {
        if (listener == null)
            return;
        synchronized (savepointListenerLock) {
            if (isClosed())
                return;
            if (rollbackListeners == null)
                rollbackListeners = new CopyOnWriteArrayList<>();
            rollbackListeners.addIfAbsent(listener);
        }
    }

    private void notifyRollbackListeners() {
        CopyOnWriteArrayList<Runnable> listeners;
        synchronized (savepointListenerLock) {
            listeners = rollbackListeners;
            rollbackListeners = null;
        }
        if (listeners == null || listeners.isEmpty())
            return;
        for (int i = listeners.size() - 1; i >= 0; i--) {
            try {
                listeners.get(i).run();
            } catch (Throwable t) {
                logger.warn("Rollback listener failed", t);
            }
        }
    }

    @Override
    public void commitSideEffects() {
        Throwable failure = null;
        synchronized (commitLock) {
            try {
                if (commitFailure != null)
                    throw commitFailure;
                applyCommitSideEffectsLocked();
            } catch (Throwable t) {
                failure = t;
            }
        }
        if (failure != null)
            throw toRuntime(failure);
    }

    private void applyCommitSideEffectsLocked() throws Throwable {
        if (commitSideEffectsAttempted) {
            if (commitFailure != null)
                throw commitFailure;
            return;
        }
        commitSideEffectsAttempted = true;
        CopyOnWriteArrayList<CommitListenerEntry> listeners;
        synchronized (savepointListenerLock) {
            listeners = commitListeners;
        }
        if (listeners == null || listeners.isEmpty())
            return;
        if (attemptedCommitListeners == null)
            attemptedCommitListeners = new ArrayList<>(listeners.size());
        for (CommitListenerEntry entry : listeners) {
            attemptedCommitListeners.add(entry);
            try {
                entry.listener.run();
            } catch (Throwable t) {
                if (commitFailure == null)
                    commitFailure = t;
                else if (commitFailure != t)
                    commitFailure.addSuppressed(t);
                compensateCommitSideEffectsLocked(commitFailure);
                throw t;
            }
        }
    }

    /**
     * Publish phase for commit listeners implementing
     * {@link Transaction.CommitPublisher}. Runs after every apply listener
     * succeeded, acquires all publisher locks in deterministic order,
     * re-validates and applies the staged state, assigns the commit timestamp
     * while still holding the publish locks, then lets each publisher release
     * reservations/wake waiters before unlocking. A failure here compensates
     * every attempted listener in reverse order while the locks are held.
     */
    private void applyCommitPublishLocked() throws Throwable {
        if (commitPublishAttempted) {
            if (commitFailure != null)
                throw commitFailure;
            return;
        }
        commitPublishAttempted = true;
        ArrayList<CommitPublisher> publishers = null;
        ArrayList<CommitListenerEntry> attempted = attemptedCommitListeners;
        if (attempted != null) {
            for (int i = 0, size = attempted.size(); i < size; i++) {
                CommitListenerEntry entry = attempted.get(i);
                if (entry.listener instanceof CommitPublisher) {
                    if (publishers == null)
                        publishers = new ArrayList<>(size);
                    publishers.add((CommitPublisher) entry.listener);
                }
            }
        }
        int count = publishers == null ? 0 : publishers.size();
        if (count > 1) {
            publishers.sort((a, b) -> Long.compare(a.getPublishLockOrder(),
                    b.getPublishLockOrder()));
        }
        int locked = 0;
        Throwable failure = null;
        try {
            for (int i = 0; i < count; i++) {
                publishers.get(i).lockPublish();
                locked++;
            }
            for (int i = 0; i < count; i++) {
                publishers.get(i).validatePublish();
            }
            for (int i = 0; i < count; i++) {
                publishers.get(i).publish();
            }
            // Publish the commit timestamp only after every index publisher
            // applied its changes and while all publish locks are still held.
            if (commitTimestamp == 0)
                commitTimestamp = transactionEngine.nextTransactionId();
            for (int i = 0; i < count; i++) {
                publishers.get(i).completePublish();
            }
        } catch (Throwable t) {
            failure = t;
            compensateCommitSideEffectsLocked(t);
            if (commitFailure == null)
                commitFailure = t;
            else if (commitFailure != t)
                commitFailure.addSuppressed(t);
            failure = commitFailure;
        } finally {
            for (int i = locked - 1; i >= 0; i--) {
                try {
                    publishers.get(i).unlockPublish();
                } catch (Throwable t) {
                    logger.warn("Failed to release commit publish lock", t);
                }
            }
        }
        if (failure != null)
            throw failure;
    }

    private void compensateCommitSideEffectsLocked(Throwable primaryFailure) {
        if (commitSideEffectsCompensated)
            return;
        commitSideEffectsCompensated = true;
        if (attemptedCommitListeners == null)
            return;
        for (int i = attemptedCommitListeners.size() - 1; i >= 0; i--) {
            CommitListenerEntry entry = attemptedCommitListeners.get(i);
            if (entry.rollbackListener != null) {
                try {
                    entry.rollbackListener.run();
                } catch (Throwable t) {
                    logger.warn("Commit listener rollback compensation failed", t);
                    if (primaryFailure != null && primaryFailure != t)
                        primaryFailure.addSuppressed(t);
                }
            }
        }
        attemptedCommitListeners.clear();
    }

    private void notifySavepointRollbackListeners(int savepointToken, int toUndoLogId,
            long sideEffectBoundary) {
        CopyOnWriteArrayList<SavepointRollbackListener> listeners;
        synchronized (savepointListenerLock) {
            listeners = savepointRollbackListeners;
        }
        if (listeners == null || listeners.isEmpty())
            return;
        for (SavepointRollbackListener listener : listeners) {
            try {
                listener.onRollbackToSavepoint(savepointToken, toUndoLogId, sideEffectBoundary);
            } catch (Throwable t) {
                logger.warn("SavepointRollbackListener failed", t);
            }
        }
    }

    public void onUndoLogAdded() {
        if (undoLog != null) {
            currentSavepointToken++;
            putTokenSideEffectSequence(currentSavepointToken, sideEffectSequence.get());
        }
    }

    protected Runnable lobTask;

    @Override
    public void addLobTask(Runnable lobTask) {
        this.lobTask = lobTask;
    }

    private void writeRedoLog(boolean asyncCommit) {
        // 同一条语句会被重复stop，此时事务可能已经提交结束，不用再写一次redo log；
        // 但异步提交的完成回调必须补上，否则这条语句永远等不到响应(客户端挂死)。
        // 不能用checkNotClosed()抛异常：ServerSession.commit/rollback没有try/finally，
        // 这里抛出去会让session上的transaction引用悬空，后续语句跟着出问题。
        UndoLog ul = undoLog;
        if (ul == null) {
            if (asyncCommit)
                asyncCommitComplete();
            return;
        }
        if (session != null && !session.isRedoLogEnabled()) {
            if (lobTask != null)
                lobTask.run();
            // 非redo提交也必须分配commitTimestamp并执行commit side effects。
            // onSynced/commitSideEffects内部幂等，重复调用不会二次执行listener。
            onSynced();
            if (asyncCommit)
                asyncCommitComplete();
            return;
        }
        if (logSyncService.needSync() && ul.isNotEmpty()) {
            ul.prepareWrite();
            // 固定本次事务redo记录/abort marker使用的run epoch；后续即使又打开
            // 其他map推进引擎epoch，本事务的marker与记录也必须使用同一个epoch。
            ul.captureRedoEpoch(transactionEngine.getRedoEpoch());
            RedoLogRecord r = new LocalTransactionRLR(ul, null);
            if (lobTask != null)
                r = new LobSave(lobTask, r);
            // 在把事务暴露给LogSyncService之前记录：此后并发rollback必须
            // 追加abort marker，不能只看redoLogSubmitted是否已经置位。
            redoLogWriteStarted = true;
            if (asyncCommit) {
                logSyncService.asyncWrite(this, r);
            } else {
                logSyncService.syncWrite(this, r);
            }
        } else {
            if (lobTask != null)
                lobTask.run();
            // 空事务(只读事务或只改TDO/临时对象的DDL)没有undo log/redo log，
            // 也必须在提交时刻分配单调递增的commitTimestamp：否则RR快照和
            // TransactionalDbObjects只能等到之后首次访问再补分配时间戳，
            // 会把真实提交时刻错误推迟到RR事务开始之后。
            onSynced();
            // 不需要事务日志同步，可以直接提交事务了
            if (asyncCommit)
                asyncCommitComplete();
        }
    }

    public void markRedoLogSubmitted() {
        redoLogSubmitted = true;
    }

    @Override
    public void onSynced() {
        Throwable failure = null;
        synchronized (commitLock) {
            // 只有真正已提交(COMMITTED)且已发布commitTimestamp才幂等返回。
            if (transactionResult == RESULT_COMMITTED && commitTimestamp > 0)
                return;
            if (transactionResult == RESULT_ROLLED_BACK) {
                // 不能静默返回：否则同步提交(writeRedoLog后同步等待fsync)会
                // 误以为提交成功，而事务数据已经被并发rollback撤销。
                failure = commitFailure != null ? commitFailure
                        : DbException.get(ErrorCode.GENERAL_ERROR_1,
                                "Transaction was rolled back before commit could complete");
            } else if (commitFailure != null) {
                failure = commitFailure;
            } else if (isClosed()) {
                failure = DbException.get(ErrorCode.GENERAL_ERROR_1, "Transaction is closed");
            } else {
                try {
                    // Hash/index side effects must be in place before the
                    // transaction becomes visible (isCommitted()/commitTimestamp).
                    // A reader that sees the committed primary row must also
                    // find its pending index key.
                    applyCommitSideEffectsLocked();
                    // 这一步很重要！！！
                    // 生成commitTimestamp的时机很严格，需要等到redo log sync完成后才能生成，
                    // checkpoint线程和可重复读的事务都依赖它。
                    // Apply the staged index changes and publish the commit
                    // timestamp inside the same index publish-lock critical
                    // section so queries never observe a half-published state.
                    applyCommitPublishLocked();
                    return;
                } catch (Throwable t) {
                    failure = t;
                }
            }
        }
        if (failure != null)
            throw toRuntime(failure);
    }

    @Override
    public void onCommitFailure(Throwable cause) {
        if (cause == null)
            return;
        synchronized (commitLock) {
            if (commitFailure == null)
                commitFailure = cause;
            else if (commitFailure != cause)
                commitFailure.addSuppressed(cause);
            rollbackOnly = true;
        }
    }

    @Override
    public Throwable getCommitFailure() {
        return commitFailure;
    }

    @Override
    public void asyncCommit(Runnable asyncTask) {
        asyncCommit(asyncTask, null);
    }

    @Override
    public void asyncCommit(Runnable asyncTask, AsyncHandler<Throwable> failureHandler) {
        if (rollbackOnly)
            throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                    "Transaction is marked rollback-only");
        synchronized (commitLock) {
            this.asyncTask = asyncTask;
            this.asyncFailureHandler = failureHandler;
            this.asyncTaskDispatched = false;
        }
        SystemOutline.createNode(SystemOutlineNode.asyncCommit);
        try {
            writeRedoLog(true);
        } catch (Throwable t) {
            boolean dispatched;
            synchronized (commitLock) {
                dispatched = asyncTaskDispatched;
            }
            if (dispatched) {
                // The completion callback already ran (and failed); do not
                // deliver a second (failure) result.
                throw toRuntime(t);
            }
            Throwable failure;
            synchronized (commitLock) {
                if (commitFailure == null)
                    commitFailure = t;
                else if (commitFailure != t)
                    commitFailure.addSuppressed(t);
                failure = commitFailure;
                rollbackAfterCommitFailureLocked(failure, true);
            }
            dispatchAsyncFailure(failure);
        }
    }

    @Override
    public void asyncCommitComplete() {
        Throwable failure = null;
        boolean success = false;
        AOTransaction other = null;
        synchronized (commitLock) {
            if (transactionResult == RESULT_COMMITTED) {
                success = true;
            } else if (transactionResult == RESULT_ROLLED_BACK || isClosed()) {
                failure = commitFailure != null ? commitFailure
                        : DbException.get(ErrorCode.GENERAL_ERROR_1,
                                "Transaction was rolled back");
            } else {
                AOTransaction removed = transactionManager.removeTransaction(transactionId,
                        bitIndex);
                if (removed == null) {
                    failure = commitFailure != null ? commitFailure
                            : DbException.get(ErrorCode.GENERAL_ERROR_1,
                                    "Transaction is closed");
                } else if (removed == this) {
                    RuntimeException f = finishCommitAfterRemoval();
                    if (f != null)
                        failure = f;
                    else
                        success = true;
                } else {
                    other = removed;
                }
            }
        }
        if (other != null) {
            RuntimeException f = other.finishCommitAfterRemoval();
            if (f != null)
                failure = f;
            else
                success = true;
        }
        if (failure != null) {
            synchronized (commitLock) {
                if (commitFailure == null)
                    commitFailure = failure;
                else if (commitFailure != failure)
                    commitFailure.addSuppressed(failure);
                rollbackAfterCommitFailureLocked(commitFailure, false);
                failure = commitFailure;
            }
            dispatchAsyncFailure(failure);
        } else if (success) {
            dispatchAsyncSuccess();
        }
    }

    private void dispatchAsyncSuccess() {
        Runnable task;
        synchronized (commitLock) {
            if (asyncTaskDispatched)
                return;
            // 回调只跑一次：writeRedoLog 发现事务已结束时会补调本方法(否则语句等不到响应)，
            // 那种情况下第一次提交已经跑过回调，这里必须先取走再置空，避免客户端收到两次响应
            asyncTaskDispatched = true;
            task = asyncTask;
            asyncTask = null;
            asyncFailureHandler = null;
        }
        if (task != null) {
            try {
                task.run();
            } catch (RuntimeException e) {
                throw DbException.convert(e);
            }
        }
    }

    private void dispatchAsyncFailure(Throwable failure) {
        AsyncHandler<Throwable> handler;
        synchronized (commitLock) {
            if (asyncTaskDispatched)
                return;
            asyncTaskDispatched = true;
            handler = asyncFailureHandler;
            asyncTask = null;
            asyncFailureHandler = null;
        }
        if (handler != null) {
            try {
                handler.handle(failure);
            } catch (RuntimeException e) {
                throw DbException.convert(e);
            }
        } else {
            logger.warn("Async transaction commit failed without failure handler", failure);
        }
    }

    @Override
    public void commit() {
        commitLocal();
    }

    private void commitLocal() {
        if (rollbackOnly)
            throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                    "Transaction is marked rollback-only");
        try {
            writeRedoLog(false);
            // redo写/fsync期间可能被并发rollback/关闭，commitFinal之前必须
            // 重新确认事务仍然可以提交，否则客户端会收到成功但数据已回滚。
            checkCommittableAfterRedoLog();
            commitFinal();
        } catch (Throwable t) {
            Throwable failure;
            synchronized (commitLock) {
                if (commitFailure == null)
                    commitFailure = t;
                else if (commitFailure != t)
                    commitFailure.addSuppressed(t);
                failure = commitFailure;
                rollbackAfterCommitFailureLocked(failure, true);
            }
            throw toRuntime(failure);
        }
    }

    private void checkCommittableAfterRedoLog() {
        synchronized (commitLock) {
            if (transactionResult == RESULT_COMMITTED && commitTimestamp > 0)
                return;
            if (transactionResult == RESULT_ROLLED_BACK) {
                if (commitFailure != null)
                    throw toRuntime(commitFailure);
                throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                        "Transaction was rolled back before commit could complete");
            }
            if (commitFailure != null)
                throw toRuntime(commitFailure);
            if (isClosed()) {
                throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                        "Transaction is closed before commit could complete");
            }
        }
    }

    protected void commitFinal() {
        commitFinal(transactionId, bitIndex);
    }

    // tid在分布式场景下可能是其他事务的tid
    protected void commitFinal(long tid, int bitIndex) {
        // 避免并发提交(TransactionValidator线程和其他读写线程都有可能在检查到分布式事务有效后帮助提交最终事务)
        AOTransaction t = transactionManager.removeTransaction(tid, bitIndex);
        if (t == null) {
            if (transactionId == tid) {
                // removeTransaction返回null既可能是并发提交已经成功(幂等)，
                // 也可能是并发rollback/失败清理已经把事务移除并回滚，必须区分。
                synchronized (commitLock) {
                    if (transactionResult == RESULT_COMMITTED && commitTimestamp > 0)
                        return;
                    if (transactionResult == RESULT_ROLLED_BACK) {
                        if (commitFailure != null)
                            throw toRuntime(commitFailure);
                        throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                                "Transaction was rolled back before commit could complete");
                    }
                    if (commitFailure != null)
                        throw toRuntime(commitFailure);
                    if (isClosed()) {
                        throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                                "Transaction was closed before commit could complete");
                    }
                    // 事务仍打开但已不在事务管理器里：说明被其他路径移除却未提交，
                    // 不能把这次提交当成成功。
                    throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                            "Transaction was removed before commit could complete");
                }
            }
            // 非本地tid(兼容分布式场景)：没有本地状态可判定，保持原有幂等语义。
            return;
        }
        RuntimeException failure = t.finishCommitAfterRemoval();
        if (failure != null)
            throw failure;
    }

    // Caller has already removed this transaction from its TransactionManager.
    private RuntimeException finishCommitAfterRemoval() {
        Throwable failure = null;
        synchronized (commitLock) {
            if (transactionResult == RESULT_COMMITTED)
                return null;
            if (isClosed() || transactionResult == RESULT_ROLLED_BACK) {
                failure = commitFailure != null ? commitFailure
                        : DbException.get(ErrorCode.GENERAL_ERROR_1,
                                "Transaction is closed");
                compensateCommitSideEffectsLocked(failure);
            } else {
                try {
                    if (commitFailure != null)
                        throw commitFailure;
                    // onSynced() applies side effects before publishing
                    // commitTimestamp. Only run them here when no redo-log
                    // sync path called onSynced (for example an empty
                    // transaction with no undo log or a remote commit).
                    if (commitTimestamp == 0) {
                        applyCommitSideEffectsLocked();
                        applyCommitPublishLocked();
                    }
                    UndoLog ul = undoLog;
                    if (ul == null)
                        throw DbException.get(ErrorCode.GENERAL_ERROR_1, "Transaction is closed");
                    // 可回滚的logical commit：只更新oldValueCache等可恢复状态，
                    // 任何失败仍走rollbackAfterCommitFailureLocked清掉发布可见
                    // 时间戳并补偿索引。
                    int committedLogId = ul.commit(transactionEngine);
                    maxCommittedLogId = committedLogId;
                    committedSavepointToken = currentSavepointToken;
                    // 提交点：从这里开始事务不可回滚。不可逆的页面删除/内存统计
                    // 清理在COMMITTED之后执行，即使失败也不能回滚已提交的主表/索引。
                    transactionResult = RESULT_COMMITTED;
                    // 逻辑提交已成功：现在才释放索引键保留/等待者，保证发布后
                    // undoLog.commit失败回滚窗口内并发事务不能抢占唯一键。
                    finalizeCommittedPublishersLocked();
                    RuntimeException finalizeError = ul.commitFinalize(transactionEngine);
                    if (finalizeError != null) {
                        logger.warn("Failed to finalize committed undo log cleanup for transaction "
                                + transactionName, finalizeError);
                    }
                    try {
                        endTransactionLocked(false);
                    } catch (Throwable t) {
                        // 已提交后清理失败不能再回滚/补偿索引，保证主表/索引与
                        // COMMITTED状态一致；把清理错误带回调用方。
                        logger.warn("Failed to finish commit cleanup for committed transaction "
                                + transactionName, t);
                        failure = t;
                    }
                    if (failure != null)
                        return toRuntime(failure);
                    return null;
                } catch (Throwable t) {
                    if (transactionResult == RESULT_COMMITTED) {
                        // 已过提交点：rollback分支只做幂等清理，不再回滚数据或补偿索引
                        logger.warn("Post-commit failure for committed transaction "
                                + transactionName, t);
                        try {
                            endTransactionLocked(false);
                        } catch (Throwable ignore) {
                        }
                        return toRuntime(t);
                    }
                    if (commitFailure == null)
                        commitFailure = t;
                    else if (commitFailure != t)
                        commitFailure.addSuppressed(t);
                    failure = commitFailure;
                    rollbackAfterCommitFailureLocked(failure, false);
                }
            }
        }
        return toRuntime(failure);
    }

    /**
     * Must be called with commitLock held after the logical undo-log commit
     * succeeded (transactionResult == RESULT_COMMITTED). Runs publisher
     * finalization (for example releasing hash-index key reservations).
     */
    private void finalizeCommittedPublishersLocked() {
        ArrayList<CommitListenerEntry> entries = attemptedCommitListeners;
        if (entries == null || entries.isEmpty())
            return;
        for (int i = 0, size = entries.size(); i < size; i++) {
            CommitListenerEntry entry = entries.get(i);
            if (entry.listener instanceof CommitPublisher) {
                try {
                    ((CommitPublisher) entry.listener).finalizePublish();
                } catch (Throwable t) {
                    logger.warn("Failed to finalize committed publisher", t);
                }
            }
        }
    }

    private void rollbackAfterCommitFailureLocked(Throwable failure, boolean removeFromManager) {
        if (transactionResult == RESULT_COMMITTED) {
            // 发布后已进入不可回滚点：保持主表/索引/事务状态一致，不补偿也不回滚。
            try {
                endTransactionLocked(false);
            } catch (Throwable t) {
                if (failure != null && failure != t)
                    failure.addSuppressed(t);
                logger.warn("Failed to clean committed transaction after post-commit failure", t);
            }
            return;
        }
        // RESULT_ROLLED_BACK路径必须清除已发布的commitTimestamp，否则
        // TransactionalValue/checkpoint/其他事务仍会按isCommitted=true看到它。
        commitTimestamp = 0;
        if (isClosed()) {
            if (transactionResult == RESULT_NONE)
                transactionResult = RESULT_ROLLED_BACK;
            notifyRollbackListeners();
            compensateCommitSideEffectsLocked(failure);
            return;
        }
        try {
            if (undoLog != null)
                rollbackToInternal(0);
        } catch (Throwable t) {
            if (failure != null && failure != t)
                failure.addSuppressed(t);
            logger.warn("Failed to rollback transaction after commit failure", t);
        }
        appendAbortMarkers(failure);
        notifyRollbackListeners();
        maxCommittedLogId = -2;
        if (transactionResult == RESULT_NONE)
            transactionResult = RESULT_ROLLED_BACK;
        commitTimestamp = 0;
        rollbackOnly = true;
        compensateCommitSideEffectsLocked(failure);
        try {
            endTransactionLocked(removeFromManager);
        } catch (Throwable t) {
            if (failure != null && failure != t)
                failure.addSuppressed(t);
            logger.warn("Failed to end transaction after commit failure rollback", t);
        }
    }

    /**
     * A failed commit may already have durable redo records (for example in
     * instant log-sync mode where the redo log is fsynced before commit side
     * effects run). Append an abort marker to every map's redo log involved in
     * this transaction so recovery skips those records after a restart.
     */
    private Throwable appendAbortMarkers(Throwable failure) {
        if (!redoLogSubmitted && !redoLogWriteStarted)
            return null;
        UndoLog ul = undoLog;
        if (ul == null)
            return null;
        Map<StorageMap<?, ?>, ?> maps = ul.getMaps();
        if (maps == null || maps.isEmpty())
            return null;
        LogSyncService[] services = transactionEngine.getLogSyncServices();
        if (services == null)
            return null;
        long epoch = ul.getRedoEpoch();
        HashMap<Integer, ArrayList<StorageMap<?, ?>>> grouped = null;
        for (StorageMap<?, ?> map : maps.keySet()) {
            // closed map也要交给RedoLog处理：RedoLog会为它走sidecar fallback，
            // 提前跳过会让已落盘redo的失败事务在恢复时被重放。
            if (map == null || map.isInMemory())
                continue;
            int index = map.getRedoLogServiceIndex();
            if (index < 0 || index >= services.length || services[index] == null)
                continue;
            if (grouped == null)
                grouped = new HashMap<>();
            ArrayList<StorageMap<?, ?>> list = grouped.get(index);
            if (list == null) {
                list = new ArrayList<>(2);
                grouped.put(index, list);
            }
            list.add(map);
        }
        if (grouped == null)
            return null;
        Throwable markerFailure = null;
        for (Map.Entry<Integer, ArrayList<StorageMap<?, ?>>> entry : grouped.entrySet()) {
            try {
                services[entry.getKey()].getRedoLog().appendAbortMarker(epoch, transactionId,
                        entry.getValue());
            } catch (Throwable t) {
                logger.warn("Failed to append abort marker for transaction " + transactionName, t);
                if (failure != null && failure != t)
                    failure.addSuppressed(t);
                if (markerFailure == null)
                    markerFailure = t;
                else if (markerFailure != t)
                    markerFailure.addSuppressed(t);
            }
        }
        return markerFailure;
    }

    private void endTransactionLocked(boolean remove) {
        savepoints = null;
        savepointSideEffectSequences = null;
        savepointCreationSerials = null;
        tokenSideEffectSequences = null;
        rollbackTruncations = null;
        attemptedCommitListeners = null;
        undoLog = null;
        synchronized (savepointListenerLock) {
            savepointRollbackListeners = null;
            commitListeners = null;
            rollbackListeners = null;
        }
        Throwable failure = null;
        if (remove) {
            try {
                transactionManager.removeTransaction(transactionId, bitIndex);
            } catch (Throwable t) {
                failure = t;
            }
        }
        try {
            unlock();
        } catch (Throwable t) {
            if (failure == null)
                failure = t;
            else if (failure != t)
                failure.addSuppressed(t);
        }
        if (failure != null)
            throw toRuntime(failure);
    }

    @Override
    public int addWaitingTransaction(Object lockedObject, InternalSession session,
            AsyncHandler<SessionStatus> asyncHandler) {
        // 如果已经提交了，通知重试
        if (isClosed())
            return OPERATION_NEED_RETRY;
        if (session == null) // 单元测试时session为null
            return OPERATION_NEED_WAIT;

        SessionStatus oldSessionStatus = session.getStatus();
        // 异步回调的路径也要记录在等谁，否则LOCK_TIMEOUT检查看不到等待状态
        session.setLockedBy(SessionStatus.WAITING, this, lockedObject);
        Throwable timeoutError = session.getLockTimeoutError();
        if (timeoutError != null) {
            // getLockTimeoutError()已经回滚事务并把session状态改成TRANSACTION_NOT_START；
            // 这里必须清掉刚设置的lockWaitInfo(否则下次等锁会复用旧的lockStartTime而立刻超时)
            session.setLockedBy(session.getStatus(), null, null);
            throw DbException.convert(timeoutError);
        }
        if (asyncHandler != null) {
            asyncHandler.handle(SessionStatus.WAITING);
        }

        this.session.addWaitingScheduler(session.getScheduler());

        // 如果已经提交了，要恢复到原来的状态，通知重试
        if (isClosed()) {
            session.setLockedBy(oldSessionStatus, null, null);
            if (asyncHandler != null) {
                asyncHandler.handle(null);
            }
            return OPERATION_NEED_RETRY;
        }
        return OPERATION_NEED_WAIT;
    }

    @Override
    public void rollback() {
        Throwable rollbackError = null;
        Throwable markerFailure = null;
        synchronized (commitLock) {
            try {
                checkNotClosed();
                rollingBack = true;
                // 全事务回滚不依赖savepoint token是否已失效(例如语句内行级重试
                // 可能已经把token 0标记为invalid)，直接回滚到undo log起点。
                rollbackToInternal(0);
            } catch (Throwable t) {
                rollbackError = t;
            } finally {
                maxCommittedLogId = -2;
                if (transactionResult == RESULT_NONE)
                    transactionResult = RESULT_ROLLED_BACK;
                if (transactionResult != RESULT_COMMITTED) {
                    commitTimestamp = 0;
                    notifyRollbackListeners();
                    // redo日志已经入队/落盘但事务未提交时，普通rollback也必须
                    // 追加abort marker，避免重启后重放已回滚事务。
                    markerFailure = appendAbortMarkers(commitFailure);
                    compensateCommitSideEffectsLocked(commitFailure);
                }
                try {
                    endTransactionLocked(true);
                } catch (Throwable t) {
                    if (markerFailure == null)
                        markerFailure = t;
                    else if (markerFailure != t)
                        markerFailure.addSuppressed(t);
                    logger.warn("Failed to end transaction during rollback", t);
                }
                // 在session级唤醒等待的事务
                rollingBack = false;
            }
        }
        if (rollbackError != null) {
            if (markerFailure != null && markerFailure != rollbackError)
                rollbackError.addSuppressed(markerFailure);
            throw toRuntime(rollbackError);
        }
        if (markerFailure != null)
            throw toRuntime(markerFailure);
    }

    @Override
    public void rollbackToSavepoint(String name) {
        checkNotClosed();
        if (savepoints == null) {
            throw DbException.get(ErrorCode.SAVEPOINT_IS_INVALID_1, name);
        }

        Integer savepointId = savepoints.get(name);
        if (savepointId == null) {
            throw DbException.get(ErrorCode.SAVEPOINT_IS_INVALID_1, name);
        }
        int i = savepointId.intValue();
        // 命名savepoint在语句内行级重试后token可能已被标记invalidated，
        // 但它仍指向当前generation的base状态时仍应允许ROLLBACK TO SAVEPOINT。
        if (i < 0 || i > currentSavepointToken
                || (isSavepointInvalidated(i) && !isGenerationBaseToken(i))) {
            throw DbException.get(ErrorCode.SAVEPOINT_IS_INVALID_1, name);
        }
        Long namedBoundary = savepointSideEffectSequences == null ? null
                : savepointSideEffectSequences.get(name);
        long sideEffectBoundary = namedBoundary != null ? namedBoundary.longValue()
                : resolveTokenSideEffectSequence(i);
        int toLogId = rollbackToInternal(i);
        putTokenSideEffectSequence(i, sideEffectBoundary);

        if (savepoints != null) {
            String[] names = new String[savepoints.size()];
            savepoints.keySet().toArray(names);
            for (String n : names) {
                savepointId = savepoints.get(n);
                if (savepointId.longValue() >= i) {
                    savepoints.remove(n);
                    if (savepointSideEffectSequences != null)
                        savepointSideEffectSequences.remove(n);
                    if (savepointCreationSerials != null)
                        savepointCreationSerials.remove(n);
                }
            }
        }
        notifySavepointRollbackListeners(i, toLogId, sideEffectBoundary);
    }

    @Override
    public void rollbackToSavepoint(int savepointId) {
        // 直接调用方(比如 Connection.rollback(savepoint))应该看到"事务已结束"这个编程错误。
        // 语句异常处理路径上的容错放在 ServerSession.rollbackCurrentCommand 里做,
        // 不能在这里静默返回把错误藏起来(与已回退的重复回滚守卫是同一类问题)。
        checkNotClosed();
        rollbackTo(savepointId, resolveTokenSideEffectSequence(savepointId));
    }

    @Override
    public void rollbackToSavepoint(int savepointId, long sideEffectBoundary) {
        checkNotClosed();
        rollbackTo(savepointId, sideEffectBoundary);
    }

    @Override
    public void rollbackToCommandStart(int savepointToken, int startUndoLogId,
            long sideEffectBoundary, long savepointCreationWatermark) {
        checkNotClosed();
        if (undoLog == null) {
            throw DbException.get(ErrorCode.SAVEPOINT_IS_INVALID_1,
                    String.valueOf(savepointToken));
        }
        int targetToken;
        int targetLogId;
        if (savepointToken >= 0 && savepointToken <= currentSavepointToken
                && !isSavepointInvalidated(savepointToken)) {
            targetToken = savepointToken;
            targetLogId = resolveSavepointLogId(targetToken);
            if (targetLogId != startUndoLogId) {
                throw DbException.get(ErrorCode.SAVEPOINT_IS_INVALID_1,
                        String.valueOf(savepointToken));
            }
        } else {
            // 命令执行期间嵌套ROLLBACK TO SAVEPOINT截断了命令开始时的token：
            // 找到截断该token的那次回滚，把旧token解析到该回滚建立的base状态。
            int[] truncation = findLatestTruncationContaining(savepointToken);
            if (truncation == null) {
                throw DbException.get(ErrorCode.SAVEPOINT_IS_INVALID_1,
                        String.valueOf(savepointToken));
            }
            targetToken = truncation[0];
            targetLogId = truncation[2];
            if (targetLogId > startUndoLogId || targetLogId > undoLog.getLogId()
                    || resolveSavepointLogId(targetToken) != targetLogId) {
                throw DbException.get(ErrorCode.SAVEPOINT_IS_INVALID_1,
                        String.valueOf(savepointToken));
            }
        }
        if (targetLogId > undoLog.getLogId()) {
            throw DbException.get(ErrorCode.SAVEPOINT_IS_INVALID_1,
                    String.valueOf(savepointToken));
        }
        int toLogId = rollbackToInternal(targetToken, targetLogId);
        putTokenSideEffectSequence(targetToken, sideEffectBoundary);
        removeSavepointsCreatedSince(savepointCreationWatermark);
        notifySavepointRollbackListeners(targetToken, toLogId, sideEffectBoundary);
    }

    private int[] findLatestTruncationContaining(int savepointToken) {
        if (rollbackTruncations == null)
            return null;
        for (int i = rollbackTruncations.size() - 1; i >= 0; i--) {
            int[] truncation = rollbackTruncations.get(i);
            if (savepointToken >= truncation[0] && savepointToken <= truncation[1])
                return truncation;
        }
        return null;
    }

    // 失败命令内新建的命名savepoint必须随命令回滚一起清除；SAVEPOINT本身
    // 不产生undo log，因此新建savepoint的token可能正好等于命令开始的token，
    // 仅按token区间清理无法区分命令前已存在的同名savepoint，这里用创建水位标记。
    private void removeSavepointsCreatedSince(long savepointCreationWatermark) {
        if (savepoints == null || savepoints.isEmpty())
            return;
        if (savepointCreationSerials == null) {
            if (savepointCreationWatermark <= 0) {
                savepoints.clear();
                if (savepointSideEffectSequences != null)
                    savepointSideEffectSequences.clear();
            }
            return;
        }
        java.util.Iterator<Map.Entry<String, Long>> it = savepointCreationSerials.entrySet()
                .iterator();
        while (it.hasNext()) {
            Map.Entry<String, Long> entry = it.next();
            if (entry.getValue().longValue() >= savepointCreationWatermark) {
                String name = entry.getKey();
                it.remove();
                savepoints.remove(name);
                if (savepointSideEffectSequences != null)
                    savepointSideEffectSequences.remove(name);
            }
        }
    }

    // 数值/内部回滚到targetToken后，token大于targetToken的命名savepoint
    // 指向的状态已被撤销，必须一并移除，否则hasSavepoints永远为true且DDL永久被拒。
    private void cleanupSavepointsAfterRollback(int targetToken) {
        if (savepoints != null && !savepoints.isEmpty()) {
            java.util.Iterator<Map.Entry<String, Integer>> it = savepoints.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Integer> entry = it.next();
                if (entry.getValue().intValue() > targetToken) {
                    String name = entry.getKey();
                    it.remove();
                    if (savepointSideEffectSequences != null)
                        savepointSideEffectSequences.remove(name);
                    if (savepointCreationSerials != null)
                        savepointCreationSerials.remove(name);
                }
            }
        }
        if (tokenSideEffectSequences != null && !tokenSideEffectSequences.isEmpty()) {
            java.util.Iterator<Integer> it = tokenSideEffectSequences.keySet().iterator();
            while (it.hasNext()) {
                if (it.next().intValue() > targetToken)
                    it.remove();
            }
        }
    }

    private void rollbackTo(int toSavepointToken, long sideEffectBoundary) {
        if (toSavepointToken < 0 || toSavepointToken > currentSavepointToken) {
            throw DbException.get(ErrorCode.SAVEPOINT_IS_INVALID_1,
                    String.valueOf(toSavepointToken));
        }
        if (isSavepointInvalidated(toSavepointToken)) {
            // 行级wait/retry可能先由IndexBatchState回滚到本行savepoint，
            // 随后外层回滚同一token。此时token已成为当前base且其后没有新操作，
            // 重复回滚是幂等的，不能因为token已被标记invalidated而报错。
            if (isDuplicateBaseRollback(toSavepointToken)) {
                return;
            }
            if (!isInternalCommandRollback(toSavepointToken)) {
                throw DbException.get(ErrorCode.SAVEPOINT_IS_INVALID_1,
                        String.valueOf(toSavepointToken));
            }
        }
        int toLogId = rollbackToInternal(toSavepointToken);
        putTokenSideEffectSequence(toSavepointToken, sideEffectBoundary);
        notifySavepointRollbackListeners(toSavepointToken, toLogId, sideEffectBoundary);
    }

    // ServerSession.rollbackCurrentCommand在语句异常收尾时会把当前命令开始前
    // 捕获的savepoint token传回来；如果同一语句前面的行级wait/retry已经回滚过
    // 这个token，token对公共savepoint语义是invalidated，但这里仍必须把失败语句
    // 已做的修改回滚到该generation的base状态，否则autocommit下会残留半条语句。
    private boolean isInternalCommandRollback(int savepointToken) {
        if (session == null || session.getStatus() != SessionStatus.STATEMENT_COMPLETED)
            return false;
        return isGenerationBaseToken(savepointToken);
    }

    private boolean isGenerationBaseToken(int savepointToken) {
        if (undoLog == null || generationBaseTokens == null)
            return false;
        Integer baseLogId = generationBaseTokens.get(savepointToken);
        if (baseLogId == null || baseLogId.intValue() > undoLog.getLogId())
            return false;
        return resolveSavepointLogId(savepointToken) == baseLogId.intValue();
    }

    // 同一个token刚被回滚到当前generation base，并且回滚后没有新操作时，
    // 对同一token的重复回滚可以直接幂等返回。
    private boolean isDuplicateBaseRollback(int savepointToken) {
        if (undoLog == null || generationBaseTokens == null)
            return false;
        Integer baseLogId = generationBaseTokens.get(savepointToken);
        if (baseLogId == null)
            return false;
        return undoLog.getLogId() == baseLogId.intValue()
                && resolveSavepointLogId(savepointToken) == baseLogId.intValue();
    }

    private int rollbackToInternal(int toSavepointToken) {
        return rollbackToInternal(toSavepointToken, resolveSavepointLogId(toSavepointToken));
    }

    private int rollbackToInternal(int toSavepointToken, int toLogId) {
        int tokenBefore = currentSavepointToken;
        undoLog.rollbackTo(transactionEngine, toLogId);
        int newBaseLogId = undoLog.getLogId();
        if (generationBaseTokens != null && !generationBaseTokens.isEmpty()) {
            java.util.Iterator<Map.Entry<Integer, Integer>> it = generationBaseTokens.entrySet()
                    .iterator();
            while (it.hasNext()) {
                if (it.next().getValue().intValue() > newBaseLogId)
                    it.remove();
            }
        }
        if (toSavepointToken <= tokenBefore) {
            invalidateSavepoints(toSavepointToken, tokenBefore);
            if (generationBaseTokens == null) {
                generationBaseTokens = new HashMap<>(4);
            }
            generationBaseTokens.put(toSavepointToken, newBaseLogId);
            // 同一前缀上的其它token(例如刚回滚后新分配的base token别名)
            // 如果也在本次invalidated区间内且指向同一base状态，一并保留为别名。
            for (int token = toSavepointToken + 1; token <= tokenBefore; token++) {
                if (resolveSavepointLogId(token) == newBaseLogId)
                    generationBaseTokens.put(token, newBaseLogId);
            }
            if (rollbackTruncations == null)
                rollbackTruncations = new java.util.ArrayList<>(1);
            rollbackTruncations.add(new int[] { toSavepointToken, tokenBefore, newBaseLogId });
        }
        cleanupSavepointsAfterRollback(toSavepointToken);
        // 回滚后即使undo log重新使用相同logId，也分配新的token generation。
        int newToken = tokenBefore + 1;
        currentSavepointToken = newToken;
        putTokenSideEffectSequence(newToken, sideEffectSequence.get());
        if (rollbackEpochs == null) {
            rollbackEpochs = new java.util.ArrayList<>(1);
        }
        rollbackEpochs.add(new int[] { newToken, newBaseLogId });
        return toLogId;
    }

    private int resolveSavepointLogId(int savepointToken) {
        if (generationBaseTokens != null) {
            Integer baseLogId = generationBaseTokens.get(savepointToken);
            if (baseLogId != null)
                return baseLogId.intValue();
        }
        int logId = savepointToken;
        if (rollbackEpochs != null) {
            for (int i = rollbackEpochs.size() - 1; i >= 0; i--) {
                int[] epoch = rollbackEpochs.get(i);
                if (savepointToken >= epoch[0]) {
                    logId = epoch[1] + (savepointToken - epoch[0]);
                    break;
                }
            }
        }
        return logId;
    }

    private void invalidateSavepoints(int fromToken, int toToken) {
        if (toToken < fromToken)
            return;
        if (invalidSavepointIntervals == null) {
            invalidSavepointIntervals = new java.util.TreeMap<>();
        }
        int start = fromToken;
        int end = toToken;
        Integer key = invalidSavepointIntervals.floorKey(start);
        if (key != null && (long) invalidSavepointIntervals.get(key) + 1 >= start) {
            start = key;
            end = Math.max(end, invalidSavepointIntervals.remove(key));
        }
        while (true) {
            key = invalidSavepointIntervals.ceilingKey(start);
            if (key == null || (long) key > (long) end + 1)
                break;
            end = Math.max(end, invalidSavepointIntervals.remove(key));
        }
        invalidSavepointIntervals.put(start, end);
        int[] ranges = new int[invalidSavepointIntervals.size() * 2];
        int i = 0;
        for (Map.Entry<Integer, Integer> entry : invalidSavepointIntervals.entrySet()) {
            ranges[i++] = entry.getKey();
            ranges[i++] = entry.getValue();
        }
        invalidSavepointRanges = ranges;
    }

    private boolean isSavepointInvalidated(int savepointToken) {
        int[] ranges = invalidSavepointRanges;
        if (ranges == null)
            return false;
        int lo = 0;
        int hi = ranges.length / 2 - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int start = ranges[mid * 2];
            int end = ranges[mid * 2 + 1];
            if (savepointToken < start)
                hi = mid - 1;
            else if (savepointToken > end)
                lo = mid + 1;
            else
                return true;
        }
        return false;
    }

    protected void checkNotClosed() {
        if (isClosed()) {
            throw DataUtils.newIllegalStateException(DataUtils.ERROR_CLOSED, "Transaction is closed");
        }
    }

    private static RuntimeException toRuntime(Throwable t) {
        if (t instanceof RuntimeException)
            return (RuntimeException) t;
        return DbException.convert(t);
    }

    @Override
    public String toString() {
        return "t[" + transactionName + ", " + autoCommit + "]";
    }

    public static String getTransactionName(String hostAndPort, long tid) {
        if (hostAndPort == null)
            hostAndPort = "0:0";
        StringBuilder buff = new StringBuilder(hostAndPort);
        buff.append(':');
        buff.append(tid);
        return buff.toString();
    }

    protected InternalScheduler scheduler;

    @Override
    public InternalScheduler getScheduler() {
        return scheduler;
    }

    @Override
    public void setScheduler(InternalScheduler scheduler) {
        this.scheduler = scheduler;
    }

    public void setTransactionManager(TransactionManager transactionManager) {
        this.transactionManager = transactionManager;
    }

    protected int bitIndex;

    public int getBitIndex() {
        return bitIndex;
    }

    public void setBitIndex(int bitIndex) {
        this.bitIndex = bitIndex;
    }

    protected Transaction parentTransaction;

    @Override
    public Transaction getParentTransaction() {
        return parentTransaction;
    }

    @Override
    public void setParentTransaction(Transaction parentTransaction) {
        this.parentTransaction = parentTransaction;
    }

    @Override
    public int getStatus(int savepointId) { // 0：未提交，1：已提交，-1: 已回滚
        int result = transactionResult;
        // 负的savepointId是内部的事务级状态查询，用来区分“空事务已提交”和
        // “已回滚/未提交”，不影响非负savepointId对应的undo log保存点语义。
        if (savepointId < 0) {
            if (result == RESULT_COMMITTED)
                return 1;
            if (result == RESULT_ROLLED_BACK)
                return -1;
            return 0;
        }
        if (result == RESULT_ROLLED_BACK)
            return -1;
        if (result == RESULT_COMMITTED) {
            if (isSavepointInvalidated(savepointId))
                return -1;
            // 必须保留undo log保存点语义：空事务提交时最终token为0，
            // savepointId==0也可能是已经回滚到保存点0的操作，不能返回1。
            return committedSavepointToken > savepointId ? 1 : -1;
        }
        // 活跃事务里未提交的保存点统一返回0；回滚过的保存点在提交后才判定为-1。
        return 0;
    }

    @Override
    public long getCommitTimestamp() {
        return commitTimestamp;
    }
}
