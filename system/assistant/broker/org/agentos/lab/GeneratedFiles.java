package org.agentos.lab;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.*;

/** Path and file identity checks for the pictures a turn submits and the subject crops it saves. */
final class GeneratedFiles {
    static final GeneratedFiles DEVICE = new GeneratedFiles(Paths.get("/data/local/agentos"));
    private static final long IMAGE_LIMIT = 16L << 20, SOURCE_LIMIT = 24L << 20;
    private final Path root, work, generated, input, attachments;

    GeneratedFiles(Path root) {
        this.root = root;
        work = root.resolve("work");
        generated = work.resolve("3d");
        input = generated.resolve("input");
        attachments = root.resolve("runtime/composer-attachments");
    }

    private static Path path(String raw) throws IOException {
        if (raw == null || !raw.startsWith("/") || raw.length() > 1024 || raw.indexOf('\\') >= 0
                || raw.chars().anyMatch(Character::isISOControl)) throw new IOException("PATH_NOT_ALLOWED");
        Path path = Paths.get(raw);
        if (!raw.equals(path.normalize().toString())) throw new IOException("PATH_NOT_ALLOWED");
        return path;
    }

    /** A picture a turn submitted, and its file as it was then: null unless it was a readable attachment. */
    record Submitted(String path, FileRef file) {}

    List<Submitted> submitted(List<String> paths) {
        List<Submitted> pictures = new ArrayList<>();
        for (String raw : paths) {
            FileRef file;
            try { file = attachment(raw); } catch (IOException notAttachment) { file = null; }
            pictures.add(new Submitted(raw, file));
        }
        return List.copyOf(pictures);
    }

    // New tasks freeze the invocation as context.png. Steers use the composer file directly.
    private FileRef attachment(String raw) throws IOException {
        Path source = path(raw);
        boolean attached = attachments.equals(source.getParent())
                || root.relativize(source).toString().matches("runtime/tasks/[0-9]{1,20}/context[.]png");
        if (!attached) throw new IOException("PATH_NOT_ALLOWED");
        return inspect(source, SOURCE_LIMIT);
    }

    /**
     * The picture a subject crop reads: only one the user chose for this turn. Files under work/ or
     * tmp/ may belong to earlier tasks, so a path is accepted only when this turn submitted it, and
     * reading it later fails if the file is no longer the one submitted.
     */
    FileRef source(String raw, List<Submitted> submitted) throws IOException {
        if (submitted.isEmpty()) throw new IOException("IMAGE_NOT_ATTACHED");
        Submitted picture;
        if (raw.matches("image:[1-9]")) {
            int index = raw.charAt(6) - '1';
            if (index >= submitted.size()) throw new IOException("IMAGE_NOT_ATTACHED");
            picture = submitted.get(index);
        } else {
            picture = submitted.stream().filter(candidate -> candidate.path().equals(raw)).findFirst()
                    .orElseThrow(() -> new IOException("PATH_NOT_ALLOWED"));
        }
        if (picture.file() == null) throw new IOException("PATH_NOT_ALLOWED");
        return picture.file();
    }

    record FileRef(Path path, Object key, long size, FileTime modified) {}

    private FileRef identity(Path file) throws IOException {
        if (!file.startsWith(root) || !file.toRealPath().equals(file)) throw new IOException("PATH_NOT_ALLOWED");
        BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW_LINKS);
        if (!attrs.isRegularFile() || attrs.fileKey() == null) throw new IOException("PATH_NOT_ALLOWED");
        return new FileRef(file, attrs.fileKey(), attrs.size(), attrs.lastModifiedTime());
    }

    private FileRef inspect(Path file, long limit) throws IOException {
        FileRef ref = identity(file);
        if (ref.size() <= 0 || ref.size() > limit) throw new IOException("INVALID_FILE_SIZE");
        return ref;
    }

    // A file replaced since its identity was taken is reported as changed, whatever its new size.
    private void unchanged(FileRef ref) throws IOException {
        if (!ref.equals(identity(ref.path()))) throw new IOException("ARTIFACT_CHANGED");
    }

    // Open relative to directory descriptors, including work itself. As in TakuServices, a host
    // JVM without SecureDirectoryStream may use ordinary NIO. On Android we must fail closed.
    private SeekableByteChannel open(Path file, Set<OpenOption> options) throws IOException {
        try (DirectoryStream<Path> base = Files.newDirectoryStream(root)) {
            if (base instanceof SecureDirectoryStream<Path> secure)
                return openAt(secure, root.relativize(file), options);
            if ("Dalvik".equalsIgnoreCase(System.getProperty("java.vm.name"))) throw new IOException("STORAGE_ERROR");
            return Files.newByteChannel(file, options);
        }
    }

    private static SeekableByteChannel openAt(SecureDirectoryStream<Path> dir, Path path, Set<OpenOption> options)
            throws IOException {
        if (path.getNameCount() == 1) return dir.newByteChannel(path, options);
        try (SecureDirectoryStream<Path> child = dir.newDirectoryStream(path.getName(0), NOFOLLOW_LINKS)) {
            return openAt(child, path.subpath(1, path.getNameCount()), options);
        }
    }

    InputStream read(FileRef ref) throws IOException {
        unchanged(ref);
        SeekableByteChannel channel = open(ref.path(), Set.of(READ, NOFOLLOW_LINKS));
        try {
            unchanged(ref);
            return Channels.newInputStream(channel);
        } catch (IOException failure) {
            channel.close();
            throw failure;
        }
    }

    byte[] image(FileRef ref) throws IOException {
        try (InputStream in = read(ref)) {
            byte[] data = new byte[(int) ref.size()];
            if (in.readNBytes(data, 0, data.length) != data.length) throw new IOException("ARTIFACT_CHANGED");
            return data;
        }
    }

    Path saveInput(byte[] jpeg) throws IOException {
        if (jpeg.length == 0 || jpeg.length > IMAGE_LIMIT) throw new IOException("INVALID_FILE_SIZE");
        for (Path dir : List.of(work, generated, input)) {
            if (!Files.exists(dir, NOFOLLOW_LINKS)) {
                try { Files.createDirectory(dir); } catch (FileAlreadyExistsException concurrent) { /* Check below. */ }
            }
            if (!Files.isDirectory(dir, NOFOLLOW_LINKS) || !dir.toRealPath().equals(dir))
                throw new IOException("PATH_NOT_ALLOWED");
        }
        Path file = input.resolve(UUID.randomUUID() + ".jpg");
        SeekableByteChannel created = open(file, Set.of(WRITE, CREATE_NEW, NOFOLLOW_LINKS));
        try (OutputStream out = Channels.newOutputStream(created)) {
            out.write(jpeg);
        } catch (IOException failure) {
            if (input.toRealPath().equals(input)) Files.deleteIfExists(file);
            throw failure;
        }
        inspect(file, IMAGE_LIMIT);
        return file;
    }
}
