/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.transaction.aote;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.lealone.agent.SystemOutline;
import com.lealone.agent.SystemOutlineNode;
import com.lealone.common.util.DataUtils;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.lock.Lock;
import com.lealone.db.lock.Lockable;
import com.lealone.db.scheduler.SchedulerListener;
import com.lealone.db.session.InternalSession;
import com.lealone.storage.CursorParameters;
import com.lealone.storage.Storage;
import com.lealone.storage.page.PageListener;
import com.lealone.storage.StorageMap;
import com.lealone.storage.StorageMapCursor;
import com.lealone.storage.page.PageListener;
import com.lealone.storage.type.StorageDataType;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionMap;
import com.lealone.transaction.TransactionMapCursor;
import com.lealone.transaction.aote.TransactionalValue.OldValue;
import com.lealone.transaction.aote.lock.RowLock;
import com.lealone.transaction.aote.log.RedoLog;
import com.lealone.transaction.aote.log.UndoLog;
import com.lealone.transaction.aote.log.UndoLogRecord;

public class AOTransactionMap<K, V> implements TransactionMap<K, V> {

    private final AOTransaction transaction;
    private final StorageMap<K, Lockable> map;
    private final AtomicBoolean engineUnregistered = new AtomicBoolean();

    public AOTransactionMap(AOTransaction transaction, StorageMap<K, Lockable> map) {
        this.transaction = transaction;
        this.map = map;
    }

    public AOTransaction getTransaction() {
        return transaction;
    }

    ///////////////////////// 以下是StorageMap接口API的实现 ，有一部分是直接委派的，在后面列出 /////////////////////////

    @Override
    public StorageDataType getValueType() {
        return map.getValueType().getRawType();
    }

    @Override
    public V get(K key) {
        Lockable tv = map.get(key);
        return getUnwrapValue(key, tv);
    }

    // 外部传进来的值被包装成TransactionalValue了，所以需要拆出来
    @SuppressWarnings("unchecked")
    private V getUnwrapValue(K key, Lockable tv) {
        Object v = getValue(key, tv);
        return (V) v;
    }

    // 获得当前事务能看到的值，依据不同的隔离级别看到的值是不一样的
    protected Object getValue(K key, Lockable lockable) {
        // 为null说明记录不存在
        if (lockable == null)
            return null;

        // 如果lockable是未提交的，并且就是当前事务，那么这里也会返回未提交的值
        Object v = TransactionalValue.getValue(lockable, transaction, map);
        if (v != null) {
            // 前面的事务已经提交了，但是因为当前事务隔离级别的原因它看不到
            if (v == TransactionalValue.SIGHTLESS)
                return null;
            else
                return v;
        }
        // 运行到这里时，当前事务看不到任何值，可能是事务隔离级别太高了或者已经删除
        return null;
    }

    @Override
    public K firstKey() {
        TransactionMapCursor<K, V> cursor = cursor();
        return cursor.next() ? cursor.getKey() : null;
    }

    @Override
    public K lastKey() {
        K k = map.lastKey();
        while (true) {
            if (k == null) {
                return null;
            }
            if (get(k) != null) {
                return k;
            }
            k = map.lowerKey(k);
        }
    }

    @Override
    public K lowerKey(K key) {
        while (true) {
            K k = map.lowerKey(key);
            if (k == null || get(k) != null) {
                return k;
            }
            key = k;
        }
    }

    @Override
    public K floorKey(K key) {
        K k = map.floorKey(key);
        // 命中的 key 对当前事务不可见时，下一轮必须用 lowerKey(严格小)，用 floorKey 会原地打转
        while (k != null && get(k) == null) {
            k = map.lowerKey(k);
        }
        return k;
    }

    @Override
    public K higherKey(K key) {
        while (true) {
            K k = map.higherKey(key);
            if (k == null || get(k) != null) {
                return k;
            }
            key = k;
        }
    }

    @Override
    public K ceilingKey(K key) {
        K k = map.ceilingKey(key);
        while (k != null && get(k) == null) {
            k = map.higherKey(k);
        }
        return k;
    }

    /**
     * Get the size of the map as seen by this transaction.
     *
     * @return the size
     */
    // 最初的实现方案是遍历UndoLog的记录来确定size，但是UndoLog是为单线程设计的，所以存在并发bug，
    // 新的方案当存在多个事务时虽然慢了一些，但是实现不用搞得很复杂，能减少错误
    @Override
    public long size() {
        // 可重复读和串行化事务要看到自己的快照，原表的size包含了快照之后提交的记录，不能用
        if (transaction.getIsolationLevel() < Transaction.IL_REPEATABLE_READ) {
            long undoLogSize = 0;
            for (AOTransaction t : transaction.transactionEngine.currentTransactions()) {
                UndoLog ul = t.undoLog;
                if (ul != null)
                    undoLogSize += ul.size();
            }
            if (undoLogSize == 0)
                return map.size(); // 存在的多个事务都是只读操作时可以安全返回原表的size
        }

        long size = 0;
        TransactionMapCursor<?, ?> cursor = cursor();
        while (cursor.next()) {
            size++;
        }
        return size;
    }

    @Override
    public void decrementSize() {
        map.decrementSize();
    }

    @Override
    public boolean containsKey(K key) {
        return get(key) != null;
    }

    @Override
    public boolean isEmpty() {
        return size() == 0;
    }

    @Override
    public TransactionMapCursor<K, V> cursor(CursorParameters<K> parameters) {
        return new TransactionMapCursor<K, V>() {
            final StorageMapCursor<K, Lockable> cursor = map.cursor(parameters);
            V value;

            @Override
            public K getKey() {
                return cursor.getKey();
            }

            @Override
            public V getValue() {
                return value;
            }

            @Override
            @SuppressWarnings("unchecked")
            public boolean next() {
                while (cursor.next()) {
                    // 过滤掉已标记为删除的记录
                    value = (V) AOTransactionMap.this.getValue(cursor.getKey(), cursor.getValue());
                    if (value != null)
                        return true;
                }
                return false;
            }
        };
    }

    @Override
    public void remove() {
        // 提前获取map名，一些存储引擎调用完 map.remove()后，再调用map.getName()会返回null
        String mapName = map.getName();
        if (mapName != null) {
            unregisterFromEngine();
            map.remove();
        }
    }

    private void unregisterFromEngine() {
        AOTransaction engine = transaction;
        if (engine != null && engine.transactionEngine != null
                && engineUnregistered.compareAndSet(false, true)) {
            engine.transactionEngine.removeStorageMap(map);
        }
    }

    ///////////////////////// 以下是直接委派的StorageMap接口API /////////////////////////

    @Override
    public void clear() {
        map.clear();
        RedoLog.clearSidecarCompactState(map);
    }

    @Override
    public String getName() {
        return map.getName();
    }

    @Override
    public StorageDataType getKeyType() {
        return map.getKeyType();
    }

    @Override
    public Storage getStorage() {
        return map.getStorage();
    }

    @Override
    public boolean isInMemory() {
        return map.isInMemory();
    }

    @Override
    public boolean isClosed() {
        return map.isClosed();
    }

    @Override
    public void close() {
        if (map.isClosed()) {
            unregisterFromEngine();
            return;
        }
        // map直接close时BTreeMap会把它从storage.maps移除，StorageBase.close后续
        // 遍历getMapNames()就看不到它了；必须在这里主动从引擎注销，保证
        // checkpoint/redoLog/storagePaths引用计数不会泄漏。
        unregisterFromEngine();
        map.close();
    }

    @Override
    public void save() {
        map.save();
    }

    @Override
    public void save(long dirtyMemory) {
        map.save(dirtyMemory);
    }

    @Override
    public void repair() {
        map.repair();
    }

    @Override
    public long getDiskSpaceUsed() {
        return map.getDiskSpaceUsed();
    }

    @Override
    public long getMemorySpaceUsed() {
        return map.getMemorySpaceUsed();
    }

    @Override
    public boolean hasUnsavedChanges() {
        return map.hasUnsavedChanges();
    }

    @Override
    public void gc() {
        map.gc();
    }

    @Override
    public void fullGc() {
        map.fullGc();
    }

    @Override
    public long collectDirtyMemory() {
        return map.collectDirtyMemory();
    }

    @Override
    public int getCacheSize() {
        return map.getCacheSize();
    }

    @Override
    public void setMaxKey(K key) {
        map.setMaxKey(key);
    }

    @Override
    public long getAndAddKey(long delta) {
        return map.getAndAddKey(delta);
    }

    @Override
    @SuppressWarnings("unchecked")
    public V get(K key, int[] columnIndexes) {
        Lockable lockable = map.get(key, columnIndexes);
        return (V) getValue(key, lockable);
    }

    ///////////////////////// 以下是TransactionMap接口API的实现 /////////////////////////

    @Override
    public StorageMap<?, ?> getRawMap() {
        return map;
    }

    @Override
    public long getRawSize() {
        return map.size();
    }

    @Override
    public AOTransactionMap<K, V> getInstance(Transaction transaction) {
        return new AOTransactionMap<>((AOTransaction) transaction, map);
    }

    // 只有墓碑属于本事务、或者删除它的事务已经提交/结束，才可以复活它
    private boolean canRevive(Lockable old) {
        Lock lock = old.getLock();
        if (lock == null)
            return true;
        Transaction t = lock.getTransaction();
        if (t == null)
            return true;
        if (t == transaction)
            return true;
        return ((AOTransaction) t).isCommitted(); // 已提交的删除留下的墓碑
    }

    // 这次insert没有真正写入map，释放前面insertLock加上的行锁，
    // 避免语句等待/重试时在session里累积无效锁；异常路径也必须释放。
    private void releaseInsertLock(Lockable lockable) {
        Lock newLock = lockable.getLock();
        if (newLock != null) {
            try {
                if (newLock instanceof RowLock) {
                    ((RowLock) newLock).removeLock(transaction);
                    newLock.unlockFast();
                }
            } finally {
                lockable.setLock(null);
            }
        }
    }

    // 被摘掉的旧RowLock不能再指向任何真实存在的Lockable，否则旧事务后续unlock时
    // 会通过RowLock.unlock把过期的PageLock重新写回lockable(复活stale PageLock)。
    private static final Lockable NEUTRAL_LOCKABLE = new Lockable() {
        @Override
        public void setLockedValue(Object value) {
        }

        @Override
        public Object getLockedValue() {
            return null;
        }

        @Override
        public Object copy(Object oldLockedValue, Lock lock) {
            return null;
        }

        @Override
        public Lockable copySelf(Object oldLockedValue) {
            return null;
        }

        @Override
        public Lock getLock() {
            return null;
        }

        @Override
        public void setLock(Lock lock) {
        }

        @Override
        public boolean compareAndSetLock(Lock expect, Lock update) {
            return false;
        }

        @Override
        public PageListener getPageListener() {
            return null;
        }

        @Override
        public boolean isNoneLock() {
            return true;
        }

        @Override
        public int getMetaVersion() {
            return 0;
        }

        @Override
        public void setMetaVersion(int mv) {
        }
    };

    // 只有仍然活跃且未提交的锁拥有者才值得等待；已提交/已结束事务留下的
    // 隐藏记录(比如RR快照后的insert)不能再登记等待一个不存在的事务，
    // 否则会返回永远无法解除的NEED_RETRY。
    private boolean hasActiveUncommittedOwner(Lockable lockable) {
        Lock lock = lockable.getLock();
        if (lock == null)
            return false;
        Transaction owner = lock.getTransaction();
        if (owner == null || owner == transaction || owner == transaction.getParentTransaction())
            return false;
        if (owner.isClosed())
            return false;
        if (owner instanceof AOTransaction) {
            AOTransaction t = (AOTransaction) owner;
            if (t.isClosed() || t.isCommitted())
                return false;
        }
        return true;
    }

    // 登记等待时拥有者可能刚好提交或回滚，addWaitingTransaction会返回NEED_RETRY。
    // 这时不能直接当成重复键：重新检查当前map里的记录，只有确认是已提交事务
    // 留下的隐藏记录(SIGHTLESS，无法通过等待解决)才返回duplicate；如果记录已消失、
    // 变成墓碑或已对当前事务可见，则让调用方按NEED_RETRY重新判断。
    private int resolveInvisibleLiveAfterWaitRetry(K key) {
        Lockable current = map.get(key);
        if (current == null)
            return Transaction.OPERATION_NEED_RETRY;
        if (getValue(key, current) != null)
            return Transaction.OPERATION_NEED_RETRY;
        if (current.getLockedValue() == null)
            return Transaction.OPERATION_NEED_RETRY;
        if (hasActiveUncommittedOwner(current)) {
            int result = TransactionalValue.addWaitingTransaction(current, transaction);
            return result == Transaction.OPERATION_NEED_WAIT ? Transaction.OPERATION_NEED_WAIT
                    : Transaction.OPERATION_NEED_RETRY;
        }
        if (isCommittedHiddenLiveRecord(current))
            return Transaction.OPERATION_DATA_DUPLICATE;
        return Transaction.OPERATION_NEED_RETRY;
    }

    private boolean isCommittedHiddenLiveRecord(Lockable lockable) {
        if (lockable.getLockedValue() == null)
            return false;
        Lock lock = lockable.getLock();
        if (lock != null) {
            Transaction owner = lock.getTransaction();
            if (owner != null) {
                if (owner == transaction || owner == transaction.getParentTransaction())
                    return false;
                if (owner instanceof AOTransaction) {
                    AOTransaction t = (AOTransaction) owner;
                    // 活跃或已回滚的拥有者都不算已提交隐藏记录:
                    // 前者应继续等待/重试，后者的记录应当消失。
                    if (!t.isCommitted())
                        return false;
                } else if (!owner.isClosed()) {
                    return false;
                }
            }
        }
        return true;
    }

    // 复活墓碑时，本次insertLock加的锁原本挂在会被丢弃的新lockable上，
    // 必须转移到真正存在map里的old对象上，否则old的修改没有事务锁保护，
    // 同时还要释放旧墓碑上遗留的锁(同事务已有锁则直接复用)。
    // 返回true表示新lock已经转移到old上，失败清理时需要从old上释放。
    private boolean attachRevivedLock(Lockable old, Lockable discarded) {
        Lock newLock = discarded.getLock();
        Lock oldLock = old.getLock();
        if (oldLock != null && oldLock.getTransaction() == transaction) {
            // 同一个事务删除后重新写入同一个key，直接复用old上已有的锁
            releaseInsertLock(discarded);
            return false;
        }
        if (!(newLock instanceof RowLock)) {
            releaseInsertLock(discarded);
            // old已被删除事务提交后一般还留着PageLock或null，这里把锁挂到old上
            if (newLock != null) {
                old.setLock(newLock);
                discarded.setLock(null);
                return true;
            }
            return false;
        }
        RowLock rowLock = (RowLock) newLock;
        PageListener pageListener = oldLock != null ? oldLock.getPageListener() : null;
        if (pageListener != null)
            rowLock.setPageListener(pageListener);
        rowLock.setLockable(old);
        old.setLock(rowLock);
        discarded.setLock(null);
        return true;
    }

    // 只有复活真正完成后才摘掉被替换的旧RowLock；如果复活中途失败，原lock还保持可用
    private void detachReplacedLock(Lock oldLock) {
        if (oldLock instanceof RowLock) {
            RowLock oldRowLock = (RowLock) oldLock;
            // 把旧锁从old上摘掉，防止旧事务后续unlock时把新锁覆盖掉；
            // 指向NEUTRAL_LOCKABLE避免旧锁unlock时把过期PageLock写回丢弃的lockable
            oldRowLock.setLockable(NEUTRAL_LOCKABLE);
            oldRowLock.unlockFast();
        }
    }

    // 复活墓碑：把old从墓碑状态恢复成newValue/newMetaVersion，并建立对应的undo记录。
    // undo记录必须在attachRevivedLock和setLockedValue之后创建，KeyValueULR才能在构造时
    // 捕获到真正的新值和metaVersion(否则redo/commit会把它当成删除)。
    private void reviveTombstone(K key, Lockable old, Lockable lockable) {
        long oldRowId = Long.MIN_VALUE;
        int oldMetaVersion = old.getMetaVersion();
        Lock originalLock = old.getLock();
        Object originalLockedValue = old.getLockedValue();
        // IndexKey删除时隐藏了列值，仅setLockedValue(null)无法恢复原来的payload/deleted状态
        Lockable originalIndexState = old.isIndexKey() ? old.copySelf(originalLockedValue) : null;
        Object newValue = lockable.getLockedValue();
        int metaVersion = lockable.getMetaVersion();
        boolean keyChanged = false;
        boolean lockAttached = false;
        UndoLogRecord revived = null;
        try {
            // 唯一索引的 key 不比较 rowId，删除只是打标记，所以复活时要连 rowId 一起换掉，
            // 否则索引指向的是已经删除的那一行
            if (old.isIndexKey() && lockable.isIndexKey()) {
                oldRowId = old.getKey();
                old.setKey(lockable.getKey());
                keyChanged = true;
            }
            lockAttached = attachRevivedLock(old, lockable);
            old.setLockedValue(newValue);
            old.setMetaVersion(metaVersion);
            // oldValue 仍然传新值，保证提交、redo日志和内存统计的行为不变；
            // 回滚要恢复成墓碑，使用 revivedFromDelete 标记
            revived = addUndoLog(key, old, newValue);
            revived.setRevivedFromDelete(oldRowId, oldMetaVersion);
            if (lockAttached)
                detachReplacedLock(originalLock);
        } catch (Throwable t) {
            if (revived != null)
                revived.setUndone(true);
            try {
                if (keyChanged)
                    old.setKey(oldRowId);
            } catch (Throwable restoreError) {
            }
            try {
                // 清理失败时先把old上的原锁(尤其是PageLock及其PageListener)恢复，
                // 再释放这次insertLock新增的RowLock，不能直接把old.lock置null
                Lock currentLock = old.getLock();
                if (currentLock != originalLock) {
                    if (currentLock != null) {
                        if (currentLock instanceof RowLock)
                            ((RowLock) currentLock).removeLock(transaction);
                        currentLock.unlockFast();
                    }
                    old.setLock(originalLock);
                }
                releaseInsertLock(lockable);
            } catch (Throwable restoreError) {
            }
            try {
                if (originalIndexState != null)
                    old.setLockedValue(originalIndexState);
                else
                    old.setLockedValue(originalLockedValue);
            } catch (Throwable restoreError) {
            }
            try {
                old.setMetaVersion(oldMetaVersion);
            } catch (Throwable restoreError) {
            }
            if (t instanceof RuntimeException)
                throw (RuntimeException) t;
            if (t instanceof Error)
                throw (Error) t;
            throw new RuntimeException(t);
        }
    }

    @SuppressWarnings("unchecked")
    private V getUpdatedValue(Lockable lockable) {
        if (lockable instanceof TransactionalValue)
            return (V) lockable.getLockedValue();
        return (V) lockable;
    }

    // 返回旧记录对调用方可见的逻辑值，不能把内部Lockable直接返回给上层；
    // 索引项会在原位修改，返回副本避免后面revive/update把返回值也改掉。
    @SuppressWarnings("unchecked")
    private V getOldUnwrappedValue(K key, Lockable old) {
        Object v = getValue(key, old);
        if (v == null)
            return null;
        if (old.isIndexKey() && v == old) {
            Lockable copy = old.copySelf(old.getLockedValue());
            if (copy != null)
                return (V) copy;
        }
        return (V) v;
    }

    @Override // put和putIfAbsent需要先执行get，而addIfAbsent不需要
    public void addIfAbsent(K key, Lockable lockable, AsyncResultHandler<Integer> handler) {
        add(key, lockable, true, null, handler);
    }

    @SuppressWarnings("unchecked")
    private void add(K key, Lockable lockable, boolean ifAbsent, AtomicReference<V> vRef,
            AsyncResultHandler<Integer> topHandler) {
        DataUtils.checkNotNull(lockable, "lockable");
        transaction.checkNotClosed();
        // 先同步检查目标key上是否已有其他未提交事务留下的墓碑。
        // 放在提交page operation之前处理，保证wait/retry结果在调用线程同步回传，
        // 不会变成异步success回调(调用方可能据此误以为插入成功)。
        Lockable existing = map.get(key);
        if (existing != null && existing.getLockedValue() == null && !canRevive(existing)) {
            int result;
            try {
                result = TransactionalValue.addWaitingTransaction(existing, transaction);
            } catch (Throwable t) {
                topHandler.handleException(t);
                return;
            }
            topHandler.handleResult(result);
            return;
        }
        TransactionalValue.insertLock(lockable, transaction); // 内部有增加行锁
        UndoLogRecord r;
        try {
            lockable.setMetaVersion(getValueType().getMetaVersion());
            r = addUndoLog(key, lockable, null);
            setInsertRecord(lockable, r);
        } catch (Throwable t) {
            releaseInsertLock(lockable);
            topHandler.handleException(t);
            return;
        }
        final UndoLogRecord insertRecord = r;
        AsyncResultHandler<Lockable> handler = ar -> {
            if (ar.isSucceeded()) {
                Lockable old = ar.getResult();
                if (old != null) {
                    if (vRef != null)
                        vRef.set(getOldUnwrappedValue(key, old));
                    if (ifAbsent) {
                        // 在提交或回滚时直接忽略即可
                        insertRecord.setUndone(true);
                        // 同一个事务，先删除再更新，因为删除记录时只是打了一个删除标记，存储层并没有真实删除
                        if (old.getLockedValue() == null) {
                            // 墓碑可能是别的事务正在删除中且还没提交，这时不能复活，否则会出现两行同唯一键；
                            // 也不能当成重复键报错(删除事务可能回滚)，先登记等待删除事务，让语句等待/重试
                            if (!canRevive(old)) {
                                int result = 0;
                                Throwable waitError = null;
                                try {
                                    result = TransactionalValue.addWaitingTransaction(old, transaction);
                                } catch (Throwable t) {
                                    waitError = t;
                                } finally {
                                    // 等锁超时等异常也要先释放前面insertLock加上的行锁，
                                    // 否则无效锁会一直留在session/lockable上
                                    releaseInsertLock(lockable);
                                }
                                if (waitError != null)
                                    topHandler.handleException(waitError);
                                else
                                    topHandler.handleResult(result);
                                return;
                            }
                            try {
                                reviveTombstone(key, old, lockable);
                            } catch (Throwable t) {
                                topHandler.handleException(t);
                                return;
                            }
                        } else {
                            // 记录存在但对当前事务不可见（其他事务未提交的insert或SIGHTLESS快照），
                            // 需要区分：活跃未提交的锁拥有者要等待；已提交事务留下的隐藏记录
                            // 无法通过等待解决，按duplicate/conflict返回，避免不可解的NEED_RETRY。
                            if (getValue(key, old) == null) {
                                int result = Transaction.OPERATION_DATA_DUPLICATE;
                                if (hasActiveUncommittedOwner(old)) {
                                    try {
                                        result = TransactionalValue.addWaitingTransaction(old,
                                                transaction);
                                    } catch (Throwable t) {
                                        releaseInsertLock(lockable);
                                        topHandler.handleException(t);
                                        return;
                                    }
                                    if (result != Transaction.OPERATION_NEED_WAIT) {
                                        // 等待登记时拥有者可能已提交或回滚、锁也可能已释放，
                                        // 需要重新检查当前记录而不是一律报重复键。
                                        try {
                                            result = resolveInvisibleLiveAfterWaitRetry(key);
                                        } catch (Throwable t) {
                                            releaseInsertLock(lockable);
                                            topHandler.handleException(t);
                                            return;
                                        }
                                    }
                                }
                                releaseInsertLock(lockable);
                                topHandler.handleResult(result);
                                return;
                            }
                            // 重复键，新插入的lockable会被丢弃，必须释放它上面加的行锁
                            releaseInsertLock(lockable);
                            topHandler.handleResult(Transaction.OPERATION_DATA_DUPLICATE);
                            return;
                        }
                    } else {
                        // put使用putIfAbsent写入，old!=null说明map里已经存在记录，新lockable没有写入。
                        // 不能把它当成no-op只释放锁：墓碑要复活，活记录要按更新处理(必要时等待/重试)。
                        insertRecord.setUndone(true);
                        if (old.getLockedValue() == null) {
                            if (!canRevive(old)) {
                                int result = 0;
                                Throwable waitError = null;
                                try {
                                    result = TransactionalValue.addWaitingTransaction(old, transaction);
                                } catch (Throwable t) {
                                    waitError = t;
                                } finally {
                                    releaseInsertLock(lockable);
                                }
                                if (waitError != null)
                                    topHandler.handleException(waitError);
                                else
                                    topHandler.handleResult(result);
                                return;
                            }
                            try {
                                reviveTombstone(key, old, lockable);
                            } catch (Throwable t) {
                                topHandler.handleException(t);
                                return;
                            }
                        } else {
                            releaseInsertLock(lockable);
                            try {
                                int ret = tryUpdateOrRemove(key, getUpdatedValue(lockable), old,
                                        false);
                                if (ret != Transaction.OPERATION_COMPLETE) {
                                    topHandler.handleResult(ret);
                                    return;
                                }
                            } catch (Throwable t) {
                                topHandler.handleException(t);
                                return;
                            }
                        }
                    }
                }
                topHandler.handleResult(Transaction.OPERATION_COMPLETE);
            } else {
                insertRecord.setUndone(true);
                releaseInsertLock(lockable);
                topHandler.handleException(ar.getCause());
            }
        };
        try {
            // put也使用putIfAbsent：put0已经先get过，并发插入时由handler按update/复活处理，
            // 不能用put直接覆盖map里已有的记录
            map.putIfAbsent(transaction.getSession(), key, lockable, handler);
        } catch (Throwable t) {
            insertRecord.setUndone(true);
            releaseInsertLock(lockable);
            topHandler.handleException(t);
        }
    }

    @Override
    public int tryUpdate(K key, V newValue, Lockable lockable, boolean isLockedBySelf) {
        SystemOutline.createNode(SystemOutlineNode.tryUpdate);
        DataUtils.checkNotNull(newValue, "newValue");
        return tryUpdateOrRemove(key, newValue, lockable, isLockedBySelf);
    }

    @Override
    public int tryRemove(K key, Lockable lockable, boolean isLockedBySelf) {
        SystemOutline.createNode(SystemOutlineNode.tryRemove);
        return tryUpdateOrRemove(key, null, lockable, isLockedBySelf);
    }

    // 在SQL层对应update或delete语句，当value为null时代表delete，否则代表update。
    // 如果当前行已经被其他事务锁住了那么返回一个非Transaction.OPERATION_COMPLETE值表示更新或删除失败了，当前事务要让出当前线程。
    protected int tryUpdateOrRemove(K key, V value, Lockable lockable, boolean isLockedBySelf) {
        transaction.checkNotClosed();
        DataUtils.checkNotNull(lockable, "lockable");
        // 提前调用tryLock的场景直接跳过
        if (!isLockedBySelf && TransactionalValue.tryLock(lockable, transaction) != 1) {
            // 当前行已经被其他事务锁住了
            return Transaction.OPERATION_NEED_WAIT;
        }
        if (lockable.isNoneLock()) {
            TransactionalValue.setTransaction(transaction, lockable); // 二级索引需要设置
            if (markDirtyPage(key, lockable) != null)
                map.put(key, lockable);
        } else {
            // 原地改已有行的值时，行上的PageListener可能还指向切割前的老页(链到了祖先节点)，
            // 只标脏祖先页不会让真正的叶子页变脏，页被checkpoint写干净后更新就不会再写盘，
            // 所以按key重新put一次，让BTree重新定位叶子页并标脏
            map.put(key, lockable);
        }
        lockable.setMetaVersion(getValueType().getMetaVersion());
        Object oldValue = lockable.getLockedValue();

        if (value == null && lockable.isIndexKey() && removeUncommittedInsert(key, lockable))
            return Transaction.OPERATION_COMPLETE;

        // 删除二级索引项时列值会保留下来(见IndexKey.setLockedValue)，
        // BTree仍然可以按原来的顺序比较这个墓碑
        lockable.setLockedValue(value);
        addUndoLog(key, lockable, oldValue);
        return Transaction.OPERATION_COMPLETE;
    }

    @Override
    public int tryLock(K key, Lockable lockable) {
        DataUtils.checkNotNull(lockable, "lockable");
        transaction.checkNotClosed();
        int ret = TransactionalValue.tryLock(lockable, transaction);
        if (ret > 0) {
            Lockable value = markDirtyPage(key, lockable);
            if (value != null) {
                lockable.getLock().setLockable(value);
                ret = -2;
            }
        }
        return ret;
    }

    private static Lockable markDirtyPage(Object key, Lockable lockable) {
        PageListener oldPageListener = lockable.getPageListener();
        return oldPageListener.getPageReference().markDirtyPage(key, oldPageListener);
    }

    @Override
    public boolean isLocked(Lockable lockable) {
        return TransactionalValue.isLocked(transaction, lockable.getLock());
    }

    @Override
    public int addWaitingTransaction(Lockable lockable) {
        return TransactionalValue.addWaitingTransaction(lockable, transaction);
    }

    @Override
    public Lockable getLockableValue(K key) {
        return map.get(key);
    }

    @Override
    public Object getOldValue(Lockable lockable) {
        ConcurrentHashMap<Lockable, Object> cache = map.getOldValueCache();
        if (cache != null) {
            OldValue v = (OldValue) cache.get(lockable);
            if (v != null)
                return v.value;
        }
        return null;
    }

    //////////////////// 以下是StorageMap与写操作相关的同步和异步API的实现 ////////////////////////////////

    @Override
    public V put(K key, V value) {
        return put0(transaction.getSession(), key, value, null, false);
    }

    @Override
    public void put(K key, V value, AsyncResultHandler<V> handler) {
        put0(transaction.getSession(), key, value, handler, false);
    }

    @Override
    public void put(InternalSession session, K key, V value, AsyncResultHandler<V> handler) {
        put0(session, key, value, handler, false);
    }

    @Override
    public V putIfAbsent(K key, V value) {
        return put0(transaction.getSession(), key, value, null, true);
    }

    @Override
    public void putIfAbsent(K key, V value, AsyncResultHandler<V> handler) {
        put0(transaction.getSession(), key, value, handler, true);
    }

    @Override
    public void putIfAbsent(InternalSession session, K key, V value, AsyncResultHandler<V> handler) {
        put0(session, key, value, handler, true);
    }

    private V put0(InternalSession session, K key, V value, AsyncResultHandler<V> handler,
            boolean ifAbsent) {
        AtomicReference<V> vRef = new AtomicReference<>();
        if (handler != null) {
            put0(session, key, value, handler, ifAbsent, vRef);
        } else {
            SchedulerListener<V> listener = SchedulerListener.createSchedulerListener();
            put0(session, key, value, listener, ifAbsent, vRef);
            listener.await();
        }
        return vRef.get();
    }

    private void put0(InternalSession session, K key, V value, AsyncResultHandler<V> handler,
            boolean ifAbsent, AtomicReference<V> vRef) {
        // 为了支持可重复读事务，还是要读出旧值
        Lockable lockable = map.get(key);
        if (lockable != null && lockable.getLockedValue() != null && !ifAbsent) {
            tryUpdateOrRemove(key, value, lockable, handler, vRef);
        } else {
            lockable = toLockable(value);
            // 墓碑(getLockedValue()==null)必须走add/reviveTombstone：
            // tryUpdateOrRemove会因tryLock对墓碑返回-1而误入NEED_WAIT路径，
            // 也无法正确复活唯一索引项的rowId/锁/metaVersion。
            add(key, lockable, ifAbsent, vRef, ar -> {
                if (ar.isSucceeded()) {
                    Integer result = ar.getResult();
                    if (result != null && (result == Transaction.OPERATION_NEED_WAIT
                            || result == Transaction.OPERATION_NEED_RETRY)) {
                        // wait/retry不能当成插入/更新成功回调，否则调用方会拿到旧值/空值当成功结果
                        handler.handleException(DataUtils.newIllegalStateException(
                                DataUtils.ERROR_TRANSACTION_LOCKED, "Entry is locked"));
                    } else if (result != null
                            && result == Transaction.OPERATION_DATA_DUPLICATE
                            && vRef.get() == null) {
                        // 记录存在但对当前快照不可见(SIGHTLESS)且已提交，旧逻辑返回null
                        // 会被误当成插入成功；这里按冲突/locked信号通知调用方。
                        handler.handleException(DataUtils.newIllegalStateException(
                                DataUtils.ERROR_TRANSACTION_LOCKED, "Entry is locked"));
                    } else {
                        handler.handleResult(vRef.get());
                    }
                } else {
                    handler.handleException(ar.getCause());
                }
            });
        }
    }

    private Lockable toLockable(V value) {
        DataUtils.checkNotNull(value, "value");
        Lockable lockable;
        if (value instanceof Lockable)
            lockable = (Lockable) value;
        else
            lockable = new TransactionalValue(value); // 内部没有增加行锁
        return lockable;
    }

    @Override
    public K append(V value) {
        return append0(transaction.getSession(), value, null);
    }

    @Override
    public void append(V value, AsyncResultHandler<K> handler) {
        append0(transaction.getSession(), value, handler);
    }

    @Override
    public void append(InternalSession session, V value, AsyncResultHandler<K> handler) {
        append0(session, value, handler);
    }

    @Override
    public void append(AsyncResultHandler<K> handler, Lockable lockable) {
        append0(transaction.getSession(), lockable, handler);
    }

    private K append0(InternalSession session, V value, AsyncResultHandler<K> handler) {
        Lockable lockable = toLockable(value);
        return append0(session, lockable, handler);
    }

    // 追加新记录时不会产生事务冲突
    private K append0(InternalSession session, Lockable lockable, AsyncResultHandler<K> handler) {
        TransactionalValue.insertLock(lockable, transaction); // 内部有增加行锁
        if (handler != null) {
            map.append(session, lockable, ar -> {
                if (ar.isSucceeded()) {
                    addUndoLog(ar.getResult(), lockable, null);
                }
                handler.handle(ar);
            });
            return null;
        } else {
            K key = map.append(lockable);
            // 记事务log和append新值都是更新内存中的相应数据结构，所以不必把log调用放在append前面
            // 放在前面的话调用log方法时就不知道key是什么，当事务要rollback时就不知道如何修改map的内存数据
            addUndoLog(key, lockable, null);
            return key;
        }
    }

    private UndoLogRecord addUndoLog(Object key, Lockable lockable, Object oldValue) {
        UndoLogRecord r = transaction.undoLog.add(map, key, lockable, oldValue);
        transaction.onUndoLogAdded();
        return r;
    }

    private static void setInsertRecord(Lockable lockable, UndoLogRecord insertRecord) {
        Lock lock = lockable.getLock();
        if (lock instanceof RowLock)
            ((RowLock) lock).setInsertRecord(insertRecord);
    }

    // 本事务插入又删除的索引项：直接物理删除。
    // 如果只是打删除标记，会留下一个"墓碑"，而唯一索引比较时不看 rowId，
    // 之后同键的记录再插进来时会跟这个墓碑比较相等，提交时按 key 删除就可能删错行
    private boolean removeUncommittedInsert(Object key, Lockable lockable) {
        Lock lock = lockable.getLock();
        if (!(lock instanceof RowLock))
            return false;
        RowLock rowLock = (RowLock) lock;
        UndoLogRecord insertRecord = rowLock.getInsertRecord();
        if (insertRecord == null || insertRecord.isUndone())
            return false;
        insertRecord.setUndone(true);
        rowLock.setInsertRecord(null);
        // 必须在列值还在的时候删，置空之后BTree就无法按比较定位这一项了。
        // 页操作可能还没执行完，此时lockable还没有关联到页(lock的pageListener为null)，
        // 等于什么都没插进去，不用标脏页也不用删(与UndoLogRecord.removeInsertedKey的判空保持一致)。
        PageListener pageListener = rowLock.getPageListener();
        if (pageListener != null) {
            // markDirtyPage内部也会解引用pageListener，必须在判空之后再调用
            Lockable relocated = markDirtyPage(key, lockable);
            // relocated != null且不是当前lockable，说明key已经指向了另一条记录，不能误删
            if (relocated == null || relocated == lockable) {
                PageListener currentListener = rowLock.getPageListener();
                if (currentListener == null)
                    currentListener = pageListener;
                // 二级索引的key就是lockable自身，用自身删除比较稳定；
                // 行记录仍然按key删除
                Object removalKey = lockable.isIndexKey() ? lockable : key;
                currentListener.getPageReference().remove(removalKey);
            }
        }
        lockable.setLockedValue(null);
        return true;
    }

    @Override
    public V remove(K key) {
        return remove0(key, null);
    }

    @Override
    public void remove(K key, AsyncResultHandler<V> handler) {
        remove0(key, handler);
    }

    @Override
    public void remove(InternalSession session, K key, AsyncResultHandler<V> handler) {
        remove0(key, handler);
    }

    private V remove0(K key, AsyncResultHandler<V> handler) {
        AtomicReference<V> vRef = new AtomicReference<>();
        Lockable lockable = map.get(key);
        if (lockable == null) {
            if (handler != null)
                handler.handleResult(null);
        } else {
            if (handler != null) {
                tryUpdateOrRemove(key, null, lockable, handler, vRef);
            } else {
                SchedulerListener<V> listener = SchedulerListener.createSchedulerListener();
                tryUpdateOrRemove(key, null, lockable, listener, vRef);
                listener.await();
            }
        }
        return vRef.get();
    }

    private void tryUpdateOrRemove(K key, V value, Lockable lockable, AsyncResultHandler<V> handler,
            AtomicReference<V> vRef) {
        // tryUpdateOrRemove可能会改变oldValue的内部状态，所以提前拿到返回值
        V oldValue = getUnwrapValue(key, lockable);
        vRef.set(oldValue);
        if (tryUpdateOrRemove(key, value, lockable, false) == Transaction.OPERATION_COMPLETE)
            handler.handleResult(oldValue);
        else
            handler.handleException(DataUtils
                    .newIllegalStateException(DataUtils.ERROR_TRANSACTION_LOCKED, "Entry is locked"));
    }
}
