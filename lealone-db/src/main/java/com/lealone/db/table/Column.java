/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.db.table;

import java.math.BigInteger;
import java.sql.Date;
import java.sql.ResultSetMetaData;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import com.lealone.common.exceptions.DbException;
import com.lealone.common.util.MathUtils;
import com.lealone.common.util.StringUtils;
import com.lealone.db.Constants;
import com.lealone.db.DbObject;
import com.lealone.db.Mode;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.row.Row;
import com.lealone.db.schema.Schema;
import com.lealone.db.schema.Sequence;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.Session;
import com.lealone.db.value.DataType;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueDate;
import com.lealone.db.value.ValueEnum;
import com.lealone.db.value.ValueInt;
import com.lealone.db.value.ValueList;
import com.lealone.db.value.ValueLong;
import com.lealone.db.value.ValueMap;
import com.lealone.db.value.ValueNull;
import com.lealone.db.value.ValueSet;
import com.lealone.db.value.ValueString;
import com.lealone.db.value.ValueTime;
import com.lealone.db.value.ValueTimestamp;
import com.lealone.db.value.ValueUuid;
import com.lealone.sql.IExpression;
import com.lealone.sql.SQLEngine;

/**
 * This class represents a column in a table.
 */
public class Column {

    /**
     * The name of the rowid pseudo column.
     */
    public static final String ROWID = "_ROWID_";

    /**
     * This column is not nullable.
     */
    public static final int NOT_NULLABLE = ResultSetMetaData.columnNoNulls;

    /**
     * This column is nullable.
     */
    public static final int NULLABLE = ResultSetMetaData.columnNullable;

    /**
     * It is not know whether this column is nullable.
     */
    public static final int NULLABLE_UNKNOWN = ResultSetMetaData.columnNullableUnknown;

    private final int type;
    private long precision;
    private int scale;
    private int displaySize;
    private Table table;
    private String name;
    private int columnId;
    private boolean nullable = true;
    private IExpression defaultExpression;
    private static final AtomicLong NEXT_IDENTITY = new AtomicLong();
    private long identity = NEXT_IDENTITY.getAndIncrement();
    private ArrayList<CheckConstraint> checkConstraints;
    private String originalSQL;
    private boolean autoIncrement;
    private long start;
    private long increment;
    private boolean convertNullToDefault;
    private Sequence sequence;
    private boolean isComputed;
    private boolean generated;
    private IExpression.Evaluator defaultExpressionEvaluator;
    private int selectivity;
    private String comment;
    private boolean primaryKey;
    private String notNullConstraintName;

    /**
     * Fallback evaluator for computed expressions of columns parsed from DDL
     * text (for example while replaying table alter history records).
     */
    public interface ComputedExpressionEvaluator {
        Value evaluate(ServerSession session, Table table, IExpression expression, Row row);
    }

    private static volatile ComputedExpressionEvaluator computedExpressionEvaluator;

    private static final class CheckConstraint {
        final IExpression expression;
        final IExpression.Evaluator evaluator;
        boolean enforced;

        CheckConstraint(IExpression expression, IExpression.Evaluator evaluator,
                boolean enforced) {
            this.expression = expression;
            this.evaluator = evaluator;
            this.enforced = enforced;
        }

        CheckConstraint copy() {
            return new CheckConstraint(expression, evaluator, enforced);
        }
    }

    public static void setComputedExpressionEvaluator(ComputedExpressionEvaluator evaluator) {
        computedExpressionEvaluator = evaluator;
    }

    public Column(String name, int type) {
        this(name, type, -1, -1, -1);
    }

    public Column(String name, int type, long precision, int scale, int displaySize) {
        this.name = name;
        this.type = type;
        if (precision == -1 && scale == -1 && displaySize == -1) {
            DataType dt = DataType.getDataType(type);
            precision = dt.defaultPrecision;
            scale = dt.defaultScale;
            displaySize = dt.defaultDisplaySize;
        }
        this.precision = precision;
        this.scale = scale;
        this.displaySize = displaySize;
    }

    @Override
    public boolean equals(Object o) {
        if (o == this) {
            return true;
        } else if (!(o instanceof Column)) {
            return false;
        }
        Column other = (Column) o;
        if (table == null || other.table == null || name == null || other.name == null) {
            return false;
        }

        if (table != other.table) {
            return false;
        }
        return name.equals(other.name);
    }

    @Override
    public int hashCode() {
        if (table == null || name == null) {
            return 0;
        }
        return table.getId() ^ name.hashCode();
    }

    public Column getClone() {
        Column newColumn = new Column(name, type, precision, scale, displaySize);
        newColumn.copy(this);
        // Clones stand for the same logical column and must keep its stable identity.
        newColumn.identity = identity;
        return newColumn;
    }

    public void setIdentity(long identity) {
        this.identity = identity;
    }

    /**
     * Convert a value to this column's type.
     *
     * @param v the value
     * @return the value
     */
    public Value convert(Value v) {
        try {
            return v.convertTo(type);
        } catch (DbException e) {
            if (e.getErrorCode() == ErrorCode.DATA_CONVERSION_ERROR_1) {
                String target = (table == null ? "" : table.getName() + ": ") + getCreateSQL();
                String valueSql;
                if (DbException.isErrorSqlLimitActive()) {
                    if (v.getType() == Value.STRING) {
                        String raw = v.getString();
                        valueSql = raw.length() > 256 ? raw.substring(0, 256) + "..." : raw;
                    } else if (v.getType() == Value.BYTES) {
                        valueSql = "<bytes length=" + v.getBytes().length + ">";
                    } else {
                        valueSql = DbException.limitErrorMessage(v.getSQL());
                    }
                } else {
                    valueSql = v.getSQL();
                }
                throw DbException.get(ErrorCode.DATA_CONVERSION_ERROR_1,
                        valueSql + " (" + target + ")");
            }
            throw e;
        }
    }

    public boolean isComputed() {
        return isComputed;
    }

    public boolean isGenerated() {
        return isComputed && generated;
    }

    public void setGenerated(boolean generated) {
        this.generated = generated;
    }

    /**
     * Compute the value of this computed column.
     *
     * @param session the session
     * @param row the row
     * @return the value
     */
    synchronized Value computeValue(ServerSession session, Row row) {
        if (defaultExpressionEvaluator != null) {
            return defaultExpressionEvaluator.getExpressionValue(session, defaultExpression, row);
        }
        return computeValueWithFallback(session, table, row);
    }

    synchronized Value computeValue(ServerSession session, Table table, Row row) {
        if (defaultExpressionEvaluator != null) {
            return defaultExpressionEvaluator.getExpressionValue(session, defaultExpression, row);
        }
        return computeValueWithFallback(session, table, row);
    }

    /**
     * Evaluate a computed column for DDL validation without altering table rows.
     */
    public Value computeValueForAlter(ServerSession session, Table table, Row row) {
        return computeValue(session, table, row);
    }

    private Value computeValueWithFallback(ServerSession session, Table table, Row row) {
        ComputedExpressionEvaluator evaluator = computedExpressionEvaluator;
        if (evaluator != null && defaultExpression != null) {
            return evaluator.evaluate(session, table, defaultExpression, row);
        }
        throw DbException.getInternalError("No evaluator for computed column " + name);
    }

    /**
     * Set the default value in the form of a computed expression of other
     * columns.
     *
     * @param expression the computed expression
     */
    public void setComputedExpression(IExpression expression) {
        this.isComputed = true;
        this.generated = false;
        this.defaultExpression = expression;
    }

    /**
     * Set a PostgreSQL style generated column expression.
     *
     * @param expression the generation expression
     */
    public void setGeneratedExpression(IExpression expression) {
        this.isComputed = true;
        this.generated = true;
        this.defaultExpression = expression;
    }

    /**
     * Remove the computed/generated expression from this column.
     */
    public void removeComputedExpression() {
        this.isComputed = false;
        this.generated = false;
        this.defaultExpression = null;
        this.defaultExpressionEvaluator = null;
    }

    /**
     * Set the table and column id.
     *
     * @param table the table
     * @param columnId the column index
     */
    public void setTable(Table table, int columnId) {
        this.table = table;
        this.columnId = columnId;
    }

    public long getIdentity() {
        return identity;
    }

    public Table getTable() {
        return table;
    }

    /**
     * Set the default expression.
     *
     * @param session the session
     * @param defaultExpression the default expression
     */
    public void setDefaultExpression(ServerSession session, IExpression defaultExpression) {
        // also to test that no column names are used
        if (defaultExpression != null) {
            defaultExpression = defaultExpression.optimize(session);
            if (defaultExpression.isConstant()) {
                defaultExpression = session.getDatabase().getSQLEngine()
                        .createValueExpression((defaultExpression.getValue(session)));
            }
        }
        this.defaultExpression = defaultExpression;
    }

    public int getColumnId() {
        return columnId;
    }

    public String getSQL() {
        return quoteIdentifier(name);
    }

    public String getName() {
        return name;
    }

    public int getType() {
        return type;
    }

    public long getPrecision() {
        return precision;
    }

    public void setPrecision(long p) {
        precision = p;
    }

    public int getDisplaySize() {
        return displaySize;
    }

    public int getScale() {
        return scale;
    }

    public void setNullable(boolean b) {
        nullable = b;
        if (b) {
            notNullConstraintName = null;
        }
    }

    public String getNotNullConstraintName() {
        return notNullConstraintName;
    }

    public void setNotNullConstraintName(String notNullConstraintName) {
        this.notNullConstraintName = notNullConstraintName;
    }

    /**
     * Validate the value, convert it if required, and update the sequence value
     * if required. If the value is null, the default value (NULL if no default
     * is set) is returned. Check constraints are validated as well.
     *
     * @param session the session
     * @param value the value or null
     * @return the new or converted value
     */
    public Value validateConvertUpdateSequence(ServerSession session, Value value) {
        final IExpression localDefaultExpression = defaultExpression;
        if (value == null) {
            if (localDefaultExpression == null) {
                value = ValueNull.INSTANCE;
            } else {
                // 虽然defaultExpression会被多个事务同时访问，
                // 但是defaultExpression要么是sequence要么是没有字段构成的表达式，所以执行getValue不用同步
                value = localDefaultExpression.getValue(session).convertTo(type);
                if (primaryKey) {
                    session.setLastIdentity(value.getLong());
                }
            }
        }
        Mode mode = session.getDatabase().getMode();
        if (value == ValueNull.INSTANCE) {
            if (convertNullToDefault && localDefaultExpression != null) {
                value = localDefaultExpression.getValue(session).convertTo(type);
            }
            if (value == ValueNull.INSTANCE && !nullable) {
                if (mode.convertInsertNullToZero) {
                    DataType dt = DataType.getDataType(type);
                    if (dt.decimal) {
                        value = ValueInt.get(0).convertTo(type);
                    } else if (dt.type == Value.TIMESTAMP) {
                        value = ValueTimestamp.get(new Timestamp(session.getTransactionStart()));
                    } else if (dt.type == Value.TIME) {
                        value = ValueTime.fromNanos(0);
                    } else if (dt.type == Value.DATE) {
                        value = ValueDate.get(new Date(session.getTransactionStart()));
                    } else {
                        value = ValueString.get("").convertTo(type);
                    }
                } else {
                    throw DbException.get(ErrorCode.NULL_NOT_ALLOWED, name);
                }
            }
        }
        checkValue(session, value);
        value = value.convertScale(mode.convertOnlyToSmallerScale, scale);
        if (precision > 0) {
            if (!value.checkPrecision(precision)) {
                String s = value.getTraceSQL();
                if (s.length() > 127) {
                    s = s.substring(0, 128) + "...";
                }
                throw DbException.get(ErrorCode.VALUE_TOO_LONG_2, getCreateSQL(),
                        s + " (" + value.getPrecision() + ")");
            }
        }
        updateSequenceIfRequired(session, value);
        return value;
    }

    private void checkValue(ServerSession session, Value value) {
        if (checkConstraints == null || checkConstraints.isEmpty()) {
            return;
        }
        for (CheckConstraint cc : checkConstraints) {
            if (!cc.enforced) {
                continue;
            }
            Value v;
            synchronized (this) {
                // 这里要同步，多个事务会把 evaluator 的值修改
                v = cc.evaluator.getExpressionValue(session, cc.expression, value);
            }
            // Both TRUE and NULL are ok
            if (v.isFalse()) {
                throw DbException.get(ErrorCode.CHECK_CONSTRAINT_VIOLATED_1,
                        cc.expression.getSQL());
            }
        }
    }

    /**
     * Validate an existing-row value for ALTER TABLE ADD COLUMN without any
     * side effects (in particular without advancing sequences or consuming
     * default expressions). Returns null if the value depends on a
     * non-constant, non-sequence default expression that cannot be evaluated
     * safely during validation.
     */
    /**
     * Shared side-effect-free sequence simulation for validating an ADD COLUMN
     * statement. Multiple columns and rows that share a sequence must see the
     * same value progression that materialization will later produce.
     */
    public static final class AlterValidationContext {
        private final ServerSession session;
        private final HashMap<Sequence, Long> lastValues = new HashMap<>();
        // Validation may traverse a child table and a referenced parent table
        // with different layout versions/column counts. Keep the target column
        // count per table instead of sharing one value across the whole context.
        private final HashMap<Table, Integer> targetColumnCounts = new HashMap<>();
        private boolean deferred;
        private int targetColumnCount = -1;

        public AlterValidationContext(ServerSession session) {
            this.session = session;
        }

        public void setTargetColumnCount(int targetColumnCount) {
            this.targetColumnCount = targetColumnCount;
        }

        public int getTargetColumnCount() {
            return targetColumnCount;
        }

        public void setTargetColumnCount(Table table, int targetColumnCount) {
            if (table != null) {
                targetColumnCounts.put(table, targetColumnCount);
            } else {
                this.targetColumnCount = targetColumnCount;
            }
        }

        public int getTargetColumnCount(Table table) {
            if (table != null) {
                Integer count = targetColumnCounts.get(table);
                if (count != null) {
                    return count.intValue();
                }
            }
            return targetColumnCount;
        }

        public void deferValidation() {
            deferred = true;
        }

        public boolean isDeferred() {
            return deferred;
        }

        Value nextSequenceValue(Sequence seq) {
            Long last = lastValues.get(seq);
            long current = last != null ? last.longValue() : seq.getCurrentValue(session);
            long increment = seq.getIncrement();
            BigInteger candidate = BigInteger.valueOf(current)
                    .add(BigInteger.valueOf(increment));
            BigInteger min = BigInteger.valueOf(seq.getMinValue());
            BigInteger max = BigInteger.valueOf(seq.getMaxValue());
            boolean outOfLong = candidate.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0
                    || candidate.compareTo(BigInteger.valueOf(Long.MIN_VALUE)) < 0;
            boolean outOfRange = candidate.compareTo(max) > 0 || candidate.compareTo(min) < 0;
            long next;
            if (outOfLong || outOfRange) {
                if (!seq.getCycle()) {
                    throw DbException.get(ErrorCode.SEQUENCE_EXHAUSTED, seq.getName());
                }
                next = increment > 0 ? seq.getMinValue() : seq.getMaxValue();
            } else {
                next = candidate.longValue();
            }
            lastValues.put(seq, next);
            return ValueLong.get(next);
        }
    }

    /**
     * Whether this column's value for existing rows can be computed during the
     * side-effect-free pre-validation pass. Computed columns and general
     * non-constant defaults are validated after materialization instead.
     */
    public boolean canValidateForAlter(ServerSession session) {
        if (isComputed) {
            return false;
        }
        IExpression expr = defaultExpression;
        if (expr != null && !expr.isConstant()
                && findSimpleDefaultSequence(session, expr) == null) {
            return false;
        }
        return areCheckConstraintsSideEffectFree();
    }

    private boolean areCheckConstraintsSideEffectFree() {
        if (checkConstraints == null || checkConstraints.isEmpty()) {
            return true;
        }
        for (CheckConstraint cc : checkConstraints) {
            if (cc.enforced && !isExpressionSideEffectFree(cc.expression)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Conservative side-effect-free/determinism check used by DDL validation.
     * Expressions that reference sequences, Java functions/built-ins or call
     * arbitrary SQL functions are deferred to post-materialization validation
     * so pre-validation never consumes sequences or runs non-deterministic
     * user code.
     */
    public static boolean isExpressionSideEffectFree(IExpression expr) {
        if (expr == null) {
            return true;
        }
        try {
            HashSet<Object> dependencies = new HashSet<>();
            expr.getDependencies(dependencies);
            for (Object dep : dependencies) {
                if (dep instanceof Sequence
                        || dep instanceof com.lealone.db.schema.FunctionAlias) {
                    return false;
                }
            }
        } catch (RuntimeException e) {
            return false;
        }
        String sql = expr.getSQL();
        if (sql == null) {
            return false;
        }
        return isSqlSideEffectFree(sql);
    }

    private static boolean isSqlSideEffectFree(String sql) {
        int len = sql.length();
        for (int i = 0; i < len; i++) {
            char c = sql.charAt(i);
            if (c == '\'') {
                i++;
                while (i < len) {
                    char q = sql.charAt(i);
                    if (q == '\'') {
                        if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                            i += 2;
                            continue;
                        }
                        break;
                    }
                    i++;
                }
            } else if (c == '"') {
                int start = i;
                i++;
                while (i < len) {
                    if (sql.charAt(i) == '"') {
                        if (i + 1 < len && sql.charAt(i + 1) == '"') {
                            i += 2;
                            continue;
                        }
                        break;
                    }
                    i++;
                }
                int j = i + 1;
                while (j < len && Character.isWhitespace(sql.charAt(j))) {
                    j++;
                }
                if (j < len && sql.charAt(j) == '(' && start >= 0) {
                    // Quoted identifiers can also name functions.
                    return false;
                }
            } else if (Character.isLetter(c) || c == '_' || c == '$') {
                int start = i;
                i++;
                while (i < len) {
                    char n = sql.charAt(i);
                    if (Character.isLetterOrDigit(n) || n == '_' || n == '$') {
                        i++;
                    } else {
                        break;
                    }
                }
                String word = sql.substring(start, i).toUpperCase();
                int j = i;
                while (j < len && Character.isWhitespace(sql.charAt(j))) {
                    j++;
                }
                if (isSideEffectingKeyword(word)) {
                    return false;
                }
                boolean controlKeyword = "AND".equals(word) || "OR".equals(word)
                        || "NOT".equals(word) || "IN".equals(word) || "IS".equals(word)
                        || "NULL".equals(word) || "TRUE".equals(word)
                        || "FALSE".equals(word) || "CASE".equals(word)
                        || "WHEN".equals(word) || "THEN".equals(word)
                        || "ELSE".equals(word) || "END".equals(word)
                        || "BETWEEN".equals(word) || "LIKE".equals(word)
                        || "EXISTS".equals(word) || "AS".equals(word);
                if (j < len && sql.charAt(j) == '(' && !controlKeyword) {
                    // Any SQL function call may be non-deterministic or have
                    // side effects; defer it instead of pre-evaluating it.
                    return false;
                }
                i--;
            }
        }
        return true;
    }

    private static boolean isSideEffectingKeyword(String word) {
        return "NEXTVAL".equals(word) || "CURRVAL".equals(word)
                || "NEXT".equals(word) || "CURRENT".equals(word)
                || "SELECT".equals(word) || "RANDOM".equals(word)
                || "RAND".equals(word) || "SECURE_RAND".equals(word)
                || "RANDOM_NORMAL".equals(word) || "RANDOM_UUID".equals(word)
                || "SYS_GUID".equals(word) || "UUIDV4".equals(word)
                || "UUIDV7".equals(word) || "USER".equals(word)
                || "CURRENT_USER".equals(word) || "SESSION_ID".equals(word)
                || "TRANSACTION_ID".equals(word) || "TRANSACTION_ISOLATION_LEVEL".equals(word)
                || "IDENTITY".equals(word) || "LASTVAL".equals(word)
                || "LAST_INSERT_ID".equals(word) || "SCOPE_IDENTITY".equals(word)
                || "MEMORY_FREE".equals(word) || "MEMORY_USED".equals(word)
                || "DISK_SPACE_USED".equals(word) || "ARRAY_SAMPLE".equals(word)
                || "ARRAY_SHUFFLE".equals(word) || "CANCEL_SESSION".equals(word)
                || "SET".equals(word) || "CSVREAD".equals(word)
                || "CSVWRITE".equals(word) || "FILE_READ".equals(word)
                || "READONLY".equals(word) || "AUTOCOMMIT".equals(word)
                || "SCHEMA".equals(word) || "DATABASE".equals(word)
                || "CURRENT_DATE".equals(word) || "CURRENT_TIME".equals(word)
                || "CURRENT_TIMESTAMP".equals(word) || "LOCALTIME".equals(word)
                || "LOCALTIMESTAMP".equals(word) || "NOW".equals(word)
                || "SYSDATE".equals(word) || "SYSTIMESTAMP".equals(word)
                || "CURRENT_SCHEMA".equals(word) || "CURRENT_CATALOG".equals(word)
                || "CURRENT_PATH".equals(word) || "CURRENT_ROLE".equals(word);
    }

    public Value validateForAlter(ServerSession session, Value value, long sequencePosition) {
        return validateForAlter(session, value, new AlterValidationContext(session));
    }

    public Value validateForAlter(ServerSession session, Value value,
            AlterValidationContext context) {
        if (context == null) {
            context = new AlterValidationContext(session);
        }
        if (!areCheckConstraintsSideEffectFree()) {
            context.deferValidation();
            return null;
        }
        final IExpression localDefaultExpression = defaultExpression;
        if (value == null) {
            if (localDefaultExpression == null) {
                value = ValueNull.INSTANCE;
            } else {
                Value v = evaluateDefaultForAlter(session, localDefaultExpression, context);
                if (v == null) {
                    context.deferValidation();
                    return null;
                }
                value = v.convertTo(type);
            }
        } else {
            value = value.convertTo(type);
        }
        Mode mode = session.getDatabase().getMode();
        if (value == ValueNull.INSTANCE) {
            if (convertNullToDefault && localDefaultExpression != null) {
                Value v = evaluateDefaultForAlter(session, localDefaultExpression, context);
                if (v == null) {
                    context.deferValidation();
                    return null;
                }
                value = v.convertTo(type);
            }
            if (value == ValueNull.INSTANCE && !nullable) {
                if (mode.convertInsertNullToZero) {
                    DataType dt = DataType.getDataType(type);
                    if (dt.decimal) {
                        value = ValueInt.get(0).convertTo(type);
                    } else if (dt.type == Value.TIMESTAMP) {
                        value = ValueTimestamp.get(new Timestamp(session.getTransactionStart()));
                    } else if (dt.type == Value.TIME) {
                        value = ValueTime.fromNanos(0);
                    } else if (dt.type == Value.DATE) {
                        value = ValueDate.get(new Date(session.getTransactionStart()));
                    } else {
                        value = ValueString.get("").convertTo(type);
                    }
                } else {
                    throw DbException.get(ErrorCode.COLUMN_CONTAINS_NULL_VALUES_1, getSQL());
                }
            }
        }
        checkValue(session, value);
        value = value.convertScale(mode.convertOnlyToSmallerScale, scale);
        if (precision > 0 && !value.checkPrecision(precision)) {
            String s = value.getTraceSQL();
            if (s.length() > 127) {
                s = s.substring(0, 128) + "...";
            }
            throw DbException.get(ErrorCode.VALUE_TOO_LONG_2, getCreateSQL(),
                    s + " (" + value.getPrecision() + ")");
        }
        return value;
    }

    private Value evaluateDefaultForAlter(ServerSession session, IExpression expr,
            AlterValidationContext context) {
        if (expr.isConstant()) {
            return expr.getValue(session);
        }
        Sequence seq = findSimpleDefaultSequence(session, expr);
        if (seq != null) {
            return context.nextSequenceValue(seq);
        }
        // Non-constant defaults may have side effects (random, functions, ...).
        // Callers must use post-materialization validation for them.
        return null;
    }

    private static String stripOuterParens(String sql) {
        String s = sql.trim();
        while (s.length() >= 2 && s.charAt(0) == '(') {
            int close = findMatchingParen(s, 0);
            if (close != s.length() - 1) {
                break;
            }
            s = s.substring(1, close).trim();
        }
        return s;
    }

    private static boolean startsWithIgnoreCase(String s, String prefix) {
        return s.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    /**
     * Recognize only a direct sequence next-value expression. Complex
     * expressions containing a sequence are materialized and validated with
     * their real values instead of applying a shortcut forecast.
     */
    private Sequence findSimpleDefaultSequence(ServerSession session, IExpression expr) {
        String sql = expr.getSQL();
        if (sql == null) {
            return null;
        }
        String s = stripOuterParens(sql);
        if (startsWithIgnoreCase(s, "NEXT VALUE FOR")) {
            String raw = s.substring("NEXT VALUE FOR".length()).trim();
            if (raw.isEmpty() || !isSimpleSequenceName(raw)) {
                return null;
            }
            return lookupSequence(session, raw);
        }
        if (startsWithIgnoreCase(s, "NEXTVAL")) {
            int pos = "NEXTVAL".length();
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) {
                pos++;
            }
            if (pos >= s.length() || s.charAt(pos) != '(') {
                return null;
            }
            int close = findMatchingParen(s, pos);
            if (close != s.length() - 1) {
                return null;
            }
            String args = s.substring(pos + 1, close);
            String raw = extractNextvalName(args);
            if (raw == null || !isSimpleSequenceName(raw)) {
                return null;
            }
            return lookupSequence(session, raw);
        }
        return null;
    }

    private static boolean isSimpleSequenceName(String raw) {
        // Qualified identifier only; reject trailing operators/expressions.
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == ' ' && (i == 0 || raw.charAt(i - 1) != '.')) {
                // spaces may only occur around a dot or inside quotes
                return false;
            }
            if ("+-*/%()".indexOf(c) >= 0) {
                return false;
            }
        }
        return true;
    }

    private static int findMatchingParen(String sql, int open) {
        int depth = 0;
        boolean single = false;
        boolean dbl = false;
        for (int i = open; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (single) {
                if (c == '\'' && i + 1 < sql.length() && sql.charAt(i + 1) == '\'') {
                    i++;
                } else if (c == '\'') {
                    single = false;
                }
            } else if (dbl) {
                if (c == '"') {
                    dbl = false;
                }
            } else if (c == '\'') {
                single = true;
            } else if (c == '"') {
                dbl = true;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static String extractNextvalName(String args) {
        ArrayList<String> parts = new ArrayList<>();
        StringBuilder buff = new StringBuilder();
        boolean single = false;
        boolean dbl = false;
        for (int i = 0; i < args.length(); i++) {
            char c = args.charAt(i);
            if (single) {
                if (c == '\'' && i + 1 < args.length() && args.charAt(i + 1) == '\'') {
                    buff.append(c);
                    i++;
                } else if (c == '\'') {
                    single = false;
                } else {
                    buff.append(c);
                }
            } else if (dbl) {
                if (c == '"') {
                    dbl = false;
                } else {
                    buff.append(c);
                }
            } else if (c == '\'') {
                single = true;
            } else if (c == '"') {
                dbl = true;
            } else if (c == ',') {
                parts.add(buff.toString().trim());
                buff.setLength(0);
            } else {
                buff.append(c);
            }
        }
        parts.add(buff.toString().trim());
        if (parts.size() == 1) {
            return parts.get(0).isEmpty() ? null : parts.get(0);
        }
        if (parts.size() == 2) {
            String schema = parts.get(0);
            String seq = parts.get(1);
            if (schema.isEmpty() || seq.isEmpty()) {
                return null;
            }
            return schema + "." + seq;
        }
        return null;
    }

    private Sequence lookupSequence(ServerSession session, String rawName) {
        String name = rawName.trim();
        while (name.startsWith("(") && name.endsWith(")")) {
            name = name.substring(1, name.length() - 1).trim();
        }
        if (name.isEmpty()) {
            return null;
        }
        String schemaName = null;
        String seqName = name;
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            schemaName = unquoteIdentifier(name.substring(0, dot).trim());
            seqName = unquoteIdentifier(name.substring(dot + 1).trim());
        } else {
            seqName = unquoteIdentifier(name);
        }
        Schema schema = schemaName != null ? session.getDatabase().findSchema(session, schemaName)
                : (table != null ? table.getSchema()
                        : session.getDatabase().findSchema(session,
                                session.getCurrentSchemaName()));
        if (schema == null) {
            return null;
        }
        Sequence seq = schema.findSequence(session, seqName);
        if (seq == null) {
            seq = schema.findSequence(session, seqName.toUpperCase());
        }
        return seq;
    }

    private static String unquoteIdentifier(String s) {
        if (s.length() >= 2) {
            char first = s.charAt(0);
            char last = s.charAt(s.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return s.substring(1, s.length() - 1);
            }
        }
        return s;
    }

    private void updateSequenceIfRequired(ServerSession session, Value value) {
        if (sequence != null) {
            Sequence seq = sequence;
            if (seq.isInvalid()) {
                // 同 SequenceValue.getValue: 序列已经不在 schema 里时要报"序列不存在",
                // 不能把 null 赋回去再用它调用 tryLock —— 那会变成裸空指针。
                Sequence newSequence = seq.getNewSequence(session);
                if (newSequence == null)
                    throw DbException.get(ErrorCode.SEQUENCE_NOT_FOUND_1, seq.getName());
                sequence = newSequence;
                seq = newSequence;
            } else {
                // 当前事务里可能已经ALTER SEQUENCE(旧引用尚未提交替换)，
                // 显式解析到本次事务看到的live sequence，避免用旧对象的increment/cache。
                Sequence live = seq.resolveLiveSequence(session);
                if (live != seq) {
                    seq = live;
                }
            }
            // 更新sequence前需要加锁，否则sequence的当前值有可能不是递增的
            seq.tryLock(session);
            try {
                long current = seq.getCurrentValue(session);
                long inc = seq.getIncrement();
                long now = value.getLong();
                boolean update = false;
                if (inc > 0 && now > current) {
                    update = true;
                } else if (inc < 0 && now < current) {
                    update = true;
                }
                if (update) {
                    seq.modify(session, now + inc, null, null, null, true, true);
                    session.setLastIdentity(now);
                    seq.flush(session, 0, true);
                }
            } finally {
                // getCurrentValue/modify/flush抛异常时也必须释放非事务序列本次新增的锁
                seq.unlockIfNotTransactional(session);
            }
        }
    }

    /**
     * Convert the auto-increment flag to a sequence that is linked with this
     * table.
     *
     * @param session the session
     * @param schema the schema where the sequence should be generated
     * @param id the object id
     * @param temporary true if the sequence is temporary and does not need to
     *            be stored
     */
    public void convertAutoIncrementToSequence(ServerSession session, Schema schema, int id,
            boolean temporary, DbObjectLock lock) {
        if (!autoIncrement) {
            DbException.throwInternalError();
        }
        if ("IDENTITY".equals(originalSQL)) {
            originalSQL = "BIGINT";
        } else if ("SERIAL".equals(originalSQL)) {
            originalSQL = "INT";
        }
        String sequenceName;
        while (true) {
            ValueUuid uuid = ValueUuid.getNewRandom();
            String s = uuid.getString();
            s = s.replace('-', '_').toUpperCase();
            sequenceName = "SYSTEM_SEQUENCE_" + s;
            if (schema.findSequence(session, sequenceName) == null) {
                break;
            }
        }
        Sequence seq = new Sequence(schema, id, sequenceName, start, increment);
        if (temporary) {
            seq.setTemporary(true);
        } else {
            schema.add(session, seq, lock);
        }
        setAutoIncrement(false, 0, 0);
        setDefaultExpression(session, session.getDatabase().getSQLEngine().createSequenceValue(seq));
        setSequence(seq);
    }

    /**
     * Prepare all expressions of this column.
     *
     * @param session the session
     */
    public void prepareExpression(Session session, IExpression.Evaluator evaluator) {
        if (defaultExpression != null) {
            defaultExpression = evaluator.optimizeExpression(session, defaultExpression);
            defaultExpressionEvaluator = evaluator;
        }
    }

    public String getCreateSQL() {
        return getCreateSQL(false);
    }

    public String getCreateSQL(boolean exceptName) {
        StringBuilder buff = new StringBuilder();
        if (!exceptName && name != null) {
            buff.append(quoteIdentifier(name)).append(' ');
        }
        if (originalSQL != null) {
            buff.append(originalSQL);
        } else {
            if (type == Value.JAVA_OBJECT && table != null)
                buff.append(table.getName());
            else
                buff.append(DataType.getDataType(type).name);
            switch (type) {
            case Value.DECIMAL:
                buff.append('(').append(precision).append(", ").append(scale).append(')');
                break;
            case Value.BYTES:
            case Value.STRING:
            case Value.STRING_IGNORECASE:
            case Value.STRING_FIXED:
                if (precision < Integer.MAX_VALUE) {
                    buff.append('(').append(precision).append(')');
                }
                break;
            case Value.ENUM:
                ((EnumColumn) this).toSQL(buff);
                break;
            default:
            }
        }
        if (defaultExpression != null) {
            String sql = defaultExpression.getSQL();
            if (sql != null) {
                if (isComputed) {
                    if (generated) {
                        buff.append(" GENERATED ALWAYS AS ").append(StringUtils.enclose(sql))
                                .append(" STORED");
                    } else {
                        buff.append(" AS ").append(sql);
                    }
                } else {
                    buff.append(" DEFAULT ").append(sql);
                }
            }
        }
        if (!nullable) {
            if (notNullConstraintName != null) {
                buff.append(" CONSTRAINT ").append(quoteIdentifier(notNullConstraintName))
                        .append(" NOT NULL");
            } else {
                buff.append(" NOT NULL");
            }
        }
        if (convertNullToDefault) {
            buff.append(" NULL_TO_DEFAULT");
        }
        if (sequence != null) {
            buff.append(" SEQUENCE ").append(sequence.getSQL());
        }
        if (selectivity != 0) {
            buff.append(" SELECTIVITY ").append(selectivity);
        }
        if (comment != null) {
            buff.append(" COMMENT ").append(StringUtils.quoteStringSQL(comment));
        }
        if (checkConstraints != null) {
            for (CheckConstraint cc : checkConstraints) {
                buff.append(" CHECK ").append(cc.expression.getSQL());
                if (!cc.enforced) {
                    buff.append(" NOT ENFORCED");
                }
            }
        }
        return buff.toString();
    }

    public boolean isNullable() {
        return nullable;
    }

    public void setOriginalSQL(String original) {
        originalSQL = original;
    }

    public String getOriginalSQL() {
        return originalSQL;
    }

    public IExpression getDefaultExpression() {
        return defaultExpression;
    }

    public boolean isAutoIncrement() {
        return autoIncrement;
    }

    /**
     * Set the autoincrement flag and related properties of this column.
     *
     * @param autoInc the new autoincrement flag
     * @param start the sequence start value
     * @param increment the sequence increment
     */
    public void setAutoIncrement(boolean autoInc, long start, long increment) {
        this.autoIncrement = autoInc;
        this.start = start;
        this.increment = increment;
        this.nullable = false;
        if (autoInc) {
            convertNullToDefault = true;
        }
    }

    public void setConvertNullToDefault(boolean convert) {
        this.convertNullToDefault = convert;
    }

    /**
     * Rename the column. This method will only set the column name to the new
     * value.
     *
     * @param newName the new column name
     */
    public void rename(String newName) {
        this.name = newName;
    }

    public void setSequence(Sequence sequence) {
        this.sequence = sequence;
    }

    public Sequence getSequence() {
        return sequence;
    }

    /**
     * Get the selectivity of the column. Selectivity 100 means values are
     * unique, 10 means every distinct value appears 10 times on average.
     *
     * @return the selectivity
     */
    public int getSelectivity() {
        return selectivity == 0 ? Constants.SELECTIVITY_DEFAULT : selectivity;
    }

    /**
     * Set the new selectivity of a column.
     *
     * @param selectivity the new value
     */
    public void setSelectivity(int selectivity) {
        selectivity = selectivity < 0 ? 0 : (selectivity > 100 ? 100 : selectivity);
        this.selectivity = selectivity;
    }

    /**
     * Add a check constraint expression to this column. An existing check
     * constraint constraint is added using AND.
     *
     * @param session the session
     * @param expr the (additional) constraint
     */
    public void addCheckConstraint(ServerSession session, IExpression expr,
            IExpression.Evaluator evaluator) {
        addCheckConstraint(session, expr, evaluator, true);
    }

    public void addCheckConstraint(ServerSession session, IExpression expr,
            IExpression.Evaluator evaluator, boolean enforced) {
        if (expr == null) {
            return;
        }
        synchronized (this) {
            String oldName = name;
            if (name == null) {
                name = "VALUE";
            }
            expr = evaluator.optimizeExpression(session, expr);
            name = oldName;
        }
        // Check that the expression is mapped/evaluatable, but never evaluate
        // expressions that may have side effects (for example NEXTVAL or
        // RANDOM) merely while parsing DDL.
        if (isExpressionSideEffectFree(expr)) {
            synchronized (this) {
                evaluator.getExpressionValue(session, expr, ValueNull.INSTANCE);
            }
        }
        if (checkConstraints == null) {
            checkConstraints = new ArrayList<>();
        }
        checkConstraints.add(new CheckConstraint(expr, evaluator, enforced));
    }

    public boolean isCheckEnforced() {
        if (checkConstraints == null || checkConstraints.isEmpty()) {
            return true;
        }
        for (CheckConstraint cc : checkConstraints) {
            if (cc.enforced) {
                return true;
            }
        }
        return false;
    }

    public void setCheckEnforced(boolean enforced) {
        if (checkConstraints != null) {
            for (CheckConstraint cc : checkConstraints) {
                cc.enforced = enforced;
            }
        }
    }

    /**
     * Remove the check constraint if there is one.
     */
    public void removeCheckConstraint() {
        checkConstraints = null;
    }

    /**
     * Get the combined check constraint expression for this column if set.
     *
     * @param session the session
     * @param asColumnName the column name to use
     * @return the constraint expression
     */
    public IExpression getCheckConstraint(ServerSession session, String asColumnName) {
        if (checkConstraints == null || checkConstraints.isEmpty()) {
            return null;
        }
        IExpression combined = null;
        for (int i = 0; i < checkConstraints.size(); i++) {
            IExpression expr = getCheckConstraint(session, i, asColumnName);
            if (combined == null) {
                combined = expr;
            } else {
                combined = session.getDatabase().getSQLEngine().createConditionAndOr(true,
                        combined, expr);
            }
        }
        return combined;
    }

    public IExpression getCheckConstraint(ServerSession session, int index,
            String asColumnName) {
        if (checkConstraints == null || index < 0 || index >= checkConstraints.size()) {
            return null;
        }
        CheckConstraint cc = checkConstraints.get(index);
        com.lealone.sql.SQLParser parser = session.createParser();
        String sql;
        synchronized (this) {
            String oldName = name;
            name = asColumnName;
            sql = cc.expression.getSQL();
            name = oldName;
        }
        return parser.parseExpression(sql);
    }

    public int getCheckConstraintCount() {
        return checkConstraints == null ? 0 : checkConstraints.size();
    }

    public boolean isCheckConstraintEnforced(int index) {
        return checkConstraints != null && index >= 0 && index < checkConstraints.size()
                && checkConstraints.get(index).enforced;
    }

    public void copyCheckConstraints(ServerSession session, Column source, String asColumnName,
            IExpression.Evaluator evaluator) {
        if (source.checkConstraints == null) {
            return;
        }
        for (int i = 0; i < source.checkConstraints.size(); i++) {
            boolean enforced = source.isCheckConstraintEnforced(i);
            IExpression expr = source.getCheckConstraint(session, i, asColumnName);
            addCheckConstraint(session, expr, evaluator, enforced);
        }
    }

    public void renameCheckConstraints(ServerSession session, String newName,
            IExpression.Evaluator evaluator) {
        if (checkConstraints == null || checkConstraints.isEmpty()) {
            return;
        }
        ArrayList<CheckConstraint> old = checkConstraints;
        checkConstraints = new ArrayList<>(old.size());
        for (CheckConstraint cc : old) {
            com.lealone.sql.SQLParser parser = session.createParser();
            String sql;
            synchronized (this) {
                String oldName = name;
                name = newName;
                sql = cc.expression.getSQL();
                name = oldName;
            }
            IExpression expr = parser.parseExpression(sql);
            addCheckConstraint(session, expr, evaluator, cc.enforced);
        }
    }

    String getDefaultSQL() {
        return defaultExpression == null ? null : defaultExpression.getSQL();
    }

    int getPrecisionAsInt() {
        return MathUtils.convertLongToInt(precision);
    }

    DataType getDataType() {
        return DataType.getDataType(type);
    }

    /**
     * Get the check constraint SQL snippet.
     *
     * @param session the session
     * @param asColumnName the column name to use
     * @return the SQL snippet
     */
    String getCheckConstraintSQL(ServerSession session, String asColumnName) {
        IExpression constraint = getCheckConstraint(session, asColumnName);
        return constraint == null ? "" : constraint.getSQL();
    }

    public void setComment(String comment) {
        this.comment = comment;
    }

    public String getComment() {
        return comment;
    }

    public void setPrimaryKey(boolean primaryKey) {
        this.primaryKey = primaryKey;
    }

    void getDependencies(Set<DbObject> dependencies) {
        if (sequence != null) {
            dependencies.add(sequence);
            // ALTER SEQUENCE提交后旧引用是live sequence的alias，依赖检查也要覆盖live对象
            Sequence live = sequence.getLiveAlias();
            if (live != sequence) {
                dependencies.add(live);
            }
        }
        if (defaultExpression != null) {
            defaultExpression.getDependencies(dependencies);
        }
        if (checkConstraints != null) {
            for (CheckConstraint cc : checkConstraints) {
                cc.expression.getDependencies(dependencies);
            }
        }
    }

    public boolean isPrimaryKey() {
        return primaryKey;
    }

    @Override
    public String toString() {
        return name;
    }

    /**
     * Check whether the new column is of the same type and not more restricted
     * than this column.
     *
     * @param newColumn the new (target) column
     * @return true if the new column is compatible
     */
    public boolean isWideningConversion(Column newColumn) {
        if (type != newColumn.type) {
            return false;
        }
        if (precision > newColumn.precision) {
            return false;
        }
        if (scale != newColumn.scale) {
            return false;
        }
        if (nullable && !newColumn.nullable) {
            return false;
        }
        if (convertNullToDefault != newColumn.convertNullToDefault) {
            return false;
        }
        if (primaryKey != newColumn.primaryKey) {
            return false;
        }
        if (autoIncrement || newColumn.autoIncrement) {
            return false;
        }
        if ((checkConstraints != null && !checkConstraints.isEmpty())
                || (newColumn.checkConstraints != null && !newColumn.checkConstraints.isEmpty())) {
            return false;
        }
        if (convertNullToDefault || newColumn.convertNullToDefault) {
            return false;
        }
        if (defaultExpression != null || newColumn.defaultExpression != null) {
            return false;
        }
        if (isComputed || newColumn.isComputed) {
            return false;
        }
        return true;
    }

    /**
     * Copy the data of the source column into the current column.
     *
     * @param source the source column
     */
    public void copy(Column source) {
        // Keep the destination's stable identity; callers that need the source
        // identity assign it explicitly (for example getClone).
        if (source.checkConstraints == null) {
            checkConstraints = null;
        } else {
            checkConstraints = new ArrayList<>(source.checkConstraints.size());
            for (CheckConstraint cc : source.checkConstraints) {
                checkConstraints.add(cc.copy());
            }
        }
        displaySize = source.displaySize;
        name = source.name;
        precision = source.precision;
        scale = source.scale;
        // table is not set
        // columnId is not set
        nullable = source.nullable;
        defaultExpression = source.defaultExpression;
        defaultExpressionEvaluator = source.defaultExpressionEvaluator;
        originalSQL = source.originalSQL;
        // autoIncrement, start, increment is not set
        convertNullToDefault = source.convertNullToDefault;
        sequence = source.sequence;
        comment = source.comment;
        isComputed = source.isComputed;
        generated = source.generated;
        selectivity = source.selectivity;
        primaryKey = source.primaryKey;
        notNullConstraintName = source.notNullConstraintName;
    }

    /**
     * Restore column state from a rollback snapshot while keeping the current
     * logical identity (name/table/position) of this live column.
     */
    public void restoreFromSnapshot(Column source) {
        long currentIdentity = identity;
        String currentName = name;
        Table currentTable = table;
        int currentColumnId = columnId;
        copy(source);
        identity = currentIdentity;
        name = currentName;
        table = currentTable;
        columnId = currentColumnId;
    }

    public boolean isCollectionType() {
        return type == Value.LIST || type == Value.SET || type == Value.MAP;
    }

    public String getCollectionTypeCreateSQL(boolean exceptName) {
        if (getTable() != null)
            return getTable().getName();
        else
            return getCreateSQL(exceptName);
    }

    public boolean isEnumType() {
        return type == Value.ENUM;
    }

    public static class ListColumn extends Column {

        public final Column element;

        public ListColumn(String name, Column element) {
            super(name, Value.LIST);
            this.element = element;
        }

        @Override
        public String getCreateSQL(boolean exceptName) {
            StringBuilder buff = new StringBuilder();
            if (!exceptName)
                buff.append(getName()).append(' ');
            buff.append("list<").append(element.getCollectionTypeCreateSQL(true)).append('>');
            return buff.toString();
        }

        @Override
        public Table getTable() {
            return super.getTable() != null ? super.getTable() : element.getTable();
        }

        @Override
        public Value convert(Value v) {
            ValueList vl = (ValueList) super.convert(v);
            vl.convertComponent(element.type);
            return vl;
        }
    }

    public static class SetColumn extends Column {

        public final Column element;

        public SetColumn(String name, Column element) {
            super(name, Value.SET);
            this.element = element;
        }

        @Override
        public String getCreateSQL(boolean exceptName) {
            StringBuilder buff = new StringBuilder();
            if (!exceptName)
                buff.append(getName()).append(' ');
            buff.append("set<").append(element.getCollectionTypeCreateSQL(true)).append('>');
            return buff.toString();
        }

        @Override
        public Table getTable() {
            return super.getTable() != null ? super.getTable() : element.getTable();
        }

        @Override
        public Value convert(Value v) {
            ValueSet vs = (ValueSet) super.convert(v);
            vs.convertComponent(element.type);
            return vs;
        }
    }

    public static class MapColumn extends Column {

        public final Column key;
        public final Column value;

        public MapColumn(String name, Column key, Column value) {
            super(name, Value.MAP);
            this.key = key;
            this.value = value;
        }

        @Override
        public String getCreateSQL(boolean exceptName) {
            StringBuilder buff = new StringBuilder();
            if (!exceptName)
                buff.append(getName()).append(' ');
            buff.append("map<").append(key.getCollectionTypeCreateSQL(true)).append(',')
                    .append(value.getCollectionTypeCreateSQL(true)).append('>');
            return buff.toString();
        }

        @Override
        public Table getTable() {
            return super.getTable() != null ? super.getTable()
                    : (key.getTable() != null ? key.getTable() : value.getTable());
        }

        @Override
        public Value convert(Value v) {
            ValueMap vm = (ValueMap) super.convert(v);
            vm.convertComponent(key.type, value.type);
            return vm;
        }
    }

    public static class EnumColumn extends Column {

        private final List<String> enumerators;

        public EnumColumn(String name, List<String> enumerators) {
            super(name, Value.ENUM);
            this.enumerators = enumerators;
        }

        @Override
        public Value convert(Value v) {
            switch (v.getType()) {
            case Value.STRING:
            case Value.STRING_IGNORECASE:
            case Value.STRING_FIXED: {
                String label = v.getString();
                int ordinal = enumerators.indexOf(label);
                if (ordinal < 0)
                    throw DbException.get(ErrorCode.DATA_CONVERSION_ERROR_1,
                            "invalid enum label: " + label);
                return ValueEnum.get(label, ordinal + 1);
            }
            default:
                int ordinal = v.getInt();
                if (ordinal <= 0 || ordinal > enumerators.size())
                    throw DbException.get(ErrorCode.DATA_CONVERSION_ERROR_1, "invalid enum ordinal: "
                            + ordinal + ", valid enum ordinal: 1-" + enumerators.size());
                String label = enumerators.get(ordinal - 1);
                return ValueEnum.get(label, ordinal);
            }
        }

        public String getLabel(int ordinal) {
            return enumerators.get(ordinal - 1);
        }

        public void setLabel(Value value) {
            ((ValueEnum) value).setLabel(getLabel(value.getInt()));
        }

        private void toSQL(StringBuilder builder) {
            builder.append('(');
            for (int i = 0; i < enumerators.size(); i++) {
                if (i != 0) {
                    builder.append(", ");
                }
                builder.append('\'');
                String s = enumerators.get(i);
                for (int j = 0, length = s.length(); j < length; j++) {
                    char c = s.charAt(j);
                    if (c == '\'') {
                        builder.append('\'');
                    }
                    builder.append(c);
                }
                builder.append('\'');
            }
            builder.append(')');
        }
    }

    private String quoteIdentifier(String identifier) {
        return getSQLEngine().quoteIdentifier(identifier);
    }

    private SQLEngine getSQLEngine() {
        return table != null ? table.getDatabase().getSQLEngine() : SQLEngine.getDefaultSQLEngine();
    }
}
