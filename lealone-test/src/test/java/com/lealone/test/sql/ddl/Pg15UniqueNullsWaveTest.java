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
 * PostgreSQL 15 UNIQUE NULLS [NOT] DISTINCT for constraints and unique indexes.
 */
public class Pg15UniqueNullsWaveTest extends SqlAssertTestBase {

    @Test
    public void uniqueDefaultsToNullsDistinct() {
        executeUpdate("DROP TABLE IF EXISTS pg15_un_def");
        executeUpdate("CREATE TABLE pg15_un_def(a int UNIQUE)");
        try {
            executeUpdate("INSERT INTO pg15_un_def VALUES(NULL)");
            executeUpdate("INSERT INTO pg15_un_def VALUES(NULL)");
            executeUpdate("INSERT INTO pg15_un_def VALUES(1)");
            assertQueryEquals(2, "SELECT COUNT(*) FROM pg15_un_def WHERE a IS NULL");
            assertQueryEquals(1, "SELECT COUNT(*) FROM pg15_un_def WHERE a = 1");
            assertSqlFails("INSERT INTO pg15_un_def VALUES(1)", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS pg15_un_def");
        }
    }

    @Test
    public void uniqueNullsNotDistinctConstraint() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS pg15_un_t");
        executeUpdate("DROP TABLE IF EXISTS pg15_un_col");
        executeUpdate("DROP TABLE IF EXISTS pg15_un_cmp");
        try {
            executeUpdate("CREATE TABLE pg15_un_t(a int, CONSTRAINT pg15_un_t_a UNIQUE NULLS NOT DISTINCT (a))");
            executeUpdate("INSERT INTO pg15_un_t VALUES(NULL)");
            assertSqlFails("INSERT INTO pg15_un_t VALUES(NULL)", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO pg15_un_t VALUES(1)");
            assertSqlFails("INSERT INTO pg15_un_t VALUES(1)", ErrorCode.DUPLICATE_KEY_1);
            assertQueryEquals(1, "SELECT COUNT(*) FROM pg15_un_t WHERE a IS NULL");

            String ddl = constraintSql("pg15_un_t_a");
            assertNotNull(ddl);
            assertTrue(ddl, ddl.toUpperCase().contains("NULLS NOT DISTINCT"));
            executeUpdate("ALTER TABLE pg15_un_t DROP CONSTRAINT pg15_un_t_a");
            executeUpdate("DROP TABLE pg15_un_t");
            executeUpdate("CREATE TABLE pg15_un_t(a int)");
            executeUpdate(ddl);
            executeUpdate("INSERT INTO pg15_un_t VALUES(NULL)");
            assertSqlFails("INSERT INTO pg15_un_t VALUES(NULL)", ErrorCode.DUPLICATE_KEY_1);

            executeUpdate("CREATE TABLE pg15_un_col(a int UNIQUE NULLS NOT DISTINCT)");
            executeUpdate("INSERT INTO pg15_un_col VALUES(NULL)");
            assertSqlFails("INSERT INTO pg15_un_col VALUES(NULL)", ErrorCode.DUPLICATE_KEY_1);

            executeUpdate("CREATE TABLE pg15_un_cmp(a int, b int, UNIQUE NULLS NOT DISTINCT (a, b))");
            executeUpdate("INSERT INTO pg15_un_cmp VALUES(NULL, 1)");
            assertSqlFails("INSERT INTO pg15_un_cmp VALUES(NULL, 1)", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO pg15_un_cmp VALUES(NULL, 2)");
            executeUpdate("INSERT INTO pg15_un_cmp VALUES(1, NULL)");
            assertSqlFails("INSERT INTO pg15_un_cmp VALUES(1, NULL)", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS pg15_un_cmp");
            executeUpdate("DROP TABLE IF EXISTS pg15_un_col");
            executeUpdate("DROP TABLE IF EXISTS pg15_un_t");
        }
    }

    @Test
    public void uniqueIndexNullsDistinctOption() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS pg15_un_idx");
        executeUpdate("DROP TABLE IF EXISTS pg15_un_idx2");
        try {
            executeUpdate("CREATE TABLE pg15_un_idx(a int)");
            executeUpdate("CREATE UNIQUE INDEX pg15_un_idx_i ON pg15_un_idx(a) NULLS DISTINCT");
            executeUpdate("INSERT INTO pg15_un_idx VALUES(NULL)");
            executeUpdate("INSERT INTO pg15_un_idx VALUES(NULL)");
            executeUpdate("INSERT INTO pg15_un_idx VALUES(1)");
            assertSqlFails("INSERT INTO pg15_un_idx VALUES(1)", ErrorCode.DUPLICATE_KEY_1);
            String ddl1 = indexSql("pg15_un_idx_i");
            assertNotNull(ddl1);
            assertFalse(ddl1.toUpperCase().contains("NULLS NOT DISTINCT"));
            executeUpdate("DROP TABLE pg15_un_idx");
            executeUpdate("CREATE TABLE pg15_un_idx(a int)");
            executeUpdate(ddl1);
            executeUpdate("INSERT INTO pg15_un_idx VALUES(NULL)");
            executeUpdate("INSERT INTO pg15_un_idx VALUES(NULL)");
            executeUpdate("INSERT INTO pg15_un_idx VALUES(1)");
            assertSqlFails("INSERT INTO pg15_un_idx VALUES(1)", ErrorCode.DUPLICATE_KEY_1);

            executeUpdate("CREATE TABLE pg15_un_idx2(a int)");
            executeUpdate("CREATE UNIQUE INDEX pg15_un_idx2_i ON pg15_un_idx2(a) NULLS NOT DISTINCT");
            executeUpdate("INSERT INTO pg15_un_idx2 VALUES(NULL)");
            assertSqlFails("INSERT INTO pg15_un_idx2 VALUES(NULL)", ErrorCode.DUPLICATE_KEY_1);
            String ddl2 = indexSql("pg15_un_idx2_i");
            assertNotNull(ddl2);
            assertTrue(ddl2, ddl2.toUpperCase().contains("NULLS NOT DISTINCT"));
            executeUpdate("DROP TABLE pg15_un_idx2");
            executeUpdate("CREATE TABLE pg15_un_idx2(a int)");
            executeUpdate(ddl2);
            executeUpdate("INSERT INTO pg15_un_idx2 VALUES(NULL)");
            assertSqlFails("INSERT INTO pg15_un_idx2 VALUES(NULL)", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS pg15_un_idx2");
            executeUpdate("DROP TABLE IF EXISTS pg15_un_idx");
        }
    }

    private String constraintSql(String name) {
        return findSql("SELECT SQL FROM INFORMATION_SCHEMA.CONSTRAINTS WHERE UPPER(CONSTRAINT_NAME) = UPPER('"
                + name + "')");
    }

    private String indexSql(String name) {
        return findSql("SELECT SQL FROM INFORMATION_SCHEMA.INDEXES WHERE UPPER(INDEX_NAME) = UPPER('"
                + name + "')");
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
