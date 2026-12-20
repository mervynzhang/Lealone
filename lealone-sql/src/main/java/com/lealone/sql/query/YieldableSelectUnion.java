/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.sql.query;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.result.LocalResult;
import com.lealone.db.result.Result;
import com.lealone.db.result.ResultTarget;
import com.lealone.db.session.SessionStatus;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueInt;
import com.lealone.db.value.ValueNull;
import com.lealone.sql.executor.YieldableBase;
import com.lealone.sql.expression.Expression;
import com.lealone.sql.expression.ValueExpression;
import com.lealone.sql.optimizer.TableFilter;

class YieldableSelectUnion extends YieldableQueryBase {

    private final SelectUnion selectUnion;
    private final ResultTarget target;

    private Expression limitExpr;
    private boolean insertFromSelect;
    private YieldableBase<Result> leftYieldableQuery;
    private YieldableBase<Result> rightYieldableQuery;
    private int columnCount;
    private LocalResult result;
    private Result leftRows;
    private Result rightRows;
    private LocalResult temp;
    private int rowNumber;
    private boolean done;
    private boolean completed;

    public YieldableSelectUnion(SelectUnion selectUnion, int maxRows, boolean scrollable,
            AsyncResultHandler<Result> asyncHandler, ResultTarget target) {
        super(selectUnion, maxRows, scrollable, asyncHandler);
        this.selectUnion = selectUnion;
        this.target = target;
        for (TableFilter filter : selectUnion.getFilters()) {
            if (filter != null) {
                pinTableLayout(filter.getTable());
            }
        }
        pinStatementLayoutTables();
    }

    @Override
    protected int getReplacementMaxRows() {
        return maxRows;
    }

    @Override
    protected boolean isReplacementScrollable() {
        return scrollable;
    }

    @Override
    protected void startInternal() {
        selectUnion.fireBeforeSelectTriggers();
        // union doesn't always know the parameter list of the left and right queries
        if (maxRows != 0) {
            // maxRows is set (maxRows 0 means no limit)
            int l;
            if (limitExpr == null) {
                l = -1;
            } else {
                Value v = limitExpr.getValue(session);
                l = v == ValueNull.INSTANCE ? -1 : v.getInt();
            }
            if (l < 0) {
                // for limitExpr, 0 means no rows, and -1 means no limit
                l = maxRows;
            } else {
                l = Math.min(l, maxRows);
            }
            limitExpr = ValueExpression.get(ValueInt.get(l));
        }

        if (session.getDatabase().getSettings().optimizeInsertFromSelect) {
            if (selectUnion.unionType == SelectUnion.UNION_ALL && target != null) {
                if (selectUnion.sort == null && !selectUnion.distinct && maxRows == 0
                        && selectUnion.offsetExpr == null && limitExpr == null) {
                    insertFromSelect = true;
                    leftYieldableQuery = createChildYieldableQuery(selectUnion.left, target);
                    rightYieldableQuery = createChildYieldableQuery(selectUnion.right, target);
                    return;
                }
            }
        }
        columnCount = selectUnion.left.getColumnCount();
        result = new LocalResult(session, selectUnion.expressionArray, columnCount);
        if (selectUnion.sort != null) {
            result.setSortOrder(selectUnion.sort);
        }
        if (selectUnion.distinct) {
            selectUnion.left.setDistinct(true);
            selectUnion.right.setDistinct(true);
            result.setDistinct();
        }
        switch (selectUnion.unionType) {
        case SelectUnion.UNION:
        case SelectUnion.EXCEPT:
            selectUnion.left.setDistinct(true);
            selectUnion.right.setDistinct(true);
            result.setDistinct();
            break;
        case SelectUnion.UNION_ALL:
            break;
        case SelectUnion.INTERSECT:
            selectUnion.left.setDistinct(true);
            selectUnion.right.setDistinct(true);
            temp = new LocalResult(session, selectUnion.expressionArray, columnCount);
            temp.setDistinct();
            break;
        default:
            DbException.throwInternalError("type=" + selectUnion.unionType);
        }
        leftYieldableQuery = createChildYieldableQuery(selectUnion.left, null);
        rightYieldableQuery = createChildYieldableQuery(selectUnion.right, null);
    }

    // UNION 的子查询结果由 UNION 消费/释放，本次执行不能读写子 Select 的 resultCache，
    // 否则会长期持有完整 LocalResult，也不能永久禁用共享 Select 的缓存。
    private static YieldableBase<Result> createChildYieldableQuery(Query query, ResultTarget target) {
        if (query instanceof Select) {
            return ((Select) query).createYieldableQuery(0, false, null, target, false);
        }
        return query.createYieldableQuery(0, false, null, target);
    }

    @Override
    protected void stopInternal() {
        Throwable error = null;
        try {
            stopChildYieldable(leftYieldableQuery);
        } catch (Throwable t) {
            error = t;
        }
        leftYieldableQuery = null;
        try {
            stopChildYieldable(rightYieldableQuery);
        } catch (Throwable t) {
            if (error == null) {
                error = t;
            } else {
                error.addSuppressed(t);
            }
        }
        rightYieldableQuery = null;

        if (leftRows != null) {
            closeResult(leftRows);
            leftRows = null;
        }
        if (rightRows != null) {
            closeResult(rightRows);
            rightRows = null;
        }
        if (temp != null) {
            closeResult(temp);
            temp = null;
        }
        // target==null 且正常完成时 result 已经通过 setResult 交给上层，不能关闭；
        // 中止/异常或 target!=null 的中间结果必须释放。
        if (result != null && (target != null || !completed || pendingException != null)) {
            closeResult(result);
            result = null;
        }
        if (error != null) {
            if (error instanceof RuntimeException) {
                throw (RuntimeException) error;
            }
            if (error instanceof Error) {
                throw (Error) error;
            }
            throw DbException.convert(error);
        }
    }

    private void stopChildYieldable(YieldableBase<Result> child) {
        if (child == null) {
            return;
        }
        try {
            if (!child.isStopped()) {
                if (child instanceof YieldableSelect) {
                    ((YieldableSelect) child).abort();
                } else {
                    child.stop();
                }
            }
        } finally {
            child.releaseCurrentCommand();
        }
    }

    private static void closeResult(Result r) {
        if (r != null) {
            try {
                r.close();
            } catch (Throwable ignore) {
            }
        }
    }

    @Override
    protected void executeInternal() {
        if (insertFromSelect) {
            if (leftYieldableQuery != null) {
                leftYieldableQuery.run();
                if (leftYieldableQuery.isStopped()) {
                    leftYieldableQuery = null;
                }
            }
            if (leftYieldableQuery == null && rightYieldableQuery != null) {
                rightYieldableQuery.run();
                if (rightYieldableQuery.isStopped()) {
                    rightYieldableQuery = null;
                }
            }
            if (leftYieldableQuery == null && rightYieldableQuery == null) {
                completed = true;
                session.setStatus(SessionStatus.STATEMENT_COMPLETED);
            }
            return;
        }

        switch (selectUnion.unionType) {
        case SelectUnion.UNION_ALL:
        case SelectUnion.UNION: {
            if (leftYieldableQuery != null && runLeftQuery()) {
                return;
            }
            if (leftRows != null && addLeftRows()) {
                return;
            }

            if (rightYieldableQuery != null && runRightQuery()) {
                return;
            }
            if (rightRows != null && addRightRows()) {
                return;
            }
            break;
        }
        case SelectUnion.EXCEPT: {
            if (leftYieldableQuery != null && runLeftQuery()) {
                return;
            }
            if (leftRows != null && addLeftRows()) {
                return;
            }

            if (rightYieldableQuery != null && runRightQuery()) {
                return;
            }
            if (rightRows != null) {
                while (rightRows.next()) {
                    result.removeDistinct(convert(rightRows.currentRow(), columnCount));
                    if (yieldIfNeeded(++rowNumber)) {
                        return;
                    }
                }
                closeResult(rightRows);
                rightRows = null;
            }
            break;
        }
        case SelectUnion.INTERSECT: {
            if (leftYieldableQuery != null && runLeftQuery()) {
                return;
            }
            if (leftRows != null) {
                while (leftRows.next()) {
                    temp.addRow(convert(leftRows.currentRow(), columnCount));
                    if (yieldIfNeeded(++rowNumber)) {
                        return;
                    }
                }
                closeResult(leftRows);
                leftRows = null;
            }

            if (rightYieldableQuery != null && runRightQuery()) {
                return;
            }
            if (rightRows != null) {
                while (rightRows.next()) {
                    Value[] values = convert(rightRows.currentRow(), columnCount);
                    if (temp.containsDistinct(values)) {
                        result.addRow(values);
                    }
                    if (yieldIfNeeded(++rowNumber)) {
                        return;
                    }
                }
                closeResult(rightRows);
                rightRows = null;
                closeResult(temp);
                temp = null;
            }
            break;
        }
        default:
            DbException.throwInternalError("type=" + selectUnion.unionType);
        }
        if (!done) {
            if (selectUnion.offsetExpr != null) {
                result.setOffset(selectUnion.offsetExpr.getValue(session).getInt());
            }
            if (limitExpr != null) {
                Value v = limitExpr.getValue(session);
                if (v != ValueNull.INSTANCE) {
                    result.setLimit(v.getInt());
                }
            }
            rowNumber = 0;
            result.done();
            done = true;
        }
        if (target == null) {
            completed = true;
            setResult(result, result.getRowCount());
        } else {
            while (result.next()) {
                target.addRow(result.currentRow());
                if (yieldIfNeeded(++rowNumber)) {
                    return;
                }
            }
            result.close();
            result = null;
            completed = true;
        }
        session.setStatus(SessionStatus.STATEMENT_COMPLETED);
    }

    private boolean runLeftQuery() {
        if (leftRows == null) {
            leftYieldableQuery.run();
            if (leftYieldableQuery.isStopped()) {
                rowNumber = 0;
                leftRows = leftYieldableQuery.getResult();
                leftYieldableQuery = null;
                return false;
            }
        }
        return true;
    }

    private boolean runRightQuery() {
        if (rightRows == null) {
            rightYieldableQuery.run();
            if (rightYieldableQuery.isStopped()) {
                rowNumber = 0;
                rightRows = rightYieldableQuery.getResult();
                rightYieldableQuery = null;
                return false;
            }
        }
        return true;
    }

    private boolean addLeftRows() {
        while (leftRows.next()) {
            result.addRow(convert(leftRows.currentRow(), columnCount));
            if (yieldIfNeeded(++rowNumber)) {
                return true;
            }
        }
        closeResult(leftRows);
        leftRows = null;
        return false;
    }

    private boolean addRightRows() {
        while (rightRows.next()) {
            result.addRow(convert(rightRows.currentRow(), columnCount));
            if (yieldIfNeeded(++rowNumber)) {
                return true;
            }
        }
        closeResult(rightRows);
        rightRows = null;
        return false;
    }

    private Value[] convert(Value[] values, int columnCount) {
        Value[] newValues;
        if (columnCount == values.length) {
            // re-use the array if possible
            newValues = values;
        } else {
            // create a new array if needed,
            // for the value hash set
            newValues = new Value[columnCount];
        }
        for (int i = 0; i < columnCount; i++) {
            Expression e = selectUnion.expressions.get(i);
            newValues[i] = values[i].convertTo(e.getType());
        }
        return newValues;
    }
}
