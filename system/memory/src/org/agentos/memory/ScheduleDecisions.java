package org.agentos.memory;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;
import org.agentos.memory.InvitationConflicts.Conflict;

/**
 * Current schedule decisions. The store lock serializes snapshots, plan edits and the change cursor.
 * Only opaque decision handles and their last transition survive the process. Never reconstruct
 * an invitation from disk: neither notification versions nor live grants survive a restart.
 */
final class ScheduleDecisions {
    static final Uri URI=Uri.parse("content://org.agentos.memory/invitation-decisions");
    private static final String WRITE="INSERT OR REPLACE INTO schedule_decisions"
            +"(decision_id,revision,state,reason,changed_at) VALUES(?,?,?,?,?)";
    private static final long KEEP_MS=86_400_000L;
    private static final int PAGE=100;
    private final MemoryStore store;
    private record Key(String invitation,String plan) {}
    private record Decision(String id,long revision,Conflict match,String state,String reason) {
        JSONObject json() throws Exception {
            return match.json().put("decisionId",id).put("decisionRevision",revision)
                    .put("state",state).put("reason",reason);
        }
        // A provisional receipt changes visibility, not the version of confirmed evidence.
        Decision visibility(boolean visible) {
            return new Decision(id,revision,match,visible?"active":"pending",
                    visible?"overlapping_confirmed_plan":"awaiting_receipt");
        }
        Decision withdraw(String state,String reason) {
            return new Decision(id,revision+1,null,state,reason);
        }
    }
    private final Map<Key,Decision> current=new LinkedHashMap<>();
    // Transient reasons for events scrubbed before the next snapshot, keyed by opaque ID.
    private final Map<String,String> retired=new LinkedHashMap<>();
    void retire(String invitationId,String reason){
        retired.put(invitationId,reason);
        signal();
    }
    private final AtomicBoolean queued=new AtomicBoolean();
    private final Handler timer=new Handler(Looper.getMainLooper());
    private final Runnable wake=()->{
        nextExpiry=Long.MAX_VALUE;
        signal();
    };
    private volatile boolean watching;
    private volatile long nextExpiry=Long.MAX_VALUE;

    ScheduleDecisions(MemoryStore store){this.store=store;}

    // Called under the store lock after refreshing the decision snapshot.
    List<ConflictCards.Item> notifications(){
        return current.values().stream()
                .filter(d->d.state.equals("active") && d.match.invite().origin()==InvitationConflicts.Origin.NOTIFICATION)
                .map(d->new ConflictCards.Item(d.id,d.revision,d.match)).toList();
    }

    static void open(SQLiteDatabase db){
        db.execSQL("CREATE TABLE IF NOT EXISTS schedule_decisions("
                +"seq INTEGER PRIMARY KEY AUTOINCREMENT,decision_id TEXT UNIQUE NOT NULL,"
                +"revision INTEGER NOT NULL,state TEXT NOT NULL,reason TEXT NOT NULL,changed_at INTEGER NOT NULL)");
    }

    // The signal carries no evidence. Even a retry causes a fresh, authorized read.
    static final class ShadowSignals {
        interface Scheduler { void after(long delayMs,Runnable task); }
        private final Scheduler scheduler;
        private final BooleanSupplier send;
        private boolean active,scheduled;
        private long generation,retryMs;

        ShadowSignals(Scheduler scheduler,BooleanSupplier send){
            this.scheduler=scheduler;
            this.send=send;
        }

        synchronized void changed(boolean hasInputs){
            if(!hasInputs && !active)return;
            active=hasInputs;
            refresh();
        }

        synchronized void refresh(){
            generation++;
            if(scheduled)return;
            scheduled=true;
            scheduler.after(0,this::deliver);
        }

        private void deliver(){
            long sending;
            synchronized(this){sending=generation;}
            boolean delivered=send.getAsBoolean(); // Never hold a monitor across Binder.
            synchronized(this){
                retryMs=delivered?0:Math.min(30_000,Math.max(250,retryMs*2));
                // Only a successful send covering the latest change clears the
                // outstanding work, including the last transition to empty.
                if(delivered && generation==sending)scheduled=false;
                else scheduler.after(retryMs,this::deliver);
            }
        }
    }

    private final ShadowSignals shadowSignals=createSignals();
    private static ShadowSignals createSignals(){
        var worker=Executors.newSingleThreadScheduledExecutor(r->{
            Thread t=new Thread(r,"memory-shadow-signal");t.setDaemon(true);return t;
        });
        return new ShadowSignals((delay,task)->worker.schedule(task,delay,TimeUnit.MILLISECONDS),()->{
            try{BrokerClient.call("shadowChanged",new JSONObject());return true;}
            catch(Exception unavailable){return false;}
        });
    }
    void shadowChanged(){
        if(!watching)return;
        synchronized(store.invitations){shadowChanged(store.invitations.hasShadowInputs());}
    }
    void shadowChanged(boolean active){
        if(watching)shadowSignals.changed(active);
    }

    // Only the application singleton owns the watcher. Test stores drive snapshots directly.
    void start(){
        watching=true;
        // A surviving Broker may still track the previous Memory process's
        // notifications. Reconcile once without restoring any old inputs.
        if(!store.invitations.source().isEmpty())shadowSignals.refresh();
        signal();
    }

    boolean watching(){return watching;}

    void signal(){
        if(!watching || !queued.compareAndSet(false,true))return;
        store.systemSettingsWorker.execute(()->{
            queued.set(false);
            try { store.invitationStatus(); shadowChanged(); }
            catch(Exception failure){store.failed("Schedule decision refresh",failure);}
        });
    }

    private boolean recovered;
    private boolean recover(SQLiteDatabase db,long now){
        if(recovered)return false;
        // Replacing a row issues a new cursor so a consumer offline during process death
        // can learn exactly which previously displayed decision must be withdrawn.
        try(var q=db.compileStatement("INSERT OR REPLACE INTO schedule_decisions"
                +"(decision_id,revision,state,reason,changed_at)"
                +" SELECT decision_id,revision+1,'withdrawn','process_restart',?"
                +" FROM schedule_decisions WHERE state IN ('active','pending')")){
            q.bindLong(1,now);
            boolean changed=q.executeUpdateDelete()>0;
            recovered=true;
            return changed;
        }
    }

    private void schedule(long expiry,long now){
        if(!watching || nextExpiry==expiry)return;
        timer.removeCallbacks(wake);
        nextExpiry=expiry;
        if(expiry!=Long.MAX_VALUE)timer.postDelayed(wake,Math.max(1,expiry-now));
    }

    // A pending bus receipt hides the previous match but does not churn a card on an identical repost.
    JSONArray reconcile(List<Conflict> matches,Map<String,String> states,Set<String> awaiting,
                        long now,long expires) throws Exception {
        SQLiteDatabase db=store.getWritableDatabase();
        // Reconnect even if a prior process committed a withdrawal and died before notifying.
        boolean firstSnapshot=!recovered;
        boolean changed=recover(db,now);
        Map<Key,Decision> writes=new LinkedHashMap<>();
        Set<Key> visible=new HashSet<>();
        JSONArray result=new JSONArray();
        for(Conflict match:matches){
            Key key=new Key(match.invite().id(),match.plan().id());
            if(!visible.add(key))continue;
            Decision old=current.get(key);
            Decision row=old;
            if(old!=null && old.match!=null && old.match.invite().equals(match.invite())
                    && old.match.plan().revision()==match.plan().revision() && old.match.plan().slot().equals(match.plan().slot())){
                // A retention change can move the deadline without changing what the user saw.
                row=new Decision(old.id,old.revision,match,"active","overlapping_confirmed_plan");
                if(!row.equals(old))writes.put(key,row);
            }else {
                row=new Decision(old==null?"d-"+UUID.randomUUID():old.id,old==null?1:old.revision+1,
                        match,"active","overlapping_confirmed_plan");
                writes.put(key,row);
            }
            result.put(row.json());
            expires=Math.min(expires,match.expiresAt());
        }
        for(var entry:current.entrySet()){
            Key key=entry.getKey();
            Decision old=entry.getValue();
            if(visible.contains(key))continue;
            if(awaiting.contains(key.invitation)){
                // A subscriber may read its initial snapshot between post and receipt.
                // Publish both sides of this gap, even if the receipt confirms a repost.
                if(old.state.equals("active"))writes.put(key,old.visibility(false));
                continue;
            }
            // A new version invalidates the previous handle immediately. Its eventual
            // semantic answer must still replace pending, even if there is no new match.
            if(old.match==null && !old.state.equals("pending"))continue;
            String cause=states.getOrDefault(key.invitation,retired.getOrDefault(key.invitation,"source_removed"));
            if(old.match!=null && old.match.expiresAt()<=now)cause="expired";
            else if(cause.equals("conflict"))cause="schedule_changed";
            String state=switch(cause){
                case "pending","cancelled","expired" -> cause;
                default -> "withdrawn";
            };
            if(!state.equals(old.state))writes.put(key,old.withdraw(state,cause));
        }
        if(!writes.isEmpty()){
            db.beginTransaction();
            try{
                for(Decision row:writes.values())
                    db.execSQL(WRITE,new Object[]{row.id,row.revision,row.state,row.reason,now});
                db.setTransactionSuccessful();
            }finally{db.endTransaction();}
            current.putAll(writes);
            changed=true;
        }
        current.keySet().removeIf(key->!states.containsKey(key.invitation) && !awaiting.contains(key.invitation));
        retired.clear();
        schedule(expires,now);
        if((firstSnapshot || changed) && watching)store.conflictCards.changed();
        return result;
    }

    static void prune(SQLiteDatabase db,long now){
        db.delete("schedule_decisions","state<>'active' AND changed_at<?",new String[]{Long.toString(now-KEEP_MS)});
    }

    // Latest change per decision, not a history of the user's meetings.
    JSONObject changes(long after) throws Exception {
        if(after<0)throw new IllegalArgumentException("INVALID_DECISION_CURSOR");
        JSONArray items=new JSONArray();
        boolean more=false;
        try(Cursor c=store.getReadableDatabase().rawQuery(
                "SELECT seq,decision_id,revision,state,reason,changed_at FROM schedule_decisions"
                +" WHERE seq>? ORDER BY seq LIMIT "+(PAGE+1),new String[]{Long.toString(after)})){
            while(c.moveToNext()){
                if(items.length()==PAGE){more=true;break;}
                after=c.getLong(0);
                items.put(new JSONObject().put("decisionId",c.getString(1)).put("decisionRevision",c.getLong(2))
                        .put("state",c.getString(3)).put("reason",c.getString(4)).put("changedAt",c.getLong(5)));
            }
        }
        return new JSONObject().put("items",items).put("cursor",after).put("hasMore",more);
    }
}
