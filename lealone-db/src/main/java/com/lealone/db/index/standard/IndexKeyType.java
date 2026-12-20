/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.db.index.standard;

import java.nio.ByteBuffer;
import java.util.Arrays;

import com.lealone.common.util.DataUtils;
import com.lealone.db.DataBuffer;
import com.lealone.db.index.standard.IndexKey.CompoundIndexKey;
import com.lealone.db.index.standard.IndexKey.SingleIndexKey;
import com.lealone.db.row.Row;
import com.lealone.db.row.RowType;
import com.lealone.db.value.CompareMode;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueArray;
import com.lealone.db.value.ValueLong;
import com.lealone.db.value.ValueNull;
import com.lealone.storage.FormatVersion;

public abstract class IndexKeyType extends StandardDataType {

    // 墓碑保留列值再序列化时附加的标记值，用于重启后仍保持BTree的排序全序
    private static final String DELETED_MARKER = "\u0000LealoneDeletedIndexKey";

    private static boolean isBuildMarkerToken(Value v) {
        return v instanceof com.lealone.db.value.ValueString
                && IndexKey.BUILD_MARKER_VALUE
                        .equals(((com.lealone.db.value.ValueString) v).getString());
    }

    private static boolean isDeletedMarker(Value v) {
        return v != null && v != com.lealone.db.value.ValueNull.INSTANCE
                && v.getType() == Value.STRING && DELETED_MARKER.equals(v.getString());
    }

    private static boolean hasNullColumn(Value[] columns) {
        if (columns == null || columns.length == 0)
            return true;
        for (Value v : columns) {
            if (v == null)
                return true;
        }
        return false;
    }

    private static int compareMissing(IndexKey aKey, IndexKey bKey, boolean aMissing,
            boolean bMissing) {
        if (aMissing && bMissing) {
            return Long.compare(aKey.getKey(), bKey.getKey());
        }
        return aMissing ? -1 : 1;
    }

    private static boolean isBuildMarker(IndexKey key) {
        return IndexKey.isBuildMarker(key);
    }

    private static boolean hasSqlNull(Value[] columns) {
        if (columns == null)
            return false;
        for (Value v : columns) {
            if (v == ValueNull.INSTANCE)
                return true;
        }
        return false;
    }

    public static IndexKeyType create(CompareMode compareMode, int[] sortTypes,
            StandardSecondaryIndex index) {
        if (sortTypes.length == 1) {
            return new SingleIndexKeyType(compareMode, sortTypes, index);
        } else {
            return new CompoundIndexKeyType(compareMode, sortTypes, index);
        }
    }

    protected final StandardSecondaryIndex index;

    /**
     * 用于优化唯一性检查，包括唯一约束、多字段primary key以及非byte/short/int/long类型的单字段primary key
     * 通过SecondaryIndex增加索引记录时不需要在执行addIfAbsent前后做唯一性检查
     */
    protected final boolean isUnique;

    /**
     * For unique indexes, whether NULL values compare equal (NULLS NOT DISTINCT).
     */
    protected final boolean nullsNotDistinct;

    public IndexKeyType(CompareMode compareMode, int[] sortTypes, StandardSecondaryIndex index) {
        super(compareMode, sortTypes);
        this.index = index;
        this.isUnique = index.getIndexType().isUnique();
        this.nullsNotDistinct = index.getIndexType().isNullsNotDistinct();
    }

    @Override
    public Object read(ByteBuffer buff, int formatVersion) {
        long key;
        Value[] columns;
        boolean deleted = false;
        boolean buildMarker = false;
        Value v = DataBuffer.readValue(buff);
        if (v instanceof ValueArray)
            columns = ((ValueArray) v).getList();
        else
            columns = new Value[] { v };
        boolean oldFormat = FormatVersion.isOldFormatVersion(formatVersion);
        if (!oldFormat && columns.length > 0 && columns.length == sortTypes.length + 1) {
            Value last = columns[columns.length - 1];
            if (isBuildMarkerToken(last)) {
                buildMarker = true;
                columns = Arrays.copyOf(columns, columns.length - 1);
            } else if (isDeletedMarker(last)) {
                deleted = true;
                columns = Arrays.copyOf(columns, columns.length - 1);
            }
        }
        if (columns.length == 0)
            columns = null;
        if (oldFormat) {
            if (columns != null) {
                key = columns[columns.length - 1].getLong();
                Value[] newColumns = new Value[columns.length - 1];
                System.arraycopy(columns, 0, newColumns, 0, newColumns.length);
                columns = newColumns;
            } else {
                key = 0;
            }
        } else {
            key = DataUtils.readVarLong(buff);
        }
        if (columns == null || columns.length == 0) {
            // 旧的墓碑格式没有列值，按索引的列数创建对应的key，并标记为已删除
            IndexKey iKey = sortTypes.length == 1 //
                    ? new SingleIndexKey(key, null)
                    : new CompoundIndexKey(key, null);
            iKey.setDeleted(true);
            return iKey;
        }
        IndexKey iKey = IndexKey.create(key, columns);
        if (buildMarker) {
            iKey.setBuildMarker(true);
        } else if (deleted || hasNullColumn(columns)) {
            iKey.setDeleted(true);
        }
        return iKey;
    }

    @Override
    public void write(DataBuffer buff, Object obj, int formatVersion) {
        IndexKey iKey = (IndexKey) obj;
        boolean oldFormat = FormatVersion.isOldFormatVersion(formatVersion);
        if (iKey.isBuildMarker() && !oldFormat) {
            Value[] cols = iKey.getColumns();
            if (cols == null) {
                cols = new Value[0];
            }
            Value[] encoded = new Value[cols.length + 1];
            System.arraycopy(cols, 0, encoded, 0, cols.length);
            encoded[cols.length] = com.lealone.db.value.ValueString
                    .get(IndexKey.BUILD_MARKER_VALUE);
            buff.writeValue(ValueArray.get(encoded));
            buff.putVarLong(iKey.getKey());
            return;
        }
        Value[] columns;
        if (iKey.isDeleted()) {
            if (!oldFormat) {
                columns = iKey.getColumns();
                if (hasNullColumn(columns)) {
                    columns = null;
                }
                if (columns != null) {
                    // 新的墓碑保留列值，并在最后附加标记；否则重启后比较器无法保持原来的顺序
                    Value[] encoded = new Value[columns.length + 1];
                    System.arraycopy(columns, 0, encoded, 0, columns.length);
                    encoded[columns.length] = com.lealone.db.value.ValueString.get(DELETED_MARKER);
                    buff.writeValue(ValueArray.get(encoded));
                    buff.putVarLong(iKey.getKey());
                    return;
                }
            }
            columns = new Value[0];
        } else {
            columns = iKey.getColumns();
            if (columns == null)
                columns = (Value[]) index.getDataMap().getOldValue(iKey);
            if (columns == null)
                columns = new Value[0];
        }
        if (oldFormat) {
            Value[] newColumns = new Value[columns.length + 1];
            System.arraycopy(columns, 0, newColumns, 0, columns.length);
            newColumns[columns.length] = ValueLong.get(iKey.getKey());
            buff.writeValue(ValueArray.get(newColumns));
        } else {
            if (columns.length == 1)
                buff.writeValue(columns[0]);
            else
                buff.writeValue(ValueArray.get(columns));
            buff.putVarLong(iKey.getKey());
        }
    }

    @Override
    public Object convertToIndexKey(Object key, Object value) {
        return index.convertToKey((Row) value);
    }

    @Override
    public boolean isLockable() {
        return true;
    }

    @Override
    public boolean isKeyOnly() {
        return true;
    }

    @Override
    public Object getSplitKey(Object keyObj) {
        // 用复制出来的key做分裂键，删除标记和列值都保留，
        // 否则墓碑被复制成普通索引项后，BTree里会多出一个"活的"索引项
        return ((IndexKey) keyObj).copyKey();
    }

    private static class SingleIndexKeyType extends IndexKeyType {

        public SingleIndexKeyType(CompareMode compareMode, int[] sortTypes,
                StandardSecondaryIndex index) {
            super(compareMode, sortTypes, index);
        }

        @Override
        public int compare(Object a, Object b) {
            if (a == b) {
                return 0;
            }
            if (a == null) {
                return -1;
            } else if (b == null) {
                return 1;
            }
            IndexKey aKey = (IndexKey) a;
            IndexKey bKey = (IndexKey) b;
            boolean aMarker = isBuildMarker(aKey);
            boolean bMarker = isBuildMarker(bKey);
            if (aMarker || bMarker) {
                if (aMarker && bMarker) {
                    return Long.compare(aKey.getKey(), bKey.getKey());
                }
                return aMarker ? -1 : 1;
            }
            // 删除的索引项保留了列值，所以这里总能拿到列值，比较函数仍然是全序的
            Value ax = aKey.getColumn(0);
            Value bx = bKey.getColumn(0);
            if (ax == null || bx == null) {
                return compareMissing(aKey, bKey, ax == null, bx == null);
            }
            int comp = compareValue(ax, bx, sortTypes[0]);
            if (comp == 0) { // 唯一索引key不需要比较最后的rowId，除非是NULLS DISTINCT的NULL键
                if (!isUnique || (!nullsNotDistinct && (ax == ValueNull.INSTANCE
                        || bx == ValueNull.INSTANCE)))
                    return Long.compare(aKey.getKey(), bKey.getKey());
            }
            return Long.signum(comp);
        }

        @Override
        public int getMemory(Object obj) {
            SingleIndexKey k = (SingleIndexKey) obj;
            Value column = k.getColumn(0);
            return 32 + (column != null ? column.getMemory() : 0);
        }

        @Override
        public int getColumnsMemory(Object obj) {
            if (obj == null)
                return 0;
            else {
                Value column = null;
                if (obj instanceof Value[]) {
                    Value[] columns = (Value[]) obj;
                    if (columns.length > 0)
                        column = columns[0];
                } else if (obj instanceof Value) {
                    column = (Value) obj;
                }
                return column != null ? column.getMemory() : 0;
            }
        }
    }

    private static class CompoundIndexKeyType extends IndexKeyType {

        public CompoundIndexKeyType(CompareMode compareMode, int[] sortTypes,
                StandardSecondaryIndex index) {
            super(compareMode, sortTypes, index);
        }

        @Override
        public int compare(Object a, Object b) {
            if (a == b) {
                return 0;
            }
            if (a == null) {
                return -1;
            } else if (b == null) {
                return 1;
            }
            IndexKey aKey = (IndexKey) a;
            IndexKey bKey = (IndexKey) b;
            boolean aMarker = isBuildMarker(aKey);
            boolean bMarker = isBuildMarker(bKey);
            if (aMarker || bMarker) {
                if (aMarker && bMarker) {
                    return Long.compare(aKey.getKey(), bKey.getKey());
                }
                return aMarker ? -1 : 1;
            }
            Value[] ax = aKey.getColumns();
            Value[] bx = bKey.getColumns();
            boolean aMissing = ax == null || ax.length == 0;
            boolean bMissing = bx == null || bx.length == 0;
            if (aMissing || bMissing) {
                return compareMissing(aKey, bKey, aMissing, bMissing);
            }
            int comp = compareValues(ax, bx);
            if (comp == 0) { // 唯一索引key不需要比较最后的rowId，除非是NULLS DISTINCT的NULL键
                if (!isUnique || (!nullsNotDistinct && hasSqlNull(ax)))
                    return Long.compare(aKey.getKey(), bKey.getKey());
            }
            return Long.signum(comp);
        }

        @Override
        public int getMemory(Object obj) {
            IndexKey k = (IndexKey) obj;
            Value[] columns = k.getColumns();
            return 32 + (columns != null ? RowType.getColumnsMemory(columns) : 0);
        }

        @Override
        public int getColumnsMemory(Object obj) {
            return RowType.getColumnsMemory((Value[]) obj);
        }
    }
}
