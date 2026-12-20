/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.sql.expression.aggregate;

import com.lealone.common.util.StatementBuilder;
import com.lealone.db.session.ServerSession;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueNull;
import com.lealone.sql.expression.Calculator;
import com.lealone.sql.expression.Expression;
import com.lealone.sql.query.Select;

/**
 * ANY_VALUE(x) aggregate (PostgreSQL 16 compatibility). Returns an arbitrary
 * non-null value from the group, or NULL if all values are NULL.
 */
public class AAnyValue extends BuiltInAggregate {

    public AAnyValue(int type, Expression on, Select select, boolean distinct) {
        super(type, on, select, distinct);
    }

    @Override
    public Expression optimize(ServerSession session) {
        super.optimize(session);
        return this;
    }

    @Override
    protected AggregateData createAggregateData() {
        return new AggregateDataAnyValue();
    }

    @Override
    public void calculate(Calculator calculator) {
        // Like MIN/MAX, ANY_VALUE needs no post-aggregation calculation.
    }

    @Override
    public void getSQL(StatementBuilder sql) {
        getSQL("ANY_VALUE", sql);
    }

    public class AggregateDataAnyValue extends AggregateData {

        private Value value;

        @Override
        public void add(ServerSession session, Value v) {
            if (v == ValueNull.INSTANCE) {
                return;
            }
            // ANY_VALUE picks an arbitrary row; DISTINCT has no effect on the result,
            // so no per-group distinct set is retained.
            if (value == null) {
                value = v;
            }
        }

        @Override
        Value getValue(ServerSession session) {
            if (value == null) {
                return ValueNull.INSTANCE;
            }
            return value.convertTo(dataType);
        }

        @Override
        void merge(ServerSession session, Value v) {
            if (v == ValueNull.INSTANCE) {
                return;
            }
            if (value == null) {
                value = v;
            }
        }

        @Override
        Value getMergedValue(ServerSession session) {
            if (value == null) {
                return ValueNull.INSTANCE;
            }
            return value.convertTo(dataType);
        }
    }
}
