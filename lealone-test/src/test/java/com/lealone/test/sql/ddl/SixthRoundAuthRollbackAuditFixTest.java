/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.Database;
import com.lealone.db.auth.Right;
import com.lealone.db.auth.Role;
import com.lealone.db.auth.User;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Sixth-round audit: Right rollback must restore RightOwner membership maps
 * for granted/revoked rights and roles, not only Right fields.
 */
public class SixthRoundAuthRollbackAuditFixTest extends SqlAssertTestBase {

    private ServerSession serverSession() {
        return (ServerSession) ((JdbcConnection) conn).getSession();
    }

    private User user(String name) {
        ServerSession session = serverSession();
        Database db = session.getDatabase();
        User u = db.findUser(session, name);
        assertNotNull("user not found: " + name, u);
        return u;
    }

    private Role role(String name) {
        ServerSession session = serverSession();
        Database db = session.getDatabase();
        Role r = db.findRole(session, name);
        assertNotNull("role not found: " + name, r);
        return r;
    }

    private Table table(String name) {
        ServerSession session = serverSession();
        Database db = session.getDatabase();
        Schema schema = db.getSchema(session, "PUBLIC");
        return schema.getTableOrView(session, name);
    }

    private boolean canSelect(String user) {
        try (Connection c = DriverManager.getConnection(getURL(user, "abc"));
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM sr6_grant_t")) {
            rs.next();
            return rs.getInt(1) >= 0;
        } catch (Exception e) {
            return false;
        }
    }

    @Test
    public void newGrantAndRoleGrantRollbackRemoveMembership() {
        executeUpdate("DROP TABLE IF EXISTS sr6_grant_t");
        executeUpdate("DROP USER IF EXISTS sr6_grant_u1");
        executeUpdate("DROP ROLE IF EXISTS sr6_grant_r1");
        try {
            executeUpdate("CREATE TABLE sr6_grant_t(a int)");
            executeUpdate("CREATE USER sr6_grant_u1 PASSWORD 'abc'");
            executeUpdate("CREATE ROLE sr6_grant_r1");

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("GRANT SELECT ON sr6_grant_t TO sr6_grant_u1");
            executeUpdate("GRANT sr6_grant_r1 TO sr6_grant_u1");
            assertNotNull(user("SR6_GRANT_U1").getRightForObject(table("SR6_GRANT_T")));
            assertNotNull(user("SR6_GRANT_U1").getRightForRole(role("SR6_GRANT_R1")));
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");

            assertNull(user("SR6_GRANT_U1").getRightForObject(table("SR6_GRANT_T")));
            assertNull(user("SR6_GRANT_U1").getRightForRole(role("SR6_GRANT_R1")));
            assertFalse(user("SR6_GRANT_U1").isRoleGranted(role("SR6_GRANT_R1")));
            assertFalse(canSelect("sr6_grant_u1"));
            assertQueryEquals(0, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.RIGHTS "
                    + "WHERE GRANTEE = 'SR6_GRANT_U1'");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS sr6_grant_t");
            executeUpdate("DROP ROLE IF EXISTS sr6_grant_r1");
            executeUpdate("DROP USER IF EXISTS sr6_grant_u1");
        }
    }

    @Test
    public void revokeRightAndRoleRollbackRestoreMembership() {
        executeUpdate("DROP TABLE IF EXISTS sr6_grant_t");
        executeUpdate("DROP USER IF EXISTS sr6_grant_u2");
        executeUpdate("DROP ROLE IF EXISTS sr6_grant_r2");
        try {
            executeUpdate("CREATE TABLE sr6_grant_t(a int)");
            executeUpdate("INSERT INTO sr6_grant_t VALUES(1)");
            executeUpdate("CREATE USER sr6_grant_u2 PASSWORD 'abc'");
            executeUpdate("CREATE ROLE sr6_grant_r2");
            executeUpdate("GRANT SELECT ON sr6_grant_t TO sr6_grant_u2");
            executeUpdate("GRANT sr6_grant_r2 TO sr6_grant_u2");
            assertTrue(canSelect("sr6_grant_u2"));

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("REVOKE SELECT ON sr6_grant_t FROM sr6_grant_u2");
            executeUpdate("REVOKE sr6_grant_r2 FROM sr6_grant_u2");
            assertNull(user("SR6_GRANT_U2").getRightForObject(table("SR6_GRANT_T")));
            assertNull(user("SR6_GRANT_U2").getRightForRole(role("SR6_GRANT_R2")));
            assertFalse(canSelect("sr6_grant_u2"));
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");

            Right right = user("SR6_GRANT_U2").getRightForObject(table("SR6_GRANT_T"));
            assertNotNull("revoked right membership must be restored on rollback", right);
            assertEquals(Right.SELECT, right.getRightMask());
            assertNotNull(user("SR6_GRANT_U2").getRightForRole(role("SR6_GRANT_R2")));
            assertTrue(user("SR6_GRANT_U2").isRoleGranted(role("SR6_GRANT_R2")));
            assertTrue(canSelect("sr6_grant_u2"));
            assertQueryEquals(2, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.RIGHTS "
                    + "WHERE GRANTEE = 'SR6_GRANT_U2'");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS sr6_grant_t");
            executeUpdate("DROP ROLE IF EXISTS sr6_grant_r2");
            executeUpdate("DROP USER IF EXISTS sr6_grant_u2");
        }
    }

    @Test
    public void partialRevokeRollbackRestoresMaskAndMembership() {
        executeUpdate("DROP TABLE IF EXISTS sr6_grant_t");
        executeUpdate("DROP USER IF EXISTS sr6_grant_u3");
        try {
            executeUpdate("CREATE TABLE sr6_grant_t(a int)");
            executeUpdate("CREATE USER sr6_grant_u3 PASSWORD 'abc'");
            executeUpdate("GRANT SELECT, INSERT ON sr6_grant_t TO sr6_grant_u3");

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("REVOKE SELECT ON sr6_grant_t FROM sr6_grant_u3");
            Right during = user("SR6_GRANT_U3").getRightForObject(table("SR6_GRANT_T"));
            assertNotNull(during);
            assertEquals(Right.INSERT, during.getRightMask());
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");

            Right after = user("SR6_GRANT_U3").getRightForObject(table("SR6_GRANT_T"));
            assertNotNull(after);
            assertEquals(Right.SELECT | Right.INSERT, after.getRightMask());
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS sr6_grant_t");
            executeUpdate("DROP USER IF EXISTS sr6_grant_u3");
        }
    }

    @Test
    public void globalRightGrantAndRevokeRollbackRestoreMembership() {
        executeUpdate("DROP USER IF EXISTS sr6_grant_u4");
        try {
            executeUpdate("CREATE USER sr6_grant_u4 PASSWORD 'abc'");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("GRANT ALTER ANY SCHEMA TO sr6_grant_u4");
            assertTrue(user("SR6_GRANT_U4").hasRight(null, Right.ALTER_ANY_SCHEMA));
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertFalse(user("SR6_GRANT_U4").hasRight(null, Right.ALTER_ANY_SCHEMA));
            assertNull(user("SR6_GRANT_U4").getRightForObject(null));

            executeUpdate("GRANT ALTER ANY SCHEMA TO sr6_grant_u4");
            assertTrue(user("SR6_GRANT_U4").hasRight(null, Right.ALTER_ANY_SCHEMA));
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("REVOKE ALTER ANY SCHEMA FROM sr6_grant_u4");
            assertFalse(user("SR6_GRANT_U4").hasRight(null, Right.ALTER_ANY_SCHEMA));
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertTrue(user("SR6_GRANT_U4").hasRight(null, Right.ALTER_ANY_SCHEMA));
            assertNotNull(user("SR6_GRANT_U4").getRightForObject(null));
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP USER IF EXISTS sr6_grant_u4");
        }
    }
}
