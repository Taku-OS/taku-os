// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import java.util.Locale;

public final class TryOnFeedbackTest {
    private static final String FALLBACK = "Couldn’t start the preview. Please try again.";

    public static void main(String[] args) {
        for (String unknown : new String[] { null, "", "unknown", "missing_key: private-value",
                "content://example.invalid/private/photo", "error\nAuthorization: Bearer private-value" }) {
            if (!FALLBACK.equals(TryOnFeedback.message(unknown))) {
                throw new AssertionError("Unexpected fallback or exposed service response");
            }
        }
        expect("image", "reference_required", "invalid_reference", "reference_permission_denied",
                "reference_expired", "reference_import_busy");
        expect("characters", "invalid_prompt");
        expect("wait", "busy");
        expect("key", "missing_key", "matting_key_required", "invalid_credential", "credential_storage_failed");
        expect("camera", "camera_permission_required", "foreground_required", "foreground_service_denied");
        expect("display", "overlay_permission_required");
        expect("retry", "no_previous_request");
        expect("tap try on", "confirmation_required");
        expect("model", "invalid_provider", "invalid_configuration");
        expect("save", "storage_failed");
        expect("window", "no_active_session", "presentation_unavailable");
        expect("live video", "live_admission_invalid", "live_start_failed");
        expect("cancelled", "live_admission_cancelled");
        expect("too long", "live_start_timeout");
        System.out.println("TryOnFeedbackTest: recovery guidance and safe fallback passed");
    }

    private static void expect(String hint, String... codes) {
        for (String code : codes) {
            String message = TryOnFeedback.message(code);
            if (FALLBACK.equals(message) || message.contains(code)
                    || !message.toLowerCase(Locale.ROOT).contains(hint)) {
                throw new AssertionError("Missing recovery guidance for " + code);
            }
        }
    }
}
