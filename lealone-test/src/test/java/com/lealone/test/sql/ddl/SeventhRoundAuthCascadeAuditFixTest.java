/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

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
 * Seventh-round audit regressions: cascade Right removals for DROP TABLE,
 * DROP USER, DROP ROLE and DROP SCHEMA must restore grantee membership maps
 * on transaction rollback.
 */
public class SeventhRoundAuthCascadeAuditFixTest extends SqlAssertTestBase {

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

    private Table table(String schemaName, String name) {
        ServerSession session = serverSession();
        Schema schema = session.getDatabase().getSchema(session, schemaName);
        return schema.getTableOrView(session, name);
    }

    @Test
    public void dropTableRollbackRestoresGranteeMembership() {
        String t = "sr7_casc_t";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("DROP USER IF EXISTS sr7_casc_u1");
        try {
            executeUpdate("CREATE TABLE " + t + "(a int)");
            executeUpdate("CREATE USER sr7_casc_u1 PASSWORD 'abc'");
            executeUpdate("GRANT SELECT ON " + t + " TO sr7_casc_u1");
            Table table = table("PUBLIC", t);
            User user = user("SR7_CASC_U1");
            Right right = user.getRightForObject(table);
            assertNotNull(right);
            assertEquals(Right.SELECT, right.getRightMask());

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("DROP TABLE " + t);
            assertNull(user.getRightForObject(table));
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertNotNull("DROP TABLE rollback must restore right membership",
                    user.getRightForObject(table));
            assertEquals(Right.SELECT, user.getRightForObject(table).getRightMask());
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
            executeUpdate("DROP USER IF EXISTS sr7_casc_u1");
        }
    }

    @Test
    public void dropUserRollbackRestoresRightAndRoleMembership() {
        String t = "sr7_casc_t2";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("DROP USER IF EXISTS sr7_casc_u2");
        executeUpdate("DROP ROLE IF EXISTS sr7_casc_r2");
        try {
            executeUpdate("CREATE TABLE " + t + "(a int)");
            executeUpdate("CREATE USER sr7_casc_u2 PASSWORD 'abc'");
            executeUpdate("CREATE ROLE sr7_casc_r2");
            executeUpdate("GRANT SELECT ON " + t + " TO sr7_casc_u2");
            executeUpdate("GRANT sr7_casc_r2 TO sr7_casc_u2");
            Table table = table("PUBLIC", t);
            Role role = role("SR7_CASC_R2");
            User user = user("SR7_CASC_U2");
            assertNotNull(user.getRightForObject(table));
            assertNotNull(user.getRightForRole(role));

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("DROP USER sr7_casc_u2");
            assertNull(user.getRightForObject(table));
            assertNull(user.getRightForRole(role));
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertNotNull("DROP USER rollback must restore right membership",
                    user.getRightForObject(table));
            assertNotNull("DROP USER rollback must restore role membership",
                    user.getRightForRole(role));
            assertTrue(user.isRoleGranted(role));
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
            executeUpdate("DROP ROLE IF EXISTS sr7_casc_r2");
            executeUpdate("DROP USER IF EXISTS sr7_casc_u2");
        }
    }

    @Test
    public void dropRoleRollbackRestoresBothDirectionsMembership() {
        String t = "sr7_casc_t3";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("DROP USER IF EXISTS sr7_casc_u3");
        executeUpdate("DROP ROLE IF EXISTS sr7_casc_r3");
        try {
            executeUpdate("CREATE TABLE " + t + "(a int)");
            executeUpdate("CREATE USER sr7_casc_u3 PASSWORD 'abc'");
            executeUpdate("CREATE ROLE sr7_casc_r3");
            executeUpdate("GRANT SELECT ON " + t + " TO sr7_casc_r3");
            executeUpdate("GRANT sr7_casc_r3 TO sr7_casc_u3");
            Table table = table("PUBLIC", t);
            Role role = role("SR7_CASC_R3");
            User user = user("SR7_CASC_U3");
            assertNotNull(role.getRightForObject(table));
            assertNotNull(user.getRightForRole(role));

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("DROP ROLE sr7_casc_r3");
            assertNull(role.getRightForObject(table));
            assertNull(user.getRightForRole(role));
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertNotNull("DROP ROLE rollback must restore role's own right membership",
                    role.getRightForObject(table));
            assertNotNull("DROP ROLE rollback must restore user's role membership",
                    user.getRightForRole(role));
            assertTrue(user.isRoleGranted(role));
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
            executeUpdate("DROP ROLE IF EXISTS sr7_casc_r3");
            executeUpdate("DROP USER IF EXISTS sr7_casc_u3");
        }
    }

    @Test
    public void dropSchemaRollbackRestoresTableRightMembership() {
        String schemaName = "sr7_casc_s";
        String t = "sr7_casc_t4";
        executeUpdate("DROP SCHEMA IF EXISTS " + schemaName);
        executeUpdate("DROP USER IF EXISTS sr7_casc_u4");
        try {
            executeUpdate("CREATE USER sr7_casc_u4 PASSWORD 'abc'");
            executeUpdate("CREATE SCHEMA " + schemaName + " AUTHORIZATION root");
            executeUpdate("CREATE TABLE " + schemaName + "." + t + "(a int)");
            executeUpdate("GRANT SELECT ON " + schemaName + "." + t + " TO sr7_casc_u4");
            Table table = table(schemaName, t);
            User user = user("SR7_CASC_U4");
            assertNotNull(user.getRightForObject(table));

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("DROP SCHEMA " + schemaName);
            assertNull(user.getRightForObject(table));
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertNotNull("DROP SCHEMA rollback must restore right membership",
                    user.getRightForObject(table));
            assertEquals(Right.SELECT, user.getRightForObject(table).getRightMask());
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP SCHEMA IF EXISTS " + schemaName);
            executeUpdate("DROP USER IF EXISTS sr7_casc_u4");
        }
    }
}
