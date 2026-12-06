// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

public final class MeetingLookPreviewStatusTest {
    public static void main(String[] args) {
        check("Opening camera…", true, false, "");
        check("Preparing try-on…", true, true, "waiting_camera");
        check("Connecting to try-on…", true, true, "authorizing");
        check("Applying your outfit…", true, true, "connecting");
        check("Showing your new look…", true, true, "running");
        check("", false, true, "running");
        check("", false, false, "failed");
        check("", false, false, "stopped");
        String handoffFailure = MeetingLookPreviewStatus.zoomHandoffFailure("Camera connection unavailable.");
        if (!handoffFailure.contains("Zoom stayed closed.")) throw new AssertionError(handoffFailure);
        String unconfirmed = "Try-on disconnected, but filter restoration is not confirmed. Stop the camera and check the effect service.";
        if (!MeetingLookPreviewStatus.zoomHandoffFailure(unconfirmed).contains(unconfirmed)) {
            throw new AssertionError("Handoff failure must retain an unconfirmed restoration warning");
        }
        if (!"Finishing your private preview…".equals(MeetingLookPreviewStatus.zoomHandoffLoading("handoff_preparing"))
                || !MeetingLookPreviewStatus.ZOOM_HANDOFF_LOADING.equals(MeetingLookPreviewStatus.zoomHandoffLoading("handoff_waiting"))) {
            throw new AssertionError("Preview cleanup and Zoom camera connection must show their own stages");
        }
        String cleanupTimeout = MeetingLookPreviewStatus.ZOOM_PREVIEW_CLEANUP_TIMEOUT;
        if (!cleanupTimeout.equals(MeetingLookPreviewStatus.zoomHandoffFailure(cleanupTimeout))) {
            throw new AssertionError("Cloud cleanup timeout must remain visible in the preview");
        }
        String balance = MeetingLegacyCallTryOnFailures.cloud("model_reported_error",
                java.util.Map.of("providerStep", "session_create", "providerApiCode", 46017));
        if (!MeetingLookPreviewStatus.message("failed", balance).contains("insufficient balance")) {
            throw new AssertionError("Documented account failure must be visible in the preview");
        }
        System.out.println("MeetingLookPreviewStatusTest passed");
    }

    private static void check(String expected, boolean preparing, boolean cameraLive, String serviceState) {
        String actual = MeetingLookPreviewStatus.loadingMessage(preparing, cameraLive, serviceState);
        if (!expected.equals(actual)) {
            throw new AssertionError(serviceState + " expected '" + expected + "' but got '" + actual + "'");
        }
    }
}
