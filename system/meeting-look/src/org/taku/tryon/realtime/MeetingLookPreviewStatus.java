// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

/** Local product state only; service detail is fixed non-sensitive text, never provider response bodies. */
final class MeetingLookPreviewStatus {
    static final String ZOOM_HANDOFF_LOADING = "Connecting to Zoom’s camera…";
    static final String ZOOM_PREVIEW_CLEANUP_UNCONFIRMED =
            "The private try-on session could not be confirmed closed. Zoom stayed closed. Wait a moment, then tap Retry try-on.";
    static final String ZOOM_PREVIEW_CLEANUP_TIMEOUT =
            "The private try-on session took too long to close. Zoom stayed closed. Wait a moment, then tap Retry try-on.";
    private MeetingLookPreviewStatus() { }
    static boolean terminal(String state) { return "failed".equals(state) || "stopped".equals(state); }

    static String zoomHandoffLoading(String state) {
        return "handoff_waiting".equals(state) ? ZOOM_HANDOFF_LOADING : "Finishing your private preview…";
    }

    static String zoomHandoffFailure(String detail) {
        if (detail != null && (detail.startsWith(ZOOM_PREVIEW_CLEANUP_UNCONFIRMED)
                || detail.startsWith(ZOOM_PREVIEW_CLEANUP_TIMEOUT))) return detail;
        String message = "Could not apply your look to Zoom’s camera. Zoom stayed closed.";
        return detail != null && detail.contains("restoration is not confirmed") ? message + " " + detail : message;
    }

    static String loadingMessage(boolean preparing, boolean cameraLive, String serviceState) {
        if (!preparing) return "";
        return switch (serviceState) {
            case "authorizing" -> "Connecting to try-on…";
            case "connecting" -> "Applying your outfit…";
            case "running" -> "Showing your new look…";
            default -> cameraLive ? "Preparing try-on…" : "Opening camera…";
        };
    }

    static String message(String state, String detail) {
        String value = detail == null ? "" : detail;
        if (value.startsWith("XMax cannot open live try-on because "))
            return value + " The camera is off. Tap Retry try-on when you are ready.";
        if (value.contains("INTERNAL_ERROR"))
            return "The try-on service encountered an error before your look was ready. The camera is off. Tap Retry try-on when you are ready.";
        if (value.contains("60-second") || value.contains("safety limit"))
            return "This try-on preview has ended and the camera is off. Your outfit image is still available. Tap Retry try-on to start again.";
        if (value.contains("camera bridge") || value.contains("Camera bridge") || value.contains("camera connection")
                || value.startsWith("Camera video") || value.startsWith("The camera"))
            return value + " Tap Retry try-on to start again.";
        if (value.contains("30 seconds") || value.contains("timed out") || value.contains("timeout")
                || value.contains("25 seconds"))
            return "The try-on preview timed out before your look was ready. The camera is off. Tap Retry try-on when you are ready.";
        if (value.contains("authorization") || value.contains("balance") || value.contains("billing"))
            return "The try-on connection or account is unavailable. The camera is off. Check connection settings, then tap Retry try-on.";
        if (value.contains("network"))
            return "Could not connect to the try-on service. Your look was not ready and the camera is off. Check your network, then tap Retry try-on.";
        if (value.contains("signaling") || value.contains("connection") || value.contains("connect to cloud video"))
            return "Try-on video could not start. The camera is off. Tap Retry try-on to start again.";
        return "failed".equals(state)
                ? "Try-on did not finish and no look is ready to confirm. The camera is off. Tap Retry try-on when you are ready."
                : "This try-on has ended and the camera is off. Your outfit image is still available. Tap Retry try-on to start again.";
    }
}
