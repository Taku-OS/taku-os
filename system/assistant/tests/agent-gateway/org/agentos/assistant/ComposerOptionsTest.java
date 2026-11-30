package org.agentos.assistant;

import org.json.JSONArray;
import org.json.JSONObject;

/** BUG-0053: a send never carries a model the catalog no longer lists. */
public final class ComposerOptionsTest {
    private static final String THREAD = "01a22265-3e17-7e91-83a6-b5e7662ded3f";
    private static final String ROUTE = "group/route-assistant";
    private static final String DELETED = "group/taku-assistant-sol-high";
    private static final String OTHER = "codex/gpt-6.1-sol";

    public static void main(String[] args) throws Exception {
        ComposerOptions.Catalog catalog = new ComposerOptions.Catalog(new JSONArray()
                .put(new JSONObject().put("model", ROUTE)
                        .put("supportedReasoningEfforts", new JSONArray().put(new JSONObject().put("reasoningEffort", "medium")))
                        .put("defaultReasoningEffort", "medium"))
                .put(new JSONObject().put("model", OTHER).put("isDefault", true)));

        // The reported state: the global model still names the deleted group, with its effort.
        MemoryPreferences prefs = new MemoryPreferences();
        prefs.edit().putString("model", DELETED).putString("effort", "high").commit();
        JSONObject request = new JSONObject();
        new ComposerOptions.SubmissionOptions(catalog, ROUTE).apply(prefs, THREAD, request);
        check(ROUTE.equals(request.getString("model")), "a stale global model falls back to the assistant binding: " + request);
        check("medium".equals(request.getString("effort")), "effort comes from the replacement model: " + request);

        // A stale per-conversation override is removed; the conversation follows the binding again.
        prefs.edit().putString("model", ROUTE).putString(ComposerPreferences.INSTANCE.key(THREAD, "model"), DELETED)
                .putString(ComposerPreferences.INSTANCE.key(THREAD, "effort"), "high").commit();
        request = new JSONObject();
        new ComposerOptions.SubmissionOptions(catalog, ROUTE).apply(prefs, THREAD, request);
        check(ROUTE.equals(request.getString("model")), "a stale conversation model falls back: " + request);
        check(!prefs.contains(ComposerPreferences.INSTANCE.key(THREAD, "model"))
                && !prefs.contains(ComposerPreferences.INSTANCE.key(THREAD, "effort")), "the stale override is removed");

        // A conversation override the catalog still lists is kept.
        prefs.edit().putString(ComposerPreferences.INSTANCE.key(THREAD, "model"), OTHER).commit();
        request = new JSONObject();
        new ComposerOptions.SubmissionOptions(catalog, ROUTE).apply(prefs, THREAD, request);
        check(OTHER.equals(request.getString("model")), "a valid override is kept: " + request);
        check(OTHER.equals(prefs.getString(ComposerPreferences.INSTANCE.key(THREAD, "model"), null)), "a valid override stays stored");

        // OpenAI mode has no binding: a stale model falls back to the catalog default.
        request = new JSONObject().put("model", "gpt-removed").put("effort", "xhigh");
        new ComposerOptions.SubmissionOptions(catalog, null).resolve(request);
        check(OTHER.equals(request.getString("model")) && !request.has("effort"), "falls back to the catalog default: " + request);

        // The binding is authoritative even before a cached catalog lists it.
        check("group/new".equals(catalog.sendable("group/new", "group/new")), "a new binding is sent as is");

        // Device regression: model/list still advertises the deleted group after settings and
        // Magpie have removed it. Read/send must use the current groups even with this stale list.
        JSONArray staleModels = new JSONArray(catalog.getModels().toString())
                .put(new JSONObject().put("model", DELETED));
        ComposerOptions.Catalog current = new ComposerOptions.Catalog(staleModels)
                .withCurrentGroups(new JSONArray().put(new JSONObject().put("id", "route-assistant")));
        check(!current.has(DELETED), "deleted groups cannot survive in a cached catalog");
        check(current.has(ROUTE) && current.has(OTHER), "current groups and direct models stay available");
        prefs.edit().putString("model", ROUTE)
                .putString(ComposerPreferences.INSTANCE.key(THREAD, "model"), DELETED).commit();
        request = new JSONObject();
        new ComposerOptions.SubmissionOptions(current, ROUTE).apply(prefs, THREAD, request);
        check(ROUTE.equals(request.getString("model")), "stale runtime catalog falls back on send");
        check(!prefs.contains(ComposerPreferences.INSTANCE.key(THREAD, "model")), "stale override is cleared");
        check(!current.withCurrentGroups(new JSONArray()).has(ROUTE), "removing all groups removes cached group entries");
        System.out.println("PASS ComposerOptionsTest");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
