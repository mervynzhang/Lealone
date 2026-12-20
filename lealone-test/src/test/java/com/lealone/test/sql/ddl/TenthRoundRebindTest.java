/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;

/**
 * Tenth-round Phase B layout rebinding regressions: ALTER ADD/DROP changing
 * column positions must rebind all live index metadata (hash/unique/non-unique,
 * standard, multi-column, constraints, primary key main column) so scans,
 * unique checks, DML updates and rollbacks stay consistent.
 */
public class TenthRoundRebindTest extends TenthRoundDdlTestSupport {

    @Test
    public void uniqueHashIndexDropColumnBeforeIndexedLastColumn() {
        String t = "T10_RB_UH_DROP";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int, c int NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX t10_rb_uh_drop_idx ON " + t + "(c)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,11,10),(2,22,20)");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN a");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE c=10");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE c=10 OR c=20");
            assertQueryEquals(10, "SELECT c FROM " + t + " WHERE id=1");
            assertSqlFails("INSERT INTO " + t + " VALUES(3,10)", ErrorCode.DUPLICATE_KEY_1);
            assertSqlFails("INSERT INTO " + t + " VALUES(3,20)", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + t + " VALUES(3,30)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE c=30");

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("UPDATE " + t + " SET c=40 WHERE id=1");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE c=40");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE c=10");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE c=10");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE c=40");
            assertSqlFails("INSERT INTO " + t + " VALUES(4,30)", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void uniqueHashIndexDropColumnBeforeIndexedMiddleColumn() {
        String t = "T10_RB_UH_MID";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t
                    + "(id int primary key, a int, s varchar(10) NOT NULL, c int)");
            executeUpdate("CREATE UNIQUE HASH INDEX t10_rb_uh_mid_idx ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,100,'x',9),(2,200,'y',8)");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN a");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='y'");
            assertSqlFails("INSERT INTO " + t + " VALUES(3,'x',7)", ErrorCode.DUPLICATE_KEY_1);
            assertSqlFails("INSERT INTO " + t + " VALUES(3,'y',7)", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + t + " VALUES(3,'z',7)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='z'");
            executeUpdate("UPDATE " + t + " SET c=77 WHERE id=1");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(77, "SELECT c FROM " + t + " WHERE s='x'");
            assertSqlFails("INSERT INTO " + t + " VALUES(4,'x',77)", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void uniqueHashIndexAddColumnBeforeIndexedColumn() {
        String t = "T10_RB_UH_ADD";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t
                    + "(id int primary key, a int, s varchar(10) NOT NULL, c int)");
            executeUpdate("CREATE UNIQUE HASH INDEX t10_rb_uh_add_idx ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,1,'x',9),(2,2,'y',8)");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN pad int DEFAULT 99 BEFORE s");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE pad=99");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='y'");
            assertSqlFails("INSERT INTO " + t + " (id,a,pad,s,c) VALUES(3,3,0,'x',7)",
                    ErrorCode.DUPLICATE_KEY_1);
            assertSqlFails("INSERT INTO " + t + " (id,a,pad,s,c) VALUES(3,3,0,'y',7)",
                    ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + t + " (id,a,pad,s,c) VALUES(3,3,0,'z',7)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='z' AND pad=0");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE pad=99");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void nonUniqueHashIndexRebindOnDropAndAddBefore() {
        String t = "T10_RB_NH";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int, s varchar(10))");
            executeUpdate("CREATE HASH INDEX t10_rb_nh_idx ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,1,'x'),(2,2,'x'),(3,3,'y')");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN a");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='y'");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN pad int DEFAULT 99 BEFORE s");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='y'");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE s='x' AND pad=99");
            executeUpdate("INSERT INTO " + t + " (id,pad,s) VALUES(4,0,'x')");
            assertQueryEquals(3, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='x' AND pad=0");

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("UPDATE " + t + " SET s='z' WHERE id=1");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='z'");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(3, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE s='z'");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void standardUniqueIndexRebindAfterDropAndAddBefore() {
        String t = "T10_RB_STD";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t
                    + "(id int primary key, a int, s varchar(10) NOT NULL, c int)");
            executeUpdate("CREATE UNIQUE INDEX t10_rb_std_idx ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,11,'x',9),(2,22,'y',8)");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN a");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='y'");
            assertSqlFails("INSERT INTO " + t + " VALUES(3,'x',7)", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + t + " VALUES(3,'z',7)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='z'");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN pad int DEFAULT 5 BEFORE s");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='z' AND pad=5");
            assertSqlFails("INSERT INTO " + t + " (id,pad,s,c) VALUES(4,0,'x',1)",
                    ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + t + " (id,pad,s,c) VALUES(4,0,'w',1)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='w' AND pad=0");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void multiColumnStandardIndexRebindOnDropAndAddBefore() {
        String t = "T10_RB_MULTI";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t
                    + "(id int primary key, a int, x int NOT NULL, y int NOT NULL)");
            executeUpdate("CREATE UNIQUE INDEX t10_rb_multi_idx ON " + t + "(x,y)");
            executeUpdate("CREATE INDEX t10_rb_multi_idx2 ON " + t + "(y,x)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,0,1,10),(2,0,2,10)");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN a");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN pad int DEFAULT 7 BEFORE x");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE x=1 AND y=10");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE y=10");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE x=2 AND y=10 AND pad=7");
            assertSqlFails("INSERT INTO " + t + " VALUES(3,0,1,10)", ErrorCode.DUPLICATE_KEY_1);
            assertSqlFails("INSERT INTO " + t + " VALUES(3,0,2,10)", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + t + " VALUES(3,0,1,20)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE x=1 AND y=20");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void columnRenameAndReusedNameKeepHashAndStandardIndexesConsistent() {
        String t = "T10_RB_RENAME";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, b int, s varchar(10) NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX t10_rb_ren_h ON " + t + "(s)");
            executeUpdate("CREATE UNIQUE INDEX t10_rb_ren_s ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,7,'x'),(2,8,'y')");
            executeUpdate("ALTER TABLE " + t + " RENAME COLUMN s TO s2");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s2='x'");
            assertSqlFails("INSERT INTO " + t + " VALUES(3,9,'x')", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + t + " VALUES(3,9,'z')");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s2='z'");

            // Drop b and reuse the same column name with a new identity.
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN b");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN b int DEFAULT 5");
            assertQueryEquals(5, "SELECT b FROM " + t + " WHERE s2='x'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s2='z'");
            assertSqlFails("INSERT INTO " + t + " (id,b,s2) VALUES(4,5,'x')",
                    ErrorCode.DUPLICATE_KEY_1);
            assertSqlFails("INSERT INTO " + t + " (id,b,s2) VALUES(4,5,'z')",
                    ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + t + " (id,b,s2) VALUES(4,5,'w')");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s2='w'");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void ddlRollbackAfterRebindRestoresIndexes() {
        String t = "T10_RB_ROLLBACK";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int, s varchar(10) NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX t10_rb_rb_h ON " + t + "(s)");
            executeUpdate("CREATE UNIQUE INDEX t10_rb_rb_s ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,1,'x'),(2,2,'y')");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN a");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertSqlFails("INSERT INTO " + t + " VALUES(3,'x')", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + t + " VALUES(3,'z')");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN pad int DEFAULT 4 BEFORE s");
            assertQueryEquals(3, "SELECT COUNT(*) FROM " + t + " WHERE pad=4");
            assertSqlFails("INSERT INTO " + t + " (id,pad,s) VALUES(4,0,'x')",
                    ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals("1:x", "SELECT a||':'||s FROM " + t + " WHERE id=1");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE s='z'");
            assertSqlFails("INSERT INTO " + t + " VALUES(4,4,'x')", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + t + " VALUES(4,4,'w')");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='w'");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void constraintsRebindOnColumnPositionChange() {
        String p = "T10_RB_CON_P";
        String c = "T10_RB_CON_C";
        executeUpdate("DROP TABLE IF EXISTS " + c);
        executeUpdate("DROP TABLE IF EXISTS " + p);
        try {
            executeUpdate("CREATE TABLE " + p
                    + "(id int primary key, a int, k varchar(10) NOT NULL)");
            executeUpdate("CREATE TABLE " + c
                    + "(id int primary key, pk varchar(10), CONSTRAINT t10_rb_fk FOREIGN KEY(pk) REFERENCES "
                    + p + "(k))");
            executeUpdate("INSERT INTO " + p + " VALUES(1,0,'k1')");
            executeUpdate("INSERT INTO " + c + " VALUES(1,'k1')");
            executeUpdate("ALTER TABLE " + p + " DROP COLUMN a");
            executeUpdate("ALTER TABLE " + p + " ADD COLUMN pad int DEFAULT 9 BEFORE k");
            assertQueryEquals(9, "SELECT pad FROM " + p + " WHERE k='k1'");
            executeUpdate("INSERT INTO " + p + " VALUES(2,9,'k2')");
            executeUpdate("INSERT INTO " + c + " VALUES(2,'k2')");
            assertSqlFails("INSERT INTO " + c + " VALUES(3,'missing')",
                    ErrorCode.REFERENTIAL_INTEGRITY_VIOLATED_PARENT_MISSING_1);
            executeUpdate("INSERT INTO " + c + " VALUES(3,'k1')");
            assertQueryEquals(3, "SELECT COUNT(*) FROM " + c);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + c);
            executeUpdate("DROP TABLE IF EXISTS " + p);
        }
    }

    @Test
    public void primaryKeyMainIndexRebindOnAddColumnBefore() {
        String t = "T10_RB_PK";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(k int primary key, v varchar(10))");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'a'),(2,'b')");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN pad int DEFAULT 5 BEFORE k");
            assertQueryEquals("a", "SELECT v FROM " + t + " WHERE k=1");
            assertQueryEquals("b", "SELECT v FROM " + t + " WHERE k=2");
            assertSqlFails("INSERT INTO " + t + " VALUES(0,1,'c')", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + t + " VALUES(0,3,'c')");
            assertQueryEquals("c", "SELECT v FROM " + t + " WHERE k=3");
            executeUpdate("UPDATE " + t + " SET k=4 WHERE k=1");
            assertQueryEquals("a", "SELECT v FROM " + t + " WHERE k=4");
            assertQueryEquals(0, "SELECT COUNT(*) FROM " + t + " WHERE k=1");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void concurrentAlterWithHashIndexesStaysStable() throws Exception {
        final String t = "T10_RB_CONC";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t
                    + "(id int primary key, a int, s varchar(10) NOT NULL, c int NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX t10_rb_conc_h ON " + t + "(s)");
            executeUpdate("CREATE HASH INDEX t10_rb_conc_n ON " + t + "(c)");
            executeUpdate("CREATE INDEX t10_rb_conc_s ON " + t + "(a)");
            StringBuilder sql = new StringBuilder("INSERT INTO " + t + " VALUES");
            for (int i = 0; i < 20; i++) {
                if (i > 0) {
                    sql.append(',');
                }
                sql.append('(').append(i).append(',').append(i).append(",'v").append(i)
                        .append("',").append(i % 5).append(')');
            }
            executeUpdate(sql.toString());
            final CountDownLatch start = new CountDownLatch(1);
            final AtomicReference<Throwable> alterError = new AtomicReference<>();
            final AtomicReference<Throwable> dmlError = new AtomicReference<>();
            Thread alter = new Thread(() -> {
                try (Connection c = getConnection(); Statement s = c.createStatement()) {
                    start.await();
                    for (int i = 0; i < 30; i++) {
                        s.executeUpdate(
                                "ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7 BEFORE s");
                        s.executeUpdate("ALTER TABLE " + t + " DROP COLUMN x");
                    }
                } catch (Throwable e) {
                    alterError.compareAndSet(null, e);
                }
            }, "t10-rb-alter");
            Thread dml = new Thread(() -> {
                try (Connection c = getConnection(); Statement s = c.createStatement()) {
                    start.await();
                    for (int i = 0; i < 90; i++) {
                        if (queryInt(s, "SELECT COUNT(*) FROM " + t + " WHERE s='v5'") != 1) {
                            throw new AssertionError("unique hash index mismatch during DDL");
                        }
                        if (queryInt(s, "SELECT COUNT(*) FROM " + t + " WHERE c=1") != 4) {
                            throw new AssertionError("non-unique hash index mismatch during DDL");
                        }
                        if (queryInt(s, "SELECT COUNT(*) FROM " + t + " WHERE a=5") != 1) {
                            throw new AssertionError("standard index mismatch during DDL");
                        }
                        if (i % 2 == 0) {
                            s.executeUpdate("UPDATE " + t + " SET s='z0' WHERE id=0");
                        } else {
                            s.executeUpdate("UPDATE " + t + " SET s='v0' WHERE id=0");
                        }
                    }
                    // Normalize and verify final state.
                    s.executeUpdate("UPDATE " + t + " SET s='v0' WHERE id=0");
                } catch (Throwable e) {
                    dmlError.compareAndSet(null, e);
                }
            }, "t10-rb-dml");
            alter.setDaemon(true);
            dml.setDaemon(true);
            alter.start();
            dml.start();
            start.countDown();
            alter.join(TimeUnit.SECONDS.toMillis(60));
            dml.join(TimeUnit.SECONDS.toMillis(60));
            assertFalse("alter thread hung", alter.isAlive());
            assertFalse("dml thread hung", dml.isAlive());
            if (alterError.get() != null) {
                throw new AssertionError("alter failed: " + alterError.get(), alterError.get());
            }
            if (dmlError.get() != null) {
                throw new AssertionError("dml failed: " + dmlError.get(), dmlError.get());
            }
            assertQueryEquals(20, "SELECT COUNT(*) FROM " + t);
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='v5'");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='v0'");
            assertQueryEquals(4, "SELECT COUNT(*) FROM " + t + " WHERE c=1");
            assertSqlFails("INSERT INTO " + t + " VALUES(99,99,'v5',1)", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + t + " VALUES(99,99,'v99',1)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s='v99'");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void changeTypeThenColumnPositionShiftKeepsHashAndStandardIndexes() {
        String t = "T10_RB_CTYPE_SHIFT";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t
                    + "(id int primary key, a int, s varchar(10) NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX t10_rb_cts_h ON " + t + "(s)");
            executeUpdate("CREATE UNIQUE INDEX t10_rb_cts_s ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,1,'1'),(2,2,'2')");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=1");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=2");
            assertSqlFails("INSERT INTO " + t + " VALUES(3,3,1)", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN a");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=1");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=2");
            assertSqlFails("INSERT INTO " + t + " VALUES(3,1)", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + t + " VALUES(3,3)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=3");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN pad int DEFAULT 7 BEFORE s");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=3 AND pad=7");
            assertSqlFails("INSERT INTO " + t + " VALUES(4,0,1)", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + t + " VALUES(4,0,4)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE s=4 AND pad=0");
            assertSqlFails("INSERT INTO " + t + " VALUES(5,0,4)", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void addColumnAfterIndexedColumnKeepsIndexesRebound() {
        String t = "T10_RB_ADD_AFTER";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t
                    + "(id int primary key, a int, s varchar(10) NOT NULL, c int NOT NULL)");
            executeUpdate("CREATE UNIQUE HASH INDEX t10_rb_aa_h ON " + t + "(c)");
            executeUpdate("CREATE UNIQUE INDEX t10_rb_aa_s ON " + t + "(c)");
            executeUpdate("CREATE HASH INDEX t10_rb_aa_dup ON " + t + "(s)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,1,'x',10),(2,2,'x',20)");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN pad int DEFAULT 7 AFTER s");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE c=10");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE c=20");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE s='x'");
            assertQueryEquals(2, "SELECT COUNT(*) FROM " + t + " WHERE pad=7");
            assertSqlFails("INSERT INTO " + t + " VALUES(3,3,'z',7,10)", ErrorCode.DUPLICATE_KEY_1);
            executeUpdate("INSERT INTO " + t + " VALUES(3,3,'z',7,30)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM " + t + " WHERE c=30 AND pad=7");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    private static int queryInt(Statement s, String sql) throws Exception {
        try (ResultSet r = s.executeQuery(sql)) {
            if (!r.next()) {
                throw new AssertionError("no row: " + sql);
            }
            return r.getInt(1);
        }
    }
}
