#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Production progress callbacks with fake notifications and optional local IPC adapter.

No Android runtime, device, model, lease issuance, or real permission acceptance.
Pass --pixel-adapter to additionally exercise an ignored phone-only source file.
"""
from pathlib import Path
import argparse,os,re,subprocess,tempfile

module=Path(__file__).resolve().parents[1]
sources=module/'src/org/agentos/shopping'
progress_sources=[sources/name for name in ('LiveFrameProgress.java','LiveFrameProgressHost.java','ObserverActions.java')]
stubs={
'android/content/Context.java':'''package android.content; public class Context {}''',
'android/content/Intent.java':'''package android.content;
import android.net.Uri;
public class Intent {
 private String action; private Uri data;
 public Intent(Context context,Class<?> target){}
 public Intent setAction(String value){action=value;return this;} public String getAction(){return action;}
 public Intent setData(Uri value){data=value;return this;} public Uri getData(){return data;}
}''',
'android/content/BroadcastReceiver.java':'''package android.content;
public abstract class BroadcastReceiver {public abstract void onReceive(Context context,Intent intent);}
''',
'android/net/Uri.java':'''package android.net;
import java.util.*;
public record Uri(List<String> getPathSegments) {
 public static class Builder {
  private final List<String> path=new ArrayList<>();
  public Builder scheme(String ignored){return this;} public Builder authority(String ignored){return this;}
  public Builder appendPath(String segment){path.add(segment);return this;}
  public Uri build(){return new Uri(List.copyOf(path));}
 }
}''',
'android/app/PendingIntent.java':'''package android.app;
import android.content.*;
public record PendingIntent(Intent intent) {
 public static final int FLAG_UPDATE_CURRENT=1,FLAG_IMMUTABLE=2;
 public static PendingIntent getBroadcast(Context context,int id,Intent intent,int flags){return new PendingIntent(intent);}
}''',
'android/os/Bundle.java':'''package android.os;
import java.util.*;
public class Bundle extends HashMap<String,Object> {
 public void putString(String key,String value){put(key,value);} public String getString(String key){return (String)get(key);}
 public String getString(String key,String fallback){return get(key) instanceof String value?value:fallback;}
 public void putBoolean(String key,boolean value){put(key,value);} public boolean getBoolean(String key){return (boolean)get(key);}
 public void putLong(String key,long value){put(key,value);} public int getInt(String key){return (int)get(key);}
}''',
'android/os/Looper.java':'''package android.os; public class Looper {private static final Looper MAIN=new Looper();public static Looper myLooper(){return MAIN;}public static Looper getMainLooper(){return MAIN;}}''',
'android/os/SystemClock.java':'''package android.os; public class SystemClock {public static long now=1000;public static long elapsedRealtime(){return now;}}''',
'org/json/JSONObject.java':'''package org.json; import java.util.*; public class JSONObject extends LinkedHashMap<String,Object> {public JSONObject put(String key,Object value){super.put(key,value);return this;}public boolean has(String key){return containsKey(key);}public Object opt(String key){return get(key);}public String optString(String key){Object value=get(key);return value instanceof String?(String)value:"";}public long optLong(String key,long fallback){Object value=get(key);return value instanceof Number?((Number)value).longValue():fallback;}public JSONObject optJSONObject(String key){Object value=get(key);return value instanceof JSONObject?(JSONObject)value:null;}}''',
'org/json/JSONArray.java':'''package org.json; import java.util.*; public class JSONArray extends ArrayList<Object> {public JSONArray put(Object value){add(value);return this;}}''',
'org/taku/tryon/common/IslandPublisher.java':'''package org.taku.tryon.common;
import android.app.PendingIntent;import android.content.Context;import java.util.*;
public class IslandPublisher {
 public record Action(String id,String label,PendingIntent intent){}
 public record Post(String compact,String title,String body,boolean ongoing,List<Action> actions,String primary,PendingIntent open,boolean alert,String deleteAction){}
 public static final List<Post> posts=new ArrayList<>();public static int dismissals;public static boolean postResult=true,throwPost;
 public IslandPublisher(Context context,String id,String name){}
 public boolean post(String id,String compact,String title,String body,boolean ongoing,List<Action> actions,String primary,PendingIntent open,boolean alert,String deleteAction){if(throwPost)throw new IllegalStateException("presentation_unavailable");if(!postResult)return false;posts.add(new Post(compact,title,body,ongoing,List.copyOf(actions),primary,open,alert,deleteAction));return true;}
 public void dismiss(String id){dismissals++;}
}''',
'org/agentos/shopping/MainActivity.java':'''package org.agentos.shopping; class MainActivity {}''',
'org/agentos/shopping/ReminderConnection.java':'''package org.agentos.shopping; class ReminderConnection {String stateCode="ready";static final String CONSENT_SUMMARY="LIVE image + camera video · Cloud AI";}''',
'org/agentos/proactivity/api/ProactivityClient.java':'''package org.agentos.proactivity.api;
import android.content.Context;import org.json.JSONObject;import java.util.*;
public class ProactivityClient implements AutoCloseable {
 public interface Listener {void onConnected();void onMessage(JSONObject message);default void onDisconnected(){}}
 public record Request(String id,String operation,JSONObject arguments){}
 public static boolean autoConnect=true;public static final List<ProactivityClient> clients=new ArrayList<>();
 public final List<Request> requests=new ArrayList<>();public final Listener listener;public boolean closed;
 public ProactivityClient(Context context,Listener listener){this.listener=listener;clients.add(this);}
 public void connect(){if(autoConnect)listener.onConnected();}
 public String request(String operation,JSONObject arguments){String id="request-"+(requests.size()+1);requests.add(new Request(id,operation,arguments));return id;}
 public void close(){closed=true;}
}''',
}
# Compile the service's actual failure transitions against the same notification fake.
service=(sources/'ShoppingObserverService.java').read_text()
for name in ('ObservationPolicy','LivePage','ProductTypeAnswer','LiveFrameFeedback','LiveFrameCapturePolicy',
             'LiveFrameContinuity','LiveFrameTarget','ScreenshotCrop'):
    path='org/agentos/shopping/'+name+'.java'
    stubs[path]=(module/'core'/path).read_text()
def service_method(signature):
    pattern=r'^    (?:private |static )+(?:boolean|void|String|Bundle) '+re.escape(signature)
    start=re.search(pattern, service, re.MULTILINE).start()
    return service[start:service.index('\n    }', start)+6]

main_test=r'''package org.agentos.shopping;
import android.app.PendingIntent;import android.content.Context;import android.os.Bundle;import org.json.JSONObject;
import java.util.*;import org.taku.tryon.common.IslandPublisher;
import org.agentos.shopping.LiveFrameFeedback.Recovery;
import org.agentos.shopping.LiveFrameFeedback.Wait;
public final class LiveFrameProgressTest {
 static IslandPublisher.Post latest(){return IslandPublisher.posts.get(IslandPublisher.posts.size()-1);}
 static Set<String> actionIds(){
  var ids=new HashSet<String>();
  for(var action:latest().actions())ids.add(action.id());
  return ids;
 }
 static PendingIntent intent(String id){
  return latest().actions().stream().filter(action->action.id().equals(id)).findFirst().orElseThrow().intent();
 }
 static Runnable action(String id){
  PendingIntent queued=intent(id);
  return ()->new ObserverActions().onReceive(new Context(),queued.intent());
 }
 static boolean callbacksCleared(){
  try {
   var field=ObserverActions.class.getDeclaredField("CALLBACKS");
   field.setAccessible(true);
   return ((Map<?,?>)field.get(null)).isEmpty();
  } catch(ReflectiveOperationException unavailable){throw new AssertionError(unavailable);}
 }
 static int checks,cancelled,started,retried,selected;
 static void check(boolean value,String message){checks++;if(!value)throw new AssertionError(message);}
 static final class Session implements LiveFrameProgressHost.Session {}
 static final class Host implements LiveFrameProgressHost {Listener listener;Card card;int shows,closes;boolean throwShow;public void show(Card card){if(throwShow)throw new IllegalStateException("presentation_unavailable");this.card=card;shows++;}public void close(){closes++;}}
 static Host host;
 static final class OfferService extends Context {
  final ObservationPolicy policy=new ObservationPolicy();
  ObservationPolicy.Candidate offer;
  LiveFrameProgress confirmation;
  String phase,displayStatus,eventId="";
  Reminder reminders;
  static class Reminder {void close(){}}
  static class Toast {
   static final int LENGTH_SHORT=0;
   static Toast makeText(Context c,String m,int duration){return new Toast();}
   void show(){}
  }
  long now(){return 9000;}
  boolean refreshCurrent(ObservationPolicy.Candidate c){return policy.isCurrent(c,now());}
  boolean rejectAcceptance(String reason,String detail){return false;}
  void cancelPendingAcceptance(){}
  String progressNotifications(){return IslandPublisher.postResult?"ready":"channel_disabled";}
  boolean beginExplicit(ObservationPolicy.Candidate candidate,boolean resumeSelection){
   LiveFrameProgressHost.Session presentation=null;
   // PROGRESS_GATE
   throw new AssertionError("blocked progress must stop before capture");
  }
  // OFFER_METHODS
  void blockedOffer(boolean legacy){
   policy.configure(true,true,true,1000);
   policy.observe(LivePage.of("com.zhiliaoapp.musically",5,"presenter",""),1000);
   IslandPublisher.postResult=false;
   if(legacy){
    var viewed=policy.resolveVision(policy.poll(now()),true,now());
    check(policy.published(viewed,now()),"legacy Viewed follows a published reminder");
    offer=viewed;
    showConfirmation(viewed);
    check(offer==null&&confirmation==null&&callbacksCleared(),"blocked Viewed clears the offer and actions");
    check("watching".equals(phase)&&displayStatus.contains("cancelled"),"Viewed must preserve synchronous cancellation");
    check(!policy.accept(viewed,now()),"cancelled confirmation cannot start later");
    IslandPublisher.postResult=true;
    return;
   }
   var candidate=policy.explicit(now());
   check(!beginExplicit(candidate,false),"manual and retry progress rejected");
   IslandPublisher.postResult=true;
   check(!policy.accept(candidate,now()),"rejected candidate cannot be accepted later");
   var next=policy.poll(now()+policy.config().visionDwellMs());
   check(next!=null&&next.kind()==ObservationPolicy.Kind.VISION,"same room resumes without waiting for offer expiry");
  }
 }
 static final class FailureService extends Context {
  // SELECTION_PHASE
  static final LivePage PAGE=LivePage.of("com.zhiliaoapp.musically",5,"presenter","");
  record PreparedOutfit(LiveFrameTarget target){}
  static final class CapturedOutfit {
   long expiresAt=90000,selectionVersion;
   int x,y;
   boolean selected;
   PreparedOutfit prepared;
   boolean selected(){return selected;}
   boolean matches(LivePage page,long generation,long now){return now<expiresAt;}
   void select(int x,int y){this.x=x;this.y=y;selected=true;selectionVersion++;}
  }
  static class Preferences {
   static boolean enabled(Context unused){return true;}
   static boolean classification(Context unused){return false;}
   static boolean vision(Context unused){return false;}
  }
  static class WindowSnapshot {
   record ReadResult(LivePage page,String reason){}
   static ReadResult read(Context c,String activity){return new ReadResult(PAGE,"live_room");}
  }
  final ObservationPolicy policy=new ObservationPolicy();
  final java.util.concurrent.atomic.AtomicBoolean MODEL_CALL_ACTIVE=new java.util.concurrent.atomic.AtomicBoolean();
  LiveFrameCapturePolicy liveFrame,failedLiveFrame;
  ObservationPolicy.Candidate liveFrameCandidate,failedLiveCandidate;
  Object liveContinuity,outfitPicker;
  Recovery recovery=Recovery.RETRY;
  boolean confirmWhenReady;
  long retryClicks;
  String retryState,acceptanceCode,acceptanceStage;
  static class Toast extends OfferService.Toast {}
  LiveFrameProgressHost.Session acceptedReminderSession;
  LiveFrameContinuity.Result room=LiveFrameContinuity.Result.VERIFIED;
  int starts,models;
  final Deque<Runnable> pending=new ArrayDeque<>();
  final java.util.concurrent.Executor work=Runnable::run;
  final Clock main=new Clock();
  final class Clock {void postDelayed(Runnable step,long delay){pending.addLast(step);}}
  long manualPicks,reads,lastRead,sampledFrames,liveFrameHandoffs,referenceCaptures,visionRequests;
  long classificationRequests,liveFrameAnalyses,selectedAnalyses,captures,liveAiElapsedMs;
  String activityName,liveAnalysisCode;
  ReminderConnection reminders,acceptedReminder;
  boolean beginExplicit(ObservationPolicy.Candidate c, boolean selected, LiveFrameProgressHost.Session session){starts++;return true;}
  LiveFrameProgressHost.Session failedPresentationSession,livePresentationSession;
  LiveFrameProgress liveProgress,confirmation;
  LiveFrameContinuity failureContinuity;
  CapturedOutfit capturedOutfit;
  String liveFrameEventId,phase,liveAnalysisStage,displayStatus,lastLiveFrameFailure;
  boolean destroyed,captureBusy,decisionBusy;
  long liveAcceptedAt,liveFailureExpiresAt;
  int releases;
  long time=1000; long now(){return time;}
  FailureService(){policy.configure(true,true,true,time);policy.observe(PAGE,time);}
  LiveFrameCapturePolicy newAttempt(){return new LiveFrameCapturePolicy(PAGE,1,now());}
  boolean unlocked(){return true;}
  String progressNotifications(){return "ready";}
  void clearCache(){}
  void observeRoom(WindowSnapshot.ReadResult read){}
  void cancelConfirmation(){throw new AssertionError("unexpected legacy confirmation");}
  boolean beginExplicit(ObservationPolicy.Candidate c,boolean selected){throw new AssertionError("unexpected start");}
  void clearCapturedOutfit(){capturedOutfit=null;}
  void closeOutfitPicker(){outfitPicker=null;}
  void closeAcceptedReminder(){releases++;}
  void finishLiveDiagnostic(LiveFrameCapturePolicy s,String stage,String code){}
  void openOutfitPicker(LiveFrameCapturePolicy s){throw new AssertionError("unexpected selection");}
  LiveFrameContinuity.Result failedLiveRoom(LiveFrameCapturePolicy s){return room;}
  LiveFrameContinuity.Result observeLiveFrame(LiveFrameCapturePolicy s){return room;}
  void analyzeLiveFrame(LiveFrameCapturePolicy s,CapturedOutfit frame,boolean selected,int x,int y,long choice){models++;}
  void deliverLiveFrame(LiveFrameCapturePolicy s,PreparedOutfit outfit){throw new AssertionError("unexpected handoff");}
  // SERVICE_METHODS
  void cancelAcrossWorkingUpdate(){
   var attempt=newAttempt();
   liveFrame=attempt;liveFrameCandidate=policy.explicit(now());
   check(ensureLiveProgress(attempt),"own presentation before sampling");
   liveProgress.showSampling();
   check(latest().primary()==null&&latest().ongoing()&&"cancel".equals(latest().deleteAction()),"sampling is cancellable");
   Runnable cancel=action(latest().deleteAction());
   var deleteIntent=intent(latest().deleteAction()).intent().getData();
   liveProgress.show();
   check("Matching…".equals(latest().title())&&deleteIntent.equals(intent("cancel").intent().getData()),
       "queued sampling swipe and Matching share the attempt's Cancel target");
   cancel.run();cancel.run();
   check(liveFrame==null&&liveProgress==null&&callbacksCleared()&&releases==1,"sampling cancellation closes once");
   var next=newAttempt();
   liveFrame=next;liveFrameCandidate=policy.explicit(now());
   check(ensureLiveProgress(next),"replacement owns a new presentation");
   liveProgress.showSampling();cancel.run();
   check(liveFrame==next&&releases==1,"queued sampling swipe cannot cancel a later attempt");
   action("cancel").run();
  }
  Bundle status(){return executeCommand("status",null);}
  LiveFrameCapturePolicy pickWhileRoomMissing(){
   var attempt=newAttempt();
   liveAcceptedAt=now();liveFrame=attempt;liveFrameCandidate=policy.explicit(now());capturedOutfit=new CapturedOutfit();
   check(attempt.claimScreenshot(now())&&attempt.screenshotReady(now())&&attempt.claimAnalysis(now())
       &&attempt.waitForSelection(now()),"reach selection through the capture policy");
   time=attempt.deadlineAt()-100;
   room=LiveFrameContinuity.Result.WAIT;
   Bundle coordinates=new Bundle();coordinates.put("x",500);coordinates.put("y",500);
   check("selection_requested".equals(executeCommand("select",coordinates).getString("code")),
       "coordinate command enters the real selection handler");
   checkCheckingSelection();
   return attempt;
  }
  void checkCheckingSelection(){
   check(CHECKING_SELECTION.equals(status().getString("phase"))&&!status().getBoolean("recognitionBusy")
       &&"Checking the LIVE room…".equals(displayStatus),"status reports room verification without model work");
   check("Checking…".equals(latest().compact())&&"Checking the LIVE room".equals(latest().title())
       &&"cancel".equals(latest().deleteAction())&&actionIds().equals(Set.of("cancel"))
       &&models==0&&pending.size()==1,"verification has a cancellable card without Matching or Try on");
  }
  void selectWhileVerifying(boolean expireAttempt){
   var attempt=pickWhileRoomMissing();
   if(expireAttempt){
    time=attempt.deadlineAt();
    failLiveFrame(attempt,"selection_confirmation_needed",liveFrameFailureText("selection_confirmation_needed"));
    int before=IslandPublisher.posts.size();
    updateLiveFrameFailure();
    check(IslandPublisher.posts.size()==before,"deadline and passive refresh keep the in-flight room check");
    checkCheckingSelection();
   }
   room=LiveFrameContinuity.Result.VERIFIED;pending.removeFirst().run();
   Bundle status=status();
   if(expireAttempt){
    check("awaiting_selected_try_on_confirmation".equals(status.getString("phase"))
        &&status.getBoolean("confirmationPending")&&"try_on".equals(latest().primary())&&models==0,
        "verification after the deadline asks for fresh consent without model work");
   } else {
    check("live_frame_selected_analysis".equals(status.getString("phase"))&&status.getBoolean("recognitionBusy")
        &&"Matching…".equals(latest().title())&&models==1,"verified active selection starts Matching once");
   }
   action("cancel").run();
  }
  void selectionRoomTimeout(){
   pickWhileRoomMissing();
   time+=LiveFrameContinuity.MISSING_GRACE_MS;
   pending.removeFirst().run();
   check("watching".equals(status().getString("phase"))&&liveFrame==null&&failedLiveFrame==null
       &&confirmation==null&&callbacksCleared()&&models==0,"room verification timeout cancels without model work");
  }
  void lateRetry(){
   var attempt=newAttempt();
   liveFrame=attempt;liveFrameCandidate=policy.explicit(now());capturedOutfit=new CapturedOutfit();capturedOutfit.selected=true;
   failLiveFrame(attempt,"recognition_timeout","Recognition timed out.");
   check(latest().body().contains("selected top"),"retry explains reuse of the selected garment");
   time=capturedOutfit.expiresAt;
   action("retry").run();
   check("expired".equals(retryState)&&displayStatus.contains("expired")&&failedLiveFrame==null&&starts==0,
         "retry at the frozen frame deadline cannot extend the attempt");
  }
  void waitAndResume(){
   var attempt=newAttempt();
   liveFrame=attempt;liveFrameCandidate=policy.explicit(now());capturedOutfit=new CapturedOutfit();
   decisionBusy=true;
   int before=IslandPublisher.posts.size();
   failLiveFrame(attempt,"recognition_timeout","Recognition timed out.");
   check(IslandPublisher.posts.size()==before+1&&latest().compact().equals("Finishing…")
       &&!latest().body().contains("timed out")&&latest().primary()==null&&!latest().ongoing()
       &&actionIds().equals(Set.of("close")),"cleanup posts a single non-actionable retry state");
   Runnable stale=action("close");
   updateLiveFrameFailure();
   check(IslandPublisher.posts.size()==before+1,"passive tick does not invalidate an unchanged card");
   decisionBusy=false;room=LiveFrameContinuity.Result.WAIT;updateLiveFrameFailure();
   check(latest().compact().equals("Checking…")&&latest().primary()==null,"room verification differs from model cleanup");
   room=LiveFrameContinuity.Result.VERIFIED;updateLiveFrameFailure();stale.run();
   check(liveProgress!=null&&latest().compact().equals("Try again")&&"retry".equals(latest().primary())
       &&latest().body().contains("Recognition timed out.")&&!liveProgress.hasSelectionAction()
       &&liveProgress.hasRetryAction()&&starts==0,"restore cause and explicit retry only after verification");
   action("close").run();
   check(liveProgress==null&&failedLiveFrame==null&&starts==0,"close releases without restarting");
  }
  void retainedConfirmation(){
   var attempt=newAttempt();
   liveFrame=attempt;liveFrameCandidate=policy.explicit(now());capturedOutfit=new CapturedOutfit();capturedOutfit.selected=true;
   failLiveFrame(attempt,"selection_confirmation_needed","Confirm to continue.");
   showRetainedSelectionConfirmation(attempt);
   Runnable stale=action("try_on");
   room=LiveFrameContinuity.Result.WAIT;stale.run();
   check(confirmation==null&&liveProgress!=null&&"Checking…".equals(latest().compact())&&starts==0,
       "confirmation tap during loss of focus restores a cancellable waiting card");
   room=LiveFrameContinuity.Result.VERIFIED;updateLiveFrameFailure();stale.run();
   check(confirmation!=null&&liveProgress==null&&latest().title().contains("selected top")&&starts==0,
       "reverified room only restores explicit consent");
   Runnable fresh=action("try_on");fresh.run();fresh.run();
   check(starts==1&&confirmation==null&&failedLiveFrame==null,"fresh confirmation is one-use");
  }
  void blockedAction(){
   var attempt=newAttempt();
   liveFrame=attempt;liveFrameCandidate=policy.explicit(now());capturedOutfit=new CapturedOutfit();
   failLiveFrame(attempt,"ai_permission_denied","Allow system AI.");
   check(latest().primary()==null&&!latest().ongoing()&&latest().compact().length()<=11
       &&actionIds().equals(Set.of("close")),"permission errors cannot be fixed by picking a different pixel");
   action("close").run();
   check(starts==0&&failedLiveFrame==null&&displayStatus.contains("cancelled"),"closing a blocked attempt is final");
  }
  void channelDisabled(boolean duringRefresh){
   var attempt=newAttempt();
   liveFrame=attempt;liveFrameCandidate=policy.explicit(now());capturedOutfit=new CapturedOutfit();
   liveProgress=new LiveFrameProgress(this,()->cancelLiveFrame(attempt));
   liveProgress.show();
   Runnable stale=action("cancel");
   check(actionIds().contains("cancel"),"Matching appeared before channel was disabled");
   if(duringRefresh){
    failLiveFrame(attempt,"model_unclear","Choose");
    stale=action("retry");
    check(actionIds().contains("retry"),"failure offered a retry before refresh");
    capturedOutfit=null; // selection expired, so refresh must republish
   }
   IslandPublisher.postResult=false;
   if(duringRefresh)updateLiveFrameFailure();
   else failLiveFrame(attempt,"recognition_timeout","Timed out");
   check(liveFrame==null&&failedLiveFrame==null&&liveProgress==null&&capturedOutfit==null&&releases==1,
         "unpublishable failure releases the original attempt exactly once");
   check(callbacksCleared(),"no invisible actions after synchronous cancellation");
   IslandPublisher.postResult=true;
   var next=newAttempt();
   liveFrame=next;
   LiveFrameProgress replacement=new LiveFrameProgress(this,()->cancelLiveFrame(next));
   liveProgress=replacement;replacement.show();
   stale.run();cancelLiveFrame(attempt);
   check(liveFrame==next&&liveProgress==replacement&&actionIds().contains("cancel")&&releases==1,
         "late callbacks cannot cancel the replacement");
   replacement.close();
  }
 }
 public static void main(String[] ignored){
  Context context=new Context();LiveFrameProgressHost.installFactory(null);
  check(LiveFrameProgressHost.session(new JSONObject())==null,"normal build never parses optional capabilities");
  LiveFrameProgress progress=new LiveFrameProgress(context,()->cancelled++);progress.show();
  check(IslandPublisher.posts.size()==1&&IslandPublisher.posts.get(0).ongoing()&&IslandPublisher.posts.get(0).compact().equals("Matching…"),"default uses real notification publisher");
  check(latest().primary()==null&&latest().open()==null&&"cancel".equals(latest().deleteAction())&&!latest().alert(),
        "matching has a secondary cancel and no card-body settings launch");
  Runnable stale=action("cancel");progress.close();
  progress=new LiveFrameProgress(context,()->cancelled++);progress.showConfirmation(()->started++);stale.run();
  check(IslandPublisher.posts.get(1).ongoing(),"confirmation stays actionable on v2");
  check("try_on".equals(latest().primary())&&latest().open()==null&&"cancel".equals(latest().deleteAction())
        &&latest().body().contains("XMax")&&latest().body().contains("Cloud AI"),"consent is explicit and includes disclosure");
  check(cancelled==0,"old notification cannot cancel a replacement card");
  Runnable start=action("try_on");start.run();start.run();check(started==1,"confirmation remains one-use");
  progress.showFailure("Not found",()->retried++,()->selected++);Runnable staleRetry=action("retry");
  check(IslandPublisher.posts.get(2).ongoing(),"selection stays actionable on v2");
  check("Select top".equals(latest().compact())&&"select".equals(latest().primary())&&latest().open()==null
        &&"close".equals(latest().deleteAction()),"choice compact text and primary are independent of expanded title");
  progress.setRetryEnabled(false);check(!actionIds().contains("retry")&&!actionIds().contains("select"),"busy cleanup disables retry/select");
  staleRetry.run();check(retried==0,"stale retry cannot execute after disabled state");
  progress.setRetryEnabled(true);Runnable select=action("select");select.run();select.run();
  check(selected==1&&!progress.hasSelectionAction(),"selection consumes the same business callback once");
  progress.close();progress.close();start.run();check(started==1&&IslandPublisher.dismissals==2,"closed/default progress cannot revive old work");
  LiveFrameProgressHost.installFactory(new LiveFrameProgressHost.Factory(){
   public LiveFrameProgressHost.Session session(JSONObject receipt){return new Session();}
   public LiveFrameProgressHost create(Context context,LiveFrameProgressHost.Session session,LiveFrameProgressHost.Listener listener){host=new Host();host.listener=listener;return host;}
  });
  int before=IslandPublisher.posts.size();progress=new LiveFrameProgress(context,()->cancelled++);progress.show();
  check(IslandPublisher.posts.size()==before+1&&host==null,"no lease keeps normal notification even with optional factory");progress.close();
  progress=new LiveFrameProgress(context,LiveFrameProgressHost.session(new JSONObject()),()->cancelled++);before=IslandPublisher.posts.size();progress.show();
  check(host.shows==1&&host.card.ongoing()&&host.card.actions().get(0).id().equals("cancel")&&IslandPublisher.posts.size()==before,"leased host replaces only presentation transport");
  check(!host.card.actions().get(0).primary(),"leased host does not highlight Cancel");
  progress.showCheckingRoom();
  check(host.card.ongoing()&&"Checking the LIVE room".equals(host.card.title())
      &&host.card.actions().size()==1&&"cancel".equals(host.card.actions().get(0).id()),
      "leased host also displays cancellable room verification");
  host.listener.action("unknown");check(cancelled==0,"unknown action cannot dispatch business work");
  host.listener.action("cancel");host.listener.action("cancel");host.listener.event("presentation_expired");
  check(cancelled==1,"host cancel/dismissal callbacks remain idempotent");progress.close();progress.close();check(host.closes==1,"host closes once");
  progress=new LiveFrameProgress(context,new Session(),()->cancelled++);progress.showFailure("Not found",()->retried++,null);
  check(host.card.actions().get(0).primary()&&"Try again".equals(host.card.compact()),"leased host highlights Try again");
  progress.setRetryEnabled(false);
  check(host.card.actions().size()==1&&!host.card.actions().get(0).primary(),"leased host does not highlight Close");
  progress.setRetryEnabled(true);
  host.listener.action("retry");host.listener.action("retry");check(retried==1,"host retry consumes the same source callback once");
  host.listener.event("presentation_error");host.listener.event("presentation_dismissed");check(cancelled==2,"host failures cancel existing attempt once");progress.close();
  progress=new LiveFrameProgress(context,new Session(),()->cancelled++);host.throwShow=true;progress.show();
  check(cancelled==3,"synchronous host publication exceptions cancel the attempt");host.listener.event("presentation_error");check(cancelled==3,"publication exception and async failure cancel only once");progress.close();
  LiveFrameProgressHost.installFactory(null);
  IslandPublisher.postResult=false;int postsBefore=IslandPublisher.posts.size();boolean[] live={true};int[] modelWork={0};
  progress=new LiveFrameProgress(context,()->{cancelled++;live[0]=false;});progress.show();
  if(live[0])modelWork[0]++;
  check(!live[0]&&modelWork[0]==0&&cancelled==4,"notification rejection synchronously invalidates the attempt before model scheduling");
  check(IslandPublisher.posts.size()==postsBefore&&callbacksCleared(),"rejected Matching publication leaves no invisible action callbacks");progress.close();
  progress=new LiveFrameProgress(context,()->cancelled++);progress.showConfirmation(()->started++);
  check(cancelled==5&&started==1&&callbacksCleared(),"undisplayable confirmation cancels without granting a start");progress.close();
  IslandPublisher.postResult=true;IslandPublisher.throwPost=true;progress=new LiveFrameProgress(context,()->cancelled++);progress.showFailure("Not found",()->retried++,()->selected++);
  check(cancelled==6&&callbacksCleared()&&retried==1&&selected==1,"notification exception cancels failure UI without exposing retry/select work");progress.close();IslandPublisher.throwPost=false;
  new FailureService().cancelAcrossWorkingUpdate();
  new FailureService().selectWhileVerifying(false);
  new FailureService().selectWhileVerifying(true);
  new FailureService().selectionRoomTimeout();
  new FailureService().lateRetry();
  new FailureService().waitAndResume();
  new FailureService().retainedConfirmation();
  new FailureService().blockedAction();
  for(String code:List.of("recognition_busy","screen_locked","use_retry_or_cancel","source_keyboard_visible",
      "source_picture_in_picture","source_outside_tiktok","runtime_busy","service_not_connected","unknown_code"))
    check(!LiveFrameFeedback.startError(code).contains("_"),"settings errors never echo raw diagnostic codes");
  for(var post:IslandPublisher.posts)
    check(post.compact().length()<=11&&post.open()==null,"all compact states fit and card taps stay in LIVE");
  new FailureService().channelDisabled(false);
  new FailureService().channelDisabled(true);
  new OfferService().blockedOffer(false);
  new OfferService().blockedOffer(true);
  System.out.println("LiveFrameProgress production transport/callback checks: "+checks);
 }
}'''
gate=service.index('if(presentation==null){',service.index('private boolean beginExplicit('))
main_test=main_test.replace('// PROGRESS_GATE',service[gate:service.index('if(!refreshCurrent(candidate))',gate)])
main_test=main_test.replace('// OFFER_METHODS','\n'.join(service_method(sig) for sig in (
    'showConfirmation(', 'cancelConfirmation()', 'withdraw()')))
main_test=main_test.replace('// SERVICE_METHODS','\n'.join(service_method(sig) for sig in (
    'failLiveFrame(LiveFrameCapturePolicy session, String code', 'failLiveFrame(LiveFrameCapturePolicy session, String code, String message, Recovery',
    'ensureLiveProgress(', 'renderLiveFailure(', 'updateLiveFrameFailure(', 'showRetainedSelectionConfirmation(',
    'rejectRetry(', 'retryLiveFrame(LiveFrameCapturePolicy session)', 'retryLiveFrame(LiveFrameCapturePolicy session, boolean',
    'cancelLiveFrame(', 'dismissLiveFrameFailure()', 'dismissLiveFrameFailure(boolean', 'closeLiveProgress(',
    'selectable(', 'choiceStage(', 'selectOutfit(', 'continuePickedOutfit(', 'startLiveAnalysis(',
    'executeCommand(', 'reply(', 'liveFrameFailureText(')))
main_test=main_test.replace('// SELECTION_PHASE',next(line for line in service.splitlines()
    if 'private static final String CHECKING_SELECTION' in line))
pixel_test=r'''package org.agentos.shopping;
import android.content.Context;import android.os.SystemClock;import java.util.*;import org.json.*;import org.agentos.proactivity.api.ProactivityClient;
public final class PixelProgressHostTest {
 static int checks;static final String TOKEN="A".repeat(43),ID="00112233-4455-6677-8899-aabbccddeeff";
 static final PixelProgressHost.Factory factory=new PixelProgressHost.Factory();
 static void check(boolean value,String message){checks++;if(!value)throw new AssertionError(message);}
 static void invalid(JSONObject receipt){boolean invalid=false;try{factory.session(receipt);}catch(IllegalArgumentException expected){invalid=true;}check(invalid,"invalid or partial session rejected");}
 static JSONObject receipt(){return new JSONObject().put("presentationToken",TOKEN).put("presentationId",ID).put("presentationExpiresAt",100000L);}
 static JSONObject event(String type,String id,long revision,String action){return new JSONObject().put("ok",true).put("type",type).put("result",new JSONObject().put("presentationId",id).put("revision",revision).put("actionId",action));}
 static final class Listener implements LiveFrameProgressHost.Listener {final List<String> actions=new ArrayList<>(),events=new ArrayList<>();public void action(String id){actions.add(id);}public void event(String type){events.add(type);}}
 static ProactivityClient client(){return ProactivityClient.clients.get(ProactivityClient.clients.size()-1);}
 static LiveFrameProgressHost.Card card(boolean working){return new LiveFrameProgressHost.Card("Matching…","Matching…","Checking the presenter's top.",working,List.of(new LiveFrameProgressHost.Action("cancel","Cancel",true)));}
 public static void main(String[] ignored){
  check(factory.session(new JSONObject())==null,"missing optional lease remains normal notification");
  invalid(new JSONObject().put("presentationToken",TOKEN));invalid(receipt().put("presentationId","bad"));invalid(receipt().put("presentationToken","bad"));
  invalid(new JSONObject().put("presentationExpiresAt",100000L));invalid(new JSONObject().put("presentationToken",TOKEN).put("presentationId",ID));
  invalid(receipt().put("presentationExpiresAt",999L));invalid(receipt().put("presentationExpiresAt","100000"));
  LiveFrameProgressHost.Session session=factory.session(receipt());check(!session.toString().contains(TOKEN)&&!session.toString().contains(ID),"opaque session string contains no capability");
  Listener listener=new Listener();LiveFrameProgressHost host=factory.create(new Context(),session,listener);ProactivityClient client=client();
  host.show(card(true));JSONObject wire=client.requests.get(0).arguments();
  check(client.requests.size()==1&&client.requests.get(0).operation().equals("present_action")&&wire.size()==6&&wire.optLong("revision",0)==1&&wire.optString("status").equals("working"),"working presentation uses exact existing raw IPC shape");
  check(wire.optString("presentationToken").equals(TOKEN)&&wire.optString("title").equals("Matching…")&&((JSONArray)wire.opt("actions")).size()==1,"actual received lease and original text/actions are forwarded");
  host.show(card(true));check(client.requests.size()==1,"identical updates do not allocate revisions");
  client.listener.onMessage(event("presentation_action","wrong",1,"cancel"));client.listener.onMessage(event("presentation_action",ID,2,"cancel"));client.listener.onMessage(event("presentation_action",ID,1,"start"));
  check(listener.actions.isEmpty(),"wrong session/revision/unoffered action cannot execute");
  client.listener.onMessage(event("presentation_action",ID,1,"cancel"));client.listener.onMessage(event("presentation_action",ID,1,"cancel"));
  check(listener.actions.equals(List.of("cancel")),"authenticated current action is one-use");
  host.show(card(false));wire=client.requests.get(1).arguments();check(wire.size()==5&&!wire.has("status")&&wire.optLong("revision",0)==2,"needs_action preserves legacy five-field protocol");
  client.listener.onMessage(event("presentation_action",ID,1,"cancel"));check(listener.actions.size()==1,"superseded revision cannot execute newer card");
  client.listener.onMessage(new JSONObject().put("type","present_action").put("requestId","unrelated").put("ok",false));check(listener.events.isEmpty(),"unrelated failure receipt is ignored");
  client.listener.onMessage(new JSONObject().put("type","present_action").put("requestId",client.requests.get(1).id()).put("ok",false));check(listener.events.equals(List.of("presentation_error")),"matching rejection reaches cancellation path");
  host.close();check(client.closed&&client.requests.size()==3&&client.requests.get(2).operation().equals("dismiss_action_presentation")&&client.requests.get(2).arguments().optLong("revision",0)==2,"close dismisses only its own latest revision");
  host.close();client.listener.onMessage(event("presentation_action",ID,2,"cancel"));check(client.requests.size()==3&&listener.actions.size()==1,"close is idempotent and fences queued events");
  Listener nextListener=new Listener();LiveFrameProgressHost next=factory.create(new Context(),session,nextListener);ProactivityClient nextClient=client();next.show(card(true));
  check(nextClient.requests.get(0).arguments().optLong("revision",0)==3,"same session shares revision across progress/failure/retry handoff");
  next.show(new LiveFrameProgressHost.Card("Select an outfit","Select an outfit","Choose an outfit",false,List.of(new LiveFrameProgressHost.Action("select","Select outfit",true),new LiveFrameProgressHost.Action("retry","Try again",false),new LiveFrameProgressHost.Action("close","Close",false))));
  check(((JSONArray)nextClient.requests.get(1).arguments().opt("actions")).size()==2,"legacy selection preserves original two-button layout");
  next.close();
  ProactivityClient.autoConnect=false;Listener queuedListener=new Listener();LiveFrameProgressHost queued=factory.create(new Context(),factory.session(receipt()),queuedListener);ProactivityClient queuedClient=client();
  queued.show(card(true));queued.show(card(false));check(queuedClient.requests.isEmpty(),"unconnected transport never submits work");queuedClient.listener.onConnected();
  check(queuedClient.requests.size()==1&&!queuedClient.requests.get(0).arguments().has("status"),"connect sends only latest pending presentation");
  SystemClock.now=100001;queued.show(card(true));check(queuedClient.requests.size()==1&&queuedListener.events.contains("presentation_error"),"expired lease cannot publish or mint a replacement");queued.close();
  System.out.println("Pixel raw presentation protocol checks: "+checks);
 }
}'''

if __name__ == '__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('--pixel-adapter',type=Path)
    args=parser.parse_args()
    home=os.environ.get('JAVA_HOME');javac=str(Path(home)/'bin/javac') if home else 'javac';java=str(Path(home)/'bin/java') if home else 'java'
    with tempfile.TemporaryDirectory(prefix='taku-live-progress-') as temporary:
        target=Path(temporary);files=[]
        stubs['org/agentos/shopping/LiveFrameProgressTest.java']=main_test
        if args.pixel_adapter:stubs['org/agentos/shopping/PixelProgressHostTest.java']=pixel_test
        for name,source in stubs.items():
            path=target/name;path.parent.mkdir(parents=True,exist_ok=True);path.write_text(source);files.append(str(path))
        files.extend(map(str,progress_sources))
        if args.pixel_adapter:files.append(str(args.pixel_adapter.resolve(strict=True)))
        subprocess.run([javac,'--release','17','-encoding','UTF-8','-d',temporary,*files],check=True)
        subprocess.run([java,'-cp',temporary,'org.agentos.shopping.LiveFrameProgressTest'],check=True,timeout=15)
        if args.pixel_adapter:subprocess.run([java,'-cp',temporary,'org.agentos.shopping.PixelProgressHostTest'],check=True,timeout=15)
