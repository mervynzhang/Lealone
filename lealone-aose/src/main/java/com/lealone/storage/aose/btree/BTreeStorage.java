/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.storage.aose.btree;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

import com.lealone.common.compress.CompressDeflate;
import com.lealone.common.compress.CompressLZF;
import com.lealone.common.compress.Compressor;
import com.lealone.common.exceptions.DbException;
import com.lealone.common.logging.Logger;
import com.lealone.common.logging.LoggerFactory;
import com.lealone.common.util.DataUtils;
import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.DbSetting;
import com.lealone.storage.FormatVersion;
import com.lealone.storage.StorageMap;
import com.lealone.storage.StorageSetting;
import com.lealone.storage.aose.btree.chunk.Chunk;
import com.lealone.storage.aose.btree.chunk.ChunkCompactor;
import com.lealone.storage.aose.btree.chunk.ChunkManager;
import com.lealone.storage.aose.btree.page.Page;
import com.lealone.storage.aose.btree.page.PageInfo;
import com.lealone.storage.aose.btree.page.PageReference;
import com.lealone.storage.aose.btree.page.PageUtils;
import com.lealone.storage.fs.FileStorage;
import com.lealone.storage.fs.FileUtils;

/**
 * A persistent storage for btree map.
 */
public class BTreeStorage {

    private static final Logger logger = LoggerFactory.getLogger(BTreeStorage.class);

    private final BTreeMap<?, ?> map;
    private final String mapBaseDir;

    private final ChunkManager chunkManager;
    private final ChunkCompactor chunkCompactor;

    private final int pageSize;
    private final int cacheSize;
    private final int minFillRate;
    private final int maxChunkSize;

    private final BTreeGC bgc;

    /**
     * The compression level for new pages (0 for disabled, 1 for fast, 2 for high).
     * Even if disabled, the storage may contain (old) compressed pages.
     */
    private final int compressionLevel;
    private Compressor compressorFast;
    private Compressor compressorHigh;

    private volatile boolean closed;
    // 与最新chunk header中lastTransactionId对应的(lastRedoEpoch, chunkFileName)
    // 元数据；新格式chunk header已原子写入lastRedoEpoch，这里主要用于兼容旧chunk/水位扫描。
    private volatile StorageMap.RedoEpochMeta persistedRedoEpochMeta;
    // 各chunk header里(epoch -> max lastTransactionId)的缓存，用于跨chunk/多epoch校验
    private volatile Map<Long, Long> persistedChunkEpochWatermarks;

    /**
     * Create and open the storage.
     * 
     * @param map the map to use
     * @throws IllegalStateException if the file is corrupt, or an exception occurred while opening
     */
    BTreeStorage(BTreeMap<?, ?> map) {
        this.map = map;
        pageSize = getIntValue(DbSetting.PAGE_SIZE, Constants.DEFAULT_PAGE_SIZE);
        int minFillRate = getIntValue(StorageSetting.MIN_FILL_RATE, 30);
        if (minFillRate > 50) // 超过50没有实际意义
            minFillRate = 50;
        this.minFillRate = minFillRate;
        compressionLevel = parseCompressionLevel();

        // 32M (32 * 1024 * 1024)，到达一半时就启用GC
        cacheSize = getIntValue(DbSetting.CACHE_SIZE, Constants.DEFAULT_CACHE_SIZE * 1024 * 1024);
        bgc = new BTreeGC(map, cacheSize);

        // 默认256M
        int maxChunkSize = getIntValue(StorageSetting.MAX_CHUNK_SIZE, 256 * 1024 * 1024);
        if (maxChunkSize > Chunk.MAX_SIZE)
            maxChunkSize = Chunk.MAX_SIZE;
        this.maxChunkSize = maxChunkSize;

        chunkManager = new ChunkManager(this);
        chunkCompactor = new ChunkCompactor(this, chunkManager);
        if (map.isInMemory()) {
            mapBaseDir = null;
            return;
        }
        mapBaseDir = map.getStorage().getStoragePath() + File.separator + map.getName();
        if (!FileUtils.exists(mapBaseDir))
            FileUtils.createDirectories(mapBaseDir);
        else {
            chunkManager.init(mapBaseDir);
        }
        persistedRedoEpochMeta = StorageMap.RedoEpochMeta.read(new File(mapBaseDir));
    }

    private int getIntValue(Enum<?> key, int defaultValue) {
        Object value = map.getConfig(key.name());
        if (value instanceof Integer) {
            return (Integer) value;
        } else if (value != null) {
            String str = value.toString().trim().toLowerCase();
            if (str.endsWith("k")) {
                str = str.substring(0, str.length() - 1).trim();
                return Integer.parseInt(str) * 1024;
            } else if (str.endsWith("m")) {
                str = str.substring(0, str.length() - 1).trim();
                return Integer.parseInt(str) * 1024 * 1024;
            } else {
                return Integer.parseInt(str);
            }
        } else {
            return defaultValue;
        }
    }

    private int parseCompressionLevel() {
        Object value = map.getConfig(DbSetting.COMPRESS.name());
        if (value == null)
            return Compressor.NO;
        else {
            String str = value.toString().trim().toUpperCase();
            if (str.equals("NO"))
                return Compressor.NO;
            else if (str.equals("LZF"))
                return Compressor.LZF;
            else if (str.equals("DEFLATE"))
                return Compressor.DEFLATE;
            else
                return Integer.parseInt(str);
        }
    }

    public BTreeMap<?, ?> getMap() {
        return map;
    }

    public ChunkManager getChunkManager() {
        return chunkManager;
    }

    public ChunkCompactor getChunkCompactor() {
        return chunkCompactor;
    }

    public BTreeGC getBTreeGC() {
        return bgc;
    }

    public int getCompressionLevel() {
        return compressionLevel;
    }

    public Compressor getCompressorFast() {
        if (compressorFast == null) {
            compressorFast = new CompressLZF();
        }
        return compressorFast;
    }

    public Compressor getCompressorHigh() {
        if (compressorHigh == null) {
            compressorHigh = new CompressDeflate();
        }
        return compressorHigh;
    }

    public int getPageSize() {
        return pageSize;
    }

    public int getCacheSize() {
        return cacheSize;
    }

    public int getMinFillRate() {
        return minFillRate;
    }

    public long getDiskSpaceUsed() {
        return FileUtils.folderSize(new File(mapBaseDir));
    }

    public long getMemorySpaceUsed() {
        return bgc.getUsedMemory();
    }

    public FileStorage getFileStorage(String chunkFileName) {
        return FileStorage.open(mapBaseDir + File.separator + chunkFileName, map.getConfig());
    }

    public IllegalStateException panic(int errorCode, String message, Object... arguments) {
        IllegalStateException e = DataUtils.newIllegalStateException(errorCode, message, arguments);
        return panic(e);
    }

    public IllegalStateException panic(IllegalStateException e) {
        closeImmediately(true);
        return e;
    }

    public ByteBuffer readPageBuffer(long pos) {
        if (pos == 0) {
            throw DataUtils.newIllegalStateException(DataUtils.ERROR_FILE_CORRUPT, "Position 0");
        }
        Chunk c = chunkManager.getChunk(pos);
        long filePos = Chunk.getFilePos(PageUtils.getPageOffset(pos));
        int pageLength = c.getPageLength(pos);
        if (pageLength < 0) {
            throw DataUtils.newIllegalStateException(DataUtils.ERROR_FILE_CORRUPT,
                    "Illegal page length {0} reading at {1} ", pageLength, filePos);
        }
        return c.fileStorage.readFully(filePos, pageLength);
    }

    public PageInfo readPage(PageReference ref, long pos) {
        ByteBuffer pageBuff = readPageBuffer(pos);
        int pageLength = pageBuff.limit();
        return readPage(ref, pos, pageBuff, pageLength);
    }

    public PageInfo readPage(PageReference ref, long pos, ByteBuffer buff, int pageLength) {
        DataUtils.checkNotNull(ref, "ref");
        int type = PageUtils.getPageType(pos);
        int chunkId = PageUtils.getPageChunkId(pos);
        int offset = PageUtils.getPageOffset(pos);
        Page p = Page.create(map, type, buff);
        p.setRef(ref);
        // buff要复用，并且要支持多线程同时读，所以直接用slice
        int metaVersion = p.read(buff.slice(), chunkId, offset, pageLength);

        PageInfo pInfo = new PageInfo(p, pos);
        pInfo.buff = buff;
        pInfo.pageLength = pageLength;
        pInfo.setPageLock(ref.getLock());
        pInfo.metaVersion = metaVersion;
        return pInfo;
    }

    synchronized void clear() {
        if (map.isInMemory())
            return;
        bgc.close();
        chunkManager.clear();
        if (mapBaseDir != null) {
            File dir = new File(mapBaseDir);
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (!f.isFile())
                        continue;
                    String name = f.getName();
                    if (name.endsWith(".db") || name.endsWith(".tmp")
                            || name.equals(StorageMap.REDO_EPOCH_META_FILE)
                            || name.equals(StorageMap.REDO_ABORT_SIDECAR_FILE))
                        FileUtils.delete(f.getAbsolutePath());
                }
            }
        }
        persistedRedoEpochMeta = null;
        persistedChunkEpochWatermarks = null;
        redoLogTransactionIds = null;
        redoLogTransactionKeys = null;
        redoLogTransactionIdsChunk = null;
        redoLogTransactionIdsValid = false;
        lastWriteChunk = null;
        map.setLastTransactionId(-1);
        map.setLastRedoEpoch(0);
    }

    synchronized void remove() {
        closeImmediately(false);
        if (map.isInMemory())
            return;
        FileUtils.deleteRecursive(mapBaseDir, true);
        persistedRedoEpochMeta = null;
        persistedChunkEpochWatermarks = null;
        redoLogTransactionIds = null;
        redoLogTransactionKeys = null;
        redoLogTransactionIdsChunk = null;
        redoLogTransactionIdsValid = false;
    }

    boolean isClosed() {
        return closed;
    }

    /**
     * Close the file and the storage. Unsaved changes are written to disk first.
     */
    void close() {
        closeStorage(false);
    }

    /**
     * Close the file and the storage, without writing anything.
     */
    private void closeImmediately(boolean ignoreError) {
        try {
            closeStorage(true);
        } catch (Exception e) {
            if (!ignoreError) {
                throw DbException.convert(e);
            }
        }
    }

    private synchronized void closeStorage(boolean immediate) {
        if (closed)
            return;
        try {
            if (!immediate)
                save();
            // 与writeRedoLog/sync使用同一把redoLogLock，避免关闭期间redo被静默写到
            // 已关闭/正在关闭的chunk上，或者sync看到未关闭但实际已无文件
            redoLogLock.lock();
            try {
                chunkManager.close();
                closed = true;
            } finally {
                redoLogLock.unlock();
            }
        } finally {
            bgc.close();
        }
    }

    void save() {
        save(true, false, map.collectDirtyMemory());
    }

    /**
     * Save all changes and persist them to disk.
     * This method does nothing if there are no unsaved changes.
     */
    // 关闭数据库时用：跳过hasUnsavedChanges判据，保证最后一次保存一定发生
    void saveForClosing(long dirtyMemory) {
        save(true, false, dirtyMemory, true);
    }

    synchronized void save(boolean compact, boolean appendModeEnabled, long dirtyMemory) {
        save(compact, appendModeEnabled, dirtyMemory, false);
    }

    // force必须作为参数传进来，不能放在字段里：saveForClosing和普通save可能由不同线程调用，
    // 字段会在锁外被读写，导致普通save误把closed/hasUnsavedChanges检查跳过。
    private synchronized void save(boolean compact, boolean appendModeEnabled, long dirtyMemory,
            boolean force) {
        if (!force && (!map.hasUnsavedChanges() || closed || map.isInMemory())) {
            return;
        }
        if (map.isReadOnly()) {
            throw DataUtils.newIllegalStateException(DataUtils.ERROR_WRITING_FAILED,
                    "This storage is read-only");
        }
        try {
            if (compact)
                chunkCompactor.executeCompact();
            executeSave(appendModeEnabled, dirtyMemory);
        } catch (IllegalStateException e) {
            throw panic(e);
        }
    }

    private void executeSave(boolean appendModeEnabled, long dirtyMemory) {
        DataBuffer chunkBody = DataBuffer.createDirect((int) dirtyMemory);
        persistedChunkEpochWatermarks = null;
        boolean appendMode = false;
        Chunk c;
        Chunk lastChunk;
        String lastUnusedChunk = null;
        long lastRedoLogPos = -1;
        boolean isLastChunkUsed = false;
        redoLogLock.lock();
        try {
            lastChunk = chunkManager.getLastChunk();
            if (lastChunk != null) {
                lastRedoLogPos = lastChunk.size();
                // 老版本的chunk不再append
                if (appendModeEnabled && FormatVersion.isOldFormatVersion(lastChunk.formatVersion)) {
                    appendModeEnabled = false;
                }
                isLastChunkUsed = !chunkCompactor.isUnusedChunk(lastChunk);
                if (!isLastChunkUsed || lastChunk.isOnlyRedoLog())
                    lastUnusedChunk = lastChunk.fileName;
            }
            if (appendModeEnabled && isLastChunkUsed && lastChunk.size() + dirtyMemory < maxChunkSize) {
                c = lastChunk;
                appendMode = true;
            } else {
                c = chunkManager.createChunk();
                c.fileStorage = getFileStorage(c.fileName);
                // 先增加，写完之后再setLastChunk，如果不先增加，调用完c.write马上有线程读就会找不到chunk
                chunkManager.addChunk(c);
            }
        } finally {
            redoLogLock.unlock();
        }
        c.mapSize = map.size();
        c.mapMaxKey = map.getMaxKey();
        // 追加模式下body前会多写一个结束标记，页面offset/checkValue的计算基准要同步调整
        c.setWriteOffsetDelta(appendMode ? Chunk.REDO_LOG_END_MARKER_SIZE : 0);

        PageInfo pInfo = map.getRootPageRef().getPageInfo();
        long pos = pInfo.page.write(pInfo, c, chunkBody, new AtomicBoolean(false));
        c.rootPagePos = pos;

        // 提前清理UnusedChunks中的pages，这样在RemovedPages中不会保留它们，也不会写到最新的chunk中
        chunkCompactor.clearUnusedChunkPages();

        long mapTransactionId = map.getLastTransactionId();
        long mapRedoEpoch = map.getLastRedoEpoch();
        long[] persistedState = resolvePersistedRedoState(lastChunk);
        // 持久化的(lastTransactionId, epoch)水位必须单调不回退：本run尚未写redo时
        // map上的lastTransactionId可能是0，重启后的新epoch也不应把旧事务水位降级，
        // 否则checkpoint/close会覆盖掉磁盘上已经记录的进度，导致跨map redo校验失败。
        long effectiveTransactionId = Math.max(mapTransactionId, persistedState[0]);
        long effectiveRedoEpoch = Math.max(mapRedoEpoch, persistedState[1]);
        // 直接map.save/backup不经过CheckpointService，map上的lastTransactionId/epoch
        // 是默认值(-1/0)。此时必须延续之前已持久化的值，绝不能把chunk header和
        // redo_epoch.meta降级成(-1,0)，否则重启后epoch/txid校验会失败。
        c.setLastTransactionId(effectiveTransactionId);
        c.setLastRedoEpoch(effectiveRedoEpoch);
        // append模式写的是lastChunk自己，没有上一个chunk的RedoLog尾部，记录自身大小会让恢复时读错chunk
        c.setLastRedoLogPos(appendMode ? -1 : lastRedoLogPos);
        c.setLastUnusedChunk(lastUnusedChunk);
        boolean persistRedoEpochMeta = effectiveTransactionId >= 0 && effectiveRedoEpoch > 0
                && (mapTransactionId >= 0 || mapRedoEpoch > 0);

        // 写body+header期间必须与redo log的追加互斥，否则redo会写到body中间并导致header记账不一致
        redoLogLock.lock();
        try {
            c.write(chunkBody, chunkManager, appendMode);
            persistedChunkEpochWatermarks = null;
            writeRedoEpochMeta(c, effectiveTransactionId, effectiveRedoEpoch,
                    persistRedoEpochMeta);
        } finally {
            redoLogLock.unlock();
        }

        // 最新的chunk写成功后再删除UnusedChunks，不能提前删除，因为UnusedChunks也包含被重写的chunk
        // 若最新的chunk写失败了，被重写的chunk文件也提前删除就会丢失数据
        chunkCompactor.removeUnusedChunks();

        if (!appendMode) {
            redoLogLock.lock();
            try {
                chunkManager.setLastChunk(c);
            } finally {
                redoLogLock.unlock();
            }
            if (lastChunk != null) {
                // 提前删除
                if (lastUnusedChunk != null && lastRedoLogPos == lastChunk.size()) {
                    chunkManager.removeUnusedChunk(lastChunk);
                }

                if (lastChunk.getLastUnusedChunk() != null) {
                    Chunk chunk = chunkManager.findChunk(lastChunk.getLastUnusedChunk());
                    // 如果已经提前删除那什么都不需要做
                    if (chunk != null)
                        chunkManager.removeUnusedChunk(chunk);
                } else {
                    // 倒数第三个chunk的redo log可以删除了
                    // 按序号取 maxSeq-2 的chunk, 序号有空洞时返回null;
                    // 它不可能等于lastChunk(序号不同), 所以只需要判空
                    Chunk thirdLastChunk = chunkManager.findThirdLastChunk();
                    if (thirdLastChunk != null) {
                        thirdLastChunk.removeRedoLogAndRemovedPages(map);
                    }
                }
            }
        }
        // 不能直接在PageReference.updatePage中回收page，
        // 否则其他线程在新数据没有写到chunk前读取就会出错，所以要等写完后再GC
        map.gc();
    }

    private final ReentrantLock redoLogLock = new ReentrantLock();
    private Chunk lastWriteChunk;

    private long[] resolvePersistedRedoState(Chunk lastChunk) {
        long txId = -1;
        long epoch = -1;
        if (lastChunk != null) {
            txId = lastChunk.getLastTransactionId();
            epoch = lastChunk.getLastRedoEpoch();
        }
        StorageMap.RedoEpochMeta meta = persistedRedoEpochMeta;
        if (meta == null && mapBaseDir != null) {
            meta = StorageMap.RedoEpochMeta.read(new File(mapBaseDir));
            persistedRedoEpochMeta = meta;
        }
        if (meta != null) {
            if (meta.lastTransactionId > txId)
                txId = meta.lastTransactionId;
            if (meta.lastRedoEpoch > epoch)
                epoch = meta.lastRedoEpoch;
        }
        return new long[] { txId, epoch };
    }

    private void writeRedoEpochMeta(Chunk c, long lastTransactionId, long lastRedoEpoch,
            boolean persist) {
        if (mapBaseDir == null || map.isInMemory())
            return;
        // 无效/未设置的保存进度不能覆盖已经持久化的有效epoch元数据
        if (!persist || lastTransactionId < 0 || lastRedoEpoch <= 0)
            return;
        try {
            Map<Long, Long> epochs = new HashMap<>();
            StorageMap.RedoEpochMeta previous = persistedRedoEpochMeta;
            if (previous == null)
                previous = StorageMap.RedoEpochMeta.read(new File(mapBaseDir));
            long evictedEpoch = -1;
            long evictedMaxTx = -1;
            if (previous != null) {
                epochs.putAll(previous.epochWatermarks);
                evictedEpoch = previous.evictedEpochWatermark;
                evictedMaxTx = previous.evictedMaxTransactionId;
            }
            Long old = epochs.get(lastRedoEpoch);
            if (old == null || lastTransactionId > old)
                epochs.put(lastRedoEpoch, lastTransactionId);
            // 限制历史epoch条数，避免长期运行/多次重启后meta文件无限增长
            while (epochs.size() > 128) {
                Long minEpoch = null;
                for (Long e : epochs.keySet()) {
                    if (minEpoch == null || e < minEpoch)
                        minEpoch = e;
                }
                if (minEpoch == null)
                    break;
                Long removedTx = epochs.remove(minEpoch);
                if (removedTx != null) {
                    if (minEpoch.longValue() > evictedEpoch)
                        evictedEpoch = minEpoch.longValue();
                    if (removedTx.longValue() > evictedMaxTx)
                        evictedMaxTx = removedTx.longValue();
                }
            }
            StorageMap.RedoEpochMeta.write(new File(mapBaseDir), c.fileName, lastTransactionId,
                    lastRedoEpoch, epochs, evictedEpoch, evictedMaxTx);
            persistedRedoEpochMeta = new StorageMap.RedoEpochMeta(c.fileName, lastTransactionId,
                    lastRedoEpoch, epochs, evictedEpoch, evictedMaxTx);
        } catch (Throwable t) {
            // chunk header已经原子写入了(lastTransactionId, lastRedoEpoch)，但元数据写失败
            // 必须让本次save失败，不能warn后继续把这次保存当成成功。
            throw DataUtils.newIllegalStateException(DataUtils.ERROR_WRITING_FAILED,
                    "Failed to persist redo epoch metadata for map {0}: {1}", map.getName(), t);
        }
    }

    void writeRedoLog(ByteBuffer log) {
        redoLogLock.lock();
        try {
            if (closed)
                throw DataUtils.newIllegalStateException(DataUtils.ERROR_CLOSED,
                        "This map is closed");
            Chunk c = chunkManager.getLastChunk();
            if (c == null) {
                c = chunkManager.createChunk();
                c.fileStorage = getFileStorage(c.fileName);
                chunkManager.addChunk(c);
                chunkManager.setLastChunk(c);
            }
            c.mapMaxKey = map.getMaxKey();
            c.writeRedoLog(log);
            // redo tail在同一chunk内追加后，缓存的(epoch,txid)集合已过期
            redoLogTransactionIdsValid = false;

            // 写完后有可能另一个线程刷脏页会创建新的chunk，所以调用sync时不能直接用chunkManager.getLastChunk()
            lastWriteChunk = c;
        } finally {
            redoLogLock.unlock();
        }
    }

    ByteBuffer readRedoLog() {
        redoLogLock.lock();
        try {
            Chunk c = chunkManager.getLastChunk();
            if (c == null) {
                return null;
            } else {
                int size1 = c.getRedoLogSize();
                ByteBuffer buffer = null;
                // 倒数第二个chunk也可能有RedoLog
                Long seq = ChunkManager.getSeq(c.fileName);
                if (seq > 1 && c.getLastRedoLogPos() > 0) {
                    Chunk secondLastChunk = chunkManager.findChunk(seq - 1);
                    if (secondLastChunk != null) {
                        int size2 = (int) (secondLastChunk.size() - c.getLastRedoLogPos());
                        // 记录的偏移可能已越界(chunk被截断或文件重建)，此时没有可读的RedoLog尾部
                        if (size2 > 0) {
                            int currentSize = Math.max(size1, 0);
                            int capacity = currentSize + size2;
                            buffer = ByteBuffer.allocate(capacity);
                            buffer.limit(size2);
                            secondLastChunk.fileStorage.readFully(c.getLastRedoLogPos(), size2, buffer);
                            buffer.position(size2);
                            buffer.limit(capacity);
                        }
                    }
                }
                if (size1 <= 0) {
                    if (buffer != null) {
                        // 读取secondLastChunk后position被设置到尾部，这里最后一个chunk没有redo数据，
                        // 需要把position复位到0，否则返回的buffer是空的，前一个chunk的尾部redo会丢失
                        buffer.position(0);
                    }
                    return trimRedoLogTail(buffer);
                } else {
                    if (buffer == null)
                        buffer = ByteBuffer.allocate(size1);
                    c.fileStorage.readFully(c.getRedoLogPos(), size1, buffer);
                    return trimRedoLogTail(buffer);
                }
            }
        } finally {
            redoLogLock.unlock();
        }
    }

    // redo log的每条记录都以4字节长度开头。追加模式写新body前会先写一个负长度的结束标记，
    // 如果写body后、更新header前崩溃，旧header对应的文件尾部会包含这个标记和未完成的body，
    // 这里在第一个非法/结束标记处截断，避免把body数据当成redo记录恢复。
    private static ByteBuffer trimRedoLogTail(ByteBuffer buffer) {
        if (buffer == null)
            return null;
        int limit = buffer.limit();
        int pos = buffer.position();
        while (pos + 4 <= limit) {
            int len = buffer.getInt(pos);
            if (len <= 0 || len > limit - pos - 4)
                break;
            pos += 4 + len;
        }
        if (pos < limit)
            buffer.limit(pos);
        return buffer;
    }

    private static final class RedoLogTransactionKey {
        final long epoch;
        final long transactionId;

        RedoLogTransactionKey(long epoch, long transactionId) {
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
            if (!(obj instanceof RedoLogTransactionKey))
                return false;
            RedoLogTransactionKey other = (RedoLogTransactionKey) obj;
            return epoch == other.epoch && transactionId == other.transactionId;
        }
    }

    private void readRedoLogTransactions(Set<RedoLogTransactionKey> keys, Set<Long> transactionIds) {
        ByteBuffer log = readRedoLog();
        if (log == null)
            return;
        while (log.remaining() >= 4) {
            int len = log.getInt();
            if (len <= 0 || len > log.remaining())
                break;
            int end = log.position() + len;
            int type = log.get();
            try {
                switch (type) {
                case 2: // multi delete (legacy txid only)
                case 3: // multi insert (legacy txid only)
                case 5: // single delete with txid
                case 6: // single insert with txid
                    {
                        long txId = DataUtils.readVarLong(log);
                        keys.add(new RedoLogTransactionKey(0L, txId));
                        transactionIds.add(txId);
                    }
                    break;
                case 7: // single delete with (epoch, txid)
                case 8: // single insert with (epoch, txid)
                case 9: // multi delete with (epoch, txid)
                case 10: // multi insert with (epoch, txid)
                    {
                        long epoch = DataUtils.readVarLong(log);
                        long txId = DataUtils.readVarLong(log);
                        keys.add(new RedoLogTransactionKey(epoch, txId));
                        transactionIds.add(txId);
                    }
                    break;
                case 4: // legacy abort marker
                case 11: // abort marker with epoch
                    // abort marker不是有效已提交事务的redo记录，不能加入集合，
                    // 否则validateRedoLog会把失败事务误判成其他map已落盘。
                    break;
                default:
                    break;
                }
            } catch (Throwable t) {
                break;
            }
            log.position(end);
        }
    }

    void sync() {
        redoLogLock.lock();
        try {
            if (closed)
                throw DataUtils.newIllegalStateException(DataUtils.ERROR_CLOSED,
                        "This map is closed");
            if (lastWriteChunk != null) {
                lastWriteChunk.fileStorage.sync();
                lastWriteChunk = null;
            } else {
                Chunk c = chunkManager.getLastChunk();
                if (c != null)
                    c.fileStorage.sync();
            }
        } finally {
            redoLogLock.unlock();
        }
    }

    // 恢复时每个事务都要验证一次，原来每次都重新分配并扫描整个redo log，
    // 一个几十MB的log配上十万级的事务就是TB级的分配，恢复要几分钟。
    // 现在只解析一次，之后用集合判断。
    private Set<Long> redoLogTransactionIds;
    private Set<RedoLogTransactionKey> redoLogTransactionKeys;
    private Chunk redoLogTransactionIdsChunk;
    private boolean redoLogTransactionIdsValid;

    boolean validateRedoLog(long lastTransactionId) {
        return validateRedoLogInternal(0L, lastTransactionId, false);
    }

    /**
     * Epoch-aware validation used by multi-map redo recovery: a new run that
     * reuses a transaction id must not be told that another map already
     * persisted the transaction just because an old run's redo record has the
     * same numeric id.
     */
    public boolean validateRedoLog(long epoch, long lastTransactionId) {
        return validateRedoLogInternal(epoch, lastTransactionId, true);
    }

    private boolean validateRedoLogInternal(long epoch, long lastTransactionId,
            boolean matchEpoch) {
        redoLogLock.lock();
        try {
            Chunk c = chunkManager.getLastChunk();
            if (c != null && c.getLastTransactionId() >= lastTransactionId) {
                if (!matchEpoch)
                    return true;
                // epoch-aware：header里的lastTransactionId没有epoch信息，
                // 只有持久化的元数据确认该chunk的保存确实属于请求的epoch时才可信
                if (matchesPersistedRedoEpoch(c, epoch, lastTransactionId))
                    return true;
            }
            if (!redoLogTransactionIdsValid || redoLogTransactionIdsChunk != c) {
                Set<RedoLogTransactionKey> keys = new HashSet<>();
                Set<Long> ids = new HashSet<>();
                readRedoLogTransactions(keys, ids);
                redoLogTransactionKeys = keys;
                redoLogTransactionIds = ids;
                redoLogTransactionIdsChunk = c;
                redoLogTransactionIdsValid = true;
            }
            if (matchEpoch)
                return redoLogTransactionKeys
                        .contains(new RedoLogTransactionKey(epoch, lastTransactionId));
            return redoLogTransactionIds.contains(lastTransactionId);
        } finally {
            redoLogLock.unlock();
        }
    }

    private Map<Long, Long> getPersistedChunkEpochWatermarks() {
        Map<Long, Long> cached = persistedChunkEpochWatermarks;
        if (cached != null)
            return cached;
        Map<Long, Long> watermarks = new HashMap<>();
        if (mapBaseDir != null) {
            File[] files = new File(mapBaseDir).listFiles();
            if (files != null) {
                for (File f : files) {
                    if (!f.isFile())
                        continue;
                    String name = f.getName();
                    if (!name.startsWith("c_") || !name.endsWith(".db"))
                        continue;
                    FileStorage fs = null;
                    try {
                        fs = getFileStorage(name);
                        long[] header = Chunk.readHeaderRedoWatermark(fs);
                        if (header[1] >= 0) {
                            Long old = watermarks.get(header[1]);
                            if (old == null || header[0] > old)
                                watermarks.put(header[1], header[0]);
                        }
                    } catch (Throwable ignore) {
                    } finally {
                        if (fs != null) {
                            try {
                                fs.close();
                            } catch (Throwable ignore) {
                            }
                        }
                    }
                }
            }
        }
        persistedChunkEpochWatermarks = watermarks;
        return watermarks;
    }

    private boolean matchesPersistedRedoEpoch(Chunk c, long epoch, long lastTransactionId) {
        // legacy type2/3 redo记录没有epoch字段(epoch=0)，按旧行为信任chunk header
        if (epoch <= 0)
            return true;
        long headerEpoch = c.getLastRedoEpoch();
        if (headerEpoch >= 0) {
            if (headerEpoch == epoch)
                return true;
            // header写入的是最新保存的epoch；更早的chunk可能属于请求的epoch且仍覆盖该txid
            Long maxTx = getPersistedChunkEpochWatermarks().get(epoch);
            if (maxTx != null && maxTx >= lastTransactionId)
                return true;
            StorageMap.RedoEpochMeta meta = persistedRedoEpochMeta;
            if (meta != null) {
                Long metaMaxTx = meta.epochWatermarks.get(epoch);
                if (metaMaxTx != null && metaMaxTx >= lastTransactionId)
                    return true;
                if (meta.evictedEpochWatermark >= 0
                        && epoch <= meta.evictedEpochWatermark
                        && lastTransactionId <= meta.evictedMaxTransactionId)
                    return true;
            }
            return false;
        }
        // 旧格式chunk header没有epoch字段：有meta时用meta校验；meta缺失按旧行为信任header
        StorageMap.RedoEpochMeta meta = persistedRedoEpochMeta;
        if (meta == null && mapBaseDir != null) {
            meta = StorageMap.RedoEpochMeta.read(new File(mapBaseDir));
            persistedRedoEpochMeta = meta;
        }
        if (meta == null)
            return true;
        if (c.fileName != null && c.fileName.equals(meta.chunkFileName)
                && meta.lastRedoEpoch == epoch
                && meta.lastTransactionId >= c.getLastTransactionId())
            return true;
        Long metaMaxTx = meta.epochWatermarks.get(epoch);
        if (metaMaxTx != null && metaMaxTx >= lastTransactionId)
            return true;
        return meta.evictedEpochWatermark >= 0 && epoch <= meta.evictedEpochWatermark
                && lastTransactionId <= meta.evictedMaxTransactionId;
    }
}
