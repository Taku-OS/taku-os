package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.*;

/** Path and file identity checks for the pictures a turn submits and the subject crops it saves. */
final class GeneratedFiles {
    static final GeneratedFiles DEVICE = new GeneratedFiles(Paths.get("/data/local/agentos"), 32, 64L << 20);
    private static final long IMAGE_LIMIT = 16L << 20, SOURCE_LIMIT = 24L << 20;
    /** ComposerAttachments stores every attachment under a fresh {@code UUID.randomUUID()}. */
    private static final Pattern ATTACHMENT_ID = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
    private final Path root, work, printerWorkspaces, generated, input, attachments;
    private final File ledgerFile;
    private final int cropCount;
    private final long cropBytes;

    GeneratedFiles(Path root, int cropCount, long cropBytes) {
        this.root = root;
        work = root.resolve("work");
        printerWorkspaces = work.resolve("printer-workspaces");
        generated = work.resolve("3d");
        input = generated.resolve("input");
        attachments = root.resolve("runtime/composer-attachments");
        // Broker-only storage: the agent can write work/3d/input but not this record of what the broker wrote there.
        ledgerFile = root.resolve("private/subject-crops.json").toFile();
        this.cropCount = cropCount;
        this.cropBytes = cropBytes;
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

    /**
     * The directory under work/ where [thread]'s printer files belong:
     * work/printer-workspaces/t-<first 24 hex digits of SHA-256(thread)>. It follows from the trusted
     * thread id alone, so it is the same after a broker restart and needs no table; two conversations
     * never share one. A blank thread id has none.
     */
    Path printerWorkspace(String thread) throws IOException {
        if (thread == null || thread.isBlank()) throw new IOException("PATH_NOT_ALLOWED");
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(thread.getBytes(StandardCharsets.UTF_8));
            return printerWorkspaces.resolve("t-" + HexFormat.of().formatHex(digest).substring(0, 24));
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            throw new IOException("PATH_NOT_ALLOWED", unavailable);
        }
    }

    /**
     * A file the agent names for a broker tool to read: a composer attachment (at most [attachmentLimit]
     * bytes; the caller still checks that this conversation attached it), or a regular file reached
     * without links strictly inside [workspaceRoot] (at most [workLimit]), a directory strictly under
     * work/ other than work/ itself. Reading it later fails if it is no longer this file.
     *
     * <p>Ownership contract: every Codex thread runs with the shared cwd work/ and the
     * danger-full-access sandbox, so the file system gives conversations no isolation of their own and
     * the caller's cwd proves nothing. A broker tool therefore accepts only this conversation's
     * attachments or its own workspace (see {@link #printerWorkspace}), never the shared work/ or tmp/.
     * This keeps one conversation from naming another's files by path; it does not stop a shell in
     * another conversation from writing into this workspace. The real boundary for a physical action
     * stays the trusted UI confirmation card and the conversation's permission mode.
     */
    FileRef agentFile(String raw, Path workspaceRoot, long workLimit, long attachmentLimit) throws IOException {
        Path source = path(raw);
        if (attachments.equals(source.getParent())) {
            if (!ATTACHMENT_ID.matcher(source.getFileName().toString()).matches()) throw new IOException("PATH_NOT_ALLOWED");
            return inspect(source, attachmentLimit);
        }
        boolean ownWorkspace = workspaceRoot != null && workspaceRoot.isAbsolute() && workspaceRoot.equals(workspaceRoot.normalize())
                && workspaceRoot.startsWith(work) && !workspaceRoot.equals(work)
                && source.startsWith(workspaceRoot) && !source.equals(workspaceRoot);
        if (!ownWorkspace) throw new IOException("PATH_NOT_ALLOWED");
        return inspect(source, workLimit);
    }

    /** Whether [ref] is a composer attachment, stored under an opaque name without its original extension. */
    boolean attached(FileRef ref) {
        return attachments.equals(ref.path().getParent());
    }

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
    void unchanged(FileRef ref) throws IOException {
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

    /** A crop this broker wrote: its file as written, its content's hash, and when a turn last used it. */
    private record Crop(String path, String hash, String key, long size, long modified, long used) {
        static Crop of(FileRef file, String hash, long used) {
            return new Crop(file.path().toString(), hash, file.key().toString(), file.size(),
                    file.modified().to(TimeUnit.NANOSECONDS), used);
        }
        Crop usedAt(long now) { return new Crop(path, hash, key, size, modified, now); }
        boolean is(FileRef file) {
            return key.equals(file.key().toString()) && size == file.size() && modified == file.modified().to(TimeUnit.NANOSECONDS);
        }
        JSONObject json() throws Exception {
            return new JSONObject().put("path", path).put("hash", hash).put("key", key).put("size", size)
                    .put("modified", modified).put("used", used);
        }
        static Crop from(JSONObject json) throws Exception {
            return new Crop(json.getString("path"), json.getString("hash"), json.getString("key"), json.getLong("size"),
                    json.getLong("modified"), json.getLong("used"));
        }
    }

    // Guarded by this. Holders live only in memory: no turn outlives the broker, so after a restart
    // every recorded crop is unheld and the ledger alone restores ownership and the budget.
    private Map<String, Crop> ledger;
    private final Map<String, List<BooleanSupplier>> holders = new LinkedHashMap<>();

    /**
     * Saves a subject crop for [holder] under work/3d/input. The same picture saved again is the
     * same file, now also held by [holder]. Otherwise room is made within the crop budget by
     * deleting the least recently used crops no live holder needs, and the crop is refused
     * (CROP_STORAGE_FULL) when held crops fill the budget. Only files this broker recorded writing,
     * still exactly as written, are ever deleted: photos staged by hand stay untouched.
     */
    synchronized Path saveInput(byte[] jpeg, BooleanSupplier holder) throws Exception {
        if (!holder.getAsBoolean()) throw new IOException("TURN_NOT_ACTIVE");
        if (jpeg.length == 0 || jpeg.length > IMAGE_LIMIT) throw new IOException("INVALID_FILE_SIZE");
        for (Path dir : List.of(work, generated, input)) {
            if (!Files.exists(dir, NOFOLLOW_LINKS)) {
                try { Files.createDirectory(dir); } catch (FileAlreadyExistsException concurrent) { /* Check below. */ }
            }
            if (!Files.isDirectory(dir, NOFOLLOW_LINKS) || !dir.toRealPath().equals(dir))
                throw new IOException("PATH_NOT_ALLOWED");
        }
        reconcile();
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(jpeg));
        long now = System.currentTimeMillis();
        for (Crop crop : ledger.values())
            if (crop.hash().equals(hash)) return Paths.get(use(crop, holder, now).path());
        // Choose every crop to evict before deleting any: a crop that will not fit costs no files.
        List<Crop> evicted = new ArrayList<>();
        int count = ledger.size();
        long bytes = ledger.values().stream().mapToLong(Crop::size).sum();
        for (Crop crop : ledger.values().stream().filter(crop -> !holders.containsKey(crop.path()))
                .sorted(Comparator.comparingLong(Crop::used)).toList()) {
            if (count < cropCount && bytes + jpeg.length <= cropBytes) break;
            evicted.add(crop);
            count--;
            bytes -= crop.size();
        }
        if (count >= cropCount || bytes + jpeg.length > cropBytes) throw new IOException("CROP_STORAGE_FULL");
        for (Crop crop : evicted) {
            if (current(crop)) Files.deleteIfExists(Paths.get(crop.path()));
            ledger.remove(crop.path());
        }
        Path file = input.resolve(UUID.randomUUID() + ".jpg");
        SeekableByteChannel created = open(file, Set.of(WRITE, CREATE_NEW, NOFOLLOW_LINKS));
        try (OutputStream out = Channels.newOutputStream(created)) {
            out.write(jpeg);
        } catch (IOException failure) {
            if (input.toRealPath().equals(input)) Files.deleteIfExists(file);
            throw failure;
        }
        Crop crop = Crop.of(inspect(file, IMAGE_LIMIT), hash, now);
        try {
            use(crop, holder, now);
        } catch (Exception unrecorded) {
            ledger.remove(crop.path());
            holders.remove(crop.path());
            if (crop.is(identity(file))) Files.deleteIfExists(file);
            throw unrecorded;
        }
        return file;
    }

    /**
     * A later turn that hands recorded crops to a service upload holds them for the rest of that
     * turn and marks them used now. Paths that are not recorded crops are left alone.
     */
    synchronized void hold(Collection<String> paths, BooleanSupplier holder) throws Exception {
        if (!holder.getAsBoolean() || paths.isEmpty()) return;
        reconcile();
        long now = System.currentTimeMillis();
        for (String path : paths) {
            Crop crop = ledger.get(path);
            if (crop != null) use(crop, holder, now);
        }
    }

    // The ledger stays in order of use, so crops used in the same millisecond still evict oldest first.
    private Crop use(Crop crop, BooleanSupplier holder, long now) throws Exception {
        Crop used = crop.usedAt(now);
        ledger.remove(used.path());
        ledger.put(used.path(), used);
        holders.computeIfAbsent(used.path(), path -> new ArrayList<>()).add(holder);
        persist();
        return used;
    }

    private boolean current(Crop crop) {
        try { return crop.is(identity(Paths.get(crop.path()))); } catch (IOException gone) { return false; }
    }

    /** Drops crops that are gone or were replaced (they are no longer ours) and holders that ended. */
    private void reconcile() throws Exception {
        if (ledger == null) ledger = load();
        ledger.values().removeIf(crop -> !current(crop));
        holders.keySet().retainAll(ledger.keySet());
        holders.values().forEach(list -> list.removeIf(holder -> !holder.getAsBoolean()));
        holders.values().removeIf(List::isEmpty);
    }

    // An unreadable ledger is treated as empty: its crops then stay on disk outside the budget,
    // which keeps every file rather than risking deleting one that is not ours.
    private Map<String, Crop> load() {
        Map<String, Crop> loaded = new LinkedHashMap<>();
        if (!ledgerFile.isFile()) return loaded;
        try {
            JSONArray crops = new JSONObject(TaskBroker.read(ledgerFile)).getJSONArray("crops");
            for (int i = 0; i < crops.length(); i++) {
                Crop crop = Crop.from(crops.getJSONObject(i));
                loaded.put(crop.path(), crop);
            }
        } catch (Exception unreadable) {
            loaded.clear();
        }
        return loaded;
    }

    private void persist() throws Exception {
        JSONArray crops = new JSONArray();
        for (Crop crop : ledger.values()) crops.put(crop.json());
        TaskBroker.write(ledgerFile, new JSONObject().put("crops", crops).toString());
    }
}
