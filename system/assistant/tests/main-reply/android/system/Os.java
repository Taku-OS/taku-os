package android.system;

public final class Os {
    private Os() {}

    public static StructStat lstat(String path) {
        throw new AssertionError("Host tests must not resolve an on-device engine");
    }

    public static void chmod(String path, int mode) {}

    public static void chown(String path, int uid, int gid) {}
}
