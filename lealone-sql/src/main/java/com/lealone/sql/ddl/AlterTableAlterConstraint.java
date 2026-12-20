/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.sql.ddl;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.Database;
import com.lealone.db.DbObjectType;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.auth.Right;
import com.lealone.db.constraint.Constraint;
import com.lealone.db.constraint.ConstraintCheck;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.sql.SQLStatement;

/**
 * This class represents the statement
 * ALTER TABLE ... ALTER CONSTRAINT name ENFORCED | NOT ENFORCED
 */
public class AlterTableAlterConstraint extends SchemaStatement {

    private final Table table;
    private final String constraintName;
    private final boolean enforced;

    public AlterTableAlterConstraint(ServerSession session, Schema schema, Table table,
            String constraintName, boolean enforced) {
        super(session, schema);
        this.table = table;
        this.constraintName = constraintName;
        this.enforced = enforced;
    }

    @Override
    public int getType() {
        return SQLStatement.ALTER_TABLE_ALTER_CONSTRAINT;
    }

    @Override
    public int update() {
        session.getUser().checkRight(table, Right.ALL);
        boolean[] schemaLockNew = new boolean[1];
        DbObjectLock lock = trySchemaLock(schema, DbObjectType.CONSTRAINT, session,
                schemaLockNew);
        if (lock == null)
            return -1;
        boolean[] tableLockNew = new boolean[1];
        if (table == null || !table.tryExclusiveLock(session, tableLockNew)) {
            releaseSchemaLock(lock, schemaLockNew[0], session);
            return -1;
        }
        Constraint constraint = AlterTableAddConstraint.findCurrentConstraint(session, schema,
                constraintName);
        if (constraint == null || constraint.getTable() != table) {
            throw DbException.get(ErrorCode.CONSTRAINT_NOT_FOUND_1, constraintName);
        }
        if (!(constraint instanceof ConstraintCheck)) {
            throw DbException.getUnsupportedException(
                    "ALTER CONSTRAINT ENFORCED for " + constraint.getConstraintType());
        }
        ConstraintCheck check = (ConstraintCheck) constraint;
        Database db = session.getDatabase();
        db.checkObjectLiveForDdl(session, check);
        db.trackInPlaceObjectUpdate(session, check, lock);
        if (check.isEnforced() == enforced) {
            return 0;
        }
        if (enforced) {
            check.checkExistingData(session);
        }
        boolean oldEnforced = check.isEnforced();
        table.addDdlAction(session, lock, () -> {
            check.setEnforced(oldEnforced);
            table.setModified();
        }, null);
        check.setEnforced(enforced);
        table.getDatabase().updateMeta(session, check);
        table.setModified();
        return 0;
    }
}
