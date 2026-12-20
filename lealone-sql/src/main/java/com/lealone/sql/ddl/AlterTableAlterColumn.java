/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.sql.ddl;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.Database;
import com.lealone.db.TransactionalDbObjects;
import com.lealone.db.DbObject;
import com.lealone.db.DbObjectType;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.auth.Right;
import com.lealone.db.index.Cursor;
import com.lealone.db.index.Index;
import com.lealone.db.index.IndexType;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.result.Result;
import com.lealone.db.row.Row;
import com.lealone.db.schema.Schema;
import com.lealone.db.schema.Sequence;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.StandardTable;
import com.lealone.db.table.Table;
import com.lealone.db.table.TableAlterHistoryRecord;
import com.lealone.db.table.TableView;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueNull;
import com.lealone.sql.PreparedSQLStatement;
import com.lealone.sql.SQLStatement;
import com.lealone.sql.expression.Expression;
import com.lealone.sql.expression.visitor.DependenciesVisitor;
import com.lealone.sql.expression.visitor.ExpressionVisitorFactory;
import com.lealone.sql.optimizer.TableFilter;

/**
 * This class represents the statements
 * ALTER TABLE ADD,
 * ALTER TABLE ADD IF NOT EXISTS,
 * ALTER TABLE ALTER COLUMN,
 * ALTER TABLE ALTER COLUMN RESTART,
 * ALTER TABLE ALTER COLUMN SELECTIVITY,
 * ALTER TABLE ALTER COLUMN SET DEFAULT,
 * ALTER TABLE ALTER COLUMN SET NOT NULL,
 * ALTER TABLE ALTER COLUMN SET NULL,
 * ALTER TABLE DROP COLUMN
 * 
 * @author H2 Group
 * @author zhh
 */
public class AlterTableAlterColumn extends SchemaStatement {

    private int type;
    private Table table;
    private Column oldColumn;
    private Column newColumn;
    private Expression defaultExpression;
    private Expression computedExpression;
    private Expression newSelectivity;
    private String addBefore;
    private String addAfter;
    private boolean ifNotExists;
    private boolean ifExists;
    private ArrayList<Column> columnsToAdd;
    private ArrayList<AlterTableAddConstraint> constraintCommands;
    private boolean postMaterializationValidation;

    private static final String HISTORY_V2_PREFIX = "V2:";

    public AlterTableAlterColumn(ServerSession session, Schema schema) {
        super(session, schema);
    }

    @Override
    public int getType() {
        return type;
    }

    public void setType(int type) {
        this.type = type;
    }

    public void setTable(Table table) {
        this.table = table;
    }

    public void setOldColumn(Column oldColumn) {
        this.oldColumn = oldColumn;
    }

    public void setNewColumn(Column newColumn) {
        this.newColumn = newColumn;
    }

    public void setDefaultExpression(Expression defaultExpression) {
        this.defaultExpression = defaultExpression;
    }

    public void setComputedExpression(Expression computedExpression) {
        this.computedExpression = computedExpression;
    }

    public void setSelectivity(Expression selectivity) {
        newSelectivity = selectivity;
    }

    public void setAddBefore(String before) {
        this.addBefore = before;
    }

    public void setAddAfter(String after) {
        this.addAfter = after;
    }

    public void setIfNotExists(boolean ifNotExists) {
        this.ifNotExists = ifNotExists;
    }

    public void setIfExists(boolean ifExists) {
        this.ifExists = ifExists;
    }

    public void setNewColumns(ArrayList<Column> columnsToAdd) {
        this.columnsToAdd = columnsToAdd;
    }

    public void addConstraintCommand(AlterTableAddConstraint command) {
        if (constraintCommands == null) {
            constraintCommands = new ArrayList<>();
        }
        constraintCommands.add(command);
    }

    private boolean hasNamedAddColumnConstraints() {
        if (columnsToAdd == null) {
            return false;
        }
        if (constraintCommands != null && !constraintCommands.isEmpty()) {
            return true;
        }
        for (Column column : columnsToAdd) {
            if (column.getNotNullConstraintName() != null) {
                return true;
            }
        }
        return false;
    }

    @Override
    public int update() {
        session.getUser().checkRight(table, Right.ALL);
        boolean needsConstraintLock = type == SQLStatement.ALTER_TABLE_ADD_COLUMN
                && hasNamedAddColumnConstraints();
        boolean[] schemaLockNew = new boolean[1];
        DbObjectLock lock = trySchemaLock(schema, DbObjectType.TABLE_OR_VIEW, session,
                schemaLockNew);
        if (lock == null) {
            return -1;
        }
        DbObjectLock addConstraintLock = null;
        boolean addConstraintLockNew = false;
        if (needsConstraintLock) {
            boolean[] constraintLockNew = new boolean[1];
            addConstraintLock = trySchemaLock(schema, DbObjectType.CONSTRAINT, session,
                    constraintLockNew);
            if (addConstraintLock == null) {
                releaseSchemaLock(lock, schemaLockNew[0], session);
                return -1;
            }
            addConstraintLockNew = constraintLockNew[0];
        }
        boolean[] tableLockNew = new boolean[1];
        if (!table.tryExclusiveLock(session, tableLockNew)) {
            releaseSchemaLock(addConstraintLock, addConstraintLockNew, session);
            releaseSchemaLock(lock, schemaLockNew[0], session);
            return -1;
        }
        try {
            table.retryPendingLayoutRestore(session);
        } catch (RuntimeException e) {
            if (tableLockNew[0]) {
                try {
                    table.releaseExclusiveLock(session);
                } catch (RuntimeException ignore) {
                }
            }
            releaseSchemaLock(addConstraintLock, addConstraintLockNew, session);
            releaseSchemaLock(lock, schemaLockNew[0], session);
            throw e;
        }

        Database db = session.getDatabase();
        db.checkObjectLiveForDdl(session, table);
        db.trackInPlaceObjectUpdate(session, table, lock);
        table.checkSupportAlter();
        if (newColumn != null && !newColumn.isComputed()) {
            checkDefaultReferencesTable((Expression) newColumn.getDefaultExpression());
        }
        if (columnsToAdd != null) {
            for (Column column : columnsToAdd) {
                if (!column.isComputed()) {
                    checkDefaultReferencesTable((Expression) column.getDefaultExpression());
                }
            }
        }
        switch (type) {
        case SQLStatement.ALTER_TABLE_ALTER_COLUMN_NOT_NULL: {
            if (!oldColumn.isNullable()) {
                // no change
                break;
            }
            checkNoNullValues();
            registerColumnRollback(lock, oldColumn);
            oldColumn.setNullable(false);
            db.updateMeta(session, table);
            table.setModified();
            break;
        }
        case SQLStatement.ALTER_TABLE_ALTER_COLUMN_NULL: {
            if (oldColumn.isNullable()) {
                // no change
                break;
            }
            checkNullable();
            registerColumnRollback(lock, oldColumn);
            oldColumn.setNullable(true);
            db.updateMeta(session, table);
            table.setModified();
            break;
        }
        case SQLStatement.ALTER_TABLE_ALTER_COLUMN_DEFAULT: {
            if (oldColumn.isComputed()) {
                throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                        "Column is a generated column: " + oldColumn.getSQL());
            }
            if (oldColumn.isAutoIncrement() || oldColumn.getSequence() != null) {
                throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                        "Column is an identity column: " + oldColumn.getSQL());
            }
            Sequence sequence = oldColumn.getSequence();
            checkDefaultReferencesTable(defaultExpression);
            registerColumnRollback(lock, oldColumn);
            Column oldSnapshot = oldColumn.getClone();
            try {
                oldColumn.setSequence(null);
                oldColumn.setDefaultExpression(session, defaultExpression);
                removeSequence(sequence, lock);
                db.updateMeta(session, table);
                table.setModified();
            } catch (RuntimeException e) {
                oldColumn.restoreFromSnapshot(oldSnapshot);
                throw e;
            }
            break;
        }
        case SQLStatement.ALTER_TABLE_ALTER_COLUMN_CHANGE_TYPE: {
            if (newColumn.isComputed()) {
                throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                        "Cannot alter column type to a generated column: " + newColumn.getSQL());
            }
            if (oldColumn.isComputed()) {
                if (oldColumn.getType() != newColumn.getType()
                        || oldColumn.getPrecision() != newColumn.getPrecision()
                        || oldColumn.getScale() != newColumn.getScale()
                        || oldColumn.isNullable() != newColumn.isNullable()) {
                    throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                            "Cannot alter type of generated column: " + oldColumn.getSQL());
                }
                break;
            }
            if (oldColumn.isPrimaryKey() && table instanceof StandardTable
                    && ((StandardTable) table).isMainIndexColumn(oldColumn)) {
                switch (newColumn.getType()) {
                case Value.BYTE:
                case Value.SHORT:
                case Value.INT:
                case Value.LONG:
                    break;
                default:
                    throw DbException.getUnsupportedException(
                            "Changing an integer primary key column to a non-integer type: "
                                    + oldColumn.getSQL());
                }
            }
            // if the change is only increasing the precision, then we don't
            // need to copy the table because the length is only a constraint,
            // and does not affect the storage structure.
            if (newColumn.getNotNullConstraintName() == null
                    && oldColumn.getNotNullConstraintName() != null && !newColumn.isNullable()) {
                newColumn.setNotNullConstraintName(oldColumn.getNotNullConstraintName());
            }
            Column oldColumnSnapshot = oldColumn.getClone();
            int oldVersion = table.getVersion();
            if (oldColumn.isWideningConversion(newColumn)) {
                registerColumnRollback(lock, oldColumn);
                try {
                    convertAutoIncrementColumn(newColumn, lock);
                    oldColumn.copy(newColumn);
                    db.updateMeta(session, table);
                    table.setModified();
                } catch (RuntimeException e) {
                    oldColumn.restoreFromSnapshot(oldColumnSnapshot);
                    throw e;
                }
            } else {
                Column[] oldColumns = table.getColumns();
                registerColumnRollback(lock, oldColumn);
                ArrayList<Table.RowSnapshot> rowSnapshots = table.snapshotRows(session);
                int historyVersion = 0;
                try {
                    oldColumn.setSequence(null);
                    oldColumn.setDefaultExpression(session, null);
                    oldColumn.setConvertNullToDefault(false);
                    if (oldColumn.isNullable() && !newColumn.isNullable()) {
                        checkNoNullValues();
                    } else if (!oldColumn.isNullable() && newColumn.isNullable()) {
                        checkNullable();
                    }
                    convertAutoIncrementColumn(newColumn, lock);
                    historyVersion = addTableAlterHistoryRecords(rowSnapshots);
                } catch (RuntimeException e) {
                    oldColumn.restoreFromSnapshot(oldColumnSnapshot);
                    throw e;
                }
                final int rollbackOldVersion = oldVersion;
                final int rollbackHistoryVersion = historyVersion;
                final Column oldSnapshot = oldColumnSnapshot;
                final Column[] rollbackNewColumns = table.getColumns();
                final int rollbackChangedPosition = oldColumn.getColumnId();
                final long rollbackTransactionId = session.getTransaction().getTransactionId();
                table.addDdlAction(session, lock, () -> {
                    if (table.getVersion() == rollbackOldVersion) {
                        // A statement-failure catch already restored this layout
                        // (and deleted/uncached its history record); do not run
                        // the rollback action a second time on transaction end.
                        return;
                    }
                    if (table.hasPendingLayoutRestore()) {
                        // A later DDL in the same transaction could not roll back
                        // yet and registered a retryable pending restore. Chain
                        // this earlier DDL's restore after it so the table
                        // unwinds all the way to the transaction-start layout.
                        registerRetryableChangeTypeBranchRestore(table, oldColumns,
                                rollbackNewColumns, rollbackChangedPosition, rollbackOldVersion,
                                rollbackHistoryVersion, rowSnapshots, rollbackTransactionId,
                                oldColumn, oldSnapshot);
                        return;
                    }
                    if (table.getVersion() != rollbackHistoryVersion) {
                        throw DbException.getInternalError("table " + table.getName()
                                + " layout changed before CHANGE TYPE rollback (version="
                                + table.getVersion() + ", expected=" + rollbackHistoryVersion
                                + ")");
                    }
                    // Compute the whole restore plan first and publish rows,
                    // indexes, columns, version and history cache atomically
                    // under the layout publish critical section.
                    boolean publishLocked = false;
                    boolean restoreDeferred = false;
                    try {
                        // Hash-only writers are coordinated through the hash
                        // overlay; standard secondary indexes have no overlay
                        // so wait for the active writer like the old DDL gate.
                        if (table.hasStandardIndexForChangeType(oldColumns, rollbackNewColumns,
                                rollbackChangedPosition)) {
                            table.acquireLayoutPublishForDdl(session, "CHANGE TYPE rollback");
                        } else {
                            table.acquireLayoutPublishForChangeType(session,
                                    "CHANGE TYPE rollback");
                        }
                        publishLocked = true;
                        table.restoreChangeTypeRollbackAtomic(session, oldColumns,
                                rollbackNewColumns, rollbackChangedPosition, rollbackOldVersion,
                                rollbackHistoryVersion, rowSnapshots, rollbackTransactionId);
                        oldColumn.restoreFromSnapshot(oldSnapshot);
                        table.setModified();
                    } catch (RuntimeException e) {
                        if (table.isRetryableLayoutConcurrencyError(e)) {
                            // 并发writer仍持有未提交的新布局行/索引状态：保持
                            // 可重试pending restore，绝不永久markLayoutUnavailable。
                            restoreDeferred = true;
                            registerRetryableChangeTypeBranchRestore(table, oldColumns,
                                    rollbackNewColumns, rollbackChangedPosition,
                                    rollbackOldVersion, rollbackHistoryVersion, rowSnapshots,
                                    rollbackTransactionId, oldColumn, oldSnapshot);
                        } else {
                            table.markLayoutUnavailable(e);
                        }
                        throw e;
                    } finally {
                        if (publishLocked) {
                            table.unlockLayoutPublish();
                        }
                    }
                    if (!restoreDeferred) {
                        removeHistoryRecordAfterRollback(rollbackHistoryVersion);
                    }
                }, null);
            }
            break;
        }
        case SQLStatement.ALTER_TABLE_ADD_COLUMN: {
            // ifNotExists only supported for single column add
            if (ifNotExists && columnsToAdd.size() == 1
                    && table.doesColumnExist(columnsToAdd.get(0).getName())) {
                break;
            }
            if (table.isTemporary()) {
                throw DbException.getUnsupportedException("TEMP TABLE");
            }
            Column[] oldColumns = table.getColumns();
            int position;
            if (addBefore != null) {
                position = table.getColumn(addBefore).getColumnId();
            } else if (addAfter != null) {
                position = table.getColumn(addAfter).getColumnId() + 1;
            } else {
                position = oldColumns.length;
            }
            ArrayList<String> addedConstraintNames = new ArrayList<>();
            ArrayList<String> addedColumnNames = new ArrayList<>();
            TableFilter computedFilter = null;
            for (Column column : columnsToAdd) {
                if (table.doesColumnExist(column.getName())) {
                    throw DbException.get(ErrorCode.DUPLICATE_COLUMN_NAME_1, column.getName());
                }
                for (String existingName : addedColumnNames) {
                    if (table.getDatabase().equalsIdentifiers(existingName, column.getName())) {
                        throw DbException.get(ErrorCode.DUPLICATE_COLUMN_NAME_1, column.getName());
                    }
                }
                addedColumnNames.add(column.getName());
                if (column.isComputed()) {
                    if (computedFilter == null) {
                        computedFilter = new TableFilter(session, table, null, false, null);
                    }
                    column.prepareExpression(session, computedFilter);
                }
            }
            boolean hasConstraints = constraintCommands != null && !constraintCommands.isEmpty();
            boolean hasNamedConstraints = hasConstraints;
            if (!hasNamedConstraints) {
                for (Column column : columnsToAdd) {
                    if (column.getNotNullConstraintName() != null) {
                        hasNamedConstraints = true;
                        break;
                    }
                }
            }
            DbObjectLock constraintLock = addConstraintLock;
            if (hasNamedConstraints) {
                if (constraintLock == null) {
                    // The lock was acquired before the table lock in the fixed
                    // schema-lock -> table-lock order; reaching here means the
                    // statement was built inconsistently.
                    throw DbException.getInternalError(
                            "missing CONSTRAINT lock for ALTER TABLE ADD COLUMN");
                }
                for (Column column : columnsToAdd) {
                    String notNullName = column.getNotNullConstraintName();
                    if (notNullName != null) {
                        validateNewConstraintName(notNullName, addedConstraintNames);
                    }
                }
                if (hasConstraints) {
                    for (AlterTableAddConstraint command : constraintCommands) {
                        String name = command.getConstraintName();
                        if (name != null) {
                            validateNewConstraintName(name, addedConstraintNames);
                        }
                    }
                }
            }
            int oldVersion = table.getVersion();
            final ArrayList<Table.RowSnapshot> rowSnapshots = table.snapshotRows(session);
            postMaterializationValidation = false;
            ArrayList<Sequence> createdSequences = new ArrayList<>();
            boolean columnsApplied = false;
            int historyVersion = 0;
            boolean metaUpdated = false;
            int appliedConstraints = 0;
            boolean retry = false;
            try {
                for (Column column : columnsToAdd) {
                    if (column.isAutoIncrement()) {
                        int objId = getObjectId();
                        column.convertAutoIncrementToSequence(session, getSchema(), objId,
                                table.isTemporary(), lock);
                        Sequence sequence = column.getSequence();
                        if (sequence != null) {
                            createdSequences.add(sequence);
                            table.addSequence(sequence);
                        }
                    }
                }
                validateAddColumnConstraints(oldColumns, position);
                ArrayList<Column> newColumns = new ArrayList<>(
                        oldColumns.length + columnsToAdd.size());
                for (Column col : oldColumns) {
                    newColumns.add(col.getClone());
                }
                int p = position;
                for (Column column : columnsToAdd) {
                    newColumns.add(p++, column);
                }
                StringBuilder buff = new StringBuilder(HISTORY_V2_PREFIX);
                buff.append(position).append(':');
                for (Column column : columnsToAdd) {
                    String sql = column.getCreateSQL();
                    buff.append(sql.length()).append(':').append(sql);
                }
                String historyColumns = buff.toString();
                int newVersion = oldVersion + 1;
                TableAlterHistoryRecord historyRecord = new TableAlterHistoryRecord(type,
                        historyColumns);
                // Persist the history row before publishing the in-memory
                // layout; the in-memory history cache makes it immediately
                // usable by other sessions even before commit.
                db.getTableAlterHistory().addRecord(session, table.getId(), newVersion, type,
                        historyColumns);
                historyVersion = newVersion;
                table.lockLayoutPublish(session);
                try {
                    table.setNewColumns(session, newColumns.toArray(new Column[0]));
                    columnsApplied = true;
                    table.cacheAlterHistoryRecord(newVersion, historyRecord);
                    table.incrementAndGetVersion();
                } finally {
                    table.unlockLayoutPublish();
                }
                // Materialize existing rows now, before any secondary index for
                // the new column is created. Lazy materialization after an index
                // exists would try to remove old (shorter) rows from the new
                // index and corrupt/fail index maintenance.
                materializeAddedColumns();
                if (postMaterializationValidation) {
                    validateMaterializedAddedColumns();
                }
                if (hasConstraints) {
                    for (AlterTableAddConstraint command : constraintCommands) {
                        int result = command.update(constraintLock);
                        if (result == -1) {
                            retry = true;
                            break;
                        }
                        appliedConstraints++;
                    }
                }
                if (!retry) {
                    checkViewsAreValid(table);
                    db.updateMeta(session, table);
                    metaUpdated = true;
                    table.setModified();
                }
            } catch (RuntimeException e) {
                try {
                    rollbackAddColumns(oldColumns, position, columnsToAdd.size(), oldVersion,
                            createdSequences, constraintLock, lock, appliedConstraints,
                            historyVersion, columnsApplied, metaUpdated, false, -1,
                            rowSnapshots);
                } catch (RuntimeException rollbackError) {
                    if (rollbackError != e) {
                        e.addSuppressed(rollbackError);
                    }
                }
                throw e;
            }
            if (retry) {
                rollbackAddColumns(oldColumns, position, columnsToAdd.size(), oldVersion,
                        createdSequences, constraintLock, lock, appliedConstraints, historyVersion,
                        columnsApplied, metaUpdated, false, -1, rowSnapshots);
                session.rollbackRetryAttempt();
                if (tableLockNew[0]) {
                    table.releaseExclusiveLock(session);
                }
                releaseSchemaLock(addConstraintLock, addConstraintLockNew, session);
                releaseSchemaLock(lock, schemaLockNew[0], session);
                return -1;
            }
            final Column[] rollbackColumns = oldColumns;
            final int rollbackPosition = position;
            final int rollbackAddedCount = columnsToAdd.size();
            final int rollbackOldVersion = oldVersion;
            final ArrayList<Sequence> rollbackSequences = createdSequences;
            final DbObjectLock rollbackConstraintLock = constraintLock;
            final DbObjectLock rollbackTableLock = lock;
            final int rollbackAppliedConstraints = appliedConstraints;
            final int rollbackHistoryVersion = historyVersion;
            long tid = session.getTransaction().getTransactionId();
            table.addDdlAction(session, lock,
                    () -> rollbackAddColumns(rollbackColumns, rollbackPosition,
                            rollbackAddedCount, rollbackOldVersion, rollbackSequences,
                            rollbackConstraintLock, rollbackTableLock, rollbackAppliedConstraints,
                            rollbackHistoryVersion, true, true, true, tid, rowSnapshots), null);
            break;
        }
        case SQLStatement.ALTER_TABLE_DROP_COLUMN: {
            if (table.getColumns().length == 1) {
                throw DbException.get(ErrorCode.CANNOT_DROP_LAST_COLUMN, oldColumn.getSQL());
            }
            Column[] oldColumns = table.getColumns();
            int oldVersion = table.getVersion();
            int dropPosition = oldColumn.getColumnId();
            Column oldColumnSnapshot = oldColumn.getClone();
            ArrayList<Table.RowSnapshot> rowSnapshots = table.snapshotRows(session);
            table.dropSingleColumnConstraintsAndIndexes(session, oldColumn, lock);
            int historyVersion = addTableAlterHistoryRecords(rowSnapshots);
            final int rollbackHistoryVersion = historyVersion;
            final int rollbackOldVersion = oldVersion;
            final int rollbackDropPosition = dropPosition;
            final long rollbackTransactionId = session.getTransaction().getTransactionId();
            table.addDdlAction(session, lock, () -> {
                if (table.getVersion() == rollbackOldVersion) {
                    return;
                }
                if (table.hasPendingLayoutRestore()) {
                    registerRetryableDropColumnRollback(oldColumns, rollbackDropPosition,
                            rollbackOldVersion, rollbackHistoryVersion, rowSnapshots,
                            rollbackTransactionId, oldColumnSnapshot);
                    return;
                }
                if (table.getVersion() != rollbackHistoryVersion) {
                    throw DbException.getInternalError("table " + table.getName()
                            + " layout changed before DROP COLUMN rollback (version="
                            + table.getVersion() + ", expected=" + rollbackHistoryVersion + ")");
                }
                // Restore rows first using the pre-DROP column layout; any
                // mapping failure propagates before schema/version/history are
                // changed, never swallowed as best-effort. Rows and schema are
                // restored inside one layout publish critical section.
                boolean publishLocked = false;
                try {
                    table.acquireLayoutPublishForDdl(session, "DROP COLUMN rollback");
                    publishLocked = true;
                    table.restoreRowsForDropColumnRollback(session, rollbackDropPosition,
                            oldColumns.length, rollbackOldVersion, rowSnapshots,
                            rollbackTransactionId, rollbackHistoryVersion, oldColumns);
                    table.restoreColumns(session, oldColumns);
                    oldColumn.restoreFromSnapshot(oldColumnSnapshot);
                    table.setVersion(rollbackOldVersion);
                    table.uncacheAlterHistoryRecord(rollbackHistoryVersion);
                } catch (RuntimeException e) {
                    if (table.isRetryableLayoutConcurrencyError(e)) {
                        registerRetryableDropColumnRollback(oldColumns, rollbackDropPosition,
                                rollbackOldVersion, rollbackHistoryVersion, rowSnapshots,
                                rollbackTransactionId, oldColumnSnapshot);
                    } else {
                        table.markLayoutUnavailable(e);
                    }
                    throw e;
                } finally {
                    if (publishLocked) {
                        table.unlockLayoutPublish();
                    }
                }
                removeHistoryRecordAfterRollback(rollbackHistoryVersion);
                table.setModified();
            }, null);
            break;
        }
        case SQLStatement.ALTER_TABLE_ALTER_COLUMN_SELECTIVITY: {
            int value = newSelectivity.optimize(session).getValue(session).getInt();
            registerColumnRollback(lock, oldColumn);
            oldColumn.setSelectivity(value);
            db.updateMeta(session, table);
            table.setModified();
            break;
        }
        case SQLStatement.ALTER_TABLE_ALTER_COLUMN_SET_EXPRESSION: {
            if (oldColumn.isAutoIncrement() || oldColumn.getSequence() != null) {
                throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                        "Column is an identity column: " + oldColumn.getSQL());
            }
            Column oldColumnSnapshot = oldColumn.getClone();
            Column candidate = oldColumn.getClone();
            candidate.setGeneratedExpression(computedExpression);
            TableFilter filter = new TableFilter(session, table, null, false, null);
            // Prepare on a clone first so a parse/optimize failure does not leave
            // the existing column partially modified.
            candidate.prepareExpression(session, filter);
            registerColumnRollback(lock, oldColumn);
            oldColumn.copy(candidate);
            try {
                updateAllRows("UPDATE " + table.getSQL() + " SET " + oldColumn.getSQL() + " = "
                        + oldColumn.getSQL());
            } catch (DbException e) {
                oldColumn.copy(oldColumnSnapshot);
                throw e;
            }
            db.updateMeta(session, table);
            table.setModified();
            break;
        }
        case SQLStatement.ALTER_TABLE_ALTER_COLUMN_DROP_EXPRESSION: {
            if (!oldColumn.isComputed()) {
                if (ifExists) {
                    break;
                }
                throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                        "Column is not a generated column: " + oldColumn.getSQL());
            }
            registerColumnRollback(lock, oldColumn);
            oldColumn.removeComputedExpression();
            db.updateMeta(session, table);
            table.setModified();
            break;
        }
        default:
            DbException.throwInternalError("type=" + type);
        }
        return 0;
    }

    private void registerColumnRollback(DbObjectLock lock, Column column) {
        final long identity = column.getIdentity();
        final Column snapshot = column.getClone();
        table.addDdlAction(session, lock, () -> {
            Column current = table.findColumnByIdentity(identity);
            if (current != null) {
                current.restoreFromSnapshot(snapshot);
            }
            table.setModified();
        }, null);
    }

    private void validateAddColumnConstraints(Column[] oldColumns, int position) {
        int addedCount = columnsToAdd.size();
        Column[] tempColumns = new Column[oldColumns.length + addedCount];
        for (int i = 0; i < position; i++) {
            tempColumns[i] = oldColumns[i].getClone();
        }
        int p = position;
        for (Column column : columnsToAdd) {
            // Temp clones preserve the stable column identity while keeping
            // table/columnId mutations isolated from the real column list.
            tempColumns[p++] = column.getClone();
        }
        for (int i = position; i < oldColumns.length; i++) {
            tempColumns[i + addedCount] = oldColumns[i].getClone();
        }
        postMaterializationValidation = false;
        for (Column column : columnsToAdd) {
            if (!column.canValidateForAlter(session)) {
                // Computed columns, unknown defaults and side-effecting CHECK
                // expressions are evaluated exactly once by materialization and
                // validated after that.
                postMaterializationValidation = true;
                break;
            }
        }
        table.lockLayoutPublish(session);
        boolean installed = false;
        try {
            table.restoreColumns(session, tempColumns);
            installed = true;
            Column.AlterValidationContext sequenceContext = new Column.AlterValidationContext(
                    session);
            sequenceContext.setTargetColumnCount(table, oldColumns.length);
            if (constraintCommands != null) {
                for (AlterTableAddConstraint command : constraintCommands) {
                    command.prepareAddColumnValidation(table, sequenceContext);
                    if (command.isValidationDeferred()) {
                        postMaterializationValidation = true;
                    }
                }
            }
            if (sequenceContext.isDeferred()) {
                postMaterializationValidation = true;
            }
            if (!postMaterializationValidation && table.getRowCount(session) > 0) {
                int savedVersion = table.getVersion();
                // Suppress lazy alter-history materialization during synthetic
                // validation: it must not mutate rows or evaluate defaults /
                // sequences through TableAlterHistoryRecord.redo().
                table.beginAlterSuppression();
                try {
                    Index scan = table.getScanIndex(session);
                    Cursor cursor = scan.find(session, null, null);
                    ArrayList<Row> syntheticRows = new ArrayList<>();
                    while (cursor.next()) {
                        Row sourceRow = cursor.get();
                        if (sourceRow == null) {
                            continue;
                        }
                        Value[] oldValues = table.getRowValuesForValidation(session, sourceRow,
                                savedVersion, sequenceContext);
                        if (sequenceContext.isDeferred()) {
                            postMaterializationValidation = true;
                            break;
                        }
                        Value[] newValues = new Value[tempColumns.length];
                        for (int i = 0; i < oldColumns.length; i++) {
                            Value value = oldValues != null && i < oldValues.length
                                    ? oldValues[i]
                                    : ValueNull.INSTANCE;
                            if (value == null) {
                                value = ValueNull.INSTANCE;
                            }
                            int dest = i < position ? i : i + addedCount;
                            newValues[dest] = value;
                        }
                        Row newRow = new Row(sourceRow.getKey(), newValues);
                        int np = position;
                        for (Column column : columnsToAdd) {
                            Value value = null;
                            if (column.isComputed()) {
                                value = column.computeValueForAlter(session, table, newRow);
                                if (value == null) {
                                    value = ValueNull.INSTANCE;
                                }
                            }
                            Value converted = column.validateForAlter(session, value,
                                    sequenceContext);
                            if (converted == null || sequenceContext.isDeferred()) {
                                postMaterializationValidation = true;
                                break;
                            }
                            newRow.setValue(np++, converted);
                        }
                        if (postMaterializationValidation) {
                            break;
                        }
                        if (constraintCommands != null) {
                            for (AlterTableAddConstraint command : constraintCommands) {
                                command.addSelfReferenceValidationRow(table, newRow);
                            }
                        }
                        syntheticRows.add(newRow);
                    }
                    if (!postMaterializationValidation) {
                        for (int r = 0; r < syntheticRows.size(); r++) {
                            Row newRow = syntheticRows.get(r);
                            if (constraintCommands != null) {
                                for (AlterTableAddConstraint command : constraintCommands) {
                                    command.validateAddColumnRow(table, newRow);
                                }
                            }
                        }
                    }
                } finally {
                    table.endAlterSuppression();
                }
            }
        } finally {
            try {
                if (installed) {
                    try {
                        table.restoreColumns(session, oldColumns);
                    } catch (RuntimeException restoreError) {
                        // The synthetic validation layout is still active, so
                        // the table retains candidate columns and is genuinely
                        // inconsistent (not an untouched lock timeout).
                        table.markLayoutUnavailable(restoreError);
                        throw restoreError;
                    }
                }
            } finally {
                table.unlockLayoutPublish();
            }
        }
    }

    private void validateMaterializedAddedColumns() {
        if (constraintCommands == null) {
            return;
        }
        for (AlterTableAddConstraint command : constraintCommands) {
            command.validateMaterializedRows(table);
        }
    }

    private void materializeAddedColumns() {
        if (table.getRowCount(session) <= 0) {
            return;
        }
        Index scan = table.getScanIndex(session);
        Cursor cursor = scan.find(session, null, null);
        while (cursor.next()) {
            // cursor.next() triggers StandardTable.alterRowsIfNeeded(), which
            // applies the new alter-history record to the row once.
        }
    }

    private void rollbackAddColumns(Column[] oldColumns, int position, int addedCount,
            int oldVersion, ArrayList<Sequence> createdSequences, DbObjectLock constraintLock,
            DbObjectLock tableLock, int appliedConstraints, int historyVersion,
            boolean columnsApplied, boolean metaUpdated, boolean inTransactionRollback,
            long transactionId, ArrayList<Table.RowSnapshot> rowSnapshots) {
        boolean layoutRestored = false;
        if (constraintCommands != null && constraintLock != null) {
            for (int i = appliedConstraints - 1; i >= 0; i--) {
                try {
                    if (inTransactionRollback) {
                        constraintCommands.get(i).rollbackInTransaction();
                    } else {
                        constraintCommands.get(i).rollback(constraintLock);
                    }
                } catch (RuntimeException e) {
                    // best effort; keep the original failure
                }
            }
        }
        if (inTransactionRollback && transactionId > 0) {
            schema.getTransactionalDbObjectsArray()[DbObjectType.SEQUENCE.value]
                    .rollbackCommittedSnapshot(transactionId);
        }
        for (int i = createdSequences.size() - 1; i >= 0; i--) {
            Sequence sequence = createdSequences.get(i);
            try {
                table.removeSequence(sequence);
                if (sequence.getBelongsToTable()) {
                    sequence.setBelongsToTable(false);
                    if (!inTransactionRollback && !sequence.isTemporary()) {
                        schema.remove(session, sequence, tableLock);
                    }
                }
                if (inTransactionRollback && !sequence.isTemporary()) {
                    TransactionalDbObjects seqObjects = schema
                            .getTransactionalDbObjectsArray()[DbObjectType.SEQUENCE.value];
                    String seqName = sequence.getName();
                    int seqId = sequence.getId();
                    Database seqDb = sequence.getDatabase();
                    if (seqName != null
                            && seqObjects.findForDdl(session, seqName) == sequence) {
                        // A non-transactional sequence used inside the same
                        // transaction may have exposed its shared object-map
                        // snapshot; explicitly remove the uncommitted object.
                        seqObjects.remove(seqName);
                    }
                    long seqToken = seqDb != null && seqId > 0
                            ? seqDb.getObjectIdToken(seqId)
                            : 0L;
                    if (!sequence.isInvalid()) {
                        sequence.invalidate();
                    }
                    if (seqDb != null && seqId > 0) {
                        seqDb.clearObjectId(seqId, sequence, seqToken);
                    }
                }
            } catch (RuntimeException e) {
                // best effort
            }
        }
        if (columnsApplied) {
            if (table.hasPendingLayoutRestore()) {
                registerRetryableAddColumnRollback(oldColumns, position, addedCount, oldVersion,
                        historyVersion, rowSnapshots, transactionId, inTransactionRollback);
                return;
            }
            if (inTransactionRollback && historyVersion > 0) {
                boolean publishLocked = false;
                try {
                    table.acquireLayoutPublishForDdl(session, "ADD COLUMN rollback");
                    publishLocked = true;
                    table.restoreRowsForAddColumnRollback(session, position, addedCount,
                            oldColumns.length, oldVersion, rowSnapshots, transactionId,
                            historyVersion);
                    table.restoreColumns(session, oldColumns);
                    table.setVersion(oldVersion);
                    table.uncacheAlterHistoryRecord(historyVersion);
                    layoutRestored = true;
                } catch (RuntimeException e) {
                    if (table.isRetryableLayoutConcurrencyError(e)) {
                        registerRetryableAddColumnRollback(oldColumns, position, addedCount,
                                oldVersion, historyVersion, rowSnapshots, transactionId, true);
                    } else {
                        table.markLayoutUnavailable(e);
                    }
                    throw e;
                } finally {
                    if (publishLocked) {
                        table.unlockLayoutPublish();
                    }
                }
                if (transactionId > 0) {
                    table.discardRowConversions(transactionId, historyVersion);
                }
            } else {
                boolean publishLocked = false;
                try {
                    table.acquireLayoutPublishForDdl(session, "ADD COLUMN rollback");
                    publishLocked = true;
                    if (historyVersion > 0) {
                        table.restoreRowsFromSnapshots(session, rowSnapshots);
                        table.discardRowConversions(session, historyVersion);
                    }
                    table.restoreColumns(session, oldColumns);
                    table.setVersion(oldVersion);
                    layoutRestored = true;
                } catch (RuntimeException e) {
                    if (table.isRetryableLayoutConcurrencyError(e)) {
                        registerRetryableAddColumnRollback(oldColumns, position, addedCount,
                                oldVersion, historyVersion, rowSnapshots, transactionId, false);
                    } else {
                        table.markLayoutUnavailable(e);
                    }
                    throw e;
                } finally {
                    if (publishLocked) {
                        table.unlockLayoutPublish();
                    }
                }
            }
        } else if (historyVersion > 0) {
            if (inTransactionRollback && transactionId > 0) {
                table.discardRowConversions(transactionId, historyVersion);
            } else {
                table.discardRowConversions(session, historyVersion);
            }
        }
        if (historyVersion > 0) {
            if (inTransactionRollback) {
                // The row insert itself was rolled back with the transaction;
                // still ensure no in-memory/history row remains if present.
                removeHistoryRecordAfterRollback(historyVersion);
            } else if (layoutRestored) {
                removeTableAlterHistoryRecord(historyVersion);
            } else {
                // The layout was never published (for example ALTER ADD COLUMN
                // timed out waiting for the layout publish gate after the
                // history row was inserted): only the uncommitted history row
                // needs cleanup. Do not re-acquire the publish gate (it would
                // time out again against the same active statement/writer) and
                // never mark the untouched table unavailable.
                table.uncacheAlterHistoryRecord(historyVersion);
                try {
                    session.getDatabase().getTableAlterHistory().deleteRecord(session,
                            table.getId(), historyVersion);
                } catch (RuntimeException ignored) {
                    // Best effort; the original failure must be preserved and
                    // transaction rollback undoes the uncommitted insert.
                }
            }
        }
        if (!inTransactionRollback && (columnsApplied || metaUpdated)) {
            session.getDatabase().updateMeta(session, table);
        }
        if (columnsApplied || metaUpdated) {
            table.setModified();
        }
    }

    private void registerRetryableAddColumnRollback(Column[] oldColumns, int position,
            int addedCount, int oldVersion, int historyVersion,
            ArrayList<Table.RowSnapshot> rowSnapshots, long transactionId,
            boolean inTransactionRollback) {
        table.setPendingLayoutRestore(retrySession -> {
            boolean publishLocked = false;
            try {
                if (table.getVersion() == oldVersion) {
                    cleanupTableAlterHistoryRecord(retrySession, historyVersion);
                    return true;
                }
                if (!table.tryLockLayoutPublishNoWait(retrySession)) {
                    throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                            "table " + table.getName() + " (ADD COLUMN rollback retry)",
                            "layout publish gate is busy");
                }
                publishLocked = true;
                if (inTransactionRollback && historyVersion > 0) {
                    table.restoreRowsForAddColumnRollback(retrySession, position, addedCount,
                            oldColumns.length, oldVersion, rowSnapshots, transactionId,
                            historyVersion);
                } else if (historyVersion > 0) {
                    table.restoreRowsFromSnapshots(retrySession, rowSnapshots);
                }
                table.restoreColumns(retrySession, oldColumns);
                table.setVersion(oldVersion);
                table.uncacheAlterHistoryRecord(historyVersion);
                if (transactionId > 0) {
                    table.discardRowConversions(transactionId, historyVersion);
                }
                cleanupTableAlterHistoryRecord(retrySession, historyVersion);
                table.setModified();
                return true;
            } finally {
                if (publishLocked) {
                    table.unlockLayoutPublish();
                }
            }
        });
    }

    private void registerRetryableDropColumnRollback(Column[] oldColumns, int position,
            int oldVersion, int historyVersion, ArrayList<Table.RowSnapshot> rowSnapshots,
            long transactionId, Column oldColumnSnapshot) {
        table.setPendingLayoutRestore(retrySession -> {
            boolean publishLocked = false;
            try {
                if (table.getVersion() == oldVersion) {
                    cleanupTableAlterHistoryRecord(retrySession, historyVersion);
                    return true;
                }
                if (!table.tryLockLayoutPublishNoWait(retrySession)) {
                    throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                            "table " + table.getName() + " (DROP COLUMN rollback retry)",
                            "layout publish gate is busy");
                }
                publishLocked = true;
                table.restoreRowsForDropColumnRollback(retrySession, position, oldColumns.length,
                        oldVersion, rowSnapshots, transactionId, historyVersion, oldColumns);
                table.restoreColumns(retrySession, oldColumns);
                Column currentColumn = table.findColumnByIdentity(oldColumnSnapshot.getIdentity());
                if (currentColumn != null) {
                    currentColumn.restoreFromSnapshot(oldColumnSnapshot);
                }
                table.setVersion(oldVersion);
                table.uncacheAlterHistoryRecord(historyVersion);
                cleanupTableAlterHistoryRecord(retrySession, historyVersion);
                table.setModified();
                return true;
            } finally {
                if (publishLocked) {
                    table.unlockLayoutPublish();
                }
            }
        });
    }

    private void removeTableAlterHistoryRecord(int version) {
        boolean removed = session.getDatabase().getTableAlterHistory().deleteRecord(session,
                table.getId(), version);
        if (!removed) {
            throw DbException.getInternalError(
                    "Failed to remove table alter history record: table=" + table.getId()
                            + ", version=" + version);
        }
        table.uncacheAlterHistoryRecord(version);
    }

    private void removeHistoryRecordAfterRollback(int version) {
        if (version <= 0) {
            return;
        }
        table.uncacheAlterHistoryRecord(version);
        // 事务已经结束(例如事务回滚完成后的锁 handler)时历史行已随事务 undo 回滚，
        // 不能用 session.getTransaction() 懒创建新事务去删除，否则会泄漏一个永不结束的事务。
        if (session.peekTransaction() == null) {
            return;
        }
        try {
            session.getDatabase().getTableAlterHistory().deleteRecord(session, table.getId(),
                    version);
        } catch (RuntimeException e) {
            // transaction rollback already removed the inserted history row
        }
    }

    private void updateAllRows(String sql) {
        // Execute the inner update synchronously in the same session/transaction.
        // Calling executeUpdateLocal here would go through the session's single
        // yieldable command slot (and suppress its completion while the outer DDL is
        // still running), so invoke the prepared statement's update path directly.
        PreparedSQLStatement statement = session.prepareStatementLocal(sql);
        try {
            statement.update();
        } finally {
            statement.close();
        }
    }

    private void checkDefaultReferencesTable(Expression defaultExpression) {
        if (defaultExpression == null) {
            return;
        }
        HashSet<DbObject> dependencies = new HashSet<>();
        DependenciesVisitor visitor = ExpressionVisitorFactory.getDependenciesVisitor(dependencies);
        defaultExpression.accept(visitor);
        if (dependencies.contains(table)) {
            throw DbException.get(ErrorCode.COLUMN_IS_REFERENCED_1, defaultExpression.getSQL());
        }
    }

    private void convertAutoIncrementColumn(Column c, DbObjectLock lock) {
        if (c.isAutoIncrement()) {
            if (c.isPrimaryKey()) {
                c.setOriginalSQL("IDENTITY");
            } else {
                int objId = getObjectId();
                c.convertAutoIncrementToSequence(session, getSchema(), objId, table.isTemporary(), lock);
            }
        }
    }

    private void removeSequence(Sequence sequence, DbObjectLock lock) {
        if (sequence != null) {
            table.removeSequence(sequence);
            if (sequence.getBelongsToTable()) {
                sequence.setBelongsToTable(false);
                schema.remove(session, sequence, lock);
            }
        }
    }

    private void validateNewConstraintName(String name, ArrayList<String> addedNames) {
        if (AlterTableAddConstraint.constraintNameExists(session, getSchema(), name, null)) {
            throw DbException.get(ErrorCode.CONSTRAINT_ALREADY_EXISTS_1, name);
        }
        for (String n : addedNames) {
            if (table.getDatabase().equalsIdentifiers(n, name)) {
                throw DbException.get(ErrorCode.CONSTRAINT_ALREADY_EXISTS_1, name);
            }
        }
        addedNames.add(name);
    }

    private void checkNullable() {
        checkNullable(table, oldColumn);
    }

    static void checkNullable(Table table, Column column) {
        for (Index index : table.getIndexes()) {
            if (index.getColumnIndex(column) < 0) {
                continue;
            }
            IndexType indexType = index.getIndexType();
            if (indexType.isPrimaryKey() || indexType.isHash()) {
                throw DbException.get(ErrorCode.COLUMN_IS_PART_OF_INDEX_1, index.getSQL());
            }
        }
    }

    private void checkNoNullValues() {
        if (table.isTemporary()) {
            Cursor cursor = table.getScanIndex(session).find(session, null, null);
            while (cursor.next()) {
                Row row = cursor.get();
                Value v = row.getValue(oldColumn.getColumnId());
                if (v == null || v == ValueNull.INSTANCE) {
                    throw DbException.get(ErrorCode.COLUMN_CONTAINS_NULL_VALUES_1,
                            oldColumn.getSQL());
                }
            }
            return;
        }
        String sql = "SELECT COUNT(*) FROM " + table.getSQL() + " WHERE " + oldColumn.getSQL()
                + " IS NULL";
        Result result = session.executeNestedQueryLocal(sql);
        try {
            result.next();
            if (result.currentRow()[0].getInt() > 0) {
                throw DbException.get(ErrorCode.COLUMN_CONTAINS_NULL_VALUES_1,
                        oldColumn.getSQL());
            }
        } finally {
            result.close();
        }
    }

    private int addTableAlterHistoryRecords(ArrayList<Table.RowSnapshot> rowSnapshots) {
        if (table.isTemporary()) {
            throw DbException.getUnsupportedException("TEMP TABLE");
        }
        Database db = session.getDatabase();
        Column[] oldColumns = table.getColumns();
        int oldVersion = table.getVersion();
        ArrayList<Column> newColumns = new ArrayList<>(oldColumns.length);
        for (Column col : oldColumns) {
            newColumns.add(col.getClone());
        }
        String historyColumns;
        if (type == SQLStatement.ALTER_TABLE_DROP_COLUMN) {
            int position = oldColumn.getColumnId();
            newColumns.remove(position);
            historyColumns = Integer.toString(position);
        } else if (type == SQLStatement.ALTER_TABLE_ALTER_COLUMN_CHANGE_TYPE) {
            int position = oldColumn.getColumnId();
            newColumn.setIdentity(oldColumn.getIdentity());
            newColumns.remove(position);
            newColumns.add(position, newColumn);
            String sql = newColumn.getCreateSQL();
            historyColumns = HISTORY_V2_PREFIX + position + ":" + sql.length() + ":" + sql;
        } else {
            throw DbException.getInternalError("type=" + type);
        }
        Column[] newColumnsArray = newColumns.toArray(new Column[0]);
        int newVersion = oldVersion + 1;
        TableAlterHistoryRecord historyRecord = new TableAlterHistoryRecord(type, historyColumns);
        long rollbackTransactionId = session.getTransaction().getTransactionId();
        boolean historyAdded = false;
        boolean columnsInstalled = false;
        boolean rekeyApplied = false;
        // True only if the candidate validation layout was published and its
        // restore has not completed yet (for example restoreColumns failed).
        boolean candidateRestorePending = false;
        try {
            // Validate views against the candidate layout under the layout
            // write lock; restore the old layout before publishing anything.
            table.lockLayoutPublish(session);
            try {
                table.setNewColumns(session, newColumnsArray);
                candidateRestorePending = true;
                checkViewsAreValid(table);
            } finally {
                try {
                    if (candidateRestorePending) {
                        table.restoreColumns(session, oldColumns);
                        candidateRestorePending = false;
                    }
                } finally {
                    table.unlockLayoutPublish();
                }
            }
            // Persist the history row before publishing the in-memory layout;
            // the in-memory cache covers other sessions' MVCC snapshots.
            db.getTableAlterHistory().addRecord(session, table.getId(), newVersion, type,
                    historyColumns);
            historyAdded = true;
            if (type == SQLStatement.ALTER_TABLE_ALTER_COLUMN_CHANGE_TYPE) {
                // Rekey must not interleave with another transaction whose
                // commit has been published but not finalized (or is still
                // rolling back). Wait for active writers before taking the
                // publish gate; acquireLayoutPublishForDdl rechecks after the
                // gate is held without blocking the writer's commit prepare.
                table.acquireLayoutPublishForChangeType(session, "CHANGE TYPE");
            } else {
                table.lockLayoutPublish(session);
            }
            try {
                table.setNewColumns(session, newColumnsArray);
                columnsInstalled = true;
                table.cacheAlterHistoryRecord(newVersion, historyRecord);
                table.incrementAndGetVersion();
                if (type == SQLStatement.ALTER_TABLE_ALTER_COLUMN_CHANGE_TYPE) {
                    table.rekeyIndexesForChangeType(session, oldColumns, newColumnsArray,
                            oldColumn.getColumnId(), oldVersion, newVersion);
                    rekeyApplied = true;
                }
            } finally {
                table.unlockLayoutPublish();
            }
            db.updateMeta(session, table);
        } catch (RuntimeException e) {
            boolean restoreDeferred = false;
            if (columnsInstalled || rekeyApplied) {
                boolean publishLocked = false;
                try {
                    // Metadata rollback must not wait for another active writer:
                    // the failure may have been caused by that writer's
                    // uncommitted standard index key, and the writer's commit
                    // cannot prepare while a publish intent is pending. When no
                    // rows/indexes were rekeyed (the common rejection path) plain
                    // metadata restore is safe under the layout publish gate.
                    table.lockLayoutPublish(session);
                    publishLocked = true;
                    if (type == SQLStatement.ALTER_TABLE_ALTER_COLUMN_CHANGE_TYPE
                            && rekeyApplied) {
                        // Restore both row physical values/durable layout evidence
                        // and indexes/columns/version, not only the metadata side.
                        table.restoreChangeTypeRollbackAtomic(session, oldColumns,
                                newColumnsArray, oldColumn.getColumnId(), oldVersion, newVersion,
                                rowSnapshots, rollbackTransactionId);
                    } else if (columnsInstalled) {
                        table.restoreColumns(session, oldColumns);
                        table.uncacheAlterHistoryRecord(newVersion);
                        table.setVersion(oldVersion);
                    }
                } catch (RuntimeException restoreError) {
                    if (table.isRetryableLayoutConcurrencyError(restoreError)) {
                        restoreDeferred = true;
                        registerRetryableChangeTypeRestore(table, oldColumns, newColumnsArray,
                                oldColumn.getColumnId(), oldVersion, newVersion, columnsInstalled,
                                rekeyApplied, rowSnapshots, rollbackTransactionId);
                    } else {
                        table.markLayoutUnavailable(restoreError);
                    }
                    if (restoreError != e) {
                        e.addSuppressed(restoreError);
                    }
                } finally {
                    if (publishLocked) {
                        table.unlockLayoutPublish();
                    }
                }
            } else if (candidateRestorePending) {
                // The synthetic validation layout could not be restored, so the
                // table may retain candidate columns: it is genuinely inconsistent.
                table.markLayoutUnavailable(e);
            }
            // When columnsInstalled==false and no synthetic candidate layout is
            // pending, nothing was published. In particular a LOCK_TIMEOUT
            // waiting for the layout publish gate must propagate unchanged
            // without re-acquiring the gate or marking the table unavailable.
            if (historyAdded && !restoreDeferred) {
                cleanupTableAlterHistoryRecord(session, newVersion);
            }
            throw e;
        }
        // 通知元数据改变了，原有的结果集缓存要废弃了
        table.setModified();
        return newVersion;
    }

    /**
     * Register a retryable CHANGE TYPE rollback that could not complete
     * because another writer's uncommitted state still blocks index/row
     * restoration. Table access fails closed with LOCK_TIMEOUT until the
     * background/access retry succeeds; it must never be turned into a
     * permanent layoutUnavailable failure for a transient writer.
     */
    private void registerRetryableChangeTypeRestore(Table targetTable, Column[] oldColumns,
            Column[] newColumnsArray, int changedPosition, int oldVersion, int newVersion,
            boolean columnsInstalled, boolean rekeyApplied,
            ArrayList<Table.RowSnapshot> rowSnapshots, long transactionId) {
        targetTable.setPendingLayoutRestore(retrySession -> {
            boolean retryLocked = false;
            try {
                if (targetTable.getVersion() == oldVersion) {
                    return true;
                }
                if (targetTable.getVersion() != newVersion) {
                    throw DbException.getInternalError(
                            "table " + targetTable.getName()
                                    + " layout changed while a CHANGE TYPE rollback was pending");
                }
                if (!targetTable.tryLockLayoutPublishNoWait(retrySession)) {
                    throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                            "table " + targetTable.getName() + " (CHANGE TYPE rollback retry)",
                            "layout publish gate is busy");
                }
                retryLocked = true;
                if (targetTable.hasUnfinalizingWriteTransaction(retrySession)) {
                    throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                            "table " + targetTable.getName() + " (CHANGE TYPE rollback retry)",
                            "another transaction is finalizing its commit on table "
                                    + targetTable.getName());
                }
                if (rekeyApplied) {
                    targetTable.restoreChangeTypeRollbackAtomic(retrySession, oldColumns,
                            newColumnsArray, changedPosition, oldVersion, newVersion, rowSnapshots,
                            transactionId);
                } else if (columnsInstalled) {
                    targetTable.restoreColumns(retrySession, oldColumns);
                    targetTable.uncacheAlterHistoryRecord(newVersion);
                    targetTable.setVersion(oldVersion);
                }
                cleanupTableAlterHistoryRecord(retrySession, newVersion);
                targetTable.setModified();
                return true;
            } finally {
                if (retryLocked) {
                    targetTable.unlockLayoutPublish();
                }
            }
        });
    }

    private void registerRetryableChangeTypeBranchRestore(Table targetTable,
            Column[] oldColumns, Column[] newColumnsArray, int changedPosition, int oldVersion,
            int newVersion, ArrayList<Table.RowSnapshot> rowSnapshots, long transactionId,
            Column oldColumn, Column oldSnapshot) {
        targetTable.setPendingLayoutRestore(retrySession -> {
            if (targetTable.getVersion() == oldVersion) {
                return true;
            }
            boolean retryLocked = false;
            try {
                if (targetTable.getVersion() != newVersion) {
                    throw DbException.getInternalError(
                            "table " + targetTable.getName()
                                    + " layout changed while a CHANGE TYPE rollback was pending");
                }
                if (!targetTable.tryLockLayoutPublishNoWait(retrySession)) {
                    throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                            "table " + targetTable.getName() + " (CHANGE TYPE rollback retry)",
                            "layout publish gate is busy");
                }
                retryLocked = true;
                if (targetTable.hasUnfinalizingWriteTransaction(retrySession)) {
                    throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                            "table " + targetTable.getName() + " (CHANGE TYPE rollback retry)",
                            "another transaction is finalizing its commit on table "
                                    + targetTable.getName());
                }
                targetTable.restoreChangeTypeRollbackAtomic(retrySession, oldColumns,
                        newColumnsArray, changedPosition, oldVersion, newVersion, rowSnapshots,
                        transactionId);
                oldColumn.restoreFromSnapshot(oldSnapshot);
                cleanupTableAlterHistoryRecord(retrySession, newVersion);
                targetTable.setModified();
                return true;
            } finally {
                if (retryLocked) {
                    targetTable.unlockLayoutPublish();
                }
            }
        });
    }

    private void cleanupTableAlterHistoryRecord(ServerSession cleanupSession, int version) {
        if (version <= 0) {
            return;
        }
        table.uncacheAlterHistoryRecord(version);
        if (cleanupSession == null)
            return;
        try {
            Database cleanupDb = cleanupSession.getDatabase();
            if (cleanupDb != null && cleanupDb.getTableAlterHistory() != null) {
                ServerSession targetSession = cleanupSession;
                ServerSession ownedCleanup = null;
                if (cleanupSession.peekTransaction() != null) {
                    ownedCleanup = Table.createInternalCleanupSession(cleanupDb);
                    if (ownedCleanup != null)
                        targetSession = ownedCleanup;
                }
                boolean ok = false;
                try {
                    cleanupDb.getTableAlterHistory().deleteRecord(targetSession, table.getId(),
                            version);
                    ok = true;
                } finally {
                    if (ownedCleanup != null)
                        Table.closeInternalCleanupSession(ownedCleanup, ok);
                }
            }
        } catch (RuntimeException ignore) {
            // best effort; original failure is preserved / retried separately
        }
    }

    /**
     * Check that a table or view is still valid.
     *
     * @param tableOrView the table or view to check
     */
    private void checkViewsAreValid(DbObject tableOrView) {
        List<? extends DbObject> children = tableOrView instanceof Table
                ? ((Table) tableOrView).getChildren(session)
                : tableOrView.getChildren();
        for (DbObject view : children) {
            if (view instanceof TableView) {
                String sql = ((TableView) view).getQuery();
                // check if the query is still valid
                // do not execute, not even with limit 1, because that could
                // have side effects or take a very long time
                try {
                    session.prepareStatement(sql);
                } catch (DbException e) {
                    // 视图引用了被删除或被修改的列，报错信息中要用视图名和视图定义，
                    // 不能把DDL语句本身当成视图名
                    throw DbException.get(ErrorCode.COLUMN_IS_REFERENCED_1, e, view.getName())
                            .addSQL(((TableView) view).getCreateSQL());
                }
                checkViewsAreValid(view);
            }
        }
    }
}
