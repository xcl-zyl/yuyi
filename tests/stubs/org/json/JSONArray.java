package org.json;

import java.util.*;

public class JSONArray {
    private final List<Object> list = new ArrayList<>();

    public JSONArray() {}
    public JSONArray(String json) throws JSONException {
        Object parsed = new MiniJsonParser(json).parseValue();
        if (!(parsed instanceof JSONArray)) throw new JSONException("Not a JSONArray");
        list.addAll(((JSONArray) parsed).list);
    }

    void putRaw(Object v) { list.add(v); }
    public JSONArray put(Object v) { list.add(v); return this; }
    public int length() { return list.size(); }
    public JSONObject getJSONObject(int i) throws JSONException {
        Object v = list.get(i);
        if (!(v instanceof JSONObject)) throw new JSONException("Not object");
        return (JSONObject) v;
    }

    public JSONObject optJSONObject(int i) {
        if (i < 0 || i >= list.size()) return null;
        Object v = list.get(i);
        return v instanceof JSONObject ? (JSONObject) v : null;
    }

    public String optString(int i, String def) {
        if (i < 0 || i >= list.size()) return def;
        Object v = list.get(i);
        return v == null ? def : String.valueOf(v);
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(',');
            Object v = list.get(i);
            if (v == null) sb.append("null");
            else if (v instanceof String) sb.append(MiniJsonParser.quote((String) v));
            else sb.append(v.toString());
        }
        return sb.append(']').toString();
    }
}
