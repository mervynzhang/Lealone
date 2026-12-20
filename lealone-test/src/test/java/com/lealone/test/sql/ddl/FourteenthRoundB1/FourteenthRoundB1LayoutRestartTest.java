/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.FourteenthRoundB1;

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
 * Round-14 Phase B1 Critical/High cross-process restart regressions:
 * - A row skipped by lazy ADD COLUMN because another transaction held its lock
 *   must keep durable physical layout evidence across restart/LRU eviction, so
 *   a later equal-length DROP COLUMN does not silently mis-map the old values.
 * - A chained CHANGE TYPE that stays lazy through a normal restart must replay
 *   both conversions instead of failing with an ambiguity error.
 */
public class FourteenthRoundB1LayoutRestartTest extends TestBase {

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

    private String runProbe(String mode, String isoDir, String dbPath) throws Exception {
        String javaHome = System.getProperty("java.home");
        ProcessBuilder pb = new ProcessBuilder(javaHome + File.separator + "bin"
                + File.separator + "java", "-Dlealone.base.dir=" + isoDir, "-cp",
                System.getProperty("java.class.path"),
                FourteenthRoundB1LayoutRestartProbe.class.getName(), mode, dbPath);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String output = new String(p.getInputStream().readAllBytes()).trim();
        p.waitFor();
        return output;
    }

    @Test
    public void skippedAddAndChainedChangeTypeSurviveRestart() throws Exception {
        String dbName = "r14b1_layout_restart_" + System.nanoTime();
        String dir = TEST_DIR + File.separatorChar + dbName;
        FileUtils.deleteRecursive(dir, false);
        String url = "jdbc:lealone:embed:" + dir + ";user=root;password=";
        Class.forName("com.lealone.client.jdbc.JdbcDriver");
        try {
            try (Connection main = DriverManager.getConnection(url);
                    Connection c1 = DriverManager.getConnection(url);
                    Statement ms = main.createStatement();
                    Statement s1 = c1.createStatement()) {
                ms.executeUpdate("CREATE TABLE t_add(id int primary key, a int)");
                StringBuilder sb = new StringBuilder("INSERT INTO t_add VALUES");
                for (int i = 1; i <= 50; i++) {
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
                assertEquals(50, queryInt(ms, "SELECT COUNT(*) FROM t_add"));

                ms.executeUpdate("CREATE TABLE t_ct(id int primary key, v varchar(20))");
                ms.executeUpdate("INSERT INTO t_ct VALUES(1,'01')");
                ms.executeUpdate("ALTER TABLE t_ct ALTER COLUMN v INT");
                ms.executeUpdate("ALTER TABLE t_ct ALTER COLUMN v VARCHAR(20)");
                ms.executeUpdate("CREATE TABLE t_ct2(id int primary key, v varchar(20))");
                ms.executeUpdate("ALTER TABLE t_ct2 ALTER COLUMN v INT");
                ms.executeUpdate("ALTER TABLE t_ct2 ALTER COLUMN v VARCHAR(20)");
                ms.executeUpdate("INSERT INTO t_ct2 VALUES(1,'01')");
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
            String dbPath = isoDir.getAbsolutePath() + File.separatorChar + dbName;
            String output1;
            String output2;
            try {
                output1 = runProbe("phase1", isoDir.getAbsolutePath(), dbPath);
                output2 = runProbe("phase2", isoDir.getAbsolutePath(), dbPath);
            } finally {
                Database db = LealoneDatabase.getInstance().findDatabase(dbName.toUpperCase());
                if (db != null) {
                    db.close(false);
                }
                FileUtils.deleteRecursive(isoDir.getAbsolutePath(), false);
                FileUtils.deleteRecursive(dbDir.getAbsolutePath(), false);
            }
            String phase1 = null;
            for (String line : output1.split("\n")) {
                if (line.startsWith("PHASE1_RESULT ")) {
                    phase1 = line;
                    break;
                }
            }
            assertNotNull("phase1 process failed: " + output1, phase1);
            assertTrue(phase1, phase1.contains("before=50"));
            assertTrue(phase1, phase1.contains("after=50"));
            assertTrue(phase1, phase1.contains("ct=1:String"));
            assertTrue(phase1, phase1.contains("ct2=01:String"));
            String phase2 = null;
            for (String line : output2.split("\n")) {
                if (line.startsWith("PHASE2_RESULT ")) {
                    phase2 = line;
                    break;
                }
            }
            assertNotNull("phase2 process failed: " + output2, phase2);
            assertTrue(phase2, phase2.contains("total=50"));
            assertTrue(phase2, phase2.contains("x7=50"));
            assertTrue(phase2, phase2.contains("id2=2:7"));
            assertTrue(phase2, phase2.contains("ct=1:String"));
            assertTrue(phase2, phase2.contains("ct2=01:String"));
        } finally {
            Database db = LealoneDatabase.getInstance().findDatabase(dbName.toUpperCase());
            if (db != null) {
                db.close(false);
            }
            FileUtils.deleteRecursive(dir, false);
        }
    }
}
