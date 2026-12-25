package android.util;

/** Host adapter for the one encoding the app uses. */
public final class Base64 {
    public static String encodeToString(byte[] bytes, int flags) { return java.util.Base64.getEncoder().encodeToString(bytes); }
}
