// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.agentos.proactivity.api;

import android.content.Context;
import android.os.Looper;
import java.util.Arrays;
import java.util.List;
import org.json.JSONObject;

/** Optional presentation-only client. It cannot execute a model or obtain an action token. */
public final class ActionPresentationClient implements AutoCloseable {
    public record Action(String id,String label,boolean primary) {
        public Action {new ActionPresentation.Action(id,label,primary);}
    }
    /** Share this exact instance across same-process Activity/service handoff. Never persist it. */
    public static final class Session {
        private final String token,id;
        private long revision;
        public Session(String token,String presentationId) {
            if(token==null||!token.matches("[A-Za-z0-9_-]{43}")||presentationId==null
                    ||!presentationId.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"))
                throw new IllegalArgumentException("Invalid presentation session");
            this.token=token;this.id=presentationId;
        }
        /** Old hosts may omit both optional fields; a partially present session is invalid. */
        public static Session from(JSONObject receipt) {
            if(receipt==null||!receipt.has("presentationToken")&&!receipt.has("presentationId"))return null;
            Object token=receipt.opt("presentationToken"),id=receipt.opt("presentationId");
            if(!(token instanceof String)||!(id instanceof String))throw new IllegalArgumentException("Invalid presentation session");
            return new Session((String)token,(String)id);
        }
        private synchronized long next() {
            if(revision>=9007199254740991L)throw new IllegalStateException("Presentation revision exhausted");return ++revision;
        }
        @Override public String toString(){return "ActionPresentationSession";}
    }
    public interface Listener {
        default void onAction(String actionId){}
        default void onEvent(String type){}
    }
    private record Contents(String title,String summary,List<Action> actions,String status){}
    private final ProactivityClient client;
    private final Session session;
    private final Listener listener;
    private boolean connected,closed;
    private Contents pending,lastSent;
    private long submittedRevision;
    private String pendingRequest;
    public ActionPresentationClient(Context context,Session session,Listener listener) {
        main();if(session==null||listener==null)throw new IllegalArgumentException("Presentation session required");
        this.session=session;this.listener=listener;
        client=new ProactivityClient(context,new ProactivityClient.Listener(){
            public void onConnected(){if(!closed){connected=true;flush();}}
            public void onDisconnected(){if(!closed){connected=false;listener.onEvent("presentation_error");}}
            public void onMessage(JSONObject message){receive(message);}
        });
        connect();
    }
    public void show(String title,String summary,Action... actions) {
        showStatus(ActionPresentation.NEEDS_ACTION,title,summary,actions);
    }
    /** Short running-task status. The host renders its camera-safe island; showing grants no action. */
    public void showWorking(String title,String summary,Action... actions) {
        showStatus(ActionPresentation.WORKING,title,summary,actions);
    }
    private void showStatus(String status,String title,String summary,Action... actions) {
        main();if(closed)return;
        List<Action> values=List.copyOf(Arrays.asList(actions));
        // Validate before queuing. Only successfully submitted updates consume a shared revision.
        new ActionPresentation(1,title,summary,values.stream().map(a->new ActionPresentation.Action(a.id(),a.label(),a.primary())).toList(),status);
        Contents next=new Contents(title,summary,values,status);
        if(next.equals(pending))return;
        if(next.equals(lastSent)){pending=null;return;}
        pending=next;if(connected)flush();else connect();
    }
    private void connect(){try{client.connect();}catch(Exception unavailable){if(!closed)listener.onEvent("presentation_error");}}
    private void flush() {
        if(closed||!connected||pending==null)return;
        Contents next=pending;
        try {
            long revision=session.next();
            ActionPresentation card=new ActionPresentation(revision,next.title(),next.summary(),
                next.actions().stream().map(a->new ActionPresentation.Action(a.id(),a.label(),a.primary())).toList(),next.status());
            pendingRequest=client.presentAction(session.token,card);submittedRevision=revision;lastSent=next;pending=null;
        }catch(Exception unavailable){listener.onEvent("presentation_error");}
    }
    private void receive(JSONObject message) {
        if(closed)return;
        String type=message.optString("type");
        if(type.equals("present_action")||type.equals("dismiss_action_presentation")) {
            if(pendingRequest!=null&&pendingRequest.equals(message.optString("requestId"))) {
                pendingRequest=null;
                if(!Boolean.TRUE.equals(message.opt("ok")))listener.onEvent("presentation_error");
            }
            return;
        }
        if(!type.startsWith("presentation_"))return;
        JSONObject result=message.optJSONObject("result");
        if(result==null||!session.id.equals(result.optString("presentationId"))
                ||result.optLong("revision",-1)!=submittedRevision)return;
        if(type.equals("presentation_action")) {
            String action=result.optString("actionId");
            if(lastSent==null||lastSent.actions().stream().noneMatch(a->a.id().equals(action)))return;
            lastSent=null;listener.onAction(action);
        } else if(List.of("presentation_published","presentation_dismissed","presentation_expired","presentation_error").contains(type)) {
            if(!type.equals("presentation_published"))lastSent=null;
            listener.onEvent(type);
        }
    }
    /** Only hides this client's latest submitted revision; never dispatches a business action. */
    public void dismiss() {
        main();pending=null;lastSent=null;
        if(closed||!connected||submittedRevision<1)return;
        try{pendingRequest=client.dismissActionPresentation(session.token,submittedRevision);}catch(Exception unavailable){listener.onEvent("presentation_error");}
    }
    /** Handoff-safe: releases only this binding, leaving newer/shared-session UI intact. */
    @Override public void close(){main();if(closed)return;closed=true;pending=null;lastSent=null;pendingRequest=null;client.close();connected=false;}
    public void release(){close();}
    public void closeWithoutDismiss(){close();}
    private static void main(){if(Looper.myLooper()!=Looper.getMainLooper())throw new IllegalStateException("Main thread required");}
}
