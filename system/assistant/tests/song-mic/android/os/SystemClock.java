package android.os;
public class SystemClock {
    public static volatile long now;
    public static long elapsedRealtime() { return now; }
}
