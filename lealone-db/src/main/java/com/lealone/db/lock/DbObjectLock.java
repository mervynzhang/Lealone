/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.db.lock;

import java.util.ArrayList;

import com.lealone.common.logging.Logger;
import com.lealone.common.logging.LoggerFactory;
import com.lealone.db.DbObjectType;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.session.InternalSession;
import com.lealone.db.session.ServerSession;

//数据库对象模型已经支持多版本，所以对象锁只需要像行锁一样实现即可
public class DbObjectLock extends Lock {

    public static final RuntimeException LOCKED_EXCEPTION = new RuntimeException();
    private static final Logger logger = LoggerFactory.getLogger(DbObjectLock.class);

    private final DbObjectType type;
    private ArrayList<AsyncResultHandler<Boolean>> handlers;

    public DbObjectLock(DbObjectType type) {
        this.type = type;
    }

    @Override
    public String getLockType() {
        return type.name();
    }

    public boolean tryExclusiveLock(ServerSession session) {
        return tryLock(session.getTransaction(), this, null);
    }

    @Override
    public void unlock(InternalSession oldSession, boolean succeeded, InternalSession newSession) {
        ArrayList<AsyncResultHandler<Boolean>> toRun = handlers;
        handlers = null;
        try {
            if (toRun != null) {
                // 单个handler失败不能中断剩余handler，也不能让底层锁不被释放
                for (int i = 0; i < toRun.size(); i++) {
                    AsyncResultHandler<Boolean> h = toRun.get(i);
                    try {
                        h.handleResult(succeeded);
                    } catch (Throwable t) {
                        logger.warn("DbObjectLock handler failed", t);
                    }
                }
            }
        } finally {
            handlers = null;
            unlock(oldSession, newSession);
        }
    }

    /**
     * Fast release used by retry/rollback-cleanup paths. Handlers registered
     * for a previous/aborted statement must not stay on this lock object and
     * execute later under another transaction's unlock result.
     */
    @Override
    public void unlockFast() {
        handlers = null;
        super.unlockFast();
    }

    public void abortHandlers() {
        handlers = null;
    }

    public void addHandler(AsyncResultHandler<Boolean> handler) {
        if (handlers == null)
            handlers = new ArrayList<>(1);
        handlers.add(handler);
    }
}
