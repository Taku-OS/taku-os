package org.agentos.memory;

import android.app.Notification;
import android.os.*;
import android.service.notification.*;
import java.util.concurrent.*;
import org.agentos.notebook.SensitiveText;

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
   CharSequence thread=x.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE);if(thread==null)thread=x.getCharSequence(Notification.EXTRA_SUB_TEXT);
   // Refused or masked once, here. Comparison, the published event and the stored record all continue from this copy.
   String everything=body+"\n"+(thread==null?"":thread);
   if(Privacy.SECRET.matcher(everything).find()||SensitiveText.secret(everything))return;
   boolean numbered=SensitiveText.hasNumber(body);
   Said said=new Said(SensitiveText.mask(t),SensitiveText.mask(b),thread==null?null:SensitiveText.mask(thread.toString()),
           n.getGroup()==null?null:SensitiveText.acceptFound(n.getGroup(),""),SensitiveText.acceptFound(sbn.getKey(),""));
   MemoryStore store=MemoryStore.get(this);
   boolean compare=pkg.equals(store.invitations.source()) && !b.isBlank() && !numbered && !ChatTurn.sensitive(body)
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
   publishEvent(store,sbn,pkg,said,compare?ticket:null);
   if(!capture || ticket==null)return;
   long generation=store.prefs.getLong("generation",0);String label=said.title.isEmpty()?pkg:said.title,kept=said.body();
   io.execute(()->{
    try{store.ingest(pkg,"notification",label,kept,generation,ticket);}
    catch(Exception e){store.failed("Notification",e);}
    finally{ticket.endCapture();}
   });
  }catch(Exception e){try{MemoryStore.get(this).failed("Notification",e);}catch(Exception ignored){}}
  finally{if(!reserved && MemoryStore.instance!=null)MemoryStore.instance.invitations.filtered(sbn.getKey(),sbn.getPostTime());}
 }
 /** What a notification says, without anything that may not leave it. */
 private record Said(String title,String text,String conversation,String group,String key){
  String body(){return (title.isEmpty()?"":title+"\n")+text;}
 }
 /**
  * The `notification` proactive event source: every app's notification (same skips as above), except Taku's own
  * packages, whose notifications an event-woken agent may itself have caused. The task service clips the text, keys the
  * event by package and deduplicates reposts; only bindings the user created receive it.
  */
 private void publishEvent(MemoryStore store,StatusBarNotification sbn,String pkg,Said said,InvitationConflicts.Ticket ticket){
  if(pkg.startsWith("org.agentos.")||pkg.startsWith("org.taku.")||said.body().isEmpty())return;
  try{
   String app=pkg;try{app=getPackageManager().getApplicationLabel(getPackageManager().getApplicationInfo(pkg,0)).toString();}catch(Exception ignored){}
   org.json.JSONObject fields=new org.json.JSONObject().put("packageName",pkg).put("appName",app).put("title",said.title)
    .put("text",MemoryStore.bounded(said.text,4000)).put("key",said.key).put("postedAt",sbn.getPostTime());
   if(said.conversation!=null)fields.put("conversation",said.conversation);
   if(said.group!=null)fields.put("group",said.group);
   OutgoingGate gate=OutgoingGate.event(store);
   if(ticket==null)EventSourceClient.publish(this,"notification",fields,gate,null,null);
   else EventSourceClient.publish(this,"notification",fields.put("compareSchedule",true),gate,
            receipt->store.invitations.accepted(ticket,receipt,said.text),()->store.invitations.cancelled(ticket));
  }catch(Exception e){
   if(ticket!=null)store.invitations.rejected(ticket);
   android.util.Log.w("TakuMemory","Notification event not published: "+org.agentos.notebook.LibraryAccess.code(e));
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
