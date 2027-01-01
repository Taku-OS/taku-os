package org.agentos.notebook;

import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.UserManager;
import android.util.Log;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * The only decision on whether personal content may be read or written right now. Both providers, both stores, the
 * image descriptors and the cipher ask here; an unavailable system service counts as locked.
 */
public final class LibraryAccess {
    public static final String LOCKED = "DEVICE_LOCKED";
    private static final CopyOnWriteArrayList<Runnable> LOCK_LISTENERS = new CopyOnWriteArrayList<>();
    private record Waiting(Executor queue, Runnable work) {}
    private static final List<Waiting> WAITING = new ArrayList<>();
    /** For work that owns no queue. Work that does goes back to it, so it cannot overtake or overlap its own kind. */
    private static final Executor OWN_THREAD = work -> new Thread(work, "library-unlocked").start();
    private static final String TAG = "LibraryAccess";
    private static boolean watching;
    private static final AtomicLong LOCKS = new AtomicLong();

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
        requireReadable(() -> readable(context));
    }

    static void requireReadable(BooleanSupplier readable) {
        if (!readable.getAsBoolean()) throw new LockedException();
    }

    /** True when any cause in the chain is the lock refusal, including one SQLite or a worker has wrapped. */
    public static boolean refused(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause())
            if (cause instanceof LockedException || LOCKED.equals(cause.getMessage())) return true;
        return false;
    }

    /** What a log or a reply may say about a failure: our own stable code, otherwise only its type, never its message. */
    public static String code(Throwable failure) {
        if (refused(failure)) return LOCKED;
        String reason = failure.getMessage();
        return reason != null && reason.matches("[A-Z]+(_[A-Z0-9]+)+") ? reason : failure.getClass().getSimpleName();
    }

    /**
     * What a caller may be told. Plain argument, state and I/O errors without a cause are written by this app; anything
     * else, a database or JSON error above all, may quote content.
     */
    public static String reason(Exception failure) {
        Class<?> type = failure.getClass();
        boolean ours = type == IllegalArgumentException.class || type == IllegalStateException.class
                || type == SecurityException.class || type == java.io.IOException.class;
        return ours && failure.getCause() == null && failure.getMessage() != null ? failure.getMessage() : code(failure);
    }

    /**
     * Background work has no caller to answer, so nothing it throws may end the process. What failed only because the
     * phone or its hardware key was unavailable runs again after the next unlock, on the queue it came from. It runs
     * from its beginning, so a step that has an effect outside the library is an attempt of its own.
     */
    public static void attempt(Context context, Runnable work) { attempt(context, OWN_THREAD, work); }

    public static void attempt(Context context, Executor queue, Runnable work) {
        try {
            work.run();
        } catch (RuntimeException failure) {
            String code = code(failure);
            Log.w(TAG, "Library work stopped: " + code);
            if (LOCKED.equals(code)) whenReadable(context, queue, work);
            else if (LibraryCipher.KEY_UNAVAILABLE.equals(code)) afterUnlock(context, queue, work);
        }
    }

    /** Runs when the screen turns off, before the user can hand the phone to anyone else. */
    public static void onLock(Context context, Runnable clear) {
        LOCK_LISTENERS.addIfAbsent(clear);
        watch(context);
    }

    /** Changes with every lock, for what must not outlast one even if the phone is unlocked again by the time it is asked. */
    public static long locks() { return LOCKS.get(); }

    /** Start-up and maintenance work that needs content: now, or once after the next unlock. */
    public static void whenReadable(Context context, Runnable work) { whenReadable(context, OWN_THREAD, work); }

    public static void whenReadable(Context context, Executor queue, Runnable work) {
        afterUnlock(context, queue, work);
        if (readable(context)) release(context);
    }

    /** Only after the next unlock, for work that has just failed on a phone that already looks unlocked. */
    static void afterUnlock(Context context, Executor queue, Runnable work) {
        synchronized (WAITING) { WAITING.add(new Waiting(queue, work)); }
        watch(context);
    }

    private static void release(Context context) {
        List<Waiting> ready;
        synchronized (WAITING) {
            ready = List.copyOf(WAITING);
            WAITING.clear();
        }
        for (Waiting next : ready) next.queue.execute(() -> attempt(context, next.queue, next.work));
    }

    private static synchronized void watch(Context context) {
        if (watching) return;
        watching = true;
        var changes = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        changes.addAction(Intent.ACTION_USER_PRESENT);
        changes.addAction(Intent.ACTION_USER_UNLOCKED);
        Context app = context.getApplicationContext();
        app.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context receiver, Intent change) {
                if (Intent.ACTION_SCREEN_OFF.equals(change.getAction())) locked();
                else if (readable(receiver)) release(app);
            }
        }, changes, Context.RECEIVER_NOT_EXPORTED);
    }

    /** One listener that fails must not keep the others from clearing what they hold. */
    private static void locked() {
        LOCKS.incrementAndGet();
        for (Runnable clear : LOCK_LISTENERS) {
            try {
                clear.run();
            } catch (RuntimeException failure) {
                Log.w(TAG, "Lock clean-up failed: " + code(failure));
            }
        }
    }
}
