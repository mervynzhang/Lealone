/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.net;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.nio.ByteBuffer;

import com.lealone.common.exceptions.DbException;
import com.lealone.common.util.DataUtils;
import com.lealone.common.util.IOUtils;
import com.lealone.common.util.StringUtils;
import com.lealone.common.util.Utils;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.result.SimpleResultSet;
import com.lealone.db.session.Session;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueArray;
import com.lealone.db.value.ValueBoolean;
import com.lealone.db.value.ValueByte;
import com.lealone.db.value.ValueBytes;
import com.lealone.db.value.ValueDate;
import com.lealone.db.value.ValueDecimal;
import com.lealone.db.value.ValueDouble;
import com.lealone.db.value.ValueEnum;
import com.lealone.db.value.ValueFloat;
import com.lealone.db.value.ValueInt;
import com.lealone.db.value.ValueJavaObject;
import com.lealone.db.value.ValueList;
import com.lealone.db.value.ValueLob;
import com.lealone.db.value.ValueLong;
import com.lealone.db.value.ValueMap;
import com.lealone.db.value.ValueNull;
import com.lealone.db.value.ValueResultSet;
import com.lealone.db.value.ValueSet;
import com.lealone.db.value.ValueShort;
import com.lealone.db.value.ValueString;
import com.lealone.db.value.ValueStringFixed;
import com.lealone.db.value.ValueStringIgnoreCase;
import com.lealone.db.value.ValueTime;
import com.lealone.db.value.ValueTimestamp;
import com.lealone.db.value.ValueUuid;
import com.lealone.storage.page.PageKey;

/**
 * The transfer class is used to receive Value objects.
 * It is used on both the client side, and on the server side.
 * 
 * @author H2 Group
 * @author zhh
 */
public class TransferInputStream implements NetInputStream {

    private final DataInputStream in;
    private final NetBufferInputStream bufferInputStream;
    private Session session;

    public TransferInputStream(NetBuffer inBuffer) {
        bufferInputStream = new NetBufferInputStream(inBuffer);
        in = new DataInputStream(bufferInputStream);
    }

    public DataInputStream getDataInputStream() {
        return in;
    }

    public void setBuffer(NetBuffer buffer) {
        this.bufferInputStream.setBuffer(buffer);
    }

    public void setSession(Session session) {
        this.session = session;
    }

    private void checkSize(long size, int minBytesPerElement, String what) throws IOException {
        if (size < 0) {
            throw new IOException("非法的" + what + "大小: " + size);
        }
        if (size > Integer.MAX_VALUE) {
            throw new IOException("非法的" + what + "大小(溢出): " + size);
        }
        int available = bufferInputStream.available();
        if (size > available / minBytesPerElement) {
            throw new EOFException(what + "数据不完整, 需要元素数: " + size + ", 剩余字节数: " + available);
        }
    }

    // 如果当前用的是全局输入buffer仅仅是复位，
    // 如果用的是全局输入buffer的slice，就是把全局输入buffer的packetCount减一
    public void close() {
        bufferInputStream.recycle();
    }

    /**
     * Read a boolean.
     *
     * @return the value
     */
    @Override
    public boolean readBoolean() throws IOException {
        return in.readByte() == 1;
    }

    /**
     * Read a byte.
     *
     * @return the value
     */
    public byte readByte() throws IOException {
        return in.readByte();
    }

    /**
     * Read an int.
     *
     * @return the value
     */
    @Override
    public int readInt() throws IOException {
        return in.readInt();
    }

    /**
     * Read a long.
     *
     * @return the value
     */
    @Override
    public long readLong() throws IOException {
        return in.readLong();
    }

    /**
     * Read a double.
     *
     * @return the value
     */
    private double readDouble() throws IOException {
        return in.readDouble();
    }

    /**
     * Read a float.
     *
     * @return the value
     */
    private float readFloat() throws IOException {
        return in.readFloat();
    }

    /**
     * Read a string.
     *
     * @return the value
     */
    @Override
    public String readString() throws IOException {
        int len = in.readInt();
        if (len == -1) {
            return null;
        }
        if (len == 0) {
            return StringUtils.cache("");
        }
        if (len < 0 || len > (Integer.MAX_VALUE >> 1)) {
            throw new IOException("非法的字符串长度: " + len + " (允许范围 0.." + (Integer.MAX_VALUE >> 1) + ")");
        }
        if (len > (bufferInputStream.available() >>> 1)) {
            throw new EOFException("字符串数据不完整, 需要字符数: " + len + ", 剩余字节数: "
                    + bufferInputStream.available());
        }
        byte[] bytes = DataUtils.newBytes(len << 1);
        in.readFully(bytes);
        // 不能直接用 new String(bytes, UTF_16BE): JDK 解码器会把不成对的代理项
        // 替换成 U+FFFD，协议层要求逐码元可逆(写入端按原始 char 写)。
        // 这里按大端序逐码元还原，一次读完再逐 char 组装，不再每个字符一次虚调用。
        char[] chars = new char[len];
        for (int i = 0, j = 0; i < len; i++) {
            chars[i] = (char) (((bytes[j++] & 0xff) << 8) | (bytes[j++] & 0xff));
        }
        return StringUtils.cache(new String(chars));
    }

    /**
     * Read a byte buffer.
     *
     * @return the value
     */
    @Override
    public ByteBuffer readByteBuffer() throws IOException {
        byte[] b = readBytes();
        if (b == null)
            return null;
        else
            return ByteBuffer.wrap(b);
    }

    /**
     * Read a byte array.
     *
     * @return the value
     */
    @Override
    public byte[] readBytes() throws IOException {
        int len = readInt();
        if (len == -1) {
            return null;
        }
        if (len < -1) {
            throw new IOException("非法的字节数组长度: " + len);
        }
        if (len > bufferInputStream.available()) {
            throw new EOFException("字节数组数据不完整, 需要字节数: " + len + ", 剩余字节数: "
                    + bufferInputStream.available());
        }
        byte[] b = DataUtils.newBytes(len);
        in.readFully(b);
        return b;
    }

    /**
     * Read a number of bytes.
     *
     * @param buff the target buffer
     * @param off the offset
     * @param len the number of bytes to read
     */
    @Override
    public void readBytes(byte[] buff, int off, int len) throws IOException {
        in.readFully(buff, off, len);
    }

    @Override
    public PageKey readPageKey() throws IOException {
        Object value = readValue();
        boolean first = readBoolean();
        int level = readInt();
        return new PageKey(value, first, level);
    }

    /**
    * Read a value.
    *
    * @return the value
    */
    @Override
    public Value readValue() throws IOException {
        int type = readInt();
        switch (type) {
        case Value.NULL:
            return ValueNull.INSTANCE;
        case Value.BYTES:
            return ValueBytes.getNoCopy(readBytes());
        case Value.JAVA_OBJECT:
            return ValueJavaObject.getNoCopy(null, readBytes());
        case Value.UUID:
            return ValueUuid.get(readLong(), readLong());
        case Value.BOOLEAN:
            return ValueBoolean.get(readBoolean());
        case Value.BYTE:
            return ValueByte.get(readByte());
        case Value.DATE:
            return ValueDate.fromDateValue(readLong());
        case Value.TIME:
            return ValueTime.fromNanos(readLong());
        case Value.TIMESTAMP:
            return ValueTimestamp.fromDateValueAndNanos(readLong(), readLong());
        case Value.DECIMAL:
            return ValueDecimal.get(new BigDecimal(readString()));
        case Value.DOUBLE:
            return ValueDouble.get(readDouble());
        case Value.FLOAT:
            return ValueFloat.get(readFloat());
        case Value.SHORT:
            return ValueShort.get((short) readInt());
        case Value.INT:
            return ValueInt.get(readInt());
        case Value.LONG:
            return ValueLong.get(readLong());
        case Value.STRING:
            return ValueString.get(readString());
        case Value.STRING_IGNORECASE:
            return ValueStringIgnoreCase.get(readString());
        case Value.STRING_FIXED:
            return ValueStringFixed.get(readString());
        case Value.BLOB:
        case Value.CLOB: {
            long length = readLong();
            if (length == -1) {
                int tableId = readInt();
                long id = readLong();
                byte[] hmac = readBytes();
                long precision = readLong();
                return ValueLob.create(type, session.getDataHandler(), tableId, id, hmac, precision);
            }
            String lobType = type == Value.BLOB ? "BLOB" : "CLOB";
            checkSize(length, 1, lobType);
            byte[] small;
            int len = (int) length;
            if (type == Value.BLOB) {
                small = DataUtils.newBytes(len);
                int read = IOUtils.readFully(in, small);
                if (read != len) {
                    throw new EOFException("BLOB数据不完整, 需要字节数: " + len + ", 实际读取: " + read);
                }
            } else {
                DataReader reader = new DataReader(in);
                char[] buff = new char[len];
                int read = IOUtils.readFully(reader, buff);
                if (read != len) {
                    throw new EOFException("CLOB数据不完整, 需要字符数: " + len + ", 实际读取: " + read);
                }
                small = new String(buff).getBytes("UTF-8");
            }
            int magic = readInt();
            TransferOutputStream.verifyLobMagic(magic);
            return ValueLob.createSmallLob(type, small, length);
        }
        case Value.ARRAY: {
            int len = readInt();
            Class<?> componentType = Object.class;
            long count;
            if (len < 0) {
                if (len == Integer.MIN_VALUE) {
                    throw new IOException("非法的数组大小(溢出): " + len);
                }
                count = -((long) len + 1);
                componentType = Utils.loadUserClass(readString());
            } else {
                count = len;
            }
            checkSize(count, 4, "ARRAY");
            int size = (int) count;
            Value[] list = new Value[size];
            for (int i = 0; i < size; i++) {
                list[i] = readValue();
            }
            return ValueArray.get(componentType, list);
        }
        case Value.RESULT_SET: {
            SimpleResultSet rs = new SimpleResultSet();
            int columns = readInt();
            checkSize(columns, 16, "RESULT_SET columns");
            for (int i = 0; i < columns; i++) {
                rs.addColumn(readString(), readInt(), readInt(), readInt());
            }
            while (true) {
                if (!readBoolean()) {
                    break;
                }
                checkSize(columns, 4, "RESULT_SET row");
                Object[] o = new Object[columns];
                for (int i = 0; i < columns; i++) {
                    o[i] = readValue().getObject();
                }
                rs.addRow(o);
            }
            return ValueResultSet.get(rs);
        }
        case Value.SET:
        case Value.LIST: {
            int len = readInt();
            Class<?> componentType = Object.class;
            long count;
            if (len < 0) {
                if (len == Integer.MIN_VALUE) {
                    throw new IOException("非法的" + (type == Value.LIST ? "LIST" : "SET")
                            + "大小(溢出): " + len);
                }
                count = -((long) len + 1);
                componentType = Utils.loadUserClass(readString());
            } else {
                count = len;
            }
            String collectionType = type == Value.LIST ? "LIST" : "SET";
            checkSize(count, 4, collectionType);
            int size = (int) count;
            Value[] values = new Value[size];
            for (int i = 0; i < size; i++) {
                values[i] = readValue();
            }
            if (type == Value.LIST)
                return ValueList.get(componentType, values);
            else
                return ValueSet.get(componentType, values);
        }
        case Value.MAP: {
            int size = readInt();
            Class<?> kType = Object.class, vType = Object.class;
            long entryCount;
            if (size < 0) {
                if (size == Integer.MIN_VALUE) {
                    throw new IOException("非法的MAP大小(溢出): " + size);
                }
                entryCount = -((long) size + 1);
                kType = Utils.loadUserClass(readString());
                vType = Utils.loadUserClass(readString());
            } else {
                entryCount = size;
            }
            long valueCount = entryCount * 2; // entryCount <= Integer.MAX_VALUE, 不会溢出 long
            checkSize(valueCount, 4, "MAP");
            int count = (int) valueCount;
            Value[] values = new Value[count];
            for (int i = 0; i < count; i += 2) {
                values[i] = readValue();
                values[i + 1] = readValue();
            }
            return ValueMap.get(kType, vType, values);
        }
        case Value.ENUM: {
            return ValueEnum.get(readString(), readInt());
        }
        default:
            throw DbException.get(ErrorCode.CONNECTION_BROKEN_1, "type=" + type);
        }
    }

    /**
     * This class is backed by an input stream and supports reading values and
     * variable size data.
     */
    private static class DataReader extends Reader {

        private final InputStream in;

        /**
         * Create a new data reader.
         *
         * @param in the input stream
         */
        public DataReader(InputStream in) {
            this.in = in;
        }

        /**
         * Read a byte.
         *
         * @return the byte
         */
        private byte readByte() throws IOException {
            int x = in.read();
            if (x < 0) {
                throw new FastEOFException();
            }
            return (byte) x;
        }

        /**
         * Read one character from the input stream.
         *
         * @return the character
         */
        private char readChar() throws IOException {
            int x = readByte() & 0xff;
            if (x < 0x80) {
                return (char) x;
            } else if (x >= 0xe0) {
                return (char) (((x & 0xf) << 12) + ((readByte() & 0x3f) << 6) + (readByte() & 0x3f));
            } else {
                return (char) (((x & 0x1f) << 6) + (readByte() & 0x3f));
            }
        }

        @Override
        public void close() throws IOException {
            // ignore
        }

        @Override
        public int read(char[] buff, int off, int len) throws IOException {
            int i = 0;
            try {
                for (; i < len; i++) {
                    buff[i] = readChar();
                }
                return len;
            } catch (EOFException e) {
                return i == 0 ? -1 : i;
            }
        }
    }

    /**
     * Constructing such an EOF exception is fast, because the stack trace is
     * not filled in. If used in a static context, this will also avoid
     * classloader memory leaks.
     */
    private static class FastEOFException extends EOFException {

        private static final long serialVersionUID = 1L;

        @Override
        public synchronized Throwable fillInStackTrace() {
            return null;
        }
    }

    private static class NetBufferInputStream extends InputStream {

        private NetBuffer buffer;

        public NetBufferInputStream(NetBuffer buffer) {
            this.buffer = buffer;
        }

        @Override
        public int available() throws IOException {
            return buffer.getByteBuffer().remaining();
        }

        @Override
        public int read() throws IOException {
            // 与 read(byte[], int, int) 保持一致: 到尾返回 -1, 而不是让
            // ByteBuffer.get() 抛未受检的 BufferUnderflowException。
            // DataInputStream 的各 readXxx 会据此抛 EOFException。
            if (buffer.getByteBuffer().remaining() <= 0) {
                return -1;
            }
            return buffer.getUnsignedByte();
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            int remaining = buffer.getByteBuffer().remaining();
            if (remaining <= 0) {
                return -1;
            }
            int n = Math.min(len, remaining);
            buffer.getByteBuffer().get(b, off, n);
            return n;
        }

        @Override
        public void close() throws IOException {
            recycle();
        }

        @Override
        public void reset() {
            recycle();
        }

        public void setBuffer(NetBuffer buffer) {
            this.buffer = buffer;
        }

        public void recycle() {
            buffer.recycle();
        }
    }
}
