/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db.SeventeenthRoundTdo;

import java.lang.reflect.Field;

import org.junit.Test;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.result.Result;
import com.lealone.db.schema.Sequence;
import com.lealone.db.session.ServerSession;
import com.lealone.test.db.DbObjectTestBase;

/**
 * Round-17 Sequence regressions: a failed command whose sequence lock handler
 * runs with an invalidated command serial must still clear
 * transaction/lock/oldRow/acquiredLocks/rollbackSnapshot state and restore the
 * pre-failure snapshot instead of silently returning early.
 */
public class SeventeenthRoundTdoSequenceTest extends DbObjectTestBase {

    public SeventeenthRoundTdoSequenceTest() {
        super("R17TdoSequenceDb");
    }

    private void dropQuietly(String sql) {
        try {
            executeUpdate(sql);
        } catch (Throwable ignore) {
        }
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

    private long nextValue(String seq) {
        Result r = executeQuery("SELECT NEXT VALUE FOR " + seq);
        try {
            assertTrue(r.next());
            return r.currentRow()[0].getLong();
        } finally {
            r.close();
        }
    }

    private void assertSequenceLockStateCleared(Sequence s) throws Exception {
        assertNotNull(s);
        for (String field : new String[] { "transaction", "lock", "oldRow", "acquiredLocks",
                "rollbackSnapshot" }) {
            Field f = Sequence.class.getDeclaredField(field);
            f.setAccessible(true);
            assertNull("failed sequence command must clear " + field, f.get(s));
        }
    }

    @Test(timeout = 60000)
    public void failedAlterSequenceCleansLockStateAndMetadata() throws Exception {
        String seq = "R17_SEQ_ALT";
        dropQuietly("DROP SEQUENCE IF EXISTS " + seq);
        ServerSession tx = createSession();
        ServerSession other = createSession();
        try {
            executeUpdate("CREATE SEQUENCE " + seq + " START WITH 1 INCREMENT BY 1 MAXVALUE 100");
            tx.setAutoCommit(false);
            tx.setLockTimeout(1000);
            int locksBefore = tx.getLocks().length;
            DbException err = null;
            try {
                // Invalid MIN/MAX throws in modify() after tryLock().
                tx.executeUpdateLocal("ALTER SEQUENCE " + seq + " MINVALUE 10 MAXVALUE 5");
                fail("invalid sequence bounds must be rejected");
            } catch (DbException e) {
                err = e;
            }
            assertNotNull(err);
            assertEquals(ErrorCode.SEQUENCE_ATTRIBUTES_INVALID, err.getErrorCode());
            assertEquals("failed ALTER SEQUENCE must not leak locks", locksBefore,
                    tx.getLocks().length);
            Sequence sObj = schema.findSequence(session, seq);
            assertNotNull(sObj);
            assertEquals("failed ALTER must not change increment", 1L, sObj.getIncrement());
            assertSequenceLockStateCleared(sObj);

            // The failed command must not leave sequence.transaction pointing at
            // the current transaction (which would make later tryLock skip locking).
            tx.executeUpdateLocal("ALTER SEQUENCE " + seq + " INCREMENT BY 2");
            tx.rollback();
            tx.setAutoCommit(true);

            assertNotNull(schema.findSequence(session, seq));
            assertEquals("rolled-back ALTER must restore increment", 1L,
                    schema.findSequence(session, seq).getIncrement());
            // Another session can alter/use the sequence normally.
            other.setAutoCommit(true);
            other.setLockTimeout(1000);
            other.executeUpdateLocal("ALTER SEQUENCE " + seq + " INCREMENT BY 3");
            assertEquals(3L, schema.findSequence(session, seq).getIncrement());
            assertEquals(1L, nextValue(seq));
            assertEquals(4L, nextValue(seq));
        } finally {
            closeQuietly(other);
            closeQuietly(tx);
            dropQuietly("DROP SEQUENCE IF EXISTS " + seq);
        }
    }

    @Test(timeout = 60000)
    public void failedTransactionalNextvalRestoresSnapshotAndClearsState() throws Exception {
        String seq = "R17_SEQ_NEXT";
        String t = "R17_SEQ_NEXT_T";
        dropQuietly("DROP TABLE IF EXISTS " + t);
        dropQuietly("DROP SEQUENCE IF EXISTS " + seq);
        ServerSession tx = createSession();
        try {
            executeUpdate("CREATE SEQUENCE " + seq
                    + " START WITH 1 INCREMENT BY 1 MAXVALUE 100 TRANSACTIONAL");
            executeUpdate("CREATE TABLE " + t + "(id bigint primary key, v int CHECK(v < 10))");
            tx.setAutoCommit(false);
            tx.setLockTimeout(1000);
            DbException err = null;
            try {
                // NEXTVAL advances the transactional sequence (copy=true), then
                // the check constraint fails the statement.
                tx.executeUpdateLocal(
                        "INSERT INTO " + t + "(id,v) VALUES(NEXT VALUE FOR " + seq + ", 100)");
                fail("check constraint must fail the statement");
            } catch (DbException e) {
                err = e;
            }
            assertNotNull(err);
            assertEquals(ErrorCode.CHECK_CONSTRAINT_VIOLATED_1, err.getErrorCode());
            Sequence sObj = schema.findSequence(session, seq);
            assertSequenceLockStateCleared(sObj);
            tx.rollback();
            tx.setAutoCommit(true);
            // Snapshot rollback must restore the value advanced by the failed
            // statement so no sequence value is skipped.
            assertEquals(1L, nextValue(seq));
        } finally {
            closeQuietly(tx);
            dropQuietly("DROP TABLE IF EXISTS " + t);
            dropQuietly("DROP SEQUENCE IF EXISTS " + seq);
        }
    }

    @Test(timeout = 60000)
    public void failedAutoSequenceDefaultRestoresSnapshotAndClearsState() throws Exception {
        String seq = "R17_SEQ_AUTO";
        String t = "R17_SEQ_AUTO_T";
        dropQuietly("DROP TABLE IF EXISTS " + t);
        dropQuietly("DROP SEQUENCE IF EXISTS " + seq);
        ServerSession tx = createSession();
        try {
            executeUpdate("CREATE SEQUENCE " + seq
                    + " START WITH 5 INCREMENT BY 1 MAXVALUE 100 TRANSACTIONAL");
            executeUpdate("CREATE TABLE " + t
                    + "(id bigint DEFAULT NEXT VALUE FOR " + seq + " primary key, v int CHECK(v < 10))");
            tx.setAutoCommit(false);
            tx.setLockTimeout(1000);
            DbException err = null;
            try {
                tx.executeUpdateLocal("INSERT INTO " + t + "(v) VALUES(100)");
                fail("check constraint must fail the statement");
            } catch (DbException e) {
                err = e;
            }
            assertNotNull(err);
            assertEquals(ErrorCode.CHECK_CONSTRAINT_VIOLATED_1, err.getErrorCode());
            assertSequenceLockStateCleared(schema.findSequence(session, seq));
            tx.rollback();
            tx.setAutoCommit(true);
            assertEquals(5L, nextValue(seq));
        } finally {
            closeQuietly(tx);
            dropQuietly("DROP TABLE IF EXISTS " + t);
            dropQuietly("DROP SEQUENCE IF EXISTS " + seq);
        }
    }
}
