/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.dml;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.junit.Test;

import com.lealone.db.api.Trigger;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Regression tests for COPY audit fixes: path confinement, atomic output, per-row ignore,
 * SET_NULL validation and text NULL string escaping.
 */
public class CopyAuditFixesTest extends SqlAssertTestBase {

    public static class AfterInsertCounter implements Trigger {
        static final AtomicInteger COUNT = new AtomicInteger();

        @Override
        public void init(Connection conn, String schemaName, String triggerName, String tableName,
                boolean before, int type) throws SQLException {
        }

        @Override
        public void fire(Connection conn, Object[] oldRow, Object[] newRow) throws SQLException {
            COUNT.incrementAndGet();
        }

        @Override
        public void close() throws SQLException {
        }

        @Override
        public void remove() throws SQLException {
        }
    }

    @Test
    public void copyToIsAtomicAndCleansTempFile() throws Exception {
        Path dir = Files.createTempDirectory(Path.of("/tmp/opencode"), "copy_atomic_");
        Path out = dir.resolve("out.txt");
        try {
            executeUpdate("DROP TABLE IF EXISTS copy_audit_atomic");
            executeUpdate("CREATE TABLE copy_audit_atomic(id int primary key, v int)");
            executeUpdate("INSERT INTO copy_audit_atomic VALUES(1, 10), (2, 20), (3, 30)");
            Files.writeString(out, "KEEP", StandardCharsets.UTF_8);
            assertSqlFails("COPY (SELECT id, CASE WHEN id > 2 THEN CAST('bad' AS INT) "
                    + "ELSE v END AS v FROM copy_audit_atomic ORDER BY id) TO '" + out
                    + "' WITH (FORMAT text)");
            assertEquals("KEEP", Files.readString(out, StandardCharsets.UTF_8));
            try (Stream<Path> files = Files.list(dir)) {
                assertEquals(1L, files.count());
            }
            assertUpdateCount(3, "COPY (SELECT id, v FROM copy_audit_atomic ORDER BY id) TO '" + out
                    + "' WITH (FORMAT text)");
            assertTrue(Files.readString(out, StandardCharsets.UTF_8).contains("3\t30"));
        } finally {
            executeUpdate("DROP TABLE IF EXISTS copy_audit_atomic");
            Files.deleteIfExists(out);
            Files.deleteIfExists(dir);
        }
    }

    @Test
    public void copyPathRejectsTraversalSymlinksAndOutsideConfiguredDir() throws Exception {
        Path dir = Files.createTempDirectory(Path.of("/tmp/opencode"), "copy_path_");
        Path outsideDir = Files.createTempDirectory(Path.of("/tmp/opencode"), "copy_outside_");
        Path source = dir.resolve("source.txt");
        Path link = dir.resolve("link.txt");
        Path outside = outsideDir.resolve("outside.txt");
        Path toLink = outsideDir.resolve("to_link.txt");
        String oldProp = System.getProperty("lealone.copy.dir");
        try {
            executeUpdate("DROP TABLE IF EXISTS copy_audit_path");
            executeUpdate("CREATE TABLE copy_audit_path(id int)");
            Files.writeString(source, "1\n", StandardCharsets.UTF_8);
            Files.writeString(outside, "2\n", StandardCharsets.UTF_8);
            Files.createSymbolicLink(link, source);

            assertSqlFails("COPY copy_audit_path FROM '" + link + "'");
            Path traversal = dir.resolve("..").resolve(outside.getFileName());
            assertSqlFails("COPY copy_audit_path FROM '" + traversal + "'");
            Files.createSymbolicLink(toLink, outside);
            assertSqlFails("COPY (SELECT 1) TO '" + toLink + "' WITH (FORMAT text)");
            assertEquals("2\n", Files.readString(outside, StandardCharsets.UTF_8));

            System.setProperty("lealone.copy.dir", dir.toString());
            assertSqlFails("COPY copy_audit_path FROM '" + outside + "'");
            assertUpdateCount(1, "COPY copy_audit_path FROM '" + source + "'");
            assertQueryEquals(1L, "SELECT COUNT(*) FROM copy_audit_path");
        } finally {
            if (oldProp == null) {
                System.clearProperty("lealone.copy.dir");
            } else {
                System.setProperty("lealone.copy.dir", oldProp);
            }
            executeUpdate("DROP TABLE IF EXISTS copy_audit_path");
            Files.deleteIfExists(link);
            Files.deleteIfExists(source);
            Files.deleteIfExists(toLink);
            Files.deleteIfExists(outside);
            Files.deleteIfExists(dir);
            Files.deleteIfExists(outsideDir);
        }
    }

    @Test
    public void copyTextEscapesCustomNullStringCollisionAndValidatesOptions() throws Exception {
        Path dir = Files.createTempDirectory(Path.of("/tmp/opencode"), "copy_null_");
        Path out = dir.resolve("out.txt");
        try {
            executeUpdate("DROP TABLE IF EXISTS copy_audit_null");
            executeUpdate("DROP TABLE IF EXISTS copy_audit_null2");
            executeUpdate("CREATE TABLE copy_audit_null(id int, s varchar(10))");
            executeUpdate("CREATE TABLE copy_audit_null2(id int, s varchar(10))");
            executeUpdate("INSERT INTO copy_audit_null VALUES(1, 'NULL'), (2, NULL), "
                    + "(3, '\\N'), (4, 'n')");
            assertUpdateCount(4, "COPY (SELECT id, s FROM copy_audit_null ORDER BY id) TO '" + out
                    + "' WITH (FORMAT text, NULL 'NULL')");
            assertUpdateCount(4, "COPY copy_audit_null2 FROM '" + out
                    + "' WITH (FORMAT text, NULL 'NULL')");
            assertQueryEquals("NULL", "SELECT s FROM copy_audit_null2 WHERE id = 1");
            assertQueryNull("SELECT s FROM copy_audit_null2 WHERE id = 2");
            assertQueryEquals("\\N", "SELECT s FROM copy_audit_null2 WHERE id = 3");
            assertQueryEquals("n", "SELECT s FROM copy_audit_null2 WHERE id = 4");

            assertSqlFails("COPY copy_audit_null FROM '" + out
                    + "' WITH (FORMAT text, NULL 'a\nb')");
            assertSqlFails("COPY copy_audit_null FROM '" + out
                    + "' WITH (FORMAT csv, NULL ',')");
            assertSqlFails("COPY copy_audit_null FROM '" + out
                    + "' WITH (FORMAT text, NULL 'a\tb')");
            assertSqlFails("COPY copy_audit_null FROM '" + out
                    + "' WITH (FORMAT text, NULL '')");
            assertSqlFails("COPY copy_audit_null FROM '" + out
                    + "' WITH (FORMAT text, DELIMITER '\n')");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS copy_audit_null");
            executeUpdate("DROP TABLE IF EXISTS copy_audit_null2");
            Files.deleteIfExists(out);
            Files.deleteIfExists(dir);
        }
    }

    @Test
    public void copyFromIgnoreIsolatesRowsWithoutTriggerReplay() throws Exception {
        Path dir = Files.createTempDirectory(Path.of("/tmp/opencode"), "copy_ignore_");
        Path in = dir.resolve("in.txt");
        try {
            executeUpdate("DROP TABLE IF EXISTS copy_audit_ignore");
            executeUpdate("CREATE TABLE copy_audit_ignore(id int primary key, v int)");
            AfterInsertCounter.COUNT.set(0);
            executeUpdate("CREATE TRIGGER copy_audit_trig AFTER INSERT ON copy_audit_ignore "
                    + "FOR EACH ROW QUEUE 10 NOWAIT CALL \""
                    + AfterInsertCounter.class.getName() + "\"");
            Files.writeString(in, "1\t10\n2\tbad\n1\t99\n3\t30\n4\t40\t50\n5\t50\n",
                    StandardCharsets.UTF_8);
            assertUpdateCount(3, "COPY copy_audit_ignore FROM '" + in
                    + "' WITH (FORMAT text, ON_ERROR ignore)");
            assertQueryEquals(3L, "SELECT COUNT(*) FROM copy_audit_ignore");
            assertQueryEquals(10, "SELECT v FROM copy_audit_ignore WHERE id = 1");
            assertQueryEquals(30, "SELECT v FROM copy_audit_ignore WHERE id = 3");
            assertQueryEquals(50, "SELECT v FROM copy_audit_ignore WHERE id = 5");
            assertEquals("accepted rows must fire the AFTER trigger exactly once",
                    3, AfterInsertCounter.COUNT.get());
        } finally {
            executeUpdate("DROP TRIGGER IF EXISTS copy_audit_trig");
            executeUpdate("DROP TABLE IF EXISTS copy_audit_ignore");
            Files.deleteIfExists(in);
            Files.deleteIfExists(dir);
        }
    }

    @Test
    public void copyFromSetNullValidatesPrecisionScaleAndLength() throws Exception {
        Path dir = Files.createTempDirectory(Path.of("/tmp/opencode"), "copy_setnull_");
        Path in = dir.resolve("in.txt");
        try {
            executeUpdate("DROP TABLE IF EXISTS copy_audit_setnull");
            executeUpdate("CREATE TABLE copy_audit_setnull(id int, n decimal(4,2), "
                    + "v varchar(3))");
            Files.writeString(in, "1\t123.45\tabc\n2\t12.34\tabcd\n3\t1.2\tok\n",
                    StandardCharsets.UTF_8);
            assertUpdateCount(3, "COPY copy_audit_setnull FROM '" + in
                    + "' WITH (FORMAT text, ON_ERROR set_null)");
            assertQueryNull("SELECT n FROM copy_audit_setnull WHERE id = 1");
            assertQueryEquals("abc", "SELECT v FROM copy_audit_setnull WHERE id = 1");
            assertQueryEquals(12.34, "SELECT n FROM copy_audit_setnull WHERE id = 2");
            assertQueryNull("SELECT v FROM copy_audit_setnull WHERE id = 2");
            assertQueryEquals(1.2, "SELECT n FROM copy_audit_setnull WHERE id = 3");
            assertQueryEquals("ok", "SELECT v FROM copy_audit_setnull WHERE id = 3");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS copy_audit_setnull");
            Files.deleteIfExists(in);
            Files.deleteIfExists(dir);
        }
    }

    @Test
    public void copyFromStreamsLargeInputAndCsvQuotedLines() throws Exception {
        Path dir = Files.createTempDirectory(Path.of("/tmp/opencode"), "copy_stream_");
        Path in = dir.resolve("in.txt");
        Path csv = dir.resolve("in.csv");
        try {
            executeUpdate("DROP TABLE IF EXISTS copy_audit_stream");
            executeUpdate("CREATE TABLE copy_audit_stream(id int primary key, v int)");
            StringBuilder sb = new StringBuilder();
            for (int i = 1; i <= 3000; i++) {
                if (i % 1000 == 0) {
                    sb.append(i).append("\tbad\n");
                } else {
                    sb.append(i).append('\t').append(i).append('\n');
                }
            }
            Files.writeString(in, sb.toString(), StandardCharsets.UTF_8);
            assertUpdateCount(2997, "COPY copy_audit_stream FROM '" + in
                    + "' WITH (FORMAT text, ON_ERROR ignore)");
            assertQueryEquals(2997L, "SELECT COUNT(*) FROM copy_audit_stream");

            executeUpdate("TRUNCATE TABLE copy_audit_stream");
            Files.writeString(csv, "1,\"line1\nline2\"\r\n2,ok\r\n", StandardCharsets.UTF_8);
            executeUpdate("DROP TABLE IF EXISTS copy_audit_csv");
            executeUpdate("CREATE TABLE copy_audit_csv(id int, s varchar(20))");
            assertUpdateCount(2, "COPY copy_audit_csv FROM '" + csv
                    + "' WITH (FORMAT csv, ON_ERROR ignore)");
            assertQueryEquals("line1\nline2", "SELECT s FROM copy_audit_csv WHERE id = 1");
            executeUpdate("DROP TABLE IF EXISTS copy_audit_csv");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS copy_audit_stream");
            Files.deleteIfExists(in);
            Files.deleteIfExists(csv);
            Files.deleteIfExists(dir);
        }
    }
}
