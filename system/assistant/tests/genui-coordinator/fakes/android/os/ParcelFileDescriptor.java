package android.os;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;

/** An open file that is only read. */
public final class ParcelFileDescriptor {
    public static final int MODE_READ_ONLY = 0x10000000;
    /** How many are open; whoever opens one has to close it. */
    public static int open;
    private final FileInputStream file;

    private ParcelFileDescriptor(File file) throws IOException { this.file = new FileInputStream(file); }

    public static ParcelFileDescriptor open(File file, int mode) throws IOException {
        if (mode != MODE_READ_ONLY) throw new AssertionError("the compiler may only read");
        ParcelFileDescriptor opened = new ParcelFileDescriptor(file);
        open++;
        return opened;
    }

    public byte[] readAll() {
        try { return file.readAllBytes(); } catch (IOException closed) { throw new UncheckedIOException(closed); }
    }

    public void close() {
        try { file.close(); } catch (IOException impossible) { throw new UncheckedIOException(impossible); }
        open--;
    }
}
