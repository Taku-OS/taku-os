package org.agentos.lab;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Exercises the real broker pump against a controlled stdio runtime. */
public final class CodexTaskOwnershipTest {
    private static final String THREAD="10000000-0000-4000-8000-000000000001";
    private static final String OTHER="20000000-0000-4000-8000-000000000002";
    private static final String IMAGE_HISTORY_THREAD = "30000000-0000-4000-8000-000000000003";
    private static final String INLINE_IMAGE = "data:image/jpeg;base64,AAAA";
    private static final String EXTERNAL_IMAGE = "https://example.test/image.jpg?ref=data:image/jpeg;base64,AAAA";
    private static final String NON_IMAGE_DATA = "data:text/plain;base64,SGk=";
    private static final String HISTORY_TEXT = "帧 \"imageUrl\": \"" + INLINE_IMAGE + "\"\n原始路径 C:\\notebook";
    private static final String COMPOSER_REQUEST = "40000000-0000-4000-8000-000000000004";
    private static int checks;
    private static void check(boolean value,String message) {checks++;if(!value)throw new AssertionError(message);}
    private static JSONObject result(JSONObject request,JSONObject value) {return new JSONObject().put("id",request.getInt("id")).put("result",value);}
    private static JSONObject turn(String id,String status) {return new JSONObject().put("id",id).put("status",status);}
    private static void emit(JSONObject value) {System.out.println(value);System.out.flush();}
    private static void event(String method,String thread,String turn,JSONObject item) {
        JSONObject params=new JSONObject().put("threadId",thread).put("turnId",turn);
        if(method.startsWith("turn/"))params.put("turn",turn(turn,method.equals("turn/completed")?"completed":"inProgress"));
        if(item!=null)params.put("item",item);
        emit(new JSONObject().put("method",method).put("params",params));
    }
    private static JSONObject message(String id) {return new JSONObject().put("id",id).put("type","agentMessage").put("text",id);}
    private static JSONObject imageHistory() {
        String sheet = INLINE_IMAGE + "A".repeat(2_250_000);
        JSONArray items = new JSONArray();
        for (int i = 0; i < 2; i++) {
            JSONObject receipt = new JSONObject().put("schema", "taku.notebook.video/1").put("postId", "700" + i);
            JSONArray content = new JSONArray()
                    .put(new JSONObject().put("type", "inputText").put("text", receipt.toString()));
            for (int j = 0; j < 2; j++) {
                content.put(new JSONObject().put("type", "inputImage").put("imageUrl", sheet));
            }
            items.put(new JSONObject().put("id", "notebook-" + i).put("type", "dynamicToolCall")
                    .put("namespace", "taku_phone").put("tool", "notebook_read_video")
                    .put("success", true).put("contentItems", content));
        }
        items.put(message("history-reply").put("text", HISTORY_TEXT));
        JSONObject thread = new JSONObject().put("id", IMAGE_HISTORY_THREAD).put("turns",
                new JSONArray().put(turn("image-turn", "completed").put("items", items)));
        return new JSONObject().put("thread", thread).put("model", "host-model")
                .put("wireExamples", new JSONArray()
                        .put(new JSONObject().put("image_url", INLINE_IMAGE))
                        .put(new JSONObject().put("image_url", new JSONObject().put("url", INLINE_IMAGE)))
                        .put(new JSONObject().put("imageUrl", EXTERNAL_IMAGE).put("url", NON_IMAGE_DATA))
                        .put(new JSONObject().put("text", INLINE_IMAGE)));
    }
    private static void runtime() throws Exception {
        JSONObject owner=null;List<JSONObject> nativeStarts=new ArrayList<>();
        JSONObject goal = new JSONObject().put("goal", JSONObject.NULL);
        JSONObject starting = null;
        JSONArray interruptions = new JSONArray();
        int goalMutations = 0;
        try(BufferedReader input=new BufferedReader(new InputStreamReader(System.in,StandardCharsets.UTF_8))) {
            String line;
            while((line=input.readLine())!=null) {
                JSONObject request=new JSONObject(line);String method=request.optString("method");
                if(!request.has("id"))continue;
                if ("refused-call".equals(request.opt("id"))) {
                    // The model ends its turn normally after the broker refused its call.
                    event("item/completed", THREAD, "blocked-turn", message("all-done"));
                    event("turn/completed", THREAD, "blocked-turn", null);
                    continue;
                }
                JSONObject params=request.optJSONObject("params");
                if(method.equals("turn/start")) {
                    String text=params.getJSONArray("input").getJSONObject(0).getString("text");
                    if (text.startsWith("owned:failure-")) {
                        String id = text.substring("owned:".length());
                        emit(result(request, new JSONObject().put("turn", turn(id, "inProgress"))));
                        event("turn/started", THREAD, id, null);
                        failed(OTHER, id, "serverOverloaded");
                        failed(THREAD, "foreign-turn", "unauthorized");
                        failed(THREAD, id, switch (id) {
                            case "failure-usage" -> "usageLimitExceeded";
                            case "failure-http" -> new JSONObject().put("httpConnectionFailed",
                                    new JSONObject().put("httpStatusCode", 429));
                            case "failure-unknown" -> "newProviderTag";
                            default -> null;
                        });
                        continue;
                    }
                    if (text.equals("owned:refused")) {
                        // The account refuses the model this turn named before its start is answered.
                        JSONObject ended = turn("refused-turn", "failed").put("error", new JSONObject()
                                .put("message", "{\"code\":\"model_not_found\"}"));
                        emit(new JSONObject().put("method", "turn/completed").put("params",
                                new JSONObject().put("threadId", THREAD).put("turn", ended)));
                        emit(result(request, new JSONObject().put("turn", turn("refused-turn", "inProgress"))));
                        continue;
                    }
                    if (text.equals("owned:live")) {
                        emit(result(request, new JSONObject().put("turn", turn("live-turn", "inProgress"))));
                        event("turn/started", THREAD, "live-turn", null);
                        continue;
                    }
                    if (text.equals("owned:budget")) {
                        emit(result(request, new JSONObject().put("turn", turn("budget-turn", "inProgress"))));
                        event("turn/started", THREAD, "budget-turn", null);
                        event("item/completed", THREAD, "budget-turn", message("mid-budget-progress"));
                        event("item/completed", THREAD, "budget-turn", message("deadline-progress"));
                        continue;
                    }
                    if (text.equals("owned:blocked")) {
                        emit(result(request, new JSONObject().put("turn", turn("blocked-turn", "inProgress"))));
                        event("turn/started", THREAD, "blocked-turn", null);
                        emit(new JSONObject().put("id", "refused-call").put("method", "item/tool/call").put("params", new JSONObject()
                                .put("threadId", THREAD).put("turnId", "blocked-turn").put("callId", "call-1").put("namespace", "taku_phone").put("tool", "request_apps")
                                .put("arguments", new JSONObject().put("packages", new JSONArray().put("com.example.shop")))));
                        continue;
                    }
                    if (text.equals("owned:starting")) { starting = request; continue; }
                    if (text.equals("owned:completed")) {
                        emit(result(request, new JSONObject().put("turn", turn("completed-turn", "inProgress"))));
                        event("turn/started", THREAD, "completed-turn", null);
                        event("item/completed", THREAD, "completed-turn", message("completed-reply"));
                        event("turn/completed", THREAD, "completed-turn", null);
                        continue;
                    }
                    if(text.startsWith("owned:"))owner=request;else nativeStarts.add(request);
                    if(owner==null||nativeStarts.size()!=3)continue;
                    for(int i=0;i<2;i++) {
                        JSONObject nativeStart=nativeStarts.get(i);String thread=nativeStart.getJSONObject("params").getString("threadId"),turn="foreign-"+i;
                        emit(result(nativeStart,new JSONObject().put("turn",turn(turn,"inProgress"))));
                        event("turn/started",thread,turn,null);event("item/completed",thread,turn,message(turn));
                    }
                    event("turn/started",THREAD,"owned-turn",null);
                    event("item/completed",THREAD,"owned-turn",message("owned-reply"));
                    if(owner.getJSONObject("params").getJSONArray("input").getJSONObject(0).getString("text").equals("owned:reject")) {
                        emit(new JSONObject().put("id",owner.getInt("id")).put("error",new JSONObject().put("code",-32600).put("message","rejected")));
                    } else emit(result(owner,new JSONObject().put("turn",turn("owned-turn","inProgress"))));
                    JSONObject late=nativeStarts.get(2);
                    emit(result(late,new JSONObject().put("turn",turn("late-foreign","inProgress"))));
                    event("turn/started",THREAD,"late-foreign",null);
                    event("item/completed",THREAD,"late-foreign",message("late-foreign"));
                    emit(new JSONObject().put("method","turn/completed").put("params",new JSONObject().put("threadId",THREAD).put("turn",turn("late-foreign","interrupted"))));
                    event("turn/completed",THREAD,"owned-turn",null);
                } else if(method.equals("account/read"))emit(result(request,new JSONObject().put("account",new JSONObject().put("type","host"))));
                else if(method.equals("model/list"))emit(result(request,new JSONObject().put("data",new JSONArray().put(new JSONObject().put("model","host-model").put("isDefault",true)))));
                else if (method.equals("thread/read") && params.optBoolean("includeTurns")
                        && IMAGE_HISTORY_THREAD.equals(params.optString("threadId"))) emit(result(request, imageHistory()));
                else if(method.equals("thread/resume")||method.equals("thread/read"))emit(result(request,new JSONObject().put("model","host-model").put("thread",new JSONObject().put("id",params.getString("threadId")).put("turns",new JSONArray()))));
                else if (method.equals("thread/goal/get")) {
                    emit(result(request, goal));
                    if (starting != null) {
                        emit(result(starting, new JSONObject().put("turn", turn("starting-turn", "inProgress"))));
                        event("turn/started", THREAD, "starting-turn", null);
                        event("item/completed", THREAD, "starting-turn", message("starting-reply"));
                        event("turn/completed", THREAD, "starting-turn", null);
                        starting = null;
                    }
                }
                else if (method.equals("test/goal")) { goal = new JSONObject().put("goal", params.opt("goal") == null ? JSONObject.NULL : params.opt("goal")); emit(result(request, new JSONObject())); }
                else if (method.equals("test/goal-response")) { goal = params; emit(result(request, new JSONObject())); }
                else if (method.equals("thread/goal/set") || method.equals("thread/goal/clear")) {
                    goalMutations++; emit(result(request, new JSONObject()));
                } else if (method.equals("turn/interrupt")) {
                    interruptions.put(params);
                    emit(result(request, new JSONObject()));
                    emit(new JSONObject().put("method", "turn/completed").put("params", new JSONObject().put("threadId", params.getString("threadId"))
                            .put("turn", turn(params.getString("turnId"), "interrupted"))));
                } else if (method.equals("test/observed")) emit(result(request, new JSONObject().put("interruptions", interruptions).put("goalMutations", goalMutations)));
                else emit(result(request,new JSONObject()));
            }
        }
    }
    private static void failed(String thread, String id, Object info) {
        JSONObject ended = turn(id, "failed");
        if (info != null) ended.put("error", new JSONObject().put("codexErrorInfo", info)
                .put("message", "private fixture text 401").put("additionalDetails", "private fixture identifier"));
        emit(new JSONObject().put("method", "turn/completed").put("params",
                new JSONObject().put("threadId", thread).put("turn", ended)));
    }

    private static void failureDiagnostics() throws Exception {
        for (String[] pair : new String[][] {
                {"usageLimitExceeded", "TURN_USAGE_LIMIT"}, {"sessionBudgetExceeded", "TURN_SESSION_BUDGET"},
                {"serverOverloaded", "TURN_OVERLOADED"}, {"internalServerError", "TURN_SERVER_ERROR"},
                {"rateLimitExceeded", "TURN_RATE_LIMIT"}, {"badRequest", "TURN_BAD_REQUEST"},
                {"unauthorized", "TURN_UNAUTHORIZED"}, {"contextWindowExceeded", "TURN_CONTEXT_LIMIT"}}) {
            TurnFailure classified = TurnFailure.from(new JSONObject().put("codexErrorInfo", pair[0]));
            check(classified.name().equals(pair[1]), "Known provider category " + pair[0]);
            check(TurnFailure.fromMessage(classified.message) == classified
                    && TurnFailure.fromMessage(classified.message + " private") == null,
                    "The task's localized message code must match an exact safe diagnostic");
        }
        for (String[] pair : new String[][] {
                {"httpConnectionFailed", "TURN_HTTP_FAILED"}, {"responseStreamDisconnected", "TURN_DISCONNECTED"},
                {"responseStreamConnectionFailed", "TURN_STREAM_FAILED"},
                {"responseTooManyFailedAttempts", "TURN_ATTEMPTS_EXHAUSTED"}}) {
            JSONObject detail = new JSONObject().put("httpStatusCode", JSONObject.NULL);
            JSONObject error = new JSONObject().put("codexErrorInfo", new JSONObject().put(pair[0], detail));
            check(TurnFailure.from(error).name().equals(pair[1]), "Known transport category " + pair[0]);
            detail.put("httpStatusCode", 401);
            check(TurnFailure.from(error) == TurnFailure.TURN_UNAUTHORIZED, "Known upstream authentication error");
            detail.put("httpStatusCode", 403);
            check(TurnFailure.from(error) == TurnFailure.TURN_FORBIDDEN, "Known upstream access error");
            detail.put("httpStatusCode", 503);
            check(TurnFailure.from(error) == TurnFailure.TURN_SERVER_ERROR, "Known upstream server error");
        }
        for (Object unknown : List.of(JSONObject.NULL, "other", "usageLimitExceeded: private", 429,
                new JSONObject().put("newVariant", new JSONObject().put("httpStatusCode", 401)),
                new JSONObject().put("httpConnectionFailed", "private"),
                new JSONObject().put("httpConnectionFailed", new JSONObject()).put("responseStreamDisconnected", new JSONObject()))) {
            check(TurnFailure.from(new JSONObject().put("codexErrorInfo", unknown)
                    .put("message", "usageLimitExceeded")) == null, "Unknown and ambiguous causes must stay generic");
        }

        TaskBroker.ROOT = Files.createTempDirectory("codex-task-failures-").toFile();
        try {
            int n = 400;
            // Sequential turns share one real pump. A foreign event or the previous failure must not leak.
            for (String[] pair : new String[][] {
                    {"usage", "[TURN_USAGE_LIMIT] The model usage limit has been reached."},
                    {"missing", "This turn failed. Please retry."},
                    {"http", "[TURN_RATE_LIMIT] The model service is limiting requests."},
                    {"unknown", "This turn failed. Please retry."}}) {
                String id = String.valueOf(++n);
                File directory = new File(TaskBroker.ROOT, id);
                directory.mkdirs();
                CodexAppServer.run(directory, new JSONObject().put("id", id).put("conversationId", THREAD)
                        .put("prompt", "owned:failure-" + pair[0]));
                JSONObject state = new JSONObject(TaskBroker.read(new File(directory, "state.json")));
                check("failed".equals(state.getString("state")) && "failed".equals(TaskBroker.read(new File(directory, "done"))),
                        "Diagnostics must not alter task state");
                check(pair[1].equals(state.getString("message")), "Wrong or unsafe diagnostic for " + pair[0]);
            }
            // The previous turns ran on host-model; this one names another model, and the refusal
            // of it is buffered until the start response (issue #262).
            File refused = new File(TaskBroker.ROOT, "410");
            refused.mkdirs();
            CodexAppServer.run(refused, new JSONObject().put("id", "410").put("conversationId", THREAD)
                    .put("prompt", "owned:refused").put("model", "refused-model"));
            check("failed".equals(TaskBroker.read(new File(refused, "done"))), "The refused turn failed");
            check(CodexAppServer.shared.refusals.refused("refused-model") && !CodexAppServer.shared.refusals.refused("host-model"),
                    "A refusal buffered before the start response is charged to the model the turn named");
        } finally {
            if (CodexAppServer.shared != null) CodexAppServer.shared.close();
            CodexAppServer.shared = null;
            try (var paths = Files.walk(TaskBroker.ROOT.toPath())) {
                for (java.nio.file.Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static void ownership(String mode) throws Exception {
        File root=Files.createTempDirectory("codex-task-ownership-").toFile();TaskBroker.ROOT=root;
        File directory=new File(root,"101");directory.mkdirs();File info=new File(directory,"runtime-info.json");
        String prior=new JSONObject().put("taskId","101").put("threadId",OTHER).put("turnId","immutable-original").toString();
        if(mode.equals("conflict"))TaskBroker.write(info,prior);
        List<NativeBridge.Call> foreign=new ArrayList<>();List<String> replies=new ArrayList<>();
        HarnessContext.prepareHook=request->{
            if(!request.has("id"))return;
            for(String thread:List.of(OTHER,THREAD,THREAD)) {
                NativeBridge.Call call=new NativeBridge.Call("turn/start",new JSONObject().put("threadId",thread)
                        .put("input",new JSONArray().put(new JSONObject().put("type","text").put("text","foreign"))));
                check(NativeBridge.enqueue(call),"Foreign native start was not admitted");foreign.add(call);
            }
        };
        AgentViews.eventHook=event->{
            JSONObject params=event.optJSONObject("params");if(params==null||!event.optString("method").equals("item/completed"))return;
            String thread=params.getString("threadId"),turn=params.getString("turnId");
            if(thread.equals(OTHER)) {
                check(mode.equals("conflict")?Files.readString(info.toPath()).equals(prior):!info.exists(),"An unrelated native start rebound the active task before its own response");
                return;
            }
            check(mode.equals("success"),"A reply escaped without a successful immutable task binding");
            JSONObject association=new JSONObject(Files.readString(info.toPath()));
            check(association.getString("taskId").equals("101")&&association.getString("threadId").equals(THREAD)&&association.getString("turnId").equals("owned-turn"),"A reply became visible before the owning RPC persisted its exact task/thread/turn");
            replies.add(turn);
        };
        JSONObject request=new JSONObject().put("id","101").put("conversationId",THREAD).put("prompt","owned:"+mode)
                .put("panelUpdate",new JSONObject().put("originThreadId",THREAD));
        try {
            try {CodexAppServer.run(directory,request);check(mode.equals("success"),"A conflicting or rejected start unexpectedly completed");}
            catch(IOException failure) {
                check(!mode.equals("success"),"The owning start failed: "+failure.getMessage());
                if(mode.equals("conflict"))check(failure.getMessage().equals("SOURCE_CHANGED"),"Conflicting runtime association was not rejected");
            }
            if(mode.equals("success")) {
                check(foreign.size()==3&&foreign.stream().allMatch(call->call.result.isDone()),"The response interleaving did not exercise all native starts");
                check(replies.equals(List.of("foreign-1","owned-turn","late-foreign")),"Deferred replies lost their stream order");
                JSONObject association=new JSONObject(Files.readString(info.toPath()));
                check(association.getString("taskId").equals("101")&&association.getString("threadId").equals(THREAD)&&association.getString("turnId").equals("owned-turn"),"A later native response or same-thread notification replaced immutable task ownership");
                JSONObject manifest=new JSONObject(Files.readString(new File(directory,"panel-completion.json").toPath()));
                check(manifest.getString("taskId").equals("101")&&manifest.getString("threadId").equals(THREAD)&&manifest.getString("turnId").equals("owned-turn"),"Panel completion used a foreign turn");
                check(Files.readString(new File(directory,"done").toPath()).equals("completed"),"A foreign terminal turn completed the task");
            } else {
                check(replies.isEmpty(),"Rejected binding exposed buffered replies");
                check(mode.equals("conflict")?Files.readString(info.toPath()).equals(prior):!info.exists(),"Unowned start wrote task runtime information");
            }
        } finally {
            HarnessContext.prepareHook=null;AgentViews.eventHook=null;
            if(CodexAppServer.shared!=null)CodexAppServer.shared.close();CodexAppServer.shared=null;
            NativeBridge.inbox.clear();
        }
    }
    private interface Checked { void run() throws Exception; }
    private static void rejects(String code, Checked operation) throws Exception {
        try { operation.run(); }
        catch (IOException expected) {
            check(code.equals(expected.getMessage()), "Expected " + code + ", got " + expected.getMessage());
            return;
        }
        throw new AssertionError("Expected " + code);
    }
    private static JSONObject liveInput(String id, String text, String action) {
        return new JSONObject().put("op", "liveTask").put("action", action).put("threadId", THREAD).put("taskId", id)
                .put("requestId", "30000000-0000-4000-8000-000000000003").put("text", text);
    }
    private static JSONObject live(JSONObject input, NativeBridge.Call... following) throws Exception {
        NativeBridge.Call call = new NativeBridge.Call("taku/liveTask", input);
        check(NativeBridge.enqueue(call), "Live control was not admitted");
        for (NativeBridge.Call pending : following) check(NativeBridge.enqueue(pending), "Concurrent control was not admitted");
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (!call.result.isDone()) {
            if (System.nanoTime() > deadline) throw new AssertionError("Live control did not finish");
            CodexAppServer.shared.pump(10);
        }
        try { return call.result.get(); }
        catch (java.util.concurrent.ExecutionException failure) { throw (Exception) failure.getCause(); }
    }
    private static File publish(String id, String text, String permission) throws Exception {
        File directory = new File(new File(TaskBroker.ROOT, "tasks"), id); directory.mkdirs();
        JSONObject request = new JSONObject().put("id", id).put("conversationId", THREAD).put("prompt", text).put("permissionMode", permission);
        TaskBroker.write(new File(directory, "request.json"), request.toString());
        TaskBroker.state(directory, request, "queued", "");
        TaskBroker.write(new File(directory, "ready"), "1");
        return directory;
    }
    private static void liveTaskControl(String action) throws Exception {
        TaskBroker.ROOT = Files.createTempDirectory("live-task-control-").toFile();
        NativeBridge.state.clear(); NativeBridge.requests.clear(); NativeBridge.phonePermissions.clear();
        try {
            CodexAppServer server = CodexAppServer.shared();
            File queued = publish("201", "Queued query", "readOnly");
            JSONObject read = liveInput("201", "Queued query", "read"), control = liveInput("201", "Queued query", action);
            JSONObject queuedState = live(read);
            check(!queuedState.getBoolean("terminal") && !queuedState.has("turnId") && !new File(queued, "cancel").exists(), "Reading queued work changed it");
            rejects("LIVE_TASK_MISMATCH", () -> live(new JSONObject(read.toString()).put("threadId", OTHER)));
            rejects("LIVE_TASK_MISMATCH", () -> live(new JSONObject(control.toString()).put("threadId", OTHER)));
            rejects("LIVE_TASK_MISMATCH", () -> live(new JSONObject(control.toString()).put("text", "Changed query")));
            NativeBridge.state.put(THREAD, new JSONObject().put("activeTurnId", "unrelated"));
            rejects("TURN_CHANGED", () -> live(control));
            check(!new File(queued, "cancel").exists(), "Live cancellation affected unrelated active work");
            NativeBridge.state.clear();
            server.call("test/goal", new JSONObject().put("goal", new JSONObject().put("status", "active")));
            rejects("LIVE_GOAL_ACTIVE", () -> live(control));
            check(!new File(queued, "cancel").exists(), "An authoritative active goal was changed");
            NativeBridge.Call outer = new NativeBridge.Call("taku/liveTask", control), nested = new NativeBridge.Call("taku/liveTask", read);
            boolean[] overlapped = {false};
            nested.result.whenComplete((value, failure) -> overlapped[0] = !outer.result.isDone());
            check(NativeBridge.enqueue(outer) && NativeBridge.enqueue(nested), "Live controls were not admitted");
            long drained = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (!outer.result.isDone() || !nested.result.isDone()) {
                if (System.nanoTime() > drained) throw new AssertionError("Queued live controls did not finish");
                server.pump(10);
            }
            check(!overlapped[0], "An inbox call ran inside another live control's blocking goal read");
            rejects("LIVE_GOAL_ACTIVE", () -> {
                try { outer.result.get(); }
                catch (java.util.concurrent.ExecutionException failure) { throw (Exception) failure.getCause(); }
            });
            for (JSONObject unconfirmed : new JSONObject[]{new JSONObject(), new JSONObject().put("goal", new JSONObject()),
                    new JSONObject().put("goal", 7), new JSONObject().put("goal", new JSONObject().put("status", " ")),
                    new JSONObject().put("goal", new JSONObject().put("status", "unknown"))}) {
                server.call("test/goal-response", unconfirmed);
                rejects("LIVE_GOAL_UNCONFIRMED", () -> live(control));
                check(!new File(queued, "cancel").exists(), "An unconfirmed goal allowed cancellation");
            }
            server.call("test/goal", new JSONObject());
            for (String method : new String[]{"thread/goal/set", "thread/goal/clear"}) {
                NativeBridge.Call mutation = new NativeBridge.Call(method, new JSONObject().put("threadId", THREAD).put("status", "paused"));
                rejects("LIVE_GOAL_UNCONFIRMED", () -> live(control, mutation));
                server.call("test/observed", new JSONObject());
                check(mutation.result.isDone() && !new File(queued, "cancel").exists(), "An in-flight goal change allowed cancellation");
            }
            File unrestricted = publish("202", "Unrestricted query", "full");
            rejects("LIVE_TASK_NOT_READ_ONLY", () -> live(liveInput("202", "Unrestricted query", "replace")));
            if (action.equals("cancel")) {
                JSONObject cancelled = live(liveInput("202", "Unrestricted query", "cancel"));
                check(cancelled.getBoolean("cancellationRequested") && !cancelled.getBoolean("terminal"), "Explicit cancellation required read-only permission");
                CodexAppServer.run(unrestricted, new JSONObject(TaskBroker.read(new File(unrestricted, "request.json"))));
                check(live(liveInput("202", "Unrestricted query", "cancel")).getString("state").equals("cancelled"), "Repeated cancellation lost the terminal state");
            }
            JSONObject cancellation = live(control);
            check(cancellation.getBoolean("cancellationRequested") && !cancellation.getBoolean("terminal") && new File(queued, "cancel").isFile(), "Queued cancellation was reported as completion");
            check(live(control).getBoolean("cancellationRequested"), "Repeated queued cancellation lost its receipt");
            CodexAppServer.run(queued, new JSONObject(TaskBroker.read(new File(queued, "request.json"))));
            check(live(read).getBoolean("terminal") && live(read).getString("state").equals("cancelled"), "Queued cancellation never reached its actual terminal record");
            File startingTask = publish("204", "owned:starting", "readOnly");
            NativeBridge.Call startingControl = new NativeBridge.Call("taku/liveTask", liveInput("204", "owned:starting", action));
            HarnessContext.prepareHook = request -> {
                if (request.optString("id").equals("204")) check(NativeBridge.enqueue(startingControl), "Startup control was not admitted");
            };
            CodexAppServer.run(startingTask, new JSONObject(TaskBroker.read(new File(startingTask, "request.json"))));
            HarnessContext.prepareHook = null;
            rejects("LIVE_TASK_STARTING", () -> {
                try { startingControl.result.get(); }
                catch (java.util.concurrent.ExecutionException failure) { throw (Exception) failure.getCause(); }
            });
            check(!new File(startingTask, "cancel").exists() && TaskBroker.read(new File(startingTask, "done")).equals("completed"), "Unbound startup cancellation affected the running turn");
            File running = publish("203", "owned:live", action.equals("cancel") ? "full" : "readOnly");
            AgentViews.eventHook = event -> {
                if (!event.optString("method").equals("turn/started")) return;
                JSONObject params = event.getJSONObject("params");
                if (!params.getJSONObject("turn").getString("id").equals("live-turn")) return;
                JSONObject query = liveInput("203", "owned:live", "read"), stop = liveInput("203", "owned:live", action);
                check(live(query).getString("turnId").equals("live-turn"), "Live read lost the exact owning turn");
                // Real-time execution progress from active turn items, plan and non-secret pending questions.
                AgentViews.threads.put(THREAD, new JSONObject().put("id", THREAD).put("turns", new JSONArray().put(
                        new JSONObject().put("id", "live-turn").put("status", "inProgress").put("items", new JSONArray()
                                .put(new JSONObject().put("id", "u1").put("type", "userMessage").put("text", "Open Xiaohongshu"))
                                .put(new JSONObject().put("id", "s1").put("type", "dynamicToolCall").put("tool", "taku_phone.open_app")
                                        .put("arguments", new JSONObject().put("app", "小红书")).put("status", "inProgress"))
                                .put(new JSONObject().put("id", "m1").put("type", "agentMessage").put("phase", "commentary")
                                        .put("text", "Launching Xiaohongshu now"))))));
                NativeBridge.state.get(THREAD).put("plan", new JSONObject().put("plan", new JSONArray()
                        .put(new JSONObject().put("step", "Launch Xiaohongshu").put("status", "in_progress"))
                        .put(new JSONObject().put("step", "Confirm home feed").put("status", "pending"))));
                JSONObject runningProgress = live(query);
                check(runningProgress.getInt("stepCount") == 1
                        && runningProgress.getString("progress").contains("Opening an app")
                        && !runningProgress.getString("progress").contains("小红书")
                        && runningProgress.getString("progress").contains("Plan 1/2: Launch Xiaohongshu")
                        && runningProgress.getString("progress").contains("Launching Xiaohongshu now"),
                        "Live read omitted real-time step/plan/note progress: " + runningProgress);
                NativeBridge.requests.put("foreign", new JSONObject().put("params", new JSONObject().put("threadId", THREAD).put("turnId", "other-turn")));
                check(!live(query).getBoolean("needsUser"), "An unrelated pending request leaked into the owned task");
                NativeBridge.requests.put("owned", new JSONObject().put("key", "owned-question-1").put("params", new JSONObject().put("threadId", THREAD).put("turnId", "live-turn")
                        .put("arguments", new JSONObject().put("question", "Choose an account"))));
                JSONObject askSnapshot = live(query);
                check(askSnapshot.getBoolean("needsUser") && askSnapshot.getString("progress").contains("Choose an account"),
                        "Owned non-secret question was omitted from progress: " + askSnapshot);
                // CON-373 R5-M4: each pending question carries its identity so Live Talk announces it once.
                check("owned-question-1".equals(askSnapshot.optString("pendingKey")), "Pending question identity missing: " + askSnapshot);
                NativeBridge.requests.put("owned", new JSONObject().put("params", new JSONObject().put("threadId", THREAD).put("turnId", "live-turn")
                        .put("arguments", new JSONObject().put("question", "Enter banking PIN").put("isSecret", true))));
                JSONObject secretSnapshot = live(query);
                check(secretSnapshot.getBoolean("needsUser") && !secretSnapshot.getString("progress").contains("banking PIN"),
                        "Secret question leaked into live progress: " + secretSnapshot);
                NativeBridge.requests.clear();
                AgentViews.threads.remove(THREAD);
                NativeBridge.state.get(THREAD).remove("plan");
                File info = new File(running, "runtime-info.json");
                String binding = TaskBroker.read(info);
                TaskBroker.write(info, new JSONObject(binding).put("turnId", "foreign-turn").toString());
                rejects("LIVE_TASK_MISMATCH", () -> live(query));
                rejects("LIVE_TASK_MISMATCH", () -> live(stop));
                TaskBroker.write(info, binding);
                NativeBridge.state.get(THREAD).put("activeTurnId", "unrelated");
                rejects("TURN_CHANGED", () -> live(stop));
                NativeBridge.state.get(THREAD).put("activeTurnId", "live-turn");
                NativeBridge.phonePermissions.put(THREAD, "full");
                rejects("LIVE_TASK_NOT_READ_ONLY", () -> live(liveInput("203", "owned:live", "replace")));
                if (action.equals("replace")) NativeBridge.phonePermissions.put(THREAD, "readOnly");
                NativeBridge.state.get(THREAD).put("goal", new JSONObject().put("status", "active"));
                rejects("LIVE_GOAL_ACTIVE", () -> live(stop));
                NativeBridge.state.get(THREAD).remove("goal");
                check(server.call("test/observed", new JSONObject()).getJSONArray("interruptions").length() == 0, "A rejected live cancellation interrupted work");
                JSONObject stopped = live(stop);
                check(stopped.getBoolean("cancellationRequested") && !stopped.getBoolean("terminal"), "Interruption receipt claimed terminal completion");
            };
            CodexAppServer.run(running, new JSONObject(TaskBroker.read(new File(running, "request.json"))));
            AgentViews.eventHook = null;
            JSONObject stopped = live(liveInput("203", "owned:live", "read"));
            check(stopped.getBoolean("terminal") && stopped.getString("state").equals("cancelled")
                    && stopped.getString("turnId").equals("live-turn") && !stopped.has("reply") && !stopped.has("progress"),
                    "Cancelled work exposed a completion reply or stale progress");
            check(!new File(running, "cancel").exists(), "Running cancellation armed the ordinary queued-cancel path");
            JSONObject observed = server.call("test/observed", new JSONObject());
            JSONArray interruptions = observed.getJSONArray("interruptions");
            check(interruptions.length() == 1 && interruptions.getJSONObject(0).getString("threadId").equals(THREAD)
                    && interruptions.getJSONObject(0).getString("turnId").equals("live-turn") && observed.getInt("goalMutations") == 2,
                    "Live cancellation changed a goal or interrupted another turn");
            TaskBroker.state(running, new JSONObject().put("id", "203"), "completed", "");
            TaskBroker.write(new File(running, "done"), "completed");
            TaskBroker.write(new File(running, "result.txt"), "a".repeat(3999) + "\uD83D\uDE00" + "latest");
            JSONObject completed = live(liveInput("203", "owned:live", "read"));
            check(completed.getString("reply").equals("a".repeat(3999)) && completed.getBoolean("replyTruncated"), "Bounded final reply split a surrogate or leaked excess content");
            TaskBroker.write(new File(running, "done"), "cancelled");
            rejects("LIVE_TASK_MISMATCH", () -> live(liveInput("203", "owned:live", "read")));
            File finished = publish("205", "owned:completed", action.equals("cancel") ? "full" : "readOnly");
            CodexAppServer.run(finished, new JSONObject(TaskBroker.read(new File(finished, "request.json"))));
            JSONObject finishedControl = liveInput("205", "owned:completed", action);
            NativeBridge.state.put(THREAD, new JSONObject().put("activeTurnId", "new-unrelated-turn")
                    .put("goal", new JSONObject().put("status", "active")));
            JSONObject before = live(liveInput("205", "owned:completed", "read"));
            String current = NativeBridge.state.get(THREAD).toString();
            String terminal = TaskBroker.read(new File(finished, "done"));
            String reply = TaskBroker.read(new File(finished, "result.txt"));
            server.call("test/goal", new JSONObject().put("goal", new JSONObject().put("status", "active")));
            JSONObject completedControl = live(finishedControl);
            check(completedControl.similar(before) && completedControl.getBoolean("terminal")
                    && completedControl.getString("state").equals("completed") && !completedControl.getBoolean("cancellationRequested")
                    && completedControl.getString("reply").equals("Completed reply"), "Cancellation replaced a completed outcome");
            server.call("test/goal-response", new JSONObject());
            check(live(finishedControl).similar(before), "Repeated terminal cancellation depended on goal confirmation");
            check(!new File(finished, "cancel").exists() && TaskBroker.read(new File(finished, "done")).equals(terminal)
                    && TaskBroker.read(new File(finished, "result.txt")).equals(reply)
                    && NativeBridge.state.get(THREAD).toString().equals(current), "Terminal cancellation mutated task or conversation state");
            check(server.call("test/observed", new JSONObject()).similar(observed), "Terminal cancellation interrupted a turn or changed a goal");
        } finally {
            HarnessContext.prepareHook = null; AgentViews.eventHook = null;
            if (CodexAppServer.shared != null) CodexAppServer.shared.close(); CodexAppServer.shared = null;
            NativeBridge.inbox.clear(); NativeBridge.requests.clear(); NativeBridge.state.clear(); NativeBridge.phonePermissions.clear();
        }
    }
    private static void readingImageHistoryKeepsTheStdioConnection() throws Exception {
        try (CodexAppServer server = new CodexAppServer(new File("/dev/null"), event -> {})) {
            JSONObject response = server.call("thread/read", new JSONObject()
                    .put("threadId", IMAGE_HISTORY_THREAD).put("includeTurns", true));
            JSONObject thread = response.getJSONObject("thread");
            JSONObject turn = thread.getJSONArray("turns").getJSONObject(0);
            check(thread.getString("id").equals(IMAGE_HISTORY_THREAD) && turn.getString("id").equals("image-turn")
                    && turn.getString("status").equals("completed"), "large history retains thread and turn metadata");
            JSONArray items = turn.getJSONArray("items");
            check(items.length() == 3, "large history retains all item positions");
            for (int i = 0; i < 2; i++) {
                JSONObject item = items.getJSONObject(i);
                check(item.getString("type").equals("dynamicToolCall") && item.getString("id").equals("notebook-" + i)
                        && item.getString("namespace").equals("taku_phone")
                        && item.getString("tool").equals("notebook_read_video") && item.getBoolean("success"),
                        "large history retains notebook call identity");
                JSONArray content = item.getJSONArray("contentItems");
                JSONObject receipt = new JSONObject(content.getJSONObject(0).getString("text"));
                check(content.getJSONObject(0).getString("type").equals("inputText")
                        && receipt.getString("schema").equals("taku.notebook.video/1")
                        && receipt.getString("postId").equals("700" + i), "large history retains notebook receipt text");
                check(content.length() == 3, "large history retains the position of both contact sheets");
                for (int j = 1; j < 3; j++) {
                    JSONObject image = content.getJSONObject(j);
                    check(image.getString("type").equals("inputImage") && image.getString("imageUrl").isEmpty(),
                            "image payload is omitted without removing the native image block");
                }
            }
            check(items.getJSONObject(2).getString("text").equals(HISTORY_TEXT),
                    "quoted field names inside text, line escapes and ordinary Unicode survive unchanged");
            JSONArray examples = response.getJSONArray("wireExamples");
            check(examples.getJSONObject(0).getString("image_url").isEmpty()
                    && examples.getJSONObject(1).getJSONObject("image_url").getString("url").isEmpty(),
                    "inline image URL aliases also omit image data");
            check(examples.getJSONObject(2).getString("imageUrl").equals(EXTERNAL_IMAGE)
                    && examples.getJSONObject(2).getString("url").equals(NON_IMAGE_DATA)
                    && examples.getJSONObject(3).getString("text").equals(INLINE_IMAGE),
                    "external URLs, non-image URLs and literal data-shaped text stay intact");
            JSONObject next = server.call("model/list", new JSONObject());
            check(next.getJSONArray("data").getJSONObject(0).getString("model").equals("host-model"),
                    "the same app-server connection handles the next RPC");
        }
    }
    private static void executionBudgetPolicy() {
        long shortBudget = TimeUnit.MINUTES.toNanos(15);
        long chatBudget = TimeUnit.MINUTES.toNanos(90);
        JSONObject chat = new JSONObject().put("conversationId", THREAD).put("composerRequestId", COMPOSER_REQUEST);
        check(CodexAppServer.executionLimitNanos(chat) == chatBudget, "Composer user send gets the 90-minute budget");
        check(CodexAppServer.executionLimitNanos(new JSONObject().put("conversationId", THREAD)) == shortBudget,
                "Legacy chat / realtime send gets the 15-minute budget");
        check(CodexAppServer.executionLimitNanos(new JSONObject(chat.toString()).put("panelUpdate", new JSONObject())) == shortBudget,
                "Bound panel work keeps the 15-minute budget even when sent from the composer");
        check(CodexAppServer.executionLimitNanos(new JSONObject(chat.toString()).put("kind", "agent_control")) == shortBudget,
                "Control records do not get the chat budget");
        check(CodexAppServer.executionLimitNanos(new JSONObject(chat.toString()).put("composerRequestId", "bogus")) == shortBudget,
                "Malformed composer receipt does not get the chat budget");
        check(CodexAppServer.executionLimitNanos(new JSONObject().put("composerRequestId", COMPOSER_REQUEST)) == shortBudget,
                "A request without a valid chat binding keeps the 15-minute budget");
    }

    private static void fixedExecutionBudget(boolean composer, boolean cancel) throws Exception {
        fixedExecutionBudget(composer, cancel, false);
    }
    private static void fixedExecutionBudget(boolean composer, boolean cancel, boolean eventWake) throws Exception {
        TaskBroker.ROOT = Files.createTempDirectory("codex-task-budget-").toFile();
        File directory = new File(TaskBroker.ROOT, "301");
        directory.mkdirs();
        JSONObject request = new JSONObject().put("id", "301").put("conversationId", THREAD).put("prompt", "owned:budget");
        if (composer) request.put("composerRequestId", COMPOSER_REQUEST);
        if (eventWake) request.put("eventWake", new JSONObject().put("kind", "proposal").put("source", "album_photo"))
                .put("confirmedAt", 1).put("permissionMode", "ask");
        long latest = TimeUnit.MINUTES.toNanos(composer ? 90 : 15);
        long[] now = {TimeUnit.MINUTES.toNanos(2)};
        long deadline = now[0] + latest;
        int[] reads = {0};
        List<String> progress = new ArrayList<>();
        AgentViews.eventHook = event -> {
            if (!event.optString("method").equals("item/completed")) return;
            JSONObject params = event.getJSONObject("params");
            if (!params.getString("turnId").equals("budget-turn")) return;
            String item = params.getJSONObject("item").getString("id");
            if (item.equals("mid-budget-progress")) {
                progress.add(item);
                if (cancel) TaskBroker.write(new File(directory, "cancel"), "1");
                else now[0] = deadline;
            } else if (item.equals("deadline-progress") && !cancel) {
                progress.add(item);
                now[0] = deadline + 1;
            }
        };
        try {
            CodexAppServer.run(directory, request, () -> {
                if (++reads[0] == 1) return now[0]; // Actual start time, after the native turn response.
                if (reads[0] == 2) now[0] += TimeUnit.MINUTES.toNanos(composer ? 20 : 14);
                if (reads[0] > 30) throw new AssertionError("Fixed deadline failed to interrupt the turn");
                return now[0];
            });
            JSONObject state = new JSONObject(TaskBroker.read(new File(directory, "state.json")));
            check(state.getString("state").equals(cancel ? "cancelled" : "failed"), "Correct cancellation/timeout terminal state");
            check(state.getString("message").startsWith(cancel ? "Stopped." : "Execution timed out."), "Correct terminal reason");
            check(progress.equals(cancel ? List.of("mid-budget-progress") : List.of("mid-budget-progress", "deadline-progress")),
                    "The task processed progress up to its fixed deadline");
            JSONArray calls = CodexAppServer.shared().call("test/observed", new JSONObject()).getJSONArray("interruptions");
            check(calls.length() == 1 && calls.getJSONObject(0).getString("threadId").equals(THREAD)
                    && calls.getJSONObject(0).getString("turnId").equals("budget-turn"), "Exactly one correctly bound interruption");
        } finally {
            AgentViews.eventHook = null;
            if (CodexAppServer.shared != null) CodexAppServer.shared.close();
            CodexAppServer.shared = null;
            NativeBridge.inbox.clear(); NativeBridge.requests.clear(); NativeBridge.state.clear(); NativeBridge.phonePermissions.clear();
            try (var paths = Files.walk(TaskBroker.ROOT.toPath())) {
                for (java.nio.file.Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    /**
     * A task request without permissionMode (a shortcut or another background task) through CodexAppServer.run: the
     * other phone tools still read full, lan_printer reads no chosen mode, and the turn records the files the
     * request attached once the runtime accepted it.
     */
    private static void backgroundTaskPermissionAndAttachments() throws Exception {
        TaskBroker.ROOT = Files.createTempDirectory("codex-task-attachments-").toFile().getCanonicalFile();
        File stored = new File(TaskBroker.ROOT, "composer-attachments");
        check(stored.mkdirs(), "attachment folder");
        File gcode = new File(stored, java.util.UUID.randomUUID().toString()), photo = new File(stored, java.util.UUID.randomUUID().toString());
        Files.writeString(gcode.toPath(), "G28\n");
        Files.write(photo.toPath(), new byte[]{(byte) 0xff, (byte) 0xd8});
        File directory = new File(new File(TaskBroker.ROOT, "tasks"), "401");
        check(directory.mkdirs(), "task folder");
        JSONObject request = new JSONObject().put("id", "401").put("conversationId", THREAD).put("prompt", "owned:completed")
                .put("attachments", new JSONArray()
                        .put(new JSONObject().put("path", gcode.getPath()).put("name", "benchy.gcode").put("mime", "application/octet-stream"))
                        .put(new JSONObject().put("path", photo.getPath()).put("name", "photo.jpg").put("mime", "image/jpeg")));
        try {
            NativeBridge.setPhonePermission(THREAD, "readOnly");
            CodexAppServer.run(directory, request);
            check(TaskBroker.read(new File(directory, "done")).equals("completed"), "The background task completed");
            check(NativeBridge.phonePermission(THREAD).equals("full"), "Other phone tools keep full access for a request without permissionMode");
            String printerMode = NativeBridge.recordedPhonePermission(THREAD);
            check(printerMode == null && LanPrinterTools.refusal(printerMode, "print").contains("no confirmed permission mode"),
                    "lan_printer finds no chosen permission mode for a request without permissionMode");
            check(NativeBridge.submittedAttachments(THREAD).equals(java.util.Map.of(gcode.getPath(), "benchy.gcode")),
                    "The task's turn records the file it attached, not the picture: " + NativeBridge.submittedAttachments(THREAD));
            check(NativeBridge.submittedAttachments(OTHER).isEmpty(), "Another conversation never sees the file");
        } finally {
            if (CodexAppServer.shared != null) CodexAppServer.shared.close();
            CodexAppServer.shared = null;
            NativeBridge.threadAvailability(THREAD, "archived");
            NativeBridge.inbox.clear(); NativeBridge.requests.clear(); NativeBridge.state.clear(); NativeBridge.phonePermissions.clear();
            try (var paths = Files.walk(TaskBroker.ROOT.toPath())) {
                for (java.nio.file.Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    /** A grant withdrawn while the turn was finishing: the turn completed, yet every record says cancelled. */
    private static void withdrawnEventTaskIsCancelled() throws Exception {
        TaskBroker.ROOT = Files.createTempDirectory("codex-withdrawn-task-").toFile().getCanonicalFile();
        File tasks = new File(TaskBroker.ROOT, "tasks");
        long[] now = {1_800_000_000_000L};
        ProactiveEvents events = new ProactiveEvents(new ProactiveEventBus(new ProactiveEventStore(new File(TaskBroker.ROOT, "events")), () -> now[0], java.time.ZoneId.of("UTC")),
                new ProactiveEventJobs(tasks, id -> {}), () -> now[0]);
        java.lang.reflect.Field shared = ProactiveEvents.class.getDeclaredField("shared");
        shared.setAccessible(true);
        ProactiveEventJobs.Publisher publisher = ProactiveEventJobs.publisher;
        ProactiveEventJobs.publisher = (directory, thread) -> ProactiveEventJobs.write(new File(directory, "ready"), "1");
        shared.set(null, events);
        try {
            JSONObject binding = events.control(new JSONObject().put("action", "set").put("threadId", THREAD).put("authorization", "preauthorized").put("instructions", "owned:completed")
                    .put("cron", new JSONObject().put("expr", "* * * * *").put("timeZone", "UTC"))).getJSONObject("binding");
            now[0] += 60_000;
            check(events.tick() == 1, "The schedule is due");
            File directory = new File(tasks, tasks.list()[0]);
            JSONObject request = new JSONObject(TaskBroker.read(new File(directory, "request.json"))).put("prompt", "owned:completed");
            check(ProactiveEvents.admitShared(request), "Running");
            // Straight on the bus: the cancel marker has not reached the task yet when the turn completes.
            events.bus.authorize(ProactiveEventBus.Caller.user(), binding.getString("id"), "proposal", "", binding.getLong("revision"), null);
            CodexAppServer.run(directory, request);
            JSONObject state = new JSONObject(TaskBroker.read(new File(directory, "state.json")));
            check(TaskBroker.read(new File(directory, "done")).equals("cancelled") && state.getString("state").equals("cancelled"), "The record: " + state);
            now[0] += 1000;
            events.tick();
            check(events.bus.wake(directory.getName()).getString("outcome").equals("cancelled"), "and the bus");
        } finally {
            shared.set(null, null);
            ProactiveEventJobs.publisher = publisher;
            if (CodexAppServer.shared != null) CodexAppServer.shared.close();
            CodexAppServer.shared = null;
            NativeBridge.inbox.clear(); NativeBridge.requests.clear(); NativeBridge.state.clear(); NativeBridge.phonePermissions.clear();
            try (var paths = Files.walk(TaskBroker.ROOT.toPath())) {
                for (java.nio.file.Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    /** An event task never leaves its own permission modes, and a refused call is not a finished task. */
    private static void eventTaskEndsAsItsToolsDid() throws Exception {
        for (String[] run : new String[][]{{"owned:completed", "full", "completed"}, {"owned:completed", "unknown", "completed"}, {"owned:blocked", "full", "needs_user"}}) {
            TaskBroker.ROOT = Files.createTempDirectory("codex-event-task-").toFile().getCanonicalFile();
            File directory = new File(new File(TaskBroker.ROOT, "tasks"), "501");
            check(directory.mkdirs(), "task folder");
            JSONObject request = new JSONObject().put("id", "501").put("conversationId", THREAD).put("prompt", run[0])
                    .put("permissionMode", run[1]).put("eventWake", new JSONObject().put("taskId", "501").put("kind", "wake"));
            try {
                CodexAppServer.run(directory, request);
                check(NativeBridge.phonePermission(THREAD).equals("readOnly"), "An event task asking for " + run[1] + " runs read-only");
                JSONObject state = new JSONObject(TaskBroker.read(new File(directory, "state.json")));
                check(TaskBroker.read(new File(directory, "done")).equals(run[2]) && state.getString("state").equals(run[2]), run[0] + " ends as " + run[2] + ": " + state);
                check(run[2].equals("completed") || EventOutcome.Obstacle.fromMessage(state.getString("message")) == EventOutcome.Obstacle.EVENT_NEEDS_PERMISSION, "with its reason");
            } finally {
                if (CodexAppServer.shared != null) CodexAppServer.shared.close();
                CodexAppServer.shared = null;
                NativeBridge.inbox.clear(); NativeBridge.requests.clear(); NativeBridge.state.clear(); NativeBridge.phonePermissions.clear();
                try (var paths = Files.walk(TaskBroker.ROOT.toPath())) {
                    for (java.nio.file.Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path);
                }
            }
        }
        JSONObject unknown = new JSONObject().put("permissionMode", "unknown");
        rejects("INVALID_PERMISSION_MODE", () -> ProactiveEventJobs.turnPermission(unknown));
    }

    public static void main(String[] args) throws Exception {
        if(args.length>0&&args[0].equals("runtime")){runtime();return;}
        failureDiagnostics();
        ownership("success");ownership("conflict");ownership("reject");
        liveTaskControl("replace");
        liveTaskControl("cancel");
        readingImageHistoryKeepsTheStdioConnection();
        executionBudgetPolicy();
        fixedExecutionBudget(false, false);
        fixedExecutionBudget(false, false, true);
        fixedExecutionBudget(true, false);
        fixedExecutionBudget(true, true);
        backgroundTaskPermissionAndAttachments();
        eventTaskEndsAsItsToolsDid();
        withdrawnEventTaskIsCancelled();
        System.out.println("CodexTaskOwnershipTest: "+checks+" ownership assertions passed");
    }
}

final class TaskBroker {
    static final String HISTORY_UNSYNCED = " History has not fully synchronized. Reopen the conversation to refresh.";
    static final String HARNESS_INCOMPLETE = " Some Harness receipts have not been saved; native execution results are unchanged.";
    static File ROOT=new File(System.getProperty("java.io.tmpdir"),"unused-task-broker");
    static String read(File file) throws IOException {return Files.readString(file.toPath());}
    static void write(File file,String value) throws IOException {
        file.getParentFile().mkdirs();File temporary=new File(file.getPath()+".tmp");
        Files.writeString(temporary.toPath(),value);
        Files.move(temporary.toPath(),file.toPath(),StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
    }
    static void state(File directory,JSONObject request,String state,String message) throws IOException {write(new File(directory,"state.json"),new JSONObject().put("id",request.getString("id")).put("state",state).put("message",message).toString());}
    /** Production also publishes a `subagent` event; the bus is outside this test. */
    static void finish(File directory,String outcome) throws IOException {write(new File(directory,"done"),outcome);}
    static String command(String... command) {throw new AssertionError("Device commands are outside this host test");}
    static void controls() {}
}
