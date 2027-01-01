package org.agentos.notebook;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.os.ProxyFileDescriptorCallback;
import android.os.storage.StorageManager;
import android.system.ErrnoException;
import android.system.OsConstants;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collection;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** An image in independently sealed blocks, so a reader can seek without a plain copy ever reaching the disk. */
final class SealedImage {
    static final String NAME = "sealed";
    private static final int BLOCK = 64 * 1024, OVERHEAD = 29, HEADER = 8;
    private static final Set<Reader> OPEN = ConcurrentHashMap.newKeySet();
    private static Handler reader;

    /** Whether the entry an image belongs to may still be shown. */
    @FunctionalInterface
    interface Validity { boolean current() throws IOException; }

    private SealedImage() {}

    private static String place(String id, long size, long block) {
        return "catalog|image|" + id + "|" + size + "|" + block;
    }

    static void write(LibraryCipher cipher, File file, String id, byte[] image) throws IOException {
        try (var out = new FileOutputStream(file)) {
            out.write(ByteBuffer.allocate(HEADER).putLong(image.length).array());
            for (int at = 0, block = 0; at < image.length; at += BLOCK, block++)
                out.write(cipher.seal(place(id, image.length, block),
                        Arrays.copyOfRange(image, at, Math.min(image.length, at + BLOCK))));
            out.getFD().sync();
        }
    }

    static long size(File file) throws IOException {
        try (var in = new RandomAccessFile(file, "r")) { return in.readLong(); }
    }

    static byte[] read(LibraryCipher cipher, File file, String id) throws IOException {
        try (var in = new RandomAccessFile(file, "r")) {
            long size = in.readLong();
            if (size < 0 || size > NotebookStore.MAX_IMAGE_BYTES) throw new IOException("IMAGE_UNAVAILABLE");
            byte[] image = new byte[(int) size];
            if (read(cipher, in, id, size, 0, image, image.length) != image.length) throw new IOException("IMAGE_UNAVAILABLE");
            return image;
        } catch (LibraryAccess.LockedException locked) {
            throw locked;
        } catch (IllegalStateException damaged) {
            throw new IOException("IMAGE_UNAVAILABLE", damaged);
        }
    }

    private static int read(LibraryCipher cipher, RandomAccessFile in, String id, long size, long offset, byte[] into,
            int wanted) throws IOException {
        int done = 0;
        while (done < wanted && offset + done < size) {
            long block = (offset + done) / BLOCK;
            int length = (int) Math.min(BLOCK, size - block * BLOCK);
            byte[] sealed = new byte[length + OVERHEAD];
            in.seek(HEADER + block * (BLOCK + OVERHEAD));
            in.readFully(sealed);
            byte[] plain = cipher.open(place(id, size, block), sealed);
            int from = (int) (offset + done - block * BLOCK), count = Math.min(wanted - done, length - from);
            System.arraycopy(plain, from, into, done, count);
            done += count;
        }
        return done;
    }

    /** Ends descriptors already handed out, for good: unlocking or restoring the entry does not revive them. */
    static void close(Collection<String> ids) {
        for (Reader open : OPEN) if (ids.contains(open.id)) open.ended = true;
    }

    static void closeAll() { for (Reader open : OPEN) open.ended = true; }

    /** Every read asks again whether the phone is unlocked and the entry is still there. */
    static final class Reader extends ProxyFileDescriptorCallback {
        private final Context context;
        private final LibraryCipher cipher;
        private final RandomAccessFile file;
        private final String id;
        private final long size;
        private final Validity validity;
        private volatile boolean ended;

        Reader(Context context, LibraryCipher cipher, File file, String id, Validity validity) throws IOException {
            this.context = context;
            this.cipher = cipher;
            this.id = id;
            this.file = new RandomAccessFile(file, "r");
            this.validity = validity;
            size = this.file.readLong();
            OPEN.add(this);
        }

        @Override public long onGetSize() { return size; }

        @Override public int onRead(long offset, int length, byte[] data) throws ErrnoException {
            try {
                if (ended || !LibraryAccess.readable(context) || !validity.current())
                    throw new ErrnoException("read", OsConstants.EACCES);
                return read(cipher, file, id, size, offset, data, length);
            } catch (LibraryAccess.LockedException locked) {
                throw new ErrnoException("read", OsConstants.EACCES);
            } catch (IOException | IllegalStateException damaged) {
                throw new ErrnoException("read", OsConstants.EIO);
            }
        }

        @Override public void onRelease() {
            OPEN.remove(this);
            try { file.close(); } catch (IOException ignored) { /* The descriptor is already gone. */ }
        }
    }

    static ParcelFileDescriptor descriptor(Context context, LibraryCipher cipher, File file, String id, Validity validity)
            throws IOException {
        synchronized (SealedImage.class) {
            if (reader == null) {
                var thread = new HandlerThread("library-images");
                thread.start();
                reader = new Handler(thread.getLooper());
            }
        }
        Reader opened = new Reader(context, cipher, file, id, validity);
        try {
            return context.getSystemService(StorageManager.class).openProxyFileDescriptor(
                    ParcelFileDescriptor.MODE_READ_ONLY, opened, reader);
        } catch (IOException | RuntimeException refused) {
            opened.onRelease();
            throw refused;
        }
    }
}
