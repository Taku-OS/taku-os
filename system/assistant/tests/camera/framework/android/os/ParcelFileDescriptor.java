package android.os;

import java.io.Closeable;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.RandomAccessFile;

/** Minimal host test double backed by a real local file for MediaStore FD verification. */
public final class ParcelFileDescriptor implements Closeable {
    private final RandomAccessFile raf;
    private final long size;

    private ParcelFileDescriptor(RandomAccessFile raf, long size) {
        this.raf = raf;
        this.size = size;
    }

    public static ParcelFileDescriptor open(File file, int mode) throws IOException {
        RandomAccessFile raf = new RandomAccessFile(file, "r");
        return new ParcelFileDescriptor(raf, file.length());
    }

    public FileDescriptor getFileDescriptor() {
        try { return raf.getFD(); } catch (IOException e) { throw new IllegalStateException(e); }
    }

    public long getStatSize() { return size; }

    @Override public void close() throws IOException { raf.close(); }
}
