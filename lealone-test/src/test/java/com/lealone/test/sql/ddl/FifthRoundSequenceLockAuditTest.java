/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.Database;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Fifth-round audit: non-transactional sequence operations may only release
 * locks actually acquired by that operation. Repeated NEXTVAL inside an
 * uncommitted DDL transaction must not release the outer schema lock and
 * promote the uncommitted sequence snapshot.
 */
public class FifthRoundSequenceLockAuditTest extends SqlAssertTestBase {

    private ServerSession serverSession() {
        return (ServerSession) ((JdbcConnection) conn).getSession();
    }

    private Schema publicSchema() {
        Database db = serverSession().getDatabase();
        return db.findSchema(null, "PUBLIC");
    }

    private void dropSequence(String name) {
        executeUpdate("DROP SEQUENCE IF EXISTS " + name);
    }

    @Test
    public void repeatedNextvalOnUncommittedSequenceKeepsOuterSchemaLock() {
        String seq = "fr5_nt_uncommitted";
        dropSequence(seq);
        try {
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1");
            Schema schema = publicSchema();
            for (long i = 1; i <= 5; i++) {
                assertQueryEquals(i, "SELECT NEXTVAL('" + seq + "')");
                // 非事务序列的NEXTVAL只能释放自己新加的锁，不能释放外层CREATE SEQUENCE的schema锁
                assertNull("repeated NEXTVAL must not commit uncommitted sequence snapshot",
                        schema.findSequence(null, seq.toUpperCase()));
            }
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertNull(schema.findSequence(null, seq.toUpperCase()));
            assertQueryEquals(0,
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SEQUENCES WHERE SEQUENCE_NAME = '"
                            + seq.toUpperCase() + "'");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            dropSequence(seq);
        }
    }

    @Test
    public void repeatedNextvalOnCommittedSequenceWithinTransaction() {
        String seq = "fr5_nt_repeat";
        dropSequence(seq);
        try {
            executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1");
            executeUpdate("SET AUTOCOMMIT FALSE");
            assertQueryEquals(1L, "SELECT NEXTVAL('" + seq + "')");
            assertQueryEquals(2L, "SELECT NEXTVAL('" + seq + "')");
            assertQueryEquals(3L, "SELECT NEXTVAL('" + seq + "')");
            executeUpdate("COMMIT");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(4L, "SELECT NEXTVAL('" + seq + "')");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            dropSequence(seq);
        }
    }

    @Test
    public void autoIncrementSequenceUpdateInExplicitTransactionKeepsCallerLocks() {
        executeUpdate("DROP TABLE IF EXISTS fr5_ai");
        try {
            executeUpdate("SET AUTOCOMMIT FALSE");
            executeUpdate("CREATE TABLE fr5_ai(id BIGINT AUTO_INCREMENT PRIMARY KEY, v INT)");
            executeUpdate("INSERT INTO fr5_ai(v) VALUES(10)");
            executeUpdate("INSERT INTO fr5_ai(v) VALUES(20)");
            assertQueryEquals("10,20", "SELECT GROUP_CONCAT(v ORDER BY v) FROM fr5_ai");
            executeUpdate("ROLLBACK");
            executeUpdate("SET AUTOCOMMIT TRUE");
            assertQueryEquals(0,
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME = 'FR5_AI'");
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS fr5_ai");
        }
    }
}
