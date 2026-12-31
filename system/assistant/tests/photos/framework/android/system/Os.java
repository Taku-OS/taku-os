package android.system;

import java.io.FileDescriptor;

/** Actual host POSIX descriptors; /proc/self/fd traversal maps to openat on macOS too. */
public final class Os {
    static { System.load(System.getProperty("taku.photos.posix")); }
    public interface OpenHook { void opened(String path) throws Exception; }
    public static OpenHook afterOpen;
    public static FileDescriptor open(String path, int flags, int mode) throws ErrnoException {
        FileDescriptor fd = openNative(path, flags);
        try { if (afterOpen != null) afterOpen.opened(path); return fd; }
        catch (Exception failure) { close(fd); throw new AssertionError(failure); }
    }
    private static native FileDescriptor openNative(String path, int flags) throws ErrnoException;
    public static native FileDescriptor dup(FileDescriptor fd) throws ErrnoException;
    public static native void close(FileDescriptor fd) throws ErrnoException;
    public static native long lseek(FileDescriptor fd, long offset, int whence) throws ErrnoException;
    private static native long[] stat(FileDescriptor fd) throws ErrnoException;
    public static StructStat fstat(FileDescriptor fd) throws ErrnoException { long[] s = stat(fd); return new StructStat((int) s[0], s[1]); }
    public static native String descriptorPath(int fd);
    public static native int number(FileDescriptor fd);
}
