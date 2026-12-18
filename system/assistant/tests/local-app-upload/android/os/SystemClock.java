package android.os;

/** A host clock whose sleep does not wait, so the upload's status polling runs at once. */
public final class SystemClock {
    public static long elapsedRealtime() { return System.nanoTime() / 1_000_000L; }
    public static void sleep(long ms) { }
}
