/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.session.ServerSession;
import com.lealone.sql.SQLStatement;
import com.lealone.sql.dml.TransactionStatement;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * PostgreSQL 19 CHECKPOINT options: MODE FAST/SPREAD and FLUSH_UNLOGGED.
 */
public class Pg19CheckpointOptionsCompatTest extends SqlAssertTestBase {

    @Test
    public void checkpointOptionsParseAndExecute() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS pg19_ckpt");
        executeUpdate("CREATE TABLE pg19_ckpt(id int primary key, v varchar(20))");
        try {
            executeUpdate("INSERT INTO pg19_ckpt VALUES(1, 'a')");
            executeUpdate("CHECKPOINT");
            executeUpdate("CHECKPOINT SYNC");
            executeUpdate("CHECKPOINT (MODE FAST)");
            executeUpdate("CHECKPOINT (MODE SPREAD)");
            executeUpdate("CHECKPOINT (FLUSH_UNLOGGED)");
            executeUpdate("CHECKPOINT FLUSH_UNLOGGED");
            executeUpdate("CHECKPOINT (MODE FAST, FLUSH_UNLOGGED)");
            executeUpdate("CHECKPOINT (MODE SPREAD, FLUSH_UNLOGGED)");
            assertQueryEquals(1, "SELECT id FROM pg19_ckpt");

            ServerSession session = (ServerSession) ((JdbcConnection) conn).getSession();
            TransactionStatement fast = (TransactionStatement) session
                    .prepareStatement("CHECKPOINT (MODE FAST)");
            assertEquals(SQLStatement.CHECKPOINT, fast.getType());
            assertEquals(TransactionStatement.CHECKPOINT_MODE_FAST, fast.getCheckpointMode());
            assertFalse(fast.isFlushUnlogged());

            TransactionStatement spread = (TransactionStatement) session
                    .prepareStatement("CHECKPOINT (MODE SPREAD, FLUSH_UNLOGGED)");
            assertEquals(TransactionStatement.CHECKPOINT_MODE_SPREAD, spread.getCheckpointMode());
            assertTrue(spread.isFlushUnlogged());

            TransactionStatement flush = (TransactionStatement) session
                    .prepareStatement("CHECKPOINT (FLUSH_UNLOGGED)");
            assertEquals(TransactionStatement.CHECKPOINT_MODE_DEFAULT, flush.getCheckpointMode());
            assertTrue(flush.isFlushUnlogged());

            TransactionStatement sync = (TransactionStatement) session.prepareStatement("CHECKPOINT SYNC");
            assertTrue(sync.isCheckpointSync());
        } finally {
            executeUpdate("DROP TABLE IF EXISTS pg19_ckpt");
        }
    }

    @Test
    public void checkpointOptionsValidation() {
        assertSqlFails("CHECKPOINT ()");
        assertSqlFails("CHECKPOINT (MODE)");
        assertSqlFails("CHECKPOINT (MODE SLOW)");
        assertSqlFails("CHECKPOINT (MODE FAST, MODE SPREAD)");
        assertSqlFails("CHECKPOINT (FLUSH_UNLOGGED, FLUSH_UNLOGGED)");
        assertSqlFails("CHECKPOINT (UNKNOWN_OPTION)");
    }
}
