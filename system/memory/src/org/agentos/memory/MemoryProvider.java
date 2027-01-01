package org.agentos.memory;
import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import org.agentos.notebook.LibraryAccess;
import org.json.*;

/** Signature-protected API. Live adapters can submit only session-bound schedule evidence. */
public final class MemoryProvider extends ContentProvider {
 public boolean onCreate(){
  Context app=getContext().getApplicationContext();
  // The first foreground request should not pay for opening the library and
  // initializing ONNX after an update. No prompt or recalled text is cached.
  LibraryAccess.whenReadable(app,()->{
   MemoryStore store=MemoryStore.get(app);
   store.requestAnalysis();
   boolean needed;
   synchronized(store){
    needed=store.explicit.shared() || store.granted("queryEnabled") && store.granted("agentProfile");
   }
   if(needed)Recall.embedder(app);
  });
  SourceRuntime.watchCalendarAccess(app);
  MemoryMaintenance.schedule(app);return true;
 }
 @Override public Bundle call(String method,String arg,Bundle extras){
  try{
   MemoryStore s=MemoryStore.get(getContext());JSONObject p=arg==null||arg.isEmpty()?new JSONObject():new JSONObject(arg),r;
   boolean own=Binder.getCallingUid()==android.os.Process.myUid(),root=Binder.getCallingUid()==0;
   boolean broker=root || Binder.getCallingUid()==android.os.Process.SYSTEM_UID;
   if(!own&&!root)getContext().enforceCallingPermission("org.agentos.memory.ACCESS_MEMORY","Memory access denied");
   if(!LibraryAccess.readable(getContext())){
    r=MemoryOpenAccessProvider.whileLocked(s,method,p);
    if(r==null)throw new IllegalStateException(LibraryAccess.LOCKED);
    return answer(r);
   }
   switch(method){
    case "sourceSignal":{
      if(!broker)throw new SecurityException("Only the system source bridge may submit an event");
      long identity=Binder.clearCallingIdentity();
      try{r=new JSONObject().put("accepted",s.sources.signal(p));}
      finally{Binder.restoreCallingIdentity(identity);}
      break;
    }
    case "status":r=s.status().put("explicitSharing",s.explicit.shared());break;
    case "decisionInputs":{
      if(!broker&&!own)throw new SecurityException("Only the Broker may read decision inputs");
      long identity=Binder.clearCallingIdentity();
      try{synchronized(s){r=s.invitations.decisionInputs(s.now());}}
      finally{Binder.restoreCallingIdentity(identity);}
      break;
    }
    case "context":if(!broker&&!own)throw new SecurityException("Only the Broker may assemble turn context");
     r=s.agentQuery(method,p);break;
    case "invitationOpen": case "invitationUpdate": case "invitationClose":{
     // A signed session owner retains the binder and closes it when consent ends.
     // Neither shell JSON nor a model tool can manufacture the owner's live binder.
     int uid=Binder.getCallingUid();
     IBinder grant=extras==null?null:extras.getBinder("grant");
     long identity=Binder.clearCallingIdentity();
     try{
      synchronized(s){
       r=s.sessions.call(uid,grant,method,p);
       s.invitationStatus();
      }
     }finally{Binder.restoreCallingIdentity(identity);}
     break;
    }
    case "invitationModel": case "invitationInput": case "invitationResult":{
     if(!broker)throw new SecurityException("Only the Broker can process a pending invitation");
     long identity=Binder.clearCallingIdentity();
     try{
      String token=p.getString("token");
      if(method.equals("invitationModel"))r=s.invitations.prepare(token);
      else if(method.equals("invitationInput"))r=s.invitations.input(token,p.getString("model"),p.optString("routeVersion",null));
      else{s.invitations.complete(token,p.getJSONObject("result"));r=new JSONObject();}
     }finally{Binder.restoreCallingIdentity(identity);}
     break;
    }
    case "explicitList":r=s.agentQuery(method,p);break;
    case "search":case "get":case "board":case "profile":case "agenda":case "nudges":
     r=root?s.agentQuery(method,p):s.query(method,p,!own);break;
    default:
     if(!own&&!root)throw new SecurityException("Memory management is limited to this app");
     switch(method){
      case "batch":if(!root)throw new SecurityException("Only the runtime may read reserved analysis batches");r=s.batchEvidence(p.getString("token"),p.getLong("generation"),p.getString("model"));break;
      case "evidence":if(!root)throw new SecurityException("Only the runtime may read current captured evidence");r=s.read(p.getString("id"),false);break;
      case "configure":if(p.has("testNow")&&!root)throw new SecurityException("Test time is available only for development diagnostics");r=s.configure(p);break;
      case "systemChanged":if(!root)throw new SecurityException("Only system AI may notify configuration changes");s.systemChanged();r=s.config();break;
      case "buildProfile":if(!BuildFlags.DEBUG||!root)throw new SecurityException("Available only in debug builds");r=new JSONObject().put("started",Organizer.startProfile(getContext(),p.optLong("now",0)));break;
      case "proactive":{   // Replay evaluation: evaluate a bedtime brief or message trigger at a given time, optionally calling the model; debug builds and root only.
       if(!BuildFlags.DEBUG||!root)throw new SecurityException("Available only in debug builds");long at=p.optLong("now",s.now());
       r=p.optString("kind").equals("evening")?Proactive.evening(s,at,p.optBoolean("run",false)):Proactive.message(s,p.optString("title",""),p.getString("text"),at,p.optBoolean("run",false));
       JSONObject output = r.optJSONObject("result");
       boolean brief = output != null && output.optBoolean("say");
       boolean speak = output != null && output.optBoolean("speak") && !output.optString("text").isBlank();
       if (!brief && !speak) break;
       String title = brief ? output.optString("title") : p.optString("title");
       String text = p.optString("text"), pkg = p.optString("package");
       boolean conflict = r.optBoolean("conflict"), request = r.optBoolean("request");
       if (p.optBoolean("deliver") && (r.optJSONObject("check") == null || !r.getJSONObject("check").optBoolean("mistake"))) {
           String body = brief ? String.join("\n", Proactive.strings(output.optJSONArray("items"))) : output.getString("text");
           ProactiveNotice.deliver(getContext(), s, brief ? "evening" : "message", title, body,
                   r.optString("anchor"), r.optString("input"), at, new JSONObject()
                           .put("message", text).put("conflict", conflict).put("request", request).put("package", pkg),
                   OutgoingGate.reminder(s, brief ? "evening" : "message", null));
       }
       if (p.optBoolean("card")) {
           r.put("card", brief
                   ? FeedCards.evening(getContext(), FeedCards.Design.of(s), "memory.brief.preview", title, Proactive.strings(output.optJSONArray("items")), at)
                   : FeedCards.message(getContext(), FeedCards.Design.of(s), "memory.nudge.preview", title, text, output.getString("text"),
                           FeedCards.MessageKind.of(conflict, request), pkg, at));
       }
       break;}
      case "deliverNudge":{   // Debug: publish supplied reminder content through the real notification/Home paths without a model call, for end-to-end card checks.
       if(!BuildFlags.DEBUG||!root)throw new SecurityException("Available only in debug builds");long at=p.optLong("now",s.now());String kind=p.optString("kind").equals("evening")?"evening":"message";
       String title = p.optString("title"), text = p.optString("text");
       boolean evening = kind.equals("evening");
       JSONObject extra = new JSONObject().put("message", text).put("conflict", p.optBoolean("conflict"))
               .put("request", !evening && Proactive.request(s.intents, title, text)).put("package", p.optString("package"));
       String body = evening ? String.join("\n", Proactive.strings(p.optJSONArray("items"))) : p.getString("say");
       long id = ProactiveNotice.deliver(getContext(), s, kind, title, body, "", "", at, extra,
               OutgoingGate.reminder(s, kind, null));
       r=new JSONObject().put("id",id).put("nudge",s.nudge(id));break;}
      case "benchSearch":{   // Debug: read-only timing of each search stage (median ms); changes no data; the first call includes the cold start.
       if(!BuildFlags.DEBUG||!root)throw new SecurityException("Available only in debug builds");JSONArray qs=p.optJSONArray("queries");int reps=Math.max(1,Math.min(20,p.optInt("repeat",5))),lim=Math.max(1,Math.min(50,p.optInt("limit",10)));
       String[] names={"keyword","waitVectors","nodes","nodeKeyword","nodeVectors","fuseHop","items","total","queryVector","evidenceVectors"};
       JSONArray per=new JSONArray();long[] first=new long[10];boolean cold=true;
       for(int i=0;qs!=null&&i<qs.length();i++){String q=qs.getString(i);long[][] all=new long[reps][];int hits=0;
        for(int j=0;j<reps;j++){long[] t=new long[10];hits=s.search(q,lim,t).length();all[j]=t;if(cold){first=t.clone();cold=false;}}
        JSONObject m=new JSONObject().put("query",q).put("hits",hits);for(int k=0;k<10;k++){long[] x=new long[reps];for(int j=0;j<reps;j++)x[j]=all[j][k];java.util.Arrays.sort(x);m.put(names[k],x[reps/2]/1e6);}per.put(m);}
       JSONObject f=new JSONObject();for(int k=0;k<10;k++)f.put(names[k],first[k]/1e6);
       r=new JSONObject().put("medianMs",per).put("firstCallMs",f).put("vectors",Recall.vecCount).put("nodes",Recall.nodeVers==null?0:Recall.nodeVers.size());break;}
      case "feedTidy":{   // Debug: run nightly cleanup immediately on the Home-card thread: read reactions and retract expired/deleted cards; withdraw retracts all.
       if(!BuildFlags.DEBUG||!root)throw new SecurityException("Available only in debug builds");long at=p.optLong("now",s.now());boolean all=p.optBoolean("withdraw");
       JSONObject out=ProactiveNotice.FEED.submit(()->{JSONObject o=new JSONObject();if(all)o.put("withdrawn",ProactiveNotice.withdraw(getContext(),s));else o.put("read",ProactiveNotice.readBack(getContext(),s,at)).put("swept",ProactiveNotice.sweep(getContext(),s,at));return o.put("feedExpiring",ProactiveNotice.expiringCards(s));}).get(150,java.util.concurrent.TimeUnit.SECONDS);
       r=out;break;}
      case "feedPreview":{   // Debug: construct a Home card from supplied reminder content, without publication, to compare Home validation.
       if(!BuildFlags.DEBUG||!root)throw new SecurityException("Available only in debug builds");long at=p.optLong("now",s.now());boolean evening=p.optString("kind").equals("evening");
       String title = p.optString("title"), text = p.optString("text"), pkg = p.optString("package");
       FeedCards.MessageKind kind = FeedCards.MessageKind.of(p.optBoolean("conflict"),
               !evening && Proactive.request(s.intents, title, text));
       FeedCards.Design design = FeedCards.Design.of(s);
       r = new JSONObject().put("card", evening
               ? FeedCards.evening(getContext(), design, p.optString("id", "memory.brief.preview"), title,
                       Proactive.strings(p.optJSONArray("items")), at)
               : FeedCards.message(getContext(), design, p.optString("id", "memory.nudge.preview"), title,
                       text, p.getString("say"), kind, pkg, at));
       break;}
      case "proactiveReplay":{   // Replay evaluation: process each record chronologically as "Just received" through local trigger checks, without models, writing lines to an app-private file.
       if(!BuildFlags.DEBUG||!root)throw new SecurityException("Available only in debug builds");
       java.io.File f=new java.io.File(getContext().getFilesDir(),"proactive-replay.jsonl");if(p.optInt("offset")==0)f.delete();int n=0,w=0;
       try(java.io.Writer out=new java.io.OutputStreamWriter(new java.io.FileOutputStream(f,true),java.nio.charset.StandardCharsets.UTF_8);android.database.Cursor c=s.getReadableDatabase().rawQuery("SELECT rowid,first_seen,page,title,fresh,body FROM memories ORDER BY first_seen LIMIT ? OFFSET ?",new String[]{""+p.optInt("limit",200),""+p.optInt("offset")})){
        while(c.moveToNext()){String text=c.getString(2).equals("notification")?c.getString(5):c.getString(4);if(text==null||text.trim().length()<6)continue;
         JSONObject x=Proactive.message(s,c.getString(3),text.length()>400?text.substring(0,400):text,c.getLong(1),false);n++;if(x.optBoolean("wake"))w++;
         out.write(x.put("row",c.getLong(0)).put("at",c.getLong(1)).put("title",c.getString(3)).put("text",text.length()>400?text.substring(0,400):text).toString());out.write("\n");}
       }
       r=new JSONObject().put("checked",n).put("woke",w);break;}
      case "memoryCitation":
       if(!root)throw new SecurityException("Only the Broker can resolve reply references");
       r=s.citation(p);break;
      case "manageExplicit":
       if(!root)throw new SecurityException("Only TaskBroker may confirm changes from a conversation");
       r=s.explicitAction(method,p,false);break;
      case "libraryConfirmed":
       if(!root)throw new SecurityException("Only TaskBroker may pass on a confirmed grant");
       r=new LibraryControls(s).confirmed(p.getString("method"),p.getJSONObject("arguments"));break;
      case "remember":{
       if(!root)throw new SecurityException("Only TaskBroker may bind a saved chat turn");
       r=s.explicitAction(method,p,false);
       int label=r.getBoolean("allowUse")?R.string.explicit_saved_shared:R.string.explicit_saved_private;
       new Handler(Looper.getMainLooper()).post(()->android.widget.Toast.makeText(getContext(),label,android.widget.Toast.LENGTH_SHORT).show());
       break;
      }
      case "chat":if(!root)throw new SecurityException("Only TaskBroker may record Taku conversations");r=s.chat(p);break;
      case "nudge":if(!root)throw new SecurityException("Only TaskBroker may read reminders");r=s.nudge(p.getLong("id"));break;
      case "nudgeTask":if(!root)throw new SecurityException("Only TaskBroker may record reminder tasks");s.nudgeTask(p.getLong("id"),p.getString("taskId"));ProactiveNotice.handedOff(getContext(),s,p.getLong("id"));r=new JSONObject();break;
      case "maintain":if(p.has("now")&&(!BuildFlags.DEBUG||!root))throw new SecurityException("A specified organization time is available only in debug builds");r=new JSONObject().put("started",Organizer.start(getContext(),p.optLong("now",0),BuildFlags.DEBUG&&root&&p.optBoolean("graphOnly")));break;
      case "clearDerived":s.clearDerived();r=new JSONObject().put("cleared",true);break;
      case "deleteBoardItem":s.deleteBoardItem(p.getString("part"),p.getString("name"),p.has("state")?p.getString("state"):null);r=new JSONObject();break;
      case "deleteProfileItem":s.deleteProfileItem(p.getString("kind"),p.getString("item"),p.optString("note",""));r=new JSONObject();break;
      case "genInput":if(!root)throw new SecurityException("Only the runtime may read organization batches");r=s.jobInput(p.getString("token"));break;
      case "genResult":if(!root)throw new SecurityException("Only the runtime may return organization results");s.jobResult(p.getString("token"),p.getJSONObject("result"));r=new JSONObject();break;
      case "update":r=s.update(p.getString("id"),p.getInt("revision"),p.getString("title"),p.getString("body"));break;
      case "forget":s.forget(p.getString("id"));r=new JSONObject().put("forgotten",true);break;
      case "reserve":if(!root)throw new SecurityException("Only TaskBroker may reserve tasks");r=s.reserve(p.getString("id"),p.getInt("revision"),p.getString("taskId"));break;
      case "task":if(!root)throw new SecurityException("Only TaskBroker may update execution receipts");s.task(p.getString("id"),p.getString("taskId"),p.getString("state"));r=new JSONObject();break;
      default:throw new IllegalArgumentException("Unknown memory method");
     }
   }
   if(!LibraryAccess.readable(getContext()))throw new IllegalStateException(LibraryAccess.LOCKED);   // Locked while this was being read.
   return answer(r);
  }catch(Exception e){if(LibraryAccess.refused(e))return MemoryOpenAccessProvider.locked();Bundle b=new Bundle();try{b.putString("result",new JSONObject().put("ok",false).put("message",e instanceof SecurityException?"Memory access is not authorized":LibraryAccess.reason(e)).toString());}catch(Exception impossible){throw new IllegalStateException(impossible);}return b;}
 }
 static Bundle answer(JSONObject result)throws JSONException{Bundle b=new Bundle();b.putString("result",new JSONObject().put("ok",true).put("result",result).toString());return b;}
 public Cursor query(Uri u,String[] a,String b,String[] c,String d){throw new UnsupportedOperationException("Use versioned calls");}
 public String getType(Uri u){return "application/vnd.taku.memory+json";}
 public Uri insert(Uri u,ContentValues v){throw new UnsupportedOperationException();}
 public int delete(Uri u,String w,String[] a){throw new UnsupportedOperationException();}
 public int update(Uri u,ContentValues v,String w,String[] a){throw new UnsupportedOperationException();}
}
