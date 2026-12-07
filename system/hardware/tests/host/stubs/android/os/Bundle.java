package android.os;
public class Bundle {
    private final java.util.Map<String, Object> data = new java.util.HashMap<>();
    public void putString(String k, String v) { data.put(k, v); }
    public String getString(String k) { return (String) data.get(k); }
    public String getString(String k, String d) { return (String) data.getOrDefault(k, d); }
    public void putBinder(String k, IBinder v) { data.put(k, v); }
    public IBinder getBinder(String k) { return (IBinder) data.get(k); }
    public void putParcelable(String k, Object v) { data.put(k, v); }
    public <T> T getParcelable(String k, Class<T> c) { return c.cast(data.get(k)); }
}
