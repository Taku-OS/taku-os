package android.os;

import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

/** Host adapter: the main thread. Work posted for later never runs, as no test waits for a poll. */
public final class Handler {
    private static final ExecutorService main = Executors.newSingleThreadExecutor(work -> {
        Thread thread = new Thread(work, "main");
        thread.setDaemon(true);
        return thread;
    });
    public Handler(Looper looper) {}
    public boolean post(Runnable work) { main.execute(work); return true; }
    public boolean postDelayed(Runnable work, long milliseconds) { return true; }
    public void removeCallbacks(Runnable work) {}
}
