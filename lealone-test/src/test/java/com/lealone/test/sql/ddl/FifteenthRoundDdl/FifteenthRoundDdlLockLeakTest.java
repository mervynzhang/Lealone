/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.FifteenthRoundDdl;

import java.sql.Connection;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-15 DDL High/Medium lock regressions:
 * - A waiting ALTER TABLE RENAME / DROP TABLE retry must release the newly
 *   acquired schema TABLE_OR_VIEW lock while it waits for a contended table
 *   lock, so unrelated DDL on the same schema does not time out.
 * - Constraint DDL must lock both owner and referenced tables, and
 *   ALTER/RENAME CONSTRAINT must lock the owner table.
 */
public class FifteenthRoundDdlLockLeakTest extends TenthRoundDdlTestSupport {

    private Thread startAsync(AtomicReference<Throwable> error, String name, Runnable task) {
        Thread t = new Thread(() -> {
            try {
                task.run();
            } catch (Throwable e) {
                error.compareAndSet(null, e);
            }
        }, name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    @Test
    public void renameAndDropTableWaitDoNotBlockOtherSchemaDdl() throws Exception {
        final String t = "R15LK_RENAME_T";
        final String t2 = "R15LK_RENAME_T2";
        final String t3 = "R15LK_DROP_T";
        final String other = "R15LK_OTHER";
        executeUpdate("DROP TABLE IF EXISTS " + other);
        executeUpdate("DROP TABLE IF EXISTS " + t2);
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("DROP TABLE IF EXISTS " + t3);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key)");
            executeUpdate("INSERT INTO " + t + " VALUES(1)");
            try (Connection c1 = getConnection(); Statement s1 = c1.createStatement()) {
                c1.setAutoCommit(false);
                s1.executeUpdate("ALTER TABLE " + t + " ADD CONSTRAINT CK_R15_REN CHECK(id > 0)");
                final AtomicReference<Throwable> renameErr = new AtomicReference<>();
                Thread rename = startAsync(renameErr, "r15-ddl-rename", () -> {
                    try (Connection c = getConnection(); Statement s = c.createStatement()) {
                        s.execute("SET LOCK_TIMEOUT 5000");
                        s.executeUpdate("ALTER TABLE " + t + " RENAME TO " + t2);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });
                Thread.sleep(150);
                assertTrue("ALTER TABLE RENAME should still be waiting for the table lock",
                        rename.isAlive());
                executeUpdate("SET LOCK_TIMEOUT 400");
                try {
                    executeUpdate("CREATE TABLE " + other + "(x int)");
                    assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES "
                            + "WHERE TABLE_NAME='" + other + "'"));
                } finally {
                    executeUpdate("SET LOCK_TIMEOUT 2000");
                }
                c1.commit();
                c1.setAutoCommit(true);
                rename.join(10000);
                assertFalse("ALTER TABLE RENAME did not finish", rename.isAlive());
                if (renameErr.get() != null) {
                    throw new AssertionError("ALTER TABLE RENAME failed: " + renameErr.get(),
                            renameErr.get());
                }
                assertEquals("renamed table must exist", 1,
                        count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME='"
                                + t2 + "'"));
            }

            // Same leak on DROP TABLE's prepareDrop table-lock failure.
            executeUpdate("CREATE TABLE " + t3 + "(id int primary key)");
            executeUpdate("INSERT INTO " + t3 + " VALUES(1)");
            try (Connection c1 = getConnection(); Statement s1 = c1.createStatement()) {
                c1.setAutoCommit(false);
                s1.executeUpdate(
                        "ALTER TABLE " + t3 + " ADD CONSTRAINT CK_R15_DROP CHECK(id > 0)");
                final AtomicReference<Throwable> dropErr = new AtomicReference<>();
                Thread drop = startAsync(dropErr, "r15-ddl-drop", () -> {
                    try (Connection c = getConnection(); Statement s = c.createStatement()) {
                        s.execute("SET LOCK_TIMEOUT 5000");
                        s.executeUpdate("DROP TABLE " + t3);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });
                Thread.sleep(150);
                assertTrue("DROP TABLE should still be waiting for the table lock",
                        drop.isAlive());
                String other2 = other + "_2";
                executeUpdate("DROP TABLE IF EXISTS " + other2);
                executeUpdate("SET LOCK_TIMEOUT 400");
                try {
                    executeUpdate("CREATE TABLE " + other2 + "(x int)");
                } finally {
                    executeUpdate("SET LOCK_TIMEOUT 2000");
                }
                c1.commit();
                c1.setAutoCommit(true);
                drop.join(10000);
                assertFalse("DROP TABLE did not finish", drop.isAlive());
                if (dropErr.get() != null) {
                    throw new AssertionError("DROP TABLE failed: " + dropErr.get(), dropErr.get());
                }
                assertEquals("dropped table must be gone", 0,
                        count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME='"
                                + t3 + "'"));
                executeUpdate("DROP TABLE IF EXISTS " + other2);
            }
        } finally {
            try {
                executeUpdate("SET LOCK_TIMEOUT 2000");
                executeUpdate("SET AUTOCOMMIT TRUE");
                executeUpdate("DROP TABLE IF EXISTS " + other);
                executeUpdate("DROP TABLE IF EXISTS " + t2);
                executeUpdate("DROP TABLE IF EXISTS " + t);
                executeUpdate("DROP TABLE IF EXISTS " + t3);
            } catch (Throwable ignore) {
            }
        }
    }

    @Test
    public void constraintDdlLocksReferencedTableAndOwnerTable() throws Exception {
        final String parent = "R15LK_PARENT";
        final String child = "R15LK_CHILD";
        final String tc = "R15LK_CONSTRAINT_T";
        executeUpdate("DROP TABLE IF EXISTS " + child);
        executeUpdate("DROP TABLE IF EXISTS " + parent);
        executeUpdate("DROP TABLE IF EXISTS " + tc);
        try {
            executeUpdate("CREATE TABLE " + parent + "(id int primary key)");
            executeUpdate("INSERT INTO " + parent + " VALUES(1)");
            executeUpdate("CREATE TABLE " + child + "(id int primary key, pid int, "
                    + "CONSTRAINT FK_R15 FOREIGN KEY(pid) REFERENCES " + parent + "(id))");
            executeUpdate("INSERT INTO " + child + " VALUES(1,1)");

            // c1 holds parent table lock through an uncommitted ADD COLUMN
            // (does not hold the CONSTRAINT schema lock).
            try (Connection c1 = getConnection(); Statement s1 = c1.createStatement()) {
                c1.setAutoCommit(false);
                s1.executeUpdate("ALTER TABLE " + parent + " ADD COLUMN x int DEFAULT 0");
                final AtomicReference<Throwable> dropErr = new AtomicReference<>();
                Thread dropConstraint = startAsync(dropErr, "r15-ddl-drop-fk", () -> {
                    try (Connection c = getConnection(); Statement s = c.createStatement()) {
                        s.execute("SET LOCK_TIMEOUT 5000");
                        s.executeUpdate("ALTER TABLE " + child + " DROP CONSTRAINT FK_R15");
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });
                Thread.sleep(200);
                assertTrue("DROP CONSTRAINT must wait for the referenced table lock",
                        dropConstraint.isAlive());
                assertEquals("constraint must not be dropped while parent table is locked", 1,
                        count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                                + "WHERE CONSTRAINT_NAME='FK_R15'"));
                c1.commit();
                c1.setAutoCommit(true);
                dropConstraint.join(10000);
                assertFalse("DROP CONSTRAINT did not finish", dropConstraint.isAlive());
                if (dropErr.get() != null) {
                    throw new AssertionError("DROP CONSTRAINT failed: " + dropErr.get(),
                            dropErr.get());
                }
                assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                        + "WHERE CONSTRAINT_NAME='FK_R15'"));
            }

            // RENAME CONSTRAINT / ALTER CONSTRAINT must lock the owner table.
            executeUpdate("CREATE TABLE " + tc + "(id int primary key, "
                    + "CONSTRAINT CK_R15 CHECK(id > 0))");
            executeUpdate("INSERT INTO " + tc + " VALUES(1)");
            try (Connection c1 = getConnection(); Statement s1 = c1.createStatement()) {
                c1.setAutoCommit(false);
                s1.executeUpdate("ALTER TABLE " + tc + " ADD COLUMN y int DEFAULT 0");
                final AtomicReference<Throwable> renameErr = new AtomicReference<>();
                Thread renameConstraint = startAsync(renameErr, "r15-ddl-rename-ck", () -> {
                    try (Connection c = getConnection(); Statement s = c.createStatement()) {
                        s.execute("SET LOCK_TIMEOUT 5000");
                        s.executeUpdate("ALTER TABLE " + tc
                                + " RENAME CONSTRAINT CK_R15 TO CK_R15_RENAMED");
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });
                Thread.sleep(200);
                assertTrue("RENAME CONSTRAINT must wait for the owner table lock",
                        renameConstraint.isAlive());
                assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                        + "WHERE CONSTRAINT_NAME='CK_R15'"));
                c1.commit();
                c1.setAutoCommit(true);
                renameConstraint.join(10000);
                assertFalse("RENAME CONSTRAINT did not finish", renameConstraint.isAlive());
                if (renameErr.get() != null) {
                    throw new AssertionError("RENAME CONSTRAINT failed: " + renameErr.get(),
                            renameErr.get());
                }
                assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                        + "WHERE CONSTRAINT_NAME='CK_R15_RENAMED'"));

                c1.setAutoCommit(false);
                s1.executeUpdate("ALTER TABLE " + tc + " ADD COLUMN z int DEFAULT 0");
                final AtomicReference<Throwable> alterErr = new AtomicReference<>();
                Thread alterConstraint = startAsync(alterErr, "r15-ddl-alter-ck", () -> {
                    try (Connection c = getConnection(); Statement s = c.createStatement()) {
                        s.execute("SET LOCK_TIMEOUT 5000");
                        s.executeUpdate("ALTER TABLE " + tc
                                + " ALTER CONSTRAINT CK_R15_RENAMED NOT ENFORCED");
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });
                Thread.sleep(200);
                assertTrue("ALTER CONSTRAINT must wait for the owner table lock",
                        alterConstraint.isAlive());
                c1.commit();
                c1.setAutoCommit(true);
                alterConstraint.join(10000);
                assertFalse("ALTER CONSTRAINT did not finish", alterConstraint.isAlive());
                if (alterErr.get() != null) {
                    throw new AssertionError("ALTER CONSTRAINT failed: " + alterErr.get(),
                            alterErr.get());
                }
            }
        } finally {
            executeUpdate("SET LOCK_TIMEOUT 2000");
            executeUpdate("SET AUTOCOMMIT TRUE");
            try {
                executeUpdate("DROP TABLE IF EXISTS " + child);
                executeUpdate("DROP TABLE IF EXISTS " + parent);
                executeUpdate("DROP TABLE IF EXISTS " + tc);
            } catch (Throwable ignore) {
            }
        }
    }

    @Test
    public void addColumnWithFkRetryReleasesSchemaAndTableLocks() throws Exception {
        final String refSchema = "R15LK_REF";
        final String parent = refSchema + ".PARENT";
        final String child = "R15LK_FK_CHILD";
        final String other = "R15LK_FK_OTHER";
        executeUpdate("SET AUTOCOMMIT TRUE");
        try {
            executeUpdate("DROP SCHEMA IF EXISTS " + refSchema);
        } catch (Throwable ignore) {
        }
        executeUpdate("DROP TABLE IF EXISTS " + child);
        executeUpdate("DROP TABLE IF EXISTS " + other);
        try {
            executeUpdate("CREATE SCHEMA " + refSchema);
            executeUpdate("CREATE TABLE " + parent + "(id int primary key)");
            executeUpdate("INSERT INTO " + parent + " VALUES(1)");
            executeUpdate("CREATE TABLE " + child + "(id int primary key)");
            try (Connection c1 = getConnection(); Statement s1 = c1.createStatement()) {
                c1.setAutoCommit(false);
                s1.executeUpdate("ALTER TABLE " + parent + " ADD COLUMN x int DEFAULT 0");
                final AtomicReference<Throwable> addErr = new AtomicReference<>();
                Thread addColumn = startAsync(addErr, "r15-ddl-addcol-fk", () -> {
                    try (Connection c = getConnection(); Statement s = c.createStatement()) {
                        s.execute("SET LOCK_TIMEOUT 5000");
                        s.executeUpdate("ALTER TABLE " + child
                                + " ADD COLUMN pid int DEFAULT 1 REFERENCES " + parent + "(id)");
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });
                Thread.sleep(200);
                assertTrue("ADD COLUMN with FK should wait for the referenced table lock",
                        addColumn.isAlive());
                executeUpdate("SET LOCK_TIMEOUT 400");
                try {
                    executeUpdate("CREATE TABLE " + other + "(x int)");
                } finally {
                    executeUpdate("SET LOCK_TIMEOUT 2000");
                }
                c1.commit();
                c1.setAutoCommit(true);
                addColumn.join(10000);
                assertFalse("ADD COLUMN with FK did not finish", addColumn.isAlive());
                if (addErr.get() != null) {
                    throw new AssertionError("ADD COLUMN with FK failed: " + addErr.get(),
                            addErr.get());
                }
                assertNotNull("child should have PID column", table(child).findColumn("PID"));
                assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                        + "WHERE TABLE_NAME='" + child + "' AND CONSTRAINT_TYPE='REFERENTIAL'"));
            }
        } finally {
            executeUpdate("SET LOCK_TIMEOUT 2000");
            executeUpdate("SET AUTOCOMMIT TRUE");
            try {
                executeUpdate("DROP TABLE IF EXISTS " + child);
                executeUpdate("DROP TABLE IF EXISTS " + other);
            } catch (Throwable ignore) {
            }
            try {
                executeUpdate("DROP SCHEMA IF EXISTS " + refSchema);
            } catch (Throwable ignore) {
            }
        }
    }
}
