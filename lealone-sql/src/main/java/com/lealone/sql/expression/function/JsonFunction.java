/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.sql.expression.function;

import java.util.HashSet;

import com.lealone.common.util.StatementBuilder;
import com.lealone.db.Database;
import com.lealone.db.session.ServerSession;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueNull;
import com.lealone.db.value.ValueString;
import com.lealone.sql.expression.Expression;
import com.lealone.sql.expression.ValueExpression;
import com.lealone.sql.expression.condition.ConditionIsJson;

/**
 * SQL/JSON scalar constructors {@code JSON_OBJECT(...)} and {@code JSON_ARRAY(...)}.
 */
public class JsonFunction extends BuiltInFunction {

    public static final int OBJECT = 1;
    public static final int ARRAY = 2;

    private final int kind;
    private final Expression[] keyExpressions;
    private final boolean nullOnNull;
    private final boolean uniqueKeys;

    public JsonFunction(Database database, int kind, Expression[] keys, Expression[] values,
            boolean nullOnNull, boolean uniqueKeys) {
        super(database, createInfo(kind, values.length));
        this.kind = kind;
        this.keyExpressions = keys;
        this.args = values;
        this.nullOnNull = nullOnNull;
        this.uniqueKeys = uniqueKeys;
        this.dataType = Value.STRING;
        this.scale = 0;
        this.precision = Integer.MAX_VALUE;
        this.displaySize = Integer.MAX_VALUE;
    }

    private static FunctionInfo createInfo(int kind, int parameterCount) {
        FunctionInfo info = new FunctionInfo();
        info.name = kind == OBJECT ? "JSON_OBJECT" : "JSON_ARRAY";
        info.type = kind == OBJECT ? 9001 : 9002;
        info.dataType = Value.STRING;
        info.parameterCount = parameterCount;
        info.nullIfParameterIsNull = false;
        info.deterministic = true;
        return info;
    }

    @Override
    protected void checkParameterCount(int len) {
        // Arguments are validated by the parser.
    }

    @Override
    public Value getValue(ServerSession session) {
        if (kind == OBJECT) {
            return getObjectValue(session);
        }
        return getArrayValue(session);
    }

    private Value getArrayValue(ServerSession session) {
        StringBuilder buff = new StringBuilder("[");
        boolean first = true;
        for (Expression e : args) {
            Value v = e.getValue(session);
            if (v == ValueNull.INSTANCE && !nullOnNull) {
                continue;
            }
            if (!first) {
                buff.append(", ");
            }
            first = false;
            buff.append(JsonFunctionSupport.jsonValue(v));
        }
        buff.append(']');
        String text = buff.toString();
        JsonFunctionSupport.validate(session, text, ConditionIsJson.ARRAY, false);
        return ValueString.get(text);
    }

    private Value getObjectValue(ServerSession session) {
        StringBuilder buff = new StringBuilder("{");
        HashSet<String> keys = uniqueKeys ? new HashSet<>() : null;
        boolean first = true;
        for (int i = 0; i < args.length; i++) {
            Value k = keyExpressions[i].getValue(session);
            if (k == ValueNull.INSTANCE) {
                throw JsonFunctionSupport.nullKeyException();
            }
            String key = k.getString();
            if (key == null) {
                throw JsonFunctionSupport.nullKeyException();
            }
            Value v = args[i].getValue(session);
            if (v == ValueNull.INSTANCE && !nullOnNull) {
                continue;
            }
            if (keys != null && !keys.add(key)) {
                throw JsonFunctionSupport.duplicateKeyException(key);
            }
            if (!first) {
                buff.append(", ");
            }
            first = false;
            buff.append(JsonFunctionSupport.quote(key)).append(" : ")
                    .append(JsonFunctionSupport.jsonValue(v));
        }
        buff.append('}');
        String text = buff.toString();
        JsonFunctionSupport.validate(session, text, ConditionIsJson.OBJECT, uniqueKeys);
        return ValueString.get(text);
    }

    @Override
    public Expression optimize(ServerSession session) {
        boolean allConst = true;
        for (int i = 0; i < args.length; i++) {
            args[i] = args[i].optimize(session);
            if (!args[i].isConstant()) {
                allConst = false;
            }
            if (keyExpressions != null) {
                keyExpressions[i] = keyExpressions[i].optimize(session);
                if (!keyExpressions[i].isConstant()) {
                    allConst = false;
                }
            }
        }
        dataType = Value.STRING;
        scale = 0;
        precision = Integer.MAX_VALUE;
        displaySize = Integer.MAX_VALUE;
        if (allConst) {
            return ValueExpression.get(getValue(session));
        }
        return this;
    }

    @Override
    public void getSQL(StatementBuilder sql) {
        sql.append(kind == OBJECT ? "JSON_OBJECT(" : "JSON_ARRAY(");
        for (int i = 0; i < args.length; i++) {
            if (i > 0) {
                sql.append(", ");
            }
            if (kind == OBJECT && keyExpressions != null) {
                keyExpressions[i].getSQL(sql);
                sql.append(" VALUE ");
            }
            args[i].getSQL(sql);
        }
        if (!nullOnNull) {
            sql.append(" ABSENT ON NULL");
        }
        if (kind == OBJECT && uniqueKeys) {
            sql.append(" WITH UNIQUE KEYS");
        }
        sql.append(')');
    }

    @Override
    public int getCost() {
        int cost = 3;
        for (Expression e : args) {
            cost += e.getCost();
        }
        if (keyExpressions != null) {
            for (Expression e : keyExpressions) {
                cost += e.getCost();
            }
        }
        return cost;
    }
}
