package org.agentos.notebook;

import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.UserManager;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The only decision on whether personal content may be read or written right now. Both providers, both stores, the
 * image descriptors and the cipher ask here; an unavailable system service counts as locked.
 */
public final class LibraryAccess {
    public static final String LOCKED = "DEVICE_LOCKED";
    private static final List<Runnable> LOCK_LISTENERS = new CopyOnWriteArrayList<>();
    private static final List<Runnable> WAITING = new ArrayList<>();
    private static boolean watching;

    public static final class LockedException extends IllegalStateException {
        LockedException() { super(LOCKED); }
    }

    private LibraryAccess() {}

    public static boolean readable(Context context) {
        try {
            var users = context.getSystemService(UserManager.class);
            var keyguard = context.getSystemService(KeyguardManager.class);
            return users != null && keyguard != null && users.isUserUnlocked()
                    && !keyguard.isDeviceLocked() && !keyguard.isKeyguardLocked();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    public static void require(Context context) {
        if (!readable(context)) throw new LockedException();
    }

    /** True when any cause in the chain is the lock refusal, including one SQLite or a worker has wrapped. */
    public static boolean refused(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause())
            if (cause instanceof LockedException || LOCKED.equals(cause.getMessage())) return true;
        return false;
    }

    /** Runs when the screen turns off, before the user can hand the phone to anyone else. */
    public static void onLock(Context context, Runnable clear) {
        LOCK_LISTENERS.add(clear);
        watch(context);
    }

    /** Start-up and maintenance work that needs content: now, or once after the next unlock. */
    public static void whenReadable(Context context, Runnable work) {
        synchronized (WAITING) { WAITING.add(work); }
        watch(context);
        if (readable(context)) release();
    }

    private static void release() {
        List<Runnable> ready;
        synchronized (WAITING) {
            ready = List.copyOf(WAITING);
            WAITING.clear();
        }
        for (Runnable work : ready) new Thread(work, "library-unlocked").start();
    }

    private static synchronized void watch(Context context) {
        if (watching) return;
        watching = true;
        var changes = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        changes.addAction(Intent.ACTION_USER_PRESENT);
        changes.addAction(Intent.ACTION_USER_UNLOCKED);
        context.getApplicationContext().registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context receiver, Intent change) {
                if (Intent.ACTION_SCREEN_OFF.equals(change.getAction())) LOCK_LISTENERS.forEach(Runnable::run);
                else if (readable(receiver)) release();
            }
        }, changes, Context.RECEIVER_NOT_EXPORTED);
    }
}
