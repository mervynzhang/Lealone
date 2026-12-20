/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.db.index.hash;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedTransferQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.index.Cursor;
import com.lealone.db.index.Index;
import com.lealone.db.index.IndexColumn;
import com.lealone.db.index.IndexOperator;
import com.lealone.db.index.IndexType;
import com.lealone.db.row.Row;
import com.lealone.db.row.SearchRow;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueNull;
import com.lealone.transaction.Transaction;

// 同一 key 的 add/remove 通过 rows.compute + 索引事务锁串行化，读可并发。
// NonUniqueHashIndex 是同步索引，pending 变更以 per-transaction overlay 保存，
// commit 时应用、rollback/savepoint 时丢弃/截断，未提交数据对其他事务不可见。
public class NonUniqueHashIndex extends HashIndex<NonUniqueHashIndex.RowKeyBucket> {

    // Rows whose committed base entry was dropped by the most recent rekey
    // apply. Rollback rekey only merges these rows back from visibleKeys.
    private HashSet<Long> lastRekeyDroppedRowKeys = new HashSet<>();
    private HashMap<Long, DroppedKeyInfo> lastRekeyDroppedBaseKeys = new HashMap<>();

    /**
     * Compatibility bucket type (still a LinkedTransferQueue for existing
     * callers/tests that inspect/cast the raw map), backed by an O(1) row-key
     * count map. All inherited collection mutators and iterators maintain the
     * same multiplicity/count invariants.
     */
    static final class RowKeyBucket extends LinkedTransferQueue<Long> {
        private static final long serialVersionUID = 1L;

        private static final class Token {
            final Long value;
            boolean consumed;

            Token(Long value) {
                this.value = value;
            }
        }

        private transient ConcurrentHashMap<Long, Integer> counts = new ConcurrentHashMap<>();
        private transient AtomicInteger total = new AtomicInteger();
        private transient Object bucketLock = new Object();
        private transient int waitingConsumers;
        // Mirrors the backing queue in FIFO order so transfer/tryTransfer can
        // wait for the exact element occurrence they enqueued (even when the
        // same row key appears multiple times) and removal/clear of another
        // element cannot falsely complete the transfer.
        private transient ArrayDeque<Token> tokens = new ArrayDeque<>();

        private Object lock() {
            Object l = bucketLock;
            if (l == null) {
                synchronized (this) {
                    l = bucketLock;
                    if (l == null) {
                        l = new Object();
                        bucketLock = l;
                    }
                }
            }
            return l;
        }

        private Token addBasicLocked(Long e) {
            if (e == null) {
                throw new NullPointerException();
            }
            counts.merge(e, Integer.valueOf(1), Integer::sum);
            total.incrementAndGet();
            super.add(e);
            Token token = new Token(e);
            tokens.addLast(token);
            return token;
        }

        private Token addLocked(Long e) {
            Token token = addBasicLocked(e);
            lock().notifyAll();
            return token;
        }

        private void addInternal(Long e) {
            synchronized (lock()) {
                addLocked(e);
            }
        }

        private void decrementCountLocked(Long e) {
            Integer count = counts.get(e);
            if (count == null) {
                return;
            }
            if (count.intValue() <= 1) {
                counts.remove(e);
            } else {
                counts.put(e, Integer.valueOf(count.intValue() - 1));
            }
            total.decrementAndGet();
        }

        private boolean removeFirstTokenLocked(Long value) {
            Iterator<Token> it = tokens.iterator();
            while (it.hasNext()) {
                Token token = it.next();
                if (value == null ? token.value == null : value.equals(token.value)) {
                    it.remove();
                    token.consumed = true;
                    return true;
                }
            }
            return false;
        }

        private int removeAllTokensLocked(Long value) {
            int n = 0;
            Iterator<Token> it = tokens.iterator();
            while (it.hasNext()) {
                Token token = it.next();
                if (value == null ? token.value == null : value.equals(token.value)) {
                    it.remove();
                    token.consumed = true;
                    n++;
                }
            }
            return n;
        }

        private boolean removeTokenByIdentityLocked(Token target) {
            if (target == null || target.consumed) {
                return false;
            }
            Iterator<Token> it = tokens.iterator();
            boolean removed = false;
            while (it.hasNext()) {
                Token token = it.next();
                if (token == target) {
                    it.remove();
                    removed = true;
                    break;
                }
            }
            if (!removed) {
                target.consumed = true;
                return false;
            }
            target.consumed = true;
            // Rebuild the backing queue from the exact remaining token order so
            // duplicates of the same row key are not removed by remove(Object).
            super.clear();
            for (Token token : tokens) {
                super.add(token.value);
            }
            decrementCountLocked(target.value);
            lock().notifyAll();
            return true;
        }

        private Long pollHeadLocked() {
            Long e = super.poll();
            if (e == null) {
                return null;
            }
            Token token = tokens.pollFirst();
            if (token != null) {
                token.consumed = true;
            } else {
                removeFirstTokenLocked(e);
            }
            decrementCountLocked(e);
            return e;
        }

        private boolean removeFirstLocked(Long e) {
            boolean removed = super.remove(e);
            if (removed) {
                removeFirstTokenLocked(e);
                decrementCountLocked(e);
                lock().notifyAll();
            }
            return removed;
        }

        private int removeAllOccurrencesLocked(Long e) {
            int n = 0;
            while (super.remove(e)) {
                n++;
            }
            if (n > 0) {
                removeAllTokensLocked(e);
                counts.remove(e);
                total.addAndGet(-n);
                lock().notifyAll();
            }
            return n;
        }

        boolean addIfAbsent(long rowKey) {
            Long key = Long.valueOf(rowKey);
            synchronized (lock()) {
                if (counts.get(key) != null) {
                    return false;
                }
                counts.put(key, Integer.valueOf(1));
                total.incrementAndGet();
                super.add(key);
                tokens.addLast(new Token(key));
                lock().notifyAll();
                return true;
            }
        }

        boolean containsRowKey(long rowKey) {
            return counts.containsKey(Long.valueOf(rowKey));
        }

        boolean removeRowKey(long rowKey) {
            Long key = Long.valueOf(rowKey);
            synchronized (lock()) {
                Integer removed = counts.remove(key);
                if (removed == null) {
                    return false;
                }
                int n = 0;
                while (super.remove(key)) {
                    n++;
                }
                removeAllTokensLocked(key);
                total.addAndGet(-n);
                if (n > 0) {
                    lock().notifyAll();
                }
                return n > 0;
            }
        }

        ArrayList<Long> snapshotRowKeys() {
            synchronized (lock()) {
                return new ArrayList<>(counts.keySet());
            }
        }

        @Override
        public boolean add(Long e) {
            addInternal(e);
            return true;
        }

        @Override
        public boolean offer(Long e) {
            addInternal(e);
            return true;
        }

        @Override
        public boolean offer(Long e, long timeout, TimeUnit unit) {
            if (unit == null) {
                throw new NullPointerException();
            }
            addInternal(e);
            return true;
        }

        @Override
        public void put(Long e) {
            addInternal(e);
        }

        @Override
        public boolean addAll(Collection<? extends Long> c) {
            if (c == null) {
                throw new NullPointerException();
            }
            synchronized (lock()) {
                boolean modified = false;
                for (Long e : c) {
                    if (e == null) {
                        throw new NullPointerException();
                    }
                }
                for (Long e : c) {
                    addBasicLocked(e);
                    modified = true;
                }
                if (modified) {
                    lock().notifyAll();
                }
                return modified;
            }
        }

        @Override
        public boolean contains(Object o) {
            return o instanceof Long && counts.containsKey(o);
        }

        @Override
        public boolean remove(Object o) {
            if (!(o instanceof Long)) {
                return false;
            }
            synchronized (lock()) {
                return removeFirstLocked((Long) o);
            }
        }

        @Override
        public boolean removeAll(Collection<?> c) {
            if (c == null) {
                throw new NullPointerException();
            }
            boolean modified = false;
            synchronized (lock()) {
                for (Object o : c) {
                    if (o instanceof Long) {
                        modified |= removeAllOccurrencesLocked((Long) o) > 0;
                    }
                }
            }
            return modified;
        }

        @Override
        public boolean retainAll(Collection<?> c) {
            if (c == null) {
                throw new NullPointerException();
            }
            boolean modified = false;
            synchronized (lock()) {
                for (Long key : snapshotRowKeys()) {
                    if (!c.contains(key)) {
                        modified |= removeAllOccurrencesLocked(key) > 0;
                    }
                }
            }
            return modified;
        }

        @Override
        public boolean removeIf(Predicate<? super Long> filter) {
            if (filter == null) {
                throw new NullPointerException();
            }
            boolean modified = false;
            synchronized (lock()) {
                for (Long key : snapshotRowKeys()) {
                    if (filter.test(key)) {
                        modified |= removeAllOccurrencesLocked(key) > 0;
                    }
                }
            }
            return modified;
        }

        @Override
        public boolean isEmpty() {
            return total.get() == 0;
        }

        @Override
        public int size() {
            return total.get();
        }

        @Override
        public int remainingCapacity() {
            return Integer.MAX_VALUE;
        }

        @Override
        public Iterator<Long> iterator() {
            final ArrayList<Long> snapshot;
            synchronized (lock()) {
                snapshot = new ArrayList<>(tokens.size());
                for (Token token : tokens) {
                    snapshot.add(token.value);
                }
            }
            return new Iterator<Long>() {
                int index;
                Long last;

                @Override
                public boolean hasNext() {
                    return index < snapshot.size();
                }

                @Override
                public Long next() {
                    if (index >= snapshot.size()) {
                        throw new NoSuchElementException();
                    }
                    last = snapshot.get(index++);
                    return last;
                }

                @Override
                public void remove() {
                    if (last == null) {
                        throw new IllegalStateException();
                    }
                    synchronized (lock()) {
                        if (!removeFirstLocked(last)) {
                            return;
                        }
                    }
                    snapshot.remove(index - 1);
                    index--;
                    last = null;
                }
            };
        }

        @Override
        public void clear() {
            synchronized (lock()) {
                super.clear();
                counts.clear();
                total.set(0);
                for (Token token : tokens) {
                    token.consumed = true;
                }
                tokens.clear();
                lock().notifyAll();
            }
        }

        @Override
        public Long peek() {
            synchronized (lock()) {
                return super.peek();
            }
        }

        @Override
        public Long poll() {
            synchronized (lock()) {
                Long e = pollHeadLocked();
                if (e != null) {
                    lock().notifyAll();
                }
                return e;
            }
        }

        @Override
        public Long poll(long timeout, TimeUnit unit) throws InterruptedException {
            if (unit == null) {
                throw new NullPointerException();
            }
            long nanos = unit.toNanos(timeout);
            if (nanos <= 0) {
                return poll();
            }
            long deadline = System.nanoTime() + nanos;
            synchronized (lock()) {
                while (true) {
                    Long e = pollHeadLocked();
                    if (e != null) {
                        lock().notifyAll();
                        return e;
                    }
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        return null;
                    }
                    waitingConsumers++;
                    try {
                        lock().wait(remaining / 1_000_000L, (int) (remaining % 1_000_000L));
                    } finally {
                        waitingConsumers--;
                    }
                }
            }
        }

        @Override
        public Long take() throws InterruptedException {
            synchronized (lock()) {
                while (true) {
                    Long e = pollHeadLocked();
                    if (e != null) {
                        lock().notifyAll();
                        return e;
                    }
                    waitingConsumers++;
                    try {
                        lock().wait();
                    } finally {
                        waitingConsumers--;
                    }
                }
            }
        }

        @Override
        public void transfer(Long e) throws InterruptedException {
            if (e == null) {
                throw new NullPointerException();
            }
            synchronized (lock()) {
                Token token = addLocked(e);
                boolean interrupted = false;
                while (!token.consumed) {
                    try {
                        lock().wait();
                    } catch (InterruptedException ie) {
                        interrupted = true;
                        break;
                    }
                }
                if (interrupted) {
                    if (!token.consumed) {
                        removeTokenByIdentityLocked(token);
                    }
                    Thread.currentThread().interrupt();
                    throw new InterruptedException();
                }
            }
        }

        @Override
        public boolean tryTransfer(Long e) {
            if (e == null) {
                throw new NullPointerException();
            }
            synchronized (lock()) {
                if (waitingConsumers > 0) {
                    addLocked(e);
                    return true;
                }
                return false;
            }
        }

        @Override
        public boolean tryTransfer(Long e, long timeout, TimeUnit unit)
                throws InterruptedException {
            if (e == null || unit == null) {
                throw new NullPointerException();
            }
            long nanos = unit.toNanos(timeout);
            synchronized (lock()) {
                if (waitingConsumers > 0) {
                    addLocked(e);
                    return true;
                }
                if (nanos <= 0) {
                    return false;
                }
                Token token = addLocked(e);
                long deadline = System.nanoTime() + nanos;
                while (!token.consumed) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        if (!token.consumed) {
                            removeTokenByIdentityLocked(token);
                        }
                        return false;
                    }
                    try {
                        lock().wait(remaining / 1_000_000L,
                                (int) (remaining % 1_000_000L));
                    } catch (InterruptedException ie) {
                        if (!token.consumed) {
                            removeTokenByIdentityLocked(token);
                        }
                        throw ie;
                    }
                }
                return true;
            }
        }

        @Override
        public boolean hasWaitingConsumer() {
            synchronized (lock()) {
                return waitingConsumers > 0;
            }
        }

        @Override
        public int getWaitingConsumerCount() {
            synchronized (lock()) {
                return waitingConsumers;
            }
        }

        @Override
        public int drainTo(Collection<? super Long> c) {
            return drainTo(c, Integer.MAX_VALUE);
        }

        @Override
        public int drainTo(Collection<? super Long> c, int maxElements) {
            if (c == null) {
                throw new NullPointerException();
            }
            if (c == this) {
                throw new IllegalArgumentException();
            }
            if (maxElements <= 0) {
                return 0;
            }
            synchronized (lock()) {
                int n = 0;
                while (n < maxElements) {
                    Long e = pollHeadLocked();
                    if (e == null) {
                        break;
                    }
                    c.add(e);
                    n++;
                }
                if (n > 0) {
                    lock().notifyAll();
                }
                return n;
            }
        }

        @Override
        public Object[] toArray() {
            synchronized (lock()) {
                return super.toArray();
            }
        }

        @Override
        public <T> T[] toArray(T[] a) {
            synchronized (lock()) {
                return super.toArray(a);
            }
        }

        private void writeObject(ObjectOutputStream s) throws IOException {
            synchronized (lock()) {
                s.defaultWriteObject();
                int count = tokens.size();
                s.writeInt(count);
                for (Token token : tokens) {
                    s.writeObject(token.value);
                }
            }
        }

        private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
            s.defaultReadObject();
            // LinkedTransferQueue's own readObject runs before this method
            // and restores the backing nodes from its slot. Drop that copy:
            // this class serializes one atomic snapshot of tokens/counts under
            // bucketLock and rebuilds both the queue and counts from it.
            super.clear();
            bucketLock = new Object();
            counts = new ConcurrentHashMap<>();
            total = new AtomicInteger();
            tokens = new ArrayDeque<>();
            waitingConsumers = 0;
            int count = s.readInt();
            for (int i = 0; i < count; i++) {
                Long value = (Long) s.readObject();
                if (value != null) {
                    addBasicLocked(value);
                }
            }
        }
    }

    private static final class PendingBucket {
        final HashSet<Long> added = new HashSet<>();
        final HashSet<Long> removed = new HashSet<>();

        boolean isEmpty() {
            return added.isEmpty() && removed.isEmpty();
        }
    }

    private static final class StateRekey {
        final HashTxState state;
        final ArrayList<HashMutation> ops;
        final HashMap<Value, PendingBucket> overlay;

        StateRekey(HashTxState state, ArrayList<HashMutation> ops,
                HashMap<Value, PendingBucket> overlay) {
            this.state = state;
            this.ops = ops;
            this.overlay = overlay;
        }
    }

    private static final class NonUniqueRekeyPlan {
        final HashMap<Value, RowKeyBucket> newRows;
        final HashMap<Long, Value> newIndexed;
        final ArrayList<StateRekey> states;
        final HashMap<Value, ArrayList<Long>> sourceRows;
        final HashMap<Long, Value> sourceIndexed;
        final HashSet<Long> droppedRowKeys;
        final HashMap<Long, DroppedKeyInfo> droppedInfos;

        NonUniqueRekeyPlan(HashMap<Value, RowKeyBucket> newRows,
                HashMap<Long, Value> newIndexed, ArrayList<StateRekey> states,
                HashMap<Value, ArrayList<Long>> sourceRows,
                HashMap<Long, Value> sourceIndexed, HashSet<Long> droppedRowKeys,
                HashMap<Long, DroppedKeyInfo> droppedInfos) {
            this.newRows = newRows;
            this.newIndexed = newIndexed;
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
        final HashMap<Value, PendingBucket> overlay;

        StateRekeyUndo(HashTxState state, ArrayList<HashMutation> ops,
                HashMap<Value, PendingBucket> overlay) {
            this.state = state;
            this.ops = ops;
            this.overlay = overlay;
        }
    }

    private static final class NonUniqueRekeyUndo {
        final HashMap<Value, ArrayList<Long>> rows;
        final HashMap<Long, Value> indexed;
        final ArrayList<StateRekeyUndo> states;
        final HashSet<Long> droppedRowKeys;
        final HashMap<Long, DroppedKeyInfo> droppedInfos;

        NonUniqueRekeyUndo(HashMap<Value, ArrayList<Long>> rows,
                HashMap<Long, Value> indexed, ArrayList<StateRekeyUndo> states,
                HashSet<Long> droppedRowKeys, HashMap<Long, DroppedKeyInfo> droppedInfos) {
            this.rows = rows;
            this.indexed = indexed;
            this.states = states;
            this.droppedRowKeys = droppedRowKeys;
            this.droppedInfos = droppedInfos;
        }
    }

    private static final class NonUniqueCommitPlan {
        final HashMap<Value, PendingBucket> pending;

        NonUniqueCommitPlan(HashMap<Value, PendingBucket> pending) {
            this.pending = pending;
        }
    }

    private static final class NonUniqueCommitUndo {
        final HashMap<Long, Value> previousIndexed = new HashMap<>();
        final HashMap<Long, Value> appliedIndexed = new HashMap<>();
        final HashMap<Long, Long> appliedRowVersions = new HashMap<>();
        final HashMap<Long, Boolean> previousTombstones = new HashMap<>();
        final HashMap<Long, Boolean> appliedTombstones = new HashMap<>();
    }

    public NonUniqueHashIndex(Table table, int id, String indexName, IndexType indexType,
            IndexColumn[] columns) {
        super(table, id, indexName, indexType, columns);
    }

    @SuppressWarnings("unchecked")
    private static HashMap<Value, PendingBucket> overlay(HashTxState state) {
        return (HashMap<Value, PendingBucket>) state.overlay;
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
                PendingBucket pending = overlay(state).get(key);
                if (pending != null) {
                    Long boxed = Long.valueOf(rowKey);
                    if (pending.removed.contains(boxed)) {
                        return false;
                    }
                    if (pending.added.contains(boxed)) {
                        return true;
                    }
                }
            }
            return baseContainsLocked(key, rowKey);
        } finally {
            txStatesLock.unlock();
        }
    }

    private boolean baseContainsLocked(Value key, long rowKey) {
        RowKeyBucket bucket = rows.get(key);
        return bucket != null && bucket.containsRowKey(rowKey);
    }

    // Base map mutations; callers hold txStatesLock.
    private void baseAddLocked(Value key, long rowKey) {
        Long boxed = Long.valueOf(rowKey);
        boolean rowChanged = false;
        lastRekeyDroppedRowKeys.remove(boxed);
        Value oldKey = indexedRowKeys.get(boxed);
        if (oldKey != null && !oldKey.equals(key)) {
            if (removeRowKeyFromBucketLocked(oldKey, boxed)) {
                rowChanged = true;
            }
        }
        if (addRowKeyToBucketOnlyLocked(key, boxed)) {
            rowChanged = true;
        }
        Value previous = indexedRowKeys.put(boxed, key);
        if (!key.equals(previous)) {
            rowChanged = true;
        }
        if (isBuilding()) {
            if (snapshotBuildTombstone(rowKey)) {
                clearBuildTombstone(rowKey);
                rowChanged = true;
            }
        }
        if (rowChanged) {
            nextRowBaseVersionLocked(rowKey);
        }
    }

    private void baseRemoveLocked(Value key, long rowKey) {
        Long boxed = Long.valueOf(rowKey);
        boolean rowChanged = false;
        if (removeRowKeyFromBucketLocked(key, boxed)) {
            rowChanged = true;
        }
        // Also clear a reverse mapping even if the raw bucket was cleared by a
        // test or an earlier rebuild pass.
        Value indexed = indexedRowKeys.get(boxed);
        if (indexed != null && indexed.equals(key)) {
            if (indexedRowKeys.remove(boxed, key)) {
                rowChanged = true;
            }
        }
        if (isBuilding()) {
            if (!snapshotBuildTombstone(rowKey)) {
                addBuildTombstone(rowKey);
                rowChanged = true;
            }
        }
        if (rowChanged) {
            nextRowBaseVersionLocked(rowKey);
        }
    }

    private boolean addRowKeyToBucketOnlyLocked(Value key, Long rowKey) {
        final long rk = rowKey.longValue();
        final boolean[] changed = new boolean[1];
        rows.compute(key, (k, bucket) -> {
            if (bucket == null) {
                bucket = new RowKeyBucket();
            }
            if (bucket.addIfAbsent(rk)) {
                changed[0] = true;
            }
            return bucket;
        });
        if (changed[0]) {
            nextKeyBaseVersionLocked(key);
        }
        return changed[0];
    }

    private boolean removeRowKeyFromBucketLocked(Value key, Long rowKey) {
        final long rk = rowKey.longValue();
        final boolean[] changed = new boolean[1];
        rows.computeIfPresent(key, (k, bucket) -> {
            if (bucket.removeRowKey(rk)) {
                changed[0] = true;
            }
            return bucket.isEmpty() ? null : bucket;
        });
        if (changed[0]) {
            nextKeyBaseVersionLocked(key);
        }
        return changed[0];
    }

    @Override
    public void add(ServerSession session, Row row, AsyncResultHandler<Integer> handler) {
        if (closedCheck(handler)) {
            return;
        }
        if (row == null) {
            onComplete(handler);
            return;
        }
        if (!isInTransaction(session) && isBuilding()) {
            addForBuild(session, row, handler);
            return;
        }
        Value indexKey = getIndexKeyForMutation(session, row, "add");
        if (indexKey == null) {
            onComplete(handler);
            return;
        }
        long rowKey = row.getKey();
        if (!isInTransaction(session)) {
            mutateDirect(indexKey, rowKey, true);
            onComplete(handler);
            return;
        }
        Transaction transaction = session.peekTransaction();
        txStatesLock.lock();
        try {
            if (closed) {
                onComplete(handler);
                return;
            }
            HashTxState state = getTxStateLocked(transaction);
            mutateLocked(session, transaction, state, indexKey, rowKey, true);
        } finally {
            txStatesLock.unlock();
        }
        onComplete(handler);
    }

    private boolean closedCheck(AsyncResultHandler<Integer> handler) {
        if (closed) {
            onComplete(handler);
            return true;
        }
        return false;
    }

    private void mutateDirect(Value key, long rowKey, boolean add) {
        txStatesLock.lock();
        try {
            if (closed) {
                return;
            }
            if (add) {
                baseAddLocked(key, rowKey);
            } else {
                baseRemoveLocked(key, rowKey);
            }
        } finally {
            txStatesLock.unlock();
        }
    }

    @Override
    protected boolean addForBuild(ServerSession session, Row row,
            AsyncResultHandler<Integer> handler) {
        if (closedCheck(handler)) {
            return false;
        }
        long rowKey = row.getKey();
        for (int attempt = 0; attempt < 8; attempt++) {
            Table.LayoutLease lease = null;
            boolean retry = false;
            try {
                lease = table.acquireLayoutLease(session);
                int layoutVersion = table.getVersion();
                if (closed || !isBuilding()) {
                    onComplete(handler);
                    return false;
                }
                if (hasPendingCommitUndos()) {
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
                    onComplete(handler);
                    return false;
                }
                if (hasPendingCommitUndos()) {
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
                            clearBuildDeferredRowKey(rowKey);
                            onComplete(handler);
                            return false;
                        }
                        if (indexedKeyOfRow(rowKey) != null) {
                            // Already indexed by a committed transaction update/insert.
                            clearBuildDeferredRowKey(rowKey);
                            onComplete(handler);
                            return false;
                        }
                        baseAddLocked(key, rowKey);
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

    @Override
    public void remove(ServerSession session, Row row, Value[] oldColumns, boolean isLockedBySelf,
            AsyncResultHandler<Integer> handler) {
        if (closedCheck(handler)) {
            return;
        }
        Value indexKey = getIndexKeyForMutation(session, oldColumns, "remove");
        if (indexKey == null || row == null) {
            onComplete(handler);
            return;
        }
        long rowKey = row.getKey();
        if (!isInTransaction(session)) {
            mutateDirect(indexKey, rowKey, false);
            onComplete(handler);
            return;
        }
        Transaction transaction = session.peekTransaction();
        txStatesLock.lock();
        try {
            if (closed) {
                onComplete(handler);
                return;
            }
            HashTxState state = getTxStateLocked(transaction);
            mutateLocked(session, transaction, state, indexKey, rowKey, false);
        } finally {
            txStatesLock.unlock();
        }
        onComplete(handler);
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
        if (oldRow.getKey() == newRow.getKey() && oldKey.equals(newKey)) {
            onComplete(handler);
            return;
        }
        remove(session, oldRow, oldCols, isLockedBySelf, ar -> {
            if (ar.isSucceeded()) {
                Integer result = ar.getResult();
                if (result != null && (result == Transaction.OPERATION_NEED_WAIT
                        || result == Transaction.OPERATION_NEED_RETRY)) {
                    handler.handle(ar);
                    return;
                }
                add(session, newRow, handler);
            } else {
                handler.handle(ar);
            }
        });
    }

    private void mutateLocked(ServerSession session, Transaction transaction, HashTxState state,
            Value key, long rowKey, boolean add) {
        HashMap<Value, PendingBucket> pending = state == null ? null : overlay(state);
        PendingBucket bucket = pending == null ? null : pending.get(key);
        Long boxed = Long.valueOf(rowKey);
        boolean changed;
        if (add) {
            if (bucket != null) {
                changed = bucket.removed.contains(boxed)
                        || (!bucket.added.contains(boxed) && !baseContainsLocked(key, rowKey));
            } else {
                changed = !baseContainsLocked(key, rowKey);
            }
        } else {
            if (bucket != null) {
                changed = bucket.added.contains(boxed) || (!bucket.removed.contains(boxed)
                        && (baseContainsLocked(key, rowKey) || isBuilding()));
            } else {
                changed = baseContainsLocked(key, rowKey) || isBuilding();
            }
        }
        if (changed) {
            if (state == null) {
                state = getOrCreateTxStateLocked(transaction, HashMap::new);
                pending = overlay(state);
            }
            recordMutation(session, state, add ? MUTATION_ADD : MUTATION_REMOVE, key, rowKey);
            bucket = pending.get(key);
            if (bucket != null && bucket.isEmpty()) {
                pending.remove(key);
            }
        }
    }

    private static void applyPendingMutation(PendingBucket bucket, HashMutation mutation) {
        Long rowKey = Long.valueOf(mutation.rowKey);
        if (mutation.type == MUTATION_ADD) {
            bucket.removed.remove(rowKey);
            bucket.added.add(rowKey);
        } else {
            bucket.added.remove(rowKey);
            bucket.removed.add(rowKey);
        }
    }

    @Override
    protected void applyMutationToOverlay(HashTxState state, HashMutation mutation) {
        HashMap<Value, PendingBucket> pending = overlay(state);
        PendingBucket bucket = pending.get(mutation.key);
        if (bucket == null) {
            bucket = new PendingBucket();
            pending.put(mutation.key, bucket);
        }
        applyPendingMutation(bucket, mutation);
    }

    @Override
    protected void rebuildOverlayLocked(HashTxState state) {
        HashMap<Value, PendingBucket> pending = overlay(state);
        pending.clear();
        for (int i = 0, size = state.ops.size(); i < size; i++) {
            HashMutation mutation = state.ops.get(i);
            PendingBucket bucket = pending.get(mutation.key);
            if (bucket == null) {
                bucket = new PendingBucket();
                pending.put(mutation.key, bucket);
            }
            applyPendingMutation(bucket, mutation);
        }
    }

    @Override
    protected void prepareCommitLocked(HashTxState state) {
        // Non-unique commits have no uniqueness validation to perform before
        // the publish phase; the overlay is applied as a per-row delta.
    }

    @Override
    protected void validateCommitPublishLocked(HashTxState state) {
        HashMap<Value, PendingBucket> pending = overlay(state);
        HashMap<Value, PendingBucket> snapshot = new HashMap<>(pending.size());
        for (Map.Entry<Value, PendingBucket> entry : pending.entrySet()) {
            PendingBucket source = entry.getValue();
            PendingBucket copy = new PendingBucket();
            copy.added.addAll(source.added);
            copy.removed.addAll(source.removed);
            snapshot.put(entry.getKey(), copy);
        }
        state.commitPlan = new NonUniqueCommitPlan(snapshot);
        checkPendingCommitUndoOverlapLocked(state, (NonUniqueCommitPlan) state.commitPlan);
    }

    // Row-conditional commit undo relies on a per-row base version. Two pending
    // published commits touching the same row would chain versions and make the
    // earlier undo skip its restore, so reject an overlapping publish with a
    // retryable lock timeout; after the pending commit finalizes/compensates the
    // caller can retry.
    private void checkPendingCommitUndoOverlapLocked(HashTxState state, NonUniqueCommitPlan plan) {
        HashMap<Value, PendingBucket> pending = plan.pending;
        if (pending.isEmpty()) {
            return;
        }
        HashSet<Long> rows = new HashSet<>();
        for (Map.Entry<Value, PendingBucket> entry : pending.entrySet()) {
            rows.addAll(entry.getValue().removed);
            rows.addAll(entry.getValue().added);
        }
        ArrayList<HashTxState> pendingStates = getPendingCommitUndoStatesLocked();
        for (int i = 0; i < pendingStates.size(); i++) {
            HashTxState other = pendingStates.get(i);
            if (other == state || !(other.commitUndo instanceof NonUniqueCommitUndo)) {
                continue;
            }
            NonUniqueCommitUndo otherUndo = (NonUniqueCommitUndo) other.commitUndo;
            for (Long rowKey : rows) {
                if (otherUndo.appliedIndexed.containsKey(rowKey)
                        || otherUndo.previousIndexed.containsKey(rowKey)) {
                    throw getHashRetryException("a published transaction commit is still pending for row "
                            + rowKey + "; retry the commit");
                }
            }
        }
    }

    private static boolean sameValue(Value a, Value b) {
        return a == null ? b == null : a.equals(b);
    }

    private void updateAppliedRowLocked(NonUniqueCommitUndo undo, Long rowKey) {
        undo.appliedIndexed.put(rowKey, indexedRowKeys.get(rowKey));
        undo.appliedRowVersions.put(rowKey,
                Long.valueOf(currentRowBaseVersionLocked(rowKey.longValue())));
        undo.appliedTombstones.put(rowKey,
                Boolean.valueOf(snapshotBuildTombstone(rowKey.longValue())));
    }

    @Override
    protected void publishCommitStateLocked(HashTxState state) {
        NonUniqueCommitPlan plan = (NonUniqueCommitPlan) state.commitPlan;
        if (plan == null) {
            validateCommitPublishLocked(state);
            plan = (NonUniqueCommitPlan) state.commitPlan;
        }
        checkPendingCommitUndoOverlapLocked(state, plan);
        HashMap<Value, PendingBucket> pending = plan.pending;
        if (pending.isEmpty()) {
            setCommitUndoLocked(state, null);
            return;
        }
        HashSet<Long> affectedRows = new HashSet<>();
        for (Map.Entry<Value, PendingBucket> entry : pending.entrySet()) {
            PendingBucket change = entry.getValue();
            affectedRows.addAll(change.removed);
            affectedRows.addAll(change.added);
        }
        NonUniqueCommitUndo undo = new NonUniqueCommitUndo();
        for (Long rowKey : affectedRows) {
            Value current = indexedRowKeys.get(rowKey);
            boolean tombstone = snapshotBuildTombstone(rowKey.longValue());
            undo.previousIndexed.put(rowKey, current);
            undo.appliedIndexed.put(rowKey, current);
            undo.previousTombstones.put(rowKey, Boolean.valueOf(tombstone));
            undo.appliedTombstones.put(rowKey, Boolean.valueOf(tombstone));
            undo.appliedRowVersions.put(rowKey,
                    Long.valueOf(currentRowBaseVersionLocked(rowKey.longValue())));
        }
        setCommitUndoLocked(state, undo);
        // Apply every removal first so a row moving between keys cannot be
        // removed by a later bucket iteration after it was added to the new key.
        for (Map.Entry<Value, PendingBucket> entry : pending.entrySet()) {
            Value key = entry.getKey();
            PendingBucket change = entry.getValue();
            if (change.removed.isEmpty()) {
                continue;
            }
            for (Long rowKey : change.removed) {
                baseRemoveLocked(key, rowKey.longValue());
                updateAppliedRowLocked(undo, rowKey);
            }
        }
        for (Map.Entry<Value, PendingBucket> entry : pending.entrySet()) {
            Value key = entry.getKey();
            PendingBucket change = entry.getValue();
            if (change.added.isEmpty()) {
                continue;
            }
            for (Long rowKey : change.added) {
                baseAddLocked(key, rowKey.longValue());
                updateAppliedRowLocked(undo, rowKey);
            }
        }
    }

    @Override
    protected void restoreCommitUndoLocked(HashTxState state, Object undoObj) {
        if (!(undoObj instanceof NonUniqueCommitUndo)) {
            return;
        }
        NonUniqueCommitUndo undo = (NonUniqueCommitUndo) undoObj;
        // Row-conditional compensation: only revert rows whose mapping/version
        // still equals what this transaction applied. Other rows committed to
        // the same bucket (or the same row changed later) are preserved.
        for (Map.Entry<Long, Value> entry : undo.appliedIndexed.entrySet()) {
            Long rowKey = entry.getKey();
            Long appliedVersion = undo.appliedRowVersions.get(rowKey);
            if (appliedVersion == null || currentRowBaseVersionLocked(rowKey.longValue())
                    != appliedVersion.longValue()) {
                continue;
            }
            Value appliedKey = entry.getValue();
            Value currentKey = indexedRowKeys.get(rowKey);
            if (!sameValue(currentKey, appliedKey)) {
                continue;
            }
            Value oldKey = undo.previousIndexed.get(rowKey);
            if (appliedKey != null) {
                removeRowKeyFromBucketLocked(appliedKey, rowKey);
                indexedRowKeys.remove(rowKey, appliedKey);
            }
            if (oldKey != null) {
                addRowKeyToBucketOnlyLocked(oldKey, rowKey);
                indexedRowKeys.put(rowKey, oldKey);
                lastRekeyDroppedRowKeys.remove(rowKey);
            }
            Boolean appliedTombstone = undo.appliedTombstones.get(rowKey);
            if (isBuilding() && appliedTombstone != null && snapshotBuildTombstone(
                    rowKey.longValue()) == appliedTombstone.booleanValue()) {
                Boolean oldTombstone = undo.previousTombstones.get(rowKey);
                restoreBuildTombstone(rowKey.longValue(),
                        oldTombstone != null && oldTombstone.booleanValue());
            }
            // Bump the version so a repeated compensation is a no-op and any
            // older pending undo cannot treat the restored row as unchanged.
            nextRowBaseVersionLocked(rowKey.longValue());
        }
    }

    @Override
    protected void clearOverlayStateLocked(HashTxState state) {
        overlay(state).clear();
    }

    @Override
    protected void releaseUnusedReservationsLocked(HashTxState state) {
        // non-unique indexes do not reserve keys
    }

    @Override
    protected void releaseAllReservationsLocked(HashTxState state) {
        // non-unique indexes do not reserve keys
    }

    @Override
    protected void clearAllReservationsLocked() {
        // non-unique indexes do not reserve keys
    }

    @Override
    protected Object prepareRekey0(Column sourceColumn, Column targetColumn,
            Map<Long, Value> visibleKeys, boolean mergeMissingVisibleRows,
            long ownerTransactionId, boolean rollback, int sourceLayoutVersion) {
        // See UniqueHashIndex.prepareRekey0: never reinterpret or clear base
        // maps/version history while a published commitUndo is still pending.
        checkRekeyAllowedLocked();
        HashSet<Long> ownerTouchedRows = collectOwnerTouchedRows(ownerTransactionId);
        HashSet<Long> otherTouchedRows = collectOtherActiveTouchedRows(ownerTransactionId);
        validateRekeyBaseLocked(sourceColumn, targetColumn, visibleKeys, ownerTouchedRows,
                otherTouchedRows, rollback);
        HashMap<Value, ArrayList<Long>> sourceRows = snapshotRekeyBaseRowsLocked();
        HashMap<Long, Value> sourceIndexed = new HashMap<>(indexedRowKeys);
        HashMap<Long, Value> baseCurrentKeysByRow = new HashMap<>();
        HashMap<Long, Value> baseRollbackKeys = new HashMap<>();
        HashMap<Value, RowKeyBucket> newRows = new HashMap<>();
        HashMap<Long, Value> newIndexed = new HashMap<>();
        for (Map.Entry<Value, RowKeyBucket> entry : rows.entrySet()) {
            Value baseKey = entry.getKey();
            Value convertedKey = convertKeyStrict(targetColumn, baseKey);
            RowKeyBucket sourceBucket = entry.getValue();
            ArrayList<Long> rowKeys = sourceBucket.snapshotRowKeys();
            for (int i = 0; i < rowKeys.size(); i++) {
                Long rowKey = rowKeys.get(i);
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
                        newKey = convertedKey;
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
                        newKey = convertedKey;
                    }
                }
                baseRollbackKeys.put(rowKey, newKey);
                RowKeyBucket targetBucket = newRows.get(newKey);
                if (targetBucket == null) {
                    targetBucket = new RowKeyBucket();
                    newRows.put(newKey, targetBucket);
                }
                targetBucket.addIfAbsent(rowKey.longValue());
                newIndexed.put(rowKey, newKey);
            }
        }
        if (mergeMissingVisibleRows && visibleKeys != null && !visibleKeys.isEmpty()) {
            for (Map.Entry<Long, Value> entry : visibleKeys.entrySet()) {
                Long rowKey = entry.getKey();
                if (newIndexed.containsKey(rowKey)) {
                    continue;
                }
                DroppedKeyInfo droppedInfo = lastRekeyDroppedBaseKeys.get(rowKey);
                if (rollback && droppedInfo != null && droppedInfo.baseKey != null) {
                    continue;
                }
                if (!lastRekeyDroppedRowKeys.contains(rowKey)) {
                    // Never resurrect a row that was not dropped by the
                    // forward rekey (uncommitted/rolled-back insert or a
                    // committed delete racing this scan). While an online
                    // build is still running, rows not yet visited by the
                    // builder are legitimate merge rows unless tombstoned.
                    if (!isBuilding() || isBuildTombstoned(rowKey.longValue())) {
                        continue;
                    }
                }
                Value targetKey = entry.getValue();
                if (targetKey == null) {
                    targetKey = ValueNull.INSTANCE;
                }
                RowKeyBucket targetBucket = newRows.get(targetKey);
                if (targetBucket == null) {
                    targetBucket = new RowKeyBucket();
                    newRows.put(targetKey, targetBucket);
                }
                targetBucket.addIfAbsent(rowKey.longValue());
                newIndexed.put(rowKey, targetKey);
            }
        }
        if (rollback && !lastRekeyDroppedRowKeys.isEmpty()) {
            for (Long droppedRowKey : lastRekeyDroppedRowKeys) {
                if (droppedRowKey == null || newIndexed.containsKey(droppedRowKey)) {
                    continue;
                }
                DroppedKeyInfo info = lastRekeyDroppedBaseKeys.get(droppedRowKey);
                Value oldKey = null;
                if (info != null && info.baseKey != null) {
                    if (info.sourceColumnIdentity != targetColumn.getIdentity()
                            || info.sourceLayoutVersion != sourceLayoutVersion) {
                        continue;
                    }
                    oldKey = info.baseKey;
                } else {
                    oldKey = findStoredRollbackKeyForRow(droppedRowKey.longValue(), targetColumn);
                }
                if (oldKey != null && oldKey.getType() != targetColumn.getType()) {
                    continue;
                }
                if (oldKey != null) {
                    oldKey = normalizeHashKey(targetColumn, oldKey);
                }
                if (oldKey == null) {
                    continue;
                }
                RowKeyBucket targetBucket = newRows.get(oldKey);
                if (targetBucket == null) {
                    targetBucket = new RowKeyBucket();
                    newRows.put(oldKey, targetBucket);
                }
                targetBucket.addIfAbsent(droppedRowKey.longValue());
                newIndexed.put(droppedRowKey, oldKey);
            }
        }
        ArrayList<StateRekey> newStates = new ArrayList<>();
        for (Map.Entry<Transaction, HashTxState> entry : txStates.entrySet()) {
            HashTxState state = entry.getValue();
            if (state.completed) {
                continue;
            }
            ArrayList<HashMutation> newOps = new ArrayList<>(state.ops.size());
            HashMap<Value, PendingBucket> newOverlay = new HashMap<>();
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
                newOps.add(mutation);
                PendingBucket bucket = newOverlay.get(mutation.key);
                if (bucket == null) {
                    bucket = new PendingBucket();
                    newOverlay.put(mutation.key, bucket);
                }
                applyPendingMutation(bucket, mutation);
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
            DroppedKeyInfo previousInfo = lastRekeyDroppedBaseKeys.get(droppedRowKey);
            boolean ownerStillNeedsRestore = previousInfo != null
                    && !droppedOwnerCommitted(previousInfo.owner);
            if (activeTouchedRows.contains(droppedRowKey) || (rollback && ownerStillNeedsRestore)) {
                droppedRowKeys.add(droppedRowKey);
                if (previousInfo != null)
                    droppedInfos.put(droppedRowKey, previousInfo);
            }
        }
        for (ArrayList<Long> rowKeys : sourceRows.values()) {
            for (Long rowKey : rowKeys) {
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
                        Transaction owner = previousInfo != null && rollback ? previousInfo.owner
                                : (activeTouchedRows.contains(rowKey) ? droppedOwner : null);
                        droppedInfos.put(rowKey,
                                new DroppedKeyInfo(oldBaseKey, sourceIdentity, infoLayoutVersion,
                                        owner));
                    }
                }
            }
        }
        droppedRowKeys.removeAll(newIndexed.keySet());
        droppedInfos.keySet().retainAll(droppedRowKeys);
        return new NonUniqueRekeyPlan(newRows, newIndexed, newStates, sourceRows, sourceIndexed,
                droppedRowKeys, droppedInfos);
    }

    private HashMap<Value, ArrayList<Long>> snapshotRekeyBaseRowsLocked() {
        HashMap<Value, ArrayList<Long>> snapshot = new HashMap<>();
        for (Map.Entry<Value, RowKeyBucket> entry : rows.entrySet()) {
            RowKeyBucket bucket = entry.getValue();
            ArrayList<Long> rowKeys = bucket == null ? new ArrayList<>()
                    : bucket.snapshotRowKeys();
            Collections.sort(rowKeys);
            snapshot.put(entry.getKey(), rowKeys);
        }
        return snapshot;
    }

    private static boolean isOwnerTouched(HashSet<Long> ownerTouchedRows, Long rowKey) {
        return ownerTouchedRows != null && ownerTouchedRows.contains(rowKey);
    }

    private void validateRekeyBaseLocked(Column sourceColumn, Column targetColumn,
            Map<Long, Value> visibleKeys, HashSet<Long> ownerTouchedRows,
            HashSet<Long> otherTouchedRows, boolean rollback) {
        HashMap<Long, Value> rowKeyToBaseKey = new HashMap<>();
        for (Map.Entry<Value, RowKeyBucket> entry : rows.entrySet()) {
            Value baseKey = entry.getKey();
            RowKeyBucket bucket = entry.getValue();
            if (bucket == null) {
                throw getHashRetryException("base hash bucket is null during CHANGE TYPE");
            }
            ArrayList<Long> rowKeys = bucket.snapshotRowKeys();
            for (int i = 0; i < rowKeys.size(); i++) {
                Long rowKey = rowKeys.get(i);
                Value previous = rowKeyToBaseKey.put(rowKey, baseKey);
                if (previous != null && !previous.equals(baseKey)) {
                    throw getHashRetryException("row " + rowKey
                            + " is mapped to multiple base hash keys during CHANGE TYPE; retry");
                }
                Value indexedKey = indexedRowKeys.get(rowKey);
                if (indexedKey == null || !indexedKey.equals(baseKey)) {
                    throw getHashRetryException("base/reverse hash mapping mismatch for row "
                            + rowKey + " during CHANGE TYPE; retry");
                }
            }
        }
        for (Map.Entry<Long, Value> entry : indexedRowKeys.entrySet()) {
            Long rowKey = entry.getKey();
            Value baseKey = rowKeyToBaseKey.get(rowKey);
            if (baseKey == null || !baseKey.equals(entry.getValue())) {
                throw getHashRetryException("reverse hash mapping without base entry for row "
                        + rowKey + " during CHANGE TYPE; retry");
            }
        }
        if (visibleKeys == null) {
            return;
        }
        for (Map.Entry<Long, Value> entry : rowKeyToBaseKey.entrySet()) {
            Long rowKey = entry.getKey();
            Value baseKey = entry.getValue();
            if (rollback && isOwnerTouched(ownerTouchedRows, rowKey)) {
                Value stored = findStoredBaseRollbackKeyForRow(rowKey.longValue(), baseKey,
                        targetColumn);
                if (stored != null) {
                    continue;
                }
            }
            if (!rollback && (isOwnerTouched(ownerTouchedRows, rowKey)
                    || otherTouchedRows.contains(rowKey))) {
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
                            + " mapping changed during CHANGE TYPE rollback; retry");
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
                            + " value changed during CHANGE TYPE scan; retry");
                }
            }
        }
    }

    private HashSet<Long> collectOwnerTouchedRows(long ownerTransactionId) {
        HashSet<Long> touched = new HashSet<>();
        if (ownerTransactionId < 0) {
            return touched;
        }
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
                continue;
            }
            for (int i = 0, size = state.ops.size(); i < size; i++) {
                touched.add(Long.valueOf(state.ops.get(i).rowKey));
            }
        }
        return touched;
    }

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
        NonUniqueRekeyPlan plan = (NonUniqueRekeyPlan) planObj;
        if (!snapshotRekeyBaseRowsLocked().equals(plan.sourceRows)
                || !indexedRowKeys.equals(plan.sourceIndexed)) {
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
        for (int i = 0; i < plan.states.size(); i++) {
            StateRekey sr = plan.states.get(i);
            sr.state.ops.clear();
            sr.state.ops.addAll(sr.ops);
            sr.state.commitPlan = null;
            HashMap<Value, PendingBucket> map = overlay(sr.state);
            map.clear();
            map.putAll(sr.overlay);
        }
    }

    @Override
    protected Object captureRekeyUndo0() {
        HashMap<Value, ArrayList<Long>> oldRows = new HashMap<>();
        for (Map.Entry<Value, RowKeyBucket> entry : rows.entrySet()) {
            oldRows.put(entry.getKey(), entry.getValue() == null ? null
                    : new ArrayList<>(entry.getValue().snapshotRowKeys()));
        }
        HashMap<Long, Value> oldIndexed = new HashMap<>(indexedRowKeys);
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
        return new NonUniqueRekeyUndo(oldRows, oldIndexed, oldStates, oldDropped,
                oldDroppedInfos);
    }

    @Override
    protected void restoreRekeyUndo0(Object undoObj) {
        if (!(undoObj instanceof NonUniqueRekeyUndo)) {
            return;
        }
        NonUniqueRekeyUndo undo = (NonUniqueRekeyUndo) undoObj;
        advanceRekeyEpochLocked();
        lastRekeyDroppedRowKeys = new HashSet<>(undo.droppedRowKeys);
        lastRekeyDroppedBaseKeys = new HashMap<>(undo.droppedInfos);
        rows.clear();
        for (Map.Entry<Value, ArrayList<Long>> entry : undo.rows.entrySet()) {
            ArrayList<Long> rowKeys = entry.getValue();
            if (rowKeys == null) {
                continue;
            }
            RowKeyBucket bucket = new RowKeyBucket();
            for (int i = 0; i < rowKeys.size(); i++) {
                Long rowKey = rowKeys.get(i);
                if (rowKey != null) {
                    bucket.addIfAbsent(rowKey.longValue());
                }
            }
            rows.put(entry.getKey(), bucket);
        }
        indexedRowKeys.clear();
        indexedRowKeys.putAll(undo.indexed);
        clearBaseVersionsAfterRekeyLocked();
        for (int i = 0; i < undo.states.size(); i++) {
            StateRekeyUndo su = undo.states.get(i);
            su.state.ops.clear();
            su.state.ops.addAll(su.ops);
            su.state.commitPlan = null;
            HashMap<Value, PendingBucket> map = overlay(su.state);
            map.clear();
            map.putAll(su.overlay);
        }
    }

    /**
     * Whether this non-unique hash index currently maps the given key to the
     * row. Uses the index's own map directly (no reflection) so ownership
     * checks in Table.updateSecondaryIndexKeys stay reliable.
     */
    public boolean contains(long rowKey, Value[] columns) {
        Value key = getIndexKey(columns);
        return key != null && containsKey(key, rowKey);
    }

    public boolean containsKey(Value indexKey, long rowKey) {
        if (indexKey == null) {
            indexKey = ValueNull.INSTANCE;
        }
        txStatesLock.lock();
        try {
            RowKeyBucket bucket = rows.get(indexKey);
            return bucket != null && bucket.containsRowKey(rowKey);
        } finally {
            txStatesLock.unlock();
        }
    }

    /**
     * Shared ownership probe for all hash indexes (unique returns a Long row
     * key, non-unique returns a queue of Long row keys). Kept here so callers
     * do not have to reflect into HashIndex internals.
     */
    public static boolean hashIndexKeyOwnedByRow(Index index, long rowKey, Value[] columns) {
        return hashIndexKeyOwnedByRow(index, null, rowKey, columns);
    }

    public static boolean hashIndexKeyOwnedByRow(Index index, ServerSession session, long rowKey,
            Value[] columns) {
        if (!(index instanceof HashIndex) || columns == null) {
            return false;
        }
        int[] ids = index.getColumnIds();
        if (ids == null || ids.length == 0) {
            return false;
        }
        int columnId = ids[0];
        if (columnId < 0 || columnId >= columns.length) {
            return false;
        }
        Value key = ((HashIndex<?>) index).getIndexKeyFromColumns(columns);
        if (key == null) {
            return false;
        }
        return ((HashIndex<?>) index).ownsRowKey(session, key, rowKey);
    }

    @Override
    public Cursor find(ServerSession session, SearchRow first, SearchRow last) {
        if (closed) {
            return new NonUniqueHashCursor(session, table, null, Collections.emptyIterator());
        }
        IndexOperator indexOperator = getIndexOperator();
        if (indexOperator != null && indexOperator.hasPendingIndexOperation()) {
            indexOperator.run(session);
        }
        checkSearchKey(first, last);
        Value key = getIndexKey(first);
        if (key == null) {
            return new NonUniqueHashCursor(session, table, null, Collections.emptyIterator());
        }
        ArrayList<Long> baseKeys = null;
        HashSet<Long> removed = null;
        boolean buildingSnapshot = false;
        Long buildingLast = null;
        txStatesLock.lock();
        try {
            HashTxState state = getStateLocked(session);
            RowKeyBucket rowKeys = rows.get(key);
            ArrayList<Long> snapshot = rowKeys == null ? null : rowKeys.snapshotRowKeys();
            if (state != null) {
                PendingBucket pending = overlay(state).get(key);
                if (pending != null) {
                    removed = new HashSet<>(pending.removed);
                    ArrayList<Long> added = new ArrayList<>(pending.added);
                    LinkedHashSet<Long> result = new LinkedHashSet<>();
                    if (snapshot != null) {
                        for (int i = 0; i < snapshot.size(); i++) {
                            Long rowKey = snapshot.get(i);
                            if (rowKey != null && (removed == null || !removed.contains(rowKey))) {
                                result.add(rowKey);
                            }
                        }
                    }
                    for (int i = 0; i < added.size(); i++) {
                        Long rowKey = added.get(i);
                        if (rowKey != null && (removed == null || !removed.contains(rowKey))) {
                            result.add(rowKey);
                        }
                    }
                    baseKeys = new ArrayList<>(result);
                }
            }
            if (baseKeys == null) {
                baseKeys = snapshot;
            }
            // Capture the base snapshot and the builder pagination marker
            // atomically; otherwise a builder that adds row R and advances
            // lastIndexedRowKey between the two reads makes R invisible.
            buildingSnapshot = isBuildingLocked();
            buildingLast = getLastIndexedRowKeyLocked();
        } finally {
            txStatesLock.unlock();
        }
        Iterator<Long> indexed = baseKeys == null ? Collections.<Long> emptyIterator()
                : baseKeys.iterator();
        if (buildingSnapshot) {
            return new NonUniqueBuildingCursor(session, table, key, indexed, removed,
                    buildingLast);
        }
        if (baseKeys == null || baseKeys.isEmpty()) {
            return new NonUniqueHashCursor(session, table, key, Collections.emptyIterator());
        }
        return new NonUniqueHashCursor(session, table, key, indexed);
    }

    private class NonUniqueBuildingCursor extends HashCursor {

        private final ServerSession session;
        private final Table table;
        private final Value queryKey;
        private final Iterator<Long> indexedIterator;
        private final HashSet<Long> removed;
        private final HashSet<Long> seen = new HashSet<>();
        private Cursor tailCursor;

        NonUniqueBuildingCursor(ServerSession session, Table table, Value queryKey,
                Iterator<Long> indexedIterator, HashSet<Long> removed, Long buildingLast) {
            this.session = session;
            this.table = table;
            this.queryKey = queryKey;
            this.indexedIterator = indexedIterator;
            this.removed = removed;
            this.tailCursor = findBuildingTail(session, buildingLast);
        }

        @Override
        public boolean next() {
            while (indexedIterator.hasNext()) {
                Long rowKey = indexedIterator.next();
                if (rowKey == null || (removed != null && removed.contains(rowKey))
                        || !seen.add(rowKey)) {
                    continue;
                }
                Row r = table.getRow(session, rowKey.longValue());
                if (r != null && indexKeyMatchesRowForRead(session, queryKey, r)) {
                    row = r;
                    return true;
                }
            }
            while (tailCursor != null) {
                Table.LayoutLease lease = null;
                try {
                    lease = table.acquireLayoutLease(session, false);
                    int layoutVersion = table.getVersion();
                    while (tailCursor != null) {
                        if (!tailCursor.next()) {
                            tailCursor = null;
                            break;
                        }
                        Row r = tailCursor.get();
                        if (r == null || r.getColumns() == null) {
                            continue;
                        }
                        long rk = r.getKey();
                        Long rowKey = Long.valueOf(rk);
                        if ((removed != null && removed.contains(rowKey))
                                || !seen.add(rowKey)) {
                            continue;
                        }
                        // Replay the logical layout for the pinned version
                        // instead of extracting the key from a physical row
                        // that may still carry an older layout.
                        BuildRowResult buildRow = getCommittedRowForBuild(session, rk,
                                layoutVersion);
                        if (buildRow.deferred) {
                            addBuildDeferredRowKey(rk);
                            continue;
                        }
                        Row logical = buildRow.row;
                        if (logical == null || logical.getColumns() == null) {
                            continue;
                        }
                        Value rowKeyValue = getIndexKey(logical);
                        if (rowKeyValue != null && queryKey.equals(rowKeyValue)) {
                            row = logical;
                            return true;
                        }
                    }
                } finally {
                    if (lease != null) {
                        table.releaseLayoutLease(lease);
                    }
                }
            }
            row = null;
            return false;
        }
    }

    private class NonUniqueHashCursor extends HashCursor {

        private final ServerSession session;
        private final Table table;
        private final Value queryKey;
        private final Iterator<Long> rowKeyIterator;

        public NonUniqueHashCursor(ServerSession session, Table table, Value queryKey,
                Iterator<Long> rowKeyIterator) {
            this.session = session;
            this.table = table;
            this.queryKey = queryKey;
            this.rowKeyIterator = rowKeyIterator;
        }

        @Override
        public boolean next() {
            while (true) {
                if (rowKeyIterator.hasNext()) {
                    long rowKey = rowKeyIterator.next();
                    row = table.getRow(session, rowKey);
                    if (row != null && (queryKey == null
                            || indexKeyMatchesRowForRead(session, queryKey, row)))
                        return true;
                } else {
                    row = null;
                    return false;
                }
            }
        }
    }
}

// Same-package helper so we can read HashIndex.rows without reflection while
// keeping the ownership API on an owned class.
final class HashIndexAccess {

    private HashIndexAccess() {
    }

    static boolean ownsRowKey(HashIndex<?> index, Value key, long rowKey) {
        Object entry = index.rows.get(key);
        if (entry == null) {
            return false;
        }
        if (entry instanceof Long) {
            return ((Long) entry).longValue() == rowKey;
        }
        if (entry instanceof NonUniqueHashIndex.RowKeyBucket) {
            return ((NonUniqueHashIndex.RowKeyBucket) entry).containsRowKey(rowKey);
        }
        if (entry instanceof Iterable) {
            for (Object item : (Iterable<?>) entry) {
                if (item instanceof Long && ((Long) item).longValue() == rowKey) {
                    return true;
                }
            }
        }
        return false;
    }
}
