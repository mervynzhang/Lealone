/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import java.sql.ResultSet;
import java.sql.SQLException;

import org.junit.Test;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * PostgreSQL 19 standalone DDL compatibility:
 * CHECK ENFORCED/NOT ENFORCED, generated columns, and chained :: casts.
 */
public class Postgres19DdlCompatTest extends SqlAssertTestBase {

    @Test
    public void checkEnforcedAndNotEnforced() {
        executeUpdate("DROP TABLE IF EXISTS p19_ck");
        try {
            executeUpdate("CREATE TABLE p19_ck(id int, a int, " //
                    + "b int CHECK (b > 0) NOT ENFORCED, " //
                    + "CONSTRAINT ck_a CHECK (a > 0) NOT ENFORCED)");

            // Both column-level and table-level NOT ENFORCED checks allow bad rows.
            executeUpdate("INSERT INTO p19_ck(id, a, b) VALUES(1, -1, -1)");
            assertQueryEquals(-1, "SELECT a FROM p19_ck WHERE id = 1");

            // Enabling enforcement must validate existing rows.
            assertSqlFails("ALTER TABLE p19_ck ALTER CONSTRAINT ck_a ENFORCED",
                    ErrorCode.CHECK_CONSTRAINT_VIOLATED_1);

            executeUpdate("DELETE FROM p19_ck");
            executeUpdate("INSERT INTO p19_ck(id, a, b) VALUES(1, 1, 1)");
            executeUpdate("ALTER TABLE p19_ck ALTER CONSTRAINT ck_a ENFORCED");
            assertSqlFails("INSERT INTO p19_ck(id, a, b) VALUES(2, -1, 1)",
                    ErrorCode.CHECK_CONSTRAINT_VIOLATED_1);

            // Disabling enforcement allows bad rows again.
            executeUpdate("ALTER TABLE p19_ck ALTER CONSTRAINT ck_a NOT ENFORCED");
            executeUpdate("INSERT INTO p19_ck(id, a, b) VALUES(3, -1, 1)");

            // ALTER TABLE ADD CONSTRAINT ... NOT ENFORCED skips validation of existing rows.
            executeUpdate("ALTER TABLE p19_ck ADD CONSTRAINT ck_id CHECK (id > 0) NOT ENFORCED");
            executeUpdate("INSERT INTO p19_ck(id, a, b) VALUES(-5, 1, 1)");
            assertSqlFails("ALTER TABLE p19_ck ALTER CONSTRAINT ck_id ENFORCED",
                    ErrorCode.CHECK_CONSTRAINT_VIOLATED_1);

            // Persisted DDL keeps NOT ENFORCED and can be replayed.
            String ddl = constraintSQL("ck_id");
            assertNotNull(ddl);
            assertTrue(ddl, ddl.contains("NOT ENFORCED"));
            executeUpdate("ALTER TABLE p19_ck DROP CONSTRAINT ck_id");
            executeUpdate(ddl);
            executeUpdate("INSERT INTO p19_ck(id, a, b) VALUES(-6, 1, 1)");

            // Column-level ENFORCED check rejects invalid values.
            executeUpdate("DROP TABLE IF EXISTS p19_ck_enforced");
            executeUpdate("CREATE TABLE p19_ck_enforced(v int CHECK (v > 0) ENFORCED)");
            executeUpdate("INSERT INTO p19_ck_enforced VALUES(1)");
            assertSqlFails("INSERT INTO p19_ck_enforced VALUES(-1)",
                    ErrorCode.CHECK_CONSTRAINT_VIOLATED_1);

            // A named column-level CHECK can also be altered and persists its state.
            executeUpdate("DROP TABLE IF EXISTS p19_ck_named");
            executeUpdate("CREATE TABLE p19_ck_named(a int CONSTRAINT ck_named CHECK (a > 0) "
                    + "NOT ENFORCED)");
            executeUpdate("INSERT INTO p19_ck_named VALUES(-1)");
            assertSqlFails("ALTER TABLE p19_ck_named ALTER CONSTRAINT ck_named ENFORCED",
                    ErrorCode.CHECK_CONSTRAINT_VIOLATED_1);
            executeUpdate("DELETE FROM p19_ck_named");
            executeUpdate("ALTER TABLE p19_ck_named ALTER CONSTRAINT ck_named ENFORCED");
            String updatedDdl = constraintSQL("ck_named");
            assertNotNull(updatedDdl);
            assertFalse(updatedDdl, updatedDdl.contains("NOT ENFORCED"));
            assertSqlFails("INSERT INTO p19_ck_named VALUES(-1)",
                    ErrorCode.CHECK_CONSTRAINT_VIOLATED_1);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS p19_ck_named");
            executeUpdate("DROP TABLE IF EXISTS p19_ck_enforced");
            executeUpdate("DROP TABLE IF EXISTS p19_ck");
        }
    }

    @Test
    public void generatedColumns() {
        executeUpdate("DROP TABLE IF EXISTS p19_gen");
        try {
            executeUpdate("CREATE TABLE p19_gen(a int, "
                    + "b int GENERATED ALWAYS AS (a + 1) STORED)");
            executeUpdate("INSERT INTO p19_gen(a) VALUES(1)");
            executeUpdate("INSERT INTO p19_gen(a, b) VALUES(2, 999)");
            assertQueryEquals(2, "SELECT b FROM p19_gen WHERE a = 1");
            assertQueryEquals(3, "SELECT b FROM p19_gen WHERE a = 2");

            executeUpdate("UPDATE p19_gen SET a = 10 WHERE a = 1");
            assertQueryEquals(11, "SELECT b FROM p19_gen WHERE a = 10");

            String ddl = tableSQL("p19_gen");
            assertNotNull(ddl);
            assertTrue(ddl, ddl.toUpperCase().contains("GENERATED ALWAYS AS"));
            assertTrue(ddl, ddl.toUpperCase().contains("STORED"));

            // Round-trip through the persisted table DDL.
            executeUpdate("DROP TABLE p19_gen");
            executeUpdate(ddl);
            executeUpdate("INSERT INTO p19_gen(a) VALUES(7)");
            assertQueryEquals(8, "SELECT b FROM p19_gen WHERE a = 7");

            assertSqlFails("CREATE TABLE p19_virtual(a int, "
                    + "b int GENERATED ALWAYS AS (a + 1) VIRTUAL)");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS p19_virtual");
            executeUpdate("DROP TABLE IF EXISTS p19_gen");
        }
    }

    @Test
    public void alterGeneratedExpressionsAndAddGeneratedColumn() {
        executeUpdate("DROP TABLE IF EXISTS p19_gexpr");
        executeUpdate("DROP TABLE IF EXISTS p19_gadd");
        try {
            executeUpdate("CREATE TABLE p19_gexpr(a int, b int)");
            executeUpdate("INSERT INTO p19_gexpr(a, b) VALUES(1, 100), (2, 200)");

            executeUpdate("ALTER TABLE p19_gexpr ALTER COLUMN b SET EXPRESSION AS (a * 10)");
            assertQueryEquals(10, "SELECT b FROM p19_gexpr WHERE a = 1");
            assertQueryEquals(20, "SELECT b FROM p19_gexpr WHERE a = 2");
            executeUpdate("UPDATE p19_gexpr SET a = 3 WHERE a = 1");
            assertQueryEquals(30, "SELECT b FROM p19_gexpr WHERE a = 3");

            String ddl = tableSQL("p19_gexpr");
            assertNotNull(ddl);
            assertTrue(ddl, ddl.toUpperCase().contains("GENERATED ALWAYS AS"));

            executeUpdate("ALTER TABLE p19_gexpr ALTER COLUMN b DROP EXPRESSION");
            executeUpdate("UPDATE p19_gexpr SET b = 999 WHERE a = 2");
            assertQueryEquals(999, "SELECT b FROM p19_gexpr WHERE a = 2");
            // IF EXISTS on a regular column is a no-op.
            executeUpdate("ALTER TABLE p19_gexpr ALTER COLUMN b DROP EXPRESSION IF EXISTS");

            // Adding a generated column computes values for existing rows.
            executeUpdate("CREATE TABLE p19_gadd(a int)");
            executeUpdate("INSERT INTO p19_gadd VALUES(1), (2)");
            executeUpdate(
                    "ALTER TABLE p19_gadd ADD COLUMN b int GENERATED ALWAYS AS (a + 1) STORED");
            assertQueryEquals(2, "SELECT b FROM p19_gadd WHERE a = 1");
            assertQueryEquals(3, "SELECT b FROM p19_gadd WHERE a = 2");
            executeUpdate("INSERT INTO p19_gadd(a) VALUES(5)");
            assertQueryEquals(6, "SELECT b FROM p19_gadd WHERE a = 5");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS p19_gadd");
            executeUpdate("DROP TABLE IF EXISTS p19_gexpr");
        }
    }

    @Test
    public void chainedPostgresCasts() {
        assertQueryEquals(123, "SELECT '123'::varchar::int");
        assertQueryEquals("123", "SELECT '123'::int::varchar");
        assertQueryEquals(123, "SELECT '123'::varchar::int::varchar::int");
        assertQueryEquals("123", "SELECT '123'::int::varchar::int::varchar");
    }

    private String tableSQL(String tableName) {
        try (ResultSet r = stmt.executeQuery(
                "SELECT TABLE_NAME, SQL FROM information_schema.tables")) {
            while (r.next()) {
                if (tableName.equalsIgnoreCase(r.getString(1))) {
                    return r.getString(2);
                }
            }
        } catch (SQLException e) {
            throw DbException.convert(e);
        }
        return null;
    }

    private String constraintSQL(String constraintName) {
        try (ResultSet r = stmt.executeQuery(
                "SELECT CONSTRAINT_NAME, SQL FROM information_schema.constraints")) {
            while (r.next()) {
                if (constraintName.equalsIgnoreCase(r.getString(1))) {
                    return r.getString(2);
                }
            }
        } catch (SQLException e) {
            throw DbException.convert(e);
        }
        return null;
    }
}
