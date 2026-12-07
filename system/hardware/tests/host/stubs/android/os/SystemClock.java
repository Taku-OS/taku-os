package android.os;
/** Controllable time for tests. */
public class SystemClock {
    public static volatile long now = 1_000_000_000L;
    public static long elapsedRealtimeNanos() { return now; }
    public static long elapsedRealtime() { return now / 1_000_000; }
    public static void advance(long ms) { now += ms * 1_000_000; }
}
