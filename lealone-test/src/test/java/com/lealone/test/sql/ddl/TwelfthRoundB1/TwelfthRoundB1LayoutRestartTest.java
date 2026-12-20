/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.TwelfthRoundB1;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.row.Row;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.SessionStatus;
import com.lealone.db.table.Table;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-12 Phase B1 layout regressions: ADD COLUMN mixed-layout failure
 * restore, ADD COLUMN commit vs concurrent transaction rollback/commit,
 * WAITING statement restart after layout change, async index operator flush
 * before DROP COLUMN, and DDL parse lookup in RR sessions.
 */
public class TwelfthRoundB1LayoutRestartTest extends TenthRoundDdlTestSupport {

    private static int queryInt(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getInt(1);
        }
    }

    @Test
    public void addColumnBeforeFailureDoesNotMisMapMixedLayoutRows() {
        final String t = "R12B1_ADD_BEFORE_FAIL";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t
                    + "(id int primary key, a int, payload varchar(200)) PARAMETERS(page_size='4k')");
            StringBuilder sb = new StringBuilder("INSERT INTO " + t + " VALUES");
            for (int i = 1; i <= 400; i++) {
                if (i > 1) {
                    sb.append(',');
                }
                sb.append('(').append(i).append(',').append(i).append(",'payload_").append(i)
                        .append("')");
            }
            executeUpdate(sb.toString());
            boolean failed = false;
            try {
                executeUpdate("ALTER TABLE " + t
                        + " ADD COLUMN b int GENERATED ALWAYS AS (1 / (a - 200)) STORED BEFORE id");
            } catch (RuntimeException expected) {
                failed = true;
            }
            assertTrue("ADD BEFORE computed column must fail on division by zero", failed);
            assertEquals(400, count("SELECT COUNT(*) FROM " + t));
            assertEquals(1, count("SELECT MIN(id) FROM " + t));
            assertEquals(400, count("SELECT MAX(id) FROM " + t));
            assertEquals(400, count("SELECT COUNT(DISTINCT id) FROM " + t));
            assertEquals(400, count("SELECT COUNT(DISTINCT a) FROM " + t));
            assertEquals(80200, count("SELECT SUM(id) FROM " + t));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE id=400 AND a=400"));
            assertEquals(3, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME='"
                    + t + "'"));
            Table table = table(t);
            assertEquals(3, table.getColumns().length);
            List<Row> rows = rowsWithoutAlter(table);
            assertEquals(400, rows.size());
            for (Row row : rows) {
                assertEquals("rollback must restore the original physical layout", 3,
                        row.getColumns().length);
                assertEquals(row.getValue(0).getInt(), row.getValue(1).getInt());
                assertTrue(row.getValue(2).getString().startsWith("payload_"));
            }
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void addColumnCommitPreservesRowRolledBackByConcurrentTransaction() throws Exception {
        final String t = "R12B1_ADD_RB";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, a int)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,1),(2,2)");
        try (Connection c2 = getConnection(); Statement s2 = c2.createStatement()) {
            c2.setAutoCommit(false);
            s2.executeUpdate("UPDATE " + t + " SET a=22 WHERE id=2");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
            c2.rollback();
            c2.setAutoCommit(true);
            assertEquals(7, queryInt(s2, "SELECT x FROM " + t + " WHERE id=2"));
            assertEquals(2, queryInt(s2, "SELECT a FROM " + t + " WHERE id=2"));
            assertEquals(7, queryInt(s2, "SELECT x FROM " + t + " WHERE id=1"));
            assertEquals(2, count("SELECT COUNT(*) FROM " + t + " WHERE x=7"));
            Table table = table(t);
            for (Row row : rowsWithoutAlter(table)) {
                assertEquals("committed ADD must materialize every row", 3,
                        row.getColumns().length);
            }
            executeUpdate("INSERT INTO " + t + " VALUES(3,3,9)");
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE id=3 AND x=9"));
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void addColumnCommitPreservesConcurrentWriterCommittedRow() throws Exception {
        final String t = "R12B1_ADD_COMMIT";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, a int)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,1),(2,2)");
        try (Connection c2 = getConnection(); Statement s2 = c2.createStatement()) {
            c2.setAutoCommit(false);
            s2.executeUpdate("UPDATE " + t + " SET a=22 WHERE id=2");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
            c2.commit();
            c2.setAutoCommit(true);
            assertEquals(7, queryInt(s2, "SELECT x FROM " + t + " WHERE id=2"));
            assertEquals(22, queryInt(s2, "SELECT a FROM " + t + " WHERE id=2"));
            for (Row row : rowsWithoutAlter(table(t))) {
                assertEquals(3, row.getColumns().length);
            }
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void waitingStatementReplacementAfterLayoutChangePreservesPriorStatement()
            throws Exception {
        final String t = "R12B1_WAIT_REPLACE";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, a int)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,1),(2,2)");
        final AtomicReference<Throwable> waiterError = new AtomicReference<>();
        final AtomicInteger waiterUpdated = new AtomicInteger(-1);
        final CountDownLatch waiterStarted = new CountDownLatch(1);
        try (Connection c1 = getConnection(); Connection c2 = getConnection();
                Statement s1 = c1.createStatement()) {
            c1.setAutoCommit(false);
            c2.setAutoCommit(false);
            // c2 prior successful statement on the old layout
            try (Statement init2 = c2.createStatement()) {
                init2.executeUpdate("UPDATE " + t + " SET a=20 WHERE id=2");
            }
            s1.executeUpdate("UPDATE " + t + " SET a=10 WHERE id=1");
            final ServerSession waiterSession = (ServerSession) ((JdbcConnection) c2).getSession();
            Thread waiter = new Thread(() -> {
                try {
                    waiterStarted.countDown();
                    try (Statement s2 = c2.createStatement()) {
                        waiterUpdated.set(s2.executeUpdate(
                                "UPDATE " + t + " SET a=11 WHERE id=1"));
                    }
                } catch (Throwable e) {
                    waiterError.compareAndSet(null, e);
                }
            }, "r12b1-wait-replace");
            waiter.setDaemon(true);
            waiter.start();
            waiterStarted.await(5, TimeUnit.SECONDS);
            long deadline = System.currentTimeMillis() + 5000;
            while (waiter.isAlive() && System.currentTimeMillis() < deadline
                    && waiterSession.getStatus() != SessionStatus.WAITING) {
                Thread.sleep(5);
            }
            Thread.sleep(50);
            // Concurrent layout change while c2 waits on the row lock.
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
            c1.commit();
            c1.setAutoCommit(true);
            waiter.join(15000);
            assertFalse("waiting statement did not finish", waiter.isAlive());
            if (waiterError.get() != null) {
                throw new AssertionError("waiting statement failed: " + waiterError.get(),
                        waiterError.get());
            }
            assertEquals(1, waiterUpdated.get());
            c2.commit();
            c2.setAutoCommit(true);
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE id=1 AND a=11 AND x=7"));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE id=2 AND a=20 AND x=7"));
            assertEquals(2, count("SELECT COUNT(*) FROM " + t));
            for (Row row : rowsWithoutAlter(table(t))) {
                assertEquals("replacement must operate on repaired new-layout rows", 3,
                        row.getColumns().length);
            }
            assertEquals(0, table(t).getActiveLayoutLeases());
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void asyncIndexOperationsAreFlushedBeforeDropColumn() throws Exception {
        final String t = "R12B1_ASYNC_DROP";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int, b int)");
            executeUpdate("CREATE INDEX R12B1_ASYNC_DROP_IDX ON " + t + "(b)");
            StringBuilder sb = new StringBuilder("INSERT INTO " + t + " VALUES");
            for (int i = 1; i <= 1000; i++) {
                if (i > 1) {
                    sb.append(',');
                }
                sb.append('(').append(i).append(',').append(i * 10).append(',').append(i)
                        .append(')');
            }
            executeUpdate(sb.toString());
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN a");
            assertEquals(1000, count("SELECT COUNT(*) FROM " + t));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE b=500"));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE b=1"));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE b=1000"));
            executeUpdate("INSERT INTO " + t + " VALUES(1001,1001)");
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE b=1001"));
            assertEquals(1001, count("SELECT COUNT(*) FROM " + t));
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void rrSessionCanParseAlterTableCreatedAfterSnapshot() throws Exception {
        final String t = "R12B1_RR_PARSE";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        Connection rr = getConnection();
        Connection other = getConnection();
        Statement rrStmt = rr.createStatement();
        Statement otherStmt = other.createStatement();
        try {
            rrStmt.executeUpdate("SET TRANSACTION_ISOLATION_LEVEL 4");
            rr.setAutoCommit(false);
            // Materialize an RR snapshot before the table exists.
            assertEquals(1, queryInt(rrStmt, "SELECT 1"));
            otherStmt.executeUpdate("CREATE TABLE " + t + "(id int primary key, a int)");
            otherStmt.executeUpdate("INSERT INTO " + t + " VALUES(1,1)");
            // DDL parse must use the ForDdl view and see the table created
            // after this RR snapshot.
            rrStmt.executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
        } finally {
            try {
                rr.rollback();
                rr.setAutoCommit(true);
            } catch (Throwable ignore) {
            }
            try {
                rr.close();
            } catch (Throwable ignore) {
            }
            try {
                other.close();
            } catch (Throwable ignore) {
            }
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void createIndexThenDropColumnDoesNotWriteStaleKeys() throws Exception {
        final String t = "R12B1_CREATEIDX_DROP";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int, b int)");
            StringBuilder sb = new StringBuilder("INSERT INTO " + t + " VALUES");
            for (int i = 1; i <= 1000; i++) {
                if (i > 1) {
                    sb.append(',');
                }
                sb.append('(').append(i).append(',').append(i * 10).append(',').append(i)
                        .append(')');
            }
            executeUpdate(sb.toString());
            executeUpdate("CREATE INDEX R12B1_CREATEIDX_DROP_IDX ON " + t + "(b)");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN a");
            assertEquals(1000, count("SELECT COUNT(*) FROM " + t));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE b=500"));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE b=1"));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE b=1000"));
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void addColumnCommitHandlesConcurrentUncommittedInsert() throws Exception {
        final String t = "R12B1_ADD_INS";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, a int)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,1)");
        try (Connection c2 = getConnection(); Statement s2 = c2.createStatement()) {
            c2.setAutoCommit(false);
            s2.executeUpdate("INSERT INTO " + t + " VALUES(2,22)");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
            c2.commit();
            c2.setAutoCommit(true);
            assertEquals(1, queryInt(s2, "SELECT COUNT(*) FROM " + t + " WHERE id=2 AND a=22"));
            assertEquals(1, queryInt(s2, "SELECT COUNT(*) FROM " + t + " WHERE id=2 AND x=7"));
            assertEquals(1, queryInt(s2, "SELECT COUNT(*) FROM " + t + " WHERE id=1 AND x=7"));
            for (Row row : rowsWithoutAlter(table(t))) {
                assertEquals(3, row.getColumns().length);
            }
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void addColumnAtEndWithAsyncIndexAndConcurrentRollbackKeepsIndex() throws Exception {
        final String t = "R12B1_ADD_ASYNC_IDX";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, a int)");
        executeUpdate("CREATE INDEX R12B1_ADD_ASYNC_IDX_IDX ON " + t + "(a)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,10),(2,20)");
        try (Connection c2 = getConnection(); Statement s2 = c2.createStatement()) {
            c2.setAutoCommit(false);
            s2.executeUpdate("UPDATE " + t + " SET a=22 WHERE id=2");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
            c2.rollback();
            c2.setAutoCommit(true);
            assertEquals(1, queryInt(s2, "SELECT COUNT(*) FROM " + t + " WHERE a=10"));
            assertEquals(1, queryInt(s2, "SELECT COUNT(*) FROM " + t + " WHERE a=20"));
            assertEquals(2, queryInt(s2, "SELECT COUNT(*) FROM " + t + " WHERE x=7"));
            assertEquals(0, queryInt(s2, "SELECT COUNT(*) FROM " + t + " WHERE a=22"));
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
