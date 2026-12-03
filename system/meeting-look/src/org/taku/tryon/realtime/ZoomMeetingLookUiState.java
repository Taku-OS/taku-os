// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import java.util.ArrayList;
import java.util.UUID;

/** Presentation and one-shot action lease; media readiness remains owned by the service. */
final class ZoomMeetingLookUiState {
    private String fingerprint = "", requestId = UUID.randomUUID().toString();
    String phase = "idle";
    boolean busy, ready, confirmed, comparing, callActive;

    void update(boolean visible, boolean starting, boolean opening, boolean owned,
            boolean active, boolean inCall, boolean failed, boolean stopping, boolean lookReady,
            boolean lookConfirmed, boolean compare, long generation, String draft) {
        busy = starting || opening || stopping; callActive = active && inCall && !failed;
        ready = visible && owned && active && !callActive && lookReady && !busy && !failed;
        confirmed = ready && lookConfirmed;
        comparing = ready && compare;
        phase = !visible ? "inactive" : opening ? "opening_zoom" : stopping ? "stopping" : callActive ? "in_call"
                : failed && !starting ? "failed" : owned && active && !lookReady && !draft.isEmpty() && !starting ? "editing"
                : starting || owned && active && !lookReady ? "preparing"
                : confirmed ? "confirmed" : ready ? "preview_ready" : failed ? "failed" : "idle";
        String next = visible + ":" + phase + ":" + comparing + ":" + generation + ":" + draft;
        if (!next.equals(fingerprint)) { fingerprint = next; consume(); }
    }
    String requestId() { return requestId; }
    boolean accepts(String id) { return requestId.equals(id); }
    void consume() { requestId = UUID.randomUUID().toString(); }
    ArrayList<String> actions(boolean visible, boolean hasPrompt) {
        ArrayList<String> actions = new ArrayList<>();
        if (!visible) return actions;
        actions.add("cancel");
        if (callActive) { actions.add("stop"); return actions; }
        if (busy) return actions;
        actions.add("submit"); actions.add("voice"); actions.add("text");
        if (hasPrompt && !ready) actions.add("retry");
        if (ready) {
            actions.add(comparing ? "compareEnd" : "compareStart");
            if (!comparing) actions.add(confirmed ? "openZoom" : "confirm");
        }
        return actions;
    }
}
