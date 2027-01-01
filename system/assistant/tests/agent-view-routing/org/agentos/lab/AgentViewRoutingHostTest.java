package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Replays native reads through the real bridge/projections before resolving the original child. */
public final class AgentViewRoutingHostTest {
    private static final String PARENT = "a1a1a1a1-a1a1-a1a1-a1a1-a1a1a1a1a1a1";
    private static final String OTHER_PARENT = "b2b2b2b2-b2b2-b2b2-b2b2-b2b2b2b2b2b2";
    private static final String CHILD_PATH = "/root/original-child";
    private static int checks;

    private static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }

    private static JSONObject spawned(String parent, String path) {
        return new JSONObject().put("subAgent", new JSONObject().put("thread_spawn",
                new JSONObject().put("parent_thread_id", parent).put("agent_path", path)));
    }

    private static JSONObject thread(Object source) {
        return new JSONObject().put("id", UUID.randomUUID().toString())
                .put("source", source).put("turns", new JSONArray());
    }

    private static JSONObject read(JSONObject thread, boolean includeTurns) throws Exception {
        String before = thread.toString();
        CompletableFuture<JSONObject> pending = CompletableFuture.supplyAsync(() -> {
            try {
                return NativeBridge.askCodex("thread/read", new JSONObject()
                        .put("threadId", thread.getString("id")).put("includeTurns", includeTurns));
            } catch (Exception failure) {
                throw new CompletionException(failure);
            }
        });
        try {
            NativeBridge.Call call = NativeBridge.inbox.poll(2, TimeUnit.SECONDS);
            check(call != null && call.method.equals("thread/read"), "the internal native read was queued");
            CodexAppServer server = CodexAppServer.shared;
            server.nativeRequest(call);
            check(NativeBridge.complete(new JSONObject().put("id", server.nextRequest)
                    .put("result", new JSONObject().put("thread", thread))), "the real bridge completed the read");
            JSONObject reply = pending.get(2, TimeUnit.SECONDS);
            check(thread.toString().equals(before), "display projection leaves the native thread unchanged");
            return reply;
        } finally {
            pending.cancel(true);
        }
    }

    private static void identity(JSONObject reply, String parent, String path) {
        check(PhoneSubAgents.parent(reply).equals(parent), "native read retains the exact parent: " + parent);
        check(PhoneSubAgents.path(reply).equals(path), "native read retains the original child path");
    }

    private static void nativeReadKeepsChildIdentity() throws Exception {
        JSONObject thread = thread(spawned(PARENT, CHILD_PATH));
        identity(read(thread, false), PARENT, CHILD_PATH);
        identity(read(thread, true), PARENT, CHILD_PATH);
    }

    private static void refreshAndReloadKeepChildIdentity() throws Exception {
        JSONObject thread = thread(spawned(PARENT, CHILD_PATH));
        identity(read(thread, false), PARENT, CHILD_PATH);
        String updatedPath = "/root/updated-child";
        thread.put("source", spawned(OTHER_PARENT, updatedPath));
        identity(read(thread, false), OTHER_PARENT, updatedPath);
        File checkpoint = new File(AgentViews.ROOT, thread.getString("id") + ".json");
        JSONObject persisted = new JSONObject(Files.readString(checkpoint.toPath()));
        identity(new JSONObject().put("thread", persisted), OTHER_PARENT, updatedPath);
        AgentViews.runtimeClosed();
        JSONObject metadataOnly = new JSONObject().put("id", thread.getString("id")).put("name", "restored");
        identity(read(metadataOnly, false), OTHER_PARENT, updatedPath);
    }

    private static java.util.List<String> listed() throws Exception {
        AgentViews.index();
        JSONArray rows = new JSONObject(Files.readString(new File(AgentViews.ROOT, "threads.json").toPath())).getJSONArray("data");
        java.util.List<String> ids = new java.util.ArrayList<>();
        for (int i = 0; i < rows.length(); i++) ids.add(rows.getJSONObject(i).getString("id"));
        return ids;
    }

    private static void readingAnArchivedThreadDoesNotListIt() throws Exception {
        JSONObject thread = thread("appServer");
        String id = thread.getString("id");
        read(thread, false);
        check(listed().contains(id), "a thread in use is listed");
        NativeBridge.threadAvailability(id, "archived");
        AgentViews.remove(id);
        read(thread, true);
        check(AgentViews.archived(id) && !listed().contains(id), "an archived one can be read, and stays archived and out of the list");
        NativeBridge.threadAvailability(id, "current");
        check(listed().contains(id), "restored, it is back");
        NativeBridge.threadAvailability(id, "deleted");
        read(thread, false);
        NativeBridge.threadAvailability(id, "current");
        check(new JSONObject(Files.readString(new File(AgentViews.ROOT.getParentFile(), "thread-availability/" + id + ".json").toPath()))
                .getString("state").equals("deleted"), "a deletion is never taken back");
    }

    private static void routingFieldsAreNotDisplayText() throws Exception {
        String path = "/root/" + "original-child-".repeat(1500);
        JSONObject thread = thread(spawned(PARENT, path))
                .put("name", "Title ".repeat(10_000)).put("preview", "Preview ".repeat(10_000))
                .put("model", "Model ".repeat(10_000)).put("modelProvider", "Provider ".repeat(10_000))
                .put("status", new JSONObject().put("text", "Status ".repeat(10_000)));
        JSONObject reply = read(thread, false);
        identity(reply, PARENT, path);
        JSONObject view = reply.getJSONObject("thread");
        check(view.optInt("historyOmittedText") > 0, "display text still obeys the existing folding budget");
        check(view.toString().getBytes(StandardCharsets.UTF_8).length <= AgentViewProjection.MAX_BYTES,
                "preserving routing metadata still obeys the total display byte limit");
    }

    private static void ordinarySourcesAndExplicitReplacement() throws Exception {
        for (Object source : new Object[]{"appServer", "cli", JSONObject.NULL}) {
            JSONObject thread = thread(source);
            JSONObject reply = read(thread, false);
            check(reply.getJSONObject("thread").has("source"), "native source presence is retained");
            check(reply.getJSONObject("thread").get("source").equals(source), "ordinary native source type is retained");
            identity(reply, "", "");
        }
        JSONObject thread = thread(spawned(PARENT, CHILD_PATH));
        identity(read(thread, false), PARENT, CHILD_PATH);
        thread.put("source", "appServer");
        JSONObject reply = read(thread, false);
        identity(reply, "", "");
        check(reply.getJSONObject("thread").getString("source").equals("appServer"),
                "fresh native source replaces the cached family metadata");
        JSONObject legacy = new JSONObject().put("id", UUID.randomUUID().toString());
        JSONObject legacyReply = read(legacy, false);
        check(!legacyReply.getJSONObject("thread").has("source"), "absent source is not invented");
        identity(legacyReply, "", "");
    }

    private static void sourceIsCopiedAndTotalLimitStillApplies() throws Exception {
        JSONObject nativeThread = thread(spawned(PARENT, CHILD_PATH));
        JSONObject view = AgentViewProjection.project(nativeThread);
        view.getJSONObject("source").getJSONObject("subAgent").getJSONObject("thread_spawn")
                .put("parent_thread_id", OTHER_PARENT);
        identity(new JSONObject().put("thread", nativeThread), PARENT, CHILD_PATH);
        JSONObject oversized = thread(spawned(PARENT, "/root/" + "x".repeat(AgentViewProjection.MAX_BYTES)));
        try {
            AgentViewProjection.project(oversized);
            throw new AssertionError("preserved source must not bypass the total byte limit");
        } catch (IOException expected) {
            check(expected.getMessage().contains("safety limit"), "oversized source keeps the existing byte-limit error");
        }
    }

    private static void historyRefreshDoesNotBlockNativeRouting(boolean paged) throws Exception {
        String turnId = UUID.randomUUID().toString();
        String imageUrl = "data:image/jpeg;base64,AAAA";
        JSONObject receipt = new JSONObject().put("schema", "taku.notebook.references/1")
                .put("androidUserId", 0).put("items", new JSONArray().put(new JSONObject()
                        .put("id", "a".repeat(64)).put("sha256", "b".repeat(64))
                        .put("imageUri", "content://org.agentos.notebook/images/" + "a".repeat(64))));
        JSONObject item = new JSONObject().put("id", UUID.randomUUID().toString())
                .put("type", "dynamicToolCall").put("tool", "notebook_recall")
                .put("namespace", "taku_phone").put("success", true)
                .put("contentItems", new JSONArray()
                        .put(new JSONObject().put("type", "inputText").put("text", receipt.toString()))
                        .put(new JSONObject().put("type", "inputImage").put("imageUrl", imageUrl)));
        JSONArray rawTurns = new JSONArray().put(new JSONObject().put("id", turnId)
                .put("items", new JSONArray().put(item)));
        JSONObject thread = thread("appServer").put("nativeOnly", true);
        JSONObject params = new JSONObject().put("threadId", thread.getString("id"));
        JSONObject result;
        String method;
        if (paged) {
            thread.getJSONArray("turns").put(new JSONObject().put("id", UUID.randomUUID().toString())
                    .put("items", new JSONArray()));
            read(thread, true);
            params.put("sortDirection", "desc").put("itemsView", "full");
            result = new JSONObject().put("data", rawTurns);
            method = "thread/turns/list";
        } else {
            params.put("includeTurns", true);
            result = new JSONObject().put("thread", thread.put("turns", rawTurns));
            method = "thread/read";
        }
        NativeBridge.Call call = new NativeBridge.Call(method, params);
        CodexAppServer server = CodexAppServer.shared;
        server.nativeRequest(call);
        JSONObject response = new JSONObject().put("id", server.nextRequest).put("result", result);
        String expectedTurns = rawTurns.toString();
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Boolean> observed = new CompletableFuture<>();
        NotebookBridge.refreshHook = (turns, newestFirst) -> {
            for (int i = 0; i < turns.length(); i++) {
                if (!turnId.equals(turns.getJSONObject(i).optString("id"))) continue;
                observed.complete(turns.toString().equals(expectedTurns) && newestFirst == paged);
                try {
                    release.await();
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
                break;
            }
        };
        try {
            CompletableFuture<Boolean> dispatched = CompletableFuture.supplyAsync(() -> {
                try {
                    return NativeBridge.complete(response);
                } catch (Exception failure) {
                    throw new CompletionException(failure);
                }
            });
            check(observed.get(5, TimeUnit.SECONDS), method + " refresh receives only the raw native turns");
            check(dispatched.get(2, TimeUnit.SECONDS), method + " completes while refresh is blocked");
            JSONObject reply = call.result.get(2, TimeUnit.SECONDS);
            check(paged ? reply.getJSONArray("data").length() == 2 : !reply.getJSONObject("thread").has("nativeOnly"),
                    method + " still returns the display projection");
            CompletableFuture.runAsync(() -> {
                try (CleanupWork.Held held = NativeBridge.lock()) {
                    // Other broker operations must be able to acquire this lock.
                }
            }).get(2, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            NotebookBridge.refreshHook = null;
        }
    }

    private static void notebookPageSharesTheHistoryBudget() throws Exception {
        JSONObject thread = thread("appServer");
        String threadId = thread.getString("id");
        read(thread, true);
        String padding = "多".repeat(8_000);
        JSONArray items = new JSONArray();
        for (int i = 0; i < 10; i++) {
            String receipt = new JSONObject().put("schema", "taku.notebook.references/1")
                    .put("items", new JSONArray()).put("description", padding).toString();
            items.put(new JSONObject().put("id", "notebook-" + i).put("type", "dynamicToolCall")
                    .put("tool", "notebook_recall").put("namespace", "taku_phone").put("success", true)
                    .put("contentItems", new JSONArray().put(new JSONObject().put("type", "inputText").put("text", receipt))));
        }
        JSONArray page = new JSONArray().put(new JSONObject().put("id", UUID.randomUUID().toString()).put("items", items));
        var call = new NativeBridge.Call("thread/turns/list",
                new JSONObject().put("threadId", threadId).put("itemsView", "full"));
        CodexAppServer server = CodexAppServer.shared;
        server.nativeRequest(call);
        check(NativeBridge.complete(new JSONObject().put("id", server.nextRequest)
                .put("result", new JSONObject().put("data", page))), "paged Notebook history completes");
        JSONArray projected = call.result.get(2, TimeUnit.SECONDS).getJSONArray("data").getJSONObject(0).getJSONArray("items");
        int receipts = 0;
        for (int i = 0; i < projected.length(); i++) {
            JSONArray content = projected.getJSONObject(i).optJSONArray("contentItems");
            if (content == null) continue;
            for (int j = 0; j < content.length(); j++) {
                String text = content.getJSONObject(j).optString("text");
                if (text.startsWith("{")) {
                    check(padding.equals(new JSONObject(text).getString("description")),
                            "retained Notebook receipts stay valid and complete");
                    receipts++;
                }
            }
        }
        check(receipts > 0 && receipts <= 7, "full-item page uses the shared 60,000-text-unit budget");
    }

    private static void mailArgumentsStayOutOfTheConversationView() throws Exception {
        JSONObject nativeThread = thread("appServer");
        JSONArray items = new JSONArray();
        for (String tool : new String[] {"mail", "taku_phone.mail", "taku_phone/mail", "taku_phone__mail", "calendar"}) {
            items.put(new JSONObject().put("id", tool).put("type", "dynamicToolCall").put("tool", tool)
                    .put("namespace", "mail".equals(tool) || "calendar".equals(tool) ? "taku_phone" : "")
                    .put("success", false).put("arguments", new JSONObject().put("text", "synthetic private input")));
        }
        nativeThread.getJSONArray("turns").put(new JSONObject().put("id", "mail-turn").put("items", items));
        JSONArray shown = AgentViewProjection.project(nativeThread).getJSONArray("turns").getJSONObject(0).getJSONArray("items");
        for (int i = 0; i < items.length() - 1; i++) {
            check(!shown.getJSONObject(i).has("arguments") && items.getJSONObject(i).has("arguments"),
                    "mail arguments stay out of the projection without changing native history");
        }
        check(shown.getJSONObject(items.length() - 1).has("arguments"), "ordinary tool arguments stay visible");

        String threadId = nativeThread.getString("id");
        JSONObject full = read(nativeThread, true).getJSONObject("thread");
        JSONArray fullItems = full.getJSONArray("turns").getJSONObject(0).getJSONArray("items");
        for (int i = 0; i < items.length() - 1; i++)
            check(!fullItems.getJSONObject(i).has("arguments"), "real GUI read omits each mail alias");
        check(fullItems.getJSONObject(items.length() - 1).has("arguments"), "GUI read preserves other tool arguments");
        File checkpoint = new File(AgentViews.ROOT, threadId + ".json");
        JSONObject stored = new JSONObject(Files.readString(checkpoint.toPath()));
        check(!stored.getJSONArray("turns").getJSONObject(0).getJSONArray("items").getJSONObject(0).has("arguments"),
                "broker checkpoint omits the mail body");

        String liveBody = "synthetic streaming mail body";
        JSONObject live = new JSONObject().put("id", "live-mail").put("type", "dynamicToolCall")
                .put("tool", "mail").put("arguments", new JSONObject().put("text", liveBody));
        try (SessionEvents.Subscription stream = AgentViews.subscribe(new JSONObject().put("threadId", threadId))) {
            JSONObject baseline = new JSONObject(stream.next(1000));
            check("session/snapshot".equals(baseline.getString("method"))
                    && !baseline.getJSONObject("params").getJSONObject("thread").getJSONArray("turns").getJSONObject(0)
                            .getJSONArray("items").getJSONObject(0).has("arguments"),
                    "session snapshot sends the sanitized readback");
            for (String method : new String[]{"item/started", "item/completed", "turn/completed"}) {
                JSONObject params = new JSONObject().put("threadId", threadId).put("turnId", "mail-turn");
                if (method.equals("turn/completed")) params.put("turn", new JSONObject().put("id", "mail-turn")
                        .put("status", "completed").put("items", new JSONArray().put(live)));
                else params.put("item", live);
                AgentViews.event(new JSONObject().put("method", method).put("params", params));
                String line = stream.next(1000);
                check(line != null && method.equals(new JSONObject(line).getString("method")) && !line.contains(liveBody),
                        "published " + method + " omits mail arguments");
            }
        }
        check(!Files.readString(checkpoint.toPath()).contains(liveBody) && live.getJSONObject("arguments").getString("text").equals(liveBody),
                "live checkpoint is private without modifying the app-server event");
    }

    private static JSONObject start(JSONObject thread) throws Exception {
        NativeBridge.Call call = new NativeBridge.Call("thread/start", new JSONObject());
        CodexAppServer server = CodexAppServer.shared;
        server.nativeRequest(call);
        check(NativeBridge.complete(new JSONObject().put("id", server.nextRequest)
                .put("result", new JSONObject().put("thread", thread))), "the real bridge completed the start");
        return call.result.get(2, TimeUnit.SECONDS).getJSONObject("thread");
    }

    private static void notAConversation(String id, String what) throws Exception {
        AgentViews.index();
        check(AgentViews.snapshot(id) == null, what + " has no conversation view");
        check(!new File(AgentViews.ROOT, id + ".json").exists(), what + " leaves its input and output off the disk");
        check(!Files.readString(new File(AgentViews.ROOT, "threads.json").toPath()).contains(id),
                what + " is not in the conversation list");
    }

    /** Title and memory organizer runs use threads the runtime never stores: they are not conversations. */
    private static void ephemeralThreadsStayOutOfTheConversationView() throws Exception {
        JSONObject thread = thread("appServer").put("ephemeral", true);
        String id = thread.getString("id"), turnId = UUID.randomUUID().toString();
        String input = "synthetic organizer input", output = "{\"title\":\"synthetic title\"}";
        check(id.equals(start(thread).getString("id")), "the caller still receives its ephemeral thread");
        AgentViews.event(new JSONObject().put("method", "thread/started")
                .put("params", new JSONObject().put("thread", thread)));
        JSONObject user = new JSONObject().put("id", "input").put("type", "userMessage")
                .put("content", new JSONArray().put(new JSONObject().put("type", "text").put("text", input)));
        JSONObject reply = new JSONObject().put("id", "output").put("type", "agentMessage").put("text", output);
        JSONObject turn = new JSONObject().put("id", turnId).put("status", "inProgress").put("items", new JSONArray());
        AgentViews.event(new JSONObject().put("method", "turn/started")
                .put("params", new JSONObject().put("threadId", id).put("turn", turn)));
        for (JSONObject item : new JSONObject[]{user, reply}) AgentViews.event(new JSONObject().put("method", "item/completed")
                .put("params", new JSONObject().put("threadId", id).put("turnId", turnId).put("item", item)));
        AgentViews.event(new JSONObject().put("method", "turn/completed").put("params", new JSONObject().put("threadId", id)
                .put("turn", turn.put("status", "completed").put("items", new JSONArray().put(user).put(reply)))));
        notAConversation(id, "a finished ephemeral run");
        read(thread, false);
        notAConversation(id, "a later read of an ephemeral thread");

        JSONObject stored = thread("appServer").put("ephemeral", false);
        String storedId = stored.getString("id");
        start(stored);
        check(AgentViews.snapshot(storedId) != null
                        && Files.readString(new File(AgentViews.ROOT, "threads.json").toPath()).contains(storedId),
                "a stored thread started the same way is still listed");
    }

    public static void main(String[] args) throws Exception {
        CodexAppServer.shared = new CodexAppServer();
        nativeReadKeepsChildIdentity();
        refreshAndReloadKeepChildIdentity();
        readingAnArchivedThreadDoesNotListIt();
        routingFieldsAreNotDisplayText();
        ordinarySourcesAndExplicitReplacement();
        sourceIsCopiedAndTotalLimitStillApplies();
        historyRefreshDoesNotBlockNativeRouting(false);
        historyRefreshDoesNotBlockNativeRouting(true);
        notebookPageSharesTheHistoryBudget();
        mailArgumentsStayOutOfTheConversationView();
        ephemeralThreadsStayOutOfTheConversationView();
        JSONObject acp = thread("acp").put("runtimeId","acp:mock").put("name","Restored chat");
        String id = acp.getString("id");
        acp.getJSONArray("turns").put(new JSONObject().put("id","a").put("status","completed")
                .put("items",new JSONArray())).put(new JSONObject().put("id","b").put("status","inProgress")
                .put("items",new JSONArray()));
        AgentViews.save(acp);
        AgentViews.runtimeClosed();
        JSONObject restored = AgentViews.restoreAcp(id);
        check("Restored chat".equals(restored.optString("name")),"restore ACP title");
        check(restored.getJSONArray("turns").length()==2,"restore ACP history");
        check("interrupted".equals(restored.getJSONArray("turns").getJSONObject(1).getString("status")),"lost turn");
        check(AgentViews.snapshot(id)!=null,"ACP thread reindexed");
        check(AgentViews.restoreAcp(UUID.randomUUID().toString())==null,"missing thread must not be created");
        System.out.println("PASS AgentViewRoutingHostTest: " + checks + " checks, 11 cases");
    }
}
