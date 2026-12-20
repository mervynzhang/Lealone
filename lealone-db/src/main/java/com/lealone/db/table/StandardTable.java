/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.db.table;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.lealone.agent.SystemOutline;
import com.lealone.agent.SystemOutlineNode;
import com.lealone.common.exceptions.DbException;
import com.lealone.common.util.CaseInsensitiveMap;
import com.lealone.common.util.MapUtils;
import com.lealone.common.util.StatementBuilder;
import com.lealone.common.util.StringUtils;
import com.lealone.common.util.Utils;
import com.lealone.db.Constants;
import com.lealone.db.DataHandler;
import com.lealone.db.Database;
import com.lealone.db.DbObject;
import com.lealone.db.DbObjectType;
import com.lealone.db.RunMode;
import com.lealone.db.SysProperties;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.constraint.Constraint;
import com.lealone.db.constraint.ConstraintReferential;
import com.lealone.db.index.Cursor;
import com.lealone.db.index.Index;
import com.lealone.db.index.IndexBase;
import com.lealone.db.index.IndexColumn;
import com.lealone.db.index.IndexOperator;
import com.lealone.db.index.IndexOperator.IndexOperation;
import com.lealone.db.index.IndexRebuilder;
import com.lealone.db.index.IndexType;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.index.hash.NonUniqueHashIndex;
import com.lealone.db.index.hash.UniqueHashIndex;
import com.lealone.db.index.standard.StandardDelegateIndex;
import com.lealone.db.index.standard.StandardPrimaryIndex;
import com.lealone.db.index.standard.StandardSecondaryIndex;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.lock.Lock;
import com.lealone.db.lock.Lockable;
import com.lealone.db.result.SortOrder;
import com.lealone.db.row.Row;
import com.lealone.db.scheduler.InternalScheduler;
import com.lealone.db.schema.SchemaObject;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column.EnumColumn;
import com.lealone.db.value.DataType;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueNull;
import com.lealone.storage.StorageEngine;
import com.lealone.storage.StorageMap;
import com.lealone.storage.StorageMapCursor;
import com.lealone.storage.StorageSetting;
import com.lealone.storage.page.IPageReference;
import com.lealone.storage.page.PageListener;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionEngine;
import com.lealone.transaction.TransactionEngine.GcTask;

/**
 * @author H2 Group
 * @author zhh
 */
public class StandardTable extends Table {

    private static final ThreadLocal<Integer> ALTER_ROWS_DEPTH = new ThreadLocal<>();

    // add或remove时会copy一份
    private ArrayList<Index> indexes = Utils.newSmallArrayList();
    // 以下两个都不包含Delegate索引
    private ArrayList<Index> indexesSync = Utils.newSmallArrayList(); // 只包含unique和primary
    private ArrayList<Index> indexesAsync = Utils.newSmallArrayList();

    private final StandardPrimaryIndex primaryIndex;
    private final StorageEngine storageEngine;
    private final Map<String, String> parameters;
    private final boolean globalTemporary;
    private final TableAnalyzer tableAnalyzer;

    private long lastModificationId;
    private Column rowIdColumn;
    private int[] largeObjectColumns;
    private DataHandler dataHandler;
    private final boolean useTableLobStorage;

    private final ArrayList<IndexOperator> indexOperators = Utils.newSmallArrayList();
    // Active transactions that hold (or just acquired) a row lock/change on
    // this table. Used by hasActiveWriteTransaction so DDL wait loops do not
    // scan every row of a potentially large table every few milliseconds.
    private final Map<Transaction, Boolean> activeWriteTransactions = new IdentityHashMap<>();
    private final Object pendingIndexReconcileLock = new Object();
    private final ArrayList<Index> pendingIndexReconcile = new ArrayList<>();
    private static final ThreadLocal<Boolean> RECONCILING_STANDARD_INDEXES = ThreadLocal
            .withInitial(() -> Boolean.FALSE);
    private final ReentrantLock standardIndexReconcileLock = new ReentrantLock();
    private final ReentrantReadWriteLock standardIndexAdmissionLock = new ReentrantReadWriteLock();
    private final Map<Index, RuntimeException> reconcileErrors = new IdentityHashMap<>();
    private final Set<Index> addingIndexes = Collections
            .newSetFromMap(new IdentityHashMap<Index, Boolean>());

    public StandardTable(CreateTableData data, StorageEngine storageEngine) {
        super(data.schema, data.id, data.tableName, data.persistIndexes, data.persistData);
        this.storageEngine = storageEngine;
        if (data.storageEngineParams != null) {
            parameters = data.storageEngineParams;
        } else {
            parameters = new CaseInsensitiveMap<>();
        }
        globalTemporary = data.globalTemporary;

        if (!data.persistData && data.isMemoryTable())
            parameters.put(StorageSetting.IN_MEMORY.name(), "1");
        if (!parameters.containsKey(StorageSetting.RUN_MODE.name()))
            parameters.put(StorageSetting.RUN_MODE.name(), getRunMode().name());

        isHidden = data.isHidden;
        int nextAnalyze = database.getSettings().analyzeAuto;
        tableAnalyzer = nextAnalyze > 0 ? new TableAnalyzer(this, nextAnalyze) : null;

        useTableLobStorage = MapUtils.getBoolean(parameters, StorageSetting.USE_TABLE_LOB_STORAGE.name(),
                true);

        setTemporary(data.temporary);
        setColumns(data.columns.toArray(new Column[0]));
        primaryIndex = new StandardPrimaryIndex(data.session, this);
        indexes.add(primaryIndex);
        indexesSync.add(primaryIndex);
    }

    public String getMapName() {
        return primaryIndex.getMapName();
    }

    public StorageEngine getStorageEngine() {
        return storageEngine;
    }

    @Override
    public Map<String, String> getParameters() {
        return parameters;
    }

    @Override
    public String getParameter(String name) {
        String v = parameters.get(name);
        if (v == null)
            v = database.getParameters().get(name);
        return v;
    }

    public RunMode getRunMode() {
        String str = MapUtils.getString(parameters, StorageSetting.RUN_MODE.name(), null);
        if (str != null)
            return RunMode.valueOf(str.trim().toUpperCase());
        else
            return database.getRunMode();
    }

    @Override
    public String getCreateSQL() {
        StatementBuilder buff = new StatementBuilder("CREATE ");
        if (isTemporary()) {
            if (isGlobalTemporary()) {
                buff.append("GLOBAL ");
            } else {
                buff.append("LOCAL ");
            }
            buff.append("TEMPORARY ");
        } else if (isPersistIndexes()) {
            buff.append("CACHED ");
        } else {
            buff.append("MEMORY ");
        }
        buff.append("TABLE ");
        if (isHidden) {
            buff.append("IF NOT EXISTS ");
        }
        buff.append(getSQL());
        if (comment != null) {
            buff.append(" COMMENT ").append(StringUtils.quoteStringSQL(comment));
        }
        buff.append("(\n    ");
        for (Column column : columns) {
            buff.appendExceptFirst(",\n    ");
            buff.append(column.getCreateSQL());
        }
        buff.append("\n)");
        String storageEngineName = storageEngine.getName();
        if (storageEngineName != null) {
            String d = getDatabase().getSettings().defaultStorageEngine;
            if (d == null || !storageEngineName.endsWith(d)) {
                buff.append("\nENGINE \"");
                buff.append(storageEngineName);
                buff.append('\"');
            }
        }
        if (parameters != null && !parameters.isEmpty()) {
            buff.append(" PARAMETERS");
            Database.appendMap(buff, parameters);
        }
        if (!isPersistIndexes() && !isPersistData()) {
            buff.append("\nNOT PERSISTENT");
        }
        if (isHidden) {
            buff.append("\nHIDDEN");
        }
        if (getPackageName() != null) {
            buff.append("\nPACKAGE '").append(getPackageName()).append("'");
        }
        if (getCodePath() != null) {
            buff.append("\nGENERATE CODE '").append(getCodePath()).append("'");
        }
        return buff.toString();
    }

    @Override
    public String getDropSQL() {
        return "DROP TABLE IF EXISTS " + getSQL() + " CASCADE";
    }

    @Override
    public void closeIndexOperators() {
        for (int i = 0, size = indexOperators.size(); i < size; i++) {
            indexOperators.get(i).close();
        }
        indexOperators.clear();
    }

    @Override
    public void close(ServerSession session) {
        // 先关闭并flush索引操作器，再关闭索引map，避免在map关闭后还写索引
        closeIndexOperators();
        for (Index index : indexes) {
            index.close(session);
        }
        database.removeDataHandler(getId());
    }

    /**
     * On a clean database close, materialize all pending lazy layout
     * conversions and advance page metadata to the current layout version, so
     * a restart never has to guess the layout of an unmaterialized row. If a
     * row cannot be materialized, persist its exact physical layout version
     * durably instead of dropping the evidence.
     */
    private void materializeRowsForClose(ServerSession session) {
        if (session == null || primaryIndex == null || primaryIndex.isClosed()) {
            return;
        }
        int targetVersion = getVersion();
        if (targetVersion <= 0) {
            return;
        }
        Column[] targetColumns = getColumns();
        if (targetColumns == null) {
            return;
        }
        // The system session may still carry an old read transaction opened
        // during startup metadata loading. Start from a clean transaction so
        // durable evidence updates are actually written and committed.
        boolean systemSession = session == database.getSystemSession();
        if (systemSession) {
            try {
                if (session.peekTransaction() != null) {
                    session.commit();
                }
            } catch (RuntimeException ignore) {
            }
        }
        // Rows in tables whose alter history includes CHANGE TYPE or DROP can
        // be ambiguous against older layouts after a restart (page metaVersion
        // is not always persisted by every storage format/version). Pin the
        // exact target version durably for such tables instead of discarding
        // evidence at close.
        boolean checkTargetPin = layoutHistoryHasNonAdd(session, targetVersion);
        boolean publishLocked = false;
        try {
            lockLayoutPublish(session);
            publishLocked = true;
            if (getVersion() != targetVersion) {
                return;
            }
            Index scan = getScanIndex(session);
            if (!(scan instanceof StandardPrimaryIndex)) {
                return;
            }
            Cursor cursor = scan.find(session, null, null);
            while (cursor.next()) {
                Row row = cursor.get();
                if (row == null || row.getColumns() == null) {
                    continue;
                }
                try {
                    alterRowsIfNeeded(session, row, false);
                } catch (RuntimeException e) {
                    // Keep scanning so all rows that can be materialized are
                    // materialized; unmaterialized rows are pinned below.
                }
            }
            StorageMap<?, ?> raw = ((StandardPrimaryIndex) scan).getDataMap().getRawMap();
            StorageMapCursor<?, ?> rawCursor = raw.cursor();
            boolean allAtTarget = true;
            boolean targetPinNeeded = false;
            ArrayList<Long> laggingKeys = null;
            ArrayList<Integer> laggingVersions = null;
            ArrayList<Long> staleDurableKeys = null;
            ArrayList<Long> targetPinKeys = null;
            while (rawCursor.next()) {
                Object v = rawCursor.getValue();
                if (!(v instanceof Row)) {
                    continue;
                }
                Row row = (Row) v;
                Value[] cols = row.getColumns();
                if (cols == null) {
                    continue;
                }
                int physical = resolvePhysicalRowMetaVersion(session, row);
                if (physical >= targetVersion && cols.length == targetColumns.length) {
                    if (needsDurableTargetPin(session, row.getKey(), cols, targetVersion,
                            targetColumns.length, checkTargetPin)) {
                        targetPinNeeded = true;
                        if (!hasDurableRowMetaAt(row.getKey(), targetVersion)) {
                            if (targetPinKeys == null) {
                                targetPinKeys = new ArrayList<>();
                            }
                            targetPinKeys.add(Long.valueOf(row.getKey()));
                        }
                    } else if (hasDurableRowMetaEntry(row.getKey())) {
                        if (staleDurableKeys == null) {
                            staleDurableKeys = new ArrayList<>();
                        }
                        staleDurableKeys.add(Long.valueOf(row.getKey()));
                    }
                    continue;
                }
                allAtTarget = false;
                if (physical < 0) {
                    physical = 0;
                }
                if (laggingKeys == null) {
                    laggingKeys = new ArrayList<>();
                    laggingVersions = new ArrayList<>();
                }
                laggingKeys.add(Long.valueOf(row.getKey()));
                laggingVersions.add(Integer.valueOf(physical));
            }
            if (allAtTarget && !targetPinNeeded) {
                // Every row is at the target layout and page metadata was
                // advanced by alterRowsIfNeeded; durable deferred entries are
                // no longer needed.
                clearRowMetaVersions(session);
                return;
            }
            // Some row stayed at an older layout (for example conversion was
            // impossible because of ambiguous evidence or an active lock):
            // persist exact versions for every row so restart never guesses.
            if (laggingKeys != null) {
                for (int i = 0; i < laggingKeys.size(); i++) {
                    long key = laggingKeys.get(i).longValue();
                    int version = laggingVersions.get(i).intValue();
                    recordRowLayoutVersionPreserveZero(session, key, version);
                }
            }
            if (targetPinKeys != null) {
                long[] keys = new long[targetPinKeys.size()];
                for (int i = 0; i < keys.length; i++) {
                    keys[i] = targetPinKeys.get(i).longValue();
                }
                recordRowMetaVersions(session, keys, targetVersion, true);
            }
            if (staleDurableKeys != null) {
                long[] keys = new long[staleDurableKeys.size()];
                for (int i = 0; i < staleDurableKeys.size(); i++) {
                    keys[i] = staleDurableKeys.get(i).longValue();
                }
                recordRowMetaVersions(session, keys, targetVersion);
            }
        } finally {
            if (publishLocked) {
                unlockLayoutPublish();
            }
            if (systemSession) {
                try {
                    session.commit();
                } catch (RuntimeException ignore) {
                }
            }
        }
    }

    @Override
    public boolean isGlobalTemporary() {
        return globalTemporary;
    }

    /**
     * Create a row from the values.
     *
     * @param data the value list
     * @return the row
     */
    public static Row createRow(Value[] data) {
        return new Row(data);
    }

    @Override
    public boolean canTruncate() {
        if (getCheckForeignKeyConstraints() && database.getReferentialIntegrity()) {
            ArrayList<Constraint> constraints = getConstraints();
            if (constraints != null) {
                for (int i = 0, size = constraints.size(); i < size; i++) {
                    Constraint c = constraints.get(i);
                    if (!(c.getConstraintType().equals(Constraint.REFERENTIAL))) {
                        continue;
                    }
                    ConstraintReferential ref = (ConstraintReferential) c;
                    if (ref.getRefTable() == this) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    @Override
    public Row getRow(ServerSession session, long key) {
        retryPendingLayoutRestore(session);
        checkLayoutAvailable();
        return primaryIndex.getRow(session, key);
    }

    public Row getRow(ServerSession session, long key, int[] columnIndexes) {
        retryPendingLayoutRestore(session);
        checkLayoutAvailable();
        return primaryIndex.getRow(session, key, columnIndexes);
    }

    @Override
    public Row getRow(Row oldRow) {
        return primaryIndex.getRow(oldRow, oldRow.getKey());
    }

    @Override
    public Index addIndex(ServerSession session, String indexName, int indexId, IndexColumn[] cols,
            IndexType indexType, boolean create, String indexComment, DbObjectLock lock) {
        if (indexType.isPrimaryKey()) {
            for (IndexColumn c : cols) {
                Column column = c.column;
                if (column.isNullable()) {
                    throw DbException.get(ErrorCode.COLUMN_MUST_NOT_BE_NULLABLE_1, column.getName());
                }
                column.setPrimaryKey(true);
            }
        }
        Index index;
        int mainIndexColumn = getMainIndexColumn(indexType, cols);
        if (indexType.isDelegate()) {
            index = createDelegateIndex(indexId, indexName, indexType, mainIndexColumn);
        } else {
            if (database.isStarting()) {
                if (database.getStorage(storageEngine).hasMap(getMapNameForIndex(indexId))) {
                    mainIndexColumn = -1;
                }
            } else if (primaryIndex.getRowCountMax() != 0) {
                mainIndexColumn = -1;
            }
            if (mainIndexColumn != -1) {
                index = createDelegateIndex(indexId, indexName, indexType, mainIndexColumn);
            } else if (indexType.isHash() && cols.length <= 1
                    && !(indexType.isUnique() && !indexType.isNullsNotDistinct()
                            && cols[0].column.isNullable())) {
                if (indexType.isUnique()) {
                    index = new UniqueHashIndex(this, indexId, indexName, indexType, cols);
                } else {
                    index = new NonUniqueHashIndex(this, indexId, indexName, indexType, cols);
                }
            } else {
                index = new StandardSecondaryIndex(session, this, indexId, indexName, indexType, cols);
            }
        }
        index.setTemporary(isTemporary());
        // A hash index build reads the committed primary rows with MVCC; take
        // the layout publish gate before exposing the index to concurrent DML
        // so no pre-existing writer can commit rows that bypassed the new
        // index and no new statement starts during the registration window.
        // Active writers are waited for before the gate is set (which also
        // avoids blocking their commit prepare behind the gate).
        boolean hashBuildGate = false;
        if (!indexType.isDelegate() && index instanceof HashIndex && create && !isTemporary()) {
            acquireLayoutPublishForDdl(session, "CREATE HASH INDEX");
            hashBuildGate = true;
        }
        IndexOperator addedOperator = null;
        boolean syncAdded = false;
        boolean asyncAdded = false;
        int objectId = index.getId();
        long objectIdToken = objectId > 0 && database != null
                ? database.getObjectIdToken(objectId)
                : 0L;
        try {
            try {
                // 先加到indexesSync或indexesAsync中，新记录可以直接写入
                if (!indexType.isDelegate()) {
                    if (indexType.isUnique() || index instanceof NonUniqueHashIndex) {
                        indexesSync = copyOnAdd(indexesSync, index);
                        syncAdded = true;
                    } else {
                        indexesAsync = copyOnAdd(indexesAsync, index);
                        asyncAdded = true;
                        addIndexOperator(session, index);
                        addedOperator = index.getIndexOperator();
                    }
                }
            } finally {
                if (hashBuildGate) {
                    unlockLayoutPublish();
                }
            }
            // 可以边构建边查询
            if (index.needRebuild()) {
                synchronized (pendingIndexReconcileLock) {
                    addingIndexes.add(index);
                }
                if (getRowCountApproximation() > 0) {
                    boolean synchronousBuild = false;
                    if (session != null && !session.isAutoCommit()) {
                        try {
                            Transaction tx = session.peekTransaction();
                            synchronousBuild = tx != null && !tx.isClosed();
                        } catch (RuntimeException ignore) {
                        }
                    }
                    if (synchronousBuild && index instanceof HashIndex
                            && hasUncommittedWritesForSession(session)) {
                        // The synchronous hash build reads committed rows; reject
                        // explicitly instead of publishing an empty index when this
                        // transaction has uncommitted changes on the table.
                        throw DbException.getUnsupportedException(
                                "CREATE HASH INDEX on non-empty table inside explicit transaction");
                    }
                    new IndexRebuilder(session, this, index, synchronousBuild).rebuild();
                } else if (index instanceof StandardSecondaryIndex) {
                    ((StandardSecondaryIndex) index).writeBuildCompletionMarker();
                }
            }
            if (indexType.isDelegate() || index.getCreateSQL() != null) {
                index.setComment(indexComment);
                boolean isSessionTemporary = isTemporary() && !isGlobalTemporary();
                if (isSessionTemporary) {
                    session.addLocalTempTableIndex(index);
                } else {
                    schema.add(session, index, lock);
                }
            }
            indexes = copyOnAdd(indexes, index); // 包含Delegate索引
            synchronized (pendingIndexReconcileLock) {
                addingIndexes.remove(index);
            }
            setModified();
            return index;
        } catch (RuntimeException e) {
            cleanupFailedAddedIndex(session, index, addedOperator, syncAdded, asyncAdded,
                    objectId, objectIdToken);
            throw e;
        } catch (Error e) {
            cleanupFailedAddedIndex(session, index, addedOperator, syncAdded, asyncAdded,
                    objectId, objectIdToken);
            throw e;
        }
    }

    private void cleanupFailedAddedIndex(ServerSession session, Index index,
            IndexOperator addedOperator, boolean syncAdded, boolean asyncAdded, int objectId,
            long objectIdToken) {
        if (addedOperator != null) {
            indexOperators.remove(addedOperator);
            try {
                addedOperator.close();
            } catch (Throwable ignore) {
            }
        }
        if (syncAdded) {
            indexesSync = copyOnRemove(indexesSync, index);
        }
        if (asyncAdded) {
            indexesAsync = copyOnRemove(indexesAsync, index);
        }
        try {
            if (!index.isClosed()) {
                index.remove(session);
            }
        } catch (Throwable ignore) {
        }
        synchronized (pendingIndexReconcileLock) {
            addingIndexes.remove(index);
        }
        clearReconcileError(index);
        if (objectId > 0 && database != null) {
            try {
                database.clearObjectId(objectId, index, objectIdToken);
            } catch (Throwable ignore) {
            }
        }
    }

    private void addIndexOperator(ServerSession session, Index index) {
        InternalScheduler scheduler = (InternalScheduler) session.getScheduler().getSchedulerFactory()
                .getScheduler();
        IndexOperator operator = new IndexOperator(scheduler, this, index);
        indexOperators.add(operator);
        index.setIndexOperator(operator);
    }

    public List<IndexOperator> getIndexOperators() {
        return indexOperators;
    }

    @Override
    public long flushIndexOperations() {
        if (database != null && database.isClosing()) {
            try {
                materializeRowsForClose(database.getSystemSession());
            } catch (RuntimeException ignore) {
            }
        }
        long minTid = Long.MAX_VALUE;
        for (int i = 0, size = indexOperators.size(); i < size; i++) {
            long tid = indexOperators.get(i).flush();
            if (tid < minTid)
                minTid = tid;
        }
        return minTid;
    }

    private StandardDelegateIndex createDelegateIndex(int indexId, String indexName, IndexType indexType,
            int mainIndexColumn) {
        indexType.setDelegate(true);
        primaryIndex.setMainIndexColumn(mainIndexColumn);
        return new StandardDelegateIndex(primaryIndex, this, indexId, indexName, indexType);
    }

    private int getMainIndexColumn(IndexType indexType, IndexColumn[] cols) {
        if (primaryIndex.getMainIndexColumn() != -1) {
            return -1;
        }
        if (!indexType.isPrimaryKey() || cols.length != 1) {
            return -1;
        }
        IndexColumn first = cols[0];
        if (first.sortType != SortOrder.ASCENDING) {
            return -1;
        }
        switch (first.column.getType()) {
        case Value.BYTE:
        case Value.SHORT:
        case Value.INT:
        case Value.LONG:
            break;
        default:
            return -1;
        }
        return first.column.getColumnId();
    }

    private static boolean isWaitOrRetry(Integer result) {
        return result != null && (result == Transaction.OPERATION_NEED_WAIT
                || result == Transaction.OPERATION_NEED_RETRY);
    }

    private static void markSideEffectStateCurrent(ServerSession session) {
        if (session == null) {
            return;
        }
        Transaction t = session.peekTransaction();
        if (t != null) {
            t.markSideEffectStateCurrent();
        }
    }

    // 向多个索引异步执行add记录时，如果其中之一出错了，其他的就算成功了也不能当成最终的回调结果，而是取第一个异常或wait/retry结果
    private AsyncResultHandler<Integer> createHandler(AsyncResultHandler<Integer> topHandler,
            AtomicInteger count, AtomicBoolean isFailed, Runnable successAction) {
        return ar -> {
            if (ar.isSucceeded()) {
                Integer result = ar.getResult();
                if (isWaitOrRetry(result)) {
                    // 墓碑冲突等需要等待/重试: 本次操作没有真正完成，不能递减成功计数、
                    // 不能生成异步索引操作，也不能当成成功结果回调给语句
                    if (isFailed.compareAndSet(false, true))
                        topHandler.handle(ar);
                    return;
                }
                if (count.decrementAndGet() == 0 && !isFailed.get()) {
                    successAction.run();
                }
            } else if (isFailed.compareAndSet(false, true)) {
                topHandler.handle(ar);
            }
        };
    }

    private void serveNewIndexes(ServerSession session, Row row,
            AtomicReference<ArrayList<Index>> handledIndexes, AtomicInteger count,
            AtomicBoolean isFailed, AsyncResultHandler<Integer> topHandler,
            Runnable successAction) {
        count.incrementAndGet(); // guard until the discovery loop finishes
        try {
            while (!isFailed.get()) {
                ArrayList<Index> current = indexesSync;
                ArrayList<Index> previous = handledIndexes.get();
                if (current == previous) {
                    break;
                }
                if (!handledIndexes.compareAndSet(previous, current)) {
                    continue;
                }
                for (Index index : getNewIndexes(previous, current)) {
                    count.incrementAndGet();
                    try {
                        index.add(session, row,
                                createHandler(topHandler, count, isFailed, successAction));
                    } catch (Throwable t) {
                        if (isFailed.compareAndSet(false, true)) {
                            topHandler.handleException(t);
                        }
                    }
                }
            }
        } finally {
            if (count.decrementAndGet() == 0 && !isFailed.get()) {
                successAction.run();
            }
        }
    }

    private void analyzeIfRequired(ServerSession session) {
        if (tableAnalyzer != null)
            tableAnalyzer.analyzeIfRequired(session);
    }

    @Override
    public void analyze(ServerSession session, int sample) {
        if (tableAnalyzer != null)
            tableAnalyzer.analyze(session, sample);
    }

    @Override
    public void analyze(ServerSession session, int sample, Column[] analyzeColumns) {
        if (tableAnalyzer != null)
            tableAnalyzer.analyze(session, sample, analyzeColumns);
    }

    private int checkAddTombstoneWait(ServerSession session, Row row) {
        ArrayList<Index> oldIndexes = indexesSync;
        for (int i = 0, size = oldIndexes.size(); i < size; i++) {
            Index index = oldIndexes.get(i);
            int ret = Transaction.OPERATION_COMPLETE;
            if (index instanceof StandardPrimaryIndex) {
                ret = ((StandardPrimaryIndex) index).checkAddTombstoneWait(session, row);
            } else if (index instanceof StandardSecondaryIndex) {
                ret = ((StandardSecondaryIndex) index).checkAddTombstoneWait(session, row);
            }
            if (ret != Transaction.OPERATION_COMPLETE) {
                return ret;
            }
        }
        return Transaction.OPERATION_COMPLETE;
    }

    @Override
    public void addRow(ServerSession session, Row row, AsyncResultHandler<Integer> handler) {
        SystemOutline.createNode(SystemOutlineNode.addRow);
        waitForConstraintDropGate(session);
        retryPendingLayoutRestore(session);
        checkLayoutAvailable();
        standardIndexAdmissionLock.readLock().lock();
        try {
            registerActiveWriteTransaction(session);
        } finally {
            standardIndexAdmissionLock.readLock().unlock();
        }
        lastModificationId = database.getNextModificationDataId();
        int waitRet = checkAddTombstoneWait(session, row);
        if (waitRet != Transaction.OPERATION_COMPLETE) {
            handler.handleResult(waitRet);
            return;
        }
        if (containsLargeObject()) {
            AsyncResultHandler<Integer> topHandler = handler;
            // 增加row全部成功后再连接大对象
            handler = ar -> {
                if (ar.isSucceeded() && !isWaitOrRetry(ar.getResult())) {
                    primaryIndex.onAddSucceeded(session, row);
                }
                topHandler.handle(ar);
            };
        }
        ArrayList<Index> oldIndexes = indexesSync;
        int size = oldIndexes.size();
        // Extra +1 is a launch sentinel: callbacks from indexes launched
        // while we are still discovering concurrently-added indexes must not
        // complete the row operation before every new index was served.
        AtomicInteger count = new AtomicInteger(size + 1);
        AtomicBoolean isFailed = new AtomicBoolean();
        final AtomicReference<ArrayList<Index>> handledNewIndexes = new AtomicReference<>(
                oldIndexes);

        final IndexOperation io;
        if (!indexesAsync.isEmpty()) {
            io = IndexOperator.createAIO(row.getKey(), row.getColumns());
            io.setTransaction(session.getTransaction());
        } else {
            io = null;
        }

        final AsyncResultHandler<Integer> userHandler = handler;
        AsyncResultHandler<Integer> topHandler = ar -> {
            if (ar.isSucceeded() && !isWaitOrRetry(ar.getResult())) {
                registerActiveWriteTransaction(session);
                // A newly inserted row must not inherit a stale version entry
                // left at a reused row key; it carries the current column
                // layout, so record the current version as its layout evidence
                // when the table has gone through layout changes.
                int currentVersion = getVersion();
                if (currentVersion > 0) {
                    recordRowMetaVersion(session, row.getKey(), currentVersion);
                    if (!database.isStarting()
                            && layoutHistoryHasNonAdd(session, currentVersion)
                            && !hasDurableRowMetaAt(row.getKey(), currentVersion)) {
                        recordRowLayoutVersionPreserveZero(session, row.getKey(),
                                currentVersion);
                    }
                } else {
                    removeRowMetaVersion(session, row.getKey());
                }
                markSideEffectStateCurrent(session);
            }
            userHandler.handle(ar);
        };
        final Runnable successAction = () -> {
            if (io != null)
                IndexOperator.addIndexOperation(session, this, io);
            topHandler.handleResult(Transaction.OPERATION_COMPLETE);
            analyzeIfRequired(session);
        };
        if (primaryIndex.containsMainIndexColumn()) {
            // 第一个是PrimaryIndex
            for (int i = 0; i < size && !isFailed.get(); i++) {
                Index index = oldIndexes.get(i);
                index.add(session, row,
                        createHandler(topHandler, count, isFailed, successAction));
            }
        } else {
            // 如果表没有主键，需要等primaryIndex写成功得到一个row id后才能写其他索引
            primaryIndex.add(session, row, ar -> {
                if (ar.isSucceeded()) {
                    Integer result = ar.getResult();
                    if (isWaitOrRetry(result)) {
                        // 主键写没有真正完成(墓碑等待/重试): 不能递减计数、不能写二级索引或生成AIO
                        if (isFailed.compareAndSet(false, true))
                            topHandler.handle(ar);
                        return;
                    }
                    for (int i = 1; i < size && !isFailed.get(); i++) {
                        Index index = oldIndexes.get(i);
                        index.add(session, row,
                                createHandler(topHandler, count, isFailed, successAction));
                    }
                    // Row key is only known now; serve indexes added while the
                    // primary insert was pending.
                    serveNewIndexes(session, row, handledNewIndexes, count, isFailed, topHandler,
                            successAction);
                    if (count.decrementAndGet() == 0 && !isFailed.get()) {
                        successAction.run();
                    }
                } else {
                    if (isFailed.compareAndSet(false, true))
                        topHandler.handle(ar);
                }
            });
        }

        // 看看有没有刚刚创建的索引，如果有就让它也写入新记录
        boolean keyReady = primaryIndex.containsMainIndexColumn() || row.getKey() != 0;
        if (keyReady) {
            serveNewIndexes(session, row, handledNewIndexes, count, isFailed, topHandler,
                    successAction);
        }
        // Release the launch sentinel; complete if all callbacks already ran.
        if (count.decrementAndGet() == 0 && !isFailed.get()) {
            successAction.run();
        }
    }

    /**
     * 多索引更新/删除的批处理状态: 如果有索引返回wait/retry或异常，等所有已发起的异步索引回调
     * 完成后再回滚到本次行操作前的savepoint，避免主表/前面的唯一索引已经改了但后面的索引在等待，
     * 重试时把唯一索引写坏；全部成功才生成异步索引操作并回调调用方。
     */
    private static final class IndexBatchState {
        final ServerSession session;
        final AsyncResultHandler<Integer> handler;
        final int savepoint;
        final long sideEffectBoundary;
        final AtomicInteger successCount = new AtomicInteger();
        final AtomicInteger outstanding;
        final AtomicBoolean failed = new AtomicBoolean();
        final AtomicBoolean finished = new AtomicBoolean();
        final Object launchLock = new Object();
        boolean launching = true;
        final Runnable successAction;
        volatile Integer failResult;
        volatile Throwable failError;

        IndexBatchState(ServerSession session, AsyncResultHandler<Integer> handler,
                int savepoint, long sideEffectBoundary, int total, Runnable successAction) {
            this.session = session;
            this.handler = handler;
            this.savepoint = savepoint;
            this.sideEffectBoundary = sideEffectBoundary;
            this.outstanding = new AtomicInteger(total);
            this.successAction = successAction;
        }

        boolean isFailed() {
            return failed.get();
        }

        void onResult(com.lealone.db.async.AsyncResult<Integer> ar) {
            if (ar.isSucceeded()) {
                Integer result = ar.getResult();
                if (isWaitOrRetry(result)) {
                    if (failed.compareAndSet(false, true))
                        failResult = result;
                } else {
                    successCount.incrementAndGet();
                }
            } else {
                if (failed.compareAndSet(false, true))
                    failError = ar.getCause();
            }
            boolean done;
            synchronized (launchLock) {
                done = outstanding.decrementAndGet() == 0 && !launching;
            }
            if (done)
                finish();
        }

        void onException(Throwable t) {
            if (failed.compareAndSet(false, true))
                failError = t;
            boolean done;
            synchronized (launchLock) {
                done = outstanding.decrementAndGet() == 0 && !launching;
            }
            if (done)
                finish();
        }

        void skipUnlaunched(int count) {
            if (count <= 0)
                return;
            boolean done;
            synchronized (launchLock) {
                done = outstanding.addAndGet(-count) == 0 && !launching;
            }
            if (done)
                finish();
        }

        void addOutstanding(int count) {
            if (count <= 0)
                return;
            synchronized (launchLock) {
                outstanding.addAndGet(count);
            }
        }

        void finishLaunching() {
            boolean done;
            synchronized (launchLock) {
                launching = false;
                done = outstanding.get() == 0;
            }
            if (done)
                finish();
        }

        private void finish() {
            if (!finished.compareAndSet(false, true))
                return;
            if (failed.get()) {
                Throwable rollbackError = null;
                try {
                    com.lealone.transaction.Transaction t = session.getTransaction();
                    if (t != null && (t.getSavepointId() > savepoint
                            || t.getSideEffectSequence() > sideEffectBoundary))
                        t.rollbackToSavepoint(savepoint, sideEffectBoundary);
                } catch (Throwable e) {
                    rollbackError = e;
                }
                Throwable error = failError;
                if (error != null) {
                    if (rollbackError != null)
                        error.addSuppressed(rollbackError);
                    handler.handleException(error);
                } else if (rollbackError != null) {
                    handler.handleException(rollbackError);
                } else {
                    Integer result = failResult;
                    handler.handleResult(
                            result != null ? result : Transaction.OPERATION_NEED_RETRY);
                }
            } else {
                successAction.run();
            }
        }
    }

    @Override
    public void updateRow(ServerSession session, Row oldRow, Row newRow, int[] updateColumns,
            boolean isLockedBySelf, AsyncResultHandler<Integer> handler) {
        SystemOutline.createNode(SystemOutlineNode.updateRow);
        waitForConstraintDropGate(session);
        retryPendingLayoutRestore(session);
        checkLayoutAvailable();
        standardIndexAdmissionLock.readLock().lock();
        try {
            registerActiveWriteTransaction(session);
        } finally {
            standardIndexAdmissionLock.readLock().unlock();
        }
        lastModificationId = database.getNextModificationDataId();
        ArrayList<Index> oldIndexes = indexesSync;
        int size = oldIndexes.size();
        Value[] oldColumns = oldRow.getColumns(); // 会改变，所以提前保留旧的
        final long oldRowKey = oldRow.getKey();

        // 先对全部同步索引做预检，常见锁/墓碑等待在还没有修改任何索引前就返回
        for (int i = 0; i < size; i++) {
            int ret = oldIndexes.get(i).preflightUpdate(session, oldRow, newRow, oldColumns,
                    updateColumns, isLockedBySelf);
            if (ret != Transaction.OPERATION_COMPLETE) {
                handler.handleResult(ret);
                return;
            }
        }

        IndexOperation io = null;
        if (!indexesAsync.isEmpty()) {
            io = IndexOperator.createUIO(oldRow.getKey(), newRow.getKey(), oldColumns,
                    newRow.getColumns(), updateColumns);
            io.setTransaction(session.getTransaction());
        }
        final IndexOperation fio = io;
        int savepoint = session.getTransaction() != null ? session.getTransaction().getSavepointId()
                : 0;
        long sideEffectBoundary = session.getTransaction() != null
                ? session.getTransaction().getSideEffectSequence()
                : 0L;
        IndexBatchState state = new IndexBatchState(session, handler, savepoint,
                sideEffectBoundary, size, () -> {
            if (fio != null)
                IndexOperator.addIndexOperation(session, StandardTable.this, fio);
            registerActiveWriteTransaction(session);
            transferRowMetaVersion(session, oldRowKey, newRow.getKey());
            int currentVersion = getVersion();
            if (currentVersion > 0) {
                recordRowMetaVersion(session, newRow.getKey(), currentVersion);
                if (!database.isStarting()
                        && layoutHistoryHasNonAdd(session, currentVersion)
                        && !hasDurableRowMetaAt(newRow.getKey(), currentVersion)) {
                    recordRowLayoutVersionPreserveZero(session, newRow.getKey(),
                            currentVersion);
                }
            }
            markSideEffectStateCurrent(session);
            handler.handleResult(Transaction.OPERATION_COMPLETE);
            analyzeIfRequired(session);
        });

        int launched = 0;
        // 第一个是PrimaryIndex
        for (int i = 0; i < size; i++) {
            if (state.isFailed())
                break;
            launched++;
            Index index = oldIndexes.get(i);
            final boolean[] callbackHandled = new boolean[1];
            try {
                index.update(session, oldRow, newRow, oldColumns, updateColumns, isLockedBySelf,
                        ar -> {
                            if (callbackHandled[0])
                                return;
                            callbackHandled[0] = true;
                            state.onResult(ar);
                        });
            } catch (Throwable t) {
                if (!callbackHandled[0]) {
                    callbackHandled[0] = true;
                    state.onException(t);
                } else if (t instanceof RuntimeException) {
                    throw (RuntimeException) t;
                } else if (t instanceof Error) {
                    throw (Error) t;
                } else {
                    throw DbException.convert(t);
                }
            }
        }
        if (launched < size)
            state.skipUnlaunched(size - launched);

        // 看看有没有刚刚创建的索引，如果有也更新它
        ArrayList<Index> newIndexes = indexesSync;
        if (!state.isFailed() && oldIndexes != newIndexes) {
            ArrayList<Index> addedIndexes = getNewIndexes(oldIndexes, newIndexes);
            state.addOutstanding(addedIndexes.size());
            for (Index index : addedIndexes) {
                final boolean[] callbackHandled = new boolean[1];
                try {
                    index.update(session, oldRow, newRow, oldColumns, updateColumns,
                            isLockedBySelf, ar -> {
                                if (callbackHandled[0])
                                    return;
                                callbackHandled[0] = true;
                                state.onResult(ar);
                            });
                } catch (Throwable t) {
                    if (!callbackHandled[0]) {
                        callbackHandled[0] = true;
                        state.onException(t);
                    }
                }
            }
        }
        state.finishLaunching();
    }

    @Override
    public void removeRow(ServerSession session, Row row, boolean isLockedBySelf,
            AsyncResultHandler<Integer> handler) {
        SystemOutline.createNode(SystemOutlineNode.removeRow);
        waitForConstraintDropGate(session);
        retryPendingLayoutRestore(session);
        checkLayoutAvailable();
        standardIndexAdmissionLock.readLock().lock();
        try {
            registerActiveWriteTransaction(session);
        } finally {
            standardIndexAdmissionLock.readLock().unlock();
        }
        lastModificationId = database.getNextModificationDataId();
        ArrayList<Index> oldIndexes = indexesSync;
        int size = oldIndexes.size();
        Value[] oldColumns = row.getColumns(); // 会改变，所以提前保留旧的
        if (oldColumns == null) {
            // 有的计划路径只带主键过来(行里的列值为null, 比如按主键删除时只读了主键)。
            // 删除要按索引列算key来删二级索引项, 没有列值会直接空指针; 这里补读一次完整行。
            Row fullRow = primaryIndex.getRow(session, row.getKey(), null);
            if (fullRow == null) {
                // 主表行已经不在了(重复删除, 或者已经被别的事务删掉): 没有旧列值就算不出索引key。
                // 必须完成回调，否则Delete/FK等调用方会一直等待pendingOperationComplete。
                // 残留的孤儿索引项会被扫描时的"行是否还匹配这条索引项"校验过滤掉。
                handler.handleResult(Transaction.OPERATION_COMPLETE);
                return;
            }
            oldColumns = fullRow.getColumns();
            row = fullRow;
        }

        // 删除前先预检全部同步索引(旧索引项锁、主表行锁)，避免删了一部分再等待
        for (int i = 0; i < size; i++) {
            int ret = oldIndexes.get(i).preflightRemove(session, row, oldColumns, isLockedBySelf);
            if (ret != Transaction.OPERATION_COMPLETE) {
                handler.handleResult(ret);
                return;
            }
        }

        IndexOperation io = null;
        if (!indexesAsync.isEmpty() && oldColumns != null) {
            io = IndexOperator.createRIO(row.getKey(), oldColumns);
            io.setTransaction(session.getTransaction());
        }
        final IndexOperation fio = io;
        final Row rowForOps = row;
        final Value[] columnsForOps = oldColumns;
        int savepoint = session.getTransaction() != null ? session.getTransaction().getSavepointId()
                : 0;
        long sideEffectBoundary = session.getTransaction() != null
                ? session.getTransaction().getSideEffectSequence()
                : 0L;
        IndexBatchState state = new IndexBatchState(session, handler, savepoint,
                sideEffectBoundary, size, () -> {
            if (fio != null)
                IndexOperator.addIndexOperation(session, StandardTable.this, fio);
            registerActiveWriteTransaction(session);
            removeRowMetaVersion(session, rowForOps.getKey());
            markSideEffectStateCurrent(session);
            handler.handleResult(Transaction.OPERATION_COMPLETE);
            analyzeIfRequired(session);
        });

        int launched = 0;
        for (int i = size - 1; i >= 0; i--) {
            if (state.isFailed())
                break;
            launched++;
            Index index = oldIndexes.get(i);
            final boolean[] callbackHandled = new boolean[1];
            try {
                index.remove(session, rowForOps, columnsForOps, isLockedBySelf, ar -> {
                    if (callbackHandled[0])
                        return;
                    callbackHandled[0] = true;
                    state.onResult(ar);
                });
            } catch (Throwable t) {
                if (!callbackHandled[0]) {
                    callbackHandled[0] = true;
                    state.onException(t);
                } else if (t instanceof RuntimeException) {
                    throw (RuntimeException) t;
                } else if (t instanceof Error) {
                    throw (Error) t;
                } else {
                    throw DbException.convert(t);
                }
            }
        }
        if (launched < size)
            state.skipUnlaunched(size - launched);

        // 看看有没有刚刚创建的索引，如果有也删除它的记录
        ArrayList<Index> newIndexes = indexesSync;
        if (!state.isFailed() && oldIndexes != newIndexes) {
            ArrayList<Index> addedIndexes = getNewIndexes(oldIndexes, newIndexes);
            state.addOutstanding(addedIndexes.size());
            for (Index index : addedIndexes) {
                final boolean[] callbackHandled = new boolean[1];
                try {
                    index.remove(session, rowForOps, columnsForOps, isLockedBySelf, ar -> {
                        if (callbackHandled[0])
                            return;
                        callbackHandled[0] = true;
                        state.onResult(ar);
                    });
                } catch (Throwable t) {
                    if (!callbackHandled[0]) {
                        callbackHandled[0] = true;
                        state.onException(t);
                    }
                }
            }
        }
        state.finishLaunching();
    }

    @Override
    public int tryLockRow(ServerSession session, Row row) {
        waitForConstraintDropGate(session);
        // 只锁主索引即可
        int ret = primaryIndex.tryLock(session, row);
        if (ret > 0) {
            registerActiveWriteTransaction(session);
        }
        return ret;
    }

    @Override
    public void truncate(ServerSession session) {
        waitForConstraintDropGate(session);
        retryPendingLayoutRestore(session);
        checkLayoutAvailable();
        lastModificationId = database.getNextModificationDataId();
        // Flush committed asynchronous index operations before clearing maps;
        // otherwise a queued operation can resurrect rows after TRUNCATE.
        drainIndexOperatorsForLayoutChange(session);
        ArrayList<Index> oldIndexes = indexes;
        ArrayList<HashIndex<?>> hashIndexes = new ArrayList<>();
        ArrayList<StandardSecondaryIndex> standardIndexes = new ArrayList<>();
        for (int i = 0; i < oldIndexes.size(); i++) {
            Index index = oldIndexes.get(i);
            if (index instanceof HashIndex) {
                hashIndexes.add((HashIndex<?>) index);
            } else if (index instanceof StandardSecondaryIndex) {
                standardIndexes.add((StandardSecondaryIndex) index);
            }
        }
        hashIndexes.sort((a, b) -> Integer.compare(a.getId(), b.getId()));
        // Lock and validate every hash index before clearing anything so a
        // multi-index TRUNCATE cannot partially clear earlier indexes when a
        // later index rejects active transaction state.
        for (int i = 0; i < hashIndexes.size(); i++) {
            hashIndexes.get(i).lockExclusive();
        }
        try {
            for (int i = 0; i < hashIndexes.size(); i++) {
                hashIndexes.get(i).validateTruncate(session);
            }
            clearRowMetaVersions(session);
            // Stop builders only after all validations succeeded; acquire each
            // build lock so an in-flight processRow finishes before we clear.
            for (int i = 0; i < standardIndexes.size(); i++) {
                StandardSecondaryIndex si = standardIndexes.get(i);
                synchronized (si.getBuildLock()) {
                    si.setBuilding(false);
                    si.setLastIndexedRowKey(null);
                }
            }
            for (int i = oldIndexes.size() - 1; i >= 0; i--) {
                Index index = oldIndexes.get(i);
                index.truncate(session);
            }
            for (int i = 0; i < standardIndexes.size(); i++) {
                StandardSecondaryIndex si = standardIndexes.get(i);
                synchronized (si.getBuildLock()) {
                    si.getStorageMap().clear();
                    si.writeBuildCompletionMarker();
                }
            }
            for (int i = 0; i < standardIndexes.size(); i++) {
                StandardSecondaryIndex si = standardIndexes.get(i);
                synchronized (pendingIndexReconcileLock) {
                    pendingIndexReconcile.remove(si);
                    reconcileErrors.remove(si);
                }
            }
        } finally {
            for (int i = hashIndexes.size() - 1; i >= 0; i--) {
                hashIndexes.get(i).unlockExclusive();
            }
        }
        if (tableAnalyzer != null)
            tableAnalyzer.reset();
        if (containsLargeObject())
            dataHandler.getLobStorage().removeAllForTable(getId());
    }

    @Override
    public boolean hasActiveWriteTransaction(ServerSession session) {
        if (primaryIndex == null || primaryIndex.isClosed()) {
            return false;
        }
        Transaction current = session == null ? null : session.peekTransaction();
        synchronized (activeWriteTransactions) {
            if (activeWriteTransactions.isEmpty()) {
                return false;
            }
            Iterator<Map.Entry<Transaction, Boolean>> it = activeWriteTransactions.entrySet()
                    .iterator();
            boolean active = false;
            while (it.hasNext()) {
                Transaction owner = it.next().getKey();
                boolean entryActive;
                try {
                    // Treat a published-but-not-yet-finalized commit (and a
                    // transaction still compensating/rolling back) as active
                    // too: its hash index base/commit state may still change
                    // until ul.commit/finalize/rollback finishes.
                    entryActive = owner != null && !owner.isClosed();
                } catch (RuntimeException e) {
                    entryActive = false;
                }
                if (!entryActive) {
                    it.remove();
                    continue;
                }
                if (owner != current) {
                    active = true;
                }
            }
            return active;
        }
    }

    private boolean hasUncommittedWritesForSession(ServerSession session) {
        if (session == null) {
            return false;
        }
        Transaction tx;
        try {
            tx = session.peekTransaction();
        } catch (RuntimeException e) {
            return false;
        }
        if (tx == null) {
            return false;
        }
        synchronized (activeWriteTransactions) {
            Boolean active = activeWriteTransactions.get(tx);
            if (active == null) {
                return false;
            }
            try {
                return !tx.isClosed();
            } catch (RuntimeException e) {
                return false;
            }
        }
    }

    @Override
    public boolean hasAnyActiveWriteTransaction(ServerSession session) {
        if (primaryIndex == null || primaryIndex.isClosed()) {
            return false;
        }
        synchronized (activeWriteTransactions) {
            if (activeWriteTransactions.isEmpty()) {
                return false;
            }
            Iterator<Map.Entry<Transaction, Boolean>> it = activeWriteTransactions.entrySet()
                    .iterator();
            boolean active = false;
            while (it.hasNext()) {
                Transaction owner = it.next().getKey();
                boolean entryActive;
                try {
                    entryActive = owner != null && !owner.isClosed();
                } catch (RuntimeException e) {
                    entryActive = false;
                }
                if (!entryActive) {
                    it.remove();
                    continue;
                }
                active = true;
            }
            return active;
        }
    }

    @Override
    public boolean hasUnfinalizingWriteTransaction(ServerSession session) {
        if (primaryIndex == null || primaryIndex.isClosed()) {
            return false;
        }
        Transaction current = session == null ? null : session.peekTransaction();
        synchronized (activeWriteTransactions) {
            if (activeWriteTransactions.isEmpty()) {
                return false;
            }
            Iterator<Map.Entry<Transaction, Boolean>> it = activeWriteTransactions.entrySet()
                    .iterator();
            while (it.hasNext()) {
                Transaction owner = it.next().getKey();
                if (owner == null) {
                    it.remove();
                    continue;
                }
                try {
                    if (owner.isClosed()) {
                        it.remove();
                        continue;
                    }
                    if (owner == current) {
                        continue;
                    }
                    int status = owner.getStatus(-1);
                    if (status != 0 || owner.getCommitTimestamp() > 0) {
                        // Published commit timestamp (ul.commit not finalized
                        // yet), committed finalize phase, or rollback
                        // compensation: DDL rekey must wait for completion.
                        return true;
                    }
                } catch (RuntimeException e) {
                    it.remove();
                }
            }
            return false;
        }
    }

    private void bumpIndexStateVersion() {
        if (database != null) {
            lastModificationId = database.getNextModificationDataId();
            database.getNextModificationMetaId();
        }
    }

    @Override
    public void addPendingStandardIndexReconcile(Index index) {
        if (index == null) {
            return;
        }
        synchronized (pendingIndexReconcileLock) {
            if (!pendingIndexReconcile.contains(index)) {
                pendingIndexReconcile.add(index);
            }
        }
        bumpIndexStateVersion();
    }

    @Override
    public void markPendingStandardIndexReconcileFailure(Index index, RuntimeException error) {
        if (index == null || error == null) {
            return;
        }
        synchronized (pendingIndexReconcileLock) {
            if (index.isClosed() || index.isInvalid()) {
                return;
            }
            if (!indexes.contains(index) && !addingIndexes.contains(index)) {
                return;
            }
            reconcileErrors.put(index, error);
            pendingIndexReconcile.remove(index);
        }
        bumpIndexStateVersion();
    }

    private void recordReconcileError(Index index, RuntimeException error) {
        if (index == null || index.isClosed() || index.isInvalid() || !indexes.contains(index)) {
            return;
        }
        synchronized (pendingIndexReconcileLock) {
            reconcileErrors.put(index, error);
        }
        bumpIndexStateVersion();
    }

    private void clearReconcileError(Index index) {
        synchronized (pendingIndexReconcileLock) {
            reconcileErrors.remove(index);
        }
        bumpIndexStateVersion();
    }

    @Override
    public boolean isPendingStandardIndexReconcileError(Throwable error) {
        if (error == null) {
            return false;
        }
        synchronized (pendingIndexReconcileLock) {
            for (RuntimeException e : reconcileErrors.values()) {
                if (e == error || e.equals(error)) {
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public ArrayList<Transaction> snapshotActiveWriteTransactions() {
        ArrayList<Transaction> result = new ArrayList<>();
        synchronized (activeWriteTransactions) {
            Iterator<Map.Entry<Transaction, Boolean>> it = activeWriteTransactions.entrySet()
                    .iterator();
            while (it.hasNext()) {
                Transaction owner = it.next().getKey();
                boolean active;
                try {
                    active = owner != null && !owner.isClosed();
                } catch (RuntimeException e) {
                    active = false;
                }
                if (!active) {
                    it.remove();
                } else {
                    result.add(owner);
                }
            }
        }
        return result;
    }

    @Override
    public boolean hasActiveWriterChanges(ServerSession session,
            ArrayList<Transaction> initialWriters) {
        // Only writers that already existed when this index's build started
        // can have DML that bypassed the newly registered index. Writers that
        // started afterwards update the index themselves and must not force a
        // pending reconcile (which would fail-closed their own continuous DML).
        return initialWriters != null && !initialWriters.isEmpty();
    }

    @Override
    protected void reconcilePendingStandardIndexes() {
        if (Boolean.TRUE.equals(RECONCILING_STANDARD_INDEXES.get())) {
            return;
        }
        // Never enter the reconcile lock while holding the table layout
        // publish/write lock: reconcile's scan itself needs the layout write
        // lock, so the reverse order would deadlock.
        if (isHoldingLayoutLock()) {
            return;
        }
        standardIndexReconcileLock.lock();
        try {
            if (Boolean.TRUE.equals(RECONCILING_STANDARD_INDEXES.get())) {
                return;
            }
            if (isHoldingLayoutLock()) {
                return;
            }
            ArrayList<Index> pending;
            synchronized (pendingIndexReconcileLock) {
                if (pendingIndexReconcile.isEmpty()) {
                    return;
                }
                pending = new ArrayList<>(pendingIndexReconcile);
            }
            // Serialize reconcile with the DML check->register admission
            // window. DML only takes the read lock for the short
            // registerActiveWriteTransaction step, so once the write lock is
            // held no writer can register between the active-writer check and
            // clear()/scan.
            standardIndexAdmissionLock.writeLock().lock();
            try {
                if (hasAnyActiveWriteTransaction(null)) {
                    return;
                }
                RECONCILING_STANDARD_INDEXES.set(Boolean.TRUE);
                try {
                    for (int i = 0; i < pending.size(); i++) {
                        Index index = pending.get(i);
                        if (index == null || index.isClosed() || index.isInvalid()) {
                            synchronized (pendingIndexReconcileLock) {
                                pendingIndexReconcile.remove(index);
                                reconcileErrors.remove(index);
                            }
                            continue;
                        }
                        if (!indexes.contains(index)) {
                            // The index was detached by an uncommitted DROP
                            // INDEX. Rollback will restore it; keep the pending
                            // reconcile and fail-closed until the DROP commits
                            // (finishDroppedIndex clears it) or rolls back.
                            return;
                        }
                        if (hasAnyActiveWriteTransaction(null)) {
                            return;
                        }
                        if (!(index instanceof StandardSecondaryIndex)) {
                            synchronized (pendingIndexReconcileLock) {
                                pendingIndexReconcile.remove(index);
                            }
                            continue;
                        }
                        StandardSecondaryIndex si = (StandardSecondaryIndex) index;
                        si.setBuilding(true);
                        Throwable[] error = new Throwable[1];
                        try {
                            si.getStorageMap().clear();
                            ServerSession fast = createLayoutRestoreCleanupSession(database);
                            if (fast == null) {
                                return;
                            }
                            fast.setFastPath(true);
                            try {
                                Index scan = getScanIndex(fast);
                                com.lealone.db.index.Cursor cursor = scan.find(fast, null, null);
                                while (cursor.next()) {
                                    Row row = cursor.get();
                                    if (row == null || row.getColumns() == null) {
                                        continue;
                                    }
                                    si.add(fast, row, ar -> {
                                        if (ar.isSucceeded()) {
                                            Integer result = ar.getResult();
                                            if (result != null
                                                    && result == Transaction.OPERATION_DATA_DUPLICATE) {
                                                error[0] = DbException.get(ErrorCode.DUPLICATE_KEY_1,
                                                        si.getName());
                                            }
                                        } else {
                                            error[0] = ar.getCause();
                                        }
                                    });
                                    if (error[0] != null) {
                                        break;
                                    }
                                }
                            } finally {
                                closeLayoutRestoreCleanupSession(fast, false);
                            }
                        } finally {
                            si.setBuilding(false);
                        }
                        if (error[0] != null) {
                            DbException cause = DbException.convert(error[0]);
                            if (cause.getErrorCode() == ErrorCode.DUPLICATE_KEY_1) {
                                // The table now contains duplicate keys for
                                // this unique index (introduced by a writer
                                // that committed after the online build). Keep
                                // the index metadata and fail data access
                                // loudly until the user drops the index. Clear
                                // the partially built map so a restart forces a
                                // fresh rebuild instead of trusting a partial
                                // unique index.
                                try {
                                    si.getStorageMap().clear();
                                } catch (Throwable ignore) {
                                }
                                if (!index.isClosed() && !index.isInvalid()
                                        && indexes.contains(index)) {
                                    synchronized (pendingIndexReconcileLock) {
                                        reconcileErrors.put(index, cause);
                                        pendingIndexReconcile.remove(index);
                                    }
                                    bumpIndexStateVersion();
                                }
                                continue;
                            }
                            // Transient errors keep the index pending and
                            // fail-closed until a retry succeeds.
                            recordReconcileError(index, cause);
                            return;
                        }
                        si.writeBuildCompletionMarker();
                        synchronized (pendingIndexReconcileLock) {
                            pendingIndexReconcile.remove(index);
                            reconcileErrors.remove(index);
                        }
                        bumpIndexStateVersion();
                    }
                } finally {
                    RECONCILING_STANDARD_INDEXES.set(Boolean.FALSE);
                }
            } finally {
                standardIndexAdmissionLock.writeLock().unlock();
            }
        } finally {
            standardIndexReconcileLock.unlock();
        }
    }

    @Override
    protected void checkPendingStandardIndexReconcileError() {
        if (Boolean.TRUE.equals(RECONCILING_STANDARD_INDEXES.get())) {
            return;
        }
        synchronized (pendingIndexReconcileLock) {
            if (reconcileErrors.isEmpty()) {
                return;
            }
            throw reconcileErrors.values().iterator().next();
        }
    }

    @Override
    public void checkIndexAccessGate() {
        if (getSchema() != null && "INFORMATION_SCHEMA".equals(getSchema().getName())) {
            // Internal metadata/history scans must never recursively trigger
            // table layout or online-index reconciliation.
            return;
        }
        checkLayoutAvailable();
        throwIfPendingReconcileActive(null);
    }

    private void throwIfPendingReconcileActive(ServerSession session) {
        if (Boolean.TRUE.equals(RECONCILING_STANDARD_INDEXES.get())) {
            return;
        }
        boolean pending;
        synchronized (pendingIndexReconcileLock) {
            pending = !pendingIndexReconcile.isEmpty();
        }
        if (pending) {
            throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                    "table " + getName() + " (pending standard index reconcile)",
                    "standard index reconcile is pending on table " + getName());
        }
    }

    private void registerActiveWriteTransaction(ServerSession session) {
        if (session == null) {
            return;
        }
        Transaction transaction;
        try {
            transaction = session.peekTransaction();
        } catch (RuntimeException e) {
            return;
        }
        if (!isActiveUncommittedTransaction(transaction)) {
            return;
        }
        synchronized (activeWriteTransactions) {
            activeWriteTransactions.put(transaction, Boolean.TRUE);
            if (activeWriteTransactions.size() > 64) {
                    Iterator<Map.Entry<Transaction, Boolean>> it = activeWriteTransactions.entrySet()
                            .iterator();
                    while (it.hasNext()) {
                        Transaction owner = it.next().getKey();
                        try {
                            if (owner == null || owner.isClosed()) {
                                it.remove();
                            }
                        } catch (RuntimeException e) {
                            it.remove();
                    }
                }
            }
        }
    }

    @Override
    public void repair(ServerSession session) {
        lastModificationId = database.getNextModificationDataId();
        flushIndexOperations();
        primaryIndex.repair(session);
        for (Index index : indexes) {
            if (index instanceof StandardSecondaryIndex) {
                ((StandardSecondaryIndex) index).getDataMap().repair();
            }
        }
    }

    @Override
    public void recover() {
        ArrayList<StorageMap<?, ?>> indexMaps = null;
        ArrayList<Index> indexes = this.indexes;
        int size = indexes.size();
        if (size > 1) {
            indexMaps = new ArrayList<>(size - 1);
            for (Index index : indexes) {
                if (index instanceof StandardSecondaryIndex) {
                    indexMaps.add(((StandardSecondaryIndex) index).getDataMap().getRawMap());
                }
            }
        }
        TransactionEngine transactionEngine = database.getTransactionEngine();
        transactionEngine.recover(primaryIndex.getDataMap().getRawMap(), indexMaps);
        loadDurableRowMetaVersions(database.getSystemSession());
    }

    @Override
    public void checkSupportAlter() {
        // ok
    }

    @Override
    public void checkRename() {
        // ok
    }

    @Override
    public TableType getTableType() {
        return TableType.STANDARD_TABLE;
    }

    @Override
    public StandardPrimaryIndex getScanIndex(ServerSession session) {
        if (!isExecutingPendingStandardIndexRepair()) {
            retryPendingLayoutRestore(session);
            if (!isExecutingPendingLayoutRestore()) {
                retryPendingStandardIndexRepairIfAny();
                throwIfPendingStandardIndexRepair();
            }
        }
        checkLayoutAvailable();
        throwIfPendingReconcileActive(session);
        return primaryIndex;
    }

    @Override
    public ArrayList<Index> getIndexesForData() {
        ArrayList<Index> result = super.getIndexesForData();
        throwIfPendingReconcileActive(null);
        return result;
    }

    @Override
    protected StorageMap<?, ?> getRawPrimaryStorageMapForRowMetaCheck() {
        StandardPrimaryIndex index = primaryIndex;
        return index == null ? null : index.getDataMap().getRawMap();
    }

    public boolean isMainIndexColumn(Column column) {
        return column != null && primaryIndex != null
                && primaryIndex.getMainIndexColumn() == column.getColumnId();
    }

    @Override
    public ArrayList<Index> getIndexes() {
        // Metadata enumeration (INFORMATION_SCHEMA.INDEXES, DROP TABLE
        // cleanup) must still work when a table is marked layout-unavailable;
        // data access paths (getScanIndex/getRow/filter execution) enforce
        // checkLayoutAvailable so queries against the table fail loudly.
        retryPendingStandardIndexRepairIfAny();
        return indexes;
    }

    @Override
    public long getMaxDataModificationId() {
        return lastModificationId;
    }

    @Override
    public boolean containsLargeObject() {
        return largeObjectColumns != null;
    }

    @Override
    public boolean containsIndex() {
        return indexesSync.size() + indexesAsync.size() > 1;
    }

    @Override
    public boolean isDeterministic() {
        return true;
    }

    @Override
    public boolean canGetRowCount() {
        return true;
    }

    @Override
    public long getRowCount(ServerSession session) {
        return primaryIndex.getRowCount(session);
    }

    @Override
    public long getRowCountApproximation() {
        return primaryIndex.getRowCountApproximation();
    }

    @Override
    public boolean canDrop() {
        return true;
    }

    private volatile boolean deferIndexDestroyOnDrop;
    private volatile boolean deferredDropCleanupPending;
    private volatile ArrayList<Index> deferredDropIndexes;
    private volatile ArrayList<Long> deferredDropIndexTokens;
    private volatile int deferredMainIndexColumn = -1;
    private volatile Table[] deferredDropRelatedTables;
    private volatile Transaction deferredDropOwnerTxn;
    private final Object deferredDropCleanupLock = new Object();
    private boolean deferredDropCleanupScheduled;
    private boolean deferredDropCleanupRunning;
    private volatile long deferredDropTableToken;

    @Override
    public boolean deferIndexDestroyOnDrop() {
        return deferIndexDestroyOnDrop;
    }

    @Override
    public void removeChildrenAndResources(ServerSession session, DbObjectLock lock) {
        if (session != null && lock != null && (!isTemporary() || isGlobalTemporary())) {
            removeChildrenAndResourcesDeferred(session, lock);
            return;
        }
        // 先关闭并flush异步索引操作器，此时索引map还都有效；
        // 后面会删除索引map，不能再让IndexOperator.close去flush已经关闭的map
        deleteAlterHistoryOnTableRemoval(session);
        clearRowMetaVersions();
        clearAlterHistoryCache();
        closeIndexOperators();
        if (containsLargeObject()) {
            if (dataHandler.isTableLobStorage()) {
                getDatabase().getTransactionEngine().removeGcTask((GcTask) dataHandler.getLobStorage());
                dataHandler.getLobStorage().close();
            } else {
                dataHandler.getLobStorage().removeAllForTable(getId());
            }
        }
        super.removeChildrenAndResources(session, lock);
        // go backwards because database.removeIndex will
        // call table.removeIndex
        while (indexes.size() > 1) {
            Index index = indexes.get(1);
            if (index.getName() != null) {
                schema.remove(session, index, lock);
            }
            // needed for session temporary indexes
            indexes = copyOnRemove(indexes, index);
            indexesSync = copyOnRemove(indexesSync, index);
            indexesAsync = copyOnRemove(indexesAsync, index);
        }
        if (SysProperties.CHECK) {
            for (SchemaObject obj : database.getAllSchemaObjectsForDdl(session,
                    DbObjectType.INDEX)) {
                Index index = (Index) obj;
                if (index.getTable() == this) {
                    DbException.throwInternalError("index not dropped: " + index.getName());
                }
            }
        }
        primaryIndex.remove(session);
        close(session);
    }

    /**
     * Transactional DROP TABLE: perform all schema/meta removals
     * transactionally but keep the table's row/index maps and child lists
     * alive until the drop commits and no RR snapshot references the table
     * anymore. Rollback restores the in-memory lists/flags from snapshots.
     */
    private void removeChildrenAndResourcesDeferred(ServerSession session, DbObjectLock lock) {
        boolean publishLocked = false;
        Table[] relatedTables = getDropRelatedTables(session);
        try {
            // Serialize the destructive detach with active statements and
            // reject/wait for uncommitted writers before removing indexes/maps.
            // Acquire all tables whose constraint-owned indexes may be dropped
            // in deterministic id order to avoid multi-table DDL deadlocks.
            acquireLayoutPublishForDdl(session, "DROP TABLE", relatedTables);
            publishLocked = true;
            final Object indexState = snapshotIndexState();
            final ChildState childState = snapshotChildState();
            final int oldMainIndex = primaryIndex == null ? -1 : primaryIndex.getMainIndexColumn();
            final ArrayList<Index> capturedIndexes = new ArrayList<>(indexes);
            final ArrayList<Long> capturedIndexTokens = new ArrayList<>(indexes.size());
            for (int i = 0; i < indexes.size(); i++) {
                Index capturedIndex = indexes.get(i);
                capturedIndexTokens.add(Long.valueOf(capturedIndex != null
                        && capturedIndex.getId() > 0
                                ? database.getObjectIdToken(capturedIndex.getId())
                                : 0L));
            }
            final ArrayList<IndexOperator> capturedOperators = new ArrayList<>(indexOperators);
            final int tableId = getId();
            final long tableToken = database.getObjectIdToken(tableId);
            final boolean hadLargeObject = containsLargeObject();
            final DataHandler lobHandler = dataHandler;
            final Table[] capturedRelated = relatedTables;
            final HashMap<Table, ConstraintListSnapshot> relatedConstraintSnapshots = new HashMap<>();
            final HashMap<Constraint, Object> relatedIndexOwnership = new HashMap<>();
            for (int i = 0; i < capturedRelated.length; i++) {
                Table related = capturedRelated[i];
                if (related != null && !relatedConstraintSnapshots.containsKey(related)) {
                    relatedConstraintSnapshots.put(related, related.snapshotConstraints());
                    snapshotConstraintOwnership(relatedIndexOwnership, related);
                }
            }
            final Transaction ownerTxn = session.getTransaction();
            long tid = ownerTxn.getTransactionId();
            // Gate all tables whose constraint lists/owned indexes are mutated
            // by this DROP TABLE until commit/rollback.
            for (int i = 0; i < capturedRelated.length; i++) {
                Table related = capturedRelated[i];
                if (related != null) {
                    related.markDropInProgress(ownerTxn);
                }
            }
            addDdlAction(session, lock, () -> {
                RuntimeException failure = null;
                try {
                    restoreIndexState(indexState);
                    restoreChildState(childState);
                    for (Map.Entry<Table, ConstraintListSnapshot> entry : relatedConstraintSnapshots
                            .entrySet()) {
                        try {
                            entry.getKey().restoreConstraints(entry.getValue());
                        } catch (RuntimeException e) {
                            if (failure == null) {
                                failure = e;
                            } else {
                                failure.addSuppressed(e);
                            }
                        }
                    }
                    for (Map.Entry<Constraint, Object> entry : relatedIndexOwnership
                            .entrySet()) {
                        try {
                            entry.getKey().restoreIndexOwnership(entry.getValue());
                        } catch (RuntimeException e) {
                            if (failure == null) {
                                failure = e;
                            } else {
                                failure.addSuppressed(e);
                            }
                        }
                    }
                    if (primaryIndex != null) {
                        primaryIndex.setMainIndexColumn(oldMainIndex);
                    }
                } catch (RuntimeException e) {
                    if (failure == null) {
                        failure = e;
                    } else {
                        failure.addSuppressed(e);
                    }
                } finally {
                    alterHistoryCleanupDone = false;
                    try {
                        synchronized (deferredDropCleanupLock) {
                            deferredDropCleanupPending = false;
                            deferredDropIndexes = null;
                            deferredDropIndexTokens = null;
                            deferredDropRelatedTables = null;
                            deferredDropOwnerTxn = null;
                        }
                        clearDropInProgress(ownerTxn);
                        for (int i = 0; i < capturedRelated.length; i++) {
                            Table related = capturedRelated[i];
                            if (related != null) {
                                try {
                                    related.clearDropInProgress(ownerTxn);
                                } catch (RuntimeException e) {
                                    if (failure == null) {
                                        failure = e;
                                    } else {
                                        failure.addSuppressed(e);
                                    }
                                }
                            }
                        }
                    } catch (RuntimeException e) {
                        if (failure == null) {
                            failure = e;
                        } else {
                            failure.addSuppressed(e);
                        }
                    }
                    indexOperators.clear();
                    indexOperators.addAll(capturedOperators);
                    setModified();
                }
                if (failure != null) {
                    throw failure;
                }
            }, () -> {
                // The drop committed: release every gate owner this DDL added
                // (full gate dominates until the deferred map cleanup runs).
                RuntimeException failure = null;
                try {
                    clearDropInProgress(ownerTxn);
                    for (int i = 0; i < capturedRelated.length; i++) {
                        Table related = capturedRelated[i];
                        if (related != null) {
                            related.clearDropInProgress(ownerTxn);
                        }
                    }
                } catch (RuntimeException e) {
                    failure = e;
                } finally {
                    setModified();
                }
                if (failure != null) {
                    throw failure;
                }
            });
            synchronized (deferredDropCleanupLock) {
                deferredDropCleanupPending = true;
                deferredDropCleanupScheduled = false;
                deferredDropCleanupRunning = false;
                deferredDropIndexes = capturedIndexes;
                deferredDropIndexTokens = capturedIndexTokens;
                deferredDropRelatedTables = capturedRelated;
                deferredDropOwnerTxn = ownerTxn;
            }
            deferredMainIndexColumn = oldMainIndex;
            deferIndexDestroyOnDrop = true;
            try {
                deleteAlterHistoryOnTableRemoval(session);
                alterHistoryCleanupDone = true;
                // Keep LOB storage and rowMetaVersions cache intact until
                // invalidate(): a rolled back DROP TABLE must not lose data.
                super.removeChildrenAndResources(session, lock);
                while (indexes.size() > 1) {
                    Index index = indexes.get(1);
                    if (index.getName() != null && !index.isInvalid()) {
                        // Drop non-constraint indexes through the transactional
                        // index-drop path as well: it keeps the index object
                        // id/map reserved until its background resource cleanup
                        // succeeds, so a new index cannot reuse the same
                        // id/map name while the old map is still being closed.
                        dropIndexTransactionally(session, index, lock);
                    }
                    indexes = copyOnRemove(indexes, index);
                    indexesSync = copyOnRemove(indexesSync, index);
                    indexesAsync = copyOnRemove(indexesAsync, index);
                }
                if (SysProperties.CHECK) {
                    for (SchemaObject obj : database.getAllSchemaObjectsForDdl(session,
                            DbObjectType.INDEX)) {
                        Index index = (Index) obj;
                        if (index.getTable() == this) {
                            DbException.throwInternalError("index not dropped: " + index.getName());
                        }
                    }
                }
            } finally {
                deferIndexDestroyOnDrop = false;
            }
            // NOTE: primary index map, index operators and LOB storage are closed
            // in invalidate() once TDO confirms no snapshot/active transaction
            // references this table anymore.
            deferredDropTableId = tableId;
            deferredDropTableToken = tableToken;
            deferredDropHadLargeObject = hadLargeObject;
            deferredDropLobHandler = lobHandler;
        } catch (RuntimeException e) {
            alterHistoryCleanupDone = false;
            if (publishLocked) {
                try {
                    clearDropInProgress(session.getTransaction());
                    for (int i = 0; i < relatedTables.length; i++) {
                        Table related = relatedTables[i];
                        if (related != null) {
                            related.clearDropInProgress(session.getTransaction());
                        }
                    }
                } finally {
                    synchronized (deferredDropCleanupLock) {
                        deferredDropCleanupPending = false;
                        deferredDropIndexes = null;
                        deferredDropIndexTokens = null;
                        deferredDropRelatedTables = null;
                        deferredDropOwnerTxn = null;
                    }
                }
            }
            throw e;
        } finally {
            if (publishLocked) {
                unlockLayoutPublish(relatedTables);
            }
        }
    }

    private volatile int deferredDropTableId = -1;
    private volatile boolean deferredDropHadLargeObject;
    private volatile DataHandler deferredDropLobHandler;
    private volatile boolean alterHistoryCleanupDone;

    private void deleteAlterHistoryOnTableRemoval(ServerSession session) {
        Database db = database;
        int tableId = getId();
        if (db == null || tableId <= 0 || isTemporary()) {
            return;
        }
        TableAlterHistory history = db.getTableAlterHistory();
        if (history == null || !history.isReady() || history.isHistoryTable(this)) {
            return;
        }
        if (session != null) {
            history.deleteRecords(session, tableId);
        } else if (!history.deleteRecordsForCleanup(db, tableId,
                (deferredDropTableId == tableId && deferredDropTableToken != 0L)
                        ? deferredDropTableToken
                        : db.getObjectIdToken(tableId))) {
            // This cleanup may run inside a lock/unlock handler of the very
            // transaction that still owns the history row's RowLock (which is
            // released after the handler returns). Waiting here would deadlock
            // the invalidating thread and block cleanup of other tables.
            history.scheduleDeleteRecordsForCleanup(db, tableId);
        }
        alterHistoryCleanupDone = true;
    }

    private boolean deleteAlterHistoryForCleanup(Database db, int tableId) {
        if (db == null || tableId <= 0 || isTemporary() || alterHistoryCleanupDone) {
            return true;
        }
        TableAlterHistory history = db.getTableAlterHistory();
        if (history == null || !history.isReady() || history.isHistoryTable(this)) {
            alterHistoryCleanupDone = true;
            return true;
        }
        long expectedToken = (deferredDropTableId == tableId && deferredDropTableToken != 0L)
                ? deferredDropTableToken
                : db.getObjectIdToken(tableId);
        boolean ok = history.deleteRecordsForCleanup(db, tableId, expectedToken);
        if (!ok) {
            history.scheduleDeleteRecordsForCleanup(db, tableId);
        }
        alterHistoryCleanupDone = true;
        return true;
    }

    @Override
    public void invalidate() {
        if (deferredDropCleanupPending) {
            // Never block the invalidating thread (TDO Actions.run, prepare
            // or an active writer) on the layout publish gate: keep the
            // object alive/in maps and let the deferred cleanup retry on an
            // independent thread until it succeeds, then invalidate here.
            // The caller (Schema/Database removeInternal) already cleared the
            // object id before calling invalidate(); re-reserve it until cleanup
            // finishes so a new table cannot reuse the same id/map names while
            // the old storage maps are still being destroyed.
            Database db = database;
            int tableId = getId();
            if (db != null && tableId > 0) {
                DbObject owner = db.getObjectIdOwner(tableId);
                long currentToken = db.getObjectIdToken(tableId);
                boolean newGeneration = (owner != null && owner != this
                        && !owner.isInvalid())
                        || (deferredDropTableToken != 0L
                                && currentToken != deferredDropTableToken)
                        || (deferredDropTableToken == 0L
                                && db.isObjectIdEnabled(tableId) && currentToken != 0L);
                if (!newGeneration) {
                    String sql = null;
                    try {
                        sql = getCreateSQL();
                    } catch (RuntimeException ignore) {
                    }
                    db.scheduleOrphanMetaRowRemoval(tableId, DbObjectType.TABLE_OR_VIEW, sql,
                            false, this, null);
                }
            }
            // Fast path: if the table is already quiescent (no active
            // statement leases/writers/prepares and no competing publisher),
            // acquire the publish gate non-blockingly and finish cleanup +
            // invalidation right here so TDO/gc callers observe completion
            // immediately. If anything is busy, never block on the TDO/prepare
            // thread: defer to the background retry queue below.
            boolean cleaned = false;
            try {
                cleaned = runDeferredDropCleanup(true);
            } catch (Throwable ignore) {
                cleaned = false;
            }
            if (cleaned) {
                return;
            }
            scheduleDeferredDropCleanup();
            return;
        }
        Database db = database;
        int tableId = getId();
        if (db != null && tableId > 0 && !isTemporary() && !alterHistoryCleanupDone) {
            deleteAlterHistoryForCleanup(db, tableId);
        }
        clearAlterHistoryCache();
        clearRowMetaVersions();
        super.invalidate();
    }

    private void scheduleDeferredDropCleanup() {
        synchronized (deferredDropCleanupLock) {
            if (!deferredDropCleanupPending || deferredDropCleanupScheduled) {
                return;
            }
            deferredDropCleanupScheduled = true;
        }
        scheduleDeferredCleanup(() -> runDeferredDropCleanup(false));
    }

    private boolean runDeferredDropCleanup(boolean noWait) {
        synchronized (deferredDropCleanupLock) {
            if (!deferredDropCleanupPending) {
                deferredDropCleanupScheduled = false;
                return true;
            }
            if (deferredDropCleanupRunning) {
                return false;
            }
            deferredDropCleanupRunning = true;
        }
        boolean cleaned = false;
        try {
            cleaned = performDeferredDropCleanup(noWait);
        } catch (Throwable t) {
            cleaned = false;
        }
        int tableId = -1;
        long tableToken = 0L;
        synchronized (deferredDropCleanupLock) {
            deferredDropCleanupRunning = false;
            if (cleaned) {
                deferredDropCleanupScheduled = false;
                deferredDropCleanupPending = false;
                deferredDropIndexes = null;
                deferredDropIndexTokens = null;
                deferredDropRelatedTables = null;
                deferredDropOwnerTxn = null;
                tableId = deferredDropTableId;
                tableToken = deferredDropTableToken;
                deferredDropTableToken = 0L;
                deferredDropLobHandler = null;
                deferredDropTableId = -1;
            }
        }
        if (cleaned) {
            Database db = database;
            if (db != null) {
                try {
                    db.flushOrphanMetaRows();
                } catch (RuntimeException ignore) {
                }
            }
            if (!isInvalid()) {
                // Mirror DbObjectBase.invalidate() without bumping the global
                // modification meta id from the cleanup thread: the DROP DDL
                // commit already advanced it, and an async bump would
                // spuriously invalidate unrelated prepared statements/results.
                database = null;
                id = -1;
                name = null;
            }
            if (db != null && tableId > 0) {
                try {
                    db.clearObjectId(tableId, this, tableToken);
                } catch (RuntimeException ignore) {
                }
            }
            return true;
        }
        return false;
    }

    private boolean isPrimaryIndexMapSharedWithNewOwner(Database db, int tableId) {
        if (db == null || tableId <= 0) {
            return false;
        }
        DbObject owner = db.getObjectIdOwner(tableId);
        if (owner == this) {
            return false;
        }
        if (!(owner instanceof StandardTable)) {
            // New table still being allocated/registered: be conservative and
            // never destroy the table-id map that the new generation may use.
            return true;
        }
        StandardTable other = (StandardTable) owner;
        StorageMap<?, ?> myMap = primaryIndex != null && primaryIndex.getDataMap() != null
                ? primaryIndex.getDataMap().getRawMap()
                : null;
        StorageMap<?, ?> otherMap = other.primaryIndex != null
                && other.primaryIndex.getDataMap() != null
                        ? other.primaryIndex.getDataMap().getRawMap()
                        : null;
        return myMap != null && myMap == otherMap;
    }

    private boolean performDeferredDropCleanup(boolean noWait) {
        boolean publishLocked = false;
        try {
            if (noWait) {
                if (!tryLockLayoutPublishNoWait(null)) {
                    return false;
                }
                publishLocked = true;
            } else {
                try {
                    lockLayoutPublish(null);
                    publishLocked = true;
                } catch (RuntimeException e) {
                    // Keep the maps alive and retry later instead of closing
                    // them while an active statement still holds a layout
                    // lease.
                    return false;
                }
            }
            if (hasActiveWriteTransaction(null)) {
                return false;
            }
        } catch (Throwable t) {
            return false;
        } finally {
            if (publishLocked) {
                try {
                    unlockLayoutPublish();
                } catch (RuntimeException ignore) {
                }
            }
        }
        // Resource/operator cleanup runs after releasing the publish gate:
        // IndexOperator.close() closes its session and takes the Database
        // monitor, while a concurrent session creation holds the Database
        // monitor and waits for pendingLayoutPublishes/prepare gate (ABBA
        // deadlock if the publish gate were held here). The gate was already
        // held while draining active statement leases/prepares and checking
        // for uncommitted writers.
        try {
            Transaction ownerTxn = deferredDropOwnerTxn;
            clearDropInProgress(ownerTxn);
            Table[] related = deferredDropRelatedTables;
            if (related != null) {
                for (int i = 0; i < related.length; i++) {
                    Table t = related[i];
                    if (t != null) {
                        t.clearDropInProgress(ownerTxn);
                    }
                }
            }
            ArrayList<Index> captured = deferredDropIndexes;
            ArrayList<Long> capturedTokens = deferredDropIndexTokens;
            int tableId = deferredDropTableId;
            Database cleanupDb = database;
            boolean idReallocated = tableId > 0 && cleanupDb != null
                    && cleanupDb.isObjectIdEnabled(tableId)
                    && (deferredDropTableToken == 0L
                            || cleanupDb.getObjectIdToken(tableId) != deferredDropTableToken);
            boolean hadLargeObject = deferredDropHadLargeObject;
            DataHandler lobHandler = deferredDropLobHandler;
            if (idReallocated) {
                // The table id now belongs to a new generation (same storage
                // map names for the table id). Destroy only resources proven
                // to belong to the old object; never close/remove maps or
                // LOB/dataHandler state that the new generation may share.
                DbObject newOwner = cleanupDb.getObjectIdOwner(tableId);
                if (newOwner == null || newOwner == this) {
                    // The new generation may be between allocateObjectId and
                    // schema registration (map already opened): retry later
                    // instead of either destroying a shared map or marking the
                    // old cleanup complete prematurely.
                    return false;
                }
                try {
                    clearRowMetaVersions();
                } catch (RuntimeException ignore) {
                }
                clearAlterHistoryCache();
                boolean sharedOperator = false;
                if (captured != null) {
                    for (int i = 0; i < captured.size(); i++) {
                        Index index = captured.get(i);
                        if (index == null || index == primaryIndex) {
                            continue;
                        }
                        long oldToken = capturedTokens != null && i < capturedTokens.size()
                                && capturedTokens.get(i) != null
                                        ? capturedTokens.get(i).longValue()
                                        : 0L;
                        int indexId = index.getId();
                        boolean shared = indexId <= 0 || oldToken == 0L
                                || !cleanupDb.isObjectIdEnabled(indexId)
                                || cleanupDb.getObjectIdToken(indexId) != oldToken;
                        if (shared) {
                            if (index.getIndexOperator() != null) {
                                sharedOperator = true;
                            }
                            continue;
                        }
                        cleanupIndexResources(null, index);
                    }
                }
                if (!sharedOperator) {
                    try {
                        closeIndexOperators();
                    } catch (RuntimeException ignore) {
                    }
                }
                boolean newOwnerHasLob = newOwner instanceof Table
                        && ((Table) newOwner).containsLargeObject();
                if (hadLargeObject && lobHandler != null
                        && newOwner instanceof Table && !newOwnerHasLob) {
                    try {
                        if (lobHandler.isTableLobStorage()) {
                            cleanupDb.getTransactionEngine()
                                    .removeGcTask((GcTask) lobHandler.getLobStorage());
                            lobHandler.getLobStorage().close();
                        } else {
                            lobHandler.getLobStorage().removeAllForTable(tableId);
                        }
                    } catch (RuntimeException ignore) {
                    }
                }
                if (!isPrimaryIndexMapSharedWithNewOwner(cleanupDb, tableId)) {
                    if (primaryIndex != null) {
                        try {
                            primaryIndex.remove(null);
                        } catch (RuntimeException ignore) {
                        }
                        try {
                            primaryIndex.close(null);
                        } catch (RuntimeException ignore) {
                        }
                    }
                }
                if (tableId > 0
                        && (lobHandler == null
                                || cleanupDb.getDataHandler(tableId) == lobHandler)) {
                    try {
                        cleanupDb.removeDataHandler(tableId);
                    } catch (RuntimeException ignore) {
                    }
                }
                return true;
            }
            if (tableId > 0 && cleanupDb != null
                    && !deleteAlterHistoryForCleanup(cleanupDb, tableId)) {
                return false;
            }
            try {
                clearRowMetaVersions();
            } catch (RuntimeException ignore) {
            }
            clearAlterHistoryCache();
            try {
                closeIndexOperators();
            } catch (RuntimeException ignore) {
            }
            if (hadLargeObject && lobHandler != null) {
                try {
                    if (lobHandler.isTableLobStorage()) {
                        Database db = database;
                        if (db != null) {
                            db.getTransactionEngine()
                                    .removeGcTask((GcTask) lobHandler.getLobStorage());
                        }
                        lobHandler.getLobStorage().close();
                    } else {
                        lobHandler.getLobStorage().removeAllForTable(tableId);
                    }
                } catch (RuntimeException ignore) {
                }
            }
            if (captured != null) {
                for (int i = 0; i < captured.size(); i++) {
                    Index index = captured.get(i);
                    if (index == null || index == primaryIndex) {
                        continue;
                    }
                    cleanupIndexResources(null, index);
                }
            }
            if (primaryIndex != null) {
                try {
                    primaryIndex.remove(null);
                } catch (RuntimeException ignore) {
                }
                try {
                    primaryIndex.close(null);
                } catch (RuntimeException ignore) {
                }
            }
            if (tableId > 0) {
                Database db = database;
                if (db != null && (lobHandler == null || db.getDataHandler(tableId) == lobHandler)) {
                    try {
                        db.removeDataHandler(tableId);
                    } catch (RuntimeException ignore) {
                    }
                }
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public void removeIndex(Index index) {
        super.removeIndex(index);
        synchronized (pendingIndexReconcileLock) {
            pendingIndexReconcile.remove(index);
        }
        clearReconcileError(index);
        bumpIndexStateVersion();
        indexesSync = copyOnRemove(indexesSync, index);
        indexesAsync = copyOnRemove(indexesAsync, index);
        // DROP INDEX/重建失败清理时同步关闭并移除关联的IndexOperator，
        // 避免留下仍在写已经删除索引的周期任务
        IndexOperator operator = index.getIndexOperator();
        if (operator != null && !deferIndexDestroyOnDrop) {
            index.setIndexOperator(null);
            indexOperators.remove(operator);
            operator.close();
        }
    }

    public static final class IndexState {
        final ArrayList<Index> indexes;
        final ArrayList<Index> indexesSync;
        final ArrayList<Index> indexesAsync;
        final long[] columnIdentities;
        final boolean[] primaryKeyFlags;

        IndexState(ArrayList<Index> indexes, ArrayList<Index> indexesSync,
                ArrayList<Index> indexesAsync, Column[] columns) {
            this.indexes = indexes;
            this.indexesSync = indexesSync;
            this.indexesAsync = indexesAsync;
            this.columnIdentities = new long[columns.length];
            this.primaryKeyFlags = new boolean[columns.length];
            for (int i = 0; i < columns.length; i++) {
                columnIdentities[i] = columns[i].getIdentity();
                primaryKeyFlags[i] = columns[i].isPrimaryKey();
            }
        }
    }

    @Override
    public Object snapshotIndexState() {
        return new IndexState(new ArrayList<>(indexes), new ArrayList<>(indexesSync),
                new ArrayList<>(indexesAsync), getColumns());
    }

    @Override
    public void restoreIndexState(Object state) {
        if (state instanceof IndexState) {
            IndexState s = (IndexState) state;
            indexes = new ArrayList<>(s.indexes);
            indexesSync = new ArrayList<>(s.indexesSync);
            indexesAsync = new ArrayList<>(s.indexesAsync);
            for (int i = 0; i < indexes.size(); i++) {
                Index restored = indexes.get(i);
                if (restored instanceof StandardSecondaryIndex) {
                    StandardSecondaryIndex si = (StandardSecondaryIndex) restored;
                    if (!si.isClosed() && !si.isInvalid() && !si.isBuilding()
                            && si.needRebuild()) {
                        addPendingStandardIndexReconcile(si);
                    }
                }
            }
            // Dropping/adding a primary key in the same transaction can clear
            // primaryKey on columns that belong to the restored original PK.
            for (int i = 0; i < s.columnIdentities.length; i++) {
                Column column = findColumnByIdentity(s.columnIdentities[i]);
                if (column != null) {
                    column.setPrimaryKey(s.primaryKeyFlags[i]);
                }
            }
        }
    }

    @Override
    public void detachIndexForDrop(Index index) {
        indexes = copyOnRemove(indexes, index);
        indexesSync = copyOnRemove(indexesSync, index);
        indexesAsync = copyOnRemove(indexesAsync, index);
    }

    private void cleanupIndexResources(ServerSession session, Index index) {
        IndexOperator operator = index.getIndexOperator();
        if (operator != null) {
            index.setIndexOperator(null);
            indexOperators.remove(operator);
            operator.close();
        }
        try {
            index.remove(null);
        } catch (RuntimeException e) {
            // best effort cleanup after commit/rollback failure
        }
        try {
            index.close(session);
        } catch (RuntimeException e) {
            // best effort cleanup after commit/rollback failure
        }
    }

    private static boolean containsColumn(Index index, Column column) {
        return indexContainsColumn(index, column);
    }

    @Override
    public void clearDroppedIndexColumnFlags(Index index) {
        if (index.getIndexType().isPrimaryKey()) {
            // A primary key dropped and rebuilt in the same transaction
            // commits both changes together. Do not clear primaryKey on a
            // column that is still part of a live primary key index.
            Index livePrimaryKey = null;
            for (Index live : indexes) {
                if (live != index && live.getIndexType().isPrimaryKey()) {
                    livePrimaryKey = live;
                    break;
                }
            }
            for (Column col : index.getColumns()) {
                if (!containsColumn(livePrimaryKey, col)) {
                    col.setPrimaryKey(false);
                }
            }
        }
    }

    @Override
    public void finishDroppedIndex(ServerSession session, Index index) {
        clearDroppedIndexColumnFlags(index);
        synchronized (pendingIndexReconcileLock) {
            pendingIndexReconcile.remove(index);
            reconcileErrors.remove(index);
        }
        bumpIndexStateVersion();
        cleanupIndexResources(session, index);
        // Object id/name release and invalidate() happen after cleanup in
        // Table.finalizeDroppedIndex (and only after any deferred metadata-row
        // removal completes), never here.
    }

    @Override
    public void discardIndexOnRollback(ServerSession session, Index index) {
        if (getIndexes() != null && getIndexes().contains(index)) {
            removeIndex(index);
        }
        cleanupIndexResources(session, index);
    }

    @Override
    public long getDiskSpaceUsed() {
        long sum = 0;
        ArrayList<Index> indexes = this.indexes;
        for (Index i : indexes) {
            sum += i.getDiskSpaceUsed();
        }
        return sum;
    }

    @Override
    public Column getRowIdColumn() {
        if (rowIdColumn == null) {
            rowIdColumn = new Column(Column.ROWID, Value.LONG);
            rowIdColumn.setTable(this, -1);
        }
        return rowIdColumn;
    }

    @Override
    public String toString() {
        return getSQL();
    }

    // 只要组合数据库id和表或索引的id就能得到一个全局唯一的map名了
    public String getMapNameForTable(int id) {
        return getMapName("t", database.getId(), id);
    }

    public String getMapNameForIndex(int id) {
        return getMapName("i", database.getId(), id);
    }

    private static String getMapName(Object... args) {
        StringBuilder name = new StringBuilder();
        for (Object arg : args) {
            if (name.length() > 0)
                name.append(Constants.NAME_SEPARATOR);
            name.append(arg.toString());
        }
        return name.toString();
    }

    private volatile Column[] oldColumns;
    // True between setNewColumns(ADD) and the DDL transaction completing.
    // During ADD COLUMN materialization rows are guaranteed to still carry an
    // older layout, so ambiguous inference must not pick the target ADD layout
    // for them.
    // Bound to the exact version being materialized so a stacked DDL or a
    // finished transaction cannot leave a stale global boolean in effect.
    private volatile int addColumnMaterializationVersion = -1;

    private boolean isAddColumnMaterializationInProgress(int targetVersion) {
        return addColumnMaterializationVersion == targetVersion;
    }

    @Override
    public Column[] getOldColumns() {
        return oldColumns;
    }

    @Override
    public void setNewColumns(Column[] columns) {
        setNewColumns(null, columns);
    }

    @Override
    public void setNewColumns(ServerSession session, Column[] columns) {
        boolean adding = this.columns != null && columns != null
                && columns.length > this.columns.length;
        this.oldColumns = this.columns;
        setColumns(columns, session);
        addColumnMaterializationVersion = adding ? getVersion() + 1 : -1;
    }

    @Override
    public void restoreColumns(Column[] columns) {
        restoreColumns(null, columns);
    }

    @Override
    public void restoreColumns(ServerSession session, Column[] columns) {
        super.restoreColumns(session, columns);
        addColumnMaterializationVersion = -1;
    }

    @Override
    public void completeDdlRollbacks(long transactionId, boolean rollback) {
        super.completeDdlRollbacks(transactionId, rollback);
        addColumnMaterializationVersion = -1;
    }

    @Override
    protected void onDdlActionsCompleted(boolean rollback) {
        addColumnMaterializationVersion = -1;
    }

    @Override
    protected void setColumns(Column[] columns) {
        setColumns(columns, null);
    }

    /**
     * Flush/drain all asynchronous secondary index operators before a layout
     * change rebinds index columns or changes column positions. Pending
     * IndexOperations captured old-layout Value[] arrays; executing them after
     * ADD/DROP/CHANGE TYPE would write keys computed from stale column
     * positions into the rebound index. Any failure aborts the DDL.
     */
    @Override
    public void drainIndexOperatorsForLayoutChange(ServerSession session) {
        drainIndexOperatorsForLayoutChange(session, false);
    }

    @Override
    public void drainIndexOperatorsForLayoutChange(ServerSession session,
            boolean allowUncommittedPending) {
        if (indexOperators.isEmpty() || session == null) {
            return;
        }
        ArrayList<IndexOperator> operators = new ArrayList<>(indexOperators);
        int timeout = session.getLockTimeout();
        long outerDeadline = getCurrentLayoutPublishDeadline();
        long deadline = outerDeadline > 0 ? outerDeadline
                : timeout > 0 ? System.currentTimeMillis() + timeout
                : System.currentTimeMillis();
        boolean interrupted = false;
        try {
            for (int i = 0; i < operators.size(); i++) {
                IndexOperator operator = operators.get(i);
                if (operator == null) {
                    continue;
                }
                while (operator.hasPendingOperations(session)) {
                    if (System.currentTimeMillis() >= deadline) {
                        throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                                "index operator of " + getName(),
                                "pending index operations could not be drained before layout change");
                    }
                    try {
                        operator.flush();
                        if (!operator.drain(session)) {
                            throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                                    "index operator of " + getName(),
                                    "pending index operations could not be drained before layout change");
                        }
                    } catch (RuntimeException e) {
                        if (e == DbObjectLock.LOCKED_EXCEPTION) {
                            // IndexOperator uses LOCKED_EXCEPTION as control
                            // flow when its periodic task holds the operator
                            // lock; convert to a real retryable lock timeout so
                            // DDL callers never swallow it and hang.
                            if (System.currentTimeMillis() >= deadline) {
                                throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                                        "index operator of " + getName(),
                                        "pending index operations could not be drained before layout change");
                            }
                        } else {
                            throw e;
                        }
                    }
                    if (!operator.hasPendingOperations(session)) {
                        break;
                    }
                    // A layout change that keeps every existing column at the
                    // same position/type (for example ADD COLUMN at the end)
                    // leaves old-layout Value[] arrays in uncommitted
                    // IndexOperations positionally compatible; only pending
                    // operations of an active writer remain after drain.
                    if (allowUncommittedPending && operator.hasPendingIndexOperation()
                            && hasActiveWriteTransaction(session)) {
                        break;
                    }
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0) {
                        throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                                "index operator of " + getName(),
                                "pending index operations could not be drained before layout change");
                    }
                    try {
                        Thread.sleep(Math.min(remaining, 5));
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static int findColumnPositionForLayout(Column oldColumn, String oldName,
            Column[] newColumns) {
        if (oldColumn != null) {
            long identity = oldColumn.getIdentity();
            if (identity != 0) {
                for (int i = 0; i < newColumns.length; i++) {
                    if (newColumns[i] != null && newColumns[i].getIdentity() == identity) {
                        return i;
                    }
                }
            }
        }
        String name = oldColumn != null ? oldColumn.getName() : oldName;
        if (name == null) {
            return -1;
        }
        int match = -1;
        for (int i = 0; i < newColumns.length; i++) {
            if (newColumns[i] != null && name.equals(newColumns[i].getName())) {
                if (match >= 0) {
                    return -1;
                }
                match = i;
            }
        }
        return match;
    }

    private boolean layoutCompatibleWithPendingIndexOperations(Column[] oldColumns,
            Column[] newColumns) {
        if (oldColumns == null || newColumns == null) {
            return true;
        }
        ArrayList<Index> currentIndexes = indexes;
        if (currentIndexes == null) {
            return true;
        }
        for (int i = 0; i < currentIndexes.size(); i++) {
            Index index = currentIndexes.get(i);
            if (index == null || index.getIndexOperator() == null || !(index instanceof IndexBase)) {
                continue;
            }
            IndexBase ib = (IndexBase) index;
            int[] oldIds = ib.getColumnIds();
            Column[] oldIndexCols = ib.getColumns();
            IndexColumn[] indexColumns = ib.getIndexColumns();
            if (oldIds == null || oldIndexCols == null || indexColumns == null
                    || oldIds.length != oldIndexCols.length) {
                return false;
            }
            for (int j = 0; j < oldIds.length; j++) {
                Column idxCol = oldIndexCols[j];
                String idxColName = j < indexColumns.length && indexColumns[j] != null
                        ? indexColumns[j].columnName
                        : null;
                // The new column array may contain clones whose columnId has
                // not been assigned yet (Table.setColumns assigns positions
                // after this preprocessing step), so resolve the target
                // position from the array itself rather than prepareRebindColumns.
                int newPos = findColumnPositionForLayout(idxCol, idxColName, newColumns);
                if (newPos < 0 || newPos != oldIds[j] || idxCol == null
                        || newColumns[newPos].getType() != idxCol.getType()) {
                    return false;
                }
            }
        }
        return true;
    }

    @Override
    protected void setColumns(Column[] columns, ServerSession session) {
        boolean allowUncommittedPending = layoutCompatibleWithPendingIndexOperations(this.columns,
                columns);
        drainIndexOperatorsForLayoutChange(session, allowUncommittedPending);
        super.setColumns(columns, session);
        largeObjectColumns = null;
        ArrayList<Column> list = new ArrayList<>(1);
        for (Column col : getColumns()) {
            if (DataType.isLargeObject(col.getType())) {
                list.add(col);
            }
        }
        if (!list.isEmpty()) {
            int size = list.size();
            largeObjectColumns = new int[size];
            for (int i = 0; i < size; i++)
                largeObjectColumns[i] = list.get(i).getColumnId();

            if (useTableLobStorage) {
                dataHandler = new TableDataHandler(this, getMapNameForTable(getId()));
                database.addDataHandler(getId(), dataHandler);
            } else {
                dataHandler = database;
            }
        } else {
            dataHandler = database;
        }
    }

    @Override
    protected RebindPlan prepareRebind(Column[] oldColumns, Column[] newColumns,
            ServerSession session) {
        RebindPlan plan = super.prepareRebind(oldColumns, newColumns, session);
        if (primaryIndex != null && oldColumns != null && newColumns != null) {
            int oldMain = primaryIndex.getMainIndexColumn();
            if (oldMain >= 0 && plan != null) {
                int newMain = -1;
                if (oldMain < oldColumns.length) {
                    long identity = oldColumns[oldMain].getIdentity();
                    for (int i = 0; i < newColumns.length; i++) {
                        if (newColumns[i] != null && newColumns[i].getIdentity() == identity) {
                            switch (newColumns[i].getType()) {
                            case Value.BYTE:
                            case Value.SHORT:
                            case Value.INT:
                            case Value.LONG:
                                newMain = i;
                                break;
                            default:
                                newMain = -1;
                                break;
                            }
                            break;
                        }
                    }
                }
                final int targetMain = newMain;
                plan.appliers.add(() -> primaryIndex.setMainIndexColumn(targetMain));
            }
        }
        return plan;
    }

    public int[] getLargeObjectColumns() {
        return largeObjectColumns;
    }

    @Override
    public DataHandler getDataHandler() {
        return dataHandler;
    }

    public EnumColumn[] getEnumColumns() {
        EnumColumn[] enumColumns = null;
        for (int i = 0, len = columns.length; i < len; i++) {
            if (columns[i].isEnumType()) {
                if (enumColumns == null)
                    enumColumns = new EnumColumn[len];
                enumColumns[i] = (EnumColumn) columns[i];
            }
        }
        return enumColumns;
    }

    private static ArrayList<Index> copyOnAdd(ArrayList<Index> oldIndexes, Index newIndex) {
        ArrayList<Index> newIndexes = new ArrayList<>(oldIndexes.size() + 1);
        newIndexes.addAll(oldIndexes);
        newIndexes.add(newIndex);
        return newIndexes;
    }

    private static ArrayList<Index> copyOnRemove(ArrayList<Index> oldIndexes, Index oldIndex) {
        if (oldIndexes.isEmpty())
            return oldIndexes;
        ArrayList<Index> newIndexes = new ArrayList<>(oldIndexes.size() - 1);
        newIndexes.addAll(oldIndexes);
        newIndexes.remove(oldIndex);
        return newIndexes;
    }

    private static ArrayList<Index> getNewIndexes(ArrayList<Index> oldIndexes,
            ArrayList<Index> currentIndexes) {
        ArrayList<Index> newIndexes = new ArrayList<>(currentIndexes);
        newIndexes.removeAll(oldIndexes);
        return newIndexes;
    }

    @Override
    public Value[] getRowValuesForValidation(ServerSession session, Row row, int targetVersion,
            Column.AlterValidationContext context) {
        return getRowValuesForValidationInternal(session, row, targetVersion, context, true, null);
    }

    @Override
    public Value[] getRowValuesForBuild(ServerSession session, Row row, int targetVersion,
            Column.AlterValidationContext context, BitSet deferredColumns) {
        return getRowValuesForValidationInternal(session, row, targetVersion, context, false,
                deferredColumns);
    }

    @Override
    public boolean materializeRowForBuild(ServerSession session, long rowKey) {
        if (primaryIndex == null || primaryIndex.isClosed()) {
            return false;
        }
        Integer alterDepth = ALTER_ROWS_DEPTH.get();
        if (alterDepth != null && alterDepth.intValue() > 0) {
            // Materialization is already in progress on this thread (for
            // example from updateSecondaryIndexKeys while converting the row);
            // let the outer conversion finish and re-read the row afterwards.
            return false;
        }
        try {
            checkLayoutAvailable();
        } catch (RuntimeException e) {
            return false;
        }
        Row live;
        try {
            @SuppressWarnings("rawtypes")
            StorageMap raw = primaryIndex.getDataMap().getRawMap();
            Object v = raw.get(new Row(rowKey, null));
            if (!(v instanceof Row)) {
                return false;
            }
            live = (Row) v;
        } catch (RuntimeException e) {
            return false;
        }
        Value[] before = live.getColumns();
        if (before == null) {
            return false;
        }
        Lock lock = live.getLock();
        if (lock != null && !lock.isPageLock()) {
            Transaction owner = lock.getTransaction();
            Transaction current = session == null ? null : session.peekTransaction();
            boolean same = owner == null || owner == current
                    || (current != null && owner == current.getParentTransaction())
                    || (owner != null && owner.getParentTransaction() == current);
            if (!same && !owner.isClosed()) {
                // Another transaction (possibly still finalizing its commit)
                // owns the row lock; let it finish and retry later.
                return false;
            }
        }
        alterRowsIfNeeded(session, live, false);
        Value[] after = live.getColumns();
        return after != null && after != before;
    }

    private Value[] getRowValuesForValidationInternal(ServerSession session, Row row,
            int targetVersion, Column.AlterValidationContext context, boolean relocate,
            BitSet deferredColumns) {
        if (row == null) {
            return null;
        }
        // Relocate to the actual leaf before reading the row's layout version:
        // after a page split the old row lock can still point at the split
        // predecessor whose metaVersion was reset, which would replay already
        // applied alter-history records.
        // A visible snapshot copy returned for another active transaction's
        // uncommitted row must NOT be relocated to the live physical row:
        // that would read the uncommitted new value instead of the committed
        // value this transaction is allowed to see.
        boolean snapshotCopy = relocate && isActiveOtherTransactionSnapshotCopy(row, session);
        Row actualRow = relocate && !snapshotCopy ? relocateRow(row) : row;
        Value[] values = actualRow.getColumns();
        if (values == null) {
            values = row.getColumns();
            actualRow = row;
        }
        if (values == null) {
            return null;
        }
        IPageReference actualRef = null;
        int metaVersion;
        boolean evidenceKnown = false;
        int recordedMeta = getRecordedRowMetaVersion(actualRow.getKey());
        Lock snapshotLock = actualRow.getLock();
        if (snapshotCopy || (!relocate && snapshotLock != null && !snapshotLock.isPageLock())) {
            // A visible row snapshot returned for an uncommitted update carries
            // the owner's lock and the old visible columns. Its layout version
            // is the lock's version, not the live page row behind the lock.
            try {
                metaVersion = snapshotLock.getMetaVersion();
            } catch (RuntimeException e) {
                metaVersion = 0;
            }
        } else {
            if (relocate) {
                actualRef = getActualLeafReference(actualRow);
                if (actualRef == null && actualRow != row) {
                    actualRef = getActualLeafReference(row);
                }
            }
            metaVersion = resolveRowMetaVersionForValidation(row, actualRow, actualRef);
            // Per-row recorded physical layout evidence is authoritative when
            // it is known and not newer than the requested target. A page-level
            // metaVersion may have been advanced by a conversion of other rows
            // on the page, while this row was skipped (for example because it
            // was locked by another transaction), so a smaller recorded version
            // must override the page version rather than being ignored.
            if (recordedMeta >= 0 && recordedMeta <= targetVersion) {
                metaVersion = recordedMeta;
                evidenceKnown = true;
            }
        }
        Column[] targetColumns = getColumns();
        int targetColumnCount = targetColumns == null ? 0 : targetColumns.length;
        if (context != null) {
            int contextCount = context.getTargetColumnCount(this);
            if (contextCount > 0) {
                targetColumnCount = contextCount;
            }
        }
        if (!evidenceKnown && metaVersion < targetVersion && isPageLockedRow(actualRow)
                && getExplicitRowMetaVersion(actualRow) < 0
                && (actualRow == row || getExplicitRowMetaVersion(row) < 0)) {
            metaVersion = inferRowMetaVersion(session, values, metaVersion, targetVersion,
                    targetColumnCount);
        } else if (!evidenceKnown && metaVersion >= targetVersion) {
            int verified = inferIfLayoutMismatch(session, values, metaVersion, targetVersion,
                    targetColumnCount);
            if (verified != metaVersion) {
                metaVersion = verified;
            }
        }
        Value[] copy = values.clone();
        boolean[] deferredMarkers = deferredColumns == null ? null : new boolean[copy.length];
        if (metaVersion < targetVersion) {
            ArrayList<TableAlterHistoryRecord> records = getTableAlterHistoryRecords(session,
                    metaVersion, targetVersion);
            boolean deferred = false;
            for (TableAlterHistoryRecord record : records) {
                if (deferredMarkers != null && record.isAddColumn() && deferred) {
                    int pos = record.getAddColumnPosition();
                    int count = record.getAddColumnCount();
                    copy = insertDeferredValues(copy, pos, count);
                    deferredMarkers = insertDeferredMarkers(deferredMarkers, pos, count, true);
                    continue;
                }
                int beforeLen = copy.length;
                Value[] next = record.redoForValidation(session, this, copy, context);
                boolean nowDeferred = context != null && context.isDeferred();
                if (nowDeferred && deferredMarkers == null) {
                    return next;
                }
                if (nowDeferred) {
                    deferred = true;
                    if (record.isAddColumn() && next.length == beforeLen) {
                        int pos = record.getAddColumnPosition();
                        int count = record.getAddColumnCount();
                        copy = insertDeferredValues(next, pos, count);
                        deferredMarkers = insertDeferredMarkers(deferredMarkers, pos, count,
                                true);
                        continue;
                    }
                } else if (deferredMarkers != null) {
                    if (record.isAddColumn()) {
                        deferredMarkers = insertDeferredMarkers(deferredMarkers,
                                record.getAddColumnPosition(), record.getAddColumnCount(), false);
                    } else if (record.isDropColumn()) {
                        deferredMarkers = removeDeferredMarker(deferredMarkers,
                                record.getDropColumnPosition());
                    }
                }
                copy = next;
                if (nowDeferred && record.isAddColumn() && next.length != beforeLen) {
                    // Length changed even though validation reported deferral:
                    // conservatively mark the added slots deferred.
                    int delta = next.length - beforeLen;
                    if (delta > 0) {
                        deferredMarkers = insertDeferredMarkers(deferredMarkers,
                                record.getAddColumnPosition(), delta, true);
                    }
                }
            }
        }
        if (deferredColumns != null && deferredMarkers != null) {
            for (int i = 0; i < deferredMarkers.length && i < copy.length; i++) {
                if (deferredMarkers[i]) {
                    deferredColumns.set(i);
                }
            }
        }
        return copy;
    }

    private static Value[] insertDeferredValues(Value[] values, int pos, int count) {
        if (count <= 0) {
            return values;
        }
        int p = pos;
        if (p < 0) {
            p = 0;
        } else if (p > values.length) {
            p = values.length;
        }
        Value[] result = new Value[values.length + count];
        System.arraycopy(values, 0, result, 0, p);
        for (int i = 0; i < count; i++) {
            result[p + i] = com.lealone.db.value.ValueNull.INSTANCE;
        }
        System.arraycopy(values, p, result, p + count, values.length - p);
        return result;
    }

    private static boolean[] insertDeferredMarkers(boolean[] markers, int pos, int count,
            boolean deferred) {
        if (count <= 0) {
            return markers;
        }
        int p = pos;
        if (p < 0) {
            p = 0;
        } else if (p > markers.length) {
            p = markers.length;
        }
        boolean[] result = new boolean[markers.length + count];
        System.arraycopy(markers, 0, result, 0, p);
        for (int i = 0; i < count; i++) {
            result[p + i] = deferred;
        }
        System.arraycopy(markers, p, result, p + count, markers.length - p);
        return result;
    }

    private static boolean[] removeDeferredMarker(boolean[] markers, int pos) {
        if (pos < 0 || pos >= markers.length) {
            return markers;
        }
        boolean[] result = new boolean[markers.length - 1];
        System.arraycopy(markers, 0, result, 0, pos);
        System.arraycopy(markers, pos + 1, result, pos, markers.length - pos - 1);
        return result;
    }

    private static IPageReference findPageReferenceFromValues(Object[] pageValues) {
        if (pageValues != null) {
            for (Object v : pageValues) {
                if (!(v instanceof Row)) {
                    continue;
                }
                IPageReference ref = getActualPageReference((Row) v);
                if (ref != null) {
                    return ref;
                }
            }
        }
        return null;
    }

    public void alterRowsIfNeeded(ServerSession session, Row row, boolean exclude) {
        if (isAlterSuppressed()) {
            return;
        }
        // Row layout conversion is a layout mutation (it rewrites row columns
        // and per-row/page versions), so it takes the table layout write lock.
        // This serializes conversions across sessions with different target
        // versions and with DDL publishes, preventing a stale-target conversion
        // from overwriting a newer one. The critical section is per row/page
        // and never waits for user transaction row locks or crosses a
        // transaction boundary.
        lockLayoutWrite();
        Integer depth = ALTER_ROWS_DEPTH.get();
        ALTER_ROWS_DEPTH.set(Integer.valueOf(depth == null ? 1 : depth.intValue() + 1));
        try {
            alterRowsIfNeededLocked(session, row, exclude);
        } finally {
            unlockLayoutWrite();
            if (depth == null) {
                ALTER_ROWS_DEPTH.remove();
            } else {
                ALTER_ROWS_DEPTH.set(depth);
            }
        }
    }

    private void alterRowsIfNeededLocked(ServerSession session, Row row, boolean exclude) {
        if (row == null || row.getLock() == null) {
            return;
        }
        int targetVersion = getVersion();
        Column[] targetColumns = getColumns();
        if (targetVersion <= 0) {
            if (exclude) {
                try {
                    recordRowMetaVersion(session, row.getKey(), row.getMetaVersion());
                    markSideEffectStateCurrent(session);
                } catch (RuntimeException e) {
                    removeRowMetaVersion(session, row.getKey());
                }
            }
            return;
        }
        // Capture the caller row's own layout version before relocation wraps
        // or rebinds its lock. It may be a newly inserted row whose RowLock
        // already carries the target version while the leaf still contains
        // old-layout rows that must be converted.
        int callerMetaVersion = resolveRowMetaVersionForAlter(row, null, 0);
        boolean callerEvidenceKnown = false;
        {
            int recordedCallerMeta = getRecordedRowMetaVersion(row.getKey());
            if (recordedCallerMeta >= 0 && recordedCallerMeta <= targetVersion) {
                callerMetaVersion = recordedCallerMeta;
                callerEvidenceKnown = true;
            }
        }
        ensurePerRowPageLock(row);
        PageListener pListener = getLockPageListener(row);
        if (pListener == null) {
            return;
        }
        IPageReference originalRef = pListener.getPageReference();
        if (originalRef == null) {
            return;
        }
        IPageReference ref = originalRef;
        Lockable relocated = null;
        try {
            relocated = ref.markDirtyPage(row, pListener);
        } catch (RuntimeException e) {
            // fall through; relocation helpers below will chase the actual page
        }
        Lockable actualLockable = relocated != null ? relocated : relocateLockable(row);
        if (actualLockable == null) {
            actualLockable = row;
        }
        PageListener actualListener = getLockPageListener(actualLockable);
        if (actualListener == null || actualListener.getPageReference() == null) {
            actualListener = getLockPageListener(row);
        }
        if (actualListener == null || actualListener.getPageReference() == null) {
            actualListener = pListener;
        }
        IPageReference actualRef = actualListener.getPageReference();
        if (actualRef == null) {
            actualRef = ref;
        }
        actualRef = resolveActualPageReference(actualLockable, actualRef);
        if (actualRef == null) {
            actualRef = ref;
        }
        int pageMetaVersion;
        try {
            pageMetaVersion = actualRef.getMetaVersion();
        } catch (RuntimeException e) {
            pageMetaVersion = 0;
        }
        Row callerRow = actualLockable instanceof Row ? (Row) actualLockable : row;
        int callerActualMetaVersion = callerRow == row
                ? resolveRowMetaVersionForAlter(callerRow, actualRef, pageMetaVersion)
                : callerMetaVersion;
        // Do not gate conversion solely on the caller row: a new-layout row
        // inserted into an old page must still trigger conversion of the old
        // rows on that page. Only skip the page scan when the caller and its
        // leaf are both already at the target version and no relocation
        // happened across a split.
        if (actualRef == originalRef && pageMetaVersion >= targetVersion
                && callerActualMetaVersion >= targetVersion && callerEvidenceKnown
                && callerMetaVersion >= targetVersion) {
            return;
        }
        Object lookupKey = actualLockable instanceof Row ? actualLockable : row;
        // Read page values with the page meta version: PageReference.getValues
        // otherwise raises the page metaVersion before conversion succeeds.
        Object[] pageValues = actualRef.getValues(lookupKey, pageMetaVersion);
        IPageReference valuesRef = findPageReferenceFromValues(pageValues);
        if (valuesRef != null) {
            IPageReference resolved = resolveActualPageReference(lookupKey, valuesRef);
            if (resolved != null) {
                actualRef = resolved;
            }
        }
        ArrayList<Row> targetRows = new ArrayList<>();
        ArrayList<Value[]> oldValuesList = new ArrayList<>();
        ArrayList<Value[]> newValuesList = new ArrayList<>();
        ArrayList<Long> targetVersionKeys = new ArrayList<>();
        ArrayList<Long> skippedLockedKeys = new ArrayList<>();
        ArrayList<Integer> skippedLockedVersions = new ArrayList<>();
        Transaction currentTxn = session == null ? null : session.peekTransaction();
        // The page-level metaVersion is only persisted once every row on the
        // page is durably at the target layout. If a row is left at its old
        // layout because another active transaction owns its lock (or a row
        // with an active lock is converted but could still be rolled back to
        // its old layout), advancing the page metaVersion would corrupt the
        // row after a restart. Keep per-row evidence instead and let lazy
        // conversion advance the page once no active writer remains.
        boolean deferredPageLayout = false;
        Lock callerRowLock = callerRow != null ? callerRow.getLock() : null;
        if (callerRowLock != null && !callerRowLock.isPageLock()
                && isActiveUncommittedTransaction(callerRowLock.getTransaction())) {
            deferredPageLayout = true;
        }
        for (Object v : pageValues) {
            if (!(v instanceof Row)) {
                continue;
            }
            Row r = (Row) v;
            Value[] oldValues = r.getColumns();
            if (oldValues == null) {
                continue;
            }
            if (exclude && (v == row || r.getKey() == row.getKey())) {
                continue;
            }
            Lock rowLock = r.getLock();
            boolean rowActiveLock = rowLock != null && !rowLock.isPageLock()
                    && isActiveUncommittedTransaction(rowLock.getTransaction());
            if (rowActiveLock) {
                deferredPageLayout = true;
            }
            int rowMetaVersion;
            boolean evidenceKnown = false;
            if (r == row) {
                rowMetaVersion = callerMetaVersion;
                evidenceKnown = callerEvidenceKnown;
            } else if (r == callerRow) {
                rowMetaVersion = callerActualMetaVersion;
                evidenceKnown = callerEvidenceKnown;
            } else {
                rowMetaVersion = resolveRowMetaVersionForAlter(r, actualRef, pageMetaVersion);
            }
            int recordedMeta = getRecordedRowMetaVersion(r.getKey());
            if (recordedMeta >= 0 && recordedMeta <= targetVersion) {
                rowMetaVersion = recordedMeta;
                evidenceKnown = true;
            }
            if (rowMetaVersion < targetVersion && !evidenceKnown && isPageLockedRow(r)
                    && getExplicitRowMetaVersion(r) < 0) {
                try {
                    rowMetaVersion = inferRowMetaVersion(session, oldValues, rowMetaVersion,
                            targetVersion, targetColumns == null ? 0 : targetColumns.length);
                    evidenceKnown = true;
                } catch (RuntimeException e) {
                    // A query/update of one caller row must not fail because an
                    // unrelated row on the same page has ambiguous layout
                    // evidence; defer that row (and page metaVersion advance)
                    // so accessing it directly still reports the ambiguity.
                    if (r == row || r == callerRow) {
                        throw e;
                    }
                    deferredPageLayout = true;
                    continue;
                }
            } else if (rowMetaVersion >= targetVersion && !evidenceKnown) {
                // A stale page metaVersion (or a row whose layout was restored
                // by transaction undo) can claim the row is already at the
                // target layout while its Value[] still has the old shape or
                // old value types. Force history-based inference in that case
                // instead of silently reading/applying the wrong layout.
                int verified;
                try {
                    verified = inferIfLayoutMismatch(session, oldValues, rowMetaVersion,
                            targetVersion, targetColumns == null ? 0 : targetColumns.length);
                } catch (RuntimeException e) {
                    if (r == row || r == callerRow) {
                        throw e;
                    }
                    deferredPageLayout = true;
                    continue;
                }
                if (verified != rowMetaVersion) {
                    rowMetaVersion = verified;
                    evidenceKnown = true;
                }
            }
            if (rowMetaVersion >= targetVersion) {
                // Mixed-version page: this row was inserted/updated after the
                // pending layout change and already has the new layout.
                targetVersionKeys.add(Long.valueOf(r.getKey()));
                continue;
            }
            // A row locked by another active transaction must not be rewritten
            // by this DDL materialization: its transaction undo captured the
            // old-layout Value[] and would write it back on rollback/commit.
            // Keep the row at its old physical layout and pin its old-version
            // evidence so later reads/updates materialize it safely.
            if (rowLock != null && !rowLock.isPageLock()) {
                Transaction owner = rowLock.getTransaction();
                if (owner != null && !owner.isClosed()
                        && owner != currentTxn
                        && (currentTxn == null || owner != currentTxn.getParentTransaction())
                        && (owner.getParentTransaction() == null
                                || owner.getParentTransaction() != currentTxn)) {
                    skippedLockedKeys.add(Long.valueOf(r.getKey()));
                    skippedLockedVersions.add(Integer.valueOf(rowMetaVersion));
                    deferredPageLayout = true;
                    continue;
                }
            }
            ArrayList<TableAlterHistoryRecord> records = getTableAlterHistoryRecords(session,
                    rowMetaVersion, targetVersion);
            Value[] converted = redoMetaValues(session, oldValues.clone(), records);
            targetRows.add(r);
            oldValuesList.add(oldValues);
            newValuesList.add(converted);
        }
        // Pin the old physical layout of rows skipped because of another
        // active transaction's lock; a page-level metaVersion bump below must
        // not make them look already converted.
        for (int i = 0; i < skippedLockedKeys.size(); i++) {
            recordRowLayoutVersionPreserveZero(session, skippedLockedKeys.get(i).longValue(),
                    skippedLockedVersions.get(i).intValue());
        }
        // Only mutate rows/indexes after every row in the page converted
        // successfully, so a conversion failure cannot leave a half-converted
        // page that gets the history records applied a second time.
        int applied = 0;
        try {
            for (int i = 0, size = targetRows.size(); i < size; i++) {
                Row r = targetRows.get(i);
                Value[] oldValues = oldValuesList.get(i);
                Value[] newValues = newValuesList.get(i);
                updateSecondaryIndexKeys(session, r.getKey(), oldValues, newValues, false, false);
                r.setColumns(newValues);
                applied = i + 1;
            }
        } catch (RuntimeException e) {
            for (int i = applied - 1; i >= 0; i--) {
                Row r = targetRows.get(i);
                Value[] oldValues = oldValuesList.get(i);
                Value[] newValues = newValuesList.get(i);
                try {
                    updateSecondaryIndexKeys(session, r.getKey(), newValues, oldValues, true,
                            true);
                } catch (RuntimeException revertError) {
                    // best effort; original failure is preserved
                }
                r.setColumns(oldValues);
            }
            throw e;
        }
        // Update the actual leaf page (which may have been relocated by
        // getValues/markDirtyPage) and the returned Lockable rather than the
        // stale original page reference.
        IPageReference updatedRef = resolveActualPageReference(lookupKey, actualRef);
        if (updatedRef != null) {
            actualRef = updatedRef;
        }
        int finalVersion = targetVersion;
        boolean checkTargetPin = layoutHistoryHasNonAdd(session, finalVersion);
        ArrayList<Long> targetPinKeys = null;
        if (!deferredPageLayout) {
            setLockablePageMetaVersion(actualLockable, actualRef, finalVersion, finalVersion);
            if (row != actualLockable) {
                setLockablePageMetaVersion(row, actualRef, finalVersion, finalVersion);
            }
            for (int i = 0, size = targetRows.size(); i < size; i++) {
                Row r = targetRows.get(i);
                ensurePerRowPageLock(r);
                setLockablePageMetaVersion(r, actualRef, finalVersion, finalVersion);
                targetVersionKeys.add(Long.valueOf(r.getKey()));
                recordRowConversion(session, r.getKey(), newValuesList.get(i), finalVersion);
                if (needsDurableTargetPin(session, r.getKey(), newValuesList.get(i), finalVersion,
                        targetColumns == null ? 0 : targetColumns.length, checkTargetPin)) {
                    if (targetPinKeys == null) {
                        targetPinKeys = new ArrayList<>();
                    }
                    targetPinKeys.add(Long.valueOf(r.getKey()));
                }
            }
            actualRef.setMetaVersion(finalVersion);
        } else {
            // Keep the page metaVersion at its previous (old) value while any
            // row on the page is still old-layout or may be restored to its
            // old layout by transaction rollback. Converted rows carry
            // per-row evidence instead; after restart the stale page version
            // triggers inference, which recognizes already-converted rows and
            // replays the pending history for old-layout rows.
            if (actualLockable instanceof Row) {
                ensurePerRowPageLock((Row) actualLockable);
                setLockableRowMetaVersionOnly(actualLockable, actualRef, finalVersion);
            }
            if (row != actualLockable && row != null) {
                ensurePerRowPageLock(row);
                setLockableRowMetaVersionOnly(row, actualRef, finalVersion);
            }
            for (int i = 0, size = targetRows.size(); i < size; i++) {
                Row r = targetRows.get(i);
                ensurePerRowPageLock(r);
                setLockableRowMetaVersionOnly(r, actualRef, finalVersion);
                targetVersionKeys.add(Long.valueOf(r.getKey()));
                recordRowConversion(session, r.getKey(), newValuesList.get(i), finalVersion);
                if (needsDurableTargetPin(session, r.getKey(), newValuesList.get(i), finalVersion,
                        targetColumns == null ? 0 : targetColumns.length, checkTargetPin)) {
                    if (targetPinKeys == null) {
                        targetPinKeys = new ArrayList<>();
                    }
                    targetPinKeys.add(Long.valueOf(r.getKey()));
                }
            }
        }
        if (callerMetaVersion >= finalVersion && callerRow != null) {
            targetVersionKeys.add(Long.valueOf(callerRow.getKey()));
        }
        if (!targetVersionKeys.isEmpty()) {
            long[] keys = new long[targetVersionKeys.size()];
            for (int i = 0; i < keys.length; i++) {
                keys[i] = targetVersionKeys.get(i).longValue();
            }
            java.util.HashSet<Long> convertedRowKeys = new java.util.HashSet<>();
            for (int i = 0; i < targetRows.size(); i++) {
                convertedRowKeys.add(Long.valueOf(targetRows.get(i).getKey()));
            }
            recordMaterializedRowMetaVersions(session, keys, finalVersion, false,
                    convertedRowKeys);
            if (targetPinKeys != null && !targetPinKeys.isEmpty()) {
                long[] pinKeys = new long[targetPinKeys.size()];
                for (int i = 0; i < pinKeys.length; i++) {
                    pinKeys[i] = targetPinKeys.get(i).longValue();
                }
                recordMaterializedRowMetaVersions(session, pinKeys, finalVersion, true,
                        convertedRowKeys);
            }
            markSideEffectStateCurrent(session);
        }
        // Ensure the caller row's own lock tracks the materialized layout when
        // it was a new-layout row that was skipped above.
        if (callerRow != null && callerRow.getLock() != null
                && !callerRow.getLock().isPageLock()) {
            callerRow.getLock().setMetaVersion(finalVersion);
        }
    }

    private static boolean isPageLockedRow(Row row) {
        if (row == null) {
            return false;
        }
        Lock lock = row.getLock();
        return lock != null && lock.isPageLock();
    }

    private static int matchLayoutVersion(ServerSession session, Value[] values,
            ArrayList<TableAlterHistoryRecord> records, int initialColumnCount, int appliedCount) {
        if (initialColumnCount < 0) {
            return -1;
        }
        // For a candidate version only the last CHANGE TYPE that took effect on
        // each slot in the applied prefix determines the value type a row
        // physically carries at that version. Checking every intermediate
        // target type rejects rows that were already converted through a chain
        // (VARCHAR -> INT -> VARCHAR) because the final value no longer matches
        // the intermediate INT target. Whether an ambiguous older candidate may
        // be skipped is decided separately by selectInferredLayoutVersion and
        // canSkipChangeTypeRange.
        ArrayList<Integer> slotChecks = new ArrayList<>(initialColumnCount);
        for (int i = 0; i < initialColumnCount; i++) {
            slotChecks.add(Integer.valueOf(-1));
        }
        int length = initialColumnCount;
        for (int i = 0; i < appliedCount; i++) {
            TableAlterHistoryRecord record = records.get(i);
            if (record.isDropColumn()) {
                int position = record.getDropColumnPosition();
                if (position < 0 || position >= length) {
                    return -1;
                }
                slotChecks.remove(position);
                length--;
            } else if (record.isAddColumn()) {
                int position = record.getAddColumnPosition();
                int count = record.getAddColumnCount();
                if (position < 0 || count < 0 || position > length) {
                    return -1;
                }
                for (int j = 0; j < count; j++) {
                    slotChecks.add(position + j, Integer.valueOf(-1));
                }
                length += count;
            } else if (record.isChangeType()) {
                int position = record.getChangeTypePosition();
                if (position < 0 || position >= length) {
                    return -1;
                }
                slotChecks.set(position, Integer.valueOf(i));
            } else {
                return -1;
            }
        }
        if (length != values.length) {
            return -1;
        }
        int checks = 0;
        for (int position = 0; position < length; position++) {
            int recordIndex = slotChecks.get(position).intValue();
            if (recordIndex < 0) {
                continue;
            }
            Value value = values[position];
            if (value == null || value == ValueNull.INSTANCE) {
                // NULL is valid for both the old and new type, so it is not
                // positive evidence for either layout version.
                continue;
            }
            if (!records.get(recordIndex).matchesChangeTypeAt(session, values, position)) {
                return -1;
            }
            checks++;
        }
        return checks;
    }

    private static final class LayoutInference {
        int effectiveMin = -1;
        final ArrayList<Integer> versions = new ArrayList<>();
    }

    private static boolean evaluateLayoutRange(ServerSession session, Value[] values,
            int fromVersion, int targetVersion, int targetColumnCount,
            ArrayList<TableAlterHistoryRecord> allRecords, LayoutInference result) {
        int n = targetVersion - fromVersion;
        if (n < 0) {
            return false;
        }
        ArrayList<TableAlterHistoryRecord> records = new ArrayList<>(
                allRecords.subList(fromVersion, targetVersion));
        int[] counts = new int[n + 1];
        counts[n] = targetColumnCount;
        for (int i = n - 1; i >= 0; i--) {
            counts[i] = counts[i + 1] - records.get(i).getColumnCountDelta();
        }
        if (counts[0] < 0) {
            return false;
        }
        ArrayList<Integer> candidates = new ArrayList<>();
        for (int idx = 0; idx <= n; idx++) {
            if (counts[idx] != values.length) {
                continue;
            }
            int score = matchLayoutVersion(session, values, records, counts[0], idx);
            if (score < 0) {
                continue;
            }
            // Keep every feasible candidate: a higher CHANGE TYPE score only
            // means more values happen to carry the target Value type (e.g.
            // VARCHAR(20)->VARCHAR(5) for the same ValueString family). It must
            // not prune an older structural layout (ADD/DROP net-zero) because
            // the row may still carry that older layout.
            candidates.add(Integer.valueOf(fromVersion + idx));
        }
        if (candidates.isEmpty()) {
            return false;
        }
        result.effectiveMin = fromVersion;
        result.versions.addAll(candidates);
        return true;
    }

    private int selectInferredLayoutVersion(ServerSession session, Value[] values,
            int targetVersion, int effectiveMin, LayoutInference inference,
            ArrayList<TableAlterHistoryRecord> allRecords) {
        ArrayList<Integer> candidates = inference.versions;
        if (candidates.isEmpty()) {
            throw DbException.getInternalError("Unable to determine layout version for table "
                    + getName() + " (id=" + getId() + "): columns=" + values.length
                    + ", targetVersion=" + targetVersion + ", minVersion=" + effectiveMin);
        }
        int lowest = candidates.get(0).intValue();
        int highest = candidates.get(candidates.size() - 1).intValue();
        boolean changeTypeOnly = true;
        for (int v = lowest + 1; v <= highest; v++) {
            if (!allRecords.get(v - 1).isChangeType()) {
                changeTypeOnly = false;
                break;
            }
        }
        if (changeTypeOnly) {
            // Only skip the candidate range when every non-NULL value matches
            // every CHANGE TYPE target in that range AND replaying the chain
            // is value-preserving. A same-Value-type conversion that would
            // change the stored value (for example a DECIMAL scale change)
            // must not be treated as "already converted", because that would
            // silently keep the old value after a restart; fall through to
            // candidate validation / loud ambiguity instead.
            if (canSkipChangeTypeRange(session, values, allRecords, lowest, highest)) {
                boolean replayPreservesValues = false;
                try {
                    Value[] replayed = replayForLayoutInference(session, values, lowest,
                            targetVersion, allRecords);
                    replayPreservesValues = replayed != null && sameValues(replayed, values);
                } catch (RuntimeException ignore) {
                    replayPreservesValues = false;
                }
                if (replayPreservesValues) {
                    return highest;
                }
            }
            // Validate each feasible candidate by replaying the remaining
            // CHANGE TYPE chain: a candidate whose replay throws (for example
            // 'abc' replayed through VARCHAR -> INT) is impossible and must be
            // dropped. If two feasible candidates replay to different values
            // the physical row alone cannot tell them apart: fail loudly
            // instead of silently picking the lowest candidate and rewriting
            // data.
            ArrayList<Integer> feasible = new ArrayList<>();
            ArrayList<Value[]> replayResults = new ArrayList<>();
            for (int ci = 0; ci < candidates.size(); ci++) {
                int candidate = candidates.get(ci).intValue();
                Value[] replayed;
                try {
                    replayed = replayForLayoutInference(session, values, candidate, targetVersion,
                            allRecords);
                } catch (RuntimeException e) {
                    continue;
                }
                if (replayed == null) {
                    continue;
                }
                feasible.add(Integer.valueOf(candidate));
                replayResults.add(replayed);
            }
            if (feasible.isEmpty()) {
                throw DbException.getInternalError("Unable to replay change type layout chain for table "
                        + getName() + " (id=" + getId() + "): columns=" + values.length
                        + ", candidates=" + candidates + ", targetVersion=" + targetVersion
                        + ", minVersion=" + effectiveMin);
            }
            if (feasible.size() == 1) {
                return feasible.get(0).intValue();
            }
            for (int i = 1; i < replayResults.size(); i++) {
                if (!sameValues(replayResults.get(0), replayResults.get(i))) {
                    throw DbException.getInternalError(
                            "Ambiguous change type layout version for table " + getName()
                                    + " (id=" + getId() + "): columns=" + values.length
                                    + ", feasible=" + feasible + ", targetVersion="
                                    + targetVersion + ", minVersion=" + effectiveMin);
                }
            }
            // All feasible candidates replay to the same target values (for
            // example a NULL value is compatible with an older layout and the
            // intermediate CHANGE TYPE layout). Prefer the newest feasible
            // candidate so NULL-compatible rows keep the previous expected
            // version without changing the resulting values.
            return feasible.get(feasible.size() - 1).intValue();
        }
        boolean targetIsAdd = targetVersion >= 1
                && allRecords.get(targetVersion - 1).isAddColumn();
        if (targetIsAdd && isAddColumnMaterializationInProgress(targetVersion)) {
            // ADD COLUMN eagerly materializes existing rows; while its history
            // record is the target, an ambiguous row that also fits an older
            // layout must still be old. Choose the newest feasible older
            // candidate even when targetVersion has a higher CHANGE TYPE score.
            for (int i = candidates.size() - 1; i >= 0; i--) {
                int version = candidates.get(i).intValue();
                if (version < targetVersion) {
                    return version;
                }
            }
        }
        if (highest == targetVersion) {
            // The target layout is feasible, but an older layout can be
            // feasible as well (for example ADD x DEFAULT 7 followed by DROP a
            // leaves both the initial (id,a) layout and the target (id,x)
            // layout structurally compatible). Never silently pick the target:
            // it may map the stored values to different column meanings.
            for (int i = 0; i < candidates.size() - 1; i++) {
                int candidate = candidates.get(i).intValue();
                Value[] replayed;
                try {
                    replayed = replayForLayoutInference(session, values, candidate, targetVersion,
                            allRecords);
                } catch (RuntimeException e) {
                    // The older layout cannot even be converted to the target
                    // layout (for example a non-numeric string replayed
                    // through an INT CHANGE TYPE), so it is not real evidence.
                    continue;
                }
                if (replayed == null || !sameValues(replayed, values)) {
                    throw DbException.getInternalError("Ambiguous layout version for table "
                            + getName() + " (id=" + getId() + "): columns=" + values.length
                            + ", candidates=" + candidates + ", targetVersion=" + targetVersion
                            + ", minVersion=" + effectiveMin);
                }
            }
            return highest;
        }
        // Different physical layouts remain possible and none is the target:
        // replaying either would risk destroying values, so fail loudly.
        throw DbException.getInternalError("Ambiguous layout version for table " + getName()
                + " (id=" + getId() + "): columns=" + values.length + ", candidates=" + candidates
                + ", targetVersion=" + targetVersion + ", minVersion=" + effectiveMin);
    }

    private Value[] replayForLayoutInference(ServerSession session, Value[] values, int fromVersion,
            int targetVersion, ArrayList<TableAlterHistoryRecord> allRecords) {
        Value[] replay = values.clone();
        for (int v = fromVersion; v < targetVersion; v++) {
            replay = allRecords.get(v).redoForValidation(session, this, replay);
        }
        return replay;
    }

    private static boolean canSkipChangeTypeRange(ServerSession session, Value[] values,
            ArrayList<TableAlterHistoryRecord> allRecords, int lowest, int highest) {
        for (int v = lowest + 1; v <= highest; v++) {
            TableAlterHistoryRecord record = allRecords.get(v - 1);
            if (!record.isChangeType()) {
                return false;
            }
            int position = record.getChangeTypePosition();
            if (position < 0 || position >= values.length) {
                return false;
            }
            Value value = values[position];
            if (value == null || value == ValueNull.INSTANCE) {
                continue;
            }
            if (!record.matchesChangeTypeAt(session, values, position)) {
                return false;
            }
        }
        return true;
    }

    /**
     * When a page split resets the old lock reference's metaVersion while the
     * actual leaf carries a newer version, infer which layout version the row
     * actually has from the history's column-count deltas and CHANGE TYPE
     * value types. This prevents old persisted rows from replaying already
     * applied records and old-layout rows from skipping pending records.
     */
    private int inferRowMetaVersion(ServerSession session, Value[] values, int minVersion,
            int targetVersion, int targetColumnCount) {
        if (values == null || minVersion >= targetVersion) {
            return minVersion;
        }
        // Fetch and validate the complete history chain up to targetVersion.
        // getTableAlterHistoryRecords throws if the history is incomplete
        // instead of blindly treating the row as already at targetVersion.
        ArrayList<TableAlterHistoryRecord> allRecords = getTableAlterHistoryRecords(session, 0,
                targetVersion);
        int baseMin = Math.max(minVersion, 0);
        // ADD COLUMN eagerly materializes every existing row, so after an ADD
        // strictly before targetVersion no row can still have a layout older
        // than that ADD version. Excluding impossible older candidates removes
        // the ADD+DROP net-zero ambiguity (e.g. CREATE(a,b); ADD x; DROP b).
        int floor = 0;
        for (int v = 1; v < targetVersion; v++) {
            if (allRecords.get(v - 1).isAddColumn()) {
                floor = v;
            }
        }
        // Keep the eager-ADD floor per row: a row skipped by an active lock
        // carries durable per-row evidence and is handled via its recorded
        // version instead of globally relaxing the floor for all rows (which
        // would make target-layout rows ambiguous with pre-ADD layouts).
        // Rows without row-level evidence that still need an older candidate
        // fall back below the floor only when nothing at/after the floor fits.
        boolean targetIsAdd = targetVersion >= 1
                && allRecords.get(targetVersion - 1).isAddColumn();
        if (targetIsAdd && isAddColumnMaterializationInProgress(targetVersion)) {
            // While the target ADD is materializing, every existing row still
            // has a pre-ADD layout. Search versions before the target ADD on
            // their own (eager-ADD floor .. targetVersion - 1), without CHANGE
            // TYPE score pruning, and pick the newest feasible old layout.
            int oldTargetVersion = targetVersion - 1;
            int oldTargetColumnCount = targetColumnCount
                    - allRecords.get(targetVersion - 1).getColumnCountDelta();
            if (oldTargetColumnCount >= 0) {
                int oldEffectiveMin = Math.max(baseMin, floor);
                LayoutInference oldInference = new LayoutInference();
                if (oldEffectiveMin <= oldTargetVersion
                        && evaluateLayoutRange(session, values, oldEffectiveMin,
                                oldTargetVersion, oldTargetColumnCount, allRecords,
                                oldInference)) {
                    return oldInference.versions.get(oldInference.versions.size() - 1)
                            .intValue();
                }
                // Defensive fallback for rows materialized outside the normal
                // eager-ADD path.
                if (oldEffectiveMin > baseMin
                        && evaluateLayoutRange(session, values, baseMin, oldTargetVersion,
                                oldTargetColumnCount, allRecords, oldInference)) {
                    return oldInference.versions.get(oldInference.versions.size() - 1)
                            .intValue();
                }
            }
            // No pre-ADD layout fits (for example a row already carrying the
            // new layout); fall through to the full-range evaluation.
        }
        int effectiveMin = Math.max(baseMin, floor);
        LayoutInference inference = new LayoutInference();
        if (effectiveMin >= targetVersion
                || !evaluateLayoutRange(session, values, effectiveMin, targetVersion,
                        targetColumnCount, allRecords, inference)) {
            // Fall back to older layouts only when nothing at/after the eager
            // ADD floor matches (defends against rows materialized outside the
            // normal ADD path).
            if (effectiveMin > baseMin) {
                if (!evaluateLayoutRange(session, values, baseMin, targetVersion,
                        targetColumnCount, allRecords, inference)) {
                    throw DbException.getInternalError("Unable to determine layout version for table "
                            + getName() + " (id=" + getId() + "): columns=" + values.length
                            + ", versions=" + baseMin + ".." + targetVersion
                            + ", targetColumns=" + targetColumnCount);
                }
            } else {
                throw DbException.getInternalError("Unable to determine layout version for table "
                        + getName() + " (id=" + getId() + "): columns=" + values.length
                        + ", versions=" + baseMin + ".." + targetVersion
                        + ", targetColumns=" + targetColumnCount);
            }
        }
        return selectInferredLayoutVersion(session, values, targetVersion, inference.effectiveMin,
                inference, allRecords);
    }

    @Override
    protected int inferRowMetaVersionForSnapshot(ServerSession session, Value[] values,
            int minVersion, int targetVersion, int targetColumnCount) {
        return inferRowMetaVersion(session, values, minVersion, targetVersion, targetColumnCount);
    }

    @Override
    protected int verifyRowLayoutVersionForSnapshot(ServerSession session, Value[] values,
            int metaVersion, int targetVersion, int targetColumnCount) {
        return inferIfLayoutMismatch(session, values, metaVersion, targetVersion,
                targetColumnCount);
    }

    private static boolean isActiveUncommittedTransaction(Transaction transaction) {
        if (transaction == null) {
            return false;
        }
        try {
            // A transaction that published its commit timestamp but has not
            // completed ul.commit/finalize/rollback is not finalized yet and
            // must still be treated as active.
            return !transaction.isClosed();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Whether a physical row already at the target layout still needs a
     * durable target-version pin because its values alone would be ambiguous
     * (or infer a different layout) after page/lock evidence is lost.
     */
    private boolean needsTargetVersionPin(ServerSession session, Value[] values,
            int targetVersion, int targetColumnCount) {
        if (values == null || targetVersion <= 0) {
            return false;
        }
        if (!layoutHistoryHasNonAdd(session, targetVersion)) {
            return false;
        }
        try {
            int inferred = inferRowMetaVersion(session, values, 0, targetVersion,
                    targetColumnCount);
            return inferred != targetVersion;
        } catch (RuntimeException e) {
            return true;
        }
    }

    private boolean needsDurableTargetPin(ServerSession session, long rowKey, Value[] values,
            int targetVersion, int targetColumnCount, boolean checkTargetPin) {
        // A row that already carries durable evidence for an older layout must
        // update/replace that evidence once it is converted to the target
        // layout; otherwise restart would look up the stale older version and
        // replay the history a second time (or report ambiguity).
        if (hasDurableRowMetaEntry(rowKey) && !hasDurableRowMetaAt(rowKey, targetVersion)) {
            return true;
        }
        return checkTargetPin
                && needsTargetVersionPin(session, values, targetVersion, targetColumnCount);
    }

    /**
     * Whether a row's Value[] physically matches the CHANGE TYPE targets of
     * the table's target layout (the last change type applied to each slot).
     */
    private boolean rowMatchesTargetLayoutChangeTypes(ServerSession session, Value[] values,
            int targetVersion) {
        if (targetVersion <= 0 || values == null) {
            return true;
        }
        ArrayList<TableAlterHistoryRecord> records = getTableAlterHistoryRecords(session, 0,
                targetVersion);
        if (records.isEmpty()) {
            return true;
        }
        boolean hasChangeType = false;
        int initialCount = values.length;
        for (int i = 0; i < records.size(); i++) {
            TableAlterHistoryRecord record = records.get(i);
            if (record.isChangeType()) {
                hasChangeType = true;
            }
            initialCount -= record.getColumnCountDelta();
        }
        if (!hasChangeType || initialCount < 0) {
            return true;
        }
        return matchLayoutVersion(session, values, records, initialCount, records.size()) >= 0;
    }

    /**
     * Defensive recovery for a row whose claimed layout version is already at
     * or above the target version but whose physical shape/type does not match
     * the target layout (for example a stale page metaVersion left behind
     * after a skipped locked row, transaction undo restoring an old-layout
     * Value[], or a same-length CHANGE TYPE row). Force history-based
     * inference rather than silently treating the row as target layout.
     */
    private int inferIfLayoutMismatch(ServerSession session, Value[] values, int metaVersion,
            int targetVersion, int targetColumnCount) {
        if (values == null || targetVersion <= 0) {
            return metaVersion;
        }
        boolean mismatch = targetColumnCount > 0 && values.length != targetColumnCount;
        if (!mismatch && metaVersion >= targetVersion) {
            // Page/lock evidence already claims the target layout (or newer):
            // validate the physical shape/type against the target layout only.
            // Do not re-infer from version 0 and override valid target
            // evidence because some older layout happens to have the same
            // column count/value types (ADD+DROP net-zero ambiguity).
            if (rowMatchesTargetLayoutChangeTypes(session, values, targetVersion)) {
                return metaVersion;
            }
            // The claimed target evidence is stale (shape matches but value
            // types do not): recover the real older layout from full history.
            return inferRowMetaVersion(session, values, 0, targetVersion, targetColumnCount);
        }
        if (!mismatch) {
            return metaVersion;
        }
        return inferRowMetaVersion(session, values, 0, targetVersion, targetColumnCount);
    }

    private ArrayList<TableAlterHistoryRecord> getTableAlterHistoryRecords(ServerSession session,
            int metaVersion) {
        return getTableAlterHistoryRecords(session, metaVersion, getVersion());
    }

    private ArrayList<TableAlterHistoryRecord> getTableAlterHistoryRecords(ServerSession session,
            int metaVersion, int targetVersion) {
        if (targetVersion <= metaVersion) {
            return new ArrayList<>(0);
        }
        int versionMin = metaVersion + 1;
        ArrayList<TableAlterHistoryRecord> records = getAlterHistoryRecords(session, versionMin,
                targetVersion);
        int expected = targetVersion - metaVersion;
        // Do not tolerate missing records: an explicit ROLLBACK TO SAVEPOINT
        // currently rolls back the transactional history rows without running
        // the transaction-end DDL rollback actions (columns/version stay
        // changed), and silently skipping the gap would replay an incomplete
        // layout chain. SAVEPOINT support for DDL needs transaction-level undo
        // actions outside this class; failing loudly is the safe behavior.
        if (records.size() != expected) {
            throw DbException.getInternalError("Incomplete table alter history for table "
                    + getName() + " (id=" + getId() + "): versions " + versionMin + ".."
                    + targetVersion + " expected " + expected + " records but found "
                    + records.size());
        }
        return records;
    }

    private void alterRow(ServerSession session, Row row, ArrayList<TableAlterHistoryRecord> records) {
        Value[] oldValues = row.getColumns();
        redoMeta(session, row, records);
        alterIndexes(session, row, oldValues);
    }

    private void alterIndexes(ServerSession session, Row row, Value[] oldValues) {
        // Reuse the ownership-aware, error-propagating secondary index update
        // path. It adds the new key before removing the old one and reverts on
        // failure, so a duplicate key never silently drops the old index entry.
        updateSecondaryIndexKeys(session, row.getKey(), oldValues, row.getColumns(), false, false);
    }

    private Value[] redoMetaValues(ServerSession session, Value[] oldValues,
            ArrayList<TableAlterHistoryRecord> records) {
        Value[] newValues = oldValues;
        for (TableAlterHistoryRecord record : records) {
            newValues = record.redo(session, this, newValues);
        }
        return newValues;
    }

    private void redoMeta(ServerSession session, Row row, ArrayList<TableAlterHistoryRecord> records) {
        Value[] oldValues = row.getColumns();
        Value[] newValues = redoMetaValues(session, oldValues.clone(), records);
        row.setColumns(newValues);
    }

    @SuppressWarnings("unchecked")
    public void redo(Row row, int metaVersion) {
        Value[] oldValues = row.getColumns();
        ServerSession session = getDatabase().getSystemSession();
        if (metaVersion < getVersion()) {
            ArrayList<TableAlterHistoryRecord> records = getTableAlterHistoryRecords(session,
                    metaVersion);
            redoMeta(session, row, records);
        }
        // 直接覆盖，不能调用addRow，因为可能抛出重复异常
        (((StorageMap<Row, Row>) primaryIndex.getDataMap().getRawMap())).put(row, row, ar -> {
            alterRowsIfNeeded(session, row, true);
            alterIndexes(session, row, oldValues);
            if (ar.isSucceeded())
                session.commit();
            else
                session.rollback();
        });
    }

    @Override
    public void repairRowLayoutsAfterCommandRollback(ServerSession session) {
        if (session == null) {
            return;
        }
        boolean publishLocked = false;
        beginAlterSuppression();
        try {
            lockLayoutPublish(session);
            publishLocked = true;
            // Read the target layout only after the publish gate is held so a
            // concurrent DDL cannot change columns/version between the read
            // and the row scan.
            int targetVersion = getVersion();
            Column[] targetColumns = getColumns();
            if (targetColumns == null) {
                return;
            }
            Index scan = getScanIndex(session);
            if (!(scan instanceof StandardPrimaryIndex)) {
                return;
            }
            StorageMap<?, ?> raw = ((StandardPrimaryIndex) scan).getDataMap().getRawMap();
            StorageMapCursor<?, ?> cursor = raw.cursor();
            while (cursor.next()) {
                if (getVersion() != targetVersion) {
                    throw DbException.getInternalError(
                            "Table layout changed during row layout repair for table " + getName());
                }
                Object v = cursor.getValue();
                if (!(v instanceof Row)) {
                    continue;
                }
                Row row = (Row) v;
                Value[] cols = row.getColumns();
                if (cols == null) {
                    continue;
                }
                Lock lock = row.getLock();
                Transaction owner = lock != null && !lock.isPageLock() ? lock.getTransaction()
                        : null;
                boolean ownerActive = isActiveUncommittedTransaction(owner);
                int physicalVersion = resolvePhysicalRowMetaVersion(session, row);
                int recorded = getRecordedRowMetaVersion(row.getKey());
                boolean evidenceKnown = recorded >= 0 && recorded <= targetVersion;
                if (evidenceKnown) {
                    physicalVersion = recorded;
                }
                boolean layoutMatches = cols.length == targetColumns.length
                        && physicalVersion >= targetVersion;
                if (layoutMatches) {
                    continue;
                }
                if (ownerActive) {
                    // This row is owned by an active (possibly this session's
                    // own) transaction whose undo log still captures the old
                    // layout Value[]. Never rewrite its columns directly and
                    // never advance its version without matching undo: pin the
                    // observed physical version as evidence and let normal lazy
                    // conversion (which records rollback-safe side effects)
                    // materialize it under the new plan.
                    if (getRecordedRowMetaVersion(row.getKey()) != physicalVersion) {
                        recordRowLayoutVersionPreserveZeroDirect(row.getKey(), physicalVersion);
                    }
                    continue;
                }
                Value[] repaired = null;
                RuntimeException failure = null;
                if (physicalVersion < targetVersion) {
                    try {
                        repaired = redoMetaValues(session, cols.clone(),
                                getTableAlterHistoryRecords(session, physicalVersion,
                                        targetVersion));
                    } catch (RuntimeException e) {
                        failure = e;
                    }
                }
                if (repaired == null || repaired.length != targetColumns.length) {
                    // Evidence may have been advanced incorrectly by a page
                    // metaVersion bump after transaction undo restored an old
                    // layout Value[], or the row length may not match the
                    // target layout. Infer the physical version from the row
                    // values and replay to the current layout instead of
                    // silently trusting stale evidence.
                    try {
                        int inferred = inferRowMetaVersion(session, cols, 0, targetVersion,
                                targetColumns.length);
                        Value[] candidate = redoMetaValues(session, cols.clone(),
                                getTableAlterHistoryRecords(session, inferred, targetVersion));
                        if (candidate != null && candidate.length == targetColumns.length) {
                            repaired = candidate;
                            physicalVersion = inferred;
                            failure = null;
                        }
                    } catch (RuntimeException e) {
                        if (failure == null) {
                            failure = e;
                        }
                    }
                }
                if (repaired == null || repaired.length != targetColumns.length) {
                    if (failure != null) {
                        throw DbException.get(ErrorCode.GENERAL_ERROR_1, failure,
                                "Failed to repair row layout after statement restart on table "
                                        + getName() + " for rowKey=" + row.getKey() + ": "
                                        + failure.getMessage());
                    }
                    throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                            "Row layout mismatch after statement restart on table " + getName()
                                    + ": rowKey=" + row.getKey() + ", columns=" + cols.length
                                    + ", expected=" + targetColumns.length);
                }
                updateSecondaryIndexKeys(session, row.getKey(), cols, repaired, true, true);
                row.setColumns(repaired);
                // The physical conversion of a committed/page-locked row is
                // not rolled back by transaction undo, so its version evidence
                // must not be rolled back with this transaction either. Do
                // not bump the page metaVersion here: other rows on the same
                // page may still be old-layout (for example locked by another
                // transaction); lazy page conversion advances it once every
                // row is durably at the target layout.
                ensurePerRowPageLock(row);
                setLockableRowMetaVersionOnly(row, null, targetVersion);
                recordRowLayoutVersionPreserveZeroDirect(row.getKey(), targetVersion);
            }
        } finally {
            endAlterSuppression();
            if (publishLocked) {
                unlockLayoutPublish();
            }
        }
    }

    private String code;

    @Override
    public String getCode() {
        return code;
    }

    @Override
    public void setCode(String code) {
        this.code = code;
    }
}
