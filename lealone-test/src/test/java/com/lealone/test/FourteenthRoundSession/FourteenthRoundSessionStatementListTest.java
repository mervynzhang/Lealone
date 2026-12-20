/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.FourteenthRoundSession;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.ConnectionSetting;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.scheduler.InternalScheduler;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.SessionStatus;
import com.lealone.sql.PreparedSQLStatement;
import com.lealone.sql.SQLStatement;
import com.lealone.sql.StatementBase;
import com.lealone.sql.StatementList;
import com.lealone.sql.executor.YieldableBase;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Round-14 Phase A StatementList nested session commit/rollback failure
 * regressions. The nested session commit/rollback exceptions must be caught
 * and attached to the outer yieldable's pending exception so the outer
 * response is an error (never a silent success), even when rollback also
 * throws.
 */
public class FourteenthRoundSessionStatementListTest extends SqlAssertTestBase {

    public FourteenthRoundSessionStatementListTest() {
        addConnectionParameter(ConnectionSetting.IS_SHARED, "false");
    }

    private static final class TestOuterSession extends ServerSession {
        TestNestedSession nested;

        TestOuterSession(ServerSession source) {
            super(source.getDatabase(), source.getUser(), 900000 + source.getId());
            setScheduler(source.getScheduler());
        }

        @Override
        public ServerSession createNestedSession() {
            nested = new TestNestedSession(getDatabase(), getUser(), getId() + 100000,
                    getScheduler());
            nested.setAutoCommit(isAutoCommit());
            return nested;
        }

        @Override
        public void startCurrentCommand(PreparedSQLStatement statement) {
        }

        @Override
        public <T> void stopCurrentCommand(PreparedSQLStatement statement,
                AsyncResultHandler<T> asyncHandler, AsyncResult<T> asyncResult) {
        }

        @Override
        public void rollbackCurrentCommand() {
        }

        @Override
        public void checkDdlAllowed(PreparedSQLStatement statement) {
        }
    }

    private static final class TestNestedSession extends ServerSession {
        boolean failAsyncCommit;
        boolean failRollback;
        int asyncCommitCalls;
        int rollbackCalls;
        PreparedSQLStatement.YieldableCommand captured;

        TestNestedSession(com.lealone.db.Database db, com.lealone.db.auth.User user, int id,
                InternalScheduler scheduler) {
            super(db, user, id);
            setScheduler(scheduler);
        }

        @Override
        public void setYieldableCommand(PreparedSQLStatement.YieldableCommand command) {
            captured = command;
        }

        @Override
        public PreparedSQLStatement.YieldableCommand getYieldableCommand() {
            return captured;
        }

        @Override
        public void startCurrentCommand(PreparedSQLStatement statement) {
        }

        @Override
        public <T> void stopCurrentCommand(PreparedSQLStatement statement,
                AsyncResultHandler<T> asyncHandler, AsyncResult<T> asyncResult) {
            if (asyncHandler != null && asyncResult != null)
                asyncHandler.handle(asyncResult);
        }

        @Override
        public void asyncCommit() {
            asyncCommitCalls++;
            if (failAsyncCommit)
                throw new RuntimeException("r14 nested commit failure");
        }

        @Override
        public void rollback() {
            rollbackCalls++;
            if (failRollback)
                throw new RuntimeException("r14 nested rollback failure");
        }
    }

    private static final class TestStatement extends StatementBase {
        boolean fail;

        TestStatement(ServerSession session) {
            super(session);
            setSQL("R14_TEST_STATEMENT");
        }

        @Override
        public int getType() {
            return SQLStatement.UPDATE;
        }

        @Override
        public boolean isQuery() {
            return false;
        }

        @Override
        public int update() {
            if (fail)
                throw new RuntimeException("r14 substatement failure");
            return 1;
        }
    }

    private static boolean messageContains(Throwable t, String expected) {
        Throwable current = t;
        while (current != null) {
            if (current.getMessage() != null && current.getMessage().contains(expected))
                return true;
            for (Throwable suppressed : current.getSuppressed()) {
                if (messageContains(suppressed, expected))
                    return true;
            }
            Throwable next = current.getCause();
            if (next == current)
                break;
            current = next;
        }
        return false;
    }

    private TestOuterSession newOuterSession() throws Exception {
        Connection c = null;
        try {
            c = getConnection();
            ServerSession source = (ServerSession) ((JdbcConnection) c).getSession();
            return new TestOuterSession(source);
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    private static AsyncResult<Integer> drive(TestOuterSession outer, boolean statementFail,
            boolean failCommit, boolean failRollback, List<Throwable> escaped,
            int[] state) throws Exception {
        outer.setAutoCommit(state[0] == 1);
        TestStatement stmt = new TestStatement(outer);
        stmt.fail = statementFail;
        List<AsyncResult<Integer>> results = new ArrayList<>();
        StatementList list = new StatementList(outer, stmt, "");
        YieldableBase<Integer> yieldable = (YieldableBase<Integer>) list
                .createYieldableUpdate(ar -> results.add(ar));
        TestNestedSession nested = outer.nested;
        assertNotNull("StatementList must create nested session", nested);
        nested.failAsyncCommit = failCommit;
        nested.failRollback = failRollback;
        try {
            yieldable.run();
            assertNotNull("nested session must receive the inner yieldable command",
                    nested.captured);
            nested.captured.run();
            if (!yieldable.isStopped())
                yieldable.run();
        } catch (Throwable t) {
            escaped.add(t);
        }
        state[1] = nested.asyncCommitCalls;
        state[2] = nested.rollbackCalls;
        return results.isEmpty() ? null : results.get(0);
    }

    @Test(timeout = 60000)
    public void autoCommitNestedCommitFailureSurfacesErrorInsteadOfSuccess() throws Exception {
        TestOuterSession outer = newOuterSession();
        List<Throwable> escaped = new ArrayList<>();
        int[] state = new int[] { 1, 0, 0 };
        AsyncResult<Integer> result = drive(outer, false, true, false, escaped, state);
        assertTrue("nested commit failure must not escape the yieldable callback: " + escaped,
                escaped.isEmpty());
        assertNotNull("outer must complete with an error result", result);
        assertFalse("client must not see success when nested commit failed", result.isSucceeded());
        assertTrue("error must carry nested commit failure: " + result.getCause(),
                messageContains(result.getCause(), "r14 nested commit failure"));
        assertEquals(1, state[1] /* asyncCommitCalls */);
        assertEquals(1, state[2] /* rollbackCalls */);
    }

    @Test(timeout = 60000)
    public void autoCommitNestedCommitAndRollbackFailuresBothSurface() throws Exception {
        TestOuterSession outer = newOuterSession();
        List<Throwable> escaped = new ArrayList<>();
        int[] state = new int[] { 1, 0, 0 };
        AsyncResult<Integer> result = drive(outer, false, true, true, escaped, state);
        assertTrue("nested failures must not escape callback: " + escaped, escaped.isEmpty());
        assertNotNull(result);
        assertFalse(result.isSucceeded());
        assertTrue("error must carry nested commit failure: " + result.getCause(),
                messageContains(result.getCause(), "r14 nested commit failure"));
        assertTrue("rollback failure must be attached as suppressed: " + result.getCause(),
                messageContains(result.getCause(), "r14 nested rollback failure"));
        assertEquals(1, state[1]);
        assertEquals(1, state[2]);
    }

    @Test(timeout = 60000)
    public void manualTransactionSubstatementAndRollbackFailuresSurfaceOriginalError()
            throws Exception {
        TestOuterSession outer = newOuterSession();
        List<Throwable> escaped = new ArrayList<>();
        int[] state = new int[] { 0, 0, 0 };
        AsyncResult<Integer> result = drive(outer, true, false, true, escaped, state);
        assertTrue("rollback failure must not escape callback: " + escaped, escaped.isEmpty());
        assertNotNull("outer must complete with substatement error", result);
        assertFalse(result.isSucceeded());
        assertTrue("error must carry substatement failure: " + result.getCause(),
                messageContains(result.getCause(), "r14 substatement failure"));
        assertTrue("rollback failure must be attached as suppressed: " + result.getCause(),
                messageContains(result.getCause(), "r14 nested rollback failure"));
        assertEquals(0, state[1]);
        assertEquals(1, state[2]);
    }

    @Test(timeout = 60000)
    public void autoCommitSubstatementAndRollbackFailuresSurfaceOriginalError() throws Exception {
        TestOuterSession outer = newOuterSession();
        List<Throwable> escaped = new ArrayList<>();
        int[] state = new int[] { 1, 0, 0 };
        AsyncResult<Integer> result = drive(outer, true, false, true, escaped, state);
        assertTrue("rollback failure must not escape callback: " + escaped, escaped.isEmpty());
        assertNotNull(result);
        assertFalse(result.isSucceeded());
        assertTrue("error must carry substatement failure: " + result.getCause(),
                messageContains(result.getCause(), "r14 substatement failure"));
        assertTrue("rollback failure must be attached as suppressed: " + result.getCause(),
                messageContains(result.getCause(), "r14 nested rollback failure"));
        assertEquals(0, state[1]);
        assertEquals(1, state[2]);
    }
}
