/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.sql.dml;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;

import com.lealone.agent.SystemOutline;
import com.lealone.agent.SystemOutlineNode;
import com.lealone.common.exceptions.DbException;
import com.lealone.common.util.StatementBuilder;
import com.lealone.common.util.Utils;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.api.Trigger;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.auth.Right;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.row.Row;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.value.Value;
import com.lealone.sql.PreparedSQLStatement;
import com.lealone.sql.SQLStatement;
import com.lealone.sql.executor.YieldableBase;
import com.lealone.sql.expression.Expression;
import com.lealone.sql.expression.Parameter;
import com.lealone.sql.expression.ValueExpression;
import com.lealone.sql.expression.visitor.DeterministicVisitor;
import com.lealone.sql.expression.visitor.ExpressionVisitorFactory;

/**
 * This class represents the statement
 * UPDATE
 */
public class Update extends UpDel {

    private final ArrayList<Column> columns = Utils.newSmallArrayList();
    private final HashMap<Column, Expression> expressionMap = new HashMap<>();

    public Update(ServerSession session) {
        super(session);
        SystemOutline.createNode(SystemOutlineNode.Update);
    }

    @Override
    public int getType() {
        return SQLStatement.UPDATE;
    }

    /**
     * Add an assignment of the form column = expression.
     *
     * @param column the column
     * @param expression the expression
     */
    public void setAssignment(Column column, Expression expression) {
        if (expressionMap.containsKey(column)) {
            throw DbException.get(ErrorCode.DUPLICATE_COLUMN_NAME_1, column.getName());
        }
        columns.add(column);
        expressionMap.put(column, expression);
        if (expression instanceof Parameter) {
            Parameter p = (Parameter) expression;
            p.setColumn(column);
        }
    }

    @Override
    public String getPlanSQL() {
        StatementBuilder buff = new StatementBuilder("UPDATE ");
        buff.append(tableFilter.getPlanSQL(false)).append("\nSET\n    ");
        for (int i = 0, size = columns.size(); i < size; i++) {
            Column c = columns.get(i);
            Expression e = expressionMap.get(c);
            buff.appendExceptFirst(",\n    ");
            buff.append(c.getName()).append(" = ");
            e.getSQL(buff);
        }
        appendPlanSQL(buff);
        return buff.toString();
    }

    public boolean isDeterministic() {
        DeterministicVisitor dv = ExpressionVisitorFactory.getDeterministicVisitor();
        if (condition != null) {
            if (!dv.visitExpression(condition))
                return false;
        }
        int size = columns.size();
        for (int i = 0; i < size; i++) {
            Column c = columns.get(i);
            Expression e = expressionMap.get(c);
            if (!dv.visitExpression(e))
                return false;
        }
        return true;
    }

    @Override
    public PreparedSQLStatement prepare() {
        int size = columns.size();
        HashSet<Column> columnSet = new HashSet<>(size + 1);
        if (condition != null) {
            condition.mapColumns(tableFilter, 0);
            condition = condition.optimize(session);
            condition.createIndexConditions(session, tableFilter);
            condition.getColumns(columnSet);
        }
        for (int i = 0; i < size; i++) {
            Column c = columns.get(i);
            Expression e = expressionMap.get(c);
            e.mapColumns(tableFilter, 0);
            expressionMap.put(c, e.optimize(session));

            columnSet.add(c);
            e.getColumns(columnSet); // 例如f1=f2*2;
        }
        tableFilter.createColumnIndexes(columnSet);
        tableFilter.preparePlan(session, 1);

        if (session.isReplicationMode())
            session.setDeterministic(isDeterministic());
        return this;
    }

    @Override
    public YieldableBase<Integer> createYieldableUpdate(AsyncResultHandler<Integer> asyncHandler) {
        if (isShardingMode())
            return createYieldableShardingUpdate(asyncHandler); // 处理sharding模式
        else
            return new YieldableUpdate(this, asyncHandler); // 处理单机模式、复制模式
    }

    private static class YieldableUpdate extends YieldableUpDel {

        final Update updateStatement;
        final Column[] columns;
        final int[] updateColumnIndexes;
        final int columnCount;

        public YieldableUpdate(Update statement, AsyncResultHandler<Integer> asyncHandler) {
            super(statement, asyncHandler);
            this.updateStatement = statement;
            columns = table.getColumns();
            columnCount = columns.length;

            int size = statement.columns.size();
            updateColumnIndexes = new int[size];
            for (int i = 0; i < size; i++) {
                updateColumnIndexes[i] = statement.columns.get(i).getColumnId();
            }
        }

        @Override
        protected int getRightMask() {
            return Right.UPDATE;
        }

        @Override
        protected int getTriggerType() {
            return Trigger.UPDATE;
        }

        private Row preparedNewRow;
        private Row originalOldRow;
        private boolean rowPrepared;
        private boolean fireRowPrepared;
        private int rowSavepoint = -1;

        private void clearPreparedRow() {
            preparedNewRow = null;
            originalOldRow = null;
            rowPrepared = false;
            fireRowPrepared = false;
            rowSavepoint = -1;
        }

        private boolean rollbackRowSavepoint() {
            int sp = rowSavepoint;
            rowSavepoint = -1;
            if (sp >= 0) {
                try {
                    session.rollbackTo(sp);
                } catch (Throwable t) {
                    setPendingException(t);
                    return false;
                }
            }
            return true;
        }

        @Override
        protected boolean upDel(Row oldRow) {
            // 首次执行时一次性完成默认值/序列/计算列/BEFORE触发器并保留结果；
            // wait/retry 时回滚本行保存点后直接复用 preparedNewRow，绝不重跑这些副作用。
            if (!rowPrepared) {
                Row newRow = preparedNewRow;
                if (newRow == null) {
                    newRow = createNewRow(oldRow);
                    preparedNewRow = newRow;
                }
                table.validateConvertUpdateSequence(session, newRow);
                boolean fireRow = table.fireRow();
                boolean done = false;
                if (fireRow) {
                    done = fireBeforeRow(table, oldRow, newRow);
                }
                if (pendingException != null || done) {
                    clearPreparedRow();
                    return false;
                }
                // 更新行时oldRow的列值会被新行覆盖，修改主键字段时还会变成一个没有列值的墓碑行，
                // 所以要在更新前保留一份，否则after触发器和外键约束拿到的就不是旧值了
                originalOldRow = fireRow ? copyRow(oldRow) : null;
                fireRowPrepared = fireRow;
                rowPrepared = true;
            }
            final Row newRow = preparedNewRow;
            final Row oldRowSnapshot = originalOldRow;
            final boolean fireRow = fireRowPrepared;
            beginRowOperation();
            // 保存点放在BEFORE触发器之后、真正写index之前：wait/retry只回滚本行的
            // 索引/LOB部分修改，不吞掉BEFORE触发器已经产生的一次性效果。
            rowSavepoint = session.getTransaction().getSavepointId();
            onPendingOperationStart();
            final boolean[] callbackHandled = new boolean[1];
            try {
                table.updateRow(session, oldRow, newRow, updateColumnIndexes, true, ar -> {
                    if (callbackHandled[0]) {
                        return;
                    }
                    callbackHandled[0] = true;
                    if (isWaitOrRetryResult(ar)) {
                        if (!rollbackRowSavepoint()) {
                            clearPreparedRow();
                            onRowOperationComplete();
                            onPendingOperationComplete(
                                    new AsyncResult<>(pendingException));
                            return;
                        }
                        onRowOperationRetry();
                    } else {
                        if (fireRow && ar.isSucceeded() && pendingException == null) {
                            fireAfterRow(table, oldRowSnapshot, newRow);
                        }
                        clearPreparedRow();
                        if (ar.isSucceeded() && pendingException != null) {
                            ar = new AsyncResult<>(pendingException);
                        }
                        onRowOperationComplete();
                    }
                    onPendingOperationComplete(ar);
                });
            } catch (Throwable t) {
                if (!callbackHandled[0]) {
                    if (t == DbObjectLock.LOCKED_EXCEPTION) {
                        if (!rollbackRowSavepoint()) {
                            clearPreparedRow();
                            onRowOperationComplete();
                            onPendingOperationComplete(new AsyncResult<>(pendingException));
                        } else {
                            onRowOperationRetry();
                            onPendingOperationAbortedForRetry();
                        }
                    } else {
                        clearPreparedRow();
                        onRowOperationComplete();
                        onPendingOperationComplete(new AsyncResult<>(t));
                    }
                }
                throw t;
            }
            return true;
        }

        // 只保留行号和列值，用于更新后还能拿到更新前的数据
        private Row copyRow(Row row) {
            Value[] columns = row.getColumns();
            if (columns == null) {
                return row;
            }
            Value[] copy = new Value[columns.length];
            System.arraycopy(columns, 0, copy, 0, columns.length);
            return new Row(row.getKey(), copy);
        }

        private Row createNewRow(Row oldRow) {
            Row newRow = table.getTemplateRow();
            newRow.setKey(oldRow.getKey()); // 复用原来的行号
            for (int i = 0; i < columnCount; i++) {
                Column column = columns[i];
                Expression newExpr = updateStatement.expressionMap.get(column);
                Value newValue;
                if (newExpr == null) {
                    newValue = oldRow.getValue(i);
                } else if (newExpr == ValueExpression.getDefault()) {
                    newValue = table.getDefaultValue(session, column);
                } else {
                    newValue = column.convert(newExpr.getValue(session));
                }
                newRow.setValue(i, newValue);
            }
            return newRow;
        }
    }
}
