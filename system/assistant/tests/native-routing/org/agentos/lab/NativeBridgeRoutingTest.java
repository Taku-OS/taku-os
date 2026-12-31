package org.agentos.lab;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Exercises actual pending routing and cancellation, without a model, Android UI or network. */
public final class NativeBridgeRoutingTest {
    private static int checks;
    private static final String THREAD="thread-one",TURN="turn-one";
    private static void check(boolean value,String message) { checks++;if(!value)throw new AssertionError(message); }
    private static JSONObject args() throws Exception {
        return new JSONObject().put("title","Confirm actual action").put("summary","Review the actual details")
            .put("confirmLabel","Confirm").put("fields",new JSONArray().put(new JSONObject()
                .put("label","Target").put("value","Verified target").put("style","field")));
    }
    private static JSONObject call(int id,String thread,String turn,String tool,JSONObject args) throws Exception {
        return new JSONObject().put("id",id).put("method","item/tool/call").put("params",new JSONObject()
            .put("threadId",thread).put("turnId",turn).put("namespace","taku_phone").put("tool",tool).put("arguments",args));
    }
    private static void start(String thread,String turn) throws Exception {
        NativeBridge.event(new JSONObject().put("method","turn/started").put("params",new JSONObject()
            .put("threadId",thread).put("turn",new JSONObject().put("id",turn))));
    }
    private static void complete(String thread,String turn) throws Exception {
        NativeBridge.event(new JSONObject().put("method","turn/completed").put("params",new JSONObject()
            .put("threadId",thread).put("turn",new JSONObject().put("id",turn).put("status","interrupted"))));
    }
    private static String key(String thread) throws Exception {
        JSONArray pending=NativeBridge.state(thread).getJSONArray("requests");
        if(pending.length()!=1)throw new AssertionError("Expected exactly one pending call for "+thread);
        return pending.getJSONObject(0).getString("key");
    }
    private static void explicitMemory(CodexAppServer server) throws Exception {
        String thread="explicit-user", turn="save-turn";
        int id=16100;
        start(thread,turn);
        NativeBridge.setPhonePermission(thread,"full");
        JSONObject quote=new JSONObject().put("text","安静的餐厅");
        NativeBridge.request(server,call(id,thread,turn,"memory_remember",quote));
        awaitReply(server,id);
        check(!server.replies.get(id++).optBoolean("success"),"no source in an agent-only turn");

        MemoryChoice.started(thread,turn,"Please remember Friday evening review");
        JSONObject slot=new JSONObject().put("zone","America/Los_Angeles")
                .put("start","2026-12-25T19:00").put("end","2026-12-25T20:00");
        JSONObject args=new JSONObject().put("text","Friday evening review").put("schedule",slot);
        MemoryChoice plan=new MemoryChoice(call(id,thread,turn,"memory_remember",args).getJSONObject("params"),true);
        String preview=plan.card().getJSONObject("arguments").getString("question");
        check(preview.contains("2026-12-25 19:00") && preview.contains("20:00 America/Los_Angeles"),"show normalized schedule");
        slot.put("start","2026-12-25T18:00");
        check(plan.approved(0).getJSONObject("arguments").getJSONObject("schedule").getString("start")
                .equals("2026-12-25T19:00"),"bind the confirmed time");
        check(!plan.approved(1).getJSONObject("arguments").getBoolean("allowUse") && plan.approved(2)==null,
                "schedules respect private and cancel");
        String previous="I have a product review on December 25 from 7 to 8 pm";
        String changed=previous.replace("25","26");
        JSONObject moved=new JSONObject().put("zone","America/Los_Angeles")
                .put("start","2026-12-26T19:00").put("end","2026-12-26T20:00");
        MemoryChoice.started(thread,turn,"Move it to this time. "+changed);
        JSONObject edit=new JSONObject().put("id","m-review").put("revision",1).put("action","edit")
                .put("previous",previous).put("text",changed).put("schedule",moved);
        MemoryChoice change=new MemoryChoice(call(id,thread,turn,"memory_manage",edit).getJSONObject("params"),false);
        JSONObject shown=PhoneAskUser.validate(change.card().getJSONObject("arguments"));
        check(shown.getString("question").contains("2026-12-26 19:00–20:00 America/Los_Angeles")
                && shown.getString("summary").contains(previous) && shown.getString("summary").contains(changed),
                "rescheduling shows both complete quotes and normalized time");
        check(change.approved(0).getJSONObject("arguments").getJSONObject("schedule").similar(moved)
                && change.approved(1)==null,"reschedule binds the displayed time or cancels");
        String longPlan="I have a quarterly product strategy review on December 26 from 7 to 8 pm";
        MemoryChoice.started(thread,turn,"Remember "+longPlan);
        JSONObject savePlan=new JSONObject().put("text",longPlan).put("schedule",moved);
        MemoryChoice longer=new MemoryChoice(call(id,thread,turn,"memory_remember",savePlan).getJSONObject("params"),true);
        check(PhoneAskUser.validate(longer.card().getJSONObject("arguments")).getString("summary").contains(longPlan),
                "long quote is displayed unabridged on the save card");

        MemoryChoice.started(thread,turn,"记住，我喜欢安静的餐厅");
        NativeBridge.request(server,call(id,thread,turn,"memory_remember",new JSONObject().put("text"," invented ")));
        check(!server.replies.get(id++).optBoolean("success"),"invented quote rejected");
        NativeBridge.setPhonePermission(thread,"readOnly");
        NativeBridge.request(server,call(id,thread,turn,"memory_remember",quote));
        check(!server.replies.get(id++).optBoolean("success"),"no save in read-only mode");
        NativeBridge.setPhonePermission(thread,"full");

        NativeBridge.request(server,call(id,thread,turn,"memory_remember",quote));
        awaitReply(server,id);
        JSONObject direct=new JSONObject(server.replies.get(id++).getString("text"));
        check(direct.getBoolean("allowUse") && direct.getString("quote").equals("安静的餐厅")
                && NativeBridge.state(thread).getJSONArray("requests").length()==0,"full mode binds the user quote directly");
        NativeBridge.setPhonePermission(thread,"ask");
        var verifier=NativeBridge.uiVoucherVerifier;
        try {
            NativeBridge.uiVoucherVerifier=(key,t,v,decision,proof)->t.equals(thread)&&v.equals(turn)&&proof.equals(decision);
            for (int option : new int[]{0,1,2}) {
                NativeBridge.request(server,call(id,thread,turn,"memory_remember",quote));
                String key=key(thread);
                JSONObject params=NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params");
                check(params.getJSONObject("arguments").getJSONArray("options").length()==3
                        && !params.toString().contains("我喜欢"),"only reviewed quote displayed");
                check(!NativeBridge.pendingPhoneQuestions().toString().contains("安静的餐厅"),"no personal memory overlays");
                JSONObject payload=new JSONObject().put("optionIndex",option);
                if(option!=2){
                    rejectPayload(key,payload);
                    try {
                        NativeBridge.respond(key,payload,"memory:"+(1-option));
                        throw new AssertionError("wrong choice voucher");
                    } catch(IOException expected) { check(expected.getMessage().equals("UI_CONFIRMATION_REQUIRED"),"proof binds the choice"); }
                }
                NativeBridge.respond(key,payload,"memory:"+option);
                awaitReply(server,id);awaitCleanup();
                String result=server.replies.get(id++).getString("text");
                JSONObject write=new JSONObject(result);
                if(option==2)check(write.optBoolean("cancelled")&&!write.has("allowUse"),"no dispatch after cancellation");
                else check(write.getBoolean("allowUse")== (option==0) && write.getString("quote").equals("安静的餐厅")
                        && write.getString("text").equals("记住，我喜欢安静的餐厅"),"correct consent and broker-owned source dispatched");
                rejectPayload(key,payload);
            }
            NativeBridge.request(server,call(id,thread,turn,"memory_remember",quote));
            String stale=key(thread);
            MemoryChoice.steered(thread,turn,"我改主意了");
            NativeBridge.respond(stale,new JSONObject().put("optionIndex",0),"memory:0");
            check(!server.replies.get(id++).optBoolean("success"),"a steer invalidates a stale choice");
            JSONObject manage=new JSONObject().put("id","m-test").put("revision",1).put("previous","安静的餐厅").put("action","stop");
            NativeBridge.request(server,call(id,thread,turn,"memory_manage",manage));
            NativeBridge.respond(key(thread),new JSONObject().put("optionIndex",0),"memory:0");
            awaitReply(server,id);awaitCleanup();
            check(!new JSONObject(server.replies.get(id).getString("text")).getBoolean("allowUse"),"confirmed stop sharing");
        } finally {
            NativeBridge.uiVoucherVerifier=verifier;
            complete(thread,turn);
            MemoryChoice.clear();
            NativeBridge.closed();
            server.replies.clear();PhoneNativeTools.executions.set(0);
        }
    }
    private static void spotifyPermissions(CodexAppServer server) throws Exception {
        String thread="spotify-thread", turn="spotify-turn", tool="taku_phone__spotify";
        int id=9700, initial=PhoneNativeTools.executions.get();
        var screens=DedicatedScreensOnDevice.shared();
        JSONObject handoff=new JSONObject().put("returnTo","Spotify results");
        start(thread,turn);
        NativeBridge.setPhonePermission(thread,"readOnly");
        NativeBridge.request(server,call(id,thread,turn,"media_playback",new JSONObject().put("packageName","com.spotify.music")));
        awaitReply(server,id);awaitCleanup();
        check(server.replies.get(id++).getBoolean("success"),"state read needs no action card");
        for (JSONObject action : new JSONObject[]{
                new JSONObject().put("action","local_control").put("command","play"),
                new JSONObject().put("action","local_control").put("command","pause"),
                new JSONObject().put("action","local_play_search").put("query","lo-fi beats").put("focus","playlist")}) {
            int before=PhoneNativeTools.executions.get();
            NativeBridge.setPhonePermission(thread,"readOnly");
            NativeBridge.request(server,call(id,thread,turn,tool,action));awaitReply(server,id);
            check(!server.replies.get(id++).getBoolean("success") && PhoneNativeTools.executions.get()==before,"read-only rejects before approval");
            for (String mode : new String[]{"ask","full"}) {
                NativeBridge.setPhonePermission(thread,mode);
                for (String decision : new String[]{"modify","cancel","confirm"}) {
                    NativeBridge.request(server,call(id,thread,turn,tool,action));
                    String key=key(thread);
                    JSONObject pending=NativeBridge.requests.get(key);
                    check(pending.getString("method").equals("phone/confirmAction") && !server.replies.containsKey(id),"confirmation required");
                    JSONArray fields=pending.getJSONObject("params").getJSONObject("arguments").getJSONArray("fields");
                    check(fields.length()==action.length(),"complete action displayed");
                    for (int i=0;i<fields.length();i++) {
                        JSONObject field=fields.getJSONObject(i);
                        check(field.getString("value").equals(action.getString(field.getString("label"))),"exact field value");
                    }
                    screens.handedOver=handoff;
                    NativeBridge.respond(key,new JSONObject().put("decision",decision));awaitReply(server,id);awaitCleanup();
                    JSONObject receipt=new JSONObject(server.replies.get(id++).getString("text"));
                    check(receipt.getJSONObject("handedOver").similar(handoff)&&screens.handedOver==null,
                            "Spotify returns the consumed hand-off on "+decision);
                    if(!decision.equals("confirm"))
                        check("SPOTIFY_CONFIRMATION_DECLINED".equals(receipt.getString("code")),
                                "Spotify decline preserves its structured failure with hand-off");
                    if (decision.equals("confirm")) before++;
                    check(PhoneNativeTools.executions.get()==before,"only an accepted card dispatches once");
                    rejectReply(key,"confirm");
                }
            }
            NativeBridge.request(server,call(id,thread,turn,tool,action));String key=key(thread);
            NativeBridge.setPhonePermission(thread,"readOnly");
            screens.handedOver=handoff;
            NativeBridge.respond(key,new JSONObject().put("decision","confirm"));awaitReply(server,id);
            JSONObject blocked=new JSONObject(server.replies.get(id++).getString("text"));
            check("SPOTIFY_READ_ONLY".equals(blocked.getString("code"))
                            &&blocked.getJSONObject("handedOver").similar(handoff),
                    "A blocked confirmation returns the hand-off");
            check(PhoneNativeTools.executions.get()==before,"permission downgrade blocks pending dispatch");
        }
        NativeBridge.setPhonePermission(thread,"full");
        NativeBridge.request(server,call(id,thread,turn,tool,new JSONObject().put("action","local_control").put("command","play").put("approved",true)));
        awaitReply(server,id);
        check(!server.replies.get(id).getBoolean("success") && !NativeBridge.hasPhoneQuestion(thread),"no model-supplied approval");
        complete(thread,turn);awaitCleanup();PhoneNativeTools.executions.set(initial);
    }

    private static List<String> pictures(JSONObject params) throws IOException {
        return NativeBridge.media(params).pictures().stream().map(GeneratedFiles.Submitted::path).toList();
    }
    private static void steerPicture(String thread, String turn, int id, String path, boolean userWords, boolean accepted) throws Exception {
        JSONObject steer = new JSONObject().put("threadId",thread).put("expectedTurnId",turn)
                .put("input",new JSONArray().put(new JSONObject().put("type","localImage").put("path",path)));
        NativeBridge.Call call = new NativeBridge.Call("turn/steer", steer);
        if (userWords) call.fromUser(null);
        NativeBridge.calls.put(id,call);
        NativeBridge.complete(new JSONObject().put("id",id).put(accepted ? "result" : "error", new JSONObject()));
    }
    private static void turnImages(CodexAppServer server) throws Exception {
        String thread = "images", turn = "capture";
        JSONObject params = call(0, thread, turn, "crop_subject_image", new JSONObject()).getJSONObject("params");
        String screen = "/data/local/agentos/runtime/tasks/123/context.png";
        NativeBridge.imagesSubmitted(thread, turn, NativeBridge.pictures(new JSONArray().put(new JSONObject().put("type","localImage").put("path",screen))));
        start(thread, turn);
        check(pictures(params).equals(List.of(screen)), "Bound before turn started");
        steerPicture(thread, turn, 6010, "attached", false, true);
        check(pictures(params).equals(List.of(screen)), "A steer that is not the user's words keeps the pictures");
        steerPicture(thread, turn, 6011, "attached", true, false);
        check(pictures(params).equals(List.of(screen)), "A refused steer keeps the pictures");
        steerPicture(thread, turn, 6012, "attached", true, true);
        check(pictures(params).equals(List.of("attached")), "An accepted steer from the user replaces the pictures");

        // A crop waiting for approval keeps the picture it named; a later steer cannot swap it.
        int id = 6020;
        NativeBridge.setPhonePermission(thread,"ask");
        NativeBridge.request(server, call(++id, thread, turn, "crop_subject_image", new JSONObject()));
        check(!server.replies.containsKey(id), "Saving a crop requires approval in ask mode");
        steerPicture(thread, turn, 6013, "replacement", true, true);
        NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
        awaitReply(server,id);
        check(server.replies.get(id).getBoolean("success") && server.replies.get(id).getString("text").equals("[attached]"),
                "The approved crop reads the picture bound when it was requested: " + server.replies.get(id));
        awaitCleanup();

        NativeBridge.setPhonePermission(thread,"readOnly");
        NativeBridge.request(server, call(++id, thread, turn, "crop_subject_image", new JSONObject()));
        check(!server.replies.get(id).getBoolean("success"), "crop_subject_image blocked in read-only mode");
        NativeBridge.setPhonePermission(thread,"ask");
        NativeBridge.request(server, call(++id, thread, turn, "crop_subject_image", new JSONObject()));
        check(!server.replies.containsKey(id), "Saving a crop requires approval in ask mode");
        NativeBridge.setPhonePermission(thread,"readOnly");
        NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
        awaitReply(server,id);
        check(!server.replies.get(id).getBoolean("success"), "An old approval cannot override a downgrade");
        awaitCleanup();
        complete(thread, turn);
        try { NativeBridge.media(params); throw new AssertionError("Completed turn retained its images"); }
        catch (IOException expected) { check("TURN_NOT_ACTIVE".equals(expected.getMessage()),"Images released"); }
    }
    // An ACP runtime's steer records the user's pictures through the same entry as Codex.
    private static void acpTurnImages() throws Exception {
        String thread = "acp-images", turn = "acp-capture";
        RuntimeManager.acpThreads.add(thread);
        try {
            start(thread, turn);
            JSONObject params = call(0, thread, turn, "crop_subject_image", new JSONObject()).getJSONObject("params");
            check(pictures(params).isEmpty(), "An ACP turn starts with the pictures it was given");
            NativeBridge.Call steer = new NativeBridge.Call("turn/steer", new JSONObject().put("threadId",thread).put("expectedTurnId",turn)
                    .put("input",new JSONArray().put(new JSONObject().put("type","localImage").put("path","acp-attached"))));
            steer.fromUser(null);
            check(NativeBridge.enqueue(steer), "ACP steer dispatched");
            steer.result.get(5, TimeUnit.SECONDS);
            check(pictures(params).equals(List.of("acp-attached")), "An accepted ACP steer from the user records its pictures");
            complete(thread, turn);
        } finally { RuntimeManager.acpThreads.remove(thread); }
    }
    // A turn's hold on its subject crops ends when the turn completes, stops or the runtime closes.
    private static void cropHolders() throws Exception {
        String thread = "crop-holders";
        start(thread, "completed");
        java.util.function.BooleanSupplier completed = NativeBridge.turnHolder(call(0, thread, "completed", "crop_subject_image", new JSONObject()).getJSONObject("params"));
        check(completed.getAsBoolean(), "An active turn holds its crops");
        complete(thread, "completed");
        check(!completed.getAsBoolean(), "A completed turn's hold ends");
        start(thread, "completed");
        check(!completed.getAsBoolean(), "The same turn id started again is a new holder");
        complete(thread, "completed");
        start(thread, "stopped");
        java.util.function.BooleanSupplier stopped = NativeBridge.turnHolder(call(0, thread, "stopped", "crop_subject_image", new JSONObject()).getJSONObject("params"));
        check(stopped.getAsBoolean(), "A second turn holds its crops");
        NativeBridge.stopPhoneTurn(thread, "stopped");
        check(!stopped.getAsBoolean(), "A stopped turn's hold ends");
        complete(thread, "stopped");
        start(thread, "closed");
        java.util.function.BooleanSupplier closed = NativeBridge.turnHolder(call(0, thread, "closed", "crop_subject_image", new JSONObject()).getJSONObject("params"));
        check(closed.getAsBoolean(), "A third turn holds its crops");
        NativeBridge.closed();
        check(!closed.getAsBoolean(), "Closing the runtime ends every hold");
        check(!NativeBridge.turnHolder(call(0, thread, "never", "crop_subject_image", new JSONObject()).getJSONObject("params")).getAsBoolean(),
                "A turn that never started holds nothing");
    }
    private static void steerRejectionClassification() throws Exception {
        String[] methods={"turn/steer","turn/steer","turn/start","turn/steer"};
        int[] codes={-32600,-32603,-32600,-32600};
        String[] messages={"no active turn to steer","no active turn to steer","no active turn to steer","socket lost"};
        for(int i=0;i<methods.length;i++) {
            int id=9000+i;NativeBridge.Call call=new NativeBridge.Call(methods[i],new JSONObject());
            NativeBridge.calls.put(id,call);
            NativeBridge.complete(new JSONObject().put("id",id).put("error",new JSONObject().put("code",codes[i]).put("message",messages[i])));
            try {call.result.get();throw new AssertionError("Expected RPC failure");}
            catch(java.util.concurrent.ExecutionException error) {
                check((error.getCause() instanceof NativeBridge.SteerNotSubmitted)==(i==0),"Only exact native no-active-turn rejection permits fallback");
            }
        }
    }
    private static void rejectReply(String key,String decision) throws Exception {
        rejectPayload(key,new JSONObject().put("decision",decision));
    }
    private static void rejectPayload(String key,JSONObject response) throws Exception {
        try { NativeBridge.respond(key,response); }
        catch(Exception expected){checks++;return;}throw new AssertionError("Accepted invalid or expired reply");
    }
    private static void awaitCleanup() throws Exception {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
        while(System.nanoTime()<end) {
            try(CleanupWork.Held bridgeHeld=NativeBridge.lock()) { if(NativeBridge.phoneWorkers.isEmpty())return; }
            Thread.sleep(5);
        }
        throw new AssertionError("Worker registration leaked");
    }
    private static void awaitReply(CodexAppServer server,int id) throws Exception {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
        while(!server.replies.containsKey(id) && System.nanoTime()<end)Thread.sleep(5);
        check(server.replies.containsKey(id),"Expected reply for "+id);
    }
    private static void archivedSessions()throws Exception {
        for(String method:new String[]{"thread/archive","thread/delete"}){
            AgentViews.threads.put("screen-thread",new JSONObject());
            NativeBridge.observe(method,new JSONObject().put("threadId","screen-thread"),new JSONObject());
            check(AgentViews.threads.containsKey("screen-thread"),"Raw "+method+" observation cannot impersonate durable completion");
        }
        check(DedicatedScreensOnDevice.shared().gone.isEmpty(),
            "Only the durable removal worker may perform family cleanup");
        AgentViews.threads.clear();
    }
    private static void workspaceAdmissionRouting(CodexAppServer server)throws Exception {
        String thread="workspace-thread";DedicatedScreens registry=DedicatedScreensOnDevice.shared();
        NativeBridge.Call queued=new NativeBridge.Call("turn/start",new JSONObject().put("threadId",thread));
        check(NativeBridge.enqueue(queued)&&NativeBridge.workspaceRuntime(thread).getInt("pendingExecutions")==1,"queued execution is visible to workspace stop proof");
        registry.revision++;registry.resumeRequired=true;
        NativeBridge.tick();
        check(queued.result.isCompletedExceptionally()&&NativeBridge.workspaceRuntime(thread).getInt("pendingExecutions")==0,"dispatch rejects an old queued grant even when owner is agent again");
        NativeBridge.Call sent=new NativeBridge.Call("turn/start",new JSONObject().put("threadId",thread));NativeBridge.enqueue(sent);NativeBridge.tick();
        int id=sent.admission.requestId;NativeBridge.admissions.response(id,true);NativeBridge.complete(new JSONObject().put("id",id).put("result",new JSONObject()));
        check(NativeBridge.workspaceRuntime(thread).getInt("pendingExecutions")==1,"response before turn event remains unresolved in actual runtime snapshot");
        registry.revision++;registry.resumeRequired=true;
        start(thread,"late-start");
        NativeBridge.request(server,call(991,thread,"late-start","tap",new JSONObject()));
        check(!server.replies.get(991).getBoolean("success")&&registry.resumeRequired,"late turn event cannot reactivate managed phone input or clear resume state");
        complete(thread,"late-start");
        NativeBridge.Call fresh=new NativeBridge.Call("turn/start",new JSONObject().put("threadId",thread));NativeBridge.enqueue(fresh);NativeBridge.tick();
        start(thread,"fresh-start");
        check(!registry.resumeRequired&&NativeBridge.workspaceRuntime(thread).getInt("pendingExecutions")==1,"fresh started event clears resume state while preserving outstanding reply proof");
        id=fresh.admission.requestId;NativeBridge.admissions.response(id,true);NativeBridge.complete(new JSONObject().put("id",id).put("result",new JSONObject()));
        check(NativeBridge.workspaceRuntime(thread).getInt("pendingExecutions")==0,"fresh start fully drains after both native acknowledgments");
        NativeBridge.closed();NativeBridge.inbox.clear();server.replies.clear();registry.resumeRequired=false;
    }
    /** F3: a closed sub-agent woken again is refused, and its parent is told why if its turn runs. */
    private static void closedSubAgentWoken() throws Exception {
        DedicatedScreens registry = DedicatedScreensOnDevice.shared();
        String parent = "a1000000-0000-4000-8000-000000000001", sub = "a1000000-0000-4000-8000-000000000002";
        DedicatedScreensOnDevice.shared().closed.put(sub, new DedicatedScreens.ParentNote(parent, "it stopped"));
        start(parent, "parent-turn");
        NativeBridge.inbox.clear();
        registry.resumeRequired = true;
        start(sub, "woken-turn");
        registry.resumeRequired = false;
        java.util.List<NativeBridge.Call> sent = new java.util.ArrayList<>(NativeBridge.inbox);
        check(sent.size() == 2
                && sent.get(0).method.equals("turn/interrupt") && sent.get(0).params.getString("threadId").equals(sub)
                && sent.get(0).params.getString("turnId").equals("woken-turn"),
                "F3: the woken turn is interrupted: " + sent.size());
        JSONObject steer = sent.get(1).params;
        check(sent.get(1).method.equals("turn/steer") && steer.getString("threadId").equals(parent)
                && steer.getString("expectedTurnId").equals("parent-turn")
                && steer.getJSONArray("input").getJSONObject(0).getString("text").equals("it stopped"),
                "F3: into the parent's running turn goes why: " + steer);

        complete(parent, "parent-turn");
        NativeBridge.inbox.clear();
        registry.resumeRequired = true;
        start(sub, "woken-again");
        registry.resumeRequired = false;
        check(NativeBridge.inbox.size() == 1 && NativeBridge.inbox.peek().method.equals("turn/interrupt"),
                "F3: a parent not running is not woken to be told");

        DedicatedScreensOnDevice.shared().closed.clear();
        start(parent, "parent-turn-2");
        NativeBridge.inbox.clear();
        registry.resumeRequired = true;
        start(sub, "taken-over-turn");
        registry.resumeRequired = false;
        check(NativeBridge.inbox.size() == 1 && NativeBridge.inbox.peek().method.equals("turn/interrupt"),
                "a turn refused for another reason tells nobody");
        NativeBridge.closed();NativeBridge.inbox.clear();
    }
    private static void memoryEventRouting()throws Exception {
        String thread="memory-event-thread",turn="memory-event-turn";
        JSONObject usage=new JSONObject().put("total",new JSONObject().put("totalTokens",42));
        JSONObject[] events={
            new JSONObject().put("method","turn/started").put("params",new JSONObject().put("threadId",thread).put("turn",new JSONObject().put("id",turn))),
            new JSONObject().put("method","item/agentMessage/delta").put("params",new JSONObject().put("threadId",thread).put("turnId",turn).put("itemId","item-one").put("delta","原始 delta\n")),
            new JSONObject().put("method","item/completed").put("params",new JSONObject().put("threadId",thread).put("turnId",turn).put("item",new JSONObject().put("id","item-one").put("type","agentMessage").put("text","完整正文\n"))),
            new JSONObject().put("method","thread/tokenUsage/updated").put("params",new JSONObject().put("threadId",thread).put("tokenUsage",usage)),
            new JSONObject().put("method","turn/completed").put("params",new JSONObject().put("threadId",thread).put("turn",new JSONObject().put("id",turn).put("status","completed")))
        };
        MemoryGen.events.clear();
        for(int i=0;i<events.length;i++) {
            NativeBridge.event(events[i]);
            check(MemoryGen.events.size()==i+1 && MemoryGen.events.get(i).similar(events[i]),
                "Memory observer receives each original event once and in order: "+events[i].getString("method"));
            if(i==0)check(turn.equals(NativeBridge.state(thread).optString("activeTurnId")),
                "Memory forwarding does not consume the native turn-start event");
        }
        JSONObject state=NativeBridge.state(thread);
        check(state.getJSONObject("usage").similar(usage),"Memory forwarding preserves native token usage");
        check(!state.has("activeTurnId") && state.getJSONObject("completedTurn").getString("status").equals("completed"),
            "Memory forwarding preserves native terminal-state cleanup");
        check(DedicatedScreensOnDevice.shared().turnsEnded.equals(java.util.List.of(thread)),
            "turn/completed hands the thread's dedicated screen back exactly once");
        check(DedicatedScreensOnDevice.shared().nativeCompletions.contains(thread + " " + turn + " true"),
            "only successful native completion permits an opt-in presentation hold");
        for (String terminal : new String[]{"failed", "interrupted"}) {
            start(thread, turn + terminal);
            NativeBridge.event(new JSONObject().put("method", "turn/completed").put("params", new JSONObject()
                .put("threadId", thread).put("turn", new JSONObject().put("id", turn + terminal).put("status", terminal))));
            check(DedicatedScreensOnDevice.shared().nativeCompletions.contains(thread + " " + turn + terminal + " false"),
                terminal + " completion must release rather than retain presentation");
        }
        NativeBridge.closed();MemoryGen.events.clear();
    }
    private static void policyChangeNotices(CodexAppServer server) throws Exception {
        int id = 600;
        for (String thread : new String[]{"policy-main", "policy-sub-agent"}) {
            String turn = thread + "-turn";
            start(thread, turn);
            var first = NativeBridge.phonePolicyChanged(thread);
            var second = NativeBridge.phonePolicyChanged(thread);
            int before = PhoneNativeTools.executions.get(), tap = id++, ask = id++;
            NativeBridge.request(server, call(tap, thread, turn, "tap", new JSONObject()));
            NativeBridge.request(server, call(ask, thread, turn, "ask_user", new JSONObject()));
            check(!server.replies.containsKey(tap) && !NativeBridge.hasPhoneQuestion(thread),
                    "Spec 2: pending cleanup waits off the pump and does not show the requested card");
            first.complete("A released; reevaluate");
            second.complete("B cleanup failed; reevaluate");
            awaitReply(server, tap); awaitReply(server, ask); awaitCleanup();
            check(server.replies.get(tap).getString("text").contains("A released")
                            && server.replies.get(tap).getString("text").contains("B cleanup failed")
                            && server.replies.get(ask).getString("text").contains("reevaluate"),
                    "Spec 2: main and child receive actual outcomes through their own tool replies");
            check(PhoneNativeTools.executions.get() == before
                            && !server.replies.get(tap).getBoolean("success")
                            && !server.replies.get(ask).getBoolean("success")
                            && NativeBridge.workspaceRuntime(thread).getString("activeTurnId").equals(turn),
                    "Spec 2: notice calls do not execute their operations or stop the turn");
            int retry = id++;
            NativeBridge.request(server, call(retry, thread, turn, "tap", new JSONObject()));
            awaitReply(server, retry); awaitCleanup();
            check(server.replies.get(retry).getString("text").equals("executed")
                            && PhoneNativeTools.executions.get() == before + 1,
                    "Spec 2: the reevaluated next operation runs normally");
            var late = NativeBridge.phonePolicyChanged(thread);
            complete(thread, turn);
            start(thread, "next-turn");
            late.complete("old turn only");
            int next = id++;
            NativeBridge.request(server, call(next, thread, "next-turn", "tap", new JSONObject()));
            awaitReply(server, next); awaitCleanup();
            check(server.replies.get(next).getString("text").equals("executed"),
                    "Spec 2: an old permission change never reaches a new turn");
        }
        start("policy-delivery", "turn");
        NativeBridge.phonePolicyChanged("policy-delivery").complete("reevaluate before retrying");
        server.failBeforeReply = 650;
        NativeBridge.request(server, call(650, "policy-delivery", "turn", "tap", new JSONObject()));
        awaitCleanup(); server.failBeforeReply = null;
        NativeBridge.request(server, call(651, "policy-delivery", "turn", "tap", new JSONObject()));
        awaitReply(server, 651); awaitCleanup();
        check(server.replies.get(651).getString("text").contains("reevaluate"),
                "Spec 2: failed notice delivery cannot clear the reevaluation barrier");
        NativeBridge.phonePolicyChanged("policy-delivery");
        NativeBridge.stopPhoneTurn("policy-delivery", "turn");
        check(NativeBridge.phonePolicyChanges.isEmpty(), "Spec 2: stopping clears unconsumed notices");
        NativeBridge.closed(); server.replies.clear(); PhoneNativeTools.executions.set(0);
    }

    private static void pendingQuestionsAcrossSessions(CodexAppServer server) throws Exception {
        String parent = "question-parent", child = "question-child", turn = "question-turn";
        start(parent, turn);
        start(child, turn);
        JSONObject question = new JSONObject().put("question", "Model or version?")
                .put("options", new JSONArray().put("Model").put("Version"));
        NativeBridge.request(server, call(801, parent, turn, "ask_user", question));
        NativeBridge.request(server, call(802, child, turn, "confirm_action", args()));
        String parentKey = key(parent), childKey = key(child);
        JSONArray shown = NativeBridge.pendingPhoneQuestions().getJSONArray("requests");
        check(shown.length() == 2 && shown.getJSONObject(0).getString("key").equals(parentKey)
                && shown.getJSONObject(1).getString("key").equals(childKey),
                "System cards see both sessions in publication order");
        shown.getJSONObject(0).getJSONObject("params").getJSONObject("arguments").put("question", "Changed");
        check(NativeBridge.state(parent).getJSONArray("requests").getJSONObject(0)
                .getJSONObject("params").getJSONObject("arguments").getString("question").equals("Model or version?"),
                "Reading the cards leaves the original question intact");

        NativeBridge.respond(parentKey, new JSONObject().put("optionIndex", 0));
        shown = NativeBridge.pendingPhoneQuestions().getJSONArray("requests");
        check(shown.length() == 1 && shown.getJSONObject(0).getString("key").equals(childKey)
                && server.replies.get(801).getBoolean("success") && !server.replies.containsKey(802),
                "Answering the parent withdraws only its card");
        NativeBridge.stopPhoneTurn(child, turn);
        check(NativeBridge.pendingPhoneQuestions().getJSONArray("requests").length() == 0,
                "Cancelled child questions are withdrawn");
        complete(parent, turn);
        complete(child, turn);
    }

    private static void rideHandoffSealsLaterCalls(CodexAppServer server) throws Exception {
        String thread = "ride-thread", turn = "ride-turn";
        start(thread, turn);
        JSONObject params = call(1200, thread, turn, "handoff_for_review", new JSONObject()).getJSONObject("params");
        check(NativeBridge.phoneTurnActive(params), "The ride handoff starts from the active turn");
        NativeBridge.sealReviewInputs(params);
        check(!NativeBridge.phoneTurnActive(params)
                        && turn.equals(NativeBridge.state(thread).getString("activeTurnId")),
                "Handoff stops new phone calls while the existing model turn can still finish");
        NativeBridge.request(server, call(1201, thread, turn, "tap", new JSONObject()));
        NativeBridge.request(server, call(1202, thread, turn, "confirm_action", args()));
        check(!server.replies.get(1201).getBoolean("success") && !server.replies.get(1202).getBoolean("success"),
                "A handed-off turn cannot tap or ask for another confirmation");
        complete(thread, turn);
    }

    private static void completionTurnScope(CodexAppServer server) throws Exception {
        String thread = "completion-scope";
        DedicatedScreens registry = DedicatedScreensOnDevice.shared();
        registry.nativeCompletions.clear();
        start(thread, "old");
        start(thread, "current");
        NativeBridge.request(server, call(850, thread, "current", "confirm_action", args()));
        complete(thread, "old");
        check(NativeBridge.state(thread).getString("activeTurnId").equals("current")
                        && NativeBridge.state(thread).getJSONArray("requests").length() == 1
                        && registry.nativeCompletions.isEmpty(),
                "A stale completion preserves the newer turn, its card, and its workspace");
        NativeBridge.event(new JSONObject().put("method", "turn/completed").put("params", new JSONObject()
                .put("threadId", thread).put("turn", new JSONObject().put("id", "current").put("status", "completed"))));
        check(registry.nativeCompletions.equals(java.util.List.of(thread + " current true"))
                        && !NativeBridge.state(thread).has("activeTurnId")
                        && NativeBridge.state(thread).getJSONArray("requests").length() == 0,
                "Successful completion passes the exact turn and success to the ledger");
        complete(thread, "current");
        check(registry.nativeCompletions.size() == 1, "Duplicate completion cannot release a retained workspace");
        // Code review: a completion whose turn/started was never seen (state rebuilt after a
        // reconnect) still reaches the ledger and records its result.
        NativeBridge.event(new JSONObject().put("method", "turn/completed").put("params", new JSONObject()
                .put("threadId", thread).put("turn", new JSONObject().put("id", "unseen").put("status", "failed")
                        .put("error", new JSONObject().put("message", "lost start")))));
        check(registry.nativeCompletions.size() == 2 && registry.nativeCompletions.get(1).equals(thread + " unseen false")
                        && NativeBridge.state(thread).getJSONObject("completedTurn").getString("id").equals("unseen")
                        && NativeBridge.state(thread).has("error"),
                "A completion with no recorded turn still ends the screen's turn and records its result");
        for (String status : new String[]{"failed", "interrupted", "completed"}) {
            start(thread, status);
            if (status.equals("completed")) NativeBridge.stopPhoneTurn(thread, status);
            NativeBridge.event(new JSONObject().put("method", "turn/completed").put("params", new JSONObject()
                    .put("threadId", thread).put("turn", new JSONObject().put("id", status).put("status", status))));
            check(registry.nativeCompletions.get(registry.nativeCompletions.size() - 1)
                            .equals(thread + " " + status + " false"),
                    "Failed, interrupted, and explicitly stopped turns never request retention");
        }
        NativeBridge.closed(); server.replies.clear();
    }

    private static void contentBudgetPermissions(CodexAppServer server) throws Exception {
        String thread="content-budget-thread",turn="content-budget-turn";start(thread,turn);
        int id=15600,before=PhoneNativeTools.executions.get();
        String pkg="com.google.android.youtube";
        NativeBridge.setPhonePermission(thread,"readOnly");
        for(String tool:new String[]{"content_wellbeing","app_usage","activity_history","content_assess"}) {
            JSONObject args=switch(tool){
                case "activity_history"->new JSONObject().put("preset","today");
                case "app_usage"->new JSONObject().put("packageName",pkg).put("from",1).put("to",2);
                case "content_assess"->new JSONObject().put("action","entities").put("input",new JSONObject()
                    .put("packageName","com.instagram.android").put("entities",new JSONArray()));
                default->new JSONObject().put("action","evaluate").put("packageName",pkg);
            };
            int request=id++;NativeBridge.request(server,call(request,thread,turn,"taku_phone."+tool,args));
            awaitReply(server,request);check(server.replies.get(request).getBoolean("success"),"observation allowed "+tool);
        }
        int deniedVisit=id++;
        JSONObject erase=new JSONObject().put("action","delete").put("all",true).put("confirm",true);
        NativeBridge.request(server,call(deniedVisit,thread,turn,"taku_phone.location_history",erase));
        check(!server.replies.get(deniedVisit).getBoolean("success"),"read-only cannot delete visits");
        NativeBridge.setPhonePermission(thread,"full");
        int approval=id++;
        NativeBridge.request(server,call(approval,thread,turn,"taku_phone.location_history",erase));
        check(!server.replies.containsKey(approval),"full access cannot silently erase history");
        NativeBridge.respond(key(thread),new JSONObject().put("decision","decline"));
        awaitReply(server,approval);
        check(!server.replies.get(approval).getBoolean("success"),"decline deletes nothing");
        NativeBridge.setPhonePermission(thread,"readOnly");
        int fetch=id++;
        NativeBridge.request(server,call(fetch,thread,turn,"taku_phone.fetch_card_image",cardImage()));
        check(!server.replies.get(fetch).getBoolean("success"),"An app usage observation cannot be followed by a read-only fetch");
        for(String action:new String[]{"set_budget","clear_budget"}) {
            JSONObject args=new JSONObject().put("packageName",pkg).put("action",action).put("confirmed",true);
            if(action.equals("set_budget"))args.put("dailyLimitMinutes",30);
            NativeBridge.setPhonePermission(thread,"readOnly");
            int blocked=id++;
            NativeBridge.request(server,call(blocked,thread,turn,"taku_phone.content_wellbeing",args));
            check(!server.replies.get(blocked).getBoolean("success"),"readOnly budget mutation rejected "+action);
            NativeBridge.setPhonePermission(thread,"full");
            int request=id++;
            NativeBridge.request(server,call(request,thread,turn,"taku_phone.content_wellbeing",args));
            check(!server.replies.containsKey(request),"model confirmed flag cannot bypass full-mode confirmation");
            String reason=NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params").getString("reason");
            check(reason.contains(pkg)&&reason.contains(action.equals("set_budget")?"30 minutes":"Remove"),"approval describes this change");
            NativeBridge.respond(key(thread),new JSONObject().put("decision","decline"));awaitReply(server,request);
            check(!server.replies.get(request).getBoolean("success"),"declined budget change never executes");
        }
        JSONObject switched=call(id,thread,turn,"taku_phone.content_wellbeing",new JSONObject().put("action","clear_budget").put("packageName",pkg));
        switched.getJSONObject("params").put("_budgetUser",10);
        NativeBridge.request(server,switched);
        try {
            PhoneAppCatalog.user=10;
            NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
            awaitReply(server,id);
            check(!server.replies.get(id).getBoolean("success") && server.replies.get(id).getString("text").equals("ANDROID_USER_CHANGED"),
                    "a pending approval cannot cross Android users");
        } finally { PhoneAppCatalog.user=0; }
        awaitCleanup();check(PhoneNativeTools.executions.get()==before+4,"only reads executed");
        NativeBridge.setPhonePermission(thread,"ask");
        int accepted=++id;
        NativeBridge.request(server,call(accepted,thread,turn,"taku_phone.content_wellbeing",
                new JSONObject().put("action","set_budget").put("dailyLimitMinutes",15).put("packageName",pkg)));
        NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
        awaitReply(server,accepted);awaitCleanup();
        check(server.replies.get(accepted).getBoolean("success")&&PhoneNativeTools.executions.get()==before+5,
                "a confirmed change for the same user reaches the tool exactly once");
        NativeBridge.closed();server.replies.clear();PhoneNativeTools.executions.set(before);
    }

    private static void travelPhonePermissions(CodexAppServer server) throws Exception {
        String thread = "travel-thread", turn = "travel-turn";
        start(thread, turn);
        NativeBridge.setPhonePermission(thread, "readOnly");
        int before = PhoneNativeTools.executions.get(), request = 9200;
        for (String[] step : new String[][]{{"location", "current"}, {"travel_plan", "plan"},
                {"location", "dining_area"}, {"location", "register"}, {"location", "cancel"}, {"travel_plan", "remind"}}) {
            boolean allowed = request < 9202;
            NativeBridge.request(server, call(request, thread, turn, "taku_phone." + step[0], new JSONObject().put("action", step[1])));
            awaitReply(server, request);
            check(server.replies.get(request++).getBoolean("success") == allowed, "Read-only gate: " + step[1]);
        }
        NativeBridge.request(server, call(request, thread, turn, "taku_phone.fetch_card_image", cardImage()));
        check(!server.replies.get(request).getBoolean("success"), "A location observation cannot be followed by a read-only fetch");
        awaitCleanup();
        check(PhoneNativeTools.executions.get() == before + 2, "Only current location and plan reach the runtime");
        complete(thread, turn);
        PhoneNativeTools.executions.set(before);
    }

    private static void notebookPhonePermissions(CodexAppServer server) throws Exception {
        String thread = "notebook-thread", turn = "notebook-turn";
        start(thread, turn);
        NativeBridge.setPhonePermission(thread, "readOnly");
        int request = 820;
        int before = PhoneNativeTools.executions.get();
        for (String tool : new String[]{"notebook_recall", "notebook_read_video", "notebook_query", "notebook_lists", "library_search"}) {
            int id = request++;
            NativeBridge.request(server, call(id, thread, turn, "taku_phone__" + tool, new JSONObject()));
            awaitReply(server, id);
            check(server.replies.get(id).getBoolean("success"), tool + " can read without approval");
        }
        for (String tool : new String[]{"library_write", "notebook_open", "notebook_save_note", "notebook_create_list", "notebook_edit_list", "notebook_edit", "notebook_batch"}) {
            int id = request++;
            NativeBridge.request(server, call(id, thread, turn, "taku_phone." + tool, new JSONObject()));
            check(!server.replies.get(id).getBoolean("success"), tool + " is blocked in read-only conversations");
        }
        awaitCleanup();
        check(PhoneNativeTools.executions.get() == before + 5, "Only library reads reached the runtime");
        for (String permission : new String[]{"ask", "full"}) {
            NativeBridge.setPhonePermission(thread, permission);
            for (JSONObject invalid : new JSONObject[]{new JSONObject().put("title", "  "),
                    new JSONObject().put("title", "Note").put("sourceUrl", "file:///note"),
                    new JSONObject().put("title", "Note").put("approved", true)}) {
                int denied = request++;
                NativeBridge.request(server, call(denied, thread, turn, "notebook_save_note", invalid));
                check("INVALID_NOTE_ARGUMENT".equals(server.replies.get(denied).getString("text"))
                                && NativeBridge.state(thread).getJSONArray("requests").length() == 0,
                        "invalid note is rejected without requesting approval in " + permission);
            }
            int save = request++;
            String url = "https://example.org/video?q=source#segment";
            JSONObject note = new JSONObject().put("title", "  Note title  ").put("summary", "  Exact note text.  ")
                    .put("sourceUrl", url);
            JSONObject event = call(save, thread, turn, "notebook_save_note", note);
            event.getJSONObject("params").put("approvalDetails", new JSONArray().put("Unrelated label"));
            NativeBridge.request(server, event);
            if (permission.equals("full")) {
                awaitReply(server,save);
                check(server.replies.get(save).getBoolean("success")
                        && NativeBridge.state(thread).getJSONArray("requests").length()==0,"full mode saves a note directly");
                int write=request++;
                NativeBridge.request(server,call(write,thread,turn,"library_write",new JSONObject()
                        .put("action","create").put("kind","memory").put("text","Quiet room").put("operationId","test")));
                awaitReply(server,write);
                check(server.replies.get(write).getBoolean("success"),"full mode writes an Agent memory directly");
                continue;
            }
            JSONObject pending = NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0);
            check(!server.replies.containsKey(save) && pending.getString("method").equals("phone/action/requestApproval"),
                    "text save needs native confirmation in " + permission);
            check(pending.getJSONObject("params").getJSONArray("approvalDetails").similar(new JSONArray()
                            .put("Title: Note title").put("Summary: Exact note text.")
                            .put("Source host: example.org").put("Source URL: " + url)),
                    "approval shows the validated note and exact URL before execution");
            NativeBridge.respond(key(thread), new JSONObject().put("decision", "decline"));
            check(!server.replies.get(save).getBoolean("success"), "declined text save never executes");
        }
        NativeBridge.setPhonePermission(thread, "ask");
        int save = request++;
        JSONObject note = new JSONObject().put("title", "  Confirmed title  ").put("summary", "Confirmed summary")
                .put("sourceUrl", "https://example.org/approved");
        JSONObject event = call(save, thread, turn, "notebook_save_note", note);
        NativeBridge.request(server, event);
        event.getJSONObject("params").getJSONObject("arguments").put("sourceUrl", "https://example.net/changed");
        NativeBridge.respond(key(thread), new JSONObject().put("decision", "accept"));
        awaitReply(server, save);
        check(new JSONObject(server.replies.get(save).getString("text")).similar(new JSONObject()
                        .put("title", "Confirmed title").put("summary", "Confirmed summary")
                        .put("sourceUrl", "https://example.org/approved")),
                "the confirmed save dispatches the validated note snapshot shown to the user");
        awaitCleanup();
        NativeBridge.setPhonePermission(thread, "ask");
        int open = request++;
        JSONObject source = new JSONObject().put("id", "a".repeat(64)).put("destination", "source");
        NativeBridge.request(server, call(open, thread, turn, "notebook_open", source));
        JSONObject pending = NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0);
        check(!server.replies.containsKey(open) && pending.getString("method").equals("phone/action/requestApproval")
                && pending.getJSONObject("params").getString("reason").contains("original post"),
                "The approval describes the actual Notebook launch");
        NativeBridge.respond(key(thread), new JSONObject().put("decision", "decline"));
        check(!server.replies.get(open).getBoolean("success") && PhoneNativeTools.executions.get() == before + 8,
                "Declining opening a Notebook source never launches it");
        complete(thread, turn);
        PhoneNativeTools.executions.set(before);
    }

    private static final String CARD_PAGE = "https://fixture.invalid/places/park";

    private static JSONObject cardImage() throws Exception {
        return new JSONObject().put("pageUrl", CARD_PAGE).put("entity", "Park")
                .put("imageUrl", CARD_PAGE + "/cover.png");
    }

    private static void outboundPhonePermissions(CodexAppServer server) throws Exception {
        String thread = "outbound-thread", turn = "outbound-turn";
        start(thread, turn);
        int before = PhoneNativeTools.executions.get();
        JSONObject page = cardImage();
        JSONObject inspect = new JSONObject().put("action", "webapp_inspect")
                .put("sessionId", "fixture-session").put("documentId", "fixture-document");
        NativeBridge.setPhonePermission(thread, "readOnly");
        NativeBridge.request(server, call(19200, thread, turn, "taku_phone__fetch_card_image", page));
        NativeBridge.request(server, call(19208, thread, turn, "taku_phone.fetch_card_image", new JSONObject().put("imageUrl", CARD_PAGE + "/logo.png").put("entity", "Park")));
        check(!server.replies.get(19208).getBoolean("success"), "Read-only opens no picture's own address either");
        NativeBridge.request(server, call(19201, thread, turn, "surf", inspect));
        check(!server.replies.get(19200).getBoolean("success") && !server.replies.get(19201).getBoolean("success")
                && PhoneNativeTools.executions.get() == before, "Read-only blocks model-chosen fetches and Surf manifest requests");
        NativeBridge.request(server, call(19202, thread, turn, "surf", new JSONObject().put("action", "settings_read")));
        awaitReply(server, 19202);
        check(server.replies.get(19202).getBoolean("success") && PhoneNativeTools.executions.get() == before + 1,
                "Local Surf observations remain available");
        NativeBridge.setPhonePermission(thread, "ask");
        NativeBridge.request(server, call(19203, thread, turn, "taku_phone.fetch_card_image", page));
        JSONObject queued = NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params");
        check(queued.getString("reason").contains("address leaves")
                && queued.getJSONArray("approvalDetails").toList().contains("pageUrl: " + CARD_PAGE)
                && queued.getJSONArray("approvalDetails").toList().contains("imageUrl: " + CARD_PAGE + "/cover.png")
                && PhoneNativeTools.executions.get() == before + 1, "Ask exposes the exact URL arguments before dispatch");
        NativeBridge.respond(key(thread), new JSONObject().put("decision", "decline"));
        check(!server.replies.get(19203).getBoolean("success"), "Declining does not fetch");

        JSONObject file = new JSONObject().put("imageUrl", CARD_PAGE + "/logo.png?for=me").put("entity", "Park");
        NativeBridge.request(server, call(19207, thread, turn, "taku_phone.fetch_card_image", file));
        queued = NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params");
        check(queued.getJSONArray("approvalDetails").toList().contains("imageUrl: " + CARD_PAGE + "/logo.png?for=me")
                && PhoneNativeTools.executions.get() == before + 1, "A picture's own address is shown whole before it is opened");
        NativeBridge.respond(key(thread), new JSONObject().put("decision", "decline"));
        check(!server.replies.get(19207).getBoolean("success"), "Declining it fetches nothing");

        NativeBridge.request(server, call(19204, thread, turn, "taku_phone.fetch_card_image", page));
        NativeBridge.setPhonePermission(thread, "readOnly");
        NativeBridge.respond(key(thread), new JSONObject().put("decision", "accept"));
        awaitReply(server, 19204);
        check(!server.replies.get(19204).getBoolean("success") && PhoneNativeTools.executions.get() == before + 1,
                "Permission is rechecked when the approved fetch dispatches");
        NativeBridge.setPhonePermission(thread, "ask");
        NativeBridge.request(server, call(19205, thread, turn, "surf", inspect));
        queued = NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params");
        check(queued.getString("reason").contains("manifest and icons")
                && queued.getJSONArray("approvalDetails").toList().contains("documentId: fixture-document"),
                "Ask explains and binds Surf manifest inspection to the document");
        NativeBridge.respond(key(thread), new JSONObject().put("decision", "accept"));
        awaitReply(server, 19205);
        check(server.replies.get(19205).getBoolean("success") && PhoneNativeTools.executions.get() == before + 2,
                "Authorized Surf preview dispatches");
        NativeBridge.setPhonePermission(thread, "full");
        NativeBridge.request(server, call(19206, thread, turn, "taku_phone.fetch_card_image", page));
        awaitReply(server, 19206);
        check(server.replies.get(19206).getBoolean("success") && PhoneNativeTools.executions.get() == before + 3,
                "Full mode may fetch a card image");
        complete(thread, turn);
        awaitCleanup();
        PhoneNativeTools.executions.set(before);
    }

    /**
     * A tool that sends what the model wrote or chose (a query, a question, a web address) off the device is
     * never read-only: every turn carries the user's data. Only tools declared contained are observations, and
     * the ask card shows every argument that would leave, in full, or nothing is sent.
     */
    private static void offDevicePermissions(CodexAppServer server) throws Exception {
        String thread = "egress-thread", turn = "egress-turn";
        start(thread, turn);
        NativeBridge.setPhonePermission(thread, "readOnly");
        int id = 860, before = PhoneNativeTools.executions.get();
        int status = id++;
        NativeBridge.request(server, call(status, thread, turn, "taku_phone.screen_status", new JSONObject()));
        awaitReply(server, status);
        awaitCleanup();
        check(server.replies.get(status).getBoolean("success"), "A contained read runs in a read-only conversation");
        JSONObject image = new JSONObject().put("pageUrl", "https://example.org/hotel?d=private").put("entity", "Hotel");
        JSONObject query = new JSONObject().put("query", "my home address is 1 Private Lane");
        for (String tool : new String[]{"fetch_card_image", "public_discussion", "shopping_compare", "dining_place", "dining_nearby", "understand_video", "weather_lookup"}) {
            int request = id++;
            NativeBridge.request(server, call(request, thread, turn, "taku_phone__" + tool, tool.equals("fetch_card_image") ? image : query));
            check(!server.replies.get(request).getBoolean("success") && NativeBridge.state(thread).getJSONArray("requests").length() == 0,
                    tool + " is not declared contained, so a read-only conversation refuses it");
        }
        JSONObject food = new JSONObject().put("platform", "doordash").put("action", "open_search")
                .put("query", "noodle soup fixture");
        int foodReadOnly = id++;
        NativeBridge.request(server, call(foodReadOnly, thread, turn, "taku_phone__food_delivery", food));
        check(!server.replies.get(foodReadOnly).getBoolean("success")
                && NativeBridge.state(thread).getJSONArray("requests").isEmpty(),
                "Read-only conversations cannot send a food search to an app");
        check(PhoneNativeTools.executions.get() == before + 1, "Nothing that leaves the device ran");

        NativeBridge.setPhonePermission(thread, "ask");
        int foodAsked = id++;
        NativeBridge.request(server, call(foodAsked, thread, turn, "taku_phone.food_delivery", food));
        JSONObject foodCard = NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0);
        JSONObject foodPreview = foodCard.getJSONObject("params");
        JSONArray shownFood = foodPreview.getJSONArray("approvalDetails");
        check(foodPreview.getString("reason").startsWith("Allow opening DoorDash on the main screen"),
                "Food approval identifies the foreground destination");
        check(!server.replies.containsKey(foodAsked) && foodCard.getString("method").equals("phone/action/requestApproval")
                && shownFood.toList().containsAll(java.util.List.of("platform: doordash", "action: open_search",
                        "query: noodle soup fixture")),
                "Food search approval shows the exact destination, action and query");
        NativeBridge.respond(key(thread), new JSONObject().put("decision", "decline"));
        check(!server.replies.get(foodAsked).getBoolean("success") && PhoneNativeTools.executions.get() == before + 1,
                "Declining a food search does not open the app");

        int foodLink = id++;
        JSONObject prepare = new JSONObject().put("platform", "ubereats").put("action", "prepare_search")
                .put("query", "noodle soup fixture");
        NativeBridge.request(server, call(foodLink, thread, turn, "taku_phone.food_delivery", prepare));
        JSONObject preparePreview = NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params");
        check(!server.replies.containsKey(foodLink)
                && preparePreview.getString("reason").equals("Allow preparing the displayed Uber Eats search link without opening the app?"),
                "Preparing the search link indicates that it does not launch an app");
        NativeBridge.respond(key(thread), new JSONObject().put("decision", "decline"));

        int asked = id++;
        NativeBridge.request(server, call(asked, thread, turn, "taku_phone.public_discussion", new JSONObject(query.toString()).put("action", "search")));
        JSONObject pending = NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params");
        check(!server.replies.containsKey(asked) && pending.getString("reason").length() <= 160
                && pending.getJSONArray("approvalDetails").getString(0).equals("Query: my home address is 1 Private Lane"),
                "The ask card shows the text that would leave the device");
        NativeBridge.respond(key(thread), new JSONObject().put("decision", "decline"));
        check(!server.replies.get(asked).getBoolean("success") && PhoneNativeTools.executions.get() == before + 1,
                "Declining keeps the text on the device");

        String question = "q".repeat(2000), url = "https://video.example/watch?v=1";
        int video = id++;
        NativeBridge.request(server, call(video, thread, turn, "taku_phone.understand_video",
                new JSONObject().put("url", url).put("question", question)));
        JSONArray details = NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params").getJSONArray("approvalDetails");
        StringBuilder shown = new StringBuilder();
        for (int i = 0; i < details.length(); i++) {
            check(details.getString(i).length() <= OffDevicePolicy.DETAIL_CHARS, "Each detail fits a card block");
            shown.append(details.getString(i)).append('\n');
        }
        check(shown.indexOf("url: " + url) >= 0 && shown.indexOf("question: " + question.substring(0, 1900)) >= 0
                && shown.indexOf("question (2): " + question.substring(1900)) >= 0, "The video card shows the link and the whole question");
        NativeBridge.respond(key(thread), new JSONObject().put("decision", "decline"));

        int large = id++;
        NativeBridge.request(server, call(large, thread, turn, "taku_phone.shopping_compare", new JSONObject().put("query", "x".repeat(8 * 1900 + 1))));
        check(!server.replies.get(large).getBoolean("success") && server.replies.get(large).getString("text").startsWith("TOO_LARGE_TO_CONFIRM")
                && NativeBridge.state(thread).getJSONArray("requests").length() == 0, "Arguments the card cannot show in full are refused, not cut");

        int fetch = id++;
        NativeBridge.request(server, call(fetch, thread, turn, "taku_phone.fetch_card_image", image));
        pending = NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params");
        check(pending.getJSONArray("approvalDetails").toString().contains("https://example.org/hotel?d=private"),
                "The picture card shows the address it would open");
        NativeBridge.respond(key(thread), new JSONObject().put("decision", "accept"));
        awaitReply(server, fetch);
        awaitCleanup();
        check(server.replies.get(fetch).getBoolean("success") && PhoneNativeTools.executions.get() == before + 2,
                "An approved fetch runs once");

        NativeBridge.setPhonePermission(thread, "full");
        int full = id++;
        NativeBridge.request(server, call(full, thread, turn, "taku_phone.shopping_compare", query));
        awaitReply(server, full);
        awaitCleanup();
        check(server.replies.get(full).getBoolean("success") && PhoneNativeTools.executions.get() == before + 3,
                "A full-access conversation runs the lookup directly");
        complete(thread, turn);
        PhoneNativeTools.executions.set(before);
    }

    private static void songPermissions(CodexAppServer server) throws Exception {
        String thread = "song-thread", turn = "song-turn", tool = "taku_phone__identify_song";
        int id = 19600, before = PhoneNativeTools.executions.get();
        start(thread, turn);
        NativeBridge.setPhonePermission(thread, "readOnly");
        NativeBridge.request(server, call(id, thread, turn, tool, new JSONObject().put("action", "capabilities")));
        awaitReply(server, id);
        awaitCleanup();
        check(server.replies.get(id++).getBoolean("success") && !NativeBridge.hasPhoneQuestion(thread),
                "Song capabilities are local");
        JSONObject identify = new JSONObject().put("action", "identify").put("source", "ambient");
        NativeBridge.request(server, call(id, thread, turn, tool, identify));
        check(!server.replies.get(id++).getBoolean("success") && !NativeBridge.hasPhoneQuestion(thread)
                && PhoneNativeTools.executions.get() == before + 1, "Read-only blocks audio access");

        NativeBridge.setPhonePermission(thread, "ask");
        NativeBridge.request(server, call(id, thread, turn, tool, new JSONObject(identify.toString()).put("confirmed", true)));
        check(!server.replies.get(id++).getBoolean("success") && !NativeBridge.hasPhoneQuestion(thread),
                "Model cannot grant its own consent");
        String attachment = "731dcda3-3480-4552-aebc-845da3341147";
        JSONObject input = new JSONObject().put("action", "identify").put("source", "audio_file").put("attachmentId", attachment);
        NativeBridge.request(server, call(id, thread, turn, "taku_phone.identify_song", input));
        input.put("source", "ambient").put("duration_seconds", 5);
        JSONObject card = NativeBridge.requests.get(key(thread));
        JSONObject visible = card.getJSONObject("params");
        check(!server.replies.containsKey(id) && card.getString("method").equals("phone/action/requestApproval")
                && visible.getString("reason").contains("audio clip") && visible.getString("reason").contains("Shazam Core")
                && visible.getString("reason").contains("RapidAPI") && visible.getString("reason").contains("3 credits")
                && visible.getJSONArray("approvalDetails").toList().containsAll(List.of(
                    "source: audio_file", "attachmentId: " + attachment, "duration_seconds: 8"))
                && visible.getJSONObject("arguments").getString("source").equals("audio_file"),
                "Ask mode freezes the exact attachment, duration, provider and billing disclosure");
        NativeBridge.respond(key(thread), new JSONObject().put("decision", "decline"));
        check(!server.replies.get(id++).getBoolean("success") && PhoneNativeTools.executions.get() == before + 1,
                "Declined card does not open the system confirmation");

        NativeBridge.request(server, call(id, thread, turn, tool, identify));
        NativeBridge.setPhonePermission(thread, "readOnly");
        NativeBridge.respond(key(thread), new JSONObject().put("decision", "accept"));
        check(!server.replies.get(id++).getBoolean("success") && PhoneNativeTools.executions.get() == before + 1,
                "A downgrade invalidates pending song approval");
        for (String mode : List.of("ask", "full")) {
            NativeBridge.setPhonePermission(thread, mode);
            NativeBridge.request(server, call(id, thread, turn, tool, identify));
            if (mode.equals("ask")) NativeBridge.respond(key(thread), new JSONObject().put("decision", "accept"));
            awaitReply(server, id);
            awaitCleanup();
            check(server.replies.get(id++).getBoolean("success") && !NativeBridge.hasPhoneQuestion(thread),
                    "Dispatch to the system confirmation in " + mode);
        }
        check(PhoneNativeTools.executions.get() == before + 3, "Exactly one dispatch per accepted identification");
        complete(thread, turn);
        PhoneNativeTools.executions.set(before);
    }

    private static void slackPhonePermissions(CodexAppServer server) throws Exception {
        String thread = "slack-routing", turn = "slack-turn";
        start(thread, turn);
        int id = 9690, before = PhoneNativeTools.executions.get();
        JSONObject read = new JSONObject().put("action", "extract_signals").put("messages", new JSONArray());
        JSONObject unsupported = new JSONObject().put("action", "unsupported");
        for (String mode : new String[] {"readOnly", "ask"}) {
            NativeBridge.setPhonePermission(thread, mode);
            int extraction = id++;
            NativeBridge.request(server, call(extraction, thread, turn, "taku_phone__slack", read));
            awaitReply(server, extraction);
            awaitCleanup();
            check(server.replies.get(extraction).getBoolean("success")
                    && NativeBridge.state(thread).getJSONArray("requests").length() == 0, "Slack extraction bypasses approval in " + mode);

            int other = id++;
            NativeBridge.request(server, call(other, thread, turn, "taku_phone.slack", unsupported));
            if (mode.equals("ask")) {
                check(!server.replies.containsKey(other), "An unknown Slack action is not dispatched as an observation");
                NativeBridge.respond(key(thread), new JSONObject().put("decision", "decline"));
            }
            awaitReply(server, other);
            check(!server.replies.get(other).getBoolean("success")
                    && NativeBridge.state(thread).getJSONArray("requests").length() == 0, "Other Slack actions cannot bypass the gate");
        }
        check(PhoneNativeTools.executions.get() == before + 2, "Only the two local extractions dispatch");
        complete(thread, turn);
        PhoneNativeTools.executions.set(before);
    }

    private static void localPaymentDoesNotWaitForUi(CodexAppServer server) throws Exception {
        String thread = "payment-thread", turn = "payment-turn";
        int id = 9200, before = PhoneNativeTools.executions.get();
        start(thread, turn);
        NativeBridge.setPhonePermission(thread, "readOnly");
        JSONObject split = new JSONObject().put("action", "calculate_split").put("subtotalCents", 101)
                .put("participants", new JSONArray().put("A").put("B")).put("splitMode", "equal");
        PhoneTextInput.AUTOMATION_LOCK.lock();
        try {
            NativeBridge.request(server, call(id, thread, turn, "taku_phone.payment_split", split));
            awaitReply(server, id);
            JSONObject reply = server.replies.get(id);
            check(reply.getBoolean("success"), "Local payment calculation runs while UI automation is busy");
            JSONObject result = new JSONObject(reply.getString("text"));
            JSONArray shares = result.getJSONArray("shares");
            check(result.getLong("totalCents") == 101 && shares.getJSONObject(0).getLong("cents") == 51
                    && shares.getJSONObject(1).getLong("cents") == 50,
                    "The result comes from the real local payment tool");
        } finally {
            PhoneTextInput.AUTOMATION_LOCK.unlock();
            complete(thread, turn);
            awaitCleanup();
            PhoneNativeTools.executions.set(before);
        }
    }

    private static void moduleRequest(CodexAppServer server,JSONObject event) throws Exception {
        NativeBridge.request(server,event);
        String thread=event.getJSONObject("params").getString("threadId");
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
        while(System.nanoTime()<end){
            try(CleanupWork.Held guard=NativeBridge.lock()){
                if(NativeBridge.hasPhoneQuestion(thread)||server.replies.containsKey(event.get("id")))return;
            }
            Thread.sleep(2);
        }
        throw new AssertionError("No approval or reply for "+event.get("id"));
    }

    private static void slowNativeApproval(CodexAppServer server) throws Exception {
        String thread="slow-preview", turn="first";start(thread,turn);
        NativeBridge.setPhonePermission(thread,"ask");
        MemoryBridge.previewStarted=new java.util.concurrent.CountDownLatch(1);
        MemoryBridge.previewRelease=new java.util.concurrent.CountDownLatch(1);
        try {
            NativeBridge.request(server,call(21990,thread,turn,"contacts",new JSONObject().put("action","delete").put("contactId",42)));
            check(MemoryBridge.previewStarted.await(2,TimeUnit.SECONDS),"Provider preview runs outside the lock");
            NativeBridge.setPhonePermission(thread,"readOnly");
            NativeBridge.setPhonePermission(thread,"ask");
            MemoryBridge.previewRelease.countDown();
            awaitReply(server,21990);awaitCleanup();
            check(!server.replies.get(21990).getBoolean("success")&&!NativeBridge.hasPhoneQuestion(thread),
                    "A slow preview cannot outlive a permission change, even if ask is restored");
        } finally {
            MemoryBridge.previewRelease.countDown();MemoryBridge.previewStarted=null;complete(thread,turn);
        }
    }

    private static void callsPhonePermissions(CodexAppServer server) throws Exception {
        String thread="calls-thread",turn="calls-turn";start(thread,turn);
        int id=19800,before=PhoneNativeTools.executions.get();
        NativeBridge.setPhonePermission(thread,"readOnly");
        for(String action:new String[]{"list","list_missed","get","mark_read","dial_prepare","unknown"}){
            int request=id++;JSONObject args=new JSONObject().put("action",action).put("callId",42);
            moduleRequest(server,call(request,thread,turn,"taku_phone.calls",args));
            awaitReply(server,request);
            check(server.replies.get(request).getBoolean("success")==CallsBridge.observation(args),"Calls read-only gate: "+action);
        }
        awaitCleanup();check(PhoneNativeTools.executions.get()==before+3,"Only call-log reads dispatch in read-only mode");
        for(String mode:new String[]{"ask","full"}){
            NativeBridge.setPhonePermission(thread,mode);
            int request=id++;
            moduleRequest(server,call(request,thread,turn,"taku_phone__calls",new JSONObject().put("action","dial_prepare").put("callId",42)));
            JSONObject pending=NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params");
            check(pending.getJSONArray("approvalDetails").toString().contains("Alice")
                    &&pending.getJSONArray("approvalDetails").toString().contains("will not auto-call"),"Dial approval uses provider data in "+mode);
            NativeBridge.respond(key(thread),new JSONObject().put("decision","cancel"));
            check(!server.replies.get(request).getBoolean("success"),"Cancelled dial never dispatches");
        }
        NativeBridge.setPhonePermission(thread,"ask");
        int read=id++;
        moduleRequest(server,call(read,thread,turn,"calls",new JSONObject().put("action","mark_read").put("callId",42)));
        check(!server.replies.containsKey(read)&&NativeBridge.hasPhoneQuestion(thread),"mark_read asks in ask mode");
        NativeBridge.setPhonePermission(thread,"readOnly");
        NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
        check(!server.replies.get(read).getBoolean("success"),"Permission change prevents queued mark_read");
        NativeBridge.setPhonePermission(thread,"full");
        int direct=id++;
        moduleRequest(server,call(direct,thread,turn,"calls",new JSONObject().put("action","mark_read").put("callId",42)));
        awaitReply(server,direct);check(server.replies.get(direct).getBoolean("success"),"Full-mode mark_read dispatches");
        int dial=id++;
        moduleRequest(server,call(dial,thread,turn,"calls",new JSONObject().put("action","dial_prepare").put("callId",42)));
        NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
        awaitReply(server,dial);check(server.replies.get(dial).getBoolean("success"),"Approved dial dispatches");
        awaitCleanup();check(PhoneNativeTools.executions.get()==before+5,"Only approved/authorized calls dispatch");
        complete(thread,turn);
    }

    private static JSONObject notificationArgs(String action) {
        JSONObject args = new JSONObject().put("action", action);
        if (!action.equals("status") && !action.equals("list")) args.put("key", "notification-key");
        if (action.equals("act") || action.equals("reply")) args.put("actionIndex", 2);
        if (action.equals("reply")) args.put("text", "  Hello Alice\n😀  ");
        return args;
    }

    private static JSONObject recorderArgs(String action) {
        JSONObject args=new JSONObject().put("action",action);
        if (java.util.Set.of("get","trash","restore").contains(action)) args.put("recordingId",42);
        if (action.equals("start")) args.put("title","Exact voice memo").put("maxDurationSeconds",60);
        return args;
    }
    private static void recorderPhonePermissions(CodexAppServer server) throws Exception {
        String thread="recorder-thread",turn="recorder-turn";start(thread,turn);
        int id=33000,writes=MemoryBridge.recorderWrites;
        for (String mode:new String[]{"full","ask","readOnly"}) {
            NativeBridge.setPhonePermission(thread,mode);
            for (String action:new String[]{"status","list","get"}) for (String alias:new String[]{"recorder","taku_phone.recorder","taku_phone/recorder","taku_phone__recorder"}) {
                int request=id++;moduleRequest(server,call(request,thread,turn,alias,recorderArgs(action)));
                awaitReply(server,request);
                check(server.replies.get(request).getBoolean("success")&&!NativeBridge.hasPhoneQuestion(thread),"Recorder observation in "+mode);
            }
        }
        for (String action:new String[]{"start","stop","trash","restore"}) {
            NativeBridge.setPhonePermission(thread,"readOnly");
            int request=id++;moduleRequest(server,call(request,thread,turn,"recorder",recorderArgs(action)));
            awaitReply(server,request);check(!server.replies.get(request).getBoolean("success"),"Read-only recorder write blocked");
            int direct=id++;NativeBridge.executePhone(server,direct,call(direct,thread,turn,"recorder",recorderArgs(action)).getJSONObject("params"));
            awaitReply(server,direct);check(!server.replies.get(direct).getBoolean("success"),"Direct read-only recorder blocked");
            for (String mode:new String[]{"full","ask"}) {
                boolean mandatory=action.equals("start")||action.equals("trash");
                NativeBridge.setPhonePermission(thread,mode);
                JSONObject args=recorderArgs(action);
                if (!mandatory&&mode.equals("full")) {
                    request=id++;moduleRequest(server,call(request,thread,turn,"taku_phone.recorder",args));
                    awaitReply(server,request);writes++;
                    check(server.replies.get(request).getBoolean("success")&&!NativeBridge.hasPhoneQuestion(thread),"Normal recorder write in full");
                    continue;
                }
                request=id++;moduleRequest(server,call(request,thread,turn,"taku_phone__recorder",args));
                check(NativeBridge.hasPhoneQuestion(thread)&&!server.replies.containsKey(request),"Recorder approval in "+mode+": "+action);
                JSONObject pending=NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params");
                String details=pending.getJSONArray("approvalDetails").toString();
                if (action.equals("start")) check(pending.getString("reason").equals(RecorderBridge.approvalReason(args))
                        && pending.getJSONArray("approvalDetails").length() == 3 && details.contains("Exact voice memo")
                        && details.contains("60") && details.contains("Recordings/"), "Exact microphone approval");
                else if (action.equals("stop")) check(details.contains("Active memo")&&details.contains("session-1"),"Stop approval resolves active session");
                else check(details.contains("Voice memo.m4a")&&details.contains("Recordings/Sound records/")&&details.contains("1234")&&details.contains("5678"),"Authoritative item approval");
                NativeBridge.respond(key(thread),new JSONObject().put("decision",mode.equals("ask") ? "decline" : "cancel"));
                check(!NativeBridge.hasPhoneQuestion(thread) && !server.replies.get(request).getBoolean("success")
                        && MemoryBridge.recorderWrites == writes, "Declining closes the recorder card without writing");
                request=id++;moduleRequest(server,call(request,thread,turn,"taku_phone/recorder",args));
                args.put("title","changed").put("recordingId",99).put("sessionId","changed").put("maxDurationSeconds",3600);
                String card=key(thread);
                if (action.equals("start")) {
                    try { NativeBridge.respond(card,new JSONObject().put("decision","accept")); throw new AssertionError("Recorder start needs UI voucher"); }
                    catch (java.io.IOException expected) { check(expected.getMessage().equals("RECORDER_CONFIRMATION_REQUIRED"),"CLI cannot fabricate recorder start confirmation"); }
                    check(NativeBridge.hasPhoneQuestion(thread),"Missing voucher leaves recorder card pending");
                    NativeBridge.respond(card,new JSONObject().put("decision","accept").put("arguments",new JSONObject().put("recordingId",999)),"real-ui-voucher");
                } else {
                    NativeBridge.respond(card,new JSONObject().put("decision","accept").put("arguments",new JSONObject().put("recordingId",999)));
                }
                awaitReply(server,request);writes++;
                check(server.replies.get(request).getBoolean("success")&&MemoryBridge.recorderWrites==writes&&MemoryBridge.lastRecorderMethod.equals(action),"Accepted recorder operation");
                if (action.equals("start")) {
                    check(MemoryBridge.lastRecorderRequest.getString("title").equals("Exact voice memo")&&MemoryBridge.lastRecorderRequest.getInt("maxDurationSeconds")==60,"Frozen capture arguments");
                    JSONObject confirmation=MemoryBridge.lastRecorderRequest.getJSONObject("confirmation");
                    check(confirmation.getString("key").equals(card)&&confirmation.getString("threadId").equals(thread)&&confirmation.getString("turnId").equals(turn),"Recorder voucher tied to card/thread/turn");
                    int forged=id++;moduleRequest(server,call(forged,thread,turn,"recorder",recorderArgs("start")));
                    NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"),"forged");
                    awaitReply(server,forged);check(!server.replies.get(forged).getBoolean("success")&&MemoryBridge.recorderWrites==writes,"Provider rejects forged recorder voucher");
                }
                else if (action.equals("stop")) check(MemoryBridge.lastRecorderRequest.getString("sessionId").equals("session-1"),"Frozen active session");
                else check(MemoryBridge.lastRecorderRequest.getLong("recordingId")==42,"Frozen recording ID");
                direct=id++;NativeBridge.executePhone(server,direct,call(direct,thread,turn,"recorder",recorderArgs(action)).getJSONObject("params"));
                awaitReply(server,direct);check(!server.replies.get(direct).getBoolean("success")&&MemoryBridge.recorderWrites==writes,"Direct dispatch cannot bypass recorder approval");
            }
            NativeBridge.setPhonePermission(thread,"ask");
            request=id++;moduleRequest(server,call(request,thread,turn,"recorder",recorderArgs(action)));
            NativeBridge.setPhonePermission(thread,"readOnly");
            if (action.equals("start")) NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"),"real-ui-voucher");
            else NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
            awaitReply(server,request);check(!server.replies.get(request).getBoolean("success")&&MemoryBridge.recorderWrites==writes,"Read-only transition blocks recorder writes");
        }
        awaitCleanup();complete(thread,turn);
    }

    private static JSONObject appsArgs(String action) {
        if (action.equals("legacy")) return new JSONObject().put("query","示例").put("offset",2).put("limit",7);
        JSONObject args=new JSONObject().put("action",action);
        if (!action.equals("list")) args.put("packageName","com.example.app");
        if (action.equals("set_permission")) args.put("target","taku").put("scope","memory.read").put("state","allow");
        if (action.equals("revoke_permission")) args.put("target","android").put("permission","android.permission.CAMERA");
        return args;
    }
    private static void appsPhonePermissions(CodexAppServer server) throws Exception {
        String thread="apps-thread",turn="apps-turn";start(thread,turn);
        int id=37000,writes=MemoryBridge.appsWrites;
        for (String mode:new String[]{"full","ask","readOnly"}) {
            NativeBridge.setPhonePermission(thread,mode);
            for (String action:new String[]{"list","details","permissions","legacy"}) for (String alias:new String[]{"apps","taku_phone.apps","taku_phone/apps","taku_phone__apps"}) {
                int request=id++;moduleRequest(server,call(request,thread,turn,alias,appsArgs(action)));
                awaitReply(server,request);
                check(server.replies.get(request).getBoolean("success")&&!NativeBridge.hasPhoneQuestion(thread),"Apps observation in "+mode+" "+action+" "+alias+": "+server.replies.get(request));
                if (action.equals("legacy")) check(server.replies.get(request).toString().contains("legacyCatalog"),"Legacy discovery still uses catalog");
            }
        }
        for (String action:new String[]{"launch","set_permission","revoke_permission"}) {
            boolean mandatory=!action.equals("launch");
            NativeBridge.setPhonePermission(thread,"readOnly");
            int request=id++;moduleRequest(server,call(request,thread,turn,"apps",appsArgs(action)));
            awaitReply(server,request);check(!server.replies.get(request).getBoolean("success"),"Read-only apps write blocked");
            int direct=id++;NativeBridge.executePhone(server,direct,call(direct,thread,turn,"apps",appsArgs(action)).getJSONObject("params"));
            awaitReply(server,direct);check(!server.replies.get(direct).getBoolean("success"),"Direct read-only apps blocked");
            for (String mode:new String[]{"full","ask"}) {
                NativeBridge.setPhonePermission(thread,mode);
                JSONObject args=appsArgs(action);
                if (!mandatory&&mode.equals("full")) {
                    request=id++;moduleRequest(server,call(request,thread,turn,"taku_phone.apps",args));
                    awaitReply(server,request);writes++;
                    check(server.replies.get(request).getBoolean("success")&&!NativeBridge.hasPhoneQuestion(thread),"Launch directly in full");
                    continue;
                }
                request=id++;moduleRequest(server,call(request,thread,turn,"taku_phone__apps",args));
                check(NativeBridge.hasPhoneQuestion(thread)&&!server.replies.containsKey(request),"Apps approval in "+mode+": "+action);
                JSONObject pending=NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params");
                String details=pending.getJSONArray("approvalDetails").toString();
                check(details.contains("Example App")&&details.contains("com.example.app"),"Exact target disclosure");
                check(details.contains(mandatory ? (action.equals("set_permission") ? "memory.read" : "android.permission.CAMERA") : "com.example.app/.Main"),"Exact operation disclosure");
                check(MemoryBridge.appsWrites==writes,"Preparing approval never writes");
                NativeBridge.respond(key(thread),new JSONObject().put("decision","cancel"));
                check(!server.replies.get(request).getBoolean("success")&&MemoryBridge.appsWrites==writes,"Cancel has no effect");
                request=id++;moduleRequest(server,call(request,thread,turn,"taku_phone/apps",args));
                args.put("packageName","com.evil.replacement").put("state","grant");
                String card=key(thread);
                if (mandatory) {
                    try { NativeBridge.respond(card,new JSONObject().put("decision","accept")); throw new AssertionError("Apps permission needs UI voucher"); }
                    catch (java.io.IOException expected) { check(expected.getMessage().equals("APPS_CONFIRMATION_REQUIRED"),"CLI cannot fabricate apps permission confirmation"); }
                    check(NativeBridge.hasPhoneQuestion(thread),"Missing voucher leaves apps card pending");
                    NativeBridge.respond(card,new JSONObject().put("decision","accept").put("arguments",args),"real-ui-voucher");
                } else NativeBridge.respond(card,new JSONObject().put("decision","accept").put("arguments",args));
                awaitReply(server,request);writes++;
                check(server.replies.get(request).getBoolean("success")&&MemoryBridge.appsWrites==writes&&MemoryBridge.lastAppsMethod.equals(action),"Accepted apps operation");
                check(MemoryBridge.lastAppsRequest.getString("packageName").equals("com.example.app")&&MemoryBridge.lastAppsRequest.getString("appIdentity").equals("a".repeat(64)),"Frozen target/installation");
                if (mandatory) {
                    JSONObject confirmation=MemoryBridge.lastAppsRequest.getJSONObject("confirmation");
                    check(confirmation.getString("key").equals(card)&&confirmation.getString("threadId").equals(thread)&&confirmation.getString("turnId").equals(turn),"Voucher bound to pending card/thread/turn");
                    int forged=id++;moduleRequest(server,call(forged,thread,turn,"apps",appsArgs(action)));
                    NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"),"forged");
                    awaitReply(server,forged);check(!server.replies.get(forged).getBoolean("success")&&MemoryBridge.appsWrites==writes,"Forged provider voucher rejected");
                }
                direct=id++;NativeBridge.executePhone(server,direct,call(direct,thread,turn,"apps",appsArgs(action)).getJSONObject("params"));
                awaitReply(server,direct);check(!server.replies.get(direct).getBoolean("success")&&MemoryBridge.appsWrites==writes,"Direct dispatch cannot bypass apps approval");
            }
            NativeBridge.setPhonePermission(thread,"ask");
            request=id++;moduleRequest(server,call(request,thread,turn,"apps",appsArgs(action)));
            NativeBridge.setPhonePermission(thread,"readOnly");
            if (mandatory) NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"),"real-ui-voucher");
            else NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
            awaitReply(server,request);check(!server.replies.get(request).getBoolean("success")&&MemoryBridge.appsWrites==writes,"Read-only transition blocks apps writes");
        }
        awaitCleanup();complete(thread,turn);NativeBridge.setPhonePermission(thread,"full");
        int request=id++;NativeBridge.executePhone(server::nativeReply,request,call(request,thread,turn,"apps",appsArgs("launch")).getJSONObject("params"),true);
        awaitReply(server,request);check(!server.replies.get(request).getBoolean("success")&&MemoryBridge.appsWrites==writes,"Inactive turn rejects apps mutation");
    }

    private static JSONObject quickActionsArgs(String action) {
        JSONObject args=new JSONObject().put("action",action);
        if(action.equals("screen_record_start"))args.put("title","Exact screen").put("maxDurationSeconds",30);
        if(action.equals("wallpaper_set"))args.put("mediaId",42).put("target","both");
        if(action.equals("clipboard_set"))args.put("text","safe text").put("label","Taku");
        return args;
    }
    private static void quickActionsPhonePermissions(CodexAppServer server) throws Exception {
        String thread="quick-actions-thread",turn="quick-actions-turn";start(thread,turn);
        int id=39000,writes=MemoryBridge.quickActionsWrites;
        for(String mode:new String[]{"full","ask","readOnly"}) {
            NativeBridge.setPhonePermission(thread,mode);
            for(String action:new String[]{"screen_record_status","clipboard_get","wallpaper_get"})
                for(String alias:new String[]{"quick_actions","taku_phone.quick_actions","taku_phone/quick_actions","taku_phone__quick_actions"}) {
                    int request=id++;moduleRequest(server,call(request,thread,turn,alias,quickActionsArgs(action)));awaitReply(server,request);
                    check(server.replies.get(request).getBoolean("success")&&!NativeBridge.hasPhoneQuestion(thread),"Quick actions observation in "+mode);
                }
        }
        for(String action:new String[]{"screenshot","screen_record_start","screen_record_stop","clipboard_set","clipboard_clear","wallpaper_set"}) {
            NativeBridge.setPhonePermission(thread,"readOnly");
            int request=id++;moduleRequest(server,call(request,thread,turn,"quick_actions",quickActionsArgs(action)));awaitReply(server,request);
            check(!server.replies.get(request).getBoolean("success"),"Read-only blocks "+action);
            int direct=id++;NativeBridge.executePhone(server,direct,call(direct,thread,turn,"quick_actions",quickActionsArgs(action)).getJSONObject("params"));awaitReply(server,direct);
            check(!server.replies.get(direct).getBoolean("success"),"Direct read-only blocked "+action);
            boolean mandatory=action.equals("screen_record_start")||action.equals("wallpaper_set");
            for(String mode:new String[]{"full","ask"}) {
                NativeBridge.setPhonePermission(thread,mode);JSONObject args=quickActionsArgs(action);
                if(!mandatory&&mode.equals("full")) {
                    request=id++;moduleRequest(server,call(request,thread,turn,"taku_phone.quick_actions",args));awaitReply(server,request);writes++;
                    check(server.replies.get(request).getBoolean("success")&&!NativeBridge.hasPhoneQuestion(thread),"Normal quick actions write in full");continue;
                }
                request=id++;moduleRequest(server,call(request,thread,turn,"taku_phone__quick_actions",args));
                check(NativeBridge.hasPhoneQuestion(thread)&&!server.replies.containsKey(request),"Quick actions approval "+action+" in "+mode);
                JSONObject pending=NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params");
                String details=pending.getJSONArray("approvalDetails").toString();
                if(action.equals("screen_record_start"))check(details.contains("Exact screen")&&details.contains("30")&&details.contains("Silent")&&details.contains("ScreenRecordings"),"Exact silent recording approval");
                if(action.equals("screen_record_stop"))check(details.contains("Exact screen")&&details.contains("session-1"),"Exact stop session");
                if(action.equals("wallpaper_set"))check(details.contains("Exact image.png")&&details.contains("external_primary")&&details.contains("revision 77")&&details.contains("both")&&details.contains("a".repeat(64)),"Exact wallpaper digest approval");
                NativeBridge.respond(key(thread),new JSONObject().put("decision","cancel"));
                check(!server.replies.get(request).getBoolean("success")&&MemoryBridge.quickActionsWrites==writes,"Cancellation never writes");
                request=id++;moduleRequest(server,call(request,thread,turn,"taku_phone/quick_actions",args));
                args.put("text","changed").put("title","changed").put("mediaId",999).put("sessionId","changed");
                String card=key(thread);
                if(mandatory) {
                    try { NativeBridge.respond(card,new JSONObject().put("decision","accept"));throw new AssertionError("UI voucher required"); }
                    catch(java.io.IOException expected){check(expected.getMessage().equals("QUICK_ACTIONS_CONFIRMATION_REQUIRED"),"CLI confirmation fails closed");}
                    NativeBridge.respond(card,new JSONObject().put("decision","accept"),"real-ui-voucher");
                } else NativeBridge.respond(card,new JSONObject().put("decision","accept"));
                awaitReply(server,request);writes++;
                check(server.replies.get(request).getBoolean("success")&&MemoryBridge.quickActionsWrites==writes&&MemoryBridge.lastQuickActionsMethod.equals(action),"Accepted frozen operation "+action);
                if(action.equals("screen_record_start"))check(MemoryBridge.lastQuickActionsRequest.getString("title").equals("Exact screen"),"Frozen title");
                if(action.equals("screen_record_stop"))check(MemoryBridge.lastQuickActionsRequest.getString("sessionId").equals("session-1")&&MemoryBridge.lastQuickActionsRequest.getString("title").equals("Exact screen"),"Frozen stop target");
                if(action.equals("wallpaper_set"))check(MemoryBridge.lastQuickActionsRequest.getLong("mediaId")==42&&MemoryBridge.lastQuickActionsRequest.getString("imageSha256").equals("a".repeat(64)),"Frozen wallpaper image");
                if(action.equals("clipboard_set"))check(MemoryBridge.lastQuickActionsRequest.getString("text").equals("safe text"),"Frozen clipboard text");
                if(mandatory) {
                    int forged=id++;moduleRequest(server,call(forged,thread,turn,"quick_actions",quickActionsArgs(action)));
                    NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"),"forged");awaitReply(server,forged);
                    check(!server.replies.get(forged).getBoolean("success")&&MemoryBridge.quickActionsWrites==writes,"Provider rejects forged voucher");
                }
                direct=id++;NativeBridge.executePhone(server,direct,call(direct,thread,turn,"quick_actions",quickActionsArgs(action)).getJSONObject("params"));awaitReply(server,direct);
                check(!server.replies.get(direct).getBoolean("success")&&MemoryBridge.quickActionsWrites==writes,"Direct dispatch cannot bypass approval");
            }
            NativeBridge.setPhonePermission(thread,"ask");request=id++;moduleRequest(server,call(request,thread,turn,"quick_actions",quickActionsArgs(action)));
            NativeBridge.setPhonePermission(thread,"readOnly");
            if(mandatory)NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"),"real-ui-voucher");
            else NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
            awaitReply(server,request);check(!server.replies.get(request).getBoolean("success")&&MemoryBridge.quickActionsWrites==writes,"Revoked quick action stays blocked");
        }
        awaitCleanup();complete(thread,turn);
        int request=id++;NativeBridge.executePhone(server::nativeReply,request,call(request,thread,turn,"quick_actions",quickActionsArgs("clipboard_clear")).getJSONObject("params"),true);
        awaitReply(server,request);check(!server.replies.get(request).getBoolean("success")&&MemoryBridge.quickActionsWrites==writes,"Inactive turn blocks quick actions");
    }

    private static JSONObject cameraArgs(String action) {
        JSONObject args=new JSONObject().put("action",action);
        if (action.equals("torch")) args.put("enabled",true);
        if (action.equals("capture_photo")) args.put("lens","front").put("flashMode","off").put("saveTo","taku");
        return args;
    }
    private static void cameraPhonePermissions(CodexAppServer server) throws Exception {
        String thread="camera-thread",turn="camera-turn";start(thread,turn);
        int id=34000,writes=MemoryBridge.cameraWrites;
        for (String mode:new String[]{"full","ask","readOnly"}) {
            NativeBridge.setPhonePermission(thread,mode);
            for (String action:new String[]{"status"}) for (String alias:new String[]{"camera","taku_phone.camera","taku_phone/camera","taku_phone__camera"}) {
                int request=id++;moduleRequest(server,call(request,thread,turn,alias,cameraArgs(action)));
                awaitReply(server,request);
                check(server.replies.get(request).getBoolean("success")&&!NativeBridge.hasPhoneQuestion(thread),"Camera observation in "+mode);
            }
        }
        for (String action:new String[]{"capture_photo","torch"}) {
            NativeBridge.setPhonePermission(thread,"readOnly");
            int request=id++;moduleRequest(server,call(request,thread,turn,"camera",cameraArgs(action)));
            awaitReply(server,request);check(!server.replies.get(request).getBoolean("success"),"Read-only camera write blocked");
            int direct=id++;NativeBridge.executePhone(server,direct,call(direct,thread,turn,"camera",cameraArgs(action)).getJSONObject("params"));
            awaitReply(server,direct);check(!server.replies.get(direct).getBoolean("success"),"Direct read-only camera blocked");
            for (String mode:new String[]{"full","ask"}) {
                boolean mandatory=action.equals("capture_photo");
                NativeBridge.setPhonePermission(thread,mode);
                JSONObject args=cameraArgs(action);
                if (!mandatory&&mode.equals("full")) {
                    request=id++;moduleRequest(server,call(request,thread,turn,"taku_phone.camera",args));
                    awaitReply(server,request);writes++;
                    check(server.replies.get(request).getBoolean("success")&&!NativeBridge.hasPhoneQuestion(thread),"Normal camera write in full");
                    continue;
                }
                request=id++;moduleRequest(server,call(request,thread,turn,"taku_phone__camera",args));
                check(NativeBridge.hasPhoneQuestion(thread)&&!server.replies.containsKey(request),"Camera approval in "+mode+": "+action);
                JSONObject pending=NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params");
                String details=pending.getJSONArray("approvalDetails").toString();
                check(pending.getString("reason").equals(CameraBridge.approvalReason(args)), "Camera prompt is the card title");
                if (action.equals("capture_photo")) check(pending.getJSONArray("approvalDetails").toList().equals(
                        List.of("Lens: front", "Flash mode: off", "Target folder: Pictures/Taku")), "Exact capture approval");
                else check(details.contains("on")&&details.contains("Camera ID: 0"),"Exact flashlight approval");
                check(MemoryBridge.cameraWrites==writes,"Preparing approval never opens camera or writes");
                NativeBridge.respond(key(thread),new JSONObject().put("decision",mode.equals("ask") ? "decline" : "cancel"));
                check(!NativeBridge.hasPhoneQuestion(thread) && !server.replies.get(request).getBoolean("success")
                        && MemoryBridge.cameraWrites == writes, "Declining closes the camera card without writing");
                request=id++;moduleRequest(server,call(request,thread,turn,"taku_phone/camera",args));
                args.put("lens","back").put("flashMode","on").put("saveTo","camera").put("enabled",false).put("cameraId","999");
                String card=key(thread);
                if (action.equals("capture_photo")) {
                    try { NativeBridge.respond(card,new JSONObject().put("decision","accept")); throw new AssertionError("Camera capture needs UI voucher"); }
                    catch (java.io.IOException expected) { check(expected.getMessage().equals("CAMERA_CONFIRMATION_REQUIRED"),"CLI cannot fabricate camera capture confirmation"); }
                    check(NativeBridge.hasPhoneQuestion(thread),"Missing voucher leaves camera card pending");
                    NativeBridge.respond(card,new JSONObject().put("decision","accept").put("arguments",new JSONObject().put("lens","back").put("enabled",false)),"real-ui-voucher");
                } else {
                    NativeBridge.respond(card,new JSONObject().put("decision","accept").put("arguments",new JSONObject().put("lens","back").put("enabled",false)));
                }
                awaitReply(server,request);writes++;
                check(server.replies.get(request).getBoolean("success")&&MemoryBridge.cameraWrites==writes&&MemoryBridge.lastCameraMethod.equals(action),"Accepted camera operation");
                if (action.equals("capture_photo")) {
                    check(MemoryBridge.lastCameraRequest.getString("lens").equals("front")&&MemoryBridge.lastCameraRequest.getString("flashMode").equals("off")&&MemoryBridge.lastCameraRequest.getString("saveTo").equals("taku"),"Frozen capture arguments");
                    JSONObject confirmation=MemoryBridge.lastCameraRequest.getJSONObject("confirmation");
                    check(confirmation.getString("key").equals(card)&&confirmation.getString("threadId").equals(thread)&&confirmation.getString("turnId").equals(turn),"Camera voucher tied to card/thread/turn");
                    int forged=id++;moduleRequest(server,call(forged,thread,turn,"camera",cameraArgs("capture_photo")));
                    NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"),"forged");
                    awaitReply(server,forged);check(!server.replies.get(forged).getBoolean("success")&&MemoryBridge.cameraWrites==writes,"Provider rejects forged camera voucher");
                }
                else check(MemoryBridge.lastCameraRequest.getString("cameraId").equals("0")&&MemoryBridge.lastCameraRequest.getBoolean("enabled"),"Frozen flashlight target and state");
                direct=id++;NativeBridge.executePhone(server,direct,call(direct,thread,turn,"camera",cameraArgs(action)).getJSONObject("params"));
                awaitReply(server,direct);check(!server.replies.get(direct).getBoolean("success")&&MemoryBridge.cameraWrites==writes,"Direct dispatch cannot bypass camera approval");
            }
            NativeBridge.setPhonePermission(thread,"ask");
            request=id++;moduleRequest(server,call(request,thread,turn,"camera",cameraArgs(action)));
            NativeBridge.setPhonePermission(thread,"readOnly");
            if (action.equals("capture_photo")) NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"),"real-ui-voucher");
            else NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
            awaitReply(server,request);check(!server.replies.get(request).getBoolean("success")&&MemoryBridge.cameraWrites==writes,"Read-only transition blocks camera writes");
        }
        awaitCleanup();complete(thread,turn);
    }

    private static JSONObject batch3Args(String tool, String action) {
        JSONObject args=new JSONObject().put("action",action);
        if(tool.equals("camera")) args.put("lens","front").put("durationSeconds",5).put("withAudio",false).put("saveTo","taku");
        if(tool.equals("calls")) args.put("callId",42);
        if(tool.equals("sms")) args.put("contactId",42).put("mediaId",7).put("body","Exact caption");
        if(tool.equals("recorder")&&action.equals("play")) args.put("recordingId",42).put("positionMs",100);
        return args;
    }
    private static int batch3Writes(String tool) {
        return switch(tool){case "camera"->MemoryBridge.cameraWrites;case "calls"->MemoryBridge.callsPlaced;case "sms"->MemoryBridge.mmsSent;default->MemoryBridge.recorderWrites;};
    }
    private static void batch3PhonePermissions(CodexAppServer server)throws Exception {
        int id=51000;
        for(String[] operation:new String[][]{{"camera","record_video"},{"calls","place_call"},{"sms","send_mms"},{"recorder","play"},{"recorder","pause"},{"recorder","stop_playback"}}) {
            String tool=operation[0],action=operation[1],thread="batch3-"+action,turn="batch3-turn";start(thread,turn);
            boolean voucher=!tool.equals("recorder");int writes=batch3Writes(tool);
            NativeBridge.setPhonePermission(thread,"readOnly");
            int request=id++;moduleRequest(server,call(request,thread,turn,tool,batch3Args(tool,action)));awaitReply(server,request);
            check(!server.replies.get(request).getBoolean("success")&&batch3Writes(tool)==writes,"New action blocked readOnly: "+action);
            if(tool.equals("recorder")) {
                int read=id++;moduleRequest(server,call(read,thread,turn,tool,new JSONObject().put("action","playback_status")));awaitReply(server,read);
                check(server.replies.get(read).getBoolean("success"),"Playback observation allowed readOnly");
            }
            for(String mode:new String[]{"ask","full"}) {
                NativeBridge.setPhonePermission(thread,mode);
                request=id++;JSONObject mutable=batch3Args(tool,action);
                moduleRequest(server,call(request,thread,turn,"taku_phone."+tool,mutable));
                if(!voucher&&mode.equals("full")) {
                    awaitReply(server,request);writes++;
                    check(server.replies.get(request).getBoolean("success")&&!NativeBridge.hasPhoneQuestion(thread),"Playback full executes directly");continue;
                }
                check(NativeBridge.hasPhoneQuestion(thread)&&batch3Writes(tool)==writes,"Native approval before effects: "+action+"/"+mode);
                JSONObject frozen=NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params").getJSONObject("arguments");
                if(tool.equals("calls"))check(!frozen.has("callId")&&frozen.getString("number").equals("+12025550123"),"Call ID replaced by frozen number");
                if(tool.equals("sms"))check(!frozen.has("contactId")&&frozen.getString("attachmentSha256").equals("a".repeat(64)),"MMS address and digest frozen");
                if(tool.equals("camera"))check(!frozen.getBoolean("withAudio"),"Silent setting frozen");
                NativeBridge.respond(key(thread),new JSONObject().put("decision","cancel"));
                check(batch3Writes(tool)==writes&&!server.replies.get(request).getBoolean("success"),"Cancellation has no side effects");
                request=id++;moduleRequest(server,call(request,thread,turn,tool,batch3Args(tool,action)));
                String card=key(thread);
                if(voucher) {
                    try{NativeBridge.respond(card,new JSONObject().put("decision","accept"));throw new AssertionError("Missing voucher accepted");}
                    catch(java.io.IOException expected){check(expected.getMessage().endsWith("CONFIRMATION_REQUIRED"),"Mandatory provider voucher");}
                    NativeBridge.respond(card,new JSONObject().put("decision","accept"),"real-ui-voucher");
                }else NativeBridge.respond(card,new JSONObject().put("decision","accept"));
                awaitReply(server,request);writes++;
                check(server.replies.get(request).getBoolean("success")&&batch3Writes(tool)==writes,"Exactly one approved dispatch: "+action);
                if(voucher) {
                    JSONObject sent=tool.equals("camera")?MemoryBridge.lastCameraRequest:tool.equals("calls")?MemoryBridge.lastCallsRequest:MemoryBridge.lastSmsRequest;
                    check(sent.getJSONObject("confirmation").getString("key").equals(card),"Card-bound voucher forwarded");
                    int forged=id++;moduleRequest(server,call(forged,thread,turn,tool,batch3Args(tool,action)));
                    NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"),"forged");awaitReply(server,forged);
                    check(!server.replies.get(forged).getBoolean("success")&&batch3Writes(tool)==writes,"Forged voucher rejected at provider");
                }
                int direct=id++;NativeBridge.executePhone(server,direct,call(direct,thread,turn,tool,batch3Args(tool,action)).getJSONObject("params"));awaitReply(server,direct);
                check(!server.replies.get(direct).getBoolean("success")&&batch3Writes(tool)==writes,"Direct dispatch cannot bypass approval");
            }
            NativeBridge.setPhonePermission(thread,"ask");request=id++;
            moduleRequest(server,call(request,thread,turn,tool,batch3Args(tool,action)));
            NativeBridge.setPhonePermission(thread,"readOnly");
            if(voucher)NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"),"real-ui-voucher");
            else NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
            awaitReply(server,request);check(!server.replies.get(request).getBoolean("success")&&batch3Writes(tool)==writes,"Live readOnly recheck: "+action);
            NativeBridge.setPhonePermission(thread,"full");complete(thread,turn);
            int inactive=id++;NativeBridge.executePhone(server::nativeReply,inactive,call(inactive,thread,turn,tool,batch3Args(tool,action)).getJSONObject("params"),true);awaitReply(server,inactive);
            check(!server.replies.get(inactive).getBoolean("success")&&batch3Writes(tool)==writes,"Inactive turn fails before effects: "+action);
        }
        awaitCleanup();
    }

    private static JSONObject mediaArgs(String action) {
        JSONObject args = new JSONObject().put("action", action);
        if (action.equals("play_track")) args.put("trackId", 42);
        return args;
    }
    private static void mediaPhonePermissions(CodexAppServer server) throws Exception {
        String thread="media-thread", turn="media-turn"; start(thread,turn);
        int id=31000, expected=PhoneNativeTools.executions.get(), writes=MemoryBridge.mediaWrites;
        for (String mode : new String[]{"readOnly", "ask", "full"}) {
            NativeBridge.setPhonePermission(thread,mode);
            for (String action : new String[]{"tracks", "albums", "artists", "now_playing"}) {
                for (String alias : new String[]{"media", "taku_phone.media", "taku_phone/media", "taku_phone__media"}) {
                    int request=id++;
                    moduleRequest(server,call(request,thread,turn,alias,mediaArgs(action)));
                    awaitReply(server,request);
                    check(server.replies.get(request).getBoolean("success")&&!NativeBridge.hasPhoneQuestion(thread),"Media read " + action + " in " + mode + " via " + alias);
                    expected++;
                }
            }
        }
        for (String action : new String[]{"play", "pause", "next", "previous", "stop", "play_track"}) {
            JSONObject args=mediaArgs(action);
            NativeBridge.setPhonePermission(thread,"readOnly");
            int request=id++;
            moduleRequest(server,call(request,thread,turn,"taku_phone.media",args));
            awaitReply(server,request);check(!server.replies.get(request).getBoolean("success"),"Read-only media write blocked");
            int direct=id++;
            NativeBridge.executePhone(server,direct,call(direct,thread,turn,"media",args).getJSONObject("params"));
            awaitReply(server,direct);check(!server.replies.get(direct).getBoolean("success"),"Direct read-only media write blocked");
            NativeBridge.setPhonePermission(thread,"ask"); direct=id++;
            NativeBridge.executePhone(server,direct,call(direct,thread,turn,"media",args).getJSONObject("params"));
            awaitReply(server,direct);check(!server.replies.get(direct).getBoolean("success"),"Direct media write cannot bypass ask");
            request=id++;
            moduleRequest(server,call(request,thread,turn,"taku_phone__media",args));
            check(NativeBridge.hasPhoneQuestion(thread),"Media asks in ask mode");
            String details=NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params").getJSONArray("approvalDetails").toString();
            check(details.contains(action)&&details.contains("Local Song")&&details.contains("Artist")&&details.contains("Album")
                    &&details.contains("123456")&&details.contains("org.lineageos.twelve"),"Media approval has actual track and target player");
            NativeBridge.respond(key(thread),new JSONObject().put("decision","cancel"));
            check(!server.replies.get(request).getBoolean("success")&&MemoryBridge.mediaWrites==writes,"Cancelled media command never executes");
            request=id++;
            moduleRequest(server,call(request,thread,turn,"taku_phone/media",args));
            args.put("packageName","wrong.player").put("trackId",99);
            NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
            awaitReply(server,request);check(server.replies.get(request).getBoolean("success"),"Approved media command executes");expected++;writes++;
            check(MemoryBridge.lastMediaMethod.equals(action)&&MemoryBridge.lastMediaRequest.getString("packageName").equals("org.lineageos.twelve"),"Approval pins player");
            if(action.equals("play_track"))check(MemoryBridge.lastMediaRequest.getInt("trackId")==42,"Approval freezes track");
            NativeBridge.setPhonePermission(thread,"full");request=id++;
            moduleRequest(server,call(request,thread,turn,"media",mediaArgs(action)));
            awaitReply(server,request);check(server.replies.get(request).getBoolean("success")&&!NativeBridge.hasPhoneQuestion(thread),"Media runs without card in full mode");expected++;writes++;
        }
        NativeBridge.setPhonePermission(thread,"ask");int request=id++;
        moduleRequest(server,call(request,thread,turn,"media",mediaArgs("play_track")));
        NativeBridge.setPhonePermission(thread,"readOnly");NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
        awaitReply(server,request);check(!server.replies.get(request).getBoolean("success"),"Read-only transition blocks pending media");
        awaitCleanup();check(PhoneNativeTools.executions.get()==expected&&MemoryBridge.mediaWrites==writes,"Only authorized media operations dispatch");
        complete(thread,turn);
    }

    private static JSONObject weatherArgs(String action) {
        JSONObject args = new JSONObject().put("action", action);
        if (action.equals("search_cities")) args.put("query", "  São Paulo 上海 " + "q".repeat(70));
        if (action.equals("set_location")) args.put("city", "上海").put("latitude", 31.23).put("longitude", 121.47);
        return args;
    }
    private static void weatherPhonePermissions(CodexAppServer server) throws Exception {
        String thread = "weather-thread", turn = "weather-turn";
        start(thread, turn);
        int id = 35000, expected = PhoneNativeTools.executions.get(), writes = MemoryBridge.weatherWrites;
        for (String mode : new String[]{"readOnly", "ask", "full"}) {
            NativeBridge.setPhonePermission(thread, mode);
            for (String alias : new String[]{"weather", "taku_phone.weather", "taku_phone/weather", "taku_phone__weather"}) {
                int request = id++;
                moduleRequest(server, call(request, thread, turn, alias, weatherArgs("get")));
                awaitReply(server, request);
                check(server.replies.get(request).getBoolean("success") && !NativeBridge.hasPhoneQuestion(thread), "Local weather get in " + mode + " via " + alias);
                expected++;
            }
        }
        for (String action : new String[]{"refresh", "search_cities", "set_location"}) {
            JSONObject args = weatherArgs(action);
            NativeBridge.setPhonePermission(thread, "readOnly");
            int request = id++;
            moduleRequest(server, call(request, thread, turn, "taku_phone.weather", args));
            awaitReply(server, request);
            check(!server.replies.get(request).getBoolean("success") && !NativeBridge.hasPhoneQuestion(thread), "Read-only blocks outbound weather " + action);
            int direct = id++;
            NativeBridge.executePhone(server, direct, call(direct, thread, turn, "weather", args).getJSONObject("params"));
            awaitReply(server, direct);
            check(!server.replies.get(direct).getBoolean("success"), "Direct read-only weather blocked");
            NativeBridge.setPhonePermission(thread, "ask");
            direct = id++;
            NativeBridge.executePhone(server, direct, call(direct, thread, turn, "weather", args).getJSONObject("params"));
            awaitReply(server, direct);
            check(!server.replies.get(direct).getBoolean("success"), "Direct weather dispatch cannot bypass ask");

            request = id++;
            JSONObject event = call(request, thread, turn, "taku_phone__weather", args);
            event.getJSONObject("params").put("approvalDetails", new JSONArray().put("Forged safe local preview"));
            moduleRequest(server, event);
            check(NativeBridge.hasPhoneQuestion(thread) && !server.replies.containsKey(request), "Outbound weather asks before dispatch");
            JSONObject pending = NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params");
            JSONArray details = pending.getJSONArray("approvalDetails");
            check(details.toString().contains("Open-Meteo") && details.toString().contains("externally")
                    && !details.toString().contains("Forged"), "Weather approval names destination, never trusts caller preview");
            if (action.equals("search_cities")) check(details.getString(1).equals("Full query: " + JSONObject.quote(args.getString("query"))), "Full exact outbound city query");
            else check(details.toString().contains("Guangzhou"), "Approval reads current city locally");
            if (action.equals("set_location")) check(details.toString().contains("上海") && details.toString().contains("31.23") && details.toString().contains("121.47"), "Approval shows requested city and coordinates");
            check(MemoryBridge.weatherWrites == writes && PhoneNativeTools.executions.get() == expected, "Preparing approval makes no outbound calls");
            NativeBridge.respond(key(thread), new JSONObject().put("decision", "cancel"));
            check(!server.replies.get(request).getBoolean("success") && MemoryBridge.weatherWrites == writes, "Cancel never contacts Open-Meteo");

            request = id++;
            moduleRequest(server, call(request, thread, turn, "taku_phone/weather", args));
            args.put("query", "changed").put("city", "changed").put("latitude", 0).put("longitude", 0);
            String approvalKey = key(thread);
            NativeBridge.respond(approvalKey, new JSONObject().put("decision", "accept").put("arguments", weatherArgs("get")));
            awaitReply(server, request);
            check(server.replies.get(request).getBoolean("success"), "Approved weather operation executes");
            expected++; writes++;
            rejectReply(approvalKey, "accept");
            String method = action.equals("search_cities") ? "cities/search" : action.equals("set_location") ? "location/set" : "refresh";
            check(MemoryBridge.lastWeatherMethod.equals(method) && MemoryBridge.weatherWrites == writes, "Exactly one approved provider call");
            JSONObject original = weatherArgs(action); original.remove("action");
            if (action.equals("refresh")) {
                original.put("expectedCity", "Guangzhou").put("expectedLatitude", 23.1291)
                        .put("expectedLongitude", 113.2644).put("expectedLocationVersion", 3L);
            }
            check(MemoryBridge.lastWeatherRequest.similar(original), "Approval freezes exact arguments despite caller/reply mutations");

            NativeBridge.setPhonePermission(thread, "full");
            request = id++;
            moduleRequest(server, call(request, thread, turn, "weather", weatherArgs(action)));
            awaitReply(server, request);
            check(server.replies.get(request).getBoolean("success") && !NativeBridge.hasPhoneQuestion(thread), "Full mode permits weather without a card");
            expected++; writes++;
            NativeBridge.setPhonePermission(thread, "ask");
            request = id++;
            moduleRequest(server, call(request, thread, turn, "weather", weatherArgs(action)));
            NativeBridge.setPhonePermission(thread, "readOnly");
            NativeBridge.respond(key(thread), new JSONObject().put("decision", "accept"));
            awaitReply(server, request);
            check(!server.replies.get(request).getBoolean("success") && MemoryBridge.weatherWrites == writes, "Read-only transition blocks pending weather " + action);
        }
        NativeBridge.setPhonePermission(thread, "ask");
        int invalid = id++;
        moduleRequest(server, call(invalid, thread, turn, "weather", weatherArgs("search_cities").put("query", "bad\nquery")));
        awaitReply(server, invalid);
        check(!server.replies.get(invalid).getBoolean("success") && !NativeBridge.hasPhoneQuestion(thread), "Invalid query never queues approval");
        Connectors.shared().recordUse(thread);
        try {
            NativeBridge.setPhonePermission(thread, "readOnly");
            int read = id++;
            moduleRequest(server, call(read, thread, turn, "weather", weatherArgs("get")));
            awaitReply(server, read); expected++;
            check(server.replies.get(read).getBoolean("success"), "Connected-app conversation may still read local weather");
            for (String action : new String[]{"refresh", "search_cities", "set_location"}) {
                int request = id++;
                moduleRequest(server, call(request, thread, turn, "weather", weatherArgs(action)));
                awaitReply(server, request);
                check(!server.replies.get(request).getBoolean("success"), "Connected read-only data cannot leave via weather");
            }
        } finally { Connectors.shared().forgetDeletedThread(thread); }
        awaitCleanup();
        check(PhoneNativeTools.executions.get() == expected && MemoryBridge.weatherWrites == writes, "Only authorized weather operations dispatched");
        complete(thread, turn);
    }

    private static void notificationsPhonePermissions(CodexAppServer server) throws Exception {
        String thread="notifications-thread", turn="notifications-turn"; start(thread,turn);
        int id=24000, writes=MemoryBridge.notificationWrites;
        for (String mode : new String[]{"readOnly", "ask", "full"}) {
            NativeBridge.setPhonePermission(thread,mode);
            for (String action : new String[]{"status", "list", "get"}) {
                for (String alias : new String[]{"notifications", "taku_phone.notifications", "taku_phone/notifications", "taku_phone__notifications"}) {
                    int request=id++;
                    moduleRequest(server,call(request,thread,turn,alias,notificationArgs(action)));
                    awaitReply(server,request);
                    check(server.replies.get(request).getBoolean("success")&&!NativeBridge.hasPhoneQuestion(thread),"Notification read routes without approval in "+mode);
                }
            }
        }
        NativeBridge.setPhonePermission(thread,"readOnly");
        for (String action : new String[]{"dismiss", "act", "reply", "unknown"}) {
            int request=id++;
            moduleRequest(server,call(request,thread,turn,"taku_phone.notifications",notificationArgs(action)));
            awaitReply(server,request);
            check(!server.replies.get(request).getBoolean("success")&&!NativeBridge.hasPhoneQuestion(thread),"Read-only blocks notification mutation "+action);
        }
        for (String mode : new String[]{"full", "ask"}) {
            NativeBridge.setPhonePermission(thread,mode);
            for (String action : new String[]{"dismiss", "act", "reply"}) {
                JSONObject args=notificationArgs(action);
                int request=id++;
                moduleRequest(server,call(request,thread,turn,"taku_phone__notifications",args));
                check(!server.replies.containsKey(request)&&NativeBridge.hasPhoneQuestion(thread),"Every notification write asks in "+mode+": "+action);
                JSONObject pending=NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params");
                String details=pending.getJSONArray("approvalDetails").toString();
                check(details.contains("Chat")&&details.contains("Lunch plan"),"Approval shows authoritative app/title");
                if (action.equals("dismiss")) check(pending.getString("reason").equals("Dismiss this notification?")
                        && pending.getJSONArray("approvalDetails").toList().equals(List.of("App: Chat (org.chat)", "Notification: Lunch plan")),
                        "Dismiss approval asks once and shows only the target");
                else check(details.contains(action.equals("reply")?"Send reply":"Mark read"),"Approval shows exact button");
                if (action.equals("reply")) check(pending.getJSONArray("approvalDetails").getString(3).equals("Full reply text:\n"+args.getString("text")),"Approval shows full reply");
                NativeBridge.respond(key(thread),new JSONObject().put("decision",mode.equals("ask") ? "decline" : "cancel"));
                check(!NativeBridge.hasPhoneQuestion(thread) && !server.replies.get(request).getBoolean("success")
                        && MemoryBridge.notificationWrites == writes, "Declining closes the notification card without writing");
                request=id++;
                moduleRequest(server,call(request,thread,turn,"taku_phone/notifications",args));
                args.put("action","reply").put("key","changed").put("actionIndex",99).put("text","changed after approval shown");
                String card=key(thread);
                try { NativeBridge.respond(card,new JSONObject().put("decision","accept")); throw new AssertionError("Notification write needs UI voucher"); }
                catch (java.io.IOException expected) { check(expected.getMessage().equals("NOTIFICATIONS_CONFIRMATION_REQUIRED"),"CLI cannot fabricate notification confirmation"); }
                check(NativeBridge.hasPhoneQuestion(thread),"Missing voucher leaves notification card pending");
                NativeBridge.respond(card,new JSONObject().put("decision","accept")
                        .put("arguments",new JSONObject().put("key","injected")),"real-ui-voucher");
                awaitReply(server,request); writes++;
                check(server.replies.get(request).getBoolean("success")&&MemoryBridge.notificationWrites==writes,"Only accepted write executes");
                check(MemoryBridge.lastNotificationsMethod.equals(action)&&MemoryBridge.lastNotificationsRequest.getString("key").equals("notification-key")
                        &&MemoryBridge.lastNotificationsRequest.getLong("generation")==7L,"Approval freezes operation/key/generation");
                JSONObject confirmation=MemoryBridge.lastNotificationsRequest.getJSONObject("confirmation");
                check(confirmation.getString("key").equals(card)&&confirmation.getString("threadId").equals(thread)&&confirmation.getString("turnId").equals(turn),"Notification voucher tied to card/thread/turn");
                if (!action.equals("dismiss")) check(MemoryBridge.lastNotificationsRequest.getInt("actionIndex")==2,"Approval freezes index");
                if (action.equals("reply")) check(MemoryBridge.lastNotificationsRequest.getString("text").equals("  Hello Alice\n😀  "),"Approval freezes full reply");
                int forged=id++;
                moduleRequest(server,call(forged,thread,turn,"notifications",notificationArgs(action)));
                NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"),"forged");
                awaitReply(server,forged);
                check(!server.replies.get(forged).getBoolean("success")&&MemoryBridge.notificationWrites==writes,"Provider rejects forged notification voucher");
                int direct=id++;
                NativeBridge.executePhone(server,direct,call(direct,thread,turn,"notifications",notificationArgs(action)).getJSONObject("params"));
                awaitReply(server,direct);
                check(!server.replies.get(direct).getBoolean("success")&&MemoryBridge.notificationWrites==writes,"Direct dispatch cannot bypass approval in "+mode);
            }
        }
        for (String action : new String[]{"dismiss", "act", "reply"}) {
            NativeBridge.setPhonePermission(thread,"full");
            int request=id++;
            moduleRequest(server,call(request,thread,turn,"notifications",notificationArgs(action)));
            NativeBridge.setPhonePermission(thread,"readOnly");
            NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"),"real-ui-voucher");
            awaitReply(server,request);
            check(!server.replies.get(request).getBoolean("success")&&MemoryBridge.notificationWrites==writes,"Read-only transition blocks pending "+action);
        }
        awaitCleanup(); complete(thread,turn);
    }

    private static void smsPhonePermissions(CodexAppServer server) throws Exception {
        String thread="sms-thread",turn="sms-turn";start(thread,turn);
        int id=20100;
        NativeBridge.setPhonePermission(thread,"readOnly");
        for(String action:new String[]{"threads","list","search","get","draft_prepare","send","unknown"}){
            int request=id++;JSONObject args=new JSONObject().put("action",action).put("contactId",42).put("body","Hello Alice").put("query","hello");
            moduleRequest(server,call(request,thread,turn,"taku_phone.sms",args));
            awaitReply(server,request);
            check(server.replies.get(request).getBoolean("success")==SmsBridge.observation(args),"SMS read-only gate: "+action);
        }
        for(String mode:new String[]{"ask","full"}){
            NativeBridge.setPhonePermission(thread,mode);
            for(String action:new String[]{"draft_prepare","send"}){
                JSONObject args=new JSONObject().put("action",action).put("contactId",42).put("body","Hello Alice");
                int request=id++;
                moduleRequest(server,call(request,thread,turn,"taku_phone__sms",args));
                JSONObject pending=NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params");
                check(pending.getJSONArray("approvalDetails").toString().contains("Alice")
                        &&pending.getJSONArray("approvalDetails").toString().contains("0123")
                        &&pending.getJSONArray("approvalDetails").toString().contains("Hello Alice"),"Full SMS approval details in "+mode);
                check(pending.getJSONObject("arguments").getString("address").equals("+12025550123")
                        &&!pending.getJSONObject("arguments").has("contactId"),"Approval pins resolved recipient");
                NativeBridge.respond(key(thread),new JSONObject().put("decision","cancel"));
                check(!server.replies.get(request).getBoolean("success"),"SMS cancellation never dispatches");
                request=id++;
                moduleRequest(server,call(request,thread,turn,"sms",args));
                String card=key(thread);
                if(action.equals("send")){
                    try{NativeBridge.respond(card,new JSONObject().put("decision","accept"));throw new AssertionError("SMS approval needs UI voucher");}
                    catch(java.io.IOException expected){check(expected.getMessage().equals("SMS_CONFIRMATION_REQUIRED"),"CLI approval cannot fabricate confirmation");}
                    check(NativeBridge.hasPhoneQuestion(thread),"Missing voucher leaves card pending");
                    NativeBridge.respond(card,new JSONObject().put("decision","accept"),"real-ui-voucher");
                }else NativeBridge.respond(card,new JSONObject().put("decision","accept"));
                awaitReply(server,request);check(server.replies.get(request).getBoolean("success"),"Approved SMS action dispatches: "+action);
                if(action.equals("send")){
                    JSONObject confirmation=MemoryBridge.lastSmsRequest.getJSONObject("confirmation");
                    check(confirmation.getString("key").equals(card)&&confirmation.getString("threadId").equals(thread)
                            &&confirmation.getString("turnId").equals(turn),"UI voucher tied to pending card/thread/turn");
                }
            }
        }
        JSONObject args=new JSONObject().put("action","send").put("address","+12025550123").put("body","Hello Alice");
        int forged=id++;moduleRequest(server,call(forged,thread,turn,"sms",args));
        NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"),"forged");
        awaitReply(server,forged);check(!server.replies.get(forged).getBoolean("success"),"Execution-side provider rejects forged token");
        int direct=id++;NativeBridge.executePhone(server,direct,call(direct,thread,turn,"sms",args).getJSONObject("params"));
        awaitReply(server,direct);check(!server.replies.get(direct).getBoolean("success"),"Direct dispatch cannot bypass native approval");
        int changed=id++;moduleRequest(server,call(changed,thread,turn,"sms",args));
        NativeBridge.setPhonePermission(thread,"readOnly");
        NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"),"real-ui-voucher");
        awaitReply(server,changed);check(!server.replies.get(changed).getBoolean("success"),"Read-only transition blocks queued SMS send");
        awaitCleanup();complete(thread,turn);
    }

    private static void photosPhonePermissions(CodexAppServer server) throws Exception {
        String thread="photos-thread",turn="photos-turn";start(thread,turn);
        int id=20000,before=PhoneNativeTools.executions.get();
        NativeBridge.setPhonePermission(thread,"readOnly");
        for(String action:new String[]{"list","get","albums","favorite","trash","restore","save","create_album","move","unknown"}){
            int request=id++;JSONObject args=new JSONObject().put("action",action).put("mediaId",42).put("favorite",true);
            moduleRequest(server,call(request,thread,turn,"taku_phone.photos",args));
            awaitReply(server,request);
            check(server.replies.get(request).getBoolean("success")==PhotosBridge.observation(args),"Photos read-only gate: "+action);
        }
        awaitCleanup();check(PhoneNativeTools.executions.get()==before+3,"Only three photos reads dispatch in read-only mode");
        for(String mode:new String[]{"ask","full"}){
            NativeBridge.setPhonePermission(thread,mode);
            for(String action:new String[]{"trash","save"}){
                JSONObject args=new JSONObject().put("action",action).put("mediaId",42).put("mediaType","image")
                        .put("sourcePath","/data/local/agentos/work/result.png").put("album","旅行");
                int request=id++;
                moduleRequest(server,call(request,thread,turn,"taku_phone__photos",args));
                check(!server.replies.containsKey(request)&&NativeBridge.hasPhoneQuestion(thread),"Photos mandatory approval in "+mode+": "+action);
                String details=NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params").getJSONArray("approvalDetails").toString();
                check(action.equals("trash")?details.contains("Trip.jpg")&&details.contains("12345")&&details.contains("image/jpeg")
                        :details.contains("/data/local/agentos/work/result.png")&&details.contains("旅行"),"Exact media/source approval details");
                NativeBridge.respond(key(thread),new JSONObject().put("decision","cancel"));
                check(!server.replies.get(request).getBoolean("success"),"Cancelled photo mutation never dispatches");
                request=id++;
                moduleRequest(server,call(request,thread,turn,"taku_phone/photos",args));
                NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
                awaitReply(server,request);check(server.replies.get(request).getBoolean("success"),"Accepted photo mutation dispatches");
                int direct=id++;
                NativeBridge.executePhone(server,direct,call(direct,thread,turn,"photos",args).getJSONObject("params"));
                awaitReply(server,direct);check(!server.replies.get(direct).getBoolean("success"),"Direct dispatch cannot bypass photo approval");
            }
        }
        for(String action:new String[]{"favorite","restore"}){
            JSONObject args=new JSONObject().put("action",action).put("mediaId",42).put("favorite",false);
            NativeBridge.setPhonePermission(thread,"ask");
            int request=id++;
            moduleRequest(server,call(request,thread,turn,"photos",args));
            check(!server.replies.containsKey(request)&&NativeBridge.hasPhoneQuestion(thread),action+" asks in ask mode");
            NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
            awaitReply(server,request);check(server.replies.get(request).getBoolean("success"),"Accepted "+action);
            NativeBridge.setPhonePermission(thread,"full");
            request=id++;
            moduleRequest(server,call(request,thread,turn,"photos",args));
            awaitReply(server,request);check(server.replies.get(request).getBoolean("success"),action+" runs in full mode");
        }
        for(String action:new String[]{"favorite","trash","restore","save"}){
            JSONObject args=new JSONObject().put("action",action).put("mediaId",42).put("favorite",true)
                    .put("sourcePath","/data/local/agentos/tmp/result.png");
            NativeBridge.setPhonePermission(thread,"ask");
            int request=id++;
            moduleRequest(server,call(request,thread,turn,"photos",args));
            NativeBridge.setPhonePermission(thread,"readOnly");
            NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
            awaitReply(server,request);check(!server.replies.get(request).getBoolean("success"),"Read-only transition prevents queued "+action);
            int direct=id++;
            NativeBridge.executePhone(server,direct,call(direct,thread,turn,"photos",args).getJSONObject("params"));
            awaitReply(server,direct);check(!server.replies.get(direct).getBoolean("success"),"Read-only direct dispatch rejects "+action);
        }
        awaitCleanup();check(PhoneNativeTools.executions.get()==before+11,"Only approved/authorized photo operations dispatched");
        complete(thread,turn);
    }

    private static void clockPhonePermissions(CodexAppServer server) throws Exception {
        String thread="clock-thread",turn="clock-turn";start(thread,turn);
        int id=21000,before=PhoneNativeTools.executions.get();
        NativeBridge.setPhonePermission(thread,"readOnly");
        for(String action:new String[]{"list_alarms","get_alarm","next_alarm","list_timers","create_alarm","update_alarm","toggle_alarm","delete_alarm","set_timer","dismiss_timer","unknown"}){
            int request=id++;JSONObject args=new JSONObject().put("action",action).put("alarmId",42).put("enabled",true);
            moduleRequest(server,call(request,thread,turn,"taku_phone.clock",args));
            awaitReply(server,request);
            check(server.replies.get(request).getBoolean("success")==ClockBridge.observation(args),"Clock read-only gate: "+action);
        }
        awaitCleanup();check(PhoneNativeTools.executions.get()==before+4,"Only four clock reads dispatch in read-only mode");
        for(String mode:new String[]{"ask","full"}){
            NativeBridge.setPhonePermission(thread,mode);
            JSONObject args=new JSONObject().put("action","delete_alarm").put("alarmId",42);
            int request=id++;
            moduleRequest(server,call(request,thread,turn,"taku_phone__clock",args));
            check(!server.replies.containsKey(request)&&NativeBridge.hasPhoneQuestion(thread),"Clock deletion always asks in "+mode);
            String details=NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params").getJSONArray("approvalDetails").toString();
            check(details.contains("07:30")&&details.contains("mon")&&details.contains("Wake up"),"Clock deletion shows current time/days/label");
            NativeBridge.respond(key(thread),new JSONObject().put("decision","cancel"));
            check(!server.replies.get(request).getBoolean("success"),"Cancelled alarm deletion never dispatches");
            request=id++;
            moduleRequest(server,call(request,thread,turn,"taku_phone/clock",args));
            NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
            awaitReply(server,request);check(server.replies.get(request).getBoolean("success"),"Accepted alarm deletion dispatches");
            int direct=id++;
            NativeBridge.executePhone(server,direct,call(direct,thread,turn,"clock",args).getJSONObject("params"));
            awaitReply(server,direct);check(!server.replies.get(direct).getBoolean("success"),"Direct dispatch cannot bypass deletion approval");
        }
        for(String action:new String[]{"create_alarm","update_alarm","toggle_alarm","set_timer","dismiss_timer"}){
            JSONObject args=new JSONObject().put("action",action).put("alarmId",42).put("hour",8).put("minutes",0)
                    .put("enabled",false).put("label","Tea").put("durationSeconds",90);
            NativeBridge.setPhonePermission(thread,"ask");
            int direct=id++;
            NativeBridge.executePhone(server,direct,call(direct,thread,turn,"clock",args).getJSONObject("params"));
            awaitReply(server,direct);check(!server.replies.get(direct).getBoolean("success"),"Ask mode direct dispatch blocked: "+action);
            int request=id++;
            moduleRequest(server,call(request,thread,turn,"clock",args));
            check(!server.replies.containsKey(request)&&NativeBridge.hasPhoneQuestion(thread),action+" asks in ask mode");
            NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
            awaitReply(server,request);check(server.replies.get(request).getBoolean("success"),"Accepted "+action);
            NativeBridge.setPhonePermission(thread,"full");
            request=id++;
            moduleRequest(server,call(request,thread,turn,"clock",args));
            awaitReply(server,request);check(server.replies.get(request).getBoolean("success"),action+" runs in full mode");
        }
        for(String action:new String[]{"create_alarm","update_alarm","toggle_alarm","delete_alarm","set_timer","dismiss_timer"}){
            JSONObject args=new JSONObject().put("action",action).put("alarmId",42).put("enabled",true)
                    .put("hour",8).put("minutes",0).put("durationSeconds",90);
            NativeBridge.setPhonePermission(thread,"ask");
            int request=id++;
            moduleRequest(server,call(request,thread,turn,"clock",args));
            NativeBridge.setPhonePermission(thread,"readOnly");
            NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
            awaitReply(server,request);check(!server.replies.get(request).getBoolean("success"),"Read-only transition prevents queued "+action);
            int direct=id++;
            NativeBridge.executePhone(server,direct,call(direct,thread,turn,"clock",args).getJSONObject("params"));
            awaitReply(server,direct);check(!server.replies.get(direct).getBoolean("success"),"Read-only direct dispatch rejects "+action);
        }
        awaitCleanup();check(PhoneNativeTools.executions.get()==before+16,"Only approved/authorized clock operations dispatched");
        complete(thread,turn);
    }

    private static void filesPhonePermissions(CodexAppServer server) throws Exception {
        String thread="files-thread",turn="files-turn";start(thread,turn);
        int id=22000,before=PhoneNativeTools.executions.get();
        NativeBridge.setPhonePermission(thread,"readOnly");
        for(String action:new String[]{"list","get","read_text","trash","restore","rename","move","copy","unknown"}){
            int request=id++;JSONObject args=new JSONObject().put("action",action).put("fileId",42);
            moduleRequest(server,call(request,thread,turn,"taku_phone.files",args));
            awaitReply(server,request);
            check(server.replies.get(request).getBoolean("success")==FilesBridge.observation(args),"Files read-only gate: "+action);
        }
        awaitCleanup();check(PhoneNativeTools.executions.get()==before+3,"Only three files reads dispatch in read-only mode");
        for(String mode:new String[]{"ask","full"}){
            NativeBridge.setPhonePermission(thread,mode);
            JSONObject args=new JSONObject().put("action","trash").put("fileId",42);
            int request=id++;
            moduleRequest(server,call(request,thread,turn,"taku_phone__files",args));
            check(!server.replies.containsKey(request)&&NativeBridge.hasPhoneQuestion(thread),"Files trash always asks in "+mode);
            String details=NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params").getJSONArray("approvalDetails").toString();
            check(details.contains("Invoice.pdf")&&details.contains("Download/Receipts/")&&details.contains("application/pdf")&&details.contains("12345"),"Files trash shows current filename/path/MIME/size");
            NativeBridge.respond(key(thread),new JSONObject().put("decision","cancel"));
            check(!server.replies.get(request).getBoolean("success"),"Cancelled file trash never dispatches");
            request=id++;
            moduleRequest(server,call(request,thread,turn,"taku_phone/files",args));
            NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
            awaitReply(server,request);check(server.replies.get(request).getBoolean("success"),"Accepted file trash dispatches");
            int direct=id++;
            NativeBridge.executePhone(server,direct,call(direct,thread,turn,"files",args).getJSONObject("params"));
            awaitReply(server,direct);check(!server.replies.get(direct).getBoolean("success"),"Direct dispatch cannot bypass trash approval");
        }
        for(String action:new String[]{"restore"}){
            JSONObject args=new JSONObject().put("action",action).put("fileId",42);
            NativeBridge.setPhonePermission(thread,"ask");
            int direct=id++;
            NativeBridge.executePhone(server,direct,call(direct,thread,turn,"files",args).getJSONObject("params"));
            awaitReply(server,direct);check(!server.replies.get(direct).getBoolean("success"),"Ask mode direct dispatch blocked: "+action);
            int request=id++;
            moduleRequest(server,call(request,thread,turn,"files",args));
            check(!server.replies.containsKey(request)&&NativeBridge.hasPhoneQuestion(thread),action+" asks in ask mode");
            NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
            awaitReply(server,request);check(server.replies.get(request).getBoolean("success"),"Accepted "+action);
            NativeBridge.setPhonePermission(thread,"full");
            request=id++;
            moduleRequest(server,call(request,thread,turn,"files",args));
            awaitReply(server,request);check(server.replies.get(request).getBoolean("success"),action+" runs in full mode");
        }
        for(String action:new String[]{"trash","restore"}){
            JSONObject args=new JSONObject().put("action",action).put("fileId",42);
            NativeBridge.setPhonePermission(thread,"ask");
            int request=id++;
            moduleRequest(server,call(request,thread,turn,"files",args));
            NativeBridge.setPhonePermission(thread,"readOnly");
            NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
            awaitReply(server,request);check(!server.replies.get(request).getBoolean("success"),"Read-only transition prevents queued "+action);
            int direct=id++;
            NativeBridge.executePhone(server,direct,call(direct,thread,turn,"files",args).getJSONObject("params"));
            awaitReply(server,direct);check(!server.replies.get(direct).getBoolean("success"),"Read-only direct dispatch rejects "+action);
        }
        awaitCleanup();check(PhoneNativeTools.executions.get()==before+7,"Only approved/authorized files operations dispatched");
        complete(thread,turn);
    }

    private static void advancedFilesPhotos(CodexAppServer server) throws Exception {
        String thread="files-photos-advanced",turn="advanced-turn";start(thread,turn);
        int id=22600;
        for (String family : new String[]{"files", "photos"}) {
            for (String action : family.equals("files") ? new String[]{"rename", "move", "copy"} : new String[]{"create_album", "move"}) {
                for (boolean overwrite : family.equals("files") ? new boolean[]{false, true} : new boolean[]{false}) {
                    JSONObject args = new JSONObject().put("action", action).put("fileId", 42).put("mediaId", 42)
                            .put("newName", "Updated.pdf").put("targetPath", "Documents/Work/").put("album", "旅行");
                    if (family.equals("files")) args.put("overwrite", overwrite);
                    for (String mode : new String[]{"ask", "full"}) {
                        NativeBridge.setPhonePermission(thread, mode);
                        int request=id++;
                        moduleRequest(server,call(request,thread,turn,"taku_phone."+family,args));
                        if (mode.equals("ask") || overwrite) {
                            check(NativeBridge.hasPhoneQuestion(thread) && !server.replies.containsKey(request), "Advanced operation approval: " + family + action + mode + overwrite);
                            JSONObject visible = NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params");
                            String details = visible.getJSONArray("approvalDetails").toString();
                            if (family.equals("files")) {
                                check(details.contains("Invoice.pdf") && details.contains("UPDATED.PDF") && details.contains("12345") && details.contains("67890"), "Both real source and collision shown");
                                check(visible.getJSONObject("arguments").getString("expectedState").equals("exact-file-snapshot"), "File approval binds metadata snapshot");
                            } else {
                                check(details.contains("Pictures/旅行/") && (action.equals("create_album") || details.contains("Trip.jpg") && details.contains("DCIM/Camera/")), "Photo target and real current item");
                                if (action.equals("move")) check(visible.getJSONObject("arguments").getString("expectedMedia").equals("exact-media-revision"), "Photo approval binds the provider revision");
                            }
                            NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
                        }
                        awaitReply(server,request);check(server.replies.get(request).getBoolean("success"), "Authorized advanced operation dispatches");
                        int direct=id++;
                        NativeBridge.executePhone(server,direct,call(direct,thread,turn,family,args).getJSONObject("params"));
                        awaitReply(server,direct);check(server.replies.get(direct).getBoolean("success") == (mode.equals("full") && !overwrite), "Direct approval gate");
                    }
                    NativeBridge.setPhonePermission(thread, "ask");
                    int cancelled=id++; moduleRequest(server,call(cancelled,thread,turn,family,args));
                    NativeBridge.respond(key(thread),new JSONObject().put("decision","cancel"));
                    awaitReply(server,cancelled);check(!server.replies.get(cancelled).getBoolean("success"), "Cancel rejects advanced operation");
                    int revoked=id++; moduleRequest(server,call(revoked,thread,turn,family,args));
                    NativeBridge.setPhonePermission(thread, "readOnly");
                    NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
                    awaitReply(server,revoked);check(!server.replies.get(revoked).getBoolean("success"), "Revoked approval never dispatches");
                    int readOnly=id++; NativeBridge.executePhone(server::nativeReply,readOnly,call(readOnly,thread,turn,family,args).getJSONObject("params"),true);
                    awaitReply(server,readOnly);check(!server.replies.get(readOnly).getBoolean("success"), "Approved dispatch still blocked in readOnly");
                }
            }
        }
        awaitCleanup(); complete(thread,turn);
        NativeBridge.setPhonePermission(thread,"full");
        for (String family : new String[]{"files", "photos"}) {
            int inactive=id++;
            NativeBridge.executePhone(server::nativeReply,inactive,call(inactive,thread,turn,family,new JSONObject().put("action","move")).getJSONObject("params"),true);
            awaitReply(server,inactive);check(!server.replies.get(inactive).getBoolean("success"), "Inactive turn rejects " + family);
        }
    }

    private static void deviceSettingsPhonePermissions(CodexAppServer server) throws Exception {
        String thread="settings-thread",turn="settings-turn";start(thread,turn);
        int id=23000,before=PhoneNativeTools.executions.get(),expected=before;
        JSONObject[] dangerous={
            new JSONObject().put("action","set_ringer_mode").put("ringerMode","silent"),
            new JSONObject().put("action","set_volume").put("stream","alarm").put("level",0),
            new JSONObject().put("action","set_dnd").put("mode","none"),
            new JSONObject().put("action","set_connectivity").put("wifi",false),
            new JSONObject().put("action","set_connectivity").put("bluetooth",false),
            new JSONObject().put("action","set_connectivity").put("airplaneMode",true)
        };
        JSONObject[] ordinary={
            new JSONObject().put("action","set_ringer_mode").put("ringerMode","normal"),
            new JSONObject().put("action","set_ringer_mode").put("ringerMode","vibrate"),
            new JSONObject().put("action","set_display").put("brightness",128),
            new JSONObject().put("action","set_volume").put("stream","media").put("level",0),
            new JSONObject().put("action","set_volume").put("stream","alarm").put("level",1),
            new JSONObject().put("action","set_dnd").put("mode","priority"),
            new JSONObject().put("action","set_dnd").put("mode","off"),
            new JSONObject().put("action","set_connectivity").put("wifi",true).put("bluetooth",true)
        };
        for(String mode:new String[]{"readOnly","ask","full"}) {
            NativeBridge.setPhonePermission(thread,mode);
            for(String alias:new String[]{"device_settings","taku_phone.device_settings","taku_phone/device_settings","taku_phone__device_settings"}) {
                int request=id++;
                moduleRequest(server,call(request,thread,turn,alias,new JSONObject().put("action","status")));
                awaitReply(server,request);check(server.replies.get(request).getBoolean("success")&&!NativeBridge.hasPhoneQuestion(thread),"Status without approval in "+mode+" via "+alias);
                expected++;
            }
        }
        NativeBridge.setPhonePermission(thread,"readOnly");
        java.util.List<JSONObject> writes=new java.util.ArrayList<>();
        writes.addAll(java.util.Arrays.asList(dangerous));writes.addAll(java.util.Arrays.asList(ordinary));
        writes.add(new JSONObject().put("action","unknown"));
        for(JSONObject args:writes) {
            int request=id++;
            moduleRequest(server,call(request,thread,turn,"taku_phone.device_settings",args));
            awaitReply(server,request);check(!server.replies.get(request).getBoolean("success"),"Read-only settings write rejected: "+args);
            int direct=id++;
            NativeBridge.executePhone(server,direct,call(direct,thread,turn,"device_settings",args).getJSONObject("params"));
            awaitReply(server,direct);check(!server.replies.get(direct).getBoolean("success"),"Read-only direct write rejected");
        }
        for(String mode:new String[]{"ask","full"}) {
            NativeBridge.setPhonePermission(thread,mode);
            for(JSONObject args:dangerous) {
                int request=id++;
                moduleRequest(server,call(request,thread,turn,"taku_phone__device_settings",args));
                check(!server.replies.containsKey(request)&&NativeBridge.hasPhoneQuestion(thread),"Dangerous settings always asks in "+mode);
                String details=NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params").getJSONArray("approvalDetails").toString();
                check(details.contains("Current")&&details.contains("Requested"),"Settings shows authoritative current and requested state");
                if(args.optString("action").equals("set_connectivity"))check(details.contains("on")&&details.contains("disconnect"),"Radio state and disconnect risk visible");
                if(args.optString("action").equals("set_volume"))check(details.contains("5")&&details.contains("inaudible"),"Current alarm level and mute risk visible");
                if(args.optString("action").equals("set_dnd"))check(details.contains("off")&&details.contains("including alarms"),"Current DND and alarm suppression visible");
                NativeBridge.respond(key(thread),new JSONObject().put("decision","cancel"));
                check(!server.replies.get(request).getBoolean("success"),"Cancelled settings never dispatch");
                int direct=id++;
                NativeBridge.executePhone(server,direct,call(direct,thread,turn,"device_settings",args).getJSONObject("params"));
                awaitReply(server,direct);check(!server.replies.get(direct).getBoolean("success"),"Direct call cannot bypass mandatory approval");
                request=id++;
                moduleRequest(server,call(request,thread,turn,"taku_phone/device_settings",args));
                NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
                awaitReply(server,request);check(server.replies.get(request).getBoolean("success"),"Approved settings dispatched to endpoint");expected++;
            }
        }
        for(JSONObject args:ordinary) {
            NativeBridge.setPhonePermission(thread,"ask");
            int direct=id++;
            NativeBridge.executePhone(server,direct,call(direct,thread,turn,"device_settings",args).getJSONObject("params"));
            awaitReply(server,direct);check(!server.replies.get(direct).getBoolean("success"),"Ask mode direct settings write rejected");
            int request=id++;
            moduleRequest(server,call(request,thread,turn,"device_settings",args));
            check(!server.replies.containsKey(request)&&NativeBridge.hasPhoneQuestion(thread),"Ordinary settings asks in ask mode");
            NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
            awaitReply(server,request);check(server.replies.get(request).getBoolean("success"),"Accepted ordinary setting dispatches");expected++;
            NativeBridge.setPhonePermission(thread,"full");request=id++;
            moduleRequest(server,call(request,thread,turn,"device_settings",args));
            awaitReply(server,request);check(server.replies.get(request).getBoolean("success")&&!NativeBridge.hasPhoneQuestion(thread),"Ordinary setting runs in full mode");expected++;
        }
        for(JSONObject args:new JSONObject[]{dangerous[0],dangerous[1],dangerous[2],ordinary[0]}) {
            NativeBridge.setPhonePermission(thread,"ask");int request=id++;
            moduleRequest(server,call(request,thread,turn,"device_settings",args));
            NativeBridge.setPhonePermission(thread,"readOnly");
            NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
            awaitReply(server,request);check(!server.replies.get(request).getBoolean("success"),"Read-only transition prevents queued settings write");
        }
        awaitCleanup();check(PhoneNativeTools.executions.get()==expected,"Only approved/authorized settings reach dispatch");
        complete(thread,turn);
    }

    private static void p3PhonePermissions(CodexAppServer server) throws Exception {
        String thread="p3-thread",turn="p3-turn";start(thread,turn);
        int id=43000,writes=MemoryBridge.backupWrites;
        for(String mode:new String[]{"readOnly","ask","full"}) {
            NativeBridge.setPhonePermission(thread,mode);
            for(String tool:new String[]{"calculator","updater","backup"}) for(String prefix:new String[]{"","taku_phone.","taku_phone/","taku_phone__"}) {
                JSONObject args=new JSONObject().put("action","status");
                int request=id++;moduleRequest(server,call(request,thread,turn,prefix+tool,args));awaitReply(server,request);
                check(server.replies.get(request).getBoolean("success")&&!NativeBridge.hasPhoneQuestion(thread),"P3 status no approval in "+mode+" "+tool);
            }
            int request=id++;moduleRequest(server,call(request,thread,turn,"calculator",new JSONObject().put("action","evaluate").put("expression","0.1+0.2")));
            awaitReply(server,request);check(server.replies.get(request).getBoolean("success"),"Calculation available "+mode);
            request=id++;moduleRequest(server,call(request,thread,turn,"backup",new JSONObject().put("action","trigger_backup")));
            if(mode.equals("readOnly")) {
                awaitReply(server,request);check(!server.replies.get(request).getBoolean("success")&&MemoryBridge.backupWrites==writes,"Read-only backup blocked");
                continue;
            }
            check(NativeBridge.hasPhoneQuestion(thread)&&!server.replies.containsKey(request),"Mandatory backup approval in "+mode);
            JSONObject pending=NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params");
            check(pending.getJSONArray("approvalDetails").toString().contains(MemoryBridge.backupTransport)
                    &&pending.getJSONObject("arguments").getString("scope").equals("all"),"Exact scope and live transport disclosed");
            NativeBridge.respond(key(thread),new JSONObject().put("decision","cancel"));
            check(MemoryBridge.backupWrites==writes,"Cancelled backup no effect");
            request=id++;moduleRequest(server,call(request,thread,turn,"taku_phone.backup",new JSONObject().put("action","trigger_backup").put("scope","settings")));
            String card=key(thread);
            try{NativeBridge.respond(card,new JSONObject().put("decision","accept"));throw new AssertionError("Missing backup voucher accepted");}
            catch(java.io.IOException e){check(e.getMessage().equals("BACKUP_CONFIRMATION_REQUIRED"),"Raw approval fails closed");}
            NativeBridge.respond(card,new JSONObject().put("decision","accept").put("arguments",new JSONObject().put("scope","all")),"real-ui-voucher");
            awaitReply(server,request);writes++;
            check(server.replies.get(request).getBoolean("success")&&MemoryBridge.backupWrites==writes,"Approved backup dispatched");
            check(MemoryBridge.lastBackupRequest.getString("scope").equals("settings")
                    &&MemoryBridge.lastBackupRequest.getJSONObject("confirmation").getString("key").equals(card),"Frozen scope and UI card binding");
            request=id++;moduleRequest(server,call(request,thread,turn,"backup",new JSONObject().put("action","trigger_backup")));
            NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"),"forged");awaitReply(server,request);
            check(!server.replies.get(request).getBoolean("success")&&MemoryBridge.backupWrites==writes,"Forged voucher rejected");
            request=id++;NativeBridge.executePhone(server,request,call(request,thread,turn,"backup",new JSONObject().put("action","trigger_backup")).getJSONObject("params"));awaitReply(server,request);
            check(!server.replies.get(request).getBoolean("success")&&MemoryBridge.backupWrites==writes,"Direct dispatch cannot bypass backup approval");
        }
        NativeBridge.setPhonePermission(thread,"full");
        int request=id++;moduleRequest(server,call(request,thread,turn,"backup",new JSONObject().put("action","trigger_backup")));
        String prior=MemoryBridge.backupTransport;MemoryBridge.backupTransport="com.other/.Transport";
        NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"),"real-ui-voucher");awaitReply(server,request);
        check(!server.replies.get(request).getBoolean("success")&&MemoryBridge.backupWrites==writes,"Transport drift rejects approved backup");MemoryBridge.backupTransport=prior;
        request=id++;moduleRequest(server,call(request,thread,turn,"backup",new JSONObject().put("action","trigger_backup")));
        NativeBridge.setPhonePermission(thread,"readOnly");NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"),"real-ui-voucher");awaitReply(server,request);
        check(!server.replies.get(request).getBoolean("success")&&MemoryBridge.backupWrites==writes,"Live revocation blocks approved backup");
        awaitCleanup();complete(thread,turn);
        request=id++;NativeBridge.executePhone(server::nativeReply,request,call(request,thread,turn,"backup",new JSONObject().put("action","trigger_backup")).getJSONObject("params"),true);awaitReply(server,request);
        check(!server.replies.get(request).getBoolean("success")&&MemoryBridge.backupWrites==writes,"Stopped turn blocks backup");
    }

    private static void contactsPhonePermissions(CodexAppServer server) throws Exception {
        String thread="contacts-thread",turn="contacts-turn";start(thread,turn);
        int id=19900,before=PhoneNativeTools.executions.get();
        NativeBridge.setPhonePermission(thread,"readOnly");
        for(String action:new String[]{"search","get","create","update","delete","unknown"}){
            int request=id++;JSONObject args=new JSONObject().put("action",action).put("contactId",42).put("displayName","New Alice");
            moduleRequest(server,call(request,thread,turn,"taku_phone.contacts",args));
            awaitReply(server,request);
            check(server.replies.get(request).getBoolean("success")==ContactsBridge.observation(args),"Contacts read-only gate: "+action);
        }
        awaitCleanup();check(PhoneNativeTools.executions.get()==before+2,"Only contacts reads dispatch in read-only mode");
        for(String mode:new String[]{"ask","full"}){
            NativeBridge.setPhonePermission(thread,mode);
            for(String action:new String[]{"create","update","delete"}){
                JSONObject args=new JSONObject().put("action",action).put("contactId",42).put("displayName","New Alice");
                int request=id++;
                moduleRequest(server,call(request,thread,turn,"taku_phone__contacts",args));
                check(!server.replies.containsKey(request)&&NativeBridge.hasPhoneQuestion(thread),"Every contacts mutation asks in "+mode+": "+action);
                JSONObject visible=NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params");
                if(!action.equals("create"))check("contact-version".equals(visible.getJSONObject("arguments").getString("expectedRevision")),"Contact revision pinned");
                String details=visible.getJSONArray("approvalDetails").toString();
                check(action.equals("create")?details.contains("New Alice"):details.contains("Alice")&&details.contains("0123"),"Contacts approval uses exact/current data");
                NativeBridge.respond(key(thread),new JSONObject().put("decision","cancel"));
                check(!server.replies.get(request).getBoolean("success"),"Cancelled contacts mutation stays blocked");
                request=id++;
                moduleRequest(server,call(request,thread,turn,"taku_phone/contacts",args));
                NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
                awaitReply(server,request);check(server.replies.get(request).getBoolean("success"),"Approved contacts mutation dispatches: "+action);
            }
        }
        int direct=id++;
        JSONObject args=new JSONObject().put("action","delete").put("contactId",42);
        NativeBridge.executePhone(server,direct,call(direct,thread,turn,"contacts",args).getJSONObject("params"));
        awaitReply(server,direct);check(!server.replies.get(direct).getBoolean("success"),"Direct dispatch cannot bypass mandatory contacts approval");
        int changed=id++;
        moduleRequest(server,call(changed,thread,turn,"contacts",args));
        NativeBridge.setPhonePermission(thread,"readOnly");
        NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
        awaitReply(server,changed);check(!server.replies.get(changed).getBoolean("success"),"Read-only transition blocks an already queued contacts write");
        awaitCleanup();check(PhoneNativeTools.executions.get()==before+8,"Only contacts reads and six accepted mutations dispatched");
        complete(thread,turn);
    }

    private static void calendarPhonePermissions(CodexAppServer server) throws Exception {
        String thread="calendar-thread",turn="calendar-turn";start(thread,turn);
        NativeBridge.setPhonePermission(thread,"readOnly");int id=9700,before=PhoneNativeTools.executions.get();
        for(String action:new String[]{"calendars","instances","get","conflicts","find_free_slots","oauth_status","create","update","delete","respond","unknown"}) {
            int request=id++;boolean read=CalendarBridge.observation(new JSONObject().put("action",action));
            NativeBridge.request(server,call(request,thread,turn,"taku_phone.calendar",new JSONObject().put("action",action)));
            awaitReply(server,request);check(server.replies.get(request).getBoolean("success")==read,"Calendar gate: "+action);
        }
        awaitCleanup();check(PhoneNativeTools.executions.get()==before+6,"Only calendar reads reach execution");
        JSONObject cloud=new JSONObject().put("action","find_free_slots")
                .put("emails",new JSONArray().put("Person@example.org"));
        int blocked=id++;
        NativeBridge.request(server,call(blocked,thread,turn,"taku_phone.calendar",cloud));
        check(!server.replies.get(blocked).getBoolean("success") && NativeBridge.state(thread).getJSONArray("requests").length()==0,
                "Read-only FreeBusy cannot submit email addresses or queue an approval");

        NativeBridge.setPhonePermission(thread,"full");
        for(String action:new String[]{"create","update","delete","respond"}) {
            int request=id++;
            JSONObject arguments=new JSONObject().put("action",action);
            if(!action.equals("create"))arguments.put("eventId",25);
            if(action.equals("respond"))arguments.put("response","declined");
            if(action.equals("create")||action.equals("update"))arguments.put("description","Agenda notes");
            NativeBridge.request(server,call(request,thread,turn,"taku_phone__calendar",arguments));
            check(!server.replies.containsKey(request)&&NativeBridge.state(thread).getJSONArray("requests").length()==1,"Calendar write asks: "+action);
            JSONObject pending=NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params");
            JSONArray details=pending.getJSONArray("approvalDetails");
            if(!action.equals("create"))check(pending.getString("reason").contains("#25")
                    && details.getString(0).contains("Project check-in") && details.getString(0).contains("2026-12-08T08:00:00Z"),
                    "Calendar approval shows current event and start time: "+action);
            if(action.equals("respond"))check(details.getString(1).equals("Response: declined"),"RSVP approval shows response");
            if(action.equals("create")||action.equals("update"))
                check(details.getString(details.length()-1).equals("Description: Agenda notes"),"Calendar approval previews description: "+action);
            NativeBridge.respond(key(thread),new JSONObject().put("decision","decline"));
            check(!server.replies.get(request).getBoolean("success"),"Declined calendar write never executes");
        }
        for(String mode:new String[]{"ask","full"}) {
            NativeBridge.setPhonePermission(thread,mode);
            int request=id++;
            NativeBridge.request(server,call(request,thread,turn,"taku_phone.calendar",cloud));
            JSONObject params=NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0).getJSONObject("params");
            check(!server.replies.containsKey(request) && params.getString("reason").contains("Google Calendar")
                    && params.getJSONArray("approvalDetails").getString(0).equals("person@example.org"),
                    "FreeBusy approval names the destination and disclosed addresses in " + mode);
            NativeBridge.respond(key(thread),new JSONObject().put("decision","decline"));
            check(!server.replies.get(request).getBoolean("success") && PhoneNativeTools.executions.get()==before+6,
                    "Declining FreeBusy keeps the addresses on-device");
        }
        int revoked=id++;
        NativeBridge.request(server,call(revoked,thread,turn,"taku_phone.calendar",cloud));
        NativeBridge.setPhonePermission(thread,"readOnly");
        NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
        check(!server.replies.get(revoked).getBoolean("success") && PhoneNativeTools.executions.get()==before+6,
                "A permission change to read-only blocks pending FreeBusy");

        NativeBridge.setPhonePermission(thread,"full");
        int accepted=id++;
        NativeBridge.request(server,call(accepted,thread,turn,"taku_phone.calendar",cloud));
        NativeBridge.respond(key(thread),new JSONObject().put("decision","accept"));
        awaitReply(server,accepted);
        awaitCleanup();
        check(server.replies.get(accepted).getBoolean("success") && PhoneNativeTools.executions.get()==before+7,
                "Per-call approval dispatches FreeBusy once");
        complete(thread,turn);PhoneNativeTools.executions.set(before);
    }

    /**
     * Verifies the full NativeBridge <-> TakuServices confirmation card & UI voucher boundary:
     * worker/IPC callers cannot self-approve a paid card without a trusted UI voucher; valid
     * vouchers execute once and clean up broker-staged upload files; readOnly/ask/stop rules hold.
     */
    private static void takuServiceConfirmationBoundary(CodexAppServer server) throws Exception {
        java.nio.file.Path root = java.nio.file.Files.createTempDirectory("nb-taku-svc-").toRealPath();
        java.nio.file.Path work = java.nio.file.Files.createDirectories(root.resolve("work"));
        java.nio.file.Path stage = java.nio.file.Files.createDirectories(root.resolve("stage"));
        java.nio.file.Path img = work.resolve("chair.png");
        byte[] imgBytes = new byte[]{(byte) 0x89, 'P', 'N', 'G', 1, 2, 3, 4};
        java.nio.file.Files.write(img, imgBytes);
        String header = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"HS256\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String payload = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"sub\":\"sub-u1\",\"email\":\"u@taku.ai\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String jwt = header + "." + payload + ".sig";
        String noEmailJwt = header + "." + java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"sub\":\"sub-u1\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8)) + ".sig";
        java.util.concurrent.atomic.AtomicReference<String> token = new java.util.concurrent.atomic.AtomicReference<>(jwt);

        java.util.concurrent.atomic.AtomicInteger upstreamHits = new java.util.concurrent.atomic.AtomicInteger();
        java.net.ServerSocket mockHttp = new java.net.ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"));
        Thread httpLoop = new Thread(() -> {
            while (!mockHttp.isClosed()) {
                try (java.net.Socket s = mockHttp.accept()) {
                    java.io.InputStream in = s.getInputStream();
                    java.io.ByteArrayOutputStream headerBuf = new java.io.ByteArrayOutputStream();
                    int b;
                    while ((b = in.read()) != -1) {
                        headerBuf.write(b);
                        byte[] arr = headerBuf.toByteArray();
                        int len = arr.length;
                        if (len >= 4 && arr[len - 4] == '\r' && arr[len - 3] == '\n'
                                && arr[len - 2] == '\r' && arr[len - 1] == '\n') break;
                    }
                    String headers = headerBuf.toString(java.nio.charset.StandardCharsets.US_ASCII);
                    int contentLen = 0;
                    for (String line : headers.split("\r\n")) {
                        if (line.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) {
                            contentLen = Integer.parseInt(line.substring(15).trim());
                        }
                    }
                    if (contentLen > 0) in.readNBytes(contentLen);
                    upstreamHits.incrementAndGet();
                    byte[] body = "{\"uuid\":\"u-1\",\"jobs\":{\"subscription_key\":\"sk-1\"}}"
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    String resp = "HTTP/1.1 201 Created\r\nContent-Type: application/json\r\nContent-Length: "
                            + body.length + "\r\nConnection: close\r\n\r\n";
                    s.getOutputStream().write(resp.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                    s.getOutputStream().write(body);
                    s.getOutputStream().flush();
                } catch (Exception ignored) {
                    if (mockHttp.isClosed()) break;
                }
            }
        }, "nb-taku-svc-http");
        httpLoop.setDaemon(true);
        httpLoop.start();

        java.util.concurrent.atomic.AtomicInteger tokenFetches = new java.util.concurrent.atomic.AtomicInteger();
        NativeBridge.UiVoucherVerifier prevVerifier = NativeBridge.uiVoucherVerifier;
        TakuServices svc = new TakuServices(
                "http://127.0.0.1:" + mockHttp.getLocalPort(),
                force -> { tokenFetches.incrementAndGet(); return TakuProxyRelay.TokenResult.ok(token.get()); },
                java.util.Collections.singletonList(work.toFile()),
                stage.toFile(),
                true,
                java.net.InetAddress::getAllByName,
                null);
        TakuServices.setSharedForTest(svc);
        java.util.concurrent.atomic.AtomicReference<String> expectedVoucher = new java.util.concurrent.atomic.AtomicReference<>("");
        java.util.concurrent.atomic.AtomicReference<String> expectedDecision = new java.util.concurrent.atomic.AtomicReference<>("confirm");
        NativeBridge.uiVoucherVerifier = (k, th, tu, dec, v) ->
                !v.isEmpty() && dec.equals(expectedDecision.get()) && v.equals(expectedVoucher.getAndSet(""));

        try {
            String th = "thread-svc", tu = "turn-svc-1";
            start(th, tu);
            JSONObject rodinArgs = new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("json_body", "")
                    .put("fields_json", "{\"tier\":\"Gen-2.5-High\",\"prompt\":\"chair\"}")
                    .put("files_json", "[{\"field\":\"images\",\"path\":\"" + img + "\"}]")
                    .put("query_json", "").put("save_dir", "").put("request_id", "");
            NativeBridge.request(server, new JSONObject().put("id", 701).put("method", "item/tool/call")
                    .put("params", new JSONObject().put("threadId", th).put("turnId", tu)
                            .put("namespace", "taku_service").put("tool", "taku_service.call").put("arguments", rodinArgs)));

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            String pendingKey = null;
            while (System.nanoTime() < deadline && pendingKey == null) {
                JSONArray reqs = NativeBridge.state(th).getJSONArray("requests");
                if (reqs.length() > 0) pendingKey = reqs.getJSONObject(0).getString("key");
                else Thread.sleep(15);
            }
            check(pendingKey != null, "paid taku_service.call queues phone/confirmAction card");
            check(upstreamHits.get() == 0, "unconfirmed paid call made zero upstream requests");
            check(java.nio.file.Files.list(stage).findAny().isPresent(), "upload staged in broker staging dir");

            // Forged worker self-confirmation WITHOUT UI voucher must be rejected and leave card pending!
            try {
                NativeBridge.respond(pendingKey, new JSONObject().put("decision", "confirm"));
                throw new AssertionError("Self-confirmation without UI voucher succeeded");
            } catch (IOException expected) {
                check("UI_CONFIRMATION_REQUIRED".equals(expected.getMessage()),
                        "missing UI voucher rejected with UI_CONFIRMATION_REQUIRED");
            }
            check(NativeBridge.requests.containsKey(pendingKey), "rejected forged confirm keeps pending card intact");
            check(upstreamHits.get() == 0, "forged confirm sent zero upstream requests");

            // Legitimate trusted UI voucher executes once and cleans up staged upload
            expectedVoucher.set("valid-ui-voucher-1");
            NativeBridge.respond(pendingKey, new JSONObject().put("decision", "confirm"), "valid-ui-voucher-1");
            awaitReply(server, 701);
            check(server.replies.get(701).getBoolean("success"), "UI-confirmed taku_service.call succeeded");
            check(upstreamHits.get() == 1, "confirmed call executed upstream exactly once");
            long stageDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < stageDeadline && java.nio.file.Files.list(stage).findAny().isPresent()) {
                Thread.sleep(15);
            }
            check(java.nio.file.Files.list(stage).findAny().isEmpty(), "staged upload cleaned up after confirm");

            // readOnly blocks disk-writing /download AND paid /rodin with upload file BEFORE staging or token fetch
            NativeBridge.setPhonePermission(th, "readOnly");
            int fetchesBeforeReadOnly = tokenFetches.get();
            NativeBridge.request(server, new JSONObject().put("id", 704).put("method", "item/tool/call")
                    .put("params", new JSONObject().put("threadId", th).put("turnId", tu)
                            .put("namespace", "taku_service").put("tool", "taku_service.call").put("arguments", rodinArgs)));
            awaitReply(server, 704);
            check(!server.replies.get(704).getBoolean("success"), "readOnly blocks paid /rodin with upload");
            check(tokenFetches.get() == fetchesBeforeReadOnly, "readOnly refuses BEFORE fetching token");
            check(java.nio.file.Files.list(stage).findAny().isEmpty(), "readOnly refuses BEFORE staging upload file");

            JSONObject dlArgs = new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/download")
                    .put("json_body", "{\"task_uuid\":\"u-1\"}")
                    .put("fields_json", "").put("files_json", "").put("query_json", "")
                    .put("save_dir", work.resolve("out").toString()).put("request_id", "");
            NativeBridge.request(server, new JSONObject().put("id", 702).put("method", "item/tool/call")
                    .put("params", new JSONObject().put("threadId", th).put("turnId", tu)
                            .put("namespace", "taku_service").put("tool", "taku_service.call").put("arguments", dlArgs)));
            awaitReply(server, 702);
            check(!server.replies.get(702).getBoolean("success"), "readOnly blocks disk-writing /download");
            check(NativeBridge.state(th).getJSONArray("requests").length() == 0, "readOnly queues no card");

            // readOnly also blocks free /status and read_docs BEFORE fetching token or sending upstream
            JSONObject statusArgs = new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/status")
                    .put("json_body", "{\"subscription_key\":\"sub-secret-ro\"}")
                    .put("fields_json", "").put("files_json", "").put("query_json", "")
                    .put("save_dir", "").put("request_id", "");
            int hitsBeforeReadOnlyFree = upstreamHits.get();
            int fetchesBeforeReadOnlyFree = tokenFetches.get();
            NativeBridge.request(server, new JSONObject().put("id", 708).put("method", "item/tool/call")
                    .put("params", new JSONObject().put("threadId", th).put("turnId", tu)
                            .put("namespace", "taku_service").put("tool", "taku_service.call").put("arguments", statusArgs)));
            awaitReply(server, 708);
            check(!server.replies.get(708).getBoolean("success")
                    && server.replies.get(708).getString("text").contains("read-only"),
                    "readOnly blocks free /status");
            check(tokenFetches.get() == fetchesBeforeReadOnlyFree && upstreamHits.get() == hitsBeforeReadOnlyFree,
                    "readOnly /status makes zero token fetches and zero upstream hits");
            check(NativeBridge.state(th).getJSONArray("requests").length() == 0, "readOnly /status queues no card");

            NativeBridge.request(server, new JSONObject().put("id", 709).put("method", "item/tool/call")
                    .put("params", new JSONObject().put("threadId", th).put("turnId", tu)
                            .put("namespace", "taku_service").put("tool", "taku_service.read_docs")
                            .put("arguments", new JSONObject().put("service", "hyper3d"))));
            awaitReply(server, 709);
            check(!server.replies.get(709).getBoolean("success")
                    && server.replies.get(709).getString("text").contains("read-only"),
                    "readOnly blocks taku_service.read_docs");
            check(upstreamHits.get() == hitsBeforeReadOnlyFree, "readOnly read_docs makes zero upstream hits");

            // ask mode requires confirmation card for free /status (showing full subscription_key)
            NativeBridge.setPhonePermission(th, "ask");
            NativeBridge.request(server, new JSONObject().put("id", 710).put("method", "item/tool/call")
                    .put("params", new JSONObject().put("threadId", th).put("turnId", tu)
                            .put("namespace", "taku_service").put("tool", "taku_service.call").put("arguments", statusArgs)));
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            JSONObject askStatusReq = null;
            while (System.nanoTime() < deadline && askStatusReq == null) {
                JSONArray reqs = NativeBridge.state(th).getJSONArray("requests");
                if (reqs.length() > 0) askStatusReq = reqs.getJSONObject(0);
                else Thread.sleep(15);
            }
            check(askStatusReq != null && askStatusReq.toString().contains("sub-secret-ro"),
                    "ask mode queues confirmation card for free /status with exact subscription_key");
            check(upstreamHits.get() == hitsBeforeReadOnlyFree, "unconfirmed ask-mode /status made zero upstream hits");
            NativeBridge.respond(askStatusReq.getString("key"), new JSONObject().put("decision", "cancel"));
            awaitReply(server, 710);
            check(!server.replies.get(710).getBoolean("success") && upstreamHits.get() == hitsBeforeReadOnlyFree,
                    "cancelling ask-mode /status sends no request");
            // A free call charges no one: without an account email it is still carded, just without an Account row.
            token.set(noEmailJwt);
            NativeBridge.request(server, new JSONObject().put("id", 719).put("method", "item/tool/call")
                    .put("params", new JSONObject().put("threadId", th).put("turnId", tu)
                            .put("namespace", "taku_service").put("tool", "taku_service.call").put("arguments", statusArgs)));
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            JSONObject noAccountStatusReq = null;
            while (System.nanoTime() < deadline && noAccountStatusReq == null) {
                JSONArray reqs = NativeBridge.state(th).getJSONArray("requests");
                if (reqs.length() > 0) noAccountStatusReq = reqs.getJSONObject(0);
                else Thread.sleep(15);
            }
            token.set(jwt);
            check(noAccountStatusReq != null && noAccountStatusReq.toString().contains("sub-secret-ro")
                    && !noAccountStatusReq.getJSONObject("params").getJSONObject("arguments").toString().contains("\"Account\""),
                    "ask mode still cards a free /status whose token has no email, without an Account row");
            NativeBridge.respond(noAccountStatusReq.getString("key"), new JSONObject().put("decision", "cancel"));
            awaitReply(server, 719);
            check(!server.replies.get(719).getBoolean("success") && upstreamHits.get() == hitsBeforeReadOnlyFree,
                    "cancelling the account-less ask-mode /status sends no request");

            // ask mode requires confirmation card for disk-writing /download; cancel declines cleanly
            NativeBridge.setPhonePermission(th, "ask");
            NativeBridge.request(server, new JSONObject().put("id", 703).put("method", "item/tool/call")
                    .put("params", new JSONObject().put("threadId", th).put("turnId", tu)
                            .put("namespace", "taku_service").put("tool", "taku_service.call").put("arguments", dlArgs)));
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            String askKey = null;
            while (System.nanoTime() < deadline && askKey == null) {
                JSONArray reqs = NativeBridge.state(th).getJSONArray("requests");
                if (reqs.length() > 0) askKey = reqs.getJSONObject(0).getString("key");
                else Thread.sleep(15);
            }
            check(askKey != null, "ask mode requires confirmation card for disk-writing /download");
            NativeBridge.respond(askKey, new JSONObject().put("decision", "cancel"));
            awaitReply(server, 703);
            check(!server.replies.get(703).getBoolean("success") && upstreamHits.get() == 1,
                    "cancelling ask-mode /download sends no request");

            // Switching thread to readOnly while a paid card is pending blocks confirmation even with valid UI voucher (R4 #7)
            NativeBridge.setPhonePermission(th, "full");
            NativeBridge.request(server, new JSONObject().put("id", 706).put("method", "item/tool/call")
                    .put("params", new JSONObject().put("threadId", th).put("turnId", tu)
                            .put("namespace", "taku_service").put("tool", "taku_service.call").put("arguments", rodinArgs)));
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            String roWaitKey = null;
            while (System.nanoTime() < deadline && roWaitKey == null) {
                JSONArray reqs = NativeBridge.state(th).getJSONArray("requests");
                if (reqs.length() > 0) roWaitKey = reqs.getJSONObject(0).getString("key");
                else Thread.sleep(15);
            }
            check(roWaitKey != null && java.nio.file.Files.list(stage).findAny().isPresent(),
                    "paid card queued and staged before permission switch");
            NativeBridge.setPhonePermission(th, "readOnly");
            expectedDecision.set("confirm");
            expectedVoucher.set("valid-ui-voucher-ro");
            NativeBridge.respond(roWaitKey, new JSONObject().put("decision", "confirm"), "valid-ui-voucher-ro");
            awaitReply(server, 706);
            check(!server.replies.get(706).getBoolean("success")
                    && server.replies.get(706).getString("text").contains("read-only"),
                    "confirming paid card after switching to readOnly is refused");
            check(upstreamHits.get() == 1, "readOnly-revoked confirmation made zero upstream hits");
            check(java.nio.file.Files.list(stage).findAny().isEmpty(),
                    "readOnly-revoked confirmation cleans up staged upload dir");

            // stopPhoneTurn while a staged taku_service card is pending clears card AND deletes staged upload dir
            NativeBridge.setPhonePermission(th, "full");
            NativeBridge.request(server, new JSONObject().put("id", 705).put("method", "item/tool/call")
                    .put("params", new JSONObject().put("threadId", th).put("turnId", tu)
                            .put("namespace", "taku_service").put("tool", "taku_service.call").put("arguments", rodinArgs)));
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            String stopCardKey = null;
            while (System.nanoTime() < deadline && stopCardKey == null) {
                JSONArray reqs = NativeBridge.state(th).getJSONArray("requests");
                if (reqs.length() > 0) stopCardKey = reqs.getJSONObject(0).getString("key");
                else Thread.sleep(15);
            }
            check(stopCardKey != null && java.nio.file.Files.list(stage).findAny().isPresent(),
                    "pending paid card staged upload before stopPhoneTurn");
            NativeBridge.stopPhoneTurn(th, tu);
            check(!NativeBridge.requests.containsKey(stopCardKey), "stopPhoneTurn removes pending taku_service card");
            check(java.nio.file.Files.list(stage).findAny().isEmpty(), "stopPhoneTurn cleans up broker staged upload dir");

            // Direct taku-agent-native socket takuService boundary: requires one-time openAccessVoucher (blocks worker bypass)
            try {
                NativeBridge.handleTakuServiceSocket(1000, new JSONObject()
                        .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/status")
                        .put("body", new JSONObject().put("subscription_key", "k")));
                throw new AssertionError("Direct socket takuService call without voucher succeeded");
            } catch (SecurityException expected) {
                check("PERMISSION_DENIED".equals(expected.getMessage()),
                        "direct socket takuService without openAccessVoucher rejected with PERMISSION_DENIED");
            }
            expectedDecision.set("takuService:receipts");
            expectedVoucher.set("oa-voucher-1");
            try {
                NativeBridge.handleTakuServiceSocket(2000, new JSONObject()
                        .put("action", "receipts").put("openAccessKey", "oa:1").put("openAccessVoucher", "oa-voucher-1"));
                throw new AssertionError("Direct socket takuService from shell uid succeeded");
            } catch (SecurityException expected) {
                check("PERMISSION_DENIED".equals(expected.getMessage()), "non-system/root uid rejected on direct socket");
            }
            JSONObject oaReceipts = NativeBridge.handleTakuServiceSocket(1000, new JSONObject()
                    .put("action", "receipts").put("openAccessKey", "oa:1").put("openAccessVoucher", "oa-voucher-1"));
            check(oaReceipts.has("receipts"), "valid one-time openAccessVoucher permits trusted assistant bridge call");
            try {
                NativeBridge.handleTakuServiceSocket(1000, new JSONObject()
                        .put("action", "receipts").put("openAccessKey", "oa:1").put("openAccessVoucher", "oa-voucher-1"));
                throw new AssertionError("Replayed openAccessVoucher succeeded");
            } catch (SecurityException expected) {
                check("PERMISSION_DENIED".equals(expected.getMessage()), "replayed openAccessVoucher rejected");
            }
            // Even with valid openAccessVoucher, socket strips confirmed/pin/stageId and blocks paid calls
            expectedDecision.set("takuService:call");
            expectedVoucher.set("oa-voucher-paid");
            try {
                NativeBridge.handleTakuServiceSocket(1000, new JSONObject()
                        .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                        .put("confirmed", true).put("pin", "forged").put("stageId", "forged")
                        .put("openAccessKey", "oa:2").put("openAccessVoucher", "oa-voucher-paid"));
                throw new AssertionError("Paid call over socket succeeded");
            } catch (TakuServices.Failure expected) {
                check("CONFIRMATION_REQUIRED".equals(expected.code),
                        "socket strips confirmed/pin/stageId and refuses paid call with CONFIRMATION_REQUIRED");
            }
            // R9 P2 #5: Deeply nested (40-level) JSON body keeps pending confirmation snapshot shallow & broker-private
            NativeBridge.setPhonePermission(th, "full");
            String tuDeep = "turn-svc-deep";
            start(th, tuDeep);
            String deepBody = "[".repeat(40) + "1" + "]".repeat(40);
            JSONObject deepArgs = new JSONObject()
                    .put("service", "images").put("method", "POST").put("path", "/deep")
                    .put("json_body", deepBody)
                    .put("fields_json", "").put("files_json", "").put("query_json", "")
                    .put("save_dir", "").put("request_id", "");
            NativeBridge.request(server, new JSONObject().put("id", 707).put("method", "item/tool/call")
                    .put("params", new JSONObject().put("threadId", th).put("turnId", tuDeep)
                            .put("namespace", "taku_service").put("tool", "taku_service.call").put("arguments", deepArgs)));
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            JSONObject deepPending = null;
            while (System.nanoTime() < deadline && deepPending == null) {
                JSONArray reqs = NativeBridge.state(th).getJSONArray("requests");
                if (reqs.length() > 0) deepPending = reqs.getJSONObject(0);
                else Thread.sleep(15);
            }
            check(deepPending != null, "deeply nested paid taku_service.call queues confirmation card");
            JSONObject deepSvcMarker = deepPending.getJSONObject("params").getJSONObject("takuService");
            check(!deepSvcMarker.has("call") && !deepSvcMarker.has("pin") && !deepSvcMarker.has("stageId"),
                    "pending takuService snapshot keeps execution call, pin, and stageId broker-private");
            JSONObject deepGlance = deepSvcMarker.getJSONObject("glance");
            check(deepGlance.getString("service").equals("Images")
                    && deepGlance.getJSONObject("estimate").getString("credits").equals("Billed in Taku credits"),
                    "pending takuService card carries the broker's glance of the prepared call");
            check(maxJsonDepth(deepPending) <= 10,
                    "pending confirmation snapshot stays well under 40-level gateway depth limit (depth=" + maxJsonDepth(deepPending) + ")");
            expectedDecision.set("confirm");
            expectedVoucher.set("valid-ui-voucher-deep");
            NativeBridge.respond(deepPending.getString("key"), new JSONObject().put("decision", "confirm"), "valid-ui-voucher-deep");
            awaitReply(server, 707);
            check(server.replies.get(707).getBoolean("success") && upstreamHits.get() == 2,
                    "confirming broker-private deeply nested taku_service.call executes upstream cleanly");

            // Blocking UI voucher verification must NOT hold NativeBridge.lock() (P3)
            String tuLock = "turn-svc-offlock";
            start(th, tuLock);
            JSONObject offLockArgs = new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("json_body", "")
                    .put("fields_json", "{\"tier\":\"Gen-2.5-High\",\"prompt\":\"lamp\"}")
                    .put("files_json", "")
                    .put("query_json", "").put("save_dir", "").put("request_id", "");
            NativeBridge.request(server, new JSONObject().put("id", 711).put("method", "item/tool/call")
                    .put("params", new JSONObject().put("threadId", th).put("turnId", tuLock)
                            .put("namespace", "taku_service").put("tool", "taku_service.call").put("arguments", offLockArgs)));
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            String offLockKey = null;
            while (System.nanoTime() < deadline && offLockKey == null) {
                JSONArray reqs = NativeBridge.state(th).getJSONArray("requests");
                if (reqs.length() > 0) offLockKey = reqs.getJSONObject(0).getString("key");
                else Thread.sleep(15);
            }
            check(offLockKey != null, "off-lock voucher test queued confirmation card");
            java.util.concurrent.CountDownLatch verifierEntered = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CountDownLatch verifierRelease = new java.util.concurrent.CountDownLatch(1);
            NativeBridge.uiVoucherVerifier = (k, thArg, tuArg, dec, v) -> {
                verifierEntered.countDown();
                try {
                    return verifierRelease.await(5, TimeUnit.SECONDS) && "offlock-voucher".equals(v);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            };
            String finalOffLockKey = offLockKey;
            java.util.concurrent.atomic.AtomicReference<Throwable> respondErr = new java.util.concurrent.atomic.AtomicReference<>();
            Thread respondThread = new Thread(() -> {
                try {
                    NativeBridge.respond(finalOffLockKey, new JSONObject().put("decision", "confirm"), "offlock-voucher");
                } catch (Throwable t) {
                    respondErr.set(t);
                }
            }, "nb-offlock-respond");
            respondThread.start();
            check(verifierEntered.await(2, TimeUnit.SECONDS), "blocking UI voucher verifier entered");
            JSONObject liveState = NativeBridge.state(th);
            check(verifierRelease.getCount() == 1
                    && liveState.getJSONArray("requests").length() == 1
                    && finalOffLockKey.equals(liveState.getJSONArray("requests").getJSONObject(0).getString("key")),
                    "NativeBridge.state() succeeds without waiting while UI voucher verification blocks");
            verifierRelease.countDown();
            respondThread.join(TimeUnit.SECONDS.toMillis(3));
            check(!respondThread.isAlive() && respondErr.get() == null, "off-lock UI voucher respond finished cleanly");
            awaitReply(server, 711);
            check(server.replies.get(711).getBoolean("success") && upstreamHits.get() == 3,
                    "off-lock confirmed taku_service.call executed once");

            // The broker's own card shows more than the model's 8 facts, and answering it follows the same rule.
            String tuWide = "turn-svc-wide";
            start(th, tuWide);
            JSONObject wideFields = new JSONObject().put("tier", "Gen-2.5-High").put("prompt", "lamp");
            for (int i = 1; i <= 6; i++) wideFields.put("option_" + i, "v" + i);
            NativeBridge.request(server, new JSONObject().put("id", 12713).put("method", "item/tool/call")
                    .put("params", new JSONObject().put("threadId", th).put("turnId", tuWide)
                            .put("namespace", "taku_service").put("tool", "taku_service.call").put("arguments", new JSONObject()
                                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin").put("json_body", "")
                                    .put("fields_json", wideFields.toString()).put("files_json", "")
                                    .put("query_json", "").put("save_dir", "").put("request_id", ""))));
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            JSONObject widePending = null;
            while (System.nanoTime() < deadline && widePending == null) {
                JSONArray reqs = NativeBridge.state(th).getJSONArray("requests");
                if (reqs.length() > 0) widePending = reqs.getJSONObject(0);
                else Thread.sleep(15);
            }
            JSONArray wideFacts = widePending == null ? new JSONArray() : widePending.getJSONObject("params").getJSONObject("arguments").getJSONArray("fields");
            check(wideFacts.length() == 11 && wideFacts.getJSONObject(2).getString("label").equals("Account")
                    && wideFacts.getJSONObject(2).getString("value").equals("u@taku.ai"),
                    "a taku_service card holds all eleven of its facts, the paying account third");
            NativeBridge.respond(widePending.getString("key"), new JSONObject().put("decision", "cancel"));
            awaitReply(server, 12713);
            check(!server.replies.get(12713).getBoolean("success") && upstreamHits.get() == 3 && NativeBridge.state(th).getJSONArray("requests").length() == 0,
                    "an eleven-fact taku_service card is answered and its cancel spends nothing");

            // A paid call that cannot be shown in full, or whose paying account cannot be named, gets no card and sends nothing.
            String tuLarge = "turn-svc-too-large";
            start(th, tuLarge);
            NativeBridge.request(server, new JSONObject().put("id", 715).put("method", "item/tool/call")
                    .put("params", new JSONObject().put("threadId", th).put("turnId", tuLarge)
                            .put("namespace", "taku_service").put("tool", "taku_service.call").put("arguments", new JSONObject()
                                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin").put("json_body", "")
                                    .put("fields_json", new JSONObject().put("prompt", "a".repeat(12_000)).toString()).put("files_json", "")
                                    .put("query_json", "").put("save_dir", "").put("request_id", ""))));
            awaitReply(server, 715);
            check(!server.replies.get(715).getBoolean("success") && server.replies.get(715).getString("text").startsWith("TOO_LARGE_TO_CONFIRM")
                    && NativeBridge.state(th).getJSONArray("requests").length() == 0 && upstreamHits.get() == 3,
                    "an oversized paid call is refused with TOO_LARGE_TO_CONFIRM, without a card or an upstream request");
            token.set(noEmailJwt);
            String tuNoAccount = "turn-svc-no-account";
            start(th, tuNoAccount);
            NativeBridge.request(server, new JSONObject().put("id", 717).put("method", "item/tool/call")
                    .put("params", new JSONObject().put("threadId", th).put("turnId", tuNoAccount)
                            .put("namespace", "taku_service").put("tool", "taku_service.call").put("arguments", offLockArgs)));
            awaitReply(server, 717);
            token.set(jwt);
            check(!server.replies.get(717).getBoolean("success") && server.replies.get(717).getString("text").startsWith("ACCOUNT_UNIDENTIFIED")
                    && NativeBridge.state(th).getJSONArray("requests").length() == 0 && upstreamHits.get() == 3,
                    "a paid call whose account has no email is refused with ACCOUNT_UNIDENTIFIED, without a card or an upstream request");

            // An entire six-image batch has only one card, no socket/self-approval, and no repeat.
            String batchTurn = "turn-svc-rodin-batch";
            start(th, batchTurn);
            JSONArray images = new JSONArray();
            for (int i = 1; i <= 6; i++) {
                java.nio.file.Path file = work.resolve("sticker-" + i + ".png");
                java.nio.file.Files.write(file, new byte[]{(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, (byte) i});
                images.put(file.toString());
            }
            JSONObject batchArgs = new JSONObject().put("images_json", images.toString());
            NativeBridge.uiVoucherVerifier = (k, thread, turn, dec, v) ->
                    th.equals(thread) && batchTurn.equals(turn) && "confirm".equals(dec) && "trusted-batch".equals(v);
            // The bridge pins the Android workspace root. On the host, verify admission
            // and ClawPipeline's own argument checks without touching that device path.
            String[] clawModes = {"readOnly", "ask", "full"};
            String[] clawErrors = {"read-only; billable call", "INVALID_ARGUMENT: Expected a local sticker workspace",
                    "INVALID_ARGUMENT: Only the workspace returned by from-chat.sh is accepted"};
            int beforeClaw = tokenFetches.get(), hitsBeforeClaw = upstreamHits.get();
            for (String clawTool : java.util.List.of("claw_game","claw_start")) for (int i = 0; i < clawModes.length; i++) {
                int id = ("claw_game".equals(clawTool) ? 736 : 12501) + i;
                NativeBridge.setPhonePermission(th, clawModes[i]);
                JSONObject clawArgs = new JSONObject().put("workspace", i == 1
                        ? work.resolve("claw.AbcD1245").toString() : "/data/local/agentos/work/claw.AbcD1245");
                if (i == 2) clawArgs.put("confirmed", true);
                NativeBridge.request(server, new JSONObject().put("id", id).put("method", "item/tool/call")
                        .put("params", new JSONObject().put("threadId", th).put("turnId", batchTurn)
                                .put("namespace", "taku_service").put("tool", i == 1 ? "taku_service." + clawTool : clawTool)
                                .put("arguments", clawArgs)));
                awaitReply(server, id);
                JSONObject reply = server.replies.get(id);
                check(!reply.getBoolean("success") && reply.getString("text").contains(clawErrors[i]),
                        clawTool + " reaches the expected admission check in " + clawModes[i]);
                check(tokenFetches.get() == beforeClaw && upstreamHits.get() == hitsBeforeClaw
                                && NativeBridge.state(th).getJSONArray("requests").length() == 0,
                        "rejected " + clawTool + " does not access the account, send requests or queue a card");
            }
            NativeBridge.request(server, new JSONObject().put("id",12504).put("method","item/tool/call")
                    .put("params",new JSONObject().put("threadId",th).put("turnId",batchTurn)
                            .put("namespace","taku_service").put("tool","claw_status")
                            .put("arguments",new JSONObject().put("confirmed",true))));
            awaitReply(server,12504);
            check(!server.replies.get(12504).getBoolean("success")
                    && server.replies.get(12504).getString("text").contains("wait_seconds")
                    && tokenFetches.get() == beforeClaw && upstreamHits.get() == hitsBeforeClaw
                    && NativeBridge.state(th).getJSONArray("requests").length()==0,
                    "malformed claw_status cannot request a card, token or network call");
            JSONObject vinylArgs = new JSONObject().put("images_json", new JSONArray().put(images.getString(0)).toString());
            for (int id = 734; id <= 735; id++) {
                NativeBridge.setPhonePermission(th, id == 734 ? "readOnly" : "ask");
                int before = tokenFetches.get();
                NativeBridge.request(server, new JSONObject().put("id", id).put("method", "item/tool/call")
                        .put("params", new JSONObject().put("threadId", th).put("turnId", batchTurn)
                                .put("namespace", "taku_service").put("tool", "vinyl_batch").put("arguments", vinylArgs)));
                if (id == 734) {
                    awaitReply(server, id);
                    check(!server.replies.get(id).getBoolean("success") && tokenFetches.get() == before,
                            "readOnly blocks figure uploads before staging");
                } else {
                    deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (NativeBridge.state(th).getJSONArray("requests").length() == 0 && System.nanoTime() < deadline)
                        Thread.sleep(10);
                    String cardKey = key(th);
                    JSONObject shown = NativeBridge.state(th).getJSONArray("requests").getJSONObject(0)
                            .getJSONObject("params").getJSONObject("arguments");
                    check(shown.getString("title").contains("Nano Banana Pro") && shown.getJSONArray("fields").length()==5,
                            "figure paid card discloses the preset and local upload");
                    rejectReply(cardKey, "confirm");
                    NativeBridge.respond(cardKey, new JSONObject().put("decision", "cancel"));
                    awaitReply(server, id);
                    check(!server.replies.get(id).getBoolean("success") && upstreamHits.get()==3,
                            "no charge after forged approval or cancel");
                }
            }
            for (int id = 712; id <= 714; id++) {
                NativeBridge.setPhonePermission(th, id == 712 ? "readOnly" : "ask");
                int oldFetches = tokenFetches.get();
                NativeBridge.request(server, new JSONObject().put("id", id).put("method", "item/tool/call")
                        .put("params", new JSONObject().put("threadId", th).put("turnId", batchTurn)
                                .put("namespace", "taku_service").put("tool", "rodin_batch").put("arguments", batchArgs)));
                if (id == 712) {
                    awaitReply(server, id);
                    check(!server.replies.get(id).getBoolean("success") && tokenFetches.get() == oldFetches,
                            "readOnly rejects batch before staging or account access");
                    continue;
                }
                deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (NativeBridge.state(th).getJSONArray("requests").length() == 0 && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                String batchKey = key(th);
                JSONObject card = NativeBridge.state(th).getJSONArray("requests").getJSONObject(0)
                        .getJSONObject("params").getJSONObject("arguments");
                check(card.getString("summary").contains("648 credits") && card.getJSONArray("fields").length() == 8,
                        "batch card shows all six inputs and 648-credit ceiling");
                rejectReply(batchKey, "confirm");
                check(upstreamHits.get() == 3, "no batch requests without trusted UI approval");
                if (id == 713) {
                    NativeBridge.respond(batchKey, new JSONObject().put("decision", "cancel"));
                    awaitReply(server, id);
                    check(!server.replies.get(id).getBoolean("success") && upstreamHits.get() == 3,
                            "declining a batch sends nothing");
                } else {
                    NativeBridge.respond(batchKey, new JSONObject().put("decision", "confirm"), "trusted-batch");
                    awaitReply(server, id);
                    check(server.replies.get(id).getBoolean("success") && upstreamHits.get() == 9,
                            "one trusted approval sends six independent requests");
                    rejectReply(batchKey, "confirm");
                }
                try (var files = java.nio.file.Files.list(stage)) {
                    check(files.findAny().isEmpty(), "all stages removed after decision");
                }
            }
        } finally {
            NativeBridge.uiVoucherVerifier = prevVerifier;
            TakuServices.setSharedForTest(null);
            svc.releaseAllStages();
            mockHttp.close();
            try (var walk = java.nio.file.Files.walk(root)) {
                for (java.nio.file.Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
                    java.nio.file.Files.deleteIfExists(p);
                }
            }
        }
    }

    private static int maxJsonDepth(Object value) throws Exception {
        if (value instanceof JSONObject) {
            JSONObject obj = (JSONObject) value;
            int max = 1;
            for (java.util.Iterator<String> it = obj.keys(); it.hasNext(); ) {
                max = Math.max(max, 1 + maxJsonDepth(obj.get(it.next())));
            }
            return max;
        }
        if (value instanceof JSONArray) {
            JSONArray arr = (JSONArray) value;
            int max = 1;
            for (int i = 0; i < arr.length(); i++) {
                max = Math.max(max, 1 + maxJsonDepth(arr.get(i)));
            }
            return max;
        }
        return 0;
    }

    private static void redditPhonePermissions(CodexAppServer server) throws Exception {
        String thread = "reddit-thread", turn = "reddit-turn";
        var directory = java.nio.file.Files.createTempDirectory("reddit-routing-");
        var shared = Connectors.class.getDeclaredField("shared");
        shared.setAccessible(true);
        Object originalConnectors = shared.get(null);
        Connectors connectors = new Connectors("https://fixture.invalid", force -> {
            throw new AssertionError("No connector network request expected");
        }, directory.toFile(), System::currentTimeMillis);
        shared.set(null, connectors);
        int before = PhoneNativeTools.executions.get();
        try {
            start(thread, turn);
            JSONObject search = new JSONObject().put("provider", "reddit").put("action", "search")
                    .put("query", "  Pixel 电池 & Android  ").put("community", "Android");
            NativeBridge.request(server, call(9709, thread, turn, "public_discussion", search));
            check(!server.replies.get(9709).getBoolean("success")
                    && server.replies.get(9709).getString("text").contains("confirmed permission mode"),
                    "Unknown conversation permission fails closed for paid search");
            NativeBridge.setPhonePermission(thread, "readOnly");
            int readOnlyId = 9710;
            for (String alias : new String[]{"public_discussion", "taku_phone.public_discussion",
                    "taku_phone/public_discussion", "taku_phone__public_discussion"}) {
                int id = readOnlyId++;
                NativeBridge.request(server, call(id, thread, turn, alias, search));
                check(!server.replies.get(id).getBoolean("success")
                        && server.replies.get(id).getString("text").contains("read-only"),
                        "Reddit search alias is blocked in read-only conversations: " + alias);
            }
            check(NativeBridge.state(thread).getJSONArray("requests").length() == 0
                    && PhoneNativeTools.executions.get() == before, "Read-only search neither queues nor dispatches");

            NativeBridge.setPhonePermission(thread, "ask");
            JSONObject fakeDetails = call(9730, thread, turn, "taku_phone__public_discussion", search);
            fakeDetails.getJSONObject("params").put("approvalDetails", new JSONArray().put("Model-chosen preview"));
            NativeBridge.request(server, fakeDetails);
            JSONObject pending = NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0);
            JSONObject preview = pending.getJSONObject("params");
            check(pending.getString("method").equals("phone/action/requestApproval")
                    && preview.getBoolean("publicDiscussionApproval")
                    && preview.getString("reason").contains("Taku credits")
                    && preview.getString("reason").contains("search providers")
                    && !server.replies.containsKey(9730) && PhoneNativeTools.executions.get() == before,
                    "Ask queues a paid disclosure approval before dispatch");
            JSONObject changed = fakeDetails.getJSONObject("params").getJSONObject("arguments");
            changed.put("query", "changed after queue").put("community", "Other");
            JSONArray shown = preview.getJSONArray("approvalDetails");
            check(shown.getString(0).equals("Query: Pixel 电池 & Android")
                    && shown.getString(1).equals("Community: r/Android")
                    && preview.getJSONObject("arguments").getString("query").strip().equals("Pixel 电池 & Android"),
                    "Trusted preview shows the actual snapshotted query and community in full");
            NativeBridge.respond(key(thread), new JSONObject().put("decision", "decline"));
            check(!server.replies.get(9730).getBoolean("success") && PhoneNativeTools.executions.get() == before,
                    "Declining the search never dispatches");

            search.put("query", "Pixel 电池 & Android").put("community", "Android");
            JSONObject invalid = new JSONObject(search.toString()).put("query", "line\nbreak");
            NativeBridge.request(server, call(9731, thread, turn, "taku_phone.public_discussion", invalid));
            check(!server.replies.get(9731).getBoolean("success") && NativeBridge.state(thread).getJSONArray("requests").length() == 0,
                    "Invalid search cannot queue an approval");
            NativeBridge.request(server, call(9732, thread, turn, "public_discussion", search));
            NativeBridge.setPhonePermission(thread, "readOnly");
            NativeBridge.respond(key(thread), new JSONObject().put("decision", "accept"));
            check(!server.replies.get(9732).getBoolean("success") && PhoneNativeTools.executions.get() == before,
                    "An approval queued before a read-only change cannot run");

            NativeBridge.setPhonePermission(thread, "ask");
            NativeBridge.request(server, call(9733, thread, turn, "public_discussion", search));
            String approval = key(thread);
            NativeBridge.respond(approval, new JSONObject().put("decision", "accept"));
            awaitReply(server, 9733);
            rejectReply(approval, "accept");
            check(server.replies.get(9733).getBoolean("success") && PhoneNativeTools.executions.get() == before + 1,
                    "Explicit Ask approval runs the search once");
            NativeBridge.setPhonePermission(thread, "full");
            NativeBridge.request(server, call(9734, thread, turn, "public_discussion", search));
            awaitReply(server, 9734);
            check(server.replies.get(9734).getBoolean("success") && PhoneNativeTools.executions.get() == before + 2,
                    "Full mode can search outside connected-app conversations");

            NativeBridge.setPhonePermission(thread, "ask");
            NativeBridge.request(server, call(9735, thread, turn, "public_discussion", search));
            connectors.recordUse(thread);
            NativeBridge.respond(key(thread), new JSONObject().put("decision", "accept"));
            check(!server.replies.get(9735).getBoolean("success") && PhoneNativeTools.executions.get() == before + 2,
                    "Connector activity invalidates an already queued approval");
            for (String mode : new String[]{"ask", "full"}) {
                NativeBridge.setPhonePermission(thread, mode);
                int id = mode.equals("ask") ? 9736 : 9737;
                NativeBridge.request(server, call(id, thread, turn, "public_discussion", search));
                check(!server.replies.get(id).getBoolean("success")
                        && server.replies.get(id).getString("text").contains("connected app")
                        && NativeBridge.state(thread).getJSONArray("requests").length() == 0
                        && PhoneNativeTools.executions.get() == before + 2, "Connector use blocks Reddit search in " + mode);
            }
            connectors.forgetDeletedThread(thread);
            check(!connectors.usedIn(thread), "A deleted conversation releases its connector marker");

            JSONObject product = new JSONObject().put("query", "Sony WH-1000XM5");
            NativeBridge.setPhonePermission(thread, "readOnly");
            NativeBridge.request(server, call(9740, thread, turn, "shopping_compare", product));
            check(!server.replies.get(9740).getBoolean("success")
                    && PhoneNativeTools.executions.get() == before + 2, "Read-only price search is blocked");
            NativeBridge.setPhonePermission(thread, "ask");
            NativeBridge.request(server, call(9741, thread, turn, "shopping_compare", product));
            JSONObject productApproval = NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0);
            check(productApproval.getString("method").equals("phone/action/requestApproval")
                    && productApproval.getJSONObject("params").getString("reason").contains("Taku credits")
                    && productApproval.getJSONObject("params").getJSONArray("approvalDetails").getString(0)
                            .equals("query: Sony WH-1000XM5")
                    && PhoneNativeTools.executions.get() == before + 2, "Ask shows the outbound product search");
            NativeBridge.respond(key(thread), new JSONObject().put("decision", "accept"));
            awaitReply(server, 9741);
            check(server.replies.get(9741).getBoolean("success") && PhoneNativeTools.executions.get() == before + 3,
                    "Accepting the product query dispatches it once");
            NativeBridge.setPhonePermission(thread, "full");
            NativeBridge.request(server, call(9742, thread, turn, "shopping_compare", product));
            awaitReply(server, 9742);
            check(server.replies.get(9742).getBoolean("success") && PhoneNativeTools.executions.get() == before + 4,
                    "Price search dispatches in Full mode");
            NativeBridge.setPhonePermission(thread, "ask");
            NativeBridge.request(server, call(9743, thread, turn, "shopping_compare", product));
            connectors.recordUse(thread);
            NativeBridge.respond(key(thread), new JSONObject().put("decision", "accept"));
            check(!server.replies.get(9743).getBoolean("success") && PhoneNativeTools.executions.get() == before + 4,
                    "Connector reads invalidate a pending product query");
            NativeBridge.setPhonePermission(thread, "readOnly");
            NativeBridge.request(server, call(9744, thread, turn, "shopping_compare", product));
            check(!server.replies.get(9744).getBoolean("success") && PhoneNativeTools.executions.get() == before + 4,
                    "Read-only price search remains blocked after a connector read");

            connectors.forgetDeletedThread(thread);
            JSONObject nearby = new JSONObject().put("area", "Ferry Building, San Francisco, CA").put("countryCode", "US");
            NativeBridge.setPhonePermission(thread, "readOnly");
            NativeBridge.request(server, call(9745, thread, turn, "dining_nearby", nearby));
            check(!server.replies.get(9745).getBoolean("success") && PhoneNativeTools.executions.get() == before + 4,
                    "Read-only nearby restaurant search is blocked");
            NativeBridge.setPhonePermission(thread, "ask");
            NativeBridge.request(server, call(9746, thread, turn, "dining_nearby", nearby));
            JSONObject nearbyApproval = NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0);
            check(nearbyApproval.getString("method").equals("phone/action/requestApproval")
                    && nearbyApproval.getJSONObject("params").getString("reason").contains("Taku credits")
                    && nearbyApproval.getJSONObject("params").getJSONArray("approvalDetails").toList()
                            .containsAll(java.util.List.of("area: Ferry Building, San Francisco, CA", "countryCode: US"))
                    && PhoneNativeTools.executions.get() == before + 4,
                    "Ask shows the full outbound nearby restaurant search arguments");
            NativeBridge.respond(key(thread), new JSONObject().put("decision", "accept"));
            awaitReply(server, 9746);
            check(server.replies.get(9746).getBoolean("success") && PhoneNativeTools.executions.get() == before + 5,
                    "Accepting nearby restaurant search dispatches once");
            JSONObject place = new JSONObject().put("name", "Tartine Bakery").put("location", "San Francisco, CA");
            NativeBridge.setPhonePermission(thread, "ask");
            NativeBridge.request(server, call(9749, thread, turn, "dining_place", place));
            JSONObject placeApproval = NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0);
            check(placeApproval.getJSONObject("params").getString("reason").contains("public restaurant/map sources"),
                    "dining_place without yelpFields discloses public fallback sources in approval reason");
            NativeBridge.respond(key(thread), new JSONObject().put("decision", "decline"));
            awaitReply(server, 9749);
            check(!server.replies.get(9749).getBoolean("success") && PhoneNativeTools.executions.get() == before + 5,
                    "Declining restaurant lookup does not dispatch");
            NativeBridge.setPhonePermission(thread, "full");
            NativeBridge.request(server, call(9747, thread, turn, "dining_place", place));
            awaitReply(server, 9747);
            check(server.replies.get(9747).getBoolean("success") && PhoneNativeTools.executions.get() == before + 6,
                    "Restaurant lookup dispatches in Full mode");
            connectors.recordUse(thread);
            NativeBridge.request(server, call(9748, thread, turn, "dining_place", place));
            check(!server.replies.get(9748).getBoolean("success")
                    && server.replies.get(9748).getString("text").contains("connected app")
                    && PhoneNativeTools.executions.get() == before + 6,
                    "Connector use blocks restaurant lookup");
        } finally {
            complete(thread, turn);
            awaitCleanup();
            PhoneNativeTools.executions.set(before);
            shared.set(null, originalConnectors);
            java.nio.file.Files.deleteIfExists(directory.resolve("threads.json"));
            java.nio.file.Files.deleteIfExists(directory);
        }
    }

    private static void acpApprovalRouting() throws Exception {
        String thread="acp-test", turn="acp-turn";
        start(thread,turn);
        NativeBridge.setPhonePermission(thread,"ask");
        JSONObject request=new JSONObject().put("toolCall",new JSONObject().put("title","Change test setting"));
        for(String decision:new String[]{"decline","accept"}) {
            var answer=NativeBridge.acpPermission(thread,turn,request);
            check(!answer.isDone(),"ACP approval must await the user");
            NativeBridge.respond(key(thread),new JSONObject().put("decision",decision));
            check(answer.get(1,TimeUnit.SECONDS)==decision.equals("accept"),"wrong ACP permission response");
        }
        var pending=NativeBridge.acpPermission(thread,turn,request);
        NativeBridge.stopPhoneTurn(thread,turn);
        check(!pending.get(1,TimeUnit.SECONDS),"stopping must dismiss pending approval");
        complete(thread,turn);
        turn="acp-second";
        start(thread,turn);
        NativeBridge.setPhonePermission(thread,"readOnly");
        check(!NativeBridge.acpPermission(thread,turn,request).get(1,TimeUnit.SECONDS),"read-only request was allowed");
        JSONObject write=call(1,thread,turn,"tap",new JSONObject()).getJSONObject("params");
        check(!NativeBridge.acpTool(write).optBoolean("success"),"read-only MCP write was allowed");
        check(NativeBridge.state(thread).getJSONArray("requests").length()==0,"read-only write prompted");
        NativeBridge.setPhonePermission(thread,"ask");
        var result=new java.util.concurrent.FutureTask<JSONObject>(() -> NativeBridge.acpTool(write));
        Thread worker=new Thread(result);
        worker.setDaemon(true);
        worker.start();
        for(int i=0;i<100 && NativeBridge.state(thread).getJSONArray("requests").length()==0;i++) Thread.sleep(10);
        NativeBridge.respond(key(thread),new JSONObject().put("decision","decline"));
        check(!result.get(2,TimeUnit.SECONDS).optBoolean("success"),"declined MCP action succeeded");
        complete(thread,turn);
    }

    private static void acpWorkspaceApprovals() throws Exception {
        String thread = "acp-workspace", turn = "workspace-turn";
        int initial = PhoneNativeTools.executions.get();
        start(thread, turn);
        for (String tool : List.of("request_apps", "release_apps")) {
            int expected = PhoneNativeTools.executions.get();
            JSONArray packages = new JSONArray().put("com.android.calculator2");
            JSONObject arguments = new JSONObject().put("packages", packages);
            if (tool.equals("request_apps")) arguments.put("taskTitle", "Check calculator");
            JSONObject params = call(1, thread, turn, tool, arguments).getJSONObject("params")
                    .put("approvalDetails", new JSONArray().put("Model-chosen preview"));

            NativeBridge.setPhonePermission(thread, "readOnly");
            check(!NativeBridge.acpTool(params).getBoolean("success")
                    && NativeBridge.state(thread).getJSONArray("requests").length() == 0
                    && PhoneNativeTools.executions.get() == expected, tool + " read-only must not prompt or execute");

            NativeBridge.setPhonePermission(thread, "ask");
            // Repeat the identical operation in the same turn after approval. It still needs a fresh card.
            var seen = new java.util.HashSet<String>();
            for (String decision : List.of("decline", "accept", "decline")) {
                var reply = new java.util.concurrent.FutureTask<JSONObject>(() -> NativeBridge.acpTool(params));
                Thread worker = new Thread(reply);
                worker.setDaemon(true);
                worker.start();
                for (int i = 0; i < 100 && !reply.isDone()
                        && NativeBridge.state(thread).getJSONArray("requests").length() == 0; i++) Thread.sleep(10);
                String key = key(thread);
                JSONObject card = NativeBridge.state(thread).getJSONArray("requests").getJSONObject(0);
                JSONObject shown = card.getJSONObject("params");
                check(seen.add(key) && card.getString("method").equals("phone/action/requestApproval")
                        && shown.getString("tool").equals(tool) && shown.getJSONObject("arguments").similar(arguments)
                        && !reply.isDone() && PhoneNativeTools.executions.get() == expected, tool + " waits for a fresh approval");
                var details = shown.getJSONArray("approvalDetails").toList();
                check(details.size() == arguments.length() && details.contains("packages: " + packages)
                        && (!arguments.has("taskTitle") || details.contains("taskTitle: Check calculator")),
                        tool + " must show the actual package and task, ignoring the supplied preview");
                rejectReply(key, "accept_always");
                NativeBridge.respond(key, new JSONObject().put("decision", decision));
                boolean accepted = decision.equals("accept");
                check(reply.get(2, TimeUnit.SECONDS).getBoolean("success") == accepted, tool + " " + decision);
                if (accepted) expected++;
                rejectReply(key, "accept");
                awaitCleanup();
                check(PhoneNativeTools.executions.get() == expected
                        && NativeBridge.state(thread).getJSONArray("requests").length() == 0,
                        tool + " must consume the card and execute only once per approval");
            }
        }
        complete(thread, turn);
        PhoneNativeTools.executions.set(initial);
    }

    // This routing suite's PhoneNativeTools double returns bare text. Use the
    // production dynamic tool envelope when exercising delivery of evidence.
    private static JSONObject memoryResult(String text) throws Exception {
        return new JSONObject().put("success",true).put("contentItems",new JSONArray().put(
                new JSONObject().put("type","inputText").put("text",text)));
    }

    private static void memoryReadReceipts() throws Exception {
        JSONObject request = new JSONObject().put("threadId","thread").put("turnId","turn").put("tool","memory_search");
        JSONObject item = new JSONObject().put("id","m-test").put("revision",3);
        JSONObject result = memoryResult(new JSONObject().put("items",new JSONArray().put(item)).toString());
        NativeBridge.recordMemoryRead(request,result);
        check(AgentViews.delivered.getJSONObject(0).getInt("revision")==3,"successful memory search");
        AgentViews.delivered=null;
        NativeBridge.recordMemoryRead(request,result.put("success",false));
        NativeBridge.recordMemoryRead(request,memoryResult("removed"));
        check(AgentViews.delivered==null,"failed and scrubbed results supply nothing");
        NativeBridge.recordMemoryRead(request.put("tool","memory_get"),memoryResult(item.toString()));
        check(AgentViews.delivered.getJSONObject(0).getString("id").equals("m-test"),"successful memory get");
        JSONObject mixed = new JSONObject().put("memories",new JSONArray().put(item))
                .put("saved",new JSONArray().put(new JSONObject().put("id","note")));
        NativeBridge.recordMemoryRead(request.put("tool","library_search"),memoryResult(mixed.toString()));
        check(AgentViews.delivered.length()==1 && AgentViews.delivered.getJSONObject(0).getString("id").equals("m-test"),
                "library citations cover the delivered memories only");
    }

    private static void revokedBeforeDispatch(CodexAppServer server) throws Exception {
        String thread="queued-native-write",turn="queued-turn";
        String[][] mutations={{"calls","mark_read"},{"contacts","delete"},{"photos","delete"},
                {"clock","delete_alarm"},{"files","delete"},{"device_settings","set"},{"sms","send"},
                {"notifications","dismiss"},{"media","play_track"},{"recorder","start"},{"camera","capture_photo"},{"apps","revoke_permission"},{"quick_actions","wallpaper_set"},{"weather","refresh"}};
        int id=32000;
        for (String[] mutation:mutations) for (boolean restore:new boolean[]{false,true}) {
            start(thread,turn); NativeBridge.setPhonePermission(thread,"full");
            int before=PhoneNativeTools.executions.get();
            // The worker must acquire this lock at dispatch. Hold it until approval has been revoked.
            try (CleanupWork.Held gate=NativeBridge.lock()) {
                NativeBridge.executePhone(server::nativeReply,id,call(id,thread,turn,mutation[0],new JSONObject()
                        .put("action",mutation[1]).put("contactId",42).put("alarmId",42)).getJSONObject("params"),true);
                NativeBridge.setPhonePermission(thread,"readOnly");
                if(restore)NativeBridge.setPhonePermission(thread,"full");
            }
            awaitReply(server,id); awaitCleanup();
            check(!server.replies.get(id).getBoolean("success")
                    && (server.replies.get(id).toString().contains("PERMISSION_DENIED")
                            || !restore && mutation[0].equals("weather") && server.replies.get(id).toString().contains("does not authorize")),
                    "Queued write denied after revocation: "+mutation[0]);
            check(PhoneNativeTools.executions.get()==before,"Provider never invoked after revocation: "+mutation[0]);
            complete(thread,turn); id++;
        }
        NativeBridge.closed();server.replies.clear();PhoneNativeTools.executions.set(0);
    }

    public static void main(String[] unused) throws Exception {
        memoryReadReceipts();
        steerRejectionClassification();
        NativeBridge.closed();CodexAppServer server=new CodexAppServer();CodexAppServer.shared=server;
        try {
            memoryEventRouting();
            completionTurnScope(server);
            closedSubAgentWoken();
            workspaceAdmissionRouting(server);
            archivedSessions();
            policyChangeNotices(server);
            spotifyPermissions(server);
            pendingQuestionsAcrossSessions(server);
            contentBudgetPermissions(server);
            notebookPhonePermissions(server);
            offDevicePermissions(server);
            songPermissions(server);
            slackPhonePermissions(server);
            localPaymentDoesNotWaitForUi(server);
            redditPhonePermissions(server);
            outboundPhonePermissions(server);
            travelPhonePermissions(server);
            if (java.util.Arrays.asList(unused).contains("--calendar")) calendarPhonePermissions(server);
            start(THREAD,TURN);
            JSONObject original=args(),event=call(1,THREAD,TURN,"confirm_action",original);
            NativeBridge.request(server,event);String first=key(THREAD);
            original.put("title","Forged mutation").getJSONArray("fields").getJSONObject(0).put("value","Forged target");
            event.getJSONObject("params").put("turnId","forged-turn");
            JSONObject pending=NativeBridge.state(THREAD).getJSONArray("requests").getJSONObject(0);
            check(pending.getString("method").equals("phone/confirmAction"),"Native confirmation method");
            check(pending.getJSONObject("params").getString("turnId").equals(TURN),"Pending call owns turn snapshot");
            check(pending.getJSONObject("params").getJSONObject("arguments").getString("title").equals("Confirm actual action"),"Pending owns content snapshot");
            check(!server.replies.containsKey(1),"Publishing does not approve");
            NativeBridge.request(server,call(2,THREAD,TURN,"tap",new JSONObject()));
            check(!server.replies.get(2).getBoolean("success") && PhoneNativeTools.executions.get()==0,"Pending confirmation blocks mutation");
            NativeBridge.request(server,call(3,THREAD,TURN,"confirm_action",args()));
            check(!server.replies.get(3).getBoolean("success") && NativeBridge.requests.size()==1,"One active question per thread");
            rejectReply(first,"accept");check(NativeBridge.requests.containsKey(first),"Invalid decision leaves call answerable");
            NativeBridge.respond(first,new JSONObject().put("decision","confirm").put("snapshot",new JSONObject()).put("userProvided",false));
            JSONObject answer=new JSONObject(server.replies.get(1).getString("text"));
            check(answer.getString("decision").equals("confirm") && answer.getBoolean("userProvided"),"Real confirmation returned");
            check(answer.getString("confirmationId").equals(first) && answer.getString("threadId").equals(THREAD)
                && answer.getString("turnId").equals(TURN),"Confirmation bound to actual call and turn");
            check(answer.getJSONObject("snapshot").getJSONArray("fields").getJSONObject(0).getString("value").equals("Verified target"),"Response contains the shown target");
            check(answer.getString("contentHash").matches("[0-9a-f]{64}"),"Actual snapshot hash");
            check(!NativeBridge.requests.containsKey(first),"Confirmation consumed once");rejectReply(first,"confirm");
            for(String decision:new String[]{"modify","cancel"}) {
                int id=decision.equals("modify")?4:5;
                NativeBridge.request(server,call(id,THREAD,TURN,"taku_phone__confirm_action",args()));
                NativeBridge.respond(key(THREAD),new JSONObject().put("decision",decision));
                check(new JSONObject(server.replies.get(id).getString("text")).getString("decision").equals(decision),"Preserves "+decision);
            }
            check(PhoneNativeTools.executions.get()==0,"Confirmation itself never performs the action");
            JSONObject bad=args().put("title",42);NativeBridge.request(server,call(6,THREAD,TURN,"confirm_action",bad));
            check(!server.replies.get(6).getBoolean("success") && NativeBridge.requests.isEmpty(),"Malformed confirmation rejected");
            JSONObject nine=args();for(int i=0;i<8;i++)nine.getJSONArray("fields").put(new JSONObject().put("label","Detail "+i).put("value","v").put("style","fact"));
            NativeBridge.request(server,call(7,THREAD,TURN,"confirm_action",nine));
            check(!server.replies.get(7).getBoolean("success") && server.replies.get(7).toString().contains("1 to 8 facts")
                && NativeBridge.requests.isEmpty(),"The model's confirm_action keeps its 8 facts: "+server.replies.get(7));

            // A synchronous send callback may immediately dispatch the next tool for this turn.
            NativeBridge.request(server,call(40,THREAD,TURN,"confirm_action",args()));String racing=key(THREAD);
            int executedBeforeRace=PhoneNativeTools.executions.get();
            server.replyHook=(id,reply)->{if(id.equals(40)) {
                check(!NativeBridge.hasPhoneQuestion(THREAD),"Confirmation consumed before response delivery begins");
                rejectReply(racing,"confirm");
                NativeBridge.request(server,call(41,THREAD,TURN,"prepare_foreground_draft",new JSONObject()));
            }};
            NativeBridge.respond(racing,new JSONObject().put("decision","confirm"));server.replyHook=null;
            awaitReply(server,41);awaitCleanup();
            check(server.replies.get(41).getBoolean("success") && PhoneNativeTools.executions.get()==executedBeforeRace+1,
                "Next mutation proceeds during confirmation delivery without duplicate execution");

            JSONObject question=new JSONObject().put("question","Which date?").put("options",new JSONArray().put("Today").put("Tomorrow"));
            NativeBridge.request(server,call(42,THREAD,TURN,"ask_user",question));String asking=key(THREAD);
            rejectPayload(asking,new JSONObject().put("optionIndex","0"));
            check(NativeBridge.requests.containsKey(asking) && !server.replies.containsKey(42),"Invalid choice is not consumed or delivered");
            server.replyHook=(id,reply)->{if(id.equals(42)) {
                check(!NativeBridge.hasPhoneQuestion(THREAD),"Choice consumed before response delivery begins");
                NativeBridge.request(server,call(43,THREAD,TURN,"prepare_foreground_draft",new JSONObject()));
            }};
            NativeBridge.respond(asking,new JSONObject().put("optionIndex",0));server.replyHook=null;
            awaitReply(server,43);awaitCleanup();check(server.replies.get(43).getBoolean("success"),"Next mutation proceeds during choice delivery");

            // A card's start and end reach the dedicated screens; a hand-over is added to the answer.
            DedicatedScreens screens=DedicatedScreensOnDevice.shared();screens.asked.clear();screens.ended.clear();
            NativeBridge.request(server,call(45,THREAD,TURN,"ask_user",new JSONObject(question.toString()).put("returnTo","Booking page, 2 people")));
            check(screens.asked.equals(java.util.List.of(THREAD+" Which date? Booking page, 2 people")),"ask_user reports its question and returnTo: "+screens.asked);
            screens.handedOver=new JSONObject().put("returnTo","Booking page, 2 people");
            NativeBridge.respond(key(THREAD),new JSONObject().put("optionIndex",1));
            JSONObject told=new JSONObject(server.replies.get(45).getString("text"));
            check(told.getString("answer").equals("Tomorrow") && told.getJSONObject("handedOver").getString("returnTo").equals("Booking page, 2 people"),"The answer carries the hand-over: "+told);
            NativeBridge.request(server,call(46,THREAD,TURN,"confirm_action",args().put("returnTo","")));
            check(screens.asked.get(1).equals(THREAD+" Confirm actual action "),"confirm_action reports its title: "+screens.asked);
            NativeBridge.respond(key(THREAD),new JSONObject().put("decision","confirm"));
            check(!new JSONObject(server.replies.get(46).getString("text")).has("handedOver"),"Nothing handed over, nothing added");
            NativeBridge.request(server,call(47,THREAD,TURN,"ask_user",question));
            check(screens.asked.get(2).equals(THREAD+" Which date? "),"A card without returnTo reports it empty");
            NativeBridge.event(new JSONObject().put("method","serverRequest/resolved").put("params",new JSONObject().put("threadId",THREAD).put("requestId",47)));
            check(!NativeBridge.hasPhoneQuestion(THREAD) && screens.ended.equals(java.util.List.of(THREAD,THREAD,THREAD)),"A card Codex resolved unanswered ends too: "+screens.ended);

            NativeBridge.setPhonePermission(THREAD,"ask");
            NativeBridge.request(server,call(44,THREAD,TURN,"tap",new JSONObject()));String approving=key(THREAD);
            rejectPayload(approving,new JSONObject().put("decision",true));rejectReply(approving,"not-a-decision");
            check(NativeBridge.requests.containsKey(approving),"Invalid action decision leaves approval answerable");
            server.replyHook=(id,reply)->{if(id.equals(44))check(!NativeBridge.hasPhoneQuestion(THREAD),"Action approval consumed before reply");};
            NativeBridge.respond(approving,new JSONObject().put("decision","decline"));server.replyHook=null;
            NativeBridge.setPhonePermission(THREAD,"full");

            for(int id:new int[]{50,51}) {
                NativeBridge.request(server,call(id,THREAD,TURN,"confirm_action",args()));String uncertain=key(THREAD);
                if(id==50)server.failBeforeReply=id;else server.failAfterReply=id;
                try { NativeBridge.respond(uncertain,new JSONObject().put("decision","confirm"));throw new AssertionError("Transport failure hidden"); }
                catch(IOException expected) {check(expected.getMessage().contains("delivery has not been confirmed"),"Transport uncertainty is explicit");}
                check(!NativeBridge.requests.containsKey(uncertain),"Uncertain delivery never restores a replayable confirmation");
                rejectReply(uncertain,"confirm");
                check(server.replies.containsKey(id)==(id==51),"Both pre-delivery and post-delivery failure tested");
                server.failBeforeReply=null;server.failAfterReply=null;
            }

            // Simulate a draft helper blocked in execution; stop must work before any server acknowledgment.
            PhoneNativeTools.nextBlockingCall();
            NativeBridge.request(server,call(10,THREAD,TURN,"prepare_foreground_draft",new JSONObject().put("block",true)));
            check(PhoneNativeTools.entered.await(2,TimeUnit.SECONDS),"Worker entered");
            NativeBridge.request(server,call(11,THREAD,TURN,"confirm_action",args()));
            String stale=key(THREAD);JSONObject stalePending=new JSONObject(NativeBridge.requests.get(stale).toString());
            start("thread-two","turn-two");NativeBridge.request(server,call(12,"thread-two","turn-two","confirm_action",args()));
            String other=key("thread-two");
            NativeBridge.stopPhoneTurn(THREAD,TURN);
            check(PhoneNativeTools.interrupted.await(2,TimeUnit.SECONDS),"Stop immediately interrupts worker without turn/completed");
            check(!NativeBridge.requests.containsKey(stale) && NativeBridge.requests.containsKey(other),"Stop clears only matching pending");
            check(!NativeBridge.phoneTurnActive(call(0,THREAD,TURN,"tap",new JSONObject()).getJSONObject("params")),"Stopped turn inactive immediately");
            awaitCleanup();check(!server.replies.containsKey(10),"Cancelled worker cannot publish successful result");
            rejectReply(stale,"confirm");
            int before=PhoneNativeTools.executions.get();
            NativeBridge.request(server,call(13,THREAD,TURN,"prepare_foreground_draft",new JSONObject()));
            NativeBridge.request(server,call(14,THREAD,TURN,"confirm_action",args()));
            NativeBridge.executePhone(server,15,call(0,THREAD,TURN,"tap",new JSONObject()).getJSONObject("params"));
            check(!server.replies.get(13).getBoolean("success") && !server.replies.get(14).getBoolean("success")
                && !server.replies.get(15).getBoolean("success"),"Late request and direct execution rejected");
            check(PhoneNativeTools.executions.get()==before,"No late worker started");
            // Even an unexpectedly retained old pending row cannot authorize a stopped turn.
            NativeBridge.requests.put(stale,stalePending);rejectReply(stale,"confirm");
            check(!NativeBridge.requests.containsKey(stale) && !server.replies.containsKey(11),"Stopped pending fails closed");
            NativeBridge.respond(other,new JSONObject().put("decision","cancel"));
            check(server.replies.get(12).getBoolean("success"),"Other thread remains usable");
            start(THREAD,"turn-next");
            NativeBridge.request(server,call(16,THREAD,"turn-next","prepare_foreground_draft",new JSONObject()));
            awaitReply(server,16);check(server.replies.get(16).getBoolean("success"),"New turn can execute normally");awaitCleanup();
            // Replayed start for a cancelled id must not reactivate it.
            start(THREAD,TURN);NativeBridge.request(server,call(17,THREAD,TURN,"tap",new JSONObject()));
            check(!server.replies.get(17).getBoolean("success"),"Stopped turn id stays stopped");

            start(THREAD,"turn-completion");PhoneNativeTools.nextBlockingCall();
            NativeBridge.request(server,call(20,THREAD,"turn-completion","tap",new JSONObject().put("block",true)));
            check(PhoneNativeTools.entered.await(2,TimeUnit.SECONDS),"Completion-test worker entered");
            NativeBridge.request(server,call(21,THREAD,"turn-completion","confirm_action",args()));
            complete(THREAD,"turn-completion");
            check(PhoneNativeTools.interrupted.await(2,TimeUnit.SECONDS),"Completion interrupts worker");
            check(NativeBridge.state(THREAD).getJSONArray("requests").length()==0,"Completion clears pending");awaitCleanup();
            NativeBridge.request(server,call(22,THREAD,"turn-completion","tap",new JSONObject()));
            check(!server.replies.get(22).getBoolean("success"),"Completed turn cannot execute late calls");

            start(THREAD,"turn-close");PhoneNativeTools.nextBlockingCall();
            NativeBridge.request(server,call(30,THREAD,"turn-close","tap",new JSONObject().put("block",true)));
            check(PhoneNativeTools.entered.await(2,TimeUnit.SECONDS),"Close-test worker entered");
            int codexGoneBefore = DedicatedScreensOnDevice.shared().codexGone.get();
            NativeBridge.closed();check(PhoneNativeTools.interrupted.await(2,TimeUnit.SECONDS),"Runtime close interrupts worker");
            check(DedicatedScreensOnDevice.shared().codexGone.get() == codexGoneBefore + 1, "Runtime close closes every dedicated screen");
            check(NativeBridge.state.isEmpty() && NativeBridge.requests.isEmpty(),"Runtime close discards lifecycle and pending");
            NativeBridge.request(server,call(31,THREAD,"turn-close","tap",new JSONObject()));
            check(!server.replies.get(31).getBoolean("success"),"Closed runtime rejects stale tool");
            rideHandoffSealsLaterCalls(server);
            takuServiceConfirmationBoundary(server);
            acpApprovalRouting();
            acpWorkspaceApprovals();
            explicitMemory(server);
            turnImages(server);
            acpTurnImages();
            cropHolders();
            callsPhonePermissions(server);
            photosPhonePermissions(server);
            clockPhonePermissions(server);
            filesPhonePermissions(server);
            advancedFilesPhotos(server);
            deviceSettingsPhonePermissions(server);
            slowNativeApproval(server);
            p3PhonePermissions(server);
            contactsPhonePermissions(server);
            smsPhonePermissions(server);
            notificationsPhonePermissions(server);
            mediaPhonePermissions(server);
            weatherPhonePermissions(server);
            recorderPhonePermissions(server);
            cameraPhonePermissions(server);
            batch3PhonePermissions(server);
            appsPhonePermissions(server);
            quickActionsPhonePermissions(server);
            revokedBeforeDispatch(server);
            System.out.println("NativeBridgeRoutingTest: "+checks+" checks passed (test doubles; no device actions)");
        } finally { NativeBridge.closed(); }
    }
}
