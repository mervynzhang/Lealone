/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.FifteenthRoundDdl;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;
import com.lealone.transaction.aote.AOTransaction;
import com.lealone.transaction.aote.AOTransactionEngine;
import com.lealone.transaction.aote.log.UndoLog;

/**
 * Round-15 High regression: a transaction whose hash/commit state has been
 * published (commitTimestamp assigned) but whose undoLog.commit has not
 * finalized yet must still count as an active writer, so DDL layout/drop gates
 * wait for ul.commit/finalize/rollback instead of interleaving with it.
 */
public class FifteenthRoundDdlPublishGateTest extends TenthRoundDdlTestSupport {

    private static final class FailingCommit {
        final CountDownLatch publishReached = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
    }

    private void installFailingUndoLog(Connection c, FailingCommit failure) throws Exception {
        ServerSession sess = (ServerSession) ((JdbcConnection) c).getSession();
        sess.setRedoLogEnabled(false);
        sess.getTransaction();
        final AOTransaction tx = (AOTransaction) sess.peekTransaction();
        UndoLog failing = new UndoLog(tx) {
            @Override
            public int commit(AOTransactionEngine te) {
                failure.publishReached.countDown();
                try {
                    if (!failure.release.await(15, TimeUnit.SECONDS)) {
                        throw DbException.get(ErrorCode.GENERAL_ERROR_1, "timeout");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                        "injected undoLog.commit failure");
            }
        };
        Field undoLogField = AOTransaction.class.getDeclaredField("undoLog");
        undoLogField.setAccessible(true);
        undoLogField.set(tx, failing);
    }

    @Test
    public void publishedUncommittedTransactionBlocksDropTableGate() throws Exception {
        final String t = "R15DDL_PUBLISH_GATE";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        executeUpdate("CREATE TABLE " + t + "(id int primary key, a int NOT NULL)");
        executeUpdate("INSERT INTO " + t + " VALUES(1,10)");
        Table table = table(t);
        Connection c1 = null;
        try {
            c1 = getConnection();
            c1.setAutoCommit(false);
            FailingCommit failure = new FailingCommit();
            installFailingUndoLog(c1, failure);
            Statement s1 = c1.createStatement();
            s1.executeUpdate("UPDATE " + t + " SET a=20 WHERE id=1");
            final Statement commitStatement = s1;
            AtomicReference<Throwable> commitResult = new AtomicReference<>();
            Thread commitThread = new Thread(() -> {
                try {
                    commitStatement.executeUpdate("COMMIT");
                    commitResult.set(new AssertionError("commit should have failed"));
                } catch (Throwable e) {
                    commitResult.set(e);
                }
            }, "r15-ddl-commit");
            commitThread.setDaemon(true);
            commitThread.start();
            assertTrue("commit did not reach publish window",
                    failure.publishReached.await(10, TimeUnit.SECONDS));
            assertTrue("published-uncommitted transaction must be an active writer",
                    table.hasActiveWriteTransaction(null));

            final String tDrop = t;
            AtomicReference<Throwable> dropResult = new AtomicReference<>();
            Thread dropThread = new Thread(() -> {
                try (Connection c = getConnection(); Statement s = c.createStatement()) {
                    s.execute("SET LOCK_TIMEOUT 10000");
                    s.executeUpdate("DROP TABLE " + tDrop);
                } catch (Throwable e) {
                    dropResult.set(e);
                }
            }, "r15-ddl-drop-gate");
            dropThread.setDaemon(true);
            dropThread.start();
            dropThread.join(300);
            assertTrue("DROP TABLE must wait for the published-uncommitted transaction",
                    dropThread.isAlive());

            failure.release.countDown();
            commitThread.join(10000);
            dropThread.join(10000);
            assertFalse("commit thread did not finish", commitThread.isAlive());
            assertFalse("drop thread did not finish", dropThread.isAlive());
            assertNotNull("commit should have failed", commitResult.get());
            assertFalse("unexpected commit AssertionError: " + commitResult.get(),
                    commitResult.get() instanceof AssertionError);
            if (dropResult.get() != null) {
                throw new AssertionError("DROP TABLE failed: " + dropResult.get(),
                        dropResult.get());
            }
            assertEquals("table must be dropped after the failed writer rolled back", 0,
                    count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME='"
                            + t + "'"));
        } finally {
            if (c1 != null) {
                try {
                    c1.rollback();
                    c1.setAutoCommit(true);
                    c1.close();
                } catch (Throwable ignore) {
                }
            }
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
