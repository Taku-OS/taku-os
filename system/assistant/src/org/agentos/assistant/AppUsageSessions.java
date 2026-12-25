package org.agentos.assistant;

import android.app.AppOpsManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageEvents.Event;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Process;
import android.os.UserManager;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.agentos.assistant.AppUsageSessionsLogic.Kind;
import org.agentos.assistant.AppUsageSessionsLogic.Session;
import org.agentos.lab.ContentSignals;
import org.json.JSONArray;
import org.json.JSONObject;

/** Read-only, request-local history. Only events in the current Android user's profile are read. */
final class AppUsageSessions {
    private static final long DAY_MS = 86_400_000L;
    private static final int MAX_LIMIT = 50;
    private static final Set<String> FIELDS = Set.of("from", "to", "packageName", "limit", "offset");
    private static final String SCOPE = "Current Android user, most recently resumed app across displays. "
            + "May include virtual displays and Agent activity. Actor and attention are unknown. "
            + "Limited retention or missing events can distort sessions. Zero does not prove no use.";

    interface Source {
        AppBudgetAccess access();
        void scan(long begin, long end, AppUsageSessionsLogic sessions);
        String label(String pkg);
        default long now() { return System.currentTimeMillis(); }
    }

    static JSONObject query(Context context, JSONObject input) throws Exception {
        return snapshot(context, input).page();
    }

    static Snapshot snapshot(Context context, JSONObject input) {
        return snapshot(new Device(context), input);
    }

    static void checkCancelled() {
        if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("OPERATION_CANCELLED");
    }

    static Snapshot snapshot(Source source, JSONObject input) {
        checkCancelled();
        for (var keys = input.keys(); keys.hasNext();)
            if (!FIELDS.contains(keys.next())) throw new IllegalArgumentException("INVALID_ARGUMENT");
        long from = NativeAppAccess.integer(input.opt("from"), "INVALID_USAGE_WINDOW");
        long to = NativeAppAccess.integer(input.opt("to"), "INVALID_USAGE_WINDOW");
        if (from < 1 || to <= from || to > source.now() || to - from > 31 * DAY_MS)
            throw new IllegalArgumentException("INVALID_USAGE_WINDOW");
        int limit = NativeAppAccess.parseLimit(input, 20, MAX_LIMIT);
        int offset = NativeAppAccess.parseOffset(input);
        String filter;
        try { filter = input.has("packageName") ? ContentSignals.usagePackage(input) : null; }
        catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("INVALID_APP_PACKAGE"); }

        AppBudgetAccess access = source.access();
        if (access.revision() < 0) throw new SecurityException("APP_NOT_ALLOWED");
        if (filter != null) access.require(filter);
        var sessions = new AppUsageSessionsLogic(from, to,
                pkg -> (filter == null || filter.equals(pkg)) && access.allows(pkg));
        // The lookback supplies observed starts only. Never infer a start from a lone pause.
        checkCancelled();
        source.scan(Math.max(1, from - DAY_MS), to, sessions);
        checkCancelled();
        return new Snapshot(source, access, sessions.finish(), limit, offset);
    }

    /** Reuse one scan within a request. Resolve labels only for allowed rows actually returned. */
    static final class Snapshot {
        private final Source source;
        private final AppBudgetAccess access;
        private final List<Session> sessions;
        private final int limit, offset;
        private final Map<String, String> labels = new HashMap<>();

        private Snapshot(Source source, AppBudgetAccess access, List<Session> sessions, int limit, int offset) {
            this.source = source;
            this.access = access;
            this.sessions = sessions;
            this.limit = limit;
            this.offset = offset;
        }

        JSONObject page() throws Exception { return page(limit, offset); }

        JSONObject page(int limit, int offset) throws Exception {
            if (limit < 1 || limit > MAX_LIMIT) throw new IllegalArgumentException("INVALID_LIMIT");
            if (offset < 0) throw new IllegalArgumentException("INVALID_OFFSET");
            checkCancelled();
            requireAccess();
            int total = sessions.size(), end = (int) Math.min(total, (long) offset + limit);
            JSONArray items = new JSONArray();
            for (int i = offset; i < end; i++) {
                checkCancelled();
                Session row = sessions.get(total - 1 - i);
                String pkg = row.packageName();
                items.put(new JSONObject().put("packageName", pkg)
                        .put("appLabel", labels.computeIfAbsent(pkg, source::label))
                        .put("startMs", row.startMs()).put("endMs", row.endMs())
                        .put("durationMs", row.endMs() - row.startMs()));
            }
            checkCancelled();
            requireAccess();
            return new JSONObject().put("items", items).put("total", total)
                    .put("nextOffset", end < total ? end : JSONObject.NULL)
                    .put("coverage", "lower_bound").put("scope", SCOPE);
        }

        private void requireAccess() {
            if (!access.equals(source.access())) throw new SecurityException("APP_NOT_ALLOWED");
        }
    }

    private record Device(Context context) implements Source {
        public AppBudgetAccess access() {
            UserManager users = context.getSystemService(UserManager.class);
            if (!users.isUserForeground()) throw new SecurityException("USAGE_CURRENT_USER_ONLY");
            if (!users.isUserUnlocked()) throw new IllegalStateException("USAGE_USER_LOCKED");
            int uid = Process.myUid();
            if (uid != 0 && uid != Process.SYSTEM_UID) {
                int mode = context.getSystemService(AppOpsManager.class).checkOpNoThrow(
                        AppOpsManager.OPSTR_GET_USAGE_STATS, uid, context.getPackageName());
                if (mode != AppOpsManager.MODE_ALLOWED && !(mode == AppOpsManager.MODE_DEFAULT
                        && context.checkSelfPermission(android.Manifest.permission.PACKAGE_USAGE_STATS)
                                == PackageManager.PERMISSION_GRANTED))
                    throw new SecurityException("USAGE_ACCESS_DENIED");
            }
            return AppBudgetAccess.read(context);
        }

        public void scan(long begin, long end, AppUsageSessionsLogic sessions) {
            checkCancelled();
            UsageStatsManager manager = context.getSystemService(UsageStatsManager.class);
            if (manager == null) throw new IllegalStateException("USAGE_ACCESS_UNAVAILABLE");
            UsageEvents events;
            try { events = manager.queryEvents(begin, end); }
            catch (SecurityException denied) { throw new SecurityException("USAGE_ACCESS_DENIED"); }
            checkCancelled();
            if (events == null) throw new IllegalStateException("USAGE_ACCESS_UNAVAILABLE");
            Event event = new Event();
            while (events.hasNextEvent()) {
                checkCancelled();
                if (!events.getNextEvent(event)) throw new IllegalStateException("USAGE_ACCESS_UNAVAILABLE");
                sessions.accept(event.getTimeStamp(), kind(event.getEventType()),
                        event.getPackageName(), event.getClassName());
            }
            checkCancelled();
        }

        public String label(String pkg) {
            PackageManager pm = context.getPackageManager();
            try {
                String label = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString().trim();
                if (!label.isEmpty() && label.length() <= 160 && label.chars().noneMatch(Character::isISOControl))
                    return label;
            } catch (PackageManager.NameNotFoundException | RuntimeException missing) {
                // Usage history may outlive the app.
            }
            return pkg;
        }
    }

    static Kind kind(int type) {
        return switch (type) {
            case Event.ACTIVITY_RESUMED -> Kind.RESUME;
            case Event.ACTIVITY_PAUSED -> Kind.PAUSE;
            case Event.ACTIVITY_STOPPED, 24 /* ACTIVITY_DESTROYED */ -> Kind.STOP;
            case Event.KEYGUARD_SHOWN -> Kind.LOCK;
            case Event.KEYGUARD_HIDDEN -> Kind.UNLOCK;
            case Event.SCREEN_NON_INTERACTIVE -> Kind.SCREEN_OFF;
            case Event.SCREEN_INTERACTIVE -> Kind.SCREEN_ON;
            case Event.DEVICE_SHUTDOWN -> Kind.SHUTDOWN;
            case Event.DEVICE_STARTUP -> Kind.STARTUP;
            case 28 /* USER_UNLOCKED */ -> Kind.USER_UNLOCKED;
            case 29 /* USER_STOPPED */ -> Kind.USER_STOPPED;
            default -> Kind.OTHER;
        };
    }

    private AppUsageSessions() {}
}
