// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant;

import android.content.Context;
import android.os.SystemClock;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/** A signed-UI submission and a live Broker tool dispatch must independently agree.
 * Neither OpenAccess nor model-supplied paths, filenames or hashes can mint a grant. */
final class SongAttachment {
    private static final long MAX_AGE_MS = 15 * 60_000L;
    private static final Map<String, Message> MESSAGES = new LinkedHashMap<>();
    private record Item(File source, String name, long size, byte[] digest) {}
    private static final class Message {
        final String thread;
        final long created = SystemClock.elapsedRealtime();
        final Map<String, Item> files = new LinkedHashMap<>();
        String turn;
        Message(String thread) { this.thread = thread; }
    }

    private final Item item;
    private final String ticket, request;
    String name() { return item.name; }
    long size() { return item.size; }

    private SongAttachment(Item item, String ticket, String request) {
        this.item = item;
        this.ticket = ticket;
        this.request = request;
    }

    /** Match the composer's trusted storage choice. The caller never supplies a root or path. */
    static File root(Context context) {
        return new File(TaskRuntime.ROOT, "composer-attachments").isDirectory()
                ? TaskRuntime.ROOT : context.getFilesDir();
    }

    /** Only ComposerDelivery's newly reserved signed-UI submissions enter here. No IPC write route. */
    static synchronized void remember(Context context, String thread, String message, JSONArray attachments) {
        MESSAGES.values().removeIf(value -> SystemClock.elapsedRealtime() - value.created >= MAX_AGE_MS);
        if (attachments == null || attachments.length() == 0 || attachments.length() > 8 || thread.isBlank() || message.isBlank()) return;
        Message selected = new Message(thread);
        File base = root(context);
        if (base == null) return;
        File directory = new File(base, "composer-attachments");
        File canonical;
        try {
            canonical = new File(base.getCanonicalFile(), "composer-attachments");
        } catch (IOException | SecurityException inaccessible) { return; }
        for (int i = 0; i < attachments.length(); ++i) {
            JSONObject object = attachments.optJSONObject(i);
            if (object == null) continue;
            String path = object.optString("path");
            String id = new File(path).getName();
            File source = new File(directory, id);
            String name = object.optString("name");
            long size = object.optLong("size", -1);
            // Do not display control characters, bidi overrides or an ambiguous truncated name.
            if (!id.matches("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}") || !source.getPath().equals(path)
                    || size < 1 || size > 20_000_000 || name.isBlank() || name.length() > 255
                    || name.matches("(?s).*[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}/\\\\].*")) continue;
            try {
                byte[] digest = Base64.getDecoder().decode(object.optString("songDigest"));
                if (digest.length == 32) selected.files.put(id, new Item(new File(canonical, id), name, size, digest));
            } catch (IllegalArgumentException malformed) { /* A legacy or malformed item requires a new selection. */ }
        }
        if (!selected.files.isEmpty()) {
            if (MESSAGES.size() >= 32) MESSAGES.remove(MESSAGES.keySet().iterator().next());
            MESSAGES.put(message, selected);
        }
    }

    static SongAttachment resolve(String ticket, String request) throws SongFailure {
        if (!ticket.matches("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")) throw unavailable();
        JSONObject grant;
        try {
            grant = NativeClient.exchange(new JSONObject().put("op", "songGrant")
                    .put("ticket", ticket).put("requestId", request), 1_500);
        } catch (Exception unavailable) { throw unavailable(); }
        synchronized (SongAttachment.class) {
            Message message = MESSAGES.get(grant.optString("message"));
            String turn = grant.optString("turnId");
            if (message == null || !message.thread.equals(grant.opt("threadId")) || turn.isBlank()
                    || message.turn != null && !message.turn.equals(turn)
                    || SystemClock.elapsedRealtime() - message.created >= MAX_AGE_MS) throw unavailable();
            Item item = message.files.get(grant.optString("file"));
            if (item == null) throw unavailable();
            message.turn = turn;
            return new SongAttachment(item, ticket, request);
        }
    }

    void check() throws SongFailure {
        if (resolve(ticket, request).item != item) throw unavailable();
    }

    /** Only after confirmation. Decode the exact private, already-unlinked copy we hash here,
     * never reopen the mutable composer path after verifying it. */
    void copyVerified(RandomAccessFile target) throws SongFailure {
        check();
        byte[] buffer = new byte[64 * 1024];
        try {
            File source = item.source;
            if (!source.equals(source.getCanonicalFile()) || !source.isFile() || source.length() != item.size)
                throw unavailable();
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = Files.newInputStream(source.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                long size = 0;
                for (int count; (count = input.read(buffer)) != -1; ) {
                    if (Thread.currentThread().isInterrupted() || (size += count) > item.size) throw unavailable();
                    digest.update(buffer, 0, count);
                    target.write(buffer, 0, count);
                }
                if (size != item.size || !MessageDigest.isEqual(item.digest, digest.digest())) throw unavailable();
            }
        } catch (IOException | SecurityException | java.security.NoSuchAlgorithmException failure) {
            throw unavailable();
        } finally {
            Arrays.fill(buffer, (byte) 0);
        }
        check();
    }

    private static SongFailure unavailable() {
        return new SongFailure("open", "SONG_ATTACHMENT_UNAVAILABLE");
    }
}
