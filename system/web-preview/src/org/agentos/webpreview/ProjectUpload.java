package org.agentos.webpreview;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;

/** Provider-private upload. Source is small, but assets are streamed directly to private staging. */
final class ProjectUpload {
    static final int CHUNK = 96 * 1024;
    final int uid;
    final String project, expected;
    final long deadline;
    final Map<String, ByteArrayOutputStream> files = new HashMap<>();
    final Map<String, Path> blobs = new HashMap<>();
    int size, blobBytes;

    ProjectUpload(int uid, String project, String expected, long deadline) {
        this.uid = uid;
        this.project = project;
        this.expected = expected;
        this.deadline = deadline;
    }

    void discard() throws IOException {
        for (Path path : blobs.values()) Files.deleteIfExists(path);
    }

    void append(Path staging, String path, int offset, byte[] bytes) throws IOException {
        int limit = ClawAssets.limit(path);
        if (limit != 0) {
            if (staging == null) throw new IOException("STAGING_UNAVAILABLE");
            if (bytes == null || bytes.length == 0 || bytes.length > CHUNK || offset < 0
                    || offset > limit - bytes.length || blobBytes > ClawAssets.BATCH_BYTES - bytes.length)
                throw new IOException("ASSET_LIMIT");
            Path file = blobs.get(path);
            if (file == null) {
                file = Files.createTempFile(staging, "asset-", ".part");
                blobs.put(path, file);
            }
            if (Files.size(file) != offset) throw new IOException("INVALID_OFFSET");
            Files.write(file, bytes, StandardOpenOption.APPEND);
            blobBytes += bytes.length;
            return;
        }
        if (!ProjectStore.validPath(path) || bytes == null || bytes.length > CHUNK
                || size + bytes.length > ProjectStore.MAX_BYTES) throw new IOException("INVALID_CHUNK");
        ByteArrayOutputStream file = files.computeIfAbsent(path, name -> new ByteArrayOutputStream());
        if (files.size() > ProjectStore.MAX_FILES || offset != file.size()) throw new IOException("INVALID_OFFSET");
        file.write(bytes);
        size += bytes.length;
    }
}
