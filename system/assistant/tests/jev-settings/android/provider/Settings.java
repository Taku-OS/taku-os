package android.provider;

import android.content.ContentResolver;

/** Host adapter: Android's settings tables in memory. */
public final class Settings {
    public static final class Global {
        public static final java.util.Map<String, String> values = new java.util.concurrent.ConcurrentHashMap<>();
        /** How often a value was read. */
        public static final java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
        public static String getString(ContentResolver resolver, String key) { reads.incrementAndGet(); return values.get(key); }
        public static boolean putString(ContentResolver resolver, String key, String value) { values.put(key, value); return true; }
    }
    public static final class Secure {
        private static final java.util.Map<String, Integer> values = new java.util.concurrent.ConcurrentHashMap<>();
        public static int getInt(ContentResolver resolver, String key, int fallback) { return values.getOrDefault(key, fallback); }
        public static boolean putInt(ContentResolver resolver, String key, int value) { values.put(key, value); return true; }
    }
}
