/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.db.schema;

import java.math.BigInteger;
import java.util.HashSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.DbObjectType;
import com.lealone.db.TransactionalDbObjects;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.lock.Lock;
import com.lealone.db.row.Row;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.SessionStatus;
import com.lealone.transaction.Transaction;

/**
 * A sequence is created using the statement
 * CREATE SEQUENCE
 *
 * @author H2 Group
 * @author zhh
 */
public class Sequence extends SchemaObjectBase {

    /**
     * The default cache size for sequences.
     */
    private static final int DEFAULT_CACHE_SIZE = 32;

    private AtomicLong value;
    private long valueWithMargin;
    private long increment;
    private long cacheSize;
    private long minValue;
    private long maxValue;
    private boolean cycle;
    private boolean belongsToTable;
    private boolean transactional;
    // 持久化时起始值已经越过maxValue/minValue(非cycle序列已耗尽，cycle序列已用完本轮缓存)。
    // 通过CACHE负数标记持久化，重新打开时仍能保持这个状态，避免重复返回边界值。
    private boolean frontierExhausted;
    private boolean persistOutOfBounds;
    // frontierExhausted为true时记录真正耗尽的最后一个值(而不是当前边界)，
    // 这样缩容边界后真实frontier不会丢失，再扩容时不会重复返回已经发过的值。
    private long exhaustedFrontier;
    private boolean hasExhaustedFrontier;

    /**
     * The last valueWithMargin we flushed. We do a little dance with this to avoid an ABBA deadlock.
     */
    private long lastFlushValueWithMargin;
    private boolean lastFlushOutOfBounds;
    private boolean hasFlushed;

    /**
     * Creates a new sequence for an auto-increment column.
     *
     * @param schema the schema
     * @param id the object id
     * @param name the sequence name
     * @param startValue the first value to return
     * @param increment the increment count
     */
    public Sequence(Schema schema, int id, String name, long startValue, long increment) {
        this(schema, id, name, startValue, increment, null, null, null, false, true);
    }

    /**
     * Creates a new sequence.
     *
     * @param schema the schema
     * @param id the object id
     * @param name the sequence name
     * @param startValue the first value to return
     * @param increment the increment count
     * @param cacheSize the number of entries to pre-fetch
     * @param minValue the minimum value
     * @param maxValue the maximum value
     * @param cycle whether to jump back to the min value if needed
     * @param belongsToTable whether this sequence belongs to a table (for
     *            auto-increment columns)
     */
    public Sequence(Schema schema, int id, String name, Long startValue, Long increment, Long cacheSize,
            Long minValue, Long maxValue, boolean cycle, boolean belongsToTable) {
        super(schema, id, name);
        this.increment = increment != null ? increment : 1;
        this.minValue = minValue != null ? minValue : getDefaultMinValue(startValue, this.increment);
        this.maxValue = maxValue != null ? maxValue : getDefaultMaxValue(startValue, this.increment);
        Long value = startValue != null ? startValue : getDefaultStartValue(this.increment);
        boolean outOfBounds = false;
        if (cacheSize != null) {
            if (cacheSize < 0) {
                outOfBounds = true;
                cacheSize = -cacheSize - 1;
            }
            this.cacheSize = Math.max(1, cacheSize);
        } else {
            this.cacheSize = DEFAULT_CACHE_SIZE;
        }
        this.cycle = cycle;
        this.belongsToTable = belongsToTable;
        this.frontierExhausted = outOfBounds;
        if (outOfBounds) {
            // CACHE为负数说明持久化时序列已耗尽，START WITH记录的是真实耗尽frontier，
            // 缩容后再扩容时它可能超出当前min/max，恢复时保留为frontier并把内部value规范到边界
            this.exhaustedFrontier = value;
            this.hasExhaustedFrontier = true;
            long boundary = this.increment > 0 ? this.maxValue : this.minValue;
            if (!isValid(value, this.minValue, this.maxValue, this.increment)) {
                value = boundary;
            }
        }
        if (!isValid(value, this.minValue, this.maxValue, this.increment)) {
            throw DbException.get(ErrorCode.SEQUENCE_ATTRIBUTES_INVALID, name, String.valueOf(value),
                    String.valueOf(this.minValue), String.valueOf(this.maxValue),
                    String.valueOf(this.increment));
        }
        this.valueWithMargin = value;
        this.value = new AtomicLong(value.longValue());
        this.lastFlushValueWithMargin = this.value.get();
        this.lastFlushOutOfBounds = frontierExhausted;
        this.hasFlushed = true;
    }

    @Override
    public DbObjectType getType() {
        return DbObjectType.SEQUENCE;
    }

    /**
     * value在到达边界值之后、回绕之前会越界一个increment，所以复制内部状态时不能再校验属性是否合法。
     */
    private Sequence(Sequence source) {
        super(source.schema, source.id, source.name);
        // 临时隐藏序列(AUTO_INCREMENT/IDENTITY)不在schema TDO中，copy后必须保留
        // temporary标记，否则ALTER/RESTART会把它当成持久序列写入meta/TDO。
        this.temporary = source.temporary;
        this.value = new AtomicLong(source.value.get());
        this.valueWithMargin = source.valueWithMargin;
        this.increment = source.increment;
        this.cacheSize = source.cacheSize;
        this.minValue = source.minValue;
        this.maxValue = source.maxValue;
        this.cycle = source.cycle;
        this.belongsToTable = source.belongsToTable;
        this.transactional = source.transactional;
        this.lastFlushValueWithMargin = source.lastFlushValueWithMargin;
        this.lastFlushOutOfBounds = source.lastFlushOutOfBounds;
        this.hasFlushed = source.hasFlushed;
        this.frontierExhausted = source.frontierExhausted;
        this.persistOutOfBounds = source.persistOutOfBounds;
        this.exhaustedFrontier = source.exhaustedFrontier;
        this.hasExhaustedFrontier = source.hasExhaustedFrontier;
        setComment(source.getComment());
    }

    public Sequence copy() {
        Sequence live = getLiveTarget();
        if (live != this) {
            return live.copy();
        }
        return new Sequence(this);
    }

    /**
     * Copy the sequence as visible to the given session/transaction.
     * The no-argument {@link #copy()} follows only the latest committed live
     * alias; an uncommitted ALTER SEQUENCE in the current transaction is only
     * visible through session-aware methods such as this one.
     */
    public Sequence copy(ServerSession session) {
        Sequence live = resolveLiveSequence(session);
        if (live != this) {
            return live.copy();
        }
        return new Sequence(this);
    }

    public long getCurrentValue(ServerSession session) {
        Sequence live = resolveLiveSequence(session);
        if (live != this) {
            return live.getCurrentValue(session);
        }
        Sequence snapshot = rollbackSnapshot;
        if (session == null || transaction == session.getTransaction() || snapshot == null) {
            if (frontierExhausted)
                return hasExhaustedFrontier ? exhaustedFrontier
                        : (increment > 0 ? maxValue : minValue);
            return value.get() - increment;
        }
        if (snapshot.frontierExhausted)
            return snapshot.hasExhaustedFrontier ? snapshot.exhaustedFrontier
                    : (snapshot.increment > 0 ? snapshot.maxValue : snapshot.minValue);
        return snapshot.value.get() - snapshot.increment;
    }

    public boolean getBelongsToTable() {
        Sequence target = getLiveTarget();
        return target == this ? belongsToTable : target.getBelongsToTable();
    }

    public boolean getBelongsToTable(ServerSession session) {
        Sequence live = resolveLiveSequence(session);
        return live == this ? belongsToTable : live.getBelongsToTable();
    }

    public void setBelongsToTable(boolean b) {
        Sequence target = getLiveTarget();
        if (target != this) {
            target.setBelongsToTable(b);
            return;
        }
        this.belongsToTable = b;
    }

    public void setBelongsToTable(ServerSession session, boolean b) {
        Sequence live = resolveLiveSequence(session);
        if (live != this) {
            live.setBelongsToTable(b);
            return;
        }
        this.belongsToTable = b;
    }

    public boolean isTransactional() {
        Sequence target = getLiveTarget();
        return target == this ? transactional : target.isTransactional();
    }

    public boolean isTransactional(ServerSession session) {
        Sequence live = resolveLiveSequence(session);
        return live == this ? transactional : live.isTransactional();
    }

    public void setTransactional(boolean transactional) {
        Sequence target = getLiveTarget();
        if (target != this) {
            target.setTransactional(transactional);
            return;
        }
        this.transactional = transactional;
    }

    public void setTransactional(ServerSession session, boolean transactional) {
        Sequence live = resolveLiveSequence(session);
        if (live != this) {
            live.setTransactional(transactional);
            return;
        }
        this.transactional = transactional;
    }

    public long getCacheSize() {
        Sequence target = getLiveTarget();
        return target == this ? cacheSize : target.getCacheSize();
    }

    public long getCacheSize(ServerSession session) {
        Sequence live = resolveLiveSequence(session);
        return live == this ? cacheSize : live.getCacheSize();
    }

    public void setCacheSize(long cacheSize) {
        Sequence target = getLiveTarget();
        if (target != this) {
            target.setCacheSize(cacheSize);
            return;
        }
        this.cacheSize = Math.max(1, cacheSize);
    }

    public void setCacheSize(ServerSession session, long cacheSize) {
        Sequence live = resolveLiveSequence(session);
        if (live != this) {
            live.setCacheSize(cacheSize);
            return;
        }
        this.cacheSize = Math.max(1, cacheSize);
    }

    public long getIncrement() {
        Sequence target = getLiveTarget();
        return target == this ? increment : target.getIncrement();
    }

    public long getIncrement(ServerSession session) {
        Sequence live = resolveLiveSequence(session);
        return live == this ? increment : live.getIncrement();
    }

    public long getMinValue() {
        Sequence target = getLiveTarget();
        return target == this ? minValue : target.getMinValue();
    }

    public long getMinValue(ServerSession session) {
        Sequence live = resolveLiveSequence(session);
        return live == this ? minValue : live.getMinValue();
    }

    public long getMaxValue() {
        Sequence target = getLiveTarget();
        return target == this ? maxValue : target.getMaxValue();
    }

    public long getMaxValue(ServerSession session) {
        Sequence live = resolveLiveSequence(session);
        return live == this ? maxValue : live.getMaxValue();
    }

    public boolean getCycle() {
        Sequence target = getLiveTarget();
        return target == this ? cycle : target.getCycle();
    }

    public boolean getCycle(ServerSession session) {
        Sequence live = resolveLiveSequence(session);
        return live == this ? cycle : live.getCycle();
    }

    public void setCycle(boolean cycle) {
        Sequence target = getLiveTarget();
        if (target != this) {
            target.setCycle(cycle);
            return;
        }
        this.cycle = cycle;
    }

    public void setCycle(ServerSession session, boolean cycle) {
        Sequence live = resolveLiveSequence(session);
        if (live != this) {
            live.setCycle(cycle);
            return;
        }
        this.cycle = cycle;
    }

    /**
     * Allows the start value, increment, min value and max value to be updated
     * atomically, including atomic validation. Useful because setting these
     * attributes one after the other could otherwise result in an invalid
     * sequence state (e.g. min value > max value, start value < min value,
     * etc).
     *
     * @param startValue the new start value (<code>null</code> if no change)
     * @param minValue the new min value (<code>null</code> if no change)
     * @param maxValue the new max value (<code>null</code> if no change)
     * @param increment the new increment (<code>null</code> if no change)
     */
    /**
     * Apply PostgreSQL {@code setval(value, is_called)} semantics to this sequence copy.
     * {@code value} is the value last returned by nextval (or the next value when
     * {@code isCalled} is false). Bounds, CYCLE and exhausted state are honored.
     */
    public void applySetval(long setval, boolean isCalled) {
        // The persisted metadata is rewritten by schema.update() from
        // getCreateSQL(); reset the flush dedup baseline so the next nextval
        // writes the new margin instead of being treated as already flushed.
        hasFlushed = false;
        lastFlushValueWithMargin = 0;
        lastFlushOutOfBounds = false;
        if (setval < minValue || setval > maxValue) {
            throw DbException.get(ErrorCode.SEQUENCE_ATTRIBUTES_INVALID, getName(),
                    String.valueOf(setval), String.valueOf(minValue), String.valueOf(maxValue),
                    String.valueOf(increment));
        }
        if (!isCalled) {
            value.set(setval);
            valueWithMargin = setval;
            frontierExhausted = false;
            hasExhaustedFrontier = false;
            exhaustedFrontier = 0;
            persistOutOfBounds = false;
            return;
        }
        BigInteger next = BigInteger.valueOf(setval).add(BigInteger.valueOf(increment));
        boolean inRange = next.compareTo(BigInteger.valueOf(minValue)) >= 0
                && next.compareTo(BigInteger.valueOf(maxValue)) <= 0
                && next.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) <= 0
                && next.compareTo(BigInteger.valueOf(Long.MIN_VALUE)) >= 0;
        if (inRange) {
            long nextValue = next.longValue();
            value.set(nextValue);
            valueWithMargin = nextValue;
            frontierExhausted = false;
            hasExhaustedFrontier = false;
            exhaustedFrontier = 0;
            persistOutOfBounds = false;
        } else if (cycle) {
            long wrap = increment > 0 ? minValue : maxValue;
            value.set(wrap);
            valueWithMargin = wrap;
            frontierExhausted = false;
            hasExhaustedFrontier = false;
            exhaustedFrontier = 0;
            persistOutOfBounds = false;
        } else {
            value.set(setval);
            valueWithMargin = setval;
            frontierExhausted = true;
            hasExhaustedFrontier = true;
            exhaustedFrontier = setval;
            persistOutOfBounds = true;
        }
    }

    public void modify(ServerSession session, Long startValue, Long minValue, Long maxValue,
            Long increment, boolean copy, boolean locked) {
        Sequence live = resolveLiveSequence(session);
        if (live != this) {
            live.modify(session, startValue, minValue, maxValue, increment, copy, locked);
            return;
        }
        if (!locked)
            tryLock(session, copy);
        modify(startValue, minValue, maxValue, increment);
        if (!locked)
            unlockIfNotTransactional(session);
    }

    public void modify(Long startValue, Long minValue, Long maxValue, Long increment) {
        Sequence live = getLiveTarget();
        if (live != this) {
            live.modify(startValue, minValue, maxValue, increment);
            return;
        }
        boolean explicitStart = startValue != null;
        long oldIncrement = this.increment;
        long oldMinValue = this.minValue;
        long oldMaxValue = this.maxValue;
        long rawValue = this.value.get();
        // 非cycle序列耗尽/cycle序列已越过边界，或内存中的下一个值已经超出旧边界
        boolean wasExhausted = frontierExhausted
                || (oldIncrement > 0 ? rawValue > oldMaxValue : rawValue < oldMinValue);
        long frontier = 0;
        if (!explicitStart && wasExhausted) {
            if (frontierExhausted) {
                frontier = hasExhaustedFrontier ? exhaustedFrontier
                        : (oldIncrement > 0 ? oldMaxValue : oldMinValue);
            } else {
                // rawValue是下一个尚未返回的值，它超出旧边界，真实frontier是上一个已返回值
                frontier = BigInteger.valueOf(rawValue)
                        .subtract(BigInteger.valueOf(oldIncrement)).longValue();
            }
        }
        if (minValue == null) {
            minValue = this.minValue;
        }
        if (maxValue == null) {
            maxValue = this.maxValue;
        }
        if (increment == null) {
            increment = this.increment;
        }
        boolean newExhausted = false;
        long newFrontier = 0;
        boolean hasNewFrontier = false;
        if (!explicitStart) {
            BigInteger candidate;
            if (wasExhausted) {
                // 真实frontier之后的下一个值必须按修改后的increment计算；
                // 增量方向/大小改变时继续用oldIncrement会产生重复值或错误耗尽。
                BigInteger next = BigInteger.valueOf(frontier)
                        .add(BigInteger.valueOf(increment));
                if (!isInLongRange(next)) {
                    // 后继值无法用long表示(极端边界)，继续保留真实耗尽frontier
                    newExhausted = true;
                    newFrontier = frontier;
                    hasNewFrontier = true;
                    startValue = increment > 0 ? maxValue : minValue;
                    candidate = null;
                } else {
                    candidate = next;
                }
            } else {
                candidate = BigInteger.valueOf(rawValue);
            }
            if (candidate != null) {
                long candidateValue = candidate.longValue();
                if (increment > 0) {
                    if (candidateValue > maxValue) {
                        // 缩容到当前next之前，新范围内的值都已经越过(非耗尽时rawValue是下一个
                        // 尚未返回的值)，保留耗尽状态和真实frontier，不能把边界值再返回一次
                        newExhausted = true;
                        newFrontier = wasExhausted ? frontier
                                : BigInteger.valueOf(rawValue)
                                        .subtract(BigInteger.valueOf(oldIncrement)).longValue();
                        hasNewFrontier = true;
                        startValue = maxValue;
                    } else if (candidateValue < minValue) {
                        // 非耗尽序列提高min：新的min尚未发过，直接跳到新min
                        startValue = minValue;
                    } else {
                        startValue = candidateValue;
                    }
                } else {
                    if (candidateValue < minValue) {
                        // 降序序列缩容到当前next之上，新范围内的值都已经越过
                        newExhausted = true;
                        newFrontier = wasExhausted ? frontier
                                : BigInteger.valueOf(rawValue)
                                        .subtract(BigInteger.valueOf(oldIncrement)).longValue();
                        hasNewFrontier = true;
                        startValue = minValue;
                    } else if (candidateValue > maxValue) {
                        startValue = maxValue;
                    } else {
                        startValue = candidateValue;
                    }
                }
            }
        }
        if (!isValid(startValue, minValue, maxValue, increment)) {
            throw DbException.get(ErrorCode.SEQUENCE_ATTRIBUTES_INVALID, getName(),
                    String.valueOf(startValue), String.valueOf(minValue), String.valueOf(maxValue),
                    String.valueOf(increment));
        }
        this.value.set(startValue);
        this.valueWithMargin = startValue;
        this.minValue = minValue;
        this.maxValue = maxValue;
        this.increment = increment;
        this.frontierExhausted = newExhausted;
        this.exhaustedFrontier = hasNewFrontier ? newFrontier : 0;
        this.hasExhaustedFrontier = newExhausted && hasNewFrontier;
        this.persistOutOfBounds = false;
        this.lastFlushOutOfBounds = false;
        this.hasFlushed = false;
    }

    /**
     * Validates the specified prospective start value, min value, max value and
     * increment relative to each other, since each of their respective
     * validities are contingent on the values of the other parameters.
     *
     * @param value the prospective start value
     * @param minValue the prospective min value
     * @param maxValue the prospective max value
     * @param increment the prospective increment
     */
    private static boolean isValid(long value, long minValue, long maxValue, long increment) {
        return minValue <= value && maxValue >= value && maxValue > minValue && increment != 0 &&
        // Math.abs(increment) <= maxValue - minValue
        // use BigInteger to avoid overflows when maxValue and minValue
        // are really big
                BigInteger.valueOf(increment).abs().compareTo(
                        BigInteger.valueOf(maxValue).subtract(BigInteger.valueOf(minValue))) <= 0;
    }

    private static long getDefaultMinValue(Long startValue, long increment) {
        long v = increment >= 0 ? 1 : Long.MIN_VALUE;
        if (startValue != null && increment >= 0 && startValue < v) {
            v = startValue;
        }
        return v;
    }

    private static long getDefaultMaxValue(Long startValue, long increment) {
        long v = increment >= 0 ? Long.MAX_VALUE : -1;
        if (startValue != null && increment < 0 && startValue > v) {
            v = startValue;
        }
        return v;
    }

    private long getDefaultStartValue(long increment) {
        return increment >= 0 ? minValue : maxValue;
    }

    @Override
    public String getCreateSQL() {
        Sequence live = getLiveTarget();
        if (live != this) {
            return live.getCreateSQL();
        }
        StringBuilder buff = new StringBuilder("CREATE SEQUENCE ");
        long currentValue = value.get();
        boolean outOfBounds = persistOutOfBounds || frontierExhausted || isOutOfBounds(currentValue);
        long persistedValue;
        if (outOfBounds) {
            // 耗尽时START WITH保存真实frontier(通过负CACHE标记)，而不是当前边界，
            // 这样即使缩容后又重启，再扩容也不会重复发放已用过的值
            persistedValue = getPersistedExhaustedFrontier(currentValue);
        } else {
            persistedValue = Math.min(maxValue, Math.max(minValue, currentValue));
        }
        buff.append(getSQL()).append(" START WITH ").append(persistedValue);
        if (increment != 1) {
            buff.append(" INCREMENT BY ").append(increment);
        }
        // START WITH可能是越界的耗尽frontier，且increment变化会让默认边界推导变化；
        // MIN/MAX始终显式持久化，保证重启恢复后的边界与内存状态完全一致。
        buff.append(" MINVALUE ").append(minValue);
        buff.append(" MAXVALUE ").append(maxValue);
        if (cycle) {
            buff.append(" CYCLE");
        }
        if (outOfBounds) {
            buff.append(" CACHE ").append(-(cacheSize + 1));
        } else if (cacheSize != DEFAULT_CACHE_SIZE) {
            buff.append(" CACHE ").append(cacheSize);
        }
        if (belongsToTable) {
            buff.append(" BELONGS_TO_TABLE");
        }
        if (transactional) {
            buff.append(" TRANSACTIONAL");
        } else {
            buff.append(" NOT_TRANSACTIONAL"); // 用NOT TRANSACTIONAL无法解析NOT
        }
        return buff.toString();
    }

    /**
     * Create SQL as visible to the given session/transaction (including an
     * uncommitted ALTER SEQUENCE in that transaction). The no-argument
     * {@link #getCreateSQL()} intentionally follows only the latest committed
     * live alias so it never exposes another transaction's uncommitted DDL.
     */
    public String getCreateSQL(ServerSession session) {
        Sequence live = resolveLiveSequence(session);
        if (live != this) {
            return live.getCreateSQL();
        }
        return getCreateSQL();
    }

    private long getPersistedExhaustedFrontier(long currentValue) {
        if (frontierExhausted && hasExhaustedFrontier)
            return exhaustedFrontier;
        if (frontierExhausted)
            return increment > 0 ? maxValue : minValue;
        BigInteger prev = BigInteger.valueOf(currentValue).subtract(BigInteger.valueOf(increment));
        if (isInLongRange(prev)) {
            long p = prev.longValue();
            if (p >= minValue && p <= maxValue)
                return p;
        }
        return increment > 0 ? maxValue : minValue;
    }

    @Override
    public String getDropSQL() {
        Sequence live = getLiveTarget();
        if (live != this) {
            return live.getDropSQL();
        }
        if (getBelongsToTable()) {
            return null;
        }
        return "DROP SEQUENCE IF EXISTS " + getSQL();
    }

    public String getDropSQL(ServerSession session) {
        Sequence live = resolveLiveSequence(session);
        if (live != this) {
            return live.getDropSQL();
        }
        return getDropSQL();
    }

    /**
     * Get the next value for this sequence.
     *
     * @param session the session
     * @return the next value
     */
    public long getNext(ServerSession session) {
        Sequence live = resolveLiveSequence(session);
        if (live != this) {
            return live.getNext(session);
        }
        tryLock(session);
        ensureCommandSnapshot(session);
        try {
            if (frontierExhausted) {
                if (cycle) {
                    frontierExhausted = false;
                    hasExhaustedFrontier = false;
                    exhaustedFrontier = 0;
                    value.set(increment > 0 ? minValue : maxValue);
                    valueWithMargin = value.get();
                } else {
                    throw DbException.get(ErrorCode.SEQUENCE_EXHAUSTED, getName());
                }
            }
            boolean needsFlush = false;
            long flushValueWithMargin = 0;
            long current = value.get();
            if (isOutOfBounds(current)) {
                if (cycle) {
                    current = increment > 0 ? minValue : maxValue;
                    value.set(current);
                    valueWithMargin = current;
                    frontierExhausted = false;
                    hasExhaustedFrontier = false;
                    exhaustedFrontier = 0;
                } else {
                    // 持久化耗尽状态，确保重启后仍然报 exhausted，不会重新返回边界值
                    flushInternal(session, current);
                    throw DbException.get(ErrorCode.SEQUENCE_EXHAUSTED, getName());
                }
            }
            if ((increment > 0 && current >= valueWithMargin)
                    || (increment < 0 && current <= valueWithMargin)) {
                valueWithMargin = nextMargin(current);
                flushValueWithMargin = valueWithMargin;
                needsFlush = true;
            }
            long retVal = current;
            BigInteger nextValue = BigInteger.valueOf(current).add(BigInteger.valueOf(increment));
            boolean overflow = !isInLongRange(nextValue);
            long next;
            if (overflow) {
                // 极端边界(Long.MAX_VALUE/MIN_VALUE)回绕不能用long表示，用标记保存耗尽状态
                next = increment > 0 ? maxValue : minValue;
                frontierExhausted = true;
                exhaustedFrontier = retVal;
                hasExhaustedFrontier = true;
            } else {
                next = nextValue.longValue();
            }
            value.set(next);
            if (overflow || isOutOfBounds(next)) {
                if (!needsFlush) {
                    needsFlush = true;
                    flushValueWithMargin = next;
                }
            }
            if (needsFlush) {
                flushInternal(session, flushValueWithMargin);
            }
            return retVal;
        } finally {
            unlockIfNotTransactional(session);
        }
    }

    private boolean isOutOfBounds(long v) {
        return increment > 0 ? v > maxValue : v < minValue;
    }

    private static boolean isInLongRange(BigInteger v) {
        return v.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) <= 0
                && v.compareTo(BigInteger.valueOf(Long.MIN_VALUE)) >= 0;
    }

    private long nextMargin(long current) {
        BigInteger margin = BigInteger.valueOf(current)
                .add(BigInteger.valueOf(increment).multiply(BigInteger.valueOf(cacheSize)));
        if (margin.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0)
            return Long.MAX_VALUE;
        if (margin.compareTo(BigInteger.valueOf(Long.MIN_VALUE)) < 0)
            return Long.MIN_VALUE;
        return margin.longValue();
    }

    /**
     * Flush the current value to disk and close this object.
     */
    public void close() {
        Sequence live = getLiveTarget();
        if (live != this) {
            live.close();
            return;
        }
        flushWithoutMargin();
    }

    /**
     * Flush the current value to disk.
     */
    private void flushWithoutMargin() {
        if (valueWithMargin != value.get()) {
            valueWithMargin = value.get();
            flush(database.getSystemSession(), valueWithMargin, false);
            database.getSystemSession().commit();
        }
    }

    /**
     * Flush the current value, including the margin, to disk.
     *
     * @param session the session
     */
    public void flush(ServerSession session, long flushValueWithMargin, boolean locked) {
        Sequence live = resolveLiveSequence(session);
        if (live != this) {
            live.flush(session, flushValueWithMargin, locked);
            return;
        }
        // 兼容Column更新自增列时用0作为"刷新当前valueWithMargin"的哨兵值
        if (flushValueWithMargin == 0) {
            flushValueWithMargin = valueWithMargin;
        }
        boolean acquired = !locked;
        if (acquired)
            tryLock(session);
        try {
            flushInternal(session, flushValueWithMargin);
        } finally {
            // locked=true表示调用方持有锁并负责释放(Column之后会调用unlockIfNotTransactional)
            if (acquired)
                unlockIfNotTransactional(session);
        }
    }

    private void flushInternal(ServerSession session, long flushValueWithMargin) {
        long nextValue = value.get();
        // frontierExhausted必须根据真正的下一个值判断，不能用缓存的margin:
        // margin可能越过边界，但实际next仍在范围内时重启后不应直接 exhausted。
        boolean outOfBounds = frontierExhausted || isOutOfBounds(nextValue);
        long scriptValue;
        if (outOfBounds) {
            scriptValue = increment > 0 ? maxValue : minValue;
        } else {
            long candidate = flushValueWithMargin == 0 ? valueWithMargin : flushValueWithMargin;
            if (isOutOfBounds(candidate)) {
                // 缓存的margin越界时不能clamp到边界值(可能跳过尚未返回的值，
                // 在cycle场景还会重复上一轮边界值)，安全地持久化真正的next。
                candidate = nextValue;
            } else {
                // 保证持久化的START WITH不会倒退到next之后(按increment方向)
                if (increment > 0) {
                    if (candidate < nextValue)
                        candidate = nextValue;
                } else if (candidate > nextValue) {
                    candidate = nextValue;
                }
            }
            scriptValue = Math.min(maxValue, Math.max(minValue, candidate));
        }
        if (hasFlushed && scriptValue == lastFlushValueWithMargin
                && outOfBounds == lastFlushOutOfBounds) {
            return;
        }
        long realValue = value.get();
        boolean realPersist = persistOutOfBounds;
        boolean realExhausted = frontierExhausted;
        long realFrontier = exhaustedFrontier;
        boolean realHasFrontier = hasExhaustedFrontier;
        try {
            value.set(scriptValue);
            persistOutOfBounds = outOfBounds;
            if (outOfBounds && !realExhausted) {
                // 临时让getCreateSQL持久化真实耗尽frontier(last returned)，
                // 而不是当前边界值(增量>1或缩容场景两者不同)
                BigInteger prev = BigInteger.valueOf(realValue)
                        .subtract(BigInteger.valueOf(increment));
                if (isInLongRange(prev)) {
                    long p = prev.longValue();
                    if (p >= minValue && p <= maxValue) {
                        frontierExhausted = true;
                        exhaustedFrontier = p;
                        hasExhaustedFrontier = true;
                    }
                }
            }
            if (!isTemporary()) {
                schema.update(session, this, oldRow, lock);
            }
        } finally {
            value.set(realValue);
            persistOutOfBounds = realPersist;
            frontierExhausted = realExhausted;
            exhaustedFrontier = realFrontier;
            hasExhaustedFrontier = realHasFrontier;
        }
        lastFlushValueWithMargin = scriptValue;
        lastFlushOutOfBounds = outOfBounds;
        hasFlushed = true;
    }

    private Transaction transaction;
    private DbObjectLock lock;
    private Row oldRow;
    private Sequence oldSequence;
    // ALTER SEQUENCE提交后旧对象不再代表live序列，但保留id/name供旧快照和
    // Table中的旧引用聚合/删除使用；通过volatile replacement链接让旧引用的
    // getter/setter和无事务访问切到最新的已提交live对象，回滚时不会设置该链接。
    private volatile Sequence liveReplacement;
    private static final AtomicReferenceFieldUpdater<Sequence, Sequence> LIVE_REPLACEMENT = AtomicReferenceFieldUpdater
            .newUpdater(Sequence.class, Sequence.class, "liveReplacement");
    // 正常提交的替换链很短；超过阈值后改用带visited集合的路径，既能检测环，
    // 也能在超过1024次ALTER后仍走到真正的末端，最后把本引用压缩到末端。
    private static final int LONG_LIVE_ALIAS_CHAIN = 256;
    // tryLock(copy=true)用于回滚当前操作的状态快照，与ALTER SEQUENCE的oldSequence分开
    private Sequence rollbackSnapshot;
    private ServerSession commandSnapshotSession;
    private long commandSnapshotSerial = -1L;
    private Sequence commandSnapshot;

    private void ensureCommandSnapshot(ServerSession session) {
        if (!transactional || session == null || database == null) {
            return;
        }
        long serial = session.getCurrentCommandSerial();
        Sequence snap;
        ServerSession snapSession = session;
        synchronized (this) {
            if (commandSnapshotSession == session && commandSnapshotSerial == serial
                    && commandSnapshot != null) {
                return;
            }
            snap = copy();
            commandSnapshot = snap;
            commandSnapshotSession = session;
            commandSnapshotSerial = serial;
        }
        session.getDatabase().addTransactionAction(session, null, () -> {
            synchronized (this) {
                if (commandSnapshotSession == snapSession && commandSnapshotSerial == serial
                        && commandSnapshot == snap) {
                    rollback(snap);
                    commandSnapshot = null;
                }
            }
        }, null, false);
    }
    // 本次tryLock真正新增到session锁栈上的锁，释放时只释放这些锁。
    private Lock[] acquiredLocks;

    public void setOldSequence(Sequence oldSequence) {
        this.oldSequence = oldSequence;
    }

    public void clearLockStateAfterUpdate() {
        this.transaction = null;
        this.lock = null;
        this.oldRow = null;
        this.acquiredLocks = null;
    }

    public Sequence resolveLiveSequence(ServerSession session) {
        String n = getName();
        if (isInvalid() || n == null)
            throw DbException.get(ErrorCode.SEQUENCE_NOT_FOUND_1, n != null ? n : "");
        if (isTemporary()) {
            // 临时表(含GLOBAL TEMP/LOCAL TEMP)的自增隐藏序列不在schema TDO/meta中，
            // 没有可查询的DDL记录，直接使用当前对象/已提交alias。
            Sequence alias = getLiveAlias();
            if (alias == null || alias.isInvalid())
                throw DbException.get(ErrorCode.SEQUENCE_NOT_FOUND_1, n);
            return alias;
        }
        if (session == null || schema == null) {
            Sequence alias = getLiveAlias();
            if (alias == null || alias.isInvalid())
                throw DbException.get(ErrorCode.SEQUENCE_NOT_FOUND_1, n);
            return alias;
        }
        // Ddl视图是"最新已提交+本事务未提交修改"，无论快照findSequence是否
        // 返回旧对象(或返回null)，都必须先确认该名字的序列仍然存在且未失效。
        // 否则事务内DROP SEQUENCE之后，旧引用会走findSequence==null的旧分支
        // 直接返回this，并在tryLock/getNext/flush中把已删除对象重新写回schema。
        TransactionalDbObjects seqObjects = schema
                .getTransactionalDbObjectsArray()[DbObjectType.SEQUENCE.value];
        com.lealone.db.DbObject ddlSequence = seqObjects.findForDdl(session, n);
        if (ddlSequence == null || ddlSequence.isInvalid())
            throw DbException.get(ErrorCode.SEQUENCE_NOT_FOUND_1, n);
        Sequence ddlAlias = null;
        if (ddlSequence instanceof Sequence) {
            ddlAlias = ((Sequence) ddlSequence).getLiveAlias();
            if (ddlAlias == null || ddlAlias.isInvalid())
                throw DbException.get(ErrorCode.SEQUENCE_NOT_FOUND_1, n);
            // DDL视图已经给出当前事务可见且最新的live序列(包括同事务未提交
            // ALTER、RR快照之后的已提交ALTER以及DROP后同名重建的新序列)，
            // 直接作为权威结果返回，不能让旧快照alias的invalid状态覆盖它。
            return ddlAlias;
        }
        Sequence live = schema.findSequence(session, n);
        Sequence alias;
        if (live != null) {
            // 可重复读/序列化快照里可能还是ALTER SEQUENCE之前的旧对象，
            // 必须继续沿提交时发布的live alias走到最新已提交对象；如果最新对象
            // 已经被DROP/失效，则不能再使用旧快照对象继续发号，要报序列不存在。
            alias = live.getLiveAlias();
            if (alias == null || alias.isInvalid())
                throw DbException.get(ErrorCode.SEQUENCE_NOT_FOUND_1, n);
        } else {
            alias = getLiveAlias();
        }
        if (alias == null || alias.isInvalid())
            throw DbException.get(ErrorCode.SEQUENCE_NOT_FOUND_1, n);
        if (live == null && alias != this)
            throw DbException.get(ErrorCode.SEQUENCE_NOT_FOUND_1, n);
        return alias;
    }

    /**
     * 返回当前已提交的live alias(沿提交时建立的replacement链走到末端)；
     * 未被ALTER替换过的对象返回自身。旧引用据此把getter/setter和依赖检查
     * 视为live sequence alias。
     */
    public Sequence getLiveAlias() {
        Sequence first = liveReplacement;
        if (first == null || first == this)
            return this;
        Sequence target = first;
        int steps = 0;
        while (true) {
            Sequence next = target.liveReplacement;
            if (next == null || next == target)
                break;
            target = next;
            if (target == this)
                return this;
            if (++steps >= LONG_LIVE_ALIAS_CHAIN)
                return getLiveAliasWithCycleProtection(first);
        }
        if (target != first)
            LIVE_REPLACEMENT.compareAndSet(this, first, target);
        return target;
    }

    private Sequence getLiveAliasWithCycleProtection(Sequence first) {
        HashSet<Sequence> visited = new HashSet<>();
        Sequence target = first;
        while (visited.add(target)) {
            Sequence next = target.liveReplacement;
            if (next == null || next == target)
                break;
            target = next;
            if (target == this)
                return this;
        }
        if (target != first)
            LIVE_REPLACEMENT.compareAndSet(this, first, target);
        return target;
    }

    // 已删除/失效的live对象没有可用的database/name，旧alias仍保留这些字段；
    // 这种场景保持旧对象的既有行为，避免在getCreateSQL/close等路径上触发空指针。
    private Sequence getLiveTarget() {
        Sequence live = getLiveAlias();
        return live == this || live.isInvalid() ? this : live;
    }

    public DbObjectLock getLock() {
        return lock;
    }

    public Row getOldRow() {
        return oldRow;
    }

    public void tryLock(ServerSession session) {
        tryLock(session, true);
    }

    public void tryLock(ServerSession session, boolean copy) {
        Sequence live = resolveLiveSequence(session);
        if (live != this) {
            live.tryLock(session, copy);
            return;
        }
        if (isTemporary()) {
            // 临时隐藏序列没有meta row/schema TDO对象，不能走schema/meta的DDL锁。
            return;
        }
        if (transaction == session.getTransaction())
            return;
        ServerSession lockSession = lockStackSession(session);
        Lock[] before = lockSession.getLocks();
        Lock[] added = null;
        try {
            DbObjectLock lock = schema.tryExclusiveLock(DbObjectType.SEQUENCE, session);
            if (lock == null)
                onLocked(session);
            Row oldRow = schema.tryLockSchemaObject(session, this, ErrorCode.SEQUENCE_NOT_FOUND_1);
            if (oldRow == null)
                onLocked(session);
            added = getNewLocks(lockSession, before);
            Sequence snapshot = copy ? copy() : null;
            this.transaction = session.getTransaction();
            this.lock = lock;
            this.oldRow = oldRow;
            this.acquiredLocks = added;
            if (copy)
                this.rollbackSnapshot = snapshot;
            final Transaction handlerOwner = session.getTransaction();
            final long handlerCommandSerial = session.getCurrentCommandSerial();
            final Transaction acquiredTransaction = this.transaction;
            final DbObjectLock acquiredLock = lock;
            final Row acquiredOldRow = oldRow;
            final Lock[] acquired = added;
            lock.addHandler(ar -> {
                // 失败命令的handler也必须清理事务/锁状态并回滚快照，不能提前
                // return：否则sequence.transaction仍指向当前事务导致后续tryLock
                // 直接返回而不加锁，失败语句修改也不会恢复。
                boolean commandValid = session.isCommandValid(handlerCommandSerial);
                boolean committed = commandValid && (database != null
                        ? com.lealone.db.Database.isHandlerCommitted(session, handlerOwner, ar)
                        : ar.isSucceeded() && ar.getResult());
                boolean ownsState = this.transaction == acquiredTransaction
                        && this.lock == acquiredLock;
                if (ownsState) {
                    this.transaction = null;
                    this.lock = null;
                    this.oldRow = null;
                    this.acquiredLocks = null;
                } else if (this.oldRow == acquiredOldRow && this.acquiredLocks == acquired) {
                    this.oldRow = null;
                    this.acquiredLocks = null;
                }
                if (copy) {
                    boolean snapshotOwned = this.rollbackSnapshot == snapshot;
                    if (snapshotOwned) {
                        this.rollbackSnapshot = null;
                    }
                    if (!committed && (ownsState || snapshotOwned)) {
                        rollback(snapshot);
                    }
                }
            });
        } catch (Throwable t) {
            // 失败时只释放本次确实新加的锁(比如schema锁已拿到但row锁被占用)，
            // 不能碰session里原本就属于外层DDL的锁。
            releaseLocks(lockSession, added != null ? added : getNewLocks(lockSession, before),
                    false);
            throw t;
        }
    }

    private static Lock[] getNewLocks(ServerSession session, Lock[] before) {
        Lock[] after = session.getLocks();
        int added = after.length - before.length;
        if (added <= 0)
            return null;
        Lock[] locks = new Lock[added];
        System.arraycopy(after, before.length, locks, 0, added);
        return locks;
    }

    private static void releaseLocks(ServerSession session, Lock[] locks, boolean succeeded) {
        if (locks == null)
            return;
        for (int i = locks.length - 1; i >= 0; i--) {
            Lock lock = locks[i];
            session.removeLock(lock);
            lock.unlock(session, succeeded, null);
        }
    }

    public void unlockIfNotTransactional(ServerSession session) {
        Sequence live = resolveLiveSequence(session);
        if (live != this) {
            live.unlockIfNotTransactional(session);
            return;
        }
        if (!transactional && transaction != null && transaction == session.getTransaction()) {
            Lock[] locks = acquiredLocks;
            acquiredLocks = null;
            if (locks != null && locks.length > 0) {
                ServerSession lockSession = lockStackSession(session);
                // 释放锁会同步触发lock handler里的dbObjects.commit()，
                // 不能让非事务序列操作的提前释放提升同一事务中未提交的DDL。
                TransactionalDbObjects.enterSequenceLockRelease();
                try {
                    releaseLocks(lockSession, locks, true);
                } finally {
                    TransactionalDbObjects.exitSequenceLockRelease();
                }
                lockSession.wakeUpWaitingSchedulers(false);
            }
        }
    }

    private static ServerSession lockStackSession(ServerSession session) {
        ServerSession s = session;
        int depth = 0;
        while (s != null && s.getSharedTransactionParent() != null && depth++ < 1024) {
            s = s.getSharedTransactionParent();
        }
        return s;
    }

    private void onLocked(ServerSession session) {
        // 让出执行权给其他session，然后会继续重式
        if (!transactional)
            session.setStatus(SessionStatus.STATEMENT_YIELDED);
        throw DbObjectLock.LOCKED_EXCEPTION;
    }

    private void rollback(Sequence oldSequence) {
        this.temporary = oldSequence.temporary;
        this.increment = oldSequence.increment;
        this.minValue = oldSequence.minValue;
        this.maxValue = oldSequence.maxValue;
        this.value = oldSequence.value;
        this.valueWithMargin = oldSequence.valueWithMargin;
        this.cacheSize = oldSequence.cacheSize;
        this.cycle = oldSequence.cycle;
        this.belongsToTable = oldSequence.belongsToTable;
        this.transactional = oldSequence.transactional;
        this.frontierExhausted = oldSequence.frontierExhausted;
        this.persistOutOfBounds = oldSequence.persistOutOfBounds;
        this.exhaustedFrontier = oldSequence.exhaustedFrontier;
        this.hasExhaustedFrontier = oldSequence.hasExhaustedFrontier;
        this.lastFlushValueWithMargin = oldSequence.lastFlushValueWithMargin;
        this.lastFlushOutOfBounds = oldSequence.lastFlushOutOfBounds;
        this.hasFlushed = oldSequence.hasFlushed;
    }

    /**
     * 恢复临时序列原地修改前的快照状态(AOTransaction rollback listener使用)。
     */
    public void restoreFromSnapshot(Sequence snapshot) {
        if (snapshot != null)
            rollback(snapshot);
    }

    @Override
    public void onUpdateComplete() {
        Sequence old = oldSequence;
        oldSequence = null;
        if (old != null && old != this) {
            // 不修改id：旧对象和Table/Column里的旧引用仍共享同一个object id，
            // 提前置为-1会让随后DROP TABLE清理隐藏序列时清错id。通过volatile
            // liveReplacement发布已提交的新对象，旧引用的getter/setter以及
            // 依赖检查都把它当作live sequence alias；回滚时不会执行到这里，
            // 因此旧引用不会保留指向未提交或已回滚对象的重定向。
            publishLiveReplacement(old, this);
        }
    }

    /**
     * 把old所在live链的末端链接到新提交的对象上。
     * RR/序列化快照里的旧对象可能已经指向一个更新的已提交对象(例如先由其他
     * 事务ALTER提交)，此时不能覆盖旧对象自己的liveReplacement，否则会把中间
     * 已提交对象从链上孤立；必须沿链走到末端再追加新对象。
     */
    private static void publishLiveReplacement(Sequence oldSequence, Sequence newSequence) {
        if (oldSequence == null || newSequence == null || oldSequence == newSequence)
            return;
        // 防御异常环：如果新对象已经能沿live链走到旧对象，再追加会形成环；
        // 如果旧对象已经能走到新对象则无需追加。
        if (newSequence.getLiveAlias() == oldSequence)
            return;
        Sequence tail = oldSequence.getLiveAlias();
        HashSet<Sequence> visited = new HashSet<>();
        while (true) {
            if (tail == newSequence)
                return;
            if (!visited.add(tail))
                return; // 链上已经存在环，停止追加，由getLiveAlias的环保护兜底
            Sequence current = tail.liveReplacement;
            if (current != null && current != tail) {
                // 并发提交/追加时沿最新链继续走到末端；如果遇到环则不再追加。
                Sequence nextTail = tail.getLiveAlias();
                if (nextTail == tail || nextTail == oldSequence || nextTail == newSequence)
                    return;
                tail = nextTail;
                continue;
            }
            // CAS前再次确认newSequence的live链不会绕回tail(否则会制造环)
            if (newSequence.getLiveAlias() == tail)
                return;
            if (LIVE_REPLACEMENT.compareAndSet(tail, current, newSequence))
                return;
        }
    }

    public Sequence getNewSequence(ServerSession session) {
        return getSchema().findSequence(session, getName());
    }
}
