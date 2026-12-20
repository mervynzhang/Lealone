/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.server.handler;

import java.util.List;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.command.CommandParameter;
import com.lealone.db.result.Result;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.server.protocol.Packet;
import com.lealone.server.protocol.PacketType;
import com.lealone.server.protocol.QueryPacket;
import com.lealone.server.protocol.ps.PreparedStatementQuery;
import com.lealone.server.protocol.ps.PreparedStatementUpdate;
import com.lealone.server.protocol.statement.StatementQuery;
import com.lealone.server.protocol.statement.StatementQueryAck;
import com.lealone.server.protocol.statement.StatementUpdate;
import com.lealone.server.protocol.statement.StatementUpdateAck;
import com.lealone.server.scheduler.PacketHandleTask;
import com.lealone.sql.PreparedSQLStatement;

@SuppressWarnings("rawtypes")
public class PacketHandlers {

    private static PacketHandler[] handlers = new PacketHandler[PacketType.VOID.value];

    public static void register(PacketType type, PacketHandler<? extends Packet> handler) {
        handlers[type.value] = handler;
    }

    public static PacketHandler getHandler(PacketType type) {
        return handlers[type.value];
    }

    public static PacketHandler getHandler(int type) {
        return handlers[type];
    }

    static {
        SessionPacketHandlers.register();
        PreparedStatementPacketHandlers.register();
        StatementPacketHandlers.register();
        BatchStatementPacketHandlers.register();
        ResultPacketHandlers.register();
        LobPacketHandlers.register();
    }

    private static abstract class UpdateBase<P extends Packet> implements PacketHandler<P> {

        protected void createYieldableUpdate(PacketHandleTask task, PreparedSQLStatement stmt) {
            Table.lockLayoutPrepare();
            try {
                PreparedSQLStatement.Yieldable<?> yieldable = stmt.createYieldableUpdate(ar -> {
                    if (ar.isSucceeded()) {
                        int updateCount = ar.getResult();
                        task.sendResponse(createAckPacket(task, updateCount));
                    } else {
                        task.sendError(ar.getCause());
                    }
                });
                task.submitYieldableCommand(yieldable);
            } finally {
                Table.unlockLayoutPrepare();
            }
        }

        protected Packet createAckPacket(PacketHandleTask task, int updateCount) {
            return new StatementUpdateAck(updateCount);
        }
    }

    static abstract class UpdatePacketHandler<P extends StatementUpdate> extends UpdateBase<P> {

        protected Packet handlePacket(PacketHandleTask task, StatementUpdate packet) {
            Table.lockLayoutPrepare();
            try {
                PreparedSQLStatement stmt = prepareStatement(task, packet.sql, -1);
                createYieldableUpdate(task, stmt);
                return null;
            } finally {
                Table.unlockLayoutPrepare();
            }
        }
    }

    static abstract class PreparedUpdatePacketHandler<P extends PreparedStatementUpdate>
            extends UpdateBase<P> {

        protected Packet handlePacket(PacketHandleTask task, PreparedStatementUpdate packet) {
            Table.lockLayoutPrepare();
            try {
                PreparedSQLStatement stmt = getPreparedSQLStatementFromCache(task,
                        packet.commandId, packet.parameters);
                if (stmt == null) {
                    task.sendError(DbException.get(ErrorCode.OBJECT_CLOSED));
                    return null;
                }
                createYieldableUpdate(task, stmt);
                return null;
            } finally {
                Table.unlockLayoutPrepare();
            }
        }
    }

    private static abstract class QueryBase<P extends QueryPacket> implements PacketHandler<P> {

        protected void createYieldableQuery(PacketHandleTask task, PreparedSQLStatement stmt,
                QueryPacket packet) {
            Table.lockLayoutPrepare();
            try {
                PreparedSQLStatement.Yieldable<?> yieldable;
                if (stmt.isQuery()) {
                    yieldable = stmt.createYieldableQuery(packet.maxRows, packet.scrollable, ar -> {
                        if (ar.isSucceeded()) {
                            Result result = ar.getResult();
                            sendResult(task, packet, result, result.getRowCount(),
                                    result.getVisibleColumnCount());
                        } else {
                            task.sendError(ar.getCause());
                        }
                    });
                } else {
                    // 从lealone 8.0.0开始可以用executeQuery执行JdbcStatement.execute
                    // 如果返回的RowCount为-2，就代表是一条非查询语句
                    yieldable = stmt.createYieldableUpdate(ar -> {
                        if (ar.isSucceeded()) {
                            int updateCount = ar.getResult();
                            sendResult(task, packet, null, -2, updateCount);
                        } else {
                            task.sendError(ar.getCause());
                        }
                    });
                }
                task.submitYieldableCommand(yieldable);
            } finally {
                Table.unlockLayoutPrepare();
            }
        }

        protected void sendResult(PacketHandleTask task, QueryPacket packet, Result result, int rowCount,
                int columnCount) {
            if (rowCount > 0)
                task.session.addCache(packet.resultId, result);
            try {
                int fetch = packet.fetchSize;
                if (rowCount >= 0)
                    fetch = Math.min(rowCount, packet.fetchSize);
                task.sendResponse(createAckPacket(task, result, rowCount, columnCount, fetch));
            } catch (Exception e) {
                task.sendError(e);
            }
        }

        protected Packet createAckPacket(PacketHandleTask task, Result result, int rowCount, int fetch) {
            return new StatementQueryAck(result, rowCount, result.getVisibleColumnCount(), fetch);
        }

        protected Packet createAckPacket(PacketHandleTask task, Result result, int rowCount,
                int columnCount, int fetch) {
            return new StatementQueryAck(result, rowCount, columnCount, fetch);
        }
    }

    static abstract class QueryPacketHandler<P extends StatementQuery> extends QueryBase<P> {

        protected Packet handlePacket(PacketHandleTask task, StatementQuery packet) {
            Table.lockLayoutPrepare();
            try {
                PreparedSQLStatement stmt = prepareStatement(task, packet.sql, packet.fetchSize);
                createYieldableQuery(task, stmt, packet);
                return null;
            } finally {
                Table.unlockLayoutPrepare();
            }
        }
    }

    static abstract class PreparedQueryPacketHandler<P extends PreparedStatementQuery>
            extends QueryBase<P> {

        protected Packet handlePacket(PacketHandleTask task, PreparedStatementQuery packet) {
            Table.lockLayoutPrepare();
            try {
                PreparedSQLStatement stmt = getPreparedSQLStatementFromCache(task,
                        packet.commandId, packet.parameters);
                if (stmt == null) {
                    task.sendError(DbException.get(ErrorCode.OBJECT_CLOSED));
                    return null;
                }
                createYieldableQuery(task, stmt, packet);
                return null;
            } finally {
                Table.unlockLayoutPrepare();
            }
        }
    }

    private static PreparedSQLStatement prepareStatement(PacketHandleTask task, String sql,
            int fetchSize) {
        PreparedSQLStatement stmt = task.session.prepareStatement(sql, fetchSize);
        // 客户端的非Prepared语句不需要缓存，非Prepared语句执行一次就结束
        // 所以可以用packetId当唯一标识，一般用来执行客户端发起的取消操作
        stmt.setId(task.packetId);
        return stmt;
    }

    private static PreparedSQLStatement getPreparedSQLStatementFromCache(PacketHandleTask task,
            int commandId, Value[] parameters) {
        PreparedSQLStatement stmt = getPreparedSQLStatementFromCache(task.session, commandId);
        if (stmt == null) {
            return null;
        }
        List<? extends CommandParameter> params = stmt.getParameters();
        if (params == null) {
            if (parameters == null || parameters.length == 0) {
                return stmt;
            }
            throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                    "Prepared statement has no parameters");
        }
        if (parameters == null) {
            if (params.isEmpty()) {
                return stmt;
            }
            throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                    "Parameter count mismatch for prepared statement: expected " + params.size()
                            + " but got 0");
        }
        if (parameters.length != params.size()) {
            throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                    "Parameter count mismatch for prepared statement: expected " + params.size()
                            + " but got " + parameters.length);
        }
        for (int i = 0, size = parameters.length; i < size; i++) {
            CommandParameter p = params.get(i);
            p.setValue(parameters[i]);
        }
        return stmt;
    }

    static PreparedSQLStatement getPreparedSQLStatementFromCache(ServerSession session,
            int commandId) {
        PreparedSQLStatement stmt;
        try {
            stmt = (PreparedSQLStatement) session.getCache(commandId);
        } catch (DbException e) {
            if (e.getErrorCode() == ErrorCode.OBJECT_CLOSED) {
                return null;
            }
            throw e;
        } catch (NullPointerException e) {
            // 嵌入式/测试session可能还没有初始化cache，等价于语句不存在
            return null;
        }
        if (stmt == null) {
            return null;
        }
        PreparedSQLStatement newStmt = stmt.recompileIfRequired();
        if (newStmt == null) {
            return null;
        }
        if (newStmt != stmt) {
            // DDL修改了元数据(表结构等)，缓存中的语句需要换成重新编译后的
            newStmt.setId(commandId);
            session.addCache(commandId, newStmt);
        }
        return newStmt;
    }
}
