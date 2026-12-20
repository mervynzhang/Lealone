/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.sql.ddl;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.auth.Right;
import com.lealone.db.schema.Schema;
import com.lealone.db.schema.Sequence;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.sql.SQLStatement;
import com.lealone.sql.expression.Expression;
import com.lealone.transaction.Transaction;

/**
 * This class represents the statement
 * ALTER SEQUENCE
 * 
 * @author H2 Group
 * @author zhh
 */
public class AlterSequence extends SchemaStatement {

    private Table table;
    private Sequence sequence;
    private Expression start;
    private Expression increment;
    private Boolean cycle;
    private Expression minValue;
    private Expression maxValue;
    private Expression cacheSize;
    private Boolean transactional;
    private boolean setvalSet;
    private long setvalValue;
    private boolean setvalCalled;

    public AlterSequence(ServerSession session, Schema schema) {
        super(session, schema);
    }

    @Override
    public int getType() {
        return SQLStatement.ALTER_SEQUENCE;
    }

    public void setSequence(Sequence sequence) {
        this.sequence = sequence;
    }

    public void setColumn(Column column) {
        table = column.getTable();
        sequence = column.getSequence();
        if (sequence == null) {
            throw DbException.get(ErrorCode.SEQUENCE_NOT_FOUND_1, column.getSQL());
        }
    }

    public void setStartWith(Expression start) {
        this.start = start;
    }

    public void setIncrement(Expression increment) {
        this.increment = increment;
    }

    public void setCycle(Boolean cycle) {
        this.cycle = cycle;
    }

    public void setMinValue(Expression minValue) {
        this.minValue = minValue;
    }

    public void setMaxValue(Expression maxValue) {
        this.maxValue = maxValue;
    }

    public void setCacheSize(Expression cacheSize) {
        this.cacheSize = cacheSize;
    }

    public void setTransactional(boolean transactional) {
        this.transactional = transactional;
    }

    public void setSetval(long value, boolean called) {
        this.setvalSet = true;
        this.setvalValue = value;
        this.setvalCalled = called;
    }

    @Override
    public int update() {
        if (table != null) {
            session.getUser().checkRight(table, Right.ALL);
        }
        sequence = sequence.resolveLiveSequence(session);
        if (sequence.isTemporary()) {
            // 临时隐藏序列没有meta row/schema TDO对象。原地修改(Column/SequenceValue
            // 持有同一引用)，并注册可回滚快照；不能调用schema.update/发布liveReplacement，
            // 否则会污染schema TDO或让临时序列被误当成持久对象。
            Sequence snapshot = sequence.copy();
            try {
                applyModifications(sequence);
            } catch (Throwable t) {
                sequence.restoreFromSnapshot(snapshot);
                throw t;
            }
            Transaction tx = session.getTransaction();
            if (tx != null) {
                tx.addRollbackListener(() -> sequence.restoreFromSnapshot(snapshot));
            }
            return 0;
        }
        sequence.tryLock(session, false);
        Sequence newSequence = sequence.copy();
        applyModifications(newSequence);
        newSequence.setOldSequence(sequence);
        schema.update(session, newSequence, sequence.getOldRow(), sequence.getLock());
        // 锁的所有权已经交给schema.update注册的事务handler，旧Sequence对象
        // 不能再保留本次DDL的锁token，否则之后的NEXTVAL/INSERT复用旧对象时
        // 会误把保留到事务结束的schema/row锁提前释放。
        sequence.clearLockStateAfterUpdate();
        // ALTER SEQUENCE的schema/row锁必须保持到事务结束，由事务提交或回滚
        // 触发update handler；非事务序列也不能在事务中途释放锁并提升DDL快照。
        return 0;
    }

    private void applyModifications(Sequence target) {
        if (cycle != null) {
            target.setCycle(cycle);
        }
        if (cacheSize != null) {
            long size = cacheSize.optimize(session).getValue(session).getLong();
            target.setCacheSize(size);
        }
        if (transactional != null) {
            target.setTransactional(transactional.booleanValue());
        }
        if (start != null || minValue != null || maxValue != null || increment != null) {
            Long startValue = getLong(start);
            Long min = getLong(minValue);
            Long max = getLong(maxValue);
            Long inc = getLong(increment);
            target.modify(startValue, min, max, inc);
        }
        if (setvalSet) {
            target.applySetval(setvalValue, setvalCalled);
        }
    }

    private Long getLong(Expression expr) {
        return CreateSequence.getLong(session, expr);
    }
}
