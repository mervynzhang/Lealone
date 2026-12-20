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
 * Round-14 Phase A regression: after rolled back in-place COMMENT/ALTER USER
 * updates the metadata row and the in-memory fields must also be consistent
 * after a fresh-process restart (metadata replay).
 */
public class FourteenthRoundTdoInPlaceRestartTest extends TestBase {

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
    public void rolledBackInPlaceFieldsStayConsistentAfterRestart() throws Exception {
        String dbName = "r14tdo_inplace_restart_" + System.nanoTime();
        String dir = TEST_DIR + File.separatorChar + dbName;
        FileUtils.deleteRecursive(dir, false);
        String url = "jdbc:lealone:embed:" + dir + ";user=root;password=";
        Class.forName("com.lealone.client.jdbc.JdbcDriver");
        try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE R14RESTART_T(id int, c int)");
            s.executeUpdate("CREATE USER R14RESTART_U PASSWORD 'p1'");
            s.executeUpdate("COMMENT ON TABLE R14RESTART_T IS 'old'");
            s.executeUpdate("COMMENT ON COLUMN PUBLIC.R14RESTART_T.C IS 'oldc'");
            c.setAutoCommit(false);
            s.executeUpdate("COMMENT ON TABLE R14RESTART_T IS 'new'");
            s.executeUpdate("COMMENT ON COLUMN PUBLIC.R14RESTART_T.C IS 'newc'");
            s.executeUpdate("ALTER USER R14RESTART_U ADMIN TRUE");
            s.executeUpdate("ALTER USER R14RESTART_U SET PASSWORD 'p2'");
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
                    FourteenthRoundTdoInPlaceRestartProbe.class.getName(),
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
        assertTrue(result, result.contains("tableSqlOk=true"));
        assertTrue(result, result.contains("columnSqlOk=true"));
        assertTrue(result, result.contains("tableRemark=old"));
        assertTrue(result, result.contains("columnRemark=oldc"));
        assertTrue(result, result.contains("adminOk=true"));
        assertTrue(result, result.contains("p1Ok=true"));
        assertTrue(result, result.contains("p2Rejected=true"));
    }
}
