package android.os;

public class Handler {
    private static long delay;
    public static volatile Runnable pending;
    public Handler(Looper main) {}
    public void post(Runnable action) { action.run(); }
    public void postDelayed(Runnable action, long ms) {
        assert pending == null : "previous timeout not removed";
        delay = ms;
        pending = action;
    }
    public void removeCallbacks(Runnable action) { if (pending == action) pending = null; }
    public static void fire(long expected) {
        assert pending != null && delay == expected;
        SystemClock.now += delay;
        Runnable action = pending;
        pending = null;
        action.run();
    }
}
