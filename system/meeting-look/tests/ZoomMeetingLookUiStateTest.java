// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

public final class ZoomMeetingLookUiStateTest {
    private static int checks;
    public static void main(String[] args) {
        ZoomMeetingLookUiState state = new ZoomMeetingLookUiState();
        update(state, true, false, false, false, false, false, false, false, false, false, 0, "");
        check("idle".equals(state.phase), "navigation stays idle");
        check(!state.actions(true, false).contains("confirm"), "navigation cannot confirm");
        check(!state.actions(true, false).contains("openZoom"), "navigation cannot open Zoom");
        String idle = state.requestId();
        update(state, true, false, false, false, false, false, false, false, false, false, 0, "");
        check(idle.equals(state.requestId()), "status reads do not consume actions");
        update(state, true, true, false, false, false, false, false, false, false, false, 0, "");
        check("preparing".equals(state.phase), "explicit submit prepares");
        check(!state.accepts(idle), "old page action expires on preparation");
        check(state.actions(true, true).size() == 1, "only cancel while preparing");
        update(state, true, false, false, true, true, false, false, false, false, false, 41, "");
        check(!state.ready && !state.confirmed, "camera frames alone cannot confirm");
        update(state, true, false, false, true, true, false, false, false, true, false, 41, "");
        check(state.ready && !state.confirmed, "returned look can be reviewed");
        check(state.actions(true, true).contains("confirm"), "returned look offers confirmation");
        check(!state.actions(true, true).contains("openZoom"), "review is not confirmation");
        String reviewed = state.requestId();
        update(state, true, false, false, true, true, false, false, false, true, true, 41, "");
        check(state.confirmed && state.actions(true, true).contains("openZoom"), "confirm unlocks Open Zoom");
        check(!state.accepts(reviewed), "confirmation consumes previous action identity");
        String confirmed = state.requestId();
        state.consume();
        check(!state.accepts(confirmed), "an accepted action is one-shot");
        update(state, true, false, false, true, true, false, false, false, true, true, 41, "", true);
        check(state.comparing && state.actions(true, true).contains("compareEnd"), "held original offers release");
        check(!state.actions(true, true).contains("openZoom"), "comparison cannot hand off camera");
        update(state, true, false, false, true, true, false, false, false, false, false, 41, "Darker jacket");
        check("editing".equals(state.phase) && !state.ready && !state.confirmed, "follow-up edits invalidate the prior look");
        check(!state.actions(true, true).contains("openZoom"), "edited look must be prepared again");
        String edited = state.requestId();
        update(state, true, false, false, true, true, false, false, false, true, false, 42, "");
        check(!state.accepts(edited), "new model generation invalidates old actions");
        check(!state.confirmed, "new generation does not inherit confirmation");
        update(state, true, false, true, true, true, false, false, false, true, true, 42, "");
        check("opening_zoom".equals(state.phase) && !state.ready, "handoff disables preparation controls");
        update(state, true, false, false, false, true, true, false, false, false, false, 42, "");
        check("in_call".equals(state.phase), "notification returns to a call monitor");
        check(state.actions(true, true).contains("stop"), "call monitor has explicit stop");
        check(!state.actions(true, true).contains("submit") && !state.actions(true, true).contains("confirm"), "call monitor cannot reopen camera or confirm");
        update(state, false, false, false, true, true, false, false, false, true, true, 42, "");
        check("inactive".equals(state.phase) && state.actions(false, true).isEmpty(), "hidden activity has no actionable lease");
        update(state, true, false, false, true, true, false, true, false, true, true, 43, "");
        check("failed".equals(state.phase) && !state.ready && !state.confirmed, "terminal failure overrides stale active and display-ready flags");
        check(!state.actions(true, true).contains("confirm") && !state.actions(true, true).contains("openZoom"), "failure never exposes confirmation or Zoom navigation");
        update(state, true, false, false, true, true, false, true, false, false, false, 43, "");
        check("failed".equals(state.phase), "cloud failure cannot be presented as still preparing");
        update(state, true, true, false, true, false, false, true, false, false, false, 43, "");
        check("preparing".equals(state.phase) && !state.ready, "explicit new attempt does not inherit previous service failure presentation");
        System.out.println("Zoom meeting look UI: " + checks + " checks passed");
    }
    private static void update(ZoomMeetingLookUiState state, boolean visible, boolean starting, boolean opening,
            boolean owned, boolean active, boolean inCall, boolean failed, boolean stopping, boolean ready,
            boolean confirmed, long generation, String draft) {
        update(state, visible, starting, opening, owned, active, inCall, failed, stopping, ready, confirmed, generation, draft, false);
    }
    private static void update(ZoomMeetingLookUiState state, boolean visible, boolean starting, boolean opening,
            boolean owned, boolean active, boolean inCall, boolean failed, boolean stopping, boolean ready,
            boolean confirmed, long generation, String draft, boolean comparing) {
        state.update(visible, starting, opening, owned, active, inCall, failed, stopping, ready, confirmed,
                comparing, generation, draft);
    }
    private static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }
}
