package org.agentos.memory;

import android.app.*;
import android.content.*;
import org.agentos.notebook.LibraryAccess;

/** Puts a proactive reminder in front of the user: the system display when it is connected, otherwise a notification. */
final class ProactiveNotice {
 static final String CHANNEL="proactive";
 static String heading(Context c,String kind,String title){
  if(kind.equals("evening"))return title==null||title.isBlank()?c.getString(R.string.nudge_evening_title):c.getString(R.string.nudge_evening_prefix,title);
  return title==null||title.isBlank()?c.getString(R.string.nudge_kind_message):c.getString(R.string.nudge_message_title,title);
 }
 /**
  * @param extra for message reminders: {message, conflict, request, package} of the notification that triggered it, used by the feed card
  * @param gate made before the reminder was written
  * @return the reminder's id, or -1 when there is none or not yet
  */
 static long deliver(Context c,MemoryStore s,String kind,String title,String body,String anchor,String context,long now,
                     org.json.JSONObject extra,OutgoingGate gate){
  long id;
  Runnable again=()->deliver(c,s,kind,title,body,anchor,context,now,extra,gate);
  synchronized(s){
   switch(gate.check()){
    case CANCELLED -> {return -1;}
    case LOCKED -> {LibraryAccess.whenReadable(c,Proactive.io,again);return -1;}
    case SEND -> { }
   }
   if(gate.capture()!=null && !gate.capture().ticket().claimMessage(()->LibraryAccess.attempt(c,Proactive.io,again)))return -1;
   id=s.saveNudge(kind,title==null?"":title,body,anchor,context,now);
  }
  OutgoingGate saved=gate.saved(id);
  publishEvent(c,id,kind,title,body,anchor,now,saved);
  if(s.prefs.getBoolean("feedCards",false)){
   onFeed(c,app->feed(app,s,id,kind,title,body,now,extra,saved.onHome()));
  }
  Display display=new Display(c,s,id,saved);
  OutgoingGate.Verdict verdict=display.check();
  if(verdict==OutgoingGate.Verdict.CANCELLED)return -1;
  String heading=heading(c,kind,title);
  if(verdict==OutgoingGate.Verdict.SEND && ObservationService.nudge(display,heading,body))return id;
  NotificationManager nm=c.getSystemService(NotificationManager.class);if(nm==null)return id;
  Notification notification=build(c,id,heading,body,true);
  display.publish(Proactive.io,()->nm.notify("nudge",(int)id,notification));
  return id;
 }

 // A queued hint and a notification built through system calls can both outlive
 // the message. Check at the last step, then reconcile a racing cancellation.
 record Display(Context context,MemoryStore store,long id,OutgoingGate gate){
  OutgoingGate.Verdict check(){
   OutgoingGate.Verdict verdict=gate.check();
   if(verdict==OutgoingGate.Verdict.CANCELLED)withdraw();
   return verdict;
  }
  private void withdraw(){
   settle(context,id);
   LibraryAccess.attempt(context,Proactive.io,()->{if(gate.sourceWithdrawn())store.discardNudge(id);});
  }
  void publish(java.util.concurrent.Executor queue,Runnable send){
   if(gate.defer(queue,()->publish(queue,send)))return;
   switch(check()){
    case LOCKED -> LibraryAccess.whenReadable(context,queue,()->publish(queue,send));
    case CANCELLED -> { }
    case SEND -> {
     try{send.run();}
     finally{reconcile(queue);}
    }
   }
  }
  /** It has been shown. From here it can only be taken down, never shown again. */
  private void reconcile(java.util.concurrent.Executor queue){
   if(gate.defer(queue,()->reconcile(queue)))return;
   switch(gate.standing()){
    case LOCKED -> LibraryAccess.whenReadable(context,queue,()->reconcile(queue));
    case CANCELLED -> withdraw();
    case SEND -> { }
   }
  }
 }
 /**
  * The `memory_nudge` proactive event source: a reminder that just became due, as a structured summary keyed by its kind
  * and deduplicated by its stored id. The model context it was written from stays in Memory.
  */
 static void publishEvent(Context c,long id,String kind,String title,String body,String anchor,long now,OutgoingGate gate){
  Proactive.Capture capture=gate.capture();
  try{
   org.json.JSONObject fields=new org.json.JSONObject().put("nudgeId",id).put("kind",kind).put("title",title==null?"":title)
    .put("body",body==null?"":body.length()>4000?body.substring(0,4000):body).put("anchor",anchor==null?"":anchor).put("createdAt",now);
   if(capture!=null)capture.ticket().reminderObserved(capture,null);
   EventSourceClient.publish(c,"memory_nudge",fields,gate,
           capture==null?null:receipt->capture.ticket().reminderObserved(capture,receipt),null);
  }catch(Exception e){android.util.Log.w("TakuMemory","Reminder event not published: "+LibraryAccess.code(e));}
 }
 static Notification build(Context c,long id,String heading,String body,boolean ask){
  NotificationManager nm=c.getSystemService(NotificationManager.class);
  nm.createNotificationChannel(new NotificationChannel(CHANNEL,c.getString(R.string.nudge_channel),NotificationManager.IMPORTANCE_DEFAULT));
  Intent open=new Intent(c,MemoryActivity.class).putExtra("tab","suggestions").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TOP);
  PendingIntent pi=PendingIntent.getActivity(c,(int)id,open,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
  Notification.Builder b=new Notification.Builder(c,CHANNEL).setSmallIcon(R.drawable.taku_brand_mark).setContentTitle(heading).setContentText(body.split("\n",2)[0]).setStyle(new Notification.BigTextStyle().bigText(body)).setContentIntent(pi).setAutoCancel(true).setOnlyAlertOnce(true);
  if(ask){
   // Send only to this app's unexported receiver; reminder ID is the sole argument and Broker reads the body.
   Intent hand=new Intent(c,NudgeAction.class).setAction(NudgeAction.ASK).putExtra("id",id);
   PendingIntent ap=PendingIntent.getBroadcast(c,(int)id,hand,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
   b.addAction(new Notification.Action.Builder(null,c.getString(R.string.nudge_ask),ap).build());
  }
  return b.build();
 }
 /** Home feed work, one call at a time and off the delivery thread. */
 static final java.util.concurrent.ExecutorService FEED=java.util.concurrent.Executors.newSingleThreadExecutor(r->{Thread t=new Thread(r,"memory-feed");t.setDaemon(true);return t;});
 /** How far back reminders are read for reactions: every card expires within two days. */
 static final long WINDOW=3L*86400000L;
 /**
  * Also puts the reminder on the Taku home feed when that is turned on and installed; a failure there never blocks the notification.
  * Every card memory leaves on the feed is recorded in kv feedExpiring and
  * retracted when it expires or the user removes it: hidden cards still consume device storage.
  */
 static void feed(Context c,MemoryStore s,long id,String kind,String title,String body,long now,org.json.JSONObject extra,OutgoingGate gate){
  String cardId=null;
  boolean sent=false,published=false,evening=kind.equals("evening");
  try{
   if(!gate.require())return;
   readBack(c,s,now);sweep(c,s,now);
   java.util.List<String> items=java.util.Arrays.asList(body.split("\n"));
   String message=extra==null?"":extra.optString("message"),pkg=extra==null?"":extra.optString("package");
   FeedCards.MessageKind type = FeedCards.MessageKind.of(extra!=null&&extra.optBoolean("conflict"), extra!=null&&extra.optBoolean("request"));
   FeedCards.Design design=FeedCards.Design.of(s);
   org.json.JSONObject card=evening?FeedCards.evening(c,design,"memory.brief."+id,title,items,now):FeedCards.message(c,design,"memory.nudge."+id,title,message,body,type,pkg,now);
   if(gate.capture()!=null)gate.capture().awaitReceipt();
   // Written down first: whatever happens after the call, the card is known and comes down again.
   cardId=card.getString("id");
   expiring(s,cardId,card.getLong("expiresAt"));
   if(!gate.require()){forget(s,cardId);return;}
   sent=true;
   FeedCards.publish(c,card);
   published=true;
  }catch(FeedCards.Refused r){
   String refused=cardId;
   if(sent)LibraryAccess.attempt(c,FEED,()->forget(s,refused));
   sent=false;
   android.util.Log.w("TakuMemory",r.code.equals("FEED_FULL")?"Home cards are full; sending only a notification this time":"Home card was not published: "+r.getMessage());
  }catch(Exception e){
   // Nothing has left the phone yet, so the caller may start this again after the unlock.
   if(!sent && LibraryAccess.refused(e))throw new IllegalStateException(LibraryAccess.LOCKED,e);
   android.util.Log.w("TakuMemory","Home card was not published: "+LibraryAccess.code(e));
  }finally{
   if(sent){
    String card=cardId;boolean known=published;
    LibraryAccess.attempt(c,FEED,()->reconcileCard(c,s,id,card,known,evening,gate));
   }
  }
 }
 /**
  * After a card has been handed to Home. A publish can succeed after the source was revoked, even if its acknowledgement
  * was lost. No store lock across Home IPC. On a locked phone this waits for the unlock; the card is never sent twice.
  */
 private static void reconcileCard(Context c,MemoryStore s,long id,String card,boolean published,boolean evening,OutgoingGate gate){
  if(gate.capture()!=null)gate.capture().awaitReceipt();
  if(gate.requireStanding()){
   if(!published)return;
   s.nudgeCard(id,card);
   if(!evening)return;
   // Retract last night's brief only after the new one publishes; retain it if the new card is rejected.
   String last=s.kvGet("feedBriefCard","");s.kvSet("feedBriefCard",card);
   if(!last.isEmpty()&&!last.equals(card))try{FeedCards.retract(c,last);forget(s,last);}catch(FeedCards.Refused r){if(FeedCards.gone(r))forget(s,last);}catch(Exception later){}   // Keep failed retractions registered for another attempt at expiry.
   return;
  }
  retractStale(c,s,card);
  if(gate.sourceWithdrawn()){
   settle(c,id);
   s.discardNudge(id);
  }
 }
 private static void retractStale(Context c,MemoryStore s,String card){
  try{
   expiring(s,card,0);
   try{FeedCards.retract(c,card);}
   catch(FeedCards.Refused refusal){if(!FeedCards.gone(refusal))throw refusal;}
   forget(s,card);
  }catch(Exception failure){s.failed("Withdrawing cancelled reminder",failure);}
 }
 /** Replays durable Feed events into reminders before acknowledging the cursor. Runs on {@link #FEED}. */
 static int readBack(Context c,MemoryStore s,long now){
  try{
   org.json.JSONArray mine=s.nudgeCards(now-WINDOW);if(mine.length()==0)return 0;
   org.json.JSONObject snap=FeedCards.list(c);org.json.JSONObject due=expiringCards(s);
   java.util.Set<Long> changed=new java.util.HashSet<>();
   java.util.Map<String,org.json.JSONObject> cards=new java.util.HashMap<>();
   for(int i=0;i<mine.length();i++){org.json.JSONObject n=mine.getJSONObject(i);cards.put(n.getString("card"),n);}
   String head=snap.optString("eventCursor");
   if(!head.isEmpty()){
    String after=s.kvGet("feedFeedbackCursor","0");
    // Clearing the Feed application's data creates a new database epoch.
    if(!after.equals("0")&&!after.substring(0,after.lastIndexOf(':')).equals(head.substring(0,head.lastIndexOf(':'))))after="0";
    String checkpoint=FeedCards.events(c,after,event->{
     org.json.JSONObject n=cards.get(event.optString("cardId"));if(n==null)return;
     org.json.JSONObject frame=new org.json.JSONObject().put("events",new org.json.JSONArray().put(event));
     org.json.JSONArray merged=FeedFeedback.merge(n.getJSONArray("feedback"),frame,n.getString("card"),now);
     if(merged!=null){s.nudgeFeedback(n.getLong("id"),merged);n.put("feedback",merged);changed.add(n.getLong("id"));}
    });
    s.kvSet("feedFeedbackCursor",checkpoint);
   }
   for(int i=0;i<mine.length();i++){
    org.json.JSONObject n=mine.getJSONObject(i);String card=n.getString("card");
    // Older installed launchers have no eventCursor; keep upgrade compatibility.
    if(head.isEmpty()){
     org.json.JSONArray merged=FeedFeedback.merge(n.getJSONArray("feedback"),snap,card,now);
     if(merged!=null){s.nudgeFeedback(n.getLong("id"),merged);n.put("feedback",merged);changed.add(n.getLong("id"));}
    }
    // Dealt with on Home: the notification or system hint for the same reminder would only repeat it.
    if(changed.contains(n.getLong("id"))&&FeedFeedback.handled(n.getJSONArray("feedback")))settle(c,n.getLong("id"));
    if(due.has(card)&&FeedFeedback.has(snap.optJSONArray("removed"),card))
     try{FeedCards.retract(c,card);forget(s,card);}catch(FeedCards.Refused r){if(FeedCards.gone(r))forget(s,card);}catch(Exception later){}
   }
   return changed.size();
  }catch(Exception e){android.util.Log.i("TakuMemory","Could not read Home card feedback: "+LibraryAccess.code(e));return 0;}
 }
 /** Takes down the notification and the system hint of one reminder; the stored reminder and its card are kept. */
 static void settle(Context c,long id){
  ObservationService.withdraw("nudge-"+id);
  NotificationManager nm=c.getSystemService(NotificationManager.class);if(nm!=null)nm.cancel("nudge",(int)id);
 }
 /**
  * The user handed this reminder to Taku outside Home (notification or Suggestions page). Clears its notification and hint,
  * which still offer the hand-off; the notification path then posts its own "handed over" status. A message reminder's Home
  * card is retracted too, unless the user pinned it there: it only repeats the same reminder and button. The evening brief
  * card stays, since it is the overview of tomorrow. Card work runs on {@link #FEED} after reading reactions back.
  */
 static void handedOff(Context c,MemoryStore s,long id){
  settle(c,id);
  Context app=c.getApplicationContext();
  FEED.execute(()->{
   try{
    readBack(app,s,s.now());
    org.json.JSONObject n=s.nudge(id);String card=n.optString("card");
    if(card.isEmpty()||n.optString("kind").equals("evening")||FeedFeedback.reactions(n.optJSONArray("feedback")).contains("pinned"))return;
    try{FeedCards.retract(app,card);forget(s,card);}catch(FeedCards.Refused r){if(FeedCards.gone(r))forget(s,card);}
   }catch(Exception e){android.util.Log.i("TakuMemory","Could not retract the card of a handed-off reminder: "+LibraryAccess.code(e));}
  });
 }
 /** Retracts memory's cards whose time is up. Runs on {@link #FEED}; the list lives in kv feedExpiring as {cardId: until}. Returns how many it cleared. */
 static int sweep(Context c,MemoryStore s,long now){
  org.json.JSONObject due=expiringCards(s);int n=0;
  for(String id:keys(due)){
   if(due.optLong(id)>now)continue;
   try{FeedCards.retract(c,id);due.remove(id);n++;}
   catch(FeedCards.Refused r){if(FeedCards.gone(r)){due.remove(id);n++;}}   // Already absent.
   catch(Exception later){}   // Home temporarily unavailable; retry later.
  }
  if(n>0)s.kvSet("feedExpiring",due.toString());
  return n;
 }
 /**
  * Takes every card memory left on the home feed off it, for when the feed cards (or speaking up first) are turned off.
  * Cards the home feed cannot be reached for stay recorded and go at the next nightly pass. Returns how many it cleared.
  */
 static int withdraw(Context c,MemoryStore s){
  org.json.JSONObject due=expiringCards(s);java.util.Set<String> ids=onHome(s,due);
  String brief=s.kvGet("feedBriefCard","");
  int n=0;
  for(String id:ids){
   try{FeedCards.retract(c,id);due.remove(id);n++;}
   catch(FeedCards.Refused r){if(FeedCards.gone(r))due.remove(id);}
   catch(Exception later){if(!due.has(id))try{due.put(id,0);}catch(org.json.JSONException x){}}
  }
  s.kvSet("feedExpiring",due.toString());if(!due.has(brief))s.kvSet("feedBriefCard","");
  return n;
 }
 /** Ids of the cards memory may have on Home, whether or not each is still there. */
 static java.util.Set<String> onHome(MemoryStore s,org.json.JSONObject due){
  java.util.Set<String> ids=new java.util.LinkedHashSet<>(keys(due));
  String brief=s.kvGet("feedBriefCard","");if(!brief.isEmpty())ids.add(brief);
  try{org.json.JSONArray recent=s.nudgeCards(s.now()-WINDOW);for(int i=0;i<recent.length();i++)ids.add(recent.getJSONObject(i).getString("card"));}catch(Exception e){}   // Cards published before 0.15 without registration.
  return ids;
 }
 /** AI design was turned off, and cards on Home may still have a designed body. */
 private static boolean toUndesign(MemoryStore s,FeedCards.Design design){return !design.on()&&!s.kvGet("feedUndesigned","0").equals(""+design.generation());}
 /**
  * Takes the designed bodies off memory's cards on Home after AI design was turned off: each is published again as its
  * summary and buttons ({@link FeedCards#undesign}). While Home cannot be reached, a later
  * {@link #tidyLater} finishes the rest. Runs on {@link #FEED}.
  */
 static void undesign(Context c,MemoryStore s){
  FeedCards.Design design=FeedCards.Design.of(s);
  if(!toUndesign(s,design))return;
  OutgoingGate gate=OutgoingGate.home(s);
  if(FeedCards.undesign(onHome(s,expiringCards(s)),design,(method,arg)->FeedCards.call(c,method,arg),card->gate.saved(nudgeOf(card)).standing()))
   s.kvSet("feedUndesigned",""+design.generation());
  else LibraryAccess.require(c);   // Cut short by the lock: the rest follows after the unlock.
 }
 /** The reminder a card was made from; -1, which no reminder has, for anything else. */
 private static long nudgeOf(String card){
  String number=card.substring(card.lastIndexOf('.')+1);
  return number.matches("[0-9]{1,18}")?Long.parseLong(number):-1;
 }
 private static void onFeed(Context c,java.util.function.Consumer<Context> work){
  Context app=c.getApplicationContext();
  FEED.execute(()->LibraryAccess.attempt(app,FEED,()->work.accept(app)));
 }
 static void undesignLater(Context c,MemoryStore s){onFeed(c,app->undesign(app,s));}
 static java.util.Set<String> keys(org.json.JSONObject o){java.util.Set<String> k=new java.util.TreeSet<>();for(java.util.Iterator<String> i=o.keys();i.hasNext();)k.add(i.next());return k;}
 static void sweepNow(Context c,MemoryStore s){onFeed(c,app->sweep(app,s,s.now()));}
 static void withdrawLater(Context c,MemoryStore s){onFeed(c,app->withdraw(app,s));}
 /** The nightly pass: reads reactions and clears expired cards, or withdraws them all when the feed cards are off. */
 static void sweepLater(Context c,MemoryStore s,long now){tidyLater(c,s,now);}
 /** Set while a tidy pass is waiting on {@link #FEED}, so an unresponsive Home does not pile them up. */
 static final java.util.concurrent.atomic.AtomicBoolean TIDY=new java.util.concurrent.atomic.AtomicBoolean();
 /**
  * Also called by the 15-minute maintenance job, so it does not depend on a nightly organize that may fail or be turned
  * off. Feedback resumes from
  * the saved Feed event cursor (or the legacy launcher's recentActions). Decides locally first; it calls the home feed only when a recorded card
  * is due, a recent reminder has a card to read reactions for, or the feed cards or their design were turned off with cards
  * still up.
  */
 static void tidyLater(Context c,MemoryStore s,long now){
  org.json.JSONObject due=expiringCards(s);
  boolean on=s.feedOn(),expired=false,recent=false,plainToo=toUndesign(s,FeedCards.Design.of(s));
  for(String id:keys(due))if(due.optLong(id)<=now){expired=true;break;}
  if(on)try{recent=s.nudgeCards(now-WINDOW).length()>0;}catch(Exception e){}
  if(on?!(expired||recent||plainToo):due.length()==0)return;
  if(!FeedCards.available(c)||!TIDY.compareAndSet(false,true))return;
  boolean sweepToo=expired,readToo=recent;
  onFeed(c,app->{try{if(!on)withdraw(app,s);else{if(readToo)readBack(app,s,now);if(sweepToo)sweep(app,s,now);undesign(app,s);}}finally{TIDY.set(false);}});
 }
 static org.json.JSONObject expiringCards(MemoryStore s){try{return new org.json.JSONObject(s.kvGet("feedExpiring","{}"));}catch(org.json.JSONException e){return new org.json.JSONObject();}}
 static void expiring(MemoryStore s,String id,long until)throws org.json.JSONException{s.kvSet("feedExpiring",expiringCards(s).put(id,until).toString());}
 static void forget(MemoryStore s,String id){org.json.JSONObject due=expiringCards(s);if(due.remove(id)!=null)s.kvSet("feedExpiring",due.toString());}
}
