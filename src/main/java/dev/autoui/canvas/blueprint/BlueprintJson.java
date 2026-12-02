package dev.autoui.canvas.blueprint;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * JSON parsing and serialization facade for {@link WorkflowBlueprint}.
 * Uses NeoForge's built-in Gson when available on the runtime classpath and falls back to a
 * strict RFC-8259 pure-Java implementation in standalone unit-test environments without Gson.
 */
final class BlueprintJson {
    private static final int MAX_DEPTH = 32;
    private static final boolean GSON_AVAILABLE = detectGson();

    private BlueprintJson() {}

    static final class JsonSyntaxException extends RuntimeException {
        JsonSyntaxException(String message) {
            super(message);
        }
    }

    static Object parse(String json) {
        return GSON_AVAILABLE ? GsonBlueprintBackend.parse(json) : new StrictParser(json).parseRoot();
    }

    static String stringify(Map<String, Object> root, boolean pretty) {
        if (GSON_AVAILABLE) {
            return GsonBlueprintBackend.stringify(root, pretty);
        }
        var sb = new StringBuilder(256);
        writeValue(sb, root, pretty, 0);
        return sb.toString();
    }

    private static boolean detectGson() {
        try {
            Class.forName("com.google.gson.JsonParser", false, BlueprintJson.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError ignored) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private static void writeValue(StringBuilder sb, Object value, boolean pretty, int depth) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof Boolean b) {
            sb.append(b ? "true" : "false");
        } else if (value instanceof Integer i) {
            sb.append(i.intValue());
        } else if (value instanceof Long l) {
            sb.append(l.longValue());
        } else if (value instanceof Double d) {
            if (!Double.isFinite(d)) throw new IllegalArgumentException("Non-finite JSON number");
            sb.append(d.doubleValue());
        } else if (value instanceof Number n) {
            sb.append(n);
        } else if (value instanceof String s) {
            writeString(sb, s);
        } else if (value instanceof Map<?, ?> map) {
            writeObject(sb, (Map<String, Object>) map, pretty, depth);
        } else if (value instanceof List<?> list) {
            writeArray(sb, list, pretty, depth);
        } else {
            throw new IllegalArgumentException("Unsupported JSON value: " + value.getClass());
        }
    }

    private static void writeObject(StringBuilder sb, Map<String, Object> map, boolean pretty, int depth) {
        if (map.isEmpty()) {
            sb.append("{}");
            return;
        }
        sb.append('{');
        boolean first = true;
        for (var entry : map.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            if (pretty) {
                sb.append('\n');
                indent(sb, depth + 1);
            }
            writeString(sb, entry.getKey());
            sb.append(pretty ? ": " : ":");
            writeValue(sb, entry.getValue(), pretty, depth + 1);
        }
        if (pretty) {
            sb.append('\n');
            indent(sb, depth);
        }
        sb.append('}');
    }

    private static void writeArray(StringBuilder sb, List<?> list, boolean pretty, int depth) {
        if (list.isEmpty()) {
            sb.append("[]");
            return;
        }
        sb.append('[');
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(',');
            if (pretty) {
                sb.append('\n');
                indent(sb, depth + 1);
            }
            writeValue(sb, list.get(i), pretty, depth + 1);
        }
        if (pretty) {
            sb.append('\n');
            indent(sb, depth);
        }
        sb.append(']');
    }

    private static void indent(StringBuilder sb, int depth) {
        for (int i = 0; i < depth; i++) sb.append("  ");
    }

    private static void writeString(StringBuilder sb, String value) {
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    private static final class StrictParser {
        private final String src;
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
            if (depth > MAX_DEPTH) {
                throw new JsonSyntaxException("JSON nesting depth exceeds " + MAX_DEPTH);
            }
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

        private List<Object> parseArray(int depth) {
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
                            String hex = src.substring(pos, pos + 4);
                            try {
                                sb.append((char) Integer.parseInt(hex, 16));
                            } catch (NumberFormatException ex) {
                                throw new JsonSyntaxException("Invalid unicode escape: \\u" + hex);
                            }
                            pos += 4;
                        }
                        default -> throw new JsonSyntaxException("Invalid escape '\\" + esc + "'");
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new JsonSyntaxException("Unterminated string literal");
        }

        private Double parseNumber() {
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
            String token = src.substring(start, pos);
            try {
                double val = Double.parseDouble(token);
                if (!Double.isFinite(val)) {
                    throw new JsonSyntaxException("Non-finite number: " + token);
                }
                return val;
            } catch (NumberFormatException ex) {
                throw new JsonSyntaxException("Invalid number: " + token);
            }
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
