/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.sql.ddl;

import com.lealone.db.Database;
import com.lealone.db.DbObject;
import com.lealone.db.auth.Right;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.sql.SQLStatement;
import com.lealone.sql.optimizer.SingleColumnResolver;

/**
 * This class represents the statement
 * ALTER TABLE ALTER COLUMN RENAME
 * 
 * @author H2 Group
 * @author zhh
 */
public class AlterTableRenameColumn extends SchemaStatement {

    private Table table;
    private Column column;
    private String newName;

    public AlterTableRenameColumn(ServerSession session, Schema schema) {
        super(session, schema);
    }

    @Override
    public int getType() {
        return SQLStatement.ALTER_TABLE_ALTER_COLUMN_RENAME;
    }

    public void setTable(Table table) {
        this.table = table;
    }

    public void setColumn(Column column) {
        this.column = column;
    }

    public void setNewColumnName(String newName) {
        this.newName = newName;
    }

    @Override
    public int update() {
        session.getUser().checkRight(table, Right.ALL);
        DbObjectLock lock = tryAlterTable(table);
        if (lock == null)
            return -1;

        Database db = session.getDatabase();
        db.checkObjectLiveForDdl(session, table);
        db.trackInPlaceObjectUpdate(session, table, lock);
        table.checkSupportAlter();
        String oldName = column.getName();
        long identity = column.getIdentity();
        Column snapshot = column.getClone();
        table.addDdlAction(session, lock, () -> {
            Column current = table.findColumnByIdentity(identity);
            if (current != null) {
                current.restoreFromSnapshot(snapshot);
                if (!oldName.equals(current.getName())) {
                    table.renameColumn(current, oldName);
                }
            }
            db.getNextModificationMetaId();
            table.setModified();
        }, null);
        try {
            table.renameColumn(column, newName);
            // Re-map all column-level CHECK constraints while preserving each
            // constraint's individual ENFORCED / NOT ENFORCED state.
            column.renameCheckConstraints(session, newName, new SingleColumnResolver(column));
        } catch (RuntimeException e) {
            column.restoreFromSnapshot(snapshot);
            if (!oldName.equals(column.getName())) {
                table.renameColumn(column, oldName);
            }
            throw e;
        }
        table.setModified();
        db.updateMeta(session, table);
        for (DbObject child : table.getChildren(session)) {
            if (child.getCreateSQL() != null) {
                // renameColumn/renameCheckConstraints mutate index and
                // constraint column metadata in place; track them so a
                // concurrent DROP cannot leave orphaned meta rows.
                db.trackInPlaceObjectUpdate(session, child, lock);
                db.updateMeta(session, child);
            }
        }
        return 0;
    }
}
