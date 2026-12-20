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

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.Database;
import com.lealone.db.index.Cursor;
import com.lealone.db.lock.Lock;
import com.lealone.db.row.Row;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.StandardTable;
import com.lealone.db.table.Table;
import com.lealone.db.table.TableAlterHistoryRecord;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueInt;
import com.lealone.db.value.ValueNull;
import com.lealone.db.value.ValueString;
import com.lealone.sql.SQLStatement;
import com.lealone.storage.page.IPageReference;
import com.lealone.storage.page.PageListener;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Eighth-round DDL layout regressions: ambiguous ADD/DROP layout inference
 * must not replay destructive history onto already converted rows, NULL is not
 * CHANGE TYPE evidence, caller-row version evidence must not disable inference
 * for the other rows on the same page, and an incomplete alter history must
 * fail loudly instead of silently skipping conversion.
 */
public class EighthRoundDdlLayoutTest extends SqlAssertTestBase {

    private ServerSession serverSession() {
        return (ServerSession) ((JdbcConnection) conn).getSession();
    }

    private Table table(String name) {
        ServerSession session = serverSession();
        Database db = session.getDatabase();
        Schema schema = db.getSchema(session, "PUBLIC");
        return schema.getTableOrView(session, name);
    }

    @SuppressWarnings("unchecked")
    private Map<Long, Integer> metaMap(Table t) throws Exception {
        Field field = Table.class.getDeclaredField("rowMetaVersions");
        field.setAccessible(true);
        return (Map<Long, Integer>) field.get(t);
    }

    private List<Row> rowsWithoutAlter(Table t) {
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

    private void resetLayoutEvidence(Table t, List<Row> rows) throws Exception {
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

    private void checkpointAndFullGc(String tableName) throws Exception {
        ServerSession session = serverSession();
        session.getDatabase().checkpoint(true);
        Object raw = ((com.lealone.db.index.standard.StandardPrimaryIndex) table(tableName)
                .getScanIndex(session)).getDataMap().getRawMap();
        Method fullGc = raw.getClass().getMethod("fullGc");
        fullGc.invoke(raw);
    }

    private Row rowById(List<Row> rows, int id) {
        for (Row row : rows) {
            if (row.getColumns() != null && row.getColumns().length > 0
                    && row.getColumns()[0] != null && row.getColumns()[0].getInt() == id) {
                return row;
            }
        }
        fail("row not found: id=" + id);
        return null;
    }

    @Test
    public void ambiguousAddDropKeepsConvertedRowValuesWhenEvidenceLost() throws Exception {
        String t = "E8_AMBIG_TARGET";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(20), b int)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'one',11),(2,'two',22)");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
            executeUpdate("UPDATE " + t + " SET x=99 WHERE id=1");
            executeUpdate("UPDATE " + t + " SET x=88 WHERE id=2");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN b");
            assertQueryEquals("one:99", "SELECT a || ':' || CAST(x AS VARCHAR) FROM " + t
                    + " WHERE id=1");
            assertQueryEquals("two:88", "SELECT a || ':' || CAST(x AS VARCHAR) FROM " + t
                    + " WHERE id=2");

            Table table = table(t);
            List<Row> rows = rowsWithoutAlter(table);
            assertEquals(3, rows.get(0).getColumns().length);
            // Lose both page metadata and row-level evidence: inference must
            // recognize the [a,x] layout instead of replaying ADD+DROP as v0.
            resetLayoutEvidence(table, rows);
            Row row1 = rowById(rows, 1);
            ((StandardTable) table).alterRowsIfNeeded(serverSession(), row1, false);
            table.setModified();

            Row converted1 = rowById(rows, 1);
            Row converted2 = rowById(rows, 2);
            assertEquals("column length", 3, converted1.getColumns().length);
            assertEquals("one", converted1.getColumns()[1].getString());
            assertEquals(99, converted1.getColumns()[2].getInt());
            assertEquals("two", converted2.getColumns()[1].getString());
            assertEquals(88, converted2.getColumns()[2].getInt());
            assertQueryEquals(99, "SELECT x FROM " + t + " WHERE id=1");
            assertQueryEquals(88, "SELECT x FROM " + t + " WHERE id=2");
            assertQueryEquals("one", "SELECT a FROM " + t + " WHERE id=1");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void ambiguousDropAddMaterializesOldRowsAndKeepsCommittedRows() throws Exception {
        String t = "E8_AMBIG_DROP_ADD";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(20), b int)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'one',11),(2,'two',22)");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN b");
            // ADD COLUMN eagerly materializes old [id,a,b] rows into [id,a,x].
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
            executeUpdate("UPDATE " + t + " SET x=99 WHERE id=1");
            executeUpdate("UPDATE " + t + " SET x=88 WHERE id=2");
            assertQueryEquals("one:99", "SELECT a || ':' || CAST(x AS VARCHAR) FROM " + t
                    + " WHERE id=1");
            assertQueryEquals("two:88", "SELECT a || ':' || CAST(x AS VARCHAR) FROM " + t
                    + " WHERE id=2");

            Table table = table(t);
            List<Row> rows = rowsWithoutAlter(table);
            resetLayoutEvidence(table, rows);
            ((StandardTable) table).alterRowsIfNeeded(serverSession(), rowById(rows, 1), false);
            table.setModified();

            Row row1 = rowById(rows, 1);
            Row row2 = rowById(rows, 2);
            assertEquals(3, row1.getColumns().length);
            assertEquals(99, row1.getColumns()[2].getInt());
            assertEquals(88, row2.getColumns()[2].getInt());
            assertQueryEquals(99, "SELECT x FROM " + t + " WHERE id=1");
            assertQueryEquals(88, "SELECT x FROM " + t + " WHERE id=2");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void callerExplicitVersionDoesNotDisableOtherRowsInference() throws Exception {
        String t = "E8_CALLER_EXPLICIT";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(20), b int)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'one',11),(2,'two',22)");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
            executeUpdate("UPDATE " + t + " SET x=99 WHERE id=1");
            executeUpdate("UPDATE " + t + " SET x=88 WHERE id=2");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN b");
            assertQueryEquals("one:99", "SELECT a || ':' || CAST(x AS VARCHAR) FROM " + t
                    + " WHERE id=1");

            Table table = table(t);
            List<Row> rows = rowsWithoutAlter(table);
            resetLayoutEvidence(table, rows);
            Row row1 = rowById(rows, 1);
            Row row2 = rowById(rows, 2);
            Field callerVersion = row1.getLock().getClass().getDeclaredField("rowMetaVersion");
            callerVersion.setAccessible(true);
            callerVersion.setInt(row1.getLock(), table.getVersion());
            Field otherVersion = row2.getLock().getClass().getDeclaredField("rowMetaVersion");
            otherVersion.setAccessible(true);
            otherVersion.setInt(row2.getLock(), -1);

            ((StandardTable) table).alterRowsIfNeeded(serverSession(), row1, false);
            table.setModified();
            assertEquals(99, rowById(rows, 1).getColumns()[2].getInt());
            assertEquals("other row on the page must still be inferred", 88,
                    rowById(rows, 2).getColumns()[2].getInt());
            assertQueryEquals(88, "SELECT x FROM " + t + " WHERE id=2");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void nullChangeTypeValueIsNotMatchEvidence() {
        TableAlterHistoryRecord record = new TableAlterHistoryRecord(
                SQLStatement.ALTER_TABLE_ALTER_COLUMN_CHANGE_TYPE, "0,S INT");
        ServerSession session = serverSession();
        assertTrue(record.matchesChangeTypeAt(session, new Value[] { ValueInt.get(1) }, 0));
        assertFalse(record.matchesChangeTypeAt(session, new Value[] { ValueNull.INSTANCE }, 0));
        assertFalse(record.matchesChangeTypeAt(session, new Value[] { null }, 0));
        assertFalse(record.matchesChangeTypeAt(session, new Value[] { ValueString.get("1") }, 0));
    }

    @Test
    public void incompleteHistoryThrowsInsteadOfSkipping() throws Exception {
        String t = "E8_BAD_HISTORY";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(20), b int)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'one',11)");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN b");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE x=7");
            Table table = table(t);
            List<Row> rows = rowsWithoutAlter(table);
            boolean deleted = serverSession().getDatabase().getTableAlterHistory()
                    .deleteRecord(serverSession(), table.getId(), 1);
            assertTrue(deleted);
            resetLayoutEvidence(table, rows);
            try {
                ((StandardTable) table).alterRowsIfNeeded(serverSession(), rows.get(0), false);
                fail("expected incomplete history failure");
            } catch (RuntimeException expected) {
                assertTrue("unexpected message: " + expected,
                        String.valueOf(expected.getMessage())
                                .contains("Incomplete table alter history"));
            }
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void splitAndGcAfterAmbiguousAddDropKeepValues() throws Exception {
        String t = "E8_AMBIG_SPLIT";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t
                    + "(id int primary key, s varchar(120), b int) PARAMETERS(page_size='4k')");
            StringBuilder sql = new StringBuilder("INSERT INTO " + t + " VALUES");
            for (int i = 0; i < 1200; i++) {
                if (i > 0) {
                    sql.append(',');
                }
                sql.append('(').append(i).append(",'v").append(i)
                        .append("0123456789012345678901234567890123456789',").append(i).append(')');
            }
            executeUpdate(sql.toString());
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
            executeUpdate("UPDATE " + t + " SET x=99 WHERE id=5");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN b");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE x=99");
            checkpointAndFullGc(t);
            StringBuilder more = new StringBuilder("INSERT INTO " + t + " VALUES");
            for (int i = 0; i < 300; i++) {
                if (i > 0) {
                    more.append(',');
                }
                more.append('(').append(5000 + i).append(",'x").append(i)
                        .append("0123456789012345678901234567890123456789',").append(5000 + i)
                        .append(')');
            }
            executeUpdate(more.toString());
            checkpointAndFullGc(t);
            assertQueryEquals(1500, "SELECT COUNT(*) FROM " + t);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE x=99");
            assertQueryEquals(1199, "SELECT COUNT(*) FROM " + t + " WHERE x=7");
            assertQueryEquals(300, "SELECT COUNT(*) FROM " + t + " WHERE s LIKE 'x%'");
            Table table = table(t);
            for (Row row : rowsWithoutAlter(table)) {
                assertEquals("split/GC rows must keep the target layout", 3,
                        row.getColumns().length);
            }
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
