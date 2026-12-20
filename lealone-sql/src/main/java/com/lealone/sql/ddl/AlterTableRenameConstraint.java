/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.sql.ddl;

import java.util.ArrayList;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.Database;
import com.lealone.db.DbObjectType;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.auth.Right;
import com.lealone.db.constraint.Constraint;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.sql.SQLStatement;

/**
 * This class represents the statement
 * ALTER TABLE ... RENAME CONSTRAINT
 */
public class AlterTableRenameConstraint extends SchemaStatement {

    private final Table table;
    private final String oldName;
    private final String newName;

    public AlterTableRenameConstraint(ServerSession session, Schema schema, Table table,
            String oldName, String newName) {
        super(session, schema);
        this.table = table;
        this.oldName = oldName;
        this.newName = newName;
    }

    @Override
    public int getType() {
        return SQLStatement.ALTER_TABLE_RENAME_CONSTRAINT;
    }

    @Override
    public int update() {
        session.getUser().checkRight(table, Right.ALL);
        boolean[] schemaLockNew = new boolean[1];
        DbObjectLock lock = trySchemaLock(schema, DbObjectType.CONSTRAINT, session,
                schemaLockNew);
        if (lock == null)
            return -1;
        Database db = session.getDatabase();
        // Resolve first so both the owner table and a referenced table can be
        // locked in ascending id order.
        Constraint constraint = null;
        ArrayList<Constraint> constraints = table.getConstraints();
        if (constraints != null) {
            for (Constraint c : constraints) {
                if (c.getTable() == table && c.getName() != null
                        && session.getDatabase().equalsIdentifiers(c.getName(), oldName)) {
                    constraint = c;
                    break;
                }
            }
        }
        Column column = null;
        if (constraint == null) {
            column = AlterTableAddConstraint.findNotNullColumn(table, oldName);
        }
        if (constraint == null && column == null) {
            Constraint c = AlterTableAddConstraint.findCurrentConstraint(session, schema,
                    oldName);
            if (c != null && c.getTable() == table) {
                constraint = c;
            }
        }
        ArrayList<Table> newlyLockedTables = new ArrayList<>();
        if (!tryLockTablesById(session, newlyLockedTables, table,
                constraint == null ? null : constraint.getRefTable())) {
            releaseNewlyLockedTables(session, newlyLockedTables);
            releaseSchemaLock(lock, schemaLockNew[0], session);
            return -1;
        }
        db.checkObjectLiveForDdl(session, table);
        db.trackInPlaceObjectUpdate(session, table, lock);
        // Re-resolve under the table lock in case the constraint changed while
        // the table lock was being acquired.
        Constraint currentConstraint = null;
        constraints = table.getConstraints();
        if (constraints != null) {
            for (Constraint c : constraints) {
                if (c.getTable() == table && c.getName() != null
                        && db.equalsIdentifiers(c.getName(), oldName)) {
                    currentConstraint = c;
                    break;
                }
            }
        }
        if (currentConstraint != constraint) {
            constraint = currentConstraint;
            column = constraint == null ? AlterTableAddConstraint.findNotNullColumn(table, oldName)
                    : null;
            if (constraint == null && column == null) {
                Constraint c = AlterTableAddConstraint.findCurrentConstraint(session, schema,
                        oldName);
                if (c != null && c.getTable() == table) {
                    constraint = c;
                }
            }
            if (constraint != null && !tryLockTablesById(session, newlyLockedTables,
                    constraint.getRefTable())) {
                releaseNewlyLockedTables(session, newlyLockedTables);
                releaseSchemaLock(lock, schemaLockNew[0], session);
                return -1;
            }
        }
        if (constraint != null) {
            if (AlterTableAddConstraint.constraintNameExists(session, schema, newName, null)) {
                throw DbException.get(ErrorCode.CONSTRAINT_ALREADY_EXISTS_1, newName);
            }
            schema.rename(session, constraint, newName, lock);
            db.trackInPlaceObjectUpdate(session, constraint, lock);
            return 0;
        }
        if (column == null) {
            throw DbException.get(ErrorCode.CONSTRAINT_NOT_FOUND_1, oldName);
        }
        if (AlterTableAddConstraint.constraintNameExists(session, schema, newName, null)) {
            throw DbException.get(ErrorCode.CONSTRAINT_ALREADY_EXISTS_1, newName);
        }
        String oldConstraintName = column.getNotNullConstraintName();
        long identity = column.getIdentity();
        table.addDdlAction(session, lock, () -> {
            Column current = table.findColumnByIdentity(identity);
            if (current != null) {
                current.setNotNullConstraintName(oldConstraintName);
            }
            table.setModified();
        }, null);
        column.setNotNullConstraintName(newName);
        table.getDatabase().updateMeta(session, table);
        table.setModified();
        return 0;
    }
}
