package org.agentos.assistant;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** The shared open-access request executor must never approve paid search for an untrusted app. */
public final class RedditApprovalRequestsTest {
    private static final String THREAD = "01a22265-3e17-7e91-83a6-b5e7662ded3f";
    private static final String REQUEST_ID = "00000000-0000-4000-8000-000000000251";
    private static final String QUERY = "Query: Pixel 电池 & Android";
    private static final String COMMUNITY = "Community: r/Android";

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
                .put("params", new JSONObject().put("threadId", THREAD).put("publicDiscussionApproval", true)
                        .put("reason", "Allow sending this text to the Taku search service? The search may use Taku credits.")
                        .put("approvalDetails", new JSONArray().put(QUERY).put(COMMUNITY)));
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
            check(!access("list", false).toString().contains(QUERY), "untrusted list contains no query");
            for (String method : List.of("read", "respond", "submit", "cancel")) {
                denied(method, false, "SECURE_INPUT_REQUIRED");
            }
            denied("submit", true, "INVALID_ARGUMENT");
            check(decisions.isEmpty(), "untrusted or implicit answers do not reach the broker");
            JSONArray details = access("read", true).getJSONArray("details");
            check(details.getString(0).contains("Taku credits") && details.getString(1).equals(QUERY)
                    && details.getString(2).equals(COMMUNITY), "trusted form shows complete approval details");
            access("respond", true);
            access("cancel", true);
            check(decisions.equals(List.of("accept", "cancel")), "trusted explicit decisions are forwarded");
            System.out.println("RedditApprovalRequestsTest: passed");
        } finally {
            NativeClient.transport = null;
        }
    }
}
