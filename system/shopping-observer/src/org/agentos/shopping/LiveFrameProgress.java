// SPDX-License-Identifier: Apache-2.0
package org.agentos.shopping;

import android.content.Context;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.agentos.shopping.LiveFrameFeedback.Wait;
import org.taku.tryon.common.IslandPublisher;

/** Business callbacks shared by the normal notification and an optional host-issued presentation. */
final class LiveFrameProgress implements AutoCloseable {
    private static final String ID = "live-observer";
    static final String CHANNEL = "live_outfit";
    static final String ROOM_CHECK_TITLE = "Checking the LIVE room";
    private static final String ROOM_CHECK_DETAIL = "Keep this LIVE open. You can continue once we verify the room.";
    private final Context context;
    private final IslandPublisher publisher;
    private final LiveFrameProgressHost host;
    private final Runnable cancel;
    private Runnable retry, select;
    private String failure, callbackKey, attemptCancelKey;
    private boolean selected, closed, cancelled;
    private Wait waiting = Wait.NONE;
    private long callbackRevision;
    private Map<String, Runnable> callbacks = Map.of();

    LiveFrameProgress(Context context, Runnable cancel) {
        this(context, null, cancel);
    }
    LiveFrameProgress(Context context, LiveFrameProgressHost.Session session, Runnable cancel) {
        this.context = context; this.cancel = cancel;
        publisher = new IslandPublisher(context, CHANNEL, "Live outfit recognition");
        host = LiveFrameProgressHost.create(context, session, new LiveFrameProgressHost.Listener() {
            public void action(String id) { dispatch(id, callbackRevision); }
            public void event(String type) {
                if ("presentation_dismissed".equals(type) || "presentation_expired".equals(type)
                        || "presentation_error".equals(type)) requestCancel();
            }
        });
    }
    void showSampling() { working("Matching…", "Finding a clear frame", "Keep the presenter’s top in view."); }
    void showCheckingRoom() { working("Checking…", ROOM_CHECK_TITLE, ROOM_CHECK_DETAIL); }
    void show() { show(false); }
    void show(boolean selectedTop) {
        working("Matching…", "Matching…", selectedTop ? "Finding the selected top." : "Checking the presenter’s top.");
    }
    private void working(String compact, String title, String body) {
        if (closed || cancelled) return;
        failure = null; retry = select = null;
        post(compact, title, body, true, null,
            Map.of("cancel", this::requestCancel), List.<String[]>of(new String[]{"cancel", "Cancel"}));
    }
    void showConfirmation(Runnable start) { showConfirmation(start, false); }
    void showConfirmation(Runnable start, boolean selectedTop) {
        if (closed || cancelled) return;
        failure = null; retry = select = null;
        post("Try on?", selectedTop ? "Try on the selected top?" : "Try on this LIVE outfit?", ReminderConnection.CONSENT_SUMMARY
                + ". Try on sends the outfit reference and front-camera video to cloud AI. XMax may retain the reference.",
            false, "try_on", Map.of("try_on", start, "cancel", this::requestCancel),
            List.of(new String[]{"try_on", "Try on"}, new String[]{"cancel", "Cancel"}));
    }
    void showFailure(String message, Runnable retryAction, Runnable selectAction) {
        showFailure(message, retryAction, selectAction, Wait.NONE, false);
    }
    /** Submit one coherent revision, even if the previous model still holds its lease. */
    void showFailure(String message, Runnable retryAction, Runnable selectAction, Wait wait, boolean selectedTop) {
        if (closed || cancelled) return;
        String reason = message == null || message.isBlank() ? "We couldn’t identify the top." : message;
        // The service rechecks continuity every tick. Do not invalidate a visible callback on an unchanged tick.
        if (!callbacks.isEmpty() && reason.equals(failure) && waiting == wait && selected == selectedTop
                && (retry != null) == (retryAction != null) && (select != null) == (selectAction != null)) return;
        failure = reason;
        retry = retryAction; select = selectAction; waiting = wait; selected = selectedTop;
        renderFailure();
    }
    void setRetryEnabled(boolean enabled) {
        if (failure != null && (retry != null || select != null))
            showFailure(failure, retry, select, enabled ? Wait.NONE : Wait.MODEL, selected);
    }
    boolean hasSelectionAction() { return callbacks.containsKey("select"); }
    boolean hasRetryAction() { return callbacks.containsKey("retry"); }
    private void renderFailure() {
        var callbacks = new java.util.HashMap<String, Runnable>();
        var labels = new ArrayList<String[]>();
        boolean pick = waiting == Wait.NONE && select != null;
        boolean again = waiting == Wait.NONE && retry != null;
        String compact, title, body = failure;
        if (waiting == Wait.ROOM) {
            compact = "Checking…"; title = ROOM_CHECK_TITLE;
            body = ROOM_CHECK_DETAIL;
        } else if (waiting == Wait.MODEL) {
            compact = "Finishing…"; title = "Finishing the previous check";
            body = "Wait for the current check to end. Nothing will restart automatically.";
        } else {
            compact = pick ? "Select top" : again ? "Try again" : "Can’t run";
            title = pick ? "Select an outfit" : "Couldn't start try-on";
            if (again) body += selected
                ? "\nTry again uses your selected top. Cloud AI charges may apply."
                : "\nTry again checks a new LIVE image. Cloud AI charges may apply.";
        }
        if (pick) {
            callbacks.put("select", select);
            labels.add(new String[]{"select", "Select outfit"});
        }
        if (again) {
            callbacks.put("retry", retry);
            labels.add(new String[]{"retry", "Try again"});
        }
        callbacks.put("close", this::requestCancel); labels.add(new String[]{"close", "Close"});
        post(compact, title, body, false, pick ? "select" : again ? "retry" : null, callbacks, labels);
    }
    private void post(String compact, String title, String body, boolean working, String primary,
                      Map<String, Runnable> callbacks, List<String[]> labels) {
        ObserverActions.clear(callbackKey); callbackKey = null;
        this.callbacks = Map.copyOf(callbacks); final long revision = ++callbackRevision;
        try {
            if (host != null) {
                var hostActions = new ArrayList<LiveFrameProgressHost.Action>();
                for (String[] label : labels) {
                    hostActions.add(new LiveFrameProgressHost.Action(label[0], label[1], label[0].equals(primary)));
                }
                host.show(new LiveFrameProgressHost.Card(compact, title, body, working, hostActions));
                return;
            }
            // A button or swipe dispatched by the previous working notification still cancels this attempt.
            if (working && attemptCancelKey == null)
                attemptCancelKey = ObserverActions.register(Map.of("cancel", this::requestCancel));
            var guarded = new java.util.HashMap<String, Runnable>();
            for (String id : callbacks.keySet()) {
                if (!working || !"cancel".equals(id)) guarded.put(id, () -> dispatch(id, revision));
            }
            if (!guarded.isEmpty()) callbackKey = ObserverActions.register(guarded);
            var actions = new ArrayList<IslandPublisher.Action>();
            for (String[] label : labels) {
                String key = working && "cancel".equals(label[0]) ? attemptCancelKey : callbackKey;
                actions.add(new IslandPublisher.Action(label[0], label[1], ObserverActions.pending(context, key, label[0])));
            }
            // Opening settings here would leave the verified LIVE room. Only explicit buttons act.
            // An explicit choice is still part of the bounded LIVE attempt, even when it isn't busy.
            boolean ongoing = working || callbacks.containsKey("try_on") || callbacks.containsKey("select")
                || callbacks.containsKey("retry");
            String deleteAction = callbacks.containsKey("cancel") ? "cancel" : callbacks.containsKey("close") ? "close" : null;
            if (!publisher.post(ID, compact, title, body, ongoing, actions, primary, null, !working, deleteAction)) requestCancel();
        } catch (RuntimeException unavailable) {
            requestCancel();
        }
    }
    private void dispatch(String id, long revision) {
        if (closed || cancelled || revision != callbackRevision) return;
        Runnable action = callbacks.get(id);
        if (action == null) return;
        callbacks = Map.of(); ObserverActions.clear(callbackKey); callbackKey = null;
        retry = select = null;
        action.run();
    }
    private void requestCancel() {
        if (closed || cancelled) return;
        cancelled = true; retry = select = null;
        callbacks = Map.of(); clearCallbacks();
        if (cancel != null) cancel.run();
    }
    private void clearCallbacks() {
        ObserverActions.clear(callbackKey); callbackKey = null;
        ObserverActions.clear(attemptCancelKey); attemptCancelKey = null;
    }
    int accessibilityWindowId() { return -1; }
    @Override public void close() {
        if (closed) return;
        closed = true; retry = select = null; callbacks = Map.of();
        clearCallbacks(); publisher.dismiss(ID);
        if (host != null) host.close();
    }
}
