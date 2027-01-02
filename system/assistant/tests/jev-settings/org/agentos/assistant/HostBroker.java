package org.agentos.assistant;

import android.net.LocalSocket;
import java.io.IOException;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.agentos.lab.HostMagpie;
import org.json.JSONArray;
import org.json.JSONObject;

/** The broker behind the app's real client: one catalog for the decision and system AI operations. */
final class HostBroker implements LocalSocket.Broker {
    interface Hook { void run() throws Exception; }
    static final String THREAD = "00000000-0000-4000-8000-000000000001";

    JSONArray catalog = new JSONArray();
    boolean catalogReachable = true, decisionsAnswer = true;
    /** What the next reads of the decision catalog find, before [catalog]; null fails that read. */
    final LinkedList<JSONArray> nextCatalogs = new LinkedList<>();
    /** Every operation received, as `op/action`, and what happens while the broker handles [duringOperation];
     * for an import that is also right before it writes the configuration. */
    final List<String> received = new CopyOnWriteArrayList<>();
    volatile String duringOperation = "";
    volatile Hook during = () -> {};
    final HostMagpie magpie;

    HostBroker() throws Exception { magpie = new HostMagpie(); }

    /** Makes [this] the broker the app reaches, which accepts and answers at once. */
    HostBroker install() {
        LocalSocket.broker = this;
        LocalSocket.acceptMs = LocalSocket.takeMs = LocalSocket.answerMs = 0;
        LocalSocket.whileConnecting = () -> {};
        return this;
    }
    void during(String operation, Hook hook) { duringOperation = operation; during = hook; }
    int count(String operation) { return java.util.Collections.frequency(received, operation); }
    /** Requests that carry the screenshot to a model. */
    int screenshots() { return (int) received.stream().filter(name -> name.endsWith("+image")).count(); }

    @Override public String answer(String text) {
        try {
            JSONObject request = new JSONObject(text);
            String operation = request.getString("op") + "/" + request.optString("action", request.optString("method"));
            received.add(operation);
            if (text.contains("data:image")) received.add(operation + "+image");
            JSONObject result = operation.equals("decision/importLegacy")
                    ? magpie.importLegacy(request.getString("key"), () -> { if (operation.equals(duringOperation)) during.run(); })
                    : operation.equals("decision/connect")
                    ? new JSONObject().put("provider", magpie.connect(request.getString("key"))).put("model", catalog.getJSONObject(0).getString("id"))
                    : operation.equals("publishTask/") ? publish(request)
                    : operation.startsWith("sessionRemovals/") ? removals(request)
                    : result(operation);
            if (operation.equals(duringOperation)) during.run();
            return new JSONObject().put("ok", true).put("result", result).toString();
        } catch (Exception failure) {
            JSONObject answer = new JSONObject(java.util.Map.of("ok", false, "message", failure.getMessage()));
            return (failure instanceof Refusal ? answer.put("code", failure.getMessage()) : answer).toString();
        }
    }

    /** The broker of an image from before tasks were published through it and before an archive could need idleness. */
    volatile boolean older;
    /** The last removal request that got past the broker's choice of action, and what it refuses the next with. */
    volatile JSONObject removal;
    volatile String removalRefusal;
    private JSONObject removals(JSONObject request) throws Exception {
        String action = request.getString("action");
        if (!List.of("submit", "get", "list").contains(action) && (older || !action.equals("submitIdle"))) throw new IOException("UNKNOWN_SESSION_REMOVAL_ACTION");
        if (removalRefusal != null) throw new IOException(removalRefusal);
        removal = request;
        return new JSONObject().put("accepted", true);
    }
    /** What happens to a task the App prepared for a conversation: null lets it in. */
    volatile String publishRefusal;
    private JSONObject publish(JSONObject request) throws Exception {
        if (older) throw new IOException("Unsupported native operation");
        if (publishRefusal != null) throw new Refusal(publishRefusal);
        TaskRequests.write(new java.io.File(new java.io.File(TaskRuntime.TASKS, request.getString("taskId")), "ready"), "1");
        return new JSONObject().put("taskId", request.getString("taskId")).put("published", true);
    }
    /** A refusal the broker gives a code. */
    static final class Refusal extends IOException { Refusal(String code) { super(code); } }

    private synchronized JSONObject result(String operation) throws Exception {
        switch (operation) {
            case "decision/models":
                JSONArray found = !nextCatalogs.isEmpty() ? nextCatalogs.poll() : catalogReachable ? catalog : null;
                if (found == null) throw new IOException("Local Magpie request failed (HTTP 502). Check the service, model, and quota.");
                return new JSONObject().put("models", found);
            case "decision/decide":
                if (!decisionsAnswer) throw new IOException("Local Magpie decision request timed out. Please retry later.");
                return new JSONObject().put("answers", new JSONObject()
                        .put("screen", new JSONObject().put("choice", "chat").put("confidence", .9))
                        .put("next_step", new JSONObject().put("choice", "dining_plan").put("confidence", .9)));
            case "systemAi/read":
                return new JSONObject().put("models", catalog).put("enabled", true).put("revision", 1)
                        .put("apps", new JSONObject().put("org.agentos.assistant", true));
            case "systemAi/register":
                return new JSONObject();
            case "systemAi/resolve":
                return new JSONObject().put("id", "image/model");
            case "systemAi/generate":
                return new JSONObject().put("model", "image/model").put("revision", 1).put("text", new JSONObject()
                        .put("actionable", true).put("title", "Dinner on Friday").put("suggestion", "Find a table?").put("task", "Find a table").toString());
            case "rpc/thread/start":
                return new JSONObject().put("thread", new JSONObject().put("id", THREAD));
            case "rpc/model/list":
                return new JSONObject().put("data", new JSONArray().put(new JSONObject().put("model", "chat/model").put("isDefault", true)));
            case "state/": // A published task is polled.
                return new JSONObject();
            default: throw new AssertionError("Unexpected broker request " + operation);
        }
    }
}
