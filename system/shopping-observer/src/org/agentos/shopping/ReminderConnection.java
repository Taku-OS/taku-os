// SPDX-License-Identifier: Apache-2.0
package org.agentos.shopping;

import android.content.Context;
import org.agentos.proactivity.api.*;
import org.json.*;

/** The settings page can register without taking ownership of the observer's callbacks. */
final class ReminderConnection implements AutoCloseable {
    static final String ID = "org.agentos.shopping.tiktok", EVENT = "org.agentos.shopping.garment_ready";
    static final String CONSENT_SUMMARY = "LIVE image + camera video · Cloud AI\nUp to 60s · Billed by usage";
    interface Listener {
        void state(boolean allowed, String status);
        default void event(String type, JSONObject receipt) {}
        default void eventRejected() {}
        default void authorizationRevoked() {}
    }
    private final ProactivityClient client;
    private final Listener listener;
    private boolean closed;
    private String pendingRegistrationRequest, pendingEventRequest;
    boolean allowed, connected, notificationProgress;
    String stateCode="connecting";
    private static String presentationError(JSONObject result) {
        return switch(result.optString("presentationError")) {
            case "notifications_disabled" -> "notifications_disabled";
            case "channel_disabled" -> "channel_disabled";
            case "notification_unavailable" -> "notification_unavailable";
            default -> "";
        };
    }
    ReminderConnection(Context c, boolean subscribe, Listener listener) {
        this.listener = listener;
        client = new ProactivityClient(c, new ProactivityClient.Listener() {
            public void onConnected() {
                if (closed) return;
                connected = true;
                try { pendingRegistrationRequest = client.register(new ObserverSpec(ID, "TikTok Live Try-On", EVENT, 500, 60000, 1, 60000,
                    "See how the host’s outfit looks on you?", CONSENT_SUMMARY, new PromptSpec("Try on", "Not now")), subscribe); }
                catch (Exception unavailable) { stateCode="registration_failed"; connected = false; listener.state(false, "Reminder service is unavailable"); }
            }
            public void onMessage(JSONObject message) {
                if (closed) return;
                String type = message.optString("type");
                JSONObject result = message.optJSONObject("result");
                String code = message.optString("code"), request = message.optString("requestId");
                boolean anonymousLimit = "rate_limited".equals(code) && request.isEmpty();
                boolean registrationReply = pendingRegistrationRequest != null
                    && (pendingRegistrationRequest.equals(request) || anonymousLimit);
                boolean eventReply = pendingEventRequest != null && (pendingEventRequest.equals(request) || anonymousLimit);
                if (registrationReply) pendingRegistrationRequest = null;
                if (eventReply) pendingEventRequest = null;
                if (!message.optBoolean("ok")) {
                    if ("not_authorized".equals(code)) {
                        stateCode="not_authorized"; allowed = false;
                        listener.authorizationRevoked();
                        listener.state(false, "Allow this observer in Proactivity settings");
                    } else if ("error".equals(type) && result != null && ID.equals(result.optString("observerId"))) {
                        String error=presentationError(result);
                        if(!error.isEmpty()){stateCode=error; allowed=false;}
                        listener.event(type, result);
                    } else if (registrationReply && !allowed) {
                        stateCode="registration_failed"; connected = false;
                        listener.state(false, "Reminder registration is temporarily unavailable");
                    } else if (eventReply) {
                        listener.eventRejected();
                    }
                    return;
                }
                if (result == null) return;
                if (type.equals("register") || type.equals("inspect") || type.equals("policy_changed")) {
                    notificationProgress="island_v2".equals(result.optString("presentation"));
                    allowed = result.optBoolean("approved") && result.optBoolean("enabled")
                        && result.optLong("activeRevision") > 0 && result.optLong("pendingRevision") == 0;
                    if (!allowed) listener.authorizationRevoked();
                    String error=presentationError(result);
                    if(allowed && !error.isEmpty()){
                        // Keep user approval separate. Do not spend a classification request for an
                        // invitation we know cannot be posted. A fresh host connection rechecks access.
                        stateCode=error; allowed=false;
                        listener.state(false,"Enable LIVE notifications in Proactivity settings");
                        return;
                    }
                    stateCode=allowed ? "ready" : result.optLong("pendingRevision")>0 ? "pending_approval" : "not_authorized";
                    listener.state(allowed, allowed ? "System reminders are allowed" : "Allow the Live Try-On observer");
                } else if (ID.equals(result.optString("observerId"))) listener.event(type, result);
            }
            public void onDisconnected() {
                stateCode="disconnected"; connected = false; allowed = false;
                pendingRegistrationRequest = null; pendingEventRequest = null;
                if (!closed) listener.state(false, "Reminder service disconnected");
            }
        });
    }
    boolean displayBlocked() {
        return "notifications_disabled".equals(stateCode) || "channel_disabled".equals(stateCode)
            || "notification_unavailable".equals(stateCode);
    }
    void connect() { try { client.connect(); } catch (Exception e) { stateCode="disconnected"; listener.state(false, "Install the Taku Proactivity component first"); } }
    /** Host ownership and event freshness are checked before this explicit-choice marker is used. */
    static boolean isTryOnAcceptance(JSONObject receipt) {
        return receipt != null && "choice".equals(receipt.opt("promptType")) && "accept".equals(receipt.opt("actionId"));
    }
    void emit(String eventId, int revision) throws Exception {
        if (closed || !allowed) throw new IllegalStateException();
        pendingEventRequest = client.emit(ID, eventId, EVENT, revision);
    }
    @Override public void close() { closed = true; connected = false; allowed = false; client.close(); }
}
