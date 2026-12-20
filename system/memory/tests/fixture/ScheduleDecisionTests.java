package org.agentos.memory;

import android.os.Binder;
import android.os.IBinder;
import org.json.JSONArray;
import org.json.JSONObject;

/** Exercise both session producers with the notification grant closed and a real SQLite store. */
final class ScheduleDecisionTests {
    private final StoreTests test;
    private final MemoryStore store;
    private final InvitationConflicts input;
    private final long now,until;
    private final JSONObject slot;
    private final IBinder live=new Binder(), sky=new Binder();

    ScheduleDecisionTests(StoreTests test,MemoryStore store,JSONObject slot)throws Exception{
        this.test=test;
        this.store=store;
        this.input=new InvitationConflicts(store,()->false,token->{throw new AssertionError("live text upload");});
        this.now=store.now();
        this.until=now+60000;
        this.slot=new JSONObject(slot.toString()).put("intent","invite_self");
    }

    private JSONObject send(IBinder grant,String method,JSONObject p)throws Exception{
        return store.sessions.call(10,grant,method,p.put("sessionId",grant==live?"call":"screen"));
    }
    private JSONObject update(long revision,JSONObject result)throws Exception{
        return new JSONObject().put("eventId","e1").put("revision",revision).put("observedAt",now)
                .put("expiresAt",until).put("selection",result).put("final",true);
    }
    private JSONArray matches(long at)throws Exception{
        return input.read(at).getJSONArray("conflicts");
    }
    private JSONObject handle(JSONObject row)throws Exception{
        return new JSONObject().put("decisionId",row.getString("decisionId"))
                .put("decisionRevision",row.getLong("decisionRevision"));
    }
    private JSONObject open(String origin)throws Exception{
        return new JSONObject().put("origin",origin).put("expiresAt",until+5000);
    }
    void run()throws Exception{
        test.fails(()->send(null,"invitationOpen",open("LIVE_MODE")),"grant required");
        test.fails(()->send(live,"invitationOpen",open("NOTIFICATION")),"session cannot impersonate notification");
        send(live,"invitationOpen",open("LIVE_MODE"));
        send(sky,"invitationOpen",open("SKYDIVE"));
        test.fails(()->store.sessions.call(99,live,"invitationUpdate",update(1,slot).put("sessionId","call")),"owner UID");
        test.fails(()->send(live,"invitationUpdate",update(1,slot).put("final",false)),"partial speech excluded");
        JSONObject anchor=send(live,"invitationUpdate",update(1,slot));
        JSONObject first=matches(now).getJSONObject(0);
        test.check(first.getString("origin").equals("LIVE_MODE") && first.getLong("expiresAt")==until,
                "live session has its own authority and bounds the lifetime");
        long cursor=store.decisions.changes(0).getLong("cursor");
        test.check(send(live,"invitationUpdate",update(1,slot)).getString("state").equals("duplicate"),"same revision");
        send(sky,"invitationUpdate",update(1,slot).put("sameAs",anchor));
        test.check(matches(now).length()==1 && store.decisions.changes(cursor).getJSONArray("items").length()==0,
                "an explicit cross-source link creates no second decision or update");
        send(sky,"invitationUpdate",update(2,slot));
        test.check(matches(now).length()==2,"equal slots without an identity link are independent");
        send(sky,"invitationClose",new JSONObject());
        test.check(matches(now).length()==1,"closing one session leaves the other intact");
        test.fails(()->send(sky,"invitationUpdate",update(3,slot)),"closed session cannot replay");
        send(live,"invitationUpdate",update(2,new JSONObject(slot.toString()).put("start","2032-08-13T19:30")));
        JSONObject second=matches(now).getJSONObject(0);
        test.check(second.getString("decisionId").equals(first.getString("decisionId"))
                && second.getInt("overlapMinutes")==30 && second.getLong("decisionRevision")>first.getLong("decisionRevision"),
                "reschedule updates the same decision");
        test.check(!InvitationConflicts.resolve(input.read(now),handle(first)).has("conflict"),"reject stale handle");
        test.check(send(live,"invitationUpdate",update(1,slot)).getString("state").equals("stale"),"old session revision");
        send(live,"invitationUpdate",update(3,new JSONObject().put("intent","cancelled")));
        test.check(matches(now).length()==0,"session cancellation withdraws");
        send(live,"invitationUpdate",update(4,slot));
        test.check(matches(now).length()==1 && matches(until).length()==0,"event lease expires without a new post");
        test.check(store.decisions.changes(cursor).getJSONArray("items").toString().contains("expired"),"expiration visible to subscribers");
        test.check(input.read(until-1000).getJSONArray("decisions").length()==0 && matches(now).length()==0,
                "clock rollback cannot restore retired evidence or its diagnostic row");
        test.check(send(live,"invitationUpdate",update(4,slot)).getString("state").equals("duplicate"),
                "expired event retains only its revision guard");
        send(live,"invitationClose",new JSONObject());
        matches(now);
        lateCancellation();
        monotonicExpiry();
    }

    private void lateCancellation()throws Exception{
        send(sky,"invitationOpen",open("SKYDIVE"));
        send(sky,"invitationUpdate",update(1,slot));
        JSONObject first=matches(now).getJSONObject(0);
        long cursor=store.decisions.changes(0).getLong("cursor");
        JSONObject cancel=update(3,new JSONObject().put("intent","cancelled"))
                .put("observedAt",now-20000).put("expiresAt",now-10000);
        test.check(send(sky,"invitationUpdate",cancel).getString("state").equals("cancelled"),
                "late final cancellation still supersedes the previous observation");
        test.check(!InvitationConflicts.resolve(input.read(now),handle(first)).has("conflict"),
                "previous reference is no longer actionable");
        JSONObject change=store.decisions.changes(cursor).getJSONArray("items").getJSONObject(0);
        test.check(change.getString("state").equals("cancelled") && change.getString("decisionId").equals(first.getString("decisionId")),
                "revocation reaches the consumer");
        test.check(send(sky,"invitationUpdate",update(2,slot)).getString("state").equals("stale")
                && matches(now).length()==0,"delayed intermediate version cannot revive a conflict");
        send(sky,"invitationUpdate",update(4,slot));
        test.check(matches(now).length()==1,"a new valid revision is allowed");
        JSONObject stale=update(5,slot).put("observedAt",now-20000).put("expiresAt",now-10000);
        test.check(send(sky,"invitationUpdate",stale).getString("state").equals("expired")
                && input.read(now).getJSONArray("decisions").length()==0,"expired replacement cannot publish stale content");
        send(sky,"invitationClose",new JSONObject());
    }

    private void monotonicExpiry()throws Exception{
        var elapsed=new java.util.concurrent.atomic.AtomicLong();
        InvitationSessions sessions=new InvitationSessions(store,elapsed::get);
        var grant=new Binder();
        sessions.call(10,grant,"invitationOpen",open("LIVE_MODE").put("sessionId","clock"));
        for(int i=0;i<11;i++)sessions.call(10,grant,"invitationUpdate",update(1,slot)
                .put("sessionId","clock").put("eventId","entry-"+i));
        var events=new java.util.HashMap<String,InvitationConflicts.Invitation>();
        sessions.collect(events,now);
        test.check(events.size()==11,"eleven concurrent observations admitted");
        events.clear();
        elapsed.set(61000);
        sessions.collect(events,now-3600000);
        test.check(events.isEmpty(),"elapsed time retires every expired observation despite a wall clock rollback");
        elapsed.set(66000);
        test.fails(()->sessions.call(10,grant,"invitationUpdate",update(2,slot).put("sessionId","clock")),
                "rollback cannot extend session authority");
    }
}
