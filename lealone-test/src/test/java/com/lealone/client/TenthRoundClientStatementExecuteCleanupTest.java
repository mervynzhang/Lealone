/*
 * Tenth-round audit regression test: JdbcStatement.execute(sql) old-protocol /
 * replication branch must close the prepared command and clear executingCommand
 * when prepare(false) throws synchronously or returns a failed future.
 */
package com.lealone.client;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Field;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.client.jdbc.JdbcStatement;
import com.lealone.db.async.Future;
import com.lealone.db.command.CommandParameter;
import com.lealone.db.command.SQLCommand;
import com.lealone.db.result.Result;
import com.lealone.db.session.DelegatedSession;
import com.lealone.db.session.Session;
import com.lealone.db.value.Value;
import com.lealone.test.sql.SqlAssertTestBase;

public class TenthRoundClientStatementExecuteCleanupTest extends SqlAssertTestBase {

    private static final class PrepareFailureCommand implements SQLCommand {
        final boolean failSync;
        volatile boolean prepareCalled;
        volatile boolean closed;

        PrepareFailureCommand(boolean failSync) {
            this.failSync = failSync;
        }

        @Override
        public int getType() {
            return 0;
        }

        @Override
        public int getFetchSize() {
            return 0;
        }

        @Override
        public void setFetchSize(int fetchSize) {
        }

        @Override
        public List<? extends CommandParameter> getParameters() {
            return new ArrayList<>(0);
        }

        @Override
        public Future<Result> getMetaData() {
            return Future.succeededFuture(null);
        }

        @Override
        public boolean isQuery() {
            return false;
        }

        @Override
        public Future<Result> executeQuery(int maxRows, boolean scrollable,
                Value[] parameterValues) {
            throw new AssertionError("executeQuery must not run when prepare fails");
        }

        @Override
        public Future<Integer> executeUpdate() {
            throw new AssertionError("executeUpdate must not run when prepare fails");
        }

        @Override
        public Future<Integer> executeUpdate(Value[] parameterValues) {
            throw new AssertionError("executeUpdate must not run when prepare fails");
        }

        @Override
        public Future<Boolean> prepare(boolean readParams) {
            prepareCalled = true;
            if (failSync)
                throw new RuntimeException("synthetic synchronous prepare failure");
            return Future.failedFuture(new RuntimeException("synthetic failed prepare future"));
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static Object executingCommand(JdbcStatement st) throws Exception {
        Field field = JdbcStatement.class.getDeclaredField("executingCommand");
        field.setAccessible(true);
        return field.get(st);
    }

    private void runPrepareFailureCase(boolean failSync) throws Exception {
        JdbcConnection jdbc = (JdbcConnection) conn;
        Session real = jdbc.getSession();
        PrepareFailureCommand command = new PrepareFailureCommand(failSync);
        Session fake = new DelegatedSession(real) {
            @Override
            public boolean isServer() {
                // Force JdbcConnection.isClientProtocolVersionGte8() to take the old
                // protocol / replication prepare(false) branch.
                return true;
            }

            @Override
            public SQLCommand createSQLCommand(String sql, int fetchSize, boolean prepared) {
                assertTrue("execute(sql) old branch must create a prepared command", prepared);
                return command;
            }
        };
        jdbc.setSession(fake);
        Statement st = null;
        try {
            st = jdbc.createStatement();
            try {
                st.execute("SELECT 1");
                fail("expected execute(sql) failure when prepare(false) fails");
            } catch (SQLException expected) {
                // expected
            }
            assertTrue("prepare(false) must have been called", command.prepareCalled);
            assertTrue("command must be closed when prepare(false) fails", command.closed);
            assertNull("executingCommand must be cleared when prepare(false) fails",
                    executingCommand((JdbcStatement) st));
        } finally {
            jdbc.setSession(real);
            if (st != null)
                st.close();
        }
    }

    @Test(timeout = 10000)
    public void executeStringPrepareSyncExceptionClosesCommandAndClearsExecutingCommand()
            throws Exception {
        runPrepareFailureCase(true);
    }

    @Test(timeout = 10000)
    public void executeStringPrepareFailedFutureClosesCommandAndClearsExecutingCommand()
            throws Exception {
        runPrepareFailureCase(false);
    }
}
