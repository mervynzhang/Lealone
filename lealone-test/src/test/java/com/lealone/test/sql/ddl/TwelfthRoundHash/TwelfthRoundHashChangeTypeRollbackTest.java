/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.TwelfthRoundHash;

import java.sql.Connection;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-12 Phase B2 CHANGE TYPE rollback regressions: rolling back the DDL
 * must restore the exact old-type base/overlay keys (including leading zeros
 * or case distinctions) instead of reverse-converting the lossy new-type key.
 * Covers DML before/after ALTER in the same transaction and concurrent
 * transactions committing or rolling back across the DDL rollback.
 */
public class TwelfthRoundHashChangeTypeRollbackTest extends TenthRoundDdlTestSupport {

    private int cnt(String sql) {
        return ((Number) queryObject(sql)).intValue();
    }

    private void cleanup(String table) {
        try (Connection c = getConnection(); Statement s = c.createStatement()) {
            s.execute("SET AUTOCOMMIT TRUE");
            s.executeUpdate("DROP TABLE IF EXISTS " + table);
        } catch (Throwable ignore) {
        }
    }

    private String setupTable(String table) {
        executeUpdate("DROP TABLE IF EXISTS " + table);
        executeUpdate("CREATE TABLE " + table + "(id int primary key, s varchar(20) NOT NULL)");
        executeUpdate("CREATE UNIQUE HASH INDEX " + table + "_U ON " + table + "(s)");
        return table;
    }

    @Test
    public void sameTransactionUpdateThenChangeTypeRollbackRestoresOriginalKey() throws Exception {
        String t = setupTable("R12H_CT_UPD_RB");
        try {
            executeUpdate("INSERT INTO " + t + " VALUES(1,'01'),(2,'2')");
            try (Connection c = getConnection(); Statement s = c.createStatement()) {
                c.setAutoCommit(false);
                s.executeUpdate("UPDATE " + t + " SET s='5' WHERE id=1");
                s.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
                c.rollback();
                c.setAutoCommit(true);
                assertEquals("01", queryObject("SELECT s FROM " + t + " WHERE id=1"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s='01'"));
                assertEquals(0, cnt("SELECT COUNT(*) FROM " + t + " WHERE s='5'"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s='2'"));
                assertSqlFails("INSERT INTO " + t + " VALUES(3,'01')",
                        ErrorCode.DUPLICATE_KEY_1);
                assertSqlFails("INSERT INTO " + t + " VALUES(3,'2')",
                        ErrorCode.DUPLICATE_KEY_1);
            }
        } finally {
            cleanup(t);
        }
    }

    @Test
    public void sameTransactionDeleteThenChangeTypeRollbackRestoresOriginalKey() throws Exception {
        String t = setupTable("R12H_CT_DEL_RB");
        try {
            executeUpdate("INSERT INTO " + t + " VALUES(1,'01'),(2,'2')");
            try (Connection c = getConnection(); Statement s = c.createStatement()) {
                c.setAutoCommit(false);
                s.executeUpdate("DELETE FROM " + t + " WHERE id=1");
                s.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
                c.rollback();
                c.setAutoCommit(true);
                assertEquals(2, cnt("SELECT COUNT(*) FROM " + t));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s='01'"));
                assertSqlFails("INSERT INTO " + t + " VALUES(3,'01')",
                        ErrorCode.DUPLICATE_KEY_1);
            }
        } finally {
            cleanup(t);
        }
    }

    @Test
    public void sameTransactionInsertThenChangeTypeRollbackDropsRowAndKey() throws Exception {
        String t = setupTable("R12H_CT_INS_RB");
        try {
            executeUpdate("INSERT INTO " + t + " VALUES(1,'01')");
            try (Connection c = getConnection(); Statement s = c.createStatement()) {
                c.setAutoCommit(false);
                s.executeUpdate("INSERT INTO " + t + " VALUES(2,'03')");
                s.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
                c.rollback();
                c.setAutoCommit(true);
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t));
                assertEquals(0, cnt("SELECT COUNT(*) FROM " + t + " WHERE s='03'"));
                assertSqlFails("INSERT INTO " + t + " VALUES(3,'01')",
                        ErrorCode.DUPLICATE_KEY_1);
                executeUpdate("INSERT INTO " + t + " VALUES(4,'03')");
            }
        } finally {
            cleanup(t);
        }
    }

    @Test
    public void sameTransactionUpdateAfterChangeTypeRollbackRestoresOriginalKey() throws Exception {
        String t = setupTable("R12H_CT_UPD2_RB");
        try {
            executeUpdate("INSERT INTO " + t + " VALUES(1,'01'),(2,'2')");
            try (Connection c = getConnection(); Statement s = c.createStatement()) {
                c.setAutoCommit(false);
                s.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
                s.executeUpdate("UPDATE " + t + " SET s=5 WHERE id=1");
                c.rollback();
                c.setAutoCommit(true);
                assertEquals("01", queryObject("SELECT s FROM " + t + " WHERE id=1"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s='01'"));
                assertEquals(0, cnt("SELECT COUNT(*) FROM " + t + " WHERE s='5'"));
                assertSqlFails("INSERT INTO " + t + " VALUES(3,'01')",
                        ErrorCode.DUPLICATE_KEY_1);
                executeUpdate("INSERT INTO " + t + " VALUES(4,'5')");
            }
        } finally {
            cleanup(t);
        }
    }

    @Test
    public void concurrentInsertCommitThenChangeTypeRollbackRestoresExactKeys() throws Exception {
        String t = setupTable("R12H_CT_CONC_INS");
        try {
            executeUpdate("INSERT INTO " + t + " VALUES(1,'01'),(2,'2')");
            Connection c1 = getConnection();
            Connection c2 = getConnection();
            try (Statement s1 = c1.createStatement(); Statement s2 = c2.createStatement()) {
                c2.setAutoCommit(false);
                s2.executeUpdate("INSERT INTO " + t + " VALUES(3,'03')");
                c1.setAutoCommit(false);
                s1.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
                c2.commit();
                c2.setAutoCommit(true);
                c1.rollback();
                c1.setAutoCommit(true);
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s='01'"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s='2'"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s='03'"));
                assertSqlFails("INSERT INTO " + t + " VALUES(4,'03')",
                        ErrorCode.DUPLICATE_KEY_1);
                assertSqlFails("INSERT INTO " + t + " VALUES(4,'01')",
                        ErrorCode.DUPLICATE_KEY_1);
            } finally {
                c1.close();
                c2.close();
            }
        } finally {
            cleanup(t);
        }
    }

    @Test
    public void concurrentUpdateCommitThenChangeTypeRollbackRestoresUpdatedKey() throws Exception {
        String t = setupTable("R12H_CT_CONC_UPD");
        try {
            executeUpdate("INSERT INTO " + t + " VALUES(1,'01'),(2,'2')");
            Connection c1 = getConnection();
            Connection c2 = getConnection();
            try (Statement s1 = c1.createStatement(); Statement s2 = c2.createStatement()) {
                c2.setAutoCommit(false);
                s2.executeUpdate("UPDATE " + t + " SET s='05' WHERE id=1");
                c1.setAutoCommit(false);
                s1.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
                c2.commit();
                c2.setAutoCommit(true);
                c1.rollback();
                c1.setAutoCommit(true);
                assertEquals("05", queryObject("SELECT s FROM " + t + " WHERE id=1"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s='05'"));
                assertEquals(0, cnt("SELECT COUNT(*) FROM " + t + " WHERE s='01'"));
                assertSqlFails("INSERT INTO " + t + " VALUES(4,'05')",
                        ErrorCode.DUPLICATE_KEY_1);
            } finally {
                c1.close();
                c2.close();
            }
        } finally {
            cleanup(t);
        }
    }

    @Test
    public void concurrentWriterRollbackThenChangeTypeRollbackRestoresOriginalKey() throws Exception {
        String t = setupTable("R12H_CT_CONC_WRB");
        try {
            executeUpdate("INSERT INTO " + t + " VALUES(1,'01'),(2,'2')");
            Connection c1 = getConnection();
            Connection c2 = getConnection();
            try (Statement s1 = c1.createStatement(); Statement s2 = c2.createStatement()) {
                c2.setAutoCommit(false);
                s2.executeUpdate("UPDATE " + t + " SET s='09' WHERE id=1");
                c1.setAutoCommit(false);
                s1.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
                c2.rollback();
                c2.setAutoCommit(true);
                c1.rollback();
                c1.setAutoCommit(true);
                assertEquals("01", queryObject("SELECT s FROM " + t + " WHERE id=1"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s='01'"));
                assertEquals(0, cnt("SELECT COUNT(*) FROM " + t + " WHERE s='09'"));
                assertSqlFails("INSERT INTO " + t + " VALUES(4,'01')",
                        ErrorCode.DUPLICATE_KEY_1);
            } finally {
                c1.close();
                c2.close();
            }
        } finally {
            cleanup(t);
        }
    }

    @Test
    public void nonUniqueHashChangeTypeRollbackRestoresOriginalBaseKeys() throws Exception {
        String t = "R12H_CT_NU_RB";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(20) NOT NULL)");
            executeUpdate("CREATE HASH INDEX " + t + "_N ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'01'),(2,'2'),(3,'02')");
            try (Connection c = getConnection(); Statement s = c.createStatement()) {
                c.setAutoCommit(false);
                s.executeUpdate("UPDATE " + t + " SET s='5' WHERE id=1");
                s.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
                c.rollback();
                c.setAutoCommit(true);
                assertEquals("01", queryObject("SELECT s FROM " + t + " WHERE id=1"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s='01'"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s='02'"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s='2'"));
                assertEquals(0, cnt("SELECT COUNT(*) FROM " + t + " WHERE s='5'"));
                executeUpdate("INSERT INTO " + t + " VALUES(4,'01')");
                assertEquals(2, cnt("SELECT COUNT(*) FROM " + t + " WHERE s='01'"));
                executeUpdate("INSERT INTO " + t + " VALUES(5,'5')");
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE s='5'"));
            }
        } finally {
            cleanup(t);
        }
    }
}
