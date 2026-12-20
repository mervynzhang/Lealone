/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.server.handler;

import java.util.concurrent.atomic.AtomicBoolean;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.scheduler.InternalScheduler;
import com.lealone.db.command.Command;
import com.lealone.db.session.ServerSession;
import com.lealone.server.protocol.Packet;
import com.lealone.server.protocol.PacketType;
import com.lealone.server.protocol.session.SessionCancelStatement;
import com.lealone.server.protocol.session.SessionClose;
import com.lealone.server.protocol.session.SessionSetAutoCommit;
import com.lealone.server.protocol.session.SessionTransactionStatement;
import com.lealone.server.protocol.statement.StatementUpdateAck;
import com.lealone.server.scheduler.PacketHandleTask;
import com.lealone.sql.PreparedSQLStatement;
import com.lealone.sql.SQLStatement;

class SessionPacketHandlers extends PacketHandlers {

    static void register() {
        register(PacketType.SESSION_CANCEL_STATEMENT, new CancelStatement());
        register(PacketType.SESSION_SET_AUTO_COMMIT, new SetAutoCommit());
        register(PacketType.SESSION_CLOSE, new Close());
        register(PacketType.SESSION_TRANSACTION_STATEMENT, new TStatement());
    }

    private static class CancelStatement implements PacketHandler<SessionCancelStatement> {
        @Override
        public Packet handle(ServerSession session, SessionCancelStatement packet) {
            Command running = session.getCurrentCommand();
            if (running instanceof PreparedSQLStatement
                    && ((PreparedSQLStatement) running).getId() == packet.statementId) {
                // Running statement: keep caches/objects intact and cancel only
                // the matching running command.
                session.cancelStatement(packet.statementId);
                return null;
            }
            PreparedSQLStatement command = (PreparedSQLStatement) session.removeCache(packet.statementId,
                    true);
            if (command != null) {
                // Idle cached statement: closing it must not arm the
                // session-level cancel flag for a future statement.
                command.close();
            }
            return null;
        }
    }

    private static class SetAutoCommit implements PacketHandler<SessionSetAutoCommit> {
        @Override
        public Packet handle(ServerSession session, SessionSetAutoCommit packet) {
            session.setAutoCommit(packet.autoCommit);
            return null;
        }
    }

    private static class Close implements PacketHandler<SessionClose> {
        @Override
        public Packet handle(PacketHandleTask task, SessionClose packet) {
            task.closeSession();
            return null;
        }
    }

    private static class TStatement implements PacketHandler<SessionTransactionStatement> {

        private static void executeSync(ServerSession session, SessionTransactionStatement packet) {
            int type = packet.getStatementType();
            switch (type) {
            case SQLStatement.COMMIT:
                // null-handler路径退化为同步提交，失败会直接抛出而不会丢失
                session.asyncCommit();
                break;
            case SQLStatement.ROLLBACK:
                session.rollback();
                break;
            case SQLStatement.SAVEPOINT:
                session.addSavepoint(packet.getSavepointName());
                break;
            case SQLStatement.ROLLBACK_TO_SAVEPOINT:
                session.rollbackToSavepoint(packet.getSavepointName());
                break;
            default:
                DbException.throwInternalError("type=" + type);
            }
        }

        @Override
        public Packet handle(ServerSession session, SessionTransactionStatement packet) {
            executeSync(session, packet);
            return new StatementUpdateAck(0);
        }

        @Override
        public Packet handle(PacketHandleTask task, SessionTransactionStatement packet) {
            final ServerSession session = task.session;
            int type = packet.getStatementType();
            if (type == SQLStatement.COMMIT) {
                final AtomicBoolean responded = new AtomicBoolean();
                AsyncResultHandler<Integer> handler = ar -> {
                    if (!responded.compareAndSet(false, true))
                        return;
                    if (ar != null && ar.isSucceeded()) {
                        task.sendResponse(new StatementUpdateAck(0));
                    } else {
                        Throwable cause = ar == null ? null : ar.getCause();
                        if (cause == null)
                            cause = DbException.get(ErrorCode.GENERAL_ERROR_1, "Commit failed");
                        task.sendError(cause);
                    }
                    InternalScheduler scheduler = session.getScheduler();
                    if (scheduler != null)
                        scheduler.wakeUp();
                };
                try {
                    // 协议COMMIT不能在提交真正完成(commitFinal/失败清理)前提前ack；
                    // 通过带handler/result的asyncCommit在完成或失败后发送响应。
                    session.asyncCommit(handler, new AsyncResult<Integer>(0));
                } catch (Throwable t) {
                    if (responded.compareAndSet(false, true))
                        task.sendError(t);
                    InternalScheduler scheduler = session.getScheduler();
                    if (scheduler != null)
                        scheduler.wakeUp();
                }
                return null;
            }
            try {
                executeSync(session, packet);
                return new StatementUpdateAck(0);
            } catch (Throwable t) {
                // ROLLBACK的pendingDdlRollbackError、SAVEPOINT错误必须归属当前响应，
                // 不能吞掉或污染下一条语句。
                task.sendError(t);
                return null;
            }
        }
    }
}
