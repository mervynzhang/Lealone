package com.lealone.test.sql.dml;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.db.api.Trigger;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Third-round DML wait/retry regressions:
 * - BEFORE trigger / sequence / DEFAULT / LOB are evaluated once and row savepoint is rolled back.
 * - INSERT list and INSERT ... SELECT retain/replay the failed row (QFlat dedupe).
 */
public class ThirdRoundDmlRetryPreparedStateAuditTest extends SqlAssertTestBase {

    public static class BeforeTrigger implements Trigger {
        static final AtomicInteger COUNT = new AtomicInteger();
        static volatile String AUDIT_TABLE;
        static volatile Object[] LAST_OLD;
        static volatile Object[] LAST_NEW;

        static void reset(String auditTable) {
            COUNT.set(0);
            AUDIT_TABLE = auditTable;
            LAST_OLD = null;
            LAST_NEW = null;
        }

        @Override
        public void init(Connection conn, String schemaName, String triggerName, String tableName,
                boolean before, int type) throws SQLException {
        }

        @Override
        public void fire(Connection conn, Object[] oldRow, Object[] newRow) throws SQLException {
            COUNT.incrementAndGet();
            LAST_OLD = oldRow;
            LAST_NEW = newRow;
            String audit = AUDIT_TABLE;
            if (audit != null) {
                try (Statement st = conn.createStatement()) {
                    st.executeUpdate("INSERT INTO " + audit + " VALUES(1)");
                }
            }
        }

        @Override
        public void close() throws SQLException {
        }

        @Override
        public void remove() throws SQLException {
        }
    }

    public static class AfterTrigger implements Trigger {
        static final AtomicInteger COUNT = new AtomicInteger();
        static volatile Object[] LAST_OLD;
        static volatile Object[] LAST_NEW;

        static void reset() {
            COUNT.set(0);
            LAST_OLD = null;
            LAST_NEW = null;
        }

        @Override
        public void init(Connection conn, String schemaName, String triggerName, String tableName,
                boolean before, int type) throws SQLException {
        }

        @Override
        public void fire(Connection conn, Object[] oldRow, Object[] newRow) throws SQLException {
            COUNT.incrementAndGet();
            LAST_OLD = oldRow;
            LAST_NEW = newRow;
        }

        @Override
        public void close() throws SQLException {
        }

        @Override
        public void remove() throws SQLException {
        }
    }

    private interface SqlAction {
        int run() throws Exception;
    }

    private int runAfterUncommittedDelete(final String deleteSql, final String blockedSql)
            throws Exception {
        final Connection c1 = getConnection();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final AtomicInteger count = new AtomicInteger(-1);
        final CountDownLatch done = new CountDownLatch(1);
        try {
            c1.setAutoCommit(false);
            try (Statement s = c1.createStatement()) {
                s.executeUpdate(deleteSql);
            }
            Thread t = new Thread(() -> {
                try (Connection c = getConnection(); Statement s = c.createStatement()) {
                    count.set(s.executeUpdate(blockedSql));
                } catch (Throwable e) {
                    error.set(e);
                } finally {
                    done.countDown();
                }
            });
            t.start();
            Thread.sleep(500);
            c1.commit();
            assertTrue("waiter hung: " + blockedSql, done.await(20, TimeUnit.SECONDS));
            assertNull("waiter failed: " + blockedSql + " -> " + error.get(), error.get());
            return count.get();
        } finally {
            c1.close();
        }
    }

    @Test(timeout = 60000)
    public void updateWaitReusesPreparedRowAndPreservesSideEffects() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS tr_u_audit");
        executeUpdate("DROP TABLE IF EXISTS tr_u");
        executeUpdate("DROP SEQUENCE IF EXISTS tr_u_seq");
        executeUpdate("CREATE TABLE tr_u_audit(id int)");
        executeUpdate("CREATE SEQUENCE tr_u_seq START WITH 1 INCREMENT BY 1 CACHE 1");
        executeUpdate("CREATE TABLE tr_u(id int primary key, u int unique, seqv bigint, "
                + "lob clob, d varchar(10) DEFAULT 'D')");
        executeUpdate("INSERT INTO tr_u VALUES(1, 10, 0, NULL, 'orig')");
        executeUpdate("INSERT INTO tr_u VALUES(2, 20, 0, NULL, 'x')");
        executeUpdate("CREATE TRIGGER tr_u_bt BEFORE UPDATE ON tr_u FOR EACH ROW "
                + "QUEUE 10 NOWAIT CALL \"" + BeforeTrigger.class.getName() + "\"");
        executeUpdate("CREATE TRIGGER tr_u_at AFTER UPDATE ON tr_u FOR EACH ROW "
                + "QUEUE 10 NOWAIT CALL \"" + AfterTrigger.class.getName() + "\"");
        BeforeTrigger.reset("tr_u_audit");
        AfterTrigger.reset();
        try {
            int updated = runAfterUncommittedDelete("DELETE FROM tr_u WHERE id = 2",
                    "UPDATE tr_u SET u = 20, seqv = tr_u_seq.NEXTVAL, "
                            + "lob = REPEAT('Z', 5000), d = DEFAULT WHERE id = 1");
            assertEquals(1, updated);
            assertEquals("BEFORE UPDATE must fire once", 1, BeforeTrigger.COUNT.get());
            assertEquals("AFTER UPDATE must fire once", 1, AfterTrigger.COUNT.get());
            assertEquals("trigger side effect must not be rolled back", 1L,
                    getLongValue("SELECT COUNT(*) FROM tr_u_audit"));
            assertEquals(1L, getLongValue("SELECT COUNT(*) FROM tr_u WHERE id = 1 "
                    + "AND u = 20 AND seqv = 1 AND d = 'D' AND LENGTH(lob) = 5000"));
            assertEquals(5000L, getLongValue("SELECT LENGTH(lob) FROM tr_u WHERE id = 1"));
            assertEquals("D", getStringValue("SELECT d FROM tr_u WHERE id = 1"));
            assertEquals("NEXTVAL must be consumed once", 2L,
                    getLongValue("SELECT tr_u_seq.NEXTVAL"));
            assertNotNull(AfterTrigger.LAST_OLD);
            assertEquals(10, ((Number) AfterTrigger.LAST_OLD[1]).intValue());
            assertEquals(20, ((Number) AfterTrigger.LAST_NEW[1]).intValue());
        } finally {
            executeUpdate("DROP TRIGGER IF EXISTS tr_u_bt");
            executeUpdate("DROP TRIGGER IF EXISTS tr_u_at");
            executeUpdate("DROP TABLE IF EXISTS tr_u");
            executeUpdate("DROP TABLE IF EXISTS tr_u_audit");
            executeUpdate("DROP SEQUENCE IF EXISTS tr_u_seq");
        }
    }

    @Test(timeout = 60000)
    public void insertListWaitRetainsEveryRowAndEvaluatesOnce() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS tr_li_audit");
        executeUpdate("DROP TABLE IF EXISTS tr_li");
        executeUpdate("DROP SEQUENCE IF EXISTS tr_li_seq");
        executeUpdate("CREATE TABLE tr_li_audit(id int)");
        executeUpdate("CREATE SEQUENCE tr_li_seq START WITH 1 INCREMENT BY 1 CACHE 1");
        executeUpdate("CREATE TABLE tr_li(id int primary key, v int, seqv bigint, lob clob)");
        executeUpdate("INSERT INTO tr_li VALUES(1, 1, 0, NULL)");
        executeUpdate("CREATE TRIGGER tr_li_bt BEFORE INSERT ON tr_li FOR EACH ROW "
                + "QUEUE 10 NOWAIT CALL \"" + BeforeTrigger.class.getName() + "\"");
        BeforeTrigger.reset("tr_li_audit");
        try {
            int inserted = runAfterUncommittedDelete("DELETE FROM tr_li WHERE id = 1",
                    "INSERT INTO tr_li VALUES"
                            + "(1, 111, tr_li_seq.NEXTVAL, REPEAT('A', 5000)),"
                            + "(2, 222, tr_li_seq.NEXTVAL, REPEAT('B', 5000)),"
                            + "(3, 333, tr_li_seq.NEXTVAL, REPEAT('C', 5000))");
            assertEquals(3, inserted);
            assertEquals(3L, getLongValue("SELECT COUNT(*) FROM tr_li"));
            assertEquals(3, BeforeTrigger.COUNT.get());
            assertEquals(3L, getLongValue("SELECT COUNT(*) FROM tr_li_audit"));
            assertEquals(1, (int) getLongValue("SELECT COUNT(*) FROM tr_li WHERE id = 1 "
                    + "AND v = 111 AND seqv = 1 AND LENGTH(lob) = 5000"));
            assertEquals(1, (int) getLongValue("SELECT COUNT(*) FROM tr_li WHERE id = 2 "
                    + "AND v = 222 AND seqv = 2 AND LENGTH(lob) = 5000"));
            assertEquals(1, (int) getLongValue("SELECT COUNT(*) FROM tr_li WHERE id = 3 "
                    + "AND v = 333 AND seqv = 3 AND LENGTH(lob) = 5000"));
            assertEquals("NEXTVAL must be consumed once per row", 4L,
                    getLongValue("SELECT tr_li_seq.NEXTVAL"));
        } finally {
            executeUpdate("DROP TRIGGER IF EXISTS tr_li_bt");
            executeUpdate("DROP TABLE IF EXISTS tr_li");
            executeUpdate("DROP TABLE IF EXISTS tr_li_audit");
            executeUpdate("DROP SEQUENCE IF EXISTS tr_li_seq");
        }
    }

    @Test(timeout = 60000)
    public void insertSelectWaitRetainsFailedRowDespiteQFlatDedupe() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS tr_is_audit");
        executeUpdate("DROP TABLE IF EXISTS tr_is_src");
        executeUpdate("DROP TABLE IF EXISTS tr_is_dst");
        executeUpdate("DROP SEQUENCE IF EXISTS tr_is_seq");
        executeUpdate("CREATE TABLE tr_is_audit(id int)");
        executeUpdate("CREATE SEQUENCE tr_is_seq START WITH 1 INCREMENT BY 1 CACHE 1");
        executeUpdate("CREATE TABLE tr_is_src(id int primary key, v int)");
        executeUpdate("INSERT INTO tr_is_src VALUES(1, 11), (2, 22), (3, 33), (4, 44)");
        executeUpdate("CREATE TABLE tr_is_dst(id int primary key, v int, seqv bigint, lob clob)");
        executeUpdate("INSERT INTO tr_is_dst VALUES(1, 0, 0, NULL)");
        executeUpdate("CREATE TRIGGER tr_is_bt BEFORE INSERT ON tr_is_dst FOR EACH ROW "
                + "QUEUE 10 NOWAIT CALL \"" + BeforeTrigger.class.getName() + "\"");
        BeforeTrigger.reset("tr_is_audit");
        try {
            int inserted = runAfterUncommittedDelete("DELETE FROM tr_is_dst WHERE id = 1",
                    "INSERT INTO tr_is_dst(id, v, seqv, lob) "
                            + "SELECT id, v * 10, tr_is_seq.NEXTVAL, REPEAT('R', 5000) "
                            + "FROM tr_is_src");
            assertEquals(4, inserted);
            assertEquals(4L, getLongValue("SELECT COUNT(*) FROM tr_is_dst"));
            assertEquals(4, BeforeTrigger.COUNT.get());
            assertEquals(4L, getLongValue("SELECT COUNT(*) FROM tr_is_audit"));
            String dump = "";
            try (Statement s = conn.createStatement();
                 ResultSet rs = s.executeQuery("SELECT id, v, seqv, LENGTH(lob) FROM tr_is_dst ORDER BY id")) {
                while (rs.next()) {
                    dump += "[" + rs.getInt(1) + "," + rs.getInt(2) + "," + rs.getLong(3) + ","
                            + rs.getLong(4) + "]";
                }
            }
            for (int id = 1; id <= 4; id++) {
                assertEquals("row " + id + " dump=" + dump, 1,
                        (int) getLongValue("SELECT COUNT(*) FROM tr_is_dst WHERE id = " + id
                                + " AND v = " + (id * 110) + " AND seqv = " + id
                                + " AND LENGTH(lob) = 5000"));
            }
            assertEquals("NEXTVAL must be consumed once per row", 5L,
                    getLongValue("SELECT tr_is_seq.NEXTVAL"));
        } finally {
            executeUpdate("DROP TRIGGER IF EXISTS tr_is_bt");
            executeUpdate("DROP TABLE IF EXISTS tr_is_dst");
            executeUpdate("DROP TABLE IF EXISTS tr_is_src");
            executeUpdate("DROP TABLE IF EXISTS tr_is_audit");
            executeUpdate("DROP SEQUENCE IF EXISTS tr_is_seq");
        }
    }

    @Test(timeout = 60000)
    public void updatePrimaryKeyWaitRetainsPreparedRowAndTriggersOnce() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS tr_pk_audit");
        executeUpdate("DROP TABLE IF EXISTS tr_pk");
        executeUpdate("CREATE TABLE tr_pk_audit(id int)");
        executeUpdate("CREATE TABLE tr_pk(id int primary key, v int)");
        executeUpdate("INSERT INTO tr_pk VALUES(1, 10), (2, 20)");
        executeUpdate("CREATE TRIGGER tr_pk_bt BEFORE UPDATE ON tr_pk FOR EACH ROW "
                + "QUEUE 10 NOWAIT CALL \"" + BeforeTrigger.class.getName() + "\"");
        executeUpdate("CREATE TRIGGER tr_pk_at AFTER UPDATE ON tr_pk FOR EACH ROW "
                + "QUEUE 10 NOWAIT CALL \"" + AfterTrigger.class.getName() + "\"");
        BeforeTrigger.reset("tr_pk_audit");
        AfterTrigger.reset();
        try {
            int updated = runAfterUncommittedDelete("DELETE FROM tr_pk WHERE id = 2",
                    "UPDATE tr_pk SET id = 2 WHERE id = 1");
            assertEquals(1, updated);
            assertEquals(1, BeforeTrigger.COUNT.get());
            assertEquals(1, AfterTrigger.COUNT.get());
            assertEquals(1L, getLongValue("SELECT COUNT(*) FROM tr_pk_audit"));
            assertEquals(1L, getLongValue("SELECT COUNT(*) FROM tr_pk WHERE id = 2 AND v = 10"));
            assertEquals(1L, getLongValue("SELECT COUNT(*) FROM tr_pk"));
            assertEquals(1, ((Number) AfterTrigger.LAST_OLD[0]).intValue());
            assertEquals(2, ((Number) AfterTrigger.LAST_NEW[0]).intValue());
        } finally {
            executeUpdate("DROP TRIGGER IF EXISTS tr_pk_bt");
            executeUpdate("DROP TRIGGER IF EXISTS tr_pk_at");
            executeUpdate("DROP TABLE IF EXISTS tr_pk");
            executeUpdate("DROP TABLE IF EXISTS tr_pk_audit");
        }
    }

    @Test(timeout = 60000)
    public void mergeInsertWaitRetainsPreparedRowAndTriggersSequenceOnce() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS tr_m_audit");
        executeUpdate("DROP TABLE IF EXISTS tr_m");
        executeUpdate("DROP SEQUENCE IF EXISTS tr_m_seq");
        executeUpdate("CREATE TABLE tr_m_audit(id int)");
        executeUpdate("CREATE SEQUENCE tr_m_seq START WITH 1 INCREMENT BY 1 CACHE 1");
        executeUpdate("CREATE TABLE tr_m(id int primary key, v int, "
                + "seqd bigint DEFAULT (next value for tr_m_seq))");
        executeUpdate("INSERT INTO tr_m VALUES(1, 0, 0)");
        executeUpdate("CREATE TRIGGER tr_m_bt BEFORE INSERT ON tr_m FOR EACH ROW "
                + "QUEUE 10 NOWAIT CALL \"" + BeforeTrigger.class.getName() + "\"");
        BeforeTrigger.reset("tr_m_audit");
        try {
            int merged = runAfterUncommittedDelete("DELETE FROM tr_m WHERE id = 1",
                    "MERGE INTO tr_m(id, v) KEY(id) VALUES(1, 100)");
            assertEquals(1, merged);
            assertEquals(1, BeforeTrigger.COUNT.get());
            assertEquals(1L, getLongValue("SELECT COUNT(*) FROM tr_m_audit"));
            assertEquals(1L, getLongValue(
                    "SELECT COUNT(*) FROM tr_m WHERE id = 1 AND v = 100 AND seqd = 1"));
            assertEquals(2L, getLongValue("SELECT tr_m_seq.NEXTVAL"));
        } finally {
            executeUpdate("DROP TRIGGER IF EXISTS tr_m_bt");
            executeUpdate("DROP TABLE IF EXISTS tr_m");
            executeUpdate("DROP TABLE IF EXISTS tr_m_audit");
            executeUpdate("DROP SEQUENCE IF EXISTS tr_m_seq");
        }
    }

    @Test(timeout = 60000)
    public void insertAndUpdateDefaultSequenceWaitEvaluatedOnce() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS tr_dseq_i_audit");
        executeUpdate("DROP TABLE IF EXISTS tr_dseq_i");
        executeUpdate("DROP SEQUENCE IF EXISTS tr_dseq_i_seq");
        executeUpdate("CREATE TABLE tr_dseq_i_audit(id int)");
        executeUpdate("CREATE SEQUENCE tr_dseq_i_seq START WITH 1 INCREMENT BY 1 CACHE 1");
        executeUpdate("CREATE TABLE tr_dseq_i(id int primary key, v int, "
                + "seqd bigint DEFAULT (next value for tr_dseq_i_seq))");
        executeUpdate("INSERT INTO tr_dseq_i(id, v) VALUES(1, 0)");
        executeUpdate("CREATE TRIGGER tr_dseq_i_bt BEFORE INSERT ON tr_dseq_i FOR EACH ROW "
                + "QUEUE 10 NOWAIT CALL \"" + BeforeTrigger.class.getName() + "\"");
        BeforeTrigger.reset("tr_dseq_i_audit");
        try {
            int inserted = runAfterUncommittedDelete("DELETE FROM tr_dseq_i WHERE id = 1",
                    "INSERT INTO tr_dseq_i(id, v) VALUES(1, 100), (2, 200)");
            assertEquals(2, inserted);
            assertEquals(2, BeforeTrigger.COUNT.get());
            assertEquals(2L, getLongValue("SELECT COUNT(*) FROM tr_dseq_i_audit"));
            assertEquals(1L, getLongValue(
                    "SELECT COUNT(*) FROM tr_dseq_i WHERE id = 1 AND seqd = 2"));
            assertEquals(1L, getLongValue(
                    "SELECT COUNT(*) FROM tr_dseq_i WHERE id = 2 AND seqd = 3"));
            assertEquals(4L, getLongValue("SELECT tr_dseq_i_seq.NEXTVAL"));
        } finally {
            executeUpdate("DROP TRIGGER IF EXISTS tr_dseq_i_bt");
            executeUpdate("DROP TABLE IF EXISTS tr_dseq_i");
            executeUpdate("DROP TABLE IF EXISTS tr_dseq_i_audit");
            executeUpdate("DROP SEQUENCE IF EXISTS tr_dseq_i_seq");
        }

        executeUpdate("DROP TABLE IF EXISTS tr_dseq_u_audit");
        executeUpdate("DROP TABLE IF EXISTS tr_dseq_u");
        executeUpdate("DROP SEQUENCE IF EXISTS tr_dseq_u_seq");
        executeUpdate("CREATE TABLE tr_dseq_u_audit(id int)");
        executeUpdate("CREATE SEQUENCE tr_dseq_u_seq START WITH 1 INCREMENT BY 1 CACHE 1");
        executeUpdate("CREATE TABLE tr_dseq_u(id int primary key, u int unique, "
                + "seqd bigint DEFAULT (next value for tr_dseq_u_seq))");
        executeUpdate("INSERT INTO tr_dseq_u VALUES(1, 10, 0), (2, 20, 0)");
        executeUpdate("CREATE TRIGGER tr_dseq_u_bt BEFORE UPDATE ON tr_dseq_u FOR EACH ROW "
                + "QUEUE 10 NOWAIT CALL \"" + BeforeTrigger.class.getName() + "\"");
        BeforeTrigger.reset("tr_dseq_u_audit");
        try {
            int updated = runAfterUncommittedDelete("DELETE FROM tr_dseq_u WHERE id = 2",
                    "UPDATE tr_dseq_u SET u = 20, seqd = DEFAULT WHERE id = 1");
            assertEquals(1, updated);
            assertEquals(1, BeforeTrigger.COUNT.get());
            assertEquals(1L, getLongValue("SELECT COUNT(*) FROM tr_dseq_u_audit"));
            assertEquals(1L, getLongValue(
                    "SELECT COUNT(*) FROM tr_dseq_u WHERE id = 1 AND u = 20 AND seqd = 1"));
            assertEquals(2L, getLongValue("SELECT tr_dseq_u_seq.NEXTVAL"));
        } finally {
            executeUpdate("DROP TRIGGER IF EXISTS tr_dseq_u_bt");
            executeUpdate("DROP TABLE IF EXISTS tr_dseq_u");
            executeUpdate("DROP TABLE IF EXISTS tr_dseq_u_audit");
            executeUpdate("DROP SEQUENCE IF EXISTS tr_dseq_u_seq");
        }
    }

    private String getStringValue(String sql) throws Exception {
        try (Statement s = conn.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getString(1);
        }
    }

    private long getLongValue(String sql) throws Exception {
        try (Statement s = conn.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getLong(1);
        }
    }
}
