/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.Database;
import com.lealone.db.index.Cursor;
import com.lealone.db.lock.Lock;
import com.lealone.db.row.Row;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.storage.page.IPageReference;
import com.lealone.storage.page.PageListener;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Shared helpers for tenth-round DDL layout/rollback/concurrency regressions.
 */
public abstract class TenthRoundDdlTestSupport extends SqlAssertTestBase {

    protected ServerSession serverSession() {
        return (ServerSession) ((JdbcConnection) conn).getSession();
    }

    protected Table table(String name) {
        ServerSession session = serverSession();
        Database db = session.getDatabase();
        Schema schema = db.getSchema(session, "PUBLIC");
        return schema.getTableOrView(session, name);
    }

    @SuppressWarnings("unchecked")
    protected Map<Long, Integer> metaMap(Table t) throws Exception {
        Field field = Table.class.getDeclaredField("rowMetaVersions");
        field.setAccessible(true);
        return (Map<Long, Integer>) field.get(t);
    }

    protected List<Row> rowsWithoutAlter(Table t) {
        ServerSession session = serverSession();
        int savedVersion = t.getVersion();
        t.setVersion(0);
        List<Row> rows = new ArrayList<>();
        try {
            Cursor cursor = t.getScanIndex(session).find(session, null, null);
            while (cursor.next()) {
                Row row = cursor.get();
                if (row != null && row.getColumns() != null) {
                    rows.add(row);
                }
            }
        } finally {
            t.setVersion(savedVersion);
        }
        return rows;
    }

    protected void resetLayoutEvidence(Table t, List<Row> rows) throws Exception {
        metaMap(t).clear();
        for (Row row : rows) {
            Object lockObject = row.getLock();
            if (lockObject == null) {
                continue;
            }
            if (lockObject.getClass().getName().endsWith("RowPageLock")) {
                Field field = lockObject.getClass().getDeclaredField("rowMetaVersion");
                field.setAccessible(true);
                field.setInt(lockObject, -1);
            }
            try {
                Lock lock = (Lock) lockObject;
                PageListener listener = lock.getPageListener();
                if (listener != null) {
                    IPageReference ref = listener.getPageReference();
                    if (ref != null) {
                        ref.setMetaVersion(0);
                    }
                }
            } catch (RuntimeException ignore) {
                // best effort evidence reset
            }
        }
    }

    protected void checkpointAndFullGc(String tableName) throws Exception {
        ServerSession session = serverSession();
        session.getDatabase().checkpoint(true);
        Object raw = ((com.lealone.db.index.standard.StandardPrimaryIndex) table(tableName)
                .getScanIndex(session)).getDataMap().getRawMap();
        Method fullGc = raw.getClass().getMethod("fullGc");
        fullGc.invoke(raw);
    }

    protected int count(String sql) {
        return ((Number) queryObject(sql)).intValue();
    }
}
