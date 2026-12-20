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
 * PostgreSQL 18 named NOT NULL constraints and basic REPACK command.
 */
public class Pg18NamedNotNullAndRepackWaveTest extends SqlAssertTestBase {

    @Test
    public void namedNotNullConstraintLifecycle() {
        executeUpdate("DROP TABLE IF EXISTS pg18_nn");
        executeUpdate("DROP TABLE IF EXISTS pg18_nn_add");
        try {
            executeUpdate("CREATE TABLE pg18_nn(a int CONSTRAINT pg18_nn_a NOT NULL, b int)");
            executeUpdate("INSERT INTO pg18_nn VALUES(1, 1)");
            assertSqlFails("INSERT INTO pg18_nn VALUES(NULL, 2)", ErrorCode.NULL_NOT_ALLOWED);
            assertQueryEquals("NOT NULL",
                    "SELECT CONSTRAINT_TYPE FROM INFORMATION_SCHEMA.CONSTRAINTS "
                            + "WHERE CONSTRAINT_NAME = 'PG18_NN_A'");
            assertQueryEquals("A", "SELECT COLUMN_LIST FROM INFORMATION_SCHEMA.CONSTRAINTS "
                    + "WHERE CONSTRAINT_NAME = 'PG18_NN_A'");
            String tableDdl = findSql(
                    "SELECT SQL FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME = 'PG18_NN'");
            assertNotNull(tableDdl);
            assertTrue(tableDdl, tableDdl.toUpperCase().contains("CONSTRAINT PG18_NN_A NOT NULL"));

            String constraintDdl = findSql(
                    "SELECT SQL FROM INFORMATION_SCHEMA.CONSTRAINTS WHERE CONSTRAINT_NAME = 'PG18_NN_A'");
            assertNotNull(constraintDdl);

            executeUpdate("ALTER TABLE pg18_nn RENAME CONSTRAINT pg18_nn_a TO pg18_nn_a2");
            assertQueryEquals("PG18_NN_A2",
                    "SELECT CONSTRAINT_NAME FROM INFORMATION_SCHEMA.CONSTRAINTS "
                            + "WHERE TABLE_NAME = 'PG18_NN'");
            executeUpdate("ALTER TABLE pg18_nn DROP CONSTRAINT pg18_nn_a2");
            assertQueryEquals(0, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                    + "WHERE TABLE_NAME = 'PG18_NN'");
            executeUpdate("INSERT INTO pg18_nn VALUES(NULL, 3)");

            executeUpdate("DELETE FROM pg18_nn WHERE b = 3");
            executeUpdate(constraintDdl);
            assertSqlFails("INSERT INTO pg18_nn VALUES(NULL, 4)", ErrorCode.NULL_NOT_ALLOWED);
            executeUpdate("ALTER TABLE pg18_nn ALTER COLUMN a DROP NOT NULL");
            executeUpdate("INSERT INTO pg18_nn VALUES(NULL, 5)");
            assertQueryEquals(0, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                    + "WHERE TABLE_NAME = 'PG18_NN'");

            // Round-trip through the persisted CREATE TABLE SQL.
            executeUpdate("DROP TABLE pg18_nn");
            executeUpdate(tableDdl);
            assertSqlFails("INSERT INTO pg18_nn VALUES(NULL, 1)", ErrorCode.NULL_NOT_ALLOWED);
            assertQueryEquals("PG18_NN_A", "SELECT CONSTRAINT_NAME FROM INFORMATION_SCHEMA.CONSTRAINTS "
                    + "WHERE TABLE_NAME = 'PG18_NN'");

            executeUpdate("CREATE TABLE pg18_nn_add(a int)");
            executeUpdate("INSERT INTO pg18_nn_add VALUES(NULL)");
            assertSqlFails("ALTER TABLE pg18_nn_add ADD CONSTRAINT pg18_nn_add_a NOT NULL a",
                    ErrorCode.COLUMN_CONTAINS_NULL_VALUES_1);
            executeUpdate("DELETE FROM pg18_nn_add");
            executeUpdate("ALTER TABLE pg18_nn_add ADD CONSTRAINT pg18_nn_add_a NOT NULL a");
            assertSqlFails("INSERT INTO pg18_nn_add VALUES(NULL)", ErrorCode.NULL_NOT_ALLOWED);
            assertQueryEquals("PG18_NN_ADD_A",
                    "SELECT CONSTRAINT_NAME FROM INFORMATION_SCHEMA.CONSTRAINTS "
                            + "WHERE TABLE_NAME = 'PG18_NN_ADD'");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS pg18_nn_add");
            executeUpdate("DROP TABLE IF EXISTS pg18_nn");
        }
    }

    @Test
    public void repackBasicAnalyzeAndRejectedOptions() {
        executeUpdate("DROP TABLE IF EXISTS pg18_rp");
        try {
            executeUpdate("CREATE TABLE pg18_rp(a int, b int)");
            executeUpdate("CREATE INDEX pg18_rp_i ON pg18_rp(a)");
            executeUpdate("INSERT INTO pg18_rp VALUES(1, 10), (2, 20), (3, 30)");
            assertUpdateCount(0, "REPACK pg18_rp");
            assertUpdateCount(0, "REPACK (VERBOSE) pg18_rp");
            assertUpdateCount(0, "REPACK (ANALYZE) pg18_rp");
            assertUpdateCount(0, "REPACK (VERBOSE, ANALYZE) pg18_rp(a)");
            assertUpdateCount(0, "REPACK (ANALYZE TRUE, VERBOSE FALSE) pg18_rp");
            assertQueryEquals(3, "SELECT COUNT(*) FROM pg18_rp");
            assertQueryEquals(20, "SELECT b FROM pg18_rp WHERE a = 2");

            SQLException e = assertSqlFails("REPACK CONCURRENTLY pg18_rp");
            assertTrue(e.getMessage(), e.getMessage().toUpperCase().contains("CONCURRENTLY"));
            e = assertSqlFails("REPACK pg18_rp USING INDEX pg18_rp_i");
            assertTrue(e.getMessage(), e.getMessage().toUpperCase().contains("USING INDEX"));
            assertSqlFails("REPACK (ANALYZE) pg18_rp(no_such_column)", ErrorCode.COLUMN_NOT_FOUND_1);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS pg18_rp");
        }
    }

    private String findSql(String query) {
        try (ResultSet r = stmt.executeQuery(query)) {
            while (r.next()) {
                String s = r.getString(1);
                if (s != null)
                    return s;
            }
        } catch (SQLException e) {
            throw DbException.convert(e);
        }
        return null;
    }
}
