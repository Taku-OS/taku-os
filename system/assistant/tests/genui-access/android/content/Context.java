package android.content;

import android.content.pm.PackageManager;
import android.os.UserManager;

/** What the phone knows of its callers. */
public class Context {
    public final PackageManager packages = new PackageManager();
    public final UserManager users = new UserManager();

    public String getPackageName() { return "org.agentos.assistant"; }
    public PackageManager getPackageManager() { return packages; }
    public <T> T getSystemService(Class<T> type) { return type.cast(users); }
}
