/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.sql.dml;

import java.util.ArrayList;

import com.lealone.db.Procedure;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.async.Future;
import com.lealone.db.result.Result;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.SessionStatus;
import com.lealone.sql.StatementBase;
import com.lealone.sql.executor.YieldableBase;
import com.lealone.sql.expression.Expression;
import com.lealone.sql.expression.Parameter;
import com.lealone.sql.query.YieldableQueryBase;

/**
 * This class represents the statement
 * EXECUTE
 */
public class ExecuteProcedure extends ExecuteStatement {

    private final Procedure procedure;

    public ExecuteProcedure(ServerSession session, Procedure procedure) {
        super(session);
        this.procedure = procedure;
    }

    @Override
    public boolean isQuery() {
        return stmt().isQuery();
    }

    @Override
    public boolean isDDL() {
        // 预编译的DDL通过EXECUTE执行时，外层EXECUTE语句本身必须被识别为DDL，
        // 这样顶层startCurrentCommand和RUNSCRIPT/StatementList的入口检查都能拦住它。
        StatementBase s = stmt();
        return s != null && s.isDDL();
    }

    @Override
    public Future<Result> getMetaData() {
        return stmt().getMetaData();
    }

    private StatementBase stmt() {
        return (StatementBase) procedure.getPrepared();
    }

    private void setParameters() {
        ArrayList<Parameter> params = stmt().getParameters();
        if (params == null)
            return;
        int size = Math.min(params.size(), expressions.size());
        for (int i = 0; i < size; i++) {
            Expression expr = expressions.get(i);
            Parameter p = params.get(i);
            p.setValue(expr.getValue(session));
        }
    }

    @Override
    public int update() {
        session.checkDdlAllowed(stmt());
        setParameters();
        return stmt().update();
    }

    @Override
    public Result query(int limit) {
        session.checkDdlAllowed(stmt());
        setParameters();
        return stmt().query(limit);
    }

    @Override
    public Result queryNoCache(int maxRows) {
        session.checkDdlAllowed(stmt());
        setParameters();
        return stmt().queryNoCache(maxRows);
    }

    // 不能直接把 stmt().createYieldableQueryNoCache(...) 的 yieldable 返回出去：
    // 过程里的预编译语句可能绑定在另一个 session 上(例如 PREPARE 在外部 session 准备，
    // 而 StatementList 在 nestedSession 上执行 EXECUTE)，那样 yieldable 的
    // start/stopCurrentCommand 会记到内层 Select 的 session 上，nestedSession 上的
    // YieldableCommand 永远结束不了。这里沿用 YieldableLocalQuery 的包装方式，
    // 在当前 ExecuteProcedure 自己的 session 上驱动 queryNoCache。
    @Override
    public YieldableBase<Result> createYieldableQueryNoCache(int maxRows, boolean scrollable,
            AsyncResultHandler<Result> asyncHandler) {
        final int rows = maxRows;
        return new YieldableQueryBase(this, maxRows, scrollable, asyncHandler) {
            @Override
            protected void executeInternal() {
                session.setStatus(SessionStatus.STATEMENT_RUNNING);
                Result result = ExecuteProcedure.this.queryNoCache(rows);
                setResult(result, result.getRowCount());
                session.setStatus(SessionStatus.STATEMENT_COMPLETED);
            }
        };
    }
}
