/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db;

import java.util.Arrays;

import org.junit.Test;

import com.lealone.db.Comment;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.DbObject;
import com.lealone.db.Mode;
import com.lealone.db.auth.User;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;

/**
 * Round-14 Phase A regressions: in-place COMMENT/ALTER USER rollback must
 * restore in-memory fields together with the rolled back metadata row, and
 * commit must clear the in-place tracking guard / run onUpdateComplete.
 */
public class FourteenthRoundTdoInPlaceRollbackTest extends DbObjectTestBase {

    public FourteenthRoundTdoInPlaceRollbackTest() {
        super("R14TdoInPlaceRollbackDb");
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

    @Test
    public void commentRollbackRestoresMemoryAndMetaThenCommitPersists() {
        String table = "R14IP_T";
        String sc = "R14IP_S";
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        dropQuietly("DROP TABLE IF EXISTS " + table);
        executeUpdate("CREATE TABLE " + table + "(id int, c int)");
        executeUpdate("CREATE SCHEMA " + sc);
        executeUpdate("COMMENT ON TABLE " + table + " IS 'old'");
        executeUpdate("COMMENT ON COLUMN PUBLIC." + table + ".c IS 'oldc'");
        executeUpdate("COMMENT ON SCHEMA " + sc + " IS 'sold'");

        Table tableObj = schema.findTableOrView(session, table);
        assertNotNull(tableObj);
        assertEquals("old", tableObj.getComment());
        Column column = tableObj.getColumn("c");
        assertNotNull(column);
        assertEquals("oldc", column.getComment());
        Schema scObj = db.findSchema(session, sc);
        assertNotNull(scObj);
        Comment scComment = db.findCommentForDdl(session, scObj);
        assertNotNull(scComment);
        assertEquals("sold", scComment.getCommentText());

        ServerSession tx = newSession();
        try {
            tx.setAutoCommit(false);
            assertEquals(0, tx.executeUpdateLocal("COMMENT ON TABLE " + table + " IS 'new'"));
            assertEquals(0, tx.executeUpdateLocal("COMMENT ON TABLE " + table + " IS 'newer'"));
            assertEquals(0,
                    tx.executeUpdateLocal("COMMENT ON COLUMN PUBLIC." + table + ".c IS 'newc'"));
            assertEquals(0,
                    tx.executeUpdateLocal("COMMENT ON SCHEMA " + sc + " IS 'snew'"));
            assertEquals("newer", tableObj.getComment());
            assertEquals("newc", column.getComment());
            assertEquals("snew", scComment.getCommentText());
            tx.rollback();
            tx.setAutoCommit(true);

            assertEquals("rollback must restore table comment object", "old",
                    tableObj.getComment());
            assertEquals("rollback must restore column comment object", "oldc",
                    column.getComment());
            assertEquals("rollback must restore Comment TDO text", "sold",
                    scComment.getCommentText());
            String sql = getString(
                    "SELECT SQL FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'CREATE CACHED TABLE%"
                            + table + "%'",
                    1);
            assertNotNull(sql);
            assertTrue("meta SQL must restore old table comment: " + sql, sql.contains("'old'"));
            assertTrue("meta SQL must restore old column comment: " + sql, sql.contains("'oldc'"));
            assertFalse("meta SQL must not keep rolled back table comment: " + sql,
                    sql.contains("'newer'"));
            assertFalse("meta SQL must not keep rolled back column comment: " + sql,
                    sql.contains("'newc'"));
            String scCommentSql = getString(
                    "SELECT SQL FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'COMMENT ON SCHEMA "
                            + sc + " %'",
                    1);
            assertNotNull(scCommentSql);
            assertTrue(scCommentSql.contains("sold"));
            assertFalse(scCommentSql.contains("snew"));

            // 后续读取一致(新session)
            ServerSession reader = newSession();
            try {
                Table readTable = db.findSchema(reader, "PUBLIC").findTableOrView(reader, table);
                assertNotNull(readTable);
                assertEquals("old", readTable.getComment());
                assertEquals("oldc", readTable.getColumn("c").getComment());
                Comment readComment = db.findCommentForDdl(reader, db.findSchema(reader, sc));
                assertNotNull(readComment);
                assertEquals("sold", readComment.getCommentText());
            } finally {
                closeQuietly(reader);
            }

            // guard must be cleared after rollback: next commit should persist cleanly
            tx.setAutoCommit(false);
            assertEquals(0,
                    tx.executeUpdateLocal("COMMENT ON TABLE " + table + " IS 'committed'"));
            assertEquals(0,
                    tx.executeUpdateLocal("COMMENT ON COLUMN PUBLIC." + table + ".c IS 'committedc'"));
            assertEquals(0,
                    tx.executeUpdateLocal("COMMENT ON SCHEMA " + sc + " IS 'scommitted'"));
            // 同事务内看到新值，提交后内存与meta一致
            assertEquals("committed", tableObj.getComment());
            assertEquals("committedc", column.getComment());
            assertEquals("scommitted", scComment.getCommentText());
            tx.commit();
            tx.setAutoCommit(true);
            assertEquals("committed", tableObj.getComment());
            assertEquals("committedc", column.getComment());
            assertEquals("scommitted", scComment.getCommentText());
            String committedSql = getString(
                    "SELECT SQL FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE ID=" + tableObj.getId(), 1);
            assertNotNull(committedSql);
            assertTrue(committedSql.contains("'committed'"));
            assertTrue(committedSql.contains("'committedc'"));
            String committedCommentSql = getString(
                    "SELECT SQL FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE SQL LIKE 'COMMENT ON SCHEMA "
                            + sc + " %'",
                    1);
            assertNotNull(committedCommentSql);
            assertTrue(committedCommentSql.contains("scommitted"));
        } finally {
            closeQuietly(tx);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
            dropQuietly("DROP TABLE IF EXISTS " + table);
        }
    }

    @Test
    public void userAdminAndPasswordRollbackRestoreMemoryAndMeta() {
        String user = "R14IP_U";
        dropQuietly("DROP USER IF EXISTS " + user);
        executeUpdate("CREATE USER " + user + " PASSWORD 'p1'");
        User userObj = db.findUser(session, user);
        assertNotNull(userObj);
        assertFalse(userObj.isAdmin());
        final String oldCreateSql = userObj.getCreateSQL(true);
        final boolean oldAdmin = userObj.isAdmin();
        final byte[] oldSalt = userObj.getSalt() == null ? null : userObj.getSalt().clone();
        final byte[] oldHash = userObj.getPasswordHash().clone();
        final byte[] oldUserHash = userObj.getUserPasswordHash().clone();
        assertTrue("initial password p1 must validate",
                validatePassword(userObj, "p1"));

        ServerSession tx = newSession();
        try {
            tx.setAutoCommit(false);
            assertEquals(0, tx.executeUpdateLocal("ALTER USER " + user + " ADMIN TRUE"));
            assertEquals(0, tx.executeUpdateLocal("ALTER USER " + user + " SET PASSWORD 'p2'"));
            assertTrue("uncommitted ADMIN must be visible in memory", userObj.isAdmin());
            assertFalse("uncommitted password change must replace hash",
                    Arrays.equals(oldHash, userObj.getPasswordHash()));
            tx.rollback();
            tx.setAutoCommit(true);

            assertFalse("rollback must restore admin flag", userObj.isAdmin());
            assertEquals("rollback must restore admin metadata SQL", oldCreateSql,
                    metaSql(userObj.getId()));
            assertTrue("rollback must restore salt", Arrays.equals(oldSalt, userObj.getSalt()));
            assertTrue("rollback must restore password hash",
                    Arrays.equals(oldHash, userObj.getPasswordHash()));
            assertTrue("rollback must restore user password hash",
                    Arrays.equals(oldUserHash, userObj.getUserPasswordHash()));
            assertEquals(oldAdmin, userObj.isAdmin());
            assertTrue("p1 must validate after rollback", validatePassword(userObj, "p1"));
            assertFalse("p2 must not validate after rollback", validatePassword(userObj, "p2"));

            // 回滚清理guard后下一次提交必须正常持久化
            tx.setAutoCommit(false);
            assertEquals(0, tx.executeUpdateLocal("ALTER USER " + user + " SET PASSWORD 'p3'"));
            assertFalse("admin must stay false across next transaction", userObj.isAdmin());
            tx.commit();
            tx.setAutoCommit(true);
            assertFalse("admin must remain false after commit", userObj.isAdmin());
            assertTrue("p3 must validate after commit", validatePassword(userObj, "p3"));
            assertFalse("p1 must not validate after commit", validatePassword(userObj, "p1"));
            assertEquals("committed meta SQL must match memory object", userObj.getCreateSQL(true),
                    metaSql(userObj.getId()));

            // 新session读取meta一致
            ServerSession reader = newSession();
            try {
                User readUser = db.findUser(reader, user);
                assertNotNull(readUser);
                assertFalse(readUser.isAdmin());
                assertTrue(validatePassword(readUser, "p3"));
                assertEquals(userObj.getCreateSQL(true), readUser.getCreateSQL(true));
            } finally {
                closeQuietly(reader);
            }

            // ALTER USER ADMIN TRUE commit path persists and clears guard
            tx.setAutoCommit(false);
            assertEquals(0, tx.executeUpdateLocal("ALTER USER " + user + " ADMIN TRUE"));
            tx.commit();
            tx.setAutoCommit(true);
            assertTrue("committed admin must persist", userObj.isAdmin());
            assertTrue(metaSql(userObj.getId()).contains("ADMIN"));
        } finally {
            closeQuietly(tx);
            dropQuietly("DROP USER IF EXISTS " + user);
        }
    }

    private static boolean validatePassword(User user, String password) {
        byte[] hash = ConnectionInfo.createUserPasswordHash(user.getName(),
                password.toCharArray());
        return user.validateUserPasswordHash(hash, user.getSalt(), Mode.getDefaultMode());
    }

    private String metaSql(int id) {
        return db.findMeta(session, id) == null ? null : db.findMeta(session, id).getValue(2).getString();
    }
}
