package org.agentos.assistant;

import android.app.KeyguardManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Binder;
import android.os.FileObserver;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;
import org.agentos.lab.WorkspaceAccess;

/** Single observer per user. Only active sessions need periodic durability checkpoints. */
public final class AppBudgetService extends Service {
    private static final String TAG = "TakuAppBudget";
    private final HandlerThread worker = new HandlerThread("app-usage-reminders");
    private Handler handler;
    private Object listener;
    private boolean recover = true;
    private volatile int lastStart;

    static void start(Context context) {
        context.startService(new Intent(context, AppBudgetService.class));
    }

    public static final class Restore extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) { start(context); }
    }

    // TaskStackListener is platform-only. Use its AIDL binder as a change signal, never decode
    // task parcels or depend on transaction numbers. Re-read authoritative default-display state.
    private static final String LISTENER = "android.app.ITaskStackListener";
    private final Binder changes = new Binder() {
        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code < FIRST_CALL_TRANSACTION || code > LAST_CALL_TRANSACTION)
                return super.onTransact(code, data, reply, flags);
            data.enforceInterface(LISTENER);
            if (!handler.hasCallbacks(refresh)) handler.postDelayed(refresh, 60);
            return true;
        }
    };

    private void observe(boolean enable) throws Exception {
        Class<?> type = Class.forName(LISTENER);
        Object service = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
        Object callback = enable ? Class.forName(LISTENER + "$Stub").getMethod("asInterface", IBinder.class)
                .invoke(null, changes) : listener;
        Class.forName("android.app.IActivityTaskManager").getMethod(
                enable ? "registerTaskStackListener" : "unregisterTaskStackListener", type).invoke(service, callback);
        listener = enable ? callback : null;
    }

    // The broker atomically replaces the file. Watching the old inode would miss later edits.
    private final FileObserver policyChanges = new FileObserver(WorkspaceAccess.POLICY_FILE.getParentFile(),
            FileObserver.MOVED_TO | FileObserver.CLOSE_WRITE | FileObserver.DELETE | FileObserver.MOVED_FROM) {
        @Override public void onEvent(int event, String name) {
            if (WorkspaceAccess.FILE_NAME.equals(name)) handler.post(refresh);
        }
    };

    private final Runnable deadline = this::update;
    private final Runnable refresh = this::update;

    private void update() {
        int start = lastStart;
        handler.removeCallbacks(deadline);
        try {
            long delay = ContentBudgetManager.refresh(this, recover, false);
            recover = false;
            if (delay < 0) { stopSelfResult(start); return; }
            if (listener == null) {
                try { observe(true); handler.post(refresh); }
                catch (Exception unavailable) {
                    Log.w(TAG, "Task listener unavailable", unavailable);
                    delay = Math.min(delay, 5_000);
                }
            }
            if (delay < Long.MAX_VALUE) handler.postDelayed(deadline, Math.max(1, delay));
        } catch (Exception unavailable) {
            Log.w(TAG, "Cannot refresh app budgets", unavailable);
            recover = true;
            handler.postDelayed(deadline, 10_000);
        }
    }

    // A screen-on broadcast may precede dismissal of the keyguard, without a task switch.
    private final KeyguardManager.KeyguardLockedStateListener keyguard = locked -> update();
    private boolean watchingKeyguard;
    private final BroadcastReceiver state = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SHUTDOWN.equals(intent.getAction())) {
                try { ContentBudgetManager.refresh(context, false, true); }
                catch (Exception failure) { Log.w(TAG, "Cannot close usage session", failure); }
            } else {
                update();
                if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())
                        || Intent.ACTION_USER_PRESENT.equals(intent.getAction())) handler.postDelayed(refresh, 750);
            }
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        worker.start();
        handler = new Handler(worker.getLooper());
        if (android.os.Process.myUid() == android.os.Process.SYSTEM_UID) policyChanges.startWatching();
        IntentFilter filter = new IntentFilter();
        for (String action : new String[]{Intent.ACTION_SCREEN_OFF, Intent.ACTION_SCREEN_ON,
                Intent.ACTION_USER_PRESENT, Intent.ACTION_USER_FOREGROUND, Intent.ACTION_USER_BACKGROUND,
                Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_SHUTDOWN}) {
            filter.addAction(action);
        }
        registerReceiver(state, filter, null, handler, RECEIVER_NOT_EXPORTED);
        try {
            getSystemService(KeyguardManager.class).addKeyguardLockedStateListener(handler::post, keyguard);
            watchingKeyguard = true;
        } catch (SecurityException denied) {
            Log.i(TAG, "Using screen and user-present broadcasts for unlock");
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        lastStart = startId;
        handler.post(refresh);
        return START_STICKY;
    }

    @Override public void onDestroy() {
        if (watchingKeyguard)
            getSystemService(KeyguardManager.class).removeKeyguardLockedStateListener(keyguard);
        policyChanges.stopWatching();
        unregisterReceiver(state);
        handler.removeCallbacksAndMessages(null);
        handler.post(() -> {
            try { if (listener != null) observe(false); }
            catch (Exception failure) { Log.w(TAG, "Cannot unregister task listener", failure); }
            worker.quit();
        });
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
