package org.agentos.assistant;

import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.Closeable;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.InvalidPathException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.Path;
import java.util.List;

/** A bounded image input; every path component and the final input are pinned by open FDs. */
final class PhotosSource implements Closeable {
    private static final List<Path> ROOTS = List.of(Path.of("/data/local/agentos/work"), Path.of("/data/local/agentos/tmp"));
    final long size;
    final PhotosLogic.ImageFormat format;
    private final InputStream input;

    static PhotosSource open(String source) throws IOException { return openWithin(source, ROOTS); }

    // Separate roots let host tests exercise the real traversal in an isolated temporary tree.
    static PhotosSource openWithin(String source, List<Path> roots) throws IOException {
        Path path;
        try { path = Path.of(source == null ? "" : source); }
        catch (InvalidPathException invalid) { throw new IOException("PHOTO_INVALID_SOURCE"); }
        Path matchedRoot = roots.stream().filter(root -> !path.equals(root) && path.startsWith(root)).findFirst().orElse(null);
        if (!path.isAbsolute() || !path.normalize().equals(path) || matchedRoot == null)
            throw new IOException("PHOTO_INVALID_SOURCE");
        Path relative = matchedRoot.relativize(path);
        // Pin the matched allowed root directly (/data/local/agentos/work or /data/local/agentos/tmp,
        // both 0700 system:system taku_data_file); ancestors like /data/local are 0751 root:shell
        // (search-only) and unreadable under Linux DAC + SELinux. Public android.jar has no openat
        // or O_DIRECTORY; O_NOFOLLOW + fstat verifies each step, and O_NONBLOCK avoids FIFO stalls.
        ParcelFileDescriptor parent = openPinned(matchedRoot.toString(), true);
        try {
            for (int i = 0; i < relative.getNameCount() - 1; i++) {
                ParcelFileDescriptor next = openPinned(child(parent, relative.getName(i).toString()), true);
                ParcelFileDescriptor previous = parent; parent = next; previous.close();
            }
            ParcelFileDescriptor file = openPinned(child(parent, relative.getFileName().toString()), false);
            ParcelFileDescriptor.AutoCloseInputStream input = new ParcelFileDescriptor.AutoCloseInputStream(file);
            try {
                StructStat stat = Os.fstat(file.getFileDescriptor());
                if (stat.st_size < 1 || stat.st_size > PhotosLogic.MAX_BYTES) throw new IOException("PHOTO_SIZE_LIMIT");
                PhotosLogic.ImageFormat format = PhotosLogic.sniffImage(input.readNBytes(16));
                Os.lseek(file.getFileDescriptor(), 0, OsConstants.SEEK_SET);
                return new PhotosSource(input, stat.st_size, format);
            } catch (ErrnoException failure) {
                input.close(); throw new IOException("PHOTO_INVALID_SOURCE", failure);
            } catch (IOException | RuntimeException failure) {
                try { input.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
        } finally { parent.close(); }
    }

    /** Pin the public root itself: Android ancestors may be searchable but not readable. */
    interface AlbumIo {
        default void create(Path path) throws IOException { Files.createDirectory(path); }
        default BasicFileAttributes attributes(Path path, boolean noFollow) throws IOException {
            return Files.readAttributes(path, BasicFileAttributes.class,
                    noFollow ? new LinkOption[]{LinkOption.NOFOLLOW_LINKS} : new LinkOption[0]);
        }
    }

    static boolean createAlbum(Path root, String album) throws IOException {
        return createAlbum(root, album, new AlbumIo() {});
    }

    static boolean createAlbum(Path root, String album, AlbumIo io) throws IOException {
        album = PhotosLogic.album(album);
        try {
            try { io.create(root); }
            catch (FileAlreadyExistsException existing) { /* Validate without following links below. */ }
            directory(root, io);
            try (ParcelFileDescriptor pinned = openPinned(root.toString(), true)) {
                Path target = Path.of(child(pinned, album));
                boolean created;
                try { io.create(target); created = true; }
                catch (FileAlreadyExistsException existing) { created = false; }
                directory(target, io);
                // Reject a root replacement during the operation instead of claiming a visible album.
                BasicFileAttributes live = directory(root, io);
                BasicFileAttributes held = io.attributes(Path.of("/proc/self/fd/" + pinned.getFd()), false);
                if (live.fileKey() == null || !live.fileKey().equals(held.fileKey())) throw new IOException("PHOTO_INVALID_ALBUM");
                return created;
            }
        } catch (IOException failure) {
            if ("PHOTO_SYMLINK_REJECTED".equals(failure.getMessage())) throw failure;
            throw new IOException("PHOTO_INVALID_ALBUM", failure);
        }
    }

    private static BasicFileAttributes directory(Path path, AlbumIo io) throws IOException {
        BasicFileAttributes attributes = io.attributes(path, true);
        if (attributes.isSymbolicLink()) throw new IOException("PHOTO_SYMLINK_REJECTED");
        if (!attributes.isDirectory()) throw new IOException("PHOTO_INVALID_ALBUM");
        return attributes;
    }

    private static String child(ParcelFileDescriptor parent, String segment) {
        return "/proc/self/fd/" + parent.getFd() + "/" + segment;
    }

    private static ParcelFileDescriptor openPinned(String path, boolean directory) throws IOException {
        try {
            FileDescriptor fd = Os.open(path, OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW
                    | OsConstants.O_CLOEXEC | OsConstants.O_NONBLOCK, 0);
            try {
                StructStat stat = Os.fstat(fd);
                if (directory ? !OsConstants.S_ISDIR(stat.st_mode) : !OsConstants.S_ISREG(stat.st_mode))
                    throw new IOException("PHOTO_INVALID_SOURCE");
                return ParcelFileDescriptor.dup(fd);
            } finally { Os.close(fd); }
        } catch (ErrnoException failure) { throw new IOException("PHOTO_INVALID_SOURCE", failure); }
    }

    void copyTo(OutputStream output) throws IOException {
        byte[] buffer = new byte[32768];
        long copied = 0;
        for (int count; (count = input.read(buffer)) != -1;) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("OPERATION_CANCELLED");
            copied += count;
            if (copied > size) throw new IOException("PHOTO_SOURCE_CHANGED");
            output.write(buffer, 0, count);
        }
        if (copied != size) throw new IOException("PHOTO_SOURCE_CHANGED");
    }

    private PhotosSource(InputStream input, long size, PhotosLogic.ImageFormat format) {
        this.input = input; this.size = size; this.format = format;
    }
    @Override public void close() throws IOException { input.close(); }
}
