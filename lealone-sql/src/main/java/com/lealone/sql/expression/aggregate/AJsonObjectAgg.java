/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.sql.expression.aggregate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;

import com.lealone.common.exceptions.DbException;
import com.lealone.common.util.StatementBuilder;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.session.ServerSession;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueArray;
import com.lealone.db.value.ValueNull;
import com.lealone.db.value.ValueString;
import com.lealone.sql.expression.Calculator;
import com.lealone.sql.expression.Expression;
import com.lealone.sql.expression.ExpressionList;
import com.lealone.sql.expression.condition.ConditionIsJson;
import com.lealone.sql.expression.function.JsonFunctionSupport;
import com.lealone.sql.query.Select;

/**
 * SQL/JSON {@code JSON_OBJECTAGG(key VALUE value [ABSENT ON NULL | NULL ON NULL]
 * [WITH UNIQUE KEYS | WITHOUT UNIQUE KEYS])}.
 */
public class AJsonObjectAgg extends BuiltInAggregate {

    private Expression keyExpression;
    private Expression valueExpression;
    private final boolean nullOnNull;
    private final boolean uniqueKeys;

    public AJsonObjectAgg(Expression keyExpression, Expression valueExpression, Select select,
            boolean nullOnNull, boolean uniqueKeys) {
        super(-1, new ExpressionList(new Expression[] { keyExpression, valueExpression }), select,
                false);
        this.keyExpression = keyExpression;
        this.valueExpression = valueExpression;
        this.nullOnNull = nullOnNull;
        this.uniqueKeys = uniqueKeys;
        this.dataType = Value.STRING;
    }

    @Override
    public Expression optimize(ServerSession session) {
        on = on.optimize(session);
        Expression[] list = ((ExpressionList) on).getList();
        keyExpression = list[0];
        valueExpression = list[1];
        dataType = Value.STRING;
        scale = 0;
        precision = Integer.MAX_VALUE;
        displaySize = Integer.MAX_VALUE;
        return this;
    }

    @Override
    protected AggregateData createAggregateData() {
        return new AggregateDataJsonObject();
    }

    @Override
    public void calculate(Calculator calculator) {
        // No distributed post-aggregation calculation is required.
    }

    @Override
    public Value getValue(ServerSession session) {
        HashMap<Expression, Object> group = select.getCurrentGroup();
        if (group == null) {
            throw DbException.get(ErrorCode.INVALID_USE_OF_AGGREGATE_FUNCTION_1, getSQL());
        }
        AggregateData data = (AggregateData) group.get(this);
        if (data == null) {
            data = createAggregateData();
        }
        return data.getValue(session);
    }

    @Override
    public Value getMergedValue(ServerSession session) {
        return getValue(session);
    }

    @Override
    public void getSQL(StatementBuilder sql) {
        sql.append("JSON_OBJECTAGG(");
        keyExpression.getSQL(sql);
        sql.append(" VALUE ");
        valueExpression.getSQL(sql);
        if (!nullOnNull) {
            sql.append(" ABSENT ON NULL");
        }
        if (uniqueKeys) {
            sql.append(" WITH UNIQUE KEYS");
        }
        sql.append(')');
    }

    private String validateKey(Value keyValue) {
        if (keyValue == ValueNull.INSTANCE) {
            throw JsonFunctionSupport.nullKeyException();
        }
        String key = keyValue.getString();
        if (key == null) {
            throw JsonFunctionSupport.nullKeyException();
        }
        return key;
    }

    public class AggregateDataJsonObject extends AggregateData {

        private ArrayList<String[]> entries;
        private HashSet<String> keys;
        private boolean rowSeen;

        private void addEntry(String key, String valueRaw) {
            if (uniqueKeys) {
                if (keys == null) {
                    keys = new HashSet<>();
                }
                if (!keys.add(key)) {
                    throw JsonFunctionSupport.duplicateKeyException(key);
                }
            }
            if (entries == null) {
                entries = new ArrayList<>();
            }
            entries.add(new String[] { key, valueRaw });
        }

        @Override
        public void add(ServerSession session, Value v) {
            rowSeen = true;
            Value[] pair = ((ValueArray) v).getList();
            // The key is validated even when the value is skipped by ABSENT ON NULL.
            String key = validateKey(pair[0]);
            Value value = pair[1];
            if (value == ValueNull.INSTANCE && !nullOnNull) {
                return;
            }
            addEntry(key, JsonFunctionSupport.jsonValue(value));
        }

        @Override
        Value getValue(ServerSession session) {
            if (!rowSeen) {
                return ValueNull.INSTANCE;
            }
            StringBuilder buff = new StringBuilder("{");
            if (entries != null) {
                for (int i = 0, size = entries.size(); i < size; i++) {
                    if (i > 0) {
                        buff.append(", ");
                    }
                    String[] entry = entries.get(i);
                    buff.append(JsonFunctionSupport.quote(entry[0])).append(" : ")
                            .append(entry[1]);
                }
            }
            String text = buff.append('}').toString();
            JsonFunctionSupport.validate(session, text, ConditionIsJson.OBJECT, uniqueKeys);
            return ValueString.get(text);
        }

        @Override
        void merge(ServerSession session, Value v) {
            if (v == ValueNull.INSTANCE) {
                return;
            }
            rowSeen = true;
            if (v.getType() == Value.ARRAY) {
                for (Value element : ((ValueArray) v).getList()) {
                    add(session, element);
                }
                return;
            }
            String text = v.getString();
            if (text == null) {
                return;
            }
            for (String[] member : JsonFunctionSupport.splitJsonObject(text)) {
                String key = member[0];
                String valueRaw = member[1];
                if (!nullOnNull && "null".equals(valueRaw.trim())) {
                    continue;
                }
                addEntry(key, valueRaw);
            }
        }

        @Override
        Value getMergedValue(ServerSession session) {
            return getValue(session);
        }
    }
}
