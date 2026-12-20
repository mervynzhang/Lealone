/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.sql.expression.function;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;

import com.lealone.common.exceptions.DbException;
import com.lealone.common.util.JdbcUtils;
import com.lealone.common.util.StatementBuilder;
import com.lealone.common.util.StringUtils;
import com.lealone.common.util.Utils;
import com.lealone.db.Database;
import com.lealone.db.Mode;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.command.Command;
import com.lealone.db.schema.Schema;
import com.lealone.db.schema.Sequence;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.db.util.Csv;
import com.lealone.db.value.DataType;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueArray;
import com.lealone.db.value.ValueBoolean;
import com.lealone.db.value.ValueBytes;
import com.lealone.db.value.ValueDouble;
import com.lealone.db.value.ValueInt;
import com.lealone.db.value.ValueList;
import com.lealone.db.value.ValueLong;
import com.lealone.db.value.ValueMap;
import com.lealone.db.value.ValueNull;
import com.lealone.db.value.ValueResultSet;
import com.lealone.db.value.ValueString;
import com.lealone.sql.LealoneSQLParser;
import com.lealone.sql.expression.Expression;
import com.lealone.sql.expression.ExpressionColumn;
import com.lealone.sql.expression.SequenceValue;
import com.lealone.sql.expression.ValueExpression;
import com.lealone.sql.expression.Variable;
import com.lealone.storage.fs.FileUtils;

/**
 * Implementation of the system functions.
 * 
 * @author H2 Group
 * @author zhh
 */
public class SystemFunction extends BuiltInFunction {

    public static final int DATABASE = 150, USER = 151, CURRENT_USER = 152, IDENTITY = 153,
            SCOPE_IDENTITY = 154, AUTOCOMMIT = 155, READONLY = 156, DATABASE_PATH = 157,
            LOCK_TIMEOUT = 158, DISK_SPACE_USED = 159;

    public static final int IFNULL = 200, CASEWHEN = 201, CONVERT = 202, CAST = 203, COALESCE = 204,
            NULLIF = 205, CASE = 206, NEXTVAL = 207, CURRVAL = 208, ARRAY_GET = 209, CSVREAD = 210,
            CSVWRITE = 211, MEMORY_FREE = 212, MEMORY_USED = 213, TRANSACTION_ISOLATION_LEVEL = 214,
            SCHEMA = 215, SESSION_ID = 216, ARRAY_LENGTH = 217, GREATEST = 218, LEAST = 219,
            CANCEL_SESSION = 220, SET = 221, FILE_READ = 222, TRANSACTION_ID = 223, TRUNCATE_VALUE = 224,
            NVL2 = 225, DECODE = 226, ARRAY_CONTAINS = 227, ENCODE = 228;

    public static final int VERSION = 229;
    public static final int ROW_NUMBER = 230;
    public static final int ERROR_ON_NULL = 231;
    public static final int ARRAY_SAMPLE = 232;
    public static final int ARRAY_SHUFFLE = 233;
    public static final int ARRAY_SORT = 234;
    public static final int ARRAY_REVERSE = 235;
    public static final int REVERSE = 236;
    public static final int ERF = 237;
    public static final int ERFC = 238;
    public static final int GAMMA = 239;
    public static final int LGAMMA = 240;
    public static final int PG_INPUT_IS_VALID = 241;

    public static void init() {
        addFunctionNotDeterministic("DATABASE", DATABASE, 0, Value.STRING);
        addFunctionNotDeterministic("USER", USER, 0, Value.STRING);
        addFunctionNotDeterministic("CURRENT_USER", CURRENT_USER, 0, Value.STRING);
        addFunctionNotDeterministic("IDENTITY", IDENTITY, 0, Value.LONG);
        addFunctionNotDeterministic("SCOPE_IDENTITY", SCOPE_IDENTITY, 0, Value.LONG);
        addFunctionNotDeterministic("IDENTITY_VAL_LOCAL", IDENTITY, 0, Value.LONG);
        addFunctionNotDeterministic("LAST_INSERT_ID", IDENTITY, 0, Value.LONG);
        addFunctionNotDeterministic("LASTVAL", IDENTITY, 0, Value.LONG);
        addFunctionNotDeterministic("AUTOCOMMIT", AUTOCOMMIT, 0, Value.BOOLEAN);
        addFunctionNotDeterministic("READONLY", READONLY, 0, Value.BOOLEAN);
        addFunction("DATABASE_PATH", DATABASE_PATH, 0, Value.STRING);
        addFunctionNotDeterministic("LOCK_TIMEOUT", LOCK_TIMEOUT, 0, Value.INT);
        addFunctionWithNull("IFNULL", IFNULL, 2, Value.NULL);
        addFunctionWithNull("ISNULL", IFNULL, 2, Value.NULL);
        addFunctionWithNull("CASEWHEN", CASEWHEN, 3, Value.NULL);
        addFunctionWithNull("CONVERT", CONVERT, 1, Value.NULL);
        addFunctionWithNull("CAST", CAST, 1, Value.NULL);
        addFunctionWithNull("TRUNCATE_VALUE", TRUNCATE_VALUE, 3, Value.NULL);
        addFunctionWithNull("COALESCE", COALESCE, VAR_ARGS, Value.NULL);
        addFunctionWithNull("NVL", COALESCE, VAR_ARGS, Value.NULL);
        addFunctionWithNull("NVL2", NVL2, 3, Value.NULL);
        addFunctionWithNull("NULLIF", NULLIF, 2, Value.NULL);
        addFunctionWithNull("CASE", CASE, VAR_ARGS, Value.NULL);
        addFunctionNotDeterministic("NEXTVAL", NEXTVAL, VAR_ARGS, Value.LONG);
        addFunctionNotDeterministic("CURRVAL", CURRVAL, VAR_ARGS, Value.LONG);
        addFunction("ARRAY_GET", ARRAY_GET, 2, Value.STRING);
        addFunction("ARRAY_CONTAINS", ARRAY_CONTAINS, 2, Value.BOOLEAN, false, true);
        addFunction("CSVREAD", CSVREAD, VAR_ARGS, Value.RESULT_SET, false, false);
        addFunction("CSVWRITE", CSVWRITE, VAR_ARGS, Value.INT, false, false);
        addFunctionNotDeterministic("MEMORY_FREE", MEMORY_FREE, 0, Value.INT);
        addFunctionNotDeterministic("MEMORY_USED", MEMORY_USED, 0, Value.INT);
        addFunctionNotDeterministic("TRANSACTION_ISOLATION_LEVEL", TRANSACTION_ISOLATION_LEVEL, 0,
                Value.INT);
        addFunctionNotDeterministic("SCHEMA", SCHEMA, 0, Value.STRING);
        addFunctionNotDeterministic("SESSION_ID", SESSION_ID, 0, Value.INT);
        addFunction("ARRAY_LENGTH", ARRAY_LENGTH, 1, Value.INT);
        addFunctionWithNull("LEAST", LEAST, VAR_ARGS, Value.NULL);
        addFunctionWithNull("GREATEST", GREATEST, VAR_ARGS, Value.NULL);
        addFunctionNotDeterministic("CANCEL_SESSION", CANCEL_SESSION, 1, Value.BOOLEAN);
        addFunction("SET", SET, 2, Value.NULL, false, false);
        addFunction("FILE_READ", FILE_READ, VAR_ARGS, Value.NULL, false, false);
        addFunctionNotDeterministic("TRANSACTION_ID", TRANSACTION_ID, 0, Value.STRING);
        addFunctionWithNull("DECODE", DECODE, VAR_ARGS, Value.NULL);
        addFunction("ENCODE", ENCODE, 2, Value.STRING);
        addFunctionWithNull("ERROR_ON_NULL", ERROR_ON_NULL, 1, Value.NULL);
        addFunctionNotDeterministic("DISK_SPACE_USED", DISK_SPACE_USED, 1, Value.LONG);
        addFunction("VERSION", VERSION, 0, Value.STRING);
        addFunctionNotDeterministic("ARRAY_SAMPLE", ARRAY_SAMPLE, 2, Value.ARRAY);
        addFunctionNotDeterministic("ARRAY_SHUFFLE", ARRAY_SHUFFLE, 1, Value.ARRAY);
        addFunction("ARRAY_SORT", ARRAY_SORT, VAR_ARGS, Value.ARRAY);
        addFunction("ARRAY_REVERSE", ARRAY_REVERSE, 1, Value.ARRAY);
        addFunction("REVERSE", REVERSE, 1, Value.STRING);
        addFunction("ERF", ERF, 1, Value.DOUBLE);
        addFunction("ERFC", ERFC, 1, Value.DOUBLE);
        addFunction("GAMMA", GAMMA, 1, Value.DOUBLE);
        addFunction("LGAMMA", LGAMMA, 1, Value.DOUBLE);
        addFunction("PG_INPUT_IS_VALID", PG_INPUT_IS_VALID, 2, Value.BOOLEAN);

        // pseudo function
        addFunctionWithNull("ROW_NUMBER", ROW_NUMBER, 0, Value.LONG);

        // LEALONE_VERSION是VERSION的别名
        addFunction("LEALONE_VERSION", Function.getFunctionInfo("VERSION"));
    }

    protected SystemFunction(Database database, FunctionInfo info) {
        super(database, info);
    }

    @Override
    protected Value getValue0(ServerSession session) {
        Value result;
        switch (info.type) {
        case DATABASE:
            result = ValueString.get(database.getShortName());
            break;
        case USER:
        case CURRENT_USER:
            result = ValueString.get(session.getUser().getName());
            break;
        case IDENTITY:
            result = ValueLong.get(session.getLastIdentity());
            break;
        case SCOPE_IDENTITY:
            result = ValueLong.get(session.getLastScopeIdentity());
            break;
        case AUTOCOMMIT:
            result = ValueBoolean.get(session.isAutoCommit());
            break;
        case READONLY:
            result = ValueBoolean.get(database.isReadOnly());
            break;
        case DATABASE_PATH: {
            String path = database.getDatabasePath();
            result = path == null ? (Value) ValueNull.INSTANCE : ValueString.get(path);
            break;
        }
        case LOCK_TIMEOUT:
            result = ValueInt.get(session.getLockTimeout());
            break;
        case MEMORY_FREE:
            session.getUser().checkAdmin();
            result = ValueInt.get(Utils.getMemoryFree());
            break;
        case MEMORY_USED:
            session.getUser().checkAdmin();
            result = ValueInt.get(Utils.getMemoryUsed());
            break;
        case TRANSACTION_ISOLATION_LEVEL:
            result = ValueInt.get(session.getTransactionIsolationLevel());
            break;
        case SCHEMA:
            result = ValueString.get(session.getCurrentSchemaName());
            break;
        case SESSION_ID:
            result = ValueInt.get(session.getId());
            break;
        case TRANSACTION_ID: {
            result = session.getTransactionId();
            break;
        }
        case VERSION:
            result = ValueString.get(session.getVersion());
            break;
        default:
            throw getUnsupportedException();
        }
        return result;
    }

    @Override
    protected Value getValue1(ServerSession session, Value v) {
        Value result;
        switch (info.type) {
        case DISK_SPACE_USED:
            result = ValueLong.get(getDiskSpaceUsed(session, v));
            break;
        case CAST:
        case CONVERT: {
            v = v.convertTo(dataType);
            Mode mode = database.getMode();
            v = v.convertScale(mode.convertOnlyToSmallerScale, scale);
            v = v.convertPrecision(getPrecision(), false);
            result = v;
            break;
        }
        case ARRAY_LENGTH: {
            if (v.getType() == Value.ARRAY) {
                Value[] list = ((ValueArray) v).getList();
                result = ValueInt.get(list.length);
            } else if (v.getType() == Value.LIST) {
                List<Value> list = ((ValueList) v).getList();
                result = ValueInt.get(list.size());
            } else {
                result = ValueNull.INSTANCE;
            }
            break;
        }
        case CANCEL_SESSION: {
            result = ValueBoolean.get(cancelStatement(session, v.getInt()));
            break;
        }
        case ERROR_ON_NULL: {
            if (v == ValueNull.INSTANCE) {
                throw DbException.get(ErrorCode.NULL_VALUE_NOT_ALLOWED);
            }
            result = v;
            break;
        }
        case ARRAY_SHUFFLE:
            result = arrayShuffle(session, v);
            break;
        case ARRAY_REVERSE:
            result = arrayReverse(v);
            break;
        case REVERSE:
            result = reverseValue(v);
            break;
        case ERF:
            result = ValueDouble.get(erf(v.getDouble()));
            break;
        case ERFC:
            result = ValueDouble.get(erfc(v.getDouble()));
            break;
        case GAMMA:
            result = ValueDouble.get(gammaFunction(v.getDouble()));
            break;
        case LGAMMA:
            result = ValueDouble.get(lgammaFunction(v.getDouble()));
            break;
        default:
            throw getUnsupportedException();
        }
        return result;
    }

    private static long getDiskSpaceUsed(ServerSession session, Value v0) {
        LealoneSQLParser p = new LealoneSQLParser(session);
        String sql = v0.getString();
        Table table = p.parseTableName(sql);
        return table.getDiskSpaceUsed();
    }

    private static boolean isLazyArgs(int type) {
        switch (type) {
        case IFNULL:
        case CASEWHEN:
        case COALESCE:
        case NVL2:
        case DECODE:
        case CASE:
        case GREATEST:
        case LEAST:
            return true;
        default:
            return false;
        }
    }

    private static boolean cancelStatement(ServerSession session, int targetSessionId) {
        session.getUser().checkAdmin();
        ServerSession[] sessions = session.getDatabase().getSessions(false);
        for (ServerSession s : sessions) {
            if (s.getId() == targetSessionId) {
                Command c = s.getCurrentCommand();
                if (c == null) {
                    return false;
                }
                c.cancel();
                return true;
            }
        }
        return false;
    }

    @Override
    protected Value getValueN(ServerSession session, Expression[] args, Value[] values) {
        // CASE、COALESCE这些函数的参数不一定被求值，不能提前把参数都算出来，
        // 否则没有被选中的分支也会执行(比如除以0)，聚合函数还会被算两次
        boolean lazyArgs = isLazyArgs(info.type);
        Value v0 = getNullOrValue(session, args, values, 0);
        Value v1 = lazyArgs ? null : getNullOrValue(session, args, values, 1);
        Value v2 = lazyArgs ? null : getNullOrValue(session, args, values, 2);
        Value v3 = lazyArgs ? null : getNullOrValue(session, args, values, 3);
        Value v4 = lazyArgs ? null : getNullOrValue(session, args, values, 4);
        Value v5 = lazyArgs ? null : getNullOrValue(session, args, values, 5);
        Value result;
        switch (info.type) {
        case ARRAY_SAMPLE:
            result = arraySample(session, v0, v1.getInt());
            break;
        case ARRAY_SORT:
            result = arraySort(session, v0, v1, v2);
            break;
        case PG_INPUT_IS_VALID:
            result = ValueBoolean.get(isValidInput(v0.getString(), v1.getString()));
            break;
        case NULLIF:
            // 相等返回null，不相等返回v0
            result = database.areEqual(v0, v1) ? ValueNull.INSTANCE : v0;
            break;
        case NEXTVAL: {
            Sequence sequence = getSequence(session, v0, v1);
            SequenceValue value = new SequenceValue(sequence);
            result = value.getValue(session);
            break;
        }
        case CURRVAL: {
            Sequence sequence = getSequence(session, v0, v1);
            result = ValueLong.get(sequence.getCurrentValue(session));
            break;
        }
        case CSVREAD: {
            String fileName = v0.getString();
            String columnList = v1 == null ? null : v1.getString();
            Csv csv = new Csv();
            String options = v2 == null ? null : v2.getString();
            String charset = null;
            if (options != null && options.indexOf('=') >= 0) {
                charset = csv.setOptions(options);
            } else {
                charset = options;
                String fieldSeparatorRead = v3 == null ? null : v3.getString();
                String fieldDelimiter = v4 == null ? null : v4.getString();
                String escapeCharacter = v5 == null ? null : v5.getString();
                Value v6 = getNullOrValue(session, args, values, 6);
                String nullString = v6 == null ? null : v6.getString();
                setCsvDelimiterEscape(csv, fieldSeparatorRead, fieldDelimiter, escapeCharacter);
                csv.setNullString(nullString);
            }
            char fieldSeparator = csv.getFieldSeparatorRead();
            String[] columns = StringUtils.arraySplit(columnList, fieldSeparator);
            try {
                ValueResultSet vr = ValueResultSet.get(csv.read(fileName, columns, charset));
                result = vr;
            } catch (SQLException e) {
                throw DbException.convert(e);
            }
            break;
        }
        case CSVWRITE: {
            session.getUser().checkAdmin();
            Connection conn = session.createNestedConnection(false);
            Csv csv = new Csv();
            String options = v2 == null ? null : v2.getString();
            String charset = null;
            if (options != null && options.indexOf('=') >= 0) {
                charset = csv.setOptions(options);
            } else {
                charset = options;
                String fieldSeparatorWrite = v3 == null ? null : v3.getString();
                String fieldDelimiter = v4 == null ? null : v4.getString();
                String escapeCharacter = v5 == null ? null : v5.getString();
                Value v6 = getNullOrValue(session, args, values, 6);
                String nullString = v6 == null ? null : v6.getString();
                Value v7 = getNullOrValue(session, args, values, 7);
                String lineSeparator = v7 == null ? null : v7.getString();
                setCsvDelimiterEscape(csv, fieldSeparatorWrite, fieldDelimiter, escapeCharacter);
                csv.setNullString(nullString);
                if (lineSeparator != null) {
                    csv.setLineSeparator(lineSeparator);
                }
            }
            try {
                int rows = csv.write(conn, v0.getString(), v1.getString(), charset);
                result = ValueInt.get(rows);
            } catch (SQLException e) {
                throw DbException.convert(e);
            }
            break;
        }
        case SET: {
            Variable var = (Variable) args[0];
            session.setVariable(var.getName(), v1);
            result = v1;
            break;
        }
        case FILE_READ: {
            session.getUser().checkAdmin();
            String fileName = v0.getString();
            boolean blob = args.length == 1;
            try {
                try (InputStream in = FileUtils.newInputStream(fileName)) {
                    if (blob) {
                        result = session.getDataHandler().getLobStorage().createBlob(in, -1);
                    } else {
                        Reader reader;
                        if (v1 == ValueNull.INSTANCE) {
                            reader = new InputStreamReader(in);
                        } else {
                            reader = new InputStreamReader(in, v1.getString());
                        }
                        result = session.getDataHandler().getLobStorage().createClob(reader, -1);
                    }
                }
            } catch (IOException e) {
                throw DbException.convertIOException(e, fileName);
            }
            break;
        }
        case TRUNCATE_VALUE: {
            result = v0.convertPrecision(v1.getLong(), v2.getBoolean());
            break;
        }
        case IFNULL: {
            result = v0;
            if (v0 == ValueNull.INSTANCE) {
                result = getNullOrValue(session, args, values, 1);
            }
            break;
        }
        case CASEWHEN: {
            Value v;
            if (v0 == ValueNull.INSTANCE || !v0.getBoolean()) {
                v = getNullOrValue(session, args, values, 2);
            } else {
                v = getNullOrValue(session, args, values, 1);
            }
            result = v.convertTo(dataType);
            break;
        }
        case ENCODE: {
            result = ValueString.get(encode(getBinaryBytes(v0), v1.getString()));
            break;
        }
        case DECODE: {
            if (args.length == 2) {
                Value format = getNullOrValue(session, args, values, 1);
                if (v0 == ValueNull.INSTANCE || format == ValueNull.INSTANCE) {
                    result = ValueNull.INSTANCE;
                } else {
                    result = ValueBytes.getNoCopy(decode(v0.getString(), format.getString()));
                }
                break;
            }
            int index = -1;
            for (int i = 1; i < args.length - 1; i += 2) {
                if (database.areEqual(v0, getNullOrValue(session, args, values, i))) {
                    index = i + 1;
                    break; // 要加break
                }
            }
            if (index < 0 && args.length % 2 == 0) {
                index = args.length - 1;
            }
            Value v = index < 0 ? ValueNull.INSTANCE : getNullOrValue(session, args, values, index);
            result = v.convertTo(dataType);
            break;
        }
        case NVL2: {
            Value v;
            if (v0 == ValueNull.INSTANCE) {
                v = getNullOrValue(session, args, values, 2);
            } else {
                v = getNullOrValue(session, args, values, 1);
            }
            result = v.convertTo(dataType);
            break;
        }
        case COALESCE: { // 返回第一个不为null的
            result = v0;
            for (int i = 0; i < args.length; i++) {
                Value v = getNullOrValue(session, args, values, i);
                if (!(v == ValueNull.INSTANCE)) {
                    result = v.convertTo(dataType);
                    break;
                }
            }
            break;
        }
        case GREATEST: // 最大的一个
        case LEAST: { // 最小的一个
            result = ValueNull.INSTANCE;
            for (int i = 0; i < args.length; i++) {
                Value v = getNullOrValue(session, args, values, i);
                if (!(v == ValueNull.INSTANCE)) {
                    v = v.convertTo(dataType);
                    if (result == ValueNull.INSTANCE) {
                        result = v;
                    } else {
                        int comp = database.compareTypeSafe(result, v);
                        if (info.type == GREATEST && comp < 0) {
                            result = v;
                        } else if (info.type == LEAST && comp > 0) {
                            result = v;
                        }
                    }
                }
            }
            break;
        }
        case CASE: {
            Expression then = null;
            // 像这样: SELECT SET(@v, 15), CASE WHEN @v<10 THEN 'Low' ELSE 'High' END
            // 此时v0为null
            if (v0 == null) {
                // Searched CASE expression
                // (null, when, then)
                // (null, when, then, else)
                // (null, when, then, when, then)
                // (null, when, then, when, then, else)
                for (int i = 1, len = args.length - 1; i < len; i += 2) {
                    Value when = args[i].getValue(session);
                    if (when.getBoolean()) {
                        then = args[i + 1];
                        break;
                    }
                }
            } else {
                // Simple CASE expression
                // (expr, when, then)
                // (expr, when, then, else)
                // (expr, when, then, when, then)
                // (expr, when, then, when, then, else)
                if (v0 != ValueNull.INSTANCE) {
                    for (int i = 1, len = args.length - 1; i < len; i += 2) {
                        Value when = args[i].getValue(session);
                        if (session.getDatabase().areEqual(v0, when)) {
                            then = args[i + 1];
                            break;
                        }
                    }
                }
            }
            if (then == null && args.length % 2 == 0) {
                // then = elsePart
                then = args[args.length - 1];
            }
            result = then == null ? ValueNull.INSTANCE : then.getValue(session);
            break;
        }
        case ARRAY_GET: {
            if (v0.getType() == Value.ARRAY) {
                int element = v1.getInt(); // 下标从1开始
                Value[] list = ((ValueArray) v0).getList();
                if (element < 1 || element > list.length) {
                    result = ValueNull.INSTANCE;
                } else {
                    result = list[element - 1];
                }
            } else if (v0.getType() == Value.LIST) {
                int element = v1.getInt(); // 下标从1开始
                List<Value> list = ((ValueList) v0).getList();
                if (element < 1 || element > list.size()) {
                    result = ValueNull.INSTANCE;
                } else {
                    result = list.get(element - 1);
                }
            } else if (v0.getType() == Value.MAP) {
                Map<Value, Value> map = ((ValueMap) v0).getMap();
                result = map.get(v1);
                if (result == null)
                    result = ValueNull.INSTANCE;
            } else {
                result = ValueNull.INSTANCE;
            }
            break;
        }
        case ARRAY_CONTAINS: {
            result = ValueBoolean.get(false);
            if (v0.getType() == Value.ARRAY) {
                Value[] list = ((ValueArray) v0).getList();
                if (v1 instanceof ValueArray) {
                    result = ValueBoolean.get(true);
                    Value[] list2 = ((ValueArray) v1).getList();
                    for (int i = 0; i < list2.length; i++) {
                        v1 = list2[i];
                        boolean b = false;
                        for (Value v : list) {
                            if (v.equals(v1)) {
                                b = true;
                                break;
                            }
                        }
                        if (b == false) {
                            result = ValueBoolean.get(false);
                            break;
                        }
                    }
                } else {
                    for (Value v : list) {
                        if (v.equals(v1)) {
                            result = ValueBoolean.get(true);
                            break;
                        }
                    }
                }
            } else if (v0.getType() == Value.LIST) {
                List<Value> list = ((ValueList) v0).getList();
                if (v1 instanceof ValueList) {
                    result = ValueBoolean.get(true);
                    List<Value> list2 = ((ValueList) v1).getList();
                    for (int i = 0; i < list2.size(); i++) {
                        v1 = list2.get(i);
                        boolean b = false;
                        for (Value v : list) {
                            if (v.equals(v1)) {
                                b = true;
                                break;
                            }
                        }
                        if (b == false) {
                            result = ValueBoolean.get(false);
                            break;
                        }
                    }
                } else {
                    for (Value v : list) {
                        if (v.equals(v1)) {
                            result = ValueBoolean.get(true);
                            break;
                        }
                    }
                }
            }
            break;
        }
        default:
            throw getUnsupportedException();
        }
        return result;
    }

    private Sequence getSequence(ServerSession session, Value v0, Value v1) {
        String schemaName, sequenceName;
        if (v1 == null) {
            LealoneSQLParser p = (LealoneSQLParser) session.getParser();
            String sql = v0.getString();
            Expression expr = p.parseExpression(sql);
            if (expr instanceof ExpressionColumn) {
                ExpressionColumn seq = (ExpressionColumn) expr;
                schemaName = seq.getOriginalTableAliasName();
                if (schemaName == null) {
                    schemaName = session.getCurrentSchemaName();
                    sequenceName = sql;
                } else {
                    sequenceName = seq.getColumnName();
                }
            } else {
                throw DbException.getSyntaxError(sql, 1);
            }
        } else {
            schemaName = v0.getString();
            sequenceName = v1.getString();
        }
        Schema s = database.findSchema(session, schemaName);
        if (s == null) {
            schemaName = StringUtils.toUpperEnglish(schemaName);
            s = database.getSchema(session, schemaName);
        }
        Sequence seq = s.findSequence(session, sequenceName);
        if (seq == null) {
            sequenceName = StringUtils.toUpperEnglish(sequenceName);
            seq = s.getSequence(session, sequenceName);
        }
        return seq;
    }

    private static void setCsvDelimiterEscape(Csv csv, String fieldSeparator, String fieldDelimiter,
            String escapeCharacter) {
        if (fieldSeparator != null) {
            csv.setFieldSeparatorWrite(fieldSeparator);
            if (fieldSeparator.length() > 0) {
                char fs = fieldSeparator.charAt(0);
                csv.setFieldSeparatorRead(fs);
            }
        }
        if (fieldDelimiter != null) {
            char fd = fieldDelimiter.length() == 0 ? 0 : fieldDelimiter.charAt(0);
            csv.setFieldDelimiter(fd);
        }
        if (escapeCharacter != null) {
            char ec = escapeCharacter.length() == 0 ? 0 : escapeCharacter.charAt(0);
            csv.setEscapeCharacter(ec);
        }
    }

    private static final char[] BASE64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
            .toCharArray();
    private static final char[] BASE64URL_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
            .toCharArray();
    private static final char[] BASE32HEX_ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUV"
            .toCharArray();

    private static byte[] getBinaryBytes(Value v) {
        switch (v.getType()) {
        case Value.BYTES:
        case Value.BLOB:
        case Value.JAVA_OBJECT:
            return v.getBytesNoCopy();
        default:
            return v.getString().getBytes(StandardCharsets.UTF_8);
        }
    }

    private static String encode(byte[] data, String format) {
        if ("hex".equalsIgnoreCase(format)) {
            return encodeHex(data);
        } else if ("escape".equalsIgnoreCase(format)) {
            return encodeEscape(data);
        } else if ("base64".equalsIgnoreCase(format)) {
            return encodeBase64(data, false);
        } else if ("base64url".equalsIgnoreCase(format)) {
            return encodeBase64(data, true);
        } else if ("base32hex".equalsIgnoreCase(format)) {
            return encodeBase32Hex(data);
        }
        throw unrecognizedEncoding(format);
    }

    private static byte[] decode(String data, String format) {
        if ("hex".equalsIgnoreCase(format)) {
            return decodeHex(data);
        } else if ("escape".equalsIgnoreCase(format)) {
            return decodeEscape(data);
        } else if ("base64".equalsIgnoreCase(format)) {
            return decodeBase64(data, false);
        } else if ("base64url".equalsIgnoreCase(format)) {
            return decodeBase64(data, true);
        } else if ("base32hex".equalsIgnoreCase(format)) {
            return decodeBase32Hex(data);
        }
        throw unrecognizedEncoding(format);
    }

    private static DbException unrecognizedEncoding(String format) {
        return DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                "unrecognized encoding: \"" + format + "\"");
    }

    private static DbException invalidEncodingData(String message) {
        return DbException.get(ErrorCode.INVALID_PARAMETER_VALUE, message);
    }

    private static DbException invalidByteaSyntax() {
        return DbException.get(ErrorCode.DATA_CONVERSION_ERROR_1, "bytea");
    }

    private static String encodeHex(byte[] data) {
        char[] chars = new char[data.length * 2];
        char[] hex = "0123456789abcdef".toCharArray();
        for (int i = 0; i < data.length; i++) {
            int c = data[i] & 0xff;
            chars[i + i] = hex[c >> 4];
            chars[i + i + 1] = hex[c & 0xf];
        }
        return new String(chars);
    }

    private static int hexDigit(int c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        } else if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        } else if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        return -1;
    }

    private static byte[] decodeHex(String text) {
        byte[] src = text.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream(src.length / 2);
        for (int i = 0; i < src.length;) {
            int c = src[i] & 0xff;
            if (c == ' ' || c == '\n' || c == '\t' || c == '\r') {
                i++;
                continue;
            }
            int v1 = hexDigit(c);
            if (v1 < 0) {
                throw invalidEncodingData("invalid hexadecimal digit: \"" + (char) c + "\"");
            }
            i++;
            if (i >= src.length) {
                throw invalidEncodingData("invalid hexadecimal data: odd number of digits");
            }
            c = src[i] & 0xff;
            int v2 = hexDigit(c);
            if (v2 < 0) {
                throw invalidEncodingData("invalid hexadecimal digit: \"" + (char) c + "\"");
            }
            i++;
            out.write((v1 << 4) | v2);
        }
        return out.toByteArray();
    }

    private static String encodeEscape(byte[] data) {
        StringBuilder buff = new StringBuilder(data.length);
        for (int i = 0; i < data.length; i++) {
            int c = data[i] & 0xff;
            if (c == 0 || c >= 128) {
                buff.append('\\');
                buff.append((char) ('0' + ((c >> 6) & 7)));
                buff.append((char) ('0' + ((c >> 3) & 7)));
                buff.append((char) ('0' + (c & 7)));
            } else if (c == '\\') {
                buff.append("\\\\");
            } else {
                buff.append((char) c);
            }
        }
        return buff.toString();
    }

    private static byte[] decodeEscape(String text) {
        byte[] src = text.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream(src.length);
        for (int i = 0; i < src.length;) {
            int c = src[i] & 0xff;
            if (c != '\\') {
                out.write(c);
                i++;
            } else if (i + 3 < src.length && src[i + 1] >= '0' && src[i + 1] <= '3'
                    && src[i + 2] >= '0' && src[i + 2] <= '7' && src[i + 3] >= '0'
                    && src[i + 3] <= '7') {
                int val = src[i + 1] - '0';
                val = (val << 3) + (src[i + 2] - '0');
                val = (val << 3) + (src[i + 3] - '0');
                out.write(val);
                i += 4;
            } else if (i + 1 < src.length && src[i + 1] == '\\') {
                out.write('\\');
                i += 2;
            } else {
                throw invalidByteaSyntax();
            }
        }
        return out.toByteArray();
    }

    private static String encodeBase64(byte[] data, boolean url) {
        char[] alphabet = url ? BASE64URL_ALPHABET : BASE64_ALPHABET;
        StringBuilder buff = new StringBuilder(((data.length + 2) / 3) * 4);
        int pos = 2;
        int buf = 0;
        int lineLength = 0;
        for (int i = 0; i < data.length; i++) {
            buf |= (data[i] & 0xff) << (pos << 3);
            pos--;
            if (pos < 0) {
                buff.append(alphabet[(buf >> 18) & 0x3f]);
                buff.append(alphabet[(buf >> 12) & 0x3f]);
                buff.append(alphabet[(buf >> 6) & 0x3f]);
                buff.append(alphabet[buf & 0x3f]);
                pos = 2;
                buf = 0;
                if (!url) {
                    lineLength += 4;
                    if (lineLength >= 76) {
                        buff.append('\n');
                        lineLength = 0;
                    }
                }
            }
        }
        if (pos != 2) {
            buff.append(alphabet[(buf >> 18) & 0x3f]);
            buff.append(alphabet[(buf >> 12) & 0x3f]);
            if (pos == 0) {
                buff.append(alphabet[(buf >> 6) & 0x3f]);
                if (!url) {
                    buff.append('=');
                }
            } else if (!url) {
                buff.append("==");
            }
        }
        return buff.toString();
    }

    private static int base64Value(int c) {
        if (c >= 'A' && c <= 'Z') {
            return c - 'A';
        } else if (c >= 'a' && c <= 'z') {
            return c - 'a' + 26;
        } else if (c >= '0' && c <= '9') {
            return c - '0' + 52;
        } else if (c == '+') {
            return 62;
        } else if (c == '/') {
            return 63;
        }
        return -1;
    }

    private static byte[] decodeBase64(String text, boolean url) {
        String name = url ? "base64url" : "base64";
        byte[] src = text.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream((src.length * 3) / 4);
        int b = 0;
        int buf = 0;
        int pos = 0;
        int end = 0;
        for (int i = 0; i < src.length;) {
            int c = src[i++] & 0xff;
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                continue;
            }
            if (url) {
                if (c == '-') {
                    c = '+';
                } else if (c == '_') {
                    c = '/';
                }
            }
            if (c == '=') {
                if (end == 0 || pos != 3) {
                    if (pos == 2) {
                        end = 1;
                    } else if (pos == 3) {
                        end = 2;
                    } else {
                        throw invalidEncodingData(
                                "unexpected \"=\" while decoding " + name + " sequence");
                    }
                }
                b = 0;
            } else {
                b = -1;
                if (c > 0 && c < 127 && end == 0) {
                    b = base64Value(c);
                }
                if (b < 0) {
                    throw invalidEncodingData("invalid symbol \"" + (char) c
                            + "\" found while decoding " + name + " sequence");
                }
            }
            buf = (buf << 6) + b;
            pos++;
            if (pos == 4) {
                out.write((buf >> 16) & 255);
                if (end == 0 || end > 1) {
                    out.write((buf >> 8) & 255);
                }
                if (end == 0 || end > 2) {
                    out.write(buf & 255);
                }
                buf = 0;
                pos = 0;
            }
        }
        if (url && end == 0 && pos == 2) {
            buf <<= 12;
            out.write((buf >> 16) & 0xff);
        } else if (url && end == 0 && pos == 3) {
            buf <<= 6;
            out.write((buf >> 16) & 0xff);
            out.write((buf >> 8) & 0xff);
        } else if (pos != 0) {
            throw invalidEncodingData("invalid " + name + " end sequence");
        }
        return out.toByteArray();
    }

    private static String encodeBase32Hex(byte[] data) {
        StringBuilder buff = new StringBuilder(((data.length + 4) / 5) * 8);
        int bitsBuffer = 0;
        int bitsInBuffer = 0;
        for (int i = 0; i < data.length; i++) {
            bitsBuffer = (bitsBuffer << 8) | (data[i] & 0xff);
            bitsInBuffer += 8;
            while (bitsInBuffer >= 5) {
                bitsInBuffer -= 5;
                buff.append(BASE32HEX_ALPHABET[(bitsBuffer >> bitsInBuffer) & 0x1f]);
                bitsBuffer &= (1 << bitsInBuffer) - 1;
            }
        }
        if (bitsInBuffer > 0) {
            buff.append(BASE32HEX_ALPHABET[(bitsBuffer << (5 - bitsInBuffer)) & 0x1f]);
        }
        while (buff.length() % 8 != 0) {
            buff.append('=');
        }
        return buff.toString();
    }

    private static int base32HexValue(int c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        } else if (c >= 'A' && c <= 'V') {
            return c - 'A' + 10;
        } else if (c >= 'a' && c <= 'v') {
            return c - 'a' + 10;
        }
        return -1;
    }

    private static byte[] decodeBase32Hex(String text) {
        StringBuilder symbols = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                continue;
            }
            symbols.append(c);
        }
        int length = symbols.length();
        if (length == 0) {
            return new byte[0];
        }
        if (length % 8 != 0) {
            throw invalidEncodingData("invalid base32hex length: " + length);
        }
        int padStart = length;
        for (int i = 0; i < length; i++) {
            if (symbols.charAt(i) == '=') {
                padStart = i;
                break;
            }
        }
        for (int i = padStart; i < length; i++) {
            if (symbols.charAt(i) != '=') {
                throw invalidEncodingData("invalid symbol \"" + symbols.charAt(i)
                        + "\" found while decoding base32hex sequence");
            }
        }
        int padCount = length - padStart;
        int symbolCount = padStart;
        int remainder = symbolCount % 8;
        int expectedPad;
        switch (remainder) {
        case 0:
            expectedPad = 0;
            break;
        case 2:
            expectedPad = 6;
            break;
        case 4:
            expectedPad = 4;
            break;
        case 5:
            expectedPad = 3;
            break;
        case 7:
            expectedPad = 1;
            break;
        default:
            throw invalidEncodingData("invalid base32hex symbol count: " + symbolCount);
        }
        if (padCount != expectedPad) {
            throw invalidEncodingData("invalid base32hex padding");
        }
        byte[] out = new byte[(symbolCount * 5) / 8];
        int outPos = 0;
        int bitsBuffer = 0;
        int bitsInBuffer = 0;
        for (int i = 0; i < symbolCount; i++) {
            char c = symbols.charAt(i);
            int val = (c > 0 && c < 127) ? base32HexValue(c) : -1;
            if (val < 0) {
                throw invalidEncodingData("invalid symbol \"" + c
                        + "\" found while decoding base32hex sequence");
            }
            bitsBuffer = (bitsBuffer << 5) | val;
            bitsInBuffer += 5;
            while (bitsInBuffer >= 8) {
                bitsInBuffer -= 8;
                out[outPos++] = (byte) ((bitsBuffer >> bitsInBuffer) & 0xff);
                bitsBuffer &= (1 << bitsInBuffer) - 1;
            }
        }
        if (bitsInBuffer > 0 && bitsBuffer != 0) {
            throw invalidEncodingData("non-zero padding bits while decoding base32hex sequence");
        }
        return out;
    }

    // ------------------------------------------------------------------
    // PostgreSQL 16/17/18 array, math, reverse and validation helpers
    // ------------------------------------------------------------------

    private static Value[] toArrayValues(Value v, String function) {
        if (v.getType() == Value.ARRAY) {
            return ((ValueArray) v).getList();
        }
        if (v.getType() == Value.LIST) {
            List<Value> list = ((ValueList) v).getList();
            return list.toArray(new Value[0]);
        }
        throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE, function + " requires an array");
    }

    private static Value newArrayValue(Value source, Value[] values) {
        if (source.getType() == Value.LIST) {
            return ValueList.get(((ValueList) source).getComponentType(), values);
        }
        return ValueArray.get(((ValueArray) source).getComponentType(), values);
    }

    private static Value arrayShuffle(ServerSession session, Value v) {
        Value[] src = toArrayValues(v, "array_shuffle()");
        if (src.length < 2) {
            return v;
        }
        Value[] values = src.clone();
        Random random = session.getRandom();
        for (int i = 0; i < values.length; i++) {
            int j = i + random.nextInt(values.length - i);
            Value tmp = values[i];
            values[i] = values[j];
            values[j] = tmp;
        }
        return newArrayValue(v, values);
    }

    private static Value arraySample(ServerSession session, Value v, int n) {
        Value[] src = toArrayValues(v, "array_sample()");
        int len = src.length;
        if (n < 0 || n > len) {
            throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                    "sample size must be between 0 and " + len);
        }
        if (n == 0 || len == 0) {
            return newArrayValue(v, new Value[0]);
        }
        Value[] values = src.clone();
        Random random = session.getRandom();
        for (int i = 0; i < n; i++) {
            int j = i + random.nextInt(len - i);
            Value tmp = values[i];
            values[i] = values[j];
            values[j] = tmp;
        }
        Value[] result = new Value[n];
        System.arraycopy(values, 0, result, 0, n);
        return newArrayValue(v, result);
    }

    private Value arraySort(ServerSession session, Value v, Value descendingValue,
            Value nullsFirstValue) {
        boolean descending = descendingValue != null && descendingValue.getBoolean();
        boolean nullsFirst = nullsFirstValue != null ? nullsFirstValue.getBoolean() : descending;
        Value[] src = toArrayValues(v, "array_sort()");
        if (src.length < 2) {
            return v;
        }
        Value[] values = src.clone();
        final boolean desc = descending;
        final boolean nf = nullsFirst;
        Arrays.sort(values, new Comparator<Value>() {
            @Override
            public int compare(Value a, Value b) {
                boolean an = a == ValueNull.INSTANCE;
                boolean bn = b == ValueNull.INSTANCE;
                if (an || bn) {
                    if (an && bn) {
                        return 0;
                    }
                    if (an) {
                        return nf ? -1 : 1;
                    }
                    return nf ? 1 : -1;
                }
                int cmp = database.compare(a, b);
                return desc ? -cmp : cmp;
            }
        });
        return newArrayValue(v, values);
    }

    private static Value arrayReverse(Value v) {
        Value[] src = toArrayValues(v, "array_reverse()");
        if (src.length < 2) {
            return v;
        }
        Value[] values = new Value[src.length];
        for (int i = 0; i < src.length; i++) {
            values[i] = src[src.length - 1 - i];
        }
        return newArrayValue(v, values);
    }

    private static Value reverseValue(Value v) {
        switch (v.getType()) {
        case Value.BYTES:
        case Value.BLOB:
        case Value.JAVA_OBJECT: {
            byte[] data = v.getBytesNoCopy();
            byte[] result = new byte[data.length];
            for (int i = 0; i < data.length; i++) {
                result[i] = data[data.length - 1 - i];
            }
            return ValueBytes.getNoCopy(result);
        }
        default: {
            String s = v.getString();
            int[] cps = s.codePoints().toArray();
            StringBuilder buff = new StringBuilder(s.length());
            for (int i = cps.length - 1; i >= 0; i--) {
                buff.appendCodePoint(cps[i]);
            }
            return ValueString.get(buff.toString());
        }
        }
    }

    private static double erfSeries(double x) {
        double xx = x * x;
        double term = x;
        double sum = x;
        for (int n = 1; n < 300; n++) {
            term *= -xx / n;
            double add = term / (2 * n + 1);
            sum += add;
            if (Math.abs(add) < Math.abs(sum) * 1e-17) {
                break;
            }
        }
        return 2.0 / Math.sqrt(Math.PI) * sum;
    }

    private static double erfcPositive(double x) {
        // Incomplete gamma Q(1/2, x^2) evaluated with a Lentz continued fraction.
        double z = x * x;
        double a = 0.5;
        double b = z + 1.0 - a;
        double c = 1.0 / 1e-300;
        double d = 1.0 / b;
        double h = d;
        for (int i = 1; i <= 300; i++) {
            double an = -i * (i - a);
            b += 2.0;
            d = an * d + b;
            if (Math.abs(d) < 1e-300) {
                d = 1e-300;
            }
            c = b + an / c;
            if (Math.abs(c) < 1e-300) {
                c = 1e-300;
            }
            d = 1.0 / d;
            double del = d * c;
            h *= del;
            if (Math.abs(del - 1.0) < 1e-15) {
                break;
            }
        }
        // lgamma(0.5) = log(sqrt(pi))
        return Math.exp(-z + 0.5 * Math.log(z) - 0.5723649429247001) * h;
    }

    private static double erf(double x) {
        if (Double.isNaN(x)) {
            return x;
        }
        if (x == 0.0) {
            return x;
        }
        if (x < 0.0) {
            return -erf(-x);
        }
        if (x >= 6.0) {
            return 1.0;
        }
        if (x < 2.0) {
            return erfSeries(x);
        }
        return 1.0 - erfcPositive(x);
    }

    private static double erfc(double x) {
        if (Double.isNaN(x)) {
            return x;
        }
        if (x < 0.0) {
            if (x < -27.0) {
                return 2.0;
            }
            return 2.0 - erfc(-x);
        }
        if (x >= 27.0) {
            return 0.0;
        }
        if (x < 2.0) {
            return 1.0 - erfSeries(x);
        }
        return erfcPositive(x);
    }

    private static final double[] LANCZOS = { 0.99999999999980993, 676.5203681218851,
            -1259.1392167224028, 771.32342877765313, -176.61502916214059, 12.507343278686905,
            -0.13857109526572012, 9.9843695780195716e-6, 1.5056327351493116e-7 };

    private static double computeGamma(double x) {
        double xx = x - 1.0;
        double a = LANCZOS[0];
        double t = xx + 7.5;
        for (int i = 1; i < LANCZOS.length; i++) {
            a += LANCZOS[i] / (xx + i);
        }
        return Math.sqrt(2.0 * Math.PI) * Math.pow(t, xx + 0.5) * Math.exp(-t) * a;
    }

    private static double lgammaFinite(double x) {
        double xx = x - 1.0;
        double a = LANCZOS[0];
        double t = xx + 7.5;
        for (int i = 1; i < LANCZOS.length; i++) {
            a += LANCZOS[i] / (xx + i);
        }
        return 0.5 * Math.log(2.0 * Math.PI) + (xx + 0.5) * Math.log(t) - t + Math.log(a);
    }

    private static DbException numericOverflow() {
        return DbException.get(ErrorCode.NUMERIC_VALUE_OUT_OF_RANGE_1,
                "value out of range: overflow");
    }

    private static double gammaFunction(double x) {
        if (Double.isNaN(x)) {
            return x;
        }
        if (x == Double.POSITIVE_INFINITY) {
            return x;
        }
        if (x == Double.NEGATIVE_INFINITY) {
            throw numericOverflow();
        }
        if (x <= 0.0 && x == Math.floor(x)) {
            throw numericOverflow();
        }
        double r;
        if (x > 0.0 && x <= 171.0 && x == Math.floor(x)) {
            // Exact factorial for positive integers (avoids 1-ulp Lanczos error).
            double f = 1.0;
            for (int i = 2; i < (int) x; i++) {
                f *= i;
            }
            r = f;
        } else if (x < 0.5) {
            r = Math.PI / (Math.sin(Math.PI * x) * computeGamma(1.0 - x));
        } else {
            r = computeGamma(x);
        }
        if (Double.isNaN(r) || Double.isInfinite(r)) {
            throw numericOverflow();
        }
        if (r == 0.0) {
            throw DbException.get(ErrorCode.NUMERIC_VALUE_OUT_OF_RANGE_1,
                    "value out of range: underflow");
        }
        return r;
    }

    private static double lgammaFunction(double x) {
        if (Double.isNaN(x)) {
            return x;
        }
        if (Double.isInfinite(x)) {
            return Double.POSITIVE_INFINITY;
        }
        if (x <= 0.0 && x == Math.floor(x)) {
            throw numericOverflow();
        }
        double r;
        if (x > 0.0 && x <= 171.0 && x == Math.floor(x)) {
            r = 0.0;
            for (int i = 2; i < (int) x; i++) {
                r += Math.log(i);
            }
        } else if (x < 0.5) {
            r = Math.log(Math.PI / Math.abs(Math.sin(Math.PI * x))) - lgammaFinite(1.0 - x);
        } else {
            r = lgammaFinite(x);
        }
        if (Double.isNaN(r) || Double.isInfinite(r)) {
            throw numericOverflow();
        }
        return r;
    }

    private static boolean isValidBooleanInput(String value) {
        String s = value.trim();
        if (s.isEmpty()) {
            return false;
        }
        if (s.length() == 1) {
            char c = Character.toLowerCase(s.charAt(0));
            if (c == '1' || c == 't' || c == 'y') {
                return true;
            }
            if (c == '0' || c == 'f' || c == 'n') {
                return true;
            }
        }
        // PostgreSQL accepts unambiguous case-insensitive prefixes of these words.
        String lower = s.toLowerCase(java.util.Locale.ROOT);
        int matches = 0;
        String[] words = { "true", "false", "yes", "no", "on", "off" };
        for (String word : words) {
            if (word.startsWith(lower)) {
                matches++;
            }
        }
        return matches == 1;
    }

    private static boolean isHexDigit(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    private static boolean isValidByteaInput(String s) {
        int len = s.length();
        if (len >= 2 && s.charAt(0) == '\\' && s.charAt(1) == 'x') {
            if (((len - 2) & 1) != 0) {
                return false;
            }
            for (int i = 2; i < len; i++) {
                if (!isHexDigit(s.charAt(i))) {
                    return false;
                }
            }
            return true;
        }
        for (int i = 0; i < len;) {
            char c = s.charAt(i);
            if (c == '\\') {
                if (i + 1 < len && s.charAt(i + 1) == '\\') {
                    i += 2;
                    continue;
                }
                if (i + 3 < len && s.charAt(i + 1) >= '0' && s.charAt(i + 1) <= '3'
                        && s.charAt(i + 2) >= '0' && s.charAt(i + 2) <= '7'
                        && s.charAt(i + 3) >= '0' && s.charAt(i + 3) <= '7') {
                    i += 4;
                    continue;
                }
                return false;
            }
            i++;
        }
        return true;
    }

    private static DbException invalidTypeModifier(String typeName) {
        return DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                "invalid type modifier for type \"" + typeName + "\"");
    }

    private static DbException typeModifierNotAllowed(String base) {
        return DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                "type modifier is not allowed for type \"" + base + "\"");
    }

    private static int parseSingleTypmod(String modifier, String typeName) {
        String m = modifier == null ? "" : modifier.trim();
        if (m.isEmpty() || m.indexOf(',') >= 0) {
            throw invalidTypeModifier(typeName);
        }
        try {
            return Integer.parseInt(m);
        } catch (NumberFormatException e) {
            throw invalidTypeModifier(typeName);
        }
    }

    private static boolean isValidStringLength(String value, String modifier, boolean hasModifier,
            boolean allowTrailingSpaceTruncation, String typeName) {
        if (!hasModifier) {
            return true;
        }
        int n = parseSingleTypmod(modifier, typeName);
        if (n < 1) {
            throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                    "length for type " + typeName + " must be at least 1");
        }
        if (n > 10485760) {
            throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                    "length for type " + typeName + " cannot exceed 10485760");
        }
        int charCount = value.codePointCount(0, value.length());
        if (charCount <= n) {
            return true;
        }
        if (!allowTrailingSpaceTruncation) {
            return false;
        }
        // PostgreSQL varchar/bpchar input silently clips extra trailing spaces (n >= 1 here).
        int offset = value.offsetByCodePoints(0, n);
        for (int i = offset; i < value.length(); i++) {
            if (value.charAt(i) != ' ') {
                return false;
            }
        }
        return true;
    }

    private static int[] parseNumericTypmod(String modifier, boolean hasModifier,
            String typeName) {
        if (!hasModifier) {
            return null;
        }
        String m = modifier == null ? "" : modifier.trim();
        if (m.isEmpty()) {
            throw invalidTypeModifier(typeName);
        }
        String[] parts = m.split(",", -1);
        if (parts.length < 1 || parts.length > 2) {
            throw invalidTypeModifier(typeName);
        }
        int precision;
        int scale;
        try {
            String p = parts[0].trim();
            if (p.isEmpty()) {
                throw new NumberFormatException();
            }
            precision = Integer.parseInt(p);
            if (parts.length == 2) {
                String s = parts[1].trim();
                if (s.isEmpty()) {
                    throw new NumberFormatException();
                }
                scale = Integer.parseInt(s);
            } else {
                scale = 0;
            }
        } catch (NumberFormatException e) {
            throw invalidTypeModifier(typeName);
        }
        if (precision < 1 || precision > 1000) {
            throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                    "NUMERIC precision " + precision + " must be between 1 and 1000");
        }
        if (scale < -1000 || scale > 1000) {
            throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                    "NUMERIC scale " + scale + " must be between -1000 and 1000");
        }
        return new int[] { precision, scale };
    }

    private static boolean isValidNumericTypmod(BigDecimal value, int[] typmod) {
        if (typmod == null) {
            return true;
        }
        int precision = typmod[0];
        int scale = typmod[1];
        try {
            BigDecimal rounded = value.setScale(scale, RoundingMode.HALF_UP);
            int maxIntegerDigits = precision - scale;
            BigDecimal limit = BigDecimal.ONE.scaleByPowerOfTen(maxIntegerDigits);
            return rounded.abs().compareTo(limit) < 0;
        } catch (ArithmeticException e) {
            return false;
        }
    }

    private static boolean isValidBitString(String value, String modifier, boolean hasModifier,
            boolean fixed, String typeName) {
        Integer limit = null;
        if (hasModifier) {
            int n = parseSingleTypmod(modifier, typeName);
            if (n <= 0) {
                throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                        "length for type " + typeName + " must be at least 1");
            }
            if (n > 83886080) {
                throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                        "length for type " + typeName + " cannot exceed 83886080");
            }
            limit = n;
        }
        int len = value.length();
        int offset = 0;
        boolean hex = false;
        if (len > 0) {
            char first = value.charAt(0);
            if (first == 'b' || first == 'B') {
                offset = 1;
            } else if (first == 'x' || first == 'X') {
                offset = 1;
                hex = true;
            }
        }
        for (int i = offset; i < len; i++) {
            char c = value.charAt(i);
            if (hex) {
                if (!isHexDigit(c)) {
                    return false;
                }
            } else if (c != '0' && c != '1') {
                return false;
            }
        }
        long bitLength = hex ? (long) (len - offset) * 4 : (len - offset);
        if (fixed) {
            // In PostgreSQL unadorned bit is bit(1) and requires the exact length.
            int required = limit == null ? 1 : limit;
            return bitLength == required;
        }
        return limit == null || bitLength <= limit;
    }

    private static boolean isValidNumericSpecial(String value) {
        String s = value.trim();
        return s.equalsIgnoreCase("NaN") || s.equalsIgnoreCase("Infinity")
                || s.equalsIgnoreCase("+Infinity") || s.equalsIgnoreCase("-Infinity")
                || s.equalsIgnoreCase("Inf") || s.equalsIgnoreCase("+Inf")
                || s.equalsIgnoreCase("-Inf");
    }

    private static boolean isAsciiSpace(char c) {
        return c == ' ' || (c >= '\t' && c <= '\r');
    }

    private static String trimPgSpace(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && isAsciiSpace(s.charAt(start))) {
            start++;
        }
        while (end > start && isAsciiSpace(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(start, end);
    }

    private static boolean isAsciiDigitChar(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isPgFloatSpecial(String s) {
        String t = s;
        if (t.startsWith("+") || t.startsWith("-")) {
            t = t.substring(1);
        }
        return t.equalsIgnoreCase("NaN") || t.equalsIgnoreCase("Infinity")
                || t.equalsIgnoreCase("Inf");
    }

    private static boolean isHexDigitChar(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    private static boolean isPgHexFloatSyntax(String s) {
        int len = s.length();
        int i = 0;
        if (i < len && (s.charAt(i) == '+' || s.charAt(i) == '-')) {
            i++;
        }
        if (i + 1 >= len || s.charAt(i) != '0'
                || (s.charAt(i + 1) != 'x' && s.charAt(i + 1) != 'X')) {
            return false;
        }
        i += 2;
        int intDigits = 0;
        while (i < len && isHexDigitChar(s.charAt(i))) {
            i++;
            intDigits++;
        }
        int fracDigits = 0;
        if (i < len && s.charAt(i) == '.') {
            i++;
            while (i < len && isHexDigitChar(s.charAt(i))) {
                i++;
                fracDigits++;
            }
        }
        if (intDigits == 0 && fracDigits == 0) {
            return false;
        }
        if (i < len && (s.charAt(i) == 'p' || s.charAt(i) == 'P')) {
            i++;
            if (i < len && (s.charAt(i) == '+' || s.charAt(i) == '-')) {
                i++;
            }
            int expDigits = 0;
            while (i < len && isAsciiDigitChar(s.charAt(i))) {
                i++;
                expDigits++;
            }
            if (expDigits == 0) {
                return false;
            }
        }
        return i == len;
    }

    private static boolean isPgFloatSyntax(String s) {
        if (isPgHexFloatSyntax(s)) {
            return true;
        }
        int len = s.length();
        int i = 0;
        if (i < len && (s.charAt(i) == '+' || s.charAt(i) == '-')) {
            i++;
        }
        int intDigits = 0;
        while (i < len && isAsciiDigitChar(s.charAt(i))) {
            i++;
            intDigits++;
        }
        int fracDigits = 0;
        if (i < len && s.charAt(i) == '.') {
            i++;
            while (i < len && isAsciiDigitChar(s.charAt(i))) {
                i++;
                fracDigits++;
            }
        }
        if (intDigits == 0 && fracDigits == 0) {
            return false;
        }
        if (i < len && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
            i++;
            if (i < len && (s.charAt(i) == '+' || s.charAt(i) == '-')) {
                i++;
            }
            int expDigits = 0;
            while (i < len && isAsciiDigitChar(s.charAt(i))) {
                i++;
                expDigits++;
            }
            if (expDigits == 0) {
                return false;
            }
        }
        return i == len;
    }

    private static boolean hasNonZeroMantissa(String s, boolean hex) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (hex) {
                if (c == 'p' || c == 'P') {
                    break;
                }
                if ((c >= '1' && c <= '9') || (c >= 'a' && c <= 'f')
                        || (c >= 'A' && c <= 'F')) {
                    return true;
                }
            } else {
                if (c == 'e' || c == 'E') {
                    break;
                }
                if (c >= '1' && c <= '9') {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isValidFloatInput(String value, boolean single) {
        String s = trimPgSpace(value);
        if (s.isEmpty()) {
            return false;
        }
        if (isPgFloatSpecial(s)) {
            return true;
        }
        if (!isPgFloatSyntax(s)) {
            return false;
        }
        boolean hex = isPgHexFloatSyntax(s);
        String parseValue = s;
        if (hex) {
            int p = -1;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == 'p' || c == 'P') {
                    p = i;
                    break;
                }
            }
            if (p < 0) {
                parseValue = s + "p0";
            }
        }
        try {
            if (single) {
                float f = Float.parseFloat(parseValue);
                if (Float.isNaN(f) || Float.isInfinite(f)) {
                    return false;
                }
                return f != 0.0f || !hasNonZeroMantissa(s, hex);
            } else {
                double d = Double.parseDouble(parseValue);
                if (Double.isNaN(d) || Double.isInfinite(d)) {
                    return false;
                }
                return d != 0.0 || !hasNonZeroMantissa(s, hex);
            }
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static void validateTimeTypmod(String modifier, boolean hasModifier,
            String typeName) {
        if (!hasModifier) {
            return;
        }
        int precision = parseSingleTypmod(modifier, typeName);
        if (precision < 0) {
            throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                    StringUtils.toUpperEnglish(typeName) + "(" + precision
                            + ") precision must not be negative");
        }
        if (precision > 6) {
            throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                    StringUtils.toUpperEnglish(typeName) + "(" + precision
                            + ") precision must be between 0 and 6");
        }
    }

    private static int validateFloatTypmod(String modifier, boolean hasModifier,
            String typeName) {
        if (!hasModifier) {
            return -1;
        }
        int precision = parseSingleTypmod(modifier, typeName);
        if (precision < 1 || precision > 53) {
            throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                    "precision for type float must be between 1 and 53");
        }
        return precision;
    }

    private static boolean isValidInput(String value, String typeNameRaw) {
        String typeName = typeNameRaw.trim();
        if (typeName.length() == 0) {
            throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE, "type name must not be empty");
        }
        String base = typeName;
        String modifier = null;
        boolean hasModifier = false;
        int paren = typeName.indexOf('(');
        if (paren >= 0) {
            hasModifier = true;
            base = typeName.substring(0, paren).trim();
            if (base.isEmpty()) {
                throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                        "invalid type name: \"" + typeNameRaw + "\"");
            }
            int close = typeName.indexOf(')', paren + 1);
            if (close < 0) {
                throw invalidTypeModifier(base);
            }
            modifier = typeName.substring(paren + 1, close).trim();
            if (modifier.indexOf('(') >= 0 || modifier.indexOf(')') >= 0) {
                throw invalidTypeModifier(base);
            }
            String trailing = typeName.substring(close + 1).trim();
            if (!trailing.isEmpty()) {
                String combined = (base + " " + trailing).replaceAll("\\s+", " ").trim();
                String combinedUpper = StringUtils.toUpperEnglish(combined);
                if (combinedUpper.equals("TIMESTAMP WITH TIME ZONE")
                        || combinedUpper.equals("TIMESTAMP WITHOUT TIME ZONE")
                        || combinedUpper.equals("TIME WITH TIME ZONE")
                        || combinedUpper.equals("TIME WITHOUT TIME ZONE")) {
                    base = combined;
                } else {
                    throw invalidTypeModifier(base);
                }
            }
        } else if (typeName.indexOf(')') >= 0) {
            throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                    "invalid type name: \"" + typeNameRaw + "\"");
        }
        String upper = StringUtils.toUpperEnglish(base).replaceAll("\\s+", " ").trim();
        int dot = upper.lastIndexOf('.');
        if (dot >= 0) {
            upper = upper.substring(dot + 1).trim();
        }
        boolean nameType = false;
        if (upper.equals("TIMESTAMPTZ") || upper.equals("TIMESTAMP WITH TIME ZONE")
                || upper.equals("TIMESTAMP WITHOUT TIME ZONE")) {
            upper = "TIMESTAMP";
        } else if (upper.equals("TIMETZ") || upper.equals("TIME WITH TIME ZONE")
                || upper.equals("TIME WITHOUT TIME ZONE")) {
            upper = "TIME";
        } else if (upper.equals("BPCHAR")) {
            upper = "CHAR";
        } else if (upper.equals("NAME")) {
            upper = "VARCHAR";
            nameType = true;
        } else if (upper.equals("OID")) {
            upper = "BIGINT";
        } else if (upper.equals("UNKNOWN")) {
            if (hasModifier) {
                throw typeModifierNotAllowed(base);
            }
            return true;
        }
        if (upper.equals("BIT") || upper.equals("BIT VARYING") || upper.equals("VARBIT")) {
            return isValidBitString(value, modifier, hasModifier, upper.equals("BIT"), base);
        }
        DataType dt = DataType.getTypeByName(upper);
        if (dt == null) {
            throw DbException.get(ErrorCode.UNKNOWN_DATA_TYPE_1, typeNameRaw);
        }
        int type = dt.type;
        if (type == Value.CLOB) {
            if (hasModifier) {
                throw typeModifierNotAllowed(base);
            }
            return true;
        }
        if (DataType.isStringType(type)) {
            if (nameType) {
                if (hasModifier) {
                    throw typeModifierNotAllowed(base);
                }
                return true;
            }
            boolean allowTrailingSpaces = type == Value.STRING || type == Value.STRING_FIXED;
            return isValidStringLength(value, modifier, hasModifier, allowTrailingSpaces, base);
        }
        if (type == Value.BOOLEAN) {
            if (hasModifier) {
                throw typeModifierNotAllowed(base);
            }
            return isValidBooleanInput(value);
        }
        if (type == Value.BYTES) {
            if (hasModifier) {
                throw typeModifierNotAllowed(base);
            }
            return isValidByteaInput(value);
        }
        if (type == Value.DECIMAL) {
            int[] typmod = parseNumericTypmod(modifier, hasModifier, base);
            if (isValidNumericSpecial(value)) {
                // PostgreSQL allows NaN in constrained numeric columns, but Infinity
                // only when the numeric type has no precision/scale typmod.
                if (value.trim().equalsIgnoreCase("NaN")) {
                    return true;
                }
                return typmod == null;
            }
            try {
                Value decimal = ValueString.get(value).convertTo(Value.DECIMAL);
                return isValidNumericTypmod(decimal.getBigDecimal(), typmod);
            } catch (DbException e) {
                return false;
            } catch (RuntimeException e) {
                return false;
            }
        }
        if (type == Value.TIMESTAMP || type == Value.TIME) {
            validateTimeTypmod(modifier, hasModifier, base);
        } else if (upper.equals("FLOAT")) {
            int precision = validateFloatTypmod(modifier, hasModifier, base);
            return isValidFloatInput(value, hasModifier && precision <= 24);
        } else if (hasModifier) {
            throw typeModifierNotAllowed(base);
        }
        if (type == Value.FLOAT) {
            return isValidFloatInput(value, true);
        }
        if (type == Value.DOUBLE) {
            return isValidFloatInput(value, false);
        }
        try {
            ValueString.get(value).convertTo(type);
            return true;
        } catch (DbException e) {
            return false;
        } catch (RuntimeException e) {
            return false;
        }
    }

    @Override
    protected void checkParameterCount(int len) {
        int min = 0, max = Integer.MAX_VALUE;
        switch (info.type) {
        case COALESCE:
        case CSVREAD:
        case LEAST:
        case GREATEST:
            min = 1;
            break;
        case FILE_READ:
            min = 1;
            max = 2;
            break;
        case CASE:
        case CSVWRITE:
            min = 2;
            break;
        case CURRVAL:
        case NEXTVAL:
            min = 1;
            max = 2;
            break;
        case DECODE:
            min = 2;
            break;
        case ARRAY_SORT:
            min = 1;
            max = 3;
            break;
        default:
            DbException.throwInternalError("type=" + info.type);
        }
        checkParameterCount(len, min, max);
    }

    @Override
    public Expression optimize(ServerSession session) {
        boolean allConst = optimizeArgs(session);
        int t, s, d;
        long p;
        Expression p0 = args.length < 1 ? null : args[0];
        switch (info.type) {
        case IFNULL:
        case NULLIF:
        case COALESCE:
        case LEAST:
        case GREATEST:
        case DECODE: {
            if (info.type == DECODE && args.length == 2) {
                t = Value.BYTES;
                s = 0;
                p = PRECISION_UNKNOWN;
                d = 0;
                break;
            }
            t = Value.UNKNOWN;
            s = 0;
            p = 0;
            d = 0;
            int i = 0;
            for (Expression e : args) {
                if (info.type == DECODE) {
                    if (i < 2 || ((i % 2 == 1) && (i != args.length - 1))) {
                        // decode(a, b, whenB)
                        // decode(a, b, whenB, else)
                        // decode(a, b, whenB, c, whenC)
                        // decode(a, b, whenB, c, whenC, end)
                        i++;
                        continue;
                    }
                }
                if (e != ValueExpression.getNull()) {
                    int type = e.getType();
                    if (type != Value.UNKNOWN && type != Value.NULL) {
                        t = Value.getHigherOrder(t, type);
                        s = Math.max(s, e.getScale());
                        p = Math.max(p, e.getPrecision());
                        d = Math.max(d, e.getDisplaySize());
                    }
                }
                i++;
            }
            if (info.type == NULLIF) {
                // NULLIF(x, y)等价于CASE WHEN x=y THEN NULL ELSE x END，结果类型取第一个参数
                int type = args[0].getType();
                if (type != Value.UNKNOWN && type != Value.NULL) {
                    t = type;
                    s = args[0].getScale();
                    p = args[0].getPrecision();
                    d = args[0].getDisplaySize();
                }
            }
            if (t == Value.UNKNOWN) {
                t = Value.STRING;
                s = 0;
                p = Integer.MAX_VALUE;
                d = Integer.MAX_VALUE;
            }
            break;
        }
        case CASE: {
            t = args[2].getType();
            p = args[2].getPrecision();
            s = args[2].getScale();
            d = args[2].getDisplaySize();
            for (int i = 3, len = args.length - 1; i < len; i += 2) {
                int index = i + 1;
                t = Value.getHigherOrder(t, args[index].getType());
                p = Math.max(p, args[index].getPrecision());
                s = Math.max(s, args[index].getScale());
                d = Math.max(d, args[index].getDisplaySize());
            }
            if (args.length % 2 == 0) { // elsePart
                int index = args.length - 1;
                t = Value.getHigherOrder(t, args[index].getType());
                p = Math.max(p, args[index].getPrecision());
                s = Math.max(s, args[index].getScale());
                d = Math.max(d, args[index].getDisplaySize());
            }
            break;
        }
        case ERROR_ON_NULL: {
            t = p0.getType();
            s = p0.getScale();
            p = p0.getPrecision();
            d = p0.getDisplaySize();
            if (t == Value.UNKNOWN || t == Value.NULL) {
                t = Value.STRING;
                s = 0;
                p = Integer.MAX_VALUE;
                d = Integer.MAX_VALUE;
            }
            break;
        }
        case CASEWHEN:
            t = Value.getHigherOrder(args[1].getType(), args[2].getType());
            p = Math.max(args[1].getPrecision(), args[2].getPrecision());
            d = Math.max(args[1].getDisplaySize(), args[2].getDisplaySize());
            s = Math.max(args[1].getScale(), args[2].getScale());
            break;
        case NVL2:
            switch (args[1].getType()) {
            case Value.STRING:
            case Value.CLOB:
            case Value.STRING_FIXED:
            case Value.STRING_IGNORECASE:
                t = args[1].getType();
                break;
            default:
                t = Value.getHigherOrder(args[1].getType(), args[2].getType());
                break;
            }
            p = Math.max(args[1].getPrecision(), args[2].getPrecision());
            d = Math.max(args[1].getDisplaySize(), args[2].getDisplaySize());
            s = Math.max(args[1].getScale(), args[2].getScale());
            break;
        case CAST:
        case CONVERT:
        case TRUNCATE_VALUE:
            // data type, precision and scale is already set
            t = dataType;
            p = precision;
            s = scale;
            d = displaySize;
            break;
        case SET: {
            Expression p1 = args[1];
            t = p1.getType();
            p = p1.getPrecision();
            s = p1.getScale();
            d = p1.getDisplaySize();
            if (!(p0 instanceof Variable)) {
                throw DbException.get(ErrorCode.CAN_ONLY_ASSIGN_TO_VARIABLE_1, p0.getSQL());
            }
            break;
        }
        case FILE_READ: {
            if (args.length == 1) {
                t = Value.BLOB;
            } else {
                t = Value.CLOB;
            }
            p = Integer.MAX_VALUE;
            s = 0;
            d = Integer.MAX_VALUE;
            break;
        }
        case REVERSE: {
            int argType = args[0].getType();
            if (argType == Value.BYTES || argType == Value.BLOB
                    || argType == Value.JAVA_OBJECT) {
                t = Value.BYTES;
                s = 0;
                p = args[0].getPrecision();
                d = args[0].getDisplaySize();
            } else {
                t = Value.STRING;
                s = 0;
                p = PRECISION_UNKNOWN;
                d = 0;
            }
            break;
        }
        default:
            t = info.dataType;
            DataType type = DataType.getDataType(t);
            p = PRECISION_UNKNOWN;
            d = 0;
            s = type.defaultScale;
        }
        dataType = t;
        precision = p;
        scale = s;
        displaySize = d;
        if (allConst) {
            try {
                Value v = getValue(session);
                if (v == ValueNull.INSTANCE) {
                    if (info.type == CAST || info.type == CONVERT || info.type == ENCODE
                            || (info.type == DECODE && args.length == 2)) {
                        return this;
                    }
                }
                // DECIMAL的精度和标度由声明决定，折叠成常量后不能按值的位数缩水
                if (t == Value.DECIMAL) {
                    return ValueExpression.get(v, p, s, d);
                }
                return ValueExpression.get(v);
            } catch (DbException e) {
                // 常量折叠时数据类错误是正常的(CASE/COALESCE 里不会被求值的分支有除以0/转换失败)，
                // 这时保留原来的表达式，等真正执行到再报错。
                // 但内部错误这类必须抛出去: 静默吞掉会把真缺陷藏起来。
                if (!DbException.isDataException(e))
                    throw e;
            }
        }
        return this;
    }

    @Override
    public ValueResultSet getValueForColumnList(ServerSession session, Expression[] args) {
        if (info.type == CSVREAD) {
            String fileName = args[0].getValue(session).getString();
            if (fileName == null) {
                throw DbException.get(ErrorCode.PARAMETER_NOT_SET_1, "fileName");
            }
            String columnList = args.length < 2 ? null : args[1].getValue(session).getString();
            Csv csv = new Csv();
            String options = args.length < 3 ? null : args[2].getValue(session).getString();
            String charset = null;
            if (options != null && options.indexOf('=') >= 0) {
                charset = csv.setOptions(options);
            } else {
                charset = options;
                String fieldSeparatorRead = args.length < 4 ? null
                        : args[3].getValue(session).getString();
                String fieldDelimiter = args.length < 5 ? null : args[4].getValue(session).getString();
                String escapeCharacter = args.length < 6 ? null : args[5].getValue(session).getString();
                setCsvDelimiterEscape(csv, fieldSeparatorRead, fieldDelimiter, escapeCharacter);
            }
            char fieldSeparator = csv.getFieldSeparatorRead();
            String[] columns = StringUtils.arraySplit(columnList, fieldSeparator);
            ResultSet rs = null;
            ValueResultSet x;
            try {
                rs = csv.read(fileName, columns, charset);
                x = ValueResultSet.getCopy(rs, 0);
            } catch (SQLException e) {
                throw DbException.convert(e);
            } finally {
                JdbcUtils.closeSilently(rs);
            }
            return x;
        }
        return super.getValueForColumnList(session, args);
    }

    @Override
    public void getSQL(StatementBuilder sql) {
        sql.append(info.name);
        if (info.type == CASE) {
            if (args[0] != null) {
                sql.append(' ');
                args[0].getSQL(sql);
            }
            for (int i = 1, len = args.length - 1; i < len; i += 2) {
                sql.append(" WHEN ");
                args[i].getSQL(sql);
                sql.append(" THEN ");
                args[i + 1].getSQL(sql);
            }
            if (args.length % 2 == 0) {
                sql.append(" ELSE ");
                args[args.length - 1].getSQL(sql);
            }
            sql.append(" END");
            return;
        }
        sql.append('(');
        switch (info.type) {
        case CAST: {
            args[0].getSQL(sql);
            sql.append(" AS ");
            sql.append(new Column(null, dataType, precision, scale, displaySize).getCreateSQL());
            break;
        }
        case CONVERT: {
            args[0].getSQL(sql);
            sql.append(',');
            sql.append(new Column(null, dataType, precision, scale, displaySize).getCreateSQL());
            break;
        }
        default:
            appendArgs(sql);
        }
        sql.append(')');
    }

    @Override
    boolean isBufferResultSetToLocalTemp() {
        return info.type == CSVREAD;
    }
}
