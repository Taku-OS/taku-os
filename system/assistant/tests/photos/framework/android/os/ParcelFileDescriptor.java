package android.os;
import android.system.Os;
import android.system.ErrnoException;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.IOException;
public final class ParcelFileDescriptor implements java.io.Closeable {
    private final FileDescriptor fd;
    private ParcelFileDescriptor(FileDescriptor fd) { this.fd=fd; }
    public static ParcelFileDescriptor dup(FileDescriptor fd) throws IOException {
        try { return new ParcelFileDescriptor(Os.dup(fd)); } catch (ErrnoException error) { throw new IOException(error); }
    }
    public FileDescriptor getFileDescriptor() { return fd; }
    public int getFd() { return Os.number(fd); }
    public void close() throws IOException {
        try { if(fd.valid())Os.close(fd); } catch (ErrnoException error) { throw new IOException(error); }
    }
    public static final class AutoCloseInputStream extends FileInputStream {
        public AutoCloseInputStream(ParcelFileDescriptor fd) { super(fd.getFileDescriptor()); }
    }
}
