// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import org.json.JSONObject;

public final class MeetingLegacyXmaxProviderApiCodeTest {
    public static void main(String[] args) throws Exception {
        MeetingLegacyXmaxSessionClient.Failure failure = rejection(
                "{\"success\":false,\"code\":46017,\"message\":\"private response\",\"traceid\":\"private trace\"}");
        failure = failure.at("unknown", 200).at("session_create", 0);
        check("model_reported_error".equals(failure.getMessage()) && failure.getCause() == null,
                "the exception keeps fixed text");

        MeetingLegacyCallTryOnRtcDiagnostics diagnostics = new MeetingLegacyCallTryOnRtcDiagnostics();
        diagnostics.begin();
        diagnostics.providerFailure(failure.providerStep, failure.providerFailureKind,
                failure.providerHttpStatus, failure.providerApiCode);
        JSONObject rtc = sanitize(new JSONObject(diagnostics.snapshot()));
        check("session_create".equals(rtc.getString("providerStep")) && rtc.getInt("providerHttpStatus") == 200
                && "business_rejected".equals(rtc.getString("providerFailureKind")) && rtc.getInt("providerApiCode") == 46017,
                "a documented code survives HTTP and step annotations and reaches diagnostics");

        for (String code : new String[]{"\"46017\"", "46017.5", "4295013313", "46016", "null"})
            check(rejection("{\"success\":false,\"code\":" + code + "}").providerApiCode == 0,
                    "unrecognized provider field is omitted");
        check(!sanitize(new JSONObject().put("providerFailureKind", "business_rejected")
                .put("providerApiCode", "46017")).has("providerApiCode"), "persisted strings cannot supply a code");
        check(!sanitize(new JSONObject().put("providerFailureKind", "business_rejected")
                .put("providerApiCode", 46016)).has("providerApiCode"), "persisted undocumented values are omitted");
        check(!sanitize(new JSONObject().put("providerFailureKind", "http_rejected")
                .put("providerApiCode", 46017)).has("providerApiCode"), "HTTP failures do not carry a business code");

        System.out.println("MeetingLegacyXmaxProviderApiCodeTest passed");
    }

    private static MeetingLegacyXmaxSessionClient.Failure rejection(String raw) throws Exception {
        try {
            MeetingLegacyXmaxSessionClient.Network.envelope(raw, false);
        } catch (MeetingLegacyXmaxSessionClient.Failure failure) {
            return failure;
        }
        throw new AssertionError("expected a business rejection");
    }

    private static JSONObject sanitize(JSONObject rtc) throws Exception {
        return MeetingLegacyCallTryOnDiagnosticStore.sanitize(new JSONObject().put("rtc", rtc)).getJSONObject("rtc");
    }

    private static void check(boolean result, String message) {
        if (!result) throw new AssertionError(message);
    }
}
