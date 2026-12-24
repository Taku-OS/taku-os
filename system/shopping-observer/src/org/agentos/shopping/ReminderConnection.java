// SPDX-License-Identifier: Apache-2.0
package org.agentos.shopping;

import android.app.NotificationManager;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.*;

/** A live projection of the event bus grant. No local approval or legacy host registration. */
final class ReminderConnection implements AutoCloseable {
    static final String SOURCE = "live_tryon";
    static final String CONSENT_SUMMARY = "LIVE image + camera video · Cloud AI\nUp to 60s · Billed by usage";
    private static final Uri ENDPOINT = Uri.parse("content://org.agentos.assistant.event-sources");
    interface Listener {
        void state(boolean allowed, String status);
        default void event(String type, JSONObject receipt) {}
        default void eventRejected() {}
        default void authorizationRevoked() {}
    }
    private final Context context;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private final LiveChoiceIsland island;
    private volatile boolean closed;
    private boolean started, active;
    private String bindingId = "";
    private long bindingRevision;
    private JSONObject invitation;
    boolean allowed, connected, notificationProgress = true;
    String stateCode = "connecting";
    private final Runnable poll = this::refresh;

    ReminderConnection(Context context, boolean subscribe, Listener listener) {
        this.context = context;
        this.listener = listener;
        island = subscribe ? new LiveChoiceIsland(context, this::choice) : null;
    }

    private JSONObject call(JSONObject fields) throws Exception {
        Bundle result = context.getContentResolver().call(ENDPOINT, "publish",
                new JSONObject().put("source", SOURCE).put("fields", fields).toString(), null);
        JSONObject answer = new JSONObject(result == null ? "{}" : result.getString("result", "{}"));
        if (!answer.optBoolean("ok")) throw new IllegalStateException(answer.optString("code", "SOURCE_UNAVAILABLE"));
        return answer.getJSONObject("result");
    }

    private JSONObject status() throws Exception { return call(new JSONObject().put("operation", "status")); }

    void connect() {
        if (closed || started) return;
        started = true;
        refresh();
    }

    private void refresh() {
        if (closed) return;
        work.execute(() -> {
            JSONObject result = null;
            try { result = status(); } catch (Exception unavailable) { }
            JSONObject snapshot = result;
            main.post(() -> {
                if (closed) return;
                apply(snapshot);
                if (!closed) main.postDelayed(poll, 1000);
            });
        });
    }

    private void apply(JSONObject status) {
        boolean wasAllowed = allowed;
        boolean grant = status != null && status.optBoolean("allowed");
        boolean changed = status != null && bindingRevision > 0
                && (!bindingId.equals(status.optString("bindingId")) || bindingRevision != status.optLong("revision"));
        connected = status != null;
        if (!grant || changed) {
            active = false;
            invitation = null;
            if (island != null) island.dismissCurrent();
        }
        if (status != null) { bindingId = status.optString("bindingId"); bindingRevision = status.optLong("revision"); }
        String blocked = LiveChoiceIsland.blocked(context.getSystemService(NotificationManager.class));
        allowed = grant && blocked == null && (active || status.optBoolean("eligible"));
        stateCode = status == null ? "disconnected" : blocked != null ? blocked
                : !grant ? status.optString("code", "not_authorized") : allowed ? "ready" : "cooldown";
        if ((wasAllowed && !grant) || changed) listener.authorizationRevoked();
        if (!closed) listener.state(allowed, allowed ? "System reminders are allowed" : "Check Settings › Proactivity › LIVE try-on");
    }

    boolean displayBlocked() {
        return "notifications_disabled".equals(stateCode) || "channel_disabled".equals(stateCode)
                || "notification_unavailable".equals(stateCode);
    }

    static boolean isTryOnAcceptance(JSONObject receipt) {
        return receipt != null && "choice".equals(receipt.opt("promptType")) && "accept".equals(receipt.opt("actionId"));
    }

    void emit(String eventId, int revision) {
        if (closed || !allowed || island == null) throw new IllegalStateException();
        work.execute(() -> {
            JSONObject result = null;
            try {
                if (LiveChoiceIsland.blocked(context.getSystemService(NotificationManager.class)) != null) throw new IllegalStateException();
                result = call(new JSONObject().put("eventId", eventId).put("pageRevision", revision));
            } catch (Exception unavailable) { }
            JSONObject posted = result;
            main.post(() -> {
                if (closed) return;
                if (posted == null) { listener.eventRejected(); return; }
                invitation = posted;
                active = true;
                String error = island.show(eventId, revision);
                if (error != null) {
                    invitation = null; active = false; allowed = false; stateCode = error;
                    listener.eventRejected(); return;
                }
                try {
                    listener.event("published", new JSONObject().put("records", new JSONArray()
                            .put(new JSONObject().put("id", eventId).put("pageRevision", revision))));
                } catch (JSONException impossible) { listener.eventRejected(); }
                main.postDelayed(() -> {
                    if (!closed && invitation == posted) {
                        invitation = null; active = false; island.dismissCurrent(); listener.eventRejected();
                    }
                }, LiveChoiceIsland.TTL_MS);
            });
        });
    }

    private void choice(String id, long revision, String action) {
        JSONObject current = invitation;
        invitation = null;
        if (closed || current == null || !id.equals(current.optString("eventId"))
                || revision != current.optLong("pageRevision", -1)) return;
        work.execute(() -> {
            JSONObject answer = null;
            try {
                if (LiveChoiceIsland.blocked(context.getSystemService(NotificationManager.class)) != null) throw new IllegalStateException();
                answer = call(new JSONObject().put("operation", "choice").put("token", current.getString("token")).put("actionId", action));
            } catch (Exception unavailable) { }
            JSONObject receipt = answer;
            main.post(() -> {
                if (closed) return;
                if (receipt == null) { active = false; listener.eventRejected(); }
                else listener.event("accept".equals(action) ? "accepted" : "dismissed", receipt);
            });
        });
    }

    @Override public void close() {
        if (closed) return;
        closed = true; connected = false; allowed = false;
        main.removeCallbacksAndMessages(null);
        work.shutdownNow();
        if (island != null) island.close();
    }
}
