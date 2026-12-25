package android.system;
public final class OsConstants {
    public static final int O_RDONLY=0, O_NOFOLLOW=1, O_CLOEXEC=2, O_NONBLOCK=4, SEEK_SET=0;
    public static boolean S_ISDIR(int mode) { return (mode & 0170000) == 0040000; }
    public static boolean S_ISREG(int mode) { return (mode & 0170000) == 0100000; }
}
