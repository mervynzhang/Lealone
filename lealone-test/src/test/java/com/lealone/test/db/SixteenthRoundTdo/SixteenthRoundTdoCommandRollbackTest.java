/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db.SixteenthRoundTdo;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.Database;
import com.lealone.db.DbObject;
import com.lealone.db.DbObjectType;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.auth.Right;
import com.lealone.db.auth.Role;
import com.lealone.db.auth.User;
import com.lealone.db.constraint.ConstraintCheck;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.TableAlterHistory;
import com.lealone.db.table.Table;
import com.lealone.db.table.TableView;
import com.lealone.test.db.DbObjectTestBase;

/**
 * Round-16 TDO/DDL command-level rollback regressions: failed statements that
 * reuse locks held by earlier successful commands must restore TDO maps,
 * in-memory DDL fields and object ids before commit; nested child statements
 * must not leak parent-lock records; transaction rollback must apply
 * cross-lock in-place snapshots in global reverse sequence order.
 */
public class SixteenthRoundTdoCommandRollbackTest extends DbObjectTestBase {

    public SixteenthRoundTdoCommandRollbackTest() {
        super("R16TdoCmdRollbackDb");
    }

    private ServerSession newSession() {
        return createSession();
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

    private void dropQuietly(String sql) {
        try {
            executeUpdate(sql);
        } catch (Throwable ignore) {
        }
    }

    private String metaSql(ServerSession s, int id) {
        return db.findMeta(s, id) == null ? null : db.findMeta(s, id).getValue(2).getString();
    }

    private String metaSql(int id) {
        return metaSql(session, id);
    }

    private static void expectLockTimeout(String what, Runnable action) {
        try {
            action.run();
            fail(what);
        } catch (DbException e) {
            assertEquals(what + " must fail with lock timeout, got: " + e,
                    ErrorCode.LOCK_TIMEOUT_1, e.getErrorCode());
        }
    }

    private void lockMetaRow(ServerSession blocker, DbObject obj) {
        blocker.setAutoCommit(false);
        blocker.getTransaction();
        db.updateMeta(blocker, obj);
    }

    @SuppressWarnings("unchecked")
    private Map<Integer, Object> objectIdOwners() throws Exception {
        Field f = Database.class.getDeclaredField("objectIdOwners");
        f.setAccessible(true);
        return (Map<Integer, Object>) f.get(db);
    }

    private HashSet<Integer> enabledIds() throws Exception {
        Field f = Database.class.getDeclaredField("objectIds");
        f.setAccessible(true);
        Object bit = f.get(db);
        java.lang.reflect.Method get = bit.getClass().getMethod("get", int.class);
        HashSet<Integer> ids = new HashSet<>();
        for (int i = 0; i < 4096; i++) {
            if (Boolean.TRUE.equals(get.invoke(bit, i))) {
                ids.add(i);
            }
        }
        return ids;
    }

    @Test
    public void reusedLockFailedRenameDoesNotCommitTdoOrName() {
        String t1 = "R16CR_T1";
        String t2 = "R16CR_T2";
        String t2n = "R16CR_T2N";
        dropQuietly("DROP TABLE IF EXISTS " + t2n);
        dropQuietly("DROP TABLE IF EXISTS " + t2);
        dropQuietly("DROP TABLE IF EXISTS " + t1);
        executeUpdate("CREATE TABLE " + t1 + "(id int)");
        executeUpdate("CREATE TABLE " + t2 + "(id int)");
        Table table2 = schema.findTableOrView(session, t2);
        assertNotNull(table2);
        String oldMeta = metaSql(table2.getId());
        assertNotNull(oldMeta);

        ServerSession tx = newSession();
        ServerSession blocker = newSession();
        try {
            tx.setAutoCommit(false);
            tx.setLockTimeout(200);
            blocker.setAutoCommit(false);
            // tx成功语句持有 TABLE_OR_VIEW schema锁
            tx.executeUpdateLocal("ALTER TABLE " + t1 + " ADD COLUMN extra int");
            // blocker持有t2 meta行锁(不占TABLE_OR_VIEW锁)
            blocker.executeUpdateLocal("COMMENT ON TABLE " + t2 + " IS 'blocked'");
            expectLockTimeout("RENAME on blocked table meta must fail",
                    () -> tx.executeUpdateLocal("ALTER TABLE " + t2 + " RENAME TO " + t2n));
            assertEquals("failed RENAME must restore table name immediately", t2,
                    table2.getName());
            assertTrue("failed RENAME must restore schema TDO map old key",
                    schema.findTableOrViewForDdl(tx, t2) == table2);
            assertNull("failed RENAME must not leave new key in schema TDO map",
                    schema.findTableOrViewForDdl(tx, t2n));

            tx.executeUpdateLocal("ALTER TABLE " + t1 + " ADD COLUMN extra2 int");
            tx.commit();
            tx.setAutoCommit(true);
            assertEquals("failed RENAME must not be committed", t2, table2.getName());
            assertTrue(schema.findTableOrView(session, t2) == table2);
            assertNull(schema.findTableOrView(session, t2n));
            assertEquals("committed meta must keep old table name", oldMeta,
                    metaSql(table2.getId()));
            assertFalse(metaSql(table2.getId()).contains(t2n));
        } finally {
            closeQuietly(blocker);
            closeQuietly(tx);
            dropQuietly("DROP TABLE IF EXISTS " + t2n);
            dropQuietly("DROP TABLE IF EXISTS " + t2);
            dropQuietly("DROP TABLE IF EXISTS " + t1);
        }
    }

    @Test
    public void createRoleThenFailedUserRenameCommitsConsistently() {
        String user = "R16CR_U";
        String un = "R16CR_UN";
        String r1 = "R16CR_R1";
        String r2 = "R16CR_R2";
        String r3 = "R16CR_R3";
        dropQuietly("DROP ROLE IF EXISTS " + r3);
        dropQuietly("DROP ROLE IF EXISTS " + r2);
        dropQuietly("DROP ROLE IF EXISTS " + r1);
        dropQuietly("DROP USER IF EXISTS " + un);
        dropQuietly("DROP USER IF EXISTS " + user);
        executeUpdate("CREATE USER " + user + " PASSWORD 'p1'");
        executeUpdate("CREATE ROLE " + r1);
        User userObj = db.findUser(session, user);
        assertNotNull(userObj);
        String oldMeta = metaSql(userObj.getId());
        assertNotNull(oldMeta);

        ServerSession tx = newSession();
        ServerSession blocker = newSession();
        try {
            tx.setAutoCommit(false);
            tx.setLockTimeout(200);
            blocker.setAutoCommit(false);
            // tx成功语句持有AUTH锁
            tx.executeUpdateLocal("CREATE ROLE " + r2);
            // blocker持有user meta行锁(不占AUTH锁)
            blocker.executeUpdateLocal("COMMENT ON USER " + user + " IS 'blocked'");
            expectLockTimeout("ALTER USER RENAME on blocked meta must fail",
                    () -> tx.executeUpdateLocal("ALTER USER " + user + " RENAME TO " + un));
            assertEquals("failed rename must restore user name immediately", user,
                    userObj.getName());
            assertTrue("failed rename must restore user TDO old key",
                    db.findUserForDdl(tx, user) == userObj);
            assertNull("failed rename must not leave new user key",
                    db.findUserForDdl(tx, un));

            tx.executeUpdateLocal("CREATE ROLE " + r3);
            tx.commit();
            tx.setAutoCommit(true);
            assertEquals(user, userObj.getName());
            assertTrue(db.findUser(session, user) == userObj);
            assertNull(db.findUser(session, un));
            assertEquals("committed user meta must match memory", oldMeta,
                    metaSql(userObj.getId()));
            assertNotNull("successful CREATE ROLE r2 must commit", db.findRole(session, r2));
            assertNotNull("successful CREATE ROLE r3 must commit", db.findRole(session, r3));
            assertNotNull(db.findRole(session, r1));
        } finally {
            closeQuietly(blocker);
            closeQuietly(tx);
            dropQuietly("DROP ROLE IF EXISTS " + r3);
            dropQuietly("DROP ROLE IF EXISTS " + r2);
            dropQuietly("DROP ROLE IF EXISTS " + r1);
            dropQuietly("DROP USER IF EXISTS " + un);
            dropQuietly("DROP USER IF EXISTS " + user);
        }
    }

    @Test
    public void createTableConstraintFailureReleasesIdsAndOwners() throws Exception {
        String t1 = "R16CR_CT1";
        String bad = "R16CR_BAD";
        dropQuietly("DROP TABLE IF EXISTS " + bad);
        dropQuietly("DROP TABLE IF EXISTS " + t1);
        executeUpdate("CREATE TABLE " + t1
                + "(id int, CONSTRAINT CK_R16_DUP CHECK(id > 0))");

        ServerSession tx = newSession();
        try {
            tx.setAutoCommit(false);
            tx.setLockTimeout(200);
            // 持有schema TABLE_OR_VIEW锁，使后面的CREATE TABLE复用锁
            tx.executeUpdateLocal("ALTER TABLE " + t1 + " ADD COLUMN extra int");
            Map<Integer, Object> ownersBefore = new HashMap<>(objectIdOwners());
            HashSet<Integer> idsBefore = enabledIds();
            try {
                tx.executeUpdateLocal("CREATE TABLE " + bad
                        + "(id int, CONSTRAINT CK_R16_DUP CHECK(id > 0))");
                fail("duplicate constraint name must fail");
            } catch (DbException e) {
                assertEquals(ErrorCode.CONSTRAINT_ALREADY_EXISTS_1, e.getErrorCode());
            }
            assertNull("failed CREATE TABLE must not leave table in schema TDO",
                    schema.findTableOrViewForDdl(tx, bad));
            assertEquals("failed CREATE TABLE must not leak objectIdOwners", ownersBefore,
                    new HashMap<>(objectIdOwners()));
            assertEquals("failed CREATE TABLE must not leak allocated ids", idsBefore,
                    enabledIds());
            tx.commit();
            tx.setAutoCommit(true);
            assertNull(schema.findTableOrView(session, bad));
            assertEquals(ownersBefore, new HashMap<>(objectIdOwners()));
            assertEquals(idsBefore, enabledIds());
        } finally {
            closeQuietly(tx);
            dropQuietly("DROP TABLE IF EXISTS " + bad);
            dropQuietly("DROP TABLE IF EXISTS " + t1);
        }
    }

    @Test
    public void failedInPlaceStatementsRestoreFieldsBeforeCommit() {
        String t1 = "R16CR_IP_T1";
        String t2 = "R16CR_IP_T2";
        String ck = "CK_R16_IP";
        dropQuietly("DROP TABLE IF EXISTS " + t2);
        dropQuietly("DROP TABLE IF EXISTS " + t1);
        executeUpdate("CREATE TABLE " + t1 + "(id int)");
        executeUpdate("CREATE TABLE " + t2
                + "(a int, b int CONSTRAINT NN_R16_IP NOT NULL, CONSTRAINT " + ck
                + " CHECK (b > 0))");
        executeUpdate("INSERT INTO " + t2 + " VALUES(1, 2)");
        Table table2 = schema.findTableOrView(session, t2);
        assertNotNull(table2);
        Column b = table2.getColumn("b");
        assertNotNull(b);
        assertFalse(b.isNullable());
        assertEquals("NN_R16_IP", b.getNotNullConstraintName());
        String oldMeta = metaSql(table2.getId());
        DbObject checkObj = null;
        for (DbObject child : table2.getChildren()) {
            if (ck.equals(child.getName())) {
                checkObj = child;
                break;
            }
        }
        assertNotNull(checkObj);
        ConstraintCheck check = (ConstraintCheck) checkObj;
        assertTrue(check.isEnforced());

        ServerSession tx = newSession();
        ServerSession blocker = newSession();
        try {
            tx.setAutoCommit(false);
            tx.setLockTimeout(200);
            blocker.setAutoCommit(false);
            // tx持有TABLE_OR_VIEW锁
            tx.executeUpdateLocal("ALTER TABLE " + t1 + " ADD COLUMN extra int");
            // blocker持有t2 meta行锁
            blocker.executeUpdateLocal("COMMENT ON TABLE " + t2 + " IS 'blocked'");

            expectLockTimeout("SET NOT NULL on blocked meta must fail",
                    () -> tx.executeUpdateLocal("ALTER TABLE " + t2
                            + " ALTER COLUMN a SET NOT NULL"));
            assertTrue("failed SET NOT NULL must restore nullable immediately",
                    table2.getColumn("a").isNullable());
            expectLockTimeout("RENAME COLUMN on blocked meta must fail",
                    () -> tx.executeUpdateLocal("ALTER TABLE " + t2
                            + " ALTER COLUMN a RENAME TO a2"));
            assertNotNull("failed RENAME COLUMN must restore old column name",
                    table2.getColumn("a"));
            assertFalse("failed RENAME COLUMN must not leave new column name",
                    table2.doesColumnExist("a2"));
            assertEquals("failed RENAME COLUMN must restore column object name", "a",
                    table2.getColumn("a").getName());

            // blocker持有constraint meta行锁
            ServerSession cblocker = newSession();
            try {
                lockMetaRow(cblocker, checkObj);
                expectLockTimeout("ALTER CONSTRAINT on blocked meta must fail",
                        () -> tx.executeUpdateLocal("ALTER TABLE " + t2 + " ALTER CONSTRAINT "
                                + ck + " NOT ENFORCED"));
                assertTrue("failed ALTER CONSTRAINT must restore enforced state",
                        check.isEnforced());
                String ckSql = checkObj.getCreateSQL();
                assertFalse("failed NOT ENFORCED must not remain: " + ckSql,
                        ckSql.contains("NOT ENFORCED"));
            } finally {
                closeQuietly(cblocker);
            }

            // tx持有CONSTRAINT schema锁复用DROP CONSTRAINT
            tx.executeUpdateLocal("ALTER TABLE " + t1 + " ADD CONSTRAINT CK_R16_T1 CHECK(id > 0)");
            expectLockTimeout("DROP NOT NULL constraint on blocked meta must fail",
                    () -> tx.executeUpdateLocal("ALTER TABLE " + t2
                            + " DROP CONSTRAINT NN_R16_IP"));
            assertFalse("failed DROP NOT NULL must restore nullable=false",
                    table2.getColumn("b").isNullable());
            assertEquals("failed DROP NOT NULL must restore constraint name", "NN_R16_IP",
                    table2.getColumn("b").getNotNullConstraintName());
            expectLockTimeout("RENAME NOT NULL constraint on blocked meta must fail",
                    () -> tx.executeUpdateLocal("ALTER TABLE " + t2
                            + " RENAME CONSTRAINT NN_R16_IP TO NN_R16_IP2"));
            assertEquals("failed RENAME CONSTRAINT must restore name", "NN_R16_IP",
                    table2.getColumn("b").getNotNullConstraintName());

            tx.commit();
            tx.setAutoCommit(true);
            assertTrue(table2.getColumn("a").isNullable());
            assertNotNull(table2.getColumn("a"));
            assertFalse(table2.doesColumnExist("a2"));
            assertFalse(table2.getColumn("b").isNullable());
            assertEquals("NN_R16_IP", table2.getColumn("b").getNotNullConstraintName());
            assertEquals("committed meta must match restored memory", oldMeta,
                    metaSql(table2.getId()));
        } finally {
            closeQuietly(blocker);
            closeQuietly(tx);
            dropQuietly("DROP TABLE IF EXISTS " + t2);
            dropQuietly("DROP TABLE IF EXISTS " + t1);
        }
    }

    @Test
    public void failedRightAndRoleRenameRestoreStateBeforeCommit() {
        String user = "R16CR_RU";
        String t = "R16CR_RT";
        String r1 = "R16CR_RR1";
        String r1n = "R16CR_RR1N";
        String r2 = "R16CR_RR2";
        dropQuietly("DROP ROLE IF EXISTS " + r2);
        dropQuietly("DROP ROLE IF EXISTS " + r1n);
        dropQuietly("DROP ROLE IF EXISTS " + r1);
        dropQuietly("DROP TABLE IF EXISTS " + t);
        dropQuietly("DROP USER IF EXISTS " + user);
        executeUpdate("CREATE USER " + user + " PASSWORD 'p'");
        executeUpdate("CREATE TABLE " + t + "(id int)");
        executeUpdate("CREATE ROLE " + r1);
        executeUpdate("GRANT SELECT ON " + t + " TO " + user);
        User userObj = db.findUser(session, user);
        Table table = schema.findTableOrView(session, t);
        Role role1 = db.findRole(session, r1);
        assertNotNull(userObj);
        assertNotNull(table);
        assertNotNull(role1);
        Right right = userObj.getRightForObject(table);
        assertNotNull(right);
        int oldMask = right.getRightMask();
        String oldRightSql = right.getCreateSQL();
        String oldRoleSql = metaSql(role1.getId());

        ServerSession tx = newSession();
        ServerSession blocker = newSession();
        ServerSession roleBlocker = newSession();
        try {
            tx.setAutoCommit(false);
            tx.setLockTimeout(200);
            // tx持有AUTH锁
            tx.executeUpdateLocal("CREATE ROLE " + r2);
            // blocker持有right meta行锁
            lockMetaRow(blocker, right);
            expectLockTimeout("GRANT updating blocked right meta must fail",
                    () -> tx.executeUpdateLocal("GRANT UPDATE ON " + t + " TO " + user));
            assertEquals("failed GRANT must restore right mask", oldMask,
                    right.getRightMask());
            assertEquals("failed GRANT must keep right SQL", oldRightSql, right.getCreateSQL());
            assertTrue("failed GRANT must keep grantee membership",
                    userObj.getRightForObject(table) == right);

            // blocker持有role meta行锁
            lockMetaRow(roleBlocker, role1);
            try {
                tx.executeUpdateLocal("ALTER ROLE " + r1 + " RENAME TO " + r1n);
                fail("ALTER ROLE on blocked meta must fail");
            } catch (DbException e) {
                // lock timeout expected
                assertEquals(ErrorCode.LOCK_TIMEOUT_1, e.getErrorCode());
            }
            assertEquals("failed ALTER ROLE must restore role name", r1, role1.getName());
            assertTrue(db.findRoleForDdl(tx, r1) == role1);
            assertNull(db.findRoleForDdl(tx, r1n));

            tx.commit();
            tx.setAutoCommit(true);
            assertEquals(oldMask, right.getRightMask());
            assertEquals(oldRightSql, right.getCreateSQL());
            assertTrue(userObj.getRightForObject(table) == right);
            assertEquals(r1, role1.getName());
            assertTrue(db.findRole(session, r1) == role1);
            assertNull(db.findRole(session, r1n));
            assertEquals(oldRoleSql, metaSql(role1.getId()));
            assertNotNull(db.findRole(session, r2));
        } finally {
            closeQuietly(roleBlocker);
            closeQuietly(blocker);
            closeQuietly(tx);
            dropQuietly("DROP ROLE IF EXISTS " + r2);
            dropQuietly("DROP ROLE IF EXISTS " + r1n);
            dropQuietly("DROP ROLE IF EXISTS " + r1);
            dropQuietly("DROP TABLE IF EXISTS " + t);
            dropQuietly("DROP USER IF EXISTS " + user);
        }
    }

    @Test
    public void crossLockInPlaceRollbackUsesGlobalReverseSequence() {
        String t = "R16CR_VIEW_T";
        String v = "R16CR_VIEW_V";
        dropQuietly("DROP VIEW IF EXISTS " + v);
        dropQuietly("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int)");
        executeUpdate("CREATE VIEW " + v + " AS SELECT id FROM " + t);
        executeUpdate("COMMENT ON VIEW " + v + " IS 'oldc'");
        TableView view = (TableView) schema.findTableOrView(session, v);
        assertNotNull(view);
        assertEquals("oldc", view.getComment());
        String oldQuery = view.getQuery();

        ServerSession tx = newSession();
        try {
            tx.setAutoCommit(false);
            tx.executeUpdateLocal("COMMENT ON VIEW " + v + " IS 'c1'");
            assertEquals("c1", view.getComment());
            tx.executeUpdateLocal("CREATE OR REPLACE VIEW " + v + " AS SELECT id, id AS id2 FROM "
                    + t);
            assertEquals("c1", view.getComment());
            tx.rollback();
            tx.setAutoCommit(true);
            assertEquals("cross-lock rollback must restore original comment", "oldc",
                    view.getComment());
            assertEquals("view query must be restored", oldQuery, view.getQuery());
        } finally {
            closeQuietly(tx);
            dropQuietly("DROP VIEW IF EXISTS " + v);
            dropQuietly("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void nestedStatementListChildRollbackRestoresParentLockRecords() throws Exception {
        String t = "R16CR_NST_T";
        dropQuietly("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int)");
        executeUpdate("COMMENT ON TABLE " + t + " IS 'parent'");
        Table table = schema.findTableOrView(session, t);
        assertNotNull(table);
        String oldMeta = metaSql(table.getId());

        ServerSession tx = newSession();
        try {
            tx.setAutoCommit(false);
            // Parent command holds TABLE_OR_VIEW + comments locks and the table lock.
            tx.executeUpdateLocal("ALTER TABLE " + t + " ADD COLUMN p int");
            tx.executeUpdateLocal("COMMENT ON TABLE " + t + " IS 'parent2'");
            // Nested StatementList child reuses parent-held locks; second child stmt fails.
            try {
                tx.executeUpdateLocal("ALTER TABLE " + t + " ADD COLUMN c1 int; "
                        + "ALTER TABLE " + t + " ALTER COLUMN missing SET NOT NULL");
                fail("nested statement list must fail");
            } catch (DbException e) {
                // expected
            }
            assertFalse("child rollback must undo ALTER ADD COLUMN on parent lock",
                    table.doesColumnExist("c1"));
            assertTrue("child rollback must keep parent column p",
                    table.doesColumnExist("p"));
            try {
                tx.executeUpdateLocal("COMMENT ON TABLE " + t + " IS 'childc'; "
                        + "ALTER TABLE " + t + " ALTER COLUMN missing SET NOT NULL");
                fail("nested statement list comment must fail");
            } catch (DbException e) {
                // expected
            }
            assertEquals("child rollback must restore parent comment in memory", "parent2",
                    table.getComment());
            Map<Integer, Object> ownersBefore = new HashMap<>(objectIdOwners());
            HashSet<Integer> idsBefore = enabledIds();
            String tmp = "R16CR_NST_TMP";
            try {
                tx.executeUpdateLocal("CREATE TABLE " + tmp + "(id int); "
                        + "CREATE TABLE " + t + "(id int)");
                fail("nested statement list create table must fail");
            } catch (DbException e) {
                // expected
            }
            assertNull("child rollback must undo CREATE TABLE TDO on parent lock",
                    schema.findTableOrViewForDdl(tx, tmp));
            assertEquals("child TDO rollback must not leak owners", ownersBefore,
                    new HashMap<>(objectIdOwners()));
            assertEquals("child TDO rollback must not leak ids", idsBefore, enabledIds());
            String tmp2 = "R16CR_NST_TMP2";
            try {
                tx.executeUpdateLocal("CREATE TABLE " + tmp2 + "(id int); "
                        + "ALTER TABLE " + t + " ALTER COLUMN missing SET NOT NULL");
                fail("nested statement list parse failure must fail, not hang");
            } catch (DbException e) {
                assertEquals(ErrorCode.COLUMN_NOT_FOUND_1, e.getErrorCode());
            }
            assertNull("async child parse failure must roll back CREATE TABLE TDO",
                    schema.findTableOrViewForDdl(tx, tmp2));
            assertEquals("async child parse failure must not leak owners", ownersBefore,
                    new HashMap<>(objectIdOwners()));
            assertEquals("async child parse failure must not leak ids", idsBefore,
                    enabledIds());
            tx.commit();
            tx.setAutoCommit(true);
            assertEquals("parent comment 'parent2' must commit", "parent2", table.getComment());
            assertFalse("child column must not be committed", table.doesColumnExist("c1"));
            assertTrue("parent column p must commit", table.doesColumnExist("p"));
            assertTrue(metaSql(table.getId()).contains("'parent2'"));
            assertFalse(metaSql(table.getId()).contains("'childc'"));
            assertNull(schema.findTableOrView(session, tmp));
            assertNull(schema.findTableOrView(session, tmp2));
            assertNotNull(oldMeta);
        } finally {
            closeQuietly(tx);
            dropQuietly("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void nonAddHistoryCacheInvalidatedOnRollbackVersionReuse() throws Exception {
        String t = "R16CR_NA_T";
        dropQuietly("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(a int, b int)");
        Table table = schema.findTableOrView(session, t);
        assertNotNull(table);
        Method m = Table.class.getDeclaredMethod("layoutHistoryHasNonAdd",
                ServerSession.class, int.class);
        m.setAccessible(true);
        ServerSession tx = newSession();
        ServerSession tx2 = newSession();
        try {
            tx.setAutoCommit(false);
            tx.executeUpdateLocal("ALTER TABLE " + t + " DROP COLUMN b");
            assertTrue("DROP COLUMN version must be non-ADD",
                    (Boolean) m.invoke(table, tx, Integer.valueOf(1)));
            tx.rollback();
            tx.setAutoCommit(true);
            assertTrue(table.doesColumnExist("b"));
            assertTrue(table.doesColumnExist("a"));

            tx2.setAutoCommit(false);
            tx2.executeUpdateLocal("ALTER TABLE " + t + " ADD COLUMN c int");
            assertFalse("reused version 1 after rollback is ADD COLUMN (nonAdd=false)",
                    (Boolean) m.invoke(table, tx2, Integer.valueOf(1)));
            tx2.commit();
            tx2.setAutoCommit(true);
            assertTrue(table.doesColumnExist("c"));
        } finally {
            closeQuietly(tx2);
            closeQuietly(tx);
            dropQuietly("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void deferredCleanupChecksTokenAndRowKey() throws Exception {
        String oldT = "R16CR_DEF_OLD";
        String newT = "R16CR_DEF_NEW";
        dropQuietly("DROP TABLE IF EXISTS " + newT);
        dropQuietly("DROP TABLE IF EXISTS " + oldT);
        executeUpdate("CREATE TABLE " + oldT + "(id int)");
        Table oldTable = schema.findTableOrView(session, oldT);
        assertNotNull(oldTable);
        int oldId = oldTable.getId();
        long oldToken = db.getObjectIdToken(oldId);
        executeUpdate("DROP TABLE " + oldT);
        executeUpdate("CREATE TABLE " + newT + "(id int)");
        Table newTable = schema.findTableOrView(session, newT);
        assertNotNull(newTable);
        int newId = newTable.getId();
        assertEquals("test expects table id reuse", oldId, newId);
        long newToken = db.getObjectIdToken(newId);
        assertNotEquals(oldToken, newToken);

        TableAlterHistory history = db.getTableAlterHistory();
        assertNotNull(history);
        assertTrue(history.isReady());
        ServerSession tx = newSession();
        ServerSession tx2 = newSession();
        try {
            tx.setAutoCommit(false);
            history.addDeferredRow(tx, newId, -1, 222L, 1);
            tx.commit();
            tx.setAutoCommit(true);
            assertTrue(history.getDeferredRows(session, newId).containsKey(Long.valueOf(222L)));

            Field tableField = TableAlterHistory.class.getDeclaredField("table");
            tableField.setAccessible(true);
            assertNotNull(tableField.get(history));
            Method remove = TableAlterHistory.class.getDeclaredMethod(
                    "removeDeferredRowForCleanup", Database.class, int.class, int.class,
                    long.class, long.class);
            remove.setAccessible(true);
            // Old generation cleanup must not delete the new table's evidence.
            remove.invoke(history, db, Integer.valueOf(newId), Integer.valueOf(-1),
                    Long.valueOf(111L), Long.valueOf(oldToken));
            assertTrue("old token cleanup must not touch new table deferred row",
                    history.getDeferredRows(session, newId).containsKey(Long.valueOf(222L)));
            // Same generation but wrong row key must not delete the row either.
            remove.invoke(history, db, Integer.valueOf(newId), Integer.valueOf(-1),
                    Long.valueOf(111L), Long.valueOf(newToken));
            assertTrue("rowKey mismatch cleanup must not delete new table deferred row",
                    history.getDeferredRows(session, newId).containsKey(Long.valueOf(222L)));
            // Matching row key/token removes the row.
            remove.invoke(history, db, Integer.valueOf(newId), Integer.valueOf(-1),
                    Long.valueOf(222L), Long.valueOf(newToken));
            assertFalse("matching rowKey/token cleanup must delete row",
                    history.getDeferredRows(session, newId).containsKey(Long.valueOf(222L)));

            // deleteRecords cleanup token check: old token must not delete new table rows.
            tx2.setAutoCommit(false);
            history.addRecord(tx2, newId, 1, 1, "x");
            tx2.commit();
            tx2.setAutoCommit(true);
            assertEquals(1, history.getRecords(session, newId, 1, 1).size());
            assertTrue(history.deleteRecordsForCleanup(db, newId, oldToken));
            assertEquals("old token history cleanup must not delete new table rows", 1,
                    history.getRecords(session, newId, 1, 1).size());
            assertTrue(history.deleteRecordsForCleanup(db, newId, newToken));
            assertEquals("current token history cleanup deletes rows", 0,
                    history.getRecords(session, newId, 1, 1).size());
        } finally {
            closeQuietly(tx2);
            closeQuietly(tx);
            dropQuietly("DROP TABLE IF EXISTS " + newT);
        }
    }

    @Test
    public void addColumnTwoForeignKeysRetryReleasesRefTableLocks() throws Exception {
        String p1 = "R16CR_FK_P1";
        String p2 = "R16CR_FK_P2";
        String child = "R16CR_FK_C";
        dropQuietly("DROP TABLE IF EXISTS " + child);
        dropQuietly("DROP TABLE IF EXISTS " + p2);
        dropQuietly("DROP TABLE IF EXISTS " + p1);
        executeUpdate("CREATE TABLE " + p1 + "(id int primary key)");
        executeUpdate("CREATE TABLE " + p2 + "(id int primary key, y int)");
        executeUpdate("CREATE TABLE " + child + "(id int primary key)");
        executeUpdate("INSERT INTO " + p1 + " VALUES(1)");
        executeUpdate("INSERT INTO " + p2 + " VALUES(1,1)");
        executeUpdate("INSERT INTO " + child + " VALUES(1)");

        ServerSession blocker = newSession();
        ServerSession waitTx = newSession();
        final AtomicReference<Throwable> err = new AtomicReference<>();
        Thread waiter = null;
        try {
            blocker.setAutoCommit(false);
            // Hold p2 table lock via CREATE INDEX (INDEX schema lock, not TABLE_OR_VIEW).
            blocker.executeUpdateLocal("CREATE INDEX R16CR_IDX_P2 ON " + p2 + "(y)");
            waitTx.setAutoCommit(false);
            waitTx.setLockTimeout(5000);
            waiter = new Thread(() -> {
                try {
                    waitTx.executeUpdateLocal("ALTER TABLE " + child
                            + " ADD (p1 int REFERENCES " + p1 + "(id), p2 int REFERENCES " + p2
                            + "(id))");
                } catch (Throwable t) {
                    err.compareAndSet(null, t);
                }
            }, "r16-fk-retry");
            waiter.setDaemon(true);
            waiter.start();
            // Wait until waiter is blocked/retrying on p2, then verify p1 lock was released.
            Thread.sleep(300);
            assertTrue("waiter should still wait on p2 lock", waiter.isAlive());
            ServerSession probe = newSession();
            try {
                probe.setAutoCommit(false);
                probe.setLockTimeout(400);
                probe.executeUpdateLocal("ALTER TABLE " + p1 + " ADD COLUMN z int");
                probe.commit();
                probe.setAutoCommit(true);
            } finally {
                closeQuietly(probe);
            }
            blocker.commit();
            blocker.setAutoCommit(true);
            waiter.join(10000);
            assertFalse("ALTER ADD multi-FK did not finish", waiter.isAlive());
            if (err.get() != null) {
                throw new AssertionError("ALTER ADD multi-FK failed: " + err.get(), err.get());
            }
            waitTx.commit();
            waitTx.setAutoCommit(true);
            Table childTable = schema.findTableOrView(session, child);
            assertNotNull(childTable);
            assertTrue(childTable.doesColumnExist("p1"));
            assertTrue(childTable.doesColumnExist("p2"));
            assertTrue(schema.findTableOrView(session, p1).doesColumnExist("z"));
        } finally {
            if (waiter != null) {
                try {
                    waiter.join(1000);
                } catch (InterruptedException ignore) {
                }
            }
            closeQuietly(waitTx);
            closeQuietly(blocker);
            dropQuietly("DROP TABLE IF EXISTS " + child);
            dropQuietly("DROP TABLE IF EXISTS " + p2);
            dropQuietly("DROP TABLE IF EXISTS " + p1);
        }
    }

    @Test
    public void unlockFastClearsStaleDbObjectLockHandlers() {
        ServerSession s1 = newSession();
        ServerSession s2 = newSession();
        try {
            s1.setAutoCommit(false);
            s2.setAutoCommit(false);
            DbObjectLock lock = new DbObjectLock(DbObjectType.TABLE_OR_VIEW);
            final int[] called = new int[1];
            lock.addHandler(ar -> called[0]++);
            lock.lockFast(s1.getTransaction(), null, null);
            s1.removeLock(lock);
            lock.unlockFast();
            assertEquals("unlockFast must discard stale handlers", 0, called[0]);
            lock.lockFast(s2.getTransaction(), null, null);
            lock.unlock(s2, true, null);
            assertEquals("stale handler must not fire under another transaction", 0, called[0]);
        } finally {
            closeQuietly(s2);
            closeQuietly(s1);
        }
    }

    @Test
    public void createTableHistoryCleanupFailureReleasesAllocatedId() throws Exception {
        String t = "R16CR_HIST_CLEAN";
        dropQuietly("DROP TABLE IF EXISTS " + t);
        TableAlterHistory history = db.getTableAlterHistory();
        assertNotNull(history);
        Field bitField = Database.class.getDeclaredField("objectIds");
        bitField.setAccessible(true);
        Object bit = bitField.get(db);
        Method nextClear = bit.getClass().getMethod("nextClearBit", int.class);
        int candidateId = ((Integer) nextClear.invoke(bit, Integer.valueOf(0))).intValue();
        assertTrue("candidate id must be free", !db.isObjectIdEnabled(candidateId));
        ServerSession blocker = newSession();
        ServerSession blockerLock = newSession();
        ServerSession tx = newSession();
        try {
            blocker.setAutoCommit(false);
            // Persist a stale history row for the id the new table will reuse.
            history.addRecord(blocker, candidateId, 1, 1, "x");
            blocker.commit();
            blocker.setAutoCommit(true);
            blockerLock.setAutoCommit(false);
            // Hold an uncommitted delete lock on that row.
            history.deleteRecord(blockerLock, candidateId, 1);
            Map<Integer, Object> ownersBefore = new HashMap<>(objectIdOwners());
            HashSet<Integer> idsBefore = enabledIds();

            tx.setAutoCommit(false);
            tx.setLockTimeout(200);
            try {
                tx.executeUpdateLocal("CREATE TABLE " + t + "(id int)");
                fail("CREATE TABLE must fail when stale history row is locked");
            } catch (DbException e) {
                assertEquals(ErrorCode.LOCK_TIMEOUT_1, e.getErrorCode());
            }
            assertNull("failed CREATE TABLE must not create table", schema.findTableOrViewForDdl(tx, t));
            assertEquals("failed history cleanup must not leak owners", ownersBefore,
                    new HashMap<>(objectIdOwners()));
            assertEquals("failed history cleanup must not leak id", idsBefore, enabledIds());
            assertFalse("failed history cleanup must not keep allocated id",
                    db.isObjectIdEnabled(candidateId));
        } finally {
            closeQuietly(tx);
            closeQuietly(blockerLock);
            closeQuietly(blocker);
            dropQuietly("DROP TABLE IF EXISTS " + t);
            // Roll back leftover uncommitted blocker row.
            try {
                ServerSession cleanup = newSession();
                try {
                    cleanup.setAutoCommit(false);
                    history.deleteRecords(cleanup, candidateId);
                    cleanup.commit();
                } finally {
                    closeQuietly(cleanup);
                }
            } catch (Throwable ignore) {
            }
        }
    }
}
