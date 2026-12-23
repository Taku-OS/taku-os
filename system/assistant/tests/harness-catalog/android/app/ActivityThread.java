package android.app;

import android.content.pm.ApplicationInfo;
import android.content.pm.IPackageManager;

/** The package service, naming the APK a test installed. */
public final class ActivityThread {
    public static String apk;
    public static IPackageManager getPackageManager() {
        return (name, flags, user) -> {
            if (!name.equals("org.agentos.assistant") || user != 0) return null;
            ApplicationInfo app = new ApplicationInfo();
            app.sourceDir = apk;
            return app;
        };
    }
}
