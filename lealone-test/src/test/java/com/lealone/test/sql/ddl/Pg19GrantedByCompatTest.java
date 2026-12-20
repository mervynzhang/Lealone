/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.Constants;
import com.lealone.db.Database;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.auth.Right;
import com.lealone.db.auth.Role;
import com.lealone.db.auth.User;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * PostgreSQL 19 GRANT/REVOKE ... GRANTED BY role_specification.
 */
public class Pg19GrantedByCompatTest extends SqlAssertTestBase {

    private User findUser(ServerSession session, String name) {
        return session.getDatabase().findUser(session, name);
    }

    private Role findRole(ServerSession session, String name) {
        return session.getDatabase().findRole(session, name);
    }

    @Test
    public void grantedByCurrentUserAndRoles() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS pg19_gb_t");
        executeUpdate("DROP USER IF EXISTS pg19_gb_u1");
        executeUpdate("DROP USER IF EXISTS pg19_gb_u2");
        executeUpdate("DROP ROLE IF EXISTS pg19_gb_r1");
        executeUpdate("CREATE TABLE pg19_gb_t(id int primary key)");
        executeUpdate("CREATE USER pg19_gb_u1 PASSWORD 'abc'");
        executeUpdate("CREATE USER pg19_gb_u2 PASSWORD 'abc'");
        executeUpdate("CREATE ROLE pg19_gb_r1");
        try {
            ServerSession session = (ServerSession) ((JdbcConnection) conn).getSession();
            Database db = session.getDatabase();
            Schema schema = db.getSchema(session, Constants.SCHEMA_MAIN);
            Table table = schema.findTableOrView(session, "PG19_GB_T");
            User u1 = findUser(session, "PG19_GB_U1");
            User u2 = findUser(session, "PG19_GB_U2");
            Role r1 = findRole(session, "PG19_GB_R1");
            assertNotNull(table);
            assertNotNull(u1);
            assertNotNull(u2);
            assertNotNull(r1);

            executeUpdate("GRANT SELECT ON pg19_gb_t TO pg19_gb_u1 GRANTED BY CURRENT_USER");
            Right right = u1.getRightForObject(table);
            assertNotNull(right);
            assertEquals(session.getUser().getName(), right.getGrantor());
            String createSql = right.getCreateSQL();
            assertTrue(createSql, createSql.contains("GRANTED BY"));
            assertQueryEquals(session.getUser().getName(),
                    "SELECT GRANTOR FROM INFORMATION_SCHEMA.TABLE_PRIVILEGES "
                            + "WHERE TABLE_NAME = 'PG19_GB_T' AND GRANTEE = 'PG19_GB_U1' "
                            + "AND PRIVILEGE_TYPE = 'SELECT'");

            // Round-trip through persisted SQL (Right.getCreateSQL).
            executeUpdate("REVOKE SELECT ON pg19_gb_t FROM pg19_gb_u1 GRANTED BY CURRENT_USER");
            assertNull(u1.getRightForObject(table));
            executeUpdate(createSql);
            right = u1.getRightForObject(table);
            assertNotNull(right);
            assertEquals(session.getUser().getName(), right.getGrantor());

            executeUpdate("GRANT INSERT ON pg19_gb_t TO pg19_gb_u2 GRANTED BY CURRENT_ROLE");
            right = u2.getRightForObject(table);
            assertNotNull(right);
            assertEquals(session.getUser().getName(), right.getGrantor());

            executeUpdate("GRANT UPDATE ON pg19_gb_t TO pg19_gb_u2 GRANTED BY SESSION_USER");
            right = u2.getRightForObject(table);
            assertNotNull(right);
            assertTrue((right.getRightMask() & Right.UPDATE) != 0);
            assertEquals(session.getUser().getName(), right.getGrantor());

            // Role name as grantor (admin may act for an existing role/user).
            executeUpdate("GRANT DELETE ON pg19_gb_t TO pg19_gb_u1 GRANTED BY pg19_gb_r1");
            right = u1.getRightForObject(table);
            assertNotNull(right);
            assertEquals("PG19_GB_R1", right.getGrantor());
            assertTrue(right.getCreateSQL().contains("GRANTED BY"));

            // Role grant with GRANTED BY also stores the grantor on the Right metadata.
            executeUpdate("GRANT pg19_gb_r1 TO pg19_gb_u1 GRANTED BY CURRENT_USER");
            right = u1.getRightForRole(r1);
            assertNotNull(right);
            assertEquals(session.getUser().getName(), right.getGrantor());

            // Revoke with role name grantor.
            executeUpdate("REVOKE DELETE ON pg19_gb_t FROM pg19_gb_u1 GRANTED BY pg19_gb_r1 CASCADE");
            right = u1.getRightForObject(table);
            assertTrue(right == null || (right.getRightMask() & Right.DELETE) == 0);

            // Unknown grantor is rejected while parsing.
            assertSqlFails("GRANT SELECT ON pg19_gb_t TO pg19_gb_u1 "
                    + "GRANTED BY pg19_gb_missing", ErrorCode.USER_OR_ROLE_NOT_FOUND_1);
            assertSqlFails("REVOKE SELECT ON pg19_gb_t FROM pg19_gb_u1 "
                    + "GRANTED BY pg19_gb_missing", ErrorCode.USER_OR_ROLE_NOT_FOUND_1);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS pg19_gb_t");
            executeUpdate("DROP USER IF EXISTS pg19_gb_u1");
            executeUpdate("DROP USER IF EXISTS pg19_gb_u2");
            executeUpdate("DROP ROLE IF EXISTS pg19_gb_r1");
        }
    }
}
