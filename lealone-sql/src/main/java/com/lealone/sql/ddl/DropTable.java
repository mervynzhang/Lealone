/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.sql.ddl;

import java.util.ArrayList;

import com.lealone.common.exceptions.DbException;
import com.lealone.common.util.StatementBuilder;
import com.lealone.db.Database;
import com.lealone.db.DbObjectType;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.auth.Right;
import com.lealone.db.constraint.ConstraintReferential;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.db.table.TableView;
import com.lealone.sql.SQLStatement;

/**
 * This class represents the statement
 * DROP TABLE
 * 
 * @author H2 Group
 * @author zhh
 */
public class DropTable extends SchemaStatement {

    private String tableName;
    private boolean ifExists;
    private int dropAction;
    private Table table;
    private DropTable next;

    public DropTable(ServerSession session, Schema schema) {
        super(session, schema);
        dropAction = session.getDatabase().getSettings().dropRestrict ? ConstraintReferential.RESTRICT
                : ConstraintReferential.CASCADE;
    }

    @Override
    public int getType() {
        return SQLStatement.DROP_TABLE;
    }

    public void setTableName(String tableName) {
        this.tableName = tableName;
    }

    public void setIfExists(boolean b) {
        ifExists = b;
        if (next != null) {
            next.setIfExists(b);
        }
    }

    public void setDropAction(int dropAction) {
        this.dropAction = dropAction;
        if (next != null) {
            next.setDropAction(dropAction);
        }
    }

    /**
     * Chain another drop table statement to this statement.
     *
     * @param drop the statement to add
     */
    public void addNextDropTable(DropTable drop) {
        if (next == null) {
            next = drop;
        } else {
            next.addNextDropTable(drop);
        }
    }

    private boolean prepareDrop() {
        table = schema.findTableOrViewForDdl(session, tableName);
        if (table == null) {
            if (!ifExists) {
                throw DbException.get(ErrorCode.TABLE_OR_VIEW_NOT_FOUND_1, tableName);
            }
        } else {
            session.getUser().checkRight(table, Right.ALL);
            if (!table.canDrop()) {
                throw DbException.get(ErrorCode.CANNOT_DROP_TABLE_1, tableName);
            }
            if (dropAction == ConstraintReferential.RESTRICT) {
                ArrayList<TableView> views = table.getViews();
                if (views != null && views.size() > 0) {
                    StatementBuilder buff = new StatementBuilder();
                    for (TableView v : views) {
                        buff.appendExceptFirst(", ");
                        buff.append(v.getName());
                    }
                    throw DbException.get(ErrorCode.CANNOT_DROP_2, tableName, buff.toString());
                }
            }
            if (!lockTableForDrop(table))
                return false;
            // Lock related constraint tables too so a concurrent DROP INDEX /
            // ALTER TABLE on a parent or child table cannot interleave with the
            // constraint/index removals performed by this DROP TABLE.
            Table[] related = table.getDropRelatedTables(session);
            if (related.length > 1) {
                ArrayList<Table> ordered = new ArrayList<>(related.length);
                for (Table t : related) {
                    if (t != null && t != table) {
                        ordered.add(t);
                    }
                }
                ordered.sort((a, b) -> Integer.compare(a.getId(), b.getId()));
                for (int i = 0; i < ordered.size(); i++) {
                    if (!lockTableForDrop(ordered.get(i))) {
                        return false;
                    }
                }
            }
        }
        if (next != null) {
            if (!next.prepareDrop()) {
                next.releaseNewlyLockedTablesRecursive();
                return false;
            }
        }
        return true;
    }

    private final ArrayList<Table> newlyLockedTables = new ArrayList<>();

    private boolean lockTableForDrop(Table t) {
        boolean[] newlyAcquired = new boolean[1];
        if (!t.tryExclusiveLock(session, newlyAcquired)) {
            return false;
        }
        if (newlyAcquired[0]) {
            newlyLockedTables.add(t);
        }
        return true;
    }

    private void releaseNewlyLockedTables() {
        for (int i = newlyLockedTables.size() - 1; i >= 0; i--) {
            try {
                newlyLockedTables.get(i).releaseExclusiveLock(session);
            } catch (RuntimeException ignore) {
            }
        }
        newlyLockedTables.clear();
    }

    private void releaseNewlyLockedTablesRecursive() {
        if (next != null) {
            next.releaseNewlyLockedTablesRecursive();
        }
        releaseNewlyLockedTables();
    }

    private void executeDrop(DbObjectLock lock) {
        // need to get the table again, because it may be dropped already
        // meanwhile (dependent object, or same object)
        table = schema.findTableOrViewForDdl(session, tableName);
        if (table != null) {
            final Table droppingTable = table;
            boolean publishLocked = false;
            Table[] relatedTables = droppingTable.getDropRelatedTables(session);
            try {
                // Drain active statements and block new ones while the table
                // and its index lists are detached; reject uncommitted writers
                // so their committed rows/index entries cannot be lost when
                // the deferred storage maps are closed. Related constraint
                // tables are locked in id order to avoid multi-table deadlocks.
                droppingTable.acquireLayoutPublishForDdl(session, "DROP TABLE", relatedTables);
                publishLocked = true;
                int id = droppingTable.getId();
                droppingTable.setModified();
                schema.remove(session, droppingTable, lock);
                Database db = session.getDatabase();
                db.getTableAlterHistory().deleteRecords(session, id);
            } finally {
                if (publishLocked) {
                    Table.unlockLayoutPublish(relatedTables);
                }
            }
            table = schema.findTableOrViewForDdl(session, tableName);
        }
        if (next != null) {
            next.executeDrop(lock);
        }
    }

    @Override
    public int update() {
        boolean[] schemaLockNew = new boolean[1];
        DbObjectLock lock = trySchemaLock(schema, DbObjectType.TABLE_OR_VIEW, session,
                schemaLockNew);
        if (lock == null)
            return -1;

        if (!prepareDrop()) {
            releaseNewlyLockedTablesRecursive();
            releaseSchemaLock(lock, schemaLockNew[0], session);
            return -1;
        }
        executeDrop(lock);
        newlyLockedTables.clear();
        return 0;
    }
}
