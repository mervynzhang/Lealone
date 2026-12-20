package com.lealone.test.sql.query;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.result.Result;
import com.lealone.db.session.ServerSession;
import com.lealone.sql.PreparedSQLStatement;
import com.lealone.sql.StatementBase;
import com.lealone.sql.StatementList;
import com.lealone.sql.dml.Copy;
import com.lealone.sql.dml.Explain;
import com.lealone.sql.query.Query;
import com.lealone.sql.query.Select;
import com.lealone.test.TestBase;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Seventh-round audit regression tests: SELECT ... FOR UPDATE must never use result cache, while
 * internal/nested sync consumers explicitly bypass the shared result cache without permanently
 * disabling it on the shared Select.
 */
public class SeventhRoundQueryCacheFixAuditTest extends SqlAssertTestBase {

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

    private static boolean isNotCachable(Select select) throws Exception {
        Object cache = getField(select, "resultCache");
        Method m = cache.getClass().getDeclaredMethod("isNotCachable");
        m.setAccessible(true);
        return (Boolean) m.invoke(cache);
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

    private Select preparedSelect(ServerSession session, String sql) {
        PreparedSQLStatement stmt = session.prepareStatementLocal(sql);
        assertTrue("expected Select statement for: " + sql, stmt instanceof Select);
        return (Select) stmt;
    }

    @Test
    public void forUpdateQueryNeverUsesResultCache() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS fr7_cache_fu");
        executeUpdate("CREATE TABLE fr7_cache_fu(id int primary key, v int)");
        executeUpdate("INSERT INTO fr7_cache_fu VALUES(1, 10), (2, 20)");
        try {
            ServerSession session = serverSession();
            Select forUpdate = preparedSelect(session,
                    "SELECT id, v FROM fr7_cache_fu WHERE id = 1 FOR UPDATE");
            assertTrue("FOR UPDATE flag must be set", forUpdate.isForUpdate());
            assertTrue("FOR UPDATE must be treated as non-cachable", isNotCachable(forUpdate));
            Result r = forUpdate.query(0);
            assertEquals(1, readRowCount(r));
            r.close();
            assertNull("SELECT ... FOR UPDATE must not retain a cached result",
                    lastCachedResult(forUpdate));
            assertFalse("FOR UPDATE must not permanently disable the shared result cache",
                    isNoCache(forUpdate));

            // 第二次执行也不能命中缓存
            r = forUpdate.query(0);
            assertEquals(1, readRowCount(r));
            r.close();
            assertNull("SELECT ... FOR UPDATE must stay uncached across executions",
                    lastCachedResult(forUpdate));

            // 普通可缓存查询仍应正常填充结果缓存
            Select normal = preparedSelect(session, "SELECT id, v FROM fr7_cache_fu ORDER BY id");
            r = normal.query(0);
            assertEquals(2, readRowCount(r));
            r.close();
            assertFalse("normal query must keep result cache enabled", isNoCache(normal));
            assertNotNull("normal query should populate result cache", lastCachedResult(normal));
        } finally {
            executeUpdate("DROP TABLE IF EXISTS fr7_cache_fu");
        }
    }

    @Test
    public void internalSyncConsumersBypassCacheWithoutMutatingSelect() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS fr7_cache_internal");
        executeUpdate("CREATE TABLE fr7_cache_internal(id int primary key)");
        executeUpdate("INSERT INTO fr7_cache_internal VALUES(1), (2)");
        File copyDir = Files.createTempDirectory("fr7_copy_cache_").toFile();
        File copyFile = new File(copyDir, "out.txt");
        try {
            ServerSession session = serverSession();

            // EXPLAIN ANALYZE executes the inner query for statistics only
            Explain explain = (Explain) session
                    .prepareStatementLocal("EXPLAIN ANALYZE SELECT id FROM fr7_cache_internal ORDER BY id");
            Result explainResult = explain.query(0);
            explainResult.close();
            Query explainQuery = (Query) getField(explain, "command");
            assertTrue("expected inner SELECT for EXPLAIN", explainQuery instanceof Select);
            Select explainSelect = (Select) explainQuery;
            assertNull("EXPLAIN ANALYZE must not retain inner query result cache",
                    lastCachedResult(explainSelect));
            assertFalse("EXPLAIN ANALYZE must not permanently disable inner query cache",
                    isNoCache(explainSelect));

            // COPY (query) TO consumes the query result directly
            Copy copy = (Copy) session.prepareStatementLocal(
                    "COPY (SELECT id FROM fr7_cache_internal ORDER BY id) TO '"
                            + copyFile.getAbsolutePath().replace("'", "''") + "'");
            copy.update();
            Query copyQuery = (Query) getField(copy, "query");
            assertTrue("expected inner SELECT for COPY", copyQuery instanceof Select);
            Select copySelect = (Select) copyQuery;
            assertNull("COPY TO must not retain query result cache", lastCachedResult(copySelect));
            assertFalse("COPY TO must not permanently disable query cache",
                    isNoCache(copySelect));

            // StatementList executes its statements as nested consumers
            StatementList statementList = (StatementList) session.prepareStatementLocal(
                    "SELECT id FROM fr7_cache_internal ORDER BY id; "
                            + "SELECT id FROM fr7_cache_internal ORDER BY id");
            StatementBase firstStatement = statementList.getFirstStatement();
            assertTrue("expected SELECT as first StatementList statement",
                    firstStatement instanceof Select);
            Select listSelect = (Select) firstStatement;
            Result listResult = statementList.query(0);
            assertEquals(2, readRowCount(listResult));
            listResult.close();
            assertNull("StatementList must not retain statement result cache",
                    lastCachedResult(listSelect));
            assertFalse("StatementList must not permanently disable statement cache",
                    isNoCache(listSelect));

            // 递归 CTE 的 ViewIndex 内部查询仍要正确执行（内部走 no-cache 路径）
            assertEquals(5L, queryObject(
                    "WITH RECURSIVE r(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n < 5) "
                            + "SELECT COUNT(*) FROM r"));
        } finally {
            if (copyFile.exists()) {
                Files.deleteIfExists(copyFile.toPath());
            }
            Files.deleteIfExists(copyDir.toPath());
            executeUpdate("DROP TABLE IF EXISTS fr7_cache_internal");
        }
    }
}
