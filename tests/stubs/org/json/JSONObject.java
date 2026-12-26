package org.json;

import java.util.*;

public class JSONObject {
    private final Map<String, Object> map = new LinkedHashMap<>();

    public JSONObject() {}

    public JSONObject(String json) throws JSONException {
        Object parsed = new MiniJsonParser(json).parseValue();
        if (!(parsed instanceof JSONObject)) throw new JSONException("Not a JSONObject");
        map.putAll(((JSONObject) parsed).map);
    }

    void putRaw(String k, Object v) { map.put(k, v); }

    public JSONObject put(String k, Object v) throws JSONException { map.put(k, v); return this; }
    public JSONObject put(String k, boolean v) throws JSONException { map.put(k, v); return this; }
    public JSONObject put(String k, int v) throws JSONException { map.put(k, v); return this; }
    public JSONObject put(String k, long v) throws JSONException { map.put(k, v); return this; }
    public JSONObject put(String k, double v) throws JSONException { map.put(k, v); return this; }
    public boolean has(String k) { return map.containsKey(k); }

    public String getString(String k) throws JSONException {
        Object v = map.get(k);
        if (v == null) throw new JSONException("Missing key: " + k);
        return String.valueOf(v);
    }

    public String optString(String k, String def) {
        Object v = map.get(k);
        return v == null ? def : String.valueOf(v);
    }

    public String optString(String k) { return optString(k, ""); }

    public boolean optBoolean(String k, boolean def) {
        Object v = map.get(k);
        return v instanceof Boolean ? (Boolean) v : def;
    }

    public int optInt(String k, int def) {
        Object v = map.get(k);
        return v instanceof Number ? ((Number) v).intValue() : def;
    }

    public long optLong(String k, long def) {
        Object v = map.get(k);
        return v instanceof Number ? ((Number) v).longValue() : def;
    }

    public double optDouble(String k, double def) {
        Object v = map.get(k);
        return v instanceof Number ? ((Number) v).doubleValue() : def;
    }

    public JSONObject optJSONObject(String k) {
        Object v = map.get(k);
        return v instanceof JSONObject ? (JSONObject) v : null;
    }

    public JSONArray optJSONArray(String k) {
        Object v = map.get(k);
        return v instanceof JSONArray ? (JSONArray) v : null;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append(MiniJsonParser.quote(e.getKey())).append(':');
            Object v = e.getValue();
            if (v == null) sb.append("null");
            else if (v instanceof String) sb.append(MiniJsonParser.quote((String) v));
            else sb.append(v.toString());
        }
        return sb.append('}').toString();
    }
}
