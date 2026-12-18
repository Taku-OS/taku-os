package org.agentos.lab;

import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.os.Looper;
import android.os.UserHandle;
import android.os.UserManager;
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
    public static long continuousUntil(Context context, String pkg, long start, long now, boolean stillTop) {
        if (start >= now) return start;
        UsageEvents events=context.getSystemService(UsageStatsManager.class).queryEvents(start, now);
        if (events == null) return start;
        UsageEvents.Event event=new UsageEvents.Event();
        for (int count=0; events.hasNextEvent(); count++) {
            if (count >= 200_000) return start;
            events.getNextEvent(event);
            int type=event.getEventType();
            if (AppUsageWindow.endsSession(type) || type == UsageEvents.Event.SCREEN_NON_INTERACTIVE
                    || (pkg.equals(event.getPackageName()) && (type == UsageEvents.Event.ACTIVITY_PAUSED
                    || type == UsageEvents.Event.ACTIVITY_STOPPED))) return event.getTimeStamp();
        }
        return stillTop ? now : start;
    }

    private static int currentUser() throws Exception {
        return (Integer)Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null);
    }
}
