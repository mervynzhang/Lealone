package com.lealone.test.sql.query;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.ResultSet;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.Procedure;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.result.Result;
import com.lealone.db.session.ServerSession;
import com.lealone.sql.PreparedSQLStatement;
import com.lealone.sql.StatementBase;
import com.lealone.sql.dml.ExecuteProcedure;
import com.lealone.sql.executor.YieldableBase;
import com.lealone.sql.query.Select;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Ninth-round audit regression tests: ExecuteProcedure is a delegating query statement and must
 * forward nested no-cache execution (queryNoCache / createYieldableQueryNoCache) to the prepared
 * inner statement, while direct EXECUTE still uses the inner Select result cache.
 */
public class NinthRoundSciSqlExecuteProcedureCacheTest extends SqlAssertTestBase {

    private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignore) {
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static Object getField(Object target, String name) throws Exception {
        return findField(target.getClass(), name).get(target);
    }

    private static boolean isNoCache(Select select) throws Exception {
        Object cache = getField(select, "resultCache");
        return (Boolean) getField(cache, "noCache");
    }

    private static Object lastCachedResult(Select select) throws Exception {
        Object cache = getField(select, "resultCache");
        return getField(cache, "lastResult");
    }

    private static int readRowCount(Result result) {
        int count = 0;
        while (result.next()) {
            count++;
        }
        return count;
    }

    private ServerSession serverSession() {
        return (ServerSession) ((JdbcConnection) conn).getSession();
    }

    @SuppressWarnings("unchecked")
    private static Procedure findProcedure(ServerSession session, String name) throws Exception {
        Map<String, Procedure> procedures = (Map<String, Procedure>) getField(session, "procedures");
        assertNotNull("expected procedures map on session", procedures);
        for (Map.Entry<String, Procedure> e : procedures.entrySet()) {
            if (e.getKey().equalsIgnoreCase(name))
                return e.getValue();
        }
        fail("procedure not found: " + name);
        return null;
    }

    private static Procedure procedureOf(ExecuteProcedure exec) throws Exception {
        return (Procedure) getField(exec, "procedure");
    }

    @Test
    public void syncStatementListForwardsNoCacheToExecuteProcedure() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS r9_execproc_list");
        executeUpdate("CREATE TABLE r9_execproc_list(id int primary key, v int)");
        executeUpdate("INSERT INTO r9_execproc_list VALUES(1, 10), (2, 20)");
        try {
            ServerSession session = serverSession();
            StatementBase list = (StatementBase) session.prepareStatementLocal(
                    "PREPARE r9_p_list (int) AS SELECT id, v FROM r9_execproc_list WHERE id = ?; "
                            + "EXECUTE r9_p_list(1); SELECT 1");
            list.update();

            Procedure proc = findProcedure(session, "r9_p_list");
            assertTrue("expected prepared Select in procedure", proc.getPrepared() instanceof Select);
            Select inner = (Select) proc.getPrepared();
            assertNull("StatementList no-cache EXECUTE must not populate inner Select result cache",
                    lastCachedResult(inner));
            assertFalse("StatementList no-cache EXECUTE must not disable inner cache permanently",
                    isNoCache(inner));

            // 普通直接 EXECUTE 仍然使用结果缓存并正确绑定参数
            PreparedSQLStatement direct = session.prepareStatementLocal("EXECUTE r9_p_list(2)");
            assertTrue("expected ExecuteProcedure, got: " + direct,
                    direct instanceof ExecuteProcedure);
            assertSame("EXECUTE must reuse the prepared procedure", proc,
                    procedureOf((ExecuteProcedure) direct));
            Result r = ((StatementBase) direct).query(0);
            try {
                assertTrue(r.next());
                assertEquals(2, r.currentRow()[0].getInt());
                assertEquals(20, r.currentRow()[1].getInt());
                assertFalse(r.next());
            } finally {
                r.close();
            }
            assertNotNull("direct EXECUTE must still populate inner Select result cache",
                    lastCachedResult(inner));
            assertFalse("direct EXECUTE must keep inner cache enabled", isNoCache(inner));
        } finally {
            executeUpdate("DROP TABLE IF EXISTS r9_execproc_list");
        }
    }

    @Test
    public void runScriptForwardsNoCacheToExecuteProcedure() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS r9_execproc_script");
        executeUpdate("CREATE TABLE r9_execproc_script(id int primary key, v int)");
        executeUpdate("INSERT INTO r9_execproc_script VALUES(1, 11), (2, 22)");
        File scriptDir = Files.createTempDirectory("r9_execproc_script_").toFile();
        File scriptFile = new File(scriptDir, "run.sql");
        try {
            String sql = "PREPARE r9_p_script AS SELECT id, v FROM r9_execproc_script ORDER BY id;\n"
                    + "EXECUTE r9_p_script;\n" + "SELECT 1;\n";
            Files.write(scriptFile.toPath(), sql.getBytes(StandardCharsets.UTF_8));
            executeUpdate(
                    "RUNSCRIPT FROM '" + scriptFile.getAbsolutePath().replace("'", "''") + "'");

            ServerSession session = serverSession();
            Procedure proc = findProcedure(session, "r9_p_script");
            assertTrue("expected prepared Select in procedure", proc.getPrepared() instanceof Select);
            Select inner = (Select) proc.getPrepared();
            assertNull("RUNSCRIPT queryNoCache must reach ExecuteProcedure's inner Select",
                    lastCachedResult(inner));
            assertFalse("RUNSCRIPT must not permanently disable inner Select cache",
                    isNoCache(inner));
        } finally {
            Files.deleteIfExists(scriptFile.toPath());
            Files.deleteIfExists(scriptDir.toPath());
            executeUpdate("DROP TABLE IF EXISTS r9_execproc_script");
        }
    }

    @Test
    public void createYieldableQueryNoCacheForwardsToExecuteProcedure() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS r9_execproc_yield");
        executeUpdate("CREATE TABLE r9_execproc_yield(id int primary key, v int)");
        executeUpdate("INSERT INTO r9_execproc_yield VALUES(1, 31), (2, 32)");
        try {
            ServerSession session = serverSession();
            executeUpdate(
                    "PREPARE r9_p_yield AS SELECT id, v FROM r9_execproc_yield ORDER BY id");
            Procedure proc = findProcedure(session, "r9_p_yield");
            assertTrue(proc.getPrepared() instanceof Select);
            Select inner = (Select) proc.getPrepared();

            PreparedSQLStatement execStmt = session.prepareStatementLocal("EXECUTE r9_p_yield");
            assertTrue(execStmt instanceof ExecuteProcedure);
            assertSame(proc, procedureOf((ExecuteProcedure) execStmt));

            final AtomicReference<AsyncResult<Result>> resultRef = new AtomicReference<>();
            YieldableBase<Result> yieldable = ((StatementBase) execStmt)
                    .createYieldableQueryNoCache(0, false, ar -> resultRef.set(ar));
            boolean oldAutoCommit = session.isAutoCommit();
            try {
                session.setAutoCommit(false);
                yieldable.disableYield();
                while (!yieldable.isStopped()) {
                    yieldable.run();
                }
            } finally {
                try {
                    session.rollback();
                } catch (Throwable ignore) {
                }
                session.setAutoCommit(oldAutoCommit);
            }

            AsyncResult<Result> ar = resultRef.get();
            assertNotNull("yieldable no-cache query must complete its async handler", ar);
            assertTrue("yieldable no-cache query must succeed: " + ar.getCause(), ar.isSucceeded());
            Result r = ar.getResult();
            try {
                assertEquals(2, readRowCount(r));
            } finally {
                r.close();
            }
            assertNull("createYieldableQueryNoCache must not populate inner Select result cache",
                    lastCachedResult(inner));
            assertFalse("createYieldableQueryNoCache must not disable inner cache",
                    isNoCache(inner));
        } finally {
            executeUpdate("DROP TABLE IF EXISTS r9_execproc_yield");
        }
    }

    @Test
    public void yieldableStatementListExecuteProcedureCompletes() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS r9_execproc_async");
        executeUpdate("CREATE TABLE r9_execproc_async(id int primary key, v int)");
        executeUpdate("INSERT INTO r9_execproc_async VALUES(1, 41), (2, 42)");
        try {
            // 异步 yieldable StatementList 会在 nestedSession 上准备并执行 EXECUTE，
            // 必须通过 ExecuteProcedure 自己的 session 完成回调，不能挂住或丢失结果。
            try (ResultSet rs = stmt.executeQuery(
                    "SELECT 1; PREPARE r9_p_async (int) AS SELECT id, v FROM r9_execproc_async WHERE id = ?; "
                            + "EXECUTE r9_p_async(2)")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
                assertFalse(rs.next());
            }
        } finally {
            executeUpdate("DROP TABLE IF EXISTS r9_execproc_async");
        }
    }

    @Test
    public void yieldableStatementListFirstExecuteProcedureCompletesOnOwnSession() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS r9_execproc_first");
        executeUpdate("CREATE TABLE r9_execproc_first(id int primary key, v int)");
        executeUpdate("INSERT INTO r9_execproc_first VALUES(1, 61), (2, 62)");
        try {
            ServerSession session = serverSession();
            // 过程在外部 session 准备(内层 Select 绑定外部 session)，而异步 StatementList
            // 会把 EXECUTE 挂到 nestedSession 上执行，必须仍由 ExecuteProcedure 自己的
            // session 完成 yieldable 生命周期。
            executeUpdate(
                    "PREPARE r9_p_first AS SELECT id, v FROM r9_execproc_first ORDER BY id");
            Procedure proc = findProcedure(session, "r9_p_first");
            Select inner = (Select) proc.getPrepared();
            try (ResultSet rs = stmt.executeQuery("EXECUTE r9_p_first; SELECT 1")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
                assertEquals(61, rs.getInt(2));
                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1));
                assertEquals(62, rs.getInt(2));
                assertFalse(rs.next());
            }
            assertNull("yieldable StatementList EXECUTE must not populate inner Select cache",
                    lastCachedResult(inner));
            assertFalse("yieldable StatementList EXECUTE must not disable inner cache",
                    isNoCache(inner));
        } finally {
            executeUpdate("DROP TABLE IF EXISTS r9_execproc_first");
        }
    }

    @Test
    public void parameterizedDirectExecuteStillQueriesCachesAndUpdates() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS r9_execproc_direct");
        executeUpdate("CREATE TABLE r9_execproc_direct(id int primary key, v int)");
        executeUpdate("INSERT INTO r9_execproc_direct VALUES(1, 51), (2, 52)");
        try {
            ServerSession session = serverSession();
            executeUpdate(
                    "PREPARE r9_p_direct (int) AS SELECT id, v FROM r9_execproc_direct WHERE id = ?");
            Procedure proc = findProcedure(session, "r9_p_direct");
            Select inner = (Select) proc.getPrepared();

            PreparedSQLStatement exec1 = session.prepareStatementLocal("EXECUTE r9_p_direct(1)");
            assertTrue(exec1 instanceof ExecuteProcedure);
            Result r = ((StatementBase) exec1).query(0);
            try {
                assertTrue(r.next());
                assertEquals(1, r.currentRow()[0].getInt());
                assertEquals(51, r.currentRow()[1].getInt());
                assertFalse(r.next());
            } finally {
                r.close();
            }
            assertNotNull("direct parameterized EXECUTE should populate inner Select cache",
                    lastCachedResult(inner));
            assertFalse(isNoCache(inner));

            PreparedSQLStatement exec2 = session.prepareStatementLocal("EXECUTE r9_p_direct(2)");
            r = ((StatementBase) exec2).query(0);
            try {
                assertTrue(r.next());
                assertEquals(2, r.currentRow()[0].getInt());
                assertEquals(52, r.currentRow()[1].getInt());
                assertFalse(r.next());
            } finally {
                r.close();
            }
            assertNotNull("second direct EXECUTE should keep cache populated",
                    lastCachedResult(inner));
            assertFalse(isNoCache(inner));

            executeUpdate(
                    "PREPARE r9_p_direct_ins (int, int) AS INSERT INTO r9_execproc_direct(id, v) VALUES(?, ?)");
            PreparedSQLStatement execIns = session
                    .prepareStatementLocal("EXECUTE r9_p_direct_ins(3, 53)");
            assertTrue(execIns instanceof ExecuteProcedure);
            assertEquals(1, ((StatementBase) execIns).update());
            assertQueryEquals(53, "SELECT v FROM r9_execproc_direct WHERE id = 3");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS r9_execproc_direct");
        }
    }
}
