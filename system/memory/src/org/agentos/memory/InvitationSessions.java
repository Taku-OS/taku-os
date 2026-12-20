package org.agentos.memory;

import android.os.IBinder;
import android.os.SystemClock;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;
import org.json.JSONObject;
import org.agentos.memory.InvitationConflicts.Invitation;
import org.agentos.memory.InvitationConflicts.Origin;

/**
 * Ingress for the trusted Live Mode and Skydive owners. Each session owns its own
 * consent binder. Only final structured events cross this boundary, never frames,
 * audio, partial transcripts or instructions. All methods run under the store lock.
 */
final class InvitationSessions {
    private final MemoryStore store;
    private final LongSupplier elapsed;
    private final Map<IBinder,Session> sessions=new LinkedHashMap<>();
    private record Link(String id,long revision) {}
    private record Entry(Invitation event,Link link) {}

    private final class Session implements IBinder.DeathRecipient {
        final int uid;
        final IBinder grant;
        final String id;
        final Origin origin;
        final long until,openedAt,openedElapsed;
        final Map<String,Entry> events=new LinkedHashMap<>();
        // Once evidence expires only its source revision remains, until this session ends.
        final Map<String,Long> revisions=new HashMap<>();

        Session(int uid,IBinder grant,String id,Origin origin,long until,long now){
            this.uid=uid; this.grant=grant; this.id=id; this.origin=origin; this.until=until;
            openedAt=now;
            openedElapsed=elapsed.getAsLong();
        }

        // Wall time defines the schedule. A backward adjustment cannot extend the grant.
        long leaseTime(long now){
            return Math.max(now,openedAt+(elapsed.getAsLong()-openedElapsed));
        }

        void expireEvents(long at){
            Iterator<Entry> it=events.values().iterator();
            while(it.hasNext()){
                Entry entry=it.next();
                if(entry.event.expiresAt()>at)continue;
                it.remove();
                if(entry.link==null)store.decisions.retire(entry.event.id(),"expired");
            }
        }
        @Override public void binderDied(){
            synchronized(store){
                if(sessions.remove(grant,this))store.decisions.signal();
            }
        }
    }

    InvitationSessions(MemoryStore store){this(store,SystemClock::elapsedRealtime);}
    InvitationSessions(MemoryStore store,LongSupplier elapsed){
        this.store=store;
        this.elapsed=elapsed;
    }

    private static String identity(JSONObject value,String key)throws Exception{
        String id=value.getString(key);
        if(id.isBlank() || id.length()>256)throw new IllegalArgumentException("INVALID_SESSION_IDENTITY");
        return id;
    }

    JSONObject call(int uid,IBinder grant,String method,JSONObject p)throws Exception{
        long now=store.now();
        cleanup(now);
        String id=identity(p,"sessionId");
        if(grant==null || !grant.isBinderAlive())throw new SecurityException("SESSION_GRANT_REQUIRED");
        Session session=sessions.get(grant);
        if(method.equals("invitationOpen")){
            Origin origin=Origin.valueOf(p.getString("origin"));
            long until=p.getLong("expiresAt");
            if(origin==Origin.NOTIFICATION || until<=now)throw new IllegalArgumentException("INVALID_SESSION");
            if(session!=null || sessions.values().stream().anyMatch(s->s.uid==uid && s.origin==origin && s.id.equals(id)))
                throw new IllegalStateException("SESSION_ALREADY_OPEN");
            Session opened=new Session(uid,grant,id,origin,until,now);
            grant.linkToDeath(opened,0);
            sessions.put(grant,opened);
            store.decisions.signal();
            return new JSONObject().put("state","open").put("expiresAt",until);
        }
        if(session==null || session.uid!=uid || !session.id.equals(id))
            throw new SecurityException("SESSION_GRANT_REQUIRED");
        if(method.equals("invitationClose")){
            sessions.remove(grant);
            grant.unlinkToDeath(session,0);
            store.decisions.signal();
            return new JSONObject().put("state","closed");
        }
        if(!method.equals("invitationUpdate"))throw new IllegalArgumentException("UNKNOWN_INVITATION_METHOD");
        if(!p.getBoolean("final"))throw new IllegalArgumentException("FINAL_EVENT_REQUIRED");
        String eventId=identity(p,"eventId");
        long revision=p.getLong("revision"),observed=p.getLong("observedAt");
        long until=Math.min(session.until,p.getLong("expiresAt"));
        long latest=session.revisions.getOrDefault(eventId,0L);
        if(revision<=0 || observed<=0 || until<observed)
            throw new IllegalArgumentException("INVALID_EVENT_TIME_OR_VERSION");
        if(revision<=latest)
            return new JSONObject().put("state",revision==latest?"duplicate":"stale").put("revision",latest);

        Entry old=session.events.get(eventId);
        String opaqueId=old==null?UUID.randomUUID().toString():old.event.id();
        Invitation event=Invitation.parse(session.origin,opaqueId,revision,observed,until,p.getJSONObject("selection"));
        if(event.expiresAt()<=session.leaseTime(now)){
            // A valid final revision supersedes older evidence even when its own display
            // window has already closed. It can only retire this owner's local event.
            session.revisions.put(eventId,revision);
            session.events.remove(eventId);
            String reason=event.intent().equals("cancelled")?"cancelled":"expired";
            if(old!=null && old.link==null)store.decisions.retire(old.event.id(),reason);
            store.decisions.signal();
            return new JSONObject().put("state",reason).put("revision",revision);
        }
        Link link=null;
        if(p.has("sameAs")){
            JSONObject ref=p.getJSONObject("sameAs");
            link=new Link(ref.getString("invitationId"),ref.getLong("invitationRevision"));
            Invitation anchor=store.invitations.anchor(link.id,now);
            if(anchor==null || anchor.origin()==event.origin() || anchor.revision()!=link.revision
                    || anchor.time()==null || event.time()==null || anchor.time().start()!=event.time().start()
                    || anchor.time().end()!=event.time().end())
                throw new IllegalArgumentException("INVITATION_LINK_NOT_CURRENT");
        }
        // Only the canonical producer may revise or cancel its own decision. An explicit
        // alias drops out when that version disappears; it must never resurrect the old time.
        session.revisions.put(eventId,revision);
        session.events.put(eventId,new Entry(event,link));
        store.decisions.signal();
        return new JSONObject().put("state",link==null?"accepted":"linked")
                .put("invitationId",link==null?event.id():link.id)
                .put("invitationRevision",link==null?revision:link.revision);
    }

    private void cleanup(long now){
        Iterator<Session> it=sessions.values().iterator();
        while(it.hasNext()){
            Session s=it.next();
            long at=s.leaseTime(now);
            if(s.until<=at || !s.grant.isBinderAlive()){
                it.remove();
                if(s.until<=at)s.expireEvents(at);
                s.grant.unlinkToDeath(s,0);
                store.decisions.signal();
            }else s.expireEvents(at);
        }
    }

    long collect(Map<String,Invitation> events,long now){
        cleanup(now);
        long next=Long.MAX_VALUE;
        for(Session session:sessions.values()){
            long offset=session.leaseTime(now)-now;
            next=Math.min(next,session.until-offset);
            for(Entry entry:session.events.values()){
                Invitation event=entry.event;
                next=Math.min(next,event.expiresAt()-offset);
                if(entry.link==null)events.put(event.id(),event);
            }
        }
        return next;
    }
}
