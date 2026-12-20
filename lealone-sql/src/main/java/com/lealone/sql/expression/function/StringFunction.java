/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.sql.expression.function;

import java.io.IOException;
import java.io.Reader;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import com.lealone.common.exceptions.DbException;
import com.lealone.common.util.MathUtils;
import com.lealone.common.util.StringUtils;
import com.lealone.db.Constants;
import com.lealone.db.Database;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.session.ServerSession;
import com.lealone.db.value.DataType;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueBoolean;
import com.lealone.db.value.ValueBytes;
import com.lealone.db.value.ValueInt;
import com.lealone.db.value.ValueLong;
import com.lealone.db.value.ValueNull;
import com.lealone.db.value.ValueString;
import com.lealone.sql.expression.Expression;
import com.lealone.sql.expression.ValueExpression;

/**
 * Implementation of the string functions.
 * 
 * @author H2 Group
 * @author zhh
 */
public class StringFunction extends BuiltInFunction {

    public static final int ASCII = 50, BIT_LENGTH = 51, CHAR = 52, CHAR_LENGTH = 53, CONCAT = 54,
            DIFFERENCE = 55, HEXTORAW = 56, INSERT = 57, INSTR = 58, LCASE = 59, LEFT = 60, LENGTH = 61,
            LOCATE = 62, LTRIM = 63, OCTET_LENGTH = 64, RAWTOHEX = 65, REPEAT = 66, REPLACE = 67,
            RIGHT = 68, RTRIM = 69, SOUNDEX = 70, SPACE = 71, SUBSTR = 72, SUBSTRING = 73, UCASE = 74,
            LOWER = 75, UPPER = 76, POSITION = 77, TRIM = 78, STRINGENCODE = 79, STRINGDECODE = 80,
            STRINGTOUTF8 = 81, UTF8TOSTRING = 82, XMLATTR = 83, XMLNODE = 84, XMLCOMMENT = 85,
            XMLCDATA = 86, XMLSTARTDOC = 87, XMLTEXT = 88, REGEXP_REPLACE = 89, RPAD = 90, LPAD = 91,
            CONCAT_WS = 92, QUOTE_IDENT = 93, REGEXP_COUNT = 94, REGEXP_INSTR = 95, REGEXP_LIKE = 96,
            REGEXP_SUBSTR = 97, UNICODE_ASSIGNED = 98, CASEFOLD = 99;

    private static final char[] SOUNDEX_INDEX = new char[128];

    public static void init() {
        // SOUNDEX_INDEX
        String index = "7AEIOUY8HW1BFPV2CGJKQSXZ3DT4L5MN6R";
        char number = 0;
        for (int i = 0, length = index.length(); i < length; i++) {
            char c = index.charAt(i);
            if (c < '9') {
                number = c;
            } else {
                SOUNDEX_INDEX[c] = number;
                SOUNDEX_INDEX[Character.toLowerCase(c)] = number;
            }
        }
        // string
        addFunction("ASCII", ASCII, 1, Value.INT);
        addFunction("BIT_LENGTH", BIT_LENGTH, 1, Value.LONG);
        addFunction("CHAR", CHAR, 1, Value.STRING);
        addFunction("CHR", CHAR, 1, Value.STRING);
        addFunction("CHAR_LENGTH", CHAR_LENGTH, 1, Value.INT);
        // same as CHAR_LENGTH
        addFunction("CHARACTER_LENGTH", CHAR_LENGTH, 1, Value.INT);
        addFunctionWithNull("CONCAT", CONCAT, VAR_ARGS, Value.STRING);
        addFunctionWithNull("CONCAT_WS", CONCAT_WS, VAR_ARGS, Value.STRING);
        addFunction("DIFFERENCE", DIFFERENCE, 2, Value.INT);
        addFunction("HEXTORAW", HEXTORAW, 1, Value.STRING);
        addFunctionWithNull("INSERT", INSERT, 4, Value.STRING);
        addFunction("LCASE", LCASE, 1, Value.STRING);
        addFunction("LEFT", LEFT, 2, Value.STRING);
        addFunction("LENGTH", LENGTH, 1, Value.LONG);
        // 2 or 3 arguments
        addFunction("LOCATE", LOCATE, VAR_ARGS, Value.INT);
        // alias for MSSQLServer
        addFunction("CHARINDEX", LOCATE, VAR_ARGS, Value.INT);
        // same as LOCATE with 2 arguments
        addFunction("POSITION", LOCATE, 2, Value.INT);
        addFunction("INSTR", INSTR, VAR_ARGS, Value.INT);
        addFunction("LTRIM", LTRIM, VAR_ARGS, Value.STRING);
        addFunction("OCTET_LENGTH", OCTET_LENGTH, 1, Value.LONG);
        addFunction("QUOTE_IDENT", QUOTE_IDENT, 1, Value.STRING);
        addFunction("RAWTOHEX", RAWTOHEX, 1, Value.STRING);
        addFunction("REPEAT", REPEAT, 2, Value.STRING);
        addFunction("REPLACE", REPLACE, VAR_ARGS, Value.STRING);
        addFunction("RIGHT", RIGHT, 2, Value.STRING);
        addFunction("RTRIM", RTRIM, VAR_ARGS, Value.STRING);
        addFunction("SOUNDEX", SOUNDEX, 1, Value.STRING);
        addFunction("SPACE", SPACE, 1, Value.STRING);
        addFunction("SUBSTR", SUBSTR, VAR_ARGS, Value.STRING);
        addFunction("SUBSTRING", SUBSTRING, VAR_ARGS, Value.STRING);
        addFunction("UCASE", UCASE, 1, Value.STRING);
        addFunction("LOWER", LOWER, 1, Value.STRING);
        addFunction("UPPER", UPPER, 1, Value.STRING);
        addFunction("POSITION", POSITION, 2, Value.INT);
        addFunction("TRIM", TRIM, VAR_ARGS, Value.STRING);
        addFunction("STRINGENCODE", STRINGENCODE, 1, Value.STRING);
        addFunction("STRINGDECODE", STRINGDECODE, 1, Value.STRING);
        addFunction("STRINGTOUTF8", STRINGTOUTF8, 1, Value.BYTES);
        addFunction("UTF8TOSTRING", UTF8TOSTRING, 1, Value.STRING);
        addFunction("XMLATTR", XMLATTR, 2, Value.STRING);
        addFunctionWithNull("XMLNODE", XMLNODE, VAR_ARGS, Value.STRING);
        addFunction("XMLCOMMENT", XMLCOMMENT, 1, Value.STRING);
        addFunction("XMLCDATA", XMLCDATA, 1, Value.STRING);
        addFunction("XMLSTARTDOC", XMLSTARTDOC, 0, Value.STRING);
        addFunction("XMLTEXT", XMLTEXT, VAR_ARGS, Value.STRING);
        addFunction("REGEXP_REPLACE", REGEXP_REPLACE, VAR_ARGS, Value.STRING);
        addFunction("REGEXP_COUNT", REGEXP_COUNT, VAR_ARGS, Value.INT);
        addFunction("REGEXP_INSTR", REGEXP_INSTR, VAR_ARGS, Value.INT);
        addFunction("REGEXP_LIKE", REGEXP_LIKE, VAR_ARGS, Value.BOOLEAN);
        addFunction("REGEXP_SUBSTR", REGEXP_SUBSTR, VAR_ARGS, Value.STRING);
        addFunction("UNICODE_ASSIGNED", UNICODE_ASSIGNED, 1, Value.BOOLEAN);
        addFunction("CASEFOLD", CASEFOLD, 1, Value.STRING);
        addFunction("RPAD", RPAD, VAR_ARGS, Value.STRING);
        addFunction("LPAD", LPAD, VAR_ARGS, Value.STRING);
    }

    protected StringFunction(Database database, FunctionInfo info) {
        super(database, info);
    }

    @Override
    protected Value getValue0(ServerSession session) {
        Value result;
        switch (info.type) {
        case XMLSTARTDOC:
            result = ValueString.get(StringUtils.xmlStartDoc());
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
        case ASCII: {
            String s = v.getString();
            if (s.length() == 0) {
                result = ValueNull.INSTANCE;
            } else {
                result = ValueInt.get(s.charAt(0));
            }
            break;
        }
        case BIT_LENGTH:
            result = ValueLong.get(8 * octetLength(v));
            break;
        case CHAR:
            result = ValueString.get(String.valueOf((char) v.getInt()));
            break;
        case CHAR_LENGTH:
        case LENGTH:
            result = ValueLong.get(length(v));
            break;
        case OCTET_LENGTH:
            result = ValueLong.get(octetLength(v));
            break;
        case QUOTE_IDENT:
            result = ValueString.get(StringUtils.quoteIdentifier(v.getString()));
            break;
        case HEXTORAW:
            result = ValueString.get(hexToRaw(v.getString()));
            break;
        case LOWER:
        case LCASE:
            // TODO this is locale specific, need to document or provide a way
            // to set the locale
            result = ValueString.get(v.getString().toLowerCase());
            break;
        case RAWTOHEX:
            result = ValueString.get(rawToHex(v.getString()));
            break;
        case SOUNDEX:
            result = ValueString.get(getSoundex(v.getString()));
            break;
        case SPACE: {
            int len = Math.max(0, v.getInt());
            char[] chars = new char[len];
            for (int i = len - 1; i >= 0; i--) {
                chars[i] = ' ';
            }
            result = ValueString.get(new String(chars));
            break;
        }
        case UPPER:
        case UCASE:
            // TODO this is locale specific, need to document or provide a way
            // to set the locale
            result = ValueString.get(v.getString().toUpperCase());
            break;
        case STRINGENCODE:
            result = ValueString.get(StringUtils.javaEncode(v.getString()));
            break;
        case STRINGDECODE:
            result = ValueString.get(StringUtils.javaDecode(v.getString()));
            break;
        case STRINGTOUTF8:
            result = ValueBytes.getNoCopy(v.getString().getBytes(Constants.UTF8));
            break;
        case UTF8TOSTRING:
            result = ValueString.get(new String(v.getBytesNoCopy(), Constants.UTF8));
            break;
        case XMLCOMMENT:
            result = ValueString.get(StringUtils.xmlComment(v.getString()));
            break;
        case XMLCDATA:
            result = ValueString.get(StringUtils.xmlCData(v.getString()));
            break;
        case UNICODE_ASSIGNED:
            result = ValueBoolean.get(isUnicodeAssigned(v.getString()));
            break;
        case CASEFOLD:
            result = ValueString.get(casefold(v.getString()));
            break;
        default:
            throw getUnsupportedException();
        }
        return result;
    }

    // 见http://www.archives.gov/publications/general-info-leaflets/55-census.html
    // 34个字符(26个大写字母加1到8这8个数字)
    // 7: AEIOUY 及它们的小写(下同)
    // 8: HW
    // 1: BFPV
    // 2: CGJKQSXZ
    // 3: DT
    // 4: L
    // 5: MN
    // 6: R
    //
    // 算法是: 忽略所有的非字符，然后保留第一个字符，忽略对应7和8的字符，其他的转成对应的数字，重复的不算，不够4位的补0
    // sql = "SELECT SOUNDEX('1aaa')"; //1被去掉，保留第一个a，第二和第三个a对应7被忽略，所以最后是a000
    //
    // B保留，H去掉，C转成2，W去掉，D转成3，H去掉，A去掉，最后是B23因为是3位，所以不够4位，最后是B230
    // sql = "SELECT SOUNDEX('BHCWDHA')";
    private static String getSoundex(String s) {
        int len = s.length();
        char[] chars = { '0', '0', '0', '0' };
        char lastDigit = '0';
        for (int i = 0, j = 0; i < len && j < 4; i++) {
            char c = s.charAt(i);
            char newDigit = c > SOUNDEX_INDEX.length ? 0 : SOUNDEX_INDEX[c];
            if (newDigit != 0) {
                if (j == 0) {
                    chars[j++] = c;
                    lastDigit = newDigit;
                } else if (newDigit <= '6') {
                    if (newDigit != lastDigit) {
                        chars[j++] = newDigit;
                        lastDigit = newDigit;
                    }
                } else if (newDigit == '7') {
                    lastDigit = newDigit;
                }
            }
        }
        return new String(chars);
    }

    // 按UTF-8编码计算字节数，不产生临时byte数组
    // OCTET_LENGTH/BIT_LENGTH 的字节数: 二进制类型就是字节数本身, 文本类型按 UTF-8 编码算。
    // 二进制类型不能转成字符串再数——ValueBytes/ValueBlob 的 getString() 返回十六进制字符,
    // 数出来是字节数的两倍(还会把整个 LOB 物化一次)。
    private static long octetLength(Value v) {
        switch (v.getType()) {
        case Value.BYTES:
        case Value.BLOB:
            return v.getPrecision();
        case Value.JAVA_OBJECT:
            return v.getBytesNoCopy().length;
        case Value.CLOB:
            return getUtf8Length(v);
        default:
            return getUtf8Length(v.getString());
        }
    }

    private static long getUtf8Length(Value v) {
        try (Reader reader = v.getReader()) {
            if (reader == null)
                return 0;
            char[] buff = new char[Constants.IO_BUFFER_SIZE];
            long len = 0;
            int read;
            char pendingHigh = 0;
            while ((read = reader.read(buff)) > 0) {
                int start = 0;
                if (pendingHigh != 0) {
                    if (Character.isLowSurrogate(buff[0])) {
                        len += 4;
                        start = 1;
                    } else {
                        len += 3;
                    }
                    pendingHigh = 0;
                }
                for (int i = start; i < read; i++) {
                    char c = buff[i];
                    if (c < 0x80) {
                        len += 1;
                    } else if (c < 0x800) {
                        len += 2;
                    } else if (Character.isHighSurrogate(c)) {
                        if (i + 1 < read) {
                            if (Character.isLowSurrogate(buff[i + 1])) {
                                len += 4;
                                i++;
                            } else {
                                len += 3;
                            }
                        } else {
                            pendingHigh = c;
                        }
                    } else {
                        len += 3;
                    }
                }
            }
            if (pendingHigh != 0)
                len += 3;
            return len;
        } catch (IOException e) {
            throw DbException.convertIOException(e, v.toString());
        }
    }

    private static long getUtf8Length(String s) {
        long len = 0;
        for (int i = 0, size = s.length(); i < size; i++) {
            char c = s.charAt(i);
            if (c < 0x80) {
                len += 1;
            } else if (c < 0x800) {
                len += 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < size
                    && Character.isLowSurrogate(s.charAt(i + 1))) {
                len += 4;
                i++;
            } else {
                len += 3;
            }
        }
        return len;
    }

    private static long length(Value v) {
        switch (v.getType()) {
        case Value.BLOB:
        case Value.CLOB:
        case Value.BYTES:
        case Value.JAVA_OBJECT:
            return v.getPrecision();
        default:
            return v.getString().length();
        }
    }

    private static String hexToRaw(String s) {
        // TODO function hextoraw compatibility with oracle
        int len = s.length();
        if (len % 4 != 0) {
            throw DbException.get(ErrorCode.DATA_CONVERSION_ERROR_1, s);
        }
        StringBuilder buff = new StringBuilder(len / 4);
        for (int i = 0; i < len; i += 4) {
            try {
                char raw = (char) Integer.parseInt(s.substring(i, i + 4), 16);
                buff.append(raw);
            } catch (NumberFormatException e) {
                throw DbException.get(ErrorCode.DATA_CONVERSION_ERROR_1, s);
            }
        }
        return buff.toString();
    }

    private static String rawToHex(String s) {
        int length = s.length();
        StringBuilder buff = new StringBuilder(4 * length);
        for (int i = 0; i < length; i++) {
            String hex = Integer.toHexString(s.charAt(i) & 0xffff);
            for (int j = hex.length(); j < 4; j++) {
                buff.append('0');
            }
            buff.append(hex);
        }
        return buff.toString();
    }

    @Override
    protected Value getValueN(ServerSession session, Expression[] args, Value[] values) {
        Value v0 = getNullOrValue(session, args, values, 0);
        Value v1 = getNullOrValue(session, args, values, 1);
        Value v2 = getNullOrValue(session, args, values, 2);
        Value v3 = getNullOrValue(session, args, values, 3);
        Value v4 = getNullOrValue(session, args, values, 4);
        Value v5 = getNullOrValue(session, args, values, 5);
        Value v6 = getNullOrValue(session, args, values, 6);
        Value result;
        switch (info.type) {
        case DIFFERENCE:
            result = ValueInt.get(getDifference(v0.getString(), v1.getString()));
            break;
        case INSERT: {
            if (v1 == ValueNull.INSTANCE || v2 == ValueNull.INSTANCE) {
                result = v1;
            } else {
                result = ValueString
                        .get(insert(v0.getString(), v1.getInt(), v2.getInt(), v3.getString()));
            }
            break;
        }
        case LEFT:
            result = ValueString.get(left(v0.getString(), v1.getInt()));
            break;
        case LOCATE: {
            int start = v2 == null ? 0 : v2.getInt();
            result = ValueInt.get(locate(v0.getString(), v1.getString(), start));
            break;
        }
        case INSTR: {
            int start = v2 == null ? 0 : v2.getInt();
            result = ValueInt.get(locate(v1.getString(), v0.getString(), start));
            break;
        }
        case REPEAT: {
            int count = Math.max(0, v1.getInt());
            result = ValueString.get(repeat(v0.getString(), count));
            break;
        }
        case REPLACE: {
            String s0 = v0.getString();
            String s1 = v1.getString();
            String s2 = (v2 == null) ? "" : v2.getString();
            result = ValueString.get(replace(s0, s1, s2));
            break;
        }
        case RIGHT:
            result = ValueString.get(right(v0.getString(), v1.getInt()));
            break;
        case LTRIM:
            result = ValueString.get(
                    StringUtils.trim(v0.getString(), true, false, v1 == null ? " " : v1.getString()));
            break;
        case TRIM:
            result = ValueString.get(
                    StringUtils.trim(v0.getString(), true, true, v1 == null ? " " : v1.getString()));
            break;
        case RTRIM:
            result = ValueString.get(
                    StringUtils.trim(v0.getString(), false, true, v1 == null ? " " : v1.getString()));
            break;
        case SUBSTR:
        case SUBSTRING: {
            String s = v0.getString();
            int offset = v1.getInt();
            if (offset < 0) {
                offset = s.length() + offset + 1;
            }
            int length = v2 == null ? s.length() : v2.getInt();
            result = ValueString.get(substring(s, offset, length));
            break;
        }
        case POSITION:
            result = ValueInt.get(locate(v0.getString(), v1.getString(), 0));
            break;
        case XMLATTR:
            result = ValueString.get(StringUtils.xmlAttr(v0.getString(), v1.getString()));
            break;
        case XMLNODE: {
            String attr = v1 == null ? null : v1 == ValueNull.INSTANCE ? null : v1.getString();
            String content = v2 == null ? null : v2 == ValueNull.INSTANCE ? null : v2.getString();
            boolean indent = v3 == null ? true : v3.getBoolean();
            result = ValueString.get(StringUtils.xmlNode(v0.getString(), attr, content, indent));
            break;
        }
        case REGEXP_REPLACE:
            result = ValueString.get(regexpReplace(v0, v1, v2, v3, v4, v5));
            break;
        case REGEXP_COUNT:
            result = ValueInt.get(regexpCount(v0, v1, v2, v3));
            break;
        case REGEXP_INSTR:
            result = ValueInt.get(regexpInstr(v0, v1, v2, v3, v4, v5, v6));
            break;
        case REGEXP_LIKE:
            result = ValueBoolean.get(regexpLike(v0, v1, v2));
            break;
        case REGEXP_SUBSTR: {
            String s = regexpSubstr(v0, v1, v2, v3, v4, v5);
            result = s == null ? ValueNull.INSTANCE : ValueString.get(s);
            break;
        }
        case RPAD:
            result = ValueString.get(StringUtils.pad(v0.getString(), v1.getInt(),
                    v2 == null ? null : v2.getString(), true));
            break;
        case LPAD:
            result = ValueString.get(StringUtils.pad(v0.getString(), v1.getInt(),
                    v2 == null ? null : v2.getString(), false));
            break;
        case XMLTEXT:
            if (v1 == null) {
                result = ValueString.get(StringUtils.xmlText(v0.getString()));
            } else {
                result = ValueString.get(StringUtils.xmlText(v0.getString(), v1.getBoolean()));
            }
            break;
        case CONCAT_WS: // 表示: concat with separator
        case CONCAT: {
            result = ValueNull.INSTANCE;
            int start = 0;
            String separator = "";
            if (info.type == CONCAT_WS) {
                start = 1;
                separator = getNullOrValue(session, args, values, 0).getString();
            }
            for (int i = start; i < args.length; i++) {
                Value v = getNullOrValue(session, args, values, i);
                if (v == ValueNull.INSTANCE) {
                    continue;
                }
                if (result == ValueNull.INSTANCE) {
                    result = v;
                } else {
                    String tmp = v.getString();
                    if (!StringUtils.isNullOrEmpty(separator) && !StringUtils.isNullOrEmpty(tmp)) {
                        tmp = separator.concat(tmp);
                    }
                    result = ValueString.get(result.getString().concat(tmp));
                }
            }
            if (info.type == CONCAT_WS) {
                if (separator != null && result == ValueNull.INSTANCE) {
                    result = ValueString.get("");
                }
            }
            break;
        }
        default:
            throw getUnsupportedException();
        }
        return result;
    }

    private static int getDifference(String s1, String s2) {
        // TODO function difference: compatibility with SQL Server and HSQLDB
        s1 = getSoundex(s1);
        s2 = getSoundex(s2);
        int e = 0;
        for (int i = 0; i < 4; i++) {
            if (s1.charAt(i) == s2.charAt(i)) {
                e++;
            }
        }
        return e;
    }

    private static String insert(String s1, int start, int length, String s2) {
        if (s1 == null) {
            return s2;
        }
        if (s2 == null) {
            return s1;
        }
        int len1 = s1.length();
        int len2 = s2.length();
        start--;
        if (start < 0 || length <= 0 || len2 == 0 || start > len1) {
            return s1;
        }
        if (start + length > len1) {
            length = len1 - start;
        }
        return s1.substring(0, start) + s2 + s1.substring(start + length);
    }

    private static String left(String s, int count) {
        if (count < 0) {
            count = 0;
        } else if (count > s.length()) {
            count = s.length();
        }
        return s.substring(0, count);
    }

    private static String right(String s, int count) {
        if (count < 0) {
            count = 0;
        } else if (count > s.length()) {
            count = s.length();
        }
        return s.substring(s.length() - count);
    }

    private static int locate(String search, String s, int start) {
        if (start < 0) {
            int i = s.length() + start;
            return s.lastIndexOf(search, i) + 1;
        }
        int i = (start == 0) ? 0 : start - 1;
        return s.indexOf(search, i) + 1;
    }

    private static String repeat(String s, int count) {
        StringBuilder buff = new StringBuilder(s.length() * count);
        while (count-- > 0) {
            buff.append(s);
        }
        return buff.toString();
    }

    private static String replace(String s, String replace, String with) {
        if (s == null || replace == null || with == null) {
            return null;
        }
        if (replace.length() == 0) {
            // avoid out of memory
            return s;
        }
        StringBuilder buff = new StringBuilder(s.length());
        int start = 0;
        int len = replace.length();
        while (true) {
            int i = s.indexOf(replace, start);
            if (i == -1) {
                break;
            }
            buff.append(s.substring(start, i)).append(with);
            start = i + len;
        }
        buff.append(s.substring(start));
        return buff.toString();
    }

    private static String substring(String s, int start, int length) {
        int len = s.length();
        start--;
        if (start < 0) {
            start = 0;
        }
        if (length < 0) {
            length = 0;
        }
        start = (start > len) ? len : start;
        if (start + length > len) {
            length = len - start;
        }
        return s.substring(start, start + length);
    }


    // ------------------------------------------------------------------
    // PostgreSQL 15 regular expression functions and PostgreSQL 17/18 helpers
    // ------------------------------------------------------------------

    private static final class RegexFlags {
        int flags = Pattern.DOTALL; // PostgreSQL default: newline is an ordinary character
        boolean glob;
        boolean literal;
        boolean expanded;
        boolean newlineAnchors;
        boolean newlineDot;
    }

    private static RegexFlags parseRegexFlags(String options) {
        RegexFlags rf = new RegexFlags();
        if (options != null) {
            for (int i = 0; i < options.length(); i++) {
                char c = options.charAt(i);
                switch (c) {
                case 'g':
                    rf.glob = true;
                    break;
                case 'b':
                    throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                            "regular expression option \"b\" (BRE) is not supported");
                case 'e': // plain EREs, Java regex is ERE-like by default
                    break;
                case 'c':
                    rf.flags &= ~(Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
                    break;
                case 'i':
                    rf.flags |= Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
                    break;
                case 'm':
                case 'n':
                    rf.newlineAnchors = true;
                    rf.newlineDot = true;
                    rf.flags &= ~Pattern.DOTALL;
                    break;
                case 'p':
                    rf.newlineAnchors = false;
                    rf.newlineDot = true;
                    rf.flags &= ~Pattern.DOTALL;
                    break;
                case 'q':
                    rf.literal = true;
                    rf.expanded = false;
                    rf.flags |= Pattern.LITERAL;
                    break;
                case 's':
                    rf.newlineAnchors = false;
                    rf.newlineDot = false;
                    rf.flags |= Pattern.DOTALL;
                    break;
                case 't':
                    rf.expanded = false;
                    break;
                case 'w':
                    rf.newlineAnchors = true;
                    rf.newlineDot = false;
                    rf.flags |= Pattern.DOTALL;
                    break;
                case 'x':
                    rf.expanded = true;
                    break;
                default:
                    throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                            "invalid regular expression option: \"" + c + "\"");
                }
            }
        }
        return rf;
    }

    private static Pattern compileRegex(String pattern, RegexFlags rf) {
        try {
            int compileFlags = rf.flags;
            String compiled = rf.literal ? pattern : translateRegex(pattern, rf);
            return Pattern.compile(compiled, compileFlags);
        } catch (PatternSyntaxException e) {
            throw DbException.get(ErrorCode.LIKE_ESCAPE_ERROR_1, e, pattern);
        } catch (StackOverflowError e) {
            throw DbException.get(ErrorCode.LIKE_ESCAPE_ERROR_1, e, pattern);
        }
    }

    private static final Map<String, Integer> REGEX_CNAMES = new HashMap<>();

    static {
        addRegexCnames(0x00, "NUL");
        addRegexCnames(0x01, "SOH");
        addRegexCnames(0x02, "STX");
        addRegexCnames(0x03, "ETX");
        addRegexCnames(0x04, "EOT");
        addRegexCnames(0x05, "ENQ");
        addRegexCnames(0x06, "ACK");
        addRegexCnames(0x07, "BEL", "alert");
        addRegexCnames(0x08, "BS", "backspace");
        addRegexCnames(0x09, "HT", "tab");
        addRegexCnames(0x0a, "LF", "newline");
        addRegexCnames(0x0b, "VT", "vertical-tab");
        addRegexCnames(0x0c, "FF", "form-feed");
        addRegexCnames(0x0d, "CR", "carriage-return");
        addRegexCnames(0x0e, "SO");
        addRegexCnames(0x0f, "SI");
        addRegexCnames(0x10, "DLE");
        addRegexCnames(0x11, "DC1");
        addRegexCnames(0x12, "DC2");
        addRegexCnames(0x13, "DC3");
        addRegexCnames(0x14, "DC4");
        addRegexCnames(0x15, "NAK");
        addRegexCnames(0x16, "SYN");
        addRegexCnames(0x17, "ETB");
        addRegexCnames(0x18, "CAN");
        addRegexCnames(0x19, "EM");
        addRegexCnames(0x1a, "SUB");
        addRegexCnames(0x1b, "ESC");
        addRegexCnames(0x1c, "IS4", "FS");
        addRegexCnames(0x1d, "IS3", "GS");
        addRegexCnames(0x1e, "IS2", "RS");
        addRegexCnames(0x1f, "IS1", "US");
        addRegexCnames(' ', "space");
        addRegexCnames('!', "exclamation-mark");
        addRegexCnames('"', "quotation-mark");
        addRegexCnames('#', "number-sign");
        addRegexCnames('$', "dollar-sign");
        addRegexCnames('%', "percent-sign");
        addRegexCnames('&', "ampersand");
        addRegexCnames('\'', "apostrophe");
        addRegexCnames('(', "left-parenthesis");
        addRegexCnames(')', "right-parenthesis");
        addRegexCnames('*', "asterisk");
        addRegexCnames('+', "plus-sign");
        addRegexCnames(',', "comma");
        addRegexCnames('-', "hyphen", "hyphen-minus");
        addRegexCnames('.', "period", "full-stop");
        addRegexCnames('/', "slash", "solidus");
        addRegexCnames('0', "zero");
        addRegexCnames('1', "one");
        addRegexCnames('2', "two");
        addRegexCnames('3', "three");
        addRegexCnames('4', "four");
        addRegexCnames('5', "five");
        addRegexCnames('6', "six");
        addRegexCnames('7', "seven");
        addRegexCnames('8', "eight");
        addRegexCnames('9', "nine");
        addRegexCnames(':', "colon");
        addRegexCnames(';', "semicolon");
        addRegexCnames('<', "less-than-sign");
        addRegexCnames('=', "equals-sign");
        addRegexCnames('>', "greater-than-sign");
        addRegexCnames('?', "question-mark");
        addRegexCnames('@', "commercial-at");
        addRegexCnames('[', "left-square-bracket");
        addRegexCnames('\\', "backslash", "reverse-solidus");
        addRegexCnames(']', "right-square-bracket");
        addRegexCnames('^', "circumflex", "circumflex-accent");
        addRegexCnames('_', "underscore", "low-line");
        addRegexCnames('`', "grave-accent");
        addRegexCnames('{', "left-brace", "left-curly-bracket");
        addRegexCnames('|', "vertical-line");
        addRegexCnames('}', "right-brace", "right-curly-bracket");
        addRegexCnames('~', "tilde");
        addRegexCnames(0x7f, "DEL");
    }

    private static void addRegexCnames(int cp, String... names) {
        for (String name : names) {
            REGEX_CNAMES.put(name, cp);
        }
    }

    private static final String REGEX_WORD_START = "(?:(?<!\\w)(?=\\w))";
    private static final String REGEX_WORD_END = "(?:(?<=\\w)(?!\\w))";

    private static final class EscapeToken {
        final int end;
        final int cp;
        final String token;
        final boolean negatedClass;
        final boolean constraint;

        EscapeToken(int end, int cp, String token, boolean negatedClass, boolean constraint) {
            this.end = end;
            this.cp = cp;
            this.token = token;
            this.negatedClass = negatedClass;
            this.constraint = constraint;
        }

        static EscapeToken literal(int cp, int end) {
            return new EscapeToken(end, cp, null, false, false);
        }

        static EscapeToken token(String token, int end, boolean negatedClass) {
            return new EscapeToken(end, -1, token, negatedClass, false);
        }

        static EscapeToken constraint(String token, int end) {
            return new EscapeToken(end, -1, token, false, true);
        }
    }

    private static final class BracketItem {
        static final int LITERAL = 0, CLASS = 1, EQUIV = 2;
        final int kind;
        final int cp;
        final int end;
        final String token;
        final boolean negatedClass;
        final boolean posixClass;

        BracketItem(int kind, int cp, int end, String token, boolean negatedClass,
                boolean posixClass) {
            this.kind = kind;
            this.cp = cp;
            this.end = end;
            this.token = token;
            this.negatedClass = negatedClass;
            this.posixClass = posixClass;
        }

        static BracketItem literal(int cp, int end) {
            return new BracketItem(LITERAL, cp, end, null, false, false);
        }

        static BracketItem clazz(String token, int end, boolean negatedClass) {
            return new BracketItem(CLASS, -1, end, token, negatedClass, false);
        }

        static BracketItem posixClass(String token, int end, boolean negatedClass) {
            return new BracketItem(CLASS, -1, end, token, negatedClass, true);
        }

        static BracketItem equiv(int cp, int end) {
            return new BracketItem(EQUIV, cp, end, null, false, false);
        }
    }

    private static void appendEscapedLiteral(StringBuilder out, int cp) {
        out.append("\\x{").append(Integer.toHexString(cp)).append('}');
    }

    private static void appendClassLiteral(StringBuilder content, int cp) {
        content.append("\\x{").append(Integer.toHexString(cp)).append('}');
    }

    private static boolean isAsciiLetterOrDigit(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
    }

    private static PatternSyntaxException invalidEscape(String pattern, int index) {
        return new PatternSyntaxException("invalid escape sequence", pattern, index);
    }

    private static int hexValue(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        return -1;
    }

    private static int parseHexDigits(String pattern, int start, int count, int slash) {
        int len = pattern.length();
        if (start < 0 || start + count > len) {
            throw invalidEscape(pattern, slash);
        }
        long value = 0;
        for (int i = 0; i < count; i++) {
            int d = hexValue(pattern.charAt(start + i));
            if (d < 0) {
                throw invalidEscape(pattern, slash);
            }
            value = (value << 4) | d;
        }
        if (value > Character.MAX_CODE_POINT) {
            throw invalidEscape(pattern, slash);
        }
        return (int) value;
    }

    private static EscapeToken parseOctalEscape(String pattern, int start, int slash) {
        int len = pattern.length();
        int j = start;
        int value = 0;
        int count = 0;
        while (j < len && count < 3) {
            char d = pattern.charAt(j);
            if (d < '0' || d > '7') {
                break;
            }
            value = (value << 3) | (d - '0');
            j++;
            count++;
        }
        if (count == 0) {
            throw invalidEscape(pattern, slash);
        }
        if (value > 0xff) {
            // PostgreSQL handles one octal digit too many in this case.
            j--;
            value >>= 3;
        }
        return EscapeToken.literal(value, j);
    }

    private static EscapeToken parseRegexEscape(String pattern, int slash, boolean inClass,
            RegexFlags rf, int openedGroups, BitSet closedGroups, boolean inConstraint) {
        int len = pattern.length();
        int p = slash + 1;
        if (p >= len) {
            throw invalidEscape(pattern, slash);
        }
        char c = pattern.charAt(p);
        if (!isAsciiLetterOrDigit(c)) {
            return EscapeToken.literal(c, p + 1);
        }
        switch (c) {
        case 'a':
            return EscapeToken.literal(0x07, p + 1);
        case 'A':
            if (inClass) {
                throw invalidEscape(pattern, slash);
            }
            return EscapeToken.constraint("\\A", p + 1);
        case 'b':
            return EscapeToken.literal('\b', p + 1);
        case 'B':
            return EscapeToken.literal('\\', p + 1);
        case 'c': {
            if (p + 1 >= len) {
                throw invalidEscape(pattern, slash);
            }
            return EscapeToken.literal(pattern.charAt(p + 1) & 0x1f, p + 2);
        }
        case 'd':
            return EscapeToken.token("\\p{Digit}", p + 1, false);
        case 'D':
            return EscapeToken.token("\\P{Digit}", p + 1, true);
        case 'e':
            return EscapeToken.literal(0x1b, p + 1);
        case 'f':
            return EscapeToken.literal('\f', p + 1);
        case 'm':
            if (inClass) {
                throw invalidEscape(pattern, slash);
            }
            return EscapeToken.constraint(REGEX_WORD_START, p + 1);
        case 'M':
            if (inClass) {
                throw invalidEscape(pattern, slash);
            }
            return EscapeToken.constraint(REGEX_WORD_END, p + 1);
        case 'n':
            return EscapeToken.literal('\n', p + 1);
        case 'r':
            return EscapeToken.literal('\r', p + 1);
        case 's':
            return EscapeToken.token("\\p{Space}", p + 1, false);
        case 'S':
            return EscapeToken.token("\\P{Space}", p + 1, true);
        case 't':
            return EscapeToken.literal('\t', p + 1);
        case 'u': {
            int cp = parseHexDigits(pattern, p + 1, 4, slash);
            return EscapeToken.literal(cp, p + 5);
        }
        case 'U': {
            int cp = parseHexDigits(pattern, p + 1, 8, slash);
            return EscapeToken.literal(cp, p + 9);
        }
        case 'v':
            return EscapeToken.literal(0x0b, p + 1);
        case 'w':
            return EscapeToken.token("\\w", p + 1, false);
        case 'W':
            return EscapeToken.token("\\W", p + 1, true);
        case 'x': {
            // PostgreSQL only accepts consecutive hexadecimal digits (\x{...} is invalid).
            int j = p + 1;
            long value = 0;
            int count = 0;
            while (j < len && count < 255) {
                int d = hexValue(pattern.charAt(j));
                if (d < 0) {
                    break;
                }
                value = (value << 4) | d;
                if (value > Character.MAX_CODE_POINT) {
                    throw invalidEscape(pattern, slash);
                }
                j++;
                count++;
            }
            if (count == 0) {
                throw invalidEscape(pattern, slash);
            }
            return EscapeToken.literal((int) value, j);
        }
        case 'y':
            if (inClass) {
                throw invalidEscape(pattern, slash);
            }
            return EscapeToken.constraint("\\b", p + 1);
        case 'Y':
            if (inClass) {
                throw invalidEscape(pattern, slash);
            }
            return EscapeToken.constraint("\\B", p + 1);
        case 'Z':
            if (inClass) {
                throw invalidEscape(pattern, slash);
            }
            return EscapeToken.constraint("\\z", p + 1);
        case '0':
            return parseOctalEscape(pattern, p, slash);
        case '1':
        case '2':
        case '3':
        case '4':
        case '5':
        case '6':
        case '7':
        case '8':
        case '9': {
            int j = p;
            long decimal = 0;
            int digits = 0;
            while (j < len && digits < 255) {
                char d = pattern.charAt(j);
                if (d < '0' || d > '9') {
                    break;
                }
                if (decimal <= Integer.MAX_VALUE) {
                    decimal = decimal * 10 + (d - '0');
                } else {
                    decimal = (long) Integer.MAX_VALUE + 1;
                }
                j++;
                digits++;
            }
            boolean backref = digits == 1
                    || (decimal > 0 && decimal <= openedGroups);
            if (backref) {
                int groupNo = digits == 1 ? c - '0' : (int) decimal;
                if (inClass) {
                    throw invalidEscape(pattern, slash);
                }
                // Lookahead/lookbehind constraints cannot contain back references.
                if (inConstraint) {
                    throw new PatternSyntaxException("invalid back reference", pattern, slash);
                }
                // PostgreSQL only accepts back references to groups that already exist.
                if (closedGroups == null || !closedGroups.get(groupNo)) {
                    throw new PatternSyntaxException("invalid back reference", pattern, slash);
                }
                return EscapeToken.token("\\" + groupNo, j, false);
            }
            return parseOctalEscape(pattern, p, slash);
        }
        default:
            throw invalidEscape(pattern, slash);
        }
    }

    private static int parseBracketConstructEnd(String pattern, int start, char delimiter) {
        int len = pattern.length();
        for (int i = start; i + 1 < len; i++) {
            if (pattern.charAt(i) == delimiter && pattern.charAt(i + 1) == ']') {
                return i;
            }
        }
        return -1;
    }

    private static int lookupCollatingElement(String content, String pattern, int index) {
        if (content.codePointCount(0, content.length()) == 1) {
            return content.codePointAt(0);
        }
        Integer cp = REGEX_CNAMES.get(content);
        if (cp == null) {
            throw new PatternSyntaxException("invalid collating element", pattern, index);
        }
        return cp;
    }

    private static BracketItem parseBracketItem(String pattern, int i, boolean firstToken,
            RegexFlags rf, int openedGroups, BitSet closedGroups, boolean inConstraint) {
        int len = pattern.length();
        if (i >= len) {
            throw new PatternSyntaxException("unclosed character class", pattern, i);
        }
        char c = pattern.charAt(i);
        if (c == '\\') {
            EscapeToken esc = parseRegexEscape(pattern, i, true, rf, openedGroups, closedGroups,
                    inConstraint);
            if (esc.cp >= 0) {
                return BracketItem.literal(esc.cp, esc.end);
            }
            return BracketItem.clazz(esc.token, esc.end, esc.negatedClass);
        }
        if (c == '[') {
            if (i + 1 >= len) {
                throw new PatternSyntaxException("unclosed character class", pattern, i);
            }
            char d = pattern.charAt(i + 1);
            if (d == ':' || d == '.' || d == '=') {
                int end = parseBracketConstructEnd(pattern, i + 2, d);
                if (end < 0) {
                    throw new PatternSyntaxException("unclosed character class", pattern, i);
                }
                String content = pattern.substring(i + 2, end);
                if (content.isEmpty()) {
                    throw new PatternSyntaxException(
                            d == ':' ? "invalid POSIX character class"
                                    : "invalid collating element",
                            pattern, i);
                }
                int next = end + 2;
                if (d == ':') {
                    boolean negated = false;
                    String name = content;
                    if (name.charAt(0) == '^') {
                        negated = true;
                        name = name.substring(1);
                    }
                    if (name.isEmpty()) {
                        throw new PatternSyntaxException(
                                "invalid POSIX character class", pattern, i);
                    }
                    boolean caseInsensitive = (rf.flags & Pattern.CASE_INSENSITIVE) != 0;
                    String token = translatePosixClass(name, negated, pattern, i,
                            caseInsensitive);
                    return BracketItem.posixClass(token, next, negated);
                }
                int cp = lookupCollatingElement(content, pattern, i);
                return d == '.' ? BracketItem.literal(cp, next) : BracketItem.equiv(cp, next);
            }
            return BracketItem.literal('[', i + 1);
        }
        if (c == '-') {
            if (firstToken || (i + 1 < len && pattern.charAt(i + 1) == ']')) {
                return BracketItem.literal('-', i + 1);
            }
            throw new PatternSyntaxException("invalid character range", pattern, i);
        }
        if (c == ']' && firstToken) {
            return BracketItem.literal(']', i + 1);
        }
        int cp = pattern.codePointAt(i);
        return BracketItem.literal(cp, i + Character.charCount(cp));
    }

    private static boolean isRangeDelimiter(String pattern, int pos) {
        return pos < pattern.length() && pattern.charAt(pos) == '-'
                && !(pos + 1 < pattern.length() && pattern.charAt(pos + 1) == ']');
    }

    private static int translateBracketExpression(String pattern, int open, RegexFlags rf,
            int openedGroups, BitSet closedGroups, boolean inConstraint, StringBuilder out) {
        int len = pattern.length();
        int i = open + 1;
        boolean negated = false;
        if (i < len && pattern.charAt(i) == '^') {
            negated = true;
            i++;
        }
        boolean firstToken = true;
        boolean containsPosixNegation = false;
        boolean quoted = false;
        boolean closed = false;
        StringBuilder content = new StringBuilder();
        while (i < len) {
            char c = pattern.charAt(i);
            if (quoted) {
                if (c == '\\' && i + 1 < len && pattern.charAt(i + 1) == 'E') {
                    quoted = false;
                    i += 2;
                    continue;
                }
                int cp = pattern.codePointAt(i);
                appendClassLiteral(content, cp);
                firstToken = false;
                i += Character.charCount(cp);
                continue;
            }
            if (c == '\\' && i + 1 < len && pattern.charAt(i + 1) == 'Q') {
                quoted = true;
                i += 2;
                continue;
            }
            if (c == ']' && !firstToken) {
                closed = true;
                i++;
                break;
            }
            BracketItem item = parseBracketItem(pattern, i, firstToken, rf, openedGroups,
                    closedGroups, inConstraint);
            firstToken = false;
            i = item.end;
            if (item.kind == BracketItem.LITERAL) {
                if (isRangeDelimiter(pattern, i)) {
                    int dash = i;
                    i++;
                    if (i >= len) {
                        throw new PatternSyntaxException("invalid character range", pattern, dash);
                    }
                    BracketItem endpoint = parseBracketItem(pattern, i, false, rf, openedGroups,
                            closedGroups, inConstraint);
                    if (endpoint.kind != BracketItem.LITERAL) {
                        throw new PatternSyntaxException("invalid character range", pattern, dash);
                    }
                    if (item.cp > endpoint.cp) {
                        throw new PatternSyntaxException("invalid character range", pattern, dash);
                    }
                    i = endpoint.end;
                    appendClassLiteral(content, item.cp);
                    content.append('-');
                    appendClassLiteral(content, endpoint.cp);
                } else {
                    appendClassLiteral(content, item.cp);
                }
            } else {
                if (isRangeDelimiter(pattern, i)) {
                    throw new PatternSyntaxException("invalid character range", pattern, i);
                }
                if (item.kind == BracketItem.CLASS) {
                    content.append(item.token);
                    if (item.posixClass && item.negatedClass) {
                        containsPosixNegation = true;
                    }
                } else {
                    appendClassLiteral(content, item.cp);
                }
            }
        }
        if (!closed) {
            throw new PatternSyntaxException("unclosed character class", pattern, open);
        }
        String cls = "[" + (negated ? "^" : "") + content + "]";
        // PostgreSQL's newline-sensitive mode excludes LF for an outer negated bracket;
        // complemented shorthand classes such as \D or \W keep their normal meaning.
        if (rf.newlineDot && (negated || containsPosixNegation)) {
            cls = "(?:(?!\\n)" + cls + ")";
        }
        out.append(cls);
        return i;
    }

    private static boolean isPgRegexSpace(char c) {
        return c == ' ' || (c >= '\t' && c <= '\r');
    }

    private static int skipExpanded(String pattern, int pos) {
        int len = pattern.length();
        while (pos < len) {
            char c = pattern.charAt(pos);
            if (isPgRegexSpace(c)) {
                pos++;
                continue;
            }
            if (c == '#') {
                // PostgreSQL comments in expanded mode are terminated only by LF.
                pos++;
                while (pos < len && pattern.charAt(pos) != '\n') {
                    pos++;
                }
                continue;
            }
            break;
        }
        return pos;
    }

    private static boolean isAsciiDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static RegexFlags copyRegexFlags(RegexFlags src) {
        RegexFlags copy = new RegexFlags();
        copy.flags = src.flags;
        copy.glob = src.glob;
        copy.literal = src.literal;
        copy.expanded = src.expanded;
        copy.newlineAnchors = src.newlineAnchors;
        copy.newlineDot = src.newlineDot;
        return copy;
    }

    private static void restoreRegexFlags(RegexFlags dst, RegexFlags src) {
        dst.flags = src.flags;
        dst.glob = src.glob;
        dst.literal = src.literal;
        dst.expanded = src.expanded;
        dst.newlineAnchors = src.newlineAnchors;
        dst.newlineDot = src.newlineDot;
    }

    private static boolean caseFlagsDiffer(RegexFlags a, RegexFlags b) {
        int mask = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
        return (a.flags & mask) != (b.flags & mask);
    }

    private static boolean isCaseInsensitive(RegexFlags rf) {
        return (rf.flags & Pattern.CASE_INSENSITIVE) != 0;
    }

    private static void applyRegexOption(RegexFlags rf, char c, boolean enabled,
            String pattern, int index) {
        switch (c) {
        case 'c':
            if (enabled) {
                rf.flags &= ~(Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
            } else {
                rf.flags |= Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
            }
            break;
        case 'i':
            if (enabled) {
                rf.flags |= Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
            } else {
                rf.flags &= ~(Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
            }
            break;
        case 'm':
        case 'n':
            if (enabled) {
                rf.newlineAnchors = true;
                rf.newlineDot = true;
                rf.flags &= ~Pattern.DOTALL;
            } else {
                rf.newlineAnchors = false;
                rf.newlineDot = false;
                rf.flags |= Pattern.DOTALL;
            }
            break;
        case 'p':
            if (enabled) {
                rf.newlineAnchors = false;
                rf.newlineDot = true;
                rf.flags &= ~Pattern.DOTALL;
            } else {
                // Negating p inverts both newline flags, which is the same
                // state as option w (newline-sensitive anchors only).
                rf.newlineAnchors = true;
                rf.newlineDot = false;
                rf.flags |= Pattern.DOTALL;
            }
            break;
        case 's':
            if (enabled) {
                rf.newlineAnchors = false;
                rf.newlineDot = false;
                rf.flags |= Pattern.DOTALL;
            } else {
                rf.newlineAnchors = true;
                rf.newlineDot = true;
                rf.flags &= ~Pattern.DOTALL;
            }
            break;
        case 't':
            rf.expanded = !enabled;
            break;
        case 'w':
            if (enabled) {
                rf.newlineAnchors = true;
                rf.newlineDot = false;
                rf.flags |= Pattern.DOTALL;
            } else {
                rf.newlineAnchors = false;
                rf.newlineDot = true;
                rf.flags &= ~Pattern.DOTALL;
            }
            break;
        case 'x':
            rf.expanded = enabled;
            break;
        case 'e':
            break;
        default:
            throw new PatternSyntaxException("invalid embedded option", pattern, index);
        }
    }

    private static int parseInlineRegexOptions(String pattern, int start, RegexFlags rf,
            int open) {
        int len = pattern.length();
        int pos = start;
        boolean negating = false;
        boolean sawFlag = false;
        boolean sawFlagAfterDash = false;
        while (pos < len) {
            char c = pattern.charAt(pos);
            if (c == ')' || c == ':') {
                if (!sawFlag || (negating && !sawFlagAfterDash)) {
                    throw new PatternSyntaxException("invalid embedded option", pattern, open);
                }
                return pos;
            }
            if (c == '-') {
                if (negating) {
                    throw new PatternSyntaxException("invalid embedded option", pattern, pos);
                }
                negating = true;
                pos++;
                continue;
            }
            if (!isAsciiLetter(c)) {
                throw new PatternSyntaxException("invalid embedded option", pattern, pos);
            }
            applyRegexOption(rf, c, !negating, pattern, pos);
            sawFlag = true;
            if (negating) {
                sawFlagAfterDash = true;
            }
            pos++;
        }
        throw new PatternSyntaxException("invalid embedded option", pattern, open);
    }

    private static int translateRegexBounds(String pattern, int open, StringBuilder out,
            boolean expanded) {
        int len = pattern.length();
        int pos = open + 1;
        if (expanded) {
            pos = skipExpanded(pattern, pos);
        }
        if (pos >= len || !isAsciiDigit(pattern.charAt(pos))) {
            appendEscapedLiteral(out, '{');
            return open + 1;
        }
        StringBuilder bound = new StringBuilder();
        bound.append('{');
        int min = 0;
        while (true) {
            if (expanded) {
                pos = skipExpanded(pattern, pos);
            }
            if (pos >= len) {
                throw new PatternSyntaxException("invalid repetition count", pattern, open);
            }
            char c = pattern.charAt(pos);
            if (!isAsciiDigit(c)) {
                break;
            }
            min = min * 10 + (c - '0');
            if (min > 255) {
                throw new PatternSyntaxException("invalid repetition count", pattern, open);
            }
            bound.append(c);
            pos++;
        }
        int max = -1;
        char c = pattern.charAt(pos);
        if (c == ',') {
            bound.append(',');
            pos++;
            if (expanded) {
                pos = skipExpanded(pattern, pos);
            }
            if (pos < len && isAsciiDigit(pattern.charAt(pos))) {
                max = 0;
                while (true) {
                    if (expanded) {
                        pos = skipExpanded(pattern, pos);
                    }
                    if (pos >= len) {
                        throw new PatternSyntaxException("invalid repetition count", pattern, open);
                    }
                    char d = pattern.charAt(pos);
                    if (!isAsciiDigit(d)) {
                        break;
                    }
                    max = max * 10 + (d - '0');
                    if (max > 255) {
                        throw new PatternSyntaxException("invalid repetition count", pattern, open);
                    }
                    bound.append(d);
                    pos++;
                }
            }
            if (expanded) {
                pos = skipExpanded(pattern, pos);
            }
            if (pos >= len || pattern.charAt(pos) != '}') {
                throw new PatternSyntaxException("invalid repetition count", pattern, open);
            }
            if (max >= 0 && min > max) {
                throw new PatternSyntaxException("invalid repetition count", pattern, open);
            }
            bound.append('}');
            pos++;
        } else if (c == '}') {
            bound.append('}');
            pos++;
        } else {
            throw new PatternSyntaxException("invalid repetition count", pattern, pos);
        }
        if (pos < len && pattern.charAt(pos) == '?') {
            bound.append('?');
            pos++;
        }
        out.append(bound);
        return pos;
    }

    private static String translateRegex(String pattern, RegexFlags rf) {
        final int TOK_NONE = 0, TOK_ATOM = 1, TOK_LPAREN = 2, TOK_QUANT = 3;
        final int FRAME_CONSTRAINT = -1;
        StringBuilder out = new StringBuilder(pattern.length() + 16);
        int len = pattern.length();
        int openedGroups = 0;
        BitSet closedGroups = new BitSet();
        int[] groupStack = new int[len + 1];
        RegexFlags[] savedFlagsStack = new RegexFlags[len + 1];
        int groupTop = 0;
        int constraintDepth = 0;
        int lastKind = TOK_NONE;
        boolean quoted = false;
        for (int i = 0; i < len;) {
            if (quoted) {
                char c = pattern.charAt(i);
                if (c == '\\' && i + 1 < len && pattern.charAt(i + 1) == 'E') {
                    quoted = false;
                    i += 2;
                } else {
                    int cp = pattern.codePointAt(i);
                    appendEscapedLiteral(out, cp);
                    lastKind = TOK_ATOM;
                    i += Character.charCount(cp);
                }
                continue;
            }
            if (rf.expanded) {
                i = skipExpanded(pattern, i);
                if (i >= len) {
                    break;
                }
            }
            char c = pattern.charAt(i);
            if (c == '\\') {
                if (i + 1 >= len) {
                    throw invalidEscape(pattern, i);
                }
                if (pattern.charAt(i + 1) == 'Q') {
                    quoted = true;
                    i += 2;
                    continue;
                }
                EscapeToken esc = parseRegexEscape(pattern, i, false, rf, openedGroups,
                        closedGroups, constraintDepth > 0);
                if (esc.cp >= 0) {
                    appendEscapedLiteral(out, esc.cp);
                } else {
                    out.append(esc.token);
                }
                i = esc.end;
                lastKind = esc.constraint ? TOK_NONE : TOK_ATOM;
                continue;
            }
            if (c == '[') {
                if (pattern.startsWith("[[:<:]]", i)) {
                    out.append(REGEX_WORD_START);
                    i += 7;
                    lastKind = TOK_NONE;
                    continue;
                }
                if (pattern.startsWith("[[:>:]]", i)) {
                    out.append(REGEX_WORD_END);
                    i += 7;
                    lastKind = TOK_NONE;
                    continue;
                }
                i = translateBracketExpression(pattern, i, rf, openedGroups, closedGroups,
                        constraintDepth > 0, out);
                lastKind = TOK_ATOM;
                continue;
            }
            if (c == '(') {
                if (i + 1 < len && pattern.charAt(i + 1) == '?') {
                    if (i + 2 < len) {
                        char d = pattern.charAt(i + 2);
                        if (d == ':') {
                            savedFlagsStack[groupTop] = copyRegexFlags(rf);
                            groupStack[groupTop++] = 0;
                            out.append("(?:");
                            lastKind = TOK_LPAREN;
                            i += 3;
                            continue;
                        }
                        if (d == '=' || d == '!') {
                            savedFlagsStack[groupTop] = copyRegexFlags(rf);
                            groupStack[groupTop++] = FRAME_CONSTRAINT;
                            constraintDepth++;
                            out.append("(?").append(d);
                            lastKind = TOK_LPAREN;
                            i += 3;
                            continue;
                        }
                        if (d == '<' && i + 3 < len) {
                            char e = pattern.charAt(i + 3);
                            if (e == '=' || e == '!') {
                                savedFlagsStack[groupTop] = copyRegexFlags(rf);
                                groupStack[groupTop++] = FRAME_CONSTRAINT;
                                constraintDepth++;
                                out.append("(?<").append(e);
                                lastKind = TOK_LPAREN;
                                i += 4;
                                continue;
                            }
                        }
                        if (d == '#') {
                            int close = pattern.indexOf(')', i + 3);
                            i = close < 0 ? len : close + 1;
                            continue;
                        }
                        if (d == '-' || isAsciiLetter(d)) {
                            RegexFlags saved = copyRegexFlags(rf);
                            int term = parseInlineRegexOptions(pattern, i + 2, rf, i);
                            char termChar = pattern.charAt(term);
                            boolean caseChanged = caseFlagsDiffer(saved, rf);
                            if (termChar == ':') {
                                savedFlagsStack[groupTop] = saved;
                                groupStack[groupTop++] = 0;
                                if (caseChanged) {
                                    out.append(isCaseInsensitive(rf) ? "(?iu:" : "(?-iu:");
                                } else {
                                    out.append("(?:");
                                }
                                lastKind = TOK_LPAREN;
                                i = term + 1;
                            } else {
                                if (caseChanged) {
                                    out.append(isCaseInsensitive(rf) ? "(?iu)" : "(?-iu)");
                                }
                                lastKind = TOK_NONE;
                                i = term + 1;
                            }
                            continue;
                        }
                    }
                    throw new PatternSyntaxException("invalid embedded option", pattern, i);
                }
                savedFlagsStack[groupTop] = copyRegexFlags(rf);
                int groupNo = 0;
                if (constraintDepth > 0) {
                    out.append("(?:");
                } else {
                    groupNo = ++openedGroups;
                    out.append('(');
                }
                groupStack[groupTop++] = groupNo;
                lastKind = TOK_LPAREN;
                i++;
                continue;
            }
            if (c == ')') {
                out.append(')');
                if (groupTop > 0) {
                    groupTop--;
                    int groupNo = groupStack[groupTop];
                    restoreRegexFlags(rf, savedFlagsStack[groupTop]);
                    if (groupNo == FRAME_CONSTRAINT) {
                        constraintDepth--;
                        lastKind = TOK_NONE;
                    } else {
                        if (groupNo > 0) {
                            closedGroups.set(groupNo);
                        }
                        lastKind = TOK_ATOM;
                    }
                } else {
                    lastKind = TOK_ATOM;
                }
                i++;
                continue;
            }
            if (c == '*' || c == '+' || c == '?') {
                if (lastKind != TOK_ATOM) {
                    throw new PatternSyntaxException("invalid repetition", pattern, i);
                }
                out.append(c);
                i++;
                if (i < len && pattern.charAt(i) == '?') {
                    out.append('?');
                    i++;
                }
                lastKind = TOK_QUANT;
                continue;
            }
            if (c == '{') {
                int boundPos = i + 1;
                if (rf.expanded) {
                    boundPos = skipExpanded(pattern, boundPos);
                }
                if (boundPos < len && isAsciiDigit(pattern.charAt(boundPos))) {
                    if (lastKind != TOK_ATOM) {
                        throw new PatternSyntaxException("invalid repetition", pattern, i);
                    }
                    i = translateRegexBounds(pattern, i, out, rf.expanded);
                    lastKind = TOK_QUANT;
                } else {
                    appendEscapedLiteral(out, '{');
                    lastKind = TOK_ATOM;
                    i++;
                }
                continue;
            }
            if (c == '|') {
                out.append('|');
                lastKind = TOK_NONE;
                i++;
                continue;
            }
            if (c == '.') {
                if (rf.newlineDot) {
                    // Only LF is PostgreSQL's newline; Java's . excludes more line terminators.
                    out.append("[^\\n]");
                } else {
                    out.append("(?s:.)");
                }
                lastKind = TOK_ATOM;
                i++;
                continue;
            }
            if (c == '^') {
                if (rf.newlineAnchors) {
                    out.append("(?:\\A|(?<=\\n))");
                } else {
                    out.append('^');
                }
                lastKind = TOK_NONE;
                i++;
                continue;
            }
            if (c == '$') {
                if (rf.newlineAnchors) {
                    out.append("(?:\\z|(?=\\n))");
                } else {
                    // Java's $ also matches before a final line terminator; PostgreSQL does not.
                    out.append("\\z");
                }
                lastKind = TOK_NONE;
                i++;
                continue;
            }
            if (c == '}') {
                appendEscapedLiteral(out, '}');
                lastKind = TOK_ATOM;
                i++;
                continue;
            }
            out.append(c);
            lastKind = TOK_ATOM;
            i++;
        }
        return out.toString();
    }

    private static String translatePosixClass(String name, boolean negated, String pattern,
            int index, boolean caseInsensitive) {
        String effectiveName = name;
        if (caseInsensitive && (effectiveName.equals("lower") || effectiveName.equals("upper"))) {
            effectiveName = "alpha";
        }
        if (effectiveName.equals("word")) {
            return negated ? "\\W" : "\\w";
        }
        String javaName;
        switch (effectiveName) {
        case "alnum":
            javaName = "Alnum";
            break;
        case "alpha":
            javaName = "Alpha";
            break;
        case "blank":
            javaName = "Blank";
            break;
        case "cntrl":
            javaName = "Cntrl";
            break;
        case "digit":
            javaName = "Digit";
            break;
        case "graph":
            javaName = "Graph";
            break;
        case "lower":
            javaName = "Lower";
            break;
        case "print":
            javaName = "Print";
            break;
        case "punct":
            javaName = "Punct";
            break;
        case "space":
            javaName = "Space";
            break;
        case "upper":
            javaName = "Upper";
            break;
        case "xdigit":
            javaName = "XDigit";
            break;
        case "ascii":
            javaName = "ASCII";
            break;
        default:
            throw new PatternSyntaxException("invalid POSIX character class", pattern, index);
        }
        return (negated ? "\\P{" : "\\p{") + javaName + "}";
    }

    private static int parseRegexStart(Value v) {
        if (v == null) {
            return 1;
        }
        int start = v.getInt();
        if (start <= 0) {
            throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                    "invalid value for parameter \"start\": " + start);
        }
        return start;
    }

    private static int parseRegexN(Value v) {
        if (v == null) {
            return 1;
        }
        int n = v.getInt();
        if (n <= 0) {
            throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                    "invalid value for parameter \"n\": " + n);
        }
        return n;
    }

    private static int parseRegexSubexpr(Value v) {
        if (v == null) {
            return 0;
        }
        int subexpr = v.getInt();
        if (subexpr < 0) {
            throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                    "invalid value for parameter \"subexpr\": " + subexpr);
        }
        return subexpr;
    }

    private static void checkNoGlobal(RegexFlags rf, String function) {
        if (rf.glob) {
            throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                    function + " does not support the \"global\" option");
        }
    }

    private static int regexStartChar(String input, int startCp) {
        int cpLen = input.codePointCount(0, input.length());
        if (startCp > cpLen) {
            return -1;
        }
        if (startCp <= 0) {
            return 0;
        }
        if (startCp == cpLen) {
            return input.length();
        }
        return input.offsetByCodePoints(0, startCp);
    }

    private static int nextRegexSearch(String input, Matcher matcher) {
        int end = matcher.end();
        if (matcher.start() == end) {
            // Like PostgreSQL, advance one character after a zero-length match.
            if (end >= input.length()) {
                return input.length() + 1;
            }
            return end + Character.charCount(input.codePointAt(end));
        }
        return end;
    }

    private static Matcher findRegexMatch(String input, Pattern pattern, int startChar, int n) {
        if (startChar < 0) {
            return null;
        }
        Matcher matcher = pattern.matcher(input);
        int search = startChar;
        int len = input.length();
        int matchNo = 0;
        while (search <= len) {
            if (!matcher.find(search)) {
                return null;
            }
            matchNo++;
            if (matchNo == n) {
                return matcher;
            }
            search = nextRegexSearch(input, matcher);
        }
        return null;
    }

    private static int regexpCount(Value v0, Value v1, Value v2, Value v3) {
        String input = v0.getString();
        String regex = v1.getString();
        int start = parseRegexStart(v2);
        RegexFlags rf = parseRegexFlags(v3 == null ? null : v3.getString());
        checkNoGlobal(rf, "regexp_count()");
        Pattern pattern = compileRegex(regex, rf);
        int search = regexStartChar(input, start - 1);
        if (search < 0) {
            return 0;
        }
        Matcher matcher = pattern.matcher(input);
        int len = input.length();
        int count = 0;
        while (search <= len) {
            if (!matcher.find(search)) {
                break;
            }
            count++;
            search = nextRegexSearch(input, matcher);
        }
        return count;
    }

    private static int regexpInstr(Value v0, Value v1, Value v2, Value v3, Value v4, Value v5,
            Value v6) {
        String input = v0.getString();
        String regex = v1.getString();
        int start = parseRegexStart(v2);
        int n = parseRegexN(v3);
        int endoption = 0;
        if (v4 != null) {
            endoption = v4.getInt();
            if (endoption != 0 && endoption != 1) {
                throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                        "invalid value for parameter \"endoption\": " + endoption);
            }
        }
        int subexpr = parseRegexSubexpr(v6);
        RegexFlags rf = parseRegexFlags(v5 == null ? null : v5.getString());
        checkNoGlobal(rf, "regexp_instr()");
        Pattern pattern = compileRegex(regex, rf);
        Matcher matcher = findRegexMatch(input, pattern, regexStartChar(input, start - 1), n);
        if (matcher == null) {
            return 0;
        }
        int charStart;
        int charEnd;
        if (subexpr == 0 || (subexpr == 1 && matcher.groupCount() == 0)) {
            charStart = matcher.start();
            charEnd = matcher.end();
        } else if (subexpr > matcher.groupCount()) {
            return 0;
        } else {
            charStart = matcher.start(subexpr);
            charEnd = matcher.end(subexpr);
        }
        if (charStart < 0 || charEnd < 0) {
            return 0;
        }
        return input.codePointCount(0, endoption == 1 ? charEnd : charStart) + 1;
    }

    private static boolean regexpLike(Value v0, Value v1, Value v2) {
        String input = v0.getString();
        String regex = v1.getString();
        RegexFlags rf = parseRegexFlags(v2 == null ? null : v2.getString());
        checkNoGlobal(rf, "regexp_like()");
        Pattern pattern = compileRegex(regex, rf);
        return pattern.matcher(input).find();
    }

    private static String regexpSubstr(Value v0, Value v1, Value v2, Value v3, Value v4, Value v5) {
        String input = v0.getString();
        String regex = v1.getString();
        int start = parseRegexStart(v2);
        int n = parseRegexN(v3);
        int subexpr = parseRegexSubexpr(v5);
        RegexFlags rf = parseRegexFlags(v4 == null ? null : v4.getString());
        checkNoGlobal(rf, "regexp_substr()");
        Pattern pattern = compileRegex(regex, rf);
        Matcher matcher = findRegexMatch(input, pattern, regexStartChar(input, start - 1), n);
        if (matcher == null) {
            return null;
        }
        int charStart;
        int charEnd;
        if (subexpr == 0 || (subexpr == 1 && matcher.groupCount() == 0)) {
            charStart = matcher.start();
            charEnd = matcher.end();
        } else if (subexpr > matcher.groupCount()) {
            return null;
        } else {
            charStart = matcher.start(subexpr);
            charEnd = matcher.end(subexpr);
        }
        if (charStart < 0 || charEnd < 0) {
            return null;
        }
        return input.substring(charStart, charEnd);
    }

    private static boolean isNumericType(int type) {
        switch (type) {
        case Value.BYTE:
        case Value.SHORT:
        case Value.INT:
        case Value.LONG:
        case Value.DECIMAL:
        case Value.FLOAT:
        case Value.DOUBLE:
            return true;
        default:
            return false;
        }
    }

    private static void appendRegexReplacement(StringBuilder out, String replacement, String input,
            Matcher matcher) {
        int len = replacement.length();
        int i = 0;
        while (i < len) {
            char c = replacement.charAt(i);
            if (c == '\\' && i + 1 < len) {
                char next = replacement.charAt(i + 1);
                if (next >= '1' && next <= '9') {
                    int g = next - '0';
                    if (g <= matcher.groupCount() && matcher.start(g) >= 0
                            && matcher.end(g) >= 0) {
                        out.append(input, matcher.start(g), matcher.end(g));
                    }
                    i += 2;
                    continue;
                } else if (next == '&') {
                    out.append(input, matcher.start(), matcher.end());
                    i += 2;
                    continue;
                } else if (next == '\\') {
                    out.append('\\');
                    i += 2;
                    continue;
                } else {
                    // PostgreSQL treats an unknown escape as ordinary data (keeps the backslash
                    // and processes the following character normally).
                    out.append('\\');
                    i++;
                    continue;
                }
            }
            out.append(c);
            i++;
        }
    }

    private static String regexpReplace(Value v0, Value v1, Value v2, Value v3, Value v4, Value v5) {
        String input = v0.getString();
        String regex = v1.getString();
        String replacement = v2.getString();
        int start = 1;
        Integer explicitN = null;
        String flagsStr = null;
        if (v5 != null) {
            // regexp_replace(string, pattern, replacement, start, N, flags)
            start = parseRegexStart(v3);
            int n = v4.getInt();
            if (n < 0) {
                throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                        "invalid value for parameter \"n\": " + n);
            }
            explicitN = n;
            flagsStr = v5.getString();
        } else if (v4 != null) {
            // regexp_replace(string, pattern, replacement, start, N)
            start = parseRegexStart(v3);
            int n = v4.getInt();
            if (n < 0) {
                throw DbException.get(ErrorCode.INVALID_PARAMETER_VALUE,
                        "invalid value for parameter \"n\": " + n);
            }
            explicitN = n;
        } else if (v3 != null) {
            if (isNumericType(v3.getType())) {
                // regexp_replace(string, pattern, replacement, start)
                start = parseRegexStart(v3);
            } else {
                // legacy form: regexp_replace(string, pattern, replacement, flags)
                flagsStr = v3.getString();
            }
        }
        RegexFlags rf = parseRegexFlags(flagsStr);
        int targetN = explicitN != null ? explicitN : (rf.glob ? 0 : 1);
        Pattern pattern = compileRegex(regex, rf);
        int search = regexStartChar(input, start - 1);
        if (search < 0) {
            return input;
        }
        Matcher matcher = pattern.matcher(input);
        StringBuilder out = new StringBuilder(input.length());
        int dataPos = 0;
        int matchNo = 0;
        int len = input.length();
        while (search <= len) {
            if (!matcher.find(search)) {
                break;
            }
            matchNo++;
            if (targetN > 0 && matchNo < targetN) {
                search = nextRegexSearch(input, matcher);
                continue;
            }
            out.append(input, dataPos, matcher.start());
            appendRegexReplacement(out, replacement, input, matcher);
            dataPos = matcher.end();
            if (targetN > 0) {
                break;
            }
            search = nextRegexSearch(input, matcher);
        }
        out.append(input, dataPos, len);
        return out.toString();
    }

    private static boolean isUnicodeAssigned(String s) {
        for (int i = 0; i < s.length();) {
            int cp = s.codePointAt(i);
            if (Character.getType(cp) == Character.UNASSIGNED) {
                return false;
            }
            i += Character.charCount(cp);
        }
        return true;
    }

    // Code points whose Unicode default case folding differs from Java's simple
    // Character.toLowerCase() mapping. Built from Unicode 15.0 CaseFolding.txt.
    private static final Map<Integer, String> CASE_FOLD_SPECIAL = new HashMap<>();

    static {
        String table =             "00B5=03BC;00DF=00730073;0130=00690307;0149=02BC006E;017F=0073;01F0=006A030C;0345=03B9;0390=03B903080" +
            "301;03B0=03C503080301;03C2=03C3;03D0=03B2;03D1=03B8;03D5=03C6;03D6=03C0;03F0=03BA;03F1=03C1;03F5=03B" +
            "5;0587=05650582;13F8=13F0;13F9=13F1;13FA=13F2;13FB=13F3;13FC=13F4;13FD=13F5;1C80=0432;1C81=0434;1C82" +
            "=043E;1C83=0441;1C84=0442;1C85=0442;1C86=044A;1C87=0463;1C88=A64B;1E96=00680331;1E97=00740308;1E98=0" +
            "077030A;1E99=0079030A;1E9A=006102BE;1E9B=1E61;1E9E=00730073;1F50=03C50313;1F52=03C503130300;1F54=03C" +
            "503130301;1F56=03C503130342;1F80=1F0003B9;1F81=1F0103B9;1F82=1F0203B9;1F83=1F0303B9;1F84=1F0403B9;1F" +
            "85=1F0503B9;1F86=1F0603B9;1F87=1F0703B9;1F88=1F0003B9;1F89=1F0103B9;1F8A=1F0203B9;1F8B=1F0303B9;1F8C" +
            "=1F0403B9;1F8D=1F0503B9;1F8E=1F0603B9;1F8F=1F0703B9;1F90=1F2003B9;1F91=1F2103B9;1F92=1F2203B9;1F93=1" +
            "F2303B9;1F94=1F2403B9;1F95=1F2503B9;1F96=1F2603B9;1F97=1F2703B9;1F98=1F2003B9;1F99=1F2103B9;1F9A=1F2" +
            "203B9;1F9B=1F2303B9;1F9C=1F2403B9;1F9D=1F2503B9;1F9E=1F2603B9;1F9F=1F2703B9;1FA0=1F6003B9;1FA1=1F610" +
            "3B9;1FA2=1F6203B9;1FA3=1F6303B9;1FA4=1F6403B9;1FA5=1F6503B9;1FA6=1F6603B9;1FA7=1F6703B9;1FA8=1F6003B" +
            "9;1FA9=1F6103B9;1FAA=1F6203B9;1FAB=1F6303B9;1FAC=1F6403B9;1FAD=1F6503B9;1FAE=1F6603B9;1FAF=1F6703B9;" +
            "1FB2=1F7003B9;1FB3=03B103B9;1FB4=03AC03B9;1FB6=03B10342;1FB7=03B1034203B9;1FBC=03B103B9;1FBE=03B9;1F" +
            "C2=1F7403B9;1FC3=03B703B9;1FC4=03AE03B9;1FC6=03B70342;1FC7=03B7034203B9;1FCC=03B703B9;1FD2=03B903080" +
            "300;1FD3=03B903080301;1FD6=03B90342;1FD7=03B903080342;1FE2=03C503080300;1FE3=03C503080301;1FE4=03C10" +
            "313;1FE6=03C50342;1FE7=03C503080342;1FF2=1F7C03B9;1FF3=03C903B9;1FF4=03CE03B9;1FF6=03C90342;1FF7=03C" +
            "9034203B9;1FFC=03C903B9;AB70=13A0;AB71=13A1;AB72=13A2;AB73=13A3;AB74=13A4;AB75=13A5;AB76=13A6;AB77=1" +
            "3A7;AB78=13A8;AB79=13A9;AB7A=13AA;AB7B=13AB;AB7C=13AC;AB7D=13AD;AB7E=13AE;AB7F=13AF;AB80=13B0;AB81=1" +
            "3B1;AB82=13B2;AB83=13B3;AB84=13B4;AB85=13B5;AB86=13B6;AB87=13B7;AB88=13B8;AB89=13B9;AB8A=13BA;AB8B=1" +
            "3BB;AB8C=13BC;AB8D=13BD;AB8E=13BE;AB8F=13BF;AB90=13C0;AB91=13C1;AB92=13C2;AB93=13C3;AB94=13C4;AB95=1" +
            "3C5;AB96=13C6;AB97=13C7;AB98=13C8;AB99=13C9;AB9A=13CA;AB9B=13CB;AB9C=13CC;AB9D=13CD;AB9E=13CE;AB9F=1" +
            "3CF;ABA0=13D0;ABA1=13D1;ABA2=13D2;ABA3=13D3;ABA4=13D4;ABA5=13D5;ABA6=13D6;ABA7=13D7;ABA8=13D8;ABA9=1" +
            "3D9;ABAA=13DA;ABAB=13DB;ABAC=13DC;ABAD=13DD;ABAE=13DE;ABAF=13DF;ABB0=13E0;ABB1=13E1;ABB2=13E2;ABB3=1" +
            "3E3;ABB4=13E4;ABB5=13E5;ABB6=13E6;ABB7=13E7;ABB8=13E8;ABB9=13E9;ABBA=13EA;ABBB=13EB;ABBC=13EC;ABBD=1" +
            "3ED;ABBE=13EE;ABBF=13EF;FB00=00660066;FB01=00660069;FB02=0066006C;FB03=006600660069;FB04=00660066006" +
            "C;FB05=00730074;FB06=00730074;FB13=05740576;FB14=05740565;FB15=0574056B;FB16=057E0576;FB17=0574056D";
        for (String entry : table.split(";")) {
            int eq = entry.indexOf('=');
            int cp = Integer.parseInt(entry.substring(0, eq), 16);
            String hex = entry.substring(eq + 1);
            StringBuilder sb = new StringBuilder(hex.length() / 4);
            for (int i = 0; i < hex.length(); i += 4) {
                sb.appendCodePoint(Integer.parseInt(hex.substring(i, i + 4), 16));
            }
            CASE_FOLD_SPECIAL.put(cp, sb.toString());
        }
    }

    private static String casefold(String s) {
        StringBuilder buff = new StringBuilder(s.length());
        for (int i = 0; i < s.length();) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            String special = CASE_FOLD_SPECIAL.get(cp);
            if (special != null) {
                buff.append(special);
            } else if (cp >= 0x13A0 && cp <= 0x13F5) {
                // Unicode full case folding leaves Cherokee uppercase letters unchanged
                // (small Cherokee letters fold to these uppercase letters instead).
                buff.appendCodePoint(cp);
            } else {
                buff.appendCodePoint(Character.toLowerCase(cp));
            }
        }
        return buff.toString();
    }

    @Override
    protected void checkParameterCount(int len) {
        int min = 0, max = Integer.MAX_VALUE;
        switch (info.type) {
        case LTRIM:
        case RTRIM:
        case TRIM:
        case XMLTEXT:
            min = 1;
            max = 2;
            break;
        case REPLACE:
        case LOCATE:
        case INSTR:
        case SUBSTR:
        case SUBSTRING:
        case LPAD:
        case RPAD:
            min = 2;
            max = 3;
            break;
        case CONCAT:
        case CONCAT_WS:
            min = 2;
            break;
        case XMLNODE:
            min = 1;
            max = 4;
            break;
        case REGEXP_REPLACE:
            min = 3;
            max = 6;
            break;
        case REGEXP_COUNT:
            min = 2;
            max = 4;
            break;
        case REGEXP_INSTR:
            min = 2;
            max = 7;
            break;
        case REGEXP_LIKE:
            min = 2;
            max = 3;
            break;
        case REGEXP_SUBSTR:
            min = 2;
            max = 6;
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
        switch (info.type) {
        case SUBSTRING:
        case SUBSTR: {
            t = info.dataType;
            p = args[0].getPrecision();
            s = 0;
            if (args[1].isConstant()) {
                // if only two arguments are used,
                // subtract offset from first argument length
                p -= args[1].getValue(session).getLong() - 1;
            }
            if (args.length == 3 && args[2].isConstant()) {
                // if the third argument is constant it is at most this value
                p = Math.min(p, args[2].getValue(session).getLong());
            }
            p = Math.max(0, p);
            d = MathUtils.convertLongToInt(p);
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
            Value v = getValue(session);
            return ValueExpression.get(v);
        }
        return this;
    }

    @Override
    protected void calculatePrecisionAndDisplaySize() {
        switch (info.type) {
        case CHAR:
            precision = 1;
            displaySize = 1;
            break;
        case CONCAT:
            precision = 0;
            displaySize = 0;
            for (Expression e : args) {
                precision += e.getPrecision();
                displaySize = MathUtils.convertLongToInt((long) displaySize + e.getDisplaySize());
                if (precision < 0) {
                    precision = Long.MAX_VALUE;
                }
            }
            break;
        case HEXTORAW:
            precision = (args[0].getPrecision() + 3) / 4;
            displaySize = MathUtils.convertLongToInt(precision);
            break;
        case LCASE:
        case LTRIM:
        case RIGHT:
        case RTRIM:
        case UCASE:
        case LOWER:
        case UPPER:
        case TRIM:
        case STRINGDECODE:
        case UTF8TOSTRING:
        case CASEFOLD:
        case REGEXP_REPLACE:
        case REGEXP_SUBSTR:
            precision = args[0].getPrecision();
            displaySize = args[0].getDisplaySize();
            break;
        case RAWTOHEX:
            precision = args[0].getPrecision() * 4;
            displaySize = MathUtils.convertLongToInt(precision);
            break;
        case SOUNDEX:
            precision = 4;
            displaySize = (int) precision;
            break;
        default:
            super.calculatePrecisionAndDisplaySize();
        }
    }
}
