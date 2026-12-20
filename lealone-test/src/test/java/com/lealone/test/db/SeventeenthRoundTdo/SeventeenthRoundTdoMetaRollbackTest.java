/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db.SeventeenthRoundTdo;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Collection;

import org.junit.Test;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.TransactionalDbObjects;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.test.db.DbObjectTestBase;
import com.lealone.transaction.Transaction;

/**
 * Round-17 TDO regressions:
 * - updateMeta must fail closed instead of resurrecting a dropped object's SYS
 *   metadata row while an RR snapshot still holds the old table object;
 * - ROLLBACK must execute transaction DDL rollback actions before destroying
 *   objects newly added by the rolled-back transaction (CREATE TABLE + ALTER
 *   in one transaction);
 * - long-lived session command/transaction tracking stays bounded and clears
 *   at transaction end;
 * - rollbackRetryAttempt surfaces DDL rollback action failures instead of
 *   dropping the thread-local error.
 */
public class SeventeenthRoundTdoMetaRollbackTest extends DbObjectTestBase {

    public SeventeenthRoundTdoMetaRollbackTest() {
        super("R17TdoMetaRollbackDb");
    }

    private void dropQuietly(String sql) {
        try {
            executeUpdate(sql);
        } catch (Throwable ignore) {
        }
    }

    private void closeQuietly(ServerSession s) {
        if (s != null) {
            try {
                if (!s.isAutoCommit())
                    s.rollback();
            } catch (Throwable ignore) {
            }
            try {
                s.setAutoCommit(true);
            } catch (Throwable ignore) {
            }
            try {
                s.close();
            } catch (Throwable ignore) {
            }
        }
    }

    private int countRows(String sql) {
        com.lealone.db.result.Result r = executeQuery(sql);
        try {
            return r.next() ? r.currentRow()[0].getInt() : -1;
        } finally {
            r.close();
        }
    }

    private int collectionSize(ServerSession s, String field) throws Exception {
        Field f = ServerSession.class.getDeclaredField(field);
        f.setAccessible(true);
        Object value = f.get(s);
        if (value instanceof Collection<?>)
            return ((Collection<?>) value).size();
        return ((java.util.Map<?, ?>) value).size();
    }

    private void setLong(ServerSession s, String field, long value) throws Exception {
        Field f = ServerSession.class.getDeclaredField(field);
        f.setAccessible(true);
        f.setLong(s, value);
    }

    @Test(timeout = 60000)
    public void droppedObjectMetaIsNotResurrectedAndCreateReusesIdSafely() throws Exception {
        String t = "R17_MR_T";
        String t2 = "R17_MR_NEW";
        dropQuietly("DROP TABLE IF EXISTS " + t2);
        dropQuietly("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,1)");
            Schema pub = db.findSchema(session, "PUBLIC");
            Table oldTable = pub.findTableOrView(session, t);
            assertNotNull(oldTable);
            int id = oldTable.getId();
            assertNotNull("meta row must exist before drop", db.findMeta(session, id));

            String url = getURL();
            try (Connection c2 = DriverManager.getConnection(url);
                    Statement st2 = c2.createStatement()) {
                c2.setAutoCommit(false);
                st2.executeUpdate("SET TRANSACTION_ISOLATION_LEVEL 4");
                try (ResultSet rs = st2.executeQuery("SELECT * FROM " + t)) {
                    assertTrue(rs.next());
                }
                executeUpdate("DROP TABLE " + t);
                assertFalse("old table stays alive for RR snapshot", oldTable.isInvalid());
                assertNull("DROP commits removal of SYS meta row", db.findMeta(session, id));

                // Direct stale updateMeta (e.g. analyzer/old DDL path) must never
                // recreate the dropped object's meta row.
                DbException err = null;
                try {
                    db.updateMeta(session, oldTable);
                } catch (DbException e) {
                    err = e;
                }
                assertNotNull("updateMeta on dropped object must fail", err);
                assertEquals(ErrorCode.TABLE_OR_VIEW_NOT_FOUND_1, err.getErrorCode());
                assertNull("dropped object meta must not be resurrected",
                        db.findMeta(session, id));

                c2.rollback();
            }
            long deadline = System.currentTimeMillis() + 3000;
            while (!oldTable.isInvalid() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            assertTrue("old table must invalidate after RR ends", oldTable.isInvalid());
            assertNull("no orphan meta row after RR ends", db.findMeta(session, id));

            executeUpdate("CREATE TABLE " + t2 + "(id int primary key)");
            Table newTable = schema.findTableOrView(session, t2);
            assertNotNull(newTable);
            if (newTable.getId() == id) {
                assertEquals("reused id must have exactly its new meta row", 1,
                        countRows("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE ID=" + id));
            }
            assertNotNull(db.findMeta(session, newTable.getId()));
            executeUpdate("INSERT INTO " + t2 + " VALUES(7)");
            assertEquals(1, countRows("SELECT COUNT(*) FROM " + t2));
        } finally {
            dropQuietly("DROP TABLE IF EXISTS " + t2);
            dropQuietly("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void createTableAndAlterSameTransactionRollsBackCleanly() throws Exception {
        String t = "R17_CR_T";
        String t2 = "R17_CR_T2";
        dropQuietly("DROP TABLE IF EXISTS " + t2);
        dropQuietly("DROP TABLE IF EXISTS " + t);
        ServerSession tx = createSession();
        try {
            tx.setAutoCommit(false);
            tx.setLockTimeout(1000);
            tx.executeUpdateLocal("CREATE TABLE " + t + "(a int)");
            tx.executeUpdateLocal("ALTER TABLE " + t + " ADD COLUMN b int DEFAULT 7");
            tx.executeUpdateLocal(
                    "ALTER TABLE " + t + " ADD CONSTRAINT R17_CR_CK CHECK (b > 0)");
            // Inline constraint + ALTER in the same transaction.
            tx.executeUpdateLocal(
                    "CREATE TABLE " + t2 + "(a int, b int, CONSTRAINT R17_CR_T2_CK CHECK (a > 0))");
            tx.executeUpdateLocal("ALTER TABLE " + t2 + " ADD COLUMN c int DEFAULT 3");
            // Must not fail on a closed/invalid newly-added table.
            tx.rollback();
            tx.setAutoCommit(true);
            assertNull("rolled-back CREATE TABLE must be gone", schema.findTableOrView(session, t));
            assertNull("rolled-back inline-constraint table must be gone",
                    schema.findTableOrView(session, t2));
            assertEquals(0, countRows("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME='"
                    + t + "'"));
            assertEquals(0, countRows("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME='"
                    + t2 + "'"));

            // Re-creating the same schema must work (no duplicate meta keys).
            executeUpdate("CREATE TABLE " + t + "(a int)");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN b int DEFAULT 7");
            executeUpdate("INSERT INTO " + t + "(a) VALUES(3)");
            assertEquals(7, countRows("SELECT b FROM " + t));
        } finally {
            closeQuietly(tx);
            dropQuietly("DROP TABLE IF EXISTS " + t2);
            dropQuietly("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void failedCommandAndRollbackTrackingIsBoundedAndCleared() throws Exception {
        String t = "R17_LONG_T";
        dropQuietly("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
        executeUpdate("ALTER TABLE " + t + " ADD CONSTRAINT R17_LONG_CK CHECK (v > 0)");
        ServerSession s = createSession();
        try {
            s.setAutoCommit(false);
            for (int i = 0; i < 1600; i++) {
                try {
                    s.executeUpdateLocal("INSERT INTO " + t + " VALUES(" + (i + 1) + ",-1)");
                    fail("check constraint must reject insert");
                } catch (DbException expected) {
                    assertEquals(ErrorCode.CHECK_CONSTRAINT_VIOLATED_1,
                            expected.getErrorCode());
                }
            }
            int failedSerials = collectionSize(s, "failedCommandSerials");
            assertTrue("failedCommandSerials must stay bounded, got " + failedSerials,
                    failedSerials > 0 && failedSerials <= 1024);
            s.rollback();
            s.setAutoCommit(true);
            assertEquals(0, collectionSize(s, "failedCommandSerials"));
            assertEquals(0, collectionSize(s, "rolledBackTransactions"));

            // Bounded transaction-rollback tracking within one session.
            Method markRolledBack = ServerSession.class.getDeclaredMethod(
                    "markTransactionRolledBack", Transaction.class);
            markRolledBack.setAccessible(true);
            for (int i = 0; i < 400; i++) {
                Transaction dummy = (Transaction) Proxy.newProxyInstance(
                        Transaction.class.getClassLoader(), new Class<?>[] { Transaction.class },
                        (proxy, method, args) -> {
                            Class<?> rt = method.getReturnType();
                            if (rt == boolean.class)
                                return Boolean.FALSE;
                            if (rt == int.class)
                                return Integer.valueOf(0);
                            if (rt == long.class)
                                return Long.valueOf(0L);
                            return null;
                        });
                markRolledBack.invoke(s, dummy);
            }
            int rolledBack = collectionSize(s, "rolledBackTransactions");
            assertTrue("rolledBackTransactions must stay bounded, got " + rolledBack,
                    rolledBack > 0 && rolledBack <= 256);

            // Real transaction end clears both tracking sets.
            s.setAutoCommit(false);
            s.executeUpdateLocal("INSERT INTO " + t + " VALUES(999,1)");
            s.rollback();
            s.setAutoCommit(true);
            assertEquals(0, collectionSize(s, "failedCommandSerials"));
            assertEquals(0, collectionSize(s, "rolledBackTransactions"));
        } finally {
            closeQuietly(s);
            dropQuietly("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test(timeout = 60000)
    public void rollbackRetryAttemptSurfacesDdlActionError() throws Exception {
        String t = "R17_RETRY_T";
        dropQuietly("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key)");
        ServerSession s = createSession();
        try {
            s.setAutoCommit(false);
            s.getTransaction();
            Table table = schema.findTableOrView(session, t);
            assertNotNull(table);
            db.addTransactionAction(s, table.getDdlLock(), () -> {
                throw DbException.get(ErrorCode.GENERAL_ERROR_1, "R17 retry ddl action failed");
            }, null);
            setLong(s, "currentCommandInPlaceSequence", 0L);
            setLong(s, "currentCommandTdoSequence", TransactionalDbObjects.getChangeSequence());
            DbException caught = null;
            try {
                s.rollbackRetryAttempt();
            } catch (DbException e) {
                caught = e;
            }
            assertNotNull("rollbackRetryAttempt must surface DDL rollback action error", caught);
            assertTrue(caught.getMessage().contains("R17 retry ddl action failed"));
        } finally {
            closeQuietly(s);
            dropQuietly("DROP TABLE IF EXISTS " + t);
        }
    }
}
