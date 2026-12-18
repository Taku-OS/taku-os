package org.agentos.memory;

import android.app.NotificationManager;
import android.content.ComponentName;
import android.os.SystemClock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Local, read-only consumer of notification receipts. No notification bodies in SQLite,
 * chat tasks or the decision response. Recompute against current authorized plans on read.
 */
final class InvitationConflicts {
    enum Origin { NOTIFICATION, LIVE_MODE, SKYDIVE }

    /** Common input after the owner has verified consent and supplied a final semantic result.
     * The model never supplies the origin, identity, clock, revision or lease. */
    record Invitation(Origin origin,String id,long revision,long observedAt,long validUntil,
                      String intent,ScheduleMemory.Slot time) {
        static Invitation parse(Origin origin,String id,long revision,long observedAt,long validUntil,
                                JSONObject selection)throws Exception{
            String intent=selection.getString("intent");
            ScheduleMemory.Slot time=switch(intent){
                case "invite_self" -> ScheduleMemory.Slot.parse(selection);
                case "other_person","cancelled","ambiguous","unrelated" -> null;
                default -> throw new IllegalArgumentException("INVALID_INVITATION_INTENT");
            };
            return new Invitation(origin,id,revision,observedAt,validUntil,intent,time);
        }
        long expiresAt(){return time==null?validUntil:Math.min(validUntil,time.end());}
    }

    record Conflict(Invitation invite,ScheduleMemory.Plan plan,long from,long to) {
        long expiresAt(){return Math.min(to,Math.min(invite.validUntil,plan.retainedUntil()));}
        JSONObject json() throws Exception {
            return new JSONObject().put("kind","schedule_conflict").put("origin",invite.origin.name())
                    .put("invitationId",invite.id).put("invitationRevision",invite.revision)
                    .put("observedAt",invite.observedAt).put("scheduleId",plan.id()).put("scheduleRevision",plan.revision())
                    .put("overlapStart",from).put("overlapEnd",to).put("overlapMinutes",(to-from)/60000)
                    .put("expiresAt",expiresAt()).put("authorized",true);
        }
    }
    static Conflict overlap(Invitation invite,ScheduleMemory.Plan plan,long now) {
        if(invite.time==null || invite.expiresAt()<=now || plan.retainedUntil()<=now)return null;
        long from=Math.max(invite.time.start(),plan.slot().start());
        long to=Math.min(invite.time.end(),plan.slot().end());
        return from<to && to>now ? new Conflict(invite,plan,from,to) : null;
    }

    static List<Conflict> evaluate(Invitation invite,List<ScheduleMemory.Plan> plans,long now){
        if(invite.id.isBlank() || invite.revision<=0)return List.of();
        return plans.stream().map(plan->overlap(invite,plan,now))
                .filter(java.util.Objects::nonNull).toList();
    }

    private static final String SOURCE="invitationSource";
    private static final long INPUT_TTL=120_000;
    private static final int MAX_ACTIVE=32;
    interface Dispatcher { void enqueue(String token) throws Exception; }
    private final MemoryStore store;
    private final BooleanSupplier listenerGranted;
    private final Dispatcher dispatcher;
    private final LinkedHashMap<String,Entry> active=new LinkedHashMap<>();
    // Bus receipts are asynchronous. A reservation has no right to displace an accepted event.
    private final Map<String,Ticket> reservations=new HashMap<>();
    private record Removed(long postTime,long until) {}
    private final Map<String,Removed> removed=new HashMap<>();
    private final android.os.Handler timer=new android.os.Handler(android.os.Looper.getMainLooper());
    private static final class Entry {
        final String id=UUID.randomUUID().toString();
        final String key;
        Entry(String key){this.key=key;}
        long revision,observedAt,lastPost,deadline;
        String version,zone,token,input,state="pending",model;
        Invitation invitation;
    }
    record Ticket(String key,long observedAt,String zone) {}
    InvitationConflicts(MemoryStore store) {
        this(store, () -> store.context.getSystemService(NotificationManager.class)
                        .isNotificationListenerAccessGranted(new ComponentName(store.context,"org.agentos.memory.NotificationTap")),
                token -> BrokerClient.call("compareInvitation",new JSONObject().put("token",token)));
    }
    InvitationConflicts(MemoryStore store,BooleanSupplier listenerGranted,Dispatcher dispatcher) {
        this.store=store;
        this.listenerGranted=listenerGranted;
        this.dispatcher=dispatcher;
    }

    static boolean supported(String pkg) {
        return !pkg.isBlank() && !pkg.startsWith("org.agentos.") && !pkg.startsWith("org.taku.")
                && !MemoryStore.NEVER_OBSERVED.contains(pkg);
    }
    String source(){return store.prefs.getString(SOURCE,"");}
    boolean access(){return listenerGranted.getAsBoolean();}
    synchronized void select(String pkg) throws Exception {
        if (!pkg.isEmpty()) {
            if (!supported(pkg) || !access()) throw new SecurityException("NOTIFICATION_ACCESS_REQUIRED");
            store.context.getPackageManager().getApplicationInfo(pkg,0);
        }
        if (!source().equals(pkg)) {
            clear();
            store.prefs.edit().putString(SOURCE,pkg).apply();
            store.changed();
            store.decisions.signal();
        }
    }
    private void clear(){
        reservations.clear();
        active.clear();
        removed.clear();
    }

    private void retire(String key,long at){
        active.remove(key);
        reservations.remove(key);
        // Keep only the key and ordering information for one pending-input lifetime.
        Removed marker=new Removed(at,SystemClock.elapsedRealtime()+INPUT_TTL);
        removed.put(key,marker);
        timer.postDelayed(()->{
            synchronized(this){removed.remove(key,marker);}
        },INPUT_TTL);
    }

    synchronized void remove(String key,long postedAt){
        Ticket waiting=reservations.get(key);
        Entry e=active.get(key);
        if(waiting==null && e==null)return;
        if(postedAt<(waiting!=null?waiting.observedAt:e.lastPost))return;
        retire(key,postedAt);
        store.decisions.signal();
    }
    synchronized void disconnect(){clear();store.decisions.signal();}

    synchronized Ticket posted(String key,String pkg,long at) {
        if(key==null || key.isBlank() || at<=0 || !supported(pkg) || !source().equals(pkg))return null;
        Removed marker=removed.get(key);
        if(marker!=null && SystemClock.elapsedRealtime()<marker.until && at<=marker.postTime)return null;
        Ticket waiting=reservations.get(key);
        Entry e=active.get(key);
        if((waiting!=null && at<waiting.observedAt) || (e!=null && at<e.lastPost))return null;
        Ticket ticket=new Ticket(key,at,ZoneId.systemDefault().getId());
        reservations.put(key,ticket);
        return ticket;
    }

    synchronized void rejected(Ticket ticket){
        if(reservations.get(ticket.key)==ticket){
            retire(ticket.key,ticket.observedAt);
            store.decisions.signal();
        }
    }

    // Never discard an unexpired invite (even one with no overlap yet), an unresolved
    // comparison or a key being updated. If all slots are protected, decline the new job.
    private boolean makeRoom(long now){
        if(active.size()<MAX_ACTIVE)return true;
        String victim=null;
        long oldest=Long.MAX_VALUE;
        for(var item:active.entrySet()){
            Entry e=item.getValue();
            if(reservations.containsKey(item.getKey()))continue;
            if(e.token!=null && pending(e.token)!=null)continue;
            if(e.invitation!=null && e.invitation.time!=null && e.invitation.expiresAt()>now)continue;
            if(e.lastPost<oldest){victim=item.getKey();oldest=e.lastPost;}
        }
        if(victim==null)return false;
        retire(victim,oldest);
        return true;
    }

    /** Called only by the event-source worker after the first-party bus has accepted the event. */
    void accepted(Ticket ticket,JSONObject receipt,String text) {
        String token=null;
        try {
            JSONObject result=receipt.optBoolean("ok")?receipt.optJSONObject("result"):null;
            String version=result==null?"":result.optString("notificationVersion");
            if(version.isEmpty()){rejected(ticket);return;}
            boolean hasPlan;
            synchronized(store){hasPlan=ScheduleMemory.hasActive(store);}
            synchronized(this) {
                if(reservations.get(ticket.key)!=ticket)return;
                if(!hasPlan || !access()){rejected(ticket);return;}
                Entry e=active.get(ticket.key);
                if(e==null){
                    if(!makeRoom(store.now())){reservations.remove(ticket.key);return;}
                    e=new Entry(ticket.key);
                    active.put(ticket.key,e);
                }
                reservations.remove(ticket.key);
                removed.remove(ticket.key);
                e.lastPost=ticket.observedAt;
                if(version.equals(e.version)){
                    // If the worker reached the handoff during a repost, replace its
                    // cancelled reservation without shifting relative dates or the revision.
                    if(!"superseded".equals(e.state))return;
                } else {
                    // A later, genuine edit may restore prior wording. A replay at the
                    // same timestamp cannot displace the current accepted version.
                    if(result.optBoolean("duplicate") && ticket.observedAt<=e.observedAt)return;
                    e.version=version;
                    e.revision++;
                    e.invitation=null;
                    e.observedAt=ticket.observedAt;
                    e.zone=ticket.zone;
                }
                e.state="pending";
                e.model=null;
                e.deadline=SystemClock.elapsedRealtime()+INPUT_TTL;
                e.input=new JSONObject().put("observedAt",Instant.ofEpochMilli(e.observedAt)
                        .atZone(ZoneId.of(e.zone)).toOffsetDateTime().toString())
                        .put("zone",e.zone).put("message",text).toString();
                token=e.token=UUID.randomUUID().toString();
            }
            final String reservation=token;
            timer.postDelayed(()->{
                synchronized(this){
                    Entry e=pending(reservation);
                    if(e!=null)finish(e,"expired");
                    store.decisions.signal();
                }
            },INPUT_TTL);
            dispatcher.enqueue(token);
        } catch(Exception failed) {
            if(token==null){rejected(ticket);return;}
            synchronized(this) {
                Entry e=active.get(ticket.key);
                if(e!=null && token.equals(e.token))finish(e,"unavailable");
            }
        } finally {store.decisions.signal();}
    }
    private static void finish(Entry e,String state){
        e.input=null; e.token=null; e.state=state;
    }
    private Entry pending(String token){
        if(token.isEmpty())return null;
        for(Entry e:active.values())if(token.equals(e.token)){
            if(SystemClock.elapsedRealtime()>=e.deadline){finish(e,"expired");return null;}
            return e;
        }
        return null;
    }
    // Opening the model session can take seconds. Only give the broker the routing
    // choice until the session is ready, then release the text exactly once.
    JSONObject prepare(String token) throws Exception {
        synchronized(store){return claim(token,null,ScheduleMemory.hasActive(store));}
    }
    JSONObject input(String token,String model) throws Exception {
        synchronized(store){return claim(token,model,ScheduleMemory.hasActive(store));}
    }
    private synchronized JSONObject claim(String token,String model,boolean hasPlan) throws Exception {
        Entry e=pending(token);
        if(e==null || e.input==null)return new JSONObject();
        if(reservations.containsKey(e.key)){
            finish(e,"superseded");
            return new JSONObject();
        }
        String current=store.organizeModel();
        if(!access() || !hasPlan || (model!=null && !current.equals(model))){
            finish(e,"withdrawn");
            store.decisions.signal();
            return new JSONObject();
        }
        if(model==null)return new JSONObject().put("model",current);
        String input=e.input;
        e.input=null;
        return new JSONObject().put("input",input);
    }
    void complete(String token,JSONObject result) {
        synchronized(store){
            long now=store.now();
            resolve(token,result,ScheduleMemory.active(store,now),now);
            store.decisions.signal();
        }
    }
    private synchronized void resolve(String token,JSONObject result,List<ScheduleMemory.Plan> plans,long now) {
        Entry e=pending(token);
        if(e==null)return;
        if(!access()){clear();return;}
        if(plans.isEmpty()){finish(e,"withdrawn");return;}
        JSONObject selection=result.optJSONObject("selection");
        if(selection==null){finish(e,"unavailable");return;}
        e.model=result.optString("model");
        try {
            e.invitation=Invitation.parse(Origin.NOTIFICATION,e.id,e.revision,e.observedAt,Long.MAX_VALUE,selection);
            finish(e,state(e.invitation,evaluate(e.invitation,plans,now),now));
        } catch(Exception invalid){finish(e,"ambiguous");}
    }

    private static String state(Invitation event,List<Conflict> matches,long now){
        if(event.expiresAt()<=now)return "expired";
        if(event.time==null)return event.intent;
        return matches.isEmpty()?"no_overlap":"conflict";
    }

    // Both the original four-field reference and the new opaque handle are version bound.
    static JSONObject resolve(JSONObject status,JSONObject requested) throws Exception {
        boolean handle=requested.has("decisionId") || requested.has("decisionRevision");
        boolean pair=!handle || requested.has("invitationId") || requested.has("invitationRevision")
                || requested.has("scheduleId") || requested.has("scheduleRevision");
        JSONArray matches=status.getJSONArray("conflicts");
        for(int i=0;i<matches.length();i++){
            JSONObject row=matches.getJSONObject(i);
            if(handle && (!row.getString("decisionId").equals(requested.getString("decisionId"))
                    || row.getLong("decisionRevision")!=requested.getLong("decisionRevision")))continue;
            if(pair && (!row.getString("invitationId").equals(requested.getString("invitationId"))
                    || row.getLong("invitationRevision")!=requested.getLong("invitationRevision")
                    || !row.getString("scheduleId").equals(requested.getString("scheduleId"))
                    || row.getInt("scheduleRevision")!=requested.getInt("scheduleRevision")))continue;
            return new JSONObject().put("state","current").put("conflict",row);
        }
        return new JSONObject().put("state","unavailable");
    }

    // Caller holds the store lock. Never link two events by title or by time alone.
    synchronized Invitation anchor(String id,long now){
        Map<String,Invitation> events=new LinkedHashMap<>();
        store.sessions.collect(events,now);
        if(access())for(Entry e:active.values()){
            if(!reservations.containsKey(e.key) && e.invitation!=null)events.put(e.id,e.invitation);
        }
        Invitation found=events.get(id);
        return found!=null && found.expiresAt()>now?found:null;
    }

    // Re-evaluate all origins against one current schedule snapshot. Notification access
    // has no bearing on independently granted Live Mode or Skydive sessions.
    synchronized JSONObject read(long now) throws Exception {
        boolean allowed=access();
        if(!allowed)clear();
        Map<String,Invitation> events=new LinkedHashMap<>();
        Map<String,Entry> notifications=new LinkedHashMap<>();
        Map<String,String> states=new LinkedHashMap<>();
        var awaiting=new HashSet<String>();
        for(Entry e:active.values()){
            if(reservations.containsKey(e.key)){awaiting.add(e.id);continue;}
            if(e.token!=null)pending(e.token);
            notifications.put(e.id,e);
            events.put(e.id,e.invitation!=null?e.invitation:
                    new Invitation(Origin.NOTIFICATION,e.id,e.revision,e.observedAt,Long.MAX_VALUE,e.state,null));
        }
        long next=store.sessions.collect(events,now);
        List<ScheduleMemory.Plan> plans=events.isEmpty()?List.of():ScheduleMemory.active(store,now);
        var matches=new ArrayList<Conflict>();
        JSONArray decisions=new JSONArray();
        for(Invitation event:events.values()){
            List<Conflict> hits=evaluate(event,plans,now);
            matches.addAll(hits);
            String state=state(event,hits,now);
            states.put(event.id,state);
            Entry entry=notifications.get(event.id);
            decisions.put(new JSONObject().put("origin",event.origin.name()).put("invitationId",event.id)
                    .put("revision",event.revision).put("state",state)
                    .put("initialState",entry==null?event.intent:entry.state)
                    .put("model",entry==null?null:entry.model));
        }
        JSONArray conflicts=store.decisions.reconcile(matches,states,awaiting,now,next);
        return new JSONObject().put("source",source()).put("notificationAccess",allowed)
                .put("decisions",decisions).put("conflicts",conflicts);
    }
}
