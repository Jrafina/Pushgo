package com.jrafina.pushassistant.net;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Minimal dependency-free JSON parser/serializer so AI client logic runs on Android and desktop JDK tests. */
public final class JsonMini {
    private final String s;
    private int pos;

    private JsonMini(String s) { this.s = s == null ? "" : s; }

    public static Object parse(String text) {
        JsonMini p = new JsonMini(text);
        p.skipWs();
        Object v = p.readValue(0);
        p.skipWs();
        if (p.pos != p.s.length()) throw new IllegalArgumentException("JSON 尾部有多余字符");
        return v;
    }

    public static String quote(String v) {
        if (v == null) return "null";
        StringBuilder b = new StringBuilder(v.length() + 2);
        b.append('"');
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\b': b.append("\\b"); break;
                case '\f': b.append("\\f"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.append('"').toString();
    }

    public static String stringify(Object v) {
        if (v == null) return "null";
        if (v instanceof String) return quote((String) v);
        if (v instanceof Boolean || v instanceof Number) return v.toString();
        if (v instanceof Map) {
            StringBuilder b = new StringBuilder("{");
            boolean first = true;
            for (Object eObj : ((Map<?, ?>) v).entrySet()) {
                Map.Entry<?, ?> e = (Map.Entry<?, ?>) eObj;
                if (!first) b.append(',');
                first = false;
                b.append(quote(String.valueOf(e.getKey()))).append(':').append(stringify(e.getValue()));
            }
            return b.append('}').toString();
        }
        if (v instanceof List) {
            StringBuilder b = new StringBuilder("[");
            boolean first = true;
            for (Object item : (List<?>) v) {
                if (!first) b.append(',');
                first = false;
                b.append(stringify(item));
            }
            return b.append(']').toString();
        }
        return quote(String.valueOf(v));
    }

    private Object readValue(int depth) {
        if (depth > 64) throw new IllegalArgumentException("JSON 嵌套过深");
        skipWs();
        if (pos >= s.length()) throw new IllegalArgumentException("JSON 意外结束");
        char c = s.charAt(pos);
        if (c == '{') return readObject(depth + 1);
        if (c == '[') return readArray(depth + 1);
        if (c == '"') return readString();
        if (s.startsWith("true", pos)) { pos += 4; return Boolean.TRUE; }
        if (s.startsWith("false", pos)) { pos += 5; return Boolean.FALSE; }
        if (s.startsWith("null", pos)) { pos += 4; return null; }
        if (c == '-' || (c >= '0' && c <= '9')) return readNumber();
        throw new IllegalArgumentException("非法 JSON 字符: " + c + " at " + pos);
    }

    private Map<String, Object> readObject(int depth) {
        Map<String, Object> m = new LinkedHashMap<>();
        pos++;
        skipWs();
        if (pos < s.length() && s.charAt(pos) == '}') { pos++; return m; }
        while (true) {
            skipWs();
            if (pos >= s.length() || s.charAt(pos) != '"') throw new IllegalArgumentException("JSON 对象键必须是字符串");
            String key = readString();
            skipWs();
            expect(':');
            m.put(key, readValue(depth));
            skipWs();
            if (pos < s.length() && s.charAt(pos) == ',') { pos++; continue; }
            expect('}');
            return m;
        }
    }

    private List<Object> readArray(int depth) {
        List<Object> l = new ArrayList<>();
        pos++;
        skipWs();
        if (pos < s.length() && s.charAt(pos) == ']') { pos++; return l; }
        while (true) {
            l.add(readValue(depth));
            skipWs();
            if (pos < s.length() && s.charAt(pos) == ',') { pos++; continue; }
            expect(']');
            return l;
        }
    }

    private String readString() {
        expect('"');
        StringBuilder b = new StringBuilder();
        while (pos < s.length()) {
            char c = s.charAt(pos++);
            if (c == '"') return b.toString();
            if (c != '\\') { b.append(c); continue; }
            if (pos >= s.length()) break;
            char esc = s.charAt(pos++);
            switch (esc) {
                case '"': b.append('"'); break;
                case '\\': b.append('\\'); break;
                case '/': b.append('/'); break;
                case 'b': b.append('\b'); break;
                case 'f': b.append('\f'); break;
                case 'n': b.append('\n'); break;
                case 'r': b.append('\r'); break;
                case 't': b.append('\t'); break;
                case 'u':
                    if (pos + 4 > s.length()) throw new IllegalArgumentException("非法 unicode 转义");
                    b.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
                    pos += 4;
                    break;
                default: throw new IllegalArgumentException("非法转义字符 \\" + esc);
            }
        }
        throw new IllegalArgumentException("字符串未闭合");
    }

    private Number readNumber() {
        int start = pos;
        if (s.charAt(pos) == '-') pos++;
        while (pos < s.length() && Character.isDigit(s.charAt(pos))) pos++;
        boolean floating = false;
        if (pos < s.length() && s.charAt(pos) == '.') {
            floating = true; pos++;
            while (pos < s.length() && Character.isDigit(s.charAt(pos))) pos++;
        }
        if (pos < s.length() && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
            floating = true; pos++;
            if (pos < s.length() && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) pos++;
            while (pos < s.length() && Character.isDigit(s.charAt(pos))) pos++;
        }
        String num = s.substring(start, pos);
        try {
            return floating ? Double.parseDouble(num) : Long.parseLong(num);
        } catch (NumberFormatException e) {
            return Double.parseDouble(num);
        }
    }

    private void skipWs() {
        while (pos < s.length()) {
            char c = s.charAt(pos);
            if (c == ' ' || c == '\n' || c == '\r' || c == '\t') pos++;
            else break;
        }
    }

    private void expect(char c) {
        if (pos >= s.length() || s.charAt(pos) != c) throw new IllegalArgumentException("期望字符 " + c + " at " + pos);
        pos++;
    }
}
