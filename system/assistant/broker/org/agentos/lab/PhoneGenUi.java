package org.agentos.lab;

import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Broker-registered model tool (`genui`) for discovering, reusing, compiling, opening,
 * inspecting, and operating on-device NSH TSX GenUI projects in Chat and on Panels. The Home Feed is filled
 * from events by {@link FeedAgent} and the system's own services, never from a conversation.
 */
final class PhoneGenUi {
    private static final String OPEN_ACCESS_URI = "content://org.agentos.assistant.open-access";
    private static final TurnSubmissions SUBMISSIONS = new TurnSubmissions();

    /**
     * By turn, the genui requests whose build is not known to be made. Which build each was given only the
     * coordinator knows. A turn can be stopped while its last tool call is still on its way here, so the turns
     * stopped last are remembered and submit nothing any more.
     */
    private static final class TurnSubmissions {
        /** A call that was under way when its turn stopped arrives long before this many others have stopped. */
        private static final int MAX_STOPPED = 256;

        private record Turn(String threadId, String turnId) {}

        private final Map<Turn, Set<String>> requests = new HashMap<>();
        private final LinkedHashSet<Turn> stopped = new LinkedHashSet<>();

        /** False when the turn was stopped before; its request is not to be sent then. */
        synchronized boolean begin(String threadId, String turnId, String requestId) {
            Turn turn = new Turn(threadId, turnId);
            if (stopped.contains(turn)) return false;
            requests.computeIfAbsent(turn, begun -> new HashSet<>()).add(requestId);
            return true;
        }

        synchronized void made(String threadId, String turnId, String requestId) {
            requests.computeIfPresent(new Turn(threadId, turnId), (turn, begun) -> {
                begun.remove(requestId);
                return begun.isEmpty() ? null : begun;
            });
        }

        synchronized void forget(String threadId, String turnId) { requests.remove(new Turn(threadId, turnId)); }

        /** The requests the turn still waited for. */
        synchronized Set<String> stop(String threadId, String turnId) {
            Turn turn = new Turn(threadId, turnId);
            stopped.add(turn);
            if (stopped.size() > MAX_STOPPED) stopped.remove(stopped.iterator().next());
            Set<String> begun = requests.remove(turn);
            return begun == null ? Set.of() : begun;
        }
    }

    /** The way to the coordinator in Taku Assistant. */
    interface Transport {
        JSONObject call(String method, JSONObject payload) throws IOException;
    }

    private PhoneGenUi() {}

    static JSONObject definition() throws Exception {
        JSONObject props = new JSONObject()
            .put("action", new JSONObject()
                .put("type", "string")
                .put("enum", new JSONArray()
                    .put("capabilities")
                    .put("find_projects")
                    .put("get_project")
                    .put("submit_project")
                    .put("list_builds")
                    .put("get_build")
                    .put("cancel_build")
                    .put("open_build")
                    .put("get_view")
                    .put("push_data")
                    .put("dispatch_operation")
                    .put("get_receipt")))
            .put("presentationRef", new JSONObject().put("type", "string").put("maxLength", 200))
            .put("query", new JSONObject().put("type", "string").put("maxLength", 200))
            .put("cursor", new JSONObject().put("type", "string").put("maxLength", 64))
            .put("projectId", new JSONObject().put("type", "string").put("maxLength", 128))
            .put("projectRevision", new JSONObject().put("type", "integer").put("minimum", 1))
            .put("expectedProjectRevision", new JSONObject().put("type", "integer").put("minimum", 0))
            .put("expectedDataRevision", new JSONObject().put("type", "integer").put("minimum", 0))
            .put("requestId", new JSONObject().put("type", "string").put("maxLength", 128))
            .put("buildId", new JSONObject().put("type", "string").put("maxLength", 128))
            .put("operationId", new JSONObject().put("type", "string").put("maxLength", 128))
            .put("receiptId", new JSONObject().put("type", "string").put("maxLength", 128))
            .put("fallbackText", new JSONObject().put("type", "string").put("maxLength", 4000))
            .put("project", new JSONObject().put("type", "object"))
            .put("derivedFrom", new JSONObject().put("type", "object"))
            .put("params", new JSONObject().put("type", "object"))
            .put("data", new JSONObject().put("type", "object"))
            .put("args", new JSONObject().put("type", "object"));

        return PhoneNativeTools.tool(
            "genui",
            "Discover, reuse, compile on-device, inspect, and interact with NSH TSX GenUI in Chat and on the user's Panels. "
                + "Every submit_project names its place in presentationRef, and submitting publishes or updates it there: "
                + "'chat:<threadId>' is the default, for every card that answers the user; make it without being asked wherever UI shows the answer better than sentences (weather, a flight, a comparison, prices, a schedule). "
                + "'panel:<slug>' is a collection of cards on one subject that the user keeps and comes back to (a trip, a plan, a tracker, a dashboard): "
                + "add a card there when it belongs in one or when the user asks, by submitting the same {projectId, projectRevision} again, and tell the user which Panel it was added to. "
                + "A conversation cannot add to the Home Feed: Taku's Feed agent fills it from events, and 'feed:<slug>' is refused with FEED_NOT_FROM_CHAT. "
                + "Do NOT call open_build for these; Taku shows them by itself. "
                + "Before authoring a new NSH TSX project, call find_projects to reuse a matching owner project revision. "
                + "Submit complete snapshots (entry, files, optional assets, purpose, inputContract, operationContract, reusable) or reuse {projectId, projectRevision}.\n"
                + GenUiGuide.RULES,
            props,
            "action");
    }

    static JSONObject execute(JSONObject call) throws Exception { return execute(call, PhoneGenUi::callOpenAccess); }

    static JSONObject execute(JSONObject call, Transport coordinator) throws Exception {
        JSONObject args = call.optJSONObject("arguments");
        if (args == null) return PhoneNativeTools.failure("INVALID_ARGUMENT");
        String action = args.optString("action", "").trim();
        String threadId = call.optString("threadId", "");
        String turnId = call.optString("turnId", "");
        String defaultRef = (!threadId.isEmpty() && !turnId.isEmpty())
            ? "chat:" + threadId + ":" + turnId
            : "chat:default";

        String method;
        JSONObject payload = new JSONObject();
        switch (action) {
            case "capabilities":
                method = "genui/capabilities";
                break;
            case "find_projects":
                method = "genui/projects/find";
                payload.put("presentationRef", args.optString("presentationRef", defaultRef));
                if (args.has("query")) payload.put("query", args.optString("query", ""));
                if (args.has("cursor")) payload.put("cursor", args.optString("cursor", ""));
                break;
            case "get_project":
                method = "genui/projects/get";
                payload.put("projectId", args.optString("projectId", ""));
                payload.put("projectRevision", args.optLong("projectRevision", -1L));
                break;
            case "submit_project":
                // The model names the place each time: a card for a Panel must not land in Chat by omission.
                String place = args.opt("presentationRef") instanceof String given ? given.trim() : "";
                if (place.isEmpty()) {
                    return PhoneNativeTools.failure("INVALID_ARGUMENT: submit_project needs presentationRef, the place of the card: "
                        + "chat:<threadId> for a card that answers the user in this conversation, "
                        + "or panel:<slug> for a Panel the user keeps");
                }
                method = "genui/builds/submit";
                payload.put("requestId", args.optString("requestId", UUID.randomUUID().toString()));
                payload.put("presentationRef", place);
                if (!threadId.isEmpty()) payload.put("threadId", threadId);
                if (!turnId.isEmpty()) payload.put("turnId", turnId);
                payload.put("expectedProjectRevision", args.optLong("expectedProjectRevision", 0L));
                if (args.has("project")) payload.put("project", args.getJSONObject("project"));
                if (args.has("derivedFrom")) payload.put("derivedFrom", args.getJSONObject("derivedFrom"));
                if (args.has("params")) payload.put("params", args.getJSONObject("params"));
                if (args.has("fallbackText")) payload.put("fallbackText", args.optString("fallbackText", ""));
                break;
            case "list_builds":
                method = "genui/builds/list";
                if (args.has("presentationRef")) payload.put("presentationRef", args.optString("presentationRef", ""));
                if (args.has("cursor")) payload.put("cursor", args.optString("cursor", ""));
                break;
            case "get_build":
                method = "genui/builds/get";
                payload.put("buildId", args.optString("buildId", ""));
                break;
            case "cancel_build":
                method = "genui/builds/cancel";
                payload.put("buildId", args.optString("buildId", ""));
                payload.put("requestId", args.optString("requestId", UUID.randomUUID().toString()));
                break;
            case "open_build":
                method = "genui/builds/open";
                payload.put("buildId", args.optString("buildId", ""));
                break;
            case "get_view":
                method = "genui/views/get";
                payload.put("presentationRef", args.optString("presentationRef", defaultRef));
                break;
            case "push_data":
                method = "genui/views/pushData";
                payload.put("presentationRef", args.optString("presentationRef", defaultRef));
                if (args.has("data")) payload.put("data", args.getJSONObject("data"));
                break;
            case "dispatch_operation":
                method = "genui/views/dispatch";
                payload.put("presentationRef", args.optString("presentationRef", defaultRef));
                payload.put("projectRevision", args.optLong("projectRevision", -1L));
                payload.put("requestId", args.optString("requestId", UUID.randomUUID().toString()));
                payload.put("operationId", args.optString("operationId", ""));
                payload.put("args", args.optJSONObject("args") != null ? args.optJSONObject("args") : new JSONObject());
                if (args.has("expectedDataRevision")) {
                    payload.put("expectedDataRevision", args.optLong("expectedDataRevision", 0L));
                }
                break;
            case "get_receipt":
                method = "genui/views/receipts/get";
                payload.put("receiptId", args.optString("receiptId", ""));
                break;
            default:
                return PhoneNativeTools.failure("UNKNOWN_ACTION");
        }

        boolean submits = action.equals("submit_project") && !threadId.isEmpty() && !turnId.isEmpty();
        if (submits && !SUBMISSIONS.begin(threadId, turnId, payload.optString("requestId")))
            return PhoneNativeTools.failure(new JSONObject().put("ok", false).put("code", "BUILD_CANCELLED").toString());
        JSONObject env = coordinator.call(method, payload);
        // Whatever else was answered, the same request can still have a build under way or be made again.
        JSONObject build = submits ? env.optJSONObject("result") : null;
        if (build != null && build.optString("state").equals("compiled")) SUBMISSIONS.made(threadId, turnId, payload.optString("requestId"));
        return env.optBoolean("ok", false)
            ? PhoneNativeTools.text(env.toString())
            : PhoneNativeTools.failure(env.toString());
    }

    /**
     * {@link ConnectorFeed.Projects} on the phone: compiles or reuses a project for an automatic
     * reminders card, without publishing it. The Feed agent's read-only conversation cannot call the
     * {@code genui} tool; its card goes to the Home Feed only from {@link ConnectorFeed}, with the
     * card's own checks, times and actions.
     */
    static JSONObject build(String presentationRef, JSONObject project) throws Exception {
        JSONObject build = result(callOpenAccess("genui/builds/submit", cardBuild(presentationRef, project)));
        if (!build.optString("state").equals("compiled")) {
            JSONObject diagnostics = build.optJSONObject("diagnostics");
            throw new ConnectorFeed.Refused(diagnostics == null ? "COMPILE_FAILED" : diagnostics.optString("code", "COMPILE_FAILED"),
                diagnostics == null ? "the build ended as " + build.optString("state") : diagnostics.optString("message"));
        }
        return build;
    }

    static JSONObject projectFiles(JSONObject project) throws Exception {
        JSONObject ref = new JSONObject().put("projectId", project.getString("projectId"))
                .put("projectRevision", project.getLong("projectRevision"));
        return result(callOpenAccess("genui/projects/get", ref)).getJSONObject("files");
    }

    /** {@link ConnectorFeed.Projects#library} on the phone: what the {@code genui} tool's capabilities action answers. */
    static JSONObject library() throws Exception {
        return result(callOpenAccess("genui/capabilities", new JSONObject()));
    }

    /** The coordinator keeps no presentation of these cards, so there is never an earlier revision to replace. */
    static JSONObject cardBuild(String presentationRef, JSONObject project) throws Exception {
        return new JSONObject().put("requestId", UUID.randomUUID().toString()).put("presentationRef", presentationRef)
            .put("skipAutoPublish", true).put("expectedProjectRevision", 0L).put("project", project);
    }

    private static JSONObject result(JSONObject envelope) throws Exception {
        if (!envelope.optBoolean("ok", false))
            throw new ConnectorFeed.Refused(envelope.optString("code", "GENUI_FAILED"), envelope.optString("message", "the project compiler refused the request"));
        return envelope.getJSONObject("result");
    }

    /** The turn ended as it should; what it submitted goes on. */
    static void clearTurnBuilds(String threadId, String turnId) { SUBMISSIONS.forget(threadId, turnId); }

    static void cancelTurnBuilds(String threadId, String turnId) { cancelTurnBuilds(threadId, turnId, PhoneGenUi::callOpenAccess); }

    /** Ends every build the turn still waits for, also one whose request the coordinator has yet to hear of, and lets it submit no other. */
    static void cancelTurnBuilds(String threadId, String turnId, Transport coordinator) {
        for (String requestId : SUBMISSIONS.stop(threadId, turnId)) {
            try {
                coordinator.call("genui/builds/cancel", new JSONObject().put("submitRequestId", requestId)
                    .put("threadId", threadId).put("turnId", turnId).put("requestId", "cancel-" + turnId));
            } catch (Exception unavailable) {
                System.err.println("genui/builds/cancel was not delivered");
            }
        }
    }

    private static JSONObject callOpenAccess(String method, JSONObject payload) throws IOException {
        Process proc = new ProcessBuilder(
            "/system/bin/content", "call",
            "--uri", OPEN_ACCESS_URI,
            "--method", method,
            "--arg", payload.toString()
        ).redirectErrorStream(true).start();
        byte[] raw = proc.getInputStream().readAllBytes();
        try {
            proc.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("INTERRUPTED");
        }
        String text = new String(raw, java.nio.charset.StandardCharsets.UTF_8);
        int idx = text.indexOf("result=");
        if (idx < 0) {
            throw new IOException("GENUI_COORDINATOR_UNAVAILABLE");
        }
        String json = text.substring(idx + 7).trim();
        if (json.endsWith("}]")) json = json.substring(0, json.length() - 2);
        try {
            return new JSONObject(json);
        } catch (Exception e) {
            throw new IOException("GENUI_INVALID_RESPONSE");
        }
    }
}
