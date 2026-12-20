/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.sql.expression.aggregate;

import java.util.ArrayList;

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
import com.lealone.sql.expression.condition.ConditionIsJson;
import com.lealone.sql.expression.function.JsonFunctionSupport;
import com.lealone.sql.query.Select;

/**
 * SQL/JSON {@code JSON_ARRAYAGG(value [ABSENT ON NULL | NULL ON NULL])}.
 */
public class AJsonArrayAgg extends BuiltInAggregate {

    private final boolean nullOnNull;

    public AJsonArrayAgg(Expression value, Select select, boolean nullOnNull) {
        super(-1, value, select, false);
        this.nullOnNull = nullOnNull;
        this.dataType = Value.STRING;
    }

    @Override
    public Expression optimize(ServerSession session) {
        on = on.optimize(session);
        dataType = Value.STRING;
        scale = 0;
        precision = Integer.MAX_VALUE;
        displaySize = Integer.MAX_VALUE;
        return this;
    }

    @Override
    protected AggregateData createAggregateData() {
        return new AggregateDataJsonArray();
    }

    @Override
    public void calculate(Calculator calculator) {
        // No distributed post-aggregation calculation is required.
    }

    @Override
    public Value getValue(ServerSession session) {
        java.util.HashMap<Expression, Object> group = select.getCurrentGroup();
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
        sql.append("JSON_ARRAYAGG(");
        on.getSQL(sql);
        if (!nullOnNull) {
            sql.append(" ABSENT ON NULL");
        }
        sql.append(')');
    }

    public class AggregateDataJsonArray extends AggregateData {

        private ArrayList<String> elements;
        private boolean rowSeen;

        @Override
        public void add(ServerSession session, Value v) {
            rowSeen = true;
            if (v == ValueNull.INSTANCE && !nullOnNull) {
                return;
            }
            if (elements == null) {
                elements = new ArrayList<>();
            }
            elements.add(JsonFunctionSupport.jsonValue(v));
        }

        @Override
        Value getValue(ServerSession session) {
            if (!rowSeen) {
                return ValueNull.INSTANCE;
            }
            StringBuilder buff = new StringBuilder("[");
            if (elements != null) {
                for (int i = 0, size = elements.size(); i < size; i++) {
                    if (i > 0) {
                        buff.append(", ");
                    }
                    buff.append(elements.get(i));
                }
            }
            String text = buff.append(']').toString();
            JsonFunctionSupport.validate(session, text, ConditionIsJson.ARRAY, false);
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
            for (String element : JsonFunctionSupport.splitJsonArray(text)) {
                if (!nullOnNull && "null".equals(element.trim())) {
                    continue;
                }
                if (elements == null) {
                    elements = new ArrayList<>();
                }
                elements.add(element);
            }
        }

        @Override
        Value getMergedValue(ServerSession session) {
            return getValue(session);
        }
    }
}
