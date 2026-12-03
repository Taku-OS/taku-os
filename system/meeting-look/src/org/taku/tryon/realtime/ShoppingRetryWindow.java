// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import org.agentos.proactivity.api.ActionPresentationClient;
import org.agentos.proactivity.api.ActionPresentationClient.Action;
import org.agentos.proactivity.api.ActionPresentationClient.Session;

/** Presentation-only adapter to actual Taku System Surfaces; owns no custom window or camera. */
final class ShoppingRetryWindow {
    private static final String FALLBACK_FAILURE = "The try-on couldn't finish. Please try again.";
    private static final int MAX_FAILURE_CHARS = 512;
    interface Actions { void retry(); void close(); }
    private final Actions actions;
    private final ActionPresentationClient client;
    private final Handler main = new Handler(Looper.getMainLooper());
    private String failure;
    private boolean ready, captureHidden, closed, attached, closeQueued;

    ShoppingRetryWindow(Context context, Session session, Actions actions) {
        this.actions = actions;
        client = new ActionPresentationClient(context, session, new ActionPresentationClient.Listener() {
            @Override public void onAction(String id) {
                if (closed || captureHidden) return;
                if ("retry".equals(id) && ready) {
                    ready = false; // This exact visible action can consume the failed attempt only once.
                    actions.retry();
                } else if ("close".equals(id)) actions.close();
            }
            @Override public void onEvent(String type) {
                if (closed) return;
                if ("presentation_published".equals(type)) attached = true;
                else if ("presentation_dismissed".equals(type) || "presentation_expired".equals(type)
                        || "presentation_error".equals(type)) {
                    attached = false;
                    // Constructor/bind failures must not re-enter service cleanup before assignment.
                    if (!captureHidden && !closeQueued) {
                        closeQueued = true;
                        main.post(() -> { closeQueued = false; if (!closed && !captureHidden) actions.close(); });
                    }
                }
            }
        });
    }

    void show(String message, boolean retryEnabled) {
        if (closed) return;
        // Internal callers supply fixed MeetingLegacyCallTryOnFailures/local-camera copy, never a provider
        // response or exception body. Keep that reason rather than replacing every failure.
        String reason = message == null ? "" : message.strip();
        failure = reason.isEmpty() || reason.length() > MAX_FAILURE_CHARS
                || reason.codePoints().anyMatch(value -> Character.isISOControl(value)
                    || Character.getType(value) == Character.FORMAT
                    || Character.getType(value) == Character.SURROGATE)
                ? FALLBACK_FAILURE : reason;
        ready = retryEnabled; render();
    }

    void setRetryEnabled(boolean enabled) {
        if (closed || ready == enabled) return;
        ready = enabled; render();
    }
    boolean isAttached() { return attached && !closed; }
    void expand() { if (!closed && !captureHidden) { client.dismiss(); render(); } }
    void setCaptureHidden(boolean hidden) {
        if (closed || captureHidden == hidden) return;
        captureHidden = hidden;
        if (hidden) { attached = false; client.dismiss(); }
        else render();
    }
    private void render() {
        if (closed || captureHidden || failure == null) return;
        String summary = failure + "\n\n" + (ready
                ? "Camera is off. Retry starts a new billed session, up to 60 seconds."
                : "Closing camera and connection…");
        if (ready) client.show("Try-on failed", summary,
                new Action("close", "Close", false), new Action("retry", "Retry", true));
        else client.show("Try-on stopped", summary, new Action("close", "Close", false));
    }
    void close() {
        if (closed) return;
        closed = true; attached = false; main.removeCallbacksAndMessages(null);
        try { client.dismiss(); } finally { client.close(); }
    }
}
