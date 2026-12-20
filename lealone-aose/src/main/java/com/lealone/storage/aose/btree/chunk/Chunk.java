/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.storage.aose.btree.chunk;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map.Entry;
import java.util.concurrent.ConcurrentHashMap;

import com.lealone.agent.SystemOutline;
import com.lealone.agent.SystemOutlineNode;
import com.lealone.common.util.DataUtils;
import com.lealone.db.DataBuffer;
import com.lealone.storage.FormatVersion;
import com.lealone.storage.aose.btree.BTreeMap;
import com.lealone.storage.aose.btree.BTreeStorage;
import com.lealone.storage.fs.FileStorage;

/**
 * A chunk of data, containing one or multiple pages.
 * <p>
 * Chunks are page aligned (each page is usually 4096 bytes).
 * There are at most 1 billion (2^30) chunks,
 * each chunk is at most 2 GB large.
 * 
 * @author H2 Group
 * @author zhh
 */
public class Chunk {
    /**
     * The block size (physical sector size) of the disk. The chunk header is
     * written twice, one copy in each block, to ensure it survives a crash.
     */
    private static final int BLOCK_SIZE = 4 * 1024;
    private static final int CHUNK_HEADER_SIZE = 2 * BLOCK_SIZE;

    // 追加模式下写新body前先写一个结束标记，避免写body后、更新header前崩溃时，
    // 恢复阶段把新body的字节当成redo log解析。
    public static final int REDO_LOG_END_MARKER = -1;
    public static final int REDO_LOG_END_MARKER_SIZE = 4;

    public static long getFilePos(int offset) {
        long filePos = offset + CHUNK_HEADER_SIZE;
        if (filePos < 0) {
            throw DataUtils.newIllegalStateException(DataUtils.ERROR_FILE_CORRUPT,
                    "Negative position {0}", filePos);
        }
        return filePos;
    }

    public static final int MAX_SIZE = Integer.MAX_VALUE - CHUNK_HEADER_SIZE;

    /**
     * The chunk id.
     */
    public final int id;

    /**
     * The position of the root page.
     */
    public long rootPagePos;

    /**
     * The total number of pages in this chunk.
     */
    public int pageCount;

    /**
     * The sum of the length of all pages.
     */
    public long sumOfPageLength;

    public long sumOfLivePageLength;

    public int pagePositionAndLengthOffset;
    // 会有多个线程读写，不能直接用HashMap
    public final ConcurrentHashMap<Long, Integer> pagePositionToLengthMap = new ConcurrentHashMap<>();

    public FileStorage fileStorage;
    public String fileName;
    public long mapSize;
    public Long mapMaxKey; // 从FORMAT_VERSION=2时新增
    public int formatVersion = FormatVersion.FORMAT_VERSION;

    private int removedPageOffset;
    private int removedPageCount;
    private HashSet<Long> removedPages;

    public Chunk(int id) {
        this.id = id;
    }

    public boolean isNewFormatVersion() {
        return formatVersion >= 2;
    }

    public int getPageLength(long pagePosition) {
        Integer length = pagePositionToLengthMap.get(pagePosition);
        if (length == null) {
            throw DataUtils.newIllegalStateException(DataUtils.ERROR_FILE_CORRUPT,
                    "File corrupted in chunk {0}, not found page {1}", fileStorage.getFileName(),
                    pagePosition);
        }
        return length.intValue();
    }

    /**
     * Calculate the fill rate in %. 
     * <p>
     * 0 means empty, 100 means full.
     *
     * @return the fill rate
     */
    int getFillRate() {
        if (sumOfLivePageLength <= 0) {
            return 0;
        } else if (sumOfLivePageLength == sumOfPageLength) {
            return 100;
        }
        return 1 + (int) (98 * sumOfLivePageLength / sumOfPageLength);
    }

    @Override
    public int hashCode() {
        return id;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Chunk && ((Chunk) o).id == id;
    }

    @Override
    public String toString() {
        return asStringBuilder().toString();
    }

    // 追加模式下真正写body的位置比当前文件末尾多一个标记的长度；
    // 页面offset和checkValue都按这个基准计算，写完后重置为0。
    private int writeOffsetDelta;

    public void setWriteOffsetDelta(int writeOffsetDelta) {
        this.writeOffsetDelta = writeOffsetDelta;
    }

    public int getOffset() {
        long size = size() + writeOffsetDelta;
        if (size <= CHUNK_HEADER_SIZE)
            return 0;
        long offset = size - CHUNK_HEADER_SIZE;
        // chunk的文件长度还包括页面位置表等，可能超过2G，不能直接强转成int
        if (offset > Integer.MAX_VALUE)
            throw DataUtils.newIllegalStateException(DataUtils.ERROR_WRITING_FAILED,
                    "Chunk too large, max size: {0}, current size: {1}", Integer.MAX_VALUE, size);
        return (int) offset;
    }

    private void readPagePositions() {
        if (!pagePositionToLengthMap.isEmpty())
            return;
        ByteBuffer buff = fileStorage.readFully(getFilePos(pagePositionAndLengthOffset),
                pageCount * 8 + pageCount * 4);
        for (int i = 0; i < pageCount; i++) {
            long position = buff.getLong();
            int length = buff.getInt();
            pagePositionToLengthMap.put(position, length);
        }
    }

    private void writePagePositions(DataBuffer buff) {
        pagePositionAndLengthOffset = getOffset() + buff.position();
        for (Entry<Long, Integer> e : pagePositionToLengthMap.entrySet()) {
            buff.putLong(e.getKey()).putInt(e.getValue());
        }
    }

    public HashSet<Long> getRemovedPages() {
        if (removedPages == null) {
            removedPages = new HashSet<>(removedPageCount);
            if (removedPageCount > 0) {
                ByteBuffer buff = fileStorage.readFully(getFilePos(removedPageOffset),
                        removedPageCount * 8);
                for (int i = 0; i < removedPageCount; i++) {
                    removedPages.add(buff.getLong());
                }
            }
        }
        return removedPages;
    }

    private void writeRemovedPages(DataBuffer buff, ChunkManager chunkManager) {
        // 使用老的removedPageOffset读
        HashSet<Long> oldRemovedPages = getRemovedPages();
        HashSet<Long> newRemovedPages = new HashSet<>(chunkManager.getRemovedPages());
        // 更新removedPageOffset
        removedPageOffset = getOffset() + buff.position();
        removedPageCount = oldRemovedPages.size() + newRemovedPages.size();
        for (long pos : oldRemovedPages) {
            buff.putLong(pos);
        }
        for (long pos : newRemovedPages) {
            buff.putLong(pos);
        }
    }

    public void read(BTreeStorage btreeStorage) {
        if (fileStorage == null) {
            fileName = btreeStorage.getChunkManager().getChunkFileName(id);
            fileStorage = btreeStorage.getFileStorage(fileName);
        }
        readHeader();
        readPagePositions();
    }

    private void readHeader() {
        boolean ok = false;
        ByteBuffer chunkHeaderBlocks = fileStorage.readFully(0, CHUNK_HEADER_SIZE);
        byte[] buff = new byte[BLOCK_SIZE];
        for (int i = 0; i <= BLOCK_SIZE; i += BLOCK_SIZE) {
            chunkHeaderBlocks.get(buff);
            try {
                String s = new String(buff, 0, BLOCK_SIZE, DataUtils.LATIN).trim();
                HashMap<String, String> m = DataUtils.parseMap(s);
                int blockSize = DataUtils.readHexInt(m, "blockSize", BLOCK_SIZE);
                if (blockSize != BLOCK_SIZE) {
                    throw DataUtils.newIllegalStateException(DataUtils.ERROR_UNSUPPORTED_FORMAT,
                            "Block size {0} is currently not supported", blockSize);
                }
                int check = DataUtils.readHexInt(m, "fletcher", 0);
                m.remove("fletcher");
                s = s.substring(0, s.lastIndexOf("fletcher") - 1);
                byte[] bytes = s.getBytes(DataUtils.LATIN);
                int checksum = DataUtils.getFletcher32(bytes, bytes.length);
                if (check != checksum) {
                    continue;
                }
                parseMap(m);
                ok = true;
                break;
            } catch (Exception e) {
                continue;
            }
        }
        if (!ok) {
            throw DataUtils.newIllegalStateException(DataUtils.ERROR_FILE_CORRUPT,
                    "Chunk header is corrupt: {0}", fileStorage);
        }
    }

    private void writeHeader() {
        StringBuilder buff = asStringBuilder();
        byte[] bytes = buff.toString().getBytes(DataUtils.LATIN);
        int checksum = DataUtils.getFletcher32(bytes, bytes.length);
        DataUtils.appendMap(buff, "fletcher", checksum);
        buff.append("\n");
        bytes = buff.toString().getBytes(DataUtils.LATIN);
        ByteBuffer header = ByteBuffer.allocate(CHUNK_HEADER_SIZE);
        header.put(bytes);
        header.position(BLOCK_SIZE);
        header.put(bytes);
        header.rewind();
        fileStorage.writeFully(0, header);
    }

    private void parseMap(HashMap<String, String> map) {
        // int id = DataUtils.readHexInt(map, "id", 0);
        rootPagePos = DataUtils.readHexLong(map, "rootPagePos", 0);

        pageCount = DataUtils.readHexInt(map, "pageCount", 0);
        sumOfPageLength = DataUtils.readHexLong(map, "sumOfPageLength", 0);

        pagePositionAndLengthOffset = DataUtils.readHexInt(map, "pagePositionAndLengthOffset", 0);

        mapSize = DataUtils.readHexLong(map, "mapSize", 0);
        if (map.containsKey("mapMaxKey"))
            mapMaxKey = DataUtils.readHexLong(map, "mapMaxKey", 0);

        int format = DataUtils.readHexInt(map, "format", FormatVersion.FORMAT_VERSION);
        if (format > FormatVersion.FORMAT_VERSION) {
            throw DataUtils.newIllegalStateException(DataUtils.ERROR_UNSUPPORTED_FORMAT,
                    "The chunk format {0} is larger than the supported format {1}", format,
                    FormatVersion.FORMAT_VERSION);
        }
        formatVersion = format;

        removedPageOffset = DataUtils.readHexInt(map, "removedPageOffset", 0);
        removedPageCount = DataUtils.readHexInt(map, "removedPageCount", 0);

        lastTransactionId = DataUtils.readHexLong(map, "lastTransactionId", -1);
        lastRedoEpoch = DataUtils.readHexLong(map, "lastRedoEpoch", -1);
        lastRedoLogPos = DataUtils.readHexLong(map, "lastRedoLogPos", -1);
        lastUnusedChunk = map.get("lastUnusedChunk");
    }

    private StringBuilder asStringBuilder() {
        StringBuilder buff = new StringBuilder();

        DataUtils.appendMap(buff, "id", id);
        DataUtils.appendMap(buff, "rootPagePos", rootPagePos);

        DataUtils.appendMap(buff, "pageCount", pageCount);
        DataUtils.appendMap(buff, "sumOfPageLength", sumOfPageLength);

        DataUtils.appendMap(buff, "pagePositionAndLengthOffset", pagePositionAndLengthOffset);

        DataUtils.appendMap(buff, "blockSize", BLOCK_SIZE);
        DataUtils.appendMap(buff, "mapSize", mapSize);
        DataUtils.appendMap(buff, "mapMaxKey", mapMaxKey);
        DataUtils.appendMap(buff, "format", formatVersion);

        DataUtils.appendMap(buff, "removedPageOffset", removedPageOffset);
        DataUtils.appendMap(buff, "removedPageCount", removedPageCount);

        DataUtils.appendMap(buff, "lastTransactionId", lastTransactionId);
        DataUtils.appendMap(buff, "lastRedoEpoch", lastRedoEpoch);
        DataUtils.appendMap(buff, "lastRedoLogPos", lastRedoLogPos);
        if (lastUnusedChunk != null)
            DataUtils.appendMap(buff, "lastUnusedChunk", lastUnusedChunk);
        return buff;
    }

    /**
     * 读取chunk header里的(lastTransactionId, lastRedoEpoch)，用于不加载完整chunk
     * 的恢复/水位扫描。返回{-1,-1}表示header损坏或旧格式没有epoch字段。
     */
    public static long[] readHeaderRedoWatermark(FileStorage fileStorage) {
        try {
            ByteBuffer chunkHeaderBlocks = fileStorage.readFully(0, CHUNK_HEADER_SIZE);
            byte[] buff = new byte[BLOCK_SIZE];
            for (int i = 0; i <= BLOCK_SIZE; i += BLOCK_SIZE) {
                chunkHeaderBlocks.get(buff);
                try {
                    String s = new String(buff, 0, BLOCK_SIZE, DataUtils.LATIN).trim();
                    HashMap<String, String> m = DataUtils.parseMap(s);
                    int blockSize = DataUtils.readHexInt(m, "blockSize", BLOCK_SIZE);
                    if (blockSize != BLOCK_SIZE)
                        continue;
                    int check = DataUtils.readHexInt(m, "fletcher", 0);
                    m.remove("fletcher");
                    s = s.substring(0, s.lastIndexOf("fletcher") - 1);
                    byte[] bytes = s.getBytes(DataUtils.LATIN);
                    int checksum = DataUtils.getFletcher32(bytes, bytes.length);
                    if (check != checksum)
                        continue;
                    long lastTransactionId = DataUtils.readHexLong(m, "lastTransactionId", -1);
                    long lastRedoEpoch = DataUtils.readHexLong(m, "lastRedoEpoch", -1);
                    return new long[] { lastTransactionId, lastRedoEpoch };
                } catch (Exception e) {
                    continue;
                }
            }
        } catch (Throwable ignore) {
        }
        return new long[] { -1, -1 };
    }

    // 调用者已经确保线程安全，所以与write相关的方法不需要加synchronized
    public void write(DataBuffer body, ChunkManager chunkManager, boolean appendMode) {
        writePagePositions(body);
        writeRemovedPages(body, chunkManager);

        // 先写body，最后写chunk header，如果中间崩溃，header里也不会出现指向未写完内容的root page。
        // 追加模式下body之前先写一个结束标记(负长度)，读取redo log时遇到它即停止，
        // 因此即使在这里崩溃也不会把后面未提交的body当成redo log记录。
        long bodyPos;
        if (appendMode) {
            long oldSize = size();
            int markerSize = REDO_LOG_END_MARKER_SIZE;
            bodyPos = oldSize + markerSize;
            ByteBuffer marker = ByteBuffer.allocate(markerSize);
            marker.putInt(REDO_LOG_END_MARKER);
            marker.flip();
            fileStorage.writeFully(oldSize, marker);
        } else {
            bodyPos = CHUNK_HEADER_SIZE;
        }
        fileStorage.writeFully(bodyPos, body.getAndFlipBuffer());
        writeHeader();
        writeOffsetDelta = 0;
        fileStorage.sync();
    }

    // 这个方法未调用sync，上层调用者需要额外按需调用sync
    public void writeRedoLog(ByteBuffer log) {
        SystemOutline.createNode(SystemOutlineNode.writeRedoLog);
        long pos = size();
        if (pos == 0) { // 第一次写RedoLog时还是空chunk，先写chunk头
            writeHeader();
            pos = CHUNK_HEADER_SIZE;
        }
        fileStorage.writeFully(pos, log);
    }

    public int getRedoLogSize() {
        long pos = getRedoLogPos();
        return (int) (size() - pos);
    }

    public long getRedoLogPos() {
        return getFilePos(removedPageOffset + removedPageCount * 8);
    }

    public long size() {
        if (fileStorage == null)
            return 0;
        else
            return fileStorage.size();
    }

    public void removeRedoLogAndRemovedPages(BTreeMap<?, ?> map) {
        long pos = getFilePos(removedPageOffset);
        // 只有redo log的chunk可以直接删除
        if (pos == CHUNK_HEADER_SIZE) {
            map.getBTreeStorage().getChunkManager().removeUnusedChunk(this);
            return;
        }
        long len = size() - pos;
        if (len != 0) {
            fileStorage.truncate(pos);
            fileStorage.sync();
        }
    }

    public boolean isOnlyRedoLog() {
        return getFilePos(removedPageOffset) == CHUNK_HEADER_SIZE;
    }

    private long lastTransactionId = -1;

    public long getLastTransactionId() {
        return lastTransactionId;
    }

    public void setLastTransactionId(long lastTransactionId) {
        this.lastTransactionId = lastTransactionId;
    }

    // 新格式chunk header原子记录保存时的redo epoch；旧格式header没有该字段时为-1
    private long lastRedoEpoch = -1;

    public long getLastRedoEpoch() {
        return lastRedoEpoch;
    }

    public void setLastRedoEpoch(long lastRedoEpoch) {
        this.lastRedoEpoch = lastRedoEpoch;
    }

    private long lastRedoLogPos = -1;

    public long getLastRedoLogPos() {
        return lastRedoLogPos;
    }

    public void setLastRedoLogPos(long lastRedoLogPos) {
        this.lastRedoLogPos = lastRedoLogPos;
    }

    private String lastUnusedChunk;

    public String getLastUnusedChunk() {
        return lastUnusedChunk;
    }

    public void setLastUnusedChunk(String lastUnusedChunk) {
        this.lastUnusedChunk = lastUnusedChunk;
    }
}
