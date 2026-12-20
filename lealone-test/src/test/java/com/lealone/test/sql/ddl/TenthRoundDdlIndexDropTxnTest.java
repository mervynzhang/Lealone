/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import java.sql.Connection;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;

/**
 * Tenth-round index-drop transaction snapshot regressions: one session's
 * DROP COLUMN index settlement must not commit/rollback another session's
 * INDEX object snapshot.
 */
public class TenthRoundDdlIndexDropTxnTest extends TenthRoundDdlTestSupport {

    @Test
    public void dropColumnCommitDoesNotCommitOtherSessionNewIndex() throws Exception {
        String t1 = "T10_IDX_T1";
        String t2 = "T10_IDX_T2";
        executeUpdate("DROP TABLE IF EXISTS " + t1);
        executeUpdate("DROP TABLE IF EXISTS " + t2);
        executeUpdate("CREATE TABLE " + t1 + "(id int primary key, c int)");
        executeUpdate("CREATE INDEX T10_I1 ON " + t1 + "(c)");
        executeUpdate("CREATE TABLE " + t2 + "(id int primary key, x int)");
        executeUpdate("INSERT INTO " + t1 + " VALUES(1,10)");
        executeUpdate("INSERT INTO " + t2 + " VALUES(1,20)");
        Connection c1 = getConnection();
        Connection c2 = getConnection();
        Statement s1 = c1.createStatement();
        Statement s2 = c2.createStatement();
        try {
            c1.setAutoCommit(false);
            c2.setAutoCommit(false);
            s1.executeUpdate("ALTER TABLE " + t1 + " DROP COLUMN c");
            s2.executeUpdate("CREATE INDEX T10_I2 ON " + t2 + "(x)");
            c1.commit();
            c2.rollback();
            c1.setAutoCommit(true);
            c2.setAutoCommit(true);
            // The rolled-back index must not remain in the committed INDEX map.
            s2.executeUpdate("DROP TABLE " + t2);
            s1.executeUpdate("DROP TABLE " + t1);
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t1);
            executeUpdate("DROP TABLE IF EXISTS " + t2);
        }
    }

    @Test
    public void dropColumnRollbackDoesNotRollbackOtherSessionNewIndex() throws Exception {
        String t1 = "T10_IDX_R1";
        String t2 = "T10_IDX_R2";
        executeUpdate("DROP TABLE IF EXISTS " + t1);
        executeUpdate("DROP TABLE IF EXISTS " + t2);
        executeUpdate("CREATE TABLE " + t1 + "(id int primary key, c int)");
        executeUpdate("CREATE UNIQUE INDEX T10_IU1 ON " + t1 + "(c)");
        executeUpdate("CREATE TABLE " + t2 + "(id int primary key, x int)");
        executeUpdate("INSERT INTO " + t1 + " VALUES(1,10)");
        Connection c1 = getConnection();
        Connection c2 = getConnection();
        Statement s1 = c1.createStatement();
        Statement s2 = c2.createStatement();
        try {
            c1.setAutoCommit(false);
            c2.setAutoCommit(false);
            s1.executeUpdate("ALTER TABLE " + t1 + " DROP COLUMN c");
            s2.executeUpdate("CREATE UNIQUE INDEX T10_IU2 ON " + t2 + "(x)");
            c1.rollback();
            c2.commit();
            c1.setAutoCommit(true);
            c2.setAutoCommit(true);
            // c2's index must have committed and remain enforceable.
            executeUpdate("INSERT INTO " + t2 + " VALUES(1,20)");
            assertSqlFails("INSERT INTO " + t2 + " VALUES(2,20)", ErrorCode.DUPLICATE_KEY_1);
            // ... and registered in the committed schema object map, so DROP INDEX finds it.
            executeUpdate("DROP INDEX T10_IU2");
            executeUpdate("INSERT INTO " + t2 + " VALUES(2,20)");
            // c1's dropped column/index must have been rolled back and restored.
            assertSqlFails("INSERT INTO " + t1 + " VALUES(2,10)", ErrorCode.DUPLICATE_KEY_1);
            s2.executeUpdate("DROP TABLE " + t2);
            s1.executeUpdate("DROP TABLE " + t1);
        } finally {
            closeQuietly(c1);
            closeQuietly(c2);
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t1);
            executeUpdate("DROP TABLE IF EXISTS " + t2);
        }
    }

    private static void closeQuietly(Connection c) {
        try {
            if (c != null) {
                try {
                    if (!c.getAutoCommit()) {
                        c.rollback();
                    }
                    c.setAutoCommit(true);
                } catch (Exception ignore) {
                }
                c.close();
            }
        } catch (Exception ignore) {
        }
    }
}
