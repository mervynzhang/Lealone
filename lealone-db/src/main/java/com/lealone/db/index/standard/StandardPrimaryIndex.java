/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.db.index.standard;

import java.util.List;
import java.util.Map;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.Constants;
import com.lealone.db.DataHandler;
import com.lealone.db.RunMode;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.index.Cursor;
import com.lealone.db.index.IndexColumn;
import com.lealone.db.index.IndexType;
import com.lealone.db.lock.Lock;
import com.lealone.db.lock.Lockable;
import com.lealone.db.result.SortOrder;
import com.lealone.db.row.Row;
import com.lealone.db.row.RowType;
import com.lealone.db.row.SearchRow;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.StandardTable;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueLob;
import com.lealone.db.value.ValueLong;
import com.lealone.storage.CursorParameters;
import com.lealone.storage.Storage;
import com.lealone.storage.StorageMap;
import com.lealone.storage.page.PageKey;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionEngine;
import com.lealone.transaction.TransactionMap;
import com.lealone.transaction.TransactionMapCursor;

/**
 * @author H2 Group
 * @author zhh
 */
public class StandardPrimaryIndex extends StandardDataIndex<Row, Row> {

    private int mainIndexColumn = -1;

    public StandardPrimaryIndex(ServerSession session, StandardTable table) {
        super(table, table.getId(), table.getName() + "_DATA", IndexType.createScan(),
                IndexColumn.wrap(table.getColumns()));
        int[] sortTypes = new int[columns.length];
        for (int i = 0; i < columns.length; i++) {
            sortTypes[i] = SortOrder.ASCENDING;
        }
        PrimaryKeyType keyType = new PrimaryKeyType();
        RowType rowType = new RowType(database.getCompareMode(), sortTypes, columns.length, table);
        rowType.setRowOnly(true);

        Storage storage = database.getStorage(table.getStorageEngine());
        TransactionEngine transactionEngine = database.getTransactionEngine();
        RunMode runMode = table.getRunMode();
        Transaction t = transactionEngine.beginTransaction(runMode);
        dataMap = t.openMap(mapName, keyType, rowType, storage, table.getParameters());
        t.commit(); // 避免产生内部未提交的事务
    }

    @Override
    public String getCreateSQL() {
        return null;
    }

    @Override
    public String getPlanSQL() {
        return table.getSQL() + ".tableScan";
    }

    public void setMainIndexColumn(int mainIndexColumn) {
        this.mainIndexColumn = mainIndexColumn;
    }

    public int getMainIndexColumn() {
        return mainIndexColumn;
    }

    public boolean containsMainIndexColumn() {
        return mainIndexColumn != -1;
    }

    // 执行ddl语句增删lob字段时老记录里没有lob字段需要特殊处理
    private ValueLob getLargeObject(Row row, int columnId) {
        if (columnId >= row.getColumnCount())
            return null;
        Value v = row.getValue(columnId);
        if (v instanceof ValueLob)
            return (ValueLob) v;
        else
            return null;
    }

    private void linkLargeObject(ServerSession session, Row row, int columnId, ValueLob v) {
        ValueLob v2 = v.link(table.getDataHandler(), getId());
        if (v2.isLinked()) {
            DataHandler dh = table.getDataHandler();
            int id = dh.isTableLobStorage() ? getId() : -1;
            v2.setHandler(dh);
            session.unlinkAtRollback(v2);
            session.addDataHandler(id, dh);
            v2.setUseTableLobStorage(dh.isTableLobStorage());
        }
        if (v != v2) {
            row.setValue(columnId, v2);
        }
    }

    private void unlinkLargeObject(ServerSession session, ValueLob v) {
        if (v != null && v.isLinked()) {
            DataHandler dh;
            int id;
            if (v.isUseTableLobStorage()) {
                dh = table.getDataHandler();
                id = getId();
            } else {
                dh = database;
                id = -1;
            }
            v.setHandler(dh);
            session.unlinkAtCommit(v);
            session.addDataHandler(id, dh);
        }
    }

    // 在真正写入任何索引之前预检主键墓碑锁，避免多索引插入时先写入了其他索引再等待重试
    public int checkAddTombstoneWait(ServerSession session, Row row) {
        if (mainIndexColumn != -1) {
            row.setKey(row.getValue(mainIndexColumn).getLong());
        } else if (row.getKey() == 0) {
            // 新自动生成的rowKey不可能已有墓碑
            return Transaction.OPERATION_COMPLETE;
        }
        TransactionMap<Row, Row> map = getTransactionMap(session);
        Lockable old = map.getLockableValue(row);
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

    public void onAddSucceeded(ServerSession session, Row row) {
        if (table.containsLargeObject()) {
            for (int columnId : table.getLargeObjectColumns()) {
                ValueLob v = getLargeObject(row, columnId);
                if (v != null)
                    linkLargeObject(session, row, columnId, v);
            }
        }
    }

    @Override
    public void add(ServerSession session, Row row, AsyncResultHandler<Integer> handler) {
        // 由系统自动增加rowKey并且应用没有指定rowKey时用append来实现(不需要检测rowKey是否重复)，其他的用addIfAbsent实现
        boolean checkDuplicateKey = true;
        if (mainIndexColumn == -1) {
            if (row.getKey() == 0) {
                // checkDuplicateKey = false;
                // 批量写时addIfAbsent的性能反而比append要好
                // 非批量写时性能又差不多
                row.setKey(dataMap.getAndAddKey(1) + 1);
            }
        } else {
            long k = row.getValue(mainIndexColumn).getLong();
            row.setKey(k);
        }
        TransactionMap<Row, Row> map = getTransactionMap(session);
        if (checkDuplicateKey) {
            map.addIfAbsent(row, row, ar -> {
                if (ar.isSucceeded()) {
                    Integer result = ar.getResult();
                    int code = result != null ? result.intValue() : Transaction.OPERATION_COMPLETE;
                    if (code == Transaction.OPERATION_DATA_DUPLICATE) {
                        String sql = "PRIMARY KEY ON " + table.getSQL();
                        if (mainIndexColumn >= 0 && mainIndexColumn < indexColumns.length) {
                            sql += "(" + indexColumns[mainIndexColumn].getSQL() + ")";
                        }
                        DbException e = DbException.get(ErrorCode.DUPLICATE_KEY_1, sql);
                        onException(handler, e);
                        return;
                    }
                    if (code == Transaction.OPERATION_NEED_WAIT
                            || code == Transaction.OPERATION_NEED_RETRY) {
                        // 墓碑仍被其他事务锁住，尚未真正插入：不能设置lastIdentity/alterRows，
                        // 把wait/retry状态原样向上传递
                        onComplete(handler, code);
                        return;
                    }
                    session.setLastIdentity(row.getKey());
                    // 复活墓碑时新传入的row对象上的锁会被释放并转移到map里真正存储的旧对象上
                    if (row.getLock() != null)
                        table.alterRowsIfNeeded(session, row, true);
                }
                handler.handle(ar);
            });
        } else {
            map.append(ar -> {
                if (ar.isSucceeded()) {
                    // 在PrimaryKeyType.getAppendKey中已经设置row key
                    session.setLastIdentity(row.getKey());
                    table.alterRowsIfNeeded(session, row, true);
                    onComplete(handler);
                } else {
                    onException(handler, ar.getCause());
                }
            }, row);
        }
    }

    static boolean containsColumn(int[] updateColumns, int cid) {
        for (int i = 0; i < updateColumns.length; i++) {
            if (updateColumns[i] == cid) {
                return true;
            }
        }
        return false;
    }

    @Override
    public int preflightUpdate(ServerSession session, Row oldRow, Row newRow, Value[] oldColumns,
            int[] updateColumns, boolean isLockedBySelf) {
        TransactionMap<Row, Row> map = getTransactionMap(session);
        if (!isLockedBySelf && map.isLocked(oldRow))
            return map.addWaitingTransaction(oldRow);
        if (mainIndexColumn != -1 && containsColumn(updateColumns, mainIndexColumn)) {
            Value oldKey = oldRow.getValue(mainIndexColumn);
            Value newKey = newRow.getValue(mainIndexColumn);
            if (!oldKey.equals(newKey)) {
                int ret = checkAddTombstoneWait(session, newRow);
                if (ret != Transaction.OPERATION_COMPLETE)
                    return ret;
            }
        }
        return Transaction.OPERATION_COMPLETE;
    }

    @Override
    public int preflightRemove(ServerSession session, Row row, Value[] oldColumns,
            boolean isLockedBySelf) {
        if (!isLockedBySelf) {
            TransactionMap<Row, Row> map = getTransactionMap(session);
            if (map.isLocked(row))
                return map.addWaitingTransaction(row);
        }
        return Transaction.OPERATION_COMPLETE;
    }

    @Override
    public void update(ServerSession session, Row oldRow, Row newRow, Value[] oldColumns,
            int[] updateColumns, boolean isLockedBySelf, AsyncResultHandler<Integer> handler) {
        if (mainIndexColumn != -1 && containsColumn(updateColumns, mainIndexColumn)) {
            Value oldKey = oldRow.getValue(mainIndexColumn);
            Value newKey = newRow.getValue(mainIndexColumn);
            // 修改了主键字段并且新值与旧值不同时才会册除原有的并增加新的，因为这种场景下性能慢一些
            if (!oldKey.equals(newKey)) {
                super.update(session, oldRow, newRow, oldColumns, updateColumns, isLockedBySelf,
                        handler);
                return;
            } else if (updateColumns.length == 1) { // 新值与旧值相同，并且只更新主键时什么都不用做
                onComplete(handler);
                return;
            }
        }
        TransactionMap<Row, Row> map = getTransactionMap(session);
        if (!isLockedBySelf && map.isLocked(oldRow)) {
            onComplete(handler, map.addWaitingTransaction(oldRow));
            return;
        }

        if (table.containsLargeObject()) {
            for (int columnId : table.getLargeObjectColumns()) {
                ValueLob oldLob = getLargeObject(oldRow, columnId);
                ValueLob newLob = getLargeObject(newRow, columnId);
                // 如果lob字段不需要更新那就什么都不需要做
                if (oldLob != newLob) {
                    if (newLob != null)
                        linkLargeObject(session, newRow, columnId, newLob);
                    unlinkLargeObject(session, oldLob);
                }
            }
        }
        int ret = map.tryUpdate(newRow, newRow, oldRow, isLockedBySelf);
        session.setLastIdentity(newRow.getKey());
        onComplete(handler, ret);
    }

    @Override
    public void remove(ServerSession session, Row row, Value[] oldColumns, boolean isLockedBySelf,
            AsyncResultHandler<Integer> handler) {
        TransactionMap<Row, Row> map = getTransactionMap(session);

        if (!isLockedBySelf && map.isLocked(row)) {
            onComplete(handler, map.addWaitingTransaction(row));
            return;
        }

        if (table.containsLargeObject()) {
            for (int columnId : table.getLargeObjectColumns()) {
                ValueLob v = getLargeObject(row, columnId);
                unlinkLargeObject(session, v);
            }
        }
        onComplete(handler, map.tryRemove(row, row, isLockedBySelf));
    }

    public int tryLock(ServerSession session, Row row) {
        return getTransactionMap(session).tryLock(row, row);
    }

    @Override
    public Cursor find(ServerSession session, SearchRow first, SearchRow last) {
        return find(session, CursorParameters.create(first, last));
    }

    @Override
    public Cursor find(ServerSession session, CursorParameters<SearchRow> parameters) {
        table.checkIndexAccessGate();
        Row from = getPK(parameters.from);
        Row to = getPK(parameters.to);
        CursorParameters<Row> newParameters = parameters.copy(from, to);
        return new StandardPrimaryIndexCursor(session, table,
                getTransactionMap(session).cursor(newParameters), to);
    }

    @Override
    public SearchRow findFirstOrLast(ServerSession session, boolean first) {
        table.checkIndexAccessGate();
        TransactionMap<Row, Row> map = getTransactionMap(session);
        Row r = first ? map.firstKey() : map.lastKey();
        return r;
    }

    @Override
    public Row getRow(ServerSession session, long key) {
        return getRow(session, key, null);
    }

    public Row getRow(ServerSession session, long key, int[] columnIndexes) {
        TransactionMap<Row, Row> map = getTransactionMap(session);
        // columnIndexes为null表示要整行，不能直接交给存储层，
        // 列存储的页在columnIndexes为null时一列都不加载，整行会被读成NULL
        Lockable lockable = columnIndexes == null ? map.get(new Row(key, null))
                : map.get(new Row(key, null), columnIndexes);
        if (lockable == null || lockable.getLockedValue() == null) // 已经删除了
            return null;
        Row row = (Row) lockable;
        row.setKey(key);
        table.alterRowsIfNeeded(session, row, false);
        return row;
    }

    public Row getRow(Lockable lockable, long key) {
        if (lockable.getLockedValue() == null) // 已经删除了
            return null;
        Row row = (Row) lockable;
        row.setKey(key);
        return row;
    }

    @Override
    public double getCost(ServerSession session, int[] masks, SortOrder sortOrder) {
        try {
            return 10 * (dataMap.getRawSize() + Constants.COST_ROW_OFFSET);
        } catch (IllegalStateException e) {
            throw DbException.get(ErrorCode.OBJECT_CLOSED, e);
        }
    }

    @Override
    public int getColumnIndex(Column col) {
        // can not use this index - use the delegate index instead
        return -1;
    }

    public void repair(ServerSession session) {
        dataMap.repair();
    }

    public long getRowCount(ServerSession session) {
        return getTransactionMap(session).size();
    }

    /**
     * The maximum number of rows, including uncommitted rows of any session.
     *
     * @return the maximum number of rows
     */
    public long getRowCountMax() {
        try {
            return dataMap.getRawSize();
        } catch (IllegalStateException e) {
            throw DbException.get(ErrorCode.OBJECT_CLOSED, e);
        }
    }

    public long getRowCountApproximation() {
        return getRowCountMax();
    }

    @Override
    public boolean isRowIdIndex() {
        return true;
    }

    private Row getPK(SearchRow row) {
        ValueLong pk;
        if (row == null) {
            pk = null; // 设为null，避免不必要的比较
        } else if (mainIndexColumn < 0) {
            pk = row.getPrimaryKey();
        } else {
            Value value = row.getValue(mainIndexColumn);
            if (value != null) {
                if (value instanceof ValueLong)
                    pk = (ValueLong) value;
                else
                    pk = ValueLong.get(value.getLong());
            } else {
                pk = row.getPrimaryKey();
            }
        }
        return pk == null ? null : new Row(pk.getKey(), null);
    }

    @Override
    public Map<List<String>, List<PageKey>> getNodeToPageKeyMap(ServerSession session, SearchRow first,
            SearchRow last) {
        Row from = getPK(first);
        Row to = getPK(last);
        StorageMap<Row, Row> map = getTransactionMap(session);
        return map.getNodeToPageKeyMap(from, to);
    }

    private static class StandardPrimaryIndexCursor extends StandardDataIndexCursor {

        private final ServerSession session;
        private final StandardTable table;
        private final TransactionMapCursor<Row, Row> cursor;
        private final Row last;
        private Row row;

        public StandardPrimaryIndexCursor(ServerSession session, StandardTable table,
                TransactionMapCursor<Row, Row> tmCursor, Row last) {
            this.session = session;
            this.table = table;
            this.cursor = tmCursor;
            this.last = last;
        }

        @Override
        public Row get() {
            return row;
        }

        @Override
        public boolean next() {
            while (cursor.next()) {
                Row r = cursor.getValue();
                // 墓碑行(基表行已删除，列值为null)不是有效结果，必须跳过，
                // 否则会产出一行全NULL的脏数据
                if (r == null || r.getColumns() == null) {
                    continue;
                }
                if (last != null && r.getKey() > last.getKey()) {
                    row = null;
                    return false;
                }
                row = r;
                table.alterRowsIfNeeded(session, row, false);
                return true;
            }
            row = null;
            return false;
        }

        private void createRow() {
            row = cursor.getValue();
            table.alterRowsIfNeeded(session, row, false);
        }
    }
}
