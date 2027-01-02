package org.agentos.memory;

import android.net.Uri;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.agentos.notebook.LibraryAccess;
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
    private List<Group> groups(boolean inspecting){
        if(!enabled() && !inspecting)return List.of();
        var byId=new LinkedHashMap<String,List<Item>>();
        for(Item item:store.decisions.notifications()){
            var invite=item.match.invite();
            String id=inspecting?input.reviewCard(invite):input.visibleCard(invite);
            if(id!=null)byId.computeIfAbsent(id,k->new ArrayList<>()).add(item);
        }
        return byId.entrySet().stream().map(e->new Group(e.getKey(),e.getValue())).toList();
    }

    // Keep all citations in Memory. A secondary change must invalidate Ask even
    // when the first route, displayed times and number of overlaps did not change.
    private record Revision(String id,long version) {}
    private record Membership(List<Revision> refs,String token) {}
    private final java.util.Map<String,Membership> memberships=new LinkedHashMap<>();
    private long snapshotRevision;

    /** Leases live in memory, so unlike the stores nothing else would refuse this on a locked phone. */
    JSONObject snapshot() throws Exception {
        LibraryAccess.require(store.context);
        JSONObject live=live();
        LibraryAccess.require(store.context);
        return live;
    }

    private JSONObject live() throws Exception {
        List<Group> visible;
        JSONArray retained;
        long revision;
        FeedCards.Design design;
        var tokens=new LinkedHashMap<String,String>();
        synchronized(store){
            design=FeedCards.Design.of(store);
            synchronized(input){
                input.read(store.now());
                visible=groups(false);
                retained=input.cardIds();
                revision=++snapshotRevision;
                for(Group group:visible){
                    var refs=group.items.stream().map(i->new Revision(i.id,i.revision)).toList();
                    var previous=memberships.get(group.cardId);
                    if(previous==null || !previous.refs.equals(refs)){
                        previous=new Membership(refs,java.util.UUID.randomUUID().toString());
                        memberships.put(group.cardId,previous);
                    }
                    tokens.put(group.cardId,previous.token);
                }
                // A provisional repost hides the text while keeping this placement alive.
                var kept=new java.util.HashSet<String>();
                for(int i=0;i<retained.length();i++)kept.add(retained.getString(i));
                memberships.keySet().retainAll(kept);
            }
        }
        JSONArray cards=new JSONArray();
        for(Group group:visible){
            try{
                var card=ConflictPresentation.card(store.context,design,group,tokens.get(group.cardId));
                // At most 32 cards, each at most 8 Ki UTF-16 units, plus the bounded ID list.
                if(card.toString().length()<=8192)cards.put(card);
                else android.util.Log.w("TakuMemory","Oversized invitation omitted");
            }catch(org.json.JSONException | IllegalArgumentException failure){
                android.util.Log.w("TakuMemory","Invalid invitation omitted");
            }
        }
        return new JSONObject().put("revision",revision).put("cards",cards).put("retained",retained)
                .put("designs",design.json());
    }

    private JSONObject citation(Item item) throws Exception {
        return item.ref().put("memory",store.explicit.get(item.match.plan().id(),false,true))
                .put("conflict",item.match.json());
    }

    JSONObject action(JSONObject p) throws Exception {
        String id=p.getString("decisionId");
        long revision=p.getLong("decisionRevision");
        LibraryAccess.require(store.context);
        synchronized(store){
            synchronized(input){
                input.read(store.now());
                for(Group group:groups(store.personal.managed()))for(Item item:group.items){
                    if(!id.equals(item.id) || revision!=item.revision)continue;
                    if(p.has("expectedMatches")){
                        var expected=p.getJSONArray("expectedMatches");
                        if(expected.length()!=group.items.size())return new JSONObject().put("state","unavailable");
                        for(int i=0;i<expected.length();i++){
                            var ref=group.items.get(i);
                            if(!expected.getString(i).equals(ref.id+"/"+ref.revision))
                                return new JSONObject().put("state","unavailable");
                        }
                    }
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
                            var invitation=item.match.invite();
                            result.put("source",input.source()).put("draft",ConflictPresentation.draft(store.context,item.match))
                                    .put("matches",matches).put("invitation",invitation.description(store.now()));
                            return invitation.startOnly()!=null?result.put("startOnly",true):result.put("overlapMinutes",group.minutes());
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
