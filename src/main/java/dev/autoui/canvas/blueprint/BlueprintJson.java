package dev.autoui.canvas.blueprint;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/** Strict, depth-limited reader for untrusted clipboard and packet input. */
final class BlueprintJson {
    static final int MAX_DEPTH = 32;
    private static final int MAX_VALUES = 262_144;
    private static final int MAX_NUMBER_LENGTH = 64;

    private BlueprintJson() {}

    static final class JsonSyntaxException extends IllegalArgumentException {
        JsonSyntaxException(String message) {
            super(message);
        }
    }

    static final class Budget {
        private int remaining = MAX_VALUES;

        void value(int depth) {
            if (depth > MAX_DEPTH) throw new JsonSyntaxException("JSON nesting depth exceeds " + MAX_DEPTH);
            if (--remaining < 0) throw new JsonSyntaxException("JSON value count exceeds limit");
        }
    }

    static Object parse(String json) {
        return new StrictParser(json).parseRoot();
    }

    static BigDecimal exactNumber(String token) {
        if (token.length() > MAX_NUMBER_LENGTH) throw new JsonSyntaxException("JSON number exceeds length limit");
        try {
            var number = new BigDecimal(token);
            if (Math.abs((long) number.scale()) > MAX_NUMBER_LENGTH) {
                throw new JsonSyntaxException("JSON number exponent exceeds limit");
            }
            return number;
        } catch (NumberFormatException ex) {
            throw new JsonSyntaxException("Invalid number in JSON");
        }
    }

    private static final class StrictParser {
        private final String src;
        private final Budget budget = new Budget();
        private int pos;

        StrictParser(String src) {
            this.src = src;
        }

        Object parseRoot() {
            skipWhitespace();
            Object value = parseValue(0);
            skipWhitespace();
            if (pos != src.length()) {
                throw new JsonSyntaxException("Trailing content at index " + pos);
            }
            return value;
        }

        private Object parseValue(int depth) {
            budget.value(depth);
            skipWhitespace();
            if (pos >= src.length()) throw new JsonSyntaxException("Unexpected end of JSON");
            char c = src.charAt(pos);
            return switch (c) {
                case '{' -> parseObject(depth + 1);
                case '[' -> parseArray(depth + 1);
                case '"' -> parseString();
                case 't' -> parseLiteral("true", Boolean.TRUE);
                case 'f' -> parseLiteral("false", Boolean.FALSE);
                case 'n' -> parseLiteral("null", null);
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) yield parseNumber();
                    throw new JsonSyntaxException("Unexpected character '" + c + "' at index " + pos);
                }
            };
        }

        private Map<String, Object> parseObject(int depth) {
            expect('{');
            var map = new LinkedHashMap<String, Object>();
            skipWhitespace();
            if (peek('}')) {
                pos++;
                return map;
            }
            while (true) {
                skipWhitespace();
                if (!peek('"')) throw new JsonSyntaxException("Expected string key at index " + pos);
                String key = parseString();
                skipWhitespace();
                expect(':');
                if (map.containsKey(key)) throw new JsonSyntaxException("Duplicate object key at index " + pos);
                Object value = parseValue(depth);
                map.put(key, value);
                skipWhitespace();
                if (peek(',')) {
                    pos++;
                } else if (peek('}')) {
                    pos++;
                    return map;
                } else {
                    throw new JsonSyntaxException("Expected ',' or '}' at index " + pos);
                }
            }
        }

        private ArrayList<Object> parseArray(int depth) {
            expect('[');
            var list = new ArrayList<Object>();
            skipWhitespace();
            if (peek(']')) {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue(depth));
                skipWhitespace();
                if (peek(',')) {
                    pos++;
                } else if (peek(']')) {
                    pos++;
                    return list;
                } else {
                    throw new JsonSyntaxException("Expected ',' or ']' at index " + pos);
                }
            }
        }

        private String parseString() {
            expect('"');
            var sb = new StringBuilder();
            while (pos < src.length()) {
                char c = src.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c < 0x20) {
                    throw new JsonSyntaxException("Unescaped control character in string at index " + (pos - 1));
                }
                if (c == '\\') {
                    if (pos >= src.length()) throw new JsonSyntaxException("Unterminated escape sequence");
                    char esc = src.charAt(pos++);
                    switch (esc) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case '/' -> sb.append('/');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > src.length()) throw new JsonSyntaxException("Truncated unicode escape");
                            int code = 0;
                            for (int i = 0; i < 4; i++) {
                                char hex = src.charAt(pos++);
                                int value = isDigit(hex) ? hex - '0' : hex >= 'a' && hex <= 'f' ? hex - 'a' + 10
                                        : hex >= 'A' && hex <= 'F' ? hex - 'A' + 10 : -1;
                                if (value < 0) throw new JsonSyntaxException("Invalid unicode escape at index " + (pos - 1));
                                code = (code << 4) | value;
                            }
                            sb.append((char) code);
                        }
                        default -> throw new JsonSyntaxException("Invalid escape '\\" + esc + "'");
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new JsonSyntaxException("Unterminated string literal");
        }

        private BigDecimal parseNumber() {
            int start = pos;
            if (peek('-')) pos++;
            if (pos >= src.length()) throw new JsonSyntaxException("Invalid number at index " + start);
            char first = src.charAt(pos);
            if (first == '0') {
                pos++;
                if (pos < src.length() && isDigit(src.charAt(pos))) {
                    throw new JsonSyntaxException("Leading zero in number at index " + start);
                }
            } else if (first >= '1' && first <= '9') {
                while (pos < src.length() && isDigit(src.charAt(pos))) pos++;
            } else {
                throw new JsonSyntaxException("Invalid number at index " + start);
            }
            if (pos < src.length() && src.charAt(pos) == '.') {
                pos++;
                if (pos >= src.length() || !isDigit(src.charAt(pos))) {
                    throw new JsonSyntaxException("Missing fractional digits at index " + pos);
                }
                while (pos < src.length() && isDigit(src.charAt(pos))) pos++;
            }
            if (pos < src.length() && (src.charAt(pos) == 'e' || src.charAt(pos) == 'E')) {
                pos++;
                if (pos < src.length() && (src.charAt(pos) == '+' || src.charAt(pos) == '-')) pos++;
                if (pos >= src.length() || !isDigit(src.charAt(pos))) {
                    throw new JsonSyntaxException("Missing exponent digits at index " + pos);
                }
                while (pos < src.length() && isDigit(src.charAt(pos))) pos++;
            }
            return exactNumber(src.substring(start, pos));
        }

        private Object parseLiteral(String literal, Object value) {
            if (!src.startsWith(literal, pos)) {
                throw new JsonSyntaxException("Unexpected token at index " + pos);
            }
            pos += literal.length();
            return value;
        }

        private void skipWhitespace() {
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') pos++;
                else break;
            }
        }

        private boolean peek(char expected) {
            return pos < src.length() && src.charAt(pos) == expected;
        }

        private void expect(char expected) {
            if (pos >= src.length() || src.charAt(pos) != expected) {
                throw new JsonSyntaxException("Expected '" + expected + "' at index " + pos);
            }
            pos++;
        }

        private static boolean isDigit(char c) {
            return c >= '0' && c <= '9';
        }
    }
}
