/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Ninth-round audit (High): concurrent manual transactions writing to the same
 * TransactionalDbObjects (hidden AUTO_INCREMENT sequence vs CREATE SEQUENCE)
 * must not lose the committed hidden sequence or leak a rolled-back one.
 */
public class NinthRoundStorageTxHiddenSequenceTest extends SqlAssertTestBase {

    private int count(String sql) {
        return ((Number) queryObject(sql)).intValue();
    }

    private int count(Connection c, String sql) throws Exception {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private void closeQuietly(Connection c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignore) {
            }
        }
    }

    @Test(timeout = 30000)
    public void committedHiddenSequenceSurvivesOtherTransactionRollback() throws Exception {
        String table = "NR9_TX_AI_COMMIT";
        String seq = "NR9_TX_SEQ_COMMIT";
        String hiddenCountSql = "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SEQUENCES "
                + "WHERE SEQUENCE_NAME LIKE 'SYSTEM_SEQUENCE_%'";
        executeUpdate("DROP TABLE IF EXISTS " + table);
        executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
        Connection c1 = getConnection();
        Connection c2 = getConnection();
        try {
            int before = count(hiddenCountSql);
            c1.setAutoCommit(false);
            c2.setAutoCommit(false);
            try (Statement st = c1.createStatement()) {
                st.executeUpdate("CREATE TABLE " + table
                        + "(id BIGINT AUTO_INCREMENT PRIMARY KEY, v INT)");
            }
            try (Statement st = c2.createStatement()) {
                st.executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1");
            }
            c1.commit();
            c1.setAutoCommit(true);
            c2.rollback();
            c2.setAutoCommit(true);

            assertEquals("T1 committed hidden sequence must survive T2 rollback",
                    before + 1, count(hiddenCountSql));
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES "
                    + "WHERE TABLE_NAME = '" + table + "'"));
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SEQUENCES "
                    + "WHERE SEQUENCE_NAME = '" + seq + "'"));
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + table);
            executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
        }
    }

    @Test(timeout = 30000)
    public void rolledBackHiddenSequenceDoesNotLeakIntoCommittedSnapshot() throws Exception {
        String table = "NR9_TX_AI_ROLLBACK";
        String seq = "NR9_TX_SEQ_ROLLBACK";
        String hiddenCountSql = "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SEQUENCES "
                + "WHERE SEQUENCE_NAME LIKE 'SYSTEM_SEQUENCE_%'";
        executeUpdate("DROP TABLE IF EXISTS " + table);
        executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
        Connection c1 = getConnection();
        Connection c2 = getConnection();
        try {
            int before = count(hiddenCountSql);
            c1.setAutoCommit(false);
            c2.setAutoCommit(false);
            try (Statement st = c1.createStatement()) {
                st.executeUpdate("CREATE TABLE " + table
                        + "(id BIGINT AUTO_INCREMENT PRIMARY KEY, v INT)");
            }
            try (Statement st = c2.createStatement()) {
                st.executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1");
            }
            c1.rollback();
            c1.setAutoCommit(true);
            c2.commit();
            c2.setAutoCommit(false);

            assertEquals("rolled-back table hidden sequence must not survive",
                    before, count(hiddenCountSql));
            assertEquals("T2 must not see rolled-back hidden sequence",
                    before, count(c2, hiddenCountSql));
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES "
                    + "WHERE TABLE_NAME = '" + table + "'"));
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SEQUENCES "
                    + "WHERE SEQUENCE_NAME = '" + seq + "'"));
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + table);
            executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
        }
    }
}
