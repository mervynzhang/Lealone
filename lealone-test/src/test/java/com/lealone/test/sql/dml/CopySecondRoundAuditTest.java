/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.dml;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;

import org.junit.Test;

import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Second-round COPY audit regressions: delimiter/escape ambiguity, CSV NULL marker quoting,
 * bounded field parsing and COPY FROM wait/retry row retention.
 */
public class CopySecondRoundAuditTest extends SqlAssertTestBase {

    private Path dir;

    private Path tempDir(String prefix) throws Exception {
        dir = Files.createTempDirectory(Path.of("/tmp/opencode"), prefix);
        return dir;
    }

    private void cleanupDir() {
        if (dir == null) {
            return;
        }
        try {
            Files.walk(dir).sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignore) {
                }
            });
        } catch (Exception ignore) {
        }
        dir = null;
    }

    @Test
    public void textDelimiterCollidingWithEscapesRoundTrips() throws Exception {
        Path d = tempDir("copy_sr_delim_");
        String[] delimiters = { "n", "t", "b", "f", "r", "v", "x", "X", "0", "7" };
        try {
            executeUpdate("DROP TABLE IF EXISTS copy_sr_delim");
            executeUpdate("CREATE TABLE copy_sr_delim(s varchar(200))");
            for (int i = 0; i < delimiters.length; i++) {
                String delim = delimiters[i];
                String value = "a" + delim + "b\\n\\t\\x41\\0\nline\ttab" + delim;
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO copy_sr_delim VALUES(?)")) {
                    ps.setString(1, value);
                    ps.executeUpdate();
                }
                Path out = d.resolve("delim_" + i + ".txt");
                assertUpdateCount(1, "COPY (SELECT s FROM copy_sr_delim) TO '" + out
                        + "' WITH (FORMAT text, DELIMITER '" + delim + "')");
                executeUpdate("DELETE FROM copy_sr_delim");
                assertUpdateCount(1, "COPY copy_sr_delim FROM '" + out
                        + "' WITH (FORMAT text, DELIMITER '" + delim + "')");
                assertQueryEquals(value, "SELECT s FROM copy_sr_delim");
                assertQueryEquals((long) value.length(),
                        "SELECT LENGTH(s) FROM copy_sr_delim");
                executeUpdate("DELETE FROM copy_sr_delim");
            }
        } finally {
            executeUpdate("DROP TABLE IF EXISTS copy_sr_delim");
            cleanupDir();
        }
    }

    @Test
    public void csvNullMarkerRoundTripAndQuoteValidation() throws Exception {
        Path d = tempDir("copy_sr_csv_null_");
        Path out = d.resolve("null.csv");
        try {
            executeUpdate("DROP TABLE IF EXISTS copy_sr_csv_null");
            executeUpdate("DROP TABLE IF EXISTS copy_sr_csv_null2");
            executeUpdate("CREATE TABLE copy_sr_csv_null(id int, s varchar(20))");
            executeUpdate("CREATE TABLE copy_sr_csv_null2(id int, s varchar(20))");
            executeUpdate("INSERT INTO copy_sr_csv_null VALUES(1, 'NULL'), (2, NULL), "
                    + "(3, ''), (4, 'a,b'), (5, 'q\"q')");
            assertUpdateCount(5, "COPY (SELECT id, s FROM copy_sr_csv_null ORDER BY id) TO '"
                    + out + "' WITH (FORMAT csv, NULL 'NULL')");
            String text = Files.readString(out, StandardCharsets.UTF_8);
            // A non-NULL string equal to the NULL marker must be quoted, NULL must stay unquoted.
            assertTrue(text, text.contains("1,\"NULL\""));
            assertTrue(text, text.contains("2,NULL"));
            assertUpdateCount(5, "COPY copy_sr_csv_null2 FROM '" + out
                    + "' WITH (FORMAT csv, NULL 'NULL')");
            assertQueryEquals("NULL", "SELECT s FROM copy_sr_csv_null2 WHERE id = 1");
            assertQueryNull("SELECT s FROM copy_sr_csv_null2 WHERE id = 2");
            assertQueryEquals("", "SELECT s FROM copy_sr_csv_null2 WHERE id = 3");
            assertQueryEquals("a,b", "SELECT s FROM copy_sr_csv_null2 WHERE id = 4");
            assertQueryEquals("q\"q", "SELECT s FROM copy_sr_csv_null2 WHERE id = 5");

            assertSqlFails("COPY copy_sr_csv_null2 FROM '" + out
                    + "' WITH (FORMAT csv, NULL '\"')");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS copy_sr_csv_null");
            executeUpdate("DROP TABLE IF EXISTS copy_sr_csv_null2");
            cleanupDir();
        }
    }

    @Test(timeout = 60000)
    public void fieldCountIsBoundedWhileParsing() throws Exception {
        Path d = tempDir("copy_sr_fields_");
        try {
            executeUpdate("DROP TABLE IF EXISTS copy_sr_fields");
            executeUpdate("CREATE TABLE copy_sr_fields(a int, b int)");
            StringBuilder sb = new StringBuilder();
            // A single hostile line with 200000 fields must be rejected without storing them all.
            for (int i = 0; i < 200000; i++) {
                sb.append("1\t");
            }
            sb.append("2\n3\t4\n");
            Path in = d.resolve("fields.txt");
            Files.writeString(in, sb.toString(), StandardCharsets.UTF_8);
            assertUpdateCount(1, "COPY copy_sr_fields FROM '" + in
                    + "' WITH (FORMAT text, ON_ERROR ignore)");
            assertQueryEquals(1L, "SELECT COUNT(*) FROM copy_sr_fields");
            assertQueryEquals(3, "SELECT a FROM copy_sr_fields");
            assertQueryEquals(4, "SELECT b FROM copy_sr_fields");

            StringBuilder csv = new StringBuilder();
            for (int i = 0; i < 100000; i++) {
                csv.append("1,");
            }
            csv.append("2\n3,4\n");
            Path csvIn = d.resolve("fields.csv");
            Files.writeString(csvIn, csv.toString(), StandardCharsets.UTF_8);
            executeUpdate("DELETE FROM copy_sr_fields");
            assertUpdateCount(1, "COPY copy_sr_fields FROM '" + csvIn
                    + "' WITH (FORMAT csv, ON_ERROR ignore)");
            assertQueryEquals(3, "SELECT a FROM copy_sr_fields");

            assertSqlFails("COPY copy_sr_fields FROM '" + in + "' WITH (FORMAT text)");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS copy_sr_fields");
            cleanupDir();
        }
    }
}
