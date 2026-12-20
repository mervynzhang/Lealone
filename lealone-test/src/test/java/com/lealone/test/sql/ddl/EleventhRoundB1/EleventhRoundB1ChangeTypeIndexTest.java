/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.EleventhRoundB1;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.db.table.Table;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-11 Phase B1 CHANGE TYPE/index key semantics regressions: no old-type
 * surrogate keys, new-type inserts/queries/unique checks, PK main index,
 * rename, chained inference with lost evidence and explicit transaction
 * unique validation.
 */
public class EleventhRoundB1ChangeTypeIndexTest extends TenthRoundDdlTestSupport {

    @Test
    public void changeTypeNewTypeValuesWithHashAndStandardIndexes() {
        String t = "R11B1_CT_HASH";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, n int NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX R11B1_CT_HASH_H ON " + t + "(n)");
            executeUpdate("CREATE UNIQUE INDEX R11B1_CT_HASH_S ON " + t + "(n)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, 1)");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN n VARCHAR(20)");
            // New-type values must be accepted and keyed by VARCHAR semantics.
            executeUpdate("INSERT INTO " + t + " VALUES(2, 'abc')");
            executeUpdate("INSERT INTO " + t + " VALUES(3, '01')");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE n = '01'");
            assertQueryEquals(3, "SELECT id FROM " + t + " WHERE n = '01'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE n = '1'");
            assertQueryEquals(1, "SELECT id FROM " + t + " WHERE n = '1'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE n = 'abc'");
            assertSqlFails("INSERT INTO " + t + " VALUES(4, '1')", ErrorCode.DUPLICATE_KEY_1);
            assertSqlFails("INSERT INTO " + t + " VALUES(5, 'abc')", ErrorCode.DUPLICATE_KEY_1);
            // Existing row still materializes lazily but keeps index key semantics.
            assertQueryEquals("1", "SELECT n FROM " + t + " WHERE id = 1");
            assertQueryEquals(3, "SELECT COUNT(*) FROM " + t);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void multiPageChangeTypeAndDuplicateDetectedAtAlter() {
        String ok = "R11B1_CT_PAGE_OK";
        String dup = "R11B1_CT_PAGE_DUP";
        executeUpdate("DROP TABLE IF EXISTS " + ok);
        executeUpdate("DROP TABLE IF EXISTS " + dup);
        try {
            executeUpdate("CREATE TABLE " + ok + "(id int primary key, s varchar(20) NOT NULL) "
                    + "PARAMETERS(page_size='4k')");
            executeUpdate("CREATE UNIQUE INDEX R11B1_CT_PAGE_IDX ON " + ok + "(s)");
            StringBuilder sql = new StringBuilder("INSERT INTO " + ok + " VALUES");
            for (int i = 0; i < 500; i++) {
                if (i > 0)
                    sql.append(',');
                sql.append('(').append(i).append(",'").append(1000 + i).append("')");
            }
            executeUpdate(sql.toString());
            executeUpdate("ALTER TABLE " + ok + " ALTER COLUMN s INT");
            assertQueryEquals(500, "SELECT COUNT(*) FROM " + ok);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + ok + " WHERE s = 1234");
            assertSqlFails("INSERT INTO " + ok + " VALUES(999, 1000)", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + ok + " VALUES(999, 2000)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + ok + " WHERE s = 2000");

            executeUpdate("CREATE TABLE " + dup + "(id int primary key, s varchar(20) NOT NULL)");
            executeUpdate("CREATE UNIQUE INDEX R11B1_CT_PAGE_DUP_IDX ON " + dup + "(s)");
            executeUpdate("INSERT INTO " + dup + " VALUES(1, '1'), (2, '01')");
            // Duplicate converted keys must fail the ALTER atomically and keep
            // the old layout/index/data readable.
            assertSqlFails("ALTER TABLE " + dup + " ALTER COLUMN s INT",
                    ErrorCode.DUPLICATE_KEY_1);
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + dup);
            assertQueryEquals("01", "SELECT s FROM " + dup + " WHERE id = 2");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + dup + " WHERE s = '01'");
            assertSqlFails("INSERT INTO " + dup + " VALUES(3, '01')",
                    ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("DELETE FROM " + dup + " WHERE id = 2");
            executeUpdate("ALTER TABLE " + dup + " ALTER COLUMN s INT");
            assertQueryEquals(1, "SELECT s FROM " + dup + " WHERE id = 1");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + ok);
            executeUpdate("DROP TABLE IF EXISTS " + dup);
        }
    }

    @Test
    public void primaryKeyNonIntegerChangeTypeRejected() {
        String t = "R11B1_CT_PK";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, 10)");
            assertSqlFails("ALTER TABLE " + t + " ALTER COLUMN id VARCHAR(20)",
                    ErrorCode.FEATURE_NOT_SUPPORTED_1);
            // Rejected atomically: old PK still integer, data/index usable.
            executeUpdate("INSERT INTO " + t + " VALUES(2, 20)");
            assertSqlFails("INSERT INTO " + t + " VALUES(1, 30)", ErrorCode.DUPLICATE_KEY_1);
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);
            assertQueryEquals("10", "SELECT CAST(v AS VARCHAR) FROM " + t + " WHERE id = 1");
            // Integer widening keeping main index column stays supported.
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN id BIGINT");
            executeUpdate("INSERT INTO " + t + " VALUES(3, 30)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE id = 3");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void renameAfterChangeTypeUpdatesIndexMetadataAndDropColumn() {
        String t = "R11B1_CT_RENAME";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, n int NOT NULL, pad int)");
            executeUpdate("CREATE UNIQUE INDEX R11B1_CT_RENAME_IDX ON " + t + "(n)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, 1, 5)");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN n VARCHAR(20)");
            executeUpdate("ALTER TABLE " + t + " RENAME COLUMN n TO n2");
            executeUpdate("INSERT INTO " + t + " VALUES(2, '01', 6)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE n2 = '01'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE n2 = '1'");
            assertSqlFails("INSERT INTO " + t + " VALUES(3, '1', 7)",
                    ErrorCode.DUPLICATE_KEY_1);
            String indexSql = String.valueOf(queryObject(
                    "SELECT SQL FROM INFORMATION_SCHEMA.INDEXES WHERE INDEX_NAME='R11B1_CT_RENAME_IDX'"));
            // Index metadata must name the renamed column.
            assertTrue("index SQL must use renamed column: " + indexSql,
                    indexSql.toUpperCase().contains("N2"));
            // DROP COLUMN must be able to find and drop the rebrowed index.
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN n2");
            executeUpdate("INSERT INTO " + t + " VALUES(3, 8)");
            assertQueryEquals(3, "SELECT COUNT(*) FROM " + t);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void chainedChangeTypeDropAddWithEvidenceLoss() throws Exception {
        String t = "R11B1_CT_CHAIN";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            Table table = null;
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int, b varchar(20))");
            executeUpdate("INSERT INTO " + t + " VALUES(1, 7, '01')");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN b INT");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN a");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN b VARCHAR(20)");
            // Materialize the final layout value '1'.
            assertQueryEquals("1", "SELECT b FROM " + t);
            table = table(t);
            resetLayoutEvidence(table, rowsWithoutAlter(table));
            table.setModified();
            // After evidence loss, inference must recognize the final layout
            // instead of comparing against every intermediate CHANGE TYPE target.
            assertQueryEquals("1", "SELECT b FROM " + t);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE b = '1'");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void explicitTransactionChangeTypeUniqueValidation() {
        String t = "R11B1_CT_EXPLICIT";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(10) NOT NULL)");
            executeUpdate("CREATE UNIQUE INDEX R11B1_CT_EXPLICIT_IDX ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, '1'), (2, '01')");
            executeUpdate("SET AUTOCOMMIT FALSE");
            try {
                assertSqlFails("ALTER TABLE " + t + " ALTER COLUMN s INT",
                        ErrorCode.DUPLICATE_KEY_1);
                // Failed ALTER leaves the old layout and data intact.
                assertQueryEquals("01", "SELECT s FROM " + t + " WHERE id = 2");
                assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);
                executeUpdate("DELETE FROM " + t + " WHERE id = 2");
                executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
                executeUpdate("COMMIT");
                executeUpdate("SET AUTOCOMMIT TRUE");
                assertQueryEquals(1, "SELECT s FROM " + t + " WHERE id = 1");
                assertSqlFails("INSERT INTO " + t + " VALUES(3, 1)",
                        ErrorCode.DUPLICATE_KEY_1);
            } finally {
                try {
                    executeUpdate("SET AUTOCOMMIT TRUE");
                } catch (Throwable ignore) {
                }
            }
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void hashIndexChangeTypeWithDmlAfterRollback() {
        String t = "R11B1_CT_HASH_RB";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(10) NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX R11B1_CT_HASH_RB_H ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, '1'), (2, '2')");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            executeUpdate("UPDATE " + t + " SET s = 9 WHERE s = 1");
            executeUpdate("INSERT INTO " + t + " VALUES(3, 3)");
            assertQueryEquals(3, "SELECT COUNT(*) FROM " + t);
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);
            assertQueryEquals("1", "SELECT s FROM " + t + " WHERE id = 1");
            assertQueryEquals("2", "SELECT s FROM " + t + " WHERE id = 2");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s = '1'");
            assertSqlFails("INSERT INTO " + t + " VALUES(4, '1')", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + t + " VALUES(4, '3')");
            assertQueryEquals(3, "SELECT COUNT(*) FROM " + t);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void hashIndexDmlBeforeChangeTypeRollback() {
        String t = "R11B1_CT_HASH_RB2";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(10) NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX R11B1_CT_HASH_RB2_H ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1, '1'), (2, '2')");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("UPDATE " + t + " SET s = '9' WHERE id = 1");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s = 9");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s = 2");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t);
            assertQueryEquals("1", "SELECT s FROM " + t + " WHERE id = 1");
            assertQueryEquals("2", "SELECT s FROM " + t + " WHERE id = 2");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s = '1'");
            assertSqlFails("INSERT INTO " + t + " VALUES(4, '1')", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
