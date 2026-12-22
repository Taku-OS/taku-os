// SPDX-License-Identifier: Apache-2.0
package org.agentos.shopping;

/** UI-only policy. The provider continues to return its fixed diagnostic codes. */
final class LiveFrameFeedback {
    private LiveFrameFeedback() {}

    enum Recovery { PICK, RETRY, CLOSE }
    enum Wait { NONE, ROOM, MODEL }

    static Recovery recovery(String code) {
        return switch (code) {
            case "model_unclear", "multiple_targets", "not_worn", "screen_or_photo", "invalid_bounds",
                "target_outside_video", "garment_too_small", "invalid_selection", "selection_outside_target",
                "selection_confirmation_needed" -> Recovery.PICK;
            case "ai_permission_denied" -> Recovery.CLOSE;
            default -> Recovery.RETRY;
        };
    }

    static String startError(String code) {
        return switch (code == null ? "" : code) {
            case "service_not_connected" -> "Enable Live Try-On in Accessibility settings first.";
            case "disabled" -> "Turn on Live Try-On suggestions first.";
            case "screen_locked", "source_screen_locked" -> "Unlock your screen and return to the LIVE.";
            case "recognition_busy", "runtime_busy", "capture_busy", "model_busy", "decision_busy", "attempt_active" ->
                "An outfit check is already running. Wait for it to finish or cancel it.";
            case "use_retry_or_cancel" -> "Open the existing try-on notification to retry or close it.";
            case "notifications_disabled", "channel_disabled" -> "Allow Live Try-On notifications first.";
            case "source_keyboard_visible" -> "Hide the keyboard and try again.";
            case "source_unsupported_orientation" -> "Turn your phone upright and return to the LIVE.";
            case "source_picture_in_picture", "source_multiple_app_windows", "source_window_not_fullscreen" ->
                "Open the TikTok LIVE full screen and try again.";
            case "source_try_on_preview" -> "Close the current try-on preview before starting another.";
            case "candidate_stale", "accept_deadline", "retained_selection_stale", "expired" ->
                "This try-on has expired. Start again from the current LIVE.";
            case "source_unverified", "source_changed" -> "Return to the same LIVE room and start again.";
            default -> "Open a TikTok LIVE with the presenter visible, then try again.";
        };
    }
}
