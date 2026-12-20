/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.math.BigDecimal;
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
import com.lealone.db.value.Value;
import com.lealone.storage.page.IPageReference;
import com.lealone.storage.page.PageListener;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Ninth-round DDL layout regressions: structural layout candidates must not be
 * pruned by CHANGE TYPE score, narrowing same-Value-family type changes before
 * ADD COLUMN must still replay DROP/CHANGE/ADD, split/GC inference must work
 * without rowMetaVersions evidence, and NULL CHANGE TYPE values must not count
 * as positive or negative type evidence.
 */
public class NinthRoundDdlLayoutTest extends SqlAssertTestBase {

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
    public void dropThenNarrowingChangeTypeThenAddKeepsValues() {
        String t = "N9_DROP_NARROW_ADD";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(a varchar(20), b int)");
            executeUpdate("INSERT INTO " + t + " VALUES('abcdefgh', 42)");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN b");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a VARCHAR(5)");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
            assertQueryEquals("abcdefgh", "SELECT a FROM " + t);
            assertQueryEquals(7, "SELECT x FROM " + t);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE a='abcdefgh' AND x=7");
            List<Row> rows = rowsWithoutAlter(table(t));
            assertEquals(1, rows.size());
            assertEquals("physical layout must be [a,x]", 2, rows.get(0).getColumns().length);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void narrowingChangeTypeVariantsBeforeAddKeepValues() {
        String t1 = "N9_DECIMAL_NARROW_ADD";
        String t2 = "N9_CHAR_NARROW_ADD";
        executeUpdate("DROP TABLE IF EXISTS " + t1);
        executeUpdate("DROP TABLE IF EXISTS " + t2);
        try {
            executeUpdate("CREATE TABLE " + t1 + "(d decimal(10,2), b int)");
            executeUpdate("INSERT INTO " + t1 + " VALUES(12.34, 42)");
            executeUpdate("ALTER TABLE " + t1 + " DROP COLUMN b");
            executeUpdate("ALTER TABLE " + t1 + " ALTER COLUMN d decimal(5,1)");
            executeUpdate("ALTER TABLE " + t1 + " ADD COLUMN x int DEFAULT 7");
            assertQueryEquals(new BigDecimal("12.34"), "SELECT d FROM " + t1);
            assertQueryEquals(7, "SELECT x FROM " + t1);

            executeUpdate("CREATE TABLE " + t2 + "(c char(10), b int)");
            executeUpdate("INSERT INTO " + t2 + " VALUES('abc', 42)");
            executeUpdate("ALTER TABLE " + t2 + " DROP COLUMN b");
            executeUpdate("ALTER TABLE " + t2 + " ALTER COLUMN c varchar(5)");
            executeUpdate("ALTER TABLE " + t2 + " ADD COLUMN x int DEFAULT 7");
            assertQueryEquals("abc", "SELECT c FROM " + t2);
            assertQueryEquals(7, "SELECT x FROM " + t2);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t1);
            executeUpdate("DROP TABLE IF EXISTS " + t2);
        }
    }

    @Test
    public void narrowingChangeTypeThenAddAcrossSplitPagesKeepsAllValues() throws Exception {
        String t = "N9_SPLIT_NARROW_ADD";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t
                    + "(id int primary key, a varchar(20), s varchar(120), b int) "
                    + "PARAMETERS(page_size='4k')");
            StringBuilder sql = new StringBuilder("INSERT INTO " + t + " VALUES");
            for (int i = 0; i < 1200; i++) {
                if (i > 0) {
                    sql.append(',');
                }
                sql.append('(').append(i).append(",'a").append(i)
                        .append("','pad").append(i)
                        .append("0123456789012345678901234567890123456789',").append(i)
                        .append(')');
            }
            executeUpdate(sql.toString());
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN b");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a VARCHAR(5)");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
            assertQueryEquals(1200, "SELECT COUNT(*) FROM " + t);
            assertQueryEquals(1200, "SELECT COUNT(*) FROM " + t + " WHERE x=7");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE x<>7");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE id=42 AND a='a42' AND x=7");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE id=0 AND a='a0' AND x=7");
            Table table = table(t);
            for (Row row : rowsWithoutAlter(table)) {
                assertEquals("split rows must keep [id,a,s,x] layout", 4,
                        row.getColumns().length);
            }

            executeUpdate("UPDATE " + t + " SET x=99 WHERE id=5");
            assertQueryEquals(99, "SELECT x FROM " + t + " WHERE id=5");
            checkpointAndFullGc(t);

            List<Row> rows = rowsWithoutAlter(table);
            resetLayoutEvidence(table, rows);
            table.setModified();
            // Full scan triggers alterRowsIfNeeded on every row/page with no
            // rowMetaVersions or lock/page meta evidence left.
            assertQueryEquals(1200, "SELECT COUNT(*) FROM " + t);
            assertQueryEquals(99, "SELECT x FROM " + t + " WHERE id=5");
            assertQueryEquals(1199, "SELECT COUNT(*) FROM " + t + " WHERE x=7");
            assertQueryEquals("a5", "SELECT a FROM " + t + " WHERE id=5");
            assertQueryEquals(1,
                    "SELECT COUNT(*) FROM " + t + " WHERE id=1199 AND a='a1199' AND x=7");
            for (Row row : rowsWithoutAlter(table)) {
                assertEquals("inferred split rows must stay [id,a,s,x]", 4,
                        row.getColumns().length);
            }
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void nullChangeTypeValueEndToEndInference() throws Exception {
        String t = "N9_NULL_CHANGE_INFER";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(20), b int)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, NULL, 33), (2, '12', 44)");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN b");
            Table table = table(t);
            List<Row> rows = rowsWithoutAlter(table);
            assertEquals(2, rows.size());
            Row nullRow = rowById(rows, 1);
            Row nonNullRow = rowById(rows, 2);
            assertEquals(3, nullRow.getColumns().length);
            assertEquals(3, nonNullRow.getColumns().length);

            // Direct inference check: the NULL value is compatible with both
            // v0 and the v1 CHANGE TYPE layout, so the latest (v1) wins instead
            // of being rejected as non-matching evidence.
            Method infer = StandardTable.class.getDeclaredMethod("inferRowMetaVersion",
                    ServerSession.class, Value[].class, int.class, int.class, int.class);
            infer.setAccessible(true);
            ServerSession session = serverSession();
            int targetVersion = table.getVersion();
            int targetColumnCount = table.getColumns().length;
            Object nullInferred = infer.invoke(table, session, nullRow.getColumns(), 0,
                    targetVersion, targetColumnCount);
            Object nonNullInferred = infer.invoke(table, session, nonNullRow.getColumns(), 0,
                    targetVersion, targetColumnCount);
            assertEquals(1, ((Integer) nullInferred).intValue());
            assertEquals(0, ((Integer) nonNullInferred).intValue());

            resetLayoutEvidence(table, rows);
            ((StandardTable) table).alterRowsIfNeeded(session, nullRow, false);
            table.setModified();
            assertQueryNull("SELECT a FROM " + t + " WHERE id=1");
            assertQueryEquals(12, "SELECT a FROM " + t + " WHERE id=2");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);
            for (Row row : rowsWithoutAlter(table)) {
                assertEquals("rows must be converted to [id,a]", 2, row.getColumns().length);
            }

            executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
            assertQueryNull("SELECT a FROM " + t + " WHERE id=1");
            assertQueryEquals(7, "SELECT x FROM " + t + " WHERE id=1");
            assertQueryEquals(12, "SELECT a FROM " + t + " WHERE id=2");
            assertQueryEquals(7, "SELECT x FROM " + t + " WHERE id=2");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void splitGcClearedMetaInferenceAfterAddAndDrop() throws Exception {
        String t = "N9_SPLIT_ADD_DROP_GC";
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
                        .append("0123456789012345678901234567890123456789',").append(i)
                        .append(')');
            }
            executeUpdate(sql.toString());
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
            executeUpdate("UPDATE " + t + " SET x=99 WHERE id=5");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN b");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE x=99");

            checkpointAndFullGc(t);
            Table table = table(t);
            List<Row> rows = rowsWithoutAlter(table);
            resetLayoutEvidence(table, rows);
            table.setModified();
            assertQueryEquals(1200, "SELECT COUNT(*) FROM " + t);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE x=99");
            assertQueryEquals(1199, "SELECT COUNT(*) FROM " + t + " WHERE x=7");
            assertQueryEquals(99, "SELECT x FROM " + t + " WHERE id=5");
            assertQueryEquals(7, "SELECT x FROM " + t + " WHERE id=1199");
            for (Row row : rowsWithoutAlter(table)) {
                assertEquals("split/GC rows must keep the DROP target layout", 3,
                        row.getColumns().length);
            }
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
