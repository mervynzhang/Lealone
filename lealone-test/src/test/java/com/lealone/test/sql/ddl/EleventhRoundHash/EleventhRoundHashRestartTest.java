/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.EleventhRoundHash;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.db.Database;
import com.lealone.db.LealoneDatabase;
import com.lealone.storage.fs.FileUtils;
import com.lealone.test.TestBase;

/**
 * Round-11 Phase B2 restart regression: hash indexes and rekeyed keys must be
 * rebuilt correctly after reopening a database in a fresh process.
 */
public class EleventhRoundHashRestartTest extends TestBase {

    private static long queryLong(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getLong(1);
        }
    }

    @Test
    public void hashIndexChangeTypeSurvivesRestart() throws Exception {
        String dbName = "r11b2_hash_restart_" + System.nanoTime();
        String dir = TEST_DIR + File.separatorChar + dbName;
        FileUtils.deleteRecursive(dir, false);
        String url = "jdbc:lealone:embed:" + dir + ";user=root;password=";
        Class.forName("com.lealone.client.jdbc.JdbcDriver");
        try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE t(id int primary key, a int not null, s varchar(20) not null)");
            s.executeUpdate("CREATE UNIQUE HASH INDEX t_uniq ON t(s)");
            s.executeUpdate("CREATE HASH INDEX t_nonuniq ON t(a)");
            StringBuilder sb = new StringBuilder("INSERT INTO t VALUES");
            for (int i = 0; i < 200; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append('(').append(i).append(',').append(1000 + i).append(",'")
                        .append(2000 + i).append("')");
            }
            s.executeUpdate(sb.toString());
            s.executeUpdate("ALTER TABLE t ALTER COLUMN s INT");
            s.executeUpdate("INSERT INTO t VALUES(300,1300,5000)");
            s.executeUpdate("DELETE FROM t WHERE id=10");
            s.executeUpdate("UPDATE t SET a=9999 WHERE id=11");
            // Lazy materialize some rows only after the type change.
            assertEquals(1, queryLong(s, "SELECT COUNT(*) FROM t WHERE s=2050"));
        }
        Database database = LealoneDatabase.getInstance().findDatabase(dbName.toUpperCase());
        assertNotNull(database);
        File dbDir = new File(database.getStoragePath());
        File storageRoot = dbDir.getParentFile();
        File isoDir = new File(storageRoot, dbName + "_iso");
        FileUtils.deleteRecursive(isoDir.getAbsolutePath(), false);
        database.close(false);
        assertFalse("database must be closed before restart", database.isInitialized());
        Database metadata = LealoneDatabase.getInstance().findDatabase("LEALONE");
        if (metadata != null) {
            metadata.checkpoint(true);
        }
        copyDir(new File(storageRoot, "db_0"), new File(isoDir, "db_0"));
        copyDir(dbDir, new File(isoDir, dbDir.getName()));
        String output;
        try {
            String javaHome = System.getProperty("java.home");
            ProcessBuilder pb = new ProcessBuilder(
                    javaHome + File.separator + "bin" + File.separator + "java",
                    "-Dlealone.base.dir=" + isoDir.getAbsolutePath(), "-cp",
                    System.getProperty("java.class.path"),
                    EleventhRoundHashRestartProbe.class.getName(),
                    isoDir.getAbsolutePath() + File.separatorChar + dbName);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            output = new String(p.getInputStream().readAllBytes()).trim();
            p.waitFor();
        } finally {
            Database db = LealoneDatabase.getInstance().findDatabase(dbName.toUpperCase());
            if (db != null) {
                db.close(false);
            }
            FileUtils.deleteRecursive(isoDir.getAbsolutePath(), false);
            FileUtils.deleteRecursive(dbDir.getAbsolutePath(), false);
        }
        String result = null;
        for (String line : output.split("\n")) {
            if (line.startsWith("RESTART_RESULT ")) {
                result = line;
                break;
            }
        }
        assertNotNull("restart process failed: " + output, result);
        assertTrue(result, result.contains("total=200"));
        assertTrue(result, result.contains("s2050=1"));
        assertTrue(result, result.contains("s5000=1"));
        assertTrue(result, result.contains("s2010=0"));
        assertTrue(result, result.contains("a9999=1"));
        assertTrue(result, result.contains("a1000=1"));
        assertTrue(result, result.contains("duplicateRejected=true"));
        assertTrue(result, result.contains("s6000=1"));
        assertTrue(result, result.contains("afterInsert=201"));
    }

    private static void copyDir(File src, File dest) throws Exception {
        FileUtils.createDirectories(dest.getAbsolutePath());
        File[] files = src.listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            File to = new File(dest, f.getName());
            if (f.isDirectory()) {
                copyDir(f, to);
            } else {
                try (FileInputStream in = new FileInputStream(f);
                        FileOutputStream out = new FileOutputStream(to)) {
                    byte[] buff = new byte[8192];
                    int read;
                    while ((read = in.read(buff)) > 0) {
                        out.write(buff, 0, read);
                    }
                }
            }
        }
    }
}
