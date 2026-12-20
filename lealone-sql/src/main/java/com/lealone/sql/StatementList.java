/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.sql;

import java.util.ArrayList;

import com.lealone.common.util.StringUtils;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.async.Future;
import com.lealone.db.result.Result;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.SessionStatus;
import com.lealone.sql.executor.YieldableBase;
import com.lealone.sql.expression.Parameter;

/**
 * Represents a list of SQL statements.
 * 
 * @author H2 Group
 * @author zhh
 */
public class StatementList extends StatementBase {

    private final StatementBase firstStatement;
    private final String remaining;

    public StatementList(ServerSession session, StatementBase firstStatement, String remaining) {
        super(session);
        this.firstStatement = firstStatement;
        this.remaining = remaining;
    }

    public StatementBase getFirstStatement() {
        return firstStatement;
    }

    public String getRemaining() {
        return remaining;
    }

    @Override
    public int getType() {
        return firstStatement.getType();
    }

    @Override
    public Future<Result> getMetaData() {
        return firstStatement.getMetaData();
    }

    @Override
    public ArrayList<Parameter> getParameters() {
        return firstStatement.getParameters();
    }

    @Override
    public PreparedSQLStatement prepare() {
        firstStatement.prepare();
        return this;
    }

    @Override
    public boolean isQuery() {
        return firstStatement.isQuery();
    }

    @Override
    public Result query(int maxRows) {
        session.checkDdlAllowed(firstStatement);
        Result result = firstStatement.queryNoCache(maxRows);
        executeRemaining();
        return result;
    }

    @Override
    public int update() {
        session.checkDdlAllowed(firstStatement);
        int updateCount = firstStatement.update();
        executeRemaining();
        return updateCount;
    }

    private void executeRemaining() {
        StatementBase remainingStatement = (StatementBase) session.prepareStatement(remaining, -1);
        session.checkDdlAllowed(remainingStatement);
        if (remainingStatement.isQuery()) {
            remainingStatement.queryNoCache(0);
        } else {
            remainingStatement.update();
        }
    }

    @Override
    public YieldableBase<Result> createYieldableQuery(int maxRows, boolean scrollable,
            AsyncResultHandler<Result> asyncHandler) {
        return new YieldableStatementList<>(this, maxRows, scrollable, asyncHandler, true);
    }

    @Override
    public YieldableBase<Integer> createYieldableUpdate(AsyncResultHandler<Integer> asyncHandler) {
        return new YieldableStatementList<>(this, -1, false, asyncHandler, false);
    }

    private static class YieldableStatementList<T> extends YieldableBase<T> {

        private ServerSession nestedSession;
        private String[] statements;
        private Yieldable<?> yieldable;
        private Result result;
        private int updateCount;
        private int index;
        private boolean executeQuery;

        private YieldableStatementList(StatementList statementList, int maxRows, boolean scrollable,
                AsyncResultHandler<T> asyncHandler, boolean executeQuery) {
            super(statementList, asyncHandler);
            nestedSession = session.createNestedSession();
            if (session.isAutoCommit())
                nestedSession.setAutoCommit(false);
            StatementBase firstStatement = statementList.firstStatement;
            firstStatement.setSession(nestedSession); // 要切换session
            statements = StringUtils.arraySplit(statementList.getRemaining(), ';');
            if (firstStatement.isQuery())
                createYieldableQuery(firstStatement, maxRows, scrollable);
            else
                createYieldableUpdate(firstStatement);
            this.executeQuery = executeQuery;
        }

        private void createYieldableUpdate(PreparedSQLStatement stmt) {
            yieldable = stmt.createYieldableUpdate(ar -> {
                if (ar.isSucceeded()) {
                    updateCount += ar.getResult();
                    if (index >= statements.length) {
                        onComplete(null);
                    } else {
                        nestedSession.getSessionInfo().submitTask(() -> {
                            try {
                                PreparedSQLStatement s = nestedSession
                                        .prepareStatement(statements[index++]);
                                if (s.isQuery())
                                    createYieldableQuery(s, -1, false);
                                else
                                    createYieldableUpdate(s);
                            } catch (Throwable t) {
                                onComplete(t);
                            }
                        });
                    }
                } else {
                    onComplete(ar.getCause());
                }
            });
            YieldableCommand c = new YieldableCommand(-1, yieldable, -1);
            nestedSession.setYieldableCommand(c);
        }

        private void createYieldableQuery(PreparedSQLStatement stmt, int maxRows, boolean scrollable) {
            AsyncResultHandler<Result> handler = ar -> {
                if (ar.isSucceeded()) {
                    if (result == null)
                        result = ar.getResult();
                    if (index >= statements.length) {
                        onComplete(null);
                    } else {
                        nestedSession.getSessionInfo().submitTask(() -> {
                            try {
                                PreparedSQLStatement s = nestedSession
                                        .prepareStatement(statements[index++]);
                                if (s.isQuery())
                                    createYieldableQuery(s, maxRows, scrollable);
                                else
                                    createYieldableUpdate(s);
                            } catch (Throwable t) {
                                onComplete(t);
                            }
                        });
                    }
                } else {
                    onComplete(ar.getCause());
                }
            };
            if (stmt instanceof StatementBase)
                yieldable = ((StatementBase) stmt).createYieldableQueryNoCache(maxRows, scrollable,
                        handler);
            else
                yieldable = stmt.createYieldableQuery(maxRows, scrollable, handler);
            YieldableCommand c = new YieldableCommand(-1, yieldable, -1);
            nestedSession.setYieldableCommand(c);
        }

        private void onComplete(Throwable t) {
            yieldable = null;
            statements = null;
            Throwable failure = t;
            if (session.isAutoCommit()) {
                if (failure == null) {
                    try {
                        nestedSession.asyncCommit();
                    } catch (Throwable commitError) {
                        failure = commitError;
                    }
                }
                if (failure != null) {
                    try {
                        nestedSession.rollback();
                    } catch (Throwable rollbackError) {
                        if (failure != rollbackError)
                            failure.addSuppressed(rollbackError);
                    }
                }
            } else if (failure != null) {
                // 手动事务下 StatementList 作为一条命令执行；任一子语句失败时，
                // 必须先回滚 nestedSession 的事务，否则前面已成功子语句的写入/锁
                // 会残留，且外层命令回滚(只回滚外层事务)无法撤销这些写入。
                try {
                    nestedSession.rollback();
                } catch (Throwable rollbackError) {
                    if (failure != rollbackError)
                        failure.addSuppressed(rollbackError);
                }
            }
            if (failure != null)
                setPendingException(failure);
            session.setStatus(SessionStatus.STATEMENT_COMPLETED);
            // onComplete可能由异步回调线程触发，唤醒外层调度器确保外层yieldable
            // 能立刻以pendingException完成错误响应，而不是让客户端看到成功。
            if (session.getScheduler() != null)
                session.getScheduler().wakeUp();
        }

        @Override
        @SuppressWarnings("unchecked")
        protected void executeInternal() {
            if (yieldable == null) {
                if (executeQuery)
                    setResult((T) result, result.getRowCount());
                else
                    setResult((T) Integer.valueOf(updateCount), updateCount);
            } else {
                session.setStatus(SessionStatus.STATEMENT_RUNNING);
            }
        }
    }
}
