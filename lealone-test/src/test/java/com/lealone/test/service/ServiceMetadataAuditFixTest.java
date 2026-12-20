/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 */
package com.lealone.test.service;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.test.sql.SqlAssertTestBase;

public class ServiceMetadataAuditFixTest extends SqlAssertTestBase {

    @Test
    public void metadataDoesNotBypassExecuteRight() throws Exception {
        executeUpdate("DROP SERVICE IF EXISTS audit_meta_service");
        executeUpdate("DROP USER IF EXISTS audit_meta_user");
        try {
            executeUpdate("CREATE SERVICE IF NOT EXISTS audit_meta_service (get_int() int) "
                    + "implement by '" + ServiceMetadataAuditFixTest.class.getName() + "'");
            try (PreparedStatement ps = conn
                    .prepareStatement("EXECUTE SERVICE audit_meta_service get_int()")) {
                assertEquals(Types.INTEGER, ps.getMetaData().getColumnType(1));
            }
            executeUpdate("CREATE USER audit_meta_user PASSWORD 'abc'");
            try (Connection c = DriverManager.getConnection(getURL("audit_meta_user", "abc"));
                    PreparedStatement ps = c.prepareStatement(
                            "EXECUTE SERVICE audit_meta_service get_int()")) {
                try {
                    ps.getMetaData();
                    fail("metadata lookup should require EXECUTE right");
                } catch (SQLException e) {
                    assertEquals(ErrorCode.NOT_ENOUGH_RIGHTS_FOR_1, e.getErrorCode());
                }
            }
        } finally {
            executeUpdate("DROP SERVICE IF EXISTS audit_meta_service");
            executeUpdate("DROP USER IF EXISTS audit_meta_user");
        }
    }

    public Integer getInt() {
        return 42;
    }
}
