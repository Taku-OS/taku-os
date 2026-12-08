package org.agentos.lab;

import org.json.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * Sends Taku conversation turns to Taku Memory's Broker-only "chat" method, which keeps them only while the user has
 * "Remember Taku conversations" (and capture) on and drops what memory itself handed to Taku. Best effort on its own
 * thread: a failure never touches the conversation.
 *
 * The user's words reach the runtime two ways, and only these are sent:
 * <ul>
 * <li>A new message (typed in the composer, or spoken in Live Talk) becomes a chat task: {@link #taskTurn} reads its
 * prompt before the Broker starts the turn, and it is sent when the runtime names the turn. Chat tasks that are not the
 * user's words are not sent ({@link #userWords}), nor tasks on threads started with their own developer instructions
 * (background screen suggestions).</li>
 * <li>A message sent while Taku is still replying is steered into that turn by the Taku app, which marks such a steer as
 * the user's words; only a system-uid caller can (NativeBridge "rpc"). {@link #request} sends it once the runtime accepts
 * it, and only into a turn whose first message was sent.</li>
 * </ul>
 * Native turns started directly (organizer threads, structured tasks, screen interactions, other apps through the
 * management interface) are never sent. Taku's reply is the readable text of the turn's final message, worked out and sent
 * on the recorder's thread once the turn completes, and only for a turn whose message was sent.
 *
 * Whether memory keeps turns is told by Taku Memory when the user changes it (MemoryBridge "chatMemory"); until it has
 * said, the recorder asks memory's status once, and asks again after a while if the answer was "off". While turns are not
 * kept nothing is sent.
 */
final class TakuChatMemory {
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "taku-chat-memory");
        t.setDaemon(true);
        return t;
    });
    private static final int MAX_TEXT = 8000;
    /** A message whose turn has not started this long after the request is not attached to a later turn. */
    static final long STALE_MS = 60_000;
    /** After memory cannot be reached, turns are not sent for this long: each attempt starts a process. */
    static final long UNREACHABLE_MS = 60_000;
    /** An "off" learned from memory itself (not told by it) is checked again after this long, in case a change notice was missed. */
    static final long RECHECK_MS = 10 * 60_000;
    private static final int MAX_OPEN_TURNS = 64;

    private static final class Pending {
        final String text;
        final long at;

        Pending(String text, long at) {
            this.text = text;
            this.at = at;
        }
    }

    /** Thread -> the user's message of the turn just requested, until the runtime names the turn. */
    private static final Map<String, Pending> pending = new ConcurrentHashMap<>();
    /** Thread and turn of turns whose message was sent -> Taku's latest message in that turn; the oldest are dropped. */
    private static final Map<String, String> replies = bounded(MAX_OPEN_TURNS);
    /** Threads started with their own developer instructions: not the Taku chat. */
    private static final Map<String, String> ownThreads = bounded(256);
    /** Whether memory keeps turns: null until memory said so or was asked. */
    private static volatile Boolean on;
    /** When on was last learned by asking memory (0 when memory told it). */
    private static volatile long askedAt;
    private static volatile long unreachableUntil;
    /** The clock; tests move it. */
    static java.util.function.LongSupplier clock = System::currentTimeMillis;

    private TakuChatMemory() {}

    private static Map<String, String> bounded(int limit) {
        return Collections.synchronizedMap(new LinkedHashMap<String, String>() {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                return size() > limit;
            }
        });
    }

    /** Taku Memory says whether turns are kept, whenever the user changes Auto capture or "Remember Taku conversations". */
    static void setOn(boolean kept) {
        on = kept;
        askedAt = 0;
        unreachableUntil = 0;
    }

    /** Whether to skip work now: turns known not to be kept, or memory unreachable a moment ago. */
    private static boolean skipping(long now) {
        Boolean known = on;
        if (now < unreachableUntil) return true;
        if (known != null && !known && askedAt > 0 && now - askedAt > RECHECK_MS) {
            askedAt = now;
            WORKER.execute(TakuChatMemory::ask);
        }
        return known != null && !known;
    }

    /** Asks memory's status (on the recorder's thread). */
    private static void ask() {
        try {
            JSONObject status = MemoryBridge.provider("status", new JSONObject());
            on = status.optBoolean("enabled") && status.optBoolean("takuChats");
            askedAt = clock.getAsLong();
        } catch (Exception unreachable) {
            unreachableUntil = clock.getAsLong() + UNREACHABLE_MS;
        }
    }

    /**
     * Whether a chat task carries the user's own words: not a step the app composes itself (the dining ride and booking),
     * and not a task Taku Memory started (an accepted suggestion or a reminder handed to the Agent), which would otherwise
     * reach the card as something the user said.
     */
    static boolean userWords(JSONObject task) {
        if (!task.has("conversationId")) return false;
        for (String key : new String[]{"diningRideKey", "diningBookingKey", "memoryNudge", "memoryId"}) if (task.has(key)) return false;
        return true;
    }

    /** Before the Broker starts a chat task's turn: remember the user's message (the task's prompt). */
    static void taskTurn(JSONObject task, JSONObject params) {
        String thread = params.optString("threadId");
        long now = clock.getAsLong();
        pending.values().removeIf(p -> now - p.at > STALE_MS);
        if (thread.isEmpty()) return;
        pending.remove(thread);
        if (!userWords(task) || params.has("outputSchema") || MemoryGen.owns(thread) || ownThreads.containsKey(thread) || skipping(now)) return;
        String text = task.optString("prompt").trim();
        if (!text.isEmpty()) pending.put(thread, new Pending(text, now));
    }

    /**
     * Before a native request is sent: notes threads that are not the chat, and sends a message the user steered into a turn.
     * @param userWords the Taku app marked this steer as the user's own message (NativeBridge.Call.userWords)
     */
    static void request(String method, JSONObject params, boolean userWords, CompletableFuture<JSONObject> result) {
        if (params == null) return;
        if ("thread/start".equals(method) && params.has("developerInstructions")) {
            result.thenAccept(started -> {
                JSONObject thread = started.optJSONObject("thread");
                if (thread != null && !thread.optString("id").isEmpty()) ownThreads.put(thread.optString("id"), "");
            });
            return;
        }
        if (!"turn/steer".equals(method) || !userWords) return;
        String thread = params.optString("threadId"), turn = params.optString("expectedTurnId");
        if (thread.isEmpty() || turn.isEmpty() || MemoryGen.owns(thread) || ownThreads.containsKey(thread) || skipping(clock.getAsLong())) return;
        String text = typed(params.optJSONArray("input"));
        if (text == null) return;
        // Only once the runtime took it, and only into a turn whose first message was sent: a turn the recorder left out
        // (a dining step, a task memory started, one begun while turns were not kept) stays out with its reply.
        // A refused steer is sent again as a new chat task, which is recorded then.
        result.thenAccept(accepted -> {
            if (replies.containsKey(thread + "\n" + turn)) send(thread, turn, "user", text);
        });
    }

    /** The user's typed words: the first input item when it is text the composer did not add itself; null otherwise. */
    static String typed(JSONArray input) {
        JSONObject first = input == null ? null : input.optJSONObject(0);
        if (first == null || !"text".equals(first.optString("type"))) return null;
        String text = first.optString("text").trim();
        return text.isEmpty() || ComposerInput.isComposerNote(text) ? null : text;
    }

    /** Every runtime event: turn/started sends the user's message, turn/completed sends Taku's final reply. */
    static void event(JSONObject event) {
        String method = event.optString("method");
        JSONObject p = event.optJSONObject("params");
        if (p == null) return;
        String thread = p.optString("threadId");
        if (method.equals("turn/started")) {
            JSONObject turn = p.optJSONObject("turn");
            Pending message = pending.remove(thread);
            if (turn == null || message == null || clock.getAsLong() - message.at > STALE_MS) return;
            replies.put(thread + "\n" + turn.optString("id"), "");
            send(thread, turn.optString("id"), "user", message.text);
        } else if (method.equals("item/completed")) {
            JSONObject item = p.optJSONObject("item");
            String key = thread + "\n" + p.optString("turnId");
            if (item != null && "agentMessage".equals(item.optString("type")) && replies.containsKey(key))
                replies.put(key, item.optString("text"));
        } else if (method.equals("turn/completed")) {
            JSONObject turn = p.optJSONObject("turn");
            if (turn == null) return;
            String id = turn.optString("id"), text = replies.remove(thread + "\n" + id);
            if (text == null || text.isEmpty() || !"completed".equals(turn.optString("status"))) return;
            // The framed reply is parsed on the recorder's thread, not on the runtime's event thread.
            WORKER.execute(() -> {
                String readable = readable(thread, id, text);
                if (!readable.isBlank()) deliver(thread, id, "assistant", readable);
            });
        }
    }

    /**
     * What the user saw: a primary reply is framed records rendered as a card, so the card's readable text is kept; a plain
     * reply is kept as written. A reply that does not parse is not kept rather than stored as protocol text.
     */
    static String readable(String thread, String turn, String text) {
        try {
            MainReplyStream stream = new MainReplyStream(HarnessCatalog.replyContract(), thread, turn, 0, "");
            stream.push(text);
            stream.finish("completed");
            if (stream.isPlain()) return text;
            JSONObject reply = stream.snapshot();
            if (reply != null && "completed".equals(reply.getJSONObject("lifecycle").optString("phase"))) return reply.optString("readableText");
        } catch (Exception unreadable) {
        }
        return "";
    }

    private static void send(String thread, String turn, String speaker, String text) {
        WORKER.execute(() -> deliver(thread, turn, speaker, text));
    }

    /** On the recorder's thread: one turn to memory, when memory keeps turns. */
    private static void deliver(String thread, String turn, String speaker, String text) {
        long now = clock.getAsLong();
        if (now < unreachableUntil) return;
        if (on == null) ask();
        if (!Boolean.TRUE.equals(on)) return;
        int cut = text.length() > MAX_TEXT ? (Character.isHighSurrogate(text.charAt(MAX_TEXT - 1)) ? MAX_TEXT - 1 : MAX_TEXT) : text.length();
        try {
            JSONObject r = MemoryBridge.provider("chat", new JSONObject().put("thread", thread).put("turn", turn).put("speaker", speaker).put("text", text.substring(0, cut)));
            if ("off".equals(r.optString("reason"))) {
                on = false;
                askedAt = now;
            }
        } catch (Exception notKept) {
            unreachableUntil = now + UNREACHABLE_MS;
        }
    }
}
