package com.lealone.test.sql.dml;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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

public class ThirdRoundCopyRetryAuditTest extends SqlAssertTestBase {

    public static class CopyBeforeTrigger implements Trigger {
        static final AtomicInteger COUNT = new AtomicInteger();
        static volatile String AUDIT_TABLE;

        static void reset(String audit) {
            COUNT.set(0);
            AUDIT_TABLE = audit;
        }

        @Override
        public void init(Connection conn, String schemaName, String triggerName, String tableName,
                boolean before, int type) throws SQLException {
        }

        @Override
        public void fire(Connection conn, Object[] oldRow, Object[] newRow) throws SQLException {
            COUNT.incrementAndGet();
            String audit = AUDIT_TABLE;
            if (audit != null) {
                try (Statement s = conn.createStatement()) {
                    s.executeUpdate("INSERT INTO " + audit + " VALUES(1)");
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

    @Test(timeout = 60000)
    public void copyFromWaitReusesPreparedRowDefaultSequenceTriggerAndLob() throws Exception {
        Path dir = Files.createTempDirectory(Path.of("/tmp/opencode"),
                "tr_copy_retry_" + System.nanoTime());
        Path in = dir.resolve("in.txt");
        String big = "Q".repeat(5000);
        Files.writeString(in, "1\t111\t" + big + "\n2\t222\t"
                + "R".repeat(5000) + "\n", StandardCharsets.UTF_8);
        executeUpdate("DROP TABLE IF EXISTS tr_cr_audit");
        executeUpdate("DROP TABLE IF EXISTS tr_cr");
        executeUpdate("DROP SEQUENCE IF EXISTS tr_cr_seq");
        executeUpdate("CREATE TABLE tr_cr_audit(id int)");
        executeUpdate("CREATE SEQUENCE tr_cr_seq START WITH 1 INCREMENT BY 1 CACHE 1");
        executeUpdate("CREATE TABLE tr_cr(id int primary key, v int, c clob, "
                + "seqd bigint DEFAULT (next value for tr_cr_seq))");
        executeUpdate("INSERT INTO tr_cr(id, v, c) VALUES(1, 0, NULL)");
        executeUpdate("CREATE TRIGGER tr_cr_bt BEFORE INSERT ON tr_cr FOR EACH ROW "
                + "QUEUE 10 NOWAIT CALL \"" + CopyBeforeTrigger.class.getName() + "\"");
        CopyBeforeTrigger.reset("tr_cr_audit");
        Connection c1 = getConnection();
        try {
            c1.setAutoCommit(false);
            try (Statement s = c1.createStatement()) {
                s.executeUpdate("DELETE FROM tr_cr WHERE id = 1");
            }
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Throwable> error = new AtomicReference<>();
            AtomicInteger count = new AtomicInteger(-1);
            Thread t = new Thread(() -> {
                try (Connection c = getConnection(); Statement s = c.createStatement()) {
                    count.set(s.executeUpdate("COPY tr_cr(id, v, c) FROM '" + in
                            + "' WITH (FORMAT text)"));
                } catch (Throwable e) {
                    error.set(e);
                } finally {
                    done.countDown();
                }
            });
            t.start();
            Thread.sleep(500);
            c1.commit();
            assertTrue("copy waiter hung", done.await(20, TimeUnit.SECONDS));
            assertNull("copy waiter failed: " + error.get(), error.get());
            assertEquals(2, count.get());
            assertEquals(2, CopyBeforeTrigger.COUNT.get());
            assertEquals(2L, getLongValue("SELECT COUNT(*) FROM tr_cr_audit"));
            assertEquals(2L, getLongValue("SELECT COUNT(*) FROM tr_cr"));
            assertEquals(1L, getLongValue("SELECT COUNT(*) FROM tr_cr WHERE id = 1 "
                    + "AND v = 111 AND seqd = 2 AND LENGTH(c) = 5000"));
            assertEquals(1L, getLongValue("SELECT COUNT(*) FROM tr_cr WHERE id = 2 "
                    + "AND v = 222 AND seqd = 3 AND LENGTH(c) = 5000"));
            assertEquals(4L, getLongValue("SELECT tr_cr_seq.NEXTVAL"));
        } finally {
            c1.close();
            executeUpdate("DROP TRIGGER IF EXISTS tr_cr_bt");
            executeUpdate("DROP TABLE IF EXISTS tr_cr");
            executeUpdate("DROP TABLE IF EXISTS tr_cr_audit");
            executeUpdate("DROP SEQUENCE IF EXISTS tr_cr_seq");
            Files.deleteIfExists(in);
            Files.deleteIfExists(dir);
        }
    }

    private long getLongValue(String sql) throws Exception {
        try (Statement s = conn.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getLong(1);
        }
    }
}
