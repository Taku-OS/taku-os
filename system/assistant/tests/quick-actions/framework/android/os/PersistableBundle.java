package android.os;
public final class PersistableBundle {
    private final java.util.Map<String,Boolean> values=new java.util.HashMap<>();
    public void putBoolean(String key,boolean value){values.put(key,value);}
    public boolean getBoolean(String key,boolean fallback){return values.getOrDefault(key,fallback);}
}
