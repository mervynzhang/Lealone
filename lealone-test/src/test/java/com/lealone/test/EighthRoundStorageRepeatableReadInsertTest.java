/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Eighth-round audit (Medium): a repeatable-read snapshot inserting a key that
 * was committed after the snapshot must fail fast as a duplicate/conflict
 * instead of spinning forever on an unresolvable NEED_RETRY.
 */
public class EighthRoundStorageRepeatableReadInsertTest extends SqlAssertTestBase {

    @Test(timeout = 15000)
    public void duplicatePrimaryKeyInRepeatableReadFailsFast() throws Exception {
        String table = "er8_rr_pk";
        executeUpdate("DROP TABLE IF EXISTS " + table);
        Connection c1 = getConnection();
        Connection c2 = getConnection();
        try {
            executeUpdate("CREATE TABLE " + table + "(id INT PRIMARY KEY, v INT)");
            c1.setAutoCommit(false);
            c1.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            try (Statement s1 = c1.createStatement()) {
                s1.executeQuery("SELECT COUNT(*) FROM " + table).close();
                try (Statement s2 = c2.createStatement()) {
                    s2.executeUpdate("INSERT INTO " + table + " VALUES(1, 1)");
                }
                c2.setAutoCommit(true);
                s1.executeUpdate("SET LOCK_TIMEOUT 2000");
                try {
                    s1.executeUpdate("INSERT INTO " + table + " VALUES(1, 2)");
                    fail("duplicate primary key insert in RR must fail");
                } catch (SQLException e) {
                    assertEquals(ErrorCode.DUPLICATE_KEY_1, e.getErrorCode());
                }
            }
            c1.rollback();
            assertQueryEquals(1, "SELECT count(*) FROM " + table);
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            executeUpdate("DROP TABLE IF EXISTS " + table);
        }
    }

    @Test(timeout = 15000)
    public void duplicateUniqueSecondaryIndexInRepeatableReadFailsFast() throws Exception {
        String table = "er8_rr_uniq";
        executeUpdate("DROP TABLE IF EXISTS " + table);
        Connection c1 = getConnection();
        Connection c2 = getConnection();
        try {
            executeUpdate("CREATE TABLE " + table + "(id INT PRIMARY KEY, u INT UNIQUE)");
            c1.setAutoCommit(false);
            c1.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            try (Statement s1 = c1.createStatement()) {
                s1.executeQuery("SELECT COUNT(*) FROM " + table).close();
                try (Statement s2 = c2.createStatement()) {
                    s2.executeUpdate("INSERT INTO " + table + " VALUES(1, 10)");
                }
                c2.setAutoCommit(true);
                s1.executeUpdate("SET LOCK_TIMEOUT 2000");
                try {
                    // Primary key 2 is unique, but u=10 collides with the hidden committed row.
                    s1.executeUpdate("INSERT INTO " + table + " VALUES(2, 10)");
                    fail("duplicate unique index entry in RR must fail");
                } catch (SQLException e) {
                    assertEquals(ErrorCode.DUPLICATE_KEY_1, e.getErrorCode());
                }
            }
            c1.rollback();
            assertQueryEquals(1, "SELECT count(*) FROM " + table);
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            executeUpdate("DROP TABLE IF EXISTS " + table);
        }
    }

    private static void closeQuietly(Connection c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignore) {
            }
        }
    }
}
