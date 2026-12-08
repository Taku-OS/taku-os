package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.json.JSONArray;
import org.json.JSONObject;

/** Both native tools and open access dispatch here. Nothing trusts a model-supplied policy/UID. */
final class ForegroundControl {
    static final String UI="content://org.agentos.agent.home-assistant";
    static final String RECENTS="content://com.android.launcher3.taku.recents";
    private static final ForegroundSession SESSION=new ForegroundSession();
    private static final ForegroundStore STORE=new ForegroundStore(new File(TaskBroker.ROOT,"foreground"));
    private static final Map<String,Proposal> PROPOSALS=new ConcurrentHashMap<>();
    private static final Set<String> REVOKED=ConcurrentHashMap.newKeySet();
    private static volatile boolean navigationInFlight;
    private static volatile int overlayUid=-1;
    private static final ForegroundOverlayGate OVERLAY=new ForegroundOverlayGate();
    private record Actor(int uid,String thread,String turn) {
        String key(){return thread.isEmpty()?"uid:"+uid:"agent:"+thread+":"+turn;}
    }
    private static final class Proposal {
        final String id,owner,content,action,packageName,activity,window;
        final long keys,expires;
        final JSONObject card;
        final ForegroundApproval approval;
        Proposal(Actor actor,JSONObject args,ForegroundDevice.Snapshot snapshot)throws Exception {
            id=UUID.randomUUID().toString();owner=actor.key();content=snapshot.content;
            action=canonicalAction(args);packageName=snapshot.state.app();activity=snapshot.state.activity();
            window=snapshot.state.window();keys=snapshot.state.keys();expires=System.currentTimeMillis()+300_000;
            approval=new ForegroundApproval(binding(actor,args,snapshot),expires);
            card=new JSONObject().put("title","Confirm foreground action").put("summary","Allow this exact action in "+packageName+"?")
                    .put("confirmLabel","Allow action").put("returnTo","").put("fields",new JSONArray()
                    .put(new JSONObject().put("label","App").put("value",packageName).put("style","fact"))
                    .put(new JSONObject().put("label","Action").put("value",action.substring(0,Math.min(500,action.length()))).put("style","field"))
                    .put(new JSONObject().put("label","Details").put("value",args.has("confirmationDetails")?args.getString("confirmationDetails"):args.has("text")?(args.getString("text").isEmpty()?"Clear the field":args.getString("text")):"Use the observed coordinates or node on this page.").put("style","field")));
            String target=ForegroundConsequences.target(snapshot.tree,args);
            if(!target.isBlank())card.getJSONArray("fields").put(new JSONObject().put("label","Observed control")
                    .put("value",target.substring(0,Math.min(500,target.length()))).put("style","fact"));
        }
    }
    static {
        Thread monitor=new Thread(()->{
            for(;;) {
                String owner=SESSION.owner();
                try {
                    if(!owner.isEmpty()) {
                        ForegroundSession.State current=ForegroundDevice.state(ForegroundDevice.system("state"));
                        if(SESSION.state()!=null&&SESSION.state().keys()!=current.keys())revoke(owner,"PHYSICAL_KEY");
                        SESSION.requireOwner(owner,current);
                        if(STORE.denied().contains(current.app()))SESSION.stop("SENSITIVE_APP");
                        String ended=ForegroundHeartbeat.ended(OVERLAY.call(()->ForegroundDevice.provider(UI,"foreground/overlay",new JSONObject().put("active",true).put("owner",owner))));
                        if(ended!=null)end(owner,ended);
                    }
                    hideIfIdle();
                }catch(Exception failure){if(!navigationInFlight)end(owner,code(failure));else SESSION.stop(code(failure));try{hideIfIdle();}catch(Exception ignored){}}
                try{Thread.sleep(ForegroundHeartbeat.MONITOR_PAUSE_MS);}catch(InterruptedException ignored){}
            }
        },"foreground-protection-monitor");monitor.setDaemon(true);monitor.start();
    }
    static boolean tool(String name){return name.startsWith("foreground_")||name.equals("open_foreground_app");}
    static JSONObject nativeCall(JSONObject call)throws Exception {
        String name=PhoneNativeTools.toolName(call);
        JSONObject args=new JSONObject(call.optJSONObject("arguments")==null?"{}":call.getJSONObject("arguments").toString());
        String operation=name.equals("open_foreground_app")?"act":name.substring("foreground_".length());
        if(name.equals("open_foreground_app"))args.put("action","open");
        return execute(new Actor(1000,call.getString("threadId"),call.getString("turnId")),operation,args);
    }
    static JSONObject access(int peer,JSONObject input)throws Exception {
        if(peer!=0&&peer!=1000&&peer!=2000)throw new IOException("PERMISSION_DENIED");
        // Only the Assistant provider (system UID) may attest the original Binder caller.
        int caller=peer==1000?input.getInt("callerUid"):peer;
        JSONObject args=input.getJSONObject("params");
        return execute(new Actor(caller,args.optString("threadId"),args.optString("turnId")),input.getString("action"),args);
    }
    private static void permission(Actor actor,boolean write)throws Exception {
        if(!actor.thread.isEmpty()) {
            NativeBridge.requireForegroundTurn(actor.thread,actor.turn,write);
            if(write&&REVOKED.contains(actor.key()))throw new IOException("FOREGROUND_RESTART_REQUIRES_USER");
        }

    }
    private static ForegroundSession.State guard(Actor actor,boolean write)throws Exception {
        permission(actor,write);
        if(Thread.currentThread().isInterrupted())throw new InterruptedException();
        ForegroundSession.State state=ForegroundDevice.state(ForegroundDevice.system("state"));state.requireSafe();
        if(state.user()!=0)throw new IOException("ANDROID_USER_UNSUPPORTED");
        if(STORE.denied().contains(state.app()))throw new IOException("SENSITIVE_APP");
        return state;
    }
    private static JSONObject execute(Actor actor,String operation,JSONObject args)throws Exception {
        permission(actor,false);
        ForegroundRequest.validate(operation,args);
        if(operation.equals("stop")) {
            String stopped=ForegroundHeartbeat.stopOutcome(args);
            if(stopped.equals(ForegroundHeartbeat.LOST)) {
                // The overlay expired on its own: end its session, but the user did nothing,
                // so the turn may observe and start again and pending cards stay valid.
                String owner=OVERLAY.owner();
                if(!owner.isEmpty()&&owner.equals(SESSION.owner()))SESSION.stop(stopped);
                hide();audit(actor,"stop",null,stopped,"");return status();
            }
            // A confirmation card pauses ownership but must not survive a user Stop.
            Set<String> owners=new java.util.HashSet<>();owners.add(SESSION.owner());owners.add(OVERLAY.owner());
            for(Proposal proposal:PROPOSALS.values())owners.add(proposal.owner);
            for(String owner:owners)revoke(owner,stopped);
            hide();audit(actor,"stop",null,stopped,"");return status();
        }
        if(operation.equals("status")) {
            if(args.has("deniedPackages")){
                permission(actor,true);SESSION.stop("SETTINGS_CHANGED");
                STORE.configure(args.getJSONArray("deniedPackages"),args.getString("revision"));
            }
            JSONObject result=status().put("settings",STORE.settings(null));
            if(args.optBoolean("recents")){guard(actor,false);result.put("recents",ForegroundDevice.provider(RECENTS,"list",new JSONObject()));}
            return result;
        }
        if(operation.equals("audit"))return new JSONObject().put("entries",STORE.audit(System.currentTimeMillis(),Math.max(1,Math.min(1000,args.optInt("limit",100)))));
        if(!Set.of("observe","start","act").contains(operation))throw new IOException("UNKNOWN_METHOD");
        boolean write=!operation.equals("observe");
        ForegroundSession.State initial=null;
        String imageHash="",outcome="REJECTED";
        PhoneTextInput.AUTOMATION_LOCK.lockInterruptibly();
        try {
            initial=guard(actor,write);
            try(ForegroundDevice.Snapshot snapshot=ForegroundDevice.capture(()->guard(actor,write))) {
                imageHash=snapshot.imageHash;
                if(operation.equals("observe")) {
                    var frame=SESSION.observed(actor.key(),snapshot.state,snapshot.content,System.currentTimeMillis());
                    outcome="OBSERVED";
                    return new JSONObject().put("frameId",frame.id()).put("expiresAt",frame.expires())
                            .put("displayId",0).put("packageName",snapshot.state.app()).put("activity",snapshot.state.activity())
                            .put("origin",new JSONArray().put(snapshot.system.getInt("left")).put(snapshot.system.getInt("top")))
                            .put("width",snapshot.state.width()).put("height",snapshot.state.height())
                            .put("rotation",snapshot.state.rotation()).put("on",true).put("locked",false).put("secure",false)
                            .put("screenshot",new JSONObject().put("mimeType","image/png").put("base64",snapshot.png))
                            .put("uiTree",snapshot.tree).put("screenshotHash",imageHash);
                }
                String frame=args.getString("frameId");
                SESSION.requireFrame(actor.key(),frame,snapshot.state,snapshot.content,System.currentTimeMillis());
                if(operation.equals("start")) {
                    if(!args.optBoolean("explicit"))throw new IOException("EXPLICIT_REQUEST_REQUIRED");
                    // Until SESSION.start() returns, the monitor must not treat this overlay as idle.
                    JSONObject shown=OVERLAY.begin(actor.key(),()->ForegroundDevice.provider(UI,"foreground/overlay",new JSONObject().put("active",true).put("begin",true).put("owner",actor.key())));
                    try {
                        overlayUid=shown.getInt("uid");
                        if(!shown.getBoolean("visible"))throw new IOException("TAKEOVER_UI_REQUIRED");
                        ForegroundSession.State current=guard(actor,true);
                        SESSION.start(actor.key(),frame,current,snapshot.content,System.currentTimeMillis());
                    }catch(Exception failure){hide();throw failure;}
                    finally{OVERLAY.finish();}
                    outcome="STARTED";return status();
                }
                String action=args.getString("action");
                if(!Set.of("tap","swipe","type","back","home","recents","switch","open").contains(action))throw new IOException("INVALID_ACTION");
                SESSION.requireOwner(actor.key(),snapshot.state);
                if(snapshot.state.uid()==overlayUid||snapshot.state.uid()<10000) {
                    if(Set.of("tap","swipe","type").contains(action))throw new IOException("INPUT_TARGET_PROTECTED");
                }
                // Ordinary navigation/editing follows the user's request directly. Consequential
                // intent and observed pay/send/delete controls require an actual card response.
                boolean consequential=ForegroundConsequences.required(args,snapshot.tree);
                if(consequential||NativeBridge.foregroundAsks(actor.thread)) {
                    if(!consumeConfirmation(actor,args,snapshot)) {
                        if(actor.thread.isEmpty())throw new IOException("CONFIRM_ACTION_REQUIRES_AGENT_THREAD");
                        if(consequential&&args.optString("confirmationDetails").isBlank())throw new IOException("CONFIRMATION_DETAILS_REQUIRED");
                        if(args.optString("text").length()>500)throw new IOException("CONFIRMATION_TEXT_LIMIT");
                        PROPOSALS.values().removeIf(p->p.expires<System.currentTimeMillis()||p.owner.equals(actor.key()));
                        Proposal proposal=new Proposal(actor,args,snapshot);PROPOSALS.put(proposal.id,proposal);
                        outcome="CONFIRMATION_REQUIRED";
                        return new JSONObject().put("code",outcome).put("foregroundActionId",proposal.id)
                                .put("confirm_action",new JSONObject(proposal.card.toString()).put("foregroundActionId",proposal.id));
                    }
                }
                long epoch=SESSION.consume(actor.key(),frame,snapshot.state,snapshot.content,System.currentTimeMillis());
                java.util.concurrent.atomic.AtomicBoolean firstDispatch=new java.util.concurrent.atomic.AtomicBoolean(true);
                ForegroundDevice.Guard dispatch=()->{
                    SESSION.requireEpoch(epoch);SESSION.requireOwner(actor.key(),guard(actor,true));
                    String ended=ForegroundHeartbeat.ended(OVERLAY.call(()->ForegroundDevice.provider(UI,"foreground/overlay",new JSONObject().put("active",true).put("owner",actor.key()))));
                    if(ended!=null){end(actor.key(),ended);throw new IOException(ended);}
                    // Re-observe once right before input. The frame is bound to WMS state and the
                    // accessibility tree (ForegroundFrame), so pixel-only motion does not stop it.
                    if(firstDispatch.getAndSet(false))try(ForegroundDevice.Snapshot fresh=ForegroundDevice.capture(()->guard(actor,true))) {
                        if(!fresh.state.equals(snapshot.state)||!fresh.content.equals(snapshot.content))throw new IOException("FRAME_CHANGED");
                    }
                    SESSION.requireEpoch(epoch);
                };
                // Journal before dispatch; a crash can leave ATTEMPTED but never an invented success.
                STORE.append(System.currentTimeMillis(),Integer.toString(actor.uid),actor.thread,action,snapshot.state,nodeSummary(snapshot,args),"ATTEMPTED",imageHash);
                navigationInFlight=Set.of("open","switch","back","home","recents").contains(action);
                switch(action) {
                    case "tap", "swipe" -> ForegroundDevice.touch(action,args,snapshot,dispatch);
                    case "type" -> ForegroundDevice.type(args,snapshot,dispatch);
                    case "back" -> ForegroundDevice.back(snapshot.state.uid(),dispatch);
                    case "open" -> {
                        String pkg=args.getString("packageName");
                        if(STORE.denied().contains(pkg))throw new IOException("SENSITIVE_APP");
                        WorkspacePolicy.requireAppAllowed(pkg);
                        if(PhoneTasks.DEVICE.list().stream().anyMatch(task->task.packageName().equals(pkg)&&task.displayId()>0))throw new IOException("APP_ON_BACKGROUND_DISPLAY");
                        JSONObject app=PhoneAppCatalog.requireLaunchable(pkg);
                        if(app.getInt("userId")!=snapshot.state.user())throw new IOException("ANDROID_USER_CHANGED");
                        dispatch.check();
                        String result=ForegroundDevice.command("/system/bin/am","start","--user",Integer.toString(snapshot.state.user()),"--display","0","-n",app.getString("launchComponent"));
                        if(result.contains("Error:"))throw new IOException("APP_LAUNCH_FAILED");
                    }
                    case "home", "recents", "switch" -> {
                        JSONObject target=new JSONObject();
                        if(action.equals("switch")) {
                            int taskId=args.getInt("taskId");
                            PhoneTasks.Task task=PhoneTasks.DEVICE.list().stream().filter(t->t.id()==taskId).findFirst().orElseThrow(()->new IOException("TASK_NOT_FOUND"));
                            if(task.displayId()!=0)throw new IOException("APP_ON_BACKGROUND_DISPLAY");
                            if(STORE.denied().contains(task.packageName()))throw new IOException("SENSITIVE_APP");
                            WorkspacePolicy.requireAppAllowed(task.packageName());
                            target.put("taskId",taskId);
                        }
                        dispatch.check();
                        ForegroundDevice.provider(RECENTS,action.equals("recents")?"show":action.equals("switch")?"open":"home",target);
                    }
                }
                outcome="DISPATCHED";
                // Focus changes (including successful navigation) end ownership. Observe and start
                // again on the destination; never silently adopt an arbitrary newly focused app.
                try{SESSION.requireOwner(actor.key(),guard(actor,true));}catch(Exception changed){SESSION.stop("FOREGROUND_CHANGED");}
                return status().put("dispatched",true).put("observeRequired",true);
            }
        }catch(Exception failure){outcome=code(failure);if(!outcome.startsWith("FRAME_"))SESSION.stop(outcome);throw failure;}
        finally {
            navigationInFlight=false;
            PhoneTextInput.AUTOMATION_LOCK.unlock();
            audit(actor,operation,initial,outcome,imageHash);
            hideIfIdle();
        }
    }
    static JSONObject status()throws Exception{return new JSONObject().put("active",!SESSION.owner().isEmpty()).put("owner",SESSION.owner()).put("reason",SESSION.reason());}
    static void stopTurn(String thread,String turn){if(SESSION.owner().startsWith("agent:"+thread+":")&&(turn.isEmpty()||SESSION.owner().equals("agent:"+thread+":"+turn)))SESSION.stop("TURN_STOPPED");PROPOSALS.values().removeIf(p->p.owner.startsWith("agent:"+thread+":"));}
    static void stopAll(){SESSION.stop("RUNTIME_STOPPED");PROPOSALS.clear();REVOKED.clear();}
    private static void hide()throws Exception {
        OVERLAY.hide(owner->ForegroundDevice.provider(UI,"foreground/overlay",new JSONObject().put("active",false).put("owner",owner)));
    }
    private static void hideIfIdle()throws Exception {
        OVERLAY.hideIfIdle(SESSION::owner,owner->ForegroundDevice.provider(UI,"foreground/overlay",new JSONObject().put("active",false).put("owner",owner)));
    }
    static void bindConfirmation(JSONObject params)throws Exception {
        JSONObject args=params.getJSONObject("arguments");String id=args.optString("foregroundActionId");if(id.isEmpty())return;
        Proposal p=PROPOSALS.get(id);
        String owner="agent:"+params.getString("threadId")+":"+params.getString("turnId");
        if(p==null||!p.owner.equals(owner)||p.expires<System.currentTimeMillis()
                ||!PhoneConfirmation.validate(args).toString().equals(PhoneConfirmation.validate(p.card).toString()))throw new IOException("CONFIRMATION_CHANGED");
        params.put("foregroundProposal",id);
        SESSION.stop("AWAITING_CONFIRMATION");
    }
    static void answered(JSONObject params,JSONObject answer,String receipt) {
        Proposal p=PROPOSALS.get(params.optString("foregroundProposal"));if(p==null)return;
        p.approval.answer(receipt,"confirm".equals(answer.optString("decision")));
        if(!"confirm".equals(answer.optString("decision")))PROPOSALS.remove(p.id);
    }
    private static boolean consumeConfirmation(Actor actor,JSONObject args,ForegroundDevice.Snapshot s)throws Exception {
        String receipt=args.optString("confirmationId");if(receipt.isEmpty())return false;
        for(Proposal p:PROPOSALS.values())if(p.approval.matches(receipt)) {
            PROPOSALS.remove(p.id);
            p.approval.consume(receipt,binding(actor,args,s),System.currentTimeMillis());
            return true;
        }
        throw new IOException("CONFIRMATION_UNKNOWN");
    }
    private static ForegroundApproval.Binding binding(Actor actor,JSONObject args,ForegroundDevice.Snapshot snapshot)throws Exception {
        return new ForegroundApproval.Binding(actor.key(),canonicalAction(args),snapshot.content,snapshot.state.app(),snapshot.state.activity(),snapshot.state.window(),snapshot.state.keys());
    }
    /** User actions revoke the turn; heartbeat and transport failures only stop the session. */
    private static void end(String owner,String reason) {
        if(ForegroundHeartbeat.revokes(reason))revoke(owner,reason);
        else if(!owner.isEmpty()&&owner.equals(SESSION.owner()))SESSION.stop(reason);
    }
    private static void revoke(String owner,String reason) {
        if(owner.startsWith("agent:"))REVOKED.add(owner);
        PROPOSALS.values().removeIf(p->p.owner.equals(owner));
        SESSION.stop(reason);
    }
    private static String canonicalAction(JSONObject args)throws Exception {
        TreeMap<String,Object> fields=new TreeMap<>();
        for(String key:Set.of("action","x","y","toX","toY","durationMs","nodeId","text","packageName","taskId","effect","confirmationDetails"))if(args.has(key))fields.put(key,args.get(key));
        JSONArray pairs=new JSONArray();for(var entry:fields.entrySet())pairs.put(new JSONArray().put(entry.getKey()).put(entry.getValue()));return pairs.toString();
    }
    private static String nodeSummary(ForegroundDevice.Snapshot snapshot,JSONObject args)throws Exception {
        JSONObject selected=null;
        for(int i=0;i<snapshot.tree.length();i++) {
            JSONObject node=snapshot.tree.getJSONObject(i);
            if(args.has("nodeId")&&node.getString("id").equals(args.getString("nodeId")))selected=node;
            if(args.has("x")&&args.has("y")) {
                JSONArray bounds=node.getJSONArray("bounds");int x=args.getInt("x"),y=args.getInt("y");
                if(node.getBoolean("visible")&&x>=bounds.getInt(0)&&x<bounds.getInt(2)&&y>=bounds.getInt(1)&&y<bounds.getInt(3))selected=node;
            }
        }
        if(selected==null)return "";
        String role=selected.getString("class");
        if(!role.matches("[A-Za-z0-9_.$]{1,120}"))role="view";
        return new JSONObject().put("id",selected.getString("id")).put("class",role)
                .put("editable",selected.getBoolean("editable")).put("clickable",selected.getBoolean("clickable")).toString();
    }
    private static void audit(Actor actor,String action,ForegroundSession.State state,String outcome,String hash)throws Exception {
        STORE.append(System.currentTimeMillis(),Integer.toString(actor.uid),actor.thread,action,state,"",outcome,hash);
    }
    private static String code(Exception error){String message=error.getMessage();return message!=null&&message.matches("[A-Z_]+")?message:"FOREGROUND_UNAVAILABLE";}
}
