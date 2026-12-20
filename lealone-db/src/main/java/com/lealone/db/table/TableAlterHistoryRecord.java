/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.db.table;

import java.util.ArrayList;

import com.lealone.common.util.StringUtils;
import com.lealone.db.row.Row;
import com.lealone.db.session.ServerSession;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueNull;
import com.lealone.sql.SQLStatement;

public class TableAlterHistoryRecord {

    private static final String V2_PREFIX = "V2:";

    private final int alterType;
    private final String columns;

    public TableAlterHistoryRecord(int alterType, String columns) {
        this.alterType = alterType;
        this.columns = columns;
    }

    public Value[] redo(ServerSession session, Value[] values) {
        return redo(session, null, values);
    }

    public Value[] redo(ServerSession session, Table table, Value[] values) {
        return redoInternal(session, table, values, false);
    }

    /**
     * Replay this history record on a copy of row values without mutating the
     * stored row or consuming default/sequence expressions. Used while
     * validating a later ALTER TABLE ADD COLUMN against pending changes in the
     * same transaction.
     */
    public Value[] redoForValidation(ServerSession session, Table table, Value[] values) {
        return redoForValidation(session, table, values,
                new Column.AlterValidationContext(session));
    }

    public Value[] redoForValidation(ServerSession session, Table table, Value[] values,
            Column.AlterValidationContext validationContext) {
        return redoInternal(session, table, values, true, validationContext);
    }

    private static int parseChangeTypePosition(String columns) {
        if (columns.startsWith(V2_PREFIX)) {
            int pos = V2_PREFIX.length();
            int sep = columns.indexOf(':', pos);
            return Integer.parseInt(columns.substring(pos, sep));
        }
        int index = columns.indexOf(',');
        return Integer.parseInt(columns.substring(0, index));
    }

    private static String parseChangeTypeSql(String columns) {
        if (columns.startsWith(V2_PREFIX)) {
            int pos = V2_PREFIX.length();
            int sep1 = columns.indexOf(':', pos);
            pos = sep1 + 1;
            int sep2 = columns.indexOf(':', pos);
            int len = Integer.parseInt(columns.substring(pos, sep2));
            return columns.substring(sep2 + 1, sep2 + 1 + len);
        }
        int index = columns.indexOf(',');
        return columns.substring(index + 1);
    }

    private static int parseAddPosition(String columns) {
        if (columns.startsWith(V2_PREFIX)) {
            int pos = V2_PREFIX.length();
            int sep = columns.indexOf(':', pos);
            return Integer.parseInt(columns.substring(pos, sep));
        }
        int index = columns.indexOf(',');
        return Integer.parseInt(index >= 0 ? columns.substring(0, index) : columns);
    }

    private static ArrayList<String> parseAddColumns(String columns) {
        int position;
        ArrayList<String> columnSqls = new ArrayList<>();
        if (columns.startsWith(V2_PREFIX)) {
            int pos = V2_PREFIX.length();
            int sep = columns.indexOf(':', pos);
            position = Integer.parseInt(columns.substring(pos, sep));
            pos = sep + 1;
            while (pos < columns.length()) {
                sep = columns.indexOf(':', pos);
                int len = Integer.parseInt(columns.substring(pos, sep));
                columnSqls.add(columns.substring(sep + 1, sep + 1 + len));
                pos = sep + 1 + len;
            }
        } else {
            String[] a = StringUtils.arraySplit(columns, ',');
            position = Integer.parseInt(a[0]);
            for (int i = 1; i < a.length; i++) {
                columnSqls.add(a[i]);
            }
        }
        return columnSqls;
    }

    public boolean isAddColumn() {
        return alterType == SQLStatement.ALTER_TABLE_ADD_COLUMN;
    }

    public boolean isDropColumn() {
        return alterType == SQLStatement.ALTER_TABLE_DROP_COLUMN;
    }

    public boolean isChangeType() {
        return alterType == SQLStatement.ALTER_TABLE_ALTER_COLUMN_CHANGE_TYPE;
    }

    public boolean sameDefinition(TableAlterHistoryRecord other) {
        return other != null && alterType == other.alterType
                && (columns == null ? other.columns == null : columns.equals(other.columns));
    }

    public int getAddColumnPosition() {
        return isAddColumn() ? parseAddPosition(columns) : -1;
    }

    public int getAddColumnCount() {
        return isAddColumn() ? parseAddColumns(columns).size() : 0;
    }

    public int getDropColumnPosition() {
        if (!isDropColumn()) {
            return -1;
        }
        return Integer.parseInt(columns);
    }

    public int getChangeTypePosition() {
        return isChangeType() ? parseChangeTypePosition(columns) : -1;
    }

    private volatile int changeTypeTargetValueType = Integer.MIN_VALUE;

    private int getChangeTypeTargetValueType(ServerSession session) {
        int valueType = changeTypeTargetValueType;
        if (valueType == Integer.MIN_VALUE) {
            Column column = (Column) session.getParser().parseColumnForTable(
                    parseChangeTypeSql(columns));
            valueType = column.getType();
            changeTypeTargetValueType = valueType;
        }
        return valueType;
    }

    public boolean matchesChangeTypeAt(ServerSession session, Value[] values, int position) {
        if (!isChangeType()) {
            return true;
        }
        if (values == null) {
            return false;
        }
        if (position < 0 || position >= values.length) {
            return false;
        }
        Value v = values[position];
        // A NULL value is compatible with any column type, so it is not
        // evidence that the CHANGE TYPE already ran on this row.
        if (v == null || v == ValueNull.INSTANCE) {
            return false;
        }
        return v.getType() == getChangeTypeTargetValueType(session);
    }

    /**
     * Change in physical column count caused by this history record.
     */
    public int getColumnCountDelta() {
        if (alterType == SQLStatement.ALTER_TABLE_DROP_COLUMN) {
            return -1;
        } else if (alterType == SQLStatement.ALTER_TABLE_ADD_COLUMN) {
            return parseAddColumns(columns).size();
        }
        return 0;
    }

    /**
     * Whether a row value array's type at this record's changed column already
     * matches the target type recorded for ALTER COLUMN CHANGE TYPE.
     */
    public boolean matchesChangeType(ServerSession session, Value[] values) {
        if (alterType != SQLStatement.ALTER_TABLE_ALTER_COLUMN_CHANGE_TYPE) {
            return true;
        }
        if (values == null) {
            return false;
        }
        return matchesChangeTypeAt(session, values, parseChangeTypePosition(columns));
    }

    private Value[] redoInternal(ServerSession session, Table table, Value[] values,
            boolean validationOnly) {
        return redoInternal(session, table, values, validationOnly,
                validationOnly ? new Column.AlterValidationContext(session) : null);
    }

    private Value[] redoInternal(ServerSession session, Table table, Value[] values,
            boolean validationOnly, Column.AlterValidationContext validationContext) {
        if (alterType == SQLStatement.ALTER_TABLE_DROP_COLUMN) {
            int position = Integer.parseInt(columns);
            int len = values.length;
            if (len == 1)
                return new Value[0];
            Value[] newValues = new Value[len - 1];
            System.arraycopy(values, 0, newValues, 0, position);
            System.arraycopy(values, position + 1, newValues, position, len - position - 1);
            return newValues;
        } else if (alterType == SQLStatement.ALTER_TABLE_ALTER_COLUMN_CHANGE_TYPE) {
            int position;
            String sql;
            if (columns.startsWith(V2_PREFIX)) {
                int pos = V2_PREFIX.length();
                int sep1 = columns.indexOf(':', pos);
                position = Integer.parseInt(columns.substring(pos, sep1));
                pos = sep1 + 1;
                int sep2 = columns.indexOf(':', pos);
                int len = Integer.parseInt(columns.substring(pos, sep2));
                sql = columns.substring(sep2 + 1, sep2 + 1 + len);
            } else {
                int index = columns.indexOf(',');
                position = Integer.parseInt(columns.substring(0, index));
                sql = columns.substring(index + 1);
            }
            Column column = (Column) session.getParser().parseColumnForTable(sql);
            if (validationOnly) {
                Value[] result = values.clone();
                result[position] = column.convert(result[position]);
                return result;
            }
            values[position] = column.convert(values[position]);
            return values;
        } else if (alterType == SQLStatement.ALTER_TABLE_ADD_COLUMN) {
            int position;
            ArrayList<String> columnSqls = new ArrayList<>();
            if (columns.startsWith(V2_PREFIX)) {
                int pos = V2_PREFIX.length();
                int sep = columns.indexOf(':', pos);
                position = Integer.parseInt(columns.substring(pos, sep));
                pos = sep + 1;
                while (pos < columns.length()) {
                    sep = columns.indexOf(':', pos);
                    int len = Integer.parseInt(columns.substring(pos, sep));
                    columnSqls.add(columns.substring(sep + 1, sep + 1 + len));
                    pos = sep + 1 + len;
                }
            } else {
                String[] a = StringUtils.arraySplit(columns, ',');
                position = Integer.parseInt(a[0]);
                for (int i = 1; i < a.length; i++) {
                    columnSqls.add(a[i]);
                }
            }
            int len = columnSqls.size() + values.length;
            Value[] newValues = new Value[len];
            System.arraycopy(values, 0, newValues, 0, position);
            System.arraycopy(values, position, newValues, position + columnSqls.size(),
                    values.length - position);
            Row row = new Row(newValues);
            for (String columnSql : columnSqls) {
                Column column = (Column) session.getParser().parseColumnForTable(columnSql);
                if (validationOnly) {
                    // Replaying history records for validation must be strictly
                    // side-effect-free. Unknown defaults, computed columns and
                    // side-effecting CHECK expressions are deferred until after
                    // real materialization instead of being approximated as NULL.
                    if (!column.canValidateForAlter(session)) {
                        validationContext.deferValidation();
                        return values;
                    }
                    Value value = null;
                    Value converted = column.validateForAlter(session, value,
                            validationContext);
                    if (converted == null || validationContext.isDeferred()) {
                        validationContext.deferValidation();
                        return values;
                    }
                    value = converted;
                    newValues[position++] = value;
                    row.setValue(position - 1, value);
                    continue;
                }
                Value value = null;
                if (column.isComputed()) {
                    // force updating the value
                    value = column.computeValue(session, table, row);
                    if (value == null) {
                        value = com.lealone.db.value.ValueNull.INSTANCE;
                    }
                }
                Value v2 = column.validateConvertUpdateSequence(session, value);
                if (v2 != value) {
                    value = v2;
                }
                newValues[position++] = value;
                row.setValue(position - 1, value);
            }
            return newValues;
        }
        return values;
    }
}
