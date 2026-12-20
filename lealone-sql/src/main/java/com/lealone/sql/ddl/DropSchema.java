/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.sql.ddl;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.Database;
import com.lealone.db.DbObjectType;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.sql.SQLStatement;
import com.lealone.transaction.Transaction;

/**
 * This class represents the statement
 * DROP SCHEMA
 * 
 * @author H2 Group
 * @author zhh
 */
public class DropSchema extends DefinitionStatement {

    private String schemaName;
    private boolean ifExists;

    public DropSchema(ServerSession session) {
        super(session);
    }

    @Override
    public int getType() {
        return SQLStatement.DROP_SCHEMA;
    }

    public void setSchemaName(String name) {
        this.schemaName = name;
    }

    public void setIfExists(boolean ifExists) {
        this.ifExists = ifExists;
    }

    @Override
    public int update() {
        session.getUser().checkAdmin();
        Database db = session.getDatabase();
        DbObjectLock lock = db.tryExclusiveSchemaLock(session);
        if (lock == null)
            return -1;

        Schema schema = db.findSchemaForDdl(session, schemaName);
        if (schema == null) {
            if (!ifExists) {
                throw DbException.get(ErrorCode.SCHEMA_NOT_FOUND_1, schemaName);
            }
        } else {
            if (!schema.canDrop()) {
                throw DbException.get(ErrorCode.SCHEMA_CAN_NOT_BE_DROPPED_1, schemaName);
            }
            if (schema.isDroppingByOther(session)) {
                throw DbException.get(ErrorCode.SCHEMA_NOT_FOUND_1, schemaName);
            }
            Transaction dropTx = schema.beginDrop(session);
            // 与CREATE/ALTER按schema对象类型串行化。若已有更早开始的事务持有
            // 某类DDL锁则跳过并在提交时reconcile(不能阻塞等待，否则与旧事务
            // 形成单线程/回滚语义死锁)；并发抢占释放锁时返回LOCK_WAIT让本语句yield。
            boolean[] skippedTypes = new boolean[DbObjectType.TYPES.length];
            int lockResult = schema.tryExclusiveLockForAllForDrop(session, skippedTypes);
            if (lockResult == Schema.LOCK_WAIT) {
                schema.clearDropTransaction(dropTx);
                return -1;
            }
            if (skippedTypes[DbObjectType.TABLE_OR_VIEW.value]) {
                // 表类型锁被其它活动事务持有(ALTER TABLE等)时，表上的
                // INDEX/CONSTRAINT/TRIGGER/SEQUENCE元数据行/内存结构也可能
                // 正被该事务更新，不能在这里直接删除/失效；一并延迟到持有者结束。
                skippedTypes[DbObjectType.INDEX.value] = true;
                skippedTypes[DbObjectType.CONSTRAINT.value] = true;
                skippedTypes[DbObjectType.TRIGGER.value] = true;
                skippedTypes[DbObjectType.SEQUENCE.value] = true;
            }
            schema.setDropSkippedTypes(skippedTypes);
            try {
                db.removeDatabaseObject(session, schema, lock);
            } catch (RuntimeException e) {
                schema.clearDropTransaction(dropTx);
                throw e;
            } finally {
                schema.clearDropSkippedTypes();
            }
        }
        return 0;
    }
}
