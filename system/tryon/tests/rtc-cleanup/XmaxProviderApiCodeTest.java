// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import java.util.Map;
import org.json.JSONObject;

public final class XmaxProviderApiCodeTest {
    private static final String PRIVATE_MESSAGE = "fixture-private-provider-message";
    private static final String PRIVATE_TRACE = "fixture-private-provider-trace";

    public static void main(String[] args) throws Exception {
        XmaxSessionClient.Failure failure = rejectedSession(failedEnvelope("46017"));
        check("model_reported_error".equals(failure.getMessage()) && failure.getCause() == null,
                "only fixed exception text leaves the response parser");

        CallTryOnRtcDiagnostics diagnostics = new CallTryOnRtcDiagnostics();
        diagnostics.begin();
        diagnostics.providerFailure(failure.providerStep, failure.providerFailureKind,
                failure.providerHttpStatus, failure.providerApiCode);
        Map<String, Object> captured = diagnostics.snapshot();
        JSONObject saved = sanitize(new JSONObject(captured)
                .put("message", PRIVATE_MESSAGE).put("traceid", PRIVATE_TRACE));
        check("session_create".equals(saved.getString("providerStep")) && saved.getInt("providerHttpStatus") == 200
                        && "business_rejected".equals(saved.getString("providerFailureKind"))
                        && saved.getInt("providerApiCode") == 46017,
                "HTTP 200 still records the exact allowlisted session rejection code");
        check(!captured.toString().contains(PRIVATE_MESSAGE) && !captured.toString().contains(PRIVATE_TRACE)
                        && !saved.has("message") && !saved.has("traceid"),
                "raw provider error details are excluded from diagnostics");
        String message = CallTryOnFailures.cloud(failure.code, captured);
        check(message.contains("insufficient balance") && !message.contains(PRIVATE_MESSAGE)
                        && !message.contains(PRIVATE_TRACE),
                "fixed account failure guidance reaches the native UI");
        for (Object code : new Object[]{"46017", 46017.0, 46016}) {
            String fallback = CallTryOnFailures.cloud(failure.code, Map.of("providerStep", "session_create",
                    "providerFailureKind", "business_rejected", "providerApiCode", code));
            check(!fallback.contains("insufficient balance"), "untrusted typed evidence does not trigger balance guidance");
        }

        for (String code : new String[]{"\"46017\"", "46017.0", "46017.5", "4295013313", "46016", "true", "null", "{}"}) {
            check(rejectedSession(failedEnvelope(code)).providerApiCode == 0,
                    "unrecognized or incorrectly typed response codes are omitted");
        }
        for (Object code : new Object[]{"46017", 46017.0, 4_295_013_313L, 46016, true, JSONObject.NULL}) {
            check(!sanitize(new JSONObject().put("providerFailureKind", "business_rejected")
                    .put("providerApiCode", code)).has("providerApiCode"), "stored diagnostics use the same allowlist");
        }
        check(!sanitize(new JSONObject().put("providerFailureKind", "http_rejected")
                .put("providerApiCode", 46017)).has("providerApiCode"), "HTTP rejections do not record a business code");
        CallTryOnRtcDiagnostics legacy = new CallTryOnRtcDiagnostics();
        legacy.providerFailure("session_create", "business_rejected", 200);
        check(!legacy.snapshot().containsKey("providerApiCode"), "existing diagnostics callers can omit the code");

        System.out.println("XmaxProviderApiCodeTest passed");
    }

    private static String failedEnvelope(String code) {
        return "{\"success\":false,\"code\":" + code + ",\"message\":\"" + PRIVATE_MESSAGE
                + "\",\"traceid\":\"" + PRIVATE_TRACE + "\"}";
    }

    private static XmaxSessionClient.Failure rejectedSession(String raw) throws Exception {
        XmaxSessionClient client = new XmaxSessionClient("global", new XmaxSessionClient.Http() {
            @Override public JSONObject json(String method, String url, String key, JSONObject body, boolean cleanup)
                    throws XmaxSessionClient.Failure {
                if (url.endsWith("/temporary-api-key"))
                    return XmaxSessionClient.object("temporaryApiKey", "fixture-temporary-key");
                check(url.endsWith("/session"), "the fake cloud only handles session creation");
                try { return XmaxSessionClient.Network.envelope(raw, cleanup); }
                catch (XmaxSessionClient.Failure rejected) { throw rejected.at("unknown", 200); }
            }
            @Override public void upload(String url, Map<String, String> headers, byte[] bytes) {
                throw new AssertionError("a rejected session cannot upload an outfit");
            }
            @Override public void cancel() {}
            @Override public int lastStatus() { return 200; }
        });
        try { client.open("fixture-permanent-key"); }
        catch (XmaxSessionClient.Failure failure) { return failure; }
        throw new AssertionError("expected XMax to reject this session");
    }

    private static JSONObject sanitize(JSONObject rtc) throws Exception {
        return CallTryOnDiagnosticStore.sanitize(new JSONObject().put("rtc", rtc)).getJSONObject("rtc");
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
