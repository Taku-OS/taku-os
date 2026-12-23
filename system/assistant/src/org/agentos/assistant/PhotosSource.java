package org.agentos.assistant;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Objects;

/** A bounded image input; a caller path is never forwarded to MediaStore. */
final class PhotosSource implements Closeable {
    private static final List<Path> ROOTS = List.of(Path.of("/data/local/agentos/work"), Path.of("/data/local/agentos/tmp"));
    final long size;
    final PhotosLogic.ImageFormat format;
    private final InputStream input;

    static PhotosSource open(String source) throws IOException { return openWithin(source, ROOTS); }

    // Separate roots let host tests exercise the real path checks in an isolated temporary tree.
    static PhotosSource openWithin(String source, List<Path> roots) throws IOException {
        Path path;
        try { path = Path.of(source == null ? "" : source); }
        catch (InvalidPathException invalid) { throw new IOException("PHOTO_INVALID_SOURCE"); }
        BasicFileAttributes before = validate(path, roots);
        if (before.size() < 1 || before.size() > PhotosLogic.MAX_BYTES) throw new IOException("PHOTO_SIZE_LIMIT");
        SeekableByteChannel channel = Files.newByteChannel(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
        try {
            BasicFileAttributes after = validate(path, roots);
            if (!Objects.equals(before.fileKey(), after.fileKey()) || before.size() != after.size()
                    || !before.lastModifiedTime().equals(after.lastModifiedTime()) || channel.size() != before.size())
                throw new IOException("PHOTO_INVALID_SOURCE");
            InputStream input = Channels.newInputStream(channel);
            PhotosLogic.ImageFormat format = PhotosLogic.sniffImage(input.readNBytes(16));
            channel.position(0);
            return new PhotosSource(input, before.size(), format);
        } catch (IOException | RuntimeException failure) {
            try { channel.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private static BasicFileAttributes validate(Path path, List<Path> roots) throws IOException {
        if (!path.isAbsolute() || !path.normalize().equals(path)
                || roots.stream().noneMatch(root -> !path.equals(root) && path.startsWith(root)))
            throw new IOException("PHOTO_INVALID_SOURCE");
        for (Path part = path; part != null; part = part.getParent())
            if (Files.isSymbolicLink(part)) throw new IOException("PHOTO_INVALID_SOURCE");
        try {
            if (!path.toFile().getCanonicalFile().toPath().equals(path)) throw new IOException("PHOTO_INVALID_SOURCE");
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile()) throw new IOException("PHOTO_INVALID_SOURCE");
            return attrs;
        } catch (IOException invalid) { throw new IOException("PHOTO_INVALID_SOURCE"); }
    }

    void copyTo(OutputStream output) throws IOException {
        byte[] buffer = new byte[32768];
        long copied = 0;
        for (int count; (count = input.read(buffer)) != -1;) {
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
