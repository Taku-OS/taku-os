package android.app;

import android.content.pm.ApplicationInfo;
import android.content.pm.IPackageManager;

/** The package service, naming the APK a test installed. */
public final class ActivityThread {
    public static String apk;
    /** Null for a package service that cannot be had at all. */
    public static boolean gone;
    /** What the service throws, as for a caller its policy denies. */
    public static RuntimeException denied;
    public static IPackageManager getPackageManager() {
        return gone ? null : (name, flags, user) -> {
            if (denied != null) throw denied;
            if (!name.equals("org.agentos.assistant") || user != 0) return null;
            ApplicationInfo app = new ApplicationInfo();
            app.sourceDir = apk;
            return app;
        };
    }
}
