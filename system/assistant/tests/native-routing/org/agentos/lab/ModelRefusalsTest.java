package org.agentos.lab;

import org.json.JSONArray;
import org.json.JSONObject;

/** The runtime default leaves a model the signed-in account refused (issue #262). */
public final class ModelRefusalsTest {
    private static final String THREAD = "10000000-0000-4000-8000-000000000001";
    private static final String REFUSAL = "{\"type\":\"error\",\"status\":400,\"error\":{\"type\":\"invalid_request_error\","
            + "\"message\":\"The 'gpt-6.1-sol' model is not supported when using Codex with a ChatGPT account.\","
            + "\"code\":\"model_not_found\",\"subreason\":\"model_not_in_accessible_catalog\"}}";
    private static int checks;

    private static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }

    private static JSONObject completed(String status, JSONObject error) {
        JSONObject turn = new JSONObject().put("id", "turn-1").put("status", status);
        if (error != null) turn.put("error", error);
        return new JSONObject().put("method", "turn/completed")
                .put("params", new JSONObject().put("threadId", THREAD).put("turn", turn));
    }

    private static JSONObject catalog() {
        return new JSONObject().put("data", new JSONArray()
                .put(new JSONObject().put("model", "gpt-6.1-sol").put("isDefault", true))
                .put(new JSONObject().put("model", "gpt-hidden").put("hidden", true))
                .put(new JSONObject().put("model", "gpt-6-astra"))
                .put(new JSONObject().put("model", "gpt-6-luna")));
    }

    private static String defaultOf(JSONObject result) {
        String found = null;
        JSONArray models = result.getJSONArray("data");
        for (int i = 0; i < models.length(); i++) {
            if (!models.getJSONObject(i).optBoolean("isDefault")) continue;
            check(found == null, "A catalog names one default");
            found = models.getJSONObject(i).getString("model");
        }
        return found;
    }

    public static void main(String[] args) throws Exception {
        ModelRefusals refusals = new ModelRefusals();
        JSONObject untouched = catalog();
        refusals.preferUsableDefault(untouched);
        check("gpt-6.1-sol".equals(defaultOf(untouched)), "Without a refusal the runtime default stays");

        refusals.observe(completed("failed", new JSONObject().put("message", "stream disconnected")), "gpt-6.1-sol");
        refusals.observe(completed("completed", new JSONObject().put("message", REFUSAL)), "gpt-6.1-sol");
        refusals.observe(completed("failed", new JSONObject().put("message", REFUSAL)), null);
        check(!refusals.refused("gpt-6.1-sol"), "Other failures, finished turns and unknown models teach nothing");

        refusals.observe(completed("failed", new JSONObject().put("message", REFUSAL)), "gpt-6.1-sol");
        check(refusals.refused("gpt-6.1-sol"), "The account's refusal of the default is remembered");
        JSONObject moved = catalog();
        refusals.preferUsableDefault(moved);
        check("gpt-6-astra".equals(defaultOf(moved)), "The default moves to the first visible model not refused");

        refusals.observe(completed("failed", new JSONObject().put("message", "Request failed")
                .put("additionalDetails", "{\"code\": \"model_not_found\"}")), "gpt-6-astra");
        JSONObject next = catalog();
        refusals.preferUsableDefault(next);
        check("gpt-6-luna".equals(defaultOf(next)), "A second refusal, found in the details, moves it again");

        JSONObject chosen = catalog();
        chosen.getJSONArray("data").getJSONObject(0).put("isDefault", false);
        chosen.getJSONArray("data").getJSONObject(3).put("isDefault", true);
        refusals.observe(completed("failed", new JSONObject().put("message", REFUSAL)), "gpt-6-luna");
        refusals.preferUsableDefault(chosen);
        check("gpt-6-luna".equals(defaultOf(chosen)), "With every visible model refused the list is left as it is");

        refusals.observe(new JSONObject().put("method", "account/updated").put("params", new JSONObject()), null);
        check(!refusals.refused("gpt-6.1-sol") && !refusals.refused("gpt-6-luna"), "Another account starts with no refusals");
        JSONObject fresh = catalog();
        refusals.preferUsableDefault(fresh);
        check("gpt-6.1-sol".equals(defaultOf(fresh)), "Another account gets the runtime default again");
        System.out.println("ModelRefusalsTest passed " + checks + " checks");
    }
}
