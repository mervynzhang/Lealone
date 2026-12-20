/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.sql.expression.function;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.session.ServerSession;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueArray;
import com.lealone.db.value.ValueList;
import com.lealone.db.value.ValueMap;
import com.lealone.db.value.ValueNull;
import com.lealone.db.value.ValueSet;
import com.lealone.db.value.ValueString;
import com.lealone.sql.expression.ValueExpression;
import com.lealone.sql.expression.condition.ConditionIsJson;

/**
 * Shared helpers for SQL/JSON constructors and JSON COPY output.
 */
public final class JsonFunctionSupport {

    private JsonFunctionSupport() {
    }

    public static String jsonValue(Value v) {
        if (v == null || v == ValueNull.INSTANCE) {
            return "null";
        }
        switch (v.getType()) {
        case Value.NULL:
            return "null";
        case Value.BOOLEAN:
            return v.getBoolean() ? "true" : "false";
        case Value.BYTE:
        case Value.SHORT:
        case Value.INT:
        case Value.LONG:
        case Value.DECIMAL:
            return v.getString();
        case Value.FLOAT:
        case Value.DOUBLE: {
            double d = v.getDouble();
            if (Double.isNaN(d)) {
                return "\"NaN\"";
            }
            if (d == Double.POSITIVE_INFINITY) {
                return "\"Infinity\"";
            }
            if (d == Double.NEGATIVE_INFINITY) {
                return "\"-Infinity\"";
            }
            return v.getString();
        }
        case Value.MAP: {
            Map<Value, Value> map = ((ValueMap) v).getMap();
            StringBuilder buff = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<Value, Value> e : map.entrySet()) {
                if (!first) {
                    buff.append(',');
                }
                first = false;
                String key = e.getKey().getString();
                buff.append(quote(key == null ? "null" : key)).append(':')
                        .append(jsonValue(e.getValue()));
            }
            return buff.append('}').toString();
        }
        case Value.ARRAY: {
            Value[] list = ((ValueArray) v).getList();
            StringBuilder buff = new StringBuilder("[");
            for (int i = 0; i < list.length; i++) {
                if (i > 0) {
                    buff.append(',');
                }
                buff.append(jsonValue(list[i]));
            }
            return buff.append(']').toString();
        }
        case Value.LIST:
        case Value.SET: {
            List<Value> list;
            if (v.getType() == Value.LIST) {
                list = ((ValueList) v).getList();
            } else {
                list = new ArrayList<>(((ValueSet) v).getSet());
            }
            StringBuilder buff = new StringBuilder("[");
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    buff.append(',');
                }
                buff.append(jsonValue(list.get(i)));
            }
            return buff.append(']').toString();
        }
        default:
            return quote(v.getString());
        }
    }

    public static String quote(String s) {
        if (s == null) {
            return "null";
        }
        StringBuilder b = new StringBuilder(s.length() + 2);
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
            case '"':
                b.append("\\\"");
                break;
            case '\\':
                b.append("\\\\");
                break;
            case '\n':
                b.append("\\n");
                break;
            case '\r':
                b.append("\\r");
                break;
            case '\t':
                b.append("\\t");
                break;
            case '\b':
                b.append("\\b");
                break;
            case '\f':
                b.append("\\f");
                break;
            default:
                if (c < 0x20) {
                    b.append('\\').append('u').append(String.format("%04x", (int) c));
                } else {
                    b.append(c);
                }
            }
        }
        return b.append('"').toString();
    }

    public static List<String> splitJsonArray(String text) {
        StrictJsonParser parser = new StrictJsonParser(text, "array");
        parser.skipWhitespace();
        if (parser.peek() != '[') {
            throw parser.invalid();
        }
        parser.position++;
        List<String> result = new ArrayList<>();
        parser.skipWhitespace();
        if (parser.peek() == ']') {
            parser.position++;
            parser.skipWhitespace();
            if (parser.position != parser.length) {
                throw parser.invalid();
            }
            return result;
        }
        while (true) {
            parser.skipWhitespace();
            int valueStart = parser.position;
            if (valueStart >= parser.length || parser.peek() == ',' || parser.peek() == ']') {
                throw parser.invalid();
            }
            parser.parseValue(0);
            int valueEnd = parser.position;
            result.add(text.substring(valueStart, valueEnd));
            parser.skipWhitespace();
            if (parser.position >= parser.length) {
                throw parser.invalid();
            }
            char c = text.charAt(parser.position++);
            if (c == ']') {
                break;
            }
            if (c != ',') {
                throw parser.invalid();
            }
        }
        parser.skipWhitespace();
        if (parser.position != parser.length) {
            throw parser.invalid();
        }
        return result;
    }

    public static List<String[]> splitJsonObject(String text) {
        StrictJsonParser parser = new StrictJsonParser(text, "object");
        parser.skipWhitespace();
        if (parser.peek() != '{') {
            throw parser.invalid();
        }
        parser.position++;
        List<String[]> result = new ArrayList<>();
        parser.skipWhitespace();
        if (parser.peek() == '}') {
            parser.position++;
            parser.skipWhitespace();
            if (parser.position != parser.length) {
                throw parser.invalid();
            }
            return result;
        }
        while (true) {
            parser.skipWhitespace();
            if (parser.peek() != '"') {
                throw parser.invalid();
            }
            int keyStart = parser.position;
            parser.parseString(false);
            String key = unquoteJsonString(text.substring(keyStart, parser.position));
            parser.skipWhitespace();
            if (parser.peek() != ':') {
                throw parser.invalid();
            }
            parser.position++;
            parser.skipWhitespace();
            int valueStart = parser.position;
            if (valueStart >= parser.length || parser.peek() == ',' || parser.peek() == '}') {
                throw parser.invalid();
            }
            parser.parseValue(0);
            int valueEnd = parser.position;
            result.add(new String[] { key, text.substring(valueStart, valueEnd) });
            parser.skipWhitespace();
            if (parser.position >= parser.length) {
                throw parser.invalid();
            }
            char c = text.charAt(parser.position++);
            if (c == '}') {
                break;
            }
            if (c != ',') {
                throw parser.invalid();
            }
        }
        parser.skipWhitespace();
        if (parser.position != parser.length) {
            throw parser.invalid();
        }
        return result;
    }

    private static String unquoteJsonString(String raw) {
        if (raw == null || raw.length() < 2 || raw.charAt(0) != '"'
                || raw.charAt(raw.length() - 1) != '"') {
            throw invalidJson(raw, "string");
        }
        StrictJsonParser parser = new StrictJsonParser(raw, "string");
        String decoded = parser.parseString(true);
        if (parser.position != raw.length()) {
            throw parser.invalid();
        }
        return decoded;
    }

    private static DbException invalidJson(String text, String kind) {
        return DbException.get(ErrorCode.DATA_CONVERSION_ERROR_1,
                "invalid JSON " + kind + ": " + text);
    }

    private static final class StrictJsonParser {
        private static final int MAX_DEPTH = 1000;

        final String text;
        final int length;
        final String kind;
        int position;

        StrictJsonParser(String text, String kind) {
            this.text = text;
            this.length = text == null ? 0 : text.length();
            this.kind = kind;
        }

        DbException invalid() {
            return invalidJson(text, kind);
        }

        int peek() {
            return position < length ? text.charAt(position) : -1;
        }

        void skipWhitespace() {
            while (position < length) {
                char c = text.charAt(position);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                    position++;
                } else {
                    break;
                }
            }
        }

        void parseValue(int depth) {
            if (depth > MAX_DEPTH) {
                throw invalid();
            }
            skipWhitespace();
            if (position >= length) {
                throw invalid();
            }
            char c = text.charAt(position);
            switch (c) {
            case '{':
                parseObject(depth + 1);
                return;
            case '[':
                parseArray(depth + 1);
                return;
            case '"':
                parseString(false);
                return;
            case 't':
                expectLiteral("true");
                return;
            case 'f':
                expectLiteral("false");
                return;
            case 'n':
                expectLiteral("null");
                return;
            default:
                if (c == '-' || isDigit(c)) {
                    parseNumber();
                    return;
                }
                throw invalid();
            }
        }

        void parseObject(int depth) {
            position++; // '{'
            skipWhitespace();
            if (peek() == '}') {
                position++;
                return;
            }
            while (true) {
                skipWhitespace();
                if (peek() != '"') {
                    throw invalid();
                }
                parseString(false);
                skipWhitespace();
                if (peek() != ':') {
                    throw invalid();
                }
                position++;
                parseValue(depth);
                skipWhitespace();
                if (position >= length) {
                    throw invalid();
                }
                char c = text.charAt(position++);
                if (c == '}') {
                    return;
                }
                if (c != ',') {
                    throw invalid();
                }
            }
        }

        void parseArray(int depth) {
            position++; // '['
            skipWhitespace();
            if (peek() == ']') {
                position++;
                return;
            }
            while (true) {
                parseValue(depth);
                skipWhitespace();
                if (position >= length) {
                    throw invalid();
                }
                char c = text.charAt(position++);
                if (c == ']') {
                    return;
                }
                if (c != ',') {
                    throw invalid();
                }
            }
        }

        String parseString(boolean decode) {
            if (peek() != '"') {
                throw invalid();
            }
            position++;
            StringBuilder buff = decode ? new StringBuilder() : null;
            while (position < length) {
                char c = text.charAt(position++);
                if (c == '"') {
                    return buff == null ? null : buff.toString();
                }
                if (c < 0x20) {
                    throw invalid();
                }
                if (c == '\\') {
                    if (position >= length) {
                        throw invalid();
                    }
                    char escape = text.charAt(position++);
                    switch (escape) {
                    case '"':
                    case '\\':
                    case '/':
                        if (buff != null) {
                            buff.append(escape);
                        }
                        break;
                    case 'b':
                        if (buff != null) {
                            buff.append('\b');
                        }
                        break;
                    case 'f':
                        if (buff != null) {
                            buff.append('\f');
                        }
                        break;
                    case 'n':
                        if (buff != null) {
                            buff.append('\n');
                        }
                        break;
                    case 'r':
                        if (buff != null) {
                            buff.append('\r');
                        }
                        break;
                    case 't':
                        if (buff != null) {
                            buff.append('\t');
                        }
                        break;
                    case 'u': {
                        if (position + 4 > length) {
                            throw invalid();
                        }
                        int code = 0;
                        for (int i = 0; i < 4; i++) {
                            int digit = hexDigit(text.charAt(position++));
                            if (digit < 0) {
                                throw invalid();
                            }
                            code = (code << 4) | digit;
                        }
                        if (buff != null) {
                            buff.append((char) code);
                        }
                        break;
                    }
                    default:
                        throw invalid();
                    }
                } else if (buff != null) {
                    buff.append(c);
                }
            }
            throw invalid();
        }

        void parseNumber() {
            if (peek() == '-') {
                position++;
            }
            int c = peek();
            if (c == '0') {
                position++;
                if (isDigit(peek())) {
                    throw invalid();
                }
            } else if (c >= '1' && c <= '9') {
                position++;
                while (isDigit(peek())) {
                    position++;
                }
            } else {
                throw invalid();
            }
            if (peek() == '.') {
                position++;
                if (!isDigit(peek())) {
                    throw invalid();
                }
                while (isDigit(peek())) {
                    position++;
                }
            }
            if (peek() == 'e' || peek() == 'E') {
                position++;
                if (peek() == '+' || peek() == '-') {
                    position++;
                }
                if (!isDigit(peek())) {
                    throw invalid();
                }
                while (isDigit(peek())) {
                    position++;
                }
            }
        }

        void expectLiteral(String literal) {
            int len = literal.length();
            if (position + len > length
                    || !text.regionMatches(position, literal, 0, len)) {
                throw invalid();
            }
            position += len;
        }

        static boolean isDigit(int c) {
            return c >= '0' && c <= '9';
        }

        static int hexDigit(char c) {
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
    }

    public static void validate(ServerSession session, String text, int expectedKind,
            boolean uniqueKeys) {
        ConditionIsJson condition = new ConditionIsJson(ValueExpression.get(ValueString.get(text)),
                expectedKind, uniqueKeys, false);
        Value result = condition.getValue(session);
        if (result == ValueNull.INSTANCE || !result.getBoolean()) {
            throw DbException.get(ErrorCode.DATA_CONVERSION_ERROR_1,
                    "generated text is not valid JSON: " + text);
        }
    }

    public static DbException nullKeyException() {
        return DbException.get(ErrorCode.DATA_CONVERSION_ERROR_1,
                "JSON object key must not be null");
    }

    public static DbException duplicateKeyException(String key) {
        return DbException.get(ErrorCode.DUPLICATE_KEY_1, "duplicate JSON object key: " + key);
    }
}
