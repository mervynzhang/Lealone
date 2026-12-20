/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.ThirteenthRoundB1;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Round-13 B1 parser regressions: DDL lookup on an explicit schema must use
 * the ForDdl view exclusively. If the schema is gone in the ForDdl view, an RR
 * session must get SCHEMA_NOT_FOUND instead of silently falling back to its
 * snapshot schema/table. Ordinary explicit-schema DDL that targets objects
 * created after an RR snapshot must still work through ForDdl.
 */
public class ThirteenthRoundB1ParserSchemaLookupTest extends SqlAssertTestBase {

    private static int queryInt(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            assertTrue("no row for: " + sql, r.next());
            return r.getInt(1);
        }
    }

    private static SQLException expectSqlError(Statement s, String sql, int expectedErrorCode) {
        try {
            s.executeUpdate(sql);
            fail("expected SQL to fail: " + sql);
            return null;
        } catch (SQLException e) {
            assertEquals("error code for: " + sql, expectedErrorCode, e.getErrorCode());
            return e;
        }
    }

    private static void closeQuietly(Connection c) {
        if (c != null) {
            try {
                if (!c.getAutoCommit()) {
                    c.rollback();
                }
            } catch (Throwable ignore) {
            }
            try {
                c.close();
            } catch (Throwable ignore) {
            }
        }
    }

    @Test(timeout = 60000)
    public void ddlExplicitDroppedSchemaThrowsSchemaNotFoundInsteadOfSnapshotFallback()
            throws Exception {
        final String schema = "R13B1_PS_DROP";
        final String table = schema + ".T1";
        executeUpdate("DROP SCHEMA IF EXISTS " + schema);
        executeUpdate("CREATE SCHEMA " + schema);
        executeUpdate("CREATE TABLE " + table + "(id int primary key, a int)");
        executeUpdate("INSERT INTO " + table + " VALUES(1, 1)");
        Connection rr = null;
        Connection other = null;
        try {
            rr = getConnection();
            other = getConnection();
            try (Statement rrStmt = rr.createStatement();
                    Statement otherStmt = other.createStatement()) {
                rrStmt.executeUpdate("SET TRANSACTION_ISOLATION_LEVEL 4");
                rr.setAutoCommit(false);
                // Materialize the RR snapshot while schema/table still exist.
                assertEquals(1, queryInt(rrStmt, "SELECT 1"));

                // Another session drops the whole schema and commits.
                otherStmt.executeUpdate("DROP SCHEMA " + schema);

                // REPAIR is parsed with readDdlTableOrView; baseline fell back to
                // getSchema() (snapshot view) and returned TABLE_OR_VIEW_NOT_FOUND
                // or even a stale object instead of SCHEMA_NOT_FOUND.
                expectSqlError(rrStmt, "REPAIR TABLE " + table,
                        ErrorCode.SCHEMA_NOT_FOUND_1);
                expectSqlError(rrStmt, "ALTER TABLE " + table + " ADD COLUMN x int DEFAULT 7",
                        ErrorCode.SCHEMA_NOT_FOUND_1);
                expectSqlError(rrStmt, "TRUNCATE TABLE " + table,
                        ErrorCode.SCHEMA_NOT_FOUND_1);

                // Explicitly missing schema must never fall back to any snapshot lookup.
                expectSqlError(rrStmt, "REPAIR TABLE R13B1_PS_MISSING.T",
                        ErrorCode.SCHEMA_NOT_FOUND_1);
                expectSqlError(rrStmt,
                        "ALTER TABLE R13B1_PS_MISSING.T ADD COLUMN x int",
                        ErrorCode.SCHEMA_NOT_FOUND_1);
            }
        } finally {
            closeQuietly(rr);
            closeQuietly(other);
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP SCHEMA IF EXISTS " + schema);
        }
    }

    @Test(timeout = 60000)
    public void rrExplicitSchemaDdlSeesTableCreatedAfterSnapshot() throws Exception {
        final String schema = "R13B1_PS_CREATE";
        final String table = schema + ".T2";
        executeUpdate("DROP SCHEMA IF EXISTS " + schema);
        Connection rr = null;
        Connection other = null;
        try {
            rr = getConnection();
            other = getConnection();
            try (Statement rrStmt = rr.createStatement();
                    Statement otherStmt = other.createStatement()) {
                rrStmt.executeUpdate("SET TRANSACTION_ISOLATION_LEVEL 4");
                rr.setAutoCommit(false);
                // Materialize an RR snapshot before the schema/table exist.
                assertEquals(1, queryInt(rrStmt, "SELECT 1"));

                otherStmt.executeUpdate("CREATE SCHEMA " + schema);
                otherStmt.executeUpdate("CREATE TABLE " + table + "(id int primary key, a int)");
                otherStmt.executeUpdate("INSERT INTO " + table + " VALUES(1, 1)");

                // Explicit schema + table DDL must use the ForDdl view for both
                // the schema and the table.
                rrStmt.executeUpdate("ALTER TABLE " + table + " ADD COLUMN x int DEFAULT 7");
                // Ordinary SELECT still uses the RR snapshot, which predates the
                // schema; verify through the other session after committing.
                rr.commit();
                rr.setAutoCommit(true);
                assertEquals(7,
                        queryInt(otherStmt, "SELECT x FROM " + table + " WHERE id=1"));
            }
        } finally {
            closeQuietly(rr);
            closeQuietly(other);
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP SCHEMA IF EXISTS " + schema);
        }
    }
}
