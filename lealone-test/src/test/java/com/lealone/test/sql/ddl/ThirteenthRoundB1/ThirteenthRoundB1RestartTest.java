/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.ThirteenthRoundB1;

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
 * Round-13 Phase B1 Critical cross-process restart regressions: an ALTER TABLE
 * ADD COLUMN or equal-length CHANGE TYPE that skipped a row locked by another
 * transaction must not leave the persisted page metaVersion claiming the row
 * is already converted. After checkpoint/close and a fresh process, the
 * skipped old-layout row must recover its new-layout values instead of
 * silently returning NULL/0 or the old type.
 */
public class ThirteenthRoundB1RestartTest extends TestBase {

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

    private static int queryInt(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getInt(1);
        }
    }

    @Test
    public void skippedLockedRowsSurviveRestartForAddAndChangeType() throws Exception {
        String dbName = "r13b1_layout_restart_" + System.nanoTime();
        String dir = TEST_DIR + File.separatorChar + dbName;
        FileUtils.deleteRecursive(dir, false);
        String url = "jdbc:lealone:embed:" + dir + ";user=root;password=";
        Class.forName("com.lealone.client.jdbc.JdbcDriver");
        try {
            try (Connection main = DriverManager.getConnection(url);
                    Connection c1 = DriverManager.getConnection(url);
                    Statement ms = main.createStatement();
                    Statement s1 = c1.createStatement()) {
                ms.executeUpdate("CREATE TABLE t_add(id int primary key, a int) "
                        + "PARAMETERS(page_size='4k')");
                StringBuilder sb = new StringBuilder("INSERT INTO t_add VALUES");
                for (int i = 1; i <= 200; i++) {
                    if (i > 1) {
                        sb.append(',');
                    }
                    sb.append('(').append(i).append(',').append(i).append(')');
                }
                ms.executeUpdate(sb.toString());
                c1.setAutoCommit(false);
                s1.executeUpdate("UPDATE t_add SET a=2222 WHERE id=2");
                ms.executeUpdate("ALTER TABLE t_add ADD COLUMN x int DEFAULT 7");
                c1.commit();
                c1.setAutoCommit(true);
                // The locked row committed with its old 2-column layout; do not
                // read it before restart so the persisted state is tested.
                assertEquals(200, queryInt(ms, "SELECT COUNT(*) FROM t_add"));

                ms.executeUpdate("CREATE TABLE t_ct(id int primary key, v int)");
                ms.executeUpdate("INSERT INTO t_ct VALUES(1,100),(2,200)");
                c1.setAutoCommit(false);
                s1.executeUpdate("UPDATE t_ct SET v=999 WHERE id=2");
                // Equal-length CHANGE TYPE (still 2 columns per row).
                ms.executeUpdate("ALTER TABLE t_ct ALTER COLUMN v BIGINT");
                // Materialize row id=1 while row id=2 is still locked: this
                // must not advance the page metaVersion past the skipped row.
                assertEquals(100, queryInt(ms, "SELECT v FROM t_ct WHERE id=1"));
                c1.commit();
                c1.setAutoCommit(true);
                assertEquals(2, queryInt(ms, "SELECT COUNT(*) FROM t_ct"));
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
                        ThirteenthRoundB1RestartProbe.class.getName(),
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
            assertTrue(result, result.contains("addTotal=200"));
            assertTrue(result, result.contains("addX7=200"));
            assertTrue(result, result.contains("addId2=2222:7"));
            assertTrue(result, result.contains("ctId1=100:Long"));
            assertTrue(result, result.contains("ctId2=999:Long"));
            assertTrue(result, result.contains("ctV999=1"));
            assertTrue(result, result.contains("afterInsert=201"));
        } finally {
            Database db = LealoneDatabase.getInstance().findDatabase(dbName.toUpperCase());
            if (db != null) {
                db.close(false);
            }
            FileUtils.deleteRecursive(dir, false);
        }
    }
}
