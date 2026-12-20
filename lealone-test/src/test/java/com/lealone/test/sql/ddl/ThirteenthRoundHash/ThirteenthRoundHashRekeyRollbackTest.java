/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.ThirteenthRoundHash;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.db.index.Index;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueString;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-13 Phase B2 rekey rollback regressions:
 * (1) the key history stack distinguishes a single forward DDL rollback
 * (restore the most recent source key, e.g. '7') from sequential multi-level
 * transaction rollback (eventually restore the original key '07');
 * (2) rollbackChangeTypeRekey handles rows still at an older physical layout
 * after stacked DROP/ADD DDL instead of skipping them and falling back to a
 * lossy reverse key conversion.
 */
public class ThirteenthRoundHashRekeyRollbackTest extends TenthRoundDdlTestSupport {

    @Before
    public void disableQueryCache() {
        executeUpdate("SET QUERY_CACHE_SIZE 0");
    }

    @After
    public void restoreQueryCache() {
        try {
            executeUpdate("SET QUERY_CACHE_SIZE 8");
        } catch (Throwable ignore) {
        }
    }

    private void cleanup(String table) {
        try (Connection c = getConnection(); Statement s = c.createStatement()) {
            s.execute("SET AUTOCOMMIT TRUE");
            s.executeUpdate("DROP TABLE IF EXISTS " + table);
        } catch (Throwable ignore) {
        }
    }

    @SuppressWarnings("unchecked")
    private Map<Value, ?> rawRows(HashIndex<?> index) throws Exception {
        Field f = HashIndex.class.getDeclaredField("rows");
        f.setAccessible(true);
        return (Map<Value, ?>) f.get(index);
    }

    private HashIndex<?> findHashIndex(Table t, String namePrefix) {
        for (Index i : t.getIndexes()) {
            if (i instanceof HashIndex && i.getName().startsWith(namePrefix)) {
                return (HashIndex<?>) i;
            }
        }
        return null;
    }

    @Test
    public void keyHistorySingleAndMultiLevelRollbackForTypeCycle() throws Exception {
        String tv = "R13H_RK_V";
        String ti = "R13H_RK_I";
        cleanup(tv);
        cleanup(ti);
        try {
            executeUpdate("CREATE TABLE " + tv + "(id int primary key, s varchar(20) NOT NULL)");
            executeUpdate("CREATE TABLE " + ti + "(id int primary key, s int NOT NULL)");
            Column vcol = table(tv).getColumn("S");
            Column icol = table(ti).getColumn("S");
            assertNotNull(vcol);
            assertNotNull(icol);

            Class<?> hmClass = Class.forName("com.lealone.db.index.hash.HashIndex$HashMutation");
            Constructor<?> ctor = hmClass.getDeclaredConstructor(int.class, Value.class,
                    long.class, long.class, int.class);
            ctor.setAccessible(true);
            Method rekey = HashIndex.class.getDeclaredMethod("rekeyMutation", hmClass,
                    Column.class, Column.class, boolean.class);
            rekey.setAccessible(true);
            Field keyField = hmClass.getDeclaredField("key");
            keyField.setAccessible(true);
            Field historyField = hmClass.getDeclaredField("keyHistory");
            historyField.setAccessible(true);

            Object op = ctor.newInstance(1, ValueString.get("07"), 1L, 1L, vcol.getType());
            assertEquals("VARCHAR history starts at original '07'",
                    "07", ((Value) keyField.get(op)).getString());

            // V -> I -> V -> I forward cycle: each forward rekey must convert
            // the current value, not resurrect the oldest original key.
            op = rekey.invoke(null, op, vcol, icol, false);
            assertEquals(7, ((Value) keyField.get(op)).getInt());
            op = rekey.invoke(null, op, icol, vcol, false);
            assertEquals("forward INT 7 -> VARCHAR must yield '7', not '07'",
                    "7", ((Value) keyField.get(op)).getString());
            op = rekey.invoke(null, op, vcol, icol, false);
            assertEquals(7, ((Value) keyField.get(op)).getInt());

            // Single DDL failure rollback (3rd DDL V->I rolled back to V) must
            // restore the immediate source key '7'.
            Object rolledBack = rekey.invoke(null, op, icol, vcol, true);
            assertEquals("single forward DDL rollback must restore recent key '7'",
                    "7", ((Value) keyField.get(rolledBack)).getString());
            assertEquals(3, ((java.util.List<?>) historyField.get(rolledBack)).size());

            // Sequential multi-level transaction rollback: undo I->V then
            // V->I and finally walk back to the original '07'.
            Object level2 = rekey.invoke(null, rolledBack, vcol, icol, true);
            assertEquals(7, ((Value) keyField.get(level2)).getInt());
            Object level1 = rekey.invoke(null, level2, icol, vcol, true);
            assertEquals("multi-level rollback must restore original key '07'",
                    "07", ((Value) keyField.get(level1)).getString());
            assertEquals(1, ((java.util.List<?>) historyField.get(level1)).size());
        } finally {
            cleanup(tv);
            cleanup(ti);
        }
    }

    @Test
    public void explicitTransactionTypeCycleRollbackRestoresOriginalValueAndUniqueness()
            throws Exception {
        String t = "R13H_RK_SQL";
        cleanup(t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(20) NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'07')");
            try (Connection c = getConnection(); Statement s = c.createStatement()) {
                c.setAutoCommit(false);
                s.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
                s.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s VARCHAR(20)");
                s.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
                c.rollback();
                c.setAutoCommit(true);
            }
            assertEquals("07", queryObject("SELECT s FROM " + t + " WHERE id=1"));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE s='07'"));
            assertSqlFails("INSERT INTO " + t + " VALUES(2,'07')", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + t + " VALUES(3,'7')");
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE s='7'"));
        } finally {
            cleanup(t);
        }
    }

    @Test
    public void rollbackChangeTypeRekeyReplaysStackedOldPhysicalLayoutRow() throws Exception {
        String t = "R13H_RK_STACK";
        cleanup(t);
        Connection c2 = getConnection();
        try {
            executeUpdate("CREATE TABLE " + t
                    + "(id int primary key, w int, x int, s varchar(20) NOT NULL)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,11,22,'01')");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(s)");
            c2.setAutoCommit(false);
            try (Statement s2 = c2.createStatement()) {
                s2.executeUpdate("UPDATE " + t + " SET x=33 WHERE id=1");
            }
            // Stacked DROP/DROP/ADD while another transaction holds the row
            // lock: the physical row keeps its old 4-column layout.
            try (Connection c1 = getConnection(); Statement s1 = c1.createStatement()) {
                c1.setAutoCommit(true);
                s1.executeUpdate("ALTER TABLE " + t + " DROP COLUMN x");
                s1.executeUpdate("ALTER TABLE " + t + " DROP COLUMN w");
                s1.executeUpdate("ALTER TABLE " + t
                        + " ADD COLUMN y int DEFAULT 5 BEFORE s");
            }
            try (Statement s2 = c2.createStatement()) {
                c2.rollback();
                c2.setAutoCommit(true);
            }
            Table table = table(t);
            Column[] oldColumns = table.getColumns().clone();
            int oldVersion = table.getVersion();
            int changedPosition = table.getColumn("S").getColumnId();
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            Column[] newColumns = table.getColumns().clone();
            int newVersion = table.getVersion();
            // Simulate a failure after forward rekey was applied (for example
            // metadata update failure): reverse the hash rekey while the row is
            // still physically at its old layout.
            table.rollbackChangeTypeRekey(serverSession(), oldColumns, newColumns,
                    changedPosition, oldVersion, newVersion);
            HashIndex<?> idx = findHashIndex(table, t + "_U");
            assertNotNull(idx);
            Map<Value, ?> raw = rawRows(idx);
            assertEquals("rollback must restore exact VARCHAR key '01', not lossy '1'",
                    Long.valueOf(1L), raw.get(ValueString.get("01")));
            assertNull("lossy reverse-converted key '1' must not be present",
                    raw.get(ValueString.get("1")));
            assertEquals(1, raw.size());
        } finally {
            try {
                c2.rollback();
            } catch (Throwable ignore) {
            }
            try {
                c2.close();
            } catch (Throwable ignore) {
            }
            cleanup(t);
        }
    }
}
