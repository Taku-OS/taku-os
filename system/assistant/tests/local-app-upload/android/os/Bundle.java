package android.os;

import java.util.HashMap;
import java.util.Map;

/** The few Bundle calls the installer upload protocol makes, backed by a map. */
public final class Bundle {
    private final Map<String, Object> values = new HashMap<>();

    public void putString(String key, String value) { values.put(key, value); }
    public void putInt(String key, int value) { values.put(key, value); }
    public void putLong(String key, long value) { values.put(key, value); }
    public void putByteArray(String key, byte[] value) { values.put(key, value.clone()); }
    public String getString(String key) { return values.get(key) instanceof String value ? value : null; }
    public String getString(String key, String fallback) { return values.get(key) instanceof String value ? value : fallback; }
}
