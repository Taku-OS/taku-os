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

    /** Page one holds the runtime default and a hidden model; the usable ones are on page two. */
    private static JSONObject first() {
        return new JSONObject().put("nextCursor", "2").put("data", new JSONArray()
                .put(new JSONObject().put("model", "gpt-6.1-sol").put("isDefault", true))
                .put(new JSONObject().put("model", "gpt-hidden").put("hidden", true)));
    }

    private static JSONObject second() {
        return new JSONObject().put("nextCursor", JSONObject.NULL).put("data", new JSONArray()
                .put(new JSONObject().put("model", "gpt-6-astra"))
                .put(new JSONObject().put("model", "gpt-6-luna")));
    }

    /** Both pages as a client reads them, each passed through [refusals] on the way. */
    private static JSONArray read(ModelRefusals refusals) {
        JSONArray all = new JSONArray();
        for (JSONObject page : new JSONObject[] {first(), second()}) {
            refusals.page(page);
            JSONArray data = page.getJSONArray("data");
            for (int i = 0; i < data.length(); i++) all.put(data.get(i));
        }
        return all;
    }

    private static String defaultOf(JSONArray models) {
        String found = null;
        for (int i = 0; i < models.length(); i++) {
            if (!models.getJSONObject(i).optBoolean("isDefault")) continue;
            check(found == null, "A catalog names one default");
            found = models.getJSONObject(i).getString("model");
        }
        return found;
    }

    public static void main(String[] args) throws Exception {
        ModelRefusals refusals = new ModelRefusals();
        check("gpt-6.1-sol".equals(refusals.resolve(read(refusals))), "Without a refusal the runtime default stays");
        check("gpt-6.1-sol".equals(defaultOf(read(refusals))), "Without a refusal the pages are left as they are");

        refusals.observe(completed("failed", new JSONObject().put("message", "stream disconnected")), "gpt-6.1-sol");
        refusals.observe(completed("completed", new JSONObject().put("message", REFUSAL)), "gpt-6.1-sol");
        refusals.observe(completed("failed", new JSONObject().put("message", REFUSAL)), null);
        check(!refusals.refused("gpt-6.1-sol") && !refusals.needsCatalog(),
                "Other failures, finished turns and unknown models teach nothing");

        refusals.observe(completed("failed", new JSONObject().put("message", REFUSAL)), "gpt-6.1-sol");
        check(refusals.refused("gpt-6.1-sol") && refusals.needsCatalog(), "The account's refusal of the default is remembered");
        check("gpt-6.1-sol".equals(defaultOf(read(refusals))), "Pages are not rewritten before the whole catalog was read");
        check("gpt-6-astra".equals(refusals.resolve(read(refusals))) && !refusals.needsCatalog(),
                "The default moves to the first visible model not refused, on the next page");
        JSONObject page = first();
        refusals.page(page);
        check(defaultOf(page.getJSONArray("data")) == null, "The page holding the refused default names no default");
        check("gpt-6-astra".equals(defaultOf(read(refusals))), "A client combining both pages finds the same default");

        refusals.observe(completed("failed", new JSONObject().put("message", "Request failed")
                .put("additionalDetails", "{\"code\": \"model_not_found\"}")), "gpt-6-astra");
        check(refusals.needsCatalog() && "gpt-6-luna".equals(refusals.resolve(read(refusals))),
                "A second refusal, found in the details, moves it again");
        refusals.observe(completed("failed", new JSONObject().put("message", REFUSAL)), "gpt-6-luna");
        check("gpt-6.1-sol".equals(refusals.resolve(read(refusals))) && "gpt-6.1-sol".equals(defaultOf(read(refusals))),
                "With every visible model refused the runtime's default is left as it is");

        refusals.observe(new JSONObject().put("method", "account/updated").put("params", new JSONObject()), null);
        check(!refusals.refused("gpt-6.1-sol") && !refusals.refused("gpt-6-luna") && !refusals.needsCatalog(),
                "Another account starts with no refusals");
        check("gpt-6.1-sol".equals(refusals.resolve(read(refusals))), "Another account gets the runtime default again");
        System.out.println("ModelRefusalsTest passed " + checks + " checks");
    }
}
