/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.TwelfthRoundHash;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-12 Phase B2 M8 regressions: when a transaction has pending unique hash
 * mutations on multiple indexes and a later index's commit validation fails,
 * the earlier index must not leave committed base/reservation state behind
 * after the transaction rolls back, and the released key must be reusable.
 */
public class TwelfthRoundHashCommitAtomicityTest extends TenthRoundDdlTestSupport {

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
        executeUpdate("CREATE TABLE " + table
                + "(id int primary key, a varchar(20) NOT NULL, b varchar(20) NOT NULL)");
        executeUpdate("CREATE UNIQUE HASH INDEX " + table + "_U1 ON " + table + "(a)");
        executeUpdate("CREATE UNIQUE HASH INDEX " + table + "_U2 ON " + table + "(b)");
        return table;
    }

    @Test
    public void multiUniqueInsertConflictRollsBackFirstIndexAndReusesKey() throws Exception {
        String t = setupTable("R12H_CA_INS");
        try {
            executeUpdate("INSERT INTO " + t + " VALUES(1,'x','01')");
            Connection c1 = getConnection();
            Connection c2 = getConnection();
            try (Statement s1 = c1.createStatement(); Statement s2 = c2.createStatement()) {
                c2.setAutoCommit(false);
                s2.executeUpdate("INSERT INTO " + t + " VALUES(2,'y','001')");
                s1.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN b INT");
                boolean failed = false;
                try {
                    c2.commit();
                } catch (SQLException e) {
                    failed = true;
                    assertEquals(ErrorCode.DUPLICATE_KEY_1, e.getErrorCode());
                }
                assertTrue("commit must fail on the second unique hash index", failed);
                c2.rollback();
                c2.setAutoCommit(true);
                assertEquals(0, cnt("SELECT COUNT(*) FROM " + t + " WHERE a='y'"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t));
                // The first index's 'y' entry/reservation must have been
                // compensated; the key must be reusable.
                s1.executeUpdate("INSERT INTO " + t + " VALUES(3,'y',9)");
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE a='y'"));
                assertEquals(2, cnt("SELECT COUNT(*) FROM " + t));
                assertSqlFails("INSERT INTO " + t + " VALUES(4,'z',1)",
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
    public void multiUniqueUpdateConflictRollsBackFirstIndexUpdateAndReusesKey() throws Exception {
        String t = setupTable("R12H_CA_UPD");
        try {
            executeUpdate("INSERT INTO " + t + " VALUES(1,'x','01')");
            Connection c1 = getConnection();
            Connection c2 = getConnection();
            try (Statement s1 = c1.createStatement(); Statement s2 = c2.createStatement()) {
                c2.setAutoCommit(false);
                // u1 listener will apply the (x -> y) update; u2 listener will
                // fail because inserted row2's '001' collapses onto row1's
                // rekeyed b=1.
                s2.executeUpdate("UPDATE " + t + " SET a='y' WHERE id=1");
                s2.executeUpdate("INSERT INTO " + t + " VALUES(2,'z','001')");
                s1.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN b INT");
                boolean failed = false;
                try {
                    c2.commit();
                } catch (SQLException e) {
                    failed = true;
                    assertEquals(ErrorCode.DUPLICATE_KEY_1, e.getErrorCode());
                }
                assertTrue("commit must fail on u2 key collapse", failed);
                c2.rollback();
                c2.setAutoCommit(true);
                // u1 update (x -> y) must be rolled back completely.
                assertEquals("x", queryObject("SELECT a FROM " + t + " WHERE id=1"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE a='x'"));
                assertEquals(0, cnt("SELECT COUNT(*) FROM " + t + " WHERE a='y'"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t));
                s1.executeUpdate("INSERT INTO " + t + " VALUES(3,'y',9)");
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE a='y'"));
                assertEquals(2, cnt("SELECT COUNT(*) FROM " + t));
                assertSqlFails("INSERT INTO " + t + " VALUES(4,'w',1)",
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
    public void nonUniqueFirstIndexIsCompensatedWhenLaterUniqueIndexConflicts() throws Exception {
        String t = "R12H_CA_NU_U";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t
                    + "(id int primary key, a varchar(20) NOT NULL, b varchar(20) NOT NULL)");
            executeUpdate("CREATE HASH INDEX " + t + "_N ON " + t + "(a)");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(b)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'x','01')");
            Connection c1 = getConnection();
            Connection c2 = getConnection();
            try (Statement s1 = c1.createStatement(); Statement s2 = c2.createStatement()) {
                c2.setAutoCommit(false);
                s2.executeUpdate("INSERT INTO " + t + " VALUES(2,'y','001')");
                s1.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN b INT");
                boolean failed = false;
                try {
                    c2.commit();
                } catch (SQLException e) {
                    failed = true;
                    assertEquals(ErrorCode.DUPLICATE_KEY_1, e.getErrorCode());
                }
                assertTrue("commit must fail on u2 key collapse", failed);
                c2.rollback();
                c2.setAutoCommit(true);
                assertEquals(0, cnt("SELECT COUNT(*) FROM " + t + " WHERE a='y'"));
                assertEquals(0, cnt("SELECT COUNT(*) FROM " + t + " WHERE b=1 AND id=2"));
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t));
                s1.executeUpdate("INSERT INTO " + t + " VALUES(3,'y',9)");
                assertEquals(1, cnt("SELECT COUNT(*) FROM " + t + " WHERE a='y'"));
                assertEquals(2, cnt("SELECT COUNT(*) FROM " + t));
            } finally {
                c1.close();
                c2.close();
            }
        } finally {
            cleanup(t);
        }
    }
}
