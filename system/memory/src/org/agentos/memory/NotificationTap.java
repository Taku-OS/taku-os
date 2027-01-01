package org.agentos.memory;

import android.app.Notification;
import android.os.*;
import android.service.notification.*;
import java.util.concurrent.*;

/**
 * Reads notifications from user-selected apps through the platform notification listener (requires the user's
 * notification-access grant). Title and text only; ongoing, foreground-service, group-summary, secret and
 * one-time-code notifications are skipped. Nothing is posted, dismissed or acted on.
 */
public final class NotificationTap extends NotificationListenerService {
 final ExecutorService io=Executors.newSingleThreadExecutor();
 private static volatile NotificationTap connected;
 static boolean ownsNotifications(){return connected!=null;}
 @Override public void onListenerConnected(){super.onListenerConnected();connected=this;}
 @Override public void onNotificationPosted(StatusBarNotification sbn){
  boolean reserved=false;
  try{
   String pkg=sbn.getPackageName();
   if(pkg==null||!org.agentos.notebook.LibraryAccess.readable(this))return;
   Notification n=sbn.getNotification();
   if(sbn.isOngoing()||(n.flags&(Notification.FLAG_FOREGROUND_SERVICE|Notification.FLAG_GROUP_SUMMARY))!=0||n.visibility==Notification.VISIBILITY_SECRET)return;
   Bundle x=n.extras;if(x==null)return;
   CharSequence title=x.getCharSequence(Notification.EXTRA_TITLE),text=x.getCharSequence(Notification.EXTRA_BIG_TEXT);if(text==null)text=x.getCharSequence(Notification.EXTRA_TEXT);
   String t=title==null?"":title.toString().trim(),b=text==null?"":text.toString().trim();
   String body=(t.isEmpty()?"":t+"\n")+b;
   if(Privacy.SECRET.matcher(body).find()||org.agentos.notebook.SensitiveText.secret(body))return;
   MemoryStore store=MemoryStore.get(this);
   boolean compare=pkg.equals(store.invitations.source()) && !b.isBlank() && !ChatTurn.sensitive(body)
           && !Privacy.instruction(body) && !Privacy.link(body)
           && !x.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION,false)
           && sbn.getUser().equals(android.os.Process.myUserHandle());
   boolean capture=!b.isEmpty() && store.observing(pkg) && !pkg.equals(getPackageName())
           && !pkg.equals("org.agentos.assistant");
   // The Android post owns its reminder even when no schedule comparison is allowed.
   // A rejected reservation is an older post and must not become an untracked job.
   reserved=compare || capture;
   boolean home=compare && store.conflictCards.enabled() && store.conflictCards.supportedHome();
   var ticket=reserved?store.invitations.posted(sbn.getKey(),pkg,sbn.getPostTime(),compare,home,capture):null;
   publishEvent(sbn,n,x,pkg,t,b,compare?ticket:null);
   if(!capture || ticket==null)return;
   long generation=store.prefs.getLong("generation",0);String label=t.isEmpty()?pkg:t;
   io.execute(()->{
    try{store.ingest(pkg,"notification",label,body,generation,ticket);}
    catch(Exception e){store.failed("Notification",e);}
    finally{ticket.endCapture();}
   });
  }catch(Exception e){try{MemoryStore.get(this).failed("Notification",e);}catch(Exception ignored){}}
  finally{if(!reserved && MemoryStore.instance!=null)MemoryStore.instance.invitations.filtered(sbn.getKey(),sbn.getPostTime());}
 }
 /**
  * The `notification` proactive event source: every app's notification (same skips as above), except Taku's own
  * packages, whose notifications an event-woken agent may itself have caused. The task service clips the text, keys the
  * event by package and deduplicates reposts; only bindings the user created receive it.
  */
 void publishEvent(StatusBarNotification sbn,Notification n,Bundle x,String pkg,String title,String text,InvitationConflicts.Ticket ticket){
  if(pkg.startsWith("org.agentos.")||pkg.startsWith("org.taku.")||title.isEmpty()&&text.isEmpty())return;
  try{
   String app=pkg;try{app=getPackageManager().getApplicationLabel(getPackageManager().getApplicationInfo(pkg,0)).toString();}catch(Exception ignored){}
   CharSequence conversation=x.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE);if(conversation==null)conversation=x.getCharSequence(Notification.EXTRA_SUB_TEXT);
   org.json.JSONObject fields=new org.json.JSONObject().put("packageName",pkg).put("appName",app).put("title",title)
    .put("text",text.length()>4000?text.substring(0,4000):text).put("key",sbn.getKey()).put("postedAt",sbn.getPostTime());
   if(conversation!=null)fields.put("conversation",conversation.toString());
   if(n.getGroup()!=null)fields.put("group",n.getGroup());
   if(ticket==null)EventSourceClient.publish(this,"notification",fields);
   else {
    InvitationConflicts conflicts=MemoryStore.get(this).invitations;
    EventSourceClient.publish(this,"notification",fields.put("compareSchedule",true),
            receipt->conflicts.accepted(ticket,receipt,text));
   }
  }catch(Exception e){
   if(ticket!=null)MemoryStore.get(this).invitations.rejected(ticket);
   android.util.Log.w("TakuMemory","Notification event not published",e);
  }
 }
 @Override public void onNotificationRemoved(StatusBarNotification sbn) {
  if(MemoryStore.instance!=null)MemoryStore.instance.invitations.remove(sbn.getKey(),sbn.getPostTime());
 }
 @Override public void onListenerDisconnected(){
  if(connected==this)connected=null;
  if(MemoryStore.instance!=null)MemoryStore.instance.invitations.disconnect();
  super.onListenerDisconnected();
 }
 @Override public void onDestroy(){
  if(connected==this)connected=null;
  if(MemoryStore.instance!=null)MemoryStore.instance.invitations.disconnect();
  io.shutdown();super.onDestroy();
 }
}
