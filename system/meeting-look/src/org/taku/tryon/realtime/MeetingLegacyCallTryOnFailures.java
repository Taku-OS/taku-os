// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

/** Fixed, non-sensitive product messages. Never includes provider response bodies or exception text. */
final class MeetingLegacyCallTryOnFailures {
    private MeetingLegacyCallTryOnFailures() {}
    static String token(String code, int status) {
        if ("missing_key".equals(code)) return "Save your fal Key in connection settings first.";
        if ("token_auth_failed".equals(code)) return "fal authorization failed. Check your saved key and account access.";
        if ("token_invalid_response".equals(code)) return "fal returned an invalid authorization response. Try-on has not started. Try again later.";
        if ("token_cancelled".equals(code)) return "Cloud authorization was cancelled. Try-on has not started.";
        if ("token_http_failed".equals(code)) {
            if (status == 429) return "Too many fal authorization requests. Try again later.";
            if (status == 402) return "Your fal balance or billing is not ready. Check your account and try again.";
            if (status >= 500 && status <= 599) return "fal authorization is temporarily unavailable. Try-on has not started. Try again later.";
            return "fal rejected this authorization request. Try-on has not started. Check your account and service settings.";
        }
        if ("token_network_failed".equals(code)) return "Could not reach fal authorization. Check your network and try again.";
        return "Could not authorize cloud access. Try-on has not started. Try again later.";
    }
    static boolean normalCloudEnd(String code) { return "session_limit".equals(code); }
    static String cloud(String code, java.util.Map<String, Object> evidence) {
        String preparation = preparationFailure(code, evidence);
        if (preparation != null) return preparation;
        if ("fal_endpoint_error".equals(code) && evidence != null
                && "INTERNAL_ERROR".equals(evidence.get("serverErrorCode")))
            return "Cloud service error (INTERNAL_ERROR). Try-on stopped. Please try again later.";
        return cloud(code);
    }
    private static String preparationFailure(String code, java.util.Map<String, Object> evidence) {
        if (evidence == null || !("invalid_signal".equals(code) || "model_reported_error".equals(code)
                || "cloud_auth_failed".equals(code))) return null;
        Object step = evidence.get("providerStep");
        boolean preparing = "temporary_key".equals(step) || "session_create".equals(step)
                || "session_parse".equals(step) || "reference_sts".equals(step) || "reference_upload".equals(step);
        if (!preparing) return null;
        if (evidence.get("providerApiCode") instanceof Number apiCode) {
            String rejection = switch (apiCode.intValue()) {
                case 46006 -> "this account has no available live try-on quota.";
                case 46007, 46032 -> "the concurrent session limit has been reached.";
                case 46008 -> "the live model is currently unavailable.";
                case 46017 -> "this account has insufficient balance.";
                case 46018, 46019 -> "temporary session authorization has expired or run out of points.";
                default -> null;
            };
            if (rejection != null) return "XMax cannot open live try-on because " + rejection;
        }
        if ("cloud_auth_failed".equals(code))
            return "XMax authorization failed. Check your saved key and selected region.";
        if ("network_failure".equals(evidence.get("providerFailureKind")))
            return "Could not reach XMax while preparing try-on. Check your connection and try again.";
        Object status = evidence.get("providerHttpStatus");
        if (status instanceof Number) {
            int http = ((Number) status).intValue();
            if (http == 429) return "XMax is receiving too many requests. Please try again later.";
            if (http >= 500 && http <= 599) return "XMax is temporarily unavailable. Please try again later.";
        }
        if (!"invalid_signal".equals(code) && !"model_reported_error".equals(code)) return null;
        if ("temporary_key".equals(step)) return "XMax could not prepare authorization. Check connection diagnostics before retrying.";
        if ("session_create".equals(step) || "session_parse".equals(step))
            return "XMax could not prepare a valid video session. No try-on video was generated.";
        if ("reference_sts".equals(step)) return "XMax could not prepare the outfit image upload. Check connection diagnostics before retrying.";
        return "XMax could not receive the outfit image. Check connection diagnostics before retrying.";
    }
    static String cloud(String code) {
        if (normalCloudEnd(code)) return "The 60-second session ended. Restoring the original picture and filters.";
        if ("lucy_session_busy".equals(code)) return "Another Lucy session is still closing or your account has reached its session limit. Wait a moment, then start again manually.";
        if ("cloud_auth_failed".equals(code)) return "Cloud try-on authorization failed. Disconnected.";
        if ("model_control_rejected".equals(code)) return "The model rejected this outfit description or reference image. Adjust it and try again.";
        if ("first_frame_timeout".equals(code)) return "No cloud video arrived within 30 seconds. Try-on stopped. Please try again later.";
        if ("return_frame_failed".equals(code)) return "Could not process the returned video. Disconnected. Start again to retry.";
        if ("input_frame_failed".equals(code)) return "Could not process camera video. Disconnected. Start again to retry.";
        if ("invalid_signal".equals(code) || "invalid_request".equals(code)) return "The try-on service returned invalid data. Disconnected. Check component versions.";
        if ("fal_endpoint_error".equals(code) || "model_reported_error".equals(code)) return "The cloud model reported a processing failure. Disconnected. Try again later.";
        if ("peer_failed".equals(code) || "peer_negotiation_failed".equals(code)) return "Cloud video negotiation failed. Try-on stopped. Check your network and try again.";
        if ("signal_backpressure".equals(code)) return "Try-on stopped because video processing could not keep up.";
        if ("websocket_closed".equals(code)) return "The cloud signaling connection closed. Try-on stopped. Check connection diagnostics for the stage.";
        if ("websocket_error".equals(code) || "websocket_open_failed".equals(code))
            return "Cloud signaling failed. Try-on stopped. Check connection diagnostics before retrying.";
        if ("peer_creation_failed".equals(code) || "rtc_internal_error".equals(code))
            return "Could not set up live video on this device. Try-on stopped. Check connection diagnostics.";
        if ("restore_unconfirmed".equals(code)) return "Disconnected, but camera restoration is not confirmed. Stop the camera before retrying.";
        return "The live connection could not continue. Try-on stopped. Check connection diagnostics before retrying.";
    }
    static String safeCode(String code) {
        if (code == null) return "unknown_failure";
        switch (code) {
            case "none": case "unknown_failure":
            case "websocket_closed": case "websocket_error": case "websocket_open_failed":
            case "rtc_internal_error": case "peer_creation_failed": case "listener_failed":
            case "invalid_ice_restart": case "ice_restart_limit": case "too_many_ice_candidates":
            case "rtc_start_failed": case "source_identity_changed": case "segment_failure":
            case "session_failure": case "restore_unconfirmed": case "duration_complete":
            case "session_wall_limit": case "camera_wait_timeout": case "handoff_prepare_timeout":
            case "handoff_wait_timeout": case "camera_stalled": case "camera_stopped":
            case "missing_key": case "token_auth_failed": case "token_invalid_response": case "token_cancelled":
            case "token_http_failed": case "token_network_failed": case "session_limit": case "lucy_session_busy": case "cloud_auth_failed":
            case "model_control_rejected": case "first_frame_timeout": case "return_frame_failed": case "input_frame_failed":
            case "invalid_signal": case "invalid_request": case "fal_endpoint_error": case "model_reported_error":
            case "peer_failed": case "peer_negotiation_failed": case "signal_backpressure": return code;
            default:
                String bridge = bridgeCode(code);
                return !"bridge_failed".equals(bridge) || "bridge_failed".equals(code) ? bridge : "unknown_failure";
        }
    }
    /** Retain only fixed codes emitted by the app bridge, Provider or native relay. */
    static String bridgeCode(String code) {
        if (code == null) return "bridge_failed";
        switch (code) {
            case "bridge_invalid_duration": case "bridge_invalid_response": case "bridge_invalid_frame":
            case "bridge_invalid_return": case "bridge_not_started": case "bridge_unavailable": case "bridge_failed":
            case "permission_denied": case "caller_denied": case "busy": case "session_busy":
            case "configuration_busy": case "configuration_invalid": case "configuration_changed":
            case "recovery_required": case "expired": case "lease_changed": case "setup_timeout": case "start_failed":
            case "source_invalid": case "return_invalid": case "jpeg_invalid": case "stale_sequence":
            case "no_session": case "session_mismatch": case "client_gone": case "client_lost":
            case "source_stalled": case "return_stalled": case "channel_failed":
            case "invalid_request": case "invalid_result": case "path_invalid":
            case "private_directory_required": case "private_file_required": case "private_file_changed": case "file_busy":
                return code;
            default: return "bridge_failed";
        }
    }
    static String bridge(String code) {
        switch (bridgeCode(code)) {
            case "permission_denied": return "Camera bridge access is not allowed. Check that the app and system components match.";
            case "caller_denied": return "Camera bridge identity verification failed. Check the app signature and system components.";
            case "busy": case "session_busy": return "The camera bridge is in use. Stop the other session and try again.";
            case "configuration_busy": return "Camera effect settings are changing. Wait for them to finish before starting.";
            case "configuration_invalid": return "Camera effect settings do not support try-on. Check the current configuration.";
            case "configuration_changed": return "Camera effect settings changed during try-on. The connection stopped.";
            case "recovery_required": return "Camera restoration is still pending. Check that the original effect is restored before retrying.";
            case "start_failed": return "The camera bridge could not start. Check the effect service and restoration status.";
            case "setup_timeout": return "The camera bridge timed out during setup. Check the effect service.";
            case "lease_changed": return "Camera bridge ownership changed. The connection stopped.";
            case "expired": return "The camera bridge session expired. Disconnected.";
            case "no_session": case "bridge_not_started": return "No camera bridge session is available. Please start again.";
            case "session_mismatch": return "The camera bridge session does not match. Try-on stopped.";
            case "client_gone": case "client_lost": return "The camera bridge lost contact with try-on. The session ended.";
            case "source_stalled": return "The camera stopped providing video. The bridge session ended.";
            case "return_stalled": return "The camera bridge stopped receiving processed video. The session ended.";
            case "source_invalid": case "bridge_invalid_frame": return "Camera video failed format, size, or integrity checks.";
            case "return_invalid": case "bridge_invalid_return": return "Processed video does not meet camera bridge data or size requirements. Try-on stopped.";
            case "jpeg_invalid": return "Camera bridge JPEG validation failed. Try-on stopped.";
            case "stale_sequence": return "The camera bridge received duplicate or expired video. Try-on stopped.";
            case "invalid_request": case "bridge_invalid_duration": return "The camera bridge rejected the request format. Check app and system component versions.";
            case "invalid_result": case "bridge_invalid_response": return "The camera bridge returned an invalid data format. Check app and system component versions.";
            case "private_directory_required": return "Camera bridge directory permissions or security labels failed validation. Disconnected.";
            case "private_file_required": return "Camera bridge file permissions or security labels failed validation. Disconnected.";
            case "private_file_changed": case "file_busy": return "A camera bridge file changed or is in use. Disconnected.";
            case "path_invalid": return "Camera bridge path validation failed. Disconnected.";
            case "bridge_unavailable": return "Live try-on cannot access the system camera connection. Try-on stopped. Check device camera support before retrying.";
            default: return "The camera connection is unavailable. Try-on stopped. Check the camera effect service.";
        }
    }
    static String deadline(String code, String phase) {
        if ("duration_complete".equals(code) && "preview".equals(phase))
            return "The 60-second preview ended. Restoring the original picture and filters. Your outfit is saved for another try-on.";
        if ("session_wall_limit".equals(code)) return "The 145-second safety limit was reached. Restoring the original picture and filters. Your outfit is saved.";
        return deadline(code);
    }
    static String deadline(String code) {
        if ("duration_complete".equals(code)) return "The 60-second session ended. Restoring the original picture and filters.";
        if ("camera_wait_timeout".equals(code)) return "No camera video arrived within 25 seconds. Stopped. Start again and open the call camera promptly.";
        if ("handoff_prepare_timeout".equals(code)) return "Camera handoff took over 25 seconds. Try-on stopped. Restoring the original picture and filters. Please try again.";
        if ("handoff_wait_timeout".equals(code)) return "No call camera video arrived within 25 seconds. Try-on stopped. Restoring the original picture and filters.";
        if ("camera_stalled".equals(code)) return "Camera video paused for over 3 seconds. Live effects stopped. Restoring the original picture.";
        return "The camera stopped providing video. Cloud disconnected. Restoring the original picture.";
    }
}
