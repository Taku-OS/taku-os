package android.content;

import java.io.File;

/** Host adapter: app preferences and an empty files directory. */
public final class Context {
    private final java.util.Map<String, SharedPreferences> preferences = new java.util.HashMap<>();
    public Context getApplicationContext() { return this; }
    public File getFilesDir() { return new File("/nonexistent/taku-jev-settings"); }
    public ContentResolver getContentResolver() { return null; }
    public SharedPreferences getSharedPreferences(String name, int mode) {
        return preferences.computeIfAbsent(name, key -> new org.agentos.assistant.MemoryPreferences());
    }
}
