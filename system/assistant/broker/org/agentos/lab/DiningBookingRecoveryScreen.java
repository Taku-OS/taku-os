package org.agentos.lab;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.ResolveInfo;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.json.JSONArray;
import org.json.JSONObject;

/** A short-lived independent display for viewing one OpenTable booking. */
final class DiningBookingRecoveryScreen implements AutoCloseable {
    static final String KEY = "dining-booking-recovery";
    static final String TASK_OWNER = "org.agentos.assistant.BOOKING_RECOVERY_SCREEN";
    private static final String PACKAGE = DiningBookingInput.PACKAGE;
    private static final int MAX_RECENT_TASKS = 200;
    private final PhoneExecutionScreens.Host host;
    private final PhoneExecutionScreens.Screen screen;

    interface Guard {
        void verify() throws Exception;
    }

    private DiningBookingRecoveryScreen(PhoneExecutionScreens.Host host, JSONObject status, int user) throws Exception {
        this.host = host;
        PhoneExecutionScreens.Screen descriptor = PhoneExecutionScreens.descriptor(KEY, status, false);
        screen = new PhoneExecutionScreens.Screen(KEY, descriptor.generation, descriptor.displayId, false, PACKAGE, user);
    }

    static void requireAvailable(int user) throws Exception {
        // The native Assistant callback and its cleanup fence are system-user specific.
        if (user != 0 || PhoneAppCatalog.currentUser() != user) throw error("ANDROID_USER_CHANGED");
        if (!WorkspacePolicy.snapshot().getBoolean("allowBackground")) {
            throw error("BACKGROUND_WORK_DISABLED");
        }
        WorkspacePolicy.requireAppAllowed(PACKAGE);
        String state = TaskBroker.command("/system/bin/am", "get-started-user-state", Integer.toString(user)).trim();
        // Credential-encrypted data is unavailable before the first unlock after boot.
        // The independent execution display can work without waking the main display afterwards.
        if (!"RUNNING_UNLOCKED".equals(state)) throw error("BOOKING_RECOVERY_DEVICE_LOCKED");
        PhoneGestures.requireIdle();
    }

    static DiningBookingRecoveryScreen open(int user) throws Exception {
        return open(PhoneExecutionScreens.DEVICE_HOST, user);
    }

    static DiningBookingRecoveryScreen open(PhoneExecutionScreens.Host host, int user) throws Exception {
        // Only the automation-lock owner may reclaim this reserved slot left by an interrupted run.
        JSONObject previous = null;
        try {
            previous = host.status(KEY);
        } catch (IOException unavailable) {
            if (unavailable.getMessage() == null
                    || !unavailable.getMessage().contains("phone-display: No live host in this slot")) throw unavailable;
        }
        if (previous != null) new DiningBookingRecoveryScreen(host, previous, user).close();
        return new DiningBookingRecoveryScreen(host, host.start(KEY), user);
    }

    DiningBookingReconciliation.Target launch(Guard guard) throws Exception {
        ActivityInfo launcher = launcher(screen.userId);
        guard.verify();
        requireCurrentScreen();
        JSONArray before = DiningPollInput.taskInventory(screen.generation);
        if (ownedTask(before, screen.displayId, screen.userId, false) != -1) {
            throw error("BOOKING_RECOVERY_SCREEN_BUSY");
        }
        if (mayReuseTask(launcher) && hasPriorAppTask(before, screen.userId)) {
            throw error("BOOKING_RECOVERY_APP_WOULD_REUSE_TASK");
        }
        String component = new ComponentName(launcher.packageName, launcher.name).flattenToString();
        // Never use DedicatedScreens' ordinary open path, which may close a single-instance
        // app on the main screen and relaunch it. The display here cannot steal top focus.
        String result;
        try {
            result = TaskBroker.command("/system/bin/timeout", "5", "/system/bin/am", "start", "--user",
                    Integer.toString(screen.userId), "--display", Integer.toString(screen.displayId),
                    "-f", Integer.toString(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                            | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS),
                    "-a", Intent.ACTION_MAIN, "-c", Intent.CATEGORY_LAUNCHER, "-n", component,
                    "--es", TASK_OWNER, screen.generation);
        } catch (IOException unavailable) {
            throw new IOException("BOOKING_RECOVERY_APP_DID_NOT_OPEN", unavailable);
        }
        if (result.contains("Error:") || result.contains("Warning: Activity not started")) {
            throw error("BOOKING_RECOVERY_APP_DID_NOT_OPEN");
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            if (PhoneAppCatalog.currentUser() != screen.userId) throw error("ANDROID_USER_CHANGED");
            int id = ownedTask(DiningPollInput.taskInventory(screen.generation),
                    screen.displayId, screen.userId, true);
            if (id >= 0) {
                return new DiningBookingReconciliation.Target(
                        KEY, screen.generation, "booking-recovery", id, screen.displayId, screen.userId);
            }
            Thread.sleep(150);
        } while (System.nanoTime() < deadline);
        throw error("BOOKING_RECOVERY_APP_DID_NOT_OPEN");
    }

    void verify(DiningBookingReconciliation.Target target) throws Exception {
        requireCurrentScreen();
        int current = ownedTask(DiningPollInput.taskInventory(screen.generation),
                screen.displayId, screen.userId, true);
        if (target.taskId() != current) throw error("BOOKING_RECEIPT_TARGET_CHANGED");
    }

    private void requireCurrentScreen() throws Exception {
        if (!PhoneExecutionScreens.current(screen)) throw error("BOOKING_RECEIPT_TARGET_CHANGED");
    }

    @Override
    public void close() throws Exception {
        boolean interrupted = Thread.interrupted();
        long deadline = DiningBookingReconciliation.deadlineAfter(DiningBookingReconciliation.CLEANUP_LIMIT_MS);
        try (CleanupWork waits = DiningBookingReconciliation.boundedWaits(deadline)) {
            String state = host.removalState(KEY, screen.generation);
            if ("gone".equals(state) || "replaced".equals(state)) return;
            if (!"current".equals(state)) throw error("BOOKING_RECOVERY_SCREEN_BUSY");
            // A browser or other unexpected activity blocks reading but must not keep the
            // reserved screen alive. Release only this slot/generation and let Android
            // dispose of its contents. No task ID or other display is affected directly.
            host.stopRemoval(KEY, screen.generation);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /** Select only the tagged task on the expected, non-default display of this user. */
    static int ownedTask(JSONArray inventory, int display, int user, boolean reading) throws Exception {
        if (display <= 0) throw error("BOOKING_RECEIPT_TARGET_CHANGED");
        int found = -1;
        boolean visible = false;
        for (int i = 0; i < inventory.length(); i++) {
            JSONObject task = inventory.getJSONObject(i);
            boolean tagged = Boolean.TRUE.equals(task.opt("recoveryOwned"));
            if (task.getInt("displayId") != display) {
                if (tagged && reading) throw error("BOOKING_RECEIPT_TARGET_CHANGED");
                continue;
            }
            if (!tagged || task.getInt("userId") != user || !PACKAGE.equals(task.opt("packageName"))
                    || found != -1 || task.getInt("taskId") < 0) throw error("BOOKING_RECOVERY_SCREEN_BUSY");
            found = task.getInt("taskId");
            if (reading && !PACKAGE.equals(task.opt("topPackage"))) {
                throw error("BOOKING_RECEIPT_TARGET_CHANGED");
            }
            visible = Boolean.TRUE.equals(task.opt("visible"));
        }
        return reading && !visible ? -1 : found;
    }

    private static ActivityInfo launcher(int user) throws Exception {
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(PACKAGE);
        Object pm = Class.forName("android.app.ActivityThread").getMethod("getPackageManager").invoke(null);
        ResolveInfo result = (ResolveInfo) Class.forName("android.content.pm.IPackageManager")
                .getMethod("resolveIntent", Intent.class, String.class, long.class, int.class)
                .invoke(pm, intent, null, 0L, user);
        ActivityInfo activity = result == null ? null : result.activityInfo;
        if (activity == null || !PACKAGE.equals(activity.packageName) || !activity.exported || !activity.enabled
                || activity.applicationInfo == null || !activity.applicationInfo.enabled
                || (activity.applicationInfo.flags & ApplicationInfo.FLAG_SUSPENDED) != 0) {
            throw error("BOOKING_RECOVERY_APP_UNAVAILABLE");
        }
        return activity;
    }

    private static boolean mayReuseTask(ActivityInfo activity) {
        return activity.launchMode == ActivityInfo.LAUNCH_SINGLE_TASK
                || activity.launchMode == ActivityInfo.LAUNCH_SINGLE_INSTANCE
                || activity.documentLaunchMode == ActivityInfo.DOCUMENT_LAUNCH_INTO_EXISTING
                || activity.documentLaunchMode == ActivityInfo.DOCUMENT_LAUNCH_NEVER;
    }

    private static boolean hasPriorAppTask(JSONArray running, int user) throws Exception {
        for (int i = 0; i < running.length(); i++) {
            JSONObject task = running.getJSONObject(i);
            if (task.getInt("userId") == user
                    && (PACKAGE.equals(task.opt("packageName")) || PACKAGE.equals(task.opt("topPackage")))) return true;
        }
        Object service = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
        Object slice = Class.forName("android.app.IActivityTaskManager")
                .getMethod("getRecentTasks", int.class, int.class, int.class)
                .invoke(service, MAX_RECENT_TASKS, ActivityManager.RECENT_WITH_EXCLUDED, user);
        List<?> recent = (List<?>) slice.getClass().getMethod("getList").invoke(slice);
        if (recent.size() >= MAX_RECENT_TASKS) throw error("BOOKING_RECOVERY_TASK_LIST_INCOMPLETE");
        for (Object entry : recent) {
            ActivityManager.RecentTaskInfo task = (ActivityManager.RecentTaskInfo) entry;
            if (fromOpenTable(task.baseActivity) || fromOpenTable(task.topActivity)
                    || task.baseIntent != null && fromOpenTable(task.baseIntent.getComponent())) return true;
        }
        return false;
    }

    private static boolean fromOpenTable(ComponentName component) {
        return component != null && PACKAGE.equals(component.getPackageName());
    }

    private static IOException error(String code) {
        return new IOException(code);
    }
}
