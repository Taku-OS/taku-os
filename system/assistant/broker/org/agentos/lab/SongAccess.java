// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Private Broker receipts. Only an actual tool dispatch can create one, never a socket caller. */
final class SongAccess implements AutoCloseable {
    private record Turn(String thread, String turn) {}
    private record Message(String id, Set<String> ids) {}
    private static final Map<Turn, Message> steers = new HashMap<>();
    private static final Map<String, SongAccess> live = new HashMap<>();
    private final Turn turn;
    private final String message, file;
    final String ticket = UUID.randomUUID().toString();
    private final long issued = System.nanoTime();
    private String claim;

    private SongAccess(Turn turn, String message, String file) {
        this.turn = turn;
        this.message = message;
        this.file = file;
    }

    // Called after acceptance, including text-only or non-UI steers. An empty marker deliberately
    // shadows the initial task, so looking up an old attachment can never resurrect it.
    static synchronized void steered(String thread, String turn, String trustedMessage, JSONArray ids) {
        Turn key = new Turn(thread, turn);
        live.values().removeIf(value -> key.equals(value.turn));
        Set<String> selected = new HashSet<>();
        if (ids != null && ids.length() <= 8) {
            for (int i = 0; i < ids.length(); ++i) selected.add(ids.optString(i));
        }
        steers.put(key, new Message(trustedMessage, selected));
    }

    static synchronized void end(String thread, String turn) {
        steers.keySet().removeIf(key -> key.thread.equals(thread) && (turn.isEmpty() || key.turn.equals(turn)));
        live.values().removeIf(value -> value.turn.thread.equals(thread)
                && (turn.isEmpty() || value.turn.turn.equals(turn)));
    }

    static synchronized SongAccess issue(String thread, String turn, String file, JSONObject initial,
                                         String activeThread, String activeTurn) {
        if (file.isEmpty() || thread.isBlank() || turn.isBlank()) return null;
        Turn key = new Turn(thread, turn);
        Message cursor = steers.get(key);
        String message;
        if (cursor == null) {
            if (initial == null || !initial.optBoolean("userWords") || !thread.equals(initial.opt("conversationId"))
                    || !thread.equals(activeThread) || !turn.equals(activeTurn)) return null;
            message = initial.optString("composerRequestId");
            JSONArray items = initial.optJSONArray("attachments");
            boolean selected = false;
            if (items == null || items.length() > 8) return null;
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item != null && new File(item.optString("path")).getName().equals(file)) selected = true;
            }
            if (!selected) return null;
        } else {
            if (!cursor.ids.contains(file)) return null;
            message = cursor.id;
        }
        if (message.isBlank()) return null;
        SongAccess access = new SongAccess(key, message, file);
        live.put(access.ticket, access);
        return access;
    }

    private boolean valid() {
        return live.get(ticket) == this && System.nanoTime() - issued < TimeUnit.SECONDS.toNanos(90);
    }

    boolean current(String attachmentId) {
        synchronized (SongAccess.class) { return valid() && file.equals(attachmentId); }
    }

    // Only the Assistant process can check a ticket. The first resolution binds it to a
    // provider-generated request. The same ticket cannot start another confirmation.
    static synchronized JSONObject resolve(JSONObject input) throws IOException, JSONException {
        SongAccess access = live.get(input.optString("ticket"));
        String request = input.optString("requestId");
        if (access == null || !access.valid() || request.isEmpty()
                || access.claim != null && !access.claim.equals(request))
            throw new IOException("SONG_ATTACHMENT_UNAVAILABLE");
        access.claim = request;
        return new JSONObject().put("threadId", access.turn.thread).put("turnId", access.turn.turn)
                .put("message", access.message).put("file", access.file);
    }

    @Override public void close() {
        synchronized (SongAccess.class) { live.remove(ticket, this); }
    }
}
