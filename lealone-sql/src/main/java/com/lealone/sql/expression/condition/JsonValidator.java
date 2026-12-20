/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.sql.expression.condition;

import java.util.HashSet;

/**
 * A small standalone JSON validator for the SQL/JSON {@code IS JSON} predicate.
 * <p>
 * It implements the JSON grammar from RFC 8259 without depending on any JSON library.
 * Optionally it also rejects duplicate object keys at any nesting level, which is the
 * semantics required by {@code IS JSON ... WITH UNIQUE KEYS}.
 */
final class JsonValidator {

    static final int VALUE_ARRAY = 1;
    static final int VALUE_OBJECT = 2;
    static final int VALUE_SCALAR = 3;

    private static final int MAX_DEPTH = 1000;

    private JsonValidator() {
    }

    /**
     * Check whether the given text is valid JSON, optionally requiring a top-level
     * array/object/scalar and optionally rejecting duplicate object keys.
     *
     * @param text the JSON text, not null
     * @param expectedKind VALUE_ARRAY, VALUE_OBJECT, VALUE_SCALAR, or 0 for any value
     * @param uniqueKeys whether duplicate keys in any object are invalid
     * @return true if valid
     */
    static boolean isValid(String text, int expectedKind, boolean uniqueKeys) {
        if (text == null) {
            return false;
        }
        Parser parser = new Parser(text, uniqueKeys);
        try {
            parser.skipWhitespace();
            if (parser.position >= parser.length) {
                return false;
            }
            int kind = parser.parseValue(0);
            parser.skipWhitespace();
            if (parser.position != parser.length) {
                return false;
            }
            return expectedKind == 0 || kind == expectedKind;
        } catch (InvalidJsonException e) {
            return false;
        }
    }

    private static final class InvalidJsonException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        InvalidJsonException() {
            super(null, null, false, false);
        }
    }

    private static final InvalidJsonException INVALID = new InvalidJsonException();

    private static final class Parser {
        final String text;
        final int length;
        final boolean uniqueKeys;
        int position;

        Parser(String text, boolean uniqueKeys) {
            this.text = text;
            this.length = text.length();
            this.uniqueKeys = uniqueKeys;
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

        int parseValue(int depth) {
            if (depth > MAX_DEPTH) {
                throw INVALID;
            }
            skipWhitespace();
            if (position >= length) {
                throw INVALID;
            }
            char c = text.charAt(position);
            switch (c) {
            case '{':
                return parseObject(depth + 1);
            case '[':
                return parseArray(depth + 1);
            case '"':
                parseString(uniqueKeys);
                return VALUE_SCALAR;
            case 't':
                expectLiteral("true");
                return VALUE_SCALAR;
            case 'f':
                expectLiteral("false");
                return VALUE_SCALAR;
            case 'n':
                expectLiteral("null");
                return VALUE_SCALAR;
            default:
                if (c == '-' || (c >= '0' && c <= '9')) {
                    parseNumber();
                    return VALUE_SCALAR;
                }
                throw INVALID;
            }
        }

        int parseObject(int depth) {
            position++; // '{'
            skipWhitespace();
            if (position < length && text.charAt(position) == '}') {
                position++;
                return VALUE_OBJECT;
            }
            HashSet<String> keys = uniqueKeys ? new HashSet<>() : null;
            while (true) {
                skipWhitespace();
                if (position >= length || text.charAt(position) != '"') {
                    throw INVALID;
                }
                String key = parseString(uniqueKeys);
                if (keys != null && !keys.add(key)) {
                    throw INVALID;
                }
                skipWhitespace();
                if (position >= length || text.charAt(position) != ':') {
                    throw INVALID;
                }
                position++;
                parseValue(depth);
                skipWhitespace();
                if (position >= length) {
                    throw INVALID;
                }
                char c = text.charAt(position++);
                if (c == '}') {
                    return VALUE_OBJECT;
                }
                if (c != ',') {
                    throw INVALID;
                }
            }
        }

        int parseArray(int depth) {
            position++; // '['
            skipWhitespace();
            if (position < length && text.charAt(position) == ']') {
                position++;
                return VALUE_ARRAY;
            }
            while (true) {
                parseValue(depth);
                skipWhitespace();
                if (position >= length) {
                    throw INVALID;
                }
                char c = text.charAt(position++);
                if (c == ']') {
                    return VALUE_ARRAY;
                }
                if (c != ',') {
                    throw INVALID;
                }
            }
        }

        /**
         * Parse a JSON string and return its decoded value (or null when not requested).
         */
        String parseString(boolean decode) {
            position++; // '"'
            StringBuilder sb = decode ? new StringBuilder() : null;
            while (position < length) {
                char c = text.charAt(position++);
                if (c == '"') {
                    return sb == null ? null : sb.toString();
                }
                if (c == '\\') {
                    if (position >= length) {
                        throw INVALID;
                    }
                    char e = text.charAt(position++);
                    switch (e) {
                    case '"':
                    case '\\':
                    case '/':
                        if (sb != null) {
                            sb.append(e);
                        }
                        break;
                    case 'b':
                        if (sb != null) {
                            sb.append('\b');
                        }
                        break;
                    case 'f':
                        if (sb != null) {
                            sb.append('\f');
                        }
                        break;
                    case 'n':
                        if (sb != null) {
                            sb.append('\n');
                        }
                        break;
                    case 'r':
                        if (sb != null) {
                            sb.append('\r');
                        }
                        break;
                    case 't':
                        if (sb != null) {
                            sb.append('\t');
                        }
                        break;
                    case 'u': {
                        if (position + 4 > length) {
                            throw INVALID;
                        }
                        int code = 0;
                        for (int i = 0; i < 4; i++) {
                            char h = text.charAt(position++);
                            int digit;
                            if (h >= '0' && h <= '9') {
                                digit = h - '0';
                            } else if (h >= 'a' && h <= 'f') {
                                digit = h - 'a' + 10;
                            } else if (h >= 'A' && h <= 'F') {
                                digit = h - 'A' + 10;
                            } else {
                                throw INVALID;
                            }
                            code = (code << 4) | digit;
                        }
                        if (sb != null) {
                            sb.append((char) code);
                        }
                        break;
                    }
                    default:
                        throw INVALID;
                    }
                } else {
                    if (c < 0x20) {
                        throw INVALID;
                    }
                    if (sb != null) {
                        sb.append(c);
                    }
                }
            }
            throw INVALID;
        }

        void parseNumber() {
            if (text.charAt(position) == '-') {
                position++;
            }
            if (position >= length) {
                throw INVALID;
            }
            char c = text.charAt(position);
            if (c == '0') {
                position++;
                if (position < length && isDigit(text.charAt(position))) {
                    throw INVALID;
                }
            } else if (c >= '1' && c <= '9') {
                position++;
                while (position < length && isDigit(text.charAt(position))) {
                    position++;
                }
            } else {
                throw INVALID;
            }
            if (position < length && text.charAt(position) == '.') {
                position++;
                if (position >= length || !isDigit(text.charAt(position))) {
                    throw INVALID;
                }
                while (position < length && isDigit(text.charAt(position))) {
                    position++;
                }
            }
            if (position < length
                    && (text.charAt(position) == 'e' || text.charAt(position) == 'E')) {
                position++;
                if (position < length
                        && (text.charAt(position) == '+' || text.charAt(position) == '-')) {
                    position++;
                }
                if (position >= length || !isDigit(text.charAt(position))) {
                    throw INVALID;
                }
                while (position < length && isDigit(text.charAt(position))) {
                    position++;
                }
            }
        }

        void expectLiteral(String literal) {
            int len = literal.length();
            if (position + len > length || !text.regionMatches(position, literal, 0, len)) {
                throw INVALID;
            }
            position += len;
        }

        static boolean isDigit(char c) {
            return c >= '0' && c <= '9';
        }
    }
}
