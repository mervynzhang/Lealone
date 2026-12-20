package com.lealone.test.sql.dml;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.Test;

import com.lealone.test.sql.SqlAssertTestBase;

public class ThirdRoundCopyIdentityAuditTest extends SqlAssertTestBase {

    @Test
    public void copyToOverwritesAndCopyFromStillValidatesIdentity() throws Exception {
        Path dir = Files.createTempDirectory(Path.of("/tmp/opencode"), "tr_copy_" + System.nanoTime());
        Path out = dir.resolve("out.txt");
        Path in = dir.resolve("in.txt");
        try {
            executeUpdate("DROP TABLE IF EXISTS tr_copy_ci");
            executeUpdate("DROP TABLE IF EXISTS tr_copy_ci2");
            executeUpdate("CREATE TABLE tr_copy_ci(id int, v varchar(20))");
            executeUpdate("CREATE TABLE tr_copy_ci2(id int, v varchar(20))");
            executeUpdate("INSERT INTO tr_copy_ci VALUES(1, 'a'), (2, 'b')");
            Files.writeString(out, "KEEP", StandardCharsets.UTF_8);
            assertUpdateCount(2, "COPY (SELECT id, v FROM tr_copy_ci ORDER BY id) TO '" + out
                    + "' WITH (FORMAT text)");
            assertTrue(Files.readString(out, StandardCharsets.UTF_8).contains("2\tb"));
            Files.writeString(in, "3\tc\n", StandardCharsets.UTF_8);
            assertUpdateCount(1, "COPY tr_copy_ci2 FROM '" + in + "' WITH (FORMAT text)");
            assertQueryEquals("c", "SELECT v FROM tr_copy_ci2 WHERE id = 3");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS tr_copy_ci");
            executeUpdate("DROP TABLE IF EXISTS tr_copy_ci2");
            Files.deleteIfExists(out);
            Files.deleteIfExists(in);
            Files.deleteIfExists(dir);
        }
    }
}
