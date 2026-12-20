package com.lealone.test.sql.dml;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.Statement;
import java.util.HashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.common.logging.Logger;
import com.lealone.common.logging.LoggerFactory;
import com.lealone.db.async.AsyncTask;
import com.lealone.db.result.LocalResult;
import com.lealone.db.result.Result;
import com.lealone.db.scheduler.InternalScheduler;
import com.lealone.db.scheduler.InternalSchedulerBase;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.Session;
import com.lealone.db.session.SessionStatus;
import com.lealone.sql.PreparedSQLStatement;
import com.lealone.sql.StatementBase;
import com.lealone.sql.dml.MerSert;
import com.lealone.sql.executor.YieldableBase;
import com.lealone.sql.query.Query;
import com.lealone.sql.query.Select;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Focused fifth-round audit regression tests for nested sync execution, yieldable command release,
 * nested SELECT result cache cleanup, UNION stop cleanup and COPY directory identity checks.
 */
public class FifthRoundAuditDmlCommandFixTest extends SqlAssertTestBase {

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

    private static Object getField(Object o, String name) throws Exception {
        return findField(o.getClass(), name).get(o);
    }

    private static void setField(Object o, String name, Object value) throws Exception {
        findField(o.getClass(), name).set(o, value);
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class)
            return false;
        if (type == byte.class)
            return (byte) 0;
        if (type == short.class)
            return (short) 0;
        if (type == int.class)
            return 0;
        if (type == long.class)
            return 0L;
        if (type == float.class)
            return 0F;
        if (type == double.class)
            return 0D;
        if (type == char.class)
            return '\0';
        return null;
    }

    private static Result trackingResult(AtomicBoolean closed) {
        InvocationHandler handler = (proxy, method, args) -> {
            if ("close".equals(method.getName())) {
                closed.set(true);
                return null;
            }
            return defaultValue(method.getReturnType());
        };
        return (Result) Proxy.newProxyInstance(Result.class.getClassLoader(),
                new Class<?>[] { Result.class }, handler);
    }

    private ServerSession serverSession() {
        return (ServerSession) ((JdbcConnection) conn).getSession();
    }

    private static final class SyncProbeStatement extends StatementBase {
        SyncProbeStatement(ServerSession session) {
            super(session);
        }

        @Override
        public int getType() {
            return 0;
        }

        <K> K runSync(YieldableBase<K> yieldable) {
            return syncExecute(yieldable);
        }
    }

    private static final class ProbeScheduler extends InternalSchedulerBase {
        private static final Logger logger = LoggerFactory.getLogger(ProbeScheduler.class);
        Session probeSession;
        boolean excludedDuringExecute;
        boolean throwOnExecute;
        int executeCalls;

        ProbeScheduler() {
            super(0, "FifthRoundProbeScheduler", 1, new HashMap<>());
        }

        @Override
        public Logger getLogger() {
            return logger;
        }

        @Override
        public void handle(AsyncTask task) {
        }

        @Override
        protected void runTasks() {
        }

        @Override
        public void executeNextStatement() {
            executeCalls++;
            excludedDuringExecute = isSessionExcluded(probeSession);
            if (throwOnExecute) {
                throw new IllegalStateException("probe scheduler failure");
            }
            if (!isSessionExcluded(probeSession) && probeSession instanceof ServerSession) {
                PreparedSQLStatement.YieldableCommand c = ((ServerSession) probeSession)
                        .getYieldableCommand(false, null);
                if (c != null) {
                    c.run();
                }
            }
        }

        boolean isExcluded(Session session) {
            return isSessionExcluded(session);
        }
    }

    @Test
    public void syncExecuteDoesNotReenterOuterSessionCommand() throws Exception {
        ServerSession session = serverSession();
        InternalScheduler oldScheduler = session.getScheduler();
        ProbeScheduler probe = new ProbeScheduler();
        probe.probeSession = session;
        AtomicInteger outerRuns = new AtomicInteger();
        PreparedSQLStatement.Yieldable<Object> outer = new PreparedSQLStatement.Yieldable<Object>() {
            @Override
            public void run() {
                outerRuns.incrementAndGet();
            }

            @Override
            public void stop() {
            }

            @Override
            public boolean isStopped() {
                return false;
            }

            @Override
            public Object getResult() {
                return null;
            }

            @Override
            public int getPriority() {
                return 10;
            }

            @Override
            public Session getSession() {
                return session;
            }

            @Override
            public PreparedSQLStatement getStatement() {
                return null;
            }

            @Override
            public void handleException(Throwable t) {
            }
        };
        session.setYieldableCommand(new PreparedSQLStatement.YieldableCommand(-1, outer, -1));
        SyncProbeStatement statement = new SyncProbeStatement(session);
        AtomicInteger steps = new AtomicInteger();
        YieldableBase<Integer> inner = new YieldableBase<Integer>(statement, null) {
            @Override
            protected void executeInternal() {
                if (steps.getAndIncrement() == 0) {
                    session.setStatus(SessionStatus.STATEMENT_YIELDED);
                } else {
                    session.setStatus(SessionStatus.STATEMENT_COMPLETED);
                }
            }
        };
        session.setScheduler(probe);
        try {
            statement.runSync(inner);
            assertEquals(0, outerRuns.get());
            assertEquals(1, probe.executeCalls);
            assertTrue("syncExecute should pump scheduler with current session excluded",
                    probe.excludedDuringExecute);
            assertFalse(probe.isExcluded(session));
        } finally {
            session.setScheduler(oldScheduler);
            session.setYieldableCommand(null);
        }

        probe.probeSession = session;
        probe.throwOnExecute = true;
        try {
            probe.executeNextStatementExcluding(session);
            fail("expected exception");
        } catch (IllegalStateException expected) {
            assertEquals("probe scheduler failure", expected.getMessage());
        }
        assertFalse("excluded session must be removed even on scheduler failure",
                probe.isExcluded(session));
    }

    @Test
    public void yieldableBaseStopReleasesCommandAndIsIdempotent() throws Exception {
        ServerSession session = serverSession();
        StatementBase statement = (StatementBase) session.prepareStatementLocal("SELECT 1");
        AtomicInteger stopCalls = new AtomicInteger();
        YieldableBase<Integer> yieldable = new YieldableBase<Integer>(statement, null) {
            @Override
            protected void executeInternal() {
                session.setStatus(SessionStatus.STATEMENT_COMPLETED);
            }

            @Override
            protected void stopInternal() {
                stopCalls.incrementAndGet();
                throw new IllegalStateException("stopInternal failure");
            }
        };
        try {
            yieldable.run();
            fail("expected stopInternal failure");
        } catch (IllegalStateException expected) {
            assertEquals("stopInternal failure", expected.getMessage());
        }
        assertTrue(yieldable.isStopped());
        assertNull("stopCurrentCommand must run in finally", session.getCurrentCommand());
        assertEquals(1, stopCalls.get());
        yieldable.stop();
        assertEquals("second stop must be a no-op", 1, stopCalls.get());
        assertNull(session.getCurrentCommand());
        assertQueryEquals(1, "SELECT 1");
    }

    @Test
    public void merSertStopReleasesNestedCommandAndIsIdempotent() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS fr5_mersert_dst");
        executeUpdate("DROP TABLE IF EXISTS fr5_mersert_src");
        executeUpdate("CREATE TABLE fr5_mersert_dst(id int)");
        executeUpdate("CREATE TABLE fr5_mersert_src(id int)");
        ServerSession session = serverSession();
        PreparedSQLStatement outerStmt = session
                .prepareStatementLocal("INSERT INTO fr5_mersert_dst SELECT id FROM fr5_mersert_src");
        @SuppressWarnings("unchecked")
        YieldableBase<Integer> outer = (YieldableBase<Integer>) outerStmt
                .createYieldableUpdate(null);
        session.startCurrentCommand(outerStmt);
        setField(outer, "commandStarted", true);

        StatementBase nestedStmt = (StatementBase) session.prepareStatementLocal("SELECT 1");
        AtomicInteger nestedStopCalls = new AtomicInteger();
        YieldableBase<Result> nested = new YieldableBase<Result>(nestedStmt, null) {
            @Override
            protected void executeInternal() {
                session.setStatus(SessionStatus.STATEMENT_RUNNING);
            }

            @Override
            public void stop() {
                nestedStopCalls.incrementAndGet();
                throw new IllegalStateException("nested stop failure");
            }
        };
        nested.run();
        assertTrue((Boolean) getField(nested, "commandStarted"));
        setField(outer, "yieldableQuery", nested);
        setField(outer, "queryStarted", true);
        try {
            outer.stop();
            fail("expected nested stop failure");
        } catch (IllegalStateException expected) {
            assertEquals("nested stop failure", expected.getMessage());
        }
        assertEquals(1, nestedStopCalls.get());
        assertFalse("nested command must be explicitly released",
                (Boolean) getField(nested, "commandStarted"));
        assertNull("both nested and outer commands must be released",
                session.getCurrentCommand());
        outer.stop();
        assertEquals("second MerSert stop must be a no-op", 1, nestedStopCalls.get());
        assertNull(session.getCurrentCommand());
        executeUpdate("DROP TABLE IF EXISTS fr5_mersert_dst");
        executeUpdate("DROP TABLE IF EXISTS fr5_mersert_src");
    }

    @Test
    public void complexInsertAndMergeSelectDoNotRetainResultCache() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS fr5_cache_src");
        executeUpdate("DROP TABLE IF EXISTS fr5_cache_dst");
        executeUpdate("CREATE TABLE fr5_cache_src(id int, v int)");
        executeUpdate("CREATE TABLE fr5_cache_dst(id int primary key, v int)");
        executeUpdate("INSERT INTO fr5_cache_src VALUES(1, 10), (2, 20), (1, 5)");
        ServerSession session = serverSession();
        String insertSql = "INSERT INTO fr5_cache_dst(id, v) "
                + "SELECT id, SUM(v) FROM fr5_cache_src GROUP BY id";
        PreparedSQLStatement insert = session.prepareStatementLocal(insertSql);
        assertEquals(2, insert.update());
        assertNull(lastCachedResult((MerSert) insert));
        executeUpdate("DELETE FROM fr5_cache_dst");
        executeUpdate("INSERT INTO fr5_cache_src VALUES(3, 30)");
        String mergeSql = "MERGE INTO fr5_cache_dst KEY(id) "
                + "SELECT id, SUM(v) FROM fr5_cache_src GROUP BY id";
        PreparedSQLStatement merge = session.prepareStatementLocal(mergeSql);
        assertEquals(3, merge.update());
        assertNull(lastCachedResult((MerSert) merge));
        assertEquals("1:15,2:20,3:30",
                queryAll("SELECT id || ':' || v FROM fr5_cache_dst ORDER BY id"));
        executeUpdate("DROP TABLE IF EXISTS fr5_cache_src");
        executeUpdate("DROP TABLE IF EXISTS fr5_cache_dst");
    }

    private Object lastCachedResult(MerSert merSert) throws Exception {
        Query query = merSert.getQuery();
        assertTrue("expected complex SELECT query", query instanceof Select);
        Object cache = getField(query, "resultCache");
        return getField(cache, "lastResult");
    }

    @Test
    public void yieldableSelectUnionStopCleansChildrenAndResources() throws Exception {
        ServerSession session = serverSession();
        PreparedSQLStatement unionStmt = session
                .prepareStatementLocal("SELECT 1 AS x UNION SELECT 2 AS x");
        @SuppressWarnings("unchecked")
        YieldableBase<Result> union = (YieldableBase<Result>) ((Query) unionStmt)
                .createYieldableQuery(0, false, null, null);
        AtomicInteger leftStops = new AtomicInteger();
        AtomicInteger rightStops = new AtomicInteger();
        YieldableBase<Result> left = startedIdleYieldable(session, "SELECT 1", leftStops);
        YieldableBase<Result> right = startedIdleYieldable(session, "SELECT 2", rightStops);
        AtomicBoolean leftClosed = new AtomicBoolean();
        AtomicBoolean rightClosed = new AtomicBoolean();
        LocalResult temp = new LocalResult();
        LocalResult result = new LocalResult();
        setField(union, "leftYieldableQuery", left);
        setField(union, "rightYieldableQuery", right);
        setField(union, "leftRows", trackingResult(leftClosed));
        setField(union, "rightRows", trackingResult(rightClosed));
        setField(union, "temp", temp);
        setField(union, "result", result);

        union.stop();
        assertEquals(1, leftStops.get());
        assertEquals(1, rightStops.get());
        assertTrue(leftClosed.get());
        assertTrue(rightClosed.get());
        assertNull(getField(union, "leftYieldableQuery"));
        assertNull(getField(union, "rightYieldableQuery"));
        assertNull(getField(union, "leftRows"));
        assertNull(getField(union, "rightRows"));
        assertNull(getField(union, "temp"));
        assertNull(getField(union, "result"));
        assertNull(session.getCurrentCommand());
        union.stop();
        assertEquals(1, leftStops.get());
        assertEquals(1, rightStops.get());

        // Normal completed target==null result must remain available to the caller.
        @SuppressWarnings("unchecked")
        YieldableBase<Result> completedUnion = (YieldableBase<Result>) ((Query) unionStmt)
                .createYieldableQuery(0, false, null, null);
        LocalResult completedResult = new LocalResult();
        LocalResult completedTemp = new LocalResult();
        AtomicBoolean completedRowsClosed = new AtomicBoolean();
        setField(completedUnion, "completed", true);
        setField(completedUnion, "result", completedResult);
        setField(completedUnion, "temp", completedTemp);
        setField(completedUnion, "leftRows", trackingResult(completedRowsClosed));
        completedUnion.stop();
        assertSame(completedResult, getField(completedUnion, "result"));
        assertTrue(completedRowsClosed.get());
        assertNull(getField(completedUnion, "temp"));

        // Child stop failure must not skip cleanup of the other child or resources.
        @SuppressWarnings("unchecked")
        YieldableBase<Result> failingUnion = (YieldableBase<Result>) ((Query) unionStmt)
                .createYieldableQuery(0, false, null, null);
        StatementBase leftStmt = (StatementBase) session.prepareStatementLocal("SELECT 1");
        YieldableBase<Result> failingLeft = new YieldableBase<Result>(leftStmt, null) {
            @Override
            protected void executeInternal() {
                session.setStatus(SessionStatus.STATEMENT_RUNNING);
            }

            @Override
            public void stop() {
                throw new IllegalStateException("child stop failure");
            }
        };
        failingLeft.run();
        AtomicInteger failingRightStops = new AtomicInteger();
        YieldableBase<Result> failingRight = startedIdleYieldable(session, "SELECT 2",
                failingRightStops);
        AtomicBoolean failingRowsClosed = new AtomicBoolean();
        setField(failingUnion, "leftYieldableQuery", failingLeft);
        setField(failingUnion, "rightYieldableQuery", failingRight);
        setField(failingUnion, "leftRows", trackingResult(failingRowsClosed));
        setField(failingUnion, "result", new LocalResult());
        try {
            failingUnion.stop();
            fail("expected child stop failure");
        } catch (IllegalStateException expected) {
            assertEquals("child stop failure", expected.getMessage());
        }
        assertEquals(1, failingRightStops.get());
        assertTrue(failingRowsClosed.get());
        assertNull(getField(failingUnion, "leftYieldableQuery"));
        assertNull(getField(failingUnion, "rightYieldableQuery"));
        assertNull(getField(failingUnion, "leftRows"));
        assertNull(getField(failingUnion, "result"));
        assertNull(session.getCurrentCommand());
    }

    private YieldableBase<Result> startedIdleYieldable(ServerSession session, String sql,
            AtomicInteger stopCalls) throws Exception {
        StatementBase statement = (StatementBase) session.prepareStatementLocal(sql);
        YieldableBase<Result> yieldable = new YieldableBase<Result>(statement, null) {
            @Override
            protected void executeInternal() {
                session.setStatus(SessionStatus.STATEMENT_RUNNING);
            }

            @Override
            protected void stopInternal() {
                stopCalls.incrementAndGet();
            }
        };
        yieldable.run();
        return yieldable;
    }

    @Test
    public void copyDirIdentityChecksMtimeForCopyFromButNotCopyTo() throws Exception {
        Path dir = Files.createTempDirectory(Path.of("/tmp/opencode"),
                "fr5_copy_dir_" + System.nanoTime());
        try {
            FileTime original = Files.getLastModifiedTime(dir);
            Class<?> copyClass = Class.forName("com.lealone.sql.dml.Copy");
            Class<?> dirIdentityClass = Class.forName("com.lealone.sql.dml.Copy$DirIdentity");
            Constructor<?> ctor = dirIdentityClass.getDeclaredConstructor(Path.class, Path.class,
                    BasicFileAttributes.class);
            ctor.setAccessible(true);
            BasicFileAttributes attrs = (BasicFileAttributes) Proxy.newProxyInstance(
                    BasicFileAttributes.class.getClassLoader(),
                    new Class<?>[] { BasicFileAttributes.class }, (proxy, method, args) -> {
                        switch (method.getName()) {
                        case "fileKey":
                            return null;
                        case "lastModifiedTime":
                            return original;
                        case "isDirectory":
                            return true;
                        case "isSymbolicLink":
                        case "isRegularFile":
                        case "isOther":
                            return false;
                        default:
                            return defaultValue(method.getReturnType());
                        }
                    });
            Object identity = ctor.newInstance(dir, dir.toRealPath(), attrs);
            Method sameDirIdentity = copyClass.getDeclaredMethod("sameDirIdentity",
                    dirIdentityClass, Path.class, boolean.class);
            sameDirIdentity.setAccessible(true);
            assertEquals(true, sameDirIdentity.invoke(null, identity, dir, true));
            Files.setLastModifiedTime(dir, FileTime.fromMillis(original.toMillis() + 60000));
            assertEquals("COPY FROM must detect fallback directory mtime change", false,
                    sameDirIdentity.invoke(null, identity, dir, true));
            assertEquals("COPY TO must ignore parent directory mtime changes", true,
                    sameDirIdentity.invoke(null, identity, dir, false));
            Method sameDirIdentityTo = copyClass.getDeclaredMethod("sameDirIdentity",
                    dirIdentityClass, Path.class);
            sameDirIdentityTo.setAccessible(true);
            assertEquals("COPY TO default overload must ignore directory mtime", true,
                    sameDirIdentityTo.invoke(null, identity, dir));
        } finally {
            Files.deleteIfExists(dir);
        }
    }

    @Test(timeout = 60000)
    public void copyFromWaitStillWorksAfterSyncExclusionChange() throws Exception {
        Path dir = Files.createTempDirectory(Path.of("/tmp/opencode"),
                "fr5_copy_wait_" + System.nanoTime());
        Path file = dir.resolve("data.txt");
        Files.writeString(file, "1\t10\n2\t20\n");
        executeUpdate("DROP TABLE IF EXISTS fr5_copy_wait");
        executeUpdate("CREATE TABLE fr5_copy_wait(id int primary key, v int)");
        executeUpdate("INSERT INTO fr5_copy_wait VALUES(1, 0)");
        Connection c1 = getConnection();
        try {
            c1.setAutoCommit(false);
            try (Statement s = c1.createStatement()) {
                s.executeUpdate("DELETE FROM fr5_copy_wait WHERE id = 1");
            }
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Throwable> error = new AtomicReference<>();
            AtomicInteger count = new AtomicInteger(-1);
            Thread t = new Thread(() -> {
                try (Connection c = getConnection(); Statement s = c.createStatement()) {
                    count.set(s.executeUpdate("COPY fr5_copy_wait FROM '" + file
                            + "' WITH (FORMAT text)"));
                } catch (Throwable e) {
                    error.set(e);
                } finally {
                    done.countDown();
                }
            });
            t.start();
            assertFalse("COPY waiter should block on locked target row",
                    done.await(300, TimeUnit.MILLISECONDS));
            c1.commit();
            assertTrue("COPY waiter hung", done.await(20, TimeUnit.SECONDS));
            assertNull("COPY waiter failed: " + error.get(), error.get());
            assertEquals(2, count.get());
            assertEquals(2L, queryObject("SELECT COUNT(*) FROM fr5_copy_wait"));
        } finally {
            try {
                c1.close();
            } catch (Exception ignore) {
            }
            executeUpdate("DROP TABLE IF EXISTS fr5_copy_wait");
            Files.deleteIfExists(file);
            Files.deleteIfExists(dir);
        }
    }

    private String queryAll(String querySql) throws Exception {
        StringBuilder buff = new StringBuilder();
        try (Statement s = conn.createStatement(); java.sql.ResultSet rs = s
                .executeQuery(querySql)) {
            while (rs.next()) {
                if (buff.length() > 0) {
                    buff.append(',');
                }
                for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                    if (i > 1) {
                        buff.append(':');
                    }
                    buff.append(rs.getString(i));
                }
            }
        }
        return buff.toString();
    }
}
