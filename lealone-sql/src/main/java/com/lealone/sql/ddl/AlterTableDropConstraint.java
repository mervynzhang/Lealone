/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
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
 * ALTER TABLE DROP CONSTRAINT
 * 
 * @author H2 Group
 * @author zhh
 */
public class AlterTableDropConstraint extends SchemaStatement {

    private String constraintName;
    private Table table;
    private final boolean ifExists;

    public AlterTableDropConstraint(ServerSession session, Schema schema, boolean ifExists) {
        super(session, schema);
        this.ifExists = ifExists;
    }

    @Override
    public int getType() {
        return SQLStatement.ALTER_TABLE_DROP_CONSTRAINT;
    }

    public void setConstraintName(String string) {
        constraintName = string;
    }

    public void setTable(Table table) {
        this.table = table;
    }

    private Constraint findTableConstraint(Table t) {
        if (t == null) {
            return null;
        }
        ArrayList<Constraint> constraints = t.getConstraints();
        if (constraints != null) {
            for (Constraint c : constraints) {
                if (c.getTable() == t && c.getName() != null
                        && session.getDatabase().equalsIdentifiers(c.getName(), constraintName)) {
                    return c;
                }
            }
        }
        return null;
    }

    @Override
    public int update() {
        boolean[] schemaLockNew = new boolean[1];
        DbObjectLock lock = trySchemaLock(schema, DbObjectType.CONSTRAINT, session,
                schemaLockNew);
        if (lock == null) {
            return -1;
        }
        Database db = session.getDatabase();
        // Resolve the target first so every table touched by the constraint
        // (table, constraint table and referenced table) can be locked in
        // ascending id order without holding a partial table lock.
        Constraint constraint = findTableConstraint(table);
        Column notNullColumn = constraint == null && table != null
                ? AlterTableAddConstraint.findNotNullColumn(table, constraintName)
                : null;
        if (constraint == null && notNullColumn == null) {
            Constraint c = AlterTableAddConstraint.findCurrentConstraint(session, schema,
                    constraintName);
            if (c != null && (table == null || c.getTable() == table)) {
                constraint = c;
            }
        }
        ArrayList<Table> newlyLockedTables = new ArrayList<>();
        if (!tryLockTablesById(session, newlyLockedTables, table,
                constraint == null ? null : constraint.getTable(),
                constraint == null ? null : constraint.getRefTable())) {
            releaseNewlyLockedTables(session, newlyLockedTables);
            releaseSchemaLock(lock, schemaLockNew[0], session);
            return -1;
        }
        if (table != null) {
            db.checkObjectLiveForDdl(session, table);
            db.trackInPlaceObjectUpdate(session, table, lock);
            // Re-resolve under the table lock in case a concurrent column DDL
            // changed/removed the constraint between lookup and locking.
            Constraint current = findTableConstraint(table);
            if (current != constraint) {
                constraint = current;
                notNullColumn = constraint == null
                        ? AlterTableAddConstraint.findNotNullColumn(table, constraintName)
                        : null;
                if (constraint == null && notNullColumn == null) {
                    Constraint c = AlterTableAddConstraint.findCurrentConstraint(session, schema,
                            constraintName);
                    if (c != null && c.getTable() == table) {
                        constraint = c;
                    }
                }
                if (constraint != null && !tryLockTablesById(session, newlyLockedTables,
                        constraint.getTable(), constraint.getRefTable())) {
                    releaseNewlyLockedTables(session, newlyLockedTables);
                    releaseSchemaLock(lock, schemaLockNew[0], session);
                    return -1;
                }
            }
        }
        if (constraint != null) {
            session.getUser().checkRight(constraint.getTable(), Right.ALL);
            session.getUser().checkRight(constraint.getRefTable(), Right.ALL);
            constraint.getTable().dropConstraintTransactionally(session, constraint, lock);
        } else if (notNullColumn != null) {
            session.getUser().checkRight(table, Right.ALL);
            AlterTableAlterColumn.checkNullable(table, notNullColumn);
            String oldConstraintName = notNullColumn.getNotNullConstraintName();
            long identity = notNullColumn.getIdentity();
            // Register the restore action BEFORE mutating the column so a
            // failed updateMeta still rolls back on statement/transaction
            // rollback (previously the mutation happened before registration
            // and even ROLLBACK could not restore the column).
            table.addDdlAction(session, lock, () -> {
                Column current = table.findColumnByIdentity(identity);
                if (current != null) {
                    current.setNullable(false);
                    current.setNotNullConstraintName(oldConstraintName);
                }
                table.setModified();
            }, null);
            notNullColumn.setNullable(true);
            table.getDatabase().updateMeta(session, table);
            table.setModified();
        } else if (!ifExists) {
            throw DbException.get(ErrorCode.CONSTRAINT_NOT_FOUND_1, constraintName);
        }
        return 0;
    }
}
