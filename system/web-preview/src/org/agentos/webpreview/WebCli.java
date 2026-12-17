package org.agentos.webpreview;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

import android.app.ActivityManager;
import android.content.AttributionSource;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.system.Os;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.channels.Channels;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Runs only as an Android command. No Agent paths, file descriptors or shell commands enter the APK service. */
public final class WebCli {
    private static final String SERVICE = "org.agentos.webpreview";
    private static final String GATEWAY = "org.agentos.assistant.open-access";
    private static final int CHUNK = ProjectUpload.CHUNK;
    private static final String USAGE = "taku-web check | list | history ID | save ID NEW|BASE DIR"
            + " | checkout ID REV NEW_DIR | restore ID BASE REV | preview ID REV PLAN NEW.jpg | evidence ID REV NEW.jpg | deliver ID REV | receipt ID REV";

    // As with LocalAppCli, app_process holds one external provider reference across Binder chunks.
    private static final class Provider implements AutoCloseable {
        private final IBinder token = new Binder();
        private final Class<?> managerType = Class.forName("android.app.IActivityManager");
        private final Object manager = ActivityManager.class.getMethod("getService").invoke(null);
        private final Method invoke = Class.forName("android.content.IContentProvider").getMethod("call",
                AttributionSource.class, String.class, String.class, String.class, Bundle.class);
        private final AttributionSource identity = new AttributionSource.Builder(Process.myUid())
                .setPackageName(Process.myUid() == Process.SYSTEM_UID ? "android"
                        : Process.myUid() == Process.SHELL_UID ? "com.android.shell" : null).build();
        private final Object provider;
        private final String project;
        private final String authority = Process.myUid() == Process.SHELL_UID ? SERVICE : GATEWAY;

        Provider(String project) throws Exception {
            this.project = project;
            Object holder = managerType.getMethod("getContentProviderExternal",
                    String.class, int.class, IBinder.class, String.class)
                    .invoke(manager, authority, 0, token, "taku-web");
            if (holder == null) throw new IOException("WEB_PREVIEW_UNAVAILABLE");
            provider = holder.getClass().getField("provider").get(holder);
        }

        Bundle call(String method, Bundle extras) throws Exception {
            Bundle result = (Bundle) invoke.invoke(provider, identity, authority,
                    authority.equals(SERVICE) ? method : "webPreview/" + method, project, extras);
            if (result == null) throw new IOException("EMPTY_PROVIDER_RESULT");
            if (!result.getBoolean("ok")) throw new IOException(result.getString("error", "PROVIDER_ERROR"));
            return result;
        }

        @Override public void close() throws Exception {
            managerType.getMethod("removeContentProviderExternalAsUser", String.class, IBinder.class, int.class)
                    .invoke(manager, authority, token, 0);
        }
    }

    private static Path path(String value) throws IOException {
        if (value.isBlank()) throw new IOException("INVALID_PATH");
        Path target = Paths.get(value).toAbsolutePath();
        for (Path part : target) if ("..".equals(part.toString())) throw new IOException("INVALID_PATH");
        target = target.normalize();
        if (target.getParent() == null) throw new IOException("INVALID_PATH");
        for (Path p = target.getParent(); p != null; p = p.getParent()) {
            if (!Files.isDirectory(p, NOFOLLOW_LINKS)) throw new IOException("UNSAFE_DIRECTORY");
        }
        return target;
    }

    private static SecureDirectoryStream<Path> directory(Path root) throws IOException {
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) throw new IOException("UNSAFE_DIRECTORY");
        var stream = Files.newDirectoryStream(root);
        if (stream instanceof SecureDirectoryStream<Path> secure) return secure;
        stream.close();
        throw new IOException("SECURE_DIRECTORY_UNAVAILABLE");
    }

    // Resolve each entry relative to a held directory. Reject unsupported files rather than
    // silently snapshotting a different set of sources from what the author requested.
    private static int collect(SecureDirectoryStream<Path> dir, String prefix, Map<String, byte[]> files,
            Map<String, Long> blobs, int remaining) throws Exception {
        for (Path entry : dir) {
            Path name = entry.getFileName();
            String key = prefix + name;
            var attrs = dir.getFileAttributeView(name, BasicFileAttributeView.class, NOFOLLOW_LINKS).readAttributes();
            if (attrs.isDirectory()) {
                if (!ProjectStore.validPath(key + "/a.js")) throw new IOException("INVALID_DIRECTORY");
                try (var child = dir.newDirectoryStream(name, NOFOLLOW_LINKS)) {
                    remaining = collect(child, key + "/", files, blobs, remaining);
                }
                continue;
            }
            if (!attrs.isRegularFile() || Os.lstat(entry.toString()).st_nlink != 1) throw new IOException("INVALID_FILE");
            int limit = ClawAssets.limit(key);
            if (limit != 0) {
                if (attrs.size() < 1 || attrs.size() > limit) throw new IOException("ASSET_LIMIT");
                blobs.put(key, attrs.size());
                continue;
            }
            if (!ProjectStore.validPath(key)) {
                throw new IOException("INVALID_FILE");
            }
            if (files.size() >= ProjectStore.MAX_FILES) throw new IOException("FILE_LIMIT");
            try (var channel = dir.newByteChannel(name, Set.of(READ, NOFOLLOW_LINKS))) {
                byte[] data = Channels.newInputStream(channel).readNBytes(remaining + 1);
                remaining -= data.length;
                if (remaining < 0) throw new IOException("SNAPSHOT_TOO_LARGE");
                files.put(key, data);
            }
        }
        return remaining;
    }

    private static Bundle save(Provider client, String base, Path root) throws Exception {
        Map<String, Long> blobs = new TreeMap<>();
        Map<String, byte[]> files = new TreeMap<>();
        try (var dir = directory(root)) {
            collect(dir, "", files, blobs, ProjectStore.MAX_BYTES);
        }
        if (blobs.values().stream().mapToLong(Long::longValue).sum() > ClawAssets.BATCH_BYTES)
            throw new IOException("ASSET_LIMIT");
        if (!files.containsKey("index.html") || files.get("index.html").length == 0) throw new IOException("MISSING_ENTRY");
        Bundle request = new Bundle();
        request.putString("expected", base.equals("NEW") ? "" : revision(base));
        String upload = client.call("begin", request).getString("upload");
        if (upload == null || upload.isEmpty()) throw new IOException("INVALID_UPLOAD");
        Bundle chunk = new Bundle();
        chunk.putString("upload", upload);
        for (var file : files.entrySet()) {
            chunk.putString("path", file.getKey());
            byte[] data = file.getValue();
            int offset = 0;
            do {
                int end = Math.min(offset + CHUNK, data.length);
                chunk.putInt("offset", offset);
                chunk.putByteArray("bytes", Arrays.copyOfRange(data, offset, end));
                client.call("append", chunk);
                offset = end;
            } while (offset < data.length);
        }
        if (!blobs.isEmpty()) {
            try (var dir = directory(root); var child = dir.newDirectoryStream(Paths.get("claw"), NOFOLLOW_LINKS)) {
                for (var blob : blobs.entrySet()) {
                    Path name = Paths.get(blob.getKey()).getFileName();
                    var attrs = child.getFileAttributeView(name, BasicFileAttributeView.class, NOFOLLOW_LINKS).readAttributes();
                    if (!attrs.isRegularFile() || attrs.size() != blob.getValue()
                            || Os.lstat(root.resolve(blob.getKey()).toString()).st_nlink != 1)
                        throw new IOException("ASSET_CHANGED");
                    chunk.putString("path", blob.getKey());
                    try (var channel = child.newByteChannel(name, Set.of(READ, NOFOLLOW_LINKS))) {
                        var stream = Channels.newInputStream(channel);
                        int offset = 0;
                        while (offset < attrs.size()) {
                            byte[] bytes = stream.readNBytes((int)Math.min(CHUNK, attrs.size() - offset));
                            if (bytes.length == 0) throw new IOException("ASSET_CHANGED");
                            chunk.putInt("offset", offset);
                            chunk.putByteArray("bytes", bytes);
                            client.call("append", chunk);
                            offset += bytes.length;
                        }
                        if (stream.read() != -1) throw new IOException("ASSET_CHANGED");
                    }
                }
            }
        }
        Bundle commit = new Bundle();
        commit.putString("upload", upload);
        return client.call("commit", commit);
    }

    private static void writeNew(Path target, byte[] data) throws IOException {
        var access = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
        try (var dir = directory(target.getParent());
                var out = dir.newByteChannel(target.getFileName(), Set.of(CREATE_NEW, WRITE, NOFOLLOW_LINKS), access)) {
            Channels.newOutputStream(out).write(data);
        }
    }

    private static Bundle checkout(Provider client, Bundle request, Path target) throws Exception {
        Bundle result = client.call("files", request);
        String[] paths = result.getStringArray("paths");
        if (paths == null || paths.length > ProjectStore.MAX_FILES + ClawAssets.MAX_FILES)
            throw new IOException("INVALID_SNAPSHOT");
        Map<String, byte[]> files = new TreeMap<>();
        int remaining = ProjectStore.MAX_BYTES;
        for (String name : paths) {
            if (ClawAssets.limit(name) != 0) continue;
            if (!ProjectStore.validPath(name) || files.containsKey(name)) throw new IOException("INVALID_FILE");
            request.putString("path", name);
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            while (true) {
                request.putInt("offset", data.size());
                Bundle chunk = client.call("read", request);
                byte[] bytes = chunk.getByteArray("bytes");
                boolean eof = chunk.getBoolean("eof");
                if (bytes == null || bytes.length > CHUNK || bytes.length > remaining || (!eof && bytes.length == 0)) {
                    throw new IOException("INVALID_CHUNK");
                }
                remaining -= bytes.length;
                data.write(bytes);
                if (eof) break;
            }
            files.put(name, data.toByteArray());
        }
        if (!files.containsKey("index.html") || files.get("index.html").length == 0) throw new IOException("MISSING_ENTRY");
        Files.createDirectory(target, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        for (var file : files.entrySet()) {
            Path output = target.resolve(file.getKey());
            Files.createDirectories(output.getParent());
            writeNew(output, file.getValue());
        }
        int assetBudget = ClawAssets.BATCH_BYTES;
        for (String name : paths) {
            int limit = ClawAssets.limit(name);
            if (limit == 0) continue;
            Path output = target.resolve(name);
            Files.createDirectories(output.getParent());
            var access = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
            try (var dir = directory(output.getParent());
                    var out = dir.newByteChannel(output.getFileName(), Set.of(CREATE_NEW, WRITE, NOFOLLOW_LINKS), access)) {
                var stream = Channels.newOutputStream(out);
                request.putString("path", name);
                int offset = 0;
                while (true) {
                    request.putInt("offset", offset);
                    Bundle chunk = client.call("read", request);
                    byte[] bytes = chunk.getByteArray("bytes");
                    if (bytes == null || bytes.length == 0 || bytes.length > CHUNK
                            || offset > limit - bytes.length || assetBudget < bytes.length)
                        throw new IOException("INVALID_CHUNK");
                    stream.write(bytes);
                    offset += bytes.length;
                    assetBudget -= bytes.length;
                    if (chunk.getBoolean("eof")) break;
                }
            }
        }
        return result;
    }

    private static String revision(String value) throws IOException {
        if (!ProjectStore.validRevision(value)) throw new IOException("INVALID_REVISION");
        return value;
    }

    private static int run(String[] args) throws Exception {
        int uid = Process.myUid();
        if (uid != 0 && uid != Process.SYSTEM_UID && uid != Process.SHELL_UID) throw new SecurityException("UNTRUSTED_CALLER");
        String method = args.length == 0 ? "" : args[0];
        int length = switch (method) {
            case "check", "list" -> 1;
            case "history" -> 2;
            case "deliver", "receipt" -> 3;
            case "checkout", "save", "restore", "evidence" -> 4;
            case "preview" -> 5;
            default -> -1;
        };
        if (args.length != length) throw new IllegalArgumentException(USAGE);
        String project = length == 1 ? null : args[1];
        if (project != null && !ProjectStore.validProject(project)) throw new IOException("INVALID_PROJECT");

        Looper.prepareMainLooper();
        Object thread = Class.forName("android.app.ActivityThread").getMethod("systemMain").invoke(null);
        Context context = (Context) thread.getClass().getMethod("getSystemContext").invoke(thread);
        String target = uid == Process.SHELL_UID ? SERVICE : GATEWAY;
        String targetPackage = uid == Process.SHELL_UID ? SERVICE : "org.agentos.assistant";
        var info = context.getPackageManager().resolveContentProvider(target, 0);
        if (info == null || !targetPackage.equals(info.packageName) || !target.equals(info.authority)
                || (info.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) == 0) {
            throw new SecurityException("TRUSTED_WEB_PREVIEW_UNAVAILABLE");
        }

        try (Provider client = new Provider(project)) {
            Bundle request = new Bundle();
            if (length >= 3 && !method.equals("save")) {
                request.putString("revision", revision(method.equals("restore") ? args[3] : args[2]));
            }
            Bundle result;
            switch (method) {
                case "save" -> result = save(client, args[2], path(args[3]));
                case "checkout" -> result = checkout(client, request, path(args[3]));
                case "restore" -> {
                    request.putString("expected", revision(args[2]));
                    result = client.call(method, request);
                }
                case "preview", "evidence" -> {
                    Path screenshot = path(args[length - 1]);
                    if (!Files.notExists(screenshot, NOFOLLOW_LINKS)) throw new IOException("OUTPUT_EXISTS");
                    if (method.equals("preview")) request.putString("plan", args[3]);
                    result = client.call(method, request);
                    byte[] jpeg = result.getByteArray("jpeg");
                    if (jpeg == null || jpeg.length == 0) throw new IOException("NO_FRAME");
                    writeNew(screenshot, jpeg);
                }
                default -> result = client.call(method, request);
            }
            System.out.println(result.getString("json", "{}"));
            if (method.equals("deliver")) System.out.println("taku-web-app:" + project + "@" + args[2]);
            return method.equals("preview") && !result.getBoolean("passed") ? 2 : 0;
        }
    }

    public static void main(String[] args) {
        try {
            System.exit(run(args));
        } catch (Exception failure) {
            Throwable cause = failure instanceof InvocationTargetException && failure.getCause() != null
                    ? failure.getCause() : failure;
            System.err.println("taku-web: " + cause);
            System.exit(1);
        }
    }
}
