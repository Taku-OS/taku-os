package android.content;

import java.io.File;

/** Host adapter: app preferences and a files directory that a test may fill. */
public final class Context {
    private final java.util.Map<String, SharedPreferences> preferences = new java.util.concurrent.ConcurrentHashMap<>();
    private final File files;
    public Context() { this(new File("/nonexistent/taku-jev-settings")); }
    public Context(File files) { this.files = files; }
    public Context getApplicationContext() { return this; }
    public File getFilesDir() { return files; }
    public ContentResolver getContentResolver() { return null; }
    public SharedPreferences getSharedPreferences(String name, int mode) {
        return preferences.computeIfAbsent(name, key -> new org.agentos.assistant.MemoryPreferences());
    }
}
