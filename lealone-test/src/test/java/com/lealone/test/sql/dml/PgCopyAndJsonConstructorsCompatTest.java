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
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * PostgreSQL compatible file-based COPY and SQL/JSON scalar/aggregate constructors.
 */
public class PgCopyAndJsonConstructorsCompatTest extends SqlAssertTestBase {

    @Test
    public void jsonObjectAndArrayScalarConstructors() {
        assertQueryEquals("{\"a\" : 1, \"b\" : \"x\"}",
                "SELECT JSON_OBJECT('a' VALUE 1, 'b': 'x')");
        assertQueryEquals("[1, \"a\", true, null]",
                "SELECT JSON_ARRAY(1, 'a', TRUE, NULL)");
        assertQueryEquals("{}", "SELECT JSON_OBJECT()");
        assertQueryEquals("[]", "SELECT JSON_ARRAY()");
        assertQueryEquals("{\"a\" : null}",
                "SELECT JSON_OBJECT('a' VALUE NULL)");
        assertQueryEquals("{}",
                "SELECT JSON_OBJECT('a' VALUE NULL ABSENT ON NULL)");
        assertQueryEquals("{\"a\" : null, \"b\" : 2}",
                "SELECT JSON_OBJECT('a' VALUE NULL, 'b' VALUE 2 NULL ON NULL)");
        assertQueryEquals("[1, 2]",
                "SELECT JSON_ARRAY(1, NULL, 2 ABSENT ON NULL)");
        assertQueryEquals("[1, null, 2]",
                "SELECT JSON_ARRAY(1, NULL, 2 NULL ON NULL)");
        assertQueryEquals("{\"a\" : 1, \"a\" : 2}",
                "SELECT JSON_OBJECT('a' VALUE 1, 'a' VALUE 2)");
        assertQueryTrue("SELECT JSON_OBJECT('a' VALUE 1) IS JSON OBJECT WITH UNIQUE KEYS");
        assertQueryTrue("SELECT JSON_ARRAY(1, NULL) IS JSON ARRAY");
        assertQueryTrue("SELECT JSON_OBJECT('q' VALUE 'a\"b\\c') IS JSON OBJECT WITH UNIQUE KEYS");

        assertSqlFails("SELECT JSON_OBJECT('a' VALUE 1, 'a' VALUE 2 WITH UNIQUE KEYS)",
                ErrorCode.DUPLICATE_KEY_1);
        assertSqlFails("SELECT JSON_OBJECT(CAST(NULL AS VARCHAR) VALUE 1)");
    }

    @Test
    public void jsonArrayAndObjectAggregates() {
        executeUpdate("DROP TABLE IF EXISTS pgcopy_wave_agg");
        executeUpdate("CREATE TABLE pgcopy_wave_agg(k varchar(20), v int)");
        try {
            executeUpdate("INSERT INTO pgcopy_wave_agg VALUES('a', 1), ('b', 2), ('a', NULL)");
            assertQueryEquals("{\"a\" : 1, \"b\" : 2, \"a\" : null}",
                    "SELECT JSON_OBJECTAGG(k VALUE v) FROM pgcopy_wave_agg");
            assertQueryEquals("{\"a\" : 1, \"b\" : 2}",
                    "SELECT JSON_OBJECTAGG(k VALUE v ABSENT ON NULL) FROM pgcopy_wave_agg");
            assertQueryEquals("[1, 2, null]",
                    "SELECT JSON_ARRAYAGG(v) FROM pgcopy_wave_agg");
            assertQueryEquals("[1, 2]",
                    "SELECT JSON_ARRAYAGG(v ABSENT ON NULL) FROM pgcopy_wave_agg");
            assertSqlFails(
                    "SELECT JSON_OBJECTAGG(k VALUE v WITH UNIQUE KEYS) FROM pgcopy_wave_agg",
                    ErrorCode.DUPLICATE_KEY_1);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS pgcopy_wave_agg");
        }
    }

    @Test
    public void copyFromTextCsvAndOnError() throws Exception {
        Path dir = Files.createTempDirectory(Path.of("/tmp/opencode"), "pgcopy_wave_");
        Path textFile = dir.resolve("copy_text.txt");
        Path csvFile = dir.resolve("copy_data.csv");
        Path errFile = dir.resolve("copy_err.txt");
        Path headerFile = dir.resolve("copy_header2.txt");
        try {
            executeUpdate("DROP TABLE IF EXISTS pgcopy_wave_t");
            executeUpdate("CREATE TABLE pgcopy_wave_t(id int primary key, "
                    + "name varchar(50), note varchar(100))");
            Files.writeString(textFile,
                    "1\talice\tline\\nbreak\n2\tbob\t\\N\n3\t\\tlead\ttrail\n",
                    StandardCharsets.UTF_8);
            assertUpdateCount(3, "COPY pgcopy_wave_t FROM '" + textFile.toString()
                    + "' WITH (FORMAT text)");
            assertQueryEquals("line\nbreak", "SELECT note FROM pgcopy_wave_t WHERE id = 1");
            assertQueryNull("SELECT note FROM pgcopy_wave_t WHERE id = 2");
            assertQueryEquals("\tlead", "SELECT name FROM pgcopy_wave_t WHERE id = 3");

            Files.writeString(headerFile, "header one\nheader two\n4\tdave\tok\n",
                    StandardCharsets.UTF_8);
            assertUpdateCount(1, "COPY pgcopy_wave_t FROM '" + headerFile.toString()
                    + "' WITH (HEADER 2, DELIMITER '\t', NULL '\\N')");
            assertQueryEquals("dave", "SELECT name FROM pgcopy_wave_t WHERE id = 4");

            Files.writeString(csvFile,
                    "id,name,note\r\n5,\"carol, c\",\"quoted \"\"x\"\"\"\r\n6,,\r\n",
                    StandardCharsets.UTF_8);
            assertUpdateCount(2, "COPY pgcopy_wave_t FROM '" + csvFile.toString()
                    + "' WITH (FORMAT csv, HEADER true)");
            assertQueryEquals("carol, c", "SELECT name FROM pgcopy_wave_t WHERE id = 5");
            assertQueryEquals("quoted \"x\"", "SELECT note FROM pgcopy_wave_t WHERE id = 5");
            assertQueryNull("SELECT name FROM pgcopy_wave_t WHERE id = 6");
            assertQueryNull("SELECT note FROM pgcopy_wave_t WHERE id = 6");

            executeUpdate("DROP TABLE IF EXISTS pgcopy_wave_err");
            executeUpdate("CREATE TABLE pgcopy_wave_err(i int, n int)");
            try {
                Files.writeString(errFile, "1\t10\n2\tbad\n3\t30\n", StandardCharsets.UTF_8);
                assertUpdateCount(2, "COPY pgcopy_wave_err FROM '" + errFile.toString()
                        + "' WITH (FORMAT text, ON_ERROR ignore)");
                assertQueryEquals(2L,
                        "SELECT COUNT(*) FROM pgcopy_wave_err WHERE i IN (1, 3)");
                assertQueryEquals(0L,
                        "SELECT COUNT(*) FROM pgcopy_wave_err WHERE i = 2");

                executeUpdate("TRUNCATE TABLE pgcopy_wave_err");
                assertUpdateCount(3, "COPY pgcopy_wave_err FROM '" + errFile.toString()
                        + "' WITH (FORMAT text, ON_ERROR set_null)");
                assertQueryNull("SELECT n FROM pgcopy_wave_err WHERE i = 2");
            } finally {
                executeUpdate("DROP TABLE IF EXISTS pgcopy_wave_err");
            }
        } finally {
            executeUpdate("DROP TABLE IF EXISTS pgcopy_wave_t");
            Files.deleteIfExists(textFile);
            Files.deleteIfExists(csvFile);
            Files.deleteIfExists(errFile);
            Files.deleteIfExists(headerFile);
            Files.deleteIfExists(dir);
        }
    }

    @Test
    public void copyToTextCsvJsonAndRejections() throws Exception {
        Path dir = Files.createTempDirectory(Path.of("/tmp/opencode"), "pgcopy_to_wave_");
        Path textOut = dir.resolve("out.txt");
        Path csvOut = dir.resolve("out.csv");
        Path jsonOut = dir.resolve("out.json");
        Path jsonArrayOut = dir.resolve("out_array.json");
        try {
            executeUpdate("DROP TABLE IF EXISTS pgcopy_wave_to");
            executeUpdate("CREATE TABLE pgcopy_wave_to(id int primary key, name varchar(50))");
            executeUpdate("INSERT INTO pgcopy_wave_to VALUES(1, 'alice'), (2, NULL)");
            assertUpdateCount(2, "COPY (SELECT id, name FROM pgcopy_wave_to ORDER BY id) TO '"
                    + textOut.toString() + "' WITH (FORMAT text, HEADER)");
            String text = Files.readString(textOut, StandardCharsets.UTF_8).replace("\r", "");
            assertEquals("ID\tNAME\n1\talice\n2\t\\N\n", text);

            assertUpdateCount(2, "COPY (SELECT id, name FROM pgcopy_wave_to ORDER BY id) TO '"
                    + csvOut.toString() + "' WITH (FORMAT csv, HEADER true)");
            String csv = Files.readString(csvOut, StandardCharsets.UTF_8).replace("\r", "");
            assertEquals("ID,NAME\n1,alice\n2,\n", csv);

            assertUpdateCount(1, "COPY (SELECT id, name FROM pgcopy_wave_to WHERE id = 1) TO '"
                    + jsonOut.toString() + "' WITH (FORMAT json)");
            assertEquals("{\"ID\":1,\"NAME\":\"alice\"}\n",
                    Files.readString(jsonOut, StandardCharsets.UTF_8).replace("\r", ""));

            assertUpdateCount(1, "COPY (SELECT id, name FROM pgcopy_wave_to WHERE id = 1) TO '"
                    + jsonArrayOut.toString() + "' WITH (FORMAT json, FORCE_ARRAY true)");
            assertEquals("[{\"ID\":1,\"NAME\":\"alice\"}]\n",
                    Files.readString(jsonArrayOut, StandardCharsets.UTF_8).replace("\r", ""));

            assertSqlFails("COPY pgcopy_wave_to FROM STDIN");
            assertSqlFails("COPY (SELECT 1) TO STDOUT");
            assertSqlFails("COPY pgcopy_wave_to FROM '" + textOut.toString()
                    + "' WITH (FORMAT binary)");
            assertSqlFails("COPY pgcopy_wave_to FROM '" + textOut.toString()
                    + "' WITH (ENCODING 'UTF8')");
            assertSqlFails("COPY pgcopy_wave_to FROM '" + textOut.toString()
                    + "' WITH (FORMAT json)");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS pgcopy_wave_to");
            Files.deleteIfExists(textOut);
            Files.deleteIfExists(csvOut);
            Files.deleteIfExists(jsonOut);
            Files.deleteIfExists(jsonArrayOut);
            Files.deleteIfExists(dir);
        }
    }

    @Test
    public void copyEnforcesRights() throws Exception {
        Path file = Files.createTempFile(Path.of("/tmp/opencode"), "pgcopy_rights_", ".txt");
        Files.writeString(file, "1\tx\n", StandardCharsets.UTF_8);
        executeUpdate("DROP TABLE IF EXISTS pgcopy_wave_r");
        executeUpdate("CREATE TABLE pgcopy_wave_r(id int primary key, name varchar(20))");
        executeUpdate("DROP USER IF EXISTS pgcopy_wave_u1");
        executeUpdate("DROP USER IF EXISTS pgcopy_wave_u2");
        executeUpdate("CREATE USER pgcopy_wave_u1 PASSWORD 'abc'");
        executeUpdate("CREATE USER pgcopy_wave_u2 PASSWORD 'abc'");
        executeUpdate("GRANT INSERT ON pgcopy_wave_r TO pgcopy_wave_u1");
        try {
            try (Connection c = getConnection("pgcopy_wave_u1", "abc");
                    Statement s = c.createStatement()) {
                try {
                    s.executeUpdate("COPY pgcopy_wave_r FROM '" + file.toString() + "'");
                    fail("expected ADMIN_RIGHTS_REQUIRED");
                } catch (SQLException e) {
                    assertEquals(ErrorCode.ADMIN_RIGHTS_REQUIRED, e.getErrorCode());
                }
            }
            try (Connection c = getConnection("pgcopy_wave_u2", "abc");
                    Statement s = c.createStatement()) {
                try {
                    s.executeUpdate("COPY pgcopy_wave_r FROM '" + file.toString() + "'");
                    fail("expected NOT_ENOUGH_RIGHTS_FOR_1");
                } catch (SQLException e) {
                    assertEquals(ErrorCode.NOT_ENOUGH_RIGHTS_FOR_1, e.getErrorCode());
                }
            }
        } finally {
            executeUpdate("DROP TABLE IF EXISTS pgcopy_wave_r");
            executeUpdate("DROP USER IF EXISTS pgcopy_wave_u1");
            executeUpdate("DROP USER IF EXISTS pgcopy_wave_u2");
            Files.deleteIfExists(file);
        }
    }
}
