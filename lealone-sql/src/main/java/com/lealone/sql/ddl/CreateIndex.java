/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.sql.ddl;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.Constants;
import com.lealone.db.DbObjectType;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.auth.Right;
import com.lealone.db.index.Index;
import com.lealone.db.index.IndexColumn;
import com.lealone.db.index.IndexType;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.sql.SQLStatement;

/**
 * This class represents the statement
 * CREATE INDEX
 * 
 * @author H2 Group
 * @author zhh
 */
public class CreateIndex extends SchemaStatement {

    private String tableName;
    private String indexName;
    private IndexColumn[] indexColumns;
    private boolean ifNotExists;
    private boolean primaryKey, unique, hash;
    private boolean nullsNotDistinct;
    private String comment;

    public CreateIndex(ServerSession session, Schema schema) {
        super(session, schema);
    }

    @Override
    public int getType() {
        return SQLStatement.CREATE_INDEX;
    }

    public void setTableName(String tableName) {
        this.tableName = tableName;
    }

    public void setIndexName(String indexName) {
        this.indexName = indexName;
    }

    public void setIndexColumns(IndexColumn[] columns) {
        this.indexColumns = columns;
    }

    public void setIfNotExists(boolean ifNotExists) {
        this.ifNotExists = ifNotExists;
    }

    public void setPrimaryKey(boolean b) {
        this.primaryKey = b;
    }

    public void setUnique(boolean b) {
        this.unique = b;
    }

    public void setHash(boolean b) {
        this.hash = b;
    }

    public void setNullsNotDistinct(boolean b) {
        this.nullsNotDistinct = b;
    }

    public void setComment(String comment) {
        this.comment = comment;
    }

    @Override
    public int update() {
        boolean[] schemaLockNew = new boolean[1];
        DbObjectLock lock = trySchemaLock(schema, DbObjectType.INDEX, session, schemaLockNew);
        if (lock == null) {
            return -1;
        }
        return update(lock, true, schemaLockNew);
    }

    /**
     * Execute with an already acquired schema INDEX lock (used by CREATE TABLE
     * inline constraints after it acquired all schema locks in fixed order).
     */
    int update(DbObjectLock lock) {
        return update(lock, false, null);
    }

    private int update(DbObjectLock lock, boolean ownSchemaLock, boolean[] schemaLockNew) {
        Table table = schema.getTableOrViewForDdl(session, tableName);
        if (indexName != null) {
            Index existing = schema.findIndexForDdl(session, indexName);
            if (existing != null) {
                if (ifNotExists) {
                    return 0;
                }
                throw DbException.get(ErrorCode.INDEX_ALREADY_EXISTS_1, indexName);
            }
        }
        boolean[] tableLockNew = new boolean[1];
        if (!table.tryExclusiveLock(session, tableLockNew)) {
            if (ownSchemaLock) {
                releaseSchemaLock(lock, schemaLockNew != null && schemaLockNew[0], session);
            }
            return -1;
        }
        session.getUser().checkRight(table, Right.ALL);
        if (nullsNotDistinct && !unique) {
            throw DbException.getUnsupportedException("NULLS NOT DISTINCT requires UNIQUE");
        }
        if (primaryKey && table.findPrimaryKey() != null) {
            throw DbException.get(ErrorCode.SECOND_PRIMARY_KEY);
        }
        IndexColumn.mapColumns(indexColumns, table);
        IndexType indexType;
        if (primaryKey) {
            indexType = IndexType.createPrimaryKey(hash);
        } else if (unique) {
            indexType = IndexType.createUnique(hash, nullsNotDistinct);
        } else {
            indexType = IndexType.createNonUnique(hash);
        }
        boolean create = !session.getDatabase().isStarting();
        if (create && (unique || primaryKey)) {
            Table.checkUniqueData(session, table, indexColumns,
                    unique && nullsNotDistinct,
                    indexName != null ? indexName : (primaryKey ? Constants.PREFIX_PRIMARY_KEY
                            : Constants.PREFIX_INDEX));
        }
        String targetIndexName = indexName;
        boolean generatedName = targetIndexName == null;
        if (generatedName) {
            if (primaryKey) {
                targetIndexName = table.getSchema().getUniqueIndexName(session, table,
                        Constants.PREFIX_PRIMARY_KEY);
            } else {
                targetIndexName = table.getSchema().getUniqueIndexName(session, table,
                        Constants.PREFIX_INDEX);
            }
        }
        int id = getObjectId();
        Index createdIndex;
        try {
            createdIndex = table.addIndex(session, targetIndexName, id, indexColumns, indexType,
                    create, comment, lock);
        } finally {
            if (generatedName) {
                schema.freeUniqueName(targetIndexName);
            }
        }
        table.addDdlAction(session, lock, () -> {
            table.discardIndexOnRollback(session, createdIndex);
            table.setModified();
        }, null);
        return 0;
    }
}
