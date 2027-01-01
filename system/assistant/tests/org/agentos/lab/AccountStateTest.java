package org.agentos.lab;

import org.json.JSONObject;

/** Protocol guards only: synthetic native events, never an OAuth or model acceptance claim. */
public final class AccountStateTest {
    private static JSONObject view() throws Exception {
        return new JSONObject(AgentAccount.snapshot());
    }

    private static void check(boolean value) {
        if (!value) throw new AssertionError("Account invariant failed");
    }

    /** The failure shown after a pending device-code sign-in completes with the runtime's [error]. */
    private static String ended(String error) throws Exception {
        AgentAccount.starting();
        AgentAccount.started(new JSONObject().put("type", "chatgptDeviceCode").put("loginId", "ended: " + error)
                .put("verificationUrl", "https://auth.openai.com/codex/device").put("userCode", "TEST-ONLY"));
        AgentAccount.event(new JSONObject().put("method", "account/login/completed").put("params",
                new JSONObject().put("loginId", "ended: " + error).put("success", false).put("error", error)));
        check(view().getString("phase").equals("failed") && view().getString("code").isEmpty());
        return view().getString("failure");
    }

    public static void main(String[] args) throws Exception {
        AgentAccount.read(new JSONObject().put("account", JSONObject.NULL));
        AgentAccount.starting();
        AgentAccount.event(
                new JSONObject()
                        .put("method", "account/login/completed")
                        .put(
                                "params",
                                new JSONObject()
                                        .put("loginId", "protocol-only-1")
                                        .put("success", true)));
        AgentAccount.started(
                new JSONObject()
                        .put("type", "chatgptDeviceCode")
                        .put("loginId", "protocol-only-1")
                        .put("verificationUrl", "https://auth.openai.com/codex/device")
                        .put("userCode", "TEST-ONLY"));
        check(!view().getBoolean("connected"));
        check(view().getString("phase").equals("verifying"));
        check(view().getString("code").isEmpty() && view().getString("url").isEmpty());
        AgentAccount.read(
                new JSONObject()
                        .put(
                                "account",
                                new JSONObject().put("type", "chatgpt").put("planType", "free")));
        check(view().getBoolean("connected"));
        AgentAccount.read(new JSONObject().put("account", JSONObject.NULL));
        AgentAccount.starting();
        AgentAccount.started(
                new JSONObject()
                        .put("type", "chatgptDeviceCode")
                        .put("loginId", "protocol-only-2")
                        .put("verificationUrl", "https://auth.openai.com/codex/device")
                        .put("userCode", "TEST-ONLY"));
        AgentAccount.event(
                new JSONObject()
                        .put("method", "account/login/completed")
                        .put(
                                "params",
                                new JSONObject().put("loginId", "unrelated").put("success", true)));
        check(!view().getBoolean("connected") && view().getString("phase").equals("pending"));
        AgentAccount.cancelled();
        check(view().getString("code").isEmpty() && view().getString("url").isEmpty());
        AgentAccount.failed("failed to request device code: device code request failed with status 403 Forbidden");
        check(!view().getBoolean("connected") && view().getString("phase").equals("failed"));
        check(view().getString("failure").equals("blocked"));
        AgentAccount.failed("failed to request device code: device code request failed with status 503 Service Unavailable");
        check(view().getString("failure").equals("unavailable"));

        // A request that got no answer is a network failure, at the start and after a code was shown.
        String unreachable = "error sending request for url (https://auth.openai.com/oauth/token)";
        for (String detail : new String[] {"failed to request device code: " + unreachable,
                "Assistant connection timed out: account/login/start"}) {
            AgentAccount.starting();
            check(view().getString("failure").isEmpty());
            AgentAccount.failed(detail);
            check(view().getString("failure").equals("network"));
            check(!view().toString().contains("oauth/token"));
        }
        check(ended("Token exchange failed: " + unreachable).equals("network"));
        for (String detail : new String[] {"device auth timed out after 15 minutes", "Login timed out", "Login was not completed",
                "Login server error: Login cancelled", "Login server error: Sign-in failed: access_denied"})
            check(ended(detail).equals("expired"));
        // A refused location, as the browser and the device-code sign-in end with it.
        String location = "token endpoint returned status 403 Forbidden: Country, region, or territory not supported (request id: test-HKG)";
        for (String detail : new String[] {"Login server error: Token exchange failed: " + location, "device code exchange failed: " + location})
            check(ended(detail).equals("blocked"));
        // The service's own errors are not an expired code.
        for (String detail : new String[] {"device auth failed with status 500 Internal Server Error", "",
                "device code exchange failed: token endpoint returned status 429 Too Many Requests",
                "device code exchange failed: token endpoint returned status 403 Forbidden",
                "Login server error: Codex is not enabled for your workspace. Contact your workspace administrator to request access to Codex."})
            check(ended(detail).equals("unavailable"));
        AgentAccount.cancelled();
        check(view().getString("failure").isEmpty());
        System.out.println(
                "PASS: protocol-only account event race, native-read authority, cancellation and"
                    + " secret clearing. No real login simulated.");
    }
}
