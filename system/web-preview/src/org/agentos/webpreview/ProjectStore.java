package org.agentos.webpreview;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/** Private to the preview APK. A single atomic catalog switch publishes a complete snapshot. */
final class ProjectStore {
    static final int MAX_BYTES = 2 * 1024 * 1024;
    static final int MAX_FILES = 64;
    private static final int MAX_PATH = 192;
    private static final int MAX_SNAPSHOT = MAX_BYTES + MAX_FILES * (MAX_PATH + 6);
    private static final int MAX_REVISIONS = 128;
    private static final int MAX_PROJECTS = 32;
    private static final long PROJECT_BYTES = 32L * 1024 * 1024;
    // Only the provider process writes. The activity reads atomically published catalogs and immutable files.
    private static final Object WRITERS = new Object();
    private final Path root;

    ProjectStore(File root) {
        this.root = root.toPath();
    }

    static boolean validProject(String name) {
        return name != null && name.matches("[a-z][a-z0-9-]{0,47}");
    }

    static boolean validRevision(String revision) {
        return revision != null && revision.matches("[0-9a-f]{64}");
    }

    static boolean validPath(String path) {
        if (path == null || path.length() > MAX_PATH || path.regionMatches(true, 0, "vendor/", 0, 7)) return false;
        if ("index.html".equals(path)) return true;
        for (String segment : path.split("/", -1)) {
            if (!segment.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,63}")) return false;
        }
        return path.matches(".*[.](css|js|mjs|json|png|jpg|jpeg|webp)");
    }

    String current(String project) throws IOException {
        return catalog(directory(project)).current;
    }

    List<String> history(String project) throws IOException {
        return catalog(directory(project)).revisions;
    }

    List<String> projects() throws IOException {
        List<String> names = new ArrayList<>();
        if (Files.notExists(root, NOFOLLOW_LINKS)) return names;
        requireDirectory(root);
        try (var entries = Files.newDirectoryStream(root)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                // A damaged catalog should not prevent creating or listing unrelated projects.
                if (validProject(name) && Files.isDirectory(entry, NOFOLLOW_LINKS)
                        && Files.isRegularFile(entry.resolve("catalog"), NOFOLLOW_LINKS)) names.add(name);
            }
        }
        Collections.sort(names);
        return names;
    }

    String save(String project, String expectedRevision, Map<String, byte[]> files) throws IOException {
        return save(project, expectedRevision, files, Map.of());
    }

    // Staged paths are owned by the provider. The caller cleans up any that were not consumed.
    String save(String project, String expectedRevision, Map<String, byte[]> files, Map<String, Path> blobs)
            throws IOException {
        synchronized (WRITERS) {
            Path dir = directory(project);
            Catalog state = catalog(dir);
            if (!state.current.equals(expectedRevision)) throw new IOException("REVISION_CONFLICT");
            if (state.current.isEmpty() && projects().size() >= MAX_PROJECTS) throw new IOException("PROJECT_LIMIT");
            byte[] snapshot = encode(files);
            boolean bound = !blobs.isEmpty() || files.containsKey(ClawAssets.MANIFEST);
            Map<String, String> hashes = bound ? ClawAssets.parse(files.get(ClawAssets.MANIFEST)) : Map.of();
            String revision = bound ? ClawAssets.revision(files, blobs, hashes, true) : digest(snapshot);
            if (bound) {
                // A v1 snapshot starts with a two-byte name length <= 192. Mark externalized resources.
                byte[] index = new byte[snapshot.length + 1];
                index[0] = -1;
                System.arraycopy(snapshot, 0, index, 1, snapshot.length);
                snapshot = index;
            }
            Files.createDirectories(dir);
            Path target = dir.resolve(revision);
            boolean known = state.revisions.contains(revision);
            if (!known && state.revisions.size() >= MAX_REVISIONS) throw new IOException("REVISION_LIMIT");
            if (known || Files.exists(target, NOFOLLOW_LINKS)) {
                // Also handles a crash between writing the snapshot and publishing it.
                verified(target, revision);
            } else {
                long size = snapshot.length;
                try (var entries = Files.newDirectoryStream(dir)) {
                    for (Path entry : entries) {
                        if (validRevision(entry.getFileName().toString())) {
                            long used = regularSize(entry);
                            if (used > PROJECT_BYTES - size) throw new IOException("PROJECT_TOO_LARGE");
                            size += used;
                        }
                    }
                }
                if (bound) publishAssets(dir.resolve("blobs"), hashes, blobs);
                publish(target, snapshot);
            }
            if (!known) state.revisions.add(revision);
            if (!revision.equals(state.current)) activate(dir, revision, state.revisions);
            return revision;
        }
    }

    private static void publishAssets(Path dir, Map<String, String> hashes, Map<String, Path> blobs)
            throws IOException {
        Files.createDirectories(dir);
        requireDirectory(dir);
        long remaining = ClawAssets.PROJECT_BYTES;
        try (var entries = Files.newDirectoryStream(dir)) {
            for (Path path : entries) remaining -= regularSize(path);
        }
        for (String name : hashes.keySet()) {
            Path target = dir.resolve(hashes.get(name));
            if (Files.notExists(target, NOFOLLOW_LINKS)) {
                remaining -= regularSize(blobs.get(name));
                if (remaining < 0) throw new IOException("ASSET_PROJECT_LIMIT");
            } else {
                // A damaged prior version must not poison an edit that reuses its bytes.
                if (regularSize(target) != regularSize(blobs.get(name))) throw new IOException("CLAW_HASH_MISMATCH");
            }
        }
        for (String name : hashes.keySet()) {
            Path target = dir.resolve(hashes.get(name));
            try (var channel = java.nio.channels.FileChannel.open(blobs.get(name), java.nio.file.StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            Files.move(blobs.get(name), target, ATOMIC_MOVE, REPLACE_EXISTING);
        }
    }

    record Chunk(byte[] bytes, boolean eof) {}

    record Snapshot(Map<String, byte[]> source, Map<String, Path> blobs) {
        String[] paths() {
            TreeSet<String> names = new TreeSet<>(source.keySet());
            names.addAll(blobs.keySet());
            return names.toArray(new String[0]);
        }

        Chunk read(String path, int start) throws IOException {
            if (path == null || start < 0) throw new IOException("INVALID_CHUNK");
            byte[] data = source.get(path);
            if (data != null) {
                if (start > data.length) throw new IOException("INVALID_CHUNK");
                int end = Math.min(data.length, start + ProjectUpload.CHUNK);
                return new Chunk(Arrays.copyOfRange(data, start, end), end == data.length);
            }
            Path file = blobs.get(path);
            if (file == null) throw new IOException("INVALID_CHUNK");
            try (var input = new java.io.RandomAccessFile(file.toFile(), "r")) {
                long remaining = input.length() - start;
                if (remaining < 0) throw new IOException("INVALID_CHUNK");
                input.seek(start);
                byte[] bytes = new byte[(int)Math.min(ProjectUpload.CHUNK, remaining)];
                input.readFully(bytes);
                return new Chunk(bytes, remaining <= ProjectUpload.CHUNK);
            }
        }
    }

    Map<String, byte[]> read(String project, String revision) throws IOException {
        return open(project, revision).source();
    }

    Snapshot open(String project, String revision) throws IOException {
        Path dir = directory(project);
        requireVersion(catalog(dir), revision);
        return verified(dir.resolve(revision), revision);
    }

    void restore(String project, String expectedRevision, String revision) throws IOException {
        synchronized (WRITERS) {
            Path dir = directory(project);
            Catalog state = catalog(dir);
            if (!state.current.equals(expectedRevision)) throw new IOException("REVISION_CONFLICT");
            requireVersion(state, revision);
            verified(dir.resolve(revision), revision);
            activate(dir, revision, state.revisions);
        }
    }

    private Path directory(String project) throws IOException {
        if (!validProject(project)) throw new IOException("INVALID_PROJECT");
        if (!Files.notExists(root, NOFOLLOW_LINKS)) requireDirectory(root);
        Path dir = root.resolve(project);
        if (!Files.notExists(dir, NOFOLLOW_LINKS)) requireDirectory(dir);
        return dir;
    }

    private static void requireDirectory(Path path) throws IOException {
        if (!Files.isDirectory(path, NOFOLLOW_LINKS)) throw new IOException("INVALID_PROJECT_DIRECTORY");
    }

    private static long regularSize(Path path) throws IOException {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw new IOException("INVALID_STORE_FILE");
        return Files.size(path);
    }

    private static void requireVersion(Catalog state, String revision) throws IOException {
        if (!validRevision(revision) || !state.revisions.contains(revision)) throw new IOException("UNKNOWN_REVISION");
    }

    private record Catalog(String current, List<String> revisions) {}

    private static Catalog catalog(Path dir) throws IOException {
        Path file = dir.resolve("catalog");
        if (Files.notExists(file, NOFOLLOW_LINKS)) return new Catalog("", new ArrayList<>());
        if (regularSize(file) > 65 * (MAX_REVISIONS + 1)) throw new IOException("INVALID_CATALOG");
        List<String> lines = new ArrayList<>(Files.readAllLines(file, US_ASCII));
        if (lines.size() < 2 || lines.size() > MAX_REVISIONS + 1) throw new IOException("INVALID_CATALOG");
        String current = lines.remove(0);
        for (String revision : lines) if (!validRevision(revision)) throw new IOException("INVALID_CATALOG");
        if (!lines.contains(current) || new HashSet<>(lines).size() != lines.size()) throw new IOException("INVALID_CATALOG");
        return new Catalog(current, lines);
    }

    private static void activate(Path dir, String revision, List<String> revisions) throws IOException {
        String catalog = revision + "\n" + String.join("\n", revisions) + "\n";
        publish(dir.resolve("catalog"), catalog.getBytes(US_ASCII));
    }

    private static void publish(Path target, byte[] bytes) throws IOException {
        Path temp = target.resolveSibling(".pending");
        Files.deleteIfExists(temp); // Only our private staging file, left behind if a writer was killed.
        try {
            try (FileOutputStream out = new FileOutputStream(temp.toFile())) {
                out.write(bytes);
                out.getFD().sync();
            }
            Files.move(temp, target, ATOMIC_MOVE, REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    // Sorted, length-prefixed virtual files. No user-supplied path becomes a disk path.
    private static byte[] encode(Map<String, byte[]> files) throws IOException {
        if (files == null || files.size() > MAX_FILES) throw new IOException("FILE_LIMIT");
        if (files.get("index.html") == null || files.get("index.html").length == 0) throw new IOException("MISSING_ENTRY");
        int remaining = MAX_BYTES, metadata = 0;
        Map<String, byte[]> sorted = new TreeMap<>();
        for (var entry : files.entrySet()) {
            String name = entry.getKey();
            byte[] data = entry.getValue();
            if (!validPath(name) || ClawAssets.limit(name) > 0 || data == null) throw new IOException("INVALID_FILE");
            remaining -= data.length;
            if (remaining < 0) throw new IOException("SNAPSHOT_TOO_LARGE");
            metadata += name.length() + 6; // ASCII path with a two-byte length, then a four-byte size.
            sorted.put(name, data);
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(MAX_BYTES - remaining + metadata);
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            for (var entry : sorted.entrySet()) {
                out.writeUTF(entry.getKey());
                out.writeInt(entry.getValue().length);
                out.write(entry.getValue());
            }
        }
        return bytes.toByteArray();
    }

    private static String digest(byte[] bytes) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes);
            return String.format(Locale.ROOT, "%064x", new BigInteger(1, hash));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static Snapshot verified(Path file, String revision) throws IOException {
        if (regularSize(file) > MAX_SNAPSHOT + 1) throw new IOException("SNAPSHOT_TOO_LARGE");
        byte[] snapshot = Files.readAllBytes(file);
        if (snapshot.length > 1 && snapshot[0] == -1) {
            Map<String, byte[]> source = decode(Arrays.copyOfRange(snapshot, 1, snapshot.length));
            Map<String, String> hashes = ClawAssets.parse(source.get(ClawAssets.MANIFEST));
            Path dir = file.resolveSibling("blobs");
            requireDirectory(dir);
            Map<String, Path> blobs = new HashMap<>();
            hashes.forEach((name, hash) -> blobs.put(name, dir.resolve(hash)));
            if (!revision.equals(ClawAssets.revision(source, blobs, hashes, false)))
                throw new IOException("SNAPSHOT_CORRUPTED");
            return new Snapshot(source, blobs);
        }
        if (!digest(snapshot).equals(revision)) throw new IOException("SNAPSHOT_CORRUPTED");
        return new Snapshot(decode(snapshot), Map.of());
    }

    private static Map<String, byte[]> decode(byte[] bytes) throws IOException {
        Map<String, byte[]> files = new LinkedHashMap<>();
        int remaining = MAX_BYTES;
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            while (in.available() > 0) {
                String path = in.readUTF();
                int size = in.readInt();
                if (files.size() >= MAX_FILES || !validPath(path) || files.containsKey(path)
                        || size < 0 || size > remaining || size > in.available()) throw new IOException("INVALID_SNAPSHOT");
                byte[] content = new byte[size];
                in.readFully(content);
                files.put(path, content);
                remaining -= size;
            }
        }
        if (!files.containsKey("index.html") || files.get("index.html").length == 0) throw new IOException("MISSING_ENTRY");
        return files;
    }
}
