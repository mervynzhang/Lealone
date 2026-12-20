/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.db.index.standard;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

import com.lealone.common.exceptions.DbException;
import com.lealone.common.logging.Logger;
import com.lealone.common.logging.LoggerFactory;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.index.Cursor;
import com.lealone.db.index.Index;
import com.lealone.db.index.IndexColumn;
import com.lealone.db.index.IndexOperator;
import com.lealone.db.index.IndexType;
import com.lealone.db.lock.Lock;
import com.lealone.db.lock.Lockable;
import com.lealone.db.result.SortOrder;
import com.lealone.db.row.Row;
import com.lealone.db.row.SearchRow;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.StandardTable;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueEnum;
import com.lealone.db.value.ValueLong;
import com.lealone.db.value.ValueNull;
import com.lealone.storage.Storage;
import com.lealone.storage.StorageMap;
import com.lealone.storage.StorageSetting;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionMap;
import com.lealone.transaction.TransactionMapCursor;

/**
 * @author H2 Group
 * @author zhh
 */
public class StandardSecondaryIndex extends StandardDataIndex<IndexKey, IndexKey> {

    private static final Logger logger = LoggerFactory.getLogger(StandardSecondaryIndex.class);

    private Long lastIndexedRowKey;
    private volatile boolean building;
    private final Object buildLock = new Object();

    public StandardSecondaryIndex(ServerSession session, StandardTable table, int id, String indexName,
            IndexType indexType, IndexColumn[] indexColumns) {
        super(table, id, indexName, indexType, indexColumns);
        if (!database.isStarting()) {
            checkIndexColumnTypes(indexColumns);
        }
        dataMap = openMap(session, mapName);
    }

    private TransactionMap<IndexKey, IndexKey> openMap(ServerSession session, String mapName) {
        int[] sortTypes = new int[indexColumns.length];
        for (int i = 0; i < indexColumns.length; i++) {
            sortTypes[i] = indexColumns[i].sortType;
        }
        IndexKeyType keyType = IndexKeyType.create(database.getCompareMode(), sortTypes, this);
        Storage storage = database.getStorage(table.getStorageEngine());
        Map<String, String> parameters = table.getParameters();
        if (!table.isPersistIndexes()) {
            parameters = new HashMap<>(parameters);
            parameters.put(StorageSetting.IN_MEMORY.name(), "1");
        }
        TransactionMap<IndexKey, IndexKey> map = session.getTransaction().openMap(mapName, keyType,
                keyType, storage, parameters);
        if (!keyType.equals(map.getKeyType())) {
            throw DbException.getInternalError("Incompatible key type");
        }
        return map;
    }

    @Override
    public void setLastIndexedRowKey(Long rowKey) {
        lastIndexedRowKey = rowKey;
    }

    @Override
    public Long getLastIndexedRowKey() {
        return lastIndexedRowKey;
    }

    @Override
    public void setBuilding(boolean building) {
        this.building = building;
    }

    @Override
    public boolean isBuilding() {
        return building;
    }

    @SuppressWarnings("unchecked")
    public StorageMap<IndexKey, IndexKey> getStorageMap() {
        return (StorageMap<IndexKey, IndexKey>) dataMap.getRawMap();
    }

    public int checkAddTombstoneWait(ServerSession session, Row row) {
        IndexKey key = convertToKey(row);
        TransactionMap<IndexKey, IndexKey> map = getTransactionMap(session);
        Lockable old = map.getLockableValue(key);
        if (old != null && old.getLockedValue() == null) {
            Lock lock = old.getLock();
            Transaction t = lock == null ? null : lock.getTransaction();
            if (t != null && t != session.getTransaction() && !(t.getCommitTimestamp() > 0)
                    && !t.isClosed()) {
                return map.addWaitingTransaction(old);
            }
        }
        return Transaction.OPERATION_COMPLETE;
    }

    @Override
    public void add(ServerSession session, Row row, AsyncResultHandler<Integer> handler) {
        final IndexKey key = convertToKey(row);
        if (session.isFastPath()) {
            StorageMap<IndexKey, IndexKey> storageMap = getStorageMap();
            try {
                if (getIndexType().isUnique()) {
                    // 唯一索引(NULS NOT DISTINCT也包含在内)不能直接put覆盖，必须检查重复
                    IndexKey old = storageMap.putIfAbsent(key, key);
                    if (old != null) {
                        if (old.getKey() == row.getKey()) {
                            // 并发 DML 已经为同一行写入索引项，构建重扫应视为幂等。
                            // A tombstone means the row's key was deleted/changed
                            // by a committed or in-flight transaction; never
                            // resurrect it from a stale cursor snapshot.
                        } else {
                            onException(handler, getDuplicateKeyException(key.toString()));
                            return;
                        }
                    }
                } else {
                    // Keep an existing entry (including a tombstone owned by
                    // an active transaction); never overwrite a locked entry
                    // from a stale cursor snapshot.
                    storageMap.putIfAbsent(key, key);
                }
                onComplete(handler);
            } catch (Throwable t) {
                onException(handler, t);
            }
            return;
        }
        final TransactionMap<IndexKey, IndexKey> map = getTransactionMap(session);
        if (getIndexType().isUnique() && isBuilding()
                && hasUniqueConflictInTable(session, key, row.getKey())) {
            onException(handler, getDuplicateKeyException(key.toString()));
            return;
        }
        map.addIfAbsent(key, key, ar -> {
            if (ar.isSucceeded()) {
                Integer result = ar.getResult();
                int code = result != null ? result.intValue() : Transaction.OPERATION_COMPLETE;
                if (code == Transaction.OPERATION_DATA_DUPLICATE) {
                    // 违反了唯一性，
                    // 或者byte/short/int/long类型的primary key + 约束字段构成的索引
                    // 因为StandardPrimaryIndex和StandardSecondaryIndex的add是异步并行执行的，
                    // 有可能先跑StandardSecondaryIndex先，所以可能得到相同的索引key，
                    // 这时StandardPrimaryIndex和StandardSecondaryIndex都会检测到重复key的异常。
                    DbException e = getDuplicateKeyException(key.toString());
                    onException(handler, e);
                    return;
                }
                if (code == Transaction.OPERATION_NEED_WAIT
                        || code == Transaction.OPERATION_NEED_RETRY) {
                    onComplete(handler, code);
                    return;
                }
            }
            handler.handle(ar);
        });
    }

    private boolean hasUniqueConflictInTable(ServerSession session, IndexKey key, long selfRowKey) {
        Value[] keyColumns = key.getColumns();
        if (keyColumns == null) {
            return false;
        }
        boolean nullsNotDistinct = getIndexType().isNullsNotDistinct();
        if (!nullsNotDistinct) {
            for (int i = 0; i < keyColumns.length; i++) {
                Value v = keyColumns[i];
                if (v == null || v == ValueNull.INSTANCE) {
                    // NULLS DISTINCT: a key containing SQL NULL never conflicts.
                    return false;
                }
            }
        }
        com.lealone.db.value.CompareMode compareMode = table.getDatabase() == null ? null
                : table.getDatabase().getCompareMode();
        Cursor cursor = table.getScanIndex(session).find(session, null, null);
        while (cursor.next()) {
            Row row = cursor.get();
            if (row == null || row.getColumns() == null || row.getKey() == selfRowKey) {
                continue;
            }
            IndexKey otherKey = convertToKey(row);
            Value[] otherColumns = otherKey == null ? null : otherKey.getColumns();
            if (otherColumns == null || otherColumns.length != keyColumns.length) {
                continue;
            }
            boolean same = true;
            boolean rowHasNull = false;
            for (int i = 0; i < keyColumns.length; i++) {
                Value a = keyColumns[i];
                Value b = otherColumns[i];
                boolean aNull = a == null || a == ValueNull.INSTANCE;
                boolean bNull = b == null || b == ValueNull.INSTANCE;
                if (aNull || bNull) {
                    if (!nullsNotDistinct) {
                        // Default unique indexes treat this row's NULL as
                        // distinct from our non-NULL key; keep scanning.
                        rowHasNull = true;
                        break;
                    }
                    if (aNull != bNull) {
                        same = false;
                        break;
                    }
                } else if (compareMode != null ? a.compareTypeSafe(b, compareMode) != 0
                        : a.compareTo(b) != 0) {
                    same = false;
                    break;
                }
            }
            if (!rowHasNull && same) {
                return true;
            }
        }
        return false;
    }

    private boolean needUpdate(Row oldRow, Row newRow, Value[] oldColumns, int[] updateColumns) {
        boolean needUpdate = false;
        // row key不同了都要更新索引
        if (oldRow.getKey() != newRow.getKey()) {
            needUpdate = true;
        } else {
            Value[] newColumns = newRow.getColumns();
            // 只有索引字段被更新时且新值和旧值不同时才更新索引
            for (Column c : columns) {
                int cid = c.getColumnId();
                if (StandardPrimaryIndex.containsColumn(updateColumns, cid)) {
                    if (oldColumns[cid].compareTo(newColumns[cid]) != 0) {
                        needUpdate = true;
                        break;
                    }
                }
            }
        }
        return needUpdate;
    }

    private int preflightRemoveKey(ServerSession session, Row row, Value[] oldColumns,
            boolean isLockedBySelf, boolean checkLock) {
        if (row == null && (oldColumns == null || oldColumns.length == 0))
            return Transaction.OPERATION_COMPLETE;
        Value[] cols = oldColumns != null ? oldColumns
                : (row != null ? row.getColumns() : null);
        if (cols == null)
            return Transaction.OPERATION_COMPLETE;
        IndexKey key = convertToKey(row, cols);
        TransactionMap<IndexKey, IndexKey> map = getTransactionMap(session);
        Lockable lockable = map.getLockableValue(key);
        if (lockable != null && checkLock && !isLockedBySelf && map.isLocked(lockable))
            return map.addWaitingTransaction(lockable);
        return Transaction.OPERATION_COMPLETE;
    }

    @Override
    public int preflightUpdate(ServerSession session, Row oldRow, Row newRow, Value[] oldColumns,
            int[] updateColumns, boolean isLockedBySelf) {
        if (!needUpdate(oldRow, newRow, oldColumns, updateColumns))
            return Transaction.OPERATION_COMPLETE;
        int ret = preflightRemoveKey(session, oldRow, oldColumns, isLockedBySelf, true);
        if (ret != Transaction.OPERATION_COMPLETE)
            return ret;
        return checkAddTombstoneWait(session, newRow);
    }

    @Override
    public int preflightRemove(ServerSession session, Row row, Value[] oldColumns,
            boolean isLockedBySelf) {
        return preflightRemoveKey(session, row, oldColumns, isLockedBySelf, true);
    }

    @Override
    public void update(ServerSession session, Row oldRow, Row newRow, Value[] oldColumns,
            int[] updateColumns, boolean isLockedBySelf, AsyncResultHandler<Integer> handler) {
        if (needUpdate(oldRow, newRow, oldColumns, updateColumns))
            super.update(session, oldRow, newRow, oldColumns, updateColumns, isLockedBySelf, handler);
        else
            onComplete(handler);
    }

    @Override
    public void remove(ServerSession session, Row row, Value[] oldColumns, boolean isLockedBySelf,
            AsyncResultHandler<Integer> handler) {
        if (oldColumns == null && row.getColumns() == null) {
            // 既没有旧列值也没有当前列值: 算不出这条索引项, 硬算会空指针。
            // 调用方正常不会走到这里(removeRow 会先补读整行), 真走到说明有别的删除路径漏了列,
            // 打一条 warn 便于定位, 然后按"没有需要删的索引项"处理。
            logger.warn("Cannot compute index key to remove, table: {}, rowKey: {}", table.getName(),
                    row.getKey());
            onComplete(handler);
            return;
        }
        IndexKey key = convertToKey(row, oldColumns != null ? oldColumns : row.getColumns());
        if (session.isFastPath()) {
            try {
                getStorageMap().remove(key);
                onComplete(handler);
            } catch (Throwable t) {
                onException(handler, t);
            }
            return;
        }
        TransactionMap<IndexKey, IndexKey> map = getTransactionMap(session);
        Lockable lockable = map.getLockableValue(key);
        if (lockable == null) { // 旧索引项已经不存在，不能让remove失败挡住后面的add
            onComplete(handler);
            return;
        }
        if (!isLockedBySelf && map.isLocked(lockable))
            onComplete(handler, map.addWaitingTransaction(lockable));
        else
            onComplete(handler, map.tryRemove(key, lockable, isLockedBySelf));
    }

    private void runIndexOperations(ServerSession session) {
        IndexOperator indexOperator = getIndexOperator();
        if (indexOperator != null && indexOperator.hasPendingOperations(session)) {
            if (!indexOperator.drain(session)) {
                throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                        "Failed to drain pending index operations for index " + getName());
            }
        }
    }

    private boolean isIndexKeyMatchingRow(ServerSession session, IndexKey indexKey) {
        Value[] oldColumns = indexKey.getColumns();
        if (oldColumns == null || oldColumns.length == 0) {
            return false;
        }
        Row row = table.getRow(session, indexKey.getKey());
        if (row == null) {
            return false;
        }
        IndexKey currentKey = convertToKey(row);
        return sameIndexColumns(oldColumns, currentKey.getColumns());
    }

    private static boolean sameIndexColumns(Value[] a, Value[] b) {
        if (a == null || b == null || a.length != b.length) {
            return false;
        }
        for (int i = 0; i < a.length; i++) {
            Value av = a[i];
            Value bv = b[i];
            if (av == null || bv == null) {
                return false;
            }
            if (av == bv) {
                continue;
            }
            if (av.compareTo(bv) != 0) {
                return false;
            }
        }
        return true;
    }

    @Override
    public Cursor find(ServerSession session, SearchRow first, SearchRow last) {
        table.checkIndexAccessGate();
        runIndexOperations(session);
        IndexKey min = convertToKey(first);
        if (min != null) {
            min.setKey(Long.MIN_VALUE);
        }
        TransactionMap<IndexKey, IndexKey> map = getTransactionMap(session);
        if (isBuilding()) {
            TransactionMapCursor<IndexKey, IndexKey> tmCursor;
            Long lastKey = lastIndexedRowKey;
            // 这个循环确保tmCursor的快照跟lastIndexedRowKey一致，
            // 也就是tmCursor中的最rowKey就是lastIndexedRowKey
            while (true) {
                tmCursor = map.cursor(min);
                if (lastKey != lastIndexedRowKey) {
                    lastKey = lastIndexedRowKey;
                } else {
                    break;
                }
            }
            if (lastKey == null) {
                // 索引准备异步创建但尚未索引任何基表行；此时 map 里可能已有
                // 并发 DML 写入的新行，但所有旧行仍在主表中，必须回退完整主表扫描，
                // 不能只按 map 做 SsiRegularCursor（否则旧行会全部漏掉）。
                Index scan = table.getScanIndex(session);
                Cursor cursor = scan.find(session, null, null);
                return new SsiBuildingCursor(session, null, first, last, cursor);
            }
            Row f = table.getTemplateRow();
            f.setKey(lastKey.longValue() + 1);
            Index scan = table.getScanIndex(session);
            Cursor cursor = scan.find(session, f, null);
            return new SsiBuildingCursor(session, tmCursor, first, last, cursor);
        } else {
            return new SsiRegularCursor(session, map.cursor(min), last);
        }
    }

    public IndexKey convertToKey(SearchRow r) {
        if (r == null)
            return null;
        return convertToKey(r, r.getColumns());
    }

    private IndexKey convertToKey(SearchRow r, Value[] columnArray) {
        if (r == null)
            return null;
        return convertToKey(r.getKey(), columnArray, columns);
    }

    /**
     * Convert raw row values to an index key using an explicit bound column
     * list. Used by CHANGE TYPE rekeying to compute both the old-layout key
     * and the new-layout key before either map is mutated.
     */
    public IndexKey convertToKey(long rowKey, Value[] columnArray, IndexColumn[] indexColumns) {
        return convertToKey(rowKey, columnArray, indexColumns, false);
    }

    public IndexKey convertToKey(long rowKey, Value[] columnArray, Column[] boundColumns) {
        if (boundColumns == null) {
            return null;
        }
        IndexColumn[] idxCols = new IndexColumn[boundColumns.length];
        for (int i = 0; i < boundColumns.length; i++) {
            IndexColumn ic = new IndexColumn();
            ic.column = boundColumns[i];
            idxCols[i] = ic;
        }
        return convertToKey(rowKey, columnArray, idxCols, false);
    }

    private IndexKey convertToKey(long rowKey, Value[] columnArray, IndexColumn[] indexColumns,
            boolean ignoreMissing) {
        if (columnArray == null || indexColumns == null)
            return null;
        int len = indexColumns.length;
        Value[] array = new Value[len];
        for (int i = 0; i < len; i++) {
            Column c = indexColumns[i].column;
            int idx = c.getColumnId();
            if (idx < 0 || idx >= columnArray.length) {
                return null;
            }
            Value v = columnArray[idx];
            if (v != null) {
                if (c.isEnumType()) {
                    try {
                        array[i] = c.convert(v);
                    } catch (Throwable t) {
                        array[i] = ValueEnum.get(-1);
                    }
                } else {
                    array[i] = v.convertTo(c.getType());
                }
            }
        }
        return IndexKey.create(rowKey, array);
    }

    @Override
    public double getCost(ServerSession session, int[] masks, SortOrder sortOrder) {
        try {
            return 10 * getCostRangeIndex(masks, dataMap.getRawSize(), sortOrder);
        } catch (IllegalStateException e) {
            throw DbException.get(ErrorCode.OBJECT_CLOSED, e);
        }
    }

    @Override
    public SearchRow findFirstOrLast(ServerSession session, boolean first) {
        table.checkIndexAccessGate();
        runIndexOperations(session);
        if (isBuilding()) {
            SearchRow best = null;
            Cursor cursor = table.getScanIndex(session).find(session, null, null);
            while (cursor.next()) {
                Row row = cursor.get();
                if (row == null) {
                    continue;
                }
                IndexKey key = convertToKey(row);
                if (key == null) {
                    continue;
                }
                Value[] columns = key.getColumns();
                if (columns == null || columns.length == 0 || columns[0] == null
                        || columns[0] == ValueNull.INSTANCE) {
                    continue;
                }
                SearchRow searchRow = convertToSearchRow(key);
                if (searchRow == null) {
                    continue;
                }
                if (best == null || (first ? compareRows(searchRow, best) < 0
                        : compareRows(searchRow, best) > 0)) {
                    best = searchRow;
                }
            }
            return best;
        }
        TransactionMap<IndexKey, IndexKey> map = getTransactionMap(session);
        IndexKey key = first ? map.firstKey() : map.lastKey();
        while (key != null) {
            if (IndexKey.isBuildMarker(key)) {
                key = first ? map.higherKey(key) : map.lowerKey(key);
                continue;
            }
            Value[] columns = key.getColumns();
            if (columns != null && columns.length > 0 && columns[0] != null
                    && columns[0] != ValueNull.INSTANCE && isIndexKeyMatchingRow(session, key)) {
                return convertToSearchRow(key);
            }
            key = first ? map.higherKey(key) : map.lowerKey(key);
        }
        return null;
    }

    @Override
    public boolean supportsDistinctQuery() {
        return true;
    }

    @Override
    public Cursor findDistinct(ServerSession session) {
        table.checkIndexAccessGate();
        runIndexOperations(session);
        if (isBuilding()) {
            Cursor cursor = table.getScanIndex(session).find(session, null, null);
            return new SsiBuildingDistinctCursor(session, cursor);
        }
        return new SsiDistinctCursor(session);
    }

    private static final long BUILD_COMPLETION_MARKER_KEY = Long.MIN_VALUE;

    public Object getBuildLock() {
        return buildLock;
    }

    private IndexKey buildCompletionMarker() {
        Value[] markerColumns = new Value[columns.length];
        for (int i = 0; i < markerColumns.length; i++) {
            markerColumns[i] = ValueNull.INSTANCE;
        }
        IndexKey marker = IndexKey.create(BUILD_COMPLETION_MARKER_KEY, markerColumns);
        marker.setBuildMarker(true);
        return marker;
    }

    public void writeBuildCompletionMarker() {
        try {
            StorageMap<IndexKey, IndexKey> map = getStorageMap();
            IndexKey marker = buildCompletionMarker();
            map.put(marker, marker);
        } catch (Throwable t) {
            logger.warn("Failed to write index build completion marker for " + getName(), t);
        }
    }

    public boolean hasBuildCompletionMarker() {
        try {
            return getStorageMap().get(buildCompletionMarker()) != null;
        } catch (Throwable e) {
            return false;
        }
    }

    @Override
    public boolean needRebuild() {
        try {
            // The persisted build-completion marker is authoritative; rawSize
            // may be temporarily 0 while metadata indexes are still loading.
            return !hasBuildCompletionMarker();
        } catch (IllegalStateException e) {
            throw DbException.get(ErrorCode.OBJECT_CLOSED, e);
        }
    }

    /**
     * Convert array of values to a SearchRow.
     *
     * @param iKey the index key
     * @return the row
     */
    private SearchRow convertToSearchRow(IndexKey iKey) {
        Value[] array = iKey.getColumns();
        int len = array.length;
        SearchRow searchRow = table.getTemplateRow();
        searchRow.setKey(iKey.getKey());
        Column[] cols = getColumns();
        for (int i = 0; i < len; i++) {
            Column c = cols[i];
            int idx = c.getColumnId();
            Value v = array[i];
            if (c.isEnumType())
                v = c.convert(v);
            searchRow.setValue(idx, v);
        }
        int idx = table.getScanIndex(null).getMainIndexColumn();
        if (idx >= 0) {
            Column c = table.getColumn(idx);
            Value v = c.convert(ValueLong.get(iKey.getKey()));
            searchRow.setValue(idx, v);
        }
        return searchRow;
    }

    private abstract class StandardSecondaryIndexCursor extends StandardDataIndexCursor {

        protected final ServerSession session;
        private SearchRow searchRow;
        private Row row;
        private boolean rowIsFull = true;
        // row缓存的是哪个rowKey对应的主表行，-1表示还没有缓存
        private long rowKey = -1;
        // 单条语句/单个游标内"rowKey -> 首次见到时的索引列值"，必须是不可变的列值数组，
        // 不能缓存Row对象(行是原地更新的，缓存对象本身会被改掉，等于没有快照)
        private HashMap<Long, Value[]> rowSnapshots;

        public StandardSecondaryIndexCursor(ServerSession session) {
            this.session = session;
        }

        @Override
        public Row get() {
            return get(null);
        }

        @Override
        public Row get(int[] columnIndexes) {
            // 不能只判断row是否为null: SsiBuildingCursor的主表尾段直接返回主表行，
            // 而上一条索引项校验时已经缓存了另一行，直接返回会让调用方(比如按rowKey去重的QFlat)
            // 一直拿到第一条主表行，后面的行全被当成重复行丢掉
            if (searchRow != null && (row == null || rowKey != searchRow.getKey() || !rowIsFull)) {
                row = table.getRow(session, searchRow.getKey(), columnIndexes);
                rowKey = row == null ? -1 : searchRow.getKey();
                rowIsFull = columnIndexes == null;
            }
            return row;
        }

        @Override
        public SearchRow getSearchRow() {
            return searchRow;
        }

        @Override
        public boolean isSearchRowUpToDate() {
            return false;
        }

        @Override
        public boolean next() {
            searchRow = nextSearchRow();
            // 不能在这里把 row 清空: nextSearchRow 校验索引项时(见 isRowStillMatching)已经把这一行的
            // 主表记录读出来了, 清空会让随后 get() 再读一次同一个主表行, 覆盖索引查询的读放大直接翻倍。
            // 每条索引项开始校验时 getIndexKey 都会自己清 row, 主表尾段则由 nextSearchRow 直接设置缓存行，
            // get() 还会校验 rowKey，所以这里不清也不会读到上一条的行。
            return searchRow != null;
        }

        // 当前searchRow本身就是主表行时直接复用，避免再按rowKey读一次主表
        protected void setCachedRow(Row r) {
            row = r;
            rowKey = r == null ? -1 : r.getKey();
            rowIsFull = true;
        }

        protected SearchRow createSearchRow(IndexKey key) {
            if (key == null)
                return null;
            else
                return convertToSearchRow(key);
        }

        protected IndexKey getIndexKey(TransactionMapCursor<IndexKey, IndexKey> tmCursor) {
            // 每条索引项都必须用它自己对应的主表行来校验，不能复用上一条的缓存
            row = null;
            rowKey = -1;
            rowIsFull = true;
            IndexKey current = tmCursor.getKey();
            if (IndexKey.isBuildMarker(current)) {
                return null;
            }
            // 索引项可能是墓碑(正在被删)或残留的孤儿项，只有主表行当前值还等于它时才返回，
            // 否则该行会通过更新后的索引项再产出一次，同一个rowKey会返回两次
            if (current.getLockedValue() == null) {
                IndexKey old = tmCursor.getValue();
                if (old == null || !isRowStillMatching(old))
                    return null;
                return old;
            }
            return isRowStillMatching(current) ? current : null;
        }

        // 主表行当前的索引列值是否还等于这条索引项保存的值
        private boolean isRowStillMatching(IndexKey indexKey) {
            long rowKey = indexKey.getKey();
            if (rowSnapshots == null)
                rowSnapshots = new HashMap<>();
            Value[] currentColumns;
            if (rowSnapshots.containsKey(rowKey)) {
                // 同一rowKey在本次扫描里已经见过，沿用第一次见到时的列值，
                // 避免扫描期间该行被更新后，旧索引项和新索引项都通过校验而输出两次
                currentColumns = rowSnapshots.get(rowKey);
            } else {
                // 复用游标里缓存的这一行，避免和后续TableFilter取值时重复读一次主表
                if (row == null) {
                    row = table.getRow(session, rowKey);
                    this.rowKey = row == null ? -1 : rowKey;
                    rowIsFull = true;
                }
                IndexKey currentKey = row == null ? null : convertToKey(row);
                currentColumns = currentKey == null ? null : currentKey.getColumns();
                rowSnapshots.put(rowKey, currentColumns);
            }
            if (currentColumns == null) {
                return false;
            }
            return sameIndexColumns(indexKey.getColumns(), currentColumns);
        }

        protected abstract SearchRow nextSearchRow();
    }

    private class SsiRegularCursor extends StandardSecondaryIndexCursor {

        private final TransactionMapCursor<IndexKey, IndexKey> tmCursor;
        private final SearchRow last;

        public SsiRegularCursor(ServerSession session, TransactionMapCursor<IndexKey, IndexKey> tmCursor,
                SearchRow last) {
            super(session);
            this.tmCursor = tmCursor;
            this.last = last;
        }

        @Override
        protected SearchRow nextSearchRow() {
            while (tmCursor.next()) {
                IndexKey current = getIndexKey(tmCursor);
                if (current == null)
                    continue; // 不匹配的索引项要跳过，不能直接结束扫描(会漏行)
                SearchRow searchRow = createSearchRow(current);
                if (searchRow == null)
                    continue;
                if (last != null && compareRows(searchRow, last) > 0)
                    return null;
                return searchRow;
            }
            return null;
        }
    }

    private class SsiBuildingCursor extends StandardSecondaryIndexCursor {

        private TransactionMapCursor<IndexKey, IndexKey> tmCursor;
        private final SearchRow first;
        private final SearchRow last;
        private final Cursor primaryCursor;
        private final HashSet<Long> indexedRowKeys = new HashSet<>();

        public SsiBuildingCursor(ServerSession session,
                TransactionMapCursor<IndexKey, IndexKey> tmCursor, SearchRow first,
                SearchRow last, Cursor primaryCursor) {
            super(session);
            this.tmCursor = tmCursor;
            this.first = first;
            this.last = last;
            this.primaryCursor = primaryCursor;
        }

        @Override
        protected SearchRow nextSearchRow() {
            while (tmCursor != null) {
                if (!tmCursor.next()) {
                    tmCursor = null;
                    break;
                }
                IndexKey current = getIndexKey(tmCursor);
                if (current == null) {
                    continue;
                }
                SearchRow searchRow = createSearchRow(current);
                if (searchRow == null) {
                    continue;
                }
                if (last != null && compareRows(searchRow, last) > 0) {
                    // The indexed part is sorted by index columns; once an
                    // entry exceeds the upper bound, later indexed entries do
                    // too, but the not-yet-indexed primary tail is sorted by
                    // rowKey and can still contain matching rows. Fall through
                    // to the primary tail instead of ending the scan here.
                    tmCursor = null;
                    break;
                }
                indexedRowKeys.add(Long.valueOf(searchRow.getKey()));
                return searchRow;
            }
            while (primaryCursor.next()) {
                SearchRow searchRow = primaryCursor.get();
                if (indexedRowKeys.contains(Long.valueOf(searchRow.getKey()))) {
                    continue;
                }
                if (first != null && compareRows(searchRow, first) < 0) {
                    continue;
                }
                if (last != null && compareRows(searchRow, last) > 0) {
                    // 主表尾段按rowKey排序而不是按索引列排序，当前行超过上界不代表后续行也超过，
                    // 必须跳过继续往后找，不能直接结束扫描
                    continue;
                }
                // 主表尾段返回的searchRow就是完整的主表行，直接作为缓存行，get()不用再读一次主表
                setCachedRow((Row) searchRow);
                return searchRow;
            }
            setCachedRow(null);
            return null;
        }
    }

    private class SsiBuildingDistinctCursor extends StandardSecondaryIndexCursor {

        private final Cursor primaryCursor;
        private final HashSet<java.util.List<Value>> seen = new HashSet<>();

        SsiBuildingDistinctCursor(ServerSession session, Cursor primaryCursor) {
            super(session);
            this.primaryCursor = primaryCursor;
        }

        @Override
        protected SearchRow nextSearchRow() {
            while (primaryCursor.next()) {
                SearchRow searchRow = primaryCursor.get();
                IndexKey key = convertToKey(searchRow);
                if (key == null) {
                    continue;
                }
                Value[] columns = key.getColumns();
                if (columns == null || columns.length == 0) {
                    continue;
                }
                if (seen.add(java.util.Arrays.asList(columns))) {
                    setCachedRow((Row) searchRow);
                    return searchRow;
                }
            }
            setCachedRow(null);
            return null;
        }
    }

    private class SsiDistinctCursor extends StandardSecondaryIndexCursor {

        private final TransactionMap<IndexKey, IndexKey> map;
        private IndexKey oldKey;

        public SsiDistinctCursor(ServerSession session) {
            super(session);
            this.map = getTransactionMap(session);
        }

        @Override
        protected SearchRow nextSearchRow() {
            while (true) {
                IndexKey current = map.higherKey(oldKey); // oldKey从null开始，此时返回第一个元素
                if (current == null) {
                    return null;
                }
                if (IndexKey.isBuildMarker(current)) {
                    oldKey = current;
                    continue;
                }
                Value[] columns = current.getColumns();
                if (columns != null && columns.length > 0 && columns[0] != null
                        && isIndexKeyMatchingRow(session, current)) {
                    oldKey = IndexKey.create(Long.MAX_VALUE, columns);
                    return createSearchRow(current);
                }
                // 跳过孤儿/失效索引项，只推进到当前这一项，避免跳过同值的有效项
                oldKey = current;
            }
        }
    }
}
