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
 * prompt before the Broker starts the turn, and it is sent when the runtime names the turn. Only a task the Taku app
 * marked as the user's words ({@link #userWords}: set for messages from the signed Agent UI, never for open-access
 * callers) counts, and not one on a thread started with its own developer instructions.</li>
 * <li>A message sent while Taku is still replying is steered into that turn by the app; {@link #request} sends it once
 * the runtime accepts the steer, and only into a turn whose message was sent. Only a steer the Taku app marks as the
 * user's words counts ({@link NativeBridge#userWords}: UID 1000 in the assistant's SELinux domain): the Broker steers its
 * own notes the same way, and agents (UID 1000 too, in the worker domain), ADB and other bridge callers may too.</li>
 * </ul>
 * Task files are written by the assistant into the runtime directory, which only system-UID processes can write: the
 * assistant and the agent runtime, both trusted callers. Untrusted apps reach tasks only through the assistant's
 * providers, which never set the mark for them.
 * Native turns started directly (organizer threads, structured tasks, screen interactions, other apps through the
 * management interface) are never sent. Taku's reply is the readable text of the turn's final message, sent once the
 * turn completes, and only for a turn whose message was sent.
 *
 * Whether conversation memory is on is told by Taku Memory when it changes, and again by its maintenance job every 15
 * minutes ({@link #switched}); until then, a send that memory answers "off" says so. An "off" holds for half an hour unless
 * it is repeated, so a memory that never tells (an older version) is asked again by one message, not one every minute.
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
    /** After memory could not be reached, turns are not sent for this long: each send starts a process. */
    static final long UNREACHABLE_MS = 60_000;
    /** How long memory's "off" holds without being repeated (its maintenance job repeats it every 15 minutes). */
    static final long OFF_TRUST_MS = 30 * 60_000;
    private static final int MAX_OPEN_TURNS = 64;
    static final int UNKNOWN = 0, ON = 1, OFF = 2;

    private static final class Pending {
        final String text;
        final long at;

        Pending(String text, long at) {
            this.text = text;
            this.at = at;
        }
    }

    /** Thread -> the user's message of the turn just requested, until the runtime names the turn. */
    private static final Map<String, Pending> pending = new HashMap<>();
    /** Thread and turn of turns whose message was sent -> Taku's latest message in that turn; the oldest are dropped. */
    private static final Map<String, String> replies = bounded(MAX_OPEN_TURNS);
    /** Threads started with their own developer instructions: not the Taku chat. */
    private static final Map<String, String> ownThreads = bounded(256);
    /** Conversation memory as Taku Memory last said: UNKNOWN until it tells or answers. */
    static volatile int state = UNKNOWN;
    private static volatile long unreachableUntil, offAt;
    // Protected by TakuChatMemory.class. A provider result may arrive after a newer chatsSwitch notice.
    private static long switchRevision;
    // A settings generation orders notices from Memory. switchRevision also covers periodic or legacy notices.
    private static long lastSwitchGeneration = -1;
    // Invalidate pending and queued work on disable, never on a periodic refresh. chatEpoch is Memory's
    // persistent generation at the last enable. It also catches off/on transitions merged into one notice.
    private static long recording, chatEpoch = -1;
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

    /** Taku Memory says conversation memory changed (MemoryBridge "chatsSwitch"): turns are sent, or not, from now on. */
    static void switched(boolean on) {
        switched(on, -1); // Older Memory builds did not send the settings generation.
    }

    static void switched(boolean on, long generation) {
        switched(on, generation, -1);
    }

    static synchronized void switched(boolean on, long generation, long epoch) {
        // Equal generations renew the off timeout during maintenance. A delayed older value cannot override a new one.
        if (generation >= 0 && generation < lastSwitchGeneration) return;
        if (generation >= 0) lastSwitchGeneration = generation;
        switchRevision++;
        if (!on) {
            off();
            return;
        }
        observeEpoch(epoch);
        state = ON;
        unreachableUntil = 0;
    }

    // All turn state and recording changes share the class monitor. No provider calls under it.
    private static void discardTurns() {
        recording++;
        pending.clear();
        replies.clear();
    }

    private static void observeEpoch(long epoch) {
        if (epoch < 0) return; // Older builds only tell us the effective switch.
        if (chatEpoch >= 0 && epoch != chatEpoch) discardTurns();
        chatEpoch = epoch;
        // The provider can observe the enable before a delayed switch notification arrives.
        lastSwitchGeneration = Math.max(lastSwitchGeneration, epoch);
    }

    private static void off() {
        discardTurns();
        chatEpoch = -1;
        offAt = clock.getAsLong();
        state = OFF;
    }

    private static boolean idle() {
        long now = clock.getAsLong();
        return state == OFF && now - offAt < OFF_TRUST_MS || now < unreachableUntil;
    }

    /**
     * Whether a chat task carries the user's own words: the Taku app marked it ("userWords", set only for messages from the
     * signed Agent UI, so open-access composer submissions from agents, ADB or apps are left out), and it is not a step the
     * app composes itself (the dining ride and booking), not a task Taku Memory started (a reminder handed to the Agent, an
     * accepted suggestion), and not a background screen suggestion, which attaches the screen without a composer request
     * (the composer's own screenshot always comes with one).
     */
    static boolean userWords(JSONObject task) {
        if (!task.has("conversationId") || !task.optBoolean("userWords")) return false;
        for (String key : new String[]{"diningRideKey", "diningBookingKey", "memoryNudge", "memoryId"}) if (task.has(key)) return false;
        return !(task.optBoolean("includeScreenshot") && !task.has("composerRequestId"));
    }

    /** Before the Broker starts a chat task's turn: remember the user's message (the task's prompt). */
    static synchronized void taskTurn(JSONObject task, JSONObject params) {
        String thread = params.optString("threadId");
        long now = clock.getAsLong();
        pending.values().removeIf(p -> now - p.at > STALE_MS);
        if (thread.isEmpty()) return;
        pending.remove(thread);
        if (!userWords(task) || params.has("outputSchema") || MemoryGen.owns(thread) || ownThreads.containsKey(thread) || idle()) return;
        String text = task.optString("prompt").trim();
        if (!text.isEmpty()) pending.put(thread, new Pending(text, now));
    }

    /**
     * Before a native request is sent: notes threads that are not the chat, and sends a message the user steered into a turn.
     * @param userWords the Taku app marked the request as the user's own words (NativeClient's composer and gateway steers)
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
        if (thread.isEmpty() || turn.isEmpty() || MemoryGen.owns(thread) || ownThreads.containsKey(thread) || idle()) return;
        String text = typed(params.optJSONArray("input"));
        if (text == null) return;
        // Only once the runtime took it (a refused steer is sent again as a new chat task, recorded then), and only into a
        // turn whose own message was sent: a turn left out (a dining step, memory's own task) keeps its reply out too.
        long current;
        synchronized (TakuChatMemory.class) {
            current = recording;
        }
        result.thenAccept(accepted -> {
            synchronized (TakuChatMemory.class) {
                if (current == recording && replies.containsKey(thread + "\n" + turn)) send(thread, turn, "user", text);
            }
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
    static synchronized void event(JSONObject event) {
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
            if (text == null || text.isEmpty() || !"completed".equals(turn.optString("status")) || idle()) return;
            send(thread, id, "assistant", text);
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
        long current = recording;
        WORKER.execute(() -> {
            // Parse framed replies on the worker thread. Recheck the recording after parsing, before IPC.
            String body = speaker.equals("assistant") ? readable(thread, turn, text) : text;
            if (!body.isBlank()) store(thread, turn, speaker, body, current);
        });
    }

    /** On the recorder's thread: one turn to memory; its answer says whether conversation memory is on. */
    private static void store(String thread, String turn, String speaker, String text, long current) {
        int cut = text.length() > MAX_TEXT ? (Character.isHighSurrogate(text.charAt(MAX_TEXT - 1)) ? MAX_TEXT - 1 : MAX_TEXT) : text.length();
        long revision, epoch;
        synchronized (TakuChatMemory.class) {
            if (current != recording || idle()) return;
            revision = switchRevision;
            epoch = chatEpoch;
        }
        // The provider can block. Switch notices must still be handled while it runs.
        JSONObject result;
        try {
            JSONObject params = new JSONObject().put("thread", thread).put("turn", turn).put("speaker", speaker).put("text", text.substring(0, cut));
            if (epoch >= 0) params.put("chatEpoch", epoch);
            result = MemoryBridge.provider("chat", params);
        } catch (Exception notKept) {
            synchronized (TakuChatMemory.class) {
                if (revision == switchRevision) unreachableUntil = clock.getAsLong() + UNREACHABLE_MS;
            }
            return;
        }
        synchronized (TakuChatMemory.class) {
            if (revision != switchRevision) return;
            if ("off".equals(result.optString("reason"))) off();
            else {
                observeEpoch(result.optLong("chatEpoch", -1));
                state = ON;
            }
        }
    }
}
