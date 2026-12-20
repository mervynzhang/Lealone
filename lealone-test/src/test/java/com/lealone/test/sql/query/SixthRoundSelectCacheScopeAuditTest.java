package com.lealone.test.sql.query;

import java.lang.reflect.Field;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.result.Result;
import com.lealone.db.session.ServerSession;
import com.lealone.sql.PreparedSQLStatement;
import com.lealone.sql.StatementBase;
import com.lealone.sql.dml.MerSert;
import com.lealone.sql.expression.Expression;
import com.lealone.sql.expression.condition.ConditionExists;
import com.lealone.sql.expression.condition.ConditionInSelect;
import com.lealone.sql.query.Query;
import com.lealone.sql.query.Select;
import com.lealone.sql.query.SelectUnion;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Sixth-round audit regression tests for per-execution result cache suppression: sync/internal
 * queries must not permanently disable Select.resultCache, while MerSert and UNION child consumers
 * skip cache reads/writes for their nested execution without mutating shared Select state.
 */
public class SixthRoundSelectCacheScopeAuditTest extends SqlAssertTestBase {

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

    private static Object lastCachedResult(MerSert merSert) throws Exception {
        Query query = merSert.getQuery();
        assertTrue("expected SELECT query", query instanceof Select);
        return lastCachedResult((Select) query);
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

    @Test
    public void syncAndNestedSubqueryQueriesKeepResultCacheEnabled() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS fr6_cache_outer");
        executeUpdate("DROP TABLE IF EXISTS fr6_cache_inner");
        executeUpdate("CREATE TABLE fr6_cache_outer(id int primary key)");
        executeUpdate("CREATE TABLE fr6_cache_inner(id int primary key)");
        executeUpdate("INSERT INTO fr6_cache_outer VALUES(1), (2), (3)");
        executeUpdate("INSERT INTO fr6_cache_inner VALUES(1), (3)");
        try {
            ServerSession session = serverSession();

            PreparedSQLStatement inStmt = session.prepareStatementLocal(
                    "SELECT id FROM fr6_cache_outer WHERE id IN "
                            + "(SELECT id FROM fr6_cache_inner) ORDER BY id");
            Result inResult = ((StatementBase) inStmt).query(0);
            assertEquals(2, readRowCount(inResult));
            inResult.close();

            Select outerSelect = (Select) inStmt;
            Expression condition = outerSelect.getCondition();
            assertTrue("expected IN subquery condition, got: " + condition,
                    condition instanceof ConditionInSelect);
            Query innerQuery = ((ConditionInSelect) condition).getQuery();
            assertTrue("expected inner SELECT", innerQuery instanceof Select);
            Select innerSelect = (Select) innerQuery;

            assertFalse("sync outer query must not permanently disable result cache",
                    isNoCache(outerSelect));
            assertNotNull("sync outer query should populate result cache",
                    lastCachedResult(outerSelect));
            assertFalse("IN subquery must not permanently disable result cache",
                    isNoCache(innerSelect));
            assertNotNull("IN subquery should populate its result cache",
                    lastCachedResult(innerSelect));

            PreparedSQLStatement existsStmt = session.prepareStatementLocal(
                    "SELECT id FROM fr6_cache_outer WHERE EXISTS "
                            + "(SELECT 1 FROM fr6_cache_inner) ORDER BY id");
            Result existsResult = ((StatementBase) existsStmt).query(0);
            assertEquals(3, readRowCount(existsResult));
            existsResult.close();
            Select existsOuter = (Select) existsStmt;
            Expression existsCondition = existsOuter.getCondition();
            assertTrue("expected EXISTS condition, got: " + existsCondition,
                    existsCondition instanceof ConditionExists);
            Query existsQuery = ((ConditionExists) existsCondition).getQuery();
            assertTrue("expected EXISTS subquery SELECT", existsQuery instanceof Select);
            Select existsSelect = (Select) existsQuery;
            assertFalse("EXISTS subquery must not permanently disable result cache",
                    isNoCache(existsSelect));
            assertNotNull("EXISTS subquery should populate its result cache",
                    lastCachedResult(existsSelect));
        } finally {
            executeUpdate("DROP TABLE IF EXISTS fr6_cache_outer");
            executeUpdate("DROP TABLE IF EXISTS fr6_cache_inner");
        }
    }

    @Test
    public void merSertSkipsCachePerExecutionWithoutMutatingSharedSelect() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS fr6_merge_src");
        executeUpdate("DROP TABLE IF EXISTS fr6_merge_dst");
        executeUpdate("CREATE TABLE fr6_merge_src(id int, v int)");
        executeUpdate("CREATE TABLE fr6_merge_dst(id int primary key, v int)");
        executeUpdate("INSERT INTO fr6_merge_src VALUES(1, 10), (2, 20), (1, 5)");
        try {
            ServerSession session = serverSession();
            PreparedSQLStatement insertStmt = session.prepareStatementLocal(
                    "INSERT INTO fr6_merge_dst(id, v) "
                            + "SELECT id, SUM(v) FROM fr6_merge_src GROUP BY id");
            MerSert merSert = (MerSert) insertStmt;
            assertEquals(2, insertStmt.update());

            Select nestedSelect = (Select) merSert.getQuery();
            assertNull("MerSert nested SELECT must not retain a cached result",
                    lastCachedResult(nestedSelect));
            assertFalse("MerSert nested execution must not permanently disable result cache",
                    isNoCache(nestedSelect));

            // 同一个共享 Select 直接执行时仍应正常使用结果缓存
            Result directResult = nestedSelect.query(0);
            assertEquals(2, readRowCount(directResult));
            directResult.close();
            assertFalse("direct execution must keep cache enabled", isNoCache(nestedSelect));
            assertNotNull("direct execution should populate result cache",
                    lastCachedResult(nestedSelect));
        } finally {
            executeUpdate("DROP TABLE IF EXISTS fr6_merge_src");
            executeUpdate("DROP TABLE IF EXISTS fr6_merge_dst");
        }
    }

    @Test
    public void unionChildQueriesSkipCachePerExecutionWithoutMutatingSharedSelect() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS fr6_union_left");
        executeUpdate("DROP TABLE IF EXISTS fr6_union_right");
        executeUpdate("CREATE TABLE fr6_union_left(id int)");
        executeUpdate("CREATE TABLE fr6_union_right(id int)");
        executeUpdate("INSERT INTO fr6_union_left VALUES(1), (2)");
        executeUpdate("INSERT INTO fr6_union_right VALUES(2), (3)");
        try {
            ServerSession session = serverSession();
            PreparedSQLStatement unionStmt = session.prepareStatementLocal(
                    "SELECT id FROM fr6_union_left UNION ALL SELECT id FROM fr6_union_right");
            SelectUnion union = (SelectUnion) unionStmt;
            Result unionResult = union.query(0);
            assertEquals(4, readRowCount(unionResult));
            unionResult.close();

            assertTrue("expected left SELECT", union.getLeft() instanceof Select);
            assertTrue("expected right SELECT", union.getRight() instanceof Select);
            Select left = (Select) union.getLeft();
            Select right = (Select) union.getRight();
            assertNull("UNION left child must not retain a cached result",
                    lastCachedResult(left));
            assertNull("UNION right child must not retain a cached result",
                    lastCachedResult(right));
            assertFalse("UNION left child must not be permanently uncacheable",
                    isNoCache(left));
            assertFalse("UNION right child must not be permanently uncacheable",
                    isNoCache(right));

            // UNION 子查询的共享 Select 直接执行时仍可缓存
            Result leftResult = left.query(0);
            assertEquals(2, readRowCount(leftResult));
            leftResult.close();
            assertFalse("left child direct execution must keep cache enabled", isNoCache(left));
            assertNotNull("left child direct execution should populate result cache",
                    lastCachedResult(left));
        } finally {
            executeUpdate("DROP TABLE IF EXISTS fr6_union_left");
            executeUpdate("DROP TABLE IF EXISTS fr6_union_right");
        }
    }
}
