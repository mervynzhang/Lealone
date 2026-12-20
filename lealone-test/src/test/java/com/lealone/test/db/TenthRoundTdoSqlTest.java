/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Tenth-round audit SQL regressions for session-aware metadata enumeration and
 * commitTimestamp based repeatable-read visibility across DDL transactions.
 */
public class TenthRoundTdoSqlTest extends SqlAssertTestBase {

    private int count(String sql) {
        return ((Number) queryObject(sql)).intValue();
    }

    private int count(Connection c, String sql) throws Exception {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private void closeQuietly(Connection c) {
        if (c != null) {
            try {
                c.setAutoCommit(true);
            } catch (Throwable ignore) {
            }
            try {
                c.close();
            } catch (Throwable ignore) {
            }
        }
    }

    private static ServerSession sessionOf(Connection c) {
        return (ServerSession) ((JdbcConnection) c).getSession();
    }

    private static long tidOf(ServerSession s) {
        return s.getTransaction().getTransactionId();
    }

    @Test(timeout = 30000)
    public void repeatableReadReadOnlyDoesNotSeeDdlCommittedAfterBegin() throws Exception {
        String seq = "R10_TDO_RR_SEQ1";
        executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
        Connection cDdl = getConnection();
        Connection cRr = getConnection();
        try {
            cDdl.setAutoCommit(false);
            try (Statement st = cDdl.createStatement()) {
                st.executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1");
            }
            ServerSession ddlSession = sessionOf(cDdl);
            long ddlTid = tidOf(ddlSession);
            ServerSession rrSession = sessionOf(cRr);
            cRr.setAutoCommit(false);
            rrSession.setTransactionIsolationLevel("REPEATABLE_READ");
            long rrTid = tidOf(rrSession);
            assertTrue(rrTid > ddlTid);
            Schema schema = ddlSession.getDatabase().findSchema(rrSession, "PUBLIC");

            assertNull("uncommitted sequence must not be visible to RR reader",
                    schema.findSequence(rrSession, seq));
            cDdl.commit();
            cDdl.setAutoCommit(true);

            assertNotNull("committed sequence must be visible in committed snapshot",
                    schema.findSequence(null, seq));
            assertNull("RR read-only must not see DDL committed after its begin tid",
                    schema.findSequence(rrSession, seq));
            assertNotNull("session-aware find sees committed object for RC/other",
                    schema.findSequence(null, seq));

            cRr.rollback();
            cRr.setAutoCommit(true);
            assertNotNull(schema.findSequence(null, seq));
        } finally {
            closeQuietly(cRr);
            closeQuietly(cDdl);
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
        }
    }

    @Test(timeout = 30000)
    public void repeatableReadStartedBeforeDropStillSeesTableAfterCommit() throws Exception {
        String table = "R10_TDO_RR_DROP";
        executeUpdate("DROP TABLE IF EXISTS " + table);
        executeUpdate("CREATE TABLE " + table + "(id INT PRIMARY KEY, v INT)");
        Connection cDdl = getConnection();
        Connection cRr = getConnection();
        try {
            cDdl.setAutoCommit(false);
            try (Statement st = cDdl.createStatement()) {
                st.executeUpdate("DROP TABLE " + table);
            }
            ServerSession ddlSession = sessionOf(cDdl);
            ServerSession rrSession = sessionOf(cRr);
            cRr.setAutoCommit(false);
            rrSession.setTransactionIsolationLevel("REPEATABLE_READ");
            long rrTid = tidOf(rrSession);
            Schema schema = ddlSession.getDatabase().findSchema(rrSession, "PUBLIC");
            // The RR transaction has started but has not read metadata yet.
            cDdl.commit();
            cDdl.setAutoCommit(true);

            assertNull("committed snapshot must not contain dropped table after commit",
                    schema.findTableOrView(null, table));
            Table visible = schema.findTableOrView(rrSession, table);
            assertNotNull("RR snapshot at begin tid must still contain the table " + rrTid,
                    visible);
            assertNotNull("RR first copy/find must include committed-before-begin table",
                    schema.findTableOrView(rrSession, table));

            cRr.rollback();
            cRr.setAutoCommit(true);
            assertNull(schema.findTableOrView(null, table));
        } finally {
            closeQuietly(cRr);
            closeQuietly(cDdl);
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + table);
        }
    }

    @Test(timeout = 30000)
    public void informationSchemaEnumerationIsSessionAware() throws Exception {
        String seq = "R10_TDO_INFO_SEQ";
        executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
        Connection c = getConnection();
        Connection other = getConnection();
        String sql = "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SEQUENCES WHERE SEQUENCE_NAME = '"
                + seq + "'";
        try {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1");
            }
            assertEquals("own uncommitted sequence must be visible in INFORMATION_SCHEMA",
                    1, count(c, sql));
            assertEquals("other session must not see uncommitted sequence", 0, count(other, sql));

            c.rollback();
            c.setAutoCommit(true);
            assertEquals(0, count(sql));
        } finally {
            closeQuietly(other);
            closeQuietly(c);
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP SEQUENCE IF EXISTS " + seq);
        }
    }

    @Test(timeout = 30000)
    public void dropSchemaProgressesWithOtherTransactionUncommittedSequence() throws Exception {
        String schemaName = "R10_TDO_DS";
        String seq = schemaName + ".R10_TDO_DS_SEQ";
        executeUpdate("DROP SCHEMA IF EXISTS " + schemaName);
        executeUpdate("CREATE SCHEMA " + schemaName);
        Connection c1 = getConnection();
        Connection c2 = getConnection();
        try {
            c2.setAutoCommit(false);
            try (Statement st = c2.createStatement()) {
                st.executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1");
            }
            c1.setAutoCommit(true);
            AtomicReference<Throwable> err = new AtomicReference<>();
            Thread t = new Thread(() -> {
                try (Statement st = c1.createStatement()) {
                    st.executeUpdate("DROP SCHEMA " + schemaName);
                } catch (Throwable e) {
                    err.set(e);
                }
            }, "r10-tdo-dropschema");
            t.setDaemon(true);
            t.start();
            t.join(5000);
            assertFalse("DROP SCHEMA must not spin while another txn has uncommitted object",
                    t.isAlive());
            assertNull("DROP SCHEMA must complete without error: " + err.get(), err.get());
            // rollback of the transaction whose schema was dropped must not fail
            c2.rollback();
            c2.setAutoCommit(true);
            assertEquals("schema must be dropped",
                    0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SCHEMAS WHERE SCHEMA_NAME = '"
                            + schemaName + "'"));
        } finally {
            closeQuietly(c2);
            closeQuietly(c1);
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP SCHEMA IF EXISTS " + schemaName);
        }
    }
}
