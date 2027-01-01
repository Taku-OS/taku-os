package android.system;

public final class Os {
    public static int getuid() { return 1000; }
    public static void chmod(String path, int mode) {}
    public static void chown(String path, int uid, int gid) {}
}
