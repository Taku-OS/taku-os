package org.agentos.memory;

import java.time.ZoneId;
import java.util.HashSet;
import java.util.Map;
import org.agentos.notebook.NotebookStore;
import org.json.JSONArray;
import org.json.JSONObject;

/** Real store, controlled provider responses and an observable notification sink. */
final class SourceDecisionTests implements SourceDecisions.Port {
    private final MemoryStore store;
    private final StoreTests tests;
    private final SourceDecisions sources;
    private final JSONObject calendar=new JSONObject();
    private final JSONArray tasks=new JSONArray();
    private final HashSet<String> posted=new HashSet<>();
    private int calls, alerts;
    private long alarm;
    private boolean installed,blocked,toggleDuringRead,expectOutageAfterSelection;
    private volatile java.util.concurrent.CountDownLatch entered,resume;
    private String availability="ready";

    SourceDecisionTests(StoreTests tests,MemoryStore store){
        this.store=store;
        this.tests=tests;
        sources=new SourceDecisions(store,this);
    }
    public JSONObject read(String method,JSONObject request)throws Exception{
        calls++;
        if(method.equals("personalTaskResult"))
            return new JSONObject(tasks.getJSONObject(0).toString()).put("result.txt","Synthetic task result");
        if(method.equals("personalTasks"))return new JSONObject().put("items",tasks);
        var result=new JSONObject().put("state",availability)
                .put("items",new JSONArray(calendar.toJSONArray(calendar.names()).toString()));
        if(expectOutageAfterSelection){expectOutageAfterSelection=false;availability="unavailable";}
        if(toggleDuringRead){toggleDuringRead=false;toggle("plugin",true);}
        var latch=entered;
        if(latch!=null && latch.getCount()>0){
            latch.countDown();
            if(!resume.await(5,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError("calendar read timeout");
        }
        return result;
    }
    public void changed(){}
    public boolean pluginAvailable(){return installed;}
    public void alarm(long at){alarm=at;}
    public String remind(String id,long remaining){if(blocked)return "blocked";alerts++;posted.add(id);return "posted";}
    public void cancel(String id){posted.remove(id);}
    private JSONObject update(String action)throws Exception{
        return new JSONObject().put("action",action).put("revision",store.prefs.getLong("sourceRevision",0));
    }
    private void toggle(String kind,boolean enabled)throws Exception{
        sources.update(update("toggle").put("source",kind).put("enabled",enabled));
    }
    private JSONObject select(JSONObject event)throws Exception{
        return new JSONObject(event.toString()).put("action","select").put("notify",true)
                .put("revision",store.prefs.getLong("sourceRevision",0));
    }
    private JSONObject event(int id,long begin)throws Exception{
        JSONObject row=new JSONObject().put("eventId",id).put("begin",begin).put("end",begin+3600000)
                .put("title","Synthetic appointment").put("calendarId",99).put("hasAlarm",false);
        calendar.put(id+":"+begin,row);
        return row;
    }
    private JSONObject row(String key)throws Exception{
        JSONArray items=sources.snapshot().getJSONArray("items");
        for(int i=0;i<items.length();i++)if(key.equals(items.getJSONObject(i).getString("occurrenceId")))return items.getJSONObject(i);
        return null;
    }
    private void check(boolean b,String message){tests.check(b,message);}
    void run()throws Exception{
        var first=sources.snapshot();
        check(first.getJSONArray("items").length()==0 && calls==0 && !first.getBoolean("pluginAvailable"),"off by default");
        long start=store.now()/60000*60000+600000;
        var one=event(7,start);
        var another=event(8,start);
        var later=event(7,start+86400000);
        String key="cal:7:"+start;
        var selection=select(one);
        sources.update(selection);
        check(alerts==1 && posted.contains(key) && alarm==start,"selected occurrence in lead window");
        tests.fails(()->sources.update(selection),"stale policy");
        sources.refresh();
        new SourceDecisions(store,this).refresh();
        check(alerts==1 && sources.snapshot().getJSONArray("items").length()==1,"restart does not repeat or follow a series");
        sources.update(select(another));
        check(alerts==2 && posted.size()==2,"same title and interval keep distinct identities");
        sources.update(select(later));
        check(alerts==2 && row("cal:7:"+(start+86400000)).getString("state").equals("scheduled"),"recurrence independent");
        sources.update(update("remove").put("occurrenceId",key));
        check(!posted.contains(key) && posted.size()==1,"one withdrawal keeps the other event");
        sources.update(select(one));
        check(alerts==2,"regrant does not replay a notification");
        another.put("hasAlarm",true);
        sources.refresh();
        check(posted.isEmpty() && row("cal:8:"+start).getString("owner").equals("calendar"),"system alarm owns delivery");
        var future=event(9,start+3600000);
        sources.update(select(future));
        calendar.remove("8:"+start);
        sources.refresh();
        check(row("cal:8:"+start)==null && alerts==2,"deletion invalidates");
        tests.fails(()->sources.update(select(another)),"deleted event cannot be followed");
        var data=store.prefs.getString("calendarWatches","");
        check(!data.contains("Synthetic appointment"),"no titles in grant storage");
        var plans=new ScheduleMemory.Slot(start,start+3600000,ZoneId.of("UTC"));
        String noteId="a".repeat(64);
        NotebookStore.change(Map.of(noteId,1));
        JSONObject plan,excerpt,hidden;
        synchronized(store){
            plan=store.explicit.manual("source-plan","A project meeting",true,plans);
            hidden=store.explicit.manual("private-plan","Private meeting",false,plans);
            excerpt=store.explicit.excerpt("source-note","Bring the draft",true,new ExplicitMemory.Note(noteId,1,"knowledge",0),"Draft",ExplicitMemory.Details.NONE,true);
        }
        check(!row(key).has("plan"),"matching times alone never merge");
        check(sources.references(one).getJSONArray("plans").length()==1,"only active grants");
        tests.fails(()->sources.update(select(one).put("plan",hidden)),"ignore unshared plan");
        tests.fails(()->sources.update(select(later).put("plan",plan)),"same series, different time");
        sources.update(select(one).put("plan",plan).put("note",excerpt));
        check(row(key).getJSONObject("plan").getString("id").equals(plan.getString("id"))
                && row(key).getJSONObject("note").getString("noteId").equals(noteId),"explicit reference provenance");
        check(!store.prefs.getString("calendarWatches","").contains("Bring the draft"),"reference only");
        var page=sources.calendar(new JSONObject()).getJSONArray("items");
        JSONObject reopened=null;
        for(int i=0;i<page.length();i++)if(page.getJSONObject(i).optLong("eventId")==7
                && page.getJSONObject(i).optLong("begin")==start)reopened=page.getJSONObject(i);
        check(reopened!=null && reopened.getBoolean("notify") && reopened.has("plan") && reopened.has("note"),
                "picker restores the selected occurrence only");
        var request=SourceDecisions.selection(reopened,store.prefs.getLong("sourceRevision",0),true,
                reopened.getJSONObject("plan"),reopened.getJSONObject("note"));
        check(!request.toString().contains("draft") && !request.has("title"),"permission prompt holds identifiers only");
        sources.update(request);
        var library=new java.util.HashMap<String,Integer>();
        library.put(noteId,1);
        for(int i=1;i<=33;i++)library.put(String.format(java.util.Locale.ROOT,"%064x",i),1);
        NotebookStore.change(library);
        synchronized(store){
            for(int i=1;i<=33;i++)store.explicit.excerpt("more-"+i,"Other note "+i,true,
                    new ExplicitMemory.Note(String.format(java.util.Locale.ROOT,"%064x",i),1,"knowledge",0),"Other",ExplicitMemory.Details.NONE,true);
            store.getWritableDatabase().execSQL("UPDATE explicit_memory SET modified=modified-100000 WHERE id=?",
                    new Object[]{excerpt.getString("id")});
        }
        var choices=sources.references(one).getJSONArray("notes");
        check(choices.length()==33 && choices.getJSONObject(32).getString("id").equals(excerpt.getString("id")),
                "editor keeps an older authorized excerpt outside the first page");
        sources.update(SourceDecisions.selection(one,store.prefs.getLong("sourceRevision",0),false,plan,choices.getJSONObject(32)));
        check(row(key).has("note") && row(key).has("plan"),"changing notify preserves both references");
        NotebookStore.change(Map.of(noteId,2));
        check(row(key).has("note"),"an edited note keeps the excerpt the user chose");
        NotebookStore.change(Map.of());
        check(!row(key).has("note") && row(key).has("plan"),"deleting the note drops only that reference");
        store.explicitAction("explicitManage",plan.put("action","use").put("allowUse",false),true);
        check(!row(key).has("plan") && alerts==2,"withdrawn plan gone, independent calendar retained");
        availability="unavailable";
        check(!row(key).has("title") && row(key).getString("state").equals("unavailable"),"hide stale content during outage");
        availability="ready";
        one.put("end",start+7200000);
        check(row(key)==null,"changed interval needs new selection");
        availability="permission";
        sources.refresh();
        check(sources.snapshot().getJSONArray("items").length()==0 && alarm==0,"permission loss clears grants and alarm");
        availability="ready";
        scheduling(start);
        int calendarAlerts=alerts;
        long nudge=store.saveNudge("evening","fixture","body","",store.now());
        String taskId="1771234567000";
        store.nudgeTask(nudge,taskId);
        var done=new JSONObject().put("kind","task").put("taskId",taskId).put("state","completed")
                .put("memoryNudge",nudge).put("at",store.now()).put("prompt","never deliver this");
        check(!sources.signal(done),"handoff opt-in required");
        toggle("task",true);
        done.put("at",store.now());
        tasks.put(done);
        check(sources.signal(done) && row("task:"+taskId).getString("owner").equals("task_notification"),"finish uses task slot");
        check(!row("task:"+taskId).has("prompt") && alerts==calendarAlerts,"no raw result or second notification");
        done.put("memoryNudge",nudge+1);
        check(!sources.signal(done) && row("task:"+taskId)==null,"forged lineage");
        done.put("memoryNudge",nudge).put("state","running");
        check(!sources.signal(done),"nonterminal task");
        done.put("state","failed");
        check(row("task:"+taskId).getString("state").equals("failed"),"failed terminal");
        var detail=sources.taskResult(row("task:"+taskId));
        check(detail.getLong("memoryNudge")==nudge && detail.getString("taskId").equals(taskId)
                && detail.getString("result.txt").equals("Synthetic task result") && !detail.has("prompt"),
                "open the exact delegated task without its prompt");
        tests.fails(()->sources.taskResult(new JSONObject(done.toString()).put("at",done.getLong("at")-1)),
                "an older terminal row cannot open a different result");
        done.put("state","cancelled");
        check(row("task:"+taskId).getString("state").equals("cancelled"),"terminal cancellation");
        store.discardNudge(nudge);
        tests.fails(()->sources.taskResult(done),"removed task no longer opens");
        check(row("task:"+taskId)==null,"source removed");
        toggle("task",false);
        toggle("arrival",true);
        JSONObject arrival=new JSONObject().put("kind","arrival").put("eventId","trip-9").put("placeId","studio").put("at",store.now())
                .put("latitude",5).put("longitude",10);
        check(sources.signal(arrival) && !sources.signal(arrival),"arrival single receipt");
        check(!row("arrival:trip-9").has("latitude") && !row("arrival:trip-9").has("longitude"),"no coordinates");
        check(row("arrival:trip-9").getString("placeId").equals("studio"),"identify the place without coordinates");
        installed=true;
        toggle("plugin",true);
        var offer=new JSONObject().put("kind","plugin").put("candidateId","candidate").put("observerId","list")
                .put("policyRevision",3).put("state","presented").put("at",store.now()).put("records",new JSONArray().put("secret"));
        check(!sources.signal(new JSONObject(offer.toString()).put("state","accepted")),"no acceptance without a presentation");
        check(sources.signal(offer) && !sources.signal(offer),"optional host can submit only one presentation");
        check(!sources.signal(offer.put("state","accepted").put("policyRevision",4)),"wrong version cannot take ownership");
        check(sources.signal(offer.put("policyRevision",3)) && !sources.signal(offer),"accept once");
        check(row("hint:candidate").getString("state").equals("accepted") && !row("hint:candidate").has("records")
                && alerts==calendarAlerts,"upgrade in place without payload or second alert");
        toggle("arrival",false);
        toggle("plugin",false);
        check(sources.snapshot().getJSONArray("items").length()==0,"scoped revocation");
        check(!sources.signal(offer) && !sources.signal(arrival),"late callbacks cannot restore disabled sources");
        toggle("plugin",true);
        check(!sources.signal(offer.put("at",store.now())),"prior grant cannot supply a presentation after re-enable");
        permissionOrdering();
        outageRecovery();
    }

    // Pause after the remote answer has been captured, before the controller sees it.
    private void expectStale(StoreTests.Failure read,StoreTests.Failure concurrent)throws Exception{
        entered=new java.util.concurrent.CountDownLatch(1);
        resume=new java.util.concurrent.CountDownLatch(1);
        var result=new java.util.concurrent.FutureTask<String>(()->{
            try{read.run();return "committed";}
            catch(IllegalStateException stale){return stale.getMessage();}
        });
        new Thread(result,"calendar-reply").start();
        try{
            check(entered.await(5,java.util.concurrent.TimeUnit.SECONDS),"calendar IPC entered");
            concurrent.run();
            resume.countDown();
            check("STALE_SOURCE_POLICY".equals(result.get(5,java.util.concurrent.TimeUnit.SECONDS)),
                    "a superseded calendar reply cannot commit or revoke");
        }finally{resume.countDown();entered=null;}
    }

    private void permissionOrdering()throws Exception{
        long start=store.now()+600_000;
        for(int i=0;i<2;i++){
            boolean picker=i==0;
            var previous=event(40+i,start);
            var current=event(42+i,start);
            String id="cal:"+(42+i)+":"+start;
            availability="permission";
            expectStale(()->{
                if(picker)sources.calendar(new JSONObject());
                else sources.update(select(previous));
            },()->{
                availability="ready";
                sources.revokeCalendar();
                sources.update(select(current));
            });
            check(row(id)!=null && posted.contains(id) && alarm==start,
                    "late denial leaves the newer selection, alert and alarm intact");
            // No policy edit here. A newer refresh alone supersedes the delayed denial.
            availability="permission";
            expectStale(()->sources.calendar(new JSONObject()),()->{
                availability="ready";
                sources.refresh();
            });
            check(posted.contains(id) && alarm==start,"a newer calendar refresh wins without a policy write");
            sources.revokeCalendar();
        }
        var first=event(44,start);
        int before=alerts;
        expectStale(()->sources.update(select(first)),()->{
            sources.revokeCalendar();
            sources.revokeCalendar();
        });
        check(row("cal:44:"+start)==null,"an interrupted first selection is not persisted");
        check(alerts==before && alarm==0,"no alert after a permission change with an empty watch set");
        sources.update(select(first));
        check(alerts==before+1,"a fresh first selection succeeds");
        sources.revokeCalendar();
    }

    private void outageRecovery()throws Exception{
        long now=store.now(),begin=now+240_000;
        int before=alerts;
        var due=event(45,begin);
        // The initial selection succeeds but its delivery read encounters an outage.
        expectOutageAfterSelection=true;
        sources.update(select(due));
        check(alerts==before && alarm>now && alarm<=now+61_000 && alarm<begin,
                "four minutes remaining: retry in the window");
        availability="ready";
        long original=store.prefs.getLong("testNow",0);
        try{
            if(BuildFlags.DEBUG)store.prefs.edit().putLong("testNow",alarm).commit();
            sources.refresh(); // Scheduled wake only, no intervening list or edit.
            check(alerts==before+1 && posted.contains("cal:45:"+begin),"recovery delivers the pending alert");
            availability="unavailable";
            sources.refresh();
            check(alarm==begin,"a posted alert does not get an accelerated retry");
            availability="ready";
            sources.refresh();
            check(alerts==before+1,"no replay after an outage");
        }finally{
            store.prefs.edit().putLong("testNow",original).commit();
            sources.revokeCalendar();
        }
    }

    private void scheduling(long start)throws Exception{
        int before=alerts;
        var due=event(25,start).put("hasAlarm",true);
        var gone=event(26,start+7200000);
        sources.update(select(due));
        sources.update(select(gone));
        calendar.remove("26:"+gone.getLong("begin"));
        due.put("hasAlarm",false);
        sources.snapshot();
        check(alarm<=store.now() && alerts==before,"pruning on read keeps the outstanding due alarm");
        toggleDuringRead=true;
        sources.refresh();
        check(alerts==before+1 && posted.contains("cal:25:"+start),"toggle during IPC cannot consume a wake");
        toggle("plugin",false);
        availability="unavailable";
        sources.snapshot();
        check(posted.contains("cal:25:"+start),"transient outage does not retract an already-posted generic alert");
        availability="ready";
        var retry=event(27,start);
        blocked=true;
        sources.update(select(retry));
        check("blocked".equals(row("cal:27:"+start).getString("state")) && alarm<start,"blocked is retryable");
        blocked=false;
        sources.refresh();
        sources.refresh();
        check(alerts==before+2 && posted.contains("cal:27:"+start),"permission restored, exactly one notification");
        var subscribed=event(28,start).put("subscription","delivered");
        sources.update(select(subscribed));
        check("task_notification".equals(row("cal:28:"+start).getString("owner")) && alerts==before+2,
                "matching visible proposal owns delivery");
        subscribed.put("subscription","none");
        sources.refresh();
        check(alerts==before+2,"dismissing the task must not replay a Memory alert");
        var candidate=event(29,store.now()+SourceDecisions.LEAD-1_000).put("subscription","possible");
        sources.update(select(candidate));
        check(alarm<start && alerts==before+2,"immediate subscription can deliver first");
        candidate.put("subscription","none");
        sources.refresh();
        check(alerts==before+3,"a binding alone cannot swallow an alert");

        // Hold an older read while a native alert appears. A second refresh
        // must not be overtaken by the earlier response.
        entered=new java.util.concurrent.CountDownLatch(1);
        resume=new java.util.concurrent.CountDownLatch(1);
        var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
        try{
            var slow=pool.submit(()->{sources.refresh();return true;});
            check(entered.await(5,java.util.concurrent.TimeUnit.SECONDS),"calendar read entered");
            due.put("hasAlarm",true);
            var newer=pool.submit(()->{sources.refresh();return true;});
            resume.countDown();
            slow.get(5,java.util.concurrent.TimeUnit.SECONDS);
            newer.get(5,java.util.concurrent.TimeUnit.SECONDS);
            check(!posted.contains("cal:25:"+start),"newer calendar evidence wins");
        }finally{resume.countDown();pool.shutdownNow();entered=null;}
        sources.revokeCalendar();
        check(posted.isEmpty() && alarm==0 && sources.snapshot().getJSONArray("items").length()==0,
                "permission change clears selections and notifications without a stale read");
    }
}
