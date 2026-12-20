/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.storage.fs;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;

import com.lealone.common.compress.CompressTool;
import com.lealone.common.exceptions.DbException;
import com.lealone.common.logging.Logger;
import com.lealone.common.logging.LoggerFactory;
import com.lealone.common.util.DataUtils;
import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.DataHandler;

/**
 * An input stream that is backed by a file storage.
 */
public class FileStorageInputStream extends InputStream {

    private static final Logger logger = LoggerFactory.getLogger(FileStorageInputStream.class);
    // 单个block解压后的大小上限，避免损坏文件/错误密码解出的垃圾长度导致巨大内存分配
    private static final int MAX_BLOCK_SIZE = 16 * 1024 * 1024;

    private FileStorage fileStorage;
    private final boolean alwaysClose;
    private final CompressTool compress;
    private final DataBuffer page;
    private final boolean raw;
    private int remainingInBuffer;
    private boolean endOfFile;
    // raw模式用自己的读位置，不依赖也不改变FileStorage的共享文件指针
    private long rawPos;

    public FileStorageInputStream(FileStorage fileStorage, DataHandler handler, boolean compression,
            boolean alwaysClose) {
        this(fileStorage, handler, compression, alwaysClose, false);
    }

    public FileStorageInputStream(FileStorage fileStorage, DataHandler handler, boolean compression,
            boolean alwaysClose, boolean raw) {
        this(fileStorage, handler, compression, alwaysClose, raw, 0);
    }

    public FileStorageInputStream(FileStorage fileStorage, DataHandler handler, boolean compression,
            boolean alwaysClose, boolean raw, long rawPos) {
        this.fileStorage = fileStorage;
        this.rawPos = rawPos;
        this.alwaysClose = alwaysClose;
        this.raw = raw;
        if (compression) {
            compress = CompressTool.getInstance();
        } else {
            compress = null;
        }
        int capacity = raw ? Constants.IO_BUFFER_SIZE : Constants.FILE_BLOCK_SIZE;
        page = DataBuffer.create(handler, capacity, false); // 不能用direct byte buffer
        try {
            fillBuffer();
        } catch (IOException e) {
            throw DbException.convertIOException(e, fileStorage.getFileName());
        }
    }

    @Override
    public int available() {
        return remainingInBuffer <= 0 ? 0 : remainingInBuffer;
    }

    @Override
    public int read() throws IOException {
        fillBuffer();
        if (endOfFile) {
            return -1;
        }
        int i = page.readByte() & 0xff;
        remainingInBuffer--;
        return i;
    }

    @Override
    public int read(byte[] buff) throws IOException {
        return read(buff, 0, buff.length);
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        if (len == 0) {
            return 0;
        }
        int read = 0;
        while (len > 0) {
            int r = readBlock(b, off, len);
            if (r < 0) {
                break;
            }
            read += r;
            off += r;
            len -= r;
        }
        return read == 0 ? -1 : read;
    }

    private int readBlock(byte[] buff, int off, int len) throws IOException {
        fillBuffer();
        if (endOfFile) {
            return -1;
        }
        int l = Math.min(remainingInBuffer, len);
        page.read(buff, off, l);
        remainingInBuffer -= l;
        return l;
    }

    private void fillBuffer() throws IOException {
        if (remainingInBuffer > 0 || endOfFile) {
            return;
        }
        page.reset();
        if (raw) {
            long length = fileStorage.length();
            remainingInBuffer = (int) Math.min(length - rawPos, Constants.IO_BUFFER_SIZE);
            if (remainingInBuffer <= 0) {
                endOfFile = true;
            } else {
                // 按绝对位置读，不影响FileStorage里存储引擎正在用的文件指针
                ByteBuffer buff = ByteBuffer.wrap(page.getBytes(), 0, remainingInBuffer);
                fileStorage.readFully(rawPos, remainingInBuffer, buff);
                rawPos += remainingInBuffer;
            }
            return;
        }
        fileStorage.openFile();
        if (fileStorage.length() == fileStorage.getFilePointer()) {
            close();
            return;
        }
        fileStorage.readFully(page.getBytes(), 0, Constants.FILE_BLOCK_SIZE);
        page.reset();
        remainingInBuffer = page.getInt();
        // 块长度必须落在文件范围内，否则是文件损坏或者加密文件的密码不对(块头是解出来的垃圾数据)，
        // 不能按这个垃圾长度去分配内存，那样会抛OutOfMemoryError，整个数据库都会被强行关闭
        long available = fileStorage.length() - fileStorage.getFilePointer()
                + Constants.FILE_BLOCK_SIZE;
        if (remainingInBuffer < 0 || remainingInBuffer > available
                || remainingInBuffer > MAX_BLOCK_SIZE) {
            // 块长度落在文件范围外: 文件损坏, 或者加密文件的密码不对(块头解出来是垃圾)。
            // 这里仍然按"读到末尾"处理(调用方 RUNSCRIPT 有自己的密码标记校验, 会报明确的加密错误;
            // 其它调用方拿到短读也不会崩), 但不能一声不响: 数据被截断必须留痕, 否则
            // LOB 损坏会被当成正常读完, 事后完全查不出来。
            logger.warn("Block length {} is out of range (available: {}), file: {}, treat as end of file",
                    remainingInBuffer, available, fileStorage.getFileName());
            close();
            return;
        }
        page.checkCapacity(remainingInBuffer);
        // get the length to rea
        if (compress != null) {
            page.checkCapacity(DataBuffer.LENGTH_INT);
            page.getInt();
        }
        page.setPos(page.length() + remainingInBuffer);
        page.fillAligned();
        int len = page.length() - Constants.FILE_BLOCK_SIZE;
        page.reset();
        page.getInt();
        fileStorage.readFully(page.getBytes(), Constants.FILE_BLOCK_SIZE, len);
        page.reset();
        page.getInt();
        if (compress != null) {
            int uncompressed = page.getInt();
            if (uncompressed < 0 || uncompressed > MAX_BLOCK_SIZE) {
                logger.warn("Uncompressed block length {} is out of range, file: {}",
                        uncompressed, fileStorage.getFileName());
                close();
                return;
            }
            byte[] buff = DataUtils.newBytes(remainingInBuffer);
            page.read(buff, 0, remainingInBuffer);
            page.reset();
            page.checkCapacity(uncompressed);
            CompressTool.expand(buff, page.getBytes(), 0);
            remainingInBuffer = uncompressed;
        }
        if (alwaysClose) {
            fileStorage.closeFile();
        }
    }

    @Override
    public void close() {
        if (raw)
            return;
        if (fileStorage != null) {
            try {
                fileStorage.close();
                endOfFile = true;
            } finally {
                fileStorage = null;
            }
        }
    }

    @Override
    protected void finalize() {
        close();
    }
}
