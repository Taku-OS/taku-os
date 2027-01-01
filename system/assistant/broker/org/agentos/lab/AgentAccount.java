package org.agentos.lab;

import org.json.JSONObject;

/** Native account state held only in RAM. Login artifacts never enter task/projection files. */
final class AgentAccount {
    private static volatile String view = "{\"phase\":\"loading\",\"connected\":false}";
    private static boolean connected;
    private static String phase = "loading", plan = "", kind = "", loginId = "";
    private static String url = "", code = "", message = "Checking account connection…";
    /** Why the last sign-in failed: "network", "blocked", "expired" (or not approved), "unavailable"; else empty. */
    private static String failure = "";
    private static String completedId = "", completedError = "";
    private static boolean completedSuccessfully;
    static boolean refreshRequested;

    static String snapshot() {
        return view;
    }

    static String loginId() {
        return loginId;
    }

    static void gateway(boolean ready, String detail) throws Exception {
        clearAttempt();
        connected = ready; kind = "magpie"; plan = "";
        phase = ready ? "connected" : "disconnected";
        message = ready ? "Local Magpie is connected. The model service will be verified when requested." : detail;
        publish();
    }

    private static void publish() throws Exception {
        view =
                new JSONObject()
                        .put("connected", connected)
                        .put("phase", phase)
                        .put("plan", plan)
                        .put("kind", kind)
                        .put("url", url)
                        .put("code", code)
                        .put("message", message)
                        .put("failure", failure)
                        .toString();
    }

    private static void clearAttempt() {
        loginId = "";
        url = "";
        code = "";
        failure = "";
    }

    static void read(JSONObject response) throws Exception {
        JSONObject account = response.optJSONObject("account");
        connected = account != null;
        kind = connected ? account.optString("type") : "";
        plan = connected ? account.optString("planType", "") : "";
        if (connected) {
            clearAttempt();
            phase = "connected";
            message = "Account connected. You can start a conversation.";
        } else if (!phase.equals("pending")
                && !phase.equals("starting")
                && !phase.equals("failed")) {
            clearAttempt();
            phase = "disconnected";
            message = "Connect an account to get started with Taku.";
        }
        publish();
    }

    static void starting() throws Exception {
        clearAttempt();
        phase = "starting";
        message = "Preparing official authorization…";
        publish();
    }

    static void started(JSONObject response) throws Exception {
        loginId = response.getString("loginId");
        boolean deviceCode = "chatgptDeviceCode".equals(response.getString("type"));
        url = response.getString(deviceCode ? "verificationUrl" : "authUrl");
        code = deviceCode ? response.getString("userCode") : "";
        phase = "pending";
        message = "Complete authorization on the official page. Connection status updates automatically.";
        if (loginId.equals(completedId)) finish();
        else publish();
    }

    static void event(JSONObject event) throws Exception {
        String method = event.optString("method");
        JSONObject params = event.optJSONObject("params");
        if (params == null) return;
        if (method.equals("account/updated")) refreshRequested = true;
        if (method.equals("account/login/completed")) {
            completedId = params.optString("loginId", "");
            completedSuccessfully = params.optBoolean("success");
            completedError = params.optString("error", "");
            if (!loginId.isEmpty() && loginId.equals(completedId)) finish();
            if (completedSuccessfully) refreshRequested = true;
        }
    }

    private static void finish() throws Exception {
        if (!completedSuccessfully) {
            fail(lapsed(completedError) ? "expired" : reason(completedError));
            return;
        }
        clearAttempt();
        phase = "verifying";
        message = "Authorization complete. Confirming your account…";
        // A success event alone never changes connected to true; account/read is authoritative.
        refreshRequested = true;
        publish();
    }

    static void cancelled() throws Exception {
        clearAttempt();
        phase = "disconnected";
        message = "This sign-in was cancelled.";
        publish();
    }

    /** A sign-in or account request that ended without an authorization page; {@code detail} is the runtime's error. */
    static void failed(String detail) throws Exception {
        fail(reason(detail));
    }

    private static String reason(String detail) {
        return unreachable(detail) ? "network" : blocked(detail) ? "blocked" : "unavailable";
    }

    /**
     * Whether OpenAI refused the connection itself, as it does from a location it does not support.
     * Codex 0.161.0 passes on that reason for a token request, but only the status for a device code.
     */
    private static boolean blocked(String detail) {
        return detail.contains("region, or territory not supported") || detail.contains("unsupported_country_region_territory")
                || detail.contains("device code request failed with status 403");
    }

    /**
     * Whether the runtime's request got no answer: reqwest's own words for a transport failure, or
     * no reply to the broker in time. The text can hold a URL, so only this verdict leaves here.
     */
    private static boolean unreachable(String detail) {
        return detail.contains("error sending request") || detail.contains("request or response body error")
                || detail.startsWith("Assistant connection timed out")
                || detail.startsWith("Assistant network connection failed");
    }

    /**
     * Whether a started sign-in ran out, was cancelled or was declined, in Codex 0.161.0's words
     * (codex-rs `login` and `app-server`). Any other text is the service's or runtime's own error.
     */
    private static boolean lapsed(String detail) {
        return detail.startsWith("device auth timed out") || detail.equals("Login timed out")
                || detail.endsWith("Login was not completed") || detail.endsWith("Login cancelled")
                || detail.endsWith("Sign-in failed: access_denied");
    }

    private static void fail(String reason) throws Exception {
        clearAttempt();
        phase = "failed";
        failure = reason;
        message = switch (reason) {
            case "network" -> "Cannot connect to the authorization service. Check your network and retry.";
            case "blocked" -> "The authorization service refused this connection; its location may not be supported. Change network or VPN and retry.";
            case "expired" -> "Authorization was not completed or has expired. Please reconnect.";
            default -> "The authorization service refused the request. Please retry later.";
        };
        publish();
    }
}
