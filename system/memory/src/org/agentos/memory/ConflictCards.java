package org.agentos.memory;

import android.net.Uri;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** A projection of the live notification leases. Home keeps only opaque pin and removal choices. */
final class ConflictCards {
    static final Uri HOME=Uri.parse("content://org.agentos.memory.open-access/invitation-home");
    record Item(String id,long revision,InvitationConflicts.Conflict match) {
        JSONObject ref() throws Exception {
            return new JSONObject().put("decisionId",id).put("decisionRevision",revision);
        }
    }

    // Actions remain per-plan and revision bound, while the surface belongs to the invitation.
    record Group(String cardId,List<Item> items) {
        Group {
            // Decision insertion order survives a reschedule. The union needs chronological order.
            items=items.stream().sorted(java.util.Comparator.comparingLong(i->i.match.from())).toList();
        }
        Item first(){return items.get(0);}
        long expiresAt(){return items.stream().mapToLong(i->i.match.expiresAt()).min().orElseThrow();}
        long minutes(){
            long total=0,through=Long.MIN_VALUE;
            // Never double count a shared interval.
            for(Item item:items){
                var match=item.match;
                total+=Math.max(0,match.to()-Math.max(match.from(),through));
                through=Math.max(through,match.to());
            }
            return total/60_000;
        }
    }

    static String cardId(String id,long revision){return "memory.invite."+id+"."+revision;}

    private final MemoryStore store;
    private final InvitationConflicts input;
    ConflictCards(MemoryStore store){this(store,store.invitations);}
    ConflictCards(MemoryStore store,InvitationConflicts input){this.store=store;this.input=input;}

    boolean enabled(){return store.prefs.getBoolean("invitationCards",false);}

    // The switch is a preference, not evidence that a new post can reach Home.
    // Read setup only in Settings and the trusted status call, never on the
    // notification or model path. No invitation text or plan metadata is needed.
    enum Readiness { DISABLED, HOME_UPDATE_REQUIRED, NOTIFICATION_ACCESS_REQUIRED,
        SOURCE_REQUIRED, SOURCE_UNAVAILABLE, PLAN_REQUIRED, READY }

    record Setup(boolean enabled,boolean supported,Readiness state) {
        JSONObject json() throws Exception {
            return new JSONObject().put("enabled",enabled).put("supported",supported)
                    .put("state",state.name().toLowerCase(java.util.Locale.ROOT));
        }
    }

    Setup setup(String source,boolean access){
        boolean enabled=enabled(),supported=supportedHome();
        Readiness state;
        if(!enabled)state=Readiness.DISABLED;
        else if(!supported)state=Readiness.HOME_UPDATE_REQUIRED;
        else if(!access)state=Readiness.NOTIFICATION_ACCESS_REQUIRED;
        else if(source.isEmpty())state=Readiness.SOURCE_REQUIRED;
        else {
            try{
                var app=store.context.getPackageManager().getApplicationInfo(source,0);
                if(!app.enabled)state=Readiness.SOURCE_UNAVAILABLE;
                else state=ScheduleMemory.hasActive(store)?Readiness.READY:Readiness.PLAN_REQUIRED;
            }catch(android.content.pm.PackageManager.NameNotFoundException missing){
                state=Readiness.SOURCE_UNAVAILABLE;
            }
        }
        return new Setup(enabled,supported,state);
    }

    // A legacy Home can accept regular Feed writes but cannot read live invitations.
    boolean supportedHome(){
        var pm=store.context.getPackageManager();
        var home=pm.resolveContentProvider(FeedCards.AUTHORITY,0);
        return home!=null && pm.checkPermission("org.agentos.memory.READ_INVITATION_FEED",home.packageName)
                ==android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    void changed(){
        if(!store.decisions.watching())return;
        var resolver=store.context.getContentResolver();
        resolver.notifyChange(ScheduleDecisions.URI,null);
        resolver.notifyChange(HOME,null);
    }

    // Run under the store and notification locks after refreshing consent and retention.
    private List<Group> groups(){
        if(!enabled())return List.of();
        var byId=new LinkedHashMap<String,List<Item>>();
        for(Item item:store.decisions.notifications()){
            var invite=item.match.invite();
            String id=input.visibleCard(invite);
            if(id!=null)byId.computeIfAbsent(id,k->new ArrayList<>()).add(item);
        }
        return byId.entrySet().stream().map(e->new Group(e.getKey(),e.getValue())).toList();
    }

    // No Home Binder calls in the decision path. Build presentation outside both Memory locks.
    JSONObject snapshot() throws Exception {
        List<Group> visible;
        JSONArray retained;
        synchronized(store){
            synchronized(input){
                input.read(store.now());
                visible=groups();
                retained=input.cardIds();
            }
        }
        JSONArray cards=new JSONArray();
        for(Group group:visible)cards.put(ConflictPresentation.card(store.context,group));
        return new JSONObject().put("cards",cards).put("retained",retained);
    }

    private JSONObject citation(Item item) throws Exception {
        return item.ref().put("memory",store.explicit.get(item.match.plan().id(),false,true))
                .put("conflict",item.match.json());
    }

    JSONObject action(JSONObject p) throws Exception {
        String id=p.getString("decisionId");
        long revision=p.getLong("decisionRevision");
        synchronized(store){
            synchronized(input){
                input.read(store.now());
                for(Group group:groups())for(Item item:group.items){
                    if(!id.equals(item.id) || revision!=item.revision)continue;
                    var plan=item.match.plan();
                    JSONObject result=item.ref().put("state","current");
                    switch(p.getString("action")){
                        case "detail" -> {
                            JSONArray matches=new JSONArray();
                            for(Item other:group.items){
                                JSONObject entry=citation(other);
                                matches.put(entry);
                                if(other==item)result.put("memory",entry.get("memory")).put("conflict",entry.get("conflict"));
                            }
                            return result.put("source",input.source())
                                    .put("matches",matches).put("overlapMinutes",group.minutes())
                                    .put("invitation",item.match.invite().time().json(store.now()).put("state","invited"));
                        }
                        case "draft" -> {
                            return result.put("draft",ConflictPresentation.draft(store.context,item.match));
                        }
                        case "ignore" -> {
                            input.ignore(group.cardId);
                            changed();
                            return result.put("state","ignored");
                        }
                        case "correct" -> {
                            var slot=ScheduleMemory.Slot.parse(p.getJSONObject("schedule"));
                            String text=p.getString("text").strip();
                            if(plan.slot().equals(slot) && text.equals(store.explicit.get(plan.id(),false,true).getString("body")))
                                return result.put("state","unchanged");
                            JSONObject edit=new JSONObject().put("action","edit").put("id",plan.id())
                                    .put("revision",plan.revision()).put("text",text);
                            return result.put("state","corrected").put("memory",store.explicit.manage(edit,false,slot));
                        }
                        default -> throw new IllegalArgumentException("INVALID_INVITATION_ACTION");
                    }
                }
                return new JSONObject().put("state","unavailable");
            }
        }
    }
}
