/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.db.table;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.concurrent.CountDownLatch;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.Database;
import com.lealone.db.RunMode;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.index.Cursor;
import com.lealone.db.row.Row;
import com.lealone.db.row.SearchRow;
import com.lealone.db.scheduler.InternalSchedulerBase;
import com.lealone.db.scheduler.SchedulerThread;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.SessionStatus;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueInt;
import com.lealone.db.value.ValueString;
import com.lealone.storage.StorageSetting;
import com.lealone.transaction.Transaction;

public class TableAlterHistory {

    private static final ThreadLocal<Integer> HISTORY_PUMP_DEPTH = new ThreadLocal<>();

    // Negative versions hold durable per-row physical layout evidence in the
    // same table. Real alter-history records always use version >= 1; version 0
    // is the implicit initial layout. Each deferred row owns a unique negative
    // version slot for its table so the primary key (id, version) can find and
    // remove it without disturbing the real history records.
    public static final int DEFERRED_ALTER_TYPE = Integer.MIN_VALUE + 1;

    public static final class DeferredRowMeta {
        public final long rowKey;
        public final int slot;
        public final int metaVersion;

        DeferredRowMeta(long rowKey, int slot, int metaVersion) {
            this.rowKey = rowKey;
            this.slot = slot;
            this.metaVersion = metaVersion;
        }
    }

    public static String getName() {
        return "table_alter_history";
    }

    public static Table findTable(Database db) {
        return db.findSchema(null, "INFORMATION_SCHEMA").findTableOrView(null, getName());
    }

    private Table table;

    public boolean isReady() {
        return table != null;
    }

    public boolean isHistoryTable(Table t) {
        return table != null && table == t;
    }

    public void init(Database db) {
        table = findTable(db);
        if (table != null)
            return;
        db.getSystemSession()
                .executeUpdateLocal("CREATE TABLE IF NOT EXISTS INFORMATION_SCHEMA.table_alter_history" //
                        + " (id int, version int, alter_type int, columns varchar," //
                        + " PRIMARY KEY(id, version))" //
                        + " PARAMETERS(" + StorageSetting.RUN_MODE.name() + "='" //
                        + RunMode.CLIENT_SERVER.name() + "')");
        table = findTable(db);
    }

    public int getVersion(ServerSession session, int id) {
        SearchRow row = table.getTemplateRow();
        row.setValue(0, ValueInt.get(id));
        Cursor cursor = table.getIndexes().get(1).find(session, row, row);
        int version = 0;
        while (cursor.next()) {
            row = cursor.getSearchRow(); // 只用索引字段就能找到version字段了
            if (row.getValue(0).getInt() != id) {
                continue;
            }
            int v = row.getValue(1).getInt();
            if (v > version)
                version = v;
        }
        return version;
    }

    public ArrayList<TableAlterHistoryRecord> getRecords(ServerSession session, int id, int versionMin,
            int versionMax) {
        Row min = table.getTemplateRow();
        min.setValue(0, ValueInt.get(id));
        min.setValue(1, ValueInt.get(versionMin));
        Row max = table.getTemplateRow();
        max.setValue(0, ValueInt.get(id));
        max.setValue(1, ValueInt.get(versionMax));
        Cursor cursor = table.getIndexes().get(1).find(session, min, max);
        ArrayList<TableAlterHistoryRecord> records = new ArrayList<>();
        while (cursor.next()) {
            Row row = cursor.get();
            if (row.getValue(0).getInt() != id) {
                continue;
            }
            int rowVersion = row.getValue(1).getInt();
            if (rowVersion < versionMin || rowVersion > versionMax) {
                continue;
            }
            int alterType = row.getValue(2).getInt();
            String columns = row.getValue(3).getString();
            records.add(new TableAlterHistoryRecord(alterType, columns));
        }
        return records;
    }

    public void addRecord(ServerSession session, int id, int version, int alterType, String columns) {
        Row row = table.getTemplateRow();
        row.setValue(0, ValueInt.get(id));
        row.setValue(1, ValueInt.get(version));
        row.setValue(2, ValueInt.get(alterType));
        row.setValue(3, ValueString.get(columns));
        addRowChecked(session, row, "add alter history id=" + id + ", version=" + version);
    }

    public boolean deleteRecord(ServerSession session, int id, int version) {
        Row row = table.getTemplateRow();
        row.setValue(0, ValueInt.get(id));
        row.setValue(1, ValueInt.get(version));
        Cursor cursor = table.getIndexes().get(1).find(session, row, row);
        boolean removed = false;
        ArrayList<Row> foundRows = new ArrayList<>();
        while (cursor.next()) {
            Row found = cursor.get();
            if (found.getValue(0).getInt() == id && found.getValue(1).getInt() == version) {
                foundRows.add(found);
            }
        }
        for (Row found : foundRows) {
            removeRowChecked(session, found,
                    "delete alter history id=" + id + ", version=" + version);
            removed = true;
        }
        if (removed) {
            Table.invalidateAlterHistoryCache(table.getDatabase(), session, id);
        }
        return removed;
    }

    /**
     * Load durable per-row layout evidence for a table. Deferred rows are
     * stored under negative history versions and a reserved alter_type.
     */
    public HashMap<Long, DeferredRowMeta> getDeferredRows(ServerSession session, int id) {
        HashMap<Long, DeferredRowMeta> result = new HashMap<>();
        Row min = table.getTemplateRow();
        min.setValue(0, ValueInt.get(id));
        min.setValue(1, ValueInt.get(Integer.MIN_VALUE));
        Row max = table.getTemplateRow();
        max.setValue(0, ValueInt.get(id));
        max.setValue(1, ValueInt.get(-1));
        Cursor cursor = table.getIndexes().get(1).find(session, min, max);
        while (cursor.next()) {
            Row row = cursor.get();
            if (row == null) {
                continue;
            }
            if (row.getValue(0).getInt() != id) {
                continue;
            }
            int slot = row.getValue(1).getInt();
            if (slot >= 0) {
                continue;
            }
            if (row.getValue(2).getInt() != DEFERRED_ALTER_TYPE) {
                continue;
            }
            String columns = row.getValue(3).getString();
            int sep = columns.indexOf(':');
            if (sep <= 0) {
                continue;
            }
            long rowKey = Long.parseLong(columns.substring(0, sep));
            int version = Integer.parseInt(columns.substring(sep + 1));
            DeferredRowMeta existing = result.get(Long.valueOf(rowKey));
            if (existing == null || slot < existing.slot) {
                result.put(Long.valueOf(rowKey), new DeferredRowMeta(rowKey, slot, version));
            }
        }
        return result;
    }

    private Row getDeferredRow(ServerSession session, int id, int slot) {
        Row key = table.getTemplateRow();
        key.setValue(0, ValueInt.get(id));
        key.setValue(1, ValueInt.get(slot));
        Cursor cursor = table.getIndexes().get(1).find(session, key, key);
        while (cursor.next()) {
            Row found = cursor.get();
            if (found != null && found.getValue(0).getInt() == id
                    && found.getValue(1).getInt() == slot) {
                return found;
            }
        }
        return null;
    }

    public void addDeferredRow(ServerSession session, int id, int slot, long rowKey,
            int metaVersion) {
        if (slot >= 0) {
            throw new IllegalArgumentException("deferred slot must be negative: " + slot);
        }
        Row row = table.getTemplateRow();
        row.setValue(0, ValueInt.get(id));
        row.setValue(1, ValueInt.get(slot));
        row.setValue(2, ValueInt.get(DEFERRED_ALTER_TYPE));
        row.setValue(3, ValueString.get(Long.toString(rowKey) + ":" + metaVersion));
        addRowChecked(session, row, "add deferred row meta id=" + id + ", rowKey=" + rowKey);
    }

    /**
     * Try once to insert a deferred row without pumping the scheduler. Used
     * while the caller holds row-meta monitors: on lock contention it returns
     * an attempt handle so the caller can distinguish synchronous NEED_WAIT
     * from an operation that is still asynchronously in flight and defer
     * completion (never re-inserting the same key while it is in flight).
     */
    public DeferredRowAddAttempt addDeferredRowIfPossible(ServerSession session, int id, int slot,
            long rowKey, int metaVersion) {
        if (slot >= 0) {
            throw new IllegalArgumentException("deferred slot must be negative: " + slot);
        }
        Row row = table.getTemplateRow();
        row.setValue(0, ValueInt.get(id));
        row.setValue(1, ValueInt.get(slot));
        row.setValue(2, ValueInt.get(DEFERRED_ALTER_TYPE));
        row.setValue(3, ValueString.get(Long.toString(rowKey) + ":" + metaVersion));
        String operation = "add deferred row meta id=" + id + ", rowKey=" + rowKey;
        SessionStatus statusBefore = session == null ? null : session.getStatus();
        RowOperation op = startRowOperation(session, row, true, operation);
        if (op.isDone()) {
            RowAttempt result = op.result();
            if (result.error != null) {
                checkRowOperationResult(result.completed, result.error, result.waitCode, operation);
            }
            if (result.waitCode != 0 && session != null) {
                // 同步NEED_WAIT会留下等待状态/lockWaitInfo；调用方还要继续
                // 执行/排队重试，必须恢复进入前的会话状态。
                session.setLockedBy(statusBefore, null, null);
            }
            return new DeferredRowAddAttempt(session, id, slot, rowKey, metaVersion, null,
                    result, statusBefore, operation);
        }
        // 异步在途：不能当成同步NEED_WAIT重复提交同一个key。返回handle，
        // 由调用方在释放row-meta监视器后等待完成再决定是否重试。
        if (session != null) {
            session.setLockedBy(statusBefore, null, null);
        }
        return new DeferredRowAddAttempt(session, id, slot, rowKey, metaVersion, op,
                new RowAttempt(false, null, Transaction.OPERATION_NEED_WAIT, operation, true),
                statusBefore, operation);
    }

    /**
     * Complete a deferred add attempt after the caller released its row-meta
     * monitors. An async in-flight operation is awaited first; only a real
     * wait/retry result causes the insert to be retried with the same slot.
     */
    public void finishDeferredRowAdd(DeferredRowAddAttempt attempt) {
        if (attempt == null || attempt.isCompleted()) {
            return;
        }
        try {
            if (attempt.operation != null) {
                RowAttempt result = awaitRowOperation(attempt.operation, attempt.session, true);
                if (attempt.session != null) {
                    attempt.session.setLockedBy(attempt.statusBefore, null, null);
                }
                if (result.error != null) {
                    checkRowOperationResult(result.completed, result.error, result.waitCode,
                            attempt.operationName);
                }
                if (!result.completed) {
                    checkRowOperationResult(false, null, 0, attempt.operationName);
                }
                if (result.waitCode == 0) {
                    return; // 在途操作已经成功，绝不再插入同一个key
                }
            } else if (!attempt.needsRetry()) {
                if (attempt.immediate.error != null) {
                    checkRowOperationResult(true, attempt.immediate.error,
                            attempt.immediate.waitCode,
                            attempt.operationName);
                }
                return;
            }
            if (attempt.session == null) {
                throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                        "INFORMATION_SCHEMA.TABLE_ALTER_HISTORY",
                        "lock contention during " + attempt.operationName);
            }
            Row row = table.getTemplateRow();
            row.setValue(0, ValueInt.get(attempt.id));
            row.setValue(1, ValueInt.get(attempt.slot));
            row.setValue(2, ValueInt.get(DEFERRED_ALTER_TYPE));
            row.setValue(3,
                    ValueString.get(Long.toString(attempt.rowKey) + ":" + attempt.metaVersion));
            runRowOperationChecked(attempt.session, row, true, attempt.operationName);
        } finally {
            if (attempt.session != null) {
                attempt.session.setLockedBy(attempt.statusBefore, null, null);
            }
        }
    }

    public static final class DeferredRowAddAttempt {
        final ServerSession session;
        final int id;
        final int slot;
        final long rowKey;
        final int metaVersion;
        final RowOperation operation;
        final RowAttempt immediate;
        final SessionStatus statusBefore;
        final String operationName;

        DeferredRowAddAttempt(ServerSession session, int id, int slot, long rowKey,
                int metaVersion, RowOperation operation, RowAttempt immediate,
                SessionStatus statusBefore, String operationName) {
            this.session = session;
            this.id = id;
            this.slot = slot;
            this.rowKey = rowKey;
            this.metaVersion = metaVersion;
            this.operation = operation;
            this.immediate = immediate;
            this.statusBefore = statusBefore;
            this.operationName = operationName;
        }

        public boolean isCompleted() {
            return immediate.error == null && immediate.waitCode == 0 && immediate.completed;
        }

        public boolean isInFlight() {
            return operation != null && !operation.isDone();
        }

        public boolean needsRetry() {
            return immediate.error == null && immediate.waitCode != 0;
        }
    }

    public void removeDeferredRow(ServerSession session, int id, int slot) {
        Row found = getDeferredRow(session, id, slot);
        if (found != null) {
            removeRowChecked(session, found,
                    "remove deferred row meta id=" + id + ", slot=" + slot);
        }
    }

    /**
     * Attempt to remove a deferred row without blocking the caller. Returns
     * false when the history row is currently locked by another transaction;
     * the caller (which may hold table row-meta monitors that the locking
     * transaction needs to finish its commit) must defer the removal until
     * after commit instead of waiting inline.
     */
    public boolean removeDeferredRowIfPossible(ServerSession session, int id, int slot) {
        Row found = getDeferredRow(session, id, slot);
        if (found == null) {
            return true;
        }
        SessionStatus statusBefore = session == null ? null : session.getStatus();
        // 调用方可能仍持有row-meta监视器：绝不能在这里pump调度器。
        RowAttempt attempt = runRowOperationOnce(session, found, false,
                "remove deferred row meta id=" + id + ", slot=" + slot, false);
        if (attempt.error != null) {
            checkRowOperationResult(attempt.completed, attempt.error, 0, attempt.operation);
        }
        if (!attempt.completed) {
            if (session != null) {
                session.setLockedBy(statusBefore, null, null);
            }
            return false;
        }
        if (attempt.waitCode != 0) {
            if (session != null) {
                session.setLockedBy(statusBefore, null, null);
            }
            return false;
        }
        return true;
    }

    private void addRowChecked(ServerSession session, Row row, String operation) {
        runRowOperationChecked(session, row, true, operation);
    }

    private void removeRowChecked(ServerSession session, Row row, String operation) {
        runRowOperationChecked(session, row, false, operation);
    }

    private static final class RowAttempt {
        final boolean completed;
        final Throwable error;
        final int waitCode;
        final String operation;
        final boolean inFlight;

        RowAttempt(boolean completed, Throwable error, int waitCode, String operation) {
            this(completed, error, waitCode, operation, false);
        }

        RowAttempt(boolean completed, Throwable error, int waitCode, String operation,
                boolean inFlight) {
            this.completed = completed;
            this.error = error;
            this.waitCode = waitCode;
            this.operation = operation;
            this.inFlight = inFlight;
        }
    }

    private static final class RowOperation {
        final CountDownLatch latch = new CountDownLatch(1);
        final Throwable[] error = new Throwable[1];
        final int[] waitCode = new int[1];
        final boolean[] completed = new boolean[1];
        final String operation;

        RowOperation(String operation) {
            this.operation = operation;
        }

        boolean isDone() {
            return latch.getCount() == 0;
        }

        RowAttempt result() {
            return new RowAttempt(completed[0], error[0], waitCode[0], operation);
        }
    }

    private RowOperation startRowOperation(ServerSession session, Row row, boolean add,
            String operation) {
        final RowOperation op = new RowOperation(operation);
        final AsyncResultHandler<Integer> handler = ar -> {
            try {
                op.completed[0] = true;
                captureRowResult(ar, operation, op.error, op.waitCode);
            } finally {
                op.latch.countDown();
            }
        };
        try {
            if (add) {
                table.addRow(session, row, handler);
            } else {
                table.removeRow(session, row, false, handler);
            }
        } catch (RuntimeException e) {
            op.error[0] = e;
            op.latch.countDown();
        } catch (Error e) {
            op.latch.countDown();
            throw e;
        }
        return op;
    }

    private RowAttempt awaitRowOperation(RowOperation op, ServerSession session,
            boolean allowPump) {
        if (op.latch.getCount() > 0) {
            if (session == null) {
                throw DbException.getInternalError(
                        "table alter history operation did not complete synchronously: "
                                + op.operation);
            }
            if (!allowPump) {
                return new RowAttempt(false, null, Transaction.OPERATION_NEED_WAIT, op.operation,
                        true);
            }
            long deadline = System.currentTimeMillis() + lockTimeout(session);
            while (op.latch.getCount() > 0) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                            "INFORMATION_SCHEMA.TABLE_ALTER_HISTORY",
                            "async completion timeout during " + op.operation);
                }
                pumpScheduler(session, remaining);
            }
        }
        return op.result();
    }

    private RowAttempt runRowOperationOnce(ServerSession session, Row row, boolean add,
            String operation) {
        return runRowOperationOnce(session, row, add, operation, true);
    }

    private RowAttempt runRowOperationOnce(ServerSession session, Row row, boolean add,
            String operation, boolean allowPump) {
        RowOperation op = startRowOperation(session, row, add, operation);
        return awaitRowOperation(op, session, allowPump);
    }

    private void runRowOperationChecked(ServerSession session, Row row, boolean add,
            String operation) {
        long timeout = lockTimeout(session);
        long deadline = System.currentTimeMillis() + timeout;
        SessionStatus statusBefore = session == null ? null : session.getStatus();
        Value[] addValues = add && row.getColumns() != null ? row.getColumns().clone() : null;
        long removeKey = add ? 0L : row.getKey();
        boolean waited = false;
        int attempt = 0;
        try {
            while (true) {
                Row attemptRow = row;
                if (attempt > 0) {
                    if (add) {
                        if (addValues == null) {
                            return;
                        }
                        attemptRow = new Row(addValues.clone());
                    } else {
                        // The previously fetched row object may reference the
                        // old (now closed) lock owner of the history row;
                        // re-read the live row before retrying the removal.
                        attemptRow = session == null ? null : table.getRow(session, removeKey);
                        if (attemptRow == null || attemptRow.getColumns() == null) {
                            return;
                        }
                    }
                }
                RowAttempt result = runRowOperationOnce(session, attemptRow, add, operation);
                if (result.error != null) {
                    checkRowOperationResult(result.completed, result.error, result.waitCode,
                            operation);
                }
                if (!result.completed) {
                    checkRowOperationResult(false, null, 0, operation);
                }
                if (result.waitCode == 0) {
                    return;
                }
                // Lock contention on the history row: wait for the owning
                // transaction and retry the same transactional row operation
                // instead of silently dropping it (which would leave stale or
                // duplicate per-row evidence) or failing the whole statement.
                if (session == null) {
                    throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                            "INFORMATION_SCHEMA.TABLE_ALTER_HISTORY",
                            "lock contention during " + operation);
                }
                waited = true;
                attempt++;
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    session.setLockedBy(statusBefore, null, null);
                    throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                            "INFORMATION_SCHEMA.TABLE_ALTER_HISTORY",
                            "lock contention during " + operation);
                }
                pumpScheduler(session, remaining);
                // Clear the wait marker before retrying the row operation.
                session.setLockedBy(statusBefore, null, null);
            }
        } finally {
            if (waited && session != null) {
                session.setLockedBy(statusBefore, null, null);
            }
        }
    }

    private long lockTimeout(ServerSession session) {
        int timeout = session == null ? 0 : session.getLockTimeout();
        if (timeout <= 0 && table != null && table.getDatabase() != null) {
            timeout = table.getDatabase().getSettings().defaultLockTimeout;
        }
        return timeout > 0 ? timeout : 2000;
    }

    private static void pumpScheduler(ServerSession session, long remaining) {
        if (SchedulerThread.isScheduler() && session != null
                && session.getScheduler() != null) {
            Integer depth = HISTORY_PUMP_DEPTH.get();
            if (depth == null || depth.intValue() <= 0) {
                HISTORY_PUMP_DEPTH.set(Integer.valueOf(1));
                try {
                    if (session.getScheduler() instanceof InternalSchedulerBase) {
                        ((InternalSchedulerBase) session.getScheduler())
                                .executeNextStatementExcluding(session);
                    } else {
                        session.getScheduler().executeNextStatement();
                    }
                } catch (Throwable ignore) {
                } finally {
                    HISTORY_PUMP_DEPTH.remove();
                }
            }
            Thread.yield();
        } else {
            try {
                Thread.sleep(Math.min(remaining, 5));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void captureRowResult(AsyncResult<Integer> ar, String operation,
            Throwable[] error, int[] waitCode) {
        if (!ar.isSucceeded()) {
            Throwable cause = ar.getCause();
            error[0] = cause != null ? cause : DbException.get(ErrorCode.GENERAL_ERROR_1,
                    "table alter history operation failed: " + operation);
            return;
        }
        Integer result = ar.getResult();
        if (result == null || result.intValue() == Transaction.OPERATION_COMPLETE) {
            return;
        }
        int code = result.intValue();
        if (code == Transaction.OPERATION_DATA_DUPLICATE) {
            error[0] = DbException.get(ErrorCode.DUPLICATE_KEY_1,
                    "INFORMATION_SCHEMA.TABLE_ALTER_HISTORY (" + operation + ")");
        } else if (code == Transaction.OPERATION_NEED_WAIT
                || code == Transaction.OPERATION_NEED_RETRY) {
            waitCode[0] = code;
        } else {
            error[0] = DbException.get(ErrorCode.GENERAL_ERROR_1,
                    "unexpected table alter history result " + code + ": " + operation);
        }
    }

    private static void checkRowOperationResult(boolean completed, Throwable error, int waitCode,
            String operation) {
        if (error != null) {
            if (error instanceof RuntimeException) {
                throw (RuntimeException) error;
            }
            if (error instanceof Error) {
                throw (Error) error;
            }
            throw DbException.convert(error);
        }
        if (!completed) {
            throw DbException.getInternalError(
                    "table alter history operation did not complete synchronously: " + operation);
        }
        if (waitCode != 0) {
            throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                    "INFORMATION_SCHEMA.TABLE_ALTER_HISTORY",
                    "lock contention during " + operation);
        }
    }

    public void removeAllDeferredRows(ServerSession session, int id) {
        Row min = table.getTemplateRow();
        min.setValue(0, ValueInt.get(id));
        min.setValue(1, ValueInt.get(Integer.MIN_VALUE));
        Row max = table.getTemplateRow();
        max.setValue(0, ValueInt.get(id));
        max.setValue(1, ValueInt.get(-1));
        ArrayList<Row> rows = new ArrayList<>();
        Cursor cursor = table.getIndexes().get(1).find(session, min, max);
        while (cursor.next()) {
            Row row = cursor.get();
            if (row != null && row.getValue(0).getInt() == id
                    && row.getValue(1).getInt() < 0
                    && row.getValue(2).getInt() == DEFERRED_ALTER_TYPE) {
                rows.add(row);
            }
        }
        for (Row row : rows) {
            int slot = row.getValue(1).getInt();
            removeRowChecked(session, row,
                    "remove all deferred row meta id=" + id + ", slot=" + slot);
        }
    }

    public void deleteRecords(ServerSession session, int id) {
        Row min = table.getTemplateRow();
        min.setValue(0, ValueInt.get(id));
        min.setValue(1, ValueInt.get(Integer.MIN_VALUE));
        Row max = table.getTemplateRow();
        max.setValue(0, ValueInt.get(id));
        max.setValue(1, ValueInt.get(Integer.MAX_VALUE));
        ArrayList<Row> rows = new ArrayList<>();
        Cursor cursor = table.getIndexes().get(1).find(session, min, max);
        while (cursor.next()) {
            Row row = cursor.get();
            if (row != null && row.getValue(0).getInt() == id) {
                rows.add(row);
            }
        }
        for (Row row : rows) {
            removeRowChecked(session, row, "delete all alter history id=" + id);
        }
        // Callers (StandardTable/DropTable) clear the dropped table's in-memory
        // alter-history cache themselves. Do not scan all schema objects here:
        // this method runs during schema rollback/cleanup handlers where a DDL
        // schema enumeration can prematurely invalidate the object being
        // rolled back before its id is released.
    }

    /**
     * Schedule removal of a superseded deferred-row evidence slot after the
     * current transaction commits. Used when the slot row was locked by another
     * transaction that is still committing (for example while the caller holds
     * row-meta monitors that the committing transaction needs).
     */
    public void scheduleDeferredRowRemoval(Database db, int tableId, int slot, long rowKey) {
        if (db == null || tableId <= 0 || slot >= 0) {
            return;
        }
        if (table == null || table.isInvalid()) {
            return;
        }
        final long expectedToken = db.getObjectIdToken(tableId);
        Table.scheduleDeferredCleanup(
                () -> removeDeferredRowForCleanup(db, tableId, slot, rowKey, expectedToken));
    }

    private static long parseDeferredRowKey(Row row) {
        if (row == null || row.getColumns() == null) {
            return Long.MIN_VALUE;
        }
        try {
            if (row.getValue(2).getInt() != DEFERRED_ALTER_TYPE) {
                return Long.MIN_VALUE;
            }
            String columns = row.getValue(3).getString();
            if (columns == null) {
                return Long.MIN_VALUE;
            }
            int sep = columns.indexOf(':');
            if (sep <= 0) {
                return Long.MIN_VALUE;
            }
            return Long.parseLong(columns.substring(0, sep));
        } catch (RuntimeException e) {
            return Long.MIN_VALUE;
        }
    }

    private boolean removeDeferredRowForCleanup(Database db, int tableId, int slot, long rowKey,
            long expectedToken) {
        if (db == null || !db.isInitialized() || tableId <= 0 || slot >= 0 || table == null
                || table.isInvalid()) {
            return true;
        }
        if (!db.isObjectIdGenerationCurrent(tableId, expectedToken)) {
            // The id was released/reallocated to a new table: the old slot
            // cleanup must never delete the new table's deferred evidence.
            return true;
        }
        ServerSession cleanup = null;
        try {
            cleanup = new ServerSession(db, db.getSystemUser(), -1);
            ServerSession systemSession = db.getSystemSession();
            if (systemSession != null) {
                cleanup.setScheduler(systemSession.getScheduler());
            }
            cleanup.setAutoCommit(false);
            cleanup.getTransaction();
            Row found = getDeferredRow(cleanup, tableId, slot);
            if (found != null) {
                long foundRowKey = parseDeferredRowKey(found);
                if (rowKey != Long.MIN_VALUE && foundRowKey != rowKey) {
                    cleanup.rollback();
                    return true;
                }
                if (!db.isObjectIdGenerationCurrent(tableId, expectedToken)) {
                    cleanup.rollback();
                    return true;
                }
                removeRowChecked(cleanup, found,
                        "remove deferred row meta id=" + tableId + ", slot=" + slot);
                if (!db.isObjectIdGenerationCurrent(tableId, expectedToken)) {
                    cleanup.rollback();
                    return true;
                }
            }
            cleanup.commit();
            return true;
        } catch (Throwable t) {
            if (cleanup != null) {
                try {
                    cleanup.rollback();
                } catch (Throwable ignore) {
                }
            }
            return false;
        } finally {
            if (cleanup != null) {
                try {
                    cleanup.setAutoCommit(true);
                    cleanup.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    /**
     * Try once to delete all history rows for a removed table using a
     * short-lived cleanup session. Returns false when a history row is still
     * locked (for example by the transaction whose unlock handler triggered
     * this cleanup, which will release the lock after the handler returns);
     * callers in lock-handler paths must schedule a retry instead of blocking
     * there, because the lock holder is the current thread.
     */
    public boolean deleteRecordsForCleanup(Database db, int id) {
        return deleteRecordsForCleanup(db, id, db == null ? 0L : db.getObjectIdToken(id));
    }

    public boolean deleteRecordsForCleanup(Database db, int id, long expectedToken) {
        if (db == null || !db.isInitialized() || id <= 0 || table == null || table.isInvalid()) {
            return true;
        }
        if (!db.isObjectIdTokenUnchanged(id, expectedToken)) {
            return true;
        }
        ServerSession cleanup = null;
        try {
            cleanup = new ServerSession(db, db.getSystemUser(), -1);
            ServerSession systemSession = db.getSystemSession();
            if (systemSession != null) {
                cleanup.setScheduler(systemSession.getScheduler());
            }
            cleanup.setAutoCommit(false);
            cleanup.getTransaction();
            if (!deleteRecordsOnce(cleanup, id, expectedToken)) {
                cleanup.rollback();
                return false;
            }
            if (!db.isObjectIdTokenUnchanged(id, expectedToken)) {
                cleanup.rollback();
                return true;
            }
            cleanup.commit();
            return true;
        } catch (Throwable t) {
            if (cleanup != null) {
                try {
                    cleanup.rollback();
                } catch (Throwable ignore) {
                }
            }
            return false;
        } finally {
            if (cleanup != null) {
                try {
                    cleanup.setAutoCommit(true);
                    cleanup.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    /**
     * Attempt to delete history rows without blocking. Returns false only on
     * lock contention (wait/retry); real row operation errors are thrown.
     */
    private boolean deleteRecordsOnce(ServerSession session, int id, long expectedToken) {
        Database db = session.getDatabase();
        if (db != null && !db.isObjectIdTokenUnchanged(id, expectedToken)) {
            return true;
        }
        Row min = table.getTemplateRow();
        min.setValue(0, ValueInt.get(id));
        min.setValue(1, ValueInt.get(Integer.MIN_VALUE));
        Row max = table.getTemplateRow();
        max.setValue(0, ValueInt.get(id));
        max.setValue(1, ValueInt.get(Integer.MAX_VALUE));
        ArrayList<Row> rows = new ArrayList<>();
        Cursor cursor = table.getIndexes().get(1).find(session, min, max);
        while (cursor.next()) {
            Row row = cursor.get();
            if (row != null && row.getValue(0).getInt() == id) {
                rows.add(row);
            }
        }
        for (Row row : rows) {
            if (db != null && !db.isObjectIdTokenUnchanged(id, expectedToken)) {
                return true;
            }
            String operation = "delete all alter history id=" + id;
            RowAttempt attempt = runRowOperationOnce(session, row, false, operation);
            if (attempt.error != null) {
                checkRowOperationResult(attempt.completed, attempt.error, 0, operation);
            }
            if (!attempt.completed) {
                checkRowOperationResult(false, null, 0, operation);
            }
            if (attempt.waitCode != 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * Schedule a retry of history-row cleanup for a removed table. Captures the
     * object id token so a reallocated table reusing the same id is never
     * cleaned up by mistake (new-table creation cleans stale rows before use).
     */
    public void scheduleDeleteRecordsForCleanup(Database db, int tableId) {
        if (db == null || tableId <= 0 || table == null || table.isInvalid()) {
            return;
        }
        final long expectedToken = db.getObjectIdToken(tableId);
        Table.scheduleDeferredCleanup(() -> {
            if (db == null || !db.isInitialized() || table == null || table.isInvalid()) {
                return true;
            }
            if (!db.isObjectIdTokenUnchanged(tableId, expectedToken)) {
                // The id was reallocated to a new object; its creation already
                // cleaned stale rows for this id which now belong to it.
                return true;
            }
            return deleteRecordsForCleanup(db, tableId, expectedToken);
        });
    }

}
