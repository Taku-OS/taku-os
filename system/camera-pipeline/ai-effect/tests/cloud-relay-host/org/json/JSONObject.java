// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.json;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Strict flat-object endpoint double, deliberately not a general JSON parser. */
public final class JSONObject {
    private static final Pattern MEMBER = Pattern.compile("\\s*\"([^\"\\\\]+)\"\\s*:\\s*(\"[^\"\\\\]*\"|-?[0-9]+|true|false)\\s*");
    private final Map<String, Object> values = new LinkedHashMap<>();
    public JSONObject() { }
    public JSONObject(String text) {
        text = text.trim();
        if (!text.startsWith("{") || !text.endsWith("}")) throw new IllegalArgumentException("invalid object");
        String body = text.substring(1, text.length() - 1);
        int at = 0;
        while (at < body.length()) {
            Matcher matcher = MEMBER.matcher(body); matcher.region(at, body.length());
            if (!matcher.lookingAt()) throw new IllegalArgumentException("invalid flat member");
            String value = matcher.group(2);
            Object parsed;
            if (value.charAt(0) == '"') parsed = value.substring(1, value.length() - 1);
            else if (value.equals("true") || value.equals("false")) parsed = Boolean.valueOf(value);
            else parsed = Long.valueOf(value);
            values.put(matcher.group(1), parsed); at = matcher.end();
            if (at < body.length() && body.charAt(at++) != ',') throw new IllegalArgumentException("invalid separator");
            if (at == body.length() && body.endsWith(",")) throw new IllegalArgumentException("trailing comma");
        }
    }
    public JSONObject put(String key, Object value) { values.put(key, value); return this; }
    public boolean has(String key) { return values.containsKey(key); }
    private Object get(String key) {
        if (!values.containsKey(key)) throw new IllegalArgumentException("missing field " + key);
        return values.get(key);
    }
    public String getString(String key) {
        Object value = get(key); if (!(value instanceof String)) throw new IllegalArgumentException("string required");
        return (String) value;
    }
    public long getLong(String key) {
        Object value = get(key); if (!(value instanceof Number)) throw new IllegalArgumentException("number required");
        return ((Number) value).longValue();
    }
    public int getInt(String key) { return Math.toIntExact(getLong(key)); }
    @Override public String toString() {
        StringBuilder text = new StringBuilder("{");
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            if (text.length() > 1) text.append(',');
            text.append('"').append(entry.getKey()).append("\":");
            if (entry.getValue() instanceof String) text.append('"').append(entry.getValue()).append('"');
            else text.append(entry.getValue());
        }
        return text.append('}').toString();
    }
}
