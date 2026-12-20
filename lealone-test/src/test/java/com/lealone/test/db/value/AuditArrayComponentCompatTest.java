/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db.value;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.lealone.db.result.SimpleResultSet;
import com.lealone.db.value.DataType;
import com.lealone.db.value.ReadonlyArray;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueArray;
import com.lealone.db.value.ValueInt;
import com.lealone.db.value.ValueList;
import com.lealone.db.value.ValueNull;
import com.lealone.db.value.ValueString;
import com.lealone.test.TestBase;

public class AuditArrayComponentCompatTest extends TestBase {

    @Test
    public void testPrimitiveArrayKeepsTypeAndIsNotFreed() {
        FakeArray array = new FakeArray(new int[] { 1, 2, 3 });
        ValueArray v = ValueArray.get(array);
        assertFalse("caller-owned java.sql.Array must not be freed", array.freed);
        assertEquals(int.class, v.getComponentType());
        Object obj = v.getObject();
        assertTrue(obj instanceof int[]);
        assertArrayEquals(new int[] { 1, 2, 3 }, (int[]) obj);
    }

    @Test
    public void testIncompatibleComponentTypeIsNormalized() {
        ValueArray incompatible = ValueArray.get(String.class,
                new Value[] { ValueString.get("a"), ValueInt.get(1) });
        assertEquals(Object.class, incompatible.getComponentType());
        assertArrayEquals(new Object[] { "a", 1 }, (Object[]) incompatible.getObject());

        ValueArray primitiveWithNull = ValueArray.get(int.class,
                new Value[] { ValueInt.get(1), ValueNull.INSTANCE });
        assertEquals(Object.class, primitiveWithNull.getComponentType());
        assertArrayEquals(new Object[] { 1, null }, (Object[]) primitiveWithNull.getObject());

        // LocalDate -> ValueDate -> java.sql.Date, 不能放进 LocalDate[]
        ValueArray localDates = ValueArray.get(new FakeArray(new LocalDate[] { LocalDate.of(2024, 1, 2) }));
        assertEquals(Object.class, localDates.getComponentType());
        assertTrue(localDates.getObject() instanceof Object[]);

        ValueArray withNullString = ValueArray.get(String.class,
                new Value[] { ValueString.get("a"), ValueNull.INSTANCE });
        assertEquals(String.class, withNullString.getComponentType());
        assertArrayEquals(new String[] { "a", null }, (String[]) withNullString.getObject());
    }

    @Test
    public void testArrayBaseHandlesPrimitiveArray() throws SQLException {
        ValueArray ints = ValueArray.get(int.class,
                new Value[] { ValueInt.get(1), ValueInt.get(2) });
        ReadonlyArray array = new ReadonlyArray(ints);
        Object all = array.getArray();
        assertTrue(all instanceof Object[]);
        assertArrayEquals(new Object[] { 1, 2 }, (Object[]) all);
        Object sub = array.getArray(2, 1);
        assertTrue(sub instanceof Object[]);
        assertArrayEquals(new Object[] { 2 }, (Object[]) sub);
        ResultSet rs = array.getResultSet();
        assertTrue(rs.next());
        assertEquals(1L, rs.getLong(1));
        assertEquals(1, ((Number) rs.getObject(2)).intValue());
    }

    @Test
    public void testDataTypeReadValuePrimitiveArray() throws SQLException {
        SimpleResultSet rs = new SimpleResultSet() {
            @Override
            public Array getArray(int columnIndex) throws SQLException {
                return new FakeArray(new int[] { 4, 5, 6 });
            }
        };
        rs.addColumn("A", Types.ARRAY, 0, 0);
        rs.addRow("dummy");
        assertTrue(rs.next());
        Value v = DataType.readValue(null, rs, 1, Value.ARRAY);
        assertTrue(v instanceof ValueArray);
        ValueArray va = (ValueArray) v;
        assertEquals(int.class, va.getComponentType());
        assertArrayEquals(new int[] { 4, 5, 6 }, (int[]) va.getObject());
    }

    @Test
    public void testDataTypeConvertToValuePrimitiveArray() {
        Value v = DataType.convertToValue(new int[] { 7, 8 }, Value.UNKNOWN);
        assertTrue(v instanceof ValueArray);
        ValueArray va = (ValueArray) v;
        assertEquals(int.class, va.getComponentType());
        assertArrayEquals(new int[] { 7, 8 }, (int[]) va.getObject());
    }

    @Test
    public void testValueListGetObjectPrimitiveComponentType() {
        ValueList list = ValueList.get(int.class, Arrays.asList(1, 2, 3));
        assertEquals(Arrays.asList(1, 2, 3), list.getObject());

        ValueList withNull = ValueList.get(int.class,
                new Value[] { ValueInt.get(1), ValueNull.INSTANCE });
        List<?> result = (List<?>) withNull.getObject();
        assertEquals(Arrays.asList(1, null), result);

        // 组件类型与实际元素不兼容时也不能抛 ArrayStoreException
        ValueList mixed = ValueList.get(String.class, Arrays.asList("a", 1));
        List<?> mixedResult = (List<?>) mixed.getObject();
        assertEquals(2, mixedResult.size());
        assertEquals("a", mixedResult.get(0));
    }

    private static class FakeArray implements Array {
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
            return Types.OTHER;
        }

        @Override
        public String getBaseTypeName() {
            return "OTHER";
        }

        @Override
        public ResultSet getResultSet() {
            throw new UnsupportedOperationException();
        }

        @Override
        public ResultSet getResultSet(Map<String, Class<?>> map) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ResultSet getResultSet(long index, int count) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ResultSet getResultSet(long index, int count, Map<String, Class<?>> map) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void free() {
            freed = true;
        }
    }
}
