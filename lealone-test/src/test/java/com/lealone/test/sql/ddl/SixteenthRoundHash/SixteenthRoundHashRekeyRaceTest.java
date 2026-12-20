/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.SixteenthRoundHash;

import java.sql.Connection;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;

/**
 * Round-16 hash index Critical regression: a hash-only writer that commits and
 * publishes during the CHANGE TYPE scan must not be silently dropped from the
 * rekeyed base map. The rekey fails closed (retryable lock timeout) instead of
 * keeping one colliding row and dropping the other, and the retry either
 * rejects the real duplicate or rekeys successfully when no conflict exists.
 */
public class SixteenthRoundHashRekeyRaceTest extends SixteenthRoundHashTestSupport {

    private static final int FILLERS = 30000;

    private void waitForPublish(Table table, Thread ddl, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (table.getVersion() == 0 && ddl.isAlive()
                && System.currentTimeMillis() < deadline) {
            Thread.yield();
        }
    }

    private void assertOldLayoutRow(Connection c, String t, int id, String expected) throws Exception {
        try (Statement s = c.createStatement();
                java.sql.ResultSet rs = s.executeQuery(
                        "SELECT a FROM " + t + " WHERE id=" + id)) {
            assertTrue("missing row id=" + id, rs.next());
            Object v = rs.getObject(1);
            assertEquals("unexpected value for id=" + id, expected, String.valueOf(v));
        }
    }

    private void assertIntLayoutRow(String t, int id, int expected) {
        assertEquals("unexpected row value for id=" + id, 1,
                count("SELECT COUNT(*) FROM " + t + " WHERE id=" + id + " AND a=" + expected));
    }

    private String buildFillerValues(String t, String firstRow, int fillerStart, int fillerValueBase) {
        StringBuilder sb = new StringBuilder("INSERT INTO ").append(t).append(" VALUES")
                .append(firstRow);
        for (int i = fillerStart; i <= FILLERS; i++) {
            sb.append(",(").append(i).append(",'").append(fillerValueBase + i).append("')");
        }
        return sb.toString();
    }

    @Test
    public void collisionCommitDuringRekeyFailsClosedAndRetryRejectsDuplicate() throws Exception {
        for (int round = 0; round < 3; round++) {
            String t = "R16H_COLL_" + round;
            cleanup(t);
            Connection c1 = null;
            Connection c2 = null;
            try {
                executeUpdate("SET QUERY_CACHE_SIZE 0");
                executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(20) NOT NULL)");
                // id=2 '0020' and the racing insert id=-1 '20' both convert to
                // INT 20. Fillers make the scan long enough to commit inside.
                executeUpdate(buildFillerValues(t, "(2,'0020'),(1,'1')", 3, 100000));
                executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
                Table table = table(t);
                HashIndex<?> idx = findHashIndex(table);
                assertNotNull(idx);
                waitBuildDone(idx, 10000);

                c1 = getConnection();
                ServerSession s1 = disableRedoLog(c1);
                c1.setAutoCommit(false);
                try (Statement s = c1.createStatement()) {
                    s.executeUpdate("INSERT INTO " + t + " VALUES(-1,'20')");
                }

                final Connection ddlConn = c2 = getConnection();
                final AtomicReference<Throwable> alterErr = new AtomicReference<>();
                Thread ddl = new Thread(() -> {
                    try (Statement s = ddlConn.createStatement()) {
                        s.execute("SET AUTOCOMMIT TRUE");
                        s.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
                    } catch (Throwable e) {
                        alterErr.set(e);
                    }
                }, "r16-coll-ddl-" + round);
                ddl.setDaemon(true);
                ddl.start();
                waitForPublish(table, ddl, 10000);
                assertTrue("version did not advance before DDL timeout", table.getVersion() != 0
                        || !ddl.isAlive());
                if (table.getVersion() != 0) {
                    Thread.sleep(5);
                }
                Throwable commitErr = null;
                try {
                    s1.commit();
                } catch (Throwable e) {
                    commitErr = e;
                }
                ddl.join(20000);
                assertFalse("ddl thread stuck in round " + round, ddl.isAlive());

                if (commitErr == null) {
                    // The racing insert committed. The rekey must not silently
                    // drop either colliding committed row.
                    assertNotNull("ALTER must fail when committed rows collide", alterErr.get());
                    assertEquals("ALTER must fail closed with retryable LOCK_TIMEOUT",
                            ErrorCode.LOCK_TIMEOUT_1, errorCodeOf(alterErr.get()));
                    assertEquals("failed ALTER must restore old layout version", 0,
                            table.getVersion());
                    table = table(t);
                    idx = findHashIndex(table);
                    assertEquals("all committed rows must be preserved", FILLERS + 1,
                            count("SELECT COUNT(*) FROM " + t));
                    assertUniqueTableConsistent(t, idx);
                    assertOldLayoutRow(ddlConn, t, -1, "20");
                    assertOldLayoutRow(ddlConn, t, 2, "0020");
                    assertSqlFails("INSERT INTO " + t + " VALUES(" + (FILLERS + 1) + ",'20')",
                            ErrorCode.DUPLICATE_KEY_1);
                    assertSqlFails("INSERT INTO " + t + " VALUES(" + (FILLERS + 1) + ",'0020')",
                            ErrorCode.DUPLICATE_KEY_1);

                    // Retrying the same CHANGE TYPE now sees both committed
                    // rows and must reject the real duplicate conversion.
                    assertSqlFails("ALTER TABLE " + t + " ALTER COLUMN a INT",
                            ErrorCode.DUPLICATE_KEY_1);
                    assertEquals("duplicate retry must keep old layout", 0, table.getVersion());
                    table = table(t);
                    idx = findHashIndex(table);
                    assertEquals(FILLERS + 1, count("SELECT COUNT(*) FROM " + t));
                    assertUniqueTableConsistent(t, idx);

                    // Removing one of the colliding rows makes the retried
                    // CHANGE TYPE succeed and preserve every remaining mapping.
                    executeUpdate("DELETE FROM " + t + " WHERE id=-1");
                    executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
                    assertEquals(1, table(t).getVersion());
                    table = table(t);
                    idx = findHashIndex(table);
                    assertEquals(FILLERS, count("SELECT COUNT(*) FROM " + t));
                    assertUniqueTableConsistent(t, idx);
                    assertIntLayoutRow(t, 2, 20);
                    assertEquals("deleted colliding row must be gone", 0,
                            count("SELECT COUNT(*) FROM " + t + " WHERE id=-1"));
                    assertEquals("a=20 lookup after retry", 1,
                            count("SELECT COUNT(*) FROM " + t + " WHERE a=20"));
                    assertSqlFails("INSERT INTO " + t + " VALUES(" + (FILLERS + 1) + ",20)",
                            ErrorCode.DUPLICATE_KEY_1);
                    executeUpdate("INSERT INTO " + t + " VALUES(" + (FILLERS + 1) + ",999999)");
                    assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=999999"));
                } else {
                    // The racing insert failed (rolled back / duplicate). Either
                    // the DDL failed closed too or it rekeyed without that row.
                    table = table(t);
                    idx = findHashIndex(table);
                    assertEquals("id=-1 must not be present", 0,
                            count("SELECT COUNT(*) FROM " + t + " WHERE id=-1"));
                    if (alterErr.get() == null) {
                        assertEquals("ALTER succeeded without racing row", 1, table.getVersion());
                        assertEquals(FILLERS, count("SELECT COUNT(*) FROM " + t));
                        assertUniqueTableConsistent(t, idx);
                        assertIntLayoutRow(t, 2, 20);
                        assertIntLayoutRow(t, 1, 1);
                        assertSqlFails("INSERT INTO " + t + " VALUES(" + (FILLERS + 1) + ",20)",
                                ErrorCode.DUPLICATE_KEY_1);
                    } else {
                        assertEquals(0, table.getVersion());
                        assertEquals(FILLERS, count("SELECT COUNT(*) FROM " + t));
                        assertUniqueTableConsistent(t, idx);
                        assertOldLayoutRow(ddlConn, t, 2, "0020");
                        executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
                        table = table(t);
                        idx = findHashIndex(table);
                        assertEquals(FILLERS, count("SELECT COUNT(*) FROM " + t));
                        assertUniqueTableConsistent(t, idx);
                        assertIntLayoutRow(t, 2, 20);
                    }
                }
            } finally {
                close(c1);
                close(c2);
                cleanup(t);
            }
        }
    }

    @Test
    public void updateCommitDuringRekeyFailsClosedAndRetryPreservesUpdate() throws Exception {
        for (int round = 0; round < 3; round++) {
            String t = "R16H_UPD_" + round;
            cleanup(t);
            Connection c1 = null;
            Connection c2 = null;
            try {
                executeUpdate("SET QUERY_CACHE_SIZE 0");
                executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(20) NOT NULL)");
                executeUpdate(buildFillerValues(t, "(1,'1')", 2, 100000));
                executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
                Table table = table(t);
                HashIndex<?> idx = findHashIndex(table);
                assertNotNull(idx);
                waitBuildDone(idx, 10000);

                c1 = getConnection();
                ServerSession s1 = disableRedoLog(c1);
                c1.setAutoCommit(false);
                try (Statement s = c1.createStatement()) {
                    s.executeUpdate("UPDATE " + t + " SET a='2' WHERE id=1");
                }

                final Connection ddlConn = c2 = getConnection();
                final AtomicReference<Throwable> alterErr = new AtomicReference<>();
                Thread ddl = new Thread(() -> {
                    try (Statement s = ddlConn.createStatement()) {
                        s.execute("SET AUTOCOMMIT TRUE");
                        s.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
                    } catch (Throwable e) {
                        alterErr.set(e);
                    }
                }, "r16-upd-ddl-" + round);
                ddl.setDaemon(true);
                ddl.start();
                waitForPublish(table, ddl, 10000);
                assertTrue(table.getVersion() != 0 || !ddl.isAlive());
                if (table.getVersion() != 0) {
                    Thread.sleep(2);
                }
                Throwable commitErr = null;
                try {
                    s1.commit();
                } catch (Throwable e) {
                    commitErr = e;
                }
                ddl.join(20000);
                assertFalse("ddl thread stuck in round " + round, ddl.isAlive());

                boolean commitOk = commitErr == null;
                if (alterErr.get() != null) {
                    if (commitOk) {
                        assertEquals("scan-stale ALTER must fail closed with LOCK_TIMEOUT",
                                ErrorCode.LOCK_TIMEOUT_1, errorCodeOf(alterErr.get()));
                    }
                    assertEquals("failed ALTER must restore old layout", 0, table.getVersion());
                    table = table(t);
                    idx = findHashIndex(table);
                    assertUniqueTableConsistent(t, idx);
                    assertEquals(FILLERS, count("SELECT COUNT(*) FROM " + t));
                    assertOldLayoutRow(ddlConn, t, 1, commitOk ? "2" : "1");
                    assertSqlFails("INSERT INTO " + t + " VALUES(" + (FILLERS + 1) + ",'"
                            + (commitOk ? "2" : "1") + "')", ErrorCode.DUPLICATE_KEY_1);

                    // Retry must succeed and keep the committed update.
                    executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
                    table = table(t);
                    idx = findHashIndex(table);
                    assertEquals(1, table.getVersion());
                    assertUniqueTableConsistent(t, idx);
                    int expected = commitOk ? 2 : 1;
                    assertIntLayoutRow(t, 1, expected);
                    assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=" + expected));
                    assertEquals(0, count("SELECT COUNT(*) FROM " + t + " WHERE a="
                            + (commitOk ? 1 : 2)));
                    assertSqlFails("INSERT INTO " + t + " VALUES(" + (FILLERS + 1) + "," + expected
                            + ")", ErrorCode.DUPLICATE_KEY_1);
                    executeUpdate("INSERT INTO " + t + " VALUES(" + (FILLERS + 1) + ",888888)");
                    assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=888888"));
                } else {
                    table = table(t);
                    idx = findHashIndex(table);
                    assertEquals(1, table.getVersion());
                    assertUniqueTableConsistent(t, idx);
                    assertEquals(FILLERS, count("SELECT COUNT(*) FROM " + t));
                    int expected = commitOk ? 2 : 1;
                    assertIntLayoutRow(t, 1, expected);
                    assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=" + expected));
                    assertEquals(0, count("SELECT COUNT(*) FROM " + t + " WHERE a="
                            + (commitOk ? 1 : 2)));
                    assertSqlFails("INSERT INTO " + t + " VALUES(" + (FILLERS + 1) + "," + expected
                            + ")", ErrorCode.DUPLICATE_KEY_1);
                }
            } finally {
                close(c1);
                close(c2);
                cleanup(t);
            }
        }
    }

    private void close(Connection c) {
        if (c != null) {
            try {
                c.setAutoCommit(true);
            } catch (Throwable ignore) {
            }
            try {
                c.close();
            } catch (Throwable ignore) {
            }
        }
    }
}
