/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.sql.ddl;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.sql.SQLStatement;

/**
 * This class represents the statement
 * REPACK [(VERBOSE | ANALYZE ...)] table [(columns)]
 */
public class Repack extends SchemaStatement {

    private Table table;
    private boolean verbose;
    private boolean analyze;
    private int sample;
    private Column[] columns;

    public Repack(ServerSession session, Schema schema) {
        super(session, schema);
        sample = session.getDatabase().getSettings().analyzeSample;
    }

    @Override
    public int getType() {
        return SQLStatement.REPACK;
    }

    public void setTable(Table table) {
        this.table = table;
    }

    public void setVerbose(boolean verbose) {
        this.verbose = verbose;
    }

    public void setAnalyze(boolean analyze) {
        this.analyze = analyze;
    }

    public void setSample(int sample) {
        this.sample = sample;
    }

    public void setColumns(Column[] columns) {
        this.columns = columns;
    }

    public boolean isVerbose() {
        return verbose;
    }

    @Override
    public int update() {
        session.getUser().checkAdmin();
        if (!session.isAutoCommit()) {
            throw DbException.get(ErrorCode.COMMIT_ROLLBACK_NOT_ALLOWED,
                    "REPACK cannot run inside a transaction because it rewrites table storage"
                            + " and is not rollback-able; commit or rollback first");
        }
        DbObjectLock lock = tryAlterTable(table);
        if (lock == null)
            return -1;
        table.checkSupportAlter();
        table.flushIndexOperations();
        table.repair(session);
        if (analyze) {
            if (columns != null) {
                table.analyze(session, sample, columns);
            } else {
                table.analyze(session, sample);
            }
        }
        return 0;
    }
}
