/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db.value;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.lealone.db.LocalDataHandler;
import com.lealone.db.value.DataType;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueArray;
import com.lealone.db.value.ValueLob;
import com.lealone.storage.lob.LobLocalStorage;
import com.lealone.storage.lob.LobStorage;
import com.lealone.test.TestBase;

public class ValueArrayConversionTest extends TestBase {

    @Test
    public void testPrimitiveArrayComponentTypeAndFree() {
        FakeArray array = new FakeArray(new int[] { 1, 2, 3 });
        ValueArray v = ValueArray.get(array);
        assertFalse("caller-owned java.sql.Array must not be freed", array.freed);
        assertEquals(int.class, v.getComponentType());
        Object obj = v.getObject();
        assertTrue("expected int[] but was " + obj.getClass(), obj instanceof int[]);
        assertArrayEquals(new int[] { 1, 2, 3 }, (int[]) obj);
        assertEquals(1, v.getList()[0].getInt());
    }

    @Test
    public void testReferenceArrayComponentType() {
        ValueArray v = ValueArray.get(new FakeArray(new String[] { "a", "b" }));
        assertEquals(String.class, v.getComponentType());
        Object obj = v.getObject();
        assertTrue(obj instanceof String[]);
        assertArrayEquals(new String[] { "a", "b" }, (String[]) obj);
    }

    @Test
    public void testConversionUsesProvidedDataHandler() {
        final AtomicInteger blobCalls = new AtomicInteger();
        LocalDataHandler dh = new LocalDataHandler() {
            private LobStorage storage;

            @Override
            public LobStorage getLobStorage() {
                if (storage == null) {
                    final LobStorage delegate = new LobLocalStorage(this, null);
                    storage = new LobStorage() {
                        @Override
                        public ValueLob createBlob(InputStream in, long maxLength) {
                            blobCalls.incrementAndGet();
                            return delegate.createBlob(in, maxLength);
                        }

                        @Override
                        public ValueLob createClob(Reader reader, long maxLength) {
                            return delegate.createClob(reader, maxLength);
                        }

                        @Override
                        public InputStream getInputStream(ValueLob lob, byte[] hmac, long byteCount)
                                throws IOException {
                            return delegate.getInputStream(lob, hmac, byteCount);
                        }

                        @Override
                        public void setTable(ValueLob lob, int table) {
                            delegate.setTable(lob, table);
                        }

                        @Override
                        public void removeAllForTable(int tableId) {
                            delegate.removeAllForTable(tableId);
                        }

                        @Override
                        public void removeLob(ValueLob lob) {
                            delegate.removeLob(lob);
                        }
                    };
                }
                return storage;
            }
        };
        FakeArray array = new FakeArray(new Object[] { new ByteArrayInputStream(new byte[] { 1, 2 }) });
        Value v = DataType.convertToValue(dh, array, Value.UNKNOWN);
        assertTrue(v instanceof ValueArray);
        assertTrue("provided DataHandler must be used for nested LOBs", blobCalls.get() == 1);
        assertFalse("caller-owned java.sql.Array must not be freed", array.freed);
    }

    private static class FakeArray implements java.sql.Array {
        private final Object array;
        boolean freed;

        FakeArray(Object array) {
            this.array = array;
        }

        @Override
        public Object getArray() {
            return array;
        }

        @Override
        public Object getArray(Map<String, Class<?>> map) {
            return array;
        }

        @Override
        public Object getArray(long index, int count) {
            return array;
        }

        @Override
        public Object getArray(long index, int count, Map<String, Class<?>> map) {
            return array;
        }

        @Override
        public int getBaseType() {
            return java.sql.Types.OTHER;
        }

        @Override
        public String getBaseTypeName() {
            return "OTHER";
        }

        @Override
        public java.sql.ResultSet getResultSet() throws SQLException {
            throw new UnsupportedOperationException();
        }

        @Override
        public java.sql.ResultSet getResultSet(Map<String, Class<?>> map) {
            throw new UnsupportedOperationException();
        }

        @Override
        public java.sql.ResultSet getResultSet(long index, int count) {
            throw new UnsupportedOperationException();
        }

        @Override
        public java.sql.ResultSet getResultSet(long index, int count, Map<String, Class<?>> map) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void free() {
            freed = true;
        }

        @Override
        public String toString() {
            return "FakeArray";
        }
    }
}
