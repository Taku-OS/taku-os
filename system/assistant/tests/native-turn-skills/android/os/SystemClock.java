package android.os;

/** Monotonic host clock; native skill tests do not exercise Android uptime. */
public final class SystemClock {
    public static long elapsedRealtime() { return System.nanoTime() / 1_000_000L; }
}
