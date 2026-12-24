package android.provider;

import android.content.ContentResolver;

/** Host adapter: Android's global settings table in memory. */
public final class Settings {
    public static final class Global {
        public static final java.util.Map<String, String> values = new java.util.concurrent.ConcurrentHashMap<>();
        public static String getString(ContentResolver resolver, String key) { return values.get(key); }
        public static boolean putString(ContentResolver resolver, String key, String value) { values.put(key, value); return true; }
    }
}
