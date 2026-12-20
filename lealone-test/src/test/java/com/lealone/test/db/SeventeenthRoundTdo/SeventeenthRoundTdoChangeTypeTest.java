/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db.SeventeenthRoundTdo;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.table.Table;
import com.lealone.db.value.ValueString;
import com.lealone.test.sql.ddl.SeventeenthRoundHash.SeventeenthRoundHashTestSupport;

/**
 * Round-17 Table/DDL CHANGE TYPE regressions with another active (uncommitted)
 * hash-only writer:
 * - forward rekey must read committed visible values, never the other
 *   transaction's uncommitted new value;
 * - rollback coordinates with an active old-layout hash writer;
 * - when the active writer has already moved to the new layout, rollback
 *   stays retryable (pending restore) instead of permanently marking the table
 *   layout unavailable, and recovers once the writer ends.
 */
public class SeventeenthRoundTdoChangeTypeTest extends SeventeenthRoundHashTestSupport {

    private Table tableRef(String t) {
        return table(t);
    }

    @Test(timeout = 120000)
    public void uncommittedUpdateValueIsNotUsedForForwardChangeType() throws Exception {
        String t = "R17_CT_UPD";
        cleanup(t);
        Connection c1 = null;
        Connection c2 = null;
        try {
            executeUpdate("SET QUERY_CACHE_SIZE 0");
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(20) NOT NULL)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'1'),(2,'01')");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
            readyIndex(t);
            c1 = getConnection();
            c2 = getConnection();
            c1.setAutoCommit(false);
            c2.setAutoCommit(false);
            try (Statement s2 = c2.createStatement()) {
                // Uncommitted value '2' would hide the committed collision
                // ('1' and '01' both convert to INT 1) if it leaked into the scan.
                s2.executeUpdate("UPDATE " + t + " SET a='2' WHERE id=1");
            }
            SQLException alterErr = null;
            try (Statement s1 = c1.createStatement()) {
                s1.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
            } catch (SQLException e) {
                alterErr = e;
            }
            assertNotNull("ALTER must fail closed on committed duplicate key", alterErr);
            assertEquals(ErrorCode.DUPLICATE_KEY_1, alterErr.getErrorCode());
            Table tbl = tableRef(t);
            assertEquals("failed ALTER must not publish version", 0, tbl.getVersion());
            assertNull(tbl.getLayoutUnavailableError());
            c2.rollback();
            c2.setAutoCommit(true);
            assertEquals(2, count("SELECT COUNT(*) FROM " + t));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a='1'"));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a='01'"));
            // Committed rows must still be correctly owned by the unique index.
            SQLException dup = null;
            try {
                executeUpdate("INSERT INTO " + t + " VALUES(9,'01')");
            } catch (Throwable e) {
                dup = findSQLException(e);
            }
            assertNotNull("unique index must reject duplicate committed key", dup);
            assertEquals(ErrorCode.DUPLICATE_KEY_1, dup.getErrorCode());
            HashIndex<?> idx = findHashIndex(tableRef(t));
            assertTrue(rawRows(idx).containsKey(ValueString.get("1")));
            assertTrue(rawRows(idx).containsKey(ValueString.get("01")));
        } finally {
            closeQuietly(c2);
            closeQuietly(c1);
            cleanup(t);
        }
    }

    @Test(timeout = 120000)
    public void rollbackChangeTypeCoordinatesWithActiveOldLayoutWriter() throws Exception {
        String t = "R17_CT_RB_OK";
        cleanup(t);
        Connection c1 = null;
        Connection c2 = null;
        try {
            executeUpdate("SET QUERY_CACHE_SIZE 0");
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(20) NOT NULL)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'1'),(2,'2')");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(s)");
            readyIndex(t);
            c1 = getConnection();
            c2 = getConnection();
            c1.setAutoCommit(false);
            c2.setAutoCommit(false);
            try (Statement s2 = c2.createStatement()) {
                s2.executeUpdate("UPDATE " + t + " SET s='01' WHERE id=1");
            }
            try (Statement s1 = c1.createStatement()) {
                s1.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            }
            Table tbl = tableRef(t);
            assertEquals(1, tbl.getVersion());
            // c2 stays active/uncommitted while c1 rolls back.
            c1.rollback();
            assertEquals("rollback must coordinate with old-layout active writer", 0,
                    tableRef(t).getVersion());
            assertNull(tableRef(t).getLayoutUnavailableError());
            assertFalse(tableRef(t).hasPendingLayoutRestore());
            c2.rollback();
            c2.setAutoCommit(true);
            assertEquals(2, count("SELECT COUNT(*) FROM " + t));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE s='1'"));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE s='2'"));
            assertEquals("1", String.valueOf(queryObject("SELECT s FROM " + t + " WHERE id=1")));
            assertEquals("2", String.valueOf(queryObject("SELECT s FROM " + t + " WHERE id=2")));
        } finally {
            closeQuietly(c2);
            closeQuietly(c1);
            cleanup(t);
        }
    }

    @Test(timeout = 120000)
    public void rollbackChangeTypeWithNewLayoutActiveWriterStaysRetryableAndRecovers()
            throws Exception {
        String t = "R17_CT_RB_TO";
        cleanup(t);
        Connection c1 = null;
        Connection c2 = null;
        try {
            executeUpdate("SET QUERY_CACHE_SIZE 0");
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(20) NOT NULL)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'1'),(2,'2')");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(s)");
            readyIndex(t);
            c1 = getConnection();
            c2 = getConnection();
            c1.setAutoCommit(false);
            c2.setAutoCommit(false);
            try (Statement s2 = c2.createStatement()) {
                s2.executeUpdate("UPDATE " + t + " SET s='01' WHERE id=1");
            }
            try (Statement s1 = c1.createStatement()) {
                s1.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            }
            assertEquals(1, tableRef(t).getVersion());
            try (Statement s2 = c2.createStatement()) {
                // Active writer has now written under the new INT layout.
                s2.executeUpdate("UPDATE " + t + " SET s=9 WHERE id=1");
            }
            SQLException rollbackErr = null;
            try {
                c1.rollback();
            } catch (SQLException e) {
                rollbackErr = e;
            }
            assertNotNull("rollback must report retryable LOCK_TIMEOUT", rollbackErr);
            assertEquals(ErrorCode.LOCK_TIMEOUT_1, rollbackErr.getErrorCode());
            Table tbl = tableRef(t);
            assertNull("retryable writer conflict must not permanently disable table",
                    tbl.getLayoutUnavailableError());
            assertTrue("retryable rollback restore must stay pending",
                    tbl.hasPendingLayoutRestore());
            // Access while writer is still active must fail closed retryably.
            SQLException accessErr = null;
            try {
                queryObject("SELECT COUNT(*) FROM " + t);
            } catch (Throwable e) {
                accessErr = findSQLException(e);
            }
            assertNotNull("pending restore must block access", accessErr);
            assertEquals(ErrorCode.LOCK_TIMEOUT_1, accessErr.getErrorCode());

            c2.rollback();
            c2.setAutoCommit(true);
            long deadline = System.currentTimeMillis() + 8000;
            while (tableRef(t).hasPendingLayoutRestore() && System.currentTimeMillis() < deadline) {
                try {
                    queryObject("SELECT COUNT(*) FROM " + t);
                } catch (Throwable ignore) {
                }
                Thread.sleep(20);
            }
            assertFalse("pending rollback restore must complete after writer ends",
                    tableRef(t).hasPendingLayoutRestore());
            tbl = tableRef(t);
            assertNull(tbl.getLayoutUnavailableError());
            assertEquals(0, tbl.getVersion());
            assertEquals(2, count("SELECT COUNT(*) FROM " + t));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE s='1'"));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE s='2'"));
            assertEquals("1", String.valueOf(queryObject("SELECT s FROM " + t + " WHERE id=1")));
            assertEquals("2", String.valueOf(queryObject("SELECT s FROM " + t + " WHERE id=2")));
        } finally {
            closeQuietly(c2);
            closeQuietly(c1);
            cleanup(t);
        }
    }
}
