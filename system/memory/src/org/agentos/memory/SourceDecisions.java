package org.agentos.memory;

import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Personal sources share no event payload with the chat or inference pipeline.
 * Calendar grants name one instance, never a recurring series. A task must also
 * have an exact local handoff. Only the original surface may interrupt the user.
 */
final class SourceDecisions {
    static final long LEAD = 15 * 60_000L, DAY = 86_400_000L;
    private static final int LIMIT = 32;
    private static final String REV = "sourceRevision", WATCHES = "calendarWatches",
            CLAIMS = "calendarClaims", RECEIPTS = "sourceReceipts";
    private static final Set<String> SWITCHES = Set.of("task", "arrival", "plugin");
    private final MemoryStore store;
    private final SharedPreferences prefs;
    private final Port port;
    // A slow read must never apply an older calendar observation after a newer one.
    // Settings, receipt delivery and revocation stay live while Binder is in flight.
    private final Object observations=new Object();
    // Access changes must invalidate even the first in-flight selection, when
    // the persisted policy and watch set have not changed yet.
    private long calendarEpoch;

    private record CalendarRead(long revision,long epoch) {}

    private synchronized CalendarRead beforeCalendarRead(){
        return new CalendarRead(revision(),calendarEpoch);
    }

    private boolean current(CalendarRead read){
        return read.revision()==revision() && read.epoch()==calendarEpoch;
    }

    // Call under the commit lock for both positive and negative responses.
    private void validate(CalendarRead read,JSONObject answer)throws Exception{
        if(!current(read))throw new IllegalStateException("STALE_SOURCE_POLICY");
        if("permission".equals(answer.optString("state")))revokeCalendar();
    }

    interface Port {
        JSONObject read(String method, JSONObject params) throws Exception;
        void alarm(long at);
        String remind(String key, long remaining);
        void cancel(String key);
        void changed();
        boolean pluginAvailable();
    }

    SourceDecisions(MemoryStore store, Port port) {
        this.store=store;
        this.prefs=store.prefs;
        this.port=port;
    }

    private long revision(){return prefs.getLong(REV,0);}
    static boolean hasWatches(android.content.Context context){
        return !"{}".equals(context.getSharedPreferences("memory",0).getString(WATCHES,"{}"));
    }
    boolean active(){
        return !"{}".equals(prefs.getString(WATCHES,"{}")) || !"{}".equals(prefs.getString(RECEIPTS,"{}"))
                || !"{}".equals(prefs.getString(CLAIMS,"{}"));
    }
    private long since(String kind){return prefs.getLong("sourceSince."+kind,0);}
    private JSONObject entries(String key)throws Exception{return new JSONObject(prefs.getString(key,"{}"));}
    private static List<String> keys(JSONObject items){
        List<String> keys=new ArrayList<>();
        items.keys().forEachRemaining(keys::add);
        return keys;
    }
    private void requireRevision(long expected){
        if(expected!=revision())throw new IllegalStateException("STALE_SOURCE_POLICY");
    }
    private static void save(SharedPreferences.Editor changes){
        if(!changes.commit())throw new IllegalStateException("SOURCE_WRITE_FAILED");
    }

    private static String key(JSONObject event)throws Exception{
        return "cal:"+event.getLong("eventId")+":"+event.getLong("begin");
    }

    private static JSONObject identity(JSONObject event)throws org.json.JSONException{
        return new JSONObject().put("eventId",event.getLong("eventId")).put("calendarId",event.getLong("calendarId"))
                .put("begin",event.getLong("begin")).put("end",event.getLong("end"));
    }

    private static boolean same(JSONObject a,JSONObject b)throws Exception{
        return b!=null && key(a).equals(key(b)) && a.getLong("calendarId")==b.getLong("calendarId")
                && a.getLong("end")==b.getLong("end");
    }

    private JSONObject read(String method,JSONObject params)throws Exception{
        try{return port.read(method,params);}
        catch(Exception unavailable){return new JSONObject().put("state","unavailable");}
    }

    JSONObject calendar(JSONObject request)throws Exception{
        int offset=Math.max(0,request.optInt("offset"));
        var read=beforeCalendarRead();
        var page=read("personalCalendar",new JSONObject().put("offset",offset));
        synchronized(this){
            validate(read,page);
            if("ready".equals(page.optString("state"))){
                var watches=entries(WATCHES);
                for(var entry:instances(page).entrySet()){
                    var watch=watches.optJSONObject(entry.getKey());
                    if(watch==null || !same(watch,entry.getValue()))continue;
                    var row=entry.getValue();
                    row.put("notify",watch.getBoolean("notify")).put("version",watch.getLong("version"));
                    synchronized(store){
                        store.prune();
                        row.put("plan",current(watch,"plan")).put("note",current(watch,"note"));
                    }
                }
            }
            return page.put("revision",revision());
        }
    }

    synchronized void revokeCalendar()throws Exception{
        calendarEpoch++;
        var watches=entries(WATCHES);
        if(watches.length()==0)return;
        save(prefs.edit().remove(WATCHES).putLong(REV,revision()+1));
        for(String id:keys(watches))port.cancel(id);
        port.alarm(0);
        port.changed();
    }

    private JSONObject selected(JSONObject watches)throws Exception{
        if(watches.length()==0)return new JSONObject().put("state","empty");
        JSONArray ids=new JSONArray();
        JSONObject starts=new JSONObject();
        for(String id:keys(watches)){
            var item=watches.getJSONObject(id);
            ids.put(item.getLong("eventId"));
            starts.put(item.getLong("eventId")+":"+item.getLong("begin"),true);
        }
        return read("personalCalendar",new JSONObject().put("ids",ids).put("starts",starts));
    }

    private static Map<String,JSONObject> instances(JSONObject response)throws Exception{
        Map<String,JSONObject> result=new HashMap<>();
        if("ready".equals(response.optString("state"))){
            JSONArray rows=response.getJSONArray("items");
            for(int i=0;i<rows.length();i++){
                var row=rows.getJSONObject(i);
                result.put(key(row),row);
            }
        }
        return result;
    }

    // Explicit association is separate from overlap. Two simultaneous meetings
    // without a user-confirmed link remain two independent occurrences.
    synchronized JSONObject references(JSONObject input)throws Exception{
        JSONArray plans=new JSONArray(),notes=new JSONArray();
        JSONObject watch=input.has("eventId")?entries(WATCHES).optJSONObject(key(input)):null;
        synchronized(store){
            store.prune();
            for(var plan:ScheduleMemory.active(store,store.now())){
                if(plan.slot().start()!=input.optLong("begin") || plan.slot().end()!=input.optLong("end"))continue;
                plans.put(reference(store.explicit.get(plan.id(),false,true)));
                if(plans.length()==LIMIT)break;
            }
            try(var c=store.getReadableDatabase().rawQuery("SELECT m.id FROM explicit_memory m JOIN note_evidence n"
                    +" ON n.explicit_id=m.id WHERE m.allowed=1 AND m.body IS NOT NULL AND n.source_kind<>'"+ExplicitMemory.CAPTURE+"'"+store.explicit.verified("m.id")
                    +" ORDER BY m.modified DESC LIMIT 32",null)){
                while(c.moveToNext())notes.put(reference(store.explicit.get(c.getString(0),false,true)));
            }
            if(watch!=null && same(watch,input)){
                includeCurrent(plans,current(watch,"plan"));
                includeCurrent(notes,current(watch,"note"));
            }
        }
        return new JSONObject().put("plans",plans).put("notes",notes);
    }

    private static void includeCurrent(JSONArray choices,JSONObject current)throws Exception{
        if(current==null)return;
        for(int i=0;i<choices.length();i++)
            if(current.getString("id").equals(choices.getJSONObject(i).getString("id")))return;
        choices.put(current);
    }

    // Only IDs and versions survive a permission prompt. Always revalidate
    // the instance and both links through update() after the grant returns.
    static JSONObject selection(JSONObject event,long revision,boolean notify,JSONObject plan,JSONObject note)throws org.json.JSONException{
        var input=identity(event).put("action","select").put("revision",revision).put("notify",notify);
        if(plan!=null)input.put("plan",new JSONObject(plan,new String[]{"id","revision"}));
        if(note!=null)input.put("note",new JSONObject(note,new String[]{"id","revision"}));
        return input;
    }

    private static JSONObject reference(JSONObject item)throws Exception{
        return new JSONObject().put("id",item.getString("id")).put("revision",item.getInt("revision"))
                .put("text",item.getString("body")).put("noteId",item.opt("noteId"))
                .put("noteRevision",item.opt("noteRevision"));
    }

    private JSONObject current(JSONObject watch,String name)throws Exception{
        if(!watch.has(name))return null;
        JSONObject ref=watch.getJSONObject(name);
        JSONObject item;
        try{item=store.explicit.get(ref.getString("id"),false,true);}
        catch(IllegalArgumentException withdrawn){return null;}
        if(item.getInt("revision")!=ref.getInt("revision"))return null;
        if(name.equals("note"))return item.has("noteId")?reference(item):null;
        if(!item.has("schedule"))return null;
        var slot=ScheduleMemory.Slot.parse(item.getJSONObject("schedule"));
        return slot.start()==watch.getLong("begin") && slot.end()==watch.getLong("end")?reference(item):null;
    }

    JSONObject update(JSONObject input)throws Exception{
        long expected=input.getLong("revision");
        String action=input.getString("action");
        CalendarRead pending=null;
        JSONObject watch=null,answer=null;
        if(action.equals("select")){
            watch=identity(input);
            pending=beforeCalendarRead();
            if(pending.revision()!=expected)throw new IllegalStateException("STALE_SOURCE_POLICY");
            answer=selected(new JSONObject().put(key(watch),watch));
        }
        synchronized(this){
            requireRevision(expected);
            var edit=prefs.edit();
            var watches=entries(WATCHES);
            String cancel=null;
            switch(action){
                case "toggle" -> {
                    String kind=input.getString("source");
                    if(!SWITCHES.contains(kind))throw new IllegalArgumentException("INVALID_SOURCE");
                    boolean enabled=input.getBoolean("enabled");
                    if(enabled!=(since(kind)>0)){
                        edit.putLong("sourceSince."+kind,enabled?store.now():0);
                        var receipts=entries(RECEIPTS);
                        for(String id:keys(receipts))if(kind.equals(receipts.getJSONObject(id).getString("kind")))receipts.remove(id);
                        edit.putString(RECEIPTS,receipts.toString());
                    }
                }
                case "select" -> {
                    validate(pending,answer);
                    if(!"ready".equals(answer.optString("state")))throw new IllegalStateException("CALENDAR_UNAVAILABLE");
                    String id=key(watch);
                    if(!same(watch,instances(answer).get(id)))throw new IllegalStateException("STALE_INSTANCE");
                    watch.put("notify",input.getBoolean("notify"));
                    for(String name:List.of("plan","note"))if(input.has(name)){
                        var ref=input.getJSONObject(name);
                        watch.put(name,new JSONObject().put("id",ref.getString("id")).put("revision",ref.getInt("revision")));
                    }
                    if(watches.length()>=LIMIT && !watches.has(id))throw new IllegalStateException("SOURCE_LIMIT");
                    synchronized(store){
                        store.prune();
                        if(watch.getLong("begin")<=store.now())throw new IllegalStateException("STALE_INSTANCE");
                        for(String name:List.of("plan","note"))if(watch.has(name) && current(watch,name)==null)
                            throw new IllegalStateException("STALE_REFERENCE");
                    }
                    watches.put(id,watch.put("version",expected+1));
                    edit.putString(WATCHES,watches.toString());
                    if(!watch.getBoolean("notify"))cancel=id;
                }
                case "remove" -> {
                    cancel=input.getString("occurrenceId");
                    if(watches.remove(cancel)==null)throw new IllegalStateException("STALE_INSTANCE");
                    edit.putString(WATCHES,watches.toString());
                }
                default -> throw new IllegalArgumentException("INVALID_SOURCE_ACTION");
            }
            save(edit.putLong(REV,expected+1));
            if(cancel!=null)port.cancel(cancel);
        }
        if(!action.equals("toggle"))refresh();
        port.changed();
        return new JSONObject().put("revision",revision());
    }


    private record Handoff(String field,String origin) {}

    private Map<String,Handoff> handoffs(){
        Map<String,Handoff> result=new HashMap<>();
        synchronized(store){
            store.prune();
            try(var rows=store.getReadableDatabase().rawQuery(
                    "SELECT task_id,'memoryId',id FROM memories WHERE task_id<>''"
                    +" UNION ALL SELECT task,'memoryNudge',id FROM nudges WHERE task<>''"
                    +" ORDER BY 1 DESC LIMIT 32",null)){
                while(rows.moveToNext())result.put(rows.getString(0),new Handoff(rows.getString(1),rows.getString(2)));
            }
        }
        return result;
    }

    private JSONObject task(JSONObject input,Map<String,Handoff> local,long now)throws Exception{
        String id=input.optString("taskId");
        var link=local.get(id);
        long at=input.optLong("at");
        if(since("task")==0 || link==null || !link.origin.equals(input.optString(link.field))
                || at<since("task") || at>now || at<=now-7*DAY
                || !Set.of("completed","failed","cancelled").contains(input.optString("state")))return null;
        return new JSONObject().put("kind","task").put("occurrenceId","task:"+id).put("taskId",id)
                .put(link.field,link.origin).put("state",input.getString("state")).put("at",at)
                .put("expiresAt",at+7*DAY).put("owner","task_notification");
    }

    // Explicit tap only. Bind the response to this terminal handoff and
    // recheck the local record after IPC. The result never enters the ledger.
    JSONObject taskResult(JSONObject original)throws Exception{
        JSONObject request;
        synchronized(this){
            request=task(original,handoffs(),store.now());
            if(request==null)throw new IllegalStateException("STALE_TASK");
        }
        var result=port.read("personalTaskResult",request);
        synchronized(this){
            var row=task(result,handoffs(),store.now());
            if(row==null || !request.getString("taskId").equals(row.getString("taskId"))
                    || request.getLong("at")!=row.getLong("at"))throw new IllegalStateException("STALE_TASK");
            return row.put("result.txt",result.opt("result.txt"));
        }
    }

    // A live completion invalidates the UI. Listing re-reads the durable task and
    // original reference, so process restarts or a removed thread cannot resurrect it.
    synchronized boolean signal(JSONObject input)throws Exception{
        String kind=input.getString("kind");
        if(!SWITCHES.contains(kind) || since(kind)==0)return false;
        long at=input.getLong("at"),now=store.now();
        if(at<since(kind) || at>now || at<=now-DAY)return false;
        if(kind.equals("task")){
            if(task(input,handoffs(),now)==null)return false;
            port.changed();
            return true;
        }
        boolean plugin=kind.equals("plugin");
        String token=input.getString(plugin?"candidateId":"eventId");
        if(token.isBlank() || token.length()>128)return false;
        String id=(plugin?"hint:":"arrival:")+token;
        var receipts=entries(RECEIPTS);
        trimReceipts(receipts,now);
        var prior=receipts.optJSONObject(id);
        String status=plugin?input.getString("state"):"arrived";
        JSONObject row=new JSONObject().put("kind",kind).put("occurrenceId",id).put("at",at)
                .put("owner",plugin?"proactivity":"arrival").put("expiresAt",at+DAY).put("state",status);
        if(plugin){
            String observer=input.getString("observerId");
            long version=input.getLong("policyRevision");
            if(!Set.of("presented","accepted").contains(status) || version<1 || observer.isBlank() || observer.length()>128)
                return false;
            row.put("observerId",observer).put("policyRevision",version);
            if(status.equals("accepted") && prior==null)return false;
            if(prior!=null && (!"presented".equals(prior.optString("state")) || !status.equals("accepted")
                    || !observer.equals(prior.optString("observerId")) || version!=prior.optLong("policyRevision")
                    || at<prior.optLong("at")))return false;
        }else{
            if(prior!=null)return false;
            String place=input.optString("placeId").strip();
            if(place.isEmpty() || place.length()>128)return false;
            row.put("placeId",place);
        }
        receipts.put(id,row);
        trimReceipts(receipts,now);
        save(prefs.edit().putString(RECEIPTS,receipts.toString()));
        port.changed();
        return true;
    }

    private void trimReceipts(JSONObject receipts,long now)throws Exception{
        String oldest=null;
        for(String id:keys(receipts)){
            var item=receipts.getJSONObject(id);
            if(item.getLong("expiresAt")<=now || since(item.getString("kind"))==0)receipts.remove(id);
            else if(oldest==null || item.getLong("at")<receipts.getJSONObject(oldest).getLong("at"))oldest=id;
        }
        if(receipts.length()>LIMIT)receipts.remove(oldest);
    }

    JSONObject snapshot()throws Exception{return collect(false);}
    void refresh()throws Exception{
        // A change broadcast arriving during an IPC invalidates its evidence
        // even when the selected instances and the policy did not change.
        synchronized(this){calendarEpoch++;}
        collect(true);
    }

    private JSONObject collect(boolean deliver)throws Exception{
        synchronized(observations){
            while(true){
                var result=observe(deliver);
                if(result!=null)return result;
            }
        }
    }

    private static long retryBeforeStart(long now,long begin){
        long remaining=begin-now;
        return remaining<=1?begin:now+Math.min(60_000,remaining/2);
    }

    private JSONObject observe(boolean deliver)throws Exception{
        JSONObject watches;
        CalendarRead read;
        boolean tasks;
        synchronized(this){
            read=beforeCalendarRead();
            watches=entries(WATCHES);
            tasks=!deliver && since("task")>0;
        }
        // No policy/store lock during IPC. A concurrent policy edit requires
        // a fresh observation, not abandoning a consumed one-shot alarm.
        var remote=selected(watches);
        var current=instances(remote);
        JSONObject terminal=new JSONObject().put("items",new JSONArray());
        if(tasks){
            var links=handoffs();
            if(!links.isEmpty())terminal=read("personalTasks",new JSONObject().put("ids",new JSONArray(links.keySet())));
        }
        synchronized(this){
            if(!current(read))return null;
            long now=store.now();
            var items=new JSONArray();
            String state=remote.getString("state");
            var claims=entries(CLAIMS);
            for(String id:keys(claims))if(claims.getJSONObject(id).getLong("begin")<=now)claims.remove(id);
            long next=Long.MAX_VALUE;
            boolean removed=false;
            for(String id:keys(watches)){
                var watch=watches.getJSONObject(id);
                long begin=watch.getLong("begin");
                JSONObject event=current.get(id);
                if(begin<=now || state.equals("permission") || (state.equals("ready") && !same(watch,event))){
                    port.cancel(id);
                    watches.remove(id);
                    removed=true;
                    continue;
                }
                var item=identity(watch).put("kind","calendar").put("occurrenceId",id)
                        .put("version",watch.getLong("version")).put("expiresAt",begin).put("notify",watch.getBoolean("notify"));
                boolean due=begin-now<=LEAD;
                var existing=claims.optJSONObject(id);
                boolean pending=existing==null || "blocked".equals(existing.getString("state"));
                if(event==null){
                    // A temporary outage must leave an unclaimed alert a chance
                    // to recover before expiry. Never replay uncertain posts.
                    long retry=due && pending && watch.getBoolean("notify")
                            ?retryBeforeStart(now,begin):Math.min(begin,now+300_000);
                    next=Math.min(next,retry);
                    items.put(item.put("state","unavailable").put("owner","none"));
                    continue;
                }
                boolean external=event.getBoolean("hasAlarm");
                String subscription=event.optString("subscription");
                if(subscription.equals("delivered") && due && watch.getBoolean("notify"))
                    claims.put(id,new JSONObject().put("state","delegated").put("begin",begin));
                boolean delivered=subscription.equals("delivered") || (claims.has(id)
                        && "delegated".equals(claims.getJSONObject(id).optString("state")));
                boolean alerts=watch.getBoolean("notify") && !external && !delivered;
                String owner=external?"calendar":delivered?"task_notification":alerts?"memory":"review";
                String status=due?"approaching":"scheduled";
                next=Math.min(next,due?begin:begin-LEAD);
                if(!alerts || !due)port.cancel(id);
                if(due && alerts){
                    if(!pending)status=existing.getString("state");
                    else if("possible".equals(subscription) && now<begin-LEAD+60_000){
                        // Allow the existing immediate proposal to publish first.
                        // A binding alone is not proof that anything was delivered.
                        next=Math.min(next,begin-LEAD+60_000);
                    }else if(deliver){
                        // Record the attempt before IPC. Never resend a dismissed or
                        // uncertain notification, even after a restart or re-selection.
                        var claim=new JSONObject().put("begin",begin).put("state","claimed");
                        claims.put(id,claim);
                        save(prefs.edit().putString(CLAIMS,claims.toString()));
                        status=port.remind(id,begin-now);
                        claim.put("state",status);
                        if("blocked".equals(status))next=Math.min(next,retryBeforeStart(now,begin));
                    }else{
                        if(existing!=null)status="blocked";
                        // Reading a list can prune another watch and re-arm the
                        // shared alarm. Never skip an outstanding due delivery.
                        next=Math.min(next,now);
                    }
                }
                item.put("calendarName",event.optString("calendarName")).put("subscription",subscription);
                item.put("title",event.optString("title")).put("owner",owner).put("state",status).put("hasAlarm",external);
                synchronized(store){
                    store.prune();
                    item.put("plan",current(watch,"plan")).put("note",current(watch,"note"));
                }
                items.put(item);
            }
            if(removed)save(prefs.edit().putString(WATCHES,watches.toString()).putLong(REV,read.revision()+1));
            if(deliver || removed)port.alarm(next==Long.MAX_VALUE?0:next);
            var receipts=entries(RECEIPTS);
            trimReceipts(receipts,now);
            var changes=prefs.edit();
            if(!claims.toString().equals(prefs.getString(CLAIMS,"{}")))changes.putString(CLAIMS,claims.toString());
            if(!receipts.toString().equals(prefs.getString(RECEIPTS,"{}")))changes.putString(RECEIPTS,receipts.toString());
            changes.apply();
            for(String id:keys(receipts))items.put(receipts.getJSONObject(id));
            if(tasks && terminal.has("items")){
                var links=handoffs();
                var rows=terminal.getJSONArray("items");
                for(int i=0;i<rows.length();i++){
                    var item=task(rows.getJSONObject(i),links,now);
                    if(item!=null)items.put(item);
                }
            }
            var result=new JSONObject().put("items",items).put("revision",revision()).put("calendarState",state)
                    .put("pluginAvailable",port.pluginAvailable()).put("taskState",!tasks?"off":terminal.has("items")?"ready":"unavailable");
            for(String kind:SWITCHES)result.put(kind,since(kind)>0);
            return result;
        }
    }
}
