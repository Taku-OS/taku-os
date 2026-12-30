package android.os;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** A provider's reply, its {@code result} string, or what goes with a call. */
public final class Bundle {
    private final Map<String, Object> values = new LinkedHashMap<>();

    public Bundle() {}

    public Bundle(String result) {
        values.put("result", result);
    }

    public String getString(String key) { return (String) values.get(key); }
    public Bundle getBundle(String key) { return (Bundle) values.get(key); }
    public ParcelFileDescriptor getFile(String key) { return (ParcelFileDescriptor) values.get(key); }
    public Set<String> keySet() { return values.keySet(); }
    public void putBundle(String key, Bundle value) { values.put(key, value); }
    public void putParcelable(String key, ParcelFileDescriptor value) { values.put(key, value); }
}
