/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.sql.dml;

import com.lealone.agent.SystemOutline;
import com.lealone.agent.SystemOutlineNode;
import com.lealone.common.util.StatementBuilder;
import com.lealone.db.api.Trigger;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.auth.Right;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.row.Row;
import com.lealone.db.session.ServerSession;
import com.lealone.db.value.Value;
import com.lealone.sql.PreparedSQLStatement;
import com.lealone.sql.SQLStatement;
import com.lealone.sql.executor.YieldableBase;
import com.lealone.sql.expression.visitor.DeterministicVisitor;
import com.lealone.sql.expression.visitor.ExpressionVisitorFactory;

/**
 * This class represents the statement
 * DELETE
 */
public class Delete extends UpDel {

    public Delete(ServerSession session) {
        super(session);
        SystemOutline.createNode(SystemOutlineNode.Delete);
    }

    @Override
    public int getType() {
        return SQLStatement.DELETE;
    }

    @Override
    public String getPlanSQL() {
        StatementBuilder buff = new StatementBuilder();
        buff.append("DELETE ");
        buff.append("FROM ").append(tableFilter.getPlanSQL(false));
        appendPlanSQL(buff);
        return buff.toString();
    }

    public boolean isDeterministic() {
        DeterministicVisitor dv = ExpressionVisitorFactory.getDeterministicVisitor();
        if (condition != null) {
            if (!dv.visitExpression(condition))
                return false;
        }
        return true;
    }

    @Override
    public PreparedSQLStatement prepare() {
        if (condition != null) {
            condition.mapColumns(tableFilter, 0);
            condition = condition.optimize(session);
            condition.createIndexConditions(session, tableFilter);
            tableFilter.createColumnIndexes(condition);
        }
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
            return new YieldableDelete(this, asyncHandler); // 处理单机模式、复制模式
    }

    private static class YieldableDelete extends YieldableUpDel {

        private Row preparedOldRow;
        private Value[] originalColumns;
        private long oldRowKey;
        private boolean rowPrepared;
        private boolean fireRowPrepared;
        private int rowSavepoint = -1;

        public YieldableDelete(Delete statement, AsyncResultHandler<Integer> asyncHandler) {
            super(statement, asyncHandler);
        }

        @Override
        protected int getRightMask() {
            return Right.DELETE;
        }

        @Override
        protected int getTriggerType() {
            return Trigger.DELETE;
        }

        private void clearPreparedRow() {
            preparedOldRow = null;
            originalColumns = null;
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
            if (!rowPrepared) {
                boolean fireRow = table.fireRow();
                boolean done = false;
                if (fireRow) {
                    done = fireBeforeRow(table, oldRow, null);
                }
                if (pendingException != null || done) {
                    clearPreparedRow();
                    return false;
                }
                // oldRow对象在删除时会变成墓碑/列值被改，提前保留一份旧值给AFTER触发器和外键
                Value[] oldColumns = oldRow.getColumns();
                if (oldColumns != null) {
                    Value[] copy = new Value[oldColumns.length];
                    System.arraycopy(oldColumns, 0, copy, 0, oldColumns.length);
                    oldColumns = copy;
                }
                preparedOldRow = oldRow;
                originalColumns = oldColumns;
                oldRowKey = oldRow.getKey();
                fireRowPrepared = fireRow;
                rowPrepared = true;
            }
            final Row oldRowToRemove = preparedOldRow;
            final Value[] oldColumns = originalColumns;
            final boolean fireRow = fireRowPrepared;
            beginRowOperation();
            rowSavepoint = session.getTransaction().getSavepointId();
            onPendingOperationStart();
            final boolean[] callbackHandled = new boolean[1];
            try {
                table.removeRow(session, oldRowToRemove, true, ar -> {
                    if (callbackHandled[0]) {
                        return;
                    }
                    callbackHandled[0] = true;
                    if (isWaitOrRetryResult(ar)) {
                        if (!rollbackRowSavepoint()) {
                            clearPreparedRow();
                            onRowOperationComplete();
                            onPendingOperationComplete(new AsyncResult<>(pendingException));
                            return;
                        }
                        onRowOperationRetry();
                    } else {
                        if (fireRow && ar.isSucceeded() && pendingException == null) {
                            fireAfterRow(table, new Row(oldRowKey, oldColumns), null);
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
    }
}
