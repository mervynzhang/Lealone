/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.sql.dml;

import com.lealone.common.util.StatementBuilder;
import com.lealone.db.DataHandler;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.row.Row;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueNull;
import com.lealone.sql.executor.YieldableLoopUpdateBase;
import com.lealone.sql.expression.Expression;
import com.lealone.sql.expression.evaluator.AlwaysTrueEvaluator;
import com.lealone.sql.expression.evaluator.ExpressionEvaluator;
import com.lealone.sql.expression.evaluator.ExpressionInterpreter;
import com.lealone.sql.optimizer.TableFilter;
import com.lealone.sql.optimizer.TableIterator;

// update和delete的基类
public abstract class UpDel extends ManipulationStatement {

    protected TableFilter tableFilter;
    protected Expression condition;

    /**
     * The limit expression as specified in the LIMIT or TOP clause.
     */
    protected Expression limitExpr;

    public UpDel(ServerSession session) {
        super(session);
    }

    @Override
    public boolean isCacheable() {
        return true;
    }

    public void setTableFilter(TableFilter tableFilter) {
        this.tableFilter = tableFilter;
    }

    @Override
    public TableFilter getTableFilter() {
        return tableFilter;
    }

    public void setCondition(Expression condition) {
        this.condition = condition;
    }

    public void setLimit(Expression limit) {
        this.limitExpr = limit;
    }

    @Override
    public int getPriority() {
        if (getCurrentRowNumber() > 0)
            return priority;

        priority = NORM_PRIORITY - 1;
        return priority;
    }

    @Override
    public int update() {
        return syncExecute(createYieldableUpdate(null));
    }

    protected void appendPlanSQL(StatementBuilder buff) {
        // 与 Select.getPlanSQL 一样：每个表达式用独立的 builder 打印，
        // 只省略它自己最外层那一对冗余括号，避免把子树里必需的括号（行值/子查询/嵌套算术）一起吞掉
        if (condition != null) {
            buff.append("\nWHERE ");
            Expression.appendChildSQL(buff, condition, false);
        }
        if (limitExpr != null) {
            buff.append("\nLIMIT ");
            Expression.appendChildSQL(buff, limitExpr, false);
        }
    }

    @Override
    protected void collectLayoutExpressionDependencies(java.util.Set<com.lealone.db.DbObject> deps) {
        visitLayoutExpression(deps, condition);
    }

    protected static abstract class YieldableUpDel extends YieldableLoopUpdateBase {

        protected final Table table;
        private final int limitRows; // 如果是0，表示不删除任何记录；如果小于0，表示没有限制
        private final ExpressionEvaluator conditionEvaluator;
        private final TableIterator tableIterator;
        private boolean rowInProgress;
        private boolean rowRetry;

        public YieldableUpDel(UpDel statement, AsyncResultHandler<Integer> asyncHandler) {
            super(statement, asyncHandler);
            table = statement.tableFilter.getTable();
            int limitRows = -1;
            if (statement.limitExpr != null) {
                Value v = statement.limitExpr.getValue(session);
                if (v != ValueNull.INSTANCE) {
                    limitRows = v.getInt();
                }
            }
            this.limitRows = limitRows;

            if (limitRows == 0) {
                tableIterator = new TableIterator(session, statement.tableFilter) {
                    @Override
                    public boolean next() {
                        return false;
                    }
                };
            } else {
                tableIterator = new TableIterator(session, statement.tableFilter);
            }

            if (statement.condition == null)
                conditionEvaluator = new AlwaysTrueEvaluator();
            else
                conditionEvaluator = new ExpressionInterpreter(session, statement.condition);
            // Acquire leases only after construction can no longer throw, so a
            // failed statement constructor never leaks a layout lease.
            pinTableLayout(table);
            pinStatementLayoutTables();
        }

        protected abstract int getRightMask();

        protected abstract int getTriggerType();

        protected abstract boolean upDel(Row oldRow);

        @Override
        protected void startInternal() {
            session.getUser().checkRight(table, getRightMask());
            table.fire(session, getTriggerType(), true);
            tableIterator.start();
        }

        @Override
        protected void stopInternal() {
            table.fire(session, getTriggerType(), false);
        }

        protected void beginRowOperation() {
            rowInProgress = true;
            rowRetry = false;
        }

        protected void onRowOperationRetry() {
            rowRetry = true;
            rowInProgress = true;
        }

        protected void onRowOperationComplete() {
            rowInProgress = false;
        }

        @Override
        protected void executeLoopUpdate() {
            try {
                if (table.containsLargeObject()) {
                    DataHandler dh = session.getDataHandler();
                    session.setDataHandler(table.getDataHandler()); // lob字段通过FILE_READ函数赋值时会用到
                    try {
                        executeLoopUpdate0();
                    } finally {
                        session.setDataHandler(dh);
                    }
                } else {
                    executeLoopUpdate0();
                }
            } catch (RuntimeException e) {
                if (DbObjectLock.LOCKED_EXCEPTION == e) {
                    if (!isPendingOperationRetry()) {
                        rowInProgress = false;
                        rowRetry = false;
                        tableIterator.onLockedException();
                    }
                    // wait/retry 的 callback 已经记录了当前行，下一次重试会从这里继续
                } else {
                    throw e;
                }
            }
        }

        private void executeLoopUpdate0() {
            while (pendingException == null) {
                if (rowRetry) {
                    // 保留当前行：让 TableIterator 重新返回同一行，不能 reset 整个游标重扫整表
                    rowRetry = false;
                    rowInProgress = false;
                    tableIterator.onLockedException();
                }
                if (rowInProgress) {
                    // 异步更新尚未回调，等调度器恢复后再继续
                    return;
                }
                if (limitRows > 0 && updateCount >= limitRows) {
                    onLoopEnd();
                    return;
                }
                if (!tableIterator.next()) {
                    onLoopEnd();
                    return;
                }
                // 不能直接return，执行完一次后再return，否则执行next()得到的记录被跳过了，会产生严重的问题
                boolean yield = yieldIfNeeded(++loopCount);
                if (conditionEvaluator.getBooleanValue()) {
                    int ret = tableIterator.tryLockRow();
                    if (ret < 0) {
                        if (yield)
                            return;
                        continue;
                    } else if (ret == 0) { // 被其他事务锁住了
                        return;
                    }
                    Row row = tableIterator.getRow();
                    upDel(row);
                    if (rowInProgress) {
                        if (hasPendingOperation()) {
                            suspendForPendingOperation();
                        }
                        return;
                    }
                }
                if (yield)
                    return;
            }
        }
    }
}
