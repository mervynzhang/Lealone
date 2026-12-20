/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db;

import org.junit.Test;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.index.Index;
import com.lealone.db.result.Result;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;

/**
 * Round-13 Phase A regressions: DDL parser lookups in a REPEATABLE_READ
 * transaction must use the latest committed DDL view (ForDdl), and inline
 * INDEX references in ALTER TABLE ADD CONSTRAINT must never reuse a dropped
 * index object.
 */
public class ThirteenthRoundTdoRrParserTest extends DbObjectTestBase {

    public ThirteenthRoundTdoRrParserTest() {
        super("R13TdoRrParserDb");
    }

    public Integer getInt() {
        return 42;
    }

    public static double mySqrt(double x) {
        return Math.sqrt(x);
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

    private ServerSession newRrSnapshotSession() {
        ServerSession s = newSession();
        s.setTransactionIsolationLevel("REPEATABLE_READ");
        s.setAutoCommit(false);
        s.getTransaction();
        Schema ps = db.findSchema(s, "PUBLIC");
        ps.getAll(s);
        return s;
    }

    private void assertErrorCode(int expectedCode, Runnable action) {
        try {
            action.run();
            fail("expected DbException with error code " + expectedCode);
        } catch (DbException e) {
            assertEquals(e.getMessage(), expectedCode, e.getErrorCode());
        }
    }

    @Test
    public void rrAlterSequenceSchemaAndGrantUseForDdl() {
        String seq = "R13R1_SEQ";
        String sc = "R13R1_SC";
        String sc2 = "R13R1_SC2";
        String u = "R13R1_U";
        dropQuietly("DROP SEQUENCE IF EXISTS " + seq);
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        dropQuietly("DROP SCHEMA IF EXISTS " + sc2);
        dropQuietly("DROP USER IF EXISTS " + u);
        executeUpdate("CREATE USER " + u + " PASSWORD 'abc'");
        ServerSession rr = newRrSnapshotSession();
        ServerSession other = newSession();
        try {
            other.setAutoCommit(true);
            other.executeUpdateLocal("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1");
            other.executeUpdateLocal("CREATE SCHEMA " + sc);
            other.executeUpdateLocal("CREATE SCHEMA " + sc2);
            assertEquals(0, rr.executeUpdateLocal("ALTER SEQUENCE " + seq + " INCREMENT BY 2"));
            assertEquals(0,
                    rr.executeUpdateLocal("ALTER SCHEMA " + sc + " RENAME TO " + sc + "_X"));
            assertEquals(0,
                    rr.executeUpdateLocal("GRANT SELECT ON SCHEMA " + sc2 + " TO " + u));
            assertNotNull("new schema object must be visible in RR DDL view",
                    rr.executeQueryLocal("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SCHEMAS WHERE SCHEMA_NAME='"
                            + sc + "_X'", 0, false).next()
                                    ? "ok" : null);
            rr.rollback();
            rr.setAutoCommit(true);
            assertNull("rollback must restore renamed schema", db.findSchema(session, sc + "_X"));
            assertNotNull(db.findSchema(session, sc));
            assertEquals(0, db.getAllRights().size());
        } finally {
            closeQuietly(rr);
            closeQuietly(other);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc + "_X");
            dropQuietly("DROP SCHEMA IF EXISTS " + sc2);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
            dropQuietly("DROP SEQUENCE IF EXISTS " + seq);
            dropQuietly("DROP USER IF EXISTS " + u);
        }
    }

    @Test
    public void rrDdlLookupsInNewSchemaWithSequenceDomainAndService() {
        String sc = "R13R2_SC";
        String seq = "R13R2_Q";
        String domain = "R13R2_DT";
        String svc = "R13R2_SVC";
        String alias = "R13R2_SQRT";
        String u = "R13R2_U";
        dropQuietly("DROP SCHEMA IF EXISTS " + sc);
        dropQuietly("DROP SERVICE IF EXISTS " + sc + "." + svc);
        dropQuietly("DROP USER IF EXISTS " + u);
        executeUpdate("CREATE USER " + u + " PASSWORD 'abc'");
        ServerSession rr = newRrSnapshotSession();
        ServerSession other = newSession();
        try {
            other.setAutoCommit(true);
            other.executeUpdateLocal("CREATE SCHEMA " + sc);
            other.executeUpdateLocal(
                    "CREATE SEQUENCE " + sc + "." + seq + " START WITH 1 INCREMENT BY 1");
            other.executeUpdateLocal("CREATE DOMAIN " + sc + "." + domain + " AS VARCHAR(20)");
            other.executeUpdateLocal("CREATE SERVICE " + sc + "." + svc
                    + " (get_int() int) implement by '"
                    + ThirteenthRoundTdoRrParserTest.class.getName() + "'");
            other.executeUpdateLocal("CREATE ALIAS " + alias + " FOR '"
                    + ThirteenthRoundTdoRrParserTest.class.getName() + ".mySqrt'");
            assertEquals(0, rr.executeUpdateLocal(
                    "CREATE TABLE " + sc + ".T1(id INT DEFAULT NEXT VALUE FOR " + sc + "." + seq
                            + ", d " + domain + ")"));
            assertEquals(0, rr.executeUpdateLocal(
                    "ALTER SEQUENCE " + sc + "." + seq + " INCREMENT BY 2"));
            assertEquals(0, rr.executeUpdateLocal(
                    "GRANT EXECUTE ON SERVICE " + sc + "." + svc + " TO " + u));
            assertEquals(0, rr.executeUpdateLocal(
                    "CREATE TABLE " + sc + ".T2(id INT SEQUENCE " + sc + "." + seq + ")"));
            assertEquals(0, rr.executeUpdateLocal(
                    "CREATE VIEW " + sc + ".V1 AS SELECT " + alias + "(4.0) AS X"));
            rr.rollback();
            rr.setAutoCommit(true);
            assertNull(db.findSchema(session, sc).findTableOrView(session, "T1"));
            assertNull(db.findSchema(session, sc).findTableOrView(session, "T2"));
            assertNull(db.findSchema(session, sc).findTableOrView(session, "V1"));
            assertEquals(0, db.getAllRights().size());
        } finally {
            closeQuietly(rr);
            closeQuietly(other);
            dropQuietly("DROP SCHEMA IF EXISTS " + sc);
            dropQuietly("DROP ALIAS IF EXISTS " + alias);
            dropQuietly("DROP USER IF EXISTS " + u);
        }
    }

    @Test
    public void rrInlineUniqueConstraintDoesNotReuseDroppedIndex() {
        String t = "R13R3_T";
        String idx = "R13R3_I";
        dropQuietly("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int)");
        executeUpdate("CREATE UNIQUE INDEX " + idx + " ON " + t + "(id)");
        ServerSession rr = newRrSnapshotSession();
        ServerSession other = newSession();
        try {
            other.setAutoCommit(true);
            assertEquals(0, other.executeUpdateLocal("DROP INDEX " + idx));
            assertEquals(0,
                    rr.executeUpdateLocal("ALTER TABLE " + t + " ADD UNIQUE(id) INDEX " + idx));
            Table tab = schema.findTableOrView(session, t);
            Index constraintIndex = null;
            for (Index i : tab.getIndexes()) {
                if (!i.getIndexType().isPrimaryKey() && i.getIndexType().isUnique()
                        && i.getName() != null && i.getName().startsWith("CONSTRAINT")) {
                    constraintIndex = i;
                }
            }
            assertNotNull("a live unique constraint index must be created for the stale parser reference",
                    constraintIndex);
            assertFalse(constraintIndex.isInvalid());
            assertTrue("live table indexes must contain the constraint index",
                    tab.getIndexes().contains(constraintIndex));
            rr.executeUpdateLocal("INSERT INTO " + t + " VALUES(1)");
            assertErrorCode(ErrorCode.DUPLICATE_KEY_1,
                    () -> rr.executeUpdateLocal("INSERT INTO " + t + " VALUES(1)"));
            rr.rollback();
            rr.setAutoCommit(true);
        } finally {
            closeQuietly(rr);
            closeQuietly(other);
            dropQuietly("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void rrInlineForeignKeyDoesNotReuseDroppedChildIndex() {
        String p = "R13R4_P";
        String c = "R13R4_C";
        String idx = "R13R4_I";
        dropQuietly("DROP TABLE IF EXISTS " + c);
        dropQuietly("DROP TABLE IF EXISTS " + p);
        executeUpdate("CREATE TABLE " + p + "(id int primary key)");
        executeUpdate("CREATE TABLE " + c + "(pid int)");
        executeUpdate("CREATE INDEX " + idx + " ON " + c + "(pid)");
        ServerSession rr = newRrSnapshotSession();
        ServerSession other = newSession();
        try {
            other.setAutoCommit(true);
            assertEquals(0, other.executeUpdateLocal("DROP INDEX " + idx));
            assertEquals(0, rr.executeUpdateLocal("ALTER TABLE " + c + " ADD FOREIGN KEY(pid) INDEX "
                    + idx + " REFERENCES " + p + "(id)"));
            Table child = schema.findTableOrView(session, c);
            assertTrue("new live index must be created on child table",
                    child.getIndexes().size() >= 2);
            Table parent = schema.findTableOrView(session, p);
            rr.executeUpdateLocal("INSERT INTO " + p + " VALUES(1)");
            rr.executeUpdateLocal("INSERT INTO " + c + " VALUES(1)");
            rr.commit();
            rr.setAutoCommit(true);
            assertEquals(1, count("SELECT COUNT(*) FROM " + c));
            assertErrorCode(ErrorCode.REFERENTIAL_INTEGRITY_VIOLATED_CHILD_EXISTS_1,
                    () -> executeUpdate("DELETE FROM " + p + " WHERE id=1"));
            assertEquals(1, count("SELECT COUNT(*) FROM " + c));
            assertNotNull(parent);
        } finally {
            closeQuietly(rr);
            closeQuietly(other);
            dropQuietly("DROP TABLE IF EXISTS " + c);
            dropQuietly("DROP TABLE IF EXISTS " + p);
        }
    }

    @Test
    public void normalSelectInRrStillUsesSnapshot() {
        String t = "R13R5_T";
        dropQuietly("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, v int)");
        executeUpdate("INSERT INTO " + t + " VALUES(1, 10)");
        ServerSession rr = newRrSnapshotSession();
        ServerSession other = newSession();
        try {
            other.setAutoCommit(true);
            assertEquals(1, other.executeUpdateLocal("UPDATE " + t + " SET v=20 WHERE id=1"));
            Result r1 = rr.executeQueryLocal("SELECT v FROM " + t + " WHERE id=1", 0, false);
            assertTrue(r1.next());
            assertEquals(10, r1.currentRow()[0].getInt());
            other.executeUpdateLocal("ALTER TABLE " + t + " ADD COLUMN c INT");
            Result r2 = rr.executeQueryLocal("SELECT v FROM " + t + " WHERE id=1", 0, false);
            assertTrue(r2.next());
            assertEquals(10, r2.currentRow()[0].getInt());
            rr.rollback();
            rr.setAutoCommit(true);
        } finally {
            closeQuietly(rr);
            closeQuietly(other);
            dropQuietly("DROP TABLE IF EXISTS " + t);
        }
    }
}
