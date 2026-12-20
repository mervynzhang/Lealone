/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.FifteenthRoundDdl;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

import org.junit.Test;

import com.lealone.db.Database;
import com.lealone.db.LealoneDatabase;
import com.lealone.storage.fs.FileUtils;
import com.lealone.test.TestBase;

/**
 * Round-15 DDL Critical cross-process restart regression for DROP SCHEMA +
 * table id reuse + ALTER history: the dropped schema's alter-history rows must
 * be gone before a new table can reuse the same id, otherwise the new table's
 * ALTER history insert fails and the reopened database reads wrong columns.
 */
public class FifteenthRoundDdlHistoryRestartTest extends TestBase {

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

    private String runProbe(String mode, String isoDir, String dbPath) throws Exception {
        String javaHome = System.getProperty("java.home");
        ProcessBuilder pb = new ProcessBuilder(javaHome + File.separator + "bin"
                + File.separator + "java", "-Dlealone.base.dir=" + isoDir, "-cp",
                System.getProperty("java.class.path"),
                FifteenthRoundDdlHistoryRestartProbe.class.getName(), mode, dbPath);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String output = new String(p.getInputStream().readAllBytes()).trim();
        p.waitFor();
        return output;
    }

    @Test
    public void dropSchemaIdReuseAlterHistorySurvivesRestart() throws Exception {
        String dbName = "r15_ddl_hist_restart_" + System.nanoTime();
        String dir = TEST_DIR + File.separatorChar + dbName;
        FileUtils.deleteRecursive(dir, false);
        String url = "jdbc:lealone:embed:" + dir + ";user=root;password=";
        Class.forName("com.lealone.client.jdbc.JdbcDriver");
        try {
            try (java.sql.Connection c = java.sql.DriverManager.getConnection(url)) {
                c.createStatement().close();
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
            assertTrue(phase1, phase1.contains("rowsAfterDrop=0"));
            if (phase1.contains("oldId=") && phase1.contains("newId=")) {
                String oldId = phase1.substring(phase1.indexOf("oldId=") + 6,
                        phase1.indexOf(" oldRows="));
                String newId = phase1.substring(phase1.indexOf("newId=") + 6,
                        phase1.indexOf(" newRows="));
                assertEquals("new table must reuse the dropped table id", oldId, newId);
            }
            String phase2 = null;
            for (String line : output2.split("\n")) {
                if (line.startsWith("PHASE2_RESULT ")) {
                    phase2 = line;
                    break;
                }
            }
            assertNotNull("phase2 process failed: " + output2, phase2);
            assertTrue("phase2 should read id=1,b=10 and two history rows: " + phase2,
                    phase2.contains("value=20"));
            assertTrue(phase2, phase2.contains("total=1"));
            assertTrue(phase2, phase2.contains("histRows=2"));
        } finally {
            Database db = LealoneDatabase.getInstance().findDatabase(dbName.toUpperCase());
            if (db != null) {
                db.close(false);
            }
            FileUtils.deleteRecursive(dir, false);
        }
    }
}
