package org.agentos.lab;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Models the signed-in account was refused, so the runtime default never stays on one of them
 * (issue #262). The runtime's catalog marks its first model as the default for every ChatGPT
 * account, but the service decides at request time which models an account may use
 * ({@code model_not_found}, {@code model_not_in_accessible_catalog}). A refusal is the only
 * reliable signal: after one, the default becomes the first visible model of the whole catalog
 * the account was not refused ({@link #resolve}), and every {@code model/list} page marks that
 * model, and only that one, as the default ({@link #page}). Models the user picked stay as
 * picked. The state lives as long as the runtime and is dropped when the account changes.
 */
final class ModelRefusals {
    /**
     * A {@code turn/start} parameter, removed before the runtime sees it: the turn's model follows
     * the runtime default rather than a pick of the user's, so a refused one may be replaced.
     */
    static final String FOLLOWS_DEFAULT = "modelFollowsDefault";
    private static final Pattern REFUSED =
            Pattern.compile("\"code\"\\s*:\\s*\"model_not_found\"|model_not_in_accessible_catalog");

    private final Set<String> refused = new HashSet<>();
    /** The default as the runtime lists it. */
    private String runtimeDefault;
    /** The default after refusals, chosen across every page; null until {@link #resolve} runs again. */
    private String usable;

    /** Records [model] when [event] is a turn the service failed because it refused the model. */
    void observe(JSONObject event, String model) {
        String method = event.optString("method");
        if (method.equals("account/updated") || method.equals("account/login/completed")) {
            refused.clear();
            usable = null;
            return;
        }
        if (model == null || model.isEmpty() || !method.equals("turn/completed")) return;
        JSONObject params = event.optJSONObject("params");
        JSONObject turn = params == null ? null : params.optJSONObject("turn");
        if (turn == null || !"failed".equals(turn.optString("status"))) return;
        JSONObject error = turn.optJSONObject("error");
        if (error == null) return;
        if (REFUSED.matcher(error.optString("message") + "\n" + error.optString("additionalDetails")).find()
                && refused.add(model)) usable = null;
    }

    boolean refused(String model) {
        return model != null && refused.contains(model);
    }

    /** Whether a {@code model/list} page could still mark a refused model as the default. */
    boolean needsCatalog() {
        return !refused.isEmpty() && usable == null;
    }

    /**
     * One {@code model/list} page as the runtime sent it: notes the runtime's default, then marks
     * the default chosen by {@link #resolve}, which may be on another page.
     */
    void page(JSONObject result) throws JSONException {
        JSONArray models = result.optJSONArray("data");
        if (models == null) return;
        for (int i = 0; i < models.length(); i++) {
            JSONObject model = models.optJSONObject(i);
            if (model == null || !model.optBoolean("isDefault")) continue;
            String id = model.optString("model");
            if (!id.equals(runtimeDefault)) usable = null;
            runtimeDefault = id;
        }
        if (refused.isEmpty() || usable == null) return;
        for (int i = 0; i < models.length(); i++) {
            JSONObject model = models.optJSONObject(i);
            if (model != null) model.put("isDefault", usable.equals(model.optString("model")));
        }
    }

    /**
     * The default for [catalog], every page in order: the runtime's own unless the account
     * refused it, else the first visible model it was not refused. With none left, the runtime's.
     */
    String resolve(JSONArray catalog) {
        usable = runtimeDefault;
        if (!refused(runtimeDefault)) return usable;
        for (int i = 0; i < catalog.length(); i++) {
            JSONObject model = catalog.optJSONObject(i);
            if (model == null || model.optBoolean("hidden") || refused(model.optString("model"))) continue;
            usable = model.optString("model");
            break;
        }
        return usable;
    }
}
