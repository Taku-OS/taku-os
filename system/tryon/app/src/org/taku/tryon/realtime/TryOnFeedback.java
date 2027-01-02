// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

/** The UI only exposes fixed copy. Never surface an arbitrary service response, URI or credential. */
final class TryOnFeedback {
    private TryOnFeedback() {}

    static String message(String code) {
        return switch (code == null ? "" : code) {
            case "reference_required" -> "Choose a reference image first.";
            case "invalid_reference", "reference_permission_denied" -> "Can’t open that image. Choose another photo.";
            case "live_admission_invalid" -> "This request expired. Try again from the live video.";
            case "reference_expired" -> "This reference expired. Choose a new image.";
            case "reference_changed" -> "This reference changed. Start a new preview.";
            case "reference_import_busy" -> "An image is still being prepared. Try again in a moment.";
            case "invalid_prompt" -> "Use 2,000 characters or fewer.";
            case "busy" -> "Wait for the current preview to finish.";
            case "missing_key" -> "Sign in to your Taku account or add your own key in Settings.";
            case "matting_key_required" -> "Add a fal matting key for your own API key in Settings.";
            case "taku_not_signed_in" -> "Sign in to your Taku account or add your own API key in Settings.";
            case "taku_insufficient_credits" -> "Your Taku Credits balance is too low. Top up or use your own API key.";
            case "taku_daily_cap_exceeded" -> "Today’s free preview limit has been reached. Try again tomorrow.";
            case "taku_session_busy" -> "Another live try-on session is active on your Taku account. Wait a moment.";
            case "taku_service_unavailable" -> "Taku cloud try-on is temporarily unavailable. Try again or use your own key.";
            case "camera_permission_required" -> "Allow camera access to preview a look.";
            case "overlay_permission_required" -> "Allow Taku Try-On to display over other apps.";
            case "confirmation_required" -> "Review the selected item and tap Try on to start a new preview.";
            case "no_previous_request" -> "No preview to retry. Start a new preview.";
            case "invalid_credential" -> "Check the key format and paste the entire key.";
            case "credential_storage_failed" -> "Couldn’t update this key. Try again.";
            case "invalid_provider", "invalid_configuration" -> "Check the model and region.";
            case "storage_failed" -> "Couldn’t save your changes. Try again.";
            case "no_active_session", "presentation_unavailable" -> "No preview window is available.";
            case "live_admission_cancelled" -> "Try-on cancelled.";
            case "live_start_timeout" -> "The preview took too long to open. Try again.";
            case "foreground_required", "foreground_service_denied" -> "Open AI try-on and check camera access before starting.";
            case "live_start_failed" -> "Couldn’t open live try-on. Return to the live video and try again.";
            default -> "Couldn’t start the preview. Please try again.";
        };
    }
}
