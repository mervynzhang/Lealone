/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.sql.dml;

import java.util.ArrayList;
import java.util.List;

import com.lealone.agent.SystemOutline;
import com.lealone.agent.SystemOutlineNode;
import com.lealone.common.exceptions.DbException;
import com.lealone.common.util.StatementBuilder;
import com.lealone.db.DataHandler;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.command.CommandParameter;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.result.Result;
import com.lealone.db.result.ResultTarget;
import com.lealone.db.row.Row;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.SessionStatus;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.sql.PreparedSQLStatement;
import com.lealone.sql.executor.YieldableBase;
import com.lealone.sql.executor.YieldableLoopUpdateBase;
import com.lealone.sql.expression.Expression;
import com.lealone.sql.expression.Parameter;
import com.lealone.sql.expression.visitor.DeterministicVisitor;
import com.lealone.sql.expression.visitor.ExpressionVisitorFactory;
import com.lealone.sql.optimizer.TableFilter;
import com.lealone.sql.query.Query;
import com.lealone.sql.query.Select;
import com.lealone.sql.query.YieldableSelect;

// merge和insert的基类
public abstract class MerSert extends ManipulationStatement {

    protected Table table;
    protected Column[] columns;
    protected Query query;
    protected final ArrayList<Expression[]> list = new ArrayList<>();

    protected List<Value[]> batchParameterValues;

    public MerSert(ServerSession session) {
        super(session);
    }

    @Override
    public boolean isCacheable() {
        return true;
    }

    public void setTable(Table table) {
        this.table = table;
    }

    @Override
    protected java.util.ArrayList<Table> getLayoutTables() {
        java.util.ArrayList<Table> tables = super.getLayoutTables();
        if (table == null) {
            return tables;
        }
        if (tables == null) {
            tables = new java.util.ArrayList<>(1);
            tables.add(table);
        } else if (!tables.contains(table)) {
            tables.add(table);
        }
        return tables;
    }

    @Override
    public String getTableName() {
        return table.getName();
    }

    public void setColumns(Column[] columns) {
        this.columns = columns;
    }

    public void setQuery(Query query) {
        this.query = query;
    }

    public Query getQuery() {
        return query;
    }

    public void addRow(Expression[] expr) {
        list.add(expr);
    }

    public void clearRows() {
        list.clear();
    }

    @Override
    public void setLocal(boolean local) {
        super.setLocal(local);
        if (query != null)
            query.setLocal(local);
    }

    @Override
    public void setBatchParameterValues(List<Value[]> batchParameterValues) {
        this.batchParameterValues = batchParameterValues;
    }

    @Override
    public void checkParameters() {
        if (batchParameterValues == null) {
            super.checkParameters();
        }
    }

    @Override
    public int getPriority() {
        if (getCurrentRowNumber() > 0)
            return priority;

        if (query != null || list.size() > 10)
            priority = NORM_PRIORITY - 1;
        else
            priority = MAX_PRIORITY;
        return priority;
    }

    protected void getValuesPlanSQL(StatementBuilder buff) {
        if (list.size() > 0) {
            buff.append("VALUES ");
            int row = 0;
            if (list.size() > 1) {
                buff.append('\n');
            }
            for (Expression[] expr : list) {
                if (row++ > 0) {
                    buff.append(",\n");
                }
                buff.append('(');
                buff.resetCount();
                for (Expression e : expr) {
                    buff.appendExceptFirst(", ");
                    if (e == null) {
                        buff.append("DEFAULT");
                    } else {
                        e.getSQL(buff);
                    }
                }
                buff.append(')');
            }
        } else {
            buff.append(query.getPlanSQL());
        }
    }

    public boolean isDeterministic() {
        DeterministicVisitor dv = ExpressionVisitorFactory.getDeterministicVisitor();
        if (list.size() > 0) {
            for (Expression[] expr : list) {
                for (int i = 0, len = expr.length; i < len; i++) {
                    Expression e = expr[i];
                    if (e != null) {
                        if (!dv.visitExpression(e))
                            return false;
                    }
                }
            }
        } else {
            return query.accept(dv);
        }
        return true;
    }

    @Override
    public PreparedSQLStatement prepare() {
        SystemOutline.createNode(SystemOutlineNode.MerSert_prepare);
        if (columns == null) {
            if (list.size() > 0 && list.get(0).length == 0) {
                // special case where table is used as a sequence
                columns = new Column[0];
            } else {
                columns = table.getColumns();
            }
        }
        if (list.size() > 0) {
            for (Expression[] expr : list) {
                if (expr.length != columns.length) {
                    throw DbException.get(ErrorCode.COLUMN_COUNT_DOES_NOT_MATCH);
                }
                for (int i = 0, len = expr.length; i < len; i++) {
                    Expression e = expr[i];
                    if (e != null) {
                        e = e.optimize(session);
                        if (e instanceof Parameter) {
                            Parameter p = (Parameter) e;
                            p.setColumn(columns[i]);
                        }
                        expr[i] = e;
                    }
                }
            }
        } else {
            query.prepare();
            if (query.getColumnCount() != columns.length) {
                throw DbException.get(ErrorCode.COLUMN_COUNT_DOES_NOT_MATCH);
            }
        }
        if (session.isReplicationMode())
            session.setDeterministic(isDeterministic());
        return this;
    }

    @Override
    public int update() {
        return syncExecute(createYieldableUpdate(null));
    }

    @Override
    protected void collectLayoutExpressionDependencies(java.util.Set<com.lealone.db.DbObject> deps) {
        if (query != null) {
            for (Table t : query.getTables()) {
                if (t != null) {
                    deps.add(t);
                }
            }
        }
    }

    protected static abstract class YieldableMerSert extends YieldableLoopUpdateBase
            implements ResultTarget {

        final MerSert merSertStatement;
        final Table table;
        final int listSize;

        int index;
        YieldableBase<Result> yieldableQuery;
        private boolean rowInProgress;
        private boolean rowRetry;
        private boolean rowStarted;
        private boolean rowCompleted;
        private Row pendingRow;
        private Value[] pendingSelectValues;
        private boolean rowPrepared;
        private boolean preparedFireRow;
        private int rowSavepoint = -1;
        private boolean queryStarted;
        private boolean queryCompleted;
        private boolean queryResultTaken;
        private Result materializedResult;
        private boolean nestedCleanupDone;

        public YieldableMerSert(MerSert statement, AsyncResultHandler<Integer> asyncHandler) {
            super(statement, asyncHandler);
            this.merSertStatement = statement;
            table = statement.table;
            listSize = statement.batchParameterValues != null ? statement.batchParameterValues.size()
                    : statement.list.size();
            pinTableLayout(table);
            pinStatementLayoutTables();
        }

        @Override
        protected void startInternal() {
            merSertStatement.setCurrentRowNumber(0);
            if (merSertStatement.query != null) {
                // 嵌套 SELECT 的结果由 MerSert 消费/释放，本次执行不能读写 Select.resultCache，
                // 但不能永久修改共享 Select 的 noCache 状态。
                // 只有最简单的单表 QFlat 才直接流式写入目标；DISTINCT/GROUP BY/ORDER BY/
                // LIMIT/OFFSET/窗口/连接等都会先物化成 LocalResult，再由 MerSert 逐行消费，
                // 这样插入等待/重试不会破坏算子内部状态，也不会丢掉/重复输出行。
                ResultTarget target = canStreamQueryToTarget() ? this : null;
                Query query = merSertStatement.query;
                if (query instanceof Select) {
                    yieldableQuery = ((Select) query).createYieldableQuery(0, false, null, target,
                            false);
                } else {
                    yieldableQuery = query.createYieldableQuery(0, false, null, target);
                }
            }
        }

        @Override
        public void stop() {
            if (nestedCleanupDone) {
                super.stop();
                return;
            }
            nestedCleanupDone = true;
            try {
                YieldableBase<Result> query = yieldableQuery;
                if (query != null) {
                    try {
                        if (queryStarted && !query.isStopped()) {
                            if (query instanceof YieldableSelect) {
                                ((YieldableSelect) query).abort();
                            } else {
                                query.stop();
                            }
                        }
                    } finally {
                        // 即使嵌套查询 stop/abort 抛异常，也显式、幂等地归还它占用的命令计数
                        query.releaseCurrentCommand();
                    }
                }
            } finally {
                closeMaterializedResult();
                super.stop();
            }
        }

        @Override
        protected void executeLoopUpdate() {
            SystemOutline.createNode(SystemOutlineNode.MerSert_executeLoopUpdate);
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
        }

        private void beginRowOperation() {
            rowInProgress = true;
            rowRetry = false;
        }

        private void onRowOperationRetry() {
            rowRetry = true;
            rowInProgress = true;
        }

        private void onRowOperationComplete() {
            rowInProgress = false;
        }

        private void clearRow() {
            pendingRow = null;
            rowStarted = false;
            rowCompleted = false;
            rowPrepared = false;
            preparedFireRow = false;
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

        private void executeLoopUpdate0() {
            if (yieldableQuery == null) {
                executeListLoop();
            } else {
                executeSelectLoop();
            }
        }

        private void executeListLoop() {
            while (pendingException == null && index < listSize) {
                session.pumpStatementCancel(index);
                if (rowStarted) {
                    if (rowRetry) {
                        // 保留当前 index 和准备好的 row，重试同一行（不重跑表达式/触发器）
                        rowRetry = false;
                        rowInProgress = false;
                    }
                    if (rowInProgress) {
                        if (hasPendingOperation()) {
                            suspendForPendingOperation();
                        }
                        return;
                    }
                    if (pendingException != null) {
                        return;
                    }
                    if (rowCompleted) {
                        clearRow();
                        if (yieldIfNeeded(++index)) {
                            return;
                        }
                        continue;
                    }
                    // wait/retry 之后重放同一行
                    merSert(pendingRow);
                    if (pendingException != null) {
                        return;
                    }
                    if (rowInProgress) {
                        if (hasPendingOperation()) {
                            suspendForPendingOperation();
                        }
                        return;
                    }
                    if (rowRetry) {
                        if (!session.needYieldOrWait()) {
                            session.setStatus(SessionStatus.STATEMENT_YIELDED);
                        }
                        return;
                    }
                    // 没有走异步 addRow 的路径(例如 MERGE 只做了 UPDATE)或者已完成
                    clearRow();
                    // 只有成功且没有挂起异常时才推进 index
                    if (yieldIfNeeded(++index)) {
                        return;
                    }
                    continue;
                }
                Row row = createNewRow();
                pendingRow = row;
                rowStarted = true;
                rowCompleted = false;
                rowPrepared = false;
                preparedFireRow = false;
                rowSavepoint = -1;
                merSert(row);
                if (pendingException != null) {
                    // 异常时不推进 index，交给语句错误处理
                    return;
                }
                if (rowInProgress) {
                    if (hasPendingOperation()) {
                        suspendForPendingOperation();
                    }
                    return;
                }
                if (rowRetry) {
                    if (!session.needYieldOrWait()) {
                        session.setStatus(SessionStatus.STATEMENT_YIELDED);
                    }
                    return;
                }
                // 只有当前行真正完成后才推进 index
                clearRow();
                if (yieldIfNeeded(++index)) {
                    return;
                }
            }
            if (pendingException == null && !rowInProgress && !rowRetry && !rowStarted) {
                onLoopEnd();
            }
        }

        private void executeSelectLoop() {
            if (rowRetry) {
                // 调度器重新执行本语句：当前行已经保留好，清掉等待标记后重放
                rowRetry = false;
                rowInProgress = false;
            }
            while (pendingException == null) {
                session.pumpStatementCancel(updateCount);
                if (pendingSelectValues != null) {
                    Value[] values = pendingSelectValues;
                    Row row;
                    try {
                        row = createNewRow(values);
                    } catch (RuntimeException e) {
                        if (e == DbObjectLock.LOCKED_EXCEPTION) {
                            ensureYieldStatus();
                            return;
                        }
                        throw e;
                    }
                    pendingSelectValues = null;
                    pendingRow = row;
                    rowStarted = true;
                    rowCompleted = false;
                    rowPrepared = false;
                    preparedFireRow = false;
                    rowSavepoint = -1;
                    if (!processPendingRow()) {
                        return;
                    }
                    continue;
                }
                if (rowStarted) {
                    if (rowRetry) {
                        ensureYieldStatus();
                        return;
                    }
                    if (rowInProgress) {
                        if (hasPendingOperation()) {
                            suspendForPendingOperation();
                        } else {
                            ensureYieldStatus();
                        }
                        return;
                    }
                    if (pendingException != null) {
                        return;
                    }
                    if (rowCompleted) {
                        clearRow();
                        if (yieldIfNeeded(updateCount)) {
                            return;
                        }
                        continue;
                    }
                    if (pendingRow == null) {
                        clearRow();
                        continue;
                    }
                    // wait/retry 失败的行在这里重放，复用 pendingRow/保存点
                    if (!processPendingRow()) {
                        return;
                    }
                    continue;
                }
                if (materializedResult != null) {
                    boolean hasRow;
                    try {
                        hasRow = materializedResult.next();
                    } catch (Throwable t) {
                        setPendingException(t);
                        return;
                    }
                    if (!hasRow) {
                        closeMaterializedResult();
                        onLoopEnd();
                        return;
                    }
                    pendingSelectValues = copyValues(materializedResult.currentRow());
                    continue;
                }
                if (queryCompleted) {
                    if (!queryResultTaken) {
                        queryResultTaken = true;
                        Result result = yieldableQuery != null ? yieldableQuery.getResult() : null;
                        if (result != null) {
                            materializedResult = result;
                            continue;
                        }
                    }
                    onLoopEnd();
                    return;
                }
                if (yieldableQuery == null) {
                    onLoopEnd();
                    return;
                }
                queryStarted = true;
                try {
                    yieldableQuery.run();
                } catch (Throwable t) {
                    if (t == DbObjectLock.LOCKED_EXCEPTION) {
                        ensureYieldStatus();
                        return;
                    }
                    setPendingException(t);
                    return;
                }
                if (pendingException != null) {
                    return;
                }
                if (yieldableQuery.isStopped()) {
                    queryCompleted = true;
                    if (session.getStatus() == SessionStatus.STATEMENT_COMPLETED) {
                        session.setStatus(SessionStatus.STATEMENT_RUNNING);
                    }
                    continue;
                }
                if (rowStarted) {
                    if (rowRetry) {
                        ensureYieldStatus();
                        return;
                    }
                    if (rowInProgress) {
                        if (hasPendingOperation()) {
                            suspendForPendingOperation();
                        } else {
                            ensureYieldStatus();
                        }
                        return;
                    }
                    if (rowCompleted) {
                        continue;
                    }
                    return;
                }
                if (pendingSelectValues != null) {
                    ensureYieldStatus();
                    return;
                }
                if (session.needYieldOrWait()) {
                    return;
                }
                return;
            }
        }

        private boolean processPendingRow() {
            try {
                merSert(pendingRow);
            } catch (RuntimeException e) {
                if (e == DbObjectLock.LOCKED_EXCEPTION) {
                    ensureYieldStatus();
                    return false;
                }
                throw e;
            }
            if (pendingException != null) {
                return false;
            }
            if (rowRetry) {
                ensureYieldStatus();
                return false;
            }
            if (rowInProgress) {
                if (hasPendingOperation()) {
                    suspendForPendingOperation();
                } else {
                    ensureYieldStatus();
                }
                return false;
            }
            // 没有走异步 addRow 的路径（例如 MERGE 只做了 UPDATE）也算当前行完成
            clearRow();
            if (yieldIfNeeded(updateCount)) {
                return false;
            }
            return true;
        }

        private void ensureYieldStatus() {
            if (!session.needYieldOrWait()) {
                session.setStatus(SessionStatus.STATEMENT_YIELDED);
            }
        }

        private static Value[] copyValues(Value[] values) {
            Value[] copy = new Value[values.length];
            System.arraycopy(values, 0, copy, 0, values.length);
            return copy;
        }

        private void closeMaterializedResult() {
            if (materializedResult != null) {
                try {
                    materializedResult.close();
                } catch (Throwable ignore) {
                }
                materializedResult = null;
            }
        }

        protected Row createNewRow() {
            Row newRow = table.getTemplateRow(); // newRow的长度是全表字段的个数，会>=columns的长度
            Expression[] expr;
            if (merSertStatement.batchParameterValues != null) {
                expr = merSertStatement.list.get(0);
                Value[] parameters = merSertStatement.batchParameterValues.get(index);
                List<? extends CommandParameter> params = merSertStatement.getParameters();
                if (parameters == null) {
                    throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                            "Batch parameter values is null");
                }
                if (params == null) {
                    throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                            "Prepared statement has no parameters");
                }
                if (parameters.length != params.size()) {
                    throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                            "Parameter count mismatch for prepared statement: expected "
                                    + params.size() + " but got " + parameters.length);
                }
                for (int i = 0, size = parameters.length; i < size; i++) {
                    CommandParameter p = params.get(i);
                    p.setValue(parameters[i]);
                }
            } else {
                expr = merSertStatement.list.get(index);
            }
            int columnLen = merSertStatement.columns.length;
            for (int i = 0; i < columnLen; i++) {
                Column c = merSertStatement.columns[i];
                int index = c.getColumnId(); // 从0开始
                Expression e = expr[i];
                if (e != null) {
                    // e can be null (DEFAULT)
                    e = e.optimize(session);
                    try {
                        Value v = c.convert(e.getValue(session));
                        newRow.setValue(index, v);
                    } catch (DbException ex) {
                        throw merSertStatement.setRow(ex, this.index + 1, getSQL(expr));
                    }
                }
            }
            return newRow;
        }

        protected Row createNewRow(Value[] values) {
            Row newRow = table.getTemplateRow();
            for (int i = 0, len = merSertStatement.columns.length; i < len; i++) {
                Column c = merSertStatement.columns[i];
                int index = c.getColumnId();
                try {
                    Value v = c.convert(values[i]);
                    newRow.setValue(index, v);
                } catch (DbException ex) {
                    throw merSertStatement.setRow(ex, updateCount + 1, getSQL(values));
                }
            }
            return newRow;
        }

        protected void addRowInternal(Row newRow) {
            if (pendingRow == null) {
                pendingRow = newRow;
                rowStarted = true;
            }
            final Row pendingNewRow = pendingRow;
            if (!rowPrepared) {
                // 默认值/序列/计算列/BEFORE触发器只执行一次，重试时复用 pendingNewRow
                table.validateConvertUpdateSequence(session, pendingNewRow);
                boolean done = false;
                boolean fireRow = table.fireRow();
                if (fireRow) {
                    done = fireBeforeRow(table, null, pendingNewRow);
                }
                if (pendingException != null) {
                    clearRow();
                    return;
                }
                preparedFireRow = fireRow;
                if (done) {
                    rowCompleted = true;
                    return;
                }
                rowPrepared = true;
            }
            final boolean fireRow = preparedFireRow;
            beginRowOperation();
            rowSavepoint = session.getTransaction().getSavepointId();
            onPendingOperationStart();
            boolean[] completed = new boolean[1];
            try {
                table.addRow(session, pendingNewRow, ar -> {
                    if (completed[0]) {
                        return;
                    }
                    completed[0] = true;
                    if (isWaitOrRetryResult(ar)) {
                        if (!rollbackRowSavepoint()) {
                            clearRow();
                            onRowOperationComplete();
                            onPendingOperationComplete(new AsyncResult<>(pendingException));
                            return;
                        }
                        onRowOperationRetry();
                    } else {
                        if (fireRow && ar.isSucceeded() && pendingException == null) {
                            fireAfterRow(table, null, pendingNewRow);
                        }
                        if (ar.isSucceeded() && pendingException == null) {
                            rowCompleted = true;
                        } else {
                            clearRow();
                        }
                        if (ar.isSucceeded() && pendingException != null) {
                            ar = new AsyncResult<>(pendingException);
                        }
                        onRowOperationComplete();
                    }
                    onPendingOperationComplete(ar);
                });
            } catch (Throwable t) {
                if (!completed[0]) {
                    if (t == DbObjectLock.LOCKED_EXCEPTION) {
                        if (!rollbackRowSavepoint()) {
                            clearRow();
                            onRowOperationComplete();
                            onPendingOperationComplete(new AsyncResult<>(pendingException));
                        } else {
                            onRowOperationRetry();
                            onPendingOperationAbortedForRetry();
                        }
                    } else {
                        clearRow();
                        onRowOperationComplete();
                        onPendingOperationComplete(new AsyncResult<>(t));
                    }
                }
                throw t;
            }
        }

        protected abstract void merSert(Row row);

        // 只有最简单的单表 QFlat/QDistinct 才直接流式写到目标；复杂查询改走 LocalResult
        // 物化后再逐行消费，避免等待/重试中断算子内部状态。
        private boolean canStreamQueryToTarget() {
            Query q = merSertStatement.query;
            if (!(q instanceof Select)) {
                return false;
            }
            Select sel = (Select) q;
            if (!optimizeInsertFromSelect()
                    || !session.getDatabase().getSettings().optimizeInsertFromSelect) {
                return false;
            }
            if (!sel.isDistinctQuery() && sel.isDistinct()) {
                return false;
            }
            if (sel.isForUpdate() || sel.isQuickAggregateQuery() || sel.hasWindowFunctions()
                    || sel.isGroupQuery() || sel.isGroupSortedQuery()
                    || sel.getSortOrder() != null || sel.getLimit() != null
                    || sel.getOffset() != null) {
                return false;
            }
            TableFilter tf = sel.getTopTableFilter();
            if (tf == null || tf.getJoin() != null || tf.getNestedJoin() != null) {
                return false;
            }
            return true;
        }

        // 流式查询的当前源行已经完成投影，如果目标插入 wait/retry 暂停，
        // 恢复查询时要把源游标前移一行，避免重新计算 SELECT 表达式（如 NEXTVAL）或重复输出。
        // QDistinct 的游标在产生输出前已经前进，恢复时直接 next() 即可。
        private void advanceStreamingQuerySourceRow() {
            Query q = merSertStatement.query;
            if (!(q instanceof Select)) {
                return;
            }
            Select sel = (Select) q;
            if (!canStreamQueryToTarget() || sel.isDistinctQuery()) {
                return;
            }
            sel.getTopTableFilter().next();
        }

        // 以下实现ResultTarget接口，可以在执行查询时，边查边增加新记录
        @Override
        public boolean addRow(Value[] values) {
            if (rowStarted || pendingSelectValues != null) {
                // 前一行还没完成(理论上查询已经被挂起)，让出控制权等它重试/回调完成
                ensureYieldStatus();
                throw DbObjectLock.LOCKED_EXCEPTION;
            }
            Row row;
            try {
                row = createNewRow(values);
            } catch (RuntimeException e) {
                if (e == DbObjectLock.LOCKED_EXCEPTION) {
                    pendingSelectValues = copyValues(values);
                    ensureYieldStatus();
                    advanceStreamingQuerySourceRow();
                }
                throw e;
            }
            pendingRow = row;
            rowStarted = true;
            rowCompleted = false;
            rowPrepared = false;
            preparedFireRow = false;
            rowSavepoint = -1;
            try {
                merSert(row);
            } catch (RuntimeException e) {
                if (e == DbObjectLock.LOCKED_EXCEPTION) {
                    ensureYieldStatus();
                    advanceStreamingQuerySourceRow();
                }
                throw e;
            }
            if (pendingException != null) {
                Throwable t = pendingException;
                if (t instanceof RuntimeException) {
                    throw (RuntimeException) t;
                }
                throw DbException.convert(t);
            }
            if (rowRetry) {
                ensureYieldStatus();
                advanceStreamingQuerySourceRow();
                throw DbObjectLock.LOCKED_EXCEPTION;
            }
            if (rowInProgress) {
                // 查询算子忽略 addRow 的返回值，必须用控制异常中断本次 run 才能等异步回调；
                // 当前行已保留在 pendingRow，源游标前移后恢复查询不会重复处理这一行。
                ensureYieldStatus();
                advanceStreamingQuerySourceRow();
                throw DbObjectLock.LOCKED_EXCEPTION;
            }
            clearRow();
            if (yieldIfNeeded(updateCount + 1)) {
                return true;
            }
            return false;
        }

        @Override
        public int getRowCount() {
            return updateCount;
        }

        @Override
        public boolean optimizeInsertFromSelect() {
            // 对于insert into t select * from t这样的场景需要禁用优化
            // 因为会产生无限循环
            if (merSertStatement.query != null) {
                for (TableFilter tf : merSertStatement.query.getFilters()) {
                    if (table.getId() == tf.getTable().getId())
                        return false;
                }
                return true;
            }
            return false;
        }
    }
}
