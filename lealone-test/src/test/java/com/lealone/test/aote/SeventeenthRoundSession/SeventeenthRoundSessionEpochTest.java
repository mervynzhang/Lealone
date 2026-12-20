/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.aote.SeventeenthRoundSession;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.junit.Test;

import com.lealone.common.util.DataUtils;
import com.lealone.db.DataBuffer;
import com.lealone.storage.Storage;
import com.lealone.storage.StorageBuilder;
import com.lealone.storage.StorageEngine;
import com.lealone.storage.StorageMap;
import com.lealone.test.TestBase;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionMap;
import com.lealone.transaction.aote.AOTransactionEngine;
import com.lealone.transaction.aote.log.LogSyncService;

/**
 * Round-17 session/redo regressions:
 * (1) lastRedoEpoch is persisted atomically in the chunk header; legacy
 * type2/3 epoch=0 multi-map records trust the header; missing/stale meta or
 * a chunk/meta crash cannot drop a committed multi-map record;
 * (2) meta write failure fails the save instead of warning and continuing;
 * (3) direct map.save / backup do not downgrade meta to -1/0;
 * (4) BTreeStorage.clear removes meta/sidecar/all chunks and clears caches.
 */
public class SeventeenthRoundSessionEpochTest extends TestBase
        implements TestBase.EmbeddedTest {

    private static final int SCHEDULER_COUNT = 4;

    private static void deleteRec(Path p) throws Exception {
        if (!Files.exists(p))
            return;
        try (Stream<Path> walk = Files.walk(p)) {
            walk.sorted(Comparator.reverseOrder()).forEach(x -> {
                try {
                    Files.delete(x);
                } catch (Exception ignore) {
                }
            });
        }
    }

    private static void copyDir(Path src, Path dst) throws Exception {
        try (Stream<Path> walk = Files.walk(src)) {
            walk.forEach(p -> {
                Path target = dst.resolve(src.relativize(p));
                try {
                    if (Files.isDirectory(p))
                        Files.createDirectories(target);
                    else
                        Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
        }
    }

    private static AOTransactionEngine newEngine(String baseDir, String plugin) {
        com.lealone.db.scheduler.SchedulerFactory existing = com.lealone.db.scheduler.SchedulerFactory
                .getDefaultSchedulerFactory();
        int effectiveSchedulerCount = existing != null
                ? Math.max(4, existing.getSchedulerCount())
                : SCHEDULER_COUNT;
        Map<String, String> config = new HashMap<>();
        config.put("base_dir", baseDir);
        config.put("redo_log_dir", "redo_log");
        config.put("log_sync_type", LogSyncService.LOG_SYNC_TYPE_INSTANT);
        config.put("log_sync_service_loop_interval", "10");
        config.put("checkpoint_period", "31536000000");
        config.put("checkpoint_service_loop_interval", "31536000000");
        config.put("embedded", "true");
        config.put("scheduler_count", String.valueOf(effectiveSchedulerCount));
        config.put("plugin_name", plugin);
        AOTransactionEngine engine = new AOTransactionEngine();
        engine.init(config);
        return engine;
    }

    private static Storage openStorage(String path) {
        StorageEngine se = StorageEngine.getDefaultStorageEngine();
        StorageBuilder sb = se.getStorageBuilder();
        sb.storagePath(path);
        return sb.openStorage();
    }

    private static void closeQuietly(Storage storage, AOTransactionEngine engine) {
        try {
            if (storage != null)
                storage.close();
        } catch (Throwable ignore) {
        }
        try {
            if (engine != null)
                engine.close(false);
        } catch (Throwable ignore) {
        }
    }

    private static boolean waitUntil(long timeoutMillis,
            java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean())
                return true;
            Thread.sleep(10);
        }
        return condition.getAsBoolean();
    }

    private static boolean allCountsZero(AOTransactionEngine engine) {
        LogSyncService[] services = engine.getLogSyncServices();
        if (services == null)
            return true;
        for (LogSyncService service : services) {
            if (service != null && service.getRedoLogRecordCount().get() != 0)
                return false;
        }
        return true;
    }

    private static Object btreeStorage(StorageMap<?, ?> raw) throws Exception {
        Method get = raw.getClass().getMethod("getBTreeStorage");
        return get.invoke(raw);
    }

    private static boolean validateEpoch(StorageMap<?, ?> raw, long epoch, long txid)
            throws Exception {
        Object storage = btreeStorage(raw);
        Method validate = storage.getClass().getMethod("validateRedoLog", long.class, long.class);
        return ((Boolean) validate.invoke(storage, epoch, txid)).booleanValue();
    }

    private static String readMeta(Path mapDir) throws Exception {
        Path meta = mapDir.resolve("redo_epoch.meta");
        if (!Files.isRegularFile(meta))
            return null;
        return new String(Files.readAllBytes(meta), StandardCharsets.US_ASCII);
    }

    private static long metaLong(String content, String key, long def) {
        if (content == null)
            return def;
        for (String line : content.split("\\n")) {
            int eq = line.indexOf('=');
            if (eq > 0 && key.equals(line.substring(0, eq).trim())) {
                try {
                    return Long.parseLong(line.substring(eq + 1).trim());
                } catch (NumberFormatException ignore) {
                }
            }
        }
        return def;
    }

    private static void unzip(Path zip, Path dst) throws Exception {
        dst = dst.toAbsolutePath().normalize();
        Files.createDirectories(dst);
        try (ZipInputStream in = new ZipInputStream(Files.newInputStream(zip))) {
            ZipEntry e;
            while ((e = in.getNextEntry()) != null) {
                Path target = dst.resolve(e.getName()).normalize();
                if (!target.startsWith(dst))
                    throw new IllegalStateException("bad zip entry: " + e.getName());
                if (e.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    try (FileOutputStream out = new FileOutputStream(target.toFile())) {
                        byte[] buff = new byte[8192];
                        int n;
                        while ((n = in.read(buff)) > 0)
                            out.write(buff, 0, n);
                    }
                }
                in.closeEntry();
            }
        }
    }

    private static ByteBuffer findRedoRecord(ByteBuffer tail, byte wantedType, long wantedTxId) {
        if (tail == null)
            return null;
        ByteBuffer scan = tail.duplicate();
        while (scan.remaining() >= 4) {
            int len = scan.getInt();
            if (len <= 0 || len > scan.remaining())
                break;
            int start = scan.position();
            int end = start + len;
            byte type = scan.get();
            try {
                long txId;
                if (type == 2 || type == 3 || type == 5 || type == 6) {
                    txId = DataUtils.readVarLong(scan);
                } else if (type == 7 || type == 8 || type == 9 || type == 10 || type == 11) {
                    DataUtils.readVarLong(scan); // epoch
                    txId = DataUtils.readVarLong(scan);
                } else {
                    scan.position(end);
                    continue;
                }
                if (type == wantedType && txId == wantedTxId) {
                    ByteBuffer copy = tail.duplicate();
                    copy.position(start - 4);
                    copy.limit(end);
                    ByteBuffer result = ByteBuffer.allocate(4 + len);
                    result.put(copy);
                    result.flip();
                    return result;
                }
            } catch (Throwable ignore) {
            }
            scan.position(end);
        }
        return null;
    }

    private static void replaceAscii(byte[] data, String oldStr, String newStr) {
        byte[] oldB = oldStr.getBytes(StandardCharsets.US_ASCII);
        byte[] newB = newStr.getBytes(StandardCharsets.US_ASCII);
        if (oldB.length != newB.length)
            throw new IllegalArgumentException("same length required");
        outer: for (int i = 0; i <= data.length - oldB.length; i++) {
            for (int j = 0; j < oldB.length; j++) {
                if (data[i + j] != oldB[j])
                    continue outer;
            }
            System.arraycopy(newB, 0, data, i, newB.length);
            return;
        }
        throw new IllegalStateException("pattern not found: " + oldStr);
    }

    private static ByteBuffer toLegacyMultiRecord(ByteBuffer modernRecord, byte legacyType,
            long txId, String oldKey, String newKey) {
        ByteBuffer rec = modernRecord.duplicate();
        int len = rec.getInt();
        int end = rec.position() + len;
        byte type = rec.get();
        DataUtils.readVarLong(rec); // epoch
        DataUtils.readVarLong(rec); // txid
        int restStart = rec.position();
        // For type 10: after epoch+txid comes mapCount/mapNames/metaVersion/key/value.
        // Legacy type 3 has exactly the same tail, only without the epoch field.
        int restLen = end - restStart;
        byte[] rest = new byte[restLen];
        rec.get(rest);
        replaceAscii(rest, oldKey, newKey);
        DataBuffer log = DataBuffer.create();
        log.putInt(0);
        log.put(legacyType);
        log.putVarLong(txId);
        log.put(rest);
        int recordLen = log.position() - 4;
        log.putInt(0, recordLen);
        return log.getAndFlipBuffer();
    }

    @Test(timeout = 120000)
    public void legacyType3MultiMapRecoveryTrustsHeaderForEpochZero() throws Exception {
        String root = joinDirs("aote", "r17_legacy_multimap");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String mapA = "R17_LEGACY_A";
        String mapB = "R17_LEGACY_B";
        long txId;
        long epoch;
        AOTransactionEngine e1 = null;
        Storage s1 = null;
        try {
            final AOTransactionEngine ee1 = newEngine(root + "/e1", "R17LegacyE1");
            e1 = ee1;
            s1 = openStorage(root + "/data1");
            Transaction t1 = e1.beginTransaction();
            TransactionMap<String, String> a1 = t1.openMap(mapA, s1);
            TransactionMap<String, String> b1 = t1.openMap(mapB, s1);
            a1.put("baseA", "va");
            a1.put("tempdel", "td");
            b1.put("baseB", "vb");
            b1.put("tempdelB", "tdb");
            t1.commit();
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));

            Transaction t2 = e1.beginTransaction();
            txId = t2.getTransactionId();
            epoch = e1.getRedoEpoch();
            TransactionMap<String, String> a2 = t2.openMap(mapA, s1);
            TransactionMap<String, String> b2 = t2.openMap(mapB, s1);
            a2.put("legacy1", "val1");
            b2.put("legacy1b", "val1b");
            t2.commit();
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));

            StorageMap<?, ?> rawA = a2.getRawMap();
            ByteBuffer modern = findRedoRecord(rawA.readRedoLog(),
                    (byte) 10 /* MULTI_INSERT_WITH_EPOCH */, txId);
            assertTrue("modern multi-map redo record must exist on map A", modern != null);
            ByteBuffer legacy = toLegacyMultiRecord(modern, (byte) 3, txId, "legacy1",
                    "legacy2");

            // checkpoint写入chunk header(lastTx/epoch)和同epoch的meta
            e1.checkpoint(true);
            assertEquals("val1", a2.get("legacy1"));
            assertTrue("checkpoint chunk header must cover txid",
                    validateEpoch(a2.getRawMap(), epoch, txId));

            // 再提交一个多表删除事务，用来构造legacy type2 (multi delete)
            long txId3;
            ByteBuffer modernDelete;
            Transaction t3 = e1.beginTransaction();
            txId3 = t3.getTransactionId();
            TransactionMap<String, String> a3 = t3.openMap(mapA, s1);
            TransactionMap<String, String> b3 = t3.openMap(mapB, s1);
            a3.remove("tempdel");
            b3.remove("tempdelB");
            t3.commit();
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));
            modernDelete = findRedoRecord(a3.getRawMap().readRedoLog(),
                    (byte) 9 /* MULTI_DELETE_WITH_EPOCH */, txId3);
            assertTrue("modern multi-map delete redo record must exist on map A",
                    modernDelete != null);
            ByteBuffer legacyDelete = toLegacyMultiRecord(modernDelete, (byte) 2, txId3,
                    "tempdel", "legacy1");
            e1.checkpoint(true);
            assertTrue("second checkpoint must cover txId3",
                    validateEpoch(a3.getRawMap(), epoch, txId3));

            // 追加legacy type3多表插入记录(epoch=0)，当前map header/meta epoch=E
            assertTrue(a2.getRawMap().writeRedoLog(legacy));
            assertTrue(a2.getRawMap().writeRedoLog(legacyDelete));
            assertTrue(a2.getRawMap().sync());
            // 复制一份崩溃现场；关闭原storage会保存新chunk并截断tail
            copyDir(Paths.get(root, "data1"), Paths.get(root, "data2"));
        } finally {
            closeQuietly(s1, e1);
        }

        AOTransactionEngine e2 = null;
        Storage s2 = null;
        try {
            e2 = newEngine(root + "/e2", "R17LegacyE2");
            s2 = openStorage(root + "/data2");
            Transaction t = e2.beginTransaction();
            try {
                TransactionMap<String, String> a = t.openMap(mapA, s2);
                TransactionMap<String, String> b = t.openMap(mapB, s2);
                assertEquals("va", a.get("baseA"));
                assertEquals("val1", a.get("legacy1"));
                assertEquals("vb", b.get("baseB"));
                assertTrue("legacy epoch=0 validation must trust the chunk header",
                        validateEpoch(b.getRawMap(), 0L, txId));
                assertFalse("epoch-aware validation of a different epoch must still fail",
                        validateEpoch(b.getRawMap(), epoch + 77L, txId));
                assertNull("legacy2 must not exist before redo", a.get("legacy2"));
                e2.recover(a.getRawMap(), null);
                assertEquals("legacy type3 multi-map record must not be skipped on map A",
                        "val1", a.get("legacy2"));
                assertNull("legacy type2 multi-map delete must not be skipped on map A",
                        a.get("legacy1"));
            } finally {
                t.rollback();
            }
        } finally {
            closeQuietly(s2, e2);
        }
    }

    @Test(timeout = 120000)
    public void metaWriteFailureFailsSaveAndHeaderStillRecovers() throws Exception {
        String root = joinDirs("aote", "r17_meta_fail");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String mapName = "R17_META_FAIL";
        long txId;
        long epoch;
        Path mapDir = Paths.get(root, "data1", mapName);
        Path metaPath = mapDir.resolve("redo_epoch.meta");
        AOTransactionEngine e1 = null;
        Storage s1 = null;
        try {
            final AOTransactionEngine ee1 = newEngine(root + "/e1", "R17MetaFailE1");
            e1 = ee1;
            s1 = openStorage(root + "/data1");
            Transaction t = e1.beginTransaction();
            epoch = e1.getRedoEpoch();
            TransactionMap<String, String> map = t.openMap(mapName, s1);
            map.put("k", "v");
            t.commit();
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));
            e1.checkpoint(true);
            assertTrue(Files.isRegularFile(metaPath));

            Transaction t2 = e1.beginTransaction();
            txId = t2.getTransactionId();
            TransactionMap<String, String> map2 = t2.openMap(mapName, s1);
            map2.put("k2", "v2");
            t2.commit();
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));
            // 用目录阻塞meta临时文件rename，让writeRedoEpochMeta抛出IOException
            Files.delete(metaPath);
            Files.createDirectories(metaPath.resolve("blocker"));
            StorageMap<?, ?> raw = map2.getRawMap();
            raw.setLastTransactionId(txId);
            raw.setLastRedoEpoch(epoch);
            Throwable failure = null;
            try {
                raw.save();
            } catch (Throwable x) {
                failure = x;
            }
            assertTrue("meta write failure must fail save instead of warn+continue",
                    failure != null);
            assertTrue("unexpected failure: " + failure,
                    String.valueOf(failure.getMessage()).contains("redo epoch metadata"));
            // chunk header已经原子写入了epoch/tx；去掉阻塞目录模拟meta缺失
            deleteRec(metaPath);
        } finally {
            closeQuietly(s1, e1);
        }

        AOTransactionEngine e2 = null;
        Storage s2 = null;
        try {
            e2 = newEngine(root + "/e2", "R17MetaFailE2");
            s2 = openStorage(root + "/data1");
            Transaction t2 = e2.beginTransaction();
            try {
                TransactionMap<String, String> m2 = t2.openMap(mapName, s2);
                assertTrue("chunk header epoch must validate without meta",
                        validateEpoch(m2.getRawMap(), epoch, txId));
                assertEquals("v", m2.get("k"));
                assertEquals("v2", m2.get("k2"));
            } finally {
                t2.rollback();
            }
        } finally {
            closeQuietly(s2, e2);
        }
    }

    @Test(timeout = 120000)
    public void directSaveAndBackupDoNotDowngradeEpochMeta() throws Exception {
        String root = joinDirs("aote", "r17_backup_meta");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String mapName = "R17_BACKUP_META";
        Path mapDir = Paths.get(root, "data1", mapName);
        long checkpointTxId;
        long epoch;
        AOTransactionEngine e1 = null;
        Storage s1 = null;
        try {
            final AOTransactionEngine ee1 = newEngine(root + "/e1", "R17BackupE1");
            e1 = ee1;
            s1 = openStorage(root + "/data1");
            Transaction t = e1.beginTransaction();
            TransactionMap<String, String> map = t.openMap(mapName, s1);
            map.put("k1", "v1");
            t.commit();
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));
            epoch = e1.getRedoEpoch();
            e1.checkpoint(true);
            String metaAfterCheckpoint = readMeta(mapDir);
            assertNotNull(metaAfterCheckpoint);
            checkpointTxId = metaLong(metaAfterCheckpoint, "transactionId", -1);
            assertTrue("checkpoint meta epoch mismatch: " + metaAfterCheckpoint,
                    metaLong(metaAfterCheckpoint, "lastRedoEpoch", -1) == epoch);
            assertTrue(checkpointTxId >= 1);

            Transaction t2 = e1.beginTransaction();
            TransactionMap<String, String> map2 = t2.openMap(mapName, s1);
            map2.put("k2", "v2");
            t2.commit();
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));
            // 直接save绕过CheckpointService：map上的tx/epoch保持默认-1/0
            StorageMap<?, ?> raw = map2.getRawMap();
            assertEquals(-1L, raw.getLastTransactionId());
            assertEquals(0L, raw.getLastRedoEpoch());
            map2.save(); // AOTransactionMap.save()->BTreeMap.save()，绕过CheckpointService
            String metaAfterDirect = readMeta(mapDir);
            assertNotNull(metaAfterDirect);
            assertTrue("direct save downgraded epoch meta to -1/0: " + metaAfterDirect,
                    metaLong(metaAfterDirect, "lastRedoEpoch", -1) == epoch
                            && metaLong(metaAfterDirect, "transactionId", -1) >= checkpointTxId);
            assertTrue("new chunk header must preserve persisted epoch/tx",
                    validateEpoch(raw, epoch, checkpointTxId));
            assertEquals("v2", map2.get("k2"));

            // StorageBase.backupTo->save()同样不得把meta降级
            Path zip = Paths.get(root, "backup.zip");
            s1.backupTo(zip.toString(), (Long) null);
            String metaAfterBackup = readMeta(mapDir);
            assertTrue("backup downgraded epoch meta to -1/0: " + metaAfterBackup,
                    metaLong(metaAfterBackup, "lastRedoEpoch", -1) == epoch
                            && metaLong(metaAfterBackup, "transactionId", -1) >= checkpointTxId);
        } finally {
            closeQuietly(s1, e1);
        }

        Path restoreRoot = Paths.get(root, "restore");
        unzip(Paths.get(root, "backup.zip"), restoreRoot);
        Path restoredData = restoreRoot.resolve("data1");
        if (!Files.isDirectory(restoredData))
            restoredData = restoreRoot;
        AOTransactionEngine e2 = null;
        Storage s2 = null;
        try {
            e2 = newEngine(root + "/e2", "R17BackupE2");
            s2 = openStorage(restoredData.toString());
            Transaction t = e2.beginTransaction();
            try {
                TransactionMap<String, String> m = t.openMap(mapName, s2);
                assertEquals("v1", m.get("k1"));
                assertEquals("v2", m.get("k2"));
                assertTrue("restored backup must validate checkpoint epoch from header/meta",
                        validateEpoch(m.getRawMap(), epoch, checkpointTxId));
            } finally {
                t.rollback();
            }
        } finally {
            closeQuietly(s2, e2);
        }
    }

    @Test(timeout = 120000)
    public void multiEpochMetaHistorySurvivesOldChunkRemoval() throws Exception {
        String root = joinDirs("aote", "r17_multi_epoch");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String mapName = "R17_MULTI_EPOCH";
        Path mapDir = Paths.get(root, "data1", mapName);
        long epoch1;
        long oldTxId;
        AOTransactionEngine e1 = null;
        Storage s1 = null;
        try {
            final AOTransactionEngine ee1 = newEngine(root + "/e1", "R17MultiEpochE1");
            e1 = ee1;
            s1 = openStorage(root + "/data1");
            Transaction t = e1.beginTransaction();
            TransactionMap<String, String> map = t.openMap(mapName, s1);
            map.put("k1", "v1");
            t.commit();
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));
            epoch1 = e1.getRedoEpoch();
            e1.checkpoint(true);
            oldTxId = metaLong(readMeta(mapDir), "transactionId", -1);
            assertTrue(oldTxId > 0);
        } finally {
            closeQuietly(s1, e1);
        }

        long epoch2;
        long txId2;
        AOTransactionEngine e2 = null;
        Storage s2 = null;
        try {
            final AOTransactionEngine ee2 = newEngine(root + "/e2", "R17MultiEpochE2");
            e2 = ee2;
            s2 = openStorage(root + "/data1");
            Transaction t = e2.beginTransaction();
            txId2 = t.getTransactionId();
            epoch2 = e2.getRedoEpoch();
            TransactionMap<String, String> map = t.openMap(mapName, s2);
            map.put("k2", "v2");
            t.commit();
            assertTrue(waitUntil(5000, () -> allCountsZero(ee2)));
            e2.checkpoint(true);
            String meta = readMeta(mapDir);
            assertNotNull(meta);
            assertTrue("meta must keep multi-epoch coverage: " + meta,
                    meta.contains("epochs=") && meta.contains(epoch1 + ":"));
            assertTrue("old epoch must validate before old chunk removal",
                    validateEpoch(map.getRawMap(), epoch1, oldTxId));
        } finally {
            closeQuietly(s2, e2);
        }

        // 删除/重命名非最新的chunk文件，只保留最新chunk header(epoch2)，
        // 旧epoch校验只能依靠meta里的多epoch覆盖区间
        File[] chunks = mapDir.toFile().listFiles((d, n) -> n.startsWith("c_") && n.endsWith(".db"));
        assertTrue(chunks != null && chunks.length > 0);
        File latest = null;
        long latestSeq = Long.MIN_VALUE;
        for (File f : chunks) {
            String n = f.getName();
            int us = n.lastIndexOf('_');
            int dot = n.lastIndexOf('.');
            long seq = Long.parseLong(n.substring(us + 1, dot));
            if (seq > latestSeq) {
                latestSeq = seq;
                latest = f;
            }
        }
        for (File f : chunks) {
            if (f != latest) {
                Files.move(f.toPath(), f.toPath().resolveSibling(f.getName() + ".bak"),
                        StandardCopyOption.REPLACE_EXISTING);
            }
        }

        AOTransactionEngine e3 = null;
        Storage s3 = null;
        try {
            e3 = newEngine(root + "/e3", "R17MultiEpochE3");
            s3 = openStorage(root + "/data1");
            Transaction t = e3.beginTransaction();
            try {
                TransactionMap<String, String> m = t.openMap(mapName, s3);
                StorageMap<?, ?> raw = m.getRawMap();
                assertTrue("old epoch coverage must survive old chunk removal via meta",
                        validateEpoch(raw, epoch1, oldTxId));
                assertTrue("current epoch/tx must validate",
                        validateEpoch(raw, epoch2, txId2));
                assertFalse("unknown epoch must still fail closed",
                        validateEpoch(raw, epoch1 + 12345L, oldTxId));
            } finally {
                t.rollback();
            }
        } finally {
            closeQuietly(s3, e3);
        }
    }

    @Test(timeout = 120000)
    public void clearDeletesMetaSidecarChunksAndCaches() throws Exception {
        String root = joinDirs("aote", "r17_clear");
        deleteRec(Paths.get(root));
        Files.createDirectories(Paths.get(root));
        String mapName = "R17_CLEAR";
        AOTransactionEngine e1 = null;
        Storage s1 = null;
        try {
            final AOTransactionEngine ee1 = newEngine(root + "/e1", "R17ClearE1");
            e1 = ee1;
            s1 = openStorage(root + "/data1");
            Transaction t = e1.beginTransaction();
            TransactionMap<String, String> map = t.openMap(mapName, s1);
            map.put("k", "v");
            t.commit();
            assertTrue(waitUntil(5000, () -> allCountsZero(ee1)));
            e1.checkpoint(true);
            Path mapDir = Paths.get(root, "data1", mapName);
            File sidecar = mapDir.resolve("redo_abort.markers").toFile();
            Files.write(sidecar.toPath(), "9:999\n".getBytes(StandardCharsets.US_ASCII));
            assertTrue(Files.isRegularFile(mapDir.resolve("redo_epoch.meta")));
            assertTrue(Files.isRegularFile(sidecar.toPath()));
            map.clear();
            assertFalse("meta must be deleted by clear", Files.exists(mapDir.resolve("redo_epoch.meta")));
            assertFalse("sidecar must be deleted by clear", Files.exists(sidecar.toPath()));
            File[] left = mapDir.toFile().listFiles((d, n) -> n.endsWith(".db"));
            assertTrue("all chunk files must be deleted by clear",
                    left == null || left.length == 0);
            Object storage = btreeStorage(map.getRawMap());
            Field metaField = storage.getClass().getDeclaredField("persistedRedoEpochMeta");
            metaField.setAccessible(true);
            assertNull("cached meta must be cleared", metaField.get(storage));
            Field validField = storage.getClass().getDeclaredField("redoLogTransactionIdsValid");
            validField.setAccessible(true);
            assertFalse("redo log validation cache must be invalidated",
                    validField.getBoolean(storage));
            Field chunkField = storage.getClass().getDeclaredField("persistedChunkEpochWatermarks");
            chunkField.setAccessible(true);
            assertNull("chunk epoch cache must be cleared", chunkField.get(storage));
        } finally {
            closeQuietly(s1, e1);
        }

        AOTransactionEngine e2 = null;
        Storage s2 = null;
        try {
            e2 = newEngine(root + "/e2", "R17ClearE2");
            s2 = openStorage(root + "/data1");
            Transaction t = e2.beginTransaction();
            try {
                TransactionMap<String, String> m = t.openMap(mapName, s2);
                assertNull("clear must not resurrect old data", m.get("k"));
            } finally {
                t.rollback();
            }
        } finally {
            closeQuietly(s2, e2);
        }
    }
}
