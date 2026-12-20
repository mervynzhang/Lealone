/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db;

import java.util.Arrays;

import org.junit.Test;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Mode;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.auth.User;
import com.lealone.db.result.Result;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.db.table.TableView;

/**
 * Round-15 regressions:
 * - failed in-place statements inside an explicit transaction that reuse an
 *   already held lock restore memory immediately and are not committed later;
 * - CREATE OR REPLACE VIEW rollback restores the full TableView state
 *   (query/columns/dependents/comment/meta) and commit persists the new one;
 * - ALTER TABLE ... RENAME TO self HIDDEN rollback restores isHidden.
 */
public class FifteenthRoundTdoInPlaceCommandTest extends DbObjectTestBase {

    public FifteenthRoundTdoInPlaceCommandTest() {
        super("R15TdoInPlaceCmdDb");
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

    private String metaSql(int id) {
        return metaSql(session, id);
    }

    private String metaSql(ServerSession s, int id) {
        return db.findMeta(s, id) == null ? null : db.findMeta(s, id).getValue(2).getString();
    }

    private static int queryInt(ServerSession s, String sql) {
        Result r = s.executeQueryLocal(sql, 0, false);
        if (!r.next()) {
            return -1;
        }
        return r.currentRow()[0].getInt();
    }

    private static boolean validatePassword(User user, String password) {
        byte[] hash = ConnectionInfo.createUserPasswordHash(user.getName(),
                password.toCharArray());
        return user.validateUserPasswordHash(hash, user.getSalt(), Mode.getDefaultMode());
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

    @Test
    public void failedCommentReusingCommentsLockRestoresMemoryBeforeCommit() {
        String t1 = "R15IPC_T1";
        String t2 = "R15IPC_T2";
        dropQuietly("DROP TABLE IF EXISTS " + t1);
        dropQuietly("DROP TABLE IF EXISTS " + t2);
        executeUpdate("CREATE TABLE " + t1 + "(id int)");
        executeUpdate("CREATE TABLE " + t2 + "(id int)");
        executeUpdate("COMMENT ON TABLE " + t1 + " IS 'old1'");
        executeUpdate("COMMENT ON TABLE " + t2 + " IS 'old2'");
        Table table1 = schema.findTableOrView(session, t1);
        Table table2 = schema.findTableOrView(session, t2);
        assertNotNull(table1);
        assertNotNull(table2);
        assertEquals("old2", table2.getComment());
        String old2Sql = metaSql(table2.getId());
        assertNotNull(old2Sql);
        assertTrue(old2Sql.contains("'old2'"));

        ServerSession tx = newSession();
        ServerSession blocker = newSession();
        try {
            tx.setAutoCommit(false);
            tx.setLockTimeout(200);
            blocker.setAutoCommit(false);
            // tx成功语句持有commentsLock
            tx.executeUpdateLocal("COMMENT ON TABLE " + t1 + " IS 'a1'");
            // blocker持有t2 meta行锁(不占commentsLock)
            blocker.executeUpdateLocal("ALTER TABLE " + t2 + " ADD COLUMN extra int");
            expectLockTimeout("COMMENT on blocked table meta row must fail",
                    () -> tx.executeUpdateLocal("COMMENT ON TABLE " + t2 + " IS 'changedButFailed'"));
            assertEquals("failed statement must restore table2 memory immediately", "old2",
                    table2.getComment());
            assertEquals("earlier successful statement memory must stay", "a1",
                    table1.getComment());

            // 失败后继续事务并提交：失败语句的内存修改不能被提交
            tx.executeUpdateLocal("COMMENT ON TABLE " + t1 + " IS 'a2'");
            tx.commit();
            tx.setAutoCommit(true);
            assertEquals("a2", table1.getComment());
            assertEquals("old2", table2.getComment());
            String t2Sql = metaSql(table2.getId());
            assertNotNull(t2Sql);
            assertTrue("committed meta must keep old2: " + t2Sql, t2Sql.contains("'old2'"));
            assertFalse("failed comment must not be committed: " + t2Sql,
                    t2Sql.contains("changedButFailed"));
            String t1Sql = metaSql(table1.getId());
            assertTrue("successful comment must be committed: " + t1Sql, t1Sql.contains("'a2'"));
        } finally {
            closeQuietly(blocker);
            closeQuietly(tx);
            dropQuietly("DROP TABLE IF EXISTS " + t1);
            dropQuietly("DROP TABLE IF EXISTS " + t2);
        }
    }

    @Test
    public void failedAlterUserReusingAuthLockRestoresPasswordAndAdminBeforeCommit() {
        String user = "R15IPU_U";
        String role1 = "R15IPU_R1";
        String role2 = "R15IPU_R2";
        dropQuietly("DROP ROLE IF EXISTS " + role1);
        dropQuietly("DROP ROLE IF EXISTS " + role2);
        dropQuietly("DROP USER IF EXISTS " + user);
        executeUpdate("CREATE USER " + user + " PASSWORD 'p1'");
        executeUpdate("CREATE ROLE " + role1);
        User userObj = db.findUser(session, user);
        assertNotNull(userObj);
        assertFalse(userObj.isAdmin());
        assertTrue(validatePassword(userObj, "p1"));
        byte[] oldSalt = userObj.getSalt() == null ? null : userObj.getSalt().clone();
        byte[] oldHash = userObj.getPasswordHash().clone();
        byte[] oldUserHash = userObj.getUserPasswordHash().clone();
        String oldMetaSql = metaSql(userObj.getId());
        assertNotNull(oldMetaSql);

        ServerSession tx = newSession();
        ServerSession blocker = newSession();
        try {
            tx.setAutoCommit(false);
            tx.setLockTimeout(200);
            blocker.setAutoCommit(false);
            // tx成功语句持有authLock
            tx.executeUpdateLocal("CREATE ROLE " + role2);
            // blocker持有user meta行锁(不占authLock)
            blocker.executeUpdateLocal("COMMENT ON USER " + user + " IS 'blocked'");
            expectLockTimeout("ALTER USER SET PASSWORD on blocked meta row must fail",
                    () -> tx.executeUpdateLocal("ALTER USER " + user + " SET PASSWORD 'p2'"));
            assertTrue("failed SET PASSWORD must restore p1", validatePassword(userObj, "p1"));
            assertFalse("failed SET PASSWORD must not keep p2",
                    validatePassword(userObj, "p2"));
            expectLockTimeout("ALTER USER ADMIN on blocked meta row must fail",
                    () -> tx.executeUpdateLocal("ALTER USER " + user + " ADMIN TRUE"));
            assertFalse("failed ADMIN must restore admin=false", userObj.isAdmin());

            tx.commit();
            tx.setAutoCommit(true);
            assertTrue(validatePassword(userObj, "p1"));
            assertFalse(validatePassword(userObj, "p2"));
            assertFalse(userObj.isAdmin());
            assertTrue("old salt must be restored",
                    oldSalt == null ? userObj.getSalt() == null
                            : Arrays.equals(oldSalt, userObj.getSalt()));
            assertTrue("old hash must be restored",
                    Arrays.equals(oldHash, userObj.getPasswordHash()));
            assertTrue("old user hash must be restored",
                    Arrays.equals(oldUserHash, userObj.getUserPasswordHash()));
            assertEquals("committed meta must match original", oldMetaSql,
                    metaSql(userObj.getId()));
            assertNotNull("successful CREATE ROLE must be committed",
                    db.findRole(session, role2));
            assertTrue("original role must stay", db.findRole(session, role1) != null);
        } finally {
            closeQuietly(blocker);
            closeQuietly(tx);
            dropQuietly("DROP ROLE IF EXISTS " + role1);
            dropQuietly("DROP ROLE IF EXISTS " + role2);
            dropQuietly("DROP USER IF EXISTS " + user);
        }
    }

    @Test
    public void failedNestedStatementListRollsBackInPlaceFields() {
        String t1 = "R15IPN_T1";
        String t2 = "R15IPN_T2";
        dropQuietly("DROP TABLE IF EXISTS " + t1);
        dropQuietly("DROP TABLE IF EXISTS " + t2);
        executeUpdate("CREATE TABLE " + t1 + "(id int)");
        executeUpdate("CREATE TABLE " + t2 + "(id int)");
        executeUpdate("COMMENT ON TABLE " + t1 + " IS 'old1'");
        executeUpdate("COMMENT ON TABLE " + t2 + " IS 'old2'");
        Table table1 = schema.findTableOrView(session, t1);
        Table table2 = schema.findTableOrView(session, t2);
        assertNotNull(table1);
        assertNotNull(table2);

        ServerSession tx = newSession();
        ServerSession blocker = newSession();
        try {
            tx.setAutoCommit(false);
            tx.setLockTimeout(200);
            blocker.setAutoCommit(false);
            blocker.executeUpdateLocal("ALTER TABLE " + t2 + " ADD COLUMN extra int");
            expectLockTimeout("nested statement list must fail on blocked table2 meta row",
                    () -> tx.executeUpdateLocal("COMMENT ON TABLE " + t1
                            + " IS 'n1'; COMMENT ON TABLE " + t2 + " IS 'nfail'"));
            assertEquals("nested first statement must be rolled back", "old1",
                    table1.getComment());
            assertEquals("nested failing statement must be rolled back", "old2",
                    table2.getComment());
            tx.executeUpdateLocal("COMMENT ON TABLE " + t1 + " IS 'after'");
            tx.commit();
            tx.setAutoCommit(true);
            assertEquals("after", table1.getComment());
            assertEquals("old2", table2.getComment());
            assertTrue(metaSql(table1.getId()).contains("'after'"));
            assertTrue(metaSql(table2.getId()).contains("'old2'"));
            assertFalse(metaSql(table2.getId()).contains("nfail"));
        } finally {
            closeQuietly(blocker);
            closeQuietly(tx);
            dropQuietly("DROP TABLE IF EXISTS " + t1);
            dropQuietly("DROP TABLE IF EXISTS " + t2);
        }
    }

    @Test
    public void createOrReplaceViewRollbackRestoresFullStateAndCommitPersists() {
        String t = "R15V_T";
        String v = "R15V_V";
        String dv = "R15V_DV";
        String v2 = "R15V_V2";
        dropQuietly("DROP VIEW IF EXISTS " + dv);
        dropQuietly("DROP VIEW IF EXISTS " + v);
        dropQuietly("DROP VIEW IF EXISTS " + v2);
        dropQuietly("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(x int)");
        executeUpdate("INSERT INTO " + t + " VALUES(1)");
        executeUpdate("CREATE VIEW " + v + " COMMENT 'oldc' AS SELECT x FROM " + t);
        executeUpdate("CREATE VIEW " + dv + " AS SELECT x FROM " + v);
        executeUpdate("CREATE VIEW " + v2 + " AS SELECT x FROM " + t);
        TableView view = (TableView) schema.findTableOrView(session, v);
        TableView dep = (TableView) schema.findTableOrView(session, dv);
        TableView view2 = (TableView) schema.findTableOrView(session, v2);
        assertNotNull(view);
        assertNotNull(dep);
        assertNotNull(view2);
        String oldQuery = view.getQuery();
        String oldDepQuery = dep.getQuery();
        String oldV2Query = view2.getQuery();
        String oldMeta = metaSql(view.getId());
        String oldV2Meta = metaSql(view2.getId());
        assertTrue(oldMeta.contains("'oldc'"));
        assertEquals(1, queryInt(session, "SELECT x FROM " + v));
        assertEquals(1, queryInt(session, "SELECT x FROM " + dv));
        assertEquals(1, queryInt(session, "SELECT x FROM " + v2));

        ServerSession tx = newSession();
        try {
            tx.setAutoCommit(false);
            tx.executeUpdateLocal("CREATE OR REPLACE VIEW " + v
                    + " COMMENT 'newc' AS SELECT x+100 AS x FROM " + t);
            assertEquals(101, queryInt(tx, "SELECT x FROM " + v));
            assertEquals(101, queryInt(tx, "SELECT x FROM " + dv));
            assertEquals("newc", view.getComment());
            assertEquals("x", view.getColumns()[0].getName());
            assertTrue(view.getQuery().contains("100"));
            tx.rollback();
            tx.setAutoCommit(true);

            assertEquals("rollback must restore view query", oldQuery, view.getQuery());
            assertEquals("rollback must restore dependent view query", oldDepQuery,
                    dep.getQuery());
            assertEquals("rollback must restore view comment", "oldc", view.getComment());
            assertEquals("x", view.getColumns()[0].getName());
            assertEquals("rollback must restore view meta SQL", oldMeta, metaSql(view.getId()));
            assertEquals(1, queryInt(session, "SELECT x FROM " + v));
            assertEquals(1, queryInt(session, "SELECT x FROM " + dv));
            assertEquals(1, queryInt(session, "SELECT x FROM " + dv));

            // 列别名/列定义变化也必须恢复
            tx.setAutoCommit(false);
            tx.executeUpdateLocal("CREATE OR REPLACE VIEW " + v2
                    + " AS SELECT x+7 AS y FROM " + t);
            assertEquals(8, queryInt(tx, "SELECT y FROM " + v2));
            assertEquals("y", view2.getColumns()[0].getName());
            tx.rollback();
            tx.setAutoCommit(true);
            assertEquals("rollback must restore view2 query", oldV2Query, view2.getQuery());
            assertEquals("rollback must restore view2 columns", "x",
                    view2.getColumns()[0].getName());
            assertEquals("rollback must restore view2 meta", oldV2Meta,
                    metaSql(view2.getId()));
            assertEquals(1, queryInt(session, "SELECT x FROM " + v2));

            // 提交路径持久化新定义并刷新依赖视图
            tx.setAutoCommit(false);
            tx.executeUpdateLocal("CREATE OR REPLACE VIEW " + v
                    + " AS SELECT x+200 AS x FROM " + t);
            assertEquals(201, queryInt(tx, "SELECT x FROM " + v));
            tx.commit();
            tx.setAutoCommit(true);
            assertEquals(201, queryInt(session, "SELECT x FROM " + v));
            assertEquals(201, queryInt(session, "SELECT x FROM " + dv));
            TableView reopened = (TableView) schema.findTableOrView(session, v);
            assertNotNull(reopened);
            assertTrue(reopened.getQuery().contains("200"));
            assertTrue(metaSql(reopened.getId()).contains("200"));
            ServerSession reader = newSession();
            try {
                assertEquals(201, queryInt(reader, "SELECT x FROM " + v));
                assertEquals(201, queryInt(reader, "SELECT x FROM " + dv));
            } finally {
                closeQuietly(reader);
            }
        } finally {
            closeQuietly(tx);
            dropQuietly("DROP VIEW IF EXISTS " + dv);
            dropQuietly("DROP VIEW IF EXISTS " + v);
            dropQuietly("DROP VIEW IF EXISTS " + v2);
            dropQuietly("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void selfHiddenRenameRollbackRestoresIsHidden() {
        String t = "R15HID_T";
        dropQuietly("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int)");
        Table table = schema.findTableOrView(session, t);
        assertNotNull(table);
        assertFalse(table.isHidden());
        String oldMeta = metaSql(table.getId());
        assertFalse(oldMeta.contains("HIDDEN"));

        ServerSession tx = newSession();
        try {
            tx.setAutoCommit(false);
            tx.executeUpdateLocal("ALTER TABLE " + t + " RENAME TO " + t + " HIDDEN");
            assertTrue("self HIDDEN must mark table hidden", table.isHidden());
            assertTrue("uncommitted HIDDEN meta must be visible in tx",
                    metaSql(tx, table.getId()).contains("HIDDEN"));
            tx.rollback();
            tx.setAutoCommit(true);
            assertFalse("rollback must restore isHidden=false", table.isHidden());
            assertFalse("rollback meta must not contain HIDDEN",
                    metaSql(table.getId()).contains("HIDDEN"));

            // 提交路径仍应保持HIDDEN
            tx.setAutoCommit(false);
            tx.executeUpdateLocal("ALTER TABLE " + t + " RENAME TO " + t + " HIDDEN");
            assertTrue(table.isHidden());
            tx.commit();
            tx.setAutoCommit(true);
            assertTrue("committed self HIDDEN must persist", table.isHidden());
            assertTrue(metaSql(table.getId()).contains("HIDDEN"));
        } finally {
            closeQuietly(tx);
            dropQuietly("DROP TABLE IF EXISTS " + t);
        }
    }
}
