package org.agentos.assistant;

import android.app.ActivityManager;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.UserManager;
import android.provider.Settings;
import android.view.Display;
import java.time.ZoneId;
import java.util.Iterator;
import org.agentos.lab.AppBudgetStore;
import org.agentos.lab.AppUsageProbe;
import org.agentos.lab.ContentSignals;
import org.agentos.lab.ContentWellbeingPolicy;
import org.json.JSONObject;

/** Provider calls and observer events share one lock, including cancellation and notification. */
public final class ContentBudgetManager {
    // True only after this process has reconciled the last persisted session.
    private static boolean observing;
    private static AppBudgetStore store(Context context) { return new AppBudgetStore(context.getFilesDir()); }

    public static synchronized JSONObject execute(Context context, JSONObject in) throws Exception {
        String action = in.getString("action"), mode = in.optString("permissionMode", "readOnly");
        boolean confirmed = Boolean.TRUE.equals(in.opt("confirmed"));
        String pkg = ContentSignals.usagePackage(in);
        UserManager users = context.getSystemService(UserManager.class);
        if (!users.isUserForeground()) throw new SecurityException("USAGE_CURRENT_USER_ONLY");
        if (!users.isUserUnlocked()) throw new IllegalStateException("USAGE_USER_LOCKED");
        AppBudgetStore store = store(context);
        if ("evaluate".equals(action)) return evaluate(context, store.snapshot(), pkg);
        ContentWellbeingPolicy.gate(mode, confirmed);
        if ("set_budget".equals(action)) {
            try { context.getPackageManager().getPackageInfo(pkg, 0); }
            catch (PackageManager.NameNotFoundException missing) {
                throw new IllegalArgumentException("APP_NOT_INSTALLED");
            }
        }
        JSONObject result = store.change(in, mode, confirmed, System.currentTimeMillis());
        AppBudgetNotification.cancel(context, pkg);
        AppBudgetService.start(context);
        return result;
    }

    private static boolean interactive(Context context) {
        Display display = context.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        return display != null && display.getState() == Display.STATE_ON
                && context.getSystemService(UserManager.class).isUserForeground()
                && context.getSystemService(PowerManager.class).isInteractive()
                && !context.getSystemService(KeyguardManager.class).isKeyguardLocked();
    }

    private static String foreground(Context context) throws Exception {
        if (!interactive(context)) return null;
        int user = context.getApplicationInfo().uid / 100000;
        for (var task : context.getSystemService(ActivityManager.class).getRunningTasks(100)) {
            var type = task.getClass();
            if (type.getField("displayId").getInt(task) != Display.DEFAULT_DISPLAY
                    || !task.isVisible() || task.topActivity == null
                    || (int) type.getMethod("getWindowingMode").invoke(task) == 2) continue; // Pinned (PiP)
            return type.getField("userId").getInt(task) == user ? task.topActivity.getPackageName() : null;
        }
        return null;
    }

    private static AppBudgetClock advance(Context context, AppBudgetStore.Snapshot snapshot,
            long now, ZoneId zone, boolean recover, boolean close) throws Exception {
        JSONObject saved = snapshot.clock();
        String top = close ? null : foreground(context);
        int boot = Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT);
        long until = now;
        String previous = saved.optString("active");
        if (recover && !previous.isEmpty() && boot == saved.optInt("boot", -1)) {
            long start = saved.getLong("wall");
            until = AppUsageProbe.continuousUntil(context, previous, start, now, previous.equals(top));
        }
        AppBudgetClock clock = new AppBudgetClock(snapshot.rules(), saved, now, zone);
        clock.advance(now, SystemClock.elapsedRealtime(), boot, top, until);
        return clock;
    }

    // A read projects the live interval onto a detached snapshot. It never posts or checkpoints.
    private static JSONObject evaluate(Context context, AppBudgetStore.Snapshot snapshot, String pkg) throws Exception {
        JSONObject row = snapshot.rules().optJSONObject(pkg);
        if (row == null) throw new IllegalArgumentException("BUDGET_NOT_FOUND");
        long now = System.currentTimeMillis();
        ZoneId zone = ZoneId.systemDefault();
        AppBudgetClock clock = advance(context, snapshot, now, zone, !observing, false);
        long from = Math.min(now - 1, clock.midnight);
        JSONObject usage = new JSONObject().put("packageName", pkg).put("from", from).put("to", now)
                .put("observedAt", now).put("userId", context.getApplicationInfo().uid / 100000)
                .put("foregroundMs", clock.used(pkg)).put("sessionMs", clock.session(pkg))
                .put("coverage", "lower_bound").put("source", "android.app.ActivityManager")
                .put("scope", "Observed foreground time on the unlocked default display since monitoring began.");
        return ContentWellbeingPolicy.evaluate(row, usage, now).put("timeZone", zone.getId())
                .put("from", from).put("to", now).put("monitoringSince", clock.since(pkg))
                .put("remindedToday", clock.sent(pkg))
                .put("systemSuspended", context.getPackageManager().isPackageSuspended(pkg));
    }

    /** Returns the next deadline delay, Long.MAX_VALUE while idle, or -1 after the last removal. */
    static synchronized long refresh(Context context, boolean recover, boolean close) throws Exception {
        if (!context.getSystemService(UserManager.class).isUserUnlocked()) return -1;
        AppBudgetStore store = store(context);
        var snapshot = store.snapshot();
        if (snapshot.rules().length() == 0) {
            observing = false;
            return -1;
        }
        JSONObject saved = snapshot.clock();
        String previous = saved.optString("active");
        String day = saved.optString("day");
        long checkpoint = saved.optLong("elapsed");
        long now = System.currentTimeMillis();
        long started = SystemClock.elapsedRealtime();
        AppBudgetClock clock = advance(context, snapshot, now, ZoneId.systemDefault(), recover, close);
        if (!previous.equals(saved.optString("active")) || !clock.day.equals(day) || recover
                || !previous.isEmpty() && saved.getLong("elapsed") - checkpoint >= 60_000) {
            store.checkpoint(snapshot);
        }
        observing = !close;
        long delay = clock.delay(now);
        if (!close && interactive(context)) {
            for (Iterator<String> it = snapshot.rules().keys(); it.hasNext();) {
                String pkg = it.next();
                if (!clock.due(pkg)) continue;
                int minutes = snapshot.rules().getJSONObject(pkg).getInt("dailyLimitMinutes");
                if (AppBudgetNotification.post(context, pkg, clock.day, minutes)) {
                    clock.markSent(pkg);
                    store.checkpoint(snapshot);
                } else {
                    delay = Math.min(delay, 60_000);
                }
            }
        }
        return delay == Long.MAX_VALUE ? delay : Math.max(1, delay - (SystemClock.elapsedRealtime() - started));
    }
}
