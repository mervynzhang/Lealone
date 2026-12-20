/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.transaction.aote.log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import com.lealone.agent.SystemOutline;
import com.lealone.agent.SystemOutlineNode;
import com.lealone.common.exceptions.DbException;
import com.lealone.common.logging.Logger;
import com.lealone.common.logging.LoggerFactory;
import com.lealone.common.util.DataUtils;
import com.lealone.common.util.MapUtils;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.DataBuffer;
import com.lealone.db.Constants;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.lock.Lockable;
import com.lealone.db.scheduler.InternalScheduler;
import com.lealone.db.value.ValueString;
import com.lealone.storage.FormatVersion;
import com.lealone.storage.StorageMap;
import com.lealone.storage.StorageMap.RedoLogBuffer;
import com.lealone.storage.fs.FilePath;
import com.lealone.storage.fs.FileStorage;
import com.lealone.storage.fs.FileUtils;
import com.lealone.storage.type.StorageDataType;
import com.lealone.transaction.PendingTransaction;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.aote.AOTransaction;
import com.lealone.transaction.aote.AOTransactionEngine;
import com.lealone.transaction.aote.TransactionalValue;

public class RedoLog {

    private static final int BUFF_SIZE = 2 * 1024 * 1024;
    private static final Logger logger = LoggerFactory.getLogger(RedoLog.class);
    // redo记录类型：0/1/2/3是旧格式的单表/多表删除与增加记录，
    // 4=abort marker，5/6=带transactionId的新单表删除/增加记录。
    // 7/8/9/10/11是带(epoch, transactionId)的记录，避免重启后txId复用
    // 让旧abort marker命中新run的事务记录。
    private static final byte ABORT_RECORD_TYPE = 4;
    private static final byte SINGLE_DELETE_WITH_TX = 5;
    private static final byte SINGLE_INSERT_WITH_TX = 6;
    static final byte SINGLE_DELETE_WITH_EPOCH = 7;
    static final byte SINGLE_INSERT_WITH_EPOCH = 8;
    static final byte MULTI_DELETE_WITH_EPOCH = 9;
    static final byte MULTI_INSERT_WITH_EPOCH = 10;
    static final byte ABORT_WITH_EPOCH = 11;
    private static final String ABORT_SIDECAR_FILE = StorageMap.REDO_ABORT_SIDECAR_FILE;

    private final Map<String, String> config;
    private final LogSyncService logSyncService;
    private final long maxIdleTime;
    private volatile AOTransactionEngine transactionEngine;
    private volatile boolean baseDirWatermarkScanned;

    // key: mapName, value: map key/value ByteBuffer list
    private HashMap<String, List<ByteBuffer>> pendingRedoLog;

    // 保存需要写redo log的StorageMap，索引或内存表对应的StorageMap不需要写redo log
    private final ConcurrentHashMap<String, RedoLogBuffer> logBuffers = new ConcurrentHashMap<>();

    // 如果事务涉及多个表，要等所有事务的redo log都fsync后才能执行检查点刷脏页
    private final LinkedHashMap<PendingTransaction, PendingTransaction> pendingTransactions //
            = new LinkedHashMap<>();
    private volatile long lastTransactionId;
    private int syncServiceIndex;
    // 保护map的RedoLogBuffer；追加abort marker的提交/回滚线程与LogSyncService线程
    // 通过它串行访问buffer，但绝不能在持有该锁时调用onSynced/commitListeners。
    private final Object redoBufferLock = new Object();

    public RedoLog(Map<String, String> config, LogSyncService logSyncService) {
        this.config = config;
        this.logSyncService = logSyncService;
        maxIdleTime = MapUtils.getLong(config, "redo_log_buffer_max_idle_time", 60 * 1000);
    }

    public void setTransactionEngine(AOTransactionEngine transactionEngine) {
        this.transactionEngine = transactionEngine;
    }

    // 多个AOTE引擎可能共享进程级默认SchedulerFactory，从而共享同一个
    // scheduler.pendingTransactions链表；每个LogSyncService只能处理属于
    // 自己引擎的PendingTransaction，否则会错误地写/同步/扣减其他引擎的事务。
    private boolean belongsToThisEngine(PendingTransaction pt) {
        if (transactionEngine == null)
            return true;
        Transaction tx = pt.getTransaction();
        if (!(tx instanceof AOTransaction))
            return true;
        return ((AOTransaction) tx).transactionEngine == transactionEngine;
    }

    public void addMap(StorageMap<?, ?> map) {
        RedoLogBuffer logBuffer = new RedoLogBuffer(map);
        logBuffers.put(map.getName(), logBuffer);
        map.setRedoLogServiceIndex(syncServiceIndex);
        map.setRedoLogBuffer(logBuffer);
        // map打开/恢复前先恢复水位和epoch，保证本run后续事务不会复用旧txId，
        // 也保证abort marker与redo记录使用新的epoch（即使调用方没有显式recover）。
        restoreWatermark(map);
    }

    public void removeMap(String mapName) {
        RedoLogBuffer logBuffer = logBuffers.remove(mapName);
        if (logBuffer != null) {
            StorageMap<?, ?> map = logBuffer.getMap();
            // map.setRedoLogServiceIndex(-1); // 保留，就算map关闭了也能正常使用
            map.setRedoLogBuffer(null);
            removeSidecarCompactState(map);
        }
    }

    public long getLastTransactionId() {
        return lastTransactionId;
    }

    public void setSyncServiceIndex(int syncServiceIndex) {
        this.syncServiceIndex = syncServiceIndex;
    }

    public int getSyncServiceIndex() {
        return syncServiceIndex;
    }

    // 兼容老版本的redo log
    public void init() {
        // 启动/首次分配前先扫描base_dir下所有map的chunk/redo tail/sidecar，
        // 把上一轮run的水位恢复到引擎，避免独立AOTE在openMap之前
        // beginTransaction时复用旧txId。
        baseDirWatermarkScanned = scanBaseDirWatermark();
        String logDir = getLogDir();
        if (!FileUtils.exists(logDir))
            return;
        List<Integer> ids = getAllChunkIds(logDir);
        if (!ids.isEmpty()) {
            pendingRedoLog = new HashMap<>();
            String namePrefix = logDir + File.separator + "redoLog" + Constants.NAME_SEPARATOR;
            // 第一次打开时只有一个线程读，所以用LinkedList即可
            LinkedList<RedoLogRecord> redoLogRecords = new LinkedList<>();
            for (int id : ids) {
                FileStorage fileStorage = FileStorage.open(namePrefix + id, config);
                try {
                    int pos = (int) fileStorage.size();
                    if (pos > 0) {
                        ByteBuffer buffer = fileStorage.readFully(0, pos);
                        while (buffer.remaining() > 0) {
                            RedoLogRecord r = RedoLogRecord.read(buffer);
                            // 遇到检查点可以丢弃前面的redo log
                            if (r.isCheckpoint())
                                redoLogRecords = new LinkedList<>();
                            else
                                redoLogRecords.add(r);
                        }
                    }
                } finally {
                    fileStorage.close();
                }
            }
            for (RedoLogRecord r : redoLogRecords) {
                r.initPendingRedoLog(pendingRedoLog);
            }
        }
    }

    public boolean isBaseDirWatermarkScanned() {
        return baseDirWatermarkScanned;
    }

    private String getLogDir() {
        return config.get("base_dir") + File.separator
                + MapUtils.getString(config, "redo_log_dir", "redo_log");
    }

    private List<Integer> getAllChunkIds(String logDir) {
        ArrayList<Integer> ids = new ArrayList<>();
        String namePrefix = "redoLog" + Constants.NAME_SEPARATOR;
        int prefixLength = namePrefix.length();
        FilePath dir = FilePath.get(logDir);
        for (FilePath fp : dir.newDirectoryStream()) {
            String fullName = fp.getName();
            if (fullName.startsWith(namePrefix)) {
                int id = Integer.parseInt(fullName.substring(prefixLength));
                ids.add(id);
            }
        }
        Collections.sort(ids); // 必须排序，按id从小到大的顺序读取文件，才能正确的redo
        return ids;
    }

    // 重新执行一次上次已经成功并且在检查点之后的事务操作
    @SuppressWarnings("unchecked")
    public void redo(StorageMap<?, ?> map0, List<StorageMap<?, ?>> indexMaps0) {
        restoreWatermark(map0);
        // java的泛型很烂，这里做一下强制转换，否则后续的代码有编译错误
        final StorageMap<Object, Object> map = (StorageMap<Object, Object>) map0;
        final List<StorageMap<Object, Object>> indexMaps;

        if (indexMaps0 != null) {
            indexMaps = new ArrayList<>(indexMaps0.size());
            for (StorageMap<?, ?> im : indexMaps0) {
                indexMaps.add((StorageMap<Object, Object>) im);
            }
        } else {
            indexMaps = null;
        }

        StorageDataType kt = map.getKeyType();
        StorageDataType vt = map.getValueType().getRawType();
        // 异步redo，忽略操作结果
        AsyncResultHandler<Object> handler = AsyncResultHandler.emptyHandler();

        // lealone 6.1.0之前的版本若是存在全局redo log，先执行它
        if (pendingRedoLog != null) {
            List<ByteBuffer> pendingKeyValues;
            // 多个线程打开不同数据库时会同时调用redo，所以需要加synchronized
            synchronized (pendingRedoLog) {
                pendingKeyValues = pendingRedoLog.remove(map.getName());
                if (indexMaps != null) {
                    // lealone 6.1.0之前的版本对index修改时也写redo log，现在可以直接忽略了
                    for (StorageMap<?, ?> im : indexMaps) {
                        pendingRedoLog.remove(im.getName());
                    }
                }
            }
            if (pendingKeyValues != null && !pendingKeyValues.isEmpty()) {
                for (ByteBuffer kv : pendingKeyValues) {
                    redo(map, indexMaps, kt, vt, kv, handler, FormatVersion.FORMAT_VERSION_1,
                            null);
                }
                map.save();
            }
            // 当所有旧版本的全局redo log都执行完后就可以直接删除了
            synchronized (pendingRedoLog) {
                if (pendingRedoLog.isEmpty()) {
                    FileUtils.deleteRecursive(getLogDir(), true);
                }
            }
        }

        ByteBuffer log = map.readRedoLog();
        if (log != null) {
            Set<AbortKey> abortedTransactionIds = collectAbortedTransactionIds(log, map);
            while (log.hasRemaining()) {
                redo(map, indexMaps, kt, vt, log, handler, FormatVersion.FORMAT_VERSION,
                        abortedTransactionIds);
            }
        }
    }

    private static final class AbortKey {
        final long epoch;
        final long transactionId;

        AbortKey(long epoch, long transactionId) {
            this.epoch = epoch;
            this.transactionId = transactionId;
        }

        @Override
        public int hashCode() {
            long h = epoch * 31 + transactionId;
            return (int) (h ^ (h >>> 32));
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj)
                return true;
            if (!(obj instanceof AbortKey))
                return false;
            AbortKey other = (AbortKey) obj;
            return epoch == other.epoch && transactionId == other.transactionId;
        }
    }

    private static boolean isAborted(Set<AbortKey> aborted, long epoch, long transactionId) {
        return aborted != null && aborted.contains(new AbortKey(epoch, transactionId));
    }

    /**
     * 扫描一个map目录下所有chunk header的lastTransactionId，以及redo日志中
     * 所有记录(包括旧格式tx记录与abort marker)的最大transactionId/epoch，
     * 恢复到引擎的单调水位。即使调用方不执行redo(例如只打开map)，也会在
     * map打开时调用，避免重启后复用txId。
     */
    private void restoreWatermark(StorageMap<?, ?> map) {
        AOTransactionEngine engine = transactionEngine;
        if (engine == null || map == null || map.isInMemory())
            return;
        long maxTransactionId = -1;
        long maxEpoch = 0;
        ByteBuffer redoLogBuffer = null;
        try {
            String storagePath = map.getStorage() != null ? map.getStorage().getStoragePath()
                    : null;
            if (storagePath != null) {
                File dir = new File(storagePath, map.getName());
                File[] files = dir.listFiles();
                if (files != null) {
                    for (File file : files) {
                        if (!file.isFile() || !file.getName().endsWith(".db"))
                            continue;
                        long[] header = readChunkHeaderWatermark(file);
                        if (header[0] > maxTransactionId)
                            maxTransactionId = header[0];
                        if (header[1] > maxEpoch)
                            maxEpoch = header[1];
                    }
                }
                StorageMap.RedoEpochMeta meta = StorageMap.RedoEpochMeta.read(dir);
                if (meta != null) {
                    if (meta.lastTransactionId > maxTransactionId)
                        maxTransactionId = meta.lastTransactionId;
                    if (meta.lastRedoEpoch > maxEpoch)
                        maxEpoch = meta.lastRedoEpoch;
                    for (Map.Entry<Long, Long> e : meta.epochWatermarks.entrySet()) {
                        if (e.getValue() > maxTransactionId)
                            maxTransactionId = e.getValue();
                        if (e.getKey() > maxEpoch)
                            maxEpoch = e.getKey();
                    }
                }
            }
        } catch (Throwable t) {
            logger.warn("Failed to scan chunk headers for redo watermark of map "
                    + map.getName(), t);
        }
        try {
            ByteBuffer log = map.readRedoLog();
            if (log != null) {
                redoLogBuffer = log;
                long[] watermark = scanRedoLogWatermark(log);
                if (watermark[0] > maxTransactionId)
                    maxTransactionId = watermark[0];
                if (watermark[1] > maxEpoch)
                    maxEpoch = watermark[1];
            }
        } catch (Throwable t) {
            logger.warn("Failed to scan redo log for watermark of map " + map.getName(), t);
        }
        try {
            Set<AbortKey> sidecar = readSidecarAbortedKeys(map);
            if (sidecar != null) {
                for (AbortKey key : sidecar) {
                    if (key.transactionId > maxTransactionId)
                        maxTransactionId = key.transactionId;
                    if (key.epoch > maxEpoch)
                        maxEpoch = key.epoch;
                }
                // 即使当前redo log为空(已被checkpoint截断)也压缩sidecar，
                // 只保留水位最大的条目；否则旧的fallback marker会永久累积。
                Set<AbortKey> recordKeys = redoLogBuffer != null
                        ? collectRedoRecordKeys(redoLogBuffer)
                        : new HashSet<>();
                compactSidecar(map, sidecar, recordKeys);
            }
        } catch (Throwable t) {
            logger.warn("Failed to scan abort sidecar for watermark of map " + map.getName(), t);
        }
        updateLocalWatermark(maxTransactionId, maxEpoch);
        if (maxTransactionId > 0 || maxEpoch > 0)
            engine.restoreRedoWatermark(maxTransactionId, maxEpoch);
    }

    private void updateLocalWatermark(long transactionId, long epoch) {
        long max = Math.max(transactionId, epoch);
        if (max > lastTransactionId)
            lastTransactionId = max;
    }

    private boolean scanBaseDirWatermark() {
        AOTransactionEngine engine = transactionEngine;
        if (engine == null)
            return false;
        Object baseDirValue = config.get("base_dir");
        if (baseDirValue == null)
            return false;
        return scanDirectoryWatermark(new File(baseDirValue.toString()), "base dir");
    }

    /**
     * 扫描一个storage根目录(chunk header/redo tail/abort sidecar/epoch元数据)
     * 并恢复引擎水位。用于位于base_dir之外的storage path。
     */
    public boolean scanStoragePathWatermark(String storagePath) {
        if (storagePath == null || transactionEngine == null)
            return false;
        return scanDirectoryWatermark(new File(storagePath), "storage path " + storagePath);
    }

    private boolean scanDirectoryWatermark(File root, String description) {
        AOTransactionEngine engine = transactionEngine;
        if (engine == null || root == null || !root.isDirectory())
            return false;
        long[] watermark = new long[] { -1, 0 };
        boolean ok = false;
        try {
            ok = scanWatermarkDir(root, watermark, 0, new HashSet<String>());
        } catch (Throwable t) {
            logger.warn("Failed to scan " + description + " for redo watermark", t);
            ok = false;
        }
        // 即使部分子目录不可读/扫描失败，也必须先恢复已经累计到的水位，
        // 不能让一个坏目录把整个目录已扫描到的txId/epoch进度全部丢弃。
        if (watermark[0] > 0 || watermark[1] > 0) {
            updateLocalWatermark(watermark[0], watermark[1]);
            engine.restoreRedoWatermark(watermark[0], watermark[1]);
        }
        return ok;
    }

    private boolean scanWatermarkDir(File dir, long[] watermark, int depth,
            Set<String> visited) {
        if (depth > 10 || dir == null)
            return true;
        try {
            String canonical = dir.getCanonicalPath();
            if (!visited.add(canonical))
                return true;
        } catch (Throwable t) {
            return false;
        }
        File[] files = dir.listFiles();
        if (files == null)
            return false;
        boolean ok = true;
        File latestChunk = null;
        long latestChunkSeq = Long.MIN_VALUE;
        File secondLatestChunk = null;
        long secondLatestChunkSeq = Long.MIN_VALUE;
        for (File f : files) {
            if (f.isDirectory()) {
                if (!".git".equals(f.getName())
                        && !scanWatermarkDir(f, watermark, depth + 1, visited))
                    ok = false;
                continue;
            }
            if (!f.isFile())
                continue;
            String name = f.getName();
            if (ABORT_SIDECAR_FILE.equals(name)) {
                Set<AbortKey> keys = readSidecarAbortedKeys(f);
                if (keys != null) {
                    for (AbortKey key : keys) {
                        if (key.transactionId > watermark[0])
                            watermark[0] = key.transactionId;
                        if (key.epoch > watermark[1])
                            watermark[1] = key.epoch;
                    }
                } else {
                    ok = false;
                }
            } else if (StorageMap.REDO_EPOCH_META_FILE.equals(name)) {
                StorageMap.RedoEpochMeta meta = StorageMap.RedoEpochMeta.read(dir);
                if (meta != null) {
                    if (meta.lastTransactionId > watermark[0])
                        watermark[0] = meta.lastTransactionId;
                    if (meta.lastRedoEpoch > watermark[1])
                        watermark[1] = meta.lastRedoEpoch;
                    for (Map.Entry<Long, Long> e : meta.epochWatermarks.entrySet()) {
                        if (e.getValue() > watermark[0])
                            watermark[0] = e.getValue();
                        if (e.getKey() > watermark[1])
                            watermark[1] = e.getKey();
                    }
                } else {
                    ok = false;
                }
            } else if (name.endsWith(".db") && name.startsWith("c_")) {
                // 每个chunk都读header里的lastTransactionId；只有最新chunk需要
                // 继续扫描redo tail(未checkpoint的事务记录/abort marker)。
                if (!scanChunkHeaderWatermark(f, watermark))
                    ok = false;
                long seq = chunkSequence(name);
                if (seq > latestChunkSeq) {
                    secondLatestChunk = latestChunk;
                    secondLatestChunkSeq = latestChunkSeq;
                    latestChunkSeq = seq;
                    latestChunk = f;
                } else if (seq > secondLatestChunkSeq) {
                    secondLatestChunkSeq = seq;
                    secondLatestChunk = f;
                }
            }
        }
        if (latestChunk != null
                && !scanChunkTailWatermark(latestChunk, watermark))
            ok = false;
        // readRedoLog()在最后一个chunk的redo tail为空时会读取倒数第二个chunk的tail。
        if (secondLatestChunk != null
                && !scanChunkTailWatermark(secondLatestChunk, watermark))
            ok = false;
        return ok;
    }

    private static long chunkSequence(String name) {
        int us = name.lastIndexOf('_');
        int dot = name.lastIndexOf('.');
        if (us <= 0 || dot <= us + 1)
            return Long.MIN_VALUE;
        try {
            return Long.parseLong(name.substring(us + 1, dot));
        } catch (NumberFormatException e) {
            return Long.MIN_VALUE;
        }
    }

    private static HashMap<String, String> readChunkHeaderMap(RandomAccessFile raf, long length) {
        byte[] block = new byte[4096];
        for (int attempt = 0; attempt < 2; attempt++) {
            long pos = (long) attempt * 4096L;
            if (length < pos + 4096L)
                break;
            try {
                raf.seek(pos);
                raf.readFully(block);
                String s = new String(block, StandardCharsets.ISO_8859_1).trim();
                HashMap<String, String> m = DataUtils.parseMap(s);
                if (!m.containsKey("blockSize"))
                    continue;
                if (DataUtils.readHexInt(m, "blockSize", 4096) != 4096)
                    continue;
                int check = DataUtils.readHexInt(m, "fletcher", 0);
                m.remove("fletcher");
                int fletcherPos = s.lastIndexOf("fletcher");
                if (fletcherPos <= 0)
                    continue;
                s = s.substring(0, fletcherPos - 1);
                byte[] bytes = s.getBytes(StandardCharsets.ISO_8859_1);
                int checksum = DataUtils.getFletcher32(bytes, bytes.length);
                if (check != checksum)
                    continue;
                return m;
            } catch (Throwable ignore) {
            }
        }
        return null;
    }

    private static boolean scanChunkHeaderWatermark(File file, long[] watermark) {
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long length = raf.length();
            if (length < 4096)
                return false;
            HashMap<String, String> m = readChunkHeaderMap(raf, length);
            if (m == null)
                return false;
            long lastTransactionId = DataUtils.readHexLong(m, "lastTransactionId", -1);
            if (lastTransactionId > watermark[0])
                watermark[0] = lastTransactionId;
            long lastRedoEpoch = DataUtils.readHexLong(m, "lastRedoEpoch", -1);
            if (lastRedoEpoch > watermark[1])
                watermark[1] = lastRedoEpoch;
            return true;
        } catch (Throwable ignore) {
            return false;
        }
    }

    private static boolean scanChunkTailWatermark(File file, long[] watermark) {
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long length = raf.length();
            if (length < 8192)
                return true;
            HashMap<String, String> m = readChunkHeaderMap(raf, length);
            if (m == null)
                return false;
            int removedPageOffset = DataUtils.readHexInt(m, "removedPageOffset", 0);
            int removedPageCount = DataUtils.readHexInt(m, "removedPageCount", 0);
            long redoStart = 8192L + (long) removedPageOffset + (long) removedPageCount * 8L;
            if (redoStart < 8192L || redoStart >= length)
                return true;
            byte[] lenBuff = new byte[4];
            long pos = redoStart;
            while (pos + 4 <= length) {
                raf.seek(pos);
                raf.readFully(lenBuff);
                int len = ByteBuffer.wrap(lenBuff).getInt();
                if (len <= 0 || len > length - pos - 4 || len > (64 * 1024 * 1024))
                    break;
                byte[] rec = new byte[len];
                raf.readFully(rec);
                updateWatermarkFromRecord(ByteBuffer.wrap(rec), watermark);
                pos += 4L + len;
            }
            return true;
        } catch (Throwable ignore) {
            return false;
        }
    }

    private static long[] readChunkHeaderWatermark(File file) {
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long length = raf.length();
            if (length < 4096)
                return new long[] { -1, -1 };
            HashMap<String, String> m = readChunkHeaderMap(raf, length);
            if (m == null)
                return new long[] { -1, -1 };
            return new long[] { DataUtils.readHexLong(m, "lastTransactionId", -1),
                    DataUtils.readHexLong(m, "lastRedoEpoch", -1) };
        } catch (Throwable t) {
            return new long[] { -1, -1 };
        }
    }

    private static long readVarLong(ByteBuffer buff) {
        try {
            return DataUtils.readVarLong(buff);
        } catch (Throwable t) {
            return Long.MIN_VALUE;
        }
    }

    // 返回 {maxTransactionId, maxEpoch}
    private static long[] scanRedoLogWatermark(ByteBuffer log) {
        long[] watermark = new long[] { -1, 0 };
        ByteBuffer scan = log.duplicate();
        while (scan.remaining() >= 4) {
            int len = scan.getInt();
            if (len <= 0 || len > scan.remaining())
                break;
            int end = scan.position() + len;
            ByteBuffer rec = scan.duplicate();
            rec.limit(end);
            updateWatermarkFromRecord(rec, watermark);
            scan.position(end);
        }
        return watermark;
    }

    private static void updateWatermarkFromRecord(ByteBuffer rec, long[] watermark) {
        if (!rec.hasRemaining())
            return;
        byte type = rec.get();
        long epoch = 0;
        long txId = Long.MIN_VALUE;
        switch (type) {
        case 2:
        case 3:
        case 5:
        case 6:
        case ABORT_RECORD_TYPE:
            txId = readVarLong(rec);
            break;
        case SINGLE_DELETE_WITH_EPOCH:
        case SINGLE_INSERT_WITH_EPOCH:
        case MULTI_DELETE_WITH_EPOCH:
        case MULTI_INSERT_WITH_EPOCH:
        case ABORT_WITH_EPOCH:
            epoch = readVarLong(rec);
            txId = readVarLong(rec);
            break;
        default:
            break;
        }
        if (txId > watermark[0])
            watermark[0] = txId;
        if (epoch > watermark[1])
            watermark[1] = epoch;
    }

    // 先扫描一遍收集所有已持久化的abort marker，再按顺序重放，这样即使
    // abort marker和事务记录不在同一批次写入(或在buffer中顺序不同)也能完整跳过失败事务。
    private static Set<AbortKey> collectAbortedTransactionIds(ByteBuffer log,
            StorageMap<?, ?> map) {
        Set<AbortKey> sidecar = readSidecarAbortedKeys(map);
        Set<AbortKey> aborted = null;
        Set<AbortKey> recordKeys = new HashSet<>();
        ByteBuffer scan = log.duplicate();
        while (scan.remaining() >= 4) {
            int len = scan.getInt();
            int pos = scan.position();
            if (len <= 0 || len > scan.remaining())
                break;
            byte type = scan.get(pos);
            if (type == ABORT_RECORD_TYPE || type == ABORT_WITH_EPOCH) {
                ByteBuffer tmp = scan.duplicate();
                tmp.position(pos + 1);
                long epoch = 0;
                if (type == ABORT_WITH_EPOCH)
                    epoch = readVarLong(tmp);
                long transactionId = DataUtils.readVarLong(tmp);
                if (aborted == null)
                    aborted = new HashSet<>();
                aborted.add(new AbortKey(epoch, transactionId));
            } else if (type == 2 || type == 3 || type == 5 || type == 6
                    || type == SINGLE_DELETE_WITH_EPOCH || type == SINGLE_INSERT_WITH_EPOCH
                    || type == MULTI_DELETE_WITH_EPOCH || type == MULTI_INSERT_WITH_EPOCH) {
                try {
                    ByteBuffer tmp = scan.duplicate();
                    tmp.position(pos + 1);
                    long epoch = 0;
                    if (type == SINGLE_DELETE_WITH_EPOCH || type == SINGLE_INSERT_WITH_EPOCH
                            || type == MULTI_DELETE_WITH_EPOCH
                            || type == MULTI_INSERT_WITH_EPOCH)
                        epoch = DataUtils.readVarLong(tmp);
                    long transactionId = DataUtils.readVarLong(tmp);
                    recordKeys.add(new AbortKey(epoch, transactionId));
                } catch (Throwable ignore) {
                }
            }
            scan.position(pos + len);
        }
        if (sidecar != null && !sidecar.isEmpty()) {
            // sidecar只增不减会无界增长；恢复时按当前redo tail压缩：
            // 只有本map redo log里仍然存在的(epoch,txid)记录才可能命中，
            // 同时保留txid/epoch最大的条目用于水位恢复。
            Set<AbortKey> kept = compactSidecar(map, sidecar, recordKeys);
            if (aborted == null)
                aborted = new HashSet<>();
            aborted.addAll(kept);
        }
        return aborted;
    }

    private static Set<AbortKey> collectRedoRecordKeys(ByteBuffer log) {
        Set<AbortKey> keys = new HashSet<>();
        ByteBuffer scan = log.duplicate();
        while (scan.remaining() >= 4) {
            int len = scan.getInt();
            int pos = scan.position();
            if (len <= 0 || len > scan.remaining())
                break;
            byte type = scan.get(pos);
            AbortKey key = readRedoRecordKey(scan, pos, type);
            if (key != null)
                keys.add(key);
            scan.position(pos + len);
        }
        return keys;
    }

    private static AbortKey readRedoRecordKey(ByteBuffer scan, int pos, byte type) {
        if (!(type == 2 || type == 3 || type == 5 || type == 6
                || type == SINGLE_DELETE_WITH_EPOCH || type == SINGLE_INSERT_WITH_EPOCH
                || type == MULTI_DELETE_WITH_EPOCH || type == MULTI_INSERT_WITH_EPOCH))
            return null;
        try {
            ByteBuffer tmp = scan.duplicate();
            tmp.position(pos + 1);
            long epoch = 0;
            if (type == SINGLE_DELETE_WITH_EPOCH || type == SINGLE_INSERT_WITH_EPOCH
                    || type == MULTI_DELETE_WITH_EPOCH || type == MULTI_INSERT_WITH_EPOCH)
                epoch = DataUtils.readVarLong(tmp);
            long transactionId = DataUtils.readVarLong(tmp);
            return new AbortKey(epoch, transactionId);
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static AbortKey readRedoRecordKey(ByteBuffer rec) {
        if (!rec.hasRemaining())
            return null;
        byte type = rec.get();
        if (!(type == 2 || type == 3 || type == 5 || type == 6
                || type == SINGLE_DELETE_WITH_EPOCH || type == SINGLE_INSERT_WITH_EPOCH
                || type == MULTI_DELETE_WITH_EPOCH || type == MULTI_INSERT_WITH_EPOCH))
            return null;
        try {
            long epoch = 0;
            if (type == SINGLE_DELETE_WITH_EPOCH || type == SINGLE_INSERT_WITH_EPOCH
                    || type == MULTI_DELETE_WITH_EPOCH || type == MULTI_INSERT_WITH_EPOCH)
                epoch = DataUtils.readVarLong(rec);
            long transactionId = DataUtils.readVarLong(rec);
            return new AbortKey(epoch, transactionId);
        } catch (Throwable ignore) {
            return null;
        }
    }

    // 扫描map目录下所有chunk的redo tail中仍然存在的(epoch,txid)。
    // 用于sidecar达到阈值时压缩，以及map已关闭无法通过map.readRedoLog读取时。
    private static Set<AbortKey> collectRedoRecordKeysFromMapDir(File mapDir) {
        Set<AbortKey> keys = new HashSet<>();
        if (mapDir == null || !mapDir.isDirectory())
            return keys;
        File[] files = mapDir.listFiles();
        if (files == null)
            return keys;
        byte[] lenBuff = new byte[4];
        for (File file : files) {
            if (!file.isFile())
                continue;
            String name = file.getName();
            if (!name.endsWith(".db") || !name.startsWith("c_"))
                continue;
            try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
                long length = raf.length();
                if (length < 8192)
                    continue;
                HashMap<String, String> m = readChunkHeaderMap(raf, length);
                if (m == null)
                    continue;
                int removedPageOffset = DataUtils.readHexInt(m, "removedPageOffset", 0);
                int removedPageCount = DataUtils.readHexInt(m, "removedPageCount", 0);
                long redoStart = 8192L + (long) removedPageOffset + (long) removedPageCount * 8L;
                if (redoStart < 8192L || redoStart >= length)
                    continue;
                long pos = redoStart;
                while (pos + 4 <= length) {
                    raf.seek(pos);
                    raf.readFully(lenBuff);
                    int len = ByteBuffer.wrap(lenBuff).getInt();
                    if (len <= 0 || len > length - pos - 4 || len > (64 * 1024 * 1024))
                        break;
                    byte[] rec = new byte[len];
                    raf.readFully(rec);
                    AbortKey key = readRedoRecordKey(ByteBuffer.wrap(rec));
                    if (key != null)
                        keys.add(key);
                    pos += 4L + len;
                }
            } catch (Throwable ignore) {
            }
        }
        return keys;
    }

    private static Set<AbortKey> computeKeptSidecarKeys(Set<AbortKey> entries,
            Set<AbortKey> recordKeys) {
        Set<AbortKey> kept = new HashSet<>();
        AbortKey maxTxKey = null;
        AbortKey maxEpochKey = null;
        for (AbortKey key : entries) {
            if (maxTxKey == null || key.transactionId > maxTxKey.transactionId)
                maxTxKey = key;
            if (maxEpochKey == null || key.epoch > maxEpochKey.epoch)
                maxEpochKey = key;
            if (recordKeys != null && recordKeys.contains(key))
                kept.add(key);
        }
        if (maxTxKey != null)
            kept.add(maxTxKey);
        if (maxEpochKey != null)
            kept.add(maxEpochKey);
        return kept;
    }

    // 保护所有map的abort sidecar读写/压缩/追加。append与compact必须在同一把锁内，
    // 且compact在rename前重新读取文件，否则压缩期间追加的新marker会被覆盖丢失。
    private static final Object SIDECAR_LOCK = new Object();
    // sidecar达到阈值后压缩；测试可通过反射调小阈值验证
    private static volatile long sidecarCompactByteThreshold = 256L * 1024;
    private static final ConcurrentHashMap<String, Long> sidecarNextCompactAt = new ConcurrentHashMap<>();
    // 防止长进程中为多个map维护的压缩阈值记录无界增长
    private static final int MAX_SIDECAR_COMPACT_ENTRIES = 1024;

    private static void putSidecarNextCompactAt(String key, long nextAt) {
        sidecarNextCompactAt.put(key, nextAt);
        if (sidecarNextCompactAt.size() > MAX_SIDECAR_COMPACT_ENTRIES) {
            Iterator<String> it = sidecarNextCompactAt.keySet().iterator();
            while (it.hasNext() && sidecarNextCompactAt.size() > MAX_SIDECAR_COMPACT_ENTRIES / 2) {
                String k = it.next();
                if (!k.equals(key))
                    it.remove();
            }
        }
    }

    private static void removeSidecarCompactState(StorageMap<?, ?> map) {
        File file = getAbortSidecarFile(map);
        if (file != null)
            sidecarNextCompactAt.remove(file.getAbsolutePath());
    }

    /** map.clear()/删除目录后清掉清理阈值缓存，避免旧阈值影响新sidecar的压缩。 */
    public static void clearSidecarCompactState(StorageMap<?, ?> map) {
        removeSidecarCompactState(map);
    }

    private static Set<AbortKey> compactSidecar(StorageMap<?, ?> map, Set<AbortKey> sidecar,
            Set<AbortKey> recordKeys) {
        File file = getAbortSidecarFile(map);
        if (file == null)
            return sidecar;
        synchronized (SIDECAR_LOCK) {
            try {
                return compactSidecarLocked(file, sidecar, recordKeys);
            } catch (Throwable t) {
                logger.warn("Failed to compact abort marker sidecar for map "
                        + (map != null ? map.getName() : "null"), t);
                return sidecar;
            }
        }
    }

    private static Set<AbortKey> compactSidecarLocked(File file, Set<AbortKey> snapshot,
            Set<AbortKey> recordKeys) throws Exception {
        Set<AbortKey> current = readSidecarAbortedKeysLocked(file);
        Set<AbortKey> merged = new HashSet<>();
        if (snapshot != null)
            merged.addAll(snapshot);
        if (current != null)
            merged.addAll(current);
        Set<AbortKey> kept = computeKeptSidecarKeys(merged, recordKeys);
        // 快照之后并发追加的marker尚未参与recordKeys的判定，必须保留，
        // 避免rename覆盖掉压缩期间刚追加的marker；下一轮压缩再按记录判定
        if (current != null) {
            for (AbortKey key : current) {
                if (snapshot == null || !snapshot.contains(key))
                    kept.add(key);
            }
        }
        boolean changed = current == null ? !kept.isEmpty() : !current.equals(kept);
        if (changed)
            writeSidecarAbortedKeysLocked(file, kept);
        return kept;
    }

    private static File getAbortSidecarFile(StorageMap<?, ?> map) {
        if (map == null || map.getStorage() == null)
            return null;
        String storagePath = map.getStorage().getStoragePath();
        if (storagePath == null)
            return null;
        return new File(new File(storagePath, map.getName()), ABORT_SIDECAR_FILE);
    }

    private static Set<AbortKey> readSidecarAbortedKeys(StorageMap<?, ?> map) {
        return readSidecarAbortedKeys(getAbortSidecarFile(map));
    }

    private static Set<AbortKey> readSidecarAbortedKeys(File file) {
        synchronized (SIDECAR_LOCK) {
            return readSidecarAbortedKeysLocked(file);
        }
    }

    private static Set<AbortKey> readSidecarAbortedKeysLocked(File file) {
        if (file == null || !file.isFile() || file.length() == 0)
            return null;
        Set<AbortKey> aborted = null;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.US_ASCII))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty())
                    continue;
                int sep = line.indexOf(':');
                if (sep <= 0)
                    continue;
                try {
                    long epoch = Long.parseLong(line.substring(0, sep));
                    long txId = Long.parseLong(line.substring(sep + 1));
                    if (aborted == null)
                        aborted = new HashSet<>();
                    aborted.add(new AbortKey(epoch, txId));
                } catch (NumberFormatException ignore) {
                }
            }
        } catch (Throwable t) {
            return null;
        }
        return aborted;
    }

    private static void writeSidecarAbortedKeys(File file, Set<AbortKey> keys) throws Exception {
        synchronized (SIDECAR_LOCK) {
            writeSidecarAbortedKeysLocked(file, keys);
        }
    }

    private static void writeSidecarAbortedKeysLocked(File file, Set<AbortKey> keys)
            throws Exception {
        if (file == null)
            return;
        File dir = file.getParentFile();
        if (dir != null && !dir.exists())
            dir.mkdirs();
        if (dir == null)
            throw new IllegalStateException("Abort sidecar has no parent dir: " + file);
        // 唯一临时文件名：避免并发压缩共享同一个.tmp互相截断/删除
        Path tmp = Files.createTempFile(dir.toPath(), file.getName() + ".", ".tmp");
        try {
            ArrayList<AbortKey> sorted = new ArrayList<>(keys);
            sorted.sort(Comparator.comparingLong((AbortKey k) -> k.epoch)
                    .thenComparingLong(k -> k.transactionId));
            try (RandomAccessFile raf = new RandomAccessFile(tmp.toFile(), "rw")) {
                raf.setLength(0);
                for (AbortKey key : sorted) {
                    byte[] data = (key.epoch + ":" + key.transactionId + "\n")
                            .getBytes(StandardCharsets.US_ASCII);
                    raf.write(data);
                }
                raf.getFD().sync();
            }
            Path target = file.toPath();
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            syncDirectory(dir);
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (Throwable ignore) {
            }
        }
    }

    private static void appendSidecarAbortMarker(StorageMap<?, ?> map, long epoch,
            long transactionId) throws Exception {
        File file = getAbortSidecarFile(map);
        if (file == null)
            throw new IllegalStateException("Map has no storage path for abort marker: "
                    + (map != null ? map.getName() : "null"));
        File dir = file.getParentFile();
        if (dir != null && !dir.exists())
            dir.mkdirs();
        if (dir == null)
            throw new IllegalStateException("Abort sidecar has no parent dir: " + file);
        byte[] data = (epoch + ":" + transactionId + "\n").getBytes(StandardCharsets.US_ASCII);
        synchronized (SIDECAR_LOCK) {
            boolean existed = file.isFile();
            try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
                raf.seek(raf.length());
                raf.write(data);
                raf.getFD().sync();
            }
            if (!existed)
                syncDirectory(dir);
            maybeCompactSidecarLocked(file);
        }
    }

    private static void maybeCompactSidecarLocked(File file) {
        try {
            String key = file.getAbsolutePath();
            long threshold = sidecarCompactByteThreshold;
            if (threshold <= 0)
                return;
            if (!file.isFile()) {
                sidecarNextCompactAt.remove(key);
                return;
            }
            Long next = sidecarNextCompactAt.get(key);
            if (next == null) {
                next = threshold;
                putSidecarNextCompactAt(key, next);
            }
            long nextAt = next;
            if (file.length() < nextAt)
                return;
            Set<AbortKey> entries = readSidecarAbortedKeysLocked(file);
            if (entries == null || entries.isEmpty()) {
                putSidecarNextCompactAt(key, file.length() + threshold);
                return;
            }
            // 与append同步：先扫描当前map目录下redo tail中仍存在的记录，再压缩；
            // 只保留仍可能命中的marker和最大水位条目
            Set<AbortKey> recordKeys = collectRedoRecordKeysFromMapDir(file.getParentFile());
            Set<AbortKey> kept = computeKeptSidecarKeys(entries, recordKeys);
            if (!entries.equals(kept))
                writeSidecarAbortedKeysLocked(file, kept);
            putSidecarNextCompactAt(key, file.length() + threshold);
        } catch (Throwable t) {
            logger.warn("Failed to compact abort marker sidecar for file " + file, t);
            putSidecarNextCompactAt(file.getAbsolutePath(),
                    file.length() + Math.max(1L, sidecarCompactByteThreshold));
        }
    }

    private static void syncDirectory(File dir) {
        if (dir == null)
            return;
        try (FileChannel channel = FileChannel.open(dir.toPath(), StandardOpenOption.READ)) {
            channel.force(true);
        } catch (Throwable t) {
            logger.debug("Failed to fsync directory " + dir, t);
        }
    }

    private void redo(StorageMap<Object, Object> map, List<StorageMap<Object, Object>> indexMaps,
            StorageDataType kt, StorageDataType vt, ByteBuffer kv, AsyncResultHandler<Object> handler,
            int formatVersion, Set<AbortKey> abortedTransactionIds) {
        Object key;
        byte type;
        int metaVersion = 0;
        if (FormatVersion.isOldFormatVersion(formatVersion)) {
            key = kt.read(kv, formatVersion);
            type = kv.get();
            if (type != 0)
                metaVersion = DataUtils.readVarInt(kv); // 老版本也写了version，提前读出来
        } else {
            int len = kv.getInt();
            int pos = kv.position();
            type = kv.get();
            if (type == ABORT_RECORD_TYPE || type == ABORT_WITH_EPOCH) {
                kv.position(pos + len);
                return;
            } else if (type == 1 || type == SINGLE_INSERT_WITH_TX
                    || type == SINGLE_INSERT_WITH_EPOCH) {
                if (type != 1) {
                    long epoch = 0;
                    if (type == SINGLE_INSERT_WITH_EPOCH)
                        epoch = DataUtils.readVarLong(kv);
                    long transactionId = DataUtils.readVarLong(kv);
                    if (isAborted(abortedTransactionIds, epoch, transactionId)) {
                        kv.position(pos + len);
                        return;
                    }
                }
                metaVersion = DataUtils.readVarInt(kv);
            } else if (type == SINGLE_DELETE_WITH_TX || type == SINGLE_DELETE_WITH_EPOCH) {
                long epoch = 0;
                if (type == SINGLE_DELETE_WITH_EPOCH)
                    epoch = DataUtils.readVarLong(kv);
                long transactionId = DataUtils.readVarLong(kv);
                if (isAborted(abortedTransactionIds, epoch, transactionId)) {
                    kv.position(pos + len);
                    return;
                }
            } else if (type == 2 || type == 3 || type == MULTI_DELETE_WITH_EPOCH
                    || type == MULTI_INSERT_WITH_EPOCH) {
                long epoch = 0;
                if (type == MULTI_DELETE_WITH_EPOCH || type == MULTI_INSERT_WITH_EPOCH)
                    epoch = DataUtils.readVarLong(kv);
                long transactionId = DataUtils.readVarLong(kv);
                if (isAborted(abortedTransactionIds, epoch, transactionId)) {
                    kv.position(pos + len);
                    return;
                }
                if (!readMapNames(map, kv, epoch, transactionId)) {
                    kv.position(pos + len); // 无效的事务直接忽略
                    return;
                }
                if (type == 3 || type == MULTI_INSERT_WITH_EPOCH) {
                    metaVersion = DataUtils.readVarInt(kv);
                }
            }
            key = kt.read(kv, formatVersion);
        }
        if (type == 0 || type == 2 || type == SINGLE_DELETE_WITH_TX
                || type == MULTI_DELETE_WITH_EPOCH || type == SINGLE_DELETE_WITH_EPOCH) {
            map.remove(key, ar -> {
                Object result = ar.getResult();
                if (result != null) {
                    Object value = ((Lockable) result).getValue();
                    if (indexMaps != null) {
                        for (StorageMap<Object, Object> im : indexMaps) {
                            StorageDataType ikt = im.getKeyType();
                            Object indexKey = ikt.convertToIndexKey(key, value);
                            im.remove(indexKey, handler);
                        }
                    }
                }
            });
        } else {
            Object value = vt.read(kv, formatVersion, false); // 新老版本的redo log已经提前读metaVersion
            Lockable lockable;
            if (value instanceof Lockable) {
                lockable = (Lockable) value;
                lockable.setKey(key);
            } else {
                lockable = TransactionalValue.createCommitted(value);
            }
            if (vt.supportsRedo()) {
                vt.redo(lockable, metaVersion);
            } else {
                map.put(key, lockable, handler);
                if (indexMaps != null) {
                    for (StorageMap<Object, Object> im : indexMaps) {
                        StorageDataType ikt = im.getKeyType();
                        Object indexKey = ikt.convertToIndexKey(key, value);
                        im.put(indexKey, indexKey, handler);
                    }
                }
            }
        }
    }

    private boolean readMapNames(StorageMap<Object, Object> map, ByteBuffer buff, long epoch,
            long transactionId) {
        int size = DataUtils.readVarInt(buff);
        for (int i = 0; i < size; i++) {
            String mapName = ValueString.type.read(buff);
            if (!map.getName().equalsIgnoreCase(mapName)) {
                // 如果事务涉及的多张表中有系统表，恢复时从其他表验证事务的完整性，因为此时其他表还没有加载
                StorageMap<?, ?> m = map.getStorage().getMap(mapName);
                if (m != null && !validateMapRedoLog(m, epoch, transactionId))
                    return false;
            }
        }
        return true;
    }

    private static volatile Method btreeStorageGetter;
    private static volatile Method epochValidateMethod;

    /**
     * Validate that another map has persisted the given (epoch, transactionId)
     * redo record. aote does not depend on aose at compile time, so the
     * epoch-aware BTreeStorage overload is looked up once via reflection;
     * implementations without it keep using the bare transaction id check.
     */
    private static boolean validateMapRedoLog(StorageMap<?, ?> map, long epoch,
            long transactionId) {
        try {
            Method getter = btreeStorageGetter;
            if (getter == null) {
                getter = map.getClass().getMethod("getBTreeStorage");
                btreeStorageGetter = getter;
            }
            Object storage = getter.invoke(map);
            if (storage != null) {
                Method validate = epochValidateMethod;
                if (validate == null) {
                    validate = storage.getClass().getMethod("validateRedoLog", long.class,
                            long.class);
                    epochValidateMethod = validate;
                }
                return ((Boolean) validate.invoke(storage, epoch, transactionId)).booleanValue();
            }
        } catch (NoSuchMethodException e) {
            // fall through to legacy bare txid validation
        } catch (Throwable t) {
            logger.warn("Failed to run epoch-aware redo log validation for transaction "
                    + transactionId, t);
        }
        return map.validateRedoLog(transactionId);
    }

    // 返回本次真正写出redo记录的条数，没有可写的记录时返回0，调用方据此做退化保护
    public int save() {
        SystemOutline.createNode(SystemOutlineNode.RedoLog_save);
        boolean isPeriodic = logSyncService.isPeriodic();
        // 事务中涉及的StorageMap对应的log
        HashMap<String, RedoLogBuffer> logs = null;
        // Periodic的场景在save执行期间只会调用一次sync，所以创建一次就够了
        if (isPeriodic) {
            logs = new HashMap<>();
        }
        InternalScheduler[] waitingSchedulers = logSyncService.getWaitingSchedulers();
        int waitingSchedulerCount = waitingSchedulers.length;
        AtomicLong redoLogRecordCount = logSyncService.getRedoLogRecordCount();
        long logLength = 0;
        int writeCount = 0;
        int processedCount = 0;
        int retryableSkipRounds = 0;
        while (redoLogRecordCount.get() > 0) {
            // 读取volatile发布标记，确保能看到入队线程在scheduler.addPendingTransaction
            // 之后对pending链表/next指针的写入(计数是在add之前递增的)。
            long pendingVersion = logSyncService.getPendingVersion();
            // Instant的场景会在while循环内调用sync，所以重新创建，避免重复执行
            if (!isPeriodic) {
                logs = new HashMap<>();
            }
            PendingTransaction[] pts = new PendingTransaction[waitingSchedulerCount];
            // 先找到每个调度器还没有同步的PendingTransaction
            for (int i = 0; i < waitingSchedulerCount; i++) {
                InternalScheduler scheduler = waitingSchedulers[i];
                if (scheduler == null) {
                    continue;
                }
                PendingTransaction pt = scheduler.getPendingTransaction();
                while (pt != null) {
                    if (pt.isSynced() || !belongsToThisEngine(pt)) {
                        pt = pt.getNext();
                        continue;
                    }
                    pts[scheduler.getId()] = pt;
                    break;
                }
            }
            int buffLength = 0;
            int passProcessedCount = 0;
            ArrayList<PendingTransaction> passPts = new ArrayList<>();
            ArrayList<PendingTransaction> skippedPts = new ArrayList<>();
            boolean retryableSkipped = false;
            boolean[] schedulerTouched = new boolean[waitingSchedulerCount];
            boolean checkpointTriggered = false;
            PendingTransaction pt = null;
            try {
                synchronized (redoBufferLock) {
                    // 找出提交时间戳最小的PendingTransaction
                    pt = nextPendingTransaction(pts);
                    while (pt != null) {
                        RedoLogRecord r = (RedoLogRecord) pt.getRedoLogRecord();
                        Set<Integer> serviceIndexs = r.getRedoLogServiceIndexs();
                        if (serviceIndexs != null && serviceIndexs.contains(syncServiceIndex)) {
                            // 失败/已完成的pt不能再写；在持有buffer锁时重新检查，
                            // 避免失败回滚已经追加abort marker后又写入该事务的redo。
                            if (!pt.isSynced()) {
                                if (isAbortedTransaction(pt.getTransaction())) {
                                    // 事务在入队后已经回滚/关闭(例如Instant asyncCommit
                                    // 后立刻rollback)，不能把它的redo记录写进日志，
                                    // 否则重启会重放已回滚事务。锁外再setFailed唤醒
                                    // 等待者并协调计数，避免在buffer锁内回调commitLock。
                                    skippedPts.add(pt);
                                } else {
                                    // 需要多个fsync service线程协调
                                    if (serviceIndexs.size() > 1) {
                                        pendingTransactions.put(pt, pt);
                                    }
                                    long tid = pt.getTransaction().getTransactionId();
                                    if (tid > lastTransactionId)
                                        lastTransactionId = tid;

                                    buffLength += r.write(logs, syncServiceIndex);
                                    if (buffLength > BUFF_SIZE) {
                                        buffLength = 0;
                                        logLength += write(logs);
                                    }
                                    if (pt.claimServiceAccounting(syncServiceIndex)) {
                                        logSyncService.decrementRedoLogRecordCount();
                                    }
                                    passProcessedCount++;
                                    passPts.add(pt);
                                    if (++writeCount == 512) {
                                        writeCount = 0;
                                        checkpointTriggered = true;
                                    }
                                }
                            }
                        }
                        int index = pt.getScheduler().getId();
                        schedulerTouched[index] = true;
                        pts[index] = pt.getNext();
                        pt = nextPendingTransaction(pts);
                    }

                    if (buffLength > 0)
                        logLength += write(logs);

                    if (logLength > 0 && !isPeriodic) {
                        logLength = 0;
                        sync(logs);
                    }
                }
            } catch (Throwable t) {
                // write/fsync失败必须唤醒所有受影响的等待者/调度器，并协调所有相关
                // service的计数，否则Instant.syncWrite的latch/异步提交通知会挂起，
                // periodic场景也会留下永远无法回收的PendingTransaction。
                failPendingTransactions(t, passPts, waitingSchedulers);
                for (int i = 0; i < waitingSchedulerCount; i++) {
                    InternalScheduler scheduler = waitingSchedulers[i];
                    if (scheduler != null)
                        scheduler.wakeUp();
                }
                if (isPeriodic)
                    logger.error("Failed to write redo log", t);
                processedCount += passProcessedCount;
                throw toRuntime(t);
            }
            // setSynced必须在redoBufferLock之外执行：setSyncedSafe会触发onSynced/commitLock/
            // 用户commit listener，不能在持有buffer锁时回调。
            try {
                if (!skippedPts.isEmpty()) {
                    for (PendingTransaction skipped : skippedPts) {
                        if (skipped.isSynced())
                            continue;
                        // 复核事务状态：如果在锁外发现它其实已经/仍然可以提交，
                        // 不能把它标记为失败丢弃redo，留给下一轮save重试写入。
                        if (isAbortedTransaction(skipped.getTransaction())) {
                            DbException rolledBack = DbException.get(ErrorCode.GENERAL_ERROR_1,
                                    "Transaction was rolled back before redo log was written");
                            skipped.setFailed(rolledBack);
                            reconcilePendingTransactionCounts(skipped);
                        } else
                            retryableSkipped = true;
                    }
                    runPendingTransactions();
                }
                for (int i = 0; i < passPts.size(); i++) {
                    setSynced(passPts.get(i));
                }
            } finally {
                for (int i = 0; i < waitingSchedulerCount; i++) {
                    if (!schedulerTouched[i])
                        continue;
                    InternalScheduler scheduler = waitingSchedulers[i];
                    if (scheduler != null)
                        scheduler.wakeUp();
                }
                runPendingTransactions();
            }
            if (checkpointTriggered && !hasPendingTransactions())
                logSyncService.getCheckpointService().executeCheckpoint();
            processedCount += passProcessedCount;
            // 本轮没有写出任何redo记录，剩下的计数不是本线程能处理的，
            // 不能在这里死循环，交给调用方做退化保护
            if (passProcessedCount == 0) {
                // 但如果读取版本后有新事务发布，重试一次以避免因链表可见性延迟误退出。
                if (!retryableSkipped) {
                    if (pendingVersion == logSyncService.getPendingVersion())
                        break;
                } else {
                    // 锁内判定已回滚、锁外复核仍可提交时会被标成retryableSkipped；
                    // 不能让save在调用线程上无限忙等，限制重试轮数并让出CPU，
                    // 由事务线程/LogSyncService下一轮继续推进
                    if (++retryableSkipRounds >= MAX_RETRYABLE_SKIP_ROUNDS) {
                        retryableSkipRounds = 0;
                        Thread.yield();
                        break;
                    }
                    Thread.yield();
                }
            } else {
                retryableSkipRounds = 0;
            }
        }
        if (logLength > 0 && isPeriodic) {
            sync(logs);
        }
        return processedCount;
    }

    private static final int MAX_RETRYABLE_SKIP_ROUNDS = 64;

    private static boolean isAbortedTransaction(Transaction tx) {
        if (tx == null)
            return true;
        if (tx instanceof AOTransaction)
            return ((AOTransaction) tx).isRedoLogInvalidated();
        return tx.isClosed();
    }

    /**
     * Persist an abort marker directly into the redo log buffers of the given
     * maps and fsync them. Called after a failed commit rolled back so recovery
     * can skip every already-fsynced redo record of that transaction.
     * The marker carries the run epoch as well as the transaction id, so a
     * stale marker from an earlier run can never match a new run's record.
     * If a map's redo buffer cannot be used (map closed, no buffer, write or
     * sync failure), fall back to a small fsynced sidecar file in the map
     * directory so recovery still sees the abort marker instead of silently
     * replaying the failed transaction.
     */
    public void appendAbortMarker(long epoch, long transactionId,
            Collection<StorageMap<?, ?>> maps) {
        if (maps == null || maps.isEmpty())
            return;
        synchronized (redoBufferLock) {
            LinkedHashMap<String, RedoLogBuffer> logs = new LinkedHashMap<>();
            LinkedHashSet<StorageMap<?, ?>> fallbackMaps = new LinkedHashSet<>();
            for (StorageMap<?, ?> map : maps) {
                if (map == null || map.isInMemory())
                    continue;
                if (map.isClosed()) {
                    fallbackMaps.add(map);
                    continue;
                }
                try {
                    RedoLogBuffer logBuffer = map.getRedoLogBuffer();
                    if (logBuffer == null) {
                        fallbackMaps.add(map);
                        continue;
                    }
                    DataBuffer log = logBuffer.getLog();
                    int pos = log.position();
                    log.putInt(0);
                    log.put(ABORT_WITH_EPOCH);
                    log.putVarLong(epoch);
                    log.putVarLong(transactionId);
                    int len = log.position() - pos;
                    log.putInt(pos, len - 4);
                    logs.put(map.getName(), logBuffer);
                } catch (Throwable t) {
                    logger.warn("Failed to append abort marker to redo buffer of map "
                            + map.getName() + ", will use abort sidecar", t);
                    fallbackMaps.add(map);
                }
            }
            for (Entry<String, RedoLogBuffer> entry : logs.entrySet()) {
                RedoLogBuffer logBuffer = entry.getValue();
                try {
                    int written = logBuffer.writeRedoLog();
                    if (written <= 0)
                        throw new IllegalStateException(
                                "Abort marker was not written to redo log");
                    logBuffer.sync();
                    StorageMap<?, ?> map = logBuffer.getMap();
                    // sync返回后再复核closed：map可能在检查后/写入期间关闭并丢弃redo tail
                    if (map == null || map.isClosed())
                        throw new IllegalStateException("Map closed while persisting abort marker");
                } catch (Throwable t) {
                    logger.warn("Failed to persist abort marker to redo log of map "
                            + entry.getKey() + ", will use abort sidecar", t);
                    if (logBuffer.getMap() != null)
                        fallbackMaps.add(logBuffer.getMap());
                }
            }
            RuntimeException fatalError = null;
            for (StorageMap<?, ?> map : fallbackMaps) {
                try {
                    appendSidecarAbortMarker(map, epoch, transactionId);
                } catch (Throwable t) {
                    logger.error("Failed to persist abort marker sidecar for map "
                            + (map != null ? map.getName() : "null"), t);
                    RuntimeException e = toRuntime(t);
                    if (fatalError == null)
                        fatalError = e;
                    else if (fatalError != e)
                        fatalError.addSuppressed(e);
                }
            }
            if (fatalError != null)
                throw fatalError;
        }
    }

    /** 兼容旧调用(无epoch，仅用于测试/老调用方)。 */
    public void appendAbortMarker(long transactionId, Collection<StorageMap<?, ?>> maps) {
        appendAbortMarker(0L, transactionId, maps);
    }

    private void setSynced(PendingTransaction pt) {
        if (pt.isSynced())
            return;
        RedoLogRecord r = (RedoLogRecord) pt.getRedoLogRecord();
        Map<StorageMap<?, ?>, AtomicBoolean> rMaps = r.getMaps();
        if (rMaps != null) {
            for (Entry<StorageMap<?, ?>, AtomicBoolean> e : rMaps.entrySet()) {
                StorageMap<?, ?> map = e.getKey();
                if (map != null && syncServiceIndex == map.getRedoLogServiceIndex()) {
                    e.getValue().set(true);
                }
            }
            boolean isAllSynced = true;
            for (Entry<StorageMap<?, ?>, AtomicBoolean> e : rMaps.entrySet()) {
                if (e.getValue().get() == false) {
                    isAllSynced = false;
                    break;
                }
            }
            if (isAllSynced && !pt.isSynced()) {
                setSyncedSafe(pt);
            }
        } else {
            setSyncedSafe(pt);
        }
    }

    private void setSyncedSafe(PendingTransaction pt) {
        try {
            pt.setSynced(true);
        } catch (Throwable t) {
            // 失败已经保存在PendingTransaction/事务对象上，继续处理同批次其他事务并唤醒
            // 调度器，让同步等待者或异步回调拿到错误，不能让它一直挂起。
            String name = pt.getTransaction() != null
                    ? pt.getTransaction().getTransactionName()
                    : String.valueOf(pt.getLogId());
            logger.warn("Failed to run commit side effects for transaction " + name, t);
        }
    }

    private void failPendingTransactions(Throwable error, ArrayList<PendingTransaction> passPts,
            InternalScheduler[] waitingSchedulers) {
        LinkedHashSet<PendingTransaction> failed = new LinkedHashSet<>();
        if (passPts != null) {
            for (PendingTransaction pt : passPts) {
                if (!pt.isSynced())
                    failed.add(pt);
            }
        }
        for (int i = 0; i < waitingSchedulers.length; i++) {
            InternalScheduler scheduler = waitingSchedulers[i];
            if (scheduler == null)
                continue;
            PendingTransaction pt = scheduler.getPendingTransaction();
            while (pt != null) {
                if (!pt.isSynced()) {
                    if (!belongsToThisEngine(pt)) {
                        pt = pt.getNext();
                        continue;
                    }
                    RedoLogRecord r = (RedoLogRecord) pt.getRedoLogRecord();
                    Set<Integer> serviceIndexs = r.getRedoLogServiceIndexs();
                    if (serviceIndexs != null && serviceIndexs.contains(syncServiceIndex))
                        failed.add(pt);
                }
                pt = pt.getNext();
            }
        }
        if (!pendingTransactions.isEmpty()) {
            for (PendingTransaction pt : pendingTransactions.keySet()) {
                if (!pt.isSynced())
                    failed.add(pt);
            }
        }
        if (failed.isEmpty())
            return;
        for (PendingTransaction pt : failed) {
            pt.setFailed(error);
            reconcilePendingTransactionCounts(pt);
        }
        runPendingTransactions();
    }

    private void reconcilePendingTransactionCounts(PendingTransaction pt) {
        RedoLogRecord r = (RedoLogRecord) pt.getRedoLogRecord();
        Set<Integer> serviceIndexs = r.getRedoLogServiceIndexs();
        if (serviceIndexs == null || serviceIndexs.isEmpty())
            return;
        LogSyncService[] services = null;
        Transaction tx = pt.getTransaction();
        if (tx instanceof AOTransaction) {
            services = ((AOTransaction) tx).transactionEngine.getLogSyncServices();
        }
        if (services == null) {
            if (serviceIndexs.contains(Integer.valueOf(syncServiceIndex)))
                logSyncService.reconcileFailedTransaction(pt);
            return;
        }
        for (int index : serviceIndexs) {
            if (index >= 0 && index < services.length && services[index] != null)
                services[index].reconcileFailedTransaction(pt);
        }
    }

    private static RuntimeException toRuntime(Throwable t) {
        if (t instanceof RuntimeException)
            return (RuntimeException) t;
        return DbException.convert(t);
    }

    private PendingTransaction nextPendingTransaction(PendingTransaction[] pts) {
        PendingTransaction minPendingTransaction = null;
        long minCommitTimestamp = Long.MAX_VALUE;
        for (int i = 0, len = pts.length; i < len; i++) {
            PendingTransaction pt = pts[i];
            while (pt != null) {
                // 涉及多表的事务，如果没有全部同步完，当前线程不能重复写
                if (pt.isSynced() || !belongsToThisEngine(pt)
                        || containsPendingTransaction(pt)) {
                    pt = pt.getNext();
                    pts[i] = pt;
                    continue;
                }
                if (pt.getLogId() < minCommitTimestamp) {
                    minCommitTimestamp = pt.getLogId();
                    minPendingTransaction = pt;
                }
                break;
            }
        }
        return minPendingTransaction;
    }

    private int write(Map<String, RedoLogBuffer> logs) {
        int length = 0;
        for (RedoLogBuffer logBuffer : logs.values()) {
            StorageMap<?, ?> map = logBuffer.getMap();
            if (map.isClosed() && isDiscardableClosedMap(map)) {
                // A dropped/local-temporary map already unregistered from the
                // engine must not poison durable redo batches.
                continue;
            }
            try {
                length += logBuffer.writeRedoLog();
            } catch (RuntimeException e) {
                if (map.isClosed() && isDiscardableClosedMap(map)) {
                    continue;
                }
                throw e;
            }
        }
        return length;
    }

    private boolean isDiscardableClosedMap(StorageMap<?, ?> map) {
        AOTransactionEngine engine = transactionEngine;
        return engine != null && !engine.isStorageMapRegistered(map);
    }

    private void sync(Map<String, RedoLogBuffer> logs) {
        for (RedoLogBuffer logBuffer : logs.values()) {
            StorageMap<?, ?> map = logBuffer.getMap();
            if (map.isClosed() && isDiscardableClosedMap(map)) {
                continue;
            }
            try {
                logBuffer.sync();
            } catch (RuntimeException e) {
                if (map.isClosed() && isDiscardableClosedMap(map)) {
                    continue;
                }
                throw e;
            }
        }
        runPendingTransactions();
    }

    public void clearIdleBuffers(long now) {
        // clearIdleBuffers会清空map的RedoLogBuffer.log；必须与appendAbortMarker/
        // save使用同一把buffer锁，否则abort marker可能写入已被丢弃的本地DataBuffer
        // 或者在writeRedoLog时遇到log==null。
        synchronized (redoBufferLock) {
            for (RedoLogBuffer logBuffer : logBuffers.values()) {
                logBuffer.clearIdleBuffer(now, maxIdleTime);
            }
        }
    }

    private boolean containsPendingTransaction(PendingTransaction pt) {
        if (pendingTransactions.isEmpty())
            return false;
        return pendingTransactions.containsKey(pt);
    }

    public boolean hasPendingTransactions() {
        return !pendingTransactions.isEmpty();
    }

    public void runPendingTransactions() {
        if (pendingTransactions.isEmpty())
            return;
        Iterator<Entry<PendingTransaction, PendingTransaction>> iterator = pendingTransactions.entrySet()
                .iterator();
        while (iterator.hasNext()) {
            Entry<PendingTransaction, PendingTransaction> e = iterator.next();
            PendingTransaction pt = e.getKey();
            if (pt.isSynced()) {
                // 不能修改UndoLog.getRedoLogServiceIndexs()返回的集合：
                // 失败协调还需要遍历完整service列表来去重扣减计数。
                iterator.remove();
            }
        }
    }
}
