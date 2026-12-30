// SPDX-License-Identifier: Apache-2.0
package org.agentos.recording;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/** Private, flat per-clip directories. Audio and any companion text share one lifetime. */
final class Clips {
    static final int RATE = 16_000;
    static final int SEGMENT = 60 * RATE * 2;
    static final long LIMIT = 500L * 1024 * 1024;
    private static final int MAX_CLIPS = 320;
    private final Path root;
    private final long budget;

    record Entry(String id, long millis, long durationMs, long gapBeforeMs, long gapAfterMs) {}

    Clips(Path root, long budget) {
        this.root = root;
        this.budget = budget;
    }

    private static void purge(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var files = Files.newDirectoryStream(dir)) {
            for (Path file : files) Files.delete(file);
        }
        Files.delete(dir);
    }

    // Only one writer. Interrupted publication or deletion must never reappear in history.
    synchronized List<Entry> history() throws IOException {
        Files.createDirectories(root);
        purge(root.resolve("trash"));
        purge(root.resolve("pending"));
        List<Entry> entries = new ArrayList<>();
        try (var dirs = Files.newDirectoryStream(root)) {
            for (Path dir : dirs) {
                String id = dir.getFileName().toString();
                if (id.matches("[0-9]{16}-[0-9]{1,19}")) {
                    long bytes = Files.size(dir.resolve("audio.wav")) - 44;
                    Path before = dir.resolve("before");
                    Path gap = dir.resolve("gap");
                    entries.add(new Entry(id, Long.parseLong(id.substring(17)), bytes * 500 / RATE,
                            Files.exists(before) ? ByteBuffer.wrap(Files.readAllBytes(before)).getLong() : 0,
                            Files.exists(gap) ? ByteBuffer.wrap(Files.readAllBytes(gap)).getLong() : 0));
                }
            }
        }
        entries.sort(Comparator.comparing(Entry::id).reversed());
        return entries;
    }

    synchronized void delete(String id) throws IOException {
        if (!id.matches("[0-9]{16}-[0-9]{1,19}")) throw new IllegalArgumentException();
        Path trash = root.resolve("trash");
        purge(trash);
        Files.move(root.resolve(id), trash, StandardCopyOption.ATOMIC_MOVE);
        purge(trash);
    }

    private long size(Entry entry) throws IOException {
        long bytes = 0;
        try (var files = Files.newDirectoryStream(root.resolve(entry.id()))) {
            for (Path file : files) bytes += Files.size(file);
        }
        return bytes;
    }

    void append(byte[] pcm, int count, long at) throws IOException {
        append(pcm, count, at, 0);
    }

    synchronized String append(byte[] pcm, int count, long at, long leadingGap) throws IOException {
        if (count <= 0 || count > pcm.length || count > SEGMENT || count % 2 != 0 ||
                count + 44L > budget || at < 0) throw new IllegalArgumentException();
        List<Entry> entries = history();
        // Sequence, not wall time, determines eviction order when the clock goes backwards.
        long sequence = entries.isEmpty() ? 1 : Long.parseLong(entries.get(0).id().substring(0, 16)) + 1;
        long total = count + 44L + Long.BYTES + (leadingGap > 0 ? Long.BYTES : 0);
        if (total > budget) throw new IllegalArgumentException();
        for (Entry entry : entries) total += size(entry);
        while (total > budget || entries.size() >= MAX_CLIPS) {
            Entry oldest = entries.remove(entries.size() - 1);
            total -= size(oldest);
            delete(oldest.id());
        }
        Path pending = Files.createDirectory(root.resolve("pending"));
        try (OutputStream out = Files.newOutputStream(pending.resolve("audio.wav"))) {
            out.write(header(count));
            out.write(pcm, 0, count);
        }
        if (leadingGap > 0) Files.write(pending.resolve("before"), ByteBuffer.allocate(8).putLong(leadingGap).array());
        String id = String.format(Locale.ROOT, "%016d-%d", sequence, at);
        Files.move(pending, root.resolve(id), StandardCopyOption.ATOMIC_MOVE);
        return id;
    }

    // Only attach a duration to a clip from this capture. No caller, route or app identity.
    synchronized void gapAfter(String id, long durationMs) throws IOException {
        if (id == null || durationMs <= 0) return;
        Path dir = root.resolve(id);
        Path temp = dir.resolve("pending-gap");
        Files.write(temp, ByteBuffer.allocate(8).putLong(durationMs).array());
        Files.move(temp, dir.resolve("gap"), StandardCopyOption.ATOMIC_MOVE);
    }

    private static byte[] header(int bytes) {
        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0x46464952).putInt(36 + bytes).putInt(0x45564157) // RIFF, WAVE
                .putInt(0x20746d66).putInt(16).putShort((short) 1).putShort((short) 1)
                .putInt(RATE).putInt(RATE * 2).putShort((short) 2).putShort((short) 16)
                .putInt(0x61746164).putInt(bytes).array();
    }
}
