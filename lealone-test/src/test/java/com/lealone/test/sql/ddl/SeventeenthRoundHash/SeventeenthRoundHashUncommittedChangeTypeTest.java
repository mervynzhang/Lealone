/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.SeventeenthRoundHash;

import java.sql.Connection;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.table.Table;
import com.lealone.db.value.ValueInt;
import com.lealone.db.value.ValueString;

/**
 * Round-17 hash index Critical regressions: a concurrent uncommitted
 * UPDATE/DELETE in another transaction must never be treated as the DDL
 * owner's overlay. CHANGE TYPE either fails closed with a retryable
 * LOCK_TIMEOUT or rejects the real committed duplicate with DUPLICATE_KEY,
 * and never drops a committed unique index row.
 */
public class SeventeenthRoundHashUncommittedChangeTypeTest extends SeventeenthRoundHashTestSupport {

    private boolean isRetryOrDuplicate(Throwable e) {
        int code = errorCodeOf(e);
        return code == ErrorCode.LOCK_TIMEOUT_1 || code == ErrorCode.DUPLICATE_KEY_1;
    }

    private void assertUniqueOldLayoutIntact(String t, int expectedRows) throws Exception {
        Table tbl = table(t);
        assertNull("CHANGE TYPE failure must not mark layout unavailable",
                tbl.getLayoutUnavailableError());
        assertEquals("failed CHANGE TYPE must restore old layout version", 0, tbl.getVersion());
        HashIndex<?> idx = findHashIndex(tbl);
        assertNotNull(idx);
        assertEquals("row count", expectedRows, count("SELECT COUNT(*) FROM " + t));
        assertUniqueTableConsistent(t, idx);
    }

    @Test
    public void uniqueChangeTypeUncommittedUpdateNeverDropsCommittedRow() throws Exception {
        for (int round = 0; round < 3; round++) {
            String t = "R17H_UPD_" + round;
            cleanup(t);
            Connection cDdl = null;
            Connection c2 = null;
            try {
                executeUpdate("SET QUERY_CACHE_SIZE 0");
                executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(20) NOT NULL)");
                executeUpdate("INSERT INTO " + t + " VALUES(1,'1'),(2,'01')");
                executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
                Table tbl = table(t);
                HashIndex<?> idx = findHashIndex(tbl);
                assertNotNull(idx);
                waitBuildDone(idx, 10000);

                // Control: without a concurrent writer the committed key
                // collision ('1' and '01' both convert to INT 1) is rejected.
                assertSqlFails("ALTER TABLE " + t + " ALTER COLUMN a INT",
                        ErrorCode.DUPLICATE_KEY_1);
                assertUniqueOldLayoutIntact(t, 2);

                c2 = getConnection();
                c2.setAutoCommit(false);
                try (Statement s = c2.createStatement()) {
                    s.executeUpdate("UPDATE " + t + " SET a='2' WHERE id=1");
                }

                final Connection ddl = cDdl = getConnection();
                Throwable alterErr = null;
                try (Statement s = ddl.createStatement()) {
                    s.execute("SET AUTOCOMMIT TRUE");
                    s.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
                } catch (Throwable e) {
                    alterErr = e;
                }
                assertNotNull("uncommitted UPDATE must not let CHANGE TYPE drop a committed row",
                        alterErr);
                assertTrue("ALTER must fail with retryable LOCK_TIMEOUT or DUPLICATE_KEY, got "
                        + alterErr, isRetryOrDuplicate(alterErr));
                assertUniqueOldLayoutIntact(t, 2);
                idx = findHashIndex(table(t));
                assertTrue("committed key '1' must remain indexed",
                        rawRows(idx).containsKey(ValueString.get("1")));
                assertTrue("committed key '01' must remain indexed",
                        rawRows(idx).containsKey(ValueString.get("01")));
                assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a='1'"));
                assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a='01'"));
                assertEquals("1", String.valueOf(queryObject("SELECT a FROM " + t + " WHERE id=1")));
                assertEquals("01",
                        String.valueOf(queryObject("SELECT a FROM " + t + " WHERE id=2")));

                boolean commitC2 = (round % 2 == 1);
                if (commitC2) {
                    c2.commit();
                } else {
                    c2.rollback();
                }
                c2.setAutoCommit(true);

                if (commitC2) {
                    // c2 committed a=2, so the collision disappears and the
                    // retried CHANGE TYPE must succeed and keep every row.
                    executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
                    tbl = table(t);
                    idx = findHashIndex(tbl);
                    assertEquals(1, tbl.getVersion());
                    assertEquals(2, count("SELECT COUNT(*) FROM " + t));
                    assertUniqueTableConsistent(t, idx);
                    assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=2"));
                    assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=1"));
                    assertEquals(2, count("SELECT COUNT(DISTINCT a) FROM " + t));
                    assertSqlFails("INSERT INTO " + t + " VALUES(9,2)",
                            ErrorCode.DUPLICATE_KEY_1);
                    assertSqlFails("INSERT INTO " + t + " VALUES(9,1)",
                            ErrorCode.DUPLICATE_KEY_1);
                } else {
                    // c2 rolled back a='1'. The retried CHANGE TYPE must now
                    // reject the real committed duplicate, and the unique hash
                    // index must still cover both rows.
                    assertSqlFails("ALTER TABLE " + t + " ALTER COLUMN a INT",
                            ErrorCode.DUPLICATE_KEY_1);
                    assertUniqueOldLayoutIntact(t, 2);
                    executeUpdate("DELETE FROM " + t + " WHERE id=1");
                    executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
                    tbl = table(t);
                    idx = findHashIndex(tbl);
                    assertEquals(1, tbl.getVersion());
                    assertEquals(1, count("SELECT COUNT(*) FROM " + t));
                    assertUniqueTableConsistent(t, idx);
                    assertEquals("1",
                            String.valueOf(queryObject("SELECT a FROM " + t + " WHERE id=2")));
                    assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=1"));
                    assertSqlFails("INSERT INTO " + t + " VALUES(9,1)",
                            ErrorCode.DUPLICATE_KEY_1);
                    executeUpdate("INSERT INTO " + t + " VALUES(9,2)");
                    assertEquals(2, count("SELECT COUNT(*) FROM " + t));
                    assertUniqueTableConsistent(t, idx);
                }
            } finally {
                closeQuietly(cDdl);
                closeQuietly(c2);
                cleanup(t);
            }
        }
    }

    @Test
    public void uniqueChangeTypeUncommittedDeleteNeverDropsCommittedRow() throws Exception {
        for (int round = 0; round < 2; round++) {
            String t = "R17H_DEL_" + round;
            cleanup(t);
            Connection cDdl = null;
            Connection c2 = null;
            try {
                executeUpdate("SET QUERY_CACHE_SIZE 0");
                executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(20) NOT NULL)");
                executeUpdate("INSERT INTO " + t + " VALUES(1,'1'),(2,'01')");
                executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(a)");
                Table tbl = table(t);
                HashIndex<?> idx = findHashIndex(tbl);
                assertNotNull(idx);
                waitBuildDone(idx, 10000);

                c2 = getConnection();
                c2.setAutoCommit(false);
                try (Statement s = c2.createStatement()) {
                    s.executeUpdate("DELETE FROM " + t + " WHERE id=1");
                }

                final Connection ddl = cDdl = getConnection();
                Throwable alterErr = null;
                try (Statement s = ddl.createStatement()) {
                    s.execute("SET AUTOCOMMIT TRUE");
                    s.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
                } catch (Throwable e) {
                    alterErr = e;
                }
                assertNotNull("uncommitted DELETE must not let CHANGE TYPE drop a committed row",
                        alterErr);
                assertTrue("ALTER must fail with retryable LOCK_TIMEOUT or DUPLICATE_KEY, got "
                        + alterErr, isRetryOrDuplicate(alterErr));
                assertUniqueOldLayoutIntact(t, 2);
                assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a='1'"));
                assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a='01'"));

                boolean commitC2 = (round == 1);
                if (commitC2) {
                    c2.commit();
                } else {
                    c2.rollback();
                }
                c2.setAutoCommit(true);

                if (commitC2) {
                    // c2 committed the delete; retried CHANGE TYPE sees one
                    // committed row and keeps its exact old value.
                    executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
                    tbl = table(t);
                    idx = findHashIndex(tbl);
                    assertEquals(1, tbl.getVersion());
                    assertEquals(1, count("SELECT COUNT(*) FROM " + t));
                    assertUniqueTableConsistent(t, idx);
                    assertEquals(0, count("SELECT COUNT(*) FROM " + t + " WHERE id=1"));
                    assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=1"));
                } else {
                    // c2 rolled back; both committed rows collide under INT.
                    assertSqlFails("ALTER TABLE " + t + " ALTER COLUMN a INT",
                            ErrorCode.DUPLICATE_KEY_1);
                    assertUniqueOldLayoutIntact(t, 2);
                    assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a='1'"));
                    assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a='01'"));
                    executeUpdate("DELETE FROM " + t + " WHERE id=2");
                    executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
                    tbl = table(t);
                    idx = findHashIndex(tbl);
                    assertEquals(1, count("SELECT COUNT(*) FROM " + t));
                    assertUniqueTableConsistent(t, idx);
                    assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=1"));
                }
            } finally {
                closeQuietly(cDdl);
                closeQuietly(c2);
                cleanup(t);
            }
        }
    }

    @Test
    public void nonUniqueChangeTypeUncommittedUpdateUsesCommittedBaseKey() throws Exception {
        for (int round = 0; round < 2; round++) {
            String t = "R17H_NU_" + round;
            cleanup(t);
            Connection cDdl = null;
            Connection c2 = null;
            try {
                executeUpdate("SET QUERY_CACHE_SIZE 0");
                executeUpdate("CREATE TABLE " + t + "(id int primary key, a varchar(20) NOT NULL)");
                executeUpdate("INSERT INTO " + t + " VALUES(1,'01'),(2,'2')");
                executeUpdate("CREATE HASH INDEX " + t + "_N ON " + t + "(a)");
                Table tbl = table(t);
                HashIndex<?> idx = findHashIndex(tbl);
                assertNotNull(idx);
                waitBuildDone(idx, 10000);

                c2 = getConnection();
                c2.setAutoCommit(false);
                try (Statement s = c2.createStatement()) {
                    s.executeUpdate("UPDATE " + t + " SET a='09' WHERE id=1");
                }
                final Connection ddl = cDdl = getConnection();
                try (Statement s = ddl.createStatement()) {
                    s.execute("SET AUTOCOMMIT TRUE");
                    s.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN a INT");
                }
                // Non-unique forward rekey must keep the committed base key
                // conversion (01 -> INT 1) and transform c2's uncommitted
                // overlay (INT 1 remove, INT 9 add) instead of trusting the
                // uncommitted scan value 9 for the base entry.
                tbl = table(t);
                idx = findHashIndex(tbl);
                assertEquals(1, tbl.getVersion());
                assertHashIndexBijection(t, idx, false, 2);
                assertTrue("committed base key must convert to INT 1",
                        rawRows(idx).containsKey(ValueInt.get(1)));
                assertTrue(rawRows(idx).containsKey(ValueInt.get(2)));
                assertNull("uncommitted scan value must not become a base key",
                        rawRows(idx).get(ValueInt.get(9)));

                boolean commitC2 = round == 1;
                if (commitC2) {
                    c2.commit();
                } else {
                    c2.rollback();
                }
                c2.setAutoCommit(true);
                tbl = table(t);
                idx = findHashIndex(tbl);
                assertEquals(2, count("SELECT COUNT(*) FROM " + t));
                assertHashIndexBijection(t, idx, false, 2);
                if (commitC2) {
                    assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=9"));
                    assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=2"));
                    assertTrue(rawRows(idx).containsKey(ValueInt.get(9)));
                    assertNull("old base key 1 must be moved to 9", rawRows(idx).get(ValueInt.get(1)));
                } else {
                    assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=1"));
                    assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE a=2"));
                    assertTrue(rawRows(idx).containsKey(ValueInt.get(1)));
                }
            } finally {
                closeQuietly(cDdl);
                closeQuietly(c2);
                cleanup(t);
            }
        }
    }

    @Test
    public void uniqueChangeTypeSameTargetActiveWriterCommitKeepsIndexRow() throws Exception {
        String t = "R17H_SAME";
        cleanup(t);
        Connection cDdl = null;
        Connection c2 = null;
        try {
            executeUpdate("SET QUERY_CACHE_SIZE 0");
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(20) NOT NULL)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'1'),(2,'2')");
            executeUpdate("CREATE UNIQUE HASH INDEX " + t + "_U ON " + t + "(s)");
            Table tbl = table(t);
            HashIndex<?> idx = findHashIndex(tbl);
            assertNotNull(idx);
            waitBuildDone(idx, 10000);

            c2 = getConnection();
            c2.setAutoCommit(false);
            try (Statement s = c2.createStatement()) {
                // '1' and '01' both convert to INT 1, so the forward CHANGE
                // TYPE is safe and may publish while c2 is still active.
                s.executeUpdate("UPDATE " + t + " SET s='01' WHERE id=1");
            }
            final Connection ddl = cDdl = getConnection();
            try (Statement s = ddl.createStatement()) {
                s.execute("SET AUTOCOMMIT TRUE");
                s.executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            }
            tbl = table(t);
            idx = findHashIndex(tbl);
            assertEquals(1, tbl.getVersion());
            assertHashIndexBijection(t, idx, true, 2);

            c2.commit();
            c2.setAutoCommit(true);
            tbl = table(t);
            idx = findHashIndex(tbl);
            assertEquals(2, count("SELECT COUNT(*) FROM " + t));
            assertHashIndexBijection(t, idx, true, 2);
            assertEquals(2, count("SELECT COUNT(DISTINCT s) FROM " + t));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE s=1"));
            assertEquals(1, count("SELECT COUNT(*) FROM " + t + " WHERE s=2"));
            assertSqlFails("INSERT INTO " + t + " VALUES(9,1)", ErrorCode.DUPLICATE_KEY_1);
            assertSqlFails("INSERT INTO " + t + " VALUES(9,2)", ErrorCode.DUPLICATE_KEY_1);
        } finally {
            closeQuietly(cDdl);
            closeQuietly(c2);
            cleanup(t);
        }
    }
}
