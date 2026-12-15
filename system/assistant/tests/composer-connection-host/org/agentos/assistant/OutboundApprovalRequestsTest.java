package org.agentos.assistant;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** The shared open-access request executor must never approve outbound phone actions for an untrusted app. */
public final class OutboundApprovalRequestsTest {
    private static final String THREAD = "01a22265-3e17-7e91-83a6-b5e7662ded3f";
    private static final String REQUEST_ID = "00000000-0000-4000-8000-000000000251";
    private static final String PAGE = "pageUrl: https://fixture.invalid/place";
    private static final String IMAGE = "imageUrl: https://fixture.invalid/place/picture.png";

    private static JSONObject input(String method) {
        JSONObject request = new JSONObject().put("threadId", THREAD);
        if (!method.equals("list")) request.put("key", REQUEST_ID);
        if (method.equals("respond")) request.put("response", new JSONObject().put("decision", "accept"));
        if (method.equals("submit")) request.put("values", new JSONObject());
        return request;
    }

    private static JSONObject access(String method, boolean trusted) {
        return AssistantRequests.execute("requests/" + method, input(method), null, trusted);
    }

    private static void check(boolean passed, String explanation) {
        if (!passed) throw new AssertionError(explanation);
    }

    private static void denied(String method, boolean trusted, String expected) {
        try {
            access(method, trusted);
            throw new AssertionError(method + " unexpectedly succeeded");
        } catch (Exception refused) {
            check(refused instanceof IOException && expected.equals(refused.getMessage()), method + ": " + refused);
        }
    }

    public static void main(String[] arguments) throws Exception {
        JSONObject card = new JSONObject().put("key", REQUEST_ID).put("method", "phone/action/requestApproval")
                .put("params", new JSONObject().put("threadId", THREAD).put("outboundPhoneApproval", true)
                        .put("reason", "Allow opening this web page to get a picture for the card? The address leaves the device.")
                        .put("approvalDetails", new JSONArray().put(PAGE).put(IMAGE)));
        List<String> decisions = new ArrayList<>();
        NativeClient.transport = request -> {
            return switch (request.getString("op")) {
                case "state" -> new JSONObject().put("requests", new JSONArray().put(card));
                case "respond" -> {
                    check(request.getString("key").equals(REQUEST_ID), "approve only the requested card");
                    decisions.add(request.getJSONObject("response").getString("decision"));
                    yield new JSONObject();
                }
                default -> throw new AssertionError("unexpected broker operation");
            };
        };
        try {
            check(!access("list", false).toString().contains(PAGE), "untrusted list contains no page URL");
            for (String method : List.of("read", "respond", "submit", "cancel")) {
                denied(method, false, "SECURE_INPUT_REQUIRED");
            }
            denied("submit", true, "INVALID_ARGUMENT");
            check(decisions.isEmpty(), "untrusted or implicit answers do not reach the broker");
            JSONArray details = access("read", true).getJSONArray("details");
            check(details.getString(0).contains("address leaves") && details.getString(1).equals(PAGE)
                    && details.getString(2).equals(IMAGE), "trusted form shows complete approval details");
            access("respond", true);
            access("cancel", true);
            check(decisions.equals(List.of("accept", "cancel")), "trusted explicit decisions are forwarded");
            System.out.println("OutboundApprovalRequestsTest: passed");
        } finally {
            NativeClient.transport = null;
        }
    }
}
