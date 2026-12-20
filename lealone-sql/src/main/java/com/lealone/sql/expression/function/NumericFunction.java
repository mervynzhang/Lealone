/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.sql.expression.function;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;
import java.util.Random;
import java.util.zip.CRC32;

import com.lealone.common.compress.CompressTool;
import com.lealone.common.exceptions.DbException;
import com.lealone.common.security.BlockCipher;
import com.lealone.common.security.CipherFactory;
import com.lealone.common.security.SHA256;
import com.lealone.common.util.DataUtils;
import com.lealone.common.util.DateTimeUtils;
import com.lealone.common.util.MathUtils;
import com.lealone.db.Database;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.session.ServerSession;
import com.lealone.db.value.DataType;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueBytes;
import com.lealone.db.value.ValueDate;
import com.lealone.db.value.ValueDecimal;
import com.lealone.db.value.ValueDouble;
import com.lealone.db.value.ValueInt;
import com.lealone.db.value.ValueLong;
import com.lealone.db.value.ValueNull;
import com.lealone.db.value.ValueShort;
import com.lealone.db.value.ValueString;
import com.lealone.db.value.ValueTimestamp;
import com.lealone.db.value.ValueUuid;
import com.lealone.sql.expression.Expression;
import com.lealone.sql.expression.ValueExpression;

/**
 * Implementation of the numeric functions.
 * 
 * @author H2 Group
 * @author zhh
 */
public class NumericFunction extends BuiltInFunction {

    public static final int ABS = 0, ACOS = 1, ASIN = 2, ATAN = 3, ATAN2 = 4, BITAND = 5, BITOR = 6,
            BITXOR = 7, CEILING = 8, COS = 9, COT = 10, DEGREES = 11, EXP = 12, FLOOR = 13, LOG = 14,
            LOG10 = 15, MOD = 16, PI = 17, POWER = 18, RADIANS = 19, RAND = 20, ROUND = 21,
            ROUNDMAGIC = 22, SIGN = 23, SIN = 24, SQRT = 25, TAN = 26, TRUNCATE = 27, SECURE_RAND = 28,
            HASH = 29, ENCRYPT = 30, DECRYPT = 31, COMPRESS = 32, EXPAND = 33, ZERO = 34,
            RANDOM_UUID = 35, COSH = 36, SINH = 37, TANH = 38, LN = 39, TO_BIN = 40, TO_OCT = 41,
            CRC32 = 42, CRC32C = 43, UUIDV4 = 44, UUIDV7 = 45, UUID_EXTRACT_VERSION = 46,
            UUID_EXTRACT_TIMESTAMP = 47, RANDOM_NORMAL = 48;

    public static void init() {
        addFunction("ABS", ABS, 1, Value.NULL);
        addFunction("ACOS", ACOS, 1, Value.DOUBLE);
        addFunction("ASIN", ASIN, 1, Value.DOUBLE);
        addFunction("ATAN", ATAN, 1, Value.DOUBLE);
        addFunction("ATAN2", ATAN2, 2, Value.DOUBLE);
        addFunction("BITAND", BITAND, 2, Value.LONG);
        addFunction("BITOR", BITOR, 2, Value.LONG);
        addFunction("BITXOR", BITXOR, 2, Value.LONG);
        addFunction("CEILING", CEILING, 1, Value.DOUBLE);
        addFunction("CEIL", CEILING, 1, Value.DOUBLE);
        addFunction("COS", COS, 1, Value.DOUBLE);
        addFunction("COSH", COSH, 1, Value.DOUBLE);
        addFunction("COT", COT, 1, Value.DOUBLE);
        addFunction("DEGREES", DEGREES, 1, Value.DOUBLE);
        addFunction("EXP", EXP, 1, Value.DOUBLE);
        addFunction("FLOOR", FLOOR, 1, Value.DOUBLE);
        addFunction("LOG", LOG, 1, Value.DOUBLE);
        addFunction("LN", LN, 1, Value.DOUBLE);
        addFunction("LOG10", LOG10, 1, Value.DOUBLE);
        addFunction("MOD", MOD, 2, Value.LONG);
        addFunction("PI", PI, 0, Value.DOUBLE);
        addFunction("POWER", POWER, 2, Value.DOUBLE);
        addFunction("RADIANS", RADIANS, 1, Value.DOUBLE);
        // RAND without argument: get the next value
        // RAND with one argument: seed the random generator
        addFunctionNotDeterministic("RAND", RAND, VAR_ARGS, Value.DOUBLE);
        addFunctionNotDeterministic("RANDOM", RAND, VAR_ARGS, Value.DOUBLE);
        addFunction("ROUND", ROUND, VAR_ARGS, Value.DOUBLE);
        addFunction("ROUNDMAGIC", ROUNDMAGIC, 1, Value.DOUBLE);
        addFunction("SIGN", SIGN, 1, Value.INT);
        addFunction("SIN", SIN, 1, Value.DOUBLE);
        addFunction("SINH", SINH, 1, Value.DOUBLE);
        addFunction("SQRT", SQRT, 1, Value.DOUBLE);
        addFunction("TAN", TAN, 1, Value.DOUBLE);
        addFunction("TANH", TANH, 1, Value.DOUBLE);
        addFunction("TRUNCATE", TRUNCATE, VAR_ARGS, Value.NULL);
        // same as TRUNCATE
        addFunction("TRUNC", TRUNCATE, VAR_ARGS, Value.NULL);
        addFunction("HASH", HASH, 3, Value.BYTES);
        addFunction("ENCRYPT", ENCRYPT, 3, Value.BYTES);
        addFunction("DECRYPT", DECRYPT, 3, Value.BYTES);
        addFunctionNotDeterministic("SECURE_RAND", SECURE_RAND, 1, Value.BYTES);
        addFunction("COMPRESS", COMPRESS, VAR_ARGS, Value.BYTES);
        addFunction("EXPAND", EXPAND, 1, Value.BYTES);
        addFunction("ZERO", ZERO, 0, Value.INT);
        addFunctionNotDeterministic("RANDOM_UUID", RANDOM_UUID, 0, Value.UUID);
        addFunctionNotDeterministic("SYS_GUID", RANDOM_UUID, 0, Value.UUID);
        addFunctionNotDeterministic("UUIDV4", UUIDV4, 0, Value.UUID);
        addFunctionNotDeterministic("UUIDV7", UUIDV7, 0, Value.UUID);
        addFunction("UUID_EXTRACT_VERSION", UUID_EXTRACT_VERSION, 1, Value.SHORT);
        addFunction("UUID_EXTRACT_TIMESTAMP", UUID_EXTRACT_TIMESTAMP, 1, Value.TIMESTAMP);
        addFunctionNotDeterministic("RANDOM_NORMAL", RANDOM_NORMAL, VAR_ARGS, Value.DOUBLE);
        addFunction("TO_BIN", TO_BIN, 1, Value.STRING);
        addFunction("TO_OCT", TO_OCT, 1, Value.STRING);
        addFunction("CRC32", CRC32, 1, Value.LONG);
        addFunction("CRC32C", CRC32C, 1, Value.LONG);
    }

    protected NumericFunction(Database database, FunctionInfo info) {
        super(database, info);
    }

    @Override
    protected Value getValue0(ServerSession session) {
        Value result;
        switch (info.type) {
        case PI:
            result = ValueDouble.get(Math.PI);
            break;
        case ZERO:
            result = ValueInt.get(0);
            break;
        case RANDOM_UUID:
        case UUIDV4:
            result = ValueUuid.getNewRandom();
            break;
        case UUIDV7:
            result = ValueUuid.getNewV7();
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
        case ABS:
            result = v.getSignum() > 0 ? v : v.negate();
            break;
        case ACOS:
            result = ValueDouble.get(Math.acos(v.getDouble()));
            break;
        case ASIN:
            result = ValueDouble.get(Math.asin(v.getDouble()));
            break;
        case ATAN:
            result = ValueDouble.get(Math.atan(v.getDouble()));
            break;
        case CEILING:
            result = ValueDouble.get(Math.ceil(v.getDouble()));
            break;
        case COS:
            result = ValueDouble.get(Math.cos(v.getDouble()));
            break;
        case COSH:
            result = ValueDouble.get(Math.cosh(v.getDouble()));
            break;
        case COT: {
            double d = Math.tan(v.getDouble());
            if (d == 0.0) {
                throw DbException.get(ErrorCode.DIVISION_BY_ZERO_1, getSQL());
            }
            result = ValueDouble.get(1. / d);
            break;
        }
        case DEGREES:
            result = ValueDouble.get(Math.toDegrees(v.getDouble()));
            break;
        case EXP:
            result = ValueDouble.get(Math.exp(v.getDouble()));
            break;
        case FLOOR:
            result = ValueDouble.get(Math.floor(v.getDouble()));
            break;
        case LN: // 底数e的多少次幂是v0
            result = ValueDouble.get(Math.log(v.getDouble()));
            break;
        case LOG: // 底数10的多少次幂是v0
            if (database.getMode().logIsLogBase10) {
                result = ValueDouble.get(Math.log10(v.getDouble()));
            } else {
                result = ValueDouble.get(Math.log(v.getDouble()));
            }
            break;
        case LOG10:
            result = ValueDouble.get(log10(v.getDouble()));
            break;
        case RADIANS:
            result = ValueDouble.get(Math.toRadians(v.getDouble()));
            break;
        case ROUNDMAGIC:
            result = ValueDouble.get(roundmagic(v.getDouble()));
            break;
        case SIGN:
            result = ValueInt.get(v.getSignum());
            break;
        case SIN:
            result = ValueDouble.get(Math.sin(v.getDouble()));
            break;
        case SINH:
            result = ValueDouble.get(Math.sinh(v.getDouble()));
            break;
        case SQRT:
            result = ValueDouble.get(Math.sqrt(v.getDouble()));
            break;
        case TAN:
            result = ValueDouble.get(Math.tan(v.getDouble()));
            break;
        case TANH:
            result = ValueDouble.get(Math.tanh(v.getDouble()));
            break;
        case SECURE_RAND:
            result = ValueBytes.getNoCopy(MathUtils.secureRandomBytes(v.getInt()));
            break;
        case EXPAND: // 解压，对应COMPRESS函数
            result = ValueBytes.getNoCopy(CompressTool.getInstance().expand(v.getBytesNoCopy()));
            break;
        case TO_BIN:
        case TO_OCT: {
            int valueType = v.getType();
            if (valueType == Value.BYTE || valueType == Value.SHORT || valueType == Value.INT) {
                int x = v.getInt();
                result = ValueString.get(info.type == TO_BIN ? Integer.toBinaryString(x)
                        : Integer.toOctalString(x));
            } else {
                long x = v.getLong();
                result = ValueString.get(
                        info.type == TO_BIN ? Long.toBinaryString(x) : Long.toOctalString(x));
            }
            break;
        }
        case CRC32: {
            CRC32 crc = new CRC32();
            crc.update(getBinaryBytes(v));
            result = ValueLong.get(crc.getValue());
            break;
        }
        case CRC32C:
            result = ValueLong.get(crc32c(getBinaryBytes(v)));
            break;
        case UUID_EXTRACT_VERSION: {
            int version = ((ValueUuid) v.convertTo(Value.UUID)).extractVersion();
            result = version < 0 ? ValueNull.INSTANCE : ValueShort.get((short) version);
            break;
        }
        case UUID_EXTRACT_TIMESTAMP: {
            Long micros = ((ValueUuid) v.convertTo(Value.UUID)).extractTimestampMicros();
            if (micros == null) {
                result = ValueNull.INSTANCE;
            } else {
                long us = micros.longValue();
                long day = Math.floorDiv(us, 86400000000L);
                long nanos = Math.floorMod(us, 86400000000L) * 1000L;
                long dateValue = DateTimeUtils.dateValueFromAbsoluteDay(day);
                result = ValueTimestamp.fromDateValueAndNanos(dateValue, nanos);
            }
            break;
        }
        default:
            throw getUnsupportedException();
        }
        return result;
    }

    private static double log10(double value) {
        return roundmagic(StrictMath.log(value) / StrictMath.log(10));
    }

    private static double roundmagic(double d) {
        if ((d < 0.0000000000001) && (d > -0.0000000000001)) {
            return 0.0;
        }
        if ((d > 1000000000000.) || (d < -1000000000000.)) {
            return d;
        }
        StringBuilder s = new StringBuilder();
        s.append(d);
        if (s.toString().indexOf("E") >= 0) {
            return d;
        }
        int len = s.length();
        if (len < 16) {
            return d;
        }
        if (s.toString().indexOf(".") > len - 3) {
            return d;
        }
        s.delete(len - 2, len);
        len -= 2;
        char c1 = s.charAt(len - 2);
        char c2 = s.charAt(len - 3);
        char c3 = s.charAt(len - 4);
        if ((c1 == '0') && (c2 == '0') && (c3 == '0')) {
            s.setCharAt(len - 1, '0');
        } else if ((c1 == '9') && (c2 == '9') && (c3 == '9')) {
            s.setCharAt(len - 1, '9');
            s.append('9');
            s.append('9');
            s.append('9');
        }
        return Double.parseDouble(s.toString());
    }

    @Override
    protected Value getValueN(ServerSession session, Expression[] args, Value[] values) {
        Value v0 = getNullOrValue(session, args, values, 0);
        Value v1 = getNullOrValue(session, args, values, 1);
        Value v2 = getNullOrValue(session, args, values, 2);
        Value result;
        switch (info.type) {
        case RANDOM_NORMAL: {
            double mean = v0 == null ? 0.0 : v0.getDouble();
            double stddev = v1 == null ? 1.0 : v1.getDouble();
            // Reject NaN and infinities: a non-finite result would not be a usable
            // normal random variate (and +Infinity stddev can produce NaN for a zero sample).
            if (!Double.isFinite(mean) || !Double.isFinite(stddev)) {
                throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                        "RANDOM_NORMAL arguments must be finite");
            }
            if (stddev < 0.0) {
                throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                        "standard deviation must be non-negative");
            }
            result = ValueDouble.get(mean + stddev * session.getRandom().nextGaussian());
            break;
        }
        case ATAN2:
            result = ValueDouble.get(Math.atan2(v0.getDouble(), v1.getDouble()));
            break;
        case BITAND:
            result = ValueLong.get(v0.getLong() & v1.getLong());
            break;
        case BITOR:
            result = ValueLong.get(v0.getLong() | v1.getLong());
            break;
        case BITXOR:
            result = ValueLong.get(v0.getLong() ^ v1.getLong());
            break;
        case MOD: {
            long x = v1.getLong();
            if (x == 0) {
                throw DbException.get(ErrorCode.DIVISION_BY_ZERO_1, getSQL());
            }
            result = ValueLong.get(v0.getLong() % x);
            break;
        }
        case POWER:
            result = ValueDouble.get(Math.pow(v0.getDouble(), v1.getDouble()));
            break;
        case RAND: {
            if (args.length == 2) {
                int type = resolveRandomType(args[0].getType(), args[1].getType());
                result = randomRange(session, v0, v1, type);
            } else {
                if (v0 != null) {
                    session.getRandom().setSeed(v0.getInt());
                }
                result = ValueDouble.get(session.getRandom().nextDouble());
            }
            break;
        }
        case ROUND: {
            // sql = "SELECT ROUND(12.234, 2)"; //12.23, 4舍5入，小数保留两位
            // sql = "SELECT ROUND(12.235, 2)"; //12.24
            // sql = "SELECT ROUND(12.236, 2)"; //12.24
            if (v0.getType() == Value.DECIMAL) {
                // DECIMAL转成DOUBLE会丢掉标度，所以直接对BigDecimal四舍五入
                int n = v1 == null ? 0 : v1.getInt();
                BigDecimal bd = v0.getBigDecimal().setScale(n, RoundingMode.HALF_UP);
                // 负的精度(例如ROUND(123.456,-1))会让BigDecimal保留负标度，
                // 结果变成1.2E+2这种科学计数法，而且JDBC的ResultSetMetaData.getScale()不允许负数。
                // 按精度舍入之后一定是整数，把标度归到0。
                if (n < 0)
                    bd = bd.setScale(0);
                result = ValueDecimal.get(bd);
                break;
            }
            double f = v1 == null ? 1. : Math.pow(10., v1.getDouble()); // 小数位是2，相当于先求10的2次方
            double d = v0.getDouble() * f;
            // Math.round是朝+∞取整，平局时应该远离0，负数要单独处理
            result = ValueDouble.get((d < 0 ? -Math.round(-d) : Math.round(d)) / f);
            break;
        }
        case TRUNCATE: {
            if (v0.getType() == Value.TIMESTAMP) {
                java.sql.Timestamp d = v0.getTimestamp();
                Calendar c = Calendar.getInstance();
                c.setTime(d);
                c.set(Calendar.HOUR, 0);
                c.set(Calendar.MINUTE, 0);
                c.set(Calendar.SECOND, 0);
                c.set(Calendar.MILLISECOND, 0);
                result = ValueTimestamp.get(new java.sql.Timestamp(c.getTimeInMillis()));
            } else {
                double d = v0.getDouble();
                // 只有一个参数时等价于TRUNC(x, 0)
                int p = v1 == null ? 0 : v1.getInt();
                double f = Math.pow(10., p);
                double g = d * f;
                result = ValueDouble.get(((d < 0) ? Math.ceil(g) : Math.floor(g)) / f);
            }
            break;
        }
        case HASH:
            result = ValueBytes.getNoCopy(getHash(v0.getString(), v1.getBytesNoCopy(), v2.getInt()));
            break;
        case ENCRYPT:
            result = ValueBytes
                    .getNoCopy(encrypt(v0.getString(), v1.getBytesNoCopy(), v2.getBytesNoCopy()));
            break;
        case DECRYPT:
            result = ValueBytes
                    .getNoCopy(decrypt(v0.getString(), v1.getBytesNoCopy(), v2.getBytesNoCopy()));
            break;
        case COMPRESS: {
            String algorithm = null;
            if (v1 != null) {
                algorithm = v1.getString();
            }
            result = ValueBytes
                    .getNoCopy(CompressTool.getInstance().compress(v0.getBytesNoCopy(), algorithm));
            break;
        }
        default:
            throw getUnsupportedException();
        }
        return result;
    }

    private static final long NANOS_PER_DAY_LONG = 86400000000000L;
    private static final BigInteger NANOS_PER_DAY = BigInteger.valueOf(NANOS_PER_DAY_LONG);

    private static int resolveRandomType(int t0, int t1) {
        t0 = normalizeRandomType(t0);
        t1 = normalizeRandomType(t1);
        boolean unknown0 = t0 == Value.NULL || t0 == Value.UNKNOWN;
        boolean unknown1 = t1 == Value.NULL || t1 == Value.UNKNOWN;
        if (unknown0 && unknown1) {
            return Value.INT;
        } else if (unknown0) {
            return t1;
        } else if (unknown1) {
            return t0;
        }

        if (isRandomNumericType(t0) && isRandomNumericType(t1)) {
            if (t0 == Value.DECIMAL || t1 == Value.DECIMAL) {
                return Value.DECIMAL;
            } else if (t0 == Value.LONG || t1 == Value.LONG) {
                return Value.LONG;
            }
            return Value.INT;
        }
        if ((t0 == Value.DATE || t0 == Value.TIMESTAMP)
                && (t1 == Value.DATE || t1 == Value.TIMESTAMP)) {
            if (t0 == Value.TIMESTAMP || t1 == Value.TIMESTAMP) {
                return Value.TIMESTAMP;
            }
            return Value.DATE;
        }
        throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                "incompatible argument types for random");
    }

    private static int normalizeRandomType(int type) {
        switch (type) {
        case Value.BYTE:
        case Value.SHORT:
        case Value.INT:
            return Value.INT;
        case Value.LONG:
        case Value.DECIMAL:
        case Value.DATE:
        case Value.TIMESTAMP:
        case Value.NULL:
        case Value.UNKNOWN:
            return type;
        default:
            throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                    "unsupported argument type for random");
        }
    }

    private static boolean isRandomNumericType(int type) {
        return type == Value.INT || type == Value.LONG || type == Value.DECIMAL;
    }

    private static DbException invalidRandomBounds() {
        return DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                "lower bound must be less than or equal to upper bound");
    }

    private static Value randomRange(ServerSession session, Value v0, Value v1, int type) {
        Random random = session.getRandom();
        switch (type) {
        case Value.INT: {
            int min = v0.getInt();
            int max = v1.getInt();
            if (min > max) {
                throw invalidRandomBounds();
            }
            return ValueInt.get((int) nextLongInclusive(random, min, max));
        }
        case Value.LONG: {
            long min = v0.getLong();
            long max = v1.getLong();
            if (min > max) {
                throw invalidRandomBounds();
            }
            return ValueLong.get(nextLongInclusive(random, min, max));
        }
        case Value.DECIMAL: {
            BigDecimal min = v0.getBigDecimal();
            BigDecimal max = v1.getBigDecimal();
            if (min.compareTo(max) > 0) {
                throw invalidRandomBounds();
            }
            int scale = Math.max(min.scale(), max.scale());
            BigInteger lo = min.setScale(scale).unscaledValue();
            BigInteger hi = max.setScale(scale).unscaledValue();
            BigInteger value = lo.add(nextBigIntegerInclusive(random, hi.subtract(lo)));
            return ValueDecimal.get(new BigDecimal(value, scale));
        }
        case Value.DATE: {
            ValueDate d0 = (ValueDate) v0.convertTo(Value.DATE);
            ValueDate d1 = (ValueDate) v1.convertTo(Value.DATE);
            long min = DateTimeUtils.absoluteDayFromDateValue(d0.getDateValue());
            long max = DateTimeUtils.absoluteDayFromDateValue(d1.getDateValue());
            if (min > max) {
                throw invalidRandomBounds();
            }
            long day = nextLongInclusive(random, min, max);
            return ValueDate.fromDateValue(DateTimeUtils.dateValueFromAbsoluteDay(day));
        }
        case Value.TIMESTAMP: {
            ValueTimestamp t0 = (ValueTimestamp) v0.convertTo(Value.TIMESTAMP);
            ValueTimestamp t1 = (ValueTimestamp) v1.convertTo(Value.TIMESTAMP);
            long day0 = DateTimeUtils.absoluteDayFromDateValue(t0.getDateValue());
            long day1 = DateTimeUtils.absoluteDayFromDateValue(t1.getDateValue());
            long nanos0 = t0.getNanos();
            long nanos1 = t1.getNanos();
            if (day0 > day1 || (day0 == day1 && nanos0 > nanos1)) {
                throw invalidRandomBounds();
            }
            BigInteger total0 = BigInteger.valueOf(day0).multiply(NANOS_PER_DAY)
                    .add(BigInteger.valueOf(nanos0));
            BigInteger total1 = BigInteger.valueOf(day1).multiply(NANOS_PER_DAY)
                    .add(BigInteger.valueOf(nanos1));
            BigInteger total = total0.add(nextBigIntegerInclusive(random, total1.subtract(total0)));
            BigInteger day = total.divide(NANOS_PER_DAY);
            BigInteger nanos = total.subtract(day.multiply(NANOS_PER_DAY));
            if (nanos.signum() < 0) {
                nanos = nanos.add(NANOS_PER_DAY);
                day = day.subtract(BigInteger.ONE);
            }
            return ValueTimestamp.fromDateValueAndNanos(
                    DateTimeUtils.dateValueFromAbsoluteDay(day.longValueExact()),
                    nanos.longValueExact());
        }
        default:
            throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                    "unsupported result type for random");
        }
    }

    private static long nextLongInclusive(Random random, long min, long max) {
        if (min == max) {
            return min;
        }
        BigInteger range = BigInteger.valueOf(max).subtract(BigInteger.valueOf(min));
        BigInteger value = nextBigIntegerInclusive(random, range);
        return BigInteger.valueOf(min).add(value).longValueExact();
    }

    private static BigInteger nextBigIntegerInclusive(Random random, BigInteger max) {
        if (max.signum() == 0) {
            return BigInteger.ZERO;
        }
        int bitLength = max.bitLength();
        byte[] bytes = new byte[(bitLength + 7) / 8];
        int excess = bytes.length * 8 - bitLength;
        byte mask = (byte) (0xff >>> excess);
        while (true) {
            random.nextBytes(bytes);
            if (excess > 0) {
                bytes[0] &= mask;
            }
            BigInteger value = new BigInteger(1, bytes);
            if (value.compareTo(max) <= 0) {
                return value;
            }
        }
    }

    private static byte[] getHash(String algorithm, byte[] bytes, int iterations) {
        if (!"SHA256".equalsIgnoreCase(algorithm)) {
            throw DbException.getInvalidValueException("algorithm", algorithm);
        }
        for (int i = 0; i < iterations; i++) {
            bytes = SHA256.getHash(bytes, false);
        }
        return bytes;
    }

    private static byte[] encrypt(String algorithm, byte[] key, byte[] data) {
        BlockCipher cipher = CipherFactory.getBlockCipher(algorithm);
        byte[] newKey = getPaddedArrayCopy(key, cipher.getKeyLength());
        cipher.setKey(newKey);
        byte[] newData = getPaddedArrayCopy(data, BlockCipher.ALIGN);
        cipher.encrypt(newData, 0, newData.length);
        return newData;
    }

    private static byte[] decrypt(String algorithm, byte[] key, byte[] data) {
        BlockCipher cipher = CipherFactory.getBlockCipher(algorithm);
        byte[] newKey = getPaddedArrayCopy(key, cipher.getKeyLength());
        cipher.setKey(newKey);
        byte[] newData = getPaddedArrayCopy(data, BlockCipher.ALIGN);
        cipher.decrypt(newData, 0, newData.length);
        return newData;
    }

    private static byte[] getPaddedArrayCopy(byte[] data, int blockSize) {
        int size = MathUtils.roundUpInt(data.length, blockSize);
        byte[] newData = DataUtils.newBytes(size);
        System.arraycopy(data, 0, newData, 0, data.length);
        return newData;
    }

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

    private static final int[] CRC32C_TABLE = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            int c = i;
            for (int k = 0; k < 8; k++) {
                c = (c & 1) != 0 ? (c >>> 1) ^ 0x82F63B78 : c >>> 1;
            }
            CRC32C_TABLE[i] = c;
        }
    }

    private static long crc32c(byte[] data) {
        int crc = 0xFFFFFFFF;
        for (byte b : data) {
            crc = (crc >>> 8) ^ CRC32C_TABLE[(crc ^ b) & 0xFF];
        }
        return (crc ^ 0xFFFFFFFF) & 0xFFFFFFFFL;
    }

    @Override
    protected void checkParameterCount(int len) {
        int min = 0, max = Integer.MAX_VALUE;
        switch (info.type) {
        case RAND:
            max = 2;
            break;
        case COMPRESS:
        case ROUND:
        case TRUNCATE:
            min = 1;
            max = 2;
            break;
        case RANDOM_NORMAL:
            min = 0;
            max = 2;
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
        case TRUNCATE:
            t = p0.getType();
            s = p0.getScale();
            p = p0.getPrecision();
            d = p0.getDisplaySize();
            if (t == Value.NULL) {
                t = Value.INT;
                p = ValueInt.PRECISION;
                d = ValueInt.DISPLAY_SIZE;
                s = 0;
            } else if (t == Value.TIMESTAMP) {
                t = Value.DATE;
                p = ValueDate.PRECISION;
                s = 0;
                d = ValueDate.DISPLAY_SIZE;
            }
            break;
        case ABS:
        case FLOOR:
        case RADIANS:
        case ROUND:
        case POWER:
            t = p0.getType();
            s = p0.getScale();
            p = p0.getPrecision();
            d = p0.getDisplaySize();
            if (t == Value.NULL) {
                t = Value.INT;
                p = ValueInt.PRECISION;
                d = ValueInt.DISPLAY_SIZE;
                s = 0;
            }
            break;
        case RAND:
            if (args.length == 2) {
                t = resolveRandomType(args[0].getType(), args[1].getType());
                if (t == Value.DECIMAL) {
                    p = Math.max(args[0].getPrecision(), args[1].getPrecision());
                    s = Math.max(args[0].getScale(), args[1].getScale());
                    d = MathUtils.convertLongToInt(p + 2);
                } else {
                    DataType type = DataType.getDataType(t);
                    p = type.defaultPrecision;
                    s = type.defaultScale;
                    d = type.defaultDisplaySize;
                }
            } else {
                t = info.dataType;
                DataType type = DataType.getDataType(t);
                p = PRECISION_UNKNOWN;
                d = 0;
                s = type.defaultScale;
            }
            break;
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
            Value v = getValue(session);
            return ValueExpression.get(v);
        }
        return this;
    }

    @Override
    protected void calculatePrecisionAndDisplaySize() {
        switch (info.type) {
        case ENCRYPT:
        case DECRYPT:
            precision = args[2].getPrecision();
            displaySize = args[2].getDisplaySize();
            break;
        case COMPRESS:
            precision = args[0].getPrecision();
            displaySize = args[0].getDisplaySize();
            break;
        case TRUNCATE:
            precision = args[0].getPrecision();
            displaySize = args[0].getDisplaySize();
            break;
        default:
            super.calculatePrecisionAndDisplaySize();
        }
    }
}
