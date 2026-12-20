/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import java.sql.SQLException;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;

/**
 * Tenth-round CHANGE TYPE unique-key validation regressions: conflicts must
 * fail the ALTER (autocommit) and leave the table readable/rollbackable.
 */
public class TenthRoundDdlUniqueChangeTypeTest extends TenthRoundDdlTestSupport {

    @Test
    public void uniqueHashIndexChangeTypeConflictFailsAlter() {
        String t = "T10_UC_HASH";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(10) NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX T10_UH ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'1'),(2,'01')");

            SQLException e = assertSqlFails("ALTER TABLE " + t + " ALTER COLUMN s INT",
                    ErrorCode.DUPLICATE_KEY_1);
            assertTrue("duplicate error should mention index: " + e.getMessage(),
                    e.getMessage().toUpperCase().contains("T10_UH"));
            // ALTER failed atomically: old layout/data/index remain readable.
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);
            assertQueryEquals("1", "SELECT s FROM " + t + " WHERE id=1");
            assertQueryEquals("01", "SELECT s FROM " + t + " WHERE id=2");
            assertSqlFails("INSERT INTO " + t + " VALUES(3,'01')", ErrorCode.DUPLICATE_KEY_1);

            executeUpdate("DELETE FROM " + t + " WHERE id=2");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            assertQueryEquals(1, "SELECT s FROM " + t + " WHERE id=1");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=1");
            assertSqlFails("INSERT INTO " + t + " VALUES(4,1)", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void standardUniqueIndexChangeTypeConflictFailsAlter() {
        String t = "T10_UC_STD";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(10) NOT NULL)");
            executeUpdate("CREATE UNIQUE INDEX T10_US ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'1'),(2,'01')");

            assertSqlFails("ALTER TABLE " + t + " ALTER COLUMN s INT",
                    ErrorCode.DUPLICATE_KEY_1);
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);
            assertQueryEquals("01", "SELECT s FROM " + t + " WHERE id=2");
            assertSqlFails("INSERT INTO " + t + " VALUES(3,'01')", ErrorCode.DUPLICATE_KEY_1);

            executeUpdate("DELETE FROM " + t + " WHERE id=2");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            assertQueryEquals(1, "SELECT s FROM " + t + " WHERE id=1");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=1");
            assertSqlFails("INSERT INTO " + t + " VALUES(4,1)", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void uniqueConstraintMultiColumnAndPrimaryKeyConflict() {
        String t = "T10_UC_MULTI";
        String p = "T10_UC_PK";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("DROP TABLE IF EXISTS " + p);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(10), b int, "
                    + "CONSTRAINT T10_UQ UNIQUE(a,b))");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'1',5),(2,'01',5)");
            assertSqlFails("ALTER TABLE " + t + " ALTER COLUMN a INT",
                    ErrorCode.DUPLICATE_KEY_1);
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);
            assertQueryEquals("01", "SELECT a FROM " + t + " WHERE id=2");

            executeUpdate("CREATE TABLE " + p + "(k varchar(10) primary key, v int)");
            executeUpdate("INSERT INTO " + p + " VALUES('1',10),('01',20)");
            assertSqlFails("ALTER TABLE " + p + " ALTER COLUMN k INT", ErrorCode.DUPLICATE_KEY_1);
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + p);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
            executeUpdate("DROP TABLE IF EXISTS " + p);
        }
    }

    @Test
    public void uniqueIndexNullsDistinctAllowsMultipleNullsAfterChange() {
        String t = "T10_UC_NULL";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(10))");
            executeUpdate("CREATE UNIQUE INDEX T10_UN ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,NULL),(2,NULL)");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE s IS NULL");
            executeUpdate("INSERT INTO " + t + " VALUES(3,5)");
            assertSqlFails("INSERT INTO " + t + " VALUES(4,5)", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
