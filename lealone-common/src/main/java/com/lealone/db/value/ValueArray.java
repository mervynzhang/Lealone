/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.db.value;

import java.lang.reflect.Array;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import com.lealone.common.exceptions.DbException;
import com.lealone.common.util.MathUtils;
import com.lealone.common.util.StatementBuilder;
import com.lealone.common.util.Utils;
import com.lealone.db.Constants;
import com.lealone.db.DataHandler;
import com.lealone.db.LocalDataHandler;

/**
 * Holds the nullable Value-returning get(DataHandler, java.sql.Array) method so
 * code compiled against that historical descriptor can still link, while
 * ValueArray keeps the public ValueArray-returning legacy signature.
 */
abstract class ValueArrayBase extends Value {
    public static Value get(DataHandler dataHandler, java.sql.Array array) {
        return ValueArray.getNullable(dataHandler, array);
    }
}

/**
 * Implementation of the ARRAY data type.
 */
public class ValueArray extends ValueArrayBase {

    private final Class<?> componentType;
    private final Value[] values;
    private int hash;

    private ValueArray(Class<?> componentType, Value[] list) {
        this.componentType = normalizeComponentType(componentType, list);
        this.values = list;
    }

    // 只有所有转换后的元素都能安全放进该组件类型的数组时才保留组件类型,
    // 否则退回 Object.class, 避免 getObject() 时出现 ArrayStoreException/IllegalArgumentException
    private static Class<?> normalizeComponentType(Class<?> componentType, Value[] list) {
        if (componentType == null)
            return Object.class;
        if (componentType == Object.class || list == null || list.length == 0)
            return componentType;
        boolean primitive = componentType.isPrimitive();
        Class<?> expected = primitive ? Utils.getNonPrimitiveClass(componentType) : componentType;
        for (Value v : list) {
            if (v == null || v.getType() == Value.NULL) {
                if (primitive)
                    return Object.class;
                continue;
            }
            Object o;
            try {
                o = v.getObject();
            } catch (RuntimeException e) {
                return Object.class;
            }
            if (o == null) {
                if (primitive)
                    return Object.class;
            } else if (primitive) {
                if (o.getClass() != expected)
                    return Object.class;
            } else if (!componentType.isAssignableFrom(o.getClass())) {
                return Object.class;
            }
        }
        return componentType;
    }

    private ValueArray(Value[] list) {
        this(Object.class, list);
    }

    /**
     * Get or create a array value for the given value array.
     * Do not clone the data.
     *
     * @param list the value array
     * @return the value
     */
    public static ValueArray get(Value[] list) {
        return new ValueArray(list);
    }

    public static ValueArray get(java.sql.Array array) {
        return get(new LocalDataHandler(), array);
    }

    public static ValueArray get(DataHandler dataHandler, java.sql.Array array) {
        Value v = getNullable(dataHandler, array);
        if (v instanceof ValueArray)
            return (ValueArray) v;
        // 旧的ValueArray返回类型无法表示 SQL NULL，两个旧重载统一返回空数组；
        // 需要 SQL NULL 语义的调用方使用 getNullable
        return new ValueArray(new Value[0]);
    }

    /**
     * Get an array value or SQL NULL for a java.sql.Array. Unlike the legacy
     * ValueArray-returning overloads this method can represent SQL NULL.
     */
    public static Value getNullable(java.sql.Array array) {
        return getNullable(new LocalDataHandler(), array);
    }

    public static Value getNullable(DataHandler dataHandler, java.sql.Array array) {
        if (array == null)
            return ValueNull.INSTANCE;
        if (dataHandler == null)
            dataHandler = new LocalDataHandler();
        try {
            Object arrayObject = array.getArray();
            if (arrayObject == null)
                return ValueNull.INSTANCE;
            // 用反射按下标取元素: 基本类型数组(int[]/boolean[]...)不能直接强转成 Object[]，
            // 元素为 null 时也不能调 toString()
            int size = Array.getLength(arrayObject);
            Value[] values = new Value[size];
            for (int i = 0; i < size; i++) {
                // 按元素自己的 Java 类型转换, 不要把 int/boolean/日期都变成字符串
                values[i] = DataType.convertToValue(dataHandler, Array.get(arrayObject, i), Value.UNKNOWN);
            }
            Class<?> componentType = arrayObject.getClass().getComponentType();
            return get(componentType != null ? componentType : Object.class, values);
        } catch (SQLException e) {
            throw DbException.convert(e);
        }
        // 不能释放调用方传入的 java.sql.Array, 它的生命周期由调用方管理
    }

    /**
     * Get or create a array value for the given value array.
     * Do not clone the data.
     *
     * @param componentType the array class (null for Object[])
     * @param list the value array
     * @return the value
     */
    public static ValueArray get(Class<?> componentType, Value[] list) {
        return new ValueArray(componentType, list);
    }

    @Override
    public int hashCode() {
        if (hash != 0) {
            return hash;
        }
        int h = 1;
        for (Value v : values) {
            h = h * 31 + v.hashCode();
        }
        hash = h;
        return h;
    }

    public Value[] getList() {
        return values;
    }

    @Override
    public int getType() {
        return Value.ARRAY;
    }

    public Class<?> getComponentType() {
        return componentType;
    }

    @Override
    public long getPrecision() {
        long p = 0;
        for (Value v : values) {
            p += v.getPrecision();
        }
        return p;
    }

    @Override
    public String getString() {
        StatementBuilder buff = new StatementBuilder("(");
        for (Value v : values) {
            buff.appendExceptFirst(", ");
            buff.append(v.getString());
        }
        return buff.append(')').toString();
    }

    @Override
    protected int compareSecure(Value o, CompareMode mode) {
        ValueArray v = (ValueArray) o;
        if (values == v.values) {
            return 0;
        }
        int l = values.length;
        int ol = v.values.length;
        int len = Math.min(l, ol);
        for (int i = 0; i < len; i++) {
            Value v1 = values[i];
            Value v2 = v.values[i];
            int comp = v1.compareTo(v2, mode);
            if (comp != 0) {
                return comp;
            }
        }
        return l > ol ? 1 : l == ol ? 0 : -1;
    }

    @Override
    public Object getObject() {
        int len = values.length;
        try {
            Object list = Array.newInstance(componentType, len);
            for (int i = 0; i < len; i++) {
                Array.set(list, i, values[i].getObject());
            }
            return list;
        } catch (IllegalArgumentException | ArrayStoreException e) {
            Object[] list = new Object[len];
            for (int i = 0; i < len; i++) {
                list[i] = values[i].getObject();
            }
            return list;
        }
    }

    @Override
    public void set(PreparedStatement prep, int parameterIndex) {
        throw throwUnsupportedExceptionForType("PreparedStatement.set");
    }

    @Override
    public String getSQL() {
        StatementBuilder buff = new StatementBuilder("(");
        for (Value v : values) {
            buff.appendExceptFirst(", ");
            buff.append(v.getSQL());
        }
        if (values.length == 1) {
            buff.append(',');
        }
        return buff.append(')').toString();
    }

    @Override
    public String getTraceSQL() {
        StatementBuilder buff = new StatementBuilder("(");
        for (Value v : values) {
            buff.appendExceptFirst(", ");
            buff.append(v.getTraceSQL());
        }
        return buff.append(')').toString();
    }

    @Override
    public int getDisplaySize() {
        long size = 0;
        for (Value v : values) {
            size += v.getDisplaySize();
        }
        return MathUtils.convertLongToInt(size);
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof ValueArray)) {
            return false;
        }
        ValueArray v = (ValueArray) other;
        if (values == v.values) {
            return true;
        }
        int len = values.length;
        if (len != v.values.length) {
            return false;
        }
        for (int i = 0; i < len; i++) {
            if (!values[i].equals(v.values[i])) {
                return false;
            }
        }
        return true;
    }

    @Override
    public Value convertPrecision(long precision, boolean force) {
        if (!force) {
            return this;
        }
        int length = values.length;
        Value[] newValues = new Value[length];
        int i = 0;
        boolean modified = false;
        for (; i < length; i++) {
            Value old = values[i];
            Value v = old.convertPrecision(precision, true);
            if (v != old) {
                modified = true;
            }
            // empty byte arrays or strings have precision 0
            // they count as precision 1 here
            precision -= Math.max(1, v.getPrecision());
            if (precision < 0) {
                break;
            }
            newValues[i] = v;
        }
        if (i < length) {
            return get(componentType, Arrays.copyOf(newValues, i));
        }
        return modified ? get(componentType, newValues) : this;
    }

    public Value getValue(int i) {
        return values[i];
    }

    @Override
    public Value add(Value v) {
        ValueArray va = (ValueArray) v;
        List<Value> newValues = new ArrayList<>(values.length + va.values.length);
        newValues.addAll(Arrays.asList(values));
        newValues.addAll(Arrays.asList(va.values));
        return ValueArray.get(componentType, newValues.toArray(new Value[0]));
    }

    @Override
    public Value subtract(Value v) {
        ValueArray va = (ValueArray) v;
        List<Value> newValues = new ArrayList<>(Math.abs(values.length - va.values.length));
        newValues.addAll(Arrays.asList(values));
        newValues.removeAll(Arrays.asList(va.values));
        return ValueArray.get(componentType, newValues.toArray(new Value[0]));
    }

    @Override
    public int getMemory() {
        int memory = 24;
        for (Value v : values) {
            memory += v.getMemory() + Constants.MEMORY_POINTER;
        }
        return memory;
    }
}
