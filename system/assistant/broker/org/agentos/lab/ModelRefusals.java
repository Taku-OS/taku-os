package org.agentos.lab;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Models the signed-in account was refused, so the runtime default never stays on one of them
 * (issue #262). The runtime's catalog marks its first model as the default for every ChatGPT
 * account, but the service decides at request time which models an account may use
 * ({@code model_not_found}, {@code model_not_in_accessible_catalog}). A refusal is the only
 * reliable signal: after one, {@code model/list} names the first listed model the account was not
 * refused as its default, and every path that follows the default (new conversations, the
 * composer's runtime default, workspace checks) moves on. Models the user picked stay as picked.
 * The set lives as long as the runtime and is dropped when the account changes.
 */
final class ModelRefusals {
    private static final Pattern REFUSED =
            Pattern.compile("\"code\"\\s*:\\s*\"model_not_found\"|model_not_in_accessible_catalog");

    private final Set<String> refused = new HashSet<>();

    /** Records [model] when [event] is a turn the service failed because it refused the model. */
    void observe(JSONObject event, String model) {
        String method = event.optString("method");
        if (method.equals("account/updated") || method.equals("account/login/completed")) {
            refused.clear();
            return;
        }
        if (model == null || model.isEmpty() || !method.equals("turn/completed")) return;
        JSONObject params = event.optJSONObject("params");
        JSONObject turn = params == null ? null : params.optJSONObject("turn");
        if (turn == null || !"failed".equals(turn.optString("status"))) return;
        JSONObject error = turn.optJSONObject("error");
        if (error == null) return;
        if (REFUSED.matcher(error.optString("message") + "\n" + error.optString("additionalDetails")).find())
            refused.add(model);
    }

    boolean refused(String model) {
        return model != null && refused.contains(model);
    }

    /**
     * Moves {@code isDefault} in a {@code model/list} result off a refused model onto the first
     * listed, visible model the account was not refused. Without such a model the list is left as is.
     */
    void preferUsableDefault(JSONObject result) throws Exception {
        JSONArray models = result.optJSONArray("data");
        if (refused.isEmpty() || models == null) return;
        JSONObject current = null, usable = null;
        for (int i = 0; i < models.length(); i++) {
            JSONObject model = models.optJSONObject(i);
            if (model == null) continue;
            if (model.optBoolean("isDefault")) current = model;
            if (usable == null && !model.optBoolean("hidden") && !refused(model.optString("model"))) usable = model;
        }
        if (current == null || usable == null || !refused(current.optString("model"))) return;
        current.put("isDefault", false);
        usable.put("isDefault", true);
    }
}
