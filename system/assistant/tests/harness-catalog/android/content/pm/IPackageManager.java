package android.content.pm;

public interface IPackageManager {
    ApplicationInfo getApplicationInfo(String name, long flags, int user);
}
