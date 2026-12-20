/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.sql.ddl;

import java.util.ArrayList;
import java.util.Comparator;

import com.lealone.db.DbObjectType;
import com.lealone.db.Database;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.transaction.Transaction;

/**
 * This class represents a non-transaction statement that involves a schema.
 */
public abstract class SchemaStatement extends DefinitionStatement {

    protected final Schema schema;

    /**
     * Create a new statement.
     *
     * @param session the session
     * @param schema the schema
     */
    public SchemaStatement(ServerSession session, Schema schema) {
        super(session);
        this.schema = schema;
        session.getUser().checkSystemSchema(session, schema);
    }

    /**
     * Get the schema
     *
     * @return the schema
     */
    protected Schema getSchema() {
        return schema;
    }

    protected DbObjectLock tryAlterTable(Table table) {
        // 先用schema级别的排它锁来避免其他事务也来执行Alter Table操作
        boolean[] schemaLockNew = new boolean[1];
        DbObjectLock lock = trySchemaLock(schema, DbObjectType.TABLE_OR_VIEW, session,
                schemaLockNew);
        if (lock == null)
            return null;
        // Also lock the table itself so operations that lock at table level
        // (TRUNCATE, REPACK, CREATE INDEX, ...) serialize with ALTER TABLE.
        boolean[] tableLockNew = new boolean[1];
        if (table == null || !table.tryExclusiveLock(session, tableLockNew)) {
            releaseSchemaLock(lock, schemaLockNew[0], session);
            return null;
        }
        try {
            // Never let a new DDL read/modify a table layout while a
            // retryable CHANGE TYPE rollback is still pending; restore it
            // first or fail closed with retryable LOCK_TIMEOUT.
            table.retryPendingLayoutRestore(session);
        } catch (RuntimeException e) {
            if (tableLockNew[0]) {
                try {
                    table.releaseExclusiveLock(session);
                } catch (RuntimeException ignore) {
                }
            }
            releaseSchemaLock(lock, schemaLockNew[0], session);
            throw e;
        }
        return lock;
    }

    /**
     * Try to acquire exclusive DDL locks on the given tables in ascending table
     * id order so multi-table constraint DDL cannot deadlock. Locks newly added
     * to the session are recorded in newlyLocked; callers must release them
     * (in reverse order) when a later lock acquisition fails and the statement
     * returns -1 for retry.
     */
    protected static boolean tryLockTablesById(ServerSession session,
            ArrayList<Table> newlyLocked, Table... tables) {
        if (tables == null || tables.length == 0) {
            return true;
        }
        ArrayList<Table> ordered = new ArrayList<>(tables.length);
        for (Table table : tables) {
            if (table != null && !ordered.contains(table)) {
                ordered.add(table);
            }
        }
        ordered.sort(Comparator.comparingInt(Table::getId));
        for (int i = 0; i < ordered.size(); i++) {
            Table table = ordered.get(i);
            boolean[] newlyAcquired = new boolean[1];
            if (!table.tryExclusiveLock(session, newlyAcquired)) {
                return false;
            }
            if (newlyAcquired[0]) {
                newlyLocked.add(table);
            }
            try {
                table.retryPendingLayoutRestore(session);
            } catch (RuntimeException e) {
                releaseNewlyLockedTables(session, newlyLocked);
                throw e;
            }
        }
        return true;
    }

    protected static void releaseNewlyLockedTables(ServerSession session,
            ArrayList<Table> newlyLocked) {
        if (newlyLocked == null) {
            return;
        }
        for (int i = newlyLocked.size() - 1; i >= 0; i--) {
            try {
                newlyLocked.get(i).releaseExclusiveLock(session);
            } catch (RuntimeException ignore) {
            }
        }
        newlyLocked.clear();
    }

    /**
     * Acquire a schema DDL lock and remember whether this call newly added it
     * to the session. If a later lock acquisition fails, only newly acquired
     * locks are released before returning -1 for retry.
     */
    protected static DbObjectLock trySchemaLock(Schema schema, DbObjectType type,
            ServerSession session, boolean[] newlyAcquired) {
        int before = session == null ? 0 : session.getLocks().length;
        DbObjectLock lock = schema.tryExclusiveLock(type, session);
        if (lock != null && newlyAcquired != null && newlyAcquired.length > 0) {
            newlyAcquired[0] = session != null && session.getLocks().length > before;
        }
        return lock;
    }

    protected static void releaseSchemaLock(DbObjectLock lock, boolean newlyAcquired,
            ServerSession session) {
        if (lock == null || !newlyAcquired) {
            return;
        }
        if (session != null) {
            try {
                session.removeLock(lock);
            } finally {
                abortCommandActionsOnLock(lock, session);
                lock.unlockFast();
            }
        } else {
            lock.unlockFast();
        }
    }

    /**
     * Roll back command-scoped in-memory actions registered on a lock that is
     * being released before the statement/transaction finishes, and discard
     * its handlers so they cannot fire later under another transaction.
     */
    protected static void abortCommandActionsOnLock(DbObjectLock lock, ServerSession session) {
        if (lock == null || session == null) {
            return;
        }
        try {
            Transaction tx = session.peekTransaction();
            Database db = session.getDatabase();
            if (tx != null && db != null) {
                db.completeTransactionActionsForLock(tx, lock, false);
            }
        } catch (RuntimeException ignore) {
        }
    }
}
