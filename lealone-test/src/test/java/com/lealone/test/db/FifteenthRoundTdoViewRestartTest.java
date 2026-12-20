/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.db.Database;
import com.lealone.db.LealoneDatabase;
import com.lealone.storage.fs.FileUtils;
import com.lealone.test.TestBase;

/**
 * Round-15 regression: after rolled back CREATE OR REPLACE VIEW the restored
 * view metadata/definition must stay consistent after a fresh-process restart.
 */
public class FifteenthRoundTdoViewRestartTest extends TestBase {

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

    @Test
    public void rolledBackCreateOrReplaceViewStaysConsistentAfterRestart() throws Exception {
        String dbName = "r15tdo_view_restart_" + System.nanoTime();
        String dir = TEST_DIR + File.separatorChar + dbName;
        FileUtils.deleteRecursive(dir, false);
        String url = "jdbc:lealone:embed:" + dir + ";user=root;password=";
        Class.forName("com.lealone.client.jdbc.JdbcDriver");
        try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE R15VR_T(x int)");
            s.executeUpdate("INSERT INTO R15VR_T VALUES(1)");
            s.executeUpdate("CREATE VIEW R15VR_V AS SELECT x FROM R15VR_T");
            s.executeUpdate("CREATE VIEW R15VR_DV AS SELECT x FROM R15VR_V");
            c.setAutoCommit(false);
            s.executeUpdate("CREATE OR REPLACE VIEW R15VR_V AS SELECT x+100 AS x FROM R15VR_T");
            c.rollback();
            c.setAutoCommit(true);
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
                    FifteenthRoundTdoViewRestartProbe.class.getName(),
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
            if (line.startsWith("VIEW_RESTART_RESULT ")) {
                result = line;
                break;
            }
        }
        assertNotNull("restart process failed: " + output, result);
        assertTrue(result, result.contains("viewOk=true"));
        assertTrue(result, result.contains("dependentOk=true"));
        assertTrue(result, result.contains("sqlOk=true"));
    }
}
