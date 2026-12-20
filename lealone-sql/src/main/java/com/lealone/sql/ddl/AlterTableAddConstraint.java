/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.sql.ddl;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.TreeSet;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.Constants;
import com.lealone.db.Database;
import com.lealone.db.DbObjectType;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.auth.Right;
import com.lealone.db.constraint.Constraint;
import com.lealone.db.constraint.ConstraintCheck;
import com.lealone.db.constraint.ConstraintReferential;
import com.lealone.db.constraint.ConstraintUnique;
import com.lealone.db.index.Cursor;
import com.lealone.db.index.Index;
import com.lealone.db.index.IndexColumn;
import com.lealone.db.index.IndexType;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.result.Result;
import com.lealone.db.row.Row;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueNull;
import com.lealone.sql.SQLStatement;
import com.lealone.sql.expression.Expression;
import com.lealone.sql.optimizer.TableFilter;

/**
 * This class represents the statement
 * ALTER TABLE ADD CONSTRAINT
 * 
 * @author H2 Group
 * @author zhh
 */
public class AlterTableAddConstraint extends SchemaStatement {

    private int type;
    private String constraintName;
    private String tableName;
    private IndexColumn[] indexColumns;
    private int deleteAction;
    private int updateAction;
    private Schema refSchema;
    private String refTableName;
    private IndexColumn[] refIndexColumns;
    private Expression checkExpression;
    private Index index, refIndex;
    private String indexName, refIndexName;
    private String comment;
    private boolean checkExisting = true;
    private boolean enforced = true;
    private boolean primaryKeyHash;
    private boolean nullsNotDistinct;
    private String notNullColumnName;
    private final boolean ifNotExists;
    private final ArrayList<Index> createdIndexes = new ArrayList<>();
    private Constraint createdConstraint;
    private boolean constraintAddedToTable;
    private boolean constraintAddedToRefTable;
    private boolean constraintAddedToSchema;
    private boolean constraintAddedToLocalTemp;
    private ConstraintCheck validationCheck;
    private boolean validationUnique;
    private TreeSet<Value[]> validationKeys;
    private boolean validationForeignKey;
    private IndexColumn[] validationRefIndexColumns;
    private boolean validationSelfReference;
    private boolean validationDeferred;
    private boolean validationCheckDeferred;
    private TreeSet<Value[]> validationRefKeys;
    private Table validationRefTable;
    private Table validationTable;
    private boolean skipTableUniqueCheck;
    private boolean addColumnValidationPrepared;
    private Table targetTable;
    private Column notNullColumn;
    private boolean notNullConstraintChanged;
    private boolean oldNullable;
    private String oldNotNullConstraintName;
    // Tables whose exclusive DDL lock was newly acquired by this constraint
    // instance (ALTER TABLE ADD COLUMN acquires referenced-table locks per
    // constraint). Released on retry/failure, or by unlockAll on tx rollback.
    private final ArrayList<Table> newlyLockedRefTables = new ArrayList<>();

    public AlterTableAddConstraint(ServerSession session, Schema schema, boolean ifNotExists) {
        super(session, schema);
        this.ifNotExists = ifNotExists;
    }

    @Override
    public int getType() {
        return type;
    }

    public void setType(int type) {
        this.type = type;
    }

    public void setConstraintName(String constraintName) {
        this.constraintName = constraintName;
    }

    String getConstraintName() {
        return constraintName;
    }

    public void setTableName(String tableName) {
        this.tableName = tableName;
    }

    public void setCheckExpression(Expression expression) {
        this.checkExpression = expression;
    }

    public void setIndexColumns(IndexColumn[] indexColumns) {
        this.indexColumns = indexColumns;
    }

    public IndexColumn[] getIndexColumns() {
        return indexColumns;
    }

    /**
     * Set the referenced table.
     *
     * @param refSchema the schema
     * @param ref the table name
     */
    public void setRefTableName(Schema refSchema, String ref) {
        this.refSchema = refSchema;
        this.refTableName = ref;
    }

    public void setRefIndexColumns(IndexColumn[] indexColumns) {
        this.refIndexColumns = indexColumns;
    }

    public void setIndex(Index index) {
        this.index = index;
    }

    public void setIndexName(String indexName) {
        this.indexName = indexName;
    }

    public void setRefIndex(Index refIndex) {
        this.refIndex = refIndex;
    }

    public void setRefIndexName(String refIndexName) {
        this.refIndexName = refIndexName;
    }

    public void setComment(String comment) {
        this.comment = comment;
    }

    public void setCheckExisting(boolean b) {
        this.checkExisting = b;
    }

    public void setEnforced(boolean enforced) {
        this.enforced = enforced;
    }

    public void setPrimaryKeyHash(boolean b) {
        this.primaryKeyHash = b;
    }

    public void setNullsNotDistinct(boolean b) {
        this.nullsNotDistinct = b;
    }

    public void setNotNullColumnName(String columnName) {
        this.notNullColumnName = columnName;
    }

    public void setDeleteAction(int action) {
        this.deleteAction = action;
    }

    public void setUpdateAction(int action) {
        this.updateAction = action;
    }

    private String generateConstraintName(Table table) {
        if (constraintName == null) {
            String base = getSchema().getUniqueConstraintName(session, table);
            String name = base;
            int suffix = 0;
            while (constraintNameExists(session, getSchema(), name, null)) {
                getSchema().freeUniqueName(name);
                name = base + "_" + (++suffix);
            }
            constraintName = name;
        }
        return constraintName;
    }

    /**
     * Prepare existing-row validation for ALTER TABLE ADD COLUMN. The caller
     * temporarily installs the new column layout without bumping the table
     * version or writing alter history, then feeds synthetic rows to
     * {@link #validateAddColumnRow(Row)} so a failure never mutates real rows.
     */
    void prepareAddColumnValidation(Table table, Column.AlterValidationContext context) {
        validationTable = table;
        addColumnValidationPrepared = true;
        switch (type) {
        case SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_CHECK: {
            if (!checkExisting || !enforced) {
                return;
            }
            if (!Column.isExpressionSideEffectFree(checkExpression)) {
                validationCheckDeferred = true;
                validationDeferred = true;
                return;
            }
            ensureValidationCheck(table);
            break;
        }
        case SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_PRIMARY_KEY:
        case SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_UNIQUE:
            IndexColumn.mapColumns(indexColumns, table);
            validationUnique = true;
            validationKeys = Table.newTypeSafeKeySet(table);
            skipTableUniqueCheck = true;
            break;
        case SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_REFERENTIAL: {
            if (!checkExisting || !enforced) {
                return;
            }
            Table refTable = refSchema.getTableOrViewForDdl(session, refTableName);
            IndexColumn.mapColumns(indexColumns, table);
            IndexColumn[] refCols;
            if (refIndexColumns == null) {
                Index refIdx = refTable.getPrimaryKey();
                refCols = copyIndexColumns(refIdx.getIndexColumns());
            } else {
                refCols = copyIndexColumns(refIndexColumns);
            }
            IndexColumn.mapColumns(refCols, refTable);
            validationRefIndexColumns = refCols;
            if (validationRefIndexColumns.length != indexColumns.length) {
                throw DbException.get(ErrorCode.COLUMN_COUNT_DOES_NOT_MATCH);
            }
            validationRefTable = refTable;
            validationForeignKey = true;
            validationRefKeys = Table.newTypeSafeKeySet(refTable);
            if (refTable == table) {
                // Self-referencing FK parent keys must be derived from the
                // same synthetic new-layout rows as the child validation, not
                // from stale raw old-layout rows with temporary columnIds.
                validationSelfReference = true;
                return;
            }
            int savedRefVersion = refTable.getVersion();
            refTable.beginAlterSuppression();
            try {
                Cursor cursor = refTable.getScanIndex(session).find(session, null, null);
                while (cursor.next()) {
                    Row refRow = cursor.get();
                    if (refRow == null) {
                        continue;
                    }
                    Value[] rowValues = refTable.getRowValuesForValidation(session, refRow,
                            savedRefVersion, context);
                    if (context != null && context.isDeferred()) {
                        validationDeferred = true;
                        break;
                    }
                    addRefKey(rowValues);
                }
            } finally {
                refTable.endAlterSuppression();
            }
            break;
        }
        default:
        }
    }

    private static IndexColumn[] copyIndexColumns(IndexColumn[] source) {
        if (source == null) {
            return null;
        }
        IndexColumn[] copy = new IndexColumn[source.length];
        for (int i = 0; i < source.length; i++) {
            IndexColumn c = new IndexColumn();
            c.columnName = source[i].column != null ? source[i].column.getName()
                    : source[i].columnName;
            c.column = source[i].column;
            c.sortType = source[i].sortType;
            copy[i] = c;
        }
        return copy;
    }

    private void ensureValidationCheck(Table table) {
        if (validationCheck != null || checkExpression == null) {
            return;
        }
        Expression validationExpr = (Expression) session.createParser()
                .parseExpression(checkExpression.getSQL());
        TableFilter filter = new TableFilter(session, table, null, false, null);
        validationExpr.mapColumns(filter, 0);
        validationExpr = validationExpr.optimize(session);
        ConstraintCheck check = new ConstraintCheck(getSchema(), 0,
                constraintName != null ? constraintName : "CHECK", table);
        check.setExpression(validationExpr);
        check.setExpressionEvaluator(filter);
        check.setEnforced(enforced);
        validationCheck = check;
        validationCheckDeferred = false;
    }

    boolean isValidationDeferred() {
        return validationDeferred;
    }

    private void addRefKey(Value[] rowValues) {
        if (validationRefIndexColumns == null) {
            return;
        }
        Value[] key = new Value[validationRefIndexColumns.length];
        for (int i = 0; i < validationRefIndexColumns.length; i++) {
            int columnId = validationRefIndexColumns[i].column.getColumnId();
            Value v = rowValues != null && columnId >= 0 && columnId < rowValues.length
                    ? rowValues[columnId]
                    : null;
            key[i] = v == null ? ValueNull.INSTANCE : v;
        }
        validationRefKeys.add(key);
    }

    void addSelfReferenceValidationRow(Table table, Row row) {
        if (!validationForeignKey || !validationSelfReference || validationRefKeys == null) {
            return;
        }
        addRefKey(row.getColumns());
    }

    void validateAddColumnRow(Table table, Row row) {
        if (validationCheck != null) {
            validationCheck.checkRow(session, table, null, row);
        }
        if (validationUnique) {
            Value[] key = new Value[indexColumns.length];
            boolean anyNull = false;
            for (int i = 0; i < indexColumns.length; i++) {
                Column column = indexColumns[i].column;
                Value value = row.getValue(column.getColumnId());
                if (value == null || value == ValueNull.INSTANCE) {
                    anyNull = true;
                    value = ValueNull.INSTANCE;
                }
                key[i] = value;
            }
            if (!anyNull || nullsNotDistinct
                    || type == SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_PRIMARY_KEY) {
                if (!validationKeys.add(key)) {
                    String name = constraintName != null ? constraintName
                            : (type == SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_PRIMARY_KEY
                                    ? "PRIMARY KEY"
                                    : "UNIQUE");
                    throw DbException.get(ErrorCode.DUPLICATE_KEY_1,
                            name + " ON " + table.getSQL());
                }
            }
        }
        if (validationForeignKey) {
            Value[] key = new Value[indexColumns.length];
            for (int i = 0; i < indexColumns.length; i++) {
                Column column = indexColumns[i].column;
                Value value = row.getValue(column.getColumnId());
                if (value == null || value == ValueNull.INSTANCE) {
                    return;
                }
                key[i] = validationRefIndexColumns[i].column.convert(value);
            }
            if (validationRefKeys == null || !validationRefKeys.contains(key)) {
                throw DbException.get(ErrorCode.REFERENTIAL_INTEGRITY_VIOLATED_PARENT_MISSING_1,
                        constraintName != null ? constraintName : table.getSQL());
            }
        }
    }

    private void rebuildValidationRefKeys() {
        if (!validationForeignKey || validationRefTable == null
                || validationRefIndexColumns == null) {
            return;
        }
        validationRefKeys = Table.newTypeSafeKeySet(validationRefTable);
        Index scan = validationRefTable.getScanIndex(session);
        Cursor cursor = scan.find(session, null, null);
        while (cursor.next()) {
            Row refRow = cursor.get();
            if (refRow == null || refRow.getColumns() == null) {
                continue;
            }
            addRefKey(refRow.getColumns());
        }
    }

    /**
     * Run row-level validation against the materialized post-ADD-COLUMN table
     * layout. Used for computed/non-constant default columns whose values must
     * be computed once by the real materialization pass.
     */
    void validateMaterializedRows(Table table) {
        if (!addColumnValidationPrepared) {
            return;
        }
        if (validationUnique) {
            validationKeys = Table.newTypeSafeKeySet(table);
        }
        if (validationCheckDeferred) {
            ensureValidationCheck(table);
        }
        if (validationForeignKey) {
            rebuildValidationRefKeys();
        }
        if (validationCheck == null && !validationUnique && !validationForeignKey) {
            return;
        }
        Index scan = table.getScanIndex(session);
        Cursor cursor = scan.find(session, null, null);
        while (cursor.next()) {
            Row row = cursor.get();
            if (row == null || row.getColumns() == null) {
                continue;
            }
            validateAddColumnRow(table, row);
        }
    }

    @Override
    public int update() {
        boolean[] schemaLockNew = new boolean[1];
        DbObjectLock lock = trySchemaLock(schema, DbObjectType.CONSTRAINT, session, schemaLockNew);
        if (lock == null) {
            return -1;
        }
        // Serialize with table-scoped DDL (DROP/ALTER TABLE, DROP INDEX) before
        // re-validating any parser-time index reference.
        Table table = schema.findTableOrViewForDdl(session, tableName);
        if (table == null) {
            releaseSchemaLock(lock, schemaLockNew[0], session);
            throw DbException.get(ErrorCode.TABLE_OR_VIEW_NOT_FOUND_1, tableName);
        }
        // Lock the target table and (for foreign keys) the referenced table in
        // deterministic table-id order so concurrent FK DDL on both tables
        // cannot deadlock and no referenced-table index/constraint mutation
        // runs unprotected.
        Table refTable = null;
        if (type == SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_REFERENTIAL && refSchema != null
                && refTableName != null) {
            refTable = refSchema.findTableOrViewForDdl(session, refTableName);
        }
        ArrayList<Table> newlyLockedTables = new ArrayList<>();
        if (!tryLockTablesById(session, newlyLockedTables, table, refTable)) {
            releaseNewlyLockedTables(session, newlyLockedTables);
            releaseSchemaLock(lock, schemaLockNew[0], session);
            return -1;
        }
        session.getDatabase().trackInPlaceObjectUpdate(session, table, lock);
        return update(lock);
    }

    /**
     * Execute with an already acquired CONSTRAINT lock (used by ALTER TABLE ADD
     * COLUMN so all column constraints succeed or fail atomically).
     */
    int update(DbObjectLock lock) {
        // When invoked from ALTER ADD COLUMN the target table is already
        // locked by the outer statement, but a referenced foreign-key table
        // still needs its own exclusive DDL lock.
        Table refTable = null;
        boolean refTableLockNew = false;
        if (type == SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_REFERENTIAL && refSchema != null
                && refTableName != null) {
            refTable = refSchema.findTableOrViewForDdl(session, refTableName);
            if (refTable != null) {
                boolean[] newlyAcquired = new boolean[1];
                if (!refTable.tryExclusiveLock(session, newlyAcquired)) {
                    return -1;
                }
                refTableLockNew = newlyAcquired[0];
                if (refTableLockNew) {
                    newlyLockedRefTables.add(refTable);
                }
            }
        }
        try {
            int result = tryUpdate(lock);
            if (result == 0) {
                registerTransactionRollback(lock);
            } else if (result == -1) {
                releaseNewlyLockedRefTables();
            }
            return result;
        } catch (DbException e) {
            rollback(lock);
            throw e;
        } catch (RuntimeException e) {
            rollback(lock);
            throw e;
        } finally {
            if (constraintName != null) {
                getSchema().freeUniqueName(constraintName);
            }
        }
    }

    private void registerTransactionRollback(DbObjectLock lock) {
        if (targetTable == null || session.getTransaction() == null) {
            return;
        }
        targetTable.addDdlAction(session, lock, () -> {
            rollbackInTransaction();
            if (notNullConstraintChanged && notNullColumn != null) {
                notNullColumn.setNullable(oldNullable);
                notNullColumn.setNotNullConstraintName(oldNotNullConstraintName);
                notNullConstraintChanged = false;
            }
            targetTable.setModified();
        }, null);
    }

    /**
     * Undo a partially or fully applied ALTER TABLE ADD CONSTRAINT. Safe to
     * call more than once.
     */
    void rollback(DbObjectLock lock) {
        Constraint constraint = createdConstraint;
        if (constraintAddedToSchema && constraint != null) {
            constraintAddedToSchema = false;
            try {
                getSchema().remove(session, constraint, lock);
                constraint = null;
            } catch (DbException e) {
                // fall through to best-effort manual removal below
            }
        }
        if (constraintAddedToLocalTemp && constraint != null) {
            constraintAddedToLocalTemp = false;
            try {
                session.removeLocalTempTableConstraint(constraint);
                constraint = null;
            } catch (DbException e) {
                // fall through
            }
        }
        if (constraint != null) {
            if (constraintAddedToRefTable) {
                Table refTable = constraint.getRefTable();
                if (refTable != null) {
                    refTable.removeConstraint(constraint);
                }
            }
            if (constraintAddedToTable && constraint.getTable() != null) {
                constraint.getTable().removeConstraint(constraint);
            }
        }
        constraintAddedToTable = false;
        constraintAddedToRefTable = false;
        for (Index index : createdIndexes) {
            Table t = index.getTable();
            if (t != null && t.getIndexes() != null && t.getIndexes().contains(index)) {
                try {
                    getSchema().remove(session, index, lock);
                } catch (DbException e) {
                    // best effort; preserve the original failure
                }
            }
            try {
                index.close(session);
            } catch (RuntimeException e) {
                // best effort; preserve the original failure
            }
        }
        createdIndexes.clear();
        createdConstraint = null;
        releaseNewlyLockedRefTables();
    }

    /**
     * Remove all in-memory table/list effects of a successfully applied
     * constraint on transaction rollback. Schema/object-map rollback is handled
     * by the schema add handlers registered on the same locks; this method
     * must not call schema.remove() after the transaction has been rolled back.
     */
    void rollbackInTransaction() {
        Constraint constraint = createdConstraint;
        if (constraintAddedToLocalTemp && constraint != null) {
            constraintAddedToLocalTemp = false;
            try {
                session.removeLocalTempTableConstraint(constraint);
            } catch (RuntimeException e) {
                // best effort; transaction is already rolling back
            }
        }
        if (constraint != null) {
            if (constraintAddedToRefTable) {
                Table refTable = constraint.getRefTable();
                if (refTable != null) {
                    refTable.removeConstraint(constraint);
                }
            }
            if (constraintAddedToTable && constraint.getTable() != null) {
                constraint.getTable().removeConstraint(constraint);
            }
        }
        constraintAddedToTable = false;
        constraintAddedToRefTable = false;
        constraintAddedToSchema = false;
        for (Index index : createdIndexes) {
            Table t = index.getTable();
            if (t != null && t.getIndexes() != null && t.getIndexes().contains(index)) {
                t.removeIndex(index);
            }
            try {
                index.remove(null);
            } catch (RuntimeException e) {
                // best effort; transaction is already rolling back
            }
            try {
                index.close(session);
            } catch (RuntimeException e) {
                // best effort
            }
            try {
                String name = index.getName();
                if (index.getSchema() != null && name != null) {
                    index.getSchema().freeUniqueName(name);
                }
            } catch (RuntimeException e) {
                // best effort
            }
        }
        createdIndexes.clear();
        createdConstraint = null;
        newlyLockedRefTables.clear();
    }

    private void releaseNewlyLockedRefTables() {
        for (int i = newlyLockedRefTables.size() - 1; i >= 0; i--) {
            try {
                newlyLockedRefTables.get(i).releaseExclusiveLock(session);
            } catch (RuntimeException ignore) {
            }
        }
        newlyLockedRefTables.clear();
    }

    /**
     * Try to execute the statement.
     *
     * @return the update count
     */
    private int tryUpdate(DbObjectLock lock) {
        Table table = getSchema().getTableOrViewForDdl(session, tableName);
        targetTable = table;
        if (type == SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_NOT_NULL) {
            if (ifNotExists && constraintName != null
                    && constraintNameExists(session, getSchema(), constraintName, null)) {
                return 0;
            }
            return addNotNullConstraint(table);
        }
        if (constraintName != null) {
            if (constraintNameExists(session, getSchema(), constraintName, null)) {
                if (ifNotExists) {
                    return 0;
                }
                throw DbException.get(ErrorCode.CONSTRAINT_ALREADY_EXISTS_1, constraintName);
            }
        }

        session.getUser().checkRight(table, Right.ALL);
        Constraint constraint;
        switch (type) {
        case SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_PRIMARY_KEY: {
            IndexColumn.mapColumns(indexColumns, table);
            index = table.findPrimaryKey();
            ArrayList<Constraint> constraints = table.getConstraints();
            for (int i = 0; constraints != null && i < constraints.size(); i++) {
                Constraint c = constraints.get(i);
                if (Constraint.PRIMARY_KEY.equals(c.getConstraintType())) {
                    throw DbException.get(ErrorCode.SECOND_PRIMARY_KEY);
                }
            }
            if (index != null) {
                // if there is an index, it must match with the one declared
                // we don't test ascending / descending
                IndexColumn[] pkCols = index.getIndexColumns();
                if (pkCols.length != indexColumns.length) {
                    throw DbException.get(ErrorCode.SECOND_PRIMARY_KEY);
                }
                for (int i = 0; i < pkCols.length; i++) {
                    if (pkCols[i].column != indexColumns[i].column) {
                        throw DbException.get(ErrorCode.SECOND_PRIMARY_KEY);
                    }
                }
            } else {
                IndexType indexType = IndexType.createPrimaryKey(primaryKeyHash);
                String indexName = table.getSchema().getUniqueIndexName(session, table,
                        Constants.PREFIX_PRIMARY_KEY);
                try {
                    if (!session.getDatabase().isStarting() && !skipTableUniqueCheck) {
                        Table.checkUniqueData(session, table, indexColumns, false,
                                constraintName != null ? constraintName : indexName);
                    }
                    int id = getObjectId();
                    index = table.addIndex(session, indexName, id, indexColumns, indexType, true, null,
                            lock);
                    createdIndexes.add(index);
                } finally {
                    getSchema().freeUniqueName(indexName);
                }
            }
            index.getIndexType().setBelongsToConstraint(true);
            int constraintId = getObjectId();
            String name = generateConstraintName(table);
            ConstraintUnique pk = new ConstraintUnique(getSchema(), constraintId, name, table, true);
            pk.setColumns(indexColumns);
            pk.setIndex(index, true);
            constraint = pk;
            break;
        }
        case SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_UNIQUE: {
            IndexColumn.mapColumns(indexColumns, table);
            if (indexName != null) {
                index = resolveLiveIndex(getSchema(), table, indexName);
            }
            boolean isOwner = false;
            if (index != null && canUseUniqueIndex(index, table, indexColumns)
                    && index.getIndexType().isNullsNotDistinct() == nullsNotDistinct) {
                isOwner = true;
                index.getIndexType().setBelongsToConstraint(true);
            } else {
                index = getUniqueIndex(table, indexColumns, nullsNotDistinct);
                if (index == null) {
                    index = createIndex(table, indexColumns, true, nullsNotDistinct, lock);
                    isOwner = true;
                }
            }
            int id = getObjectId();
            String name = generateConstraintName(table);
            ConstraintUnique unique = new ConstraintUnique(getSchema(), id, name, table, false);
            unique.setColumns(indexColumns);
            unique.setIndex(index, isOwner);
            unique.setNullsNotDistinct(index.getIndexType().isNullsNotDistinct());
            constraint = unique;
            break;
        }
        case SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_CHECK: {
            int id = getObjectId();
            String name = generateConstraintName(table);
            ConstraintCheck check = new ConstraintCheck(getSchema(), id, name, table);
            TableFilter filter = new TableFilter(session, table, null, false, null);
            checkExpression.mapColumns(filter, 0);
            checkExpression = checkExpression.optimize(session);
            check.setExpression(checkExpression);
            check.setExpressionEvaluator(filter);
            check.setEnforced(enforced);
            constraint = check;
            if (checkExisting && enforced && !addColumnValidationPrepared) {
                check.checkExistingData(session);
            }
            break;
        }
        case SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_REFERENTIAL: {
            Table refTable = refSchema.getTableOrViewForDdl(session, refTableName);
            session.getUser().checkRight(refTable, Right.ALL);
            if (!refTable.canReference()) {
                throw DbException.getUnsupportedException("Reference " + refTable.getSQL());
            }
            if (refIndexName != null) {
                refIndex = resolveLiveIndex(refTable.getSchema(), refTable, refIndexName);
            }
            boolean isOwner = false;
            IndexColumn.mapColumns(indexColumns, table);
            if (index != null && canUseIndex(index, table, indexColumns, false)) {
                isOwner = true;
                index.getIndexType().setBelongsToConstraint(true);
            } else {
                index = getIndex(table, indexColumns, true);
                if (index == null) {
                    index = createIndex(table, indexColumns, false, lock);
                    isOwner = true;
                }
            }
            if (refIndexColumns == null) { // 当主表存在主键时，引用表可以不指定主表的主键字段
                Index refIdx = refTable.getPrimaryKey();
                refIndexColumns = refIdx.getIndexColumns();
            } else {
                IndexColumn.mapColumns(refIndexColumns, refTable);
            }
            if (refIndexColumns.length != indexColumns.length) {
                throw DbException.get(ErrorCode.COLUMN_COUNT_DOES_NOT_MATCH);
            }
            boolean isRefOwner = false;
            if (refIndex != null && canUseIndex(refIndex, refTable, refIndexColumns, false)) {
                isRefOwner = true;
                refIndex.getIndexType().setBelongsToConstraint(true);
            } else {
                refIndex = null;
            }
            if (refIndex == null) {
                refIndex = getIndex(refTable, refIndexColumns, false);
                if (refIndex == null) {
                    // 为引用字段建立了唯一索引
                    refIndex = createIndex(refTable, refIndexColumns, true, lock);
                    isRefOwner = true;
                }
            }
            int id = getObjectId();
            String name = generateConstraintName(table);
            ConstraintReferential ref = new ConstraintReferential(getSchema(), id, name, table);
            ref.setColumns(indexColumns);
            ref.setIndex(index, isOwner);
            ref.setRefTable(refTable);
            ref.setRefColumns(refIndexColumns);
            ref.setRefIndex(refIndex, isRefOwner);
            ref.setEnforced(enforced);
            if (checkExisting && enforced && !addColumnValidationPrepared) {
                ref.checkExistingData(session);
            }
            ref.setDeleteAction(deleteAction);
            ref.setUpdateAction(updateAction);
            constraint = ref;
            break;
        }
        default:
            throw DbException.getInternalError("type=" + type);
        }
        // parent relationship is already set with addConstraint
        constraint.setComment(comment);
        createdConstraint = constraint;
        if (table.isTemporary() && !table.isGlobalTemporary()) {
            session.addLocalTempTableConstraint(constraint);
            constraintAddedToLocalTemp = true;
        } else {
            constraint.getSchema().add(session, constraint, lock);
            constraintAddedToSchema = true;
        }
        table.addConstraint(constraint);
        constraintAddedToTable = true;
        if (constraint instanceof ConstraintReferential) {
            Table refTable = constraint.getRefTable();
            if (refTable != null && refTable != table) {
                refTable.addConstraint(constraint);
                constraintAddedToRefTable = true;
            }
        }
        return 0;
    }

    private int addNotNullConstraint(Table table) {
        session.getUser().checkRight(table, Right.ALL);
        Column column = table.getColumn(notNullColumnName);
        if (constraintName == null) {
            String base = getSchema().getUniqueConstraintName(session, table);
            String name = base;
            int suffix = 0;
            while (constraintNameExists(session, getSchema(), name, null)) {
                getSchema().freeUniqueName(name);
                name = base + "_" + (++suffix);
            }
            constraintName = name;
        } else if (constraintNameExists(session, getSchema(), constraintName, null)) {
            throw DbException.get(ErrorCode.CONSTRAINT_ALREADY_EXISTS_1, constraintName);
        }
        notNullColumn = column;
        oldNullable = column.isNullable();
        oldNotNullConstraintName = column.getNotNullConstraintName();
        boolean oldConstraintNameSet = oldNullable;
        String oldConstraintName = column.getNotNullConstraintName();
        if (column.isNullable()) {
            if (table.isTemporary()) {
                Cursor cursor = table.getScanIndex(session).find(session, null, null);
                while (cursor.next()) {
                    Row row = cursor.get();
                    Value v = row.getValue(column.getColumnId());
                    if (v == null || v == ValueNull.INSTANCE) {
                        throw DbException.get(ErrorCode.COLUMN_CONTAINS_NULL_VALUES_1,
                                column.getSQL());
                    }
                }
            } else {
                String sql = "SELECT COUNT(*) FROM " + table.getSQL() + " WHERE " + column.getSQL()
                        + " IS NULL";
                Result result = session.executeNestedQueryLocal(sql);
                try {
                    result.next();
                    if (result.currentRow()[0].getInt() > 0) {
                        throw DbException.get(ErrorCode.COLUMN_CONTAINS_NULL_VALUES_1,
                                column.getSQL());
                    }
                } finally {
                    result.close();
                }
            }
            column.setNullable(false);
        }
        column.setNotNullConstraintName(constraintName);
        try {
            table.getDatabase().updateMeta(session, table);
            table.setModified();
            notNullConstraintChanged = true;
        } catch (DbException e) {
            if (oldConstraintNameSet) {
                column.setNullable(true);
            } else {
                column.setNullable(false);
                column.setNotNullConstraintName(oldConstraintName);
            }
            notNullConstraintChanged = false;
            throw e;
        }
        return 0;
    }

    static Column findNotNullColumn(Table table, String name) {
        if (name == null) {
            return null;
        }
        String found = findNotNullConstraintName(table, name);
        if (found == null) {
            return null;
        }
        for (Column column : table.getColumns()) {
            String n = column.getNotNullConstraintName();
            if (n != null && table.getDatabase().equalsIdentifiers(n, found)) {
                return column;
            }
        }
        return null;
    }

    private static String findNotNullConstraintName(Table table, String name) {
        if (name == null) {
            return null;
        }
        for (Column column : table.getColumns()) {
            String n = column.getNotNullConstraintName();
            if (n != null && table.getDatabase().equalsIdentifiers(n, name)) {
                return n;
            }
        }
        return null;
    }

    static Constraint findCurrentConstraint(ServerSession session, Schema schema, String name) {
        if (name == null) {
            return null;
        }
        return schema.findConstraintForDdl(session, name);
    }

    static boolean constraintNameExists(ServerSession session, Schema schema, String name,
            Table excludeTable) {
        if (name == null) {
            return false;
        }
        if (findCurrentConstraint(session, schema, name) != null) {
            return true;
        }
        Database db = session.getDatabase();
        for (Table t : db.getAllTablesAndViewsForDdl(session, false)) {
            if (t == excludeTable || t.getSchema() != schema) {
                continue;
            }
            if (findNotNullConstraintName(t, name) != null) {
                return true;
            }
        }
        for (Table t : session.getLocalTempTables()) {
            if (t == excludeTable || t.getSchema() != schema) {
                continue;
            }
            if (findNotNullConstraintName(t, name) != null) {
                return true;
            }
        }
        return false;
    }

    private Index createIndex(Table t, IndexColumn[] cols, boolean unique, DbObjectLock lock) {
        return createIndex(t, cols, unique, false, lock);
    }

    private Index createIndex(Table t, IndexColumn[] cols, boolean unique, boolean nullsNotDistinct,
            DbObjectLock lock) {
        if (unique && !session.getDatabase().isStarting()
                && !(skipTableUniqueCheck && t == validationTable)) {
            Table.checkUniqueData(session, t, cols, nullsNotDistinct,
                    constraintName != null ? constraintName : "CONSTRAINT");
        }
        int indexId = getObjectId();
        IndexType indexType;
        if (unique) {
            // for unique constraints
            indexType = IndexType.createUnique(false, nullsNotDistinct);
        } else {
            // constraints
            indexType = IndexType.createNonUnique();
        }
        indexType.setBelongsToConstraint(true);
        String prefix = constraintName == null ? "CONSTRAINT" : constraintName;
        String indexName = t.getSchema().getUniqueIndexName(session, t, prefix + "_INDEX_");
        try {
            Index index = t.addIndex(session, indexName, indexId, cols, indexType, true, null, lock);
            createdIndexes.add(index);
            // If the constraint creation (or a retry attempt) is rolled back,
            // this index must be discarded. This action is registered before
            // any later dropIndexTransactionally restore action so LIFO
            // rollback leaves the freshly-created index removed.
            t.addDdlAction(session, lock, () -> t.discardIndexOnRollback(session, index), null);
            return index;
        } finally {
            getSchema().freeUniqueName(indexName);
        }
    }

    private static Index getUniqueIndex(Table t, IndexColumn[] cols, boolean nullsNotDistinct) {
        for (Index idx : t.getIndexes()) {
            if (canUseUniqueIndex(idx, t, cols)
                    && idx.getIndexType().isNullsNotDistinct() == nullsNotDistinct) {
                return idx;
            }
        }
        return null;
    }

    private static Index getIndex(Table t, IndexColumn[] cols, boolean moreColumnOk) {
        for (Index idx : t.getIndexes()) {
            if (canUseIndex(idx, t, cols, moreColumnOk)) {
                return idx;
            }
        }
        return null;
    }

    private Index resolveLiveIndex(Schema indexSchema, Table table, String name) {
        if (indexSchema == null || table == null || name == null) {
            return null;
        }
        try {
            Index live = indexSchema.findIndexForDdl(session, name);
            if (live != null && isLiveIndex(live, table)) {
                return live;
            }
        } catch (RuntimeException ignore) {
        }
        return null;
    }

    private static boolean isLiveIndex(Index idx, Table table) {
        if (idx == null || table == null || idx.getTable() != table || idx.isInvalid()
                || idx.getCreateSQL() == null) {
            return false;
        }
        if (table.isDropInProgress()) {
            return false;
        }
        ArrayList<Index> indexes = table.getIndexes();
        return indexes != null && indexes.contains(idx);
    }

    private static boolean canUseUniqueIndex(Index idx, Table table, IndexColumn[] cols) {
        if (!isLiveIndex(idx, table) || !idx.getIndexType().isUnique()) {
            return false;
        }
        Column[] indexCols = idx.getColumns();
        if (indexCols.length > cols.length) {
            return false;
        }
        HashSet<Column> set = new HashSet<>(cols.length);
        for (IndexColumn c : cols) {
            set.add(c.column);
        }
        for (Column c : indexCols) { // 索引列要比约束列要少，索引列必须出现在所有约束列中
            // all columns of the index must be part of the list,
            // but not all columns of the list need to be part of the index
            if (!set.contains(c)) {
                return false;
            }
        }
        return true;
    }

    private static boolean canUseIndex(Index existingIndex, Table table, IndexColumn[] cols,
            boolean moreColumnsOk) {
        if (!isLiveIndex(existingIndex, table)) {
            // can't use the scan index or index of another table
            return false;
        }
        Column[] indexCols = existingIndex.getColumns();

        if (moreColumnsOk) {
            if (indexCols.length < cols.length) {
                return false;
            }
            for (IndexColumn col : cols) {
                // all columns of the list must be part of the index,
                // but not all columns of the index need to be part of the list
                // holes are not allowed (index=a,b,c & list=a,b is ok;
                // but list=a,c is not)
                int idx = existingIndex.getColumnIndex(col.column);
                if (idx < 0 || idx >= cols.length) {
                    return false;
                }
            }
        } else {
            if (indexCols.length != cols.length) {
                return false;
            }
            for (IndexColumn col : cols) {
                // all columns of the list must be part of the index
                int idx = existingIndex.getColumnIndex(col.column);
                if (idx < 0) {
                    return false;
                }
            }
        }
        return true;
    }
}
