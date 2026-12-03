// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.agentos.surfaces.SurfaceSpec;
import org.agentos.surfaces.client.SurfaceClient;

/** Owns only this entry's system-rendered island. It owns no Views, media or task execution. */
final class MeetingLookSystemIsland implements AutoCloseable {
    interface Listener {
        void onAction(String boundRequestId, String actionId);
        void onUnavailable(String reason);
        void onChanged();
    }

    private static final long ACK_TIMEOUT_MS = 5_000;
    private record Content(String requestId, String phase, String title, String summary,
                           List<SurfaceSpec.Action> actions, String presentationStyle, String headerActionId) { }
    private static final class Entry {
        final Content content;
        final SurfaceSpec spec;
        boolean sent, actionConsumed, failed, visibleAcknowledged;
        Boolean requestedExpanded;
        Entry(Content content, SurfaceSpec spec) { this.content = content; this.spec = spec; }
        boolean matches(String id, long revision) {
            return spec.id().equals(id) && spec.revision() == revision;
        }
    }

    private final Context context;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final String producer = "meeting-look-" + UUID.randomUUID().toString().replace("-", "");
    private final Map<String, Long> retired = new HashMap<>();
    private SurfaceClient client;
    private Entry current;
    private Runnable acknowledgmentTimeout;
    private long phaseSequence, revisionSequence, connectionEpoch;
    private boolean connected, closed, notifyingUnavailable;
    private String presentation = "hidden";

    MeetingLookSystemIsland(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = java.util.Objects.requireNonNull(listener);
    }

    /** Repeated renderer passes do not publish or reopen a surface the user collapsed. */
    void show(String requestId, String phaseKey, String title, String summary,
              List<SurfaceSpec.Action> actions, boolean initialExpanded) {
        show(requestId, phaseKey, title, summary, actions, initialExpanded, "standard", "");
    }

    void show(String requestId, String phaseKey, String title, String summary,
              List<SurfaceSpec.Action> actions, boolean initialExpanded,
              String presentationStyle, String headerActionId) {
        mainThread();
        if (closed) return;
        if (requestId == null || requestId.isBlank() || requestId.length() > 160
                || phaseKey == null || phaseKey.isBlank()) {
            unavailable(current, "invalid_system_island_request");
            return;
        }
        Content content;
        SurfaceSpec spec;
        try {
            String displayTitle = displayText(title, 160), displaySummary = displayText(summary, 500);
            content = new Content(requestId, phaseKey, displayTitle, displaySummary, List.copyOf(actions),
                    presentationStyle, headerActionId);
            if (current != null && current.content.equals(content)
                    && (!current.failed || notifyingUnavailable)) return;
            boolean newPhase = current == null || current.failed || !current.content.phase().equals(phaseKey);
            String id = newPhase ? producer + "-" + (++phaseSequence) : current.spec.id();
            spec = new SurfaceSpec(id, ++revisionSequence,
                    "compact-choice".equals(presentationStyle) || actions.size() > 1 ? "choice" : "hint", "top",
                    displayTitle, displaySummary, List.of(), content.actions(), SurfaceSpec.DEFAULT_TTL_MS,
                    initialExpanded ? "expanded" : "compact", "", null, "session", "island",
                    presentationStyle, headerActionId);
        } catch (RuntimeException invalid) {
            unavailable(current, "invalid_system_island_content");
            return;
        }
        Entry previous = current;
        Entry next = new Entry(content, spec);
        current = next;
        cancelTimeout();
        // Fence old callbacks before asking the host to withdraw that exact owned phase.
        if (previous != null && !previous.spec.id().equals(spec.id())) retire(previous);
        setPresentation("pending");
        if (current != next || closed) return;
        if (connected) publish(next);
        else connect(next);
    }

    /** Readback is an actual host acknowledgment, or pending while an acknowledgment is outstanding. */
    String presentation() { return presentation; }

    void setExpanded(boolean expanded) {
        mainThread();
        Entry entry = current;
        if (closed || entry == null || entry.failed) return;
        if ((expanded ? "expanded" : "compact").equals(presentation)) return;
        boolean hostVisible = "compact".equals(presentation) || "expanded".equals(presentation);
        entry.requestedExpanded = expanded;
        setPresentation("pending");
        if (closed || current != entry) return;
        armTimeout(entry);
        if (connected && entry.sent && hostVisible) {
            try { client.setExpanded(entry.spec.id(), entry.spec.revision(), expanded); }
            catch (Exception failure) { unavailable(entry, "system_island_control_failed"); }
        }
    }

    /** Withdraw only this producer's current island; no business cancel is synthesized. */
    void dismiss() {
        mainThread();
        Entry previous = current;
        current = null;
        cancelTimeout();
        if (previous != null && previous.sent) retire(previous);
        closeClient();
        setPresentation(previous != null && previous.sent ? "pending" : "hidden");
    }

    @Override public void close() {
        mainThread();
        if (closed) return;
        closed = true;
        dismiss();
    }

    private void connect(Entry entry) {
        if (client != null) { armTimeout(entry); return; }
        final long epoch = ++connectionEpoch;
        client = new SurfaceClient(context, new SurfaceClient.Listener() {
            @Override public void onConnected() {
                if (closed || epoch != connectionEpoch || client == null) return;
                connected = true;
                Entry latest = current;
                if (latest != null && !latest.failed) publish(latest);
            }
            @Override public void onEvent(String type, String id, long revision, String value) {
                event(epoch, type, id, revision, value);
            }
            // Generic "action" is the sole action path; SDK's additional onAction is intentionally unused.
        });
        armTimeout(entry);
        try { client.connect(); }
        catch (RuntimeException failure) { unavailable(entry, "system_island_connection_failed"); }
    }

    private void publish(Entry entry) {
        if (closed || current != entry || entry.failed || !connected || client == null) return;
        armTimeout(entry);
        try {
            client.publish(entry.spec);
            entry.sent = true;
            client.getPresentation(entry.spec.id(), entry.spec.revision());
        } catch (Exception failure) { unavailable(entry, "system_island_publish_failed"); }
    }

    private void event(long epoch, String type, String id, long revision, String value) {
        // Withdrawal acknowledgments remain useful after close; they cannot affect a later phase or connection.
        Long retiredRevision = retired.get(id);
        if (("removed".equals(type) || "withdrawn".equals(type))
                && retiredRevision != null && retiredRevision == revision) {
            retired.remove(id);
            if (current == null || current.failed && current.matches(id, revision)) setPresentation("hidden");
            return;
        }
        if (closed || epoch != connectionEpoch) return;
        Entry entry = current;
        if (entry == null || entry.failed) return;
        if ("disconnected".equals(type)) { unavailable(entry, "system_island_disconnected"); return; }
        if ("error".equals(type) && (id == null || id.isEmpty())) {
            unavailable(entry, "system_island_error"); return;
        }
        if (!entry.matches(id, revision)) return;
        if ("presentation".equals(type)) {
            if (!"compact".equals(value) && !"expanded".equals(value) && !"hidden".equals(value)) {
                unavailable(entry, "invalid_system_island_presentation"); return;
            }
            if ("hidden".equals(value)) {
                if (entry.visibleAcknowledged) {
                    unavailable(entry, "system_island_hidden");
                } else {
                    // Publishing can precede the remote host becoming visible. This is not readiness,
                    // and repeated hidden acknowledgments must not cancel or extend its deadline.
                    setPresentation("pending");
                    if (acknowledgmentTimeout == null) armTimeout(entry);
                }
                return;
            }
            entry.visibleAcknowledged = true;
            Boolean requested = entry.requestedExpanded;
            if (requested != null && !(requested ? "expanded" : "compact").equals(value)) {
                // A newly published host can acknowledge hidden before its remote window is ready.
                // Controls are sent only after the same revision is actually visible.
                setPresentation("pending");
                if (closed || current != entry) return;
                armTimeout(entry);
                try { client.setExpanded(entry.spec.id(), entry.spec.revision(), requested); }
                catch (Exception failure) { unavailable(entry, "system_island_control_failed"); }
            } else {
                cancelTimeout();
                entry.requestedExpanded = null;
                setPresentation(value);
            }
        } else if ("action".equals(type)) {
            if (!entry.sent || entry.actionConsumed || entry.content.actions().stream().noneMatch(action -> action.id().equals(value))) return;
            entry.actionConsumed = true;
            listener.onAction(entry.content.requestId(), value);
        } else if ("error".equals(type) || "expired".equals(type) || "dismissed".equals(type)
                || "removed".equals(type) || "withdrawn".equals(type)) {
            unavailable(entry, "system_island_" + type);
        }
    }

    private void retire(Entry entry) {
        if (!entry.sent) return;
        retired.put(entry.spec.id(), entry.spec.revision());
        if (client != null && connected) {
            try { client.dismiss(entry.spec.id()); }
            catch (Exception ignored) { /* Closing this private connection below also withdraws its own entries. */ }
        }
    }

    private void unavailable(Entry entry, String reason) {
        if (closed || current != entry || entry != null && entry.failed) return;
        notifyingUnavailable = true;
        try {
            cancelTimeout();
            if (entry != null) {
                entry.failed = true;
                retire(entry);
            }
            closeClient();
            setPresentation(entry != null && entry.sent ? "pending" : "hidden");
            // Cache/fences are committed before callbacks. A render reentry is not an explicit retry;
            // a later show of the failed contents may create a fresh, independently owned entry.
            if (!closed && current == entry) listener.onUnavailable(reason);
        } finally {
            notifyingUnavailable = false;
        }
    }

    private void closeClient() {
        ++connectionEpoch;
        SurfaceClient previous = client;
        client = null;
        connected = false;
        if (previous != null) try { previous.close(); } catch (RuntimeException ignored) { }
    }

    private void armTimeout(Entry entry) {
        cancelTimeout();
        acknowledgmentTimeout = () -> {
            if (!closed && current == entry && !entry.failed)
                unavailable(entry, "system_island_ack_timeout");
        };
        main.postDelayed(acknowledgmentTimeout, ACK_TIMEOUT_MS);
    }

    private void cancelTimeout() {
        if (acknowledgmentTimeout != null) main.removeCallbacks(acknowledgmentTimeout);
        acknowledgmentTimeout = null;
    }

    private void setPresentation(String value) {
        if (presentation.equals(value)) return;
        presentation = value;
        if (!closed) listener.onChanged();
    }

    private static void mainThread() {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Main thread required");
    }

    private static String displayText(String value, int limit) {
        if (value == null) return "";
        if (value.length() <= limit) return value;
        int end = limit - 1;
        if (end > 0 && Character.isHighSurrogate(value.charAt(end - 1))) end--;
        return value.substring(0, end) + "…";
    }
}
