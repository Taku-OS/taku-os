package org.agentos.lab;

import android.app.usage.UsageEvents;
import android.app.usage.UsageEvents.Event;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.os.Looper;
import android.os.UserHandle;
import android.os.UserManager;
import java.util.OptionalLong;
import org.json.JSONObject;

/** Short-lived read-only Android UsageStatsManager probe. No APK, listener or permissions mutation. */
public final class AppUsageProbe {
    public static void main(String[] args) {
        try {
            JSONObject result=read(Integer.parseInt(args[0]),args[1],Long.parseLong(args[2]),Long.parseLong(args[3]));
            System.out.println("TAKU_APP_USAGE:"+result);
        } catch(Exception error) {
            System.out.println("USAGE_ACCESS_UNAVAILABLE:"+error.getClass().getSimpleName());
            System.exit(1);
        }
        System.exit(0);
    }
    static JSONObject read(int user,String pkg,long from,long to) throws Exception {
            if(currentUser()!=user) throw new SecurityException("USAGE_CURRENT_USER_ONLY");
            ContentSignals.usagePackage(new JSONObject().put("packageName",pkg));
            if (from<1 || to<=from || to>System.currentTimeMillis() || to-from>31*ContentSignals.DAY) throw new IllegalArgumentException("INVALID_USAGE_WINDOW");
            Looper.prepareMainLooper();
            Object thread=Class.forName("android.app.ActivityThread").getMethod("systemMain").invoke(null);
            Context system=(Context)thread.getClass().getMethod("getSystemContext").invoke(thread);
            UserHandle handle=(UserHandle)UserHandle.class.getMethod("of",int.class).invoke(null,user);
            Context context=(Context)Context.class.getMethod("createContextAsUser",UserHandle.class,int.class).invoke(system,handle,0);
            if (android.os.Process.myUid()==2000) context=context.createPackageContext("com.android.shell",0);
            return readContext(context,user,pkg,from,to);
    }
    public static JSONObject readContext(Context context,int user,String pkg,long from,long to) throws Exception {
            if(currentUser()!=user) throw new SecurityException("USAGE_CURRENT_USER_ONLY");
            ContentSignals.usagePackage(new JSONObject().put("packageName",pkg));
            if(from<1 || to<=from || to>System.currentTimeMillis() || to-from>31*ContentSignals.DAY) throw new IllegalArgumentException("INVALID_USAGE_WINDOW");
            if (!context.getSystemService(UserManager.class).isUserUnlocked()) throw new IllegalStateException("USAGE_USER_LOCKED");
            context.getPackageManager().getPackageInfo(pkg,0);
            int uid=android.os.Process.myUid();
            if (uid!=0 && uid!=1000) {
                int mode=context.getSystemService(android.app.AppOpsManager.class).checkOpNoThrow(android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,uid,context.getPackageName());
                if (mode!=android.app.AppOpsManager.MODE_ALLOWED && !(mode==android.app.AppOpsManager.MODE_DEFAULT
                        && context.checkSelfPermission(android.Manifest.permission.PACKAGE_USAGE_STATS)==android.content.pm.PackageManager.PERMISSION_GRANTED))
                    throw new SecurityException("USAGE_ACCESS_DENIED");
            }
            UsageStatsManager manager=context.getSystemService(UsageStatsManager.class);
            UsageEvents events=manager.queryEvents(Math.max(1,from-ContentSignals.DAY),to);
            if (events==null) throw new IllegalStateException("USAGE_ACCESS_UNAVAILABLE");
            AppUsageWindow window=new AppUsageWindow(from,to); UsageEvents.Event event=new UsageEvents.Event(); int matched=0,scanned=0;
            while (events.hasNextEvent()) {
                if (++scanned>200_000) throw new IllegalStateException("USAGE_EVENT_LIMIT");
                events.getNextEvent(event); int type=event.getEventType();
                if (pkg.equals(event.getPackageName()) || AppUsageWindow.endsSession(type)) {
                    window.event(event.getTimeStamp(),event.getClassName(),type); matched++;
                }
            }
            if(currentUser()!=user) throw new SecurityException("ANDROID_USER_CHANGED");
            return new JSONObject().put("packageName",pkg).put("userId",user).put("from",from).put("to",to)
                    .put("observedAt",System.currentTimeMillis()).put("source","android.app.usage.UsageStatsManager.queryEvents")
                    .put("foregroundMs",window.foregroundMs()).put("sessionMs",window.sessionMs()).put("coverage",window.coverage())
                    .put("matchedEvents",matched).put("missingPauseStart",window.missingPauseStart())
                    .put("scope","Resumed-activity union across displays, not attention or video watch time. Event retention and missing boundary events can undercount; zero does not prove no use.");
    }
    /** Bound a previously observed primary-display session after the monitor process died.
     * UsageEvents has no reliable display identity. Never start a session from this stream. */
    public static OptionalLong continuousUntil(Context context, String pkg, long start, long now, boolean stillTop) {
        if (start >= now) return OptionalLong.empty();
        UsageEvents events=context.getSystemService(UsageStatsManager.class).queryEvents(start, now);
        if (events == null) return OptionalLong.empty();
        Recovery recovery = new Recovery(pkg, start);
        Event event = new Event();
        for (int count=0; events.hasNextEvent(); count++) {
            if (count >= 200_000) return OptionalLong.empty();
            if (!events.getNextEvent(event)) return OptionalLong.empty();
            if (!recovery.accept(event.getTimeStamp(), event.getPackageName(),
                    event.getClassName(), event.getEventType())) break;
        }
        return recovery.until(now, stillTop);
    }

    /** Only extend the interval that the main-display observer opened. A normal navigation
     * sequence is pause A, resume B, stop A. A later resume after an exit cannot reopen it. */
    static final class Recovery {
        private static final long NAVIGATION_MS = 1_000;
        private static final int USER_STOPPED = 29; // UsageEvents.Event, platform only
        private final String pkg;
        private final long start;
        private long last, pause = -1;
        private String resumed;

        Recovery(String pkg, long start) {
            this.pkg = pkg;
            this.start = last = start;
        }

        // False means we have reached a definitive boundary. Do not examine subsequent resumes.
        boolean accept(long at, String owner, String activity, int type) {
            if (at < last) { pause = start; return false; }
            last = at;
            if (pause >= 0 && at - pause > NAVIGATION_MS) return false;
            if (AppUsageWindow.endsSession(type) || type == Event.SCREEN_NON_INTERACTIVE
                    || type == USER_STOPPED || type == Event.ACTIVITY_RESUMED && !pkg.equals(owner)) {
                if (pause < 0) pause = at;
                return false;
            }
            if (!pkg.equals(owner)) return true;
            if (type == Event.ACTIVITY_RESUMED) {
                resumed = activity;
                pause = -1;
            } else if ((type == Event.ACTIVITY_PAUSED || type == Event.ACTIVITY_STOPPED)
                    && (resumed == null || activity == null || resumed.equals(activity))) {
                if (pause < 0) pause = at;
                if (type == Event.ACTIVITY_STOPPED) return false;
            }
            return true;
        }

        OptionalLong until(long now, boolean stillTop) {
            long end = pause >= 0 ? Math.min(now, pause) : stillTop ? now : start;
            return end > start ? OptionalLong.of(end) : OptionalLong.empty();
        }
    }

    /** One ordered scan for the current user's visible apps. Empty history is not zero use. */
    public static JSONObject today(Context context) throws Exception {
        UserManager users = context.getSystemService(UserManager.class);
        if (!users.isUserForeground() || !users.isUserUnlocked()) throw new SecurityException();
        var policy = WorkspaceAccess.read(WorkspaceAccess.POLICY_FILE);
        var blocked = policy.getJSONArray("blockedPackages");
        var excluded = new java.util.HashSet<String>();
        for (int i=0; i<blocked.length(); i++) excluded.add(blocked.getString(i));
        var zone = java.time.ZoneId.systemDefault();
        long from = java.time.LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli();
        long now = System.currentTimeMillis();
        var stream = context.getSystemService(UsageStatsManager.class).queryEvents(from-ContentSignals.DAY, now);
        if (stream == null) throw new IllegalStateException("USAGE_ACCESS_UNAVAILABLE");
        var windows = new java.util.LinkedHashMap<String,AppUsageWindow>();
        var event = new Event();
        int count = 0;
        while (stream.hasNextEvent()) {
            if (++count > 200_000 || !stream.getNextEvent(event)) throw new IllegalStateException("USAGE_EVENT_LIMIT");
            int type = event.getEventType();
            long time = event.getTimeStamp();
            if (AppUsageWindow.endsSession(type)) {
                for (var w : windows.values()) w.event(time,null,type);
            } else {
                String pkg = event.getPackageName();
                if (pkg == null || excluded.contains(pkg) || !pkg.contains(".")) continue;
                if (type != Event.ACTIVITY_RESUMED && !windows.containsKey(pkg)) continue;
                windows.computeIfAbsent(pkg, k -> new AppUsageWindow(from,now)).event(time,event.getClassName(),type);
            }
        }
        var pm = context.getPackageManager();
        var rows = new org.json.JSONArray();
        for (var entry : windows.entrySet()) {
            var w = entry.getValue();
            if (w.foregroundMs() == 0) continue;
            try {
                var info = pm.getApplicationInfo(entry.getKey(),0);
                rows.put(new JSONObject().put("package",entry.getKey()).put("label",info.loadLabel(pm).toString())
                    .put("foregroundMs",w.foregroundMs()).put("coverage",w.coverage())
                    .put("missingPauseStart",w.missingPauseStart()));
            } catch (android.content.pm.PackageManager.NameNotFoundException removed) {
                // Exclude apps which are no longer visible.
            }
        }
        if (!users.isUserForeground() || !users.isUserUnlocked()) throw new SecurityException();
        return new JSONObject().put("apps",rows).put("from",from).put("to",now).put("coverage","lower_bound");
    }

    private static int currentUser() throws Exception {
        return (Integer)Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null);
    }
}
