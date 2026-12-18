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
import org.json.JSONArray;
import org.json.JSONObject;

/** Provider calls and observer events share one lock, including cancellation and notification. */
public final class ContentBudgetManager {
    // True only after this process has reconciled the last persisted session.
    private static boolean observing;
    static final long CHECKPOINT_MS = 15_000;
    private static AppBudgetAccess lastAccess;
    private static AppBudgetStore store(Context context) { return new AppBudgetStore(context.getFilesDir()); }

    // The 1.4.4 broker advertised an unbounded integer for the status-only warning.
    // Use the regular default for unsupported values. The actual deadline is always in minutes.
    static void normalizeLegacyWarning(JSONObject in) {
        if (!"set_budget".equals(in.opt("action"))) return;
        Object warning = in.opt("warnAtPercent");
        if (warning == JSONObject.NULL || warning instanceof Number n && n.doubleValue() == n.longValue()
                && (n.longValue() < 1 || n.longValue() > 99)) {
            in.remove("warnAtPercent");
        }
    }

    private static UserManager currentUser(Context context) {
        UserManager users = context.getSystemService(UserManager.class);
        if (!users.isUserForeground()) throw new SecurityException("USAGE_CURRENT_USER_ONLY");
        if (!users.isUserUnlocked()) throw new IllegalStateException("USAGE_USER_LOCKED");
        return users;
    }

    // The old broker polls every minute. Only the observer delivers reminders now.
    static JSONObject legacyPoll(JSONObject in) throws Exception {
        if (in.length() != 1 || !"poll".equals(in.opt("action"))) return null;
        return new JSONObject().put("evaluations", new JSONArray()).put("errors", new JSONArray());
    }

    static JSONObject executeLegacy(Context context, JSONObject in) throws Exception {
        JSONObject empty = legacyPoll(in);
        if (empty != null) {
            currentUser(context);
            return empty;
        }
        normalizeLegacyWarning(in);
        return execute(context, in);
    }

    public static synchronized JSONObject execute(Context context, JSONObject in) throws Exception {
        String action = in.getString("action"), mode = in.optString("permissionMode", "readOnly");
        boolean confirmed = Boolean.TRUE.equals(in.opt("confirmed"));
        String pkg = ContentSignals.usagePackage(in);
        UserManager users = currentUser(context);
        AppBudgetStore store = store(context);
        if ("evaluate".equals(action)) {
            var access = AppBudgetAccess.read(context);
            access.require(pkg);
            return evaluate(context, store, pkg, access);
        }
        ContentWellbeingPolicy.gate(mode, confirmed);
        // Deleting the user's own rule must remain possible after revocation, even on policy errors.
        if ("set_budget".equals(action)) {
            var access = AppBudgetAccess.read(context);
            access.require(pkg);
            try { context.getPackageManager().getPackageInfo(pkg, 0); }
            catch (PackageManager.NameNotFoundException missing) {
                throw new IllegalArgumentException("APP_NOT_INSTALLED");
            }
            if (!access.equals(AppBudgetAccess.read(context))) throw new SecurityException("APP_NOT_ALLOWED");
        } else if (!"clear_budget".equals(action)) {
            throw new IllegalArgumentException("BUDGET_ACTION_INVALID");
        }
        if (!users.isUserForeground()) throw new SecurityException("USAGE_CURRENT_USER_ONLY");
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
            long now, ZoneId zone, boolean recover, String top, AppBudgetAccess access) throws Exception {
        JSONObject saved = snapshot.clock();
        access.reconcile(saved);
        if (top != null && !access.allows(top)) top = null;
        int boot = Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT);
        long until = now;
        String previous = saved.optString("active");
        if (recover && !previous.isEmpty() && boot == saved.optInt("boot", -1)) {
            long start = saved.getLong("wall");
            until = context.getSystemService(UserManager.class).isUserForeground()
                    ? AppUsageProbe.continuousUntil(context, previous, start, now, previous.equals(top)) : start;
        }
        AppBudgetClock clock = new AppBudgetClock(snapshot.rules(), saved, now, zone);
        clock.advance(now, SystemClock.elapsedRealtime(), boot, top, until);
        return clock;
    }

    // Reads never change rules, open sessions or send reminders. Preserve the observed progress
    // of an already open interval before reporting it, even if the process dies immediately.
    private static JSONObject evaluate(Context context, AppBudgetStore store, String pkg, AppBudgetAccess access) throws Exception {
        var snapshot = store.snapshot();
        JSONObject row = snapshot.rules().optJSONObject(pkg);
        if (row == null) throw new IllegalArgumentException("BUDGET_NOT_FOUND");
        long now = System.currentTimeMillis();
        ZoneId zone = ZoneId.systemDefault();
        boolean active = pkg.equals(snapshot.clock().optString("active"));
        String top = foreground(context);
        AppBudgetClock clock = advance(context, snapshot, now, zone, !observing, top, access);
        long from = Math.min(now - Math.max(1L, clock.used(pkg)), clock.midnight);
        JSONObject usage = new JSONObject().put("packageName", pkg).put("from", from).put("to", now)
                .put("observedAt", now).put("userId", context.getApplicationInfo().uid / 100000)
                .put("foregroundMs", clock.used(pkg)).put("sessionMs", clock.session(pkg))
                .put("coverage", "lower_bound").put("source", "android.app.ActivityManager")
                .put("scope", "Observed foreground time on the unlocked default display since monitoring began.");
        JSONObject result = ContentWellbeingPolicy.evaluate(row, usage, now).put("timeZone", zone.getId())
                .put("from", from).put("to", now).put("monitoringSince", clock.since(pkg))
                .put("remindedToday", clock.sent(pkg))
                .put("systemSuspended", context.getPackageManager().isPackageSuspended(pkg));
        if (!context.getSystemService(UserManager.class).isUserForeground())
            throw new SecurityException("USAGE_CURRENT_USER_ONLY");
        if (!access.equals(AppBudgetAccess.read(context))) throw new SecurityException("APP_NOT_ALLOWED");
        if (active && pkg.equals(top)) store.checkpoint(snapshot);
        return result;
    }

    /** Returns the next deadline delay, Long.MAX_VALUE while idle, or -1 after the last removal. */
    static synchronized long refresh(Context context, boolean recover, boolean close) throws Exception {
        if (!context.getSystemService(UserManager.class).isUserUnlocked()) return -1;
        AppBudgetStore store = store(context);
        var snapshot = store.snapshot();
        if (snapshot.rules().length() == 0) {
            observing = false;
            lastAccess = null;
            return -1;
        }
        JSONObject saved = snapshot.clock();
        String previous = saved.optString("active");
        long boundary = saved.optLong("nextMidnight");
        long checkpoint = saved.optLong("elapsed");
        var access = AppBudgetAccess.read(context);
        if (recover || !access.equals(lastAccess)) {
            for (Iterator<String> it = snapshot.rules().keys(); it.hasNext();) {
                String pkg = it.next();
                if (!access.allows(pkg)) AppBudgetNotification.cancel(context, pkg);
            }
            lastAccess = access;
        }
        long now = System.currentTimeMillis();
        long started = SystemClock.elapsedRealtime();
        String top = close ? null : foreground(context);
        long revision = saved.optLong("policyRevision", -1);
        AppBudgetClock clock = advance(context, snapshot, now, ZoneId.systemDefault(), recover, top, access);
        String active = saved.optString("active");
        long age = Math.max(0, saved.getLong("elapsed") - checkpoint);
        if (!previous.equals(active) || clock.nextMidnight != boundary || recover || close
                || revision != access.revision() || !active.isEmpty() && age >= CHECKPOINT_MS) {
            store.checkpoint(snapshot);
            age = 0;
        }
        observing = !close;
        if (access == AppBudgetAccess.UNAVAILABLE) return 10_000;
        long delay = nextWakeup(clock.delay(now), age, !active.isEmpty());
        // A secondary Android user cannot watch the owner's directory. If the visible app is
        // currently denied, allow an eventual policy recheck without recording the blocked interval.
        if (top != null && snapshot.rules().has(top) && !access.allows(top)) delay = CHECKPOINT_MS;
        if (!close && interactive(context)) {
            for (Iterator<String> it = snapshot.rules().keys(); it.hasNext();) {
                String pkg = it.next();
                if (!access.allows(pkg) || !clock.due(pkg)) continue;
                if (!access.equals(AppBudgetAccess.read(context)) || !interactive(context)) return 1;
                int minutes = snapshot.rules().getJSONObject(pkg).getInt("dailyLimitMinutes");
                if (AppBudgetNotification.post(context, pkg, clock.day, minutes)) {
                    clock.markSent(pkg);
                    store.checkpoint(snapshot);
                    if (!AppBudgetAccess.read(context).allows(pkg)
                            || !context.getSystemService(UserManager.class).isUserForeground()) {
                        AppBudgetNotification.cancel(context, pkg);
                        return 1;
                    }
                } else {
                    delay = Math.min(delay, 60_000);
                }
            }
        }
        return delay == Long.MAX_VALUE ? delay : Math.max(1, delay - (SystemClock.elapsedRealtime() - started));
    }

    static long nextWakeup(long deadline, long age, boolean active) {
        return active ? Math.min(deadline, Math.max(1, CHECKPOINT_MS - age)) : deadline;
    }
}
