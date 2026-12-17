package org.agentos.lab;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The real Broker against a runtime whose account refuses its listed default (issue #262): the
 * threads that follow the default move off it, in every path that sends a turn, and picks stay.
 */
public final class CodexModelDefaultTest {
    private static final String SOL = "gpt-6.1-sol", ASTRA = "gpt-6-astra", LUNA = "gpt-6-luna", NOVA = "gpt-6-nova";
    private static int checks;

    private static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }

    private static void emit(JSONObject value) {
        System.out.println(value);
        System.out.flush();
    }

    private static JSONObject result(JSONObject request, JSONObject value) {
        return new JSONObject().put("id", request.getInt("id")).put("result", value);
    }

    private static void ended(String thread, String turn, String status) {
        JSONObject value = new JSONObject().put("id", turn).put("status", status);
        if (status.equals("failed")) value.put("error", new JSONObject().put("message",
                "{\"error\":{\"code\":\"model_not_found\",\"subreason\":\"model_not_in_accessible_catalog\"}}"));
        emit(new JSONObject().put("method", "turn/completed")
                .put("params", new JSONObject().put("threadId", thread).put("turn", value)));
    }

    /** Two catalog pages: the default first beside a hidden model, the models the account may use after. */
    private static JSONObject page(String cursor) {
        if (cursor.isEmpty()) return new JSONObject().put("nextCursor", "2").put("data", new JSONArray()
                .put(new JSONObject().put("model", SOL).put("isDefault", true).put("defaultReasoningEffort", "xhigh")
                        .put("inputModalities", new JSONArray().put("text").put("image")))
                .put(new JSONObject().put("model", "gpt-hidden").put("hidden", true)));
        return new JSONObject().put("nextCursor", JSONObject.NULL).put("data", new JSONArray()
                .put(new JSONObject().put("model", ASTRA).put("defaultReasoningEffort", "medium").put("defaultServiceTier", "flex")
                        .put("inputModalities", new JSONArray().put("text").put("image")))
                .put(new JSONObject().put("model", LUNA).put("defaultReasoningEffort", "low"))
                .put(new JSONObject().put("model", NOVA)));
    }

    /** The app-server: SOL and NOVA are refused when a turn runs on them. */
    private static void runtime() throws Exception {
        Map<String, String> models = new HashMap<>();
        JSONArray turns = new JSONArray();
        int threads = 0;
        try (BufferedReader input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = input.readLine()) != null) {
                JSONObject request = new JSONObject(line);
                if (!request.has("id")) continue;
                String method = request.optString("method");
                JSONObject params = request.optJSONObject("params");
                if (method.equals("account/read")) emit(result(request, new JSONObject().put("account", new JSONObject().put("type", "chatgpt"))));
                else if (method.equals("model/list")) emit(result(request, page(params.optString("cursor"))));
                else if (method.equals("thread/start")) {
                    String thread = String.format("%08d-0000-4000-8000-000000000000", ++threads);
                    models.put(thread, params.optString("model"));
                    emit(result(request, new JSONObject().put("model", params.optString("model"))
                            .put("thread", new JSONObject().put("id", thread))));
                } else if (method.equals("turn/start")) {
                    turns.put(params);
                    String thread = params.getString("threadId"), turn = "turn-" + turns.length();
                    if (params.has("model")) models.put(thread, params.getString("model"));
                    boolean refused = models.get(thread).equals(SOL) || models.get(thread).equals(NOVA);
                    String text = params.getJSONArray("input").getJSONObject(0).getString("text");
                    if (text.equals("early") && refused) ended(thread, turn, "failed");
                    emit(result(request, new JSONObject().put("turn", new JSONObject().put("id", turn).put("status", "inProgress"))));
                    if (!text.equals("early")) ended(thread, turn, refused ? "failed" : "completed");
                } else if (method.equals("test/turns")) emit(result(request, new JSONObject().put("turns", turns)));
                else emit(result(request, new JSONObject()));
            }
        }
    }

    private static JSONObject turn(String thread, String text) {
        return new JSONObject().put("threadId", thread)
                .put("input", new JSONArray().put(new JSONObject().put("type", "text").put("text", text)));
    }

    /** The turn/start parameters the runtime received last; earlier events are dispatched first. */
    private static JSONObject lastTurn(CodexAppServer server) throws Exception {
        JSONArray turns = server.call("test/turns", new JSONObject()).getJSONArray("turns");
        return turns.getJSONObject(turns.length() - 1);
    }

    private static JSONObject nativeCall(CodexAppServer server, String method, JSONObject params) throws Exception {
        NativeBridge.Call call = new NativeBridge.Call(method, params);
        server.nativeRequest(call);
        while (!call.result.isDone()) server.call("test/flush", new JSONObject());
        return call.result.get(5, TimeUnit.SECONDS);
    }

    private static String defaultOf(JSONObject page) {
        String found = null;
        JSONArray data = page.getJSONArray("data");
        for (int i = 0; i < data.length(); i++) if (data.getJSONObject(i).optBoolean("isDefault")) {
            check(found == null, "A page names one default");
            found = data.getJSONObject(i).getString("model");
        }
        return found;
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("runtime")) { runtime(); return; }
        ModelConnection.runtime = CodexModelDefaultTest.class.getName();
        try (CodexAppServer server = new CodexAppServer(new File("/dev/null"), event -> {})) {
            CodexAppServer.shared = server;
            String following = server.call("thread/start", new JSONObject()).getJSONObject("thread").getString("id");
            server.call("turn/start", turn(following, "hello"));
            check(lastTurn(server).has("model") == false && server.refusals.refused(SOL),
                    "A new conversation starts on the runtime default and learns that the account refuses it");

            JSONObject first = nativeCall(server, "model/list", new JSONObject().put("limit", 100));
            JSONObject second = nativeCall(server, "model/list", new JSONObject().put("limit", 100).put("cursor", "2"));
            check(defaultOf(first) == null && ASTRA.equals(defaultOf(second)),
                    "A paging client finds the replacement default on the second page");

            JSONObject checked = nativeCall(server, "taku/workspacePreflight",
                    new JSONObject().put("threadId", following).put("image", true));
            check(ASTRA.equals(checked.getString("model")) && checked.getBoolean("followsDefault"),
                    "A workspace retry checks the default after refusals, not the refused model: " + checked);
            server.call("turn/start", turn(following, "retry").put("model", checked.getString("model"))
                    .put("turnTrigger", "workspace_interaction").put(ModelRefusals.FOLLOWS_DEFAULT, true));
            JSONObject sent = lastTurn(server);
            check(ASTRA.equals(sent.getString("model")) && !sent.has(ModelRefusals.FOLLOWS_DEFAULT),
                    "The workspace turn runs on the checked model and the mark stays in the Broker: " + sent);
            server.call("turn/start", turn(following, "again"));
            check(!lastTurn(server).has("model"), "The conversation stays on its replacement");

            String fresh = server.call("thread/start", new JSONObject()).getJSONObject("thread").getString("id");
            server.call("turn/start", turn(fresh, "stale").put("model", SOL).put("effort", "xhigh")
                    .put("serviceTier", "fast").put(ModelRefusals.FOLLOWS_DEFAULT, true));
            sent = lastTurn(server);
            check(ASTRA.equals(sent.getString("model")) && "medium".equals(sent.getString("effort"))
                            && "flex".equals(sent.getString("serviceTier")) && !sent.has(ModelRefusals.FOLLOWS_DEFAULT),
                    "A composer send carrying a refused default from its cached catalog runs on the current default: " + sent);
            server.call("turn/start", turn(fresh, "kept").put("model", LUNA).put("effort", "high")
                    .put(ModelRefusals.FOLLOWS_DEFAULT, true));
            sent = lastTurn(server);
            check(LUNA.equals(sent.getString("model")) && "high".equals(sent.getString("effort")),
                    "A default the account was not refused is sent as the composer resolved it");

            String picked = server.call("thread/start", new JSONObject()).getJSONObject("thread").getString("id");
            server.call("turn/start", turn(picked, "mine").put("model", SOL));
            server.call("turn/start", turn(picked, "mine again"));
            check(!lastTurn(server).has("model"), "A model the user picked stays picked, even one the account refused");
            checked = nativeCall(server, "taku/workspacePreflight", new JSONObject().put("threadId", picked).put("image", false));
            check(SOL.equals(checked.getString("model")) && !checked.getBoolean("followsDefault"),
                    "A workspace action keeps the user's pick: " + checked);
            server.call("turn/start", turn(picked, "back").put("model", SOL).put(ModelRefusals.FOLLOWS_DEFAULT, true));
            check(ASTRA.equals(lastTurn(server).getString("model")), "Choosing the runtime default again follows it");

            String early = server.call("thread/start", new JSONObject()).getJSONObject("thread").getString("id");
            server.call("turn/start", turn(early, "early").put("model", NOVA));
            server.call("test/flush", new JSONObject());
            check(server.refusals.refused(NOVA) && !server.refusals.refused(ASTRA),
                    "A refusal that arrives before the start response is charged to the model the turn named");
        } finally {
            CodexAppServer.shared = null;
        }
        System.out.println("CodexModelDefaultTest passed " + checks + " checks");
    }
}
