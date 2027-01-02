package org.agentos.memory;

import android.app.NotificationManager;
import android.content.ComponentName;
import android.os.SystemClock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.HashSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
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
                      String intent,ScheduleMemory.Slot time,ZonedDateTime startOnly) {
        Invitation(Origin origin,String id,long revision,long observedAt,long validUntil,
                   String intent,ScheduleMemory.Slot time){
            this(origin,id,revision,observedAt,validUntil,intent,time,null);
        }
        // A point is never represented as a guessed interval. Session adapters
        // and the legacy notification policy still require both endpoints.
        static Invitation fromStart(String id,long revision,long observedAt,JSONObject selection)throws Exception{
            if(!selection.getString("end").isEmpty())throw new IllegalArgumentException("INVALID_INVITATION_END");
            ZoneId zone=ZoneId.of(selection.getString("zone"));
            long at=ScheduleMemory.Slot.instant(selection.getString("start"),zone);
            return new Invitation(Origin.NOTIFICATION,id,revision,observedAt,at,"invite_start",null,
                    Instant.ofEpochMilli(at).atZone(zone));
        }
        boolean timed(){return time!=null || startOnly!=null;}
        ZoneId zone(){return startOnly!=null?startOnly.getZone():time.zone();}
        JSONObject description(long now)throws Exception{
            JSONObject value=startOnly==null?time.json(now):new JSONObject()
                    .put("start",startOnly.toLocalDateTime().toString()).put("zone",zone().getId())
                    .put("startOnly",true);
            return value.put("state","invited");
        }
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
        long expiresAt(){return Math.min(to,invite.validUntil);}
        JSONObject json() throws Exception {
            var result=new JSONObject().put("kind","schedule_conflict").put("origin",invite.origin.name())
                    .put("invitationId",invite.id).put("invitationRevision",invite.revision)
                    .put("observedAt",invite.observedAt).put("scheduleId",plan.id()).put("scheduleRevision",plan.revision())
                    .put("expiresAt",expiresAt()).put("authorized",true);
            if(invite.startOnly!=null)return result.put("startOnly",true).put("invitationStart",from);
            return result.put("overlapStart",from).put("overlapEnd",to).put("overlapMinutes",(to-from)/60000);
        }
    }
    static Conflict overlap(Invitation invite,ScheduleMemory.Plan plan,long now) {
        if(!invite.timed() || invite.expiresAt()<=now)return null;
        if(invite.startOnly!=null){
            long at=invite.startOnly.toInstant().toEpochMilli();
            return plan.slot().start()<=at && at<plan.slot().end()?new Conflict(invite,plan,at,at):null;
        }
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
    // The Assistant gives the bus RPC 10 seconds. Bound the entire reservation,
    // including queue time, independently of the later model-input lease.
    private static final long RECEIPT_TTL=12_000;
    private static final long COMPARISON_GRACE_MS=2_000;
    private static final long INPUT_TTL=120_000;
    private static final int RECENT_VERSIONS=32;
    private static final int MAX_ACTIVE=32;
    interface Dispatcher { void enqueue(String token) throws Exception; }
    private final MemoryStore store;
    private final BooleanSupplier listenerGranted;
    private final Dispatcher dispatcher;
    private final LongSupplier elapsed;
    private final LinkedHashMap<String,Entry> active=new LinkedHashMap<>();
    // Bus receipts are asynchronous. A reservation has no right to displace an accepted event.
    private final Map<String,Ticket> reservations=new LinkedHashMap<>();
    // A reminder belongs to a live Android post. Neither comparison eviction
    // nor expiry of the short replay marker ends that notification's lifetime.
    private final Map<String,Ticket> reminders=new HashMap<>();
    private record Removed(long postTime,long until) {}
    private final Map<String,Removed> removed=new HashMap<>();
    // Do not reclassify a still-posted notification under a replacement grant.
    // A pending receipt owns its marker by identity, even if two posts have the
    // same timestamp. Never retain the ticket, capture or message for this.
    private record Retirement(long postTime,String version) {}
    private final Map<String,Retirement> retiredVersions=new HashMap<>();
    private final android.os.Handler timer=new android.os.Handler(android.os.Looper.getMainLooper());
    private static final class Entry {
        final String id=UUID.randomUUID().toString();
        final String key;
        Entry(String key){this.key=key;}
        long revision,observedAt,lastPost,deadline;
        long preparedAt,claimedAt,finishedAt;
        String version,zone,token,input,state="pending",model,runtime;
        long policyRevision;
        String chargedDay,routeVersion;
        boolean managed(){return runtime!=null;}
        final HashSet<String> contentKeys = new HashSet<>();
        Invitation invitation;
        Ticket owner;
        // A local comparison works even when the bus has no subscribers or dedupe log.
        // Keep only normalized versions for this notification's lifetime, never bodies.
        final LinkedHashSet<String> recent=new LinkedHashSet<>();
        boolean replay(String candidate,long postedAt){
            return postedAt==lastPost && !candidate.equals(version) && recent.contains(candidate);
        }
        void remember(String candidate){
            recent.remove(candidate);
            recent.add(candidate);
            if(recent.size()>RECENT_VERSIONS)recent.remove(recent.iterator().next());
            version=candidate;
        }
    }
    enum Route { MESSAGE, STALE }
    enum Delivery { UNCLAIMED, CARD, REVIEW, MESSAGE }

    private record PlanRef(String id,int revision) {}

    // Capture and bus receipts run on different workers. Adjacent reservations of
    // the same Android key share only the row ID, never the notification text.
    private static final class CaptureLink { String row; }
    final class Ticket implements Runnable {
        // The receipt identifies one notification version. Only the corresponding capture
        // waits for this outcome. Other apps and unrelated messages are never serialized.
        final CompletableFuture<Route> outcome=new CompletableFuture<>();
        final String key,zone,pkg;
        final long observedAt,deadline;
        boolean comparison;
        final boolean ordinary;
        private final CaptureLink capture;
        // A provisional post borrows the lifecycle ID. Only admission of a
        // different version advances the revision, even without a bus subscriber.
        final String occurrenceId;
        private long sourceRevision;
        private final long cardGeneration;
        private Delivery delivery=Delivery.UNCLAIMED;
        // This choice belongs to the admitted version, which can outlive its
        // comparison entry when no plans are available or a slot is reclaimed.
        private boolean ignored;
        private boolean comparisonEvicted;
        private String cardId(){return ConflictCards.cardId(occurrenceId,sourceRevision);}
        private CompletableFuture<Void> waitingForComparison;
        private String notificationEvent, reminderEvent;
        private Proactive.Capture reminder;
        private long receiptMs;
        private long evidenceRevision;
        private java.util.Set<PlanRef> evidence=java.util.Set.of();
        private String version;
        private Retirement retirement;
        private long lastPost;
        Ticket(String key,String pkg,long observedAt,boolean comparison,boolean home,boolean ordinary,Ticket displaced){
            capture=displaced==null?new CaptureLink():displaced.capture;
            Ticket owner=reminders.get(key);
            Ticket previous=owner!=null?owner:displaced;
            occurrenceId=previous==null?UUID.randomUUID().toString():previous.occurrenceId;
            this.key=key;
            this.pkg=pkg;
            this.comparison=comparison;
            this.ordinary=ordinary;
            cardGeneration=comparison && home && store.conflictCards.enabled()
                    ?store.prefs.getLong("invitationCardGeneration",0):-1;
            this.observedAt=lastPost=observedAt;
            zone=ZoneId.systemDefault().getId();
            deadline=elapsed.getAsLong()+RECEIPT_TTL;
        }
        // This is evidence of the existing nudge path, never a visibility ACK.
        void reminderObserved(Proactive.Capture capture,JSONObject receipt){
            synchronized(InvitationConflicts.this){
                if(!comparison || reminders.get(key)!=this || capture.ticket()!=this)return;
                reminder=capture;
                reminderEvent=eventId(receipt);
                store.decisions.shadowChanged();
            }
        }
        // Serialized by MemoryStore.ingest. Only an identical capture may inherit
        // the callback displaced before the first receipt arrived.
        boolean attach(String row,boolean inserted){
            synchronized(InvitationConflicts.this){
                if(inserted)capture.row=row;
                if(!comparison && reservations.get(key)==this){
                    release(key);
                    admit(this,row);
                }
                return row.equals(capture.row);
            }
        }
        // A filtered or rejected ordinary-only post cannot authorize the old version.
        void endCapture(){
            synchronized(InvitationConflicts.this){
                if(!comparison && reservations.get(key)==this)remove(key,observedAt);
            }
        }
        void cancel(){
            outcome.complete(Route.STALE);
        }
        // One owner per admitted version. Changing presentation settings cannot
        // transfer an in-flight post or revive a previously revoked card.
        private boolean cardsAllowed(){
            return comparison && cardGeneration>=0 && store.conflictCards.enabled()
                    && cardGeneration==store.prefs.getLong("invitationCardGeneration",0);
        }

        private boolean handlesConflict(Entry e){
            return cardsAllowed() || e.managed() && "review".equals(store.personal.preset());
        }

        private boolean claimCard(){
            if(!cardsAllowed() || ignored || delivery==Delivery.MESSAGE)return false;
            delivery=Delivery.CARD;
            return true;
        }

        boolean mayRemind(){
            synchronized(store){
                synchronized(InvitationConflicts.this){
                    if(ignored || reminders.get(key)!=this || !access() || (comparison && !pkg.equals(source())))return false;
                    if(delivery==Delivery.CARD || delivery==Delivery.REVIEW)return false;
                    Entry e=active.get(key);
                    if(delivery==Delivery.UNCLAIMED && e!=null && e.owner==this && e.invitation!=null
                            && handlesConflict(e)){
                        long now=store.now();
                        if(!ScheduleMemory.forEvent(store,e.invitation,now).isEmpty()){
                            if(cardsAllowed())claimCard();
                            else delivery=Delivery.REVIEW;
                        }
                    }
                    return delivery!=Delivery.CARD && delivery!=Delivery.REVIEW;
                }
            }
        }

        // Called under the store lock immediately before saveNudge. A receipt
        // and the publication claim must be serialized, including same-version
        // reposts that arrive after the last model check.
        boolean claimMessage(Runnable resume){
            synchronized(InvitationConflicts.this){
                if(delivery!=Delivery.UNCLAIMED || !mayRemind())return false;
                var receipt=pendingReceipt();
                if(receipt!=null){
                    receipt.thenRunAsync(resume,Proactive.io);
                    return false;
                }
                if(reminders.get(key)!=this)return false;
                Entry e=active.get(key);
                if(e!=null && handlesConflict(e) && e.owner==this && e.token!=null){
                    // This window starts only after an ordinary suggestion is
                    // ready. It never releases a pending receipt or blocks a worker.
                    if(waitingForComparison==null){
                        var window=new CompletableFuture<Void>();
                        waitingForComparison=window;
                        CompletableFuture.delayedExecutor(COMPARISON_GRACE_MS,TimeUnit.MILLISECONDS)
                                .execute(()->window.complete(null));
                    }
                    if(!waitingForComparison.isDone()){
                        waitingForComparison.thenRunAsync(resume,Proactive.io);
                        return false;
                    }
                }
                delivery=Delivery.MESSAGE;
                return true;
            }
        }
        // A replacement is provisional until its own receipt is resolved. The
        // original owner can wait without holding either lock or starting over.
        CompletableFuture<Route> pendingReceipt(){
            synchronized(InvitationConflicts.this){
                expireReceipts();
                Ticket next=reservations.get(key);
                return next!=null && reminders.get(key)==this ? next.outcome : null;
            }
        }
        @Override public void run(){
            if(elapsed.getAsLong()>=deadline)timeout(this);
        }
    }
    InvitationConflicts(MemoryStore store) {
        this(store, () -> store.context.getSystemService(NotificationManager.class)
                        .isNotificationListenerAccessGranted(new ComponentName(store.context,"org.agentos.memory.NotificationTap")),
                token -> BrokerClient.call("compareInvitation",new JSONObject().put("token",token)));
    }
    InvitationConflicts(MemoryStore store,BooleanSupplier listenerGranted,Dispatcher dispatcher) {
        this(store,listenerGranted,dispatcher,SystemClock::elapsedRealtime);
    }
    InvitationConflicts(MemoryStore store,BooleanSupplier listenerGranted,Dispatcher dispatcher,LongSupplier elapsed) {
        this.store=store;
        this.elapsed=elapsed;
        this.listenerGranted=listenerGranted;
        this.dispatcher=dispatcher;
    }

    static boolean supported(String pkg) {
        return !pkg.isBlank() && !pkg.startsWith("org.agentos.") && !pkg.startsWith("org.taku.")
                && !MemoryStore.NEVER_OBSERVED.contains(pkg);
    }
    String source(){return store.prefs.getString(SOURCE,"");}
    // The store and input monitors cover the entire projection and each action.
    JSONArray cardIds(){
        JSONArray ids=new JSONArray();
        for(Ticket owner:reminders.values())
            if(owner.delivery==Delivery.CARD && owner.cardsAllowed())ids.put(owner.cardId());
        return ids;
    }

    String visibleCard(Invitation invite){
        for(Entry e:active.values()){
            if(e.invitation==invite && e.owner!=null && e.owner==reminders.get(e.key)
                    && e.owner.claimCard())return e.owner.cardId();
        }
        return null;
    }

    // An authorized review can inspect the evidence without acquiring a Home delivery.
    String reviewCard(Invitation invite){
        for(Entry e:active.values()){
            if(e.invitation==invite && e.managed() && e.owner!=null && !e.owner.ignored
                    && reminders.get(e.key)==e.owner)return e.owner.cardId();
        }
        return null;
    }

    void ignore(String id){
        for(Ticket owner:reminders.values())
            if((owner.delivery==Delivery.CARD || store.personal.managed()) && owner.cardId().equals(id))owner.ignored=true;
    }

    boolean access(){return listenerGranted.getAsBoolean();}
    synchronized void select(String pkg) throws Exception {
        if (!pkg.isEmpty()) {
            if (!supported(pkg) || !access()) throw new SecurityException("NOTIFICATION_ACCESS_REQUIRED");
            store.context.getPackageManager().getApplicationInfo(pkg,0);
        }
        if (!source().equals(pkg)) {
            if(store.personal.managed() && !pkg.isEmpty())throw new IllegalStateException("USE_DECISION_POLICY");
            invalidateComparison();
            var editor=store.prefs.edit().putString(SOURCE,pkg)
                    .putLong("personalRevision",store.personal.revision()+1);
            if(store.personal.managed())editor.putBoolean("invitationCards",false)
                    .putLong("invitationCardGeneration",store.prefs.getLong("invitationCardGeneration",0)+1);
            editor.putString("personalPreset","legacy").apply();
            store.changed();
            store.decisions.signal();
        }
    }

    synchronized void invalidateComparison(){
        for(Entry entry:active.values())if(entry.version!=null)retiredVersions.put(entry.key,new Retirement(entry.lastPost,entry.version));
        for(Ticket owner:List.copyOf(reminders.values()))if(owner.comparison){
            if(owner.version!=null)retiredVersions.put(owner.key,new Retirement(owner.lastPost,owner.version));
            owner.comparison=false;
            if(!owner.ordinary)reminders.remove(owner.key);
            if(owner.waitingForComparison!=null)owner.waitingForComparison.complete(null);
        }
        // The original capture still checks its own live grant before it can publish.
        for(Ticket pending:List.copyOf(reservations.values()))if(pending.comparison){
            release(pending.key);
            Retirement previous=retiredVersions.get(pending.key);
            pending.retirement=new Retirement(pending.observedAt,previous==null?null:previous.version);
            retiredVersions.put(pending.key,pending.retirement);
            pending.comparison=false;
            if(pending.ordinary)admit(pending,pending.capture.row);
            else pending.cancel();
        }
        active.clear();
    }

    private void release(String key){
        Ticket ticket=reservations.remove(key);
        if(ticket!=null)timer.removeCallbacks(ticket);
    }

    private void clear(){
        for(Ticket ticket:reservations.values()){timer.removeCallbacks(ticket);ticket.cancel();}
        reminders.clear();
        reservations.clear();
        active.clear();
        removed.clear();
        retiredVersions.clear();
    }

    private void retire(String key,long at){
        retiredVersions.remove(key);
        active.remove(key);
        reminders.remove(key);
        Ticket pending=reservations.get(key);
        release(key);
        if(pending!=null)pending.cancel();
        // Keep only the key and ordering information for one pending-input lifetime.
        Removed marker=new Removed(at,elapsed.getAsLong()+INPUT_TTL);
        removed.put(key,marker);
        timer.postDelayed(()->{
            synchronized(this){removed.remove(key,marker);}
        },INPUT_TTL);
    }

    // A filtered repost can invalidate pending work but does not end the Android lifetime.
    synchronized void filtered(String key,long postedAt){
        Retirement retired=retiredVersions.get(key);
        remove(key,postedAt);
        if(retired!=null)retiredVersions.put(key,retired);
    }

    synchronized void remove(String key,long postedAt){
        Ticket waiting=reservations.get(key);
        Entry e=active.get(key);
        Ticket owner=reminders.get(key);
        Retirement retired=retiredVersions.get(key);
        if(retired!=null && postedAt<retired.postTime)return;
        if(waiting==null && owner==null && e==null){retiredVersions.remove(key);return;}
        if((waiting!=null && postedAt<waiting.observedAt) || (owner!=null && postedAt<owner.lastPost)
                || (e!=null && postedAt<e.lastPost))return;
        retire(key,postedAt);
        store.decisions.signal();
    }
    synchronized void disconnect(){clear();store.decisions.signal();}

    // Forgetting invalidates an open classification lease as well as an existing
    // decision. A newer pending post on the same key can still establish a new fact.
    synchronized void forget(String contentKey) {
        boolean changed = false;
        for (Entry entry : active.values()) {
            if (!entry.contentKeys.contains(contentKey)) continue;
            reminders.remove(entry.key);
            entry.invitation = null;
            entry.contentKeys.clear();
            finish(entry,"withdrawn");
            changed = true;
        }
        if (changed) store.decisions.signal();
    }

    Ticket posted(String key,String pkg,long at) {
        return posted(key,pkg,at,true);
    }

    // Non-comparison posts use the stored row ID as their version. No text or
    // notification metadata is sent for comparison on that path.
    Ticket posted(String key,String pkg,long at,boolean comparison) {
        return posted(key,pkg,at,comparison,true);
    }

    Ticket posted(String key,String pkg,long at,boolean comparison,boolean home) {
        return posted(key,pkg,at,comparison,home,!comparison || store.observing(pkg));
    }

    synchronized Ticket posted(String key,String pkg,long at,boolean comparison,boolean home,boolean ordinary) {
        if(key==null || key.isBlank() || at<=0)return null;
        if(comparison && (!supported(pkg) || !source().equals(pkg)))return null;
        expireReceipts();
        Removed marker=removed.get(key);
        if(marker!=null && elapsed.getAsLong()<marker.until && at<=marker.postTime)return null;
        Ticket waiting=reservations.get(key);
        Ticket owner=reminders.get(key);
        Entry e=active.get(key);
        Retirement retired=retiredVersions.get(key);
        if(retired!=null && at<retired.postTime)return null;
        if((waiting!=null && at<waiting.observedAt) || (e!=null && at<e.lastPost)
                || (owner!=null && at<owner.lastPost))return null;
        if(waiting!=null)release(key);
        Ticket ticket=new Ticket(key,pkg,at,comparison,home,ordinary,waiting);
        reservations.put(key,ticket);
        if(waiting!=null)waiting.cancel();
        if(comparison || owner!=null && owner.comparison)store.decisions.shadowChanged(true);
        if(!comparison)active.remove(key);
        if(e!=null && (!comparison || e.invitation!=null))store.decisions.signal();
        timer.postDelayed(ticket,RECEIPT_TTL);
        return ticket;
    }

    private static String eventId(JSONObject receipt){
        JSONObject result=receipt!=null && receipt.optBoolean("ok")?receipt.optJSONObject("result"):null;
        // A bus-wide dedupe hit can refer to a previous occurrence (e.g. an
        // Android key reused after removal). It created no new delivery.
        return result==null || result.optBoolean("duplicate") || result.isNull("eventId")
                ?null:result.optString("eventId",null);
    }

    private void admit(Ticket ticket,String version){
        Ticket old=reminders.get(ticket.key);
        if(old!=null && old.comparison==ticket.comparison && version!=null && version.equals(old.version)){
            old.lastPost=ticket.observedAt;
            if(ticket.notificationEvent!=null)old.notificationEvent=ticket.notificationEvent;
            ticket.cancel();
            return;
        }
        ticket.sourceRevision=old==null?1:old.sourceRevision+1;
        ticket.receiptMs=Math.max(0,elapsed.getAsLong()-(ticket.deadline-RECEIPT_TTL));
        ticket.version=version;
        reminders.put(ticket.key,ticket);
        ticket.outcome.complete(Route.MESSAGE);
    }

    private synchronized void timeout(Ticket ticket){
        if(ticket.comparison)rejected(ticket);
        else ticket.endCapture();
    }

    // Handler callbacks use uptime. Enforce elapsed time too, including after sleep.
    private void expireReceipts(){
        // Replacement tickets are reinserted at the tail, so deadlines are ordered.
        while(!reservations.isEmpty()){
            Ticket first=reservations.values().iterator().next();
            if(elapsed.getAsLong()<first.deadline)break;
            timeout(first);
        }
    }

    /** The notification may not be passed on at all any more, so it does not become an ordinary reminder either. */
    synchronized void cancelled(Ticket ticket){
        if(reservations.get(ticket.key)!=ticket)return;
        retire(ticket.key,ticket.observedAt);
        store.decisions.signal();
    }

    synchronized void rejected(Ticket ticket){
        if(ticket.retirement!=null && retiredVersions.get(ticket.key)==ticket.retirement
                && ticket.retirement.version==null)retiredVersions.remove(ticket.key);
        if(reservations.get(ticket.key)!=ticket)return;
        release(ticket.key);
        active.remove(ticket.key);
        admit(ticket,null);
        store.decisions.signal();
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
            if(e.invitation!=null && e.invitation.timed() && e.invitation.expiresAt()>now)continue;
            if(e.lastPost<oldest){victim=item.getKey();oldest=e.lastPost;}
        }
        if(victim==null)return false;
        Entry evicted=active.remove(victim);
        if(evicted.owner!=null)evicted.owner.comparisonEvicted=true;
        return true;
    }

    /** Called only by the event-source worker after the first-party bus has accepted the event. */
    void accepted(Ticket ticket,JSONObject receipt,String text) {
        String token=null;
        boolean released=false;
        try {
            JSONObject result=receipt.optBoolean("ok")?receipt.optJSONObject("result"):null;
            String version=result==null?"":result.optString("notificationVersion");
            if(version.isEmpty()){rejected(ticket);return;}
            // Same lock order as claim/complete. A forget cannot land between
            // the value check and binding this receipt to its input.
            synchronized(store) {
              // A different sender can make the same invitation. Key/version replay
              // protection belongs to the notification lifecycle below.
              // A partially redacted invitation could change meaning. Invalidate it
              // rather than classifying a time stripped of its surrounding context.
              boolean permitted=!text.isBlank() && store.forgotten.capture(text,false).equals(text.strip());
              boolean compare=permitted && ScheduleMemory.hasActive(store);
              synchronized(this) {
                if(reservations.get(ticket.key)!=ticket){
                    if(ticket.retirement!=null && retiredVersions.get(ticket.key)==ticket.retirement)
                        retiredVersions.put(ticket.key,new Retirement(ticket.observedAt,version));
                    return;
                }
                // A revoked or partially forgotten message must never be handed to
                // the ordinary model. No schedule or a transport failure is different.
                if(!permitted || !access()){
                    retire(ticket.key,ticket.observedAt);
                    store.decisions.signal();
                    return;
                }
                Retirement retired=retiredVersions.get(ticket.key);
                if(retired!=null && version.equals(retired.version)){
                    retiredVersions.put(ticket.key,new Retirement(ticket.observedAt,version));
                    release(ticket.key);
                    ticket.cancel();
                    return;
                }
                retiredVersions.remove(ticket.key);
                ticket.notificationEvent=eventId(receipt);
                if((!compare && !store.personal.managed()) || elapsed.getAsLong()>=ticket.deadline){
                    release(ticket.key);
                    active.remove(ticket.key);
                    admit(ticket,version);
                    store.decisions.signal();
                    return;
                }
                Entry e=active.get(ticket.key);
                if(e==null){
                    // A finalized comparison may have left the 32-row evidence cache.
                    // Its live delivery owner still knows the admitted bus version.
                    Ticket owner=reminders.get(ticket.key);
                    if(owner!=null && owner.comparisonEvicted && version.equals(owner.version)){
                        release(ticket.key);
                        admit(ticket,version);
                        store.decisions.signal();
                        return;
                    }
                    if(!makeRoom(store.now())){
                        release(ticket.key);
                        admit(ticket,version);
                        store.decisions.signal();
                        return;
                    }
                    e=new Entry(ticket.key);
                    active.put(ticket.key,e);
                }
                release(ticket.key);
                released=true;
                removed.remove(ticket.key);
                if(e.replay(version,ticket.observedAt)){ticket.cancel();return;}
                e.lastPost=ticket.observedAt;
                admit(ticket,version);
                if(version.equals(e.version)){
                    // If the worker reached the handoff during a repost, replace its
                    // cancelled reservation without shifting relative dates or the revision.
                    if(!"superseded".equals(e.state))return;
                } else {
                    e.owner=reminders.get(ticket.key);
                    e.remember(version);
                    e.revision++;
                    e.invitation=null;
                    e.observedAt=ticket.observedAt;
                    e.zone=ticket.zone;
                }
                e.state="pending";
                e.runtime=store.personal.managed()?store.personal.runtime():null;
                e.policyRevision=store.personal.revision();
                e.routeVersion=e.managed()?store.personal.approvedRoute():null;
                e.chargedDay=null;
                if(e.managed() && e.routeVersion.isEmpty()){
                    finish(e,"runtime_changed");
                    return;
                }
                e.model=null;
                e.preparedAt=e.claimedAt=e.finishedAt=-1;
                e.contentKeys.clear();
                if(!compare){
                    finish(e,"no_plan");
                    return;
                }
                if(e.managed() && !PersonalDecisions.candidate(text)){
                    finish(e,"not_candidate");
                    return;
                }
                e.contentKeys.add(ForgetPolicy.key(text));
                if(text.contains("\n"))for(String line:text.split("\n"))
                    if(!line.isBlank())e.contentKeys.add(ForgetPolicy.key(line));
                e.deadline=elapsed.getAsLong()+INPUT_TTL;
                e.input=new JSONObject().put("observedAt",Instant.ofEpochMilli(e.observedAt)
                        .atZone(ZoneId.of(e.zone)).toOffsetDateTime().toString())
                        .put("zone",e.zone).put("message",text).toString();
                token=e.token=UUID.randomUUID().toString();
              }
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
        } finally {if(released)store.decisions.signal();}
    }
    private void finish(Entry e,String state){
        if(e.token!=null)e.finishedAt=elapsed.getAsLong();
        e.input=null; e.token=null; e.state=state;
        if(e.owner!=null && e.owner.waitingForComparison!=null)e.owner.waitingForComparison.complete(null);
    }
    private Entry pending(String token){
        if(token.isEmpty())return null;
        for(Entry e:active.values())if(token.equals(e.token)){
            if(elapsed.getAsLong()>=e.deadline){finish(e,"expired");return null;}
            return e;
        }
        return null;
    }
    // Opening the model session can take seconds. Only give the broker the routing
    // choice until the session is ready, then release the text exactly once.
    JSONObject prepare(String token) throws Exception {
        synchronized(store){return claim(token,null,null,ScheduleMemory.hasActive(store));}
    }
    JSONObject input(String token,String model) throws Exception {
        return input(token,model,null);
    }
    JSONObject input(String token,String model,String routeVersion) throws Exception {
        synchronized(store){return claim(token,model,routeVersion,ScheduleMemory.hasActive(store));}
    }
    private synchronized JSONObject claim(String token,String model,String routeVersion,boolean hasPlan) throws Exception {
        Entry e=pending(token);
        if(e==null || e.input==null)return new JSONObject();
        if(reservations.containsKey(e.key)){
            finish(e,"superseded");
            return new JSONObject();
        }
        String current=store.organizeModel();
        if(!access()){clear();store.decisions.signal();return new JSONObject();}
        if(e.managed() && (!e.routeVersion.equals(store.personal.approvedRoute())
                || model!=null && !e.routeVersion.equals(routeVersion))){
            finish(e,"runtime_changed");
            store.decisions.signal();
            return new JSONObject();
        }
        if(!hasPlan || (model!=null && !current.equals(model)) || (e.managed() && !store.personal.enabled(source()))){
            finish(e,"withdrawn");
            store.decisions.signal();
            return new JSONObject();
        }
        if(model==null){
            if(e.preparedAt<0)e.preparedAt=elapsed.getAsLong();
            if(e.managed() && store.personal.exhausted()){
                finish(e,"quota");
                store.decisions.signal();
                return new JSONObject();
            }
            return new JSONObject().put("model",current).put("runtime",e.runtime).put("routeVersion",e.routeVersion);
        }
        if(e.managed()){
            String day=store.personal.today();
            String reason=store.personal.reserve(day);
            if(!reason.isEmpty()){
                finish(e,reason);
                store.decisions.signal();
                return new JSONObject();
            }
            e.chargedDay=day;
        }
        e.claimedAt=elapsed.getAsLong();
        String input=e.input;
        e.input=null;
        return new JSONObject().put("input",input);
    }
    void complete(String token,JSONObject result) {
        synchronized(store){
            long now=store.now();
            resolve(token,result,now);
            store.decisions.signal();
        }
    }
    private synchronized void resolve(String token,JSONObject result,long now) {
        Entry e=pending(token);
        if(e==null)return;
        if(!access()){clear();return;}
        if(e.chargedDay!=null)store.personal.usage(e.chargedDay,result);
        if(e.managed() && (!e.routeVersion.equals(store.personal.approvedRoute()) || !store.personal.enabled(source()))){
            finish(e,"withdrawn");
            return;
        }
        if(!ScheduleMemory.hasActive(store)){finish(e,"withdrawn");return;}
        JSONObject selection=result.optJSONObject("selection");
        if(selection==null){
            String failure=result.optString("reason");
            finish(e,Set.of("isolation_unavailable","timeout","runtime_changed","invalid_result","queue_full","ai_paused","model_unavailable").contains(failure)
                    ?failure:"unavailable");
            return;
        }
        e.model=result.optString("model");
        try {
            e.invitation=e.managed() && "invite_start".equals(selection.optString("intent"))
                    ?Invitation.fromStart(e.id,e.revision,e.observedAt,selection)
                    :Invitation.parse(Origin.NOTIFICATION,e.id,e.revision,e.observedAt,Long.MAX_VALUE,selection);
            finish(e,state(e.invitation,evaluate(e.invitation,ScheduleMemory.forEvent(store,e.invitation,now),now),now));
        } catch(Exception invalid){finish(e,"ambiguous");}
    }

    private static String state(Invitation event,List<Conflict> matches,long now){
        if(event.expiresAt()<=now)return "expired";
        if(!event.timed())return event.intent;
        if(event.startOnly!=null && matches.isEmpty())return "ambiguous";
        return matches.isEmpty()?"no_overlap":"conflict";
    }

    synchronized boolean hasShadowInputs(){
        return reservations.values().stream().anyMatch(t->t.comparison)
                || reminders.values().stream().anyMatch(t->t.comparison);
    }

    /**
     * Called with the store lock, then this monitor. No claims, timer advancement,
     * bus publishing, or reconciliation writes. Reuse the already parsed interval
     * and current authorized plans. All raw keys, row IDs and messages stay here.
     */
    synchronized JSONObject decisionInputs(long now)throws Exception{
        JSONArray items=new JSONArray();
        JSONObject result=new JSONObject().put("version",1).put("items",items);
        String app=source();
        if(app.isEmpty() || !access())return result;
        List<Ticket> live=reminders.values().stream().filter(t->t.comparison && t.pkg.equals(app))
                .sorted(java.util.Comparator.comparingLong((Ticket t)->t.lastPost).reversed()
                        .thenComparing(t->t.occurrenceId)).toList();
        List<ScheduleMemory.Plan> plans=live.isEmpty()?List.of():ScheduleMemory.active(store,now);
        for(Ticket t:live){
            if(items.length()>=MAX_ACTIVE)break;
            Entry e=active.get(t.key);
            String resultState;
            boolean waiting=reservations.containsKey(t.key);
            List<Conflict> hits=List.of();
            if(waiting)resultState="awaiting_receipt";
            else if(e==null)resultState=t.version==null?"unavailable":"no_comparison";
            else if(e.invitation==null)resultState=e.token!=null && elapsed.getAsLong()>=e.deadline?"expired":switch(e.state){
                case "not_candidate","isolation_unavailable","no_plan","quota","queue_full","ai_paused","runtime_changed","timeout","invalid_result","model_unavailable" -> "no_comparison";
                default -> e.state;
            };
            else{
                hits=evaluate(e.invitation,plans,now);
                resultState=state(e.invitation,hits,now);
            }
            // Under both locks the ticket is still the current owner. Check
            // notification permission once per projection, not once per card.
            boolean ordinary=!waiting && t.reminder!=null && t.reminder.currentRecord(store);
            var refs=new HashSet<PlanRef>();
            long expires=Long.MAX_VALUE;
            for(Conflict hit:hits){
                refs.add(new PlanRef(hit.plan.id(),hit.plan.revision()));
                expires=Math.min(expires,hit.expiresAt());
            }
            if(!refs.equals(t.evidence) && !waiting){
                t.evidence=refs;
                t.evidenceRevision++;
            }
            JSONObject row=new JSONObject().put("occurrenceId",t.occurrenceId).put("sourceRevision",t.sourceRevision)
                    .put("comparison",resultState).put("matchCount",refs.size()).put("ordinary",ordinary)
                    .put("evidenceRevision",t.evidenceRevision).put("validUntil",expires==Long.MAX_VALUE?0:expires)
                    .put("notificationEvent",t.notificationEvent).put("reminderEvent",ordinary?t.reminderEvent:null)
                    .put("receiptMs",t.receiptMs);
            if(!waiting && e!=null && e.preparedAt>=0){
                row.put("queueMs",e.preparedAt-(e.deadline-INPUT_TTL));
                if(e.claimedAt>=0){
                    row.put("setupMs",e.claimedAt-e.preparedAt);
                    if(e.finishedAt>=0)row.put("resultMs",e.finishedAt-e.claimedAt);
                }
            }
            items.put(row);
        }
        return result.put("truncated",live.size()>MAX_ACTIVE);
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
        expireReceipts();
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
        expireReceipts();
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

        var matches=new ArrayList<Conflict>();
        JSONArray decisions=new JSONArray();
        for(Invitation event:events.values()){
            // Unmatched invitations also change state without another post or plan edit.
            if(event.origin==Origin.NOTIFICATION && event.timed() && event.expiresAt()>now)
                next=Math.min(next,event.expiresAt());
            List<Conflict> hits=evaluate(event,ScheduleMemory.forEvent(store,event,now),now);
            matches.addAll(hits);
            String state=state(event,hits,now);
            states.put(event.id,state);
            Entry entry=notifications.get(event.id);
            var row=new JSONObject().put("origin",event.origin.name()).put("invitationId",event.id)
                    .put("revision",event.revision).put("state",state)
                    .put("initialState",entry==null?event.intent:entry.state)
                    .put("model",entry==null?null:entry.model);
            if(entry!=null && entry.managed()){
                var owner=entry.owner;
                String channel=owner==null?"none":owner.ignored?"ignored":
                        owner.delivery==Delivery.MESSAGE?"ordinary":hits.isEmpty()?"none":
                        owner.cardsAllowed()?"home_eligible":"review";
                if(event.startOnly!=null)row.put("startOnly",true);
                row.put("policyRevision",entry.policyRevision).put("runtime",entry.runtime)
                    .put("observedAt",event.observedAt).put("channel",channel)
                    .put("modelClaimed",entry.chargedDay!=null);
                if(entry.preparedAt>=0)row.put("queueMs",entry.preparedAt-(entry.deadline-INPUT_TTL));
                if(entry.claimedAt>=0 && entry.finishedAt>=0)row.put("modelMs",entry.finishedAt-entry.claimedAt);
            }
            decisions.put(row);
        }
        JSONArray conflicts=store.decisions.reconcile(matches,states,awaiting,now,next);
        return new JSONObject().put("source",source()).put("notificationAccess",allowed)
                .put("decisions",decisions).put("conflicts",conflicts);
    }
}
