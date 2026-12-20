/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.server.handler;

import java.sql.Statement;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.command.CommandParameter;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.server.protocol.Packet;
import com.lealone.server.protocol.PacketType;
import com.lealone.server.protocol.batch.BatchStatementPreparedUpdate;
import com.lealone.server.protocol.batch.BatchStatementUpdate;
import com.lealone.server.protocol.batch.BatchStatementUpdateAck;
import com.lealone.server.scheduler.LinkableTask;
import com.lealone.server.scheduler.PacketHandleTask;
import com.lealone.sql.PreparedSQLStatement;
import com.lealone.sql.dml.MerSert;

//先把批量语句转成AsyncTask再按先后顺序一个个处理
class BatchStatementPacketHandlers extends PacketHandlers {

    static void register() {
        register(PacketType.BATCH_STATEMENT_UPDATE, new Update());
        register(PacketType.BATCH_STATEMENT_PREPARED_UPDATE, new PreparedUpdate());
    }

    /**
     * 一次批量更新的共享状态。count 确保所有子任务(包括初始化失败和异步执行失败)
     * 都恰好完成一次，最后一个完成时才提交并发送一次响应。
     */
    private static final class BatchContext {
        final PacketHandleTask task;
        final int[] results;
        final boolean autoCommit;
        final AtomicInteger count;
        final AtomicBoolean responded = new AtomicBoolean();

        BatchContext(PacketHandleTask task, int size, boolean autoCommit) {
            this.task = task;
            this.results = new int[size];
            this.autoCommit = autoCommit;
            this.count = new AtomicInteger(size);
        }

        void complete(int index, int result) {
            results[index] = result;
            // results[index] 的写入先于 count 递减，最后一个完成者通过
            // AtomicInteger 的 happens-before 看到全部结果。
            if (count.decrementAndGet() == 0) {
                finish();
            }
        }

        void finish() {
            if (autoCommit) {
                try {
                    task.session.asyncCommit(ar -> {
                        Throwable failure = null;
                        if (ar == null) {
                            failure = DbException.get(ErrorCode.GENERAL_ERROR_1,
                                    "Batch autoCommit failed");
                        } else if (!ar.isSucceeded()) {
                            failure = ar.getCause();
                            if (failure == null)
                                failure = DbException.get(ErrorCode.GENERAL_ERROR_1,
                                        "Batch autoCommit failed");
                        }
                        if (failure != null) {
                            // ServerSession.asyncCommit在提交前校验失败(例如rollback-only)
                            // 时会保留仍然打开的事务等待显式回滚；必须在恢复autoCommit
                            // 之前把事务/会话状态显式回滚清理掉，否则失败批次的部分写入
                            // 会残留在打开的事务里。
                            rollbackOpenTransactionOnFailure(task.session, failure);
                        }
                        try {
                            task.session.setAutoCommit(true);
                        } catch (Throwable t) {
                            if (failure == null)
                                failure = t;
                            else if (failure != t)
                                failure.addSuppressed(t);
                        }
                        if (failure == null)
                            sendAck();
                        else
                            sendError(failure);
                    }, new AsyncResult<Integer>(0));
                } catch (Throwable t) {
                    rollbackOpenTransactionOnFailure(task.session, t);
                    try {
                        task.session.setAutoCommit(true);
                    } catch (Throwable restoreError) {
                        if (t != restoreError)
                            t.addSuppressed(restoreError);
                    }
                    sendError(t);
                }
            } else {
                sendAck();
            }
        }

        void sendAck() {
            if (responded.compareAndSet(false, true)) {
                task.sendResponse(new BatchStatementUpdateAck(results.length, results));
            }
        }

        void sendError(Throwable t) {
            if (responded.compareAndSet(false, true)) {
                task.sendError(t);
            }
        }

        private static void rollbackOpenTransactionOnFailure(ServerSession session,
                Throwable failure) {
            if (session.peekTransaction() == null)
                return;
            // commitOrRollbackDisabled可能正是本次校验失败的原因；清理阶段临时
            // 放开限制再回滚，结束后恢复原值，保证失败批次的打开事务不会残留。
            boolean oldDisabled = session.setCommitOrRollbackDisabled(false);
            try {
                session.rollback();
            } catch (Throwable t) {
                if (failure != t)
                    failure.addSuppressed(t);
            } finally {
                session.setCommitOrRollbackDisabled(oldDisabled);
            }
        }
    }

    private static void failSubtask(BatchContext ctx, int index, AtomicBoolean completed) {
        if (completed.compareAndSet(false, true)) {
            ctx.complete(index, Statement.EXECUTE_FAILED);
        }
    }

    private static class Update implements PacketHandler<BatchStatementUpdate> {
        @Override
        public Packet handle(PacketHandleTask task, BatchStatementUpdate packet) {
            int size = packet.size;
            if (size < 0) {
                task.sendError(DbException.get(ErrorCode.GENERAL_ERROR_1,
                        "Invalid batch size: " + size));
                return null;
            }
            int statementsSize = packet.batchStatements == null ? 0
                    : packet.batchStatements.size();
            if (statementsSize != size) {
                task.sendError(DbException.get(ErrorCode.GENERAL_ERROR_1,
                        "Invalid batch statements for batch size: " + size));
                return null;
            }
            if (size == 0) {
                task.sendResponse(new BatchStatementUpdateAck(0, new int[0]));
                return null;
            }
            final String[] statements = new String[size];
            try {
                for (int i = 0; i < size; i++) {
                    statements[i] = packet.batchStatements.get(i);
                }
            } catch (Throwable t) {
                task.sendError(t);
                return null;
            }
            ServerSession session = task.session;
            boolean autoCommit = session.isAutoCommit();
            if (autoCommit)
                session.setAutoCommit(false);
            BatchContext ctx = new BatchContext(task, size, autoCommit);
            try {
                task.si().updateLastActiveTime();
            } catch (Throwable ignore) {
            }
            for (int i = 0; i < size; i++) {
                final int index = i;
                final String sql = statements[i];
                final AtomicBoolean completed = new AtomicBoolean();
                LinkableTask subTask = new LinkableTask() {
                    @Override
                    public void run() {
                        try {
                            Table.lockLayoutPrepare();
                            try {
                                if (sql == null) {
                                    throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                                            "Batch statement is null");
                                }
                                PreparedSQLStatement command = session.prepareStatement(sql, -1);
                                submitYieldableCommand(task, command, ctx, index, completed);
                            } finally {
                                Table.unlockLayoutPrepare();
                            }
                        } catch (Throwable t) {
                            failSubtask(ctx, index, completed);
                        }
                    }
                };
                try {
                    task.si().submitTask(subTask, false);
                } catch (Throwable t) {
                    failSubtask(ctx, index, completed);
                }
            }
            return null;
        }
    }

    private static class PreparedUpdate implements PacketHandler<BatchStatementPreparedUpdate> {
        @Override
        public Packet handle(PacketHandleTask task, BatchStatementPreparedUpdate packet) {
            int size = packet.size;
            if (size < 0) {
                task.sendError(DbException.get(ErrorCode.GENERAL_ERROR_1,
                        "Invalid batch size: " + size));
                return null;
            }
            int valuesSize = packet.batchParameterValues == null ? 0
                    : packet.batchParameterValues.size();
            if (valuesSize != size) {
                task.sendError(DbException.get(ErrorCode.GENERAL_ERROR_1,
                        "Invalid batch parameter values for batch size: " + size));
                return null;
            }
            if (size == 0) {
                task.sendResponse(new BatchStatementUpdateAck(0, new int[0]));
                return null;
            }
            PreparedSQLStatement command;
            try {
                Table.lockLayoutPrepare();
                try {
                    command = getPreparedSQLStatement(task.session, packet.commandId);
                } finally {
                    Table.unlockLayoutPrepare();
                }
            } catch (Throwable t) {
                task.sendError(t);
                return null;
            }
            if (command == null) {
                // 语句已被淘汰/关闭：立即返回错误，不能让子任务继续并永久挂住客户端
                task.sendError(DbException.get(ErrorCode.OBJECT_CLOSED));
                return null;
            }
            if (command instanceof MerSert && ((MerSert) command).getQuery() == null)
                return handleMerSert(task, packet, (MerSert) command);
            else
                return handleOhter(task, packet, command);
        }

        private PreparedSQLStatement getPreparedSQLStatement(ServerSession session,
                int commandId) {
            PreparedSQLStatement command;
            try {
                command = (PreparedSQLStatement) session.getCache(commandId);
            } catch (DbException e) {
                if (e.getErrorCode() == ErrorCode.OBJECT_CLOSED) {
                    return null;
                }
                throw e;
            } catch (NullPointerException e) {
                // 嵌入式/测试session可能还没有初始化cache，等价于语句不存在
                return null;
            }
            if (command == null) {
                return null;
            }
            PreparedSQLStatement newCommand = command.recompileIfRequired();
            if (newCommand == null) {
                return null;
            }
            if (newCommand != command) {
                newCommand.setId(commandId);
                session.addCache(commandId, newCommand);
                command = newCommand;
            }
            return command;
        }

        private Packet handleMerSert(PacketHandleTask task, BatchStatementPreparedUpdate packet,
                MerSert command) {
            final int size = packet.size;
            final AtomicBoolean responded = new AtomicBoolean();
            final MerSert[] targetHolder = new MerSert[] { command };
            try {
                command.setBatchParameterValues(packet.batchParameterValues);
            } catch (Throwable t) {
                task.sendError(t);
                return null;
            }
            LinkableTask subTask = new LinkableTask() {
                @Override
                public void run() {
                    try {
                        Table.lockLayoutPrepare();
                        try {
                            PreparedSQLStatement current = getPreparedSQLStatement(task.session,
                                    packet.commandId);
                            MerSert merSert = current instanceof MerSert ? (MerSert) current
                                    : command;
                            targetHolder[0] = merSert;
                            merSert.setBatchParameterValues(packet.batchParameterValues);
                            PreparedSQLStatement.Yieldable<?> yieldable = merSert
                                    .createYieldableUpdate(ar -> {
                                        clearBatchParameterValues(merSert, command);
                                        int result = ar != null && ar.isSucceeded() ? 1
                                                : Statement.EXECUTE_FAILED;
                                        sendMerSertResponse(task, size, result, responded);
                                    });
                            if (yieldable == null) {
                                throw DbException.get(ErrorCode.OBJECT_CLOSED);
                            }
                            task.submitYieldableCommand(yieldable);
                        } finally {
                            Table.unlockLayoutPrepare();
                        }
                    } catch (Throwable t) {
                        clearBatchParameterValues(targetHolder[0], command);
                        // 准备或提交失败也必须返回响应，不能把客户端永久挂住
                        sendMerSertResponse(task, size, Statement.EXECUTE_FAILED, responded);
                    }
                }
            };
            try {
                task.si().submitTask(subTask, true);
            } catch (Throwable t) {
                clearBatchParameterValues(targetHolder[0], command);
                sendMerSertResponse(task, size, Statement.EXECUTE_FAILED, responded);
            }
            return null;
        }

        private Packet handleOhter(PacketHandleTask task, BatchStatementPreparedUpdate packet,
                PreparedSQLStatement command) {
            final int size = packet.size;
            final Value[][] batchValues = new Value[size][];
            try {
                for (int i = 0; i < size; i++) {
                    batchValues[i] = packet.batchParameterValues.get(i);
                }
            } catch (Throwable t) {
                task.sendError(t);
                return null;
            }
            ServerSession session = task.session;
            boolean autoCommit = session.isAutoCommit();
            if (autoCommit)
                session.setAutoCommit(false);
            BatchContext ctx = new BatchContext(task, size, autoCommit);
            try {
                task.si().updateLastActiveTime();
            } catch (Throwable ignore) {
            }
            for (int i = 0; i < size; i++) {
                final int index = i;
                final Value[] values = batchValues[i];
                final AtomicBoolean completed = new AtomicBoolean();
                LinkableTask subTask = new LinkableTask() {
                    @Override
                    public void run() {
                        try {
                            Table.lockLayoutPrepare();
                            try {
                                PreparedSQLStatement current = getPreparedSQLStatement(session,
                                        packet.commandId);
                                if (current == null) {
                                    current = command;
                                }
                                if (current == null) {
                                    throw DbException.get(ErrorCode.OBJECT_CLOSED);
                                }
                                if (values == null) {
                                    throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                                            "Batch parameter values is null");
                                }
                                List<? extends CommandParameter> params = current.getParameters();
                                if (params == null) {
                                    throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                                            "Prepared statement has no parameters");
                                }
                                if (values.length != params.size()) {
                                    throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                                            "Parameter count mismatch for prepared statement: expected "
                                                    + params.size() + " but got "
                                                    + values.length);
                                }
                                // 不能放到外面设置，否则只取到最后一项
                                for (int j = 0; j < values.length; j++) {
                                    CommandParameter p = params.get(j);
                                    p.setValue(values[j]);
                                }
                                submitYieldableCommand(task, current, ctx, index, completed);
                            } finally {
                                Table.unlockLayoutPrepare();
                            }
                        } catch (Throwable t) {
                            failSubtask(ctx, index, completed);
                        }
                    }
                };
                try {
                    task.si().submitTask(subTask, false);
                } catch (Throwable t) {
                    failSubtask(ctx, index, completed);
                }
            }
            return null;
        }
    }

    private static void clearBatchParameterValues(MerSert a, MerSert b) {
        if (a != null) {
            try {
                a.setBatchParameterValues(null);
            } catch (Throwable ignore) {
            }
        }
        if (b != null && b != a) {
            try {
                b.setBatchParameterValues(null);
            } catch (Throwable ignore) {
            }
        }
    }

    private static void sendMerSertResponse(PacketHandleTask task, int size, int result,
            AtomicBoolean responded) {
        if (!responded.compareAndSet(false, true)) {
            return;
        }
        int[] results = new int[size];
        for (int i = 0; i < size; i++) {
            results[i] = result;
        }
        task.sendResponse(new BatchStatementUpdateAck(results.length, results));
    }

    private static void submitYieldableCommand(PacketHandleTask task, PreparedSQLStatement command,
            BatchContext ctx, int index, AtomicBoolean completed) {
        if (command == null) {
            failSubtask(ctx, index, completed);
            return;
        }
        try {
            PreparedSQLStatement.Yieldable<?> yieldable = command.createYieldableUpdate(ar -> {
                if (!completed.compareAndSet(false, true)) {
                    return;
                }
                int result = ar != null && ar.isSucceeded() ? ar.getResult()
                        : Statement.EXECUTE_FAILED;
                ctx.complete(index, result);
            });
            if (yieldable == null) {
                failSubtask(ctx, index, completed);
                return;
            }
            task.submitYieldableCommand(yieldable);
        } catch (Throwable t) {
            failSubtask(ctx, index, completed);
        }
    }
}
