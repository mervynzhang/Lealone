/*
 * Ninth-round audit regression test: JdbcStatement.executeQuery(String) must clear
 * executingCommand and close the command when executeQuery throws synchronously.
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

public class NinthRoundClientNetStatementCleanupTest extends SqlAssertTestBase {

    private static final class ThrowingCommand implements SQLCommand {
        final boolean failOnUpdate;
        volatile boolean closed;

        ThrowingCommand(boolean failOnUpdate) {
            this.failOnUpdate = failOnUpdate;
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
            return failOnUpdate;
        }

        @Override
        public Future<Result> executeQuery(int maxRows, boolean scrollable,
                Value[] parameterValues) {
            if (failOnUpdate)
                return Future.succeededFuture(null);
            throw new RuntimeException("synthetic synchronous executeQuery failure");
        }

        @Override
        public Future<Integer> executeUpdate() {
            if (failOnUpdate)
                throw new RuntimeException("synthetic synchronous executeUpdate failure");
            return Future.succeededFuture(0);
        }

        @Override
        public Future<Integer> executeUpdate(Value[] parameterValues) {
            throw new RuntimeException("synthetic synchronous executeUpdate failure");
        }

        @Override
        public Future<Boolean> prepare(boolean readParams) {
            return Future.succeededFuture(false);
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

    @Test(timeout = 10000)
    public void executeQueryStringSyncExceptionClearsExecutingCommandAndClosesCommand()
            throws Exception {
        JdbcConnection jdbc = (JdbcConnection) conn;
        Session real = jdbc.getSession();
        ThrowingCommand command = new ThrowingCommand(false);
        Session fake = new DelegatedSession(real) {
            @Override
            public SQLCommand createSQLCommand(String sql, int fetchSize, boolean prepared) {
                return command;
            }
        };
        jdbc.setSession(fake);
        Statement st = null;
        try {
            st = jdbc.createStatement();
            try {
                st.executeQuery("SELECT 1");
                fail("expected synchronous executeQuery failure");
            } catch (SQLException expected) {
                // expected
            }
            assertTrue("command must be closed on synchronous executeQuery failure",
                    command.closed);
            assertNull("executingCommand must be cleared after synchronous failure",
                    executingCommand((JdbcStatement) st));
        } finally {
            jdbc.setSession(real);
            if (st != null)
                st.close();
        }
    }

    @Test(timeout = 10000)
    public void executeUpdateStringSyncExceptionClearsExecutingCommandAndClosesCommand()
            throws Exception {
        JdbcConnection jdbc = (JdbcConnection) conn;
        Session real = jdbc.getSession();
        ThrowingCommand command = new ThrowingCommand(true);
        Session fake = new DelegatedSession(real) {
            @Override
            public SQLCommand createSQLCommand(String sql, int fetchSize, boolean prepared) {
                return command;
            }
        };
        jdbc.setSession(fake);
        Statement st = null;
        try {
            st = jdbc.createStatement();
            try {
                st.executeUpdate("UPDATE T SET X = 1");
                fail("expected synchronous executeUpdate failure");
            } catch (SQLException expected) {
                // expected
            }
            assertTrue("command must be closed on synchronous executeUpdate failure",
                    command.closed);
            assertNull("executingCommand must be cleared after synchronous failure",
                    executingCommand((JdbcStatement) st));
        } finally {
            jdbc.setSession(real);
            if (st != null)
                st.close();
        }
    }
}
