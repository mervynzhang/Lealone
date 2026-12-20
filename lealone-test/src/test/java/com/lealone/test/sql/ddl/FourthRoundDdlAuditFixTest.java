/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.Database;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Fourth-round DDL audit regressions: ADD COLUMN validation with pending
 * alter-history, unknown default validation, comparator-based temp
 * prevalidation, sequence snapshot rollback, stable column identities, and
 * explicit rollback for table/constraint/index DDL.
 */
public class FourthRoundDdlAuditFixTest extends SqlAssertTestBase {

    private int count(String sql) {
        return ((Number) queryObject(sql)).intValue();
    }

    private ServerSession serverSession() {
        return (ServerSession) ((JdbcConnection) conn).getSession();
    }

    @Test
    public void addColumnValidationUsesPendingAlterHistory() {
        executeUpdate("DROP TABLE IF EXISTS r4_pending");
        try {
            executeUpdate("CREATE TABLE r4_pending(a int, b int)");
            executeUpdate("INSERT INTO r4_pending VALUES(1, 2), (3, 4)");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE r4_pending DROP COLUMN a");
            // After the pending DROP COLUMN, b holds 2 and 4. Validation must
            // not combine the new layout with the unmaterialized old row [a,b].
            executeUpdate("ALTER TABLE r4_pending ADD COLUMN c int DEFAULT 5 "
                    + "CONSTRAINT r4_pending_ck CHECK (b > 1)");
            assertQueryEquals(5, "SELECT c FROM r4_pending WHERE b = 2");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertEquals(2, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'R4_PENDING'"));
            assertQueryEquals(2, "SELECT b FROM r4_pending WHERE a = 1");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS r4_pending");
        }
    }

    @Test
    public void unknownDefaultsDoNotBypassValidationAsNull() {
        executeUpdate("DROP TABLE IF EXISTS r4_unk_nn");
        executeUpdate("DROP TABLE IF EXISTS r4_unk_u");
        executeUpdate("DROP TABLE IF EXISTS r4_unk_fk");
        executeUpdate("DROP TABLE IF EXISTS r4_unk_p");
        try {
            executeUpdate("CREATE TABLE r4_unk_nn(a int)");
            executeUpdate("INSERT INTO r4_unk_nn VALUES(1), (2)");
            assertSqlFails(
                    "ALTER TABLE r4_unk_nn ADD COLUMN x int DEFAULT "
                            + "CASE WHEN RANDOM() < 2 THEN NULL ELSE 1 END NOT NULL",
                    ErrorCode.NULL_NOT_ALLOWED);
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'R4_UNK_NN'"));

            executeUpdate("CREATE TABLE r4_unk_u(a int)");
            executeUpdate("INSERT INTO r4_unk_u VALUES(1), (2)");
            assertSqlFails("ALTER TABLE r4_unk_u ADD COLUMN x int DEFAULT FLOOR(RANDOM() * 0) UNIQUE",
                    ErrorCode.DUPLICATE_KEY_1);
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'R4_UNK_U'"));

            executeUpdate("CREATE TABLE r4_unk_p(id int primary key)");
            executeUpdate("INSERT INTO r4_unk_p VALUES(1)");
            executeUpdate("CREATE TABLE r4_unk_fk(a int)");
            executeUpdate("INSERT INTO r4_unk_fk VALUES(1), (2)");
            assertSqlFails("ALTER TABLE r4_unk_fk ADD COLUMN pid int DEFAULT 2 REFERENCES r4_unk_p(id)",
                    ErrorCode.REFERENTIAL_INTEGRITY_VIOLATED_PARENT_MISSING_1);
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'R4_UNK_FK'"));

            // A non-constant default that satisfies every constraint must be
            // evaluated once/materialized and committed.
            executeUpdate("ALTER TABLE r4_unk_nn ADD COLUMN x int DEFAULT FLOOR(RANDOM() * 0) NOT NULL");
            assertQueryEquals("0,0", "SELECT GROUP_CONCAT(x ORDER BY a) FROM r4_unk_nn");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS r4_unk_fk");
            executeUpdate("DROP TABLE IF EXISTS r4_unk_p");
            executeUpdate("DROP TABLE IF EXISTS r4_unk_u");
            executeUpdate("DROP TABLE IF EXISTS r4_unk_nn");
        }
    }

    @Test
    public void tempTablePrevalidationMatchesTableComparison() {
        executeUpdate("DROP TABLE IF EXISTS r4_tp");
        executeUpdate("DROP TABLE IF EXISTS r4_tc");
        executeUpdate("DROP TABLE IF EXISTS r4_du");
        executeUpdate("DROP TABLE IF EXISTS r4_ci");
        executeUpdate("DROP TABLE IF EXISTS r4_cs");
        try {
            executeUpdate("CREATE LOCAL TEMPORARY TABLE r4_tp(id DECIMAL(10, 2) PRIMARY KEY)");
            executeUpdate("INSERT INTO r4_tp VALUES(1.00)");
            executeUpdate("CREATE LOCAL TEMPORARY TABLE r4_tc(id int, pid int)");
            executeUpdate("INSERT INTO r4_tc VALUES(1, 1)");
            executeUpdate("ALTER TABLE r4_tc ADD CONSTRAINT r4_tc_fk FOREIGN KEY(pid) "
                    + "REFERENCES r4_tp(id)");

            executeUpdate(
                    "CREATE LOCAL TEMPORARY TABLE r4_du(id int, d DECIMAL(10, 2))");
            executeUpdate("INSERT INTO r4_du VALUES(1, 1.0), (2, 1.00)");
            assertSqlFails("ALTER TABLE r4_du ADD CONSTRAINT r4_du_u UNIQUE(d)",
                    ErrorCode.DUPLICATE_KEY_1);

            executeUpdate("CREATE LOCAL TEMPORARY TABLE r4_ci(s VARCHAR_IGNORECASE)");
            executeUpdate("INSERT INTO r4_ci VALUES('a'), ('A')");
            assertSqlFails("CREATE UNIQUE INDEX r4_ci_u ON r4_ci(s)",
                    ErrorCode.DUPLICATE_KEY_1);

            executeUpdate("CREATE LOCAL TEMPORARY TABLE r4_cs(s VARCHAR)");
            executeUpdate("INSERT INTO r4_cs VALUES('a'), ('A')");
            executeUpdate("CREATE UNIQUE INDEX r4_cs_u ON r4_cs(s)");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS r4_cs");
            executeUpdate("DROP TABLE IF EXISTS r4_ci");
            executeUpdate("DROP TABLE IF EXISTS r4_du");
            executeUpdate("DROP TABLE IF EXISTS r4_tc");
            executeUpdate("DROP TABLE IF EXISTS r4_tp");
        }
    }

    @Test
    public void sequenceSnapshotsAreNotExposedOrCommittedMidTransaction() throws Exception {
        executeUpdate("DROP SEQUENCE IF EXISTS r4_seq_rb");
        executeUpdate("DROP SEQUENCE IF EXISTS r4_seq_commit");
        try {
            Database db = serverSession().getDatabase();
            Schema schema = db.findSchema(null, "PUBLIC");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("CREATE SEQUENCE r4_seq_rb START WITH 1");
            assertQueryEquals(1, "SELECT NEXTVAL('r4_seq_rb')");
            // Mid-transaction sequence lock release must not expose this
            // uncommitted sequence through a null-session committed lookup.
            assertNull(schema.findSequence(null, "R4_SEQ_RB"));
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertNull(schema.findSequence(null, "R4_SEQ_RB"));
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SEQUENCES "
                    + "WHERE SEQUENCE_NAME = 'R4_SEQ_RB'"));

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("CREATE SEQUENCE r4_seq_commit START WITH 1");
            assertQueryEquals(1, "SELECT NEXTVAL('r4_seq_commit')");
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertNotNull(schema.findSequence(null, "R4_SEQ_COMMIT"));
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SEQUENCES "
                    + "WHERE SEQUENCE_NAME = 'R4_SEQ_COMMIT'"));
            assertQueryEquals(2, "SELECT NEXTVAL('r4_seq_commit')");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP SEQUENCE IF EXISTS r4_seq_commit");
            executeUpdate("DROP SEQUENCE IF EXISTS r4_seq_rb");
        }
    }

    @Test
    public void columnIdentitySurvivesCloneCopyAndTypeChangeRollback() {
        executeUpdate("DROP TABLE IF EXISTS r4_id");
        try {
            executeUpdate("CREATE TABLE r4_id(a int, b varchar(10))");
            executeUpdate("INSERT INTO r4_id VALUES(1, '7')");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE r4_id ALTER COLUMN b SET EXPRESSION AS (CAST(a AS VARCHAR(10)))");
            executeUpdate("ALTER TABLE r4_id ALTER COLUMN b DROP EXPRESSION");
            executeUpdate("ALTER TABLE r4_id ALTER COLUMN b VARCHAR(20)");
            assertQueryEquals("1", "SELECT b FROM r4_id WHERE a = 1");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals("7", "SELECT b FROM r4_id WHERE a = 1");
            executeUpdate("UPDATE r4_id SET b = '55' WHERE a = 1");
            assertQueryEquals("55", "SELECT b FROM r4_id WHERE a = 1");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS r4_id");
        }
    }

    @Test
    public void explicitRollbackRevertsColumnAndConstraintDdl() {
        executeUpdate("DROP TABLE IF EXISTS r4_rb");
        executeUpdate("DROP TABLE IF EXISTS r4_rb_a");
        try {
            executeUpdate("CREATE TABLE r4_rb(a int, b int UNIQUE)");
            executeUpdate("INSERT INTO r4_rb VALUES(1, 7), (2, 8)");
            executeUpdate("ALTER TABLE r4_rb RENAME COLUMN b TO c");
            executeUpdate("ALTER TABLE r4_rb RENAME COLUMN c TO b");

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE r4_rb RENAME COLUMN b TO c");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'R4_RB' AND COLUMN_NAME = 'B'"));

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE r4_rb DROP COLUMN b");
            assertQueryEquals(1, "SELECT a FROM r4_rb WHERE a = 1");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(7, "SELECT b FROM r4_rb WHERE a = 1");
            assertSqlFails("INSERT INTO r4_rb VALUES(3, 7)", ErrorCode.DUPLICATE_KEY_1);

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE r4_rb ALTER COLUMN b BIGINT");
            assertQueryEquals(7, "SELECT b FROM r4_rb WHERE a = 1");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertEquals(4, count("SELECT DATA_TYPE FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'R4_RB' AND COLUMN_NAME = 'B'"));

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE r4_rb ALTER COLUMN a SET DEFAULT 9");
            executeUpdate("ALTER TABLE r4_rb ALTER COLUMN a SET NOT NULL");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertEquals("YES", String.valueOf(queryObject("SELECT IS_NULLABLE FROM "
                    + "INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME = 'R4_RB' "
                    + "AND COLUMN_NAME = 'A'")));
            assertQueryNull("SELECT COLUMN_DEFAULT FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'R4_RB' AND COLUMN_NAME = 'A'");

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE r4_rb ALTER COLUMN a SET DEFAULT 42");
            executeUpdate("ALTER TABLE r4_rb ALTER COLUMN a DROP DEFAULT");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryNull("SELECT COLUMN_DEFAULT FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'R4_RB' AND COLUMN_NAME = 'A'");
            executeUpdate("ALTER TABLE r4_rb ALTER COLUMN a SET DEFAULT 11");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE r4_rb ALTER COLUMN a DROP DEFAULT");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals("11", "SELECT COLUMN_DEFAULT FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'R4_RB' AND COLUMN_NAME = 'A'");
            executeUpdate("ALTER TABLE r4_rb ALTER COLUMN a DROP DEFAULT");

            executeUpdate("CREATE TABLE r4_rb_a(a int CONSTRAINT r4_ck CHECK (a > 0) "
                    + "CONSTRAINT r4_nn NOT NULL)");
            executeUpdate("INSERT INTO r4_rb_a VALUES(1)");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE r4_rb_a ALTER CONSTRAINT r4_ck NOT ENFORCED");
            executeUpdate("ALTER TABLE r4_rb_a RENAME CONSTRAINT r4_ck TO r4_ck2");
            executeUpdate("ALTER TABLE r4_rb_a RENAME CONSTRAINT r4_nn TO r4_nn2");
            executeUpdate("ALTER TABLE r4_rb_a DROP CONSTRAINT r4_nn2");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertSqlFails("INSERT INTO r4_rb_a VALUES(-1)",
                    ErrorCode.CHECK_CONSTRAINT_VIOLATED_1);
            assertSqlFails("INSERT INTO r4_rb_a VALUES(NULL)", ErrorCode.NULL_NOT_ALLOWED);
            assertEquals(2, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.CONSTRAINTS "
                    + "WHERE TABLE_NAME = 'R4_RB_A' AND CONSTRAINT_NAME IN ('R4_CK', 'R4_NN')"));
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS r4_rb_a");
            executeUpdate("DROP TABLE IF EXISTS r4_rb");
        }
    }

    @Test
    public void createAndDropIndexRollbackKeepTableAndSchemaConsistent() {
        executeUpdate("DROP TABLE IF EXISTS r4_idx");
        try {
            executeUpdate("CREATE TABLE r4_idx(a int, b int)");
            executeUpdate("CREATE UNIQUE INDEX r4_idx_u ON r4_idx(b)");
            executeUpdate("INSERT INTO r4_idx VALUES(1, 7), (2, 8)");

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("DROP INDEX r4_idx_u");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.INDEXES "
                    + "WHERE TABLE_NAME = 'R4_IDX' AND INDEX_NAME = 'R4_IDX_U'"));
            assertSqlFails("INSERT INTO r4_idx VALUES(3, 7)", ErrorCode.DUPLICATE_KEY_1);

            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("CREATE INDEX r4_idx_a ON r4_idx(a)");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.INDEXES "
                    + "WHERE TABLE_NAME = 'R4_IDX' AND INDEX_NAME = 'R4_IDX_A'"));
            executeUpdate("INSERT INTO r4_idx VALUES(3, 9)");
            assertQueryEquals(1, "SELECT COUNT(*) FROM r4_idx WHERE a = 3");

            executeUpdate("DROP INDEX r4_idx_u");
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.INDEXES "
                    + "WHERE TABLE_NAME = 'R4_IDX' AND INDEX_NAME = 'R4_IDX_U'"));
            executeUpdate("CREATE UNIQUE INDEX r4_idx_u ON r4_idx(b)");
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.INDEXES "
                    + "WHERE TABLE_NAME = 'R4_IDX' AND INDEX_NAME = 'R4_IDX_U'"));
            assertQueryEquals(1, "SELECT COUNT(*) FROM r4_idx WHERE b = 9");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS r4_idx");
        }
    }

    @Test
    public void historyCleanupAndGeneratedSequenceDefaults() {
        executeUpdate("DROP TABLE IF EXISTS r4_hist");
        executeUpdate("DROP VIEW IF EXISTS r4_view");
        executeUpdate("DROP TABLE IF EXISTS r4_gen");
        executeUpdate("DROP TABLE IF EXISTS r4_gseq");
        executeUpdate("DROP TABLE IF EXISTS r4_seq");
        executeUpdate("DROP TABLE IF EXISTS r4_seqt");
        executeUpdate("DROP SEQUENCE IF EXISTS r4_s_gen");
        executeUpdate("DROP SEQUENCE IF EXISTS r4_s_fail");
        executeUpdate("DROP SEQUENCE IF EXISTS r4_s_multi");
        try {
            executeUpdate("CREATE TABLE r4_hist(a int, b int)");
            executeUpdate("INSERT INTO r4_hist VALUES(1, 2)");
            executeUpdate("CREATE VIEW r4_view AS SELECT a FROM r4_hist");
            int histBefore = count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY h "
                    + "WHERE h.ID = (SELECT ID FROM INFORMATION_SCHEMA.TABLES "
                    + "WHERE TABLE_NAME = 'R4_HIST')");
            assertSqlFails("ALTER TABLE r4_hist DROP COLUMN a",
                    ErrorCode.COLUMN_IS_REFERENCED_1);
            assertEquals(histBefore, count(
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY h "
                            + "WHERE h.ID = (SELECT ID FROM INFORMATION_SCHEMA.TABLES "
                            + "WHERE TABLE_NAME = 'R4_HIST')"));
            assertEquals(2, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'R4_HIST'"));

            executeUpdate("CREATE TABLE r4_gen(a int)");
            executeUpdate("INSERT INTO r4_gen VALUES(1), (2), (3)");
            int genHistBefore = count(
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY h "
                            + "WHERE h.ID = (SELECT ID FROM INFORMATION_SCHEMA.TABLES "
                            + "WHERE TABLE_NAME = 'R4_GEN')");
            assertSqlFails("ALTER TABLE r4_gen ADD COLUMN b int GENERATED ALWAYS AS "
                    + "(10 / (a - 2)) STORED", ErrorCode.DIVISION_BY_ZERO_1);
            assertEquals(genHistBefore, count(
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_ALTER_HISTORY h "
                            + "WHERE h.ID = (SELECT ID FROM INFORMATION_SCHEMA.TABLES "
                            + "WHERE TABLE_NAME = 'R4_GEN')"));
            assertQueryEquals("1,2,3", "SELECT GROUP_CONCAT(a ORDER BY a) FROM r4_gen");

            executeUpdate("CREATE SEQUENCE r4_s_gen START WITH 1");
            executeUpdate("CREATE TABLE r4_gseq(a int)");
            executeUpdate("INSERT INTO r4_gseq VALUES(1), (2)");
            executeUpdate("ALTER TABLE r4_gseq ADD COLUMN g bigint GENERATED ALWAYS AS "
                    + "(NEXTVAL('r4_s_gen')) STORED CHECK (g <= 2)");
            assertQueryEquals("1,2", "SELECT GROUP_CONCAT(g ORDER BY a) FROM r4_gseq");
            assertQueryEquals(3, "SELECT NEXTVAL('r4_s_gen')");

            executeUpdate("CREATE SEQUENCE r4_s_multi START WITH 1");
            executeUpdate("CREATE TABLE r4_seq(a int)");
            executeUpdate("INSERT INTO r4_seq VALUES(1), (2)");
            executeUpdate("ALTER TABLE r4_seq ADD COLUMN (b int DEFAULT NEXTVAL('r4_s_multi'), "
                    + "c int DEFAULT NEXTVAL('r4_s_multi'))");
            assertQueryEquals("1,3", "SELECT GROUP_CONCAT(b ORDER BY a) FROM r4_seq");
            assertQueryEquals("2,4", "SELECT GROUP_CONCAT(c ORDER BY a) FROM r4_seq");
            assertQueryEquals(5, "SELECT NEXTVAL('r4_s_multi')");

            executeUpdate("DROP SEQUENCE IF EXISTS r4_s_fail");
            executeUpdate("CREATE SEQUENCE r4_s_fail START WITH -10");
            executeUpdate("CREATE TABLE r4_seqt(a int)");
            executeUpdate("INSERT INTO r4_seqt VALUES(1)");
            assertSqlFails("ALTER TABLE r4_seqt ADD COLUMN (b int DEFAULT NEXTVAL('r4_s_fail'), "
                    + "c int DEFAULT NEXTVAL('r4_s_fail') CHECK (c = -8))",
                    ErrorCode.CHECK_CONSTRAINT_VIOLATED_1);
            assertQueryEquals(-10, "SELECT NEXTVAL('r4_s_fail')");
            executeUpdate("DROP TABLE r4_seqt");
            executeUpdate("DROP SEQUENCE r4_s_fail");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS r4_seqt");
            executeUpdate("DROP TABLE IF EXISTS r4_seq");
            executeUpdate("DROP TABLE IF EXISTS r4_gseq");
            executeUpdate("DROP SEQUENCE IF EXISTS r4_s_gen");
            executeUpdate("DROP SEQUENCE IF EXISTS r4_s_fail");
            executeUpdate("DROP SEQUENCE IF EXISTS r4_s_multi");
            executeUpdate("DROP TABLE IF EXISTS r4_gen");
            executeUpdate("DROP VIEW IF EXISTS r4_view");
            executeUpdate("DROP TABLE IF EXISTS r4_hist");
        }
    }

    @Test
    public void expressionSnapshotRollbackAndRenameRollbackUseStableIdentity() {
        executeUpdate("DROP TABLE IF EXISTS r4_expr");
        try {
            executeUpdate("CREATE TABLE r4_expr(a int, b int)");
            executeUpdate("INSERT INTO r4_expr VALUES(1, 7)");
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("ALTER TABLE r4_expr ALTER COLUMN b SET EXPRESSION AS (a * 10)");
            executeUpdate("ALTER TABLE r4_expr RENAME COLUMN b TO c");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'R4_EXPR' AND COLUMN_NAME = 'B'"));
            assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_NAME = 'R4_EXPR' AND COLUMN_NAME = 'C'"));
            assertQueryEquals(7, "SELECT b FROM r4_expr WHERE a = 1");
            executeUpdate("UPDATE r4_expr SET b = 55 WHERE a = 1");
            assertQueryEquals(55, "SELECT b FROM r4_expr WHERE a = 1");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS r4_expr");
        }
    }

    @Test
    public void alterUserRenameRejectsExistingRoleName() {
        executeUpdate("DROP USER IF EXISTS r4_user");
        executeUpdate("DROP ROLE IF EXISTS r4_role");
        try {
            executeUpdate("CREATE ROLE r4_role");
            executeUpdate("CREATE USER r4_user PASSWORD 'abc'");
            assertSqlFails("ALTER USER r4_user RENAME TO r4_role",
                    ErrorCode.ROLE_ALREADY_EXISTS_1);
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.USERS "
                    + "WHERE NAME = 'R4_USER'"));
        } finally {
            executeUpdate("DROP USER IF EXISTS r4_user");
            executeUpdate("DROP ROLE IF EXISTS r4_role");
        }
    }
}
