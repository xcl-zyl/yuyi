package org.json;

import java.util.*;

public class JSONException extends Exception {
    public JSONException(String msg) { super(msg); }
}

class MiniJsonParser {
    private final String s;
    private int pos = 0;

    MiniJsonParser(String s) { this.s = s == null ? "" : s; }

    Object parseValue() throws JSONException {
        skipWs();
        if (pos >= s.length()) throw new JSONException("Unexpected EOF");
        char c = s.charAt(pos);
        if (c == '{') return parseObject();
        if (c == '[') return parseArray();
        if (c == '"') return parseString();
        if (c == 't') { expect("true"); return Boolean.TRUE; }
        if (c == 'f') { expect("false"); return Boolean.FALSE; }
        if (c == 'n') { expect("null"); return null; }
        return parseNumber();
    }

    JSONObject parseObject() throws JSONException {
        JSONObject obj = new JSONObject();
        pos++; // '{'
        skipWs();
        if (pos < s.length() && s.charAt(pos) == '}') { pos++; return obj; }
        while (true) {
            skipWs();
            String key = parseString();
            skipWs();
            if (pos >= s.length() || s.charAt(pos) != ':') throw new JSONException("Expected ':'");
            pos++;
            Object val = parseValue();
            obj.putRaw(key, val);
            skipWs();
            if (pos >= s.length()) throw new JSONException("Unterminated object");
            char c = s.charAt(pos++);
            if (c == '}') break;
            if (c != ',') throw new JSONException("Expected ',' or '}'");
        }
        return obj;
    }

    JSONArray parseArray() throws JSONException {
        JSONArray arr = new JSONArray();
        pos++; // '['
        skipWs();
        if (pos < s.length() && s.charAt(pos) == ']') { pos++; return arr; }
        while (true) {
            arr.putRaw(parseValue());
            skipWs();
            if (pos >= s.length()) throw new JSONException("Unterminated array");
            char c = s.charAt(pos++);
            if (c == ']') break;
            if (c != ',') throw new JSONException("Expected ',' or ']'");
        }
        return arr;
    }

    String parseString() throws JSONException {
        if (s.charAt(pos) != '"') throw new JSONException("Expected '\"'");
        pos++;
        StringBuilder sb = new StringBuilder();
        while (pos < s.length()) {
            char c = s.charAt(pos++);
            if (c == '"') return sb.toString();
            if (c == '\\') {
                char e = s.charAt(pos++);
                if (e == '"' || e == '\\' || e == '/') sb.append(e);
                else if (e == 'n') sb.append('\n');
                else if (e == 'r') sb.append('\r');
                else if (e == 't') sb.append('\t');
                else if (e == 'u') {
                    String hex = s.substring(pos, pos + 4);
                    pos += 4;
                    sb.append((char) Integer.parseInt(hex, 16));
                } else sb.append(e);
            } else {
                sb.append(c);
            }
        }
        throw new JSONException("Unterminated string");
    }

    Number parseNumber() throws JSONException {
        int start = pos;
        while (pos < s.length()) {
            char c = s.charAt(pos);
            if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') pos++;
            else break;
        }
        String num = s.substring(start, pos);
        if (num.contains(".") || num.contains("e") || num.contains("E")) return Double.parseDouble(num);
        return Long.parseLong(num);
    }

    void expect(String lit) throws JSONException {
        if (!s.startsWith(lit, pos)) throw new JSONException("Expected " + lit);
        pos += lit.length();
    }

    void skipWs() {
        while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++;
    }

    static String quote(String str) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < str.length(); i++) {
            char c = str.charAt(i);
            if (c == '"') sb.append("\\\"");
            else if (c == '\\') sb.append("\\\\");
            else if (c == '\n') sb.append("\\n");
            else if (c == '\r') sb.append("\\r");
            else if (c == '\t') sb.append("\\t");
            else sb.append(c);
        }
        return sb.append('"').toString();
    }
}
