/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.storage;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.lealone.common.exceptions.DbException;
import com.lealone.common.util.DataUtils;
import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.async.Future;
import com.lealone.db.lock.Lockable;
import com.lealone.db.session.InternalSession;
import com.lealone.storage.page.PageKey;
import com.lealone.storage.type.StorageDataType;

public interface StorageMap<K, V> {

    /**
     * Get the map name.
     *
     * @return the name
     */
    String getName();

    /**
     * Get the key type.
     *
     * @return the key type
     */
    StorageDataType getKeyType();

    /**
     * Get the value type.
     *
     * @return the value type
     */
    StorageDataType getValueType();

    /**
     * Get the storage.
     *
     * @return the storage
     */
    Storage getStorage();

    /**
     * Get a value.
     *
     * @param key the key
     * @return the value, or null if not found
     */
    V get(K key);

    default V get(K key, int[] columnIndexes) {
        return null;
    }

    /**
     * Add or replace a key-value pair.
     *
     * @param key the key (may not be null)
     * @param value the value (may not be null)
     * @return the old value if the key existed, or null otherwise
     */
    V put(K key, V value);

    /**
     * Add a key-value pair if it does not yet exist.
     *
     * @param key the key (may not be null)
     * @param value the new value
     * @return the old value if the key existed, or null otherwise
     */
    V putIfAbsent(K key, V value);

    /**
     * Remove a key-value pair, if the key exists.
     *
     * @param key the key (may not be null)
     * @return the old value if the key existed, or null otherwise
     */
    V remove(K key);

    K append(V value);

    void setMaxKey(K key);

    long getAndAddKey(long delta);

    /**
     * Get the first key, or null if the map is empty.
     *
     * @return the first key, or null
     */
    K firstKey();

    /**
     * Get the last key, or null if the map is empty.
     *
     * @return the last key, or null
     */
    K lastKey();

    /**
     * Get the largest key that is smaller than the given key, or null if no such key exists.
     *
     * @param key the key
     * @return the result
     */
    K lowerKey(K key);

    /**
     * Get the largest key that is smaller or equal to this key.
     *
     * @param key the key
     * @return the result
     */
    K floorKey(K key);

    /**
     * Get the smallest key that is larger than the given key, or null if no such key exists.
     *
     * @param key the key
     * @return the result
     */
    K higherKey(K key);

    /**
     * Get the smallest key that is larger or equal to this key.
     *
     * @param key the key
     * @return the result
     */
    K ceilingKey(K key);

    /**
     * Get the number of entries.
     *
     * @return the number of entries
     */
    long size();

    default void decrementSize() {
    }

    /**
     * Whether the map contains the key.
     *
     * @param key the key
     * @return true if the map contains an entry for this key
     */
    boolean containsKey(K key);

    /**
     * Whether the map is empty.
     *
     * @return true if the map is empty
     */
    boolean isEmpty();

    /**
     * Whether this is in-memory map, meaning that changes are not persisted.
     * 
     * @return whether this map is in-memory
     */
    boolean isInMemory();

    /**
     * Get a cursor to iterate over a number of keys and values.
     *
     * @param from the first key to return
     * @return the cursor
     */
    default StorageMapCursor<K, V> cursor(K from) {
        return cursor(CursorParameters.create(from));
    }

    default StorageMapCursor<K, V> cursor() {
        return cursor(CursorParameters.create(null));
    }

    StorageMapCursor<K, V> cursor(CursorParameters<K> parameters);

    /**
     * Remove all entries.
     */
    void clear();

    /**
     * Remove map.
     */
    void remove();

    /**
     * Whether the map is closed.
     *
     * @return true if the map is closed
     */
    boolean isClosed();

    /**
     * Close the map. Accessing the data is still possible (to allow concurrent reads),
     * but it is marked as closed.
     */
    void close();

    /**
     * Save the map data to disk.
     */
    void save();

    default void save(long dirtyMemory) {
    }

    // 关闭数据库时必须落盘：跳过"有没有脏页"的判据，避免并发save把页标干净后关闭时不再保存
    default void saveForClosing(long dirtyMemory) {
        save(dirtyMemory);
    }

    default void repair() {
    }

    default long getDiskSpaceUsed() {
        return 0;
    }

    default long getMemorySpaceUsed() {
        return 0;
    }

    default boolean hasUnsavedChanges() {
        return false;
    }

    default void gc() {
    }

    default void fullGc() {
    }

    default long collectDirtyMemory() {
        return 0;
    }

    default int getCacheSize() {
        return Constants.DEFAULT_CACHE_SIZE * 1024 * 1024;
    }

    //////////////////// 以下是异步API， 默认用同步API实现 ////////////////////////////////

    default void get(K key, AsyncResultHandler<V> handler) {
        V v = get(key);
        handleAsyncResult(handler, v);
    }

    default Future<Object> get(InternalSession session, K key) {
        Object v = get(key);
        return Future.succeededFuture(v);
    }

    default void put(K key, V value, AsyncResultHandler<V> handler) {
        V v = put(key, value);
        handleAsyncResult(handler, v);
    }

    default void put(InternalSession session, K key, V value, AsyncResultHandler<V> handler) {
        put(key, value, handler);
    }

    default void putIfAbsent(K key, V value, AsyncResultHandler<V> handler) {
        V v = putIfAbsent(key, value);
        handleAsyncResult(handler, v);
    }

    default void putIfAbsent(InternalSession session, K key, V value, AsyncResultHandler<V> handler) {
        putIfAbsent(key, value, handler);
    }

    default void append(V value, AsyncResultHandler<K> handler) {
        K k = append(value);
        handleAsyncResult(handler, k);
    }

    default void append(InternalSession session, V value, AsyncResultHandler<K> handler) {
        append(value, handler);
    }

    default void remove(K key, AsyncResultHandler<V> handler) {
        V v = remove(key);
        handleAsyncResult(handler, v);
    }

    default void remove(InternalSession session, K key, AsyncResultHandler<V> handler) {
        remove(key, handler);
    }

    static <R> void handleAsyncResult(AsyncResultHandler<R> handler, R result) {
        handler.handleResult(result);
    }

    default ConcurrentHashMap<Lockable, Object> getOldValueCache() {
        return null;
    }

    //////////////////// 以下是RedoLog相关API ////////////////////////////////

    default boolean writeRedoLog(ByteBuffer log) {
        return false;
    }

    default ByteBuffer readRedoLog() {
        return null;
    }

    default boolean sync() {
        return false;
    }

    default int getRedoLogServiceIndex() {
        return -1;
    }

    default void setRedoLogServiceIndex(int index) {
    }

    default RedoLogBuffer getRedoLogBuffer() {
        return null;
    }

    default void setRedoLogBuffer(RedoLogBuffer redoLogBuffer) {
    }

    default long getLastTransactionId() {
        return -1;
    }

    default void setLastTransactionId(long lastTransactionId) {
    }

    default long getLastRedoEpoch() {
        return 0;
    }

    default void setLastRedoEpoch(long lastRedoEpoch) {
    }

    default boolean validateRedoLog(long lastTransactionId) {
        return true;
    }

    // 以原子方式持久化(chunkFileName, lastTransactionId, lastRedoEpoch)三元组。
    // chunk header本身也会原子写入lastRedoEpoch(与lastTransactionId/Fletcher一起)，
    // 这个元数据保留给旧chunk格式/水位扫描兼容使用。
    String REDO_EPOCH_META_FILE = "redo_epoch.meta";
    String REDO_ABORT_SIDECAR_FILE = "redo_abort.markers";

    final class RedoEpochMeta {
        public final String chunkFileName;
        public final long lastTransactionId;
        public final long lastRedoEpoch;
        // 这张map历史保存覆盖过的(epoch -> maxTransactionId)区间，避免以后再次
        // 保存到新epoch后，针对旧epoch/旧chunk已删除的校验被fail-closed误判
        public final Map<Long, Long> epochWatermarks;
        // 被数量上限合并/淘汰的更早epoch覆盖范围；用于仍引用旧epoch的其他
        // map redo tail校验，避免历史条目淘汰后把已持久化事务误判为无效。
        public final long evictedEpochWatermark;
        public final long evictedMaxTransactionId;

        public RedoEpochMeta(String chunkFileName, long lastTransactionId,
                long lastRedoEpoch) {
            this(chunkFileName, lastTransactionId, lastRedoEpoch,
                    defaultEpochWatermarks(lastRedoEpoch, lastTransactionId), -1, -1);
        }

        public RedoEpochMeta(String chunkFileName, long lastTransactionId,
                long lastRedoEpoch, Map<Long, Long> epochWatermarks) {
            this(chunkFileName, lastTransactionId, lastRedoEpoch, epochWatermarks, -1, -1);
        }

        public RedoEpochMeta(String chunkFileName, long lastTransactionId,
                long lastRedoEpoch, Map<Long, Long> epochWatermarks,
                long evictedEpochWatermark, long evictedMaxTransactionId) {
            this.chunkFileName = chunkFileName;
            this.lastTransactionId = lastTransactionId;
            this.lastRedoEpoch = lastRedoEpoch;
            this.epochWatermarks = epochWatermarks == null ? Collections.emptyMap()
                    : Collections.unmodifiableMap(new HashMap<>(epochWatermarks));
            this.evictedEpochWatermark = evictedEpochWatermark;
            this.evictedMaxTransactionId = evictedMaxTransactionId;
        }

        private static Map<Long, Long> defaultEpochWatermarks(long lastRedoEpoch,
                long lastTransactionId) {
            if (lastRedoEpoch < 0 || lastTransactionId < 0)
                return Collections.emptyMap();
            Map<Long, Long> epochs = new HashMap<>();
            epochs.put(lastRedoEpoch, lastTransactionId);
            return epochs;
        }

        public static RedoEpochMeta read(File mapDir) {
            if (mapDir == null)
                return null;
            File file = new File(mapDir, REDO_EPOCH_META_FILE);
            if (!file.isFile() || file.length() == 0)
                return null;
            String chunk = null;
            long txId = -1;
            long epoch = -1;
            boolean hasTx = false;
            boolean hasEpoch = false;
            long evictedEpoch = -1;
            long evictedMaxTx = -1;
            Map<Long, Long> epochs = new HashMap<>();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    new FileInputStream(file), StandardCharsets.US_ASCII))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    line = line.trim();
                    int sep = line.indexOf('=');
                    if (sep <= 0)
                        continue;
                    String key = line.substring(0, sep).trim();
                    String value = line.substring(sep + 1).trim();
                    if ("chunk".equals(key)) {
                        chunk = value;
                    } else if ("transactionId".equals(key)) {
                        try {
                            txId = Long.parseLong(value);
                            hasTx = true;
                        } catch (NumberFormatException ignore) {
                        }
                    } else if ("lastRedoEpoch".equals(key)) {
                        try {
                            epoch = Long.parseLong(value);
                            hasEpoch = true;
                        } catch (NumberFormatException ignore) {
                        }
                    } else if ("epochs".equals(key)) {
                        for (String entry : value.split(",")) {
                            int colon = entry.indexOf(':');
                            if (colon <= 0)
                                continue;
                            try {
                                long e = Long.parseLong(entry.substring(0, colon).trim());
                                long t = Long.parseLong(entry.substring(colon + 1).trim());
                                mergeEpochWatermark(epochs, e, t);
                            } catch (NumberFormatException ignore) {
                            }
                        }
                    } else if ("evicted".equals(key)) {
                        int colon = value.indexOf(':');
                        if (colon > 0) {
                            try {
                                evictedEpoch = Long.parseLong(value.substring(0, colon).trim());
                                evictedMaxTx = Long
                                        .parseLong(value.substring(colon + 1).trim());
                            } catch (NumberFormatException ignore) {
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                return null;
            }
            if (chunk == null || !hasTx || !hasEpoch)
                return null;
            mergeEpochWatermark(epochs, epoch, txId);
            return new RedoEpochMeta(chunk, txId, epoch, epochs, evictedEpoch, evictedMaxTx);
        }

        public static void write(File mapDir, String chunkFileName, long lastTransactionId,
                long lastRedoEpoch) throws IOException {
            write(mapDir, chunkFileName, lastTransactionId, lastRedoEpoch,
                    defaultEpochWatermarks(lastRedoEpoch, lastTransactionId));
        }

        public static void write(File mapDir, String chunkFileName, long lastTransactionId,
                long lastRedoEpoch, Map<Long, Long> epochWatermarks) throws IOException {
            write(mapDir, chunkFileName, lastTransactionId, lastRedoEpoch, epochWatermarks, -1,
                    -1);
        }

        public static void write(File mapDir, String chunkFileName, long lastTransactionId,
                long lastRedoEpoch, Map<Long, Long> epochWatermarks, long evictedEpochWatermark,
                long evictedMaxTransactionId) throws IOException {
            if (mapDir == null || chunkFileName == null)
                return;
            if (!mapDir.exists() && !mapDir.mkdirs() && !mapDir.isDirectory())
                throw new IOException("Failed to create map dir: " + mapDir);
            Path dir = mapDir.toPath();
            Path tmp = Files.createTempFile(dir, REDO_EPOCH_META_FILE + ".", ".tmp");
            try {
                StringBuilder content = new StringBuilder();
                content.append("chunk=").append(chunkFileName).append('\n');
                content.append("transactionId=").append(lastTransactionId).append('\n');
                content.append("lastRedoEpoch=").append(lastRedoEpoch).append('\n');
                Map<Long, Long> merged = new HashMap<>();
                if (epochWatermarks != null)
                    merged.putAll(epochWatermarks);
                mergeEpochWatermark(merged, lastRedoEpoch, lastTransactionId);
                if (!merged.isEmpty()) {
                    content.append("epochs=");
                    boolean first = true;
                    java.util.List<Long> sorted = new java.util.ArrayList<>(merged.keySet());
                    Collections.sort(sorted);
                    for (Long e : sorted) {
                        if (!first)
                            content.append(',');
                        content.append(e).append(':').append(merged.get(e));
                        first = false;
                    }
                    content.append('\n');
                }
                if (evictedEpochWatermark >= 0 && evictedMaxTransactionId >= 0) {
                    content.append("evicted=").append(evictedEpochWatermark).append(':')
                            .append(evictedMaxTransactionId).append('\n');
                }
                try (RandomAccessFile raf = new RandomAccessFile(tmp.toFile(), "rw")) {
                    raf.setLength(0);
                    raf.write(content.toString().getBytes(StandardCharsets.US_ASCII));
                    raf.getFD().sync();
                }
                Path target = dir.resolve(REDO_EPOCH_META_FILE);
                try {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
                syncDirectory(mapDir);
            } finally {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignore) {
                }
            }
        }

        private static void mergeEpochWatermark(Map<Long, Long> epochs, long epoch, long txId) {
            if (epoch < 0 || txId < 0)
                return;
            Long old = epochs.get(epoch);
            if (old == null || txId > old)
                epochs.put(epoch, txId);
        }

        private static void syncDirectory(File dir) {
            if (dir == null)
                return;
            try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel
                    .open(dir.toPath(), java.nio.file.StandardOpenOption.READ)) {
                channel.force(true);
            } catch (Throwable ignore) {
            }
        }
    }

    // 只有一个线程访问
    public static class RedoLogBuffer {

        private final StorageMap<?, ?> map;
        private DataBuffer log;
        private long lastSyncedAt = System.currentTimeMillis();

        public RedoLogBuffer(StorageMap<?, ?> map) {
            this.map = map;
        }

        public StorageMap<?, ?> getMap() {
            return map;
        }

        public DataBuffer getLog() {
            if (log == null)
                log = DataBuffer.createDirect();
            return log;
        }

        public void sync() {
            if (!map.sync())
                throw DataUtils.newIllegalStateException(DataUtils.ERROR_CLOSED,
                        "Redo log was not synced for map {0}", map.getName());
            lastSyncedAt = System.currentTimeMillis();
        }

        public int writeRedoLog() {
            if (log == null || log.length() == 0)
                return 0;
            ByteBuffer buffer = log.getAndFlipBuffer();
            int length = buffer.limit();
            boolean written;
            try {
                written = map.writeRedoLog(buffer);
            } catch (Throwable t) {
                // 未写出时不能保留flip后的position=0状态，否则后续log.length()==0会
                // 把缓冲区当成空的；清空并让调用方处理失败/fallback
                log.clear();
                throw t;
            }
            if (!written) {
                log.clear();
                throw DataUtils.newIllegalStateException(DataUtils.ERROR_CLOSED,
                        "Redo log was not written for map {0}", map.getName());
            }
            log.clear();
            return length;
        }

        public void clearIdleBuffer(long now, long maxIdleTime) {
            if (log != null && lastSyncedAt + maxIdleTime < now) {
                log = null;
            }
        }
    }

    default Map<List<String>, List<PageKey>> getNodeToPageKeyMap(K from, K to) {
        throw DbException.getUnsupportedException("getNodeToPageKeyMap");
    }
}
