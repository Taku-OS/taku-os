package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Exact private-thread cleanup, kept separate from the installed UI/dining runtime. */
final class MeetingLookBridge {
    private static final Map<NativeBridge.Call,String> requests=Collections.synchronizedMap(new WeakHashMap<>());
    private static final LinkedHashMap<Integer,Long> retired=new LinkedHashMap<>();
    static void bind(NativeBridge.Call call,String requestId) { requests.put(call,requestId); }
    static String requestId(NativeBridge.Call call) { String id=requests.remove(call);return id==null?"":id; }
    static void forgetProjection(String id)throws Exception {
        if(!MeetingLookRecommendations.owns(id)||!id.matches("[a-f0-9-]{36}"))throw new IOException("unavailable");
        JSONObject existing=AgentViews.snapshot(id);
        if(existing!=null&&existing.optJSONArray("turns")!=null&&existing.getJSONArray("turns").length()!=0)
            throw new IOException("private_thread_not_empty");
        AgentViews.remove(id);
        File projection=new File(AgentViews.ROOT,id+".json");
        if(projection.isFile()&&!projection.delete())throw new IOException("unavailable");
    }
    static void forget(String thread) {
        if(!MeetingLookRecommendations.owns(thread))return;
        synchronized(NativeBridge.class) {
            for(var entry:NativeBridge.calls.entrySet()) {
                NativeBridge.Call call=entry.getValue();
                if(call.params!=null&&thread.equals(call.params.optString("threadId"))&&NativeBridge.calls.remove(entry.getKey(),call)) {
                    synchronized(retired){retired.put(entry.getKey(),System.nanoTime()+TimeUnit.MINUTES.toNanos(2));while(retired.size()>256)retired.remove(retired.keySet().iterator().next());}
                    call.result.completeExceptionally(new IOException("cancelled"));
                }
            }
            for(NativeBridge.Call call:NativeBridge.inbox) {
                if(call.params!=null&&thread.equals(call.params.optString("threadId"))&&NativeBridge.inbox.remove(call))call.result.completeExceptionally(new IOException("cancelled"));
            }
            NativeBridge.admissions.forgetMeetingLook(thread);
            NativeBridge.state.remove(thread);NativeBridge.audio.remove(thread);NativeBridge.phonePermissions.remove(thread);
            try{if(CodexAppServer.shared!=null)NativeBridge.enqueue(new NativeBridge.Call("taku/meetingLookForget",new JSONObject().put("threadId",thread)));}catch(Exception ignored){}
        }
    }
    static boolean retiredResponse(int id) {
        synchronized(retired){long now=System.nanoTime();retired.entrySet().removeIf(entry->entry.getValue()<=now);return retired.containsKey(id);}
    }
    static void closed(){requests.clear();synchronized(retired){retired.clear();}}
}
