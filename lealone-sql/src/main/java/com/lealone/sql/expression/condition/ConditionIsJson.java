/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.sql.expression.condition;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

import com.lealone.common.exceptions.DbException;
import com.lealone.common.util.StatementBuilder;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.session.ServerSession;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueBoolean;
import com.lealone.db.value.ValueNull;
import com.lealone.sql.expression.Expression;
import com.lealone.sql.expression.ValueExpression;
import com.lealone.sql.expression.visitor.ExpressionVisitor;

/**
 * The SQL/JSON predicate {@code expr IS [NOT] JSON [VALUE|ARRAY|OBJECT|SCALAR]
 * [WITH|WITHOUT UNIQUE KEYS]}.
 */
public class ConditionIsJson extends Condition {

    public static final int VALUE = 0;
    public static final int ARRAY = 1;
    public static final int OBJECT = 2;
    public static final int SCALAR = 3;

    private Expression expression;
    private final int jsonType;
    private final boolean uniqueKeys;
    private final boolean not;

    public ConditionIsJson(Expression expression, int jsonType, boolean uniqueKeys, boolean not) {
        this.expression = expression;
        this.jsonType = jsonType;
        this.uniqueKeys = uniqueKeys;
        this.not = not;
    }

    public Expression getExpression() {
        return expression;
    }

    public int getJsonType() {
        return jsonType;
    }

    public boolean isUniqueKeys() {
        return uniqueKeys;
    }

    public boolean isNot() {
        return not;
    }

    @Override
    public Expression getNotIfPossible(ServerSession session) {
        return new ConditionIsJson(expression, jsonType, uniqueKeys, !not);
    }

    @Override
    public Value getValue(ServerSession session) {
        Value v = expression.getValue(session);
        if (v == ValueNull.INSTANCE) {
            return ValueNull.INSTANCE;
        }
        String text;
        int type = v.getType();
        if (type == Value.BYTES) {
            try {
                text = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(v.getBytes())).toString();
            } catch (CharacterCodingException e) {
                throw DbException.get(ErrorCode.DATA_CONVERSION_ERROR_1,
                        "invalid UTF-8 in IS JSON bytea operand");
            }
        } else if (isSupportedType(type)) {
            text = v.getString();
        } else {
            throw invalidType();
        }
        int expected;
        switch (jsonType) {
        case ARRAY:
            expected = JsonValidator.VALUE_ARRAY;
            break;
        case OBJECT:
            expected = JsonValidator.VALUE_OBJECT;
            break;
        case SCALAR:
            expected = JsonValidator.VALUE_SCALAR;
            break;
        default:
            expected = 0;
            break;
        }
        boolean valid = JsonValidator.isValid(text, expected, uniqueKeys);
        if (not) {
            valid = !valid;
        }
        return ValueBoolean.get(valid);
    }

    private static boolean isSupportedType(int type) {
        switch (type) {
        case Value.STRING:
        case Value.STRING_FIXED:
        case Value.STRING_IGNORECASE:
        case Value.CLOB:
        case Value.BYTES:
            return true;
        default:
            return false;
        }
    }

    private DbException invalidType() {
        return DbException.get(ErrorCode.DATA_CONVERSION_ERROR_1,
                "IS JSON requires a character or binary string: " + expression.getSQL());
    }

    @Override
    public Expression optimize(ServerSession session) {
        expression = expression.optimize(session);
        int type = expression.getType();
        if (type != Value.UNKNOWN && type != Value.NULL && !isSupportedType(type)) {
            throw invalidType();
        }
        if (expression.isConstant()) {
            Value v = getValue(session);
            return ValueExpression.get(v);
        }
        return this;
    }

    @Override
    public void getSQL(StatementBuilder sql) {
        sql.enBegin();
        expression.getSQL(sql);
        sql.append(not ? " IS NOT JSON" : " IS JSON");
        switch (jsonType) {
        case ARRAY:
            sql.append(" ARRAY");
            break;
        case OBJECT:
            sql.append(" OBJECT");
            break;
        case SCALAR:
            sql.append(" SCALAR");
            break;
        default:
            break;
        }
        if (uniqueKeys) {
            sql.append(" WITH UNIQUE KEYS");
        }
        sql.enEnd();
    }

    @Override
    public int getCost() {
        return expression.getCost() + 1;
    }

    @Override
    public <R> R accept(ExpressionVisitor<R> visitor) {
        return visitor.visitConditionIsJson(this);
    }
}
