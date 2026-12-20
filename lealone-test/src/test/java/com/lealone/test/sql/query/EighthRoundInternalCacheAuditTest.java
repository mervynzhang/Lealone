package com.lealone.test.sql.query;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.common.exceptions.DbException;
import com.lealone.db.Database;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.auth.User;
import com.lealone.db.result.Result;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.db.table.TableAnalyzer;
import com.lealone.db.value.ValueInt;
import com.lealone.db.value.ValueNull;
import com.lealone.sql.PreparedSQLStatement;
import com.lealone.sql.expression.Expression;
import com.lealone.sql.expression.subquery.SubQuery;
import com.lealone.sql.query.Query;
import com.lealone.sql.query.Select;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Eighth-round audit regression test: remaining internal query cache consumers (scalar subqueries
 * and TableAnalyzer's SELECTIVITY query) must bypass the shared result cache without permanently
 * disabling it.
 */
public class EighthRoundInternalCacheAuditTest extends SqlAssertTestBase {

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

    private static SubQuery findSubQuery(List<? extends Expression> expressions) {
        for (Expression e : expressions) {
            if (e instanceof SubQuery)
                return (SubQuery) e;
        }
        return null;
    }

    private static final class RecordingSession extends ServerSession {
        final List<String> preparedSqls = new ArrayList<>();
        final List<PreparedSQLStatement> preparedStatements = new ArrayList<>();

        RecordingSession(Database database, User user, int id) {
            super(database, user, id);
        }

        @Override
        public PreparedSQLStatement prepareStatement(String sql) {
            PreparedSQLStatement stmt = super.prepareStatement(sql);
            preparedSqls.add(sql);
            preparedStatements.add(stmt);
            return stmt;
        }
    }

    @Test
    public void scalarSubQueryBypassesResultCache() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS ec_scalar_sub_cache");
        executeUpdate("CREATE TABLE ec_scalar_sub_cache(id int primary key, v int)");
        executeUpdate("INSERT INTO ec_scalar_sub_cache VALUES(1, 10), (2, 20)");
        try {
            ServerSession session = (ServerSession) ((JdbcConnection) conn).getSession();
            Select outer = (Select) session.prepareStatementLocal(
                    "SELECT (SELECT v FROM ec_scalar_sub_cache WHERE id = 1)");
            SubQuery subQuery = findSubQuery(outer.getExpressions());
            assertNotNull("expected scalar SubQuery in outer select", subQuery);
            Query innerQuery = subQuery.getQuery();
            assertTrue("expected inner select", innerQuery instanceof Select);
            Select innerSelect = (Select) innerQuery;

            Result result = outer.query(0);
            try {
                assertTrue(result.next());
                assertEquals(10, result.currentRow()[0].getInt());
            } finally {
                result.close();
            }

            assertNull("scalar subquery must not retain a cached result",
                    lastCachedResult(innerSelect));
            assertFalse("scalar subquery must not permanently disable inner query cache",
                    isNoCache(innerSelect));

            // 内层查询仍然应该能正常执行第二次
            result = outer.query(0);
            try {
                assertTrue(result.next());
                assertEquals(10, result.currentRow()[0].getInt());
            } finally {
                result.close();
            }
        } finally {
            executeUpdate("DROP TABLE IF EXISTS ec_scalar_sub_cache");
        }
    }

    @Test
    public void analyzeTableStillWorks() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS ec_analyze_cache");
        executeUpdate("CREATE TABLE ec_analyze_cache(id int primary key, v int)");
        executeUpdate("INSERT INTO ec_analyze_cache VALUES(1, 10), (2, 20)");
        try {
            executeUpdate("ANALYZE SAMPLE_SIZE 10");
            assertEquals(2L, queryObject("SELECT COUNT(*) FROM ec_analyze_cache"));
        } finally {
            executeUpdate("DROP TABLE IF EXISTS ec_analyze_cache");
        }
    }

    @Test
    public void tableAnalyzerSelectivityQueryBypassesResultCache() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS ec_analyze_selectivity");
        executeUpdate("CREATE TABLE ec_analyze_selectivity(id int primary key, v int)");
        executeUpdate("INSERT INTO ec_analyze_selectivity VALUES(1, 10), (2, 10), (3, 20)");
        ServerSession base = (ServerSession) ((JdbcConnection) conn).getSession();
        RecordingSession recording = null;
        try {
            Table table = base.getDatabase().getSchema(base, "PUBLIC")
                    .findTableOrView(base, "EC_ANALYZE_SELECTIVITY");
            assertNotNull("expected test table", table);
            recording = new RecordingSession(base.getDatabase(), base.getUser(), 1000000);
            recording.setRunMode(base.getRunMode());
            recording.setAutoCommit(true);
            new TableAnalyzer(table, 1).analyze(recording, 10);

            assertEquals("TableAnalyzer must prepare one SELECTIVITY query", 1,
                    recording.preparedStatements.size());
            assertTrue("expected internal SELECTIVITY query, got: " + recording.preparedSqls.get(0),
                    recording.preparedSqls.get(0).startsWith("SELECT SELECTIVITY("));
            PreparedSQLStatement command = recording.preparedStatements.get(0);
            assertTrue("expected SELECTIVITY query to be a Select, got: " + command,
                    command instanceof Select);
            Select select = (Select) command;
            assertNull("TableAnalyzer SELECTIVITY query must not retain a cached result",
                    lastCachedResult(select));
            assertFalse("TableAnalyzer SELECTIVITY query must not permanently disable cache",
                    isNoCache(select));
        } finally {
            if (recording != null) {
                try {
                    recording.commit();
                } catch (Throwable ignore) {
                }
                recording.close();
            }
            executeUpdate("DROP TABLE IF EXISTS ec_analyze_selectivity");
        }
    }

    @Test
    public void scalarSubQuerySemanticsWithCorrelationParameterMutationAndMultiRowError()
            throws Exception {
        executeUpdate("DROP TABLE IF EXISTS ec_scalar_outer");
        executeUpdate("DROP TABLE IF EXISTS ec_scalar_inner");
        executeUpdate("CREATE TABLE ec_scalar_outer(id int primary key, k int)");
        executeUpdate("CREATE TABLE ec_scalar_inner(k int primary key, v int)");
        executeUpdate("INSERT INTO ec_scalar_outer VALUES(1, 1), (2, 2), (3, 3)");
        executeUpdate("INSERT INTO ec_scalar_inner VALUES(1, 100), (2, 200)");
        try {
            ServerSession session = (ServerSession) ((JdbcConnection) conn).getSession();

            // 关联标量子查询：每个外层行都必须按当前行重新求值，内层 Select 仍绕过缓存
            Select correlatedOuter = (Select) session.prepareStatementLocal(
                    "SELECT id, (SELECT i.v FROM ec_scalar_inner i WHERE i.k = o.k) "
                            + "FROM ec_scalar_outer o ORDER BY id");
            SubQuery correlatedSub = findSubQuery(correlatedOuter.getExpressions());
            assertNotNull("expected correlated scalar SubQuery", correlatedSub);
            Select correlatedInner = (Select) correlatedSub.getQuery();
            assertTrue("inner query must be recognized as correlated",
                    correlatedInner.isCorrelated());
            Result r = correlatedOuter.query(0);
            try {
                assertTrue(r.next());
                assertEquals(1, r.currentRow()[0].getInt());
                assertEquals(100, r.currentRow()[1].getInt());
                assertTrue(r.next());
                assertEquals(2, r.currentRow()[0].getInt());
                assertEquals(200, r.currentRow()[1].getInt());
                assertTrue(r.next());
                assertEquals(3, r.currentRow()[0].getInt());
                assertTrue("missing inner row must yield NULL",
                        r.currentRow()[1] == ValueNull.INSTANCE);
                assertFalse(r.next());
            } finally {
                r.close();
            }
            assertNull("correlated scalar subquery must not retain a cached result",
                    lastCachedResult(correlatedInner));
            assertFalse("correlated scalar subquery must not disable inner cache permanently",
                    isNoCache(correlatedInner));

            // 带参数的标量子查询：同一内层 Select 在不同参数下重新计算
            Select paramOuter = (Select) session
                    .prepareStatementLocal("SELECT (SELECT v FROM ec_scalar_inner WHERE k = ?)");
            SubQuery paramSub = findSubQuery(paramOuter.getExpressions());
            assertNotNull("expected parameterized scalar SubQuery", paramSub);
            Select paramInner = (Select) paramSub.getQuery();
            assertEquals("outer statement must expose the subquery parameter", 1,
                    paramOuter.getParameters().size());
            paramOuter.getParameters().get(0).setValue(ValueInt.get(1));
            r = paramOuter.query(0);
            try {
                assertTrue(r.next());
                assertEquals(100, r.currentRow()[0].getInt());
            } finally {
                r.close();
            }
            assertNull(lastCachedResult(paramInner));
            assertFalse(isNoCache(paramInner));

            paramOuter.getParameters().get(0).setValue(ValueInt.get(2));
            r = paramOuter.query(0);
            try {
                assertTrue(r.next());
                assertEquals(200, r.currentRow()[0].getInt());
            } finally {
                r.close();
            }
            assertNull("parameterized scalar subquery must not cache either execution",
                    lastCachedResult(paramInner));
            assertFalse(isNoCache(paramInner));

            // 多行标量子查询必须报错，且不能留下缓存结果
            Select multiOuter = (Select) session
                    .prepareStatementLocal("SELECT (SELECT v FROM ec_scalar_inner)");
            SubQuery multiSub = findSubQuery(multiOuter.getExpressions());
            assertNotNull("expected multi-row scalar SubQuery", multiSub);
            Select multiInner = (Select) multiSub.getQuery();
            try {
                multiOuter.query(0);
                fail("scalar subquery returning more than one row must fail");
            } catch (DbException e) {
                assertEquals(ErrorCode.SCALAR_SUBQUERY_CONTAINS_MORE_THAN_ONE_ROW,
                        e.getErrorCode());
            }
            assertNull("failed scalar subquery must not retain cached result",
                    lastCachedResult(multiInner));
            assertFalse(isNoCache(multiInner));

            // 修改内表后再次执行必须看到新值，而不是旧的缓存结果
            Select mutateOuter = (Select) session.prepareStatementLocal(
                    "SELECT (SELECT v FROM ec_scalar_inner WHERE k = 1)");
            SubQuery mutateSub = findSubQuery(mutateOuter.getExpressions());
            assertNotNull("expected mutating scalar SubQuery", mutateSub);
            Select mutateInner = (Select) mutateSub.getQuery();
            r = mutateOuter.query(0);
            try {
                assertTrue(r.next());
                assertEquals(100, r.currentRow()[0].getInt());
            } finally {
                r.close();
            }
            assertNull(lastCachedResult(mutateInner));
            executeUpdate("UPDATE ec_scalar_inner SET v = 777 WHERE k = 1");
            r = mutateOuter.query(0);
            try {
                assertTrue(r.next());
                assertEquals("scalar subquery must see updated inner table value", 777,
                        r.currentRow()[0].getInt());
            } finally {
                r.close();
            }
            assertNull(lastCachedResult(mutateInner));
            assertFalse(isNoCache(mutateInner));
        } finally {
            executeUpdate("DROP TABLE IF EXISTS ec_scalar_outer");
            executeUpdate("DROP TABLE IF EXISTS ec_scalar_inner");
        }
    }

    @Test
    public void nestedSubqueryPredicatesStillWork() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS ec_nested_pred");
        executeUpdate("CREATE TABLE ec_nested_pred(id int primary key, v int)");
        executeUpdate("INSERT INTO ec_nested_pred VALUES(1, 10), (2, 20), (3, 30)");
        try {
            assertEquals(3L, queryObject(
                    "SELECT COUNT(*) FROM ec_nested_pred WHERE EXISTS "
                            + "(SELECT 1 FROM ec_nested_pred t2 WHERE t2.id = 1)"));
            assertEquals(2L, queryObject(
                    "SELECT COUNT(*) FROM ec_nested_pred WHERE id IN "
                            + "(SELECT id FROM ec_nested_pred WHERE v >= 20)"));
            assertEquals(1L, queryObject(
                    "SELECT COUNT(*) FROM ec_nested_pred WHERE v = ANY "
                            + "(SELECT v FROM ec_nested_pred WHERE id = 2)"));
        } finally {
            executeUpdate("DROP TABLE IF EXISTS ec_nested_pred");
        }
    }
}
