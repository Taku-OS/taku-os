package org.agentos.memory;

import android.content.*;
import android.database.Cursor;
import android.database.ContentObserver;
import android.database.sqlite.*;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import org.agentos.notebook.LibraryAccess;
import org.agentos.notebook.LibraryCipher;
import org.agentos.notebook.NotebookStore;
import org.agentos.notebook.SealedTables;
import org.agentos.notebook.SensitiveText;
import org.json.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * App-private page and notification memories. 0.4: stored DeltaKV-style (references to held lines plus the new
 * residual lines), never evicted by default, with on-device vectors, a versioned memory graph and a "current
 * work" board. Captured evidence and user corrections remain distinguishable; user deletion removes content.
 */
final class MemoryStore extends SQLiteOpenHelper {
 static final Uri URI=Uri.parse("content://org.agentos.memory");
 static MemoryStore instance;
 static synchronized MemoryStore get(Context c){if(instance==null){instance=new MemoryStore(c.getApplicationContext());MemoryStore store=instance;LibraryAccess.onLock(store.context,store::forgetDecrypted);LibraryAccess.whenReadable(store.context,()->{store.startSystemSettings();store.decisions.start();});}return instance;}
 private MemoryValidity validity;
 synchronized MemoryValidity validity(long now) throws Exception {
    if (validity == null || !validity.covers(now)) validity = new MemoryValidity(getReadableDatabase(), now);
    return validity;
 }
 synchronized void invalidateGraph() { validity = null; Recall.invalidateNodes(); }
 final ForgetPolicy forgotten = new ForgetPolicy(this);
 final PersonalCard card = new PersonalCard(this);
 final MemoryIntents intents;
 final ImmediateRecall immediate;
 final ExplicitMemory explicit = new ExplicitMemory(this);
 final ScheduleDecisions decisions=new ScheduleDecisions(this);
 final InvitationSessions sessions=new InvitationSessions(this);
 final PersonalDecisions personal;
 final SourceDecisions sources;
 final InvitationConflicts invitations = new InvitationConflicts(this);
 final ConflictCards conflictCards=new ConflictCards(this);
 synchronized JSONObject invitationStatus() throws Exception {
    return invitations.read(now());
 }
 final Context context; final SharedPreferences prefs; final Runnable notification;
 final java.util.concurrent.ExecutorService systemSettingsWorker=java.util.concurrent.Executors.newSingleThreadExecutor(r->{Thread t=new Thread(r,"memory-system-settings");t.setDaemon(true);return t;});
 ContentObserver systemSettingsObserver;
 // One key per Android user and process, so the fingerprint helpers below can stay static.
 private static volatile LibraryCipher cipher;
 private final SealedTables sealed;
 MemoryStore(Context c){this(c,()->c.getContentResolver().notifyChange(URI,null));}
 MemoryStore(Context c, Runnable notification) {
    super(c, MemorySchema.FILE, null, MemorySchema.VERSION, SealedTables::keepDamaged);
    context = c;
    cipher = LibraryCipher.get(c);
    sealed = MemorySchema.sealed(cipher);
    this.notification = notification;
    immediate = new ImmediateRecall(this);
    intents = new MemoryIntents(c.getResources().openRawResource(R.raw.memory_intents), text -> {
        Embedder encoder = Recall.embedder(context);
        return encoder == null ? null : encoder.encode(text);
    });
    prefs = c.getSharedPreferences("memory", 0);
    personal = new PersonalDecisions(this);
    sources = new SourceDecisions(this,new SourceRuntime.AndroidPort(c));
    setWriteAheadLoggingEnabled(true);
 }
 /** Screen off: everything decrypted for speed goes. Waits for a running read on its own thread, never on the main one. */
 private void forgetDecrypted(){
  new Thread(()->LibraryAccess.attempt(context,()->{
   synchronized(this){
    recentPages.clear();pairCache.clear();reminders.lines=null;invalidateGraph();
   }
   Recall.resetVectors();Recall.clearProfileCache();
   conflictCards.changed();   // Home reads again and finds the phone locked.
  }),"memory-lock").start();
 }
 void startSystemSettings(){observeSystemSettings();systemChanged();}
 void observeSystemSettings(){
  if(systemSettingsObserver!=null)return;
  systemSettingsObserver=new ContentObserver(new Handler(Looper.getMainLooper())){
   @Override public void onChange(boolean selfChange){onChange(selfChange,null);}
   @Override public void onChange(boolean selfChange,Uri uri){
    // Some providers send only the parent URI; in that case conservatively invalidate.
    String key=uri==null?null:uri.getLastPathSegment();
    if(uri!=null&&!uri.equals(Settings.Global.CONTENT_URI)&&key!=null&&!key.startsWith("taku_"))return;
    LibraryAccess.whenReadable(context,()->background(this::settingsChanged));
   }
   private void settingsChanged(){systemChanged();}
  };
  context.getContentResolver().registerContentObserver(Settings.Global.CONTENT_URI,true,systemSettingsObserver);
 }
 boolean followsSystem(){return prefs.getBoolean("followSystem",prefs.getString("model","").isEmpty());}
 String effectiveModel(){return followsSystem()?prefs.getString("systemModel",""):prefs.getString("model","");}
 synchronized void syncSystemModel(JSONObject value)throws Exception{
  if(!followsSystem())return;String model=value.getString("id");long revision=value.getLong("revision");
  if(model.equals(prefs.getString("systemModel",""))&&revision==prefs.getLong("systemRevision",-1))return;
  prefs.edit().putString("systemModel",model).putLong("systemRevision",revision).putLong("analysisGeneration",prefs.getLong("analysisGeneration",0)+1).commit();
  getWritableDatabase().execSQL("UPDATE analysis_queue SET lease='',lease_until=0");changed();requestAnalysis();
 }
 synchronized void systemChanged(){prefs.edit().remove("systemModel").putLong("systemRevision",-1).putLong("analysisGeneration",prefs.getLong("analysisGeneration",0)+1).commit();getWritableDatabase().execSQL("UPDATE analysis_queue SET lease='',lease_until=0");changed();requestAnalysis();}
 // MemorySchema has already replaced anything older than the current version by the time the helper opens the file.
 @Override public void onConfigure(SQLiteDatabase db){sealed.register(db);}
 @Override public void onCreate(SQLiteDatabase db){throw new IllegalStateException("MEMORY_LIBRARY_NOT_PREPARED");}
 @Override public void onUpgrade(SQLiteDatabase db,int old,int next){throw new IllegalStateException("MEMORY_LIBRARY_NOT_PREPARED");}
 private boolean prepared;
 private synchronized void prepare(){
  LibraryAccess.require(context);
  if(prepared)return;
  FirstSetup.recognize(prefs,context.getDatabasePath(MemorySchema.FILE));
  // A failed upgrade leaves the old library as it was. Callers get one stable answer and the next call tries again.
  try{MemorySchema.prepare(context,sealed,cipher,prefs);}
  catch(java.io.IOException|RuntimeException failure){
   String code=LibraryAccess.code(failure);
   throw new IllegalStateException(code.equals(LibraryAccess.LOCKED)||code.matches("(LIBRARY|MEMORY)_[A-Z_]+")?code:"MEMORY_LIBRARY_UNAVAILABLE",failure);
  }
  prepared=true;
 }
 @Override public synchronized SQLiteDatabase getWritableDatabase(){prepare();finishWithdrawal();return super.getWritableDatabase();}
 @Override public synchronized SQLiteDatabase getReadableDatabase(){prepare();finishWithdrawal();return super.getReadableDatabase();}
 synchronized JSONObject config()throws Exception{
  JSONArray sources=new JSONArray();for(String s:new TreeSet<>(prefs.getStringSet("sources",Set.of())))sources.put(s);
  JSONObject result=new JSONObject();
  for(String key:SaveApp.keys())result.put(key,prefs.getBoolean(key,false));
  return result.put("neverObserved",new JSONArray(new TreeSet<>(NEVER_OBSERVED))).put("languages",new JSONArray(new TreeSet<>(Lang.SUPPORTED))).put("vectorModel",Embedder.MODEL_ID).put("enabled",prefs.getBoolean("enabled",false)).put("takuChats",prefs.getBoolean("takuChats",false)).put("analysisEnabled",prefs.getBoolean("analysisEnabled",false)).put("analysisGeneration",prefs.getLong("analysisGeneration",0)).put("queryEnabled",prefs.getBoolean("queryEnabled",false)).put("proactive",prefs.getBoolean("proactive",true)).put("nudges",prefs.getBoolean("nudges",false)).put("invitationCards",conflictCards.enabled()).put("feedCards",prefs.getBoolean("feedCards",false)).put("feedDescribe",prefs.getBoolean("feedDescribe",false)).put("model",effectiveModel()).put("modelOverride",prefs.getString("model","")).put("followsSystem",followsSystem()).put("sources",sources).put("generation",prefs.getLong("generation",0)).put("retentionDays",prefs.getInt("retentionDays",0)).put("userName",userName()).put("autoOrganize",prefs.getBoolean("autoOrganize",true)).put("organizeModel",organizeModel()).put("agentBoard",prefs.getBoolean("agentBoard",true)).put("agentProfile",prefs.getBoolean("agentProfile",true)).put("debugHooks",BuildFlags.DEBUG).put("testNow",BuildFlags.DEBUG?prefs.getLong("testNow",0):0);
 }
 /** Only the first-party reader can use per-entry grants. An allow decision never
  * changes queryEnabled or expands access to old captures, profiles, or graphs. */
 synchronized JSONObject agentQuery(String method, JSONObject p) throws Exception {
    return withCurrentSources(() -> agentAnswer(method, p));
 }
 private static final int SOURCE_ATTEMPTS = 3;
 /**
  * Every reading that may quote a saved item. Deleting one never waits for this store, so an answer made while the saved
  * library changed is read again. {@code work} settles the excerpts with their sources itself, before it reads them.
  */
 private <T> T withCurrentSources(Work<T> work) throws Exception {
    return withCurrentGrants(() -> {
        for (int attempt = 0; attempt < SOURCE_ATTEMPTS; attempt++) {
            long catalog = NotebookStore.generation();
            T result = work.run();
            if (catalog == NotebookStore.generation()) return result;
        }
        throw new IllegalStateException("MEMORY_SOURCES_CHANGING");
    });
 }

 private JSONObject agentAnswer(String method, JSONObject p) throws Exception {
    JSONObject result = agentResult(method, p);
    if (!explicit.notesAvailable()) result.put("noteEvidenceAvailable", false);
    // Mark only first-party tool results, under the same lock as the read.
    if (method.equals("get")) immediate.markCitationEligibility(result);
    if (method.equals("search")) {
        JSONArray items = result.getJSONArray("items");
        for (int i = 0; i < items.length(); i++) immediate.markCitationEligibility(items.getJSONObject(i));
    }
    return result;
 }

 private JSONObject agentResult(String method, JSONObject p) throws Exception {
    if (method.equals("context")) {
        prune();
        return immediate.context(RecallRequest.read(p));
    }
    pruneSoon();
    if (method.equals("get") && p.optString("id").startsWith("m-")) {
        JSONObject entry = explicit.get(p.getString("id"), false, true);
        if (!historical(p) && ScheduleMemory.ended(entry))
            throw new IllegalArgumentException(context.getString(R.string.error_memory_not_found));
        return entry;
    }
    if (method.equals("explicitList")) {
        int limit = Math.max(1, Math.min(50, p.optInt("limit", 20)));
        return new JSONObject().put("items", explicit.list(false, p.optString("query"), scope(p),
                limit, Math.max(0, p.optInt("offset")))).put("revokedAt", revokedAt());
    }
    if (method.equals("search") && explicit.shared()) {
        int limit = Math.max(1, Math.min(50, p.optInt("limit", 10)));
        String text = p.optString("query");
        if (text.length() > 500) throw new IllegalArgumentException(context.getString(R.string.error_query_too_long));
        Recall.Scope window = scope(p);
        JSONArray items = immediate.search(text, window, limit);
        if (granted("queryEnabled") && items.length() < limit) {
            JSONArray history = search(text, limit - items.length(), window, null);
            for (int i = 0; i < history.length(); i++) items.put(history.get(i));
        }
        return new JSONObject().put("items", items).put("revokedAt", revokedAt());
    }
    return query(method, p, true);
 }

 /** Check the original grant and revision under the same lock as any requested correction. */
 synchronized JSONObject citation(JSONObject input) throws Exception {
    Work<JSONObject> settled = () -> {
        prune();
        return immediate.citation(input);
    };
    return switch (input.getString("action")) {
        case "checkMany", "check", "read" -> withCurrentSources(settled);
        // A correction answers with its state only and must not run twice.
        default -> settled.run();
    };
 }

 synchronized JSONArray explicitPage(int limit) throws Exception {
    prune();
    return explicit.list(true, "", Recall.Scope.AUTO, limit, 0);
 }

 synchronized JSONObject explicitAction(String method, JSONObject p, boolean local) throws Exception {
    prune();
    return switch (method) {
        case "explicitRevokeAll" -> new JSONObject().put("revoked", explicit.revokeAll());
        case "remember" -> explicit.fromTurn(p);
        case "agentSave" -> explicit.agent(p);
        case "explicitSave" -> {
            // Trusted management callers may save privately. A new grant requires
            // the local editor or the separate Broker-confirmed conversation path.
            boolean allow = p.optBoolean("allowUse", local);
            if (allow && !local) throw new SecurityException("MEMORY_USER_CONFIRMATION_REQUIRED");
            yield explicit.manual(p.getString("operationId"), p.getString("text"), allow,
                    p.has("schedule")?ScheduleMemory.Slot.parse(p.getJSONObject("schedule")):null,
                    explicit.details(p,new JSONObject()));
        }
        case "manageExplicit" -> explicit.manageTurn(p);
        case "explicitManage" -> {
            if(p.has("schedule") && "edit".equals(p.getString("action"))){
                if(!local)throw new SecurityException("MEMORY_USER_CONFIRMATION_REQUIRED");
                yield explicit.manage(p,true,ScheduleMemory.Slot.parse(p.getJSONObject("schedule")));
            }
            yield explicit.manage(p,local);
        }
        default -> throw new IllegalArgumentException("Unknown memory action");
    };
 }

 /** Content reads share the same live switch across the signed and open Android APIs. */
 static final Set<String> QUERY_METHODS=Set.of("search","get","board","profile","agenda","nudges","graph","browse");
 /** @param agent false only for the phone's own pages. The caller's identity decides it, never anything in the request. */
 synchronized JSONObject query(String method,JSONObject p,boolean agent)throws Exception{
  return agent?withGrant("queryEnabled",()->read(method,p,true)):read(method,p,false);
 }
 private JSONObject read(String method,JSONObject p,boolean agent)throws Exception{
  switch(method){
   case "search":return new JSONObject().put("items",search(p.optString("query"),p.optInt("limit",10),scope(p),null));
   case "get":return readAny(p.getString("id"),p.optBoolean("history",false),historical(p));
   case "board":return (agent?agentBoardView():boardView()).put("revokedAt",revokedAt());
   case "profile":return (agent?agentProfileFor(p.optString("text","")):profileView()).put("revokedAt",revokedAt());
   case "agenda":return new JSONObject().put("items",Recall.agenda(this,Math.max(0,Math.min(14,p.optInt("days",3))),Math.max(1,Math.min(20,p.optInt("limit",15)))));
   case "nudges":return new JSONObject().put("items",nudges(now()-Math.max(1,Math.min(7,p.optInt("days",7)))*86400000L,Math.max(1,Math.min(30,p.optInt("limit",30)))));
   case "browse":return browse(p.optString("query"),p.optString("category"),p.optString("source"),p.optInt("limit",100),p.optInt("offset",0),false);
   case "graph":{
    JSONArray items=new JSONArray();int limit=Math.max(1,Math.min(100,p.optInt("limit",100))),offset=Math.max(0,p.optInt("offset",0));
    int visible=0;
    try(Cursor c=getReadableDatabase().rawQuery("SELECT nid,data,MAX(ver) FROM nodes WHERE t<=? GROUP BY nid ORDER BY nid",
            new String[]{Long.toString(now())})){
     while(items.length()<limit && c.moveToNext()){
      if(new JSONObject(c.getString(1)).optBoolean("hidden") || visible++ < offset)continue;
      items.put(readNode(c.getString(0)));
     }
    }
    return new JSONObject().put("items",items).put("offset",offset);
   }
   default:throw new IllegalArgumentException("Unknown memory query: "+method);
  }
 }
 // Live prompts never survive a process restart. Dropping a source token
 // makes revocation permanent even if the user immediately grants access again.
 private final Map<String,Object> reminderGrants=new HashMap<>();
 synchronized Object reminderGrant(String source){
  return reminderGrants.computeIfAbsent(source,key->new Object());
 }
 synchronized boolean currentReminderGrant(String source,Object grant){
  return grant!=null && reminderGrants.get(source)==grant;
 }
 private static final String WITHDRAWN="withdrawn",REVOKE_ENTRIES="explicitRevokeAll",CLEAR_HOME="clearHome";
 private static final List<String> SWITCHES=java.util.stream.Stream.concat(java.util.stream.Stream.of("enabled","takuChats","analysisEnabled","queryEnabled","proactive","nudges","feedCards","feedDescribe","agentBoard","agentProfile"),SaveApp.keys().stream()).toList();
 private static final Set<String> ON_BY_DEFAULT=Set.of("proactive","agentBoard","agentProfile");
 // Guards every change of a switch. Held only to write settings, so switching off on a locked phone waits for no reader.
 private final Object grantLock=new Object();
 private volatile long grants;
 void grantsChanged(){synchronized(grantLock){grants++;}}
 private boolean on(String key){return prefs.getBoolean(key,ON_BY_DEFAULT.contains(key));}
 @FunctionalInterface interface Work<T>{T run()throws Exception;}
 /** Whether a switch is on, asked only once everything switched off while the phone was locked has taken effect. */
 boolean granted(String key){
  if(prefs.contains(WITHDRAWN))getWritableDatabase();
  return on(key);
 }
 /** Every reading for the Agent. What was read under a permission that has since been withdrawn is never returned. */
 <T> T withCurrentGrants(Work<T> work)throws Exception{
  if(prefs.contains(WITHDRAWN))getWritableDatabase();
  long before=grants;
  T result=work.run();
  LibraryAccess.require(context);
  if(before!=grants)throw new SecurityException("MEMORY_GRANT_CHANGED");
  return result;
 }
 <T> T withGrant(String key,Work<T> work)throws Exception{
  return withCurrentGrants(()->{
   if(!on(key))throw new SecurityException("Agent memory queries are disabled");
   return work.run();
  });
 }
 /** What a locked phone may still change: these switches, and only off. Anything else would wait for the library forever. */
 static boolean switchesOff(JSONObject p){
  for(Iterator<String> keys=p.keys();keys.hasNext();){
   String key=keys.next();
   if(!SWITCHES.contains(key)||!Boolean.FALSE.equals(p.opt(key)))return false;
  }
  return p.length()>0;
 }
 /**
  * Switching things off on a locked phone. The switches change now. What needs the library is written down first, so it
  * survives the process, and is finished before the library answers anything else (finishWithdrawal).
  */
 JSONObject withdraw(JSONObject off)throws Exception{return withdraw(off,false);}
 JSONObject withdrawEntries()throws Exception{return withdraw(new JSONObject(),true);}
 private JSONObject withdraw(JSONObject off,boolean entries)throws Exception{
  if(!entries&&!switchesOff(off))throw new IllegalArgumentException("INVALID_ARGUMENT");
  synchronized(grantLock){
   JSONObject waiting=new JSONObject(prefs.getString(WITHDRAWN,"{}"));
   for(Iterator<String> keys=off.keys();keys.hasNext();)waiting.put(keys.next(),false);
   if(entries)waiting.put(REVOKE_ENTRIES,true);
   SharedPreferences.Editor e=prefs.edit();
   boolean home=feedOn();
   for(String key:SWITCHES)if(off.has(key)){e.putBoolean(key,false);home&=!key.equals("nudges")&&!key.equals("feedCards");}
   if(feedOn()&&!home)waiting.put(CLEAR_HOME,true);
   if(!e.putString(WITHDRAWN,waiting.toString()).putLong("generation",prefs.getLong("generation",0)+1).commit())throw new IllegalStateException("SETTINGS_NOT_SAVED");
   grants++;
  }
  if(off.has("enabled")||off.has("takuChats"))tellBroker();
  LibraryAccess.whenReadable(context,this::getWritableDatabase);
  return new JSONObject().put("withdrawn",true);
 }
 private boolean withdrawing;   // The steps below use the library themselves.
 private void finishWithdrawal(){
  String written=prefs.getString(WITHDRAWN,null);
  if(written==null||withdrawing)return;
  withdrawing=true;
  try{
   JSONObject off=new JSONObject(written);
   boolean home=off.remove(CLEAR_HOME)!=null,entries=off.remove(REVOKE_ENTRIES)!=null||off.has("queryEnabled");
   SQLiteDatabase d=super.getWritableDatabase();
   boolean nested=d.inTransaction();
   d.beginTransaction();
   try{
    if(entries)explicit.revokeAll();
    markRevoked();
    d.setTransactionSuccessful();
   }finally{d.endTransaction();}
   // The caller's own transaction may still be rolled back, and this with it. Then the next call does it again.
   if(nested)return;
   // Until this succeeds the record stays and the library answers nothing.
   try{if(off.length()>0)configure(off);}
   catch(Exception failure){throw new IllegalStateException("MEMORY_WITHDRAWAL_FAILED",failure);}
   if(home)ProactiveNotice.withdrawLater(context,this);
   synchronized(grantLock){if(written.equals(prefs.getString(WITHDRAWN,null))&&!prefs.edit().remove(WITHDRAWN).commit())throw new IllegalStateException("SETTINGS_NOT_SAVED");}
  }catch(JSONException damaged){throw new IllegalStateException("MEMORY_WITHDRAWAL_DAMAGED",damaged);}
  finally{withdrawing=false;}
 }
 /** Refuses what {@link #configure} would refuse for its values, and writes nothing. */
 synchronized void validate(JSONObject input)throws Exception{
  for(String key:SWITCHES)if(input.has(key))input.getBoolean(key);
  if(input.has("invitationCards") && input.getBoolean("invitationCards")!=conflictCards.enabled() && personal.managed())throw new IllegalStateException("USE_DECISION_POLICY");
  if(input.has("model") && input.getString("model").length()>512)throw new IllegalArgumentException(context.getString(R.string.error_model_id_too_long));
  if(input.has("followSystem"))input.getBoolean("followSystem");
  if(input.has("sources")){
   JSONArray sources=input.getJSONArray("sources");
   if(sources.length()>200)throw new IllegalArgumentException(context.getString(R.string.error_too_many_sources));
   for(int i=0;i<sources.length();i++)
    if(!sources.getString(i).matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+"))throw new IllegalArgumentException(context.getString(R.string.error_invalid_source));
  }
  if(input.has("retentionDays")){int days=input.getInt("retentionDays");if(days<0||days>30)throw new IllegalArgumentException(context.getString(R.string.error_invalid_retention));}
  if(input.has("userName")){String name=input.getString("userName").trim();if(name.isEmpty()||name.length()>20)throw new IllegalArgumentException(context.getString(R.string.error_invalid_user_name));}
  if(input.has("autoOrganize"))input.getBoolean("autoOrganize");
  if(input.has("organizeModel") && !input.getString("organizeModel").matches("[A-Za-z0-9._-]{0,64}"))throw new IllegalArgumentException(context.getString(R.string.error_model_id_too_long));
  if((input.has("agendaFields")||input.has("testNow")) && !BuildFlags.DEBUG)throw new SecurityException(context.getString(R.string.error_debug_only));
  if(input.has("agendaFields"))input.getBoolean("agendaFields");
  if(input.has("testNow") && input.getLong("testNow")<0)throw new IllegalArgumentException(context.getString(R.string.error_invalid_test_time));
 }
 synchronized JSONObject configure(JSONObject input)throws Exception{
  validate(input);
  // Settled first, or an older withdrawal would undo what is switched on now.
  if(!withdrawing&&prefs.contains(WITHDRAWN))getWritableDatabase();
  SharedPreferences.Editor e=prefs.edit();boolean feedWas=feedOn(),chatsWere=chatsOn();lastPrune=0;   // Retention may have changed: prune before the next search.
  for(String key:SWITCHES)if(input.has(key))e.putBoolean(key,input.getBoolean(key));
  boolean cardChange=input.has("invitationCards") && input.getBoolean("invitationCards")!=conflictCards.enabled();
  if(cardChange)e.putLong("personalRevision",personal.revision()+1).putBoolean("invitationCards",input.getBoolean("invitationCards"))
      .putLong("invitationCardGeneration",prefs.getLong("invitationCardGeneration",0)+1);
  boolean designChange=input.has("feedDescribe") && input.getBoolean("feedDescribe")!=prefs.getBoolean("feedDescribe",false);
  if(designChange)e.putLong("feedDescribeGeneration",prefs.getLong("feedDescribeGeneration",0)+1);
  if(input.has("model")){String m=input.getString("model");e.putString("model",m);if(!input.has("followSystem"))e.putBoolean("followSystem",m.isEmpty());}
  if(input.has("followSystem"))e.putBoolean("followSystem",input.getBoolean("followSystem"));
  if(input.has("sources")){JSONArray a=input.getJSONArray("sources");Set<String> p=new HashSet<>();for(int i=0;i<a.length();i++)p.add(a.getString(i));e.putStringSet("sources",p);}
  if(input.has("retentionDays"))e.putInt("retentionDays",input.getInt("retentionDays"));
  if(input.has("autoOrganize"))e.putBoolean("autoOrganize",input.getBoolean("autoOrganize"));
  boolean decisionModelChange=input.has("organizeModel") && !organizeModel().equals(input.getString("organizeModel"));
  if(decisionModelChange)e.putLong("personalRevision",personal.revision()+1).remove("personalRoute");
  if(input.has("organizeModel"))e.putString("organizeModel",input.getString("organizeModel"));
  if(input.has("agendaFields"))e.putBoolean("agendaFields",input.getBoolean("agendaFields"));   // Replay comparison: omit due / stake / related.
  if(input.has("testNow"))e.putLong("testNow",input.getLong("testNow"));
  boolean revoke=input.has("analysisEnabled")||input.has("model")||input.has("followSystem")||input.has("sources");
  boolean withdrewRead=false;
  for(String key:List.of("queryEnabled","agentProfile","agentBoard"))
   if(input.has(key) && !input.getBoolean(key) && on(key)) withdrewRead=true;
  if(revoke)e.putLong("analysisGeneration",prefs.getLong("analysisGeneration",0)+1);
  synchronized(grantLock){
   // The phone was locked and something switched off since this change was made. The withdrawal stands.
   if(!withdrawing&&prefs.contains(WITHDRAWN))throw new IllegalStateException(LibraryAccess.LOCKED);
   // Asked where the change is written: a locked phone switches things off, which withdraw does, and never on.
   if(!LibraryAccess.readable(context)){
    if(!switchesOff(input))throw new IllegalStateException(LibraryAccess.LOCKED);
    if(!withdrawing)return withdraw(input);
   }
   e.putLong("generation",prefs.getLong("generation",0)+1);if(!e.commit())throw new IllegalStateException(context.getString(R.string.error_settings_not_saved));
   grants++;
  }
  if(input.has("userName"))kvSet("userName",input.getString("userName").trim());
  if(decisionModelChange){
   invitations.invalidateComparison();
   decisions.signal();
  }
  if(cardChange || decisionModelChange || designChange)conflictCards.changed();
  if(designChange && !input.getBoolean("feedDescribe"))ProactiveNotice.undesignLater(context,this);
  if(!Proactive.enabled(this))reminderGrants.clear();
  else reminderGrants.keySet().removeIf(source->!observing(source));
  if(revoke)getWritableDatabase().execSQL("UPDATE analysis_queue SET lease='',lease_until=0");cleanQueue();changed();ObservationService.policyChanged();requestAnalysis();
  if(input.has("queryEnabled") && !input.getBoolean("queryEnabled")) explicit.revokeAll();
  if(withdrewRead)markRevoked();
  if(input.has("retentionDays"))decisions.signal();
  if(input.has("sources") || input.has("enabled") || input.has("nudges"))decisions.shadowChanged();
  if(feedWas&&!feedOn())ProactiveNotice.withdrawLater(context,this);   // Home cards or proactive speech disabled: retract Memory's Home cards.
  if(chatsWere!=chatsOn())tellBroker();
  return config();
 }
 /** Reminders go to the home feed: speaking up first and the feed cards are both on. */
 boolean feedOn(){return prefs.getBoolean("nudges",false)&&prefs.getBoolean("feedCards",false);}
 boolean sourceAllowed(String source){return prefs.getStringSet("sources",Set.of()).contains(source);}
 /**
  * Apps memory never records, whatever the source list says: itself, Taku's agent apps (the assistant and the new home
  * org.agentos.agent, whose feed shows memory's own reminder cards and whose chat holds what Taku said), the system display
  * and System UI. Recording them would feed memory its own output.
  */
 static final Set<String> NEVER_OBSERVED=Set.of(
  "org.agentos.memory","org.agentos.assistant","org.agentos.agent","org.agentos.surfaces","com.android.systemui",
  "com.android.settings","com.google.android.gms","com.android.vending",
  "com.google.android.apps.authenticator2","com.azure.authenticator","com.authy.authy",
  "com.onepassword.android","com.bitwarden.mobile","com.proton.android.pass");
 boolean observing(String source){return prefs.getBoolean("enabled",false)&&sourceAllowed(source)&&!NEVER_OBSERVED.contains(source);}
 /** The stored identity of a text. Keyed, so the library file cannot be searched with guessed sentences. */
 static String digest(String text)throws Exception{return cipher.blind(sha256(text));}
 static String blind(String value){return cipher.blind(value);}
 static String sha256(String text)throws Exception{byte[] b=MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));StringBuilder s=new StringBuilder();for(byte v:b)s.append(String.format(Locale.ROOT,"%02x",v));return s.toString();}
 static String bounded(String s,int n){return s==null?"":s.substring(0,Math.min(n,s.length()));}
 /** The record's text as people see it: its first line (kept as head) and the rest, without repeating the title. */
 static String visible(String title,String head,String body){if(head==null||head.isEmpty()||head.equals(title))return body==null?"":body;if(body==null||body.isEmpty())return head;return body.startsWith(head)?body:head+"\n"+body;}   // Records upgraded from 0.3 already include the first line in body.
 String userName(){return kvGet("userName","我");}
 /** The moment memory is viewed at. Always now in release builds; a debug build can pin it (root only) to replay a recorded timeline. */
 boolean agendaFields(){return !BuildFlags.DEBUG||prefs.getBoolean("agendaFields",true);}
 long now(){if(!BuildFlags.DEBUG)return System.currentTimeMillis();long t=prefs.getLong("testNow",0);return t>0?t:System.currentTimeMillis();}
 java.time.LocalDate today(){return java.time.Instant.ofEpochMilli(now()).atZone(java.time.ZoneId.systemDefault()).toLocalDate();}
 /** With a 1–30 day limit, derived entries last seen before it are dropped too; null when nothing is forgotten. */
 java.time.LocalDate retentionCutoff(){int days=prefs.getInt("retentionDays",0);return days<=0?null:today().minusDays(days);}
 /** The exception's own text may quote what was being stored, so only our code or its type is kept. */
 void failed(String what,Exception e){String reason=what+": "+LibraryAccess.code(e);android.util.Log.w("TakuMemory",reason);prefs.edit().putString("lastFailure",reason).putLong("errors",prefs.getLong("errors",0)+1).apply();}
 /** Never forgets by default (retentionDays 0). A user-chosen 1–30 day limit still removes old evidence and what depends on it. */
 long retentionMillis(){return prefs.getInt("retentionDays",0)*86400000L;}
 long retentionStartMillis(){
  long retention=retentionMillis();
  return retention==0?Long.MIN_VALUE:System.currentTimeMillis()-retention;
 }
 boolean pruning;   // prune → remove → read must not recurse into prune while retention is enabled.
 synchronized void prune(){
  explicit.reconcileNotes();
  pruneExpired();
 }
 // Capture records and the analysis queue have no note links. Keep retention
 // enforced on these paths without opening or waiting on the notebook catalog.
 private void pruneExpired(){
  if(pruning)return;pruning=true;try{pruneOnce();}finally{pruning=false;}
 }
 private void pruneOnce(){
  SQLiteDatabase d=getWritableDatabase();d.delete("forgotten","until_at<?",new String[]{""+System.currentTimeMillis()});purgeDeleted(d);
  long until=retentionStartMillis();if(until==Long.MIN_VALUE)return;
  List<String> old=new ArrayList<>();
  d.delete("boards","t<?",new String[]{""+until});d.delete("profiles2","t<?",new String[]{""+until});
  try(Cursor c=d.rawQuery("SELECT id FROM memories WHERE first_seen<?",new String[]{""+until})){while(c.moveToNext())old.add(c.getString(0));}
  for(String id:old)try{remove(id,Removal.EXPIRED);}catch(Exception ignored){}
 }
 final Map<String,ArrayDeque<String[]>> recentPages=new HashMap<>();final Map<String,Set<String>> pairCache=new HashMap<>();
 final java.util.concurrent.ExecutorService embedWorker=java.util.concurrent.Executors.newSingleThreadExecutor(r->{Thread t=new Thread(r,"memory-embed");t.setDaemon(true);return t;});
 ArrayDeque<String[]> recent(SQLiteDatabase d,String source,String title){
  String key=source+"\n"+title;ArrayDeque<String[]> q=recentPages.get(key);if(q!=null)return q;q=new ArrayDeque<>();
  try(Cursor c=d.rawQuery("SELECT lines FROM (SELECT lines,first_seen,id FROM memories WHERE source=? AND title=? AND lines<>'' ORDER BY first_seen DESC,id DESC LIMIT "+Delta.REFS+") ORDER BY first_seen,id",new String[]{source,title})){while(c.moveToNext())q.addLast(resolve(d,c.getString(0)));}
  recentPages.put(key,q);return q;
 }
 String[] resolve(SQLiteDatabase d,String keys){
  if(keys.isEmpty())return new String[0];String[] k=keys.split(",");String[] out=new String[k.length];
  for(int i=0;i<k.length;i++)try(Cursor c=d.rawQuery("SELECT x FROM line_store WHERE k=?",new String[]{k[i]})){out[i]=c.moveToFirst()?c.getString(0):"";}
  return out;
 }
 Set<String> pairs(SQLiteDatabase d,String ck){Set<String> p=pairCache.get(ck);if(p!=null)return p;p=new HashSet<>();try(Cursor c=d.rawQuery("SELECT k FROM line_pairs WHERE ck=?",new String[]{ck})){while(c.moveToNext())p.add(c.getString(0));}pairCache.put(ck,p);return p;}
 JSONObject ingest(String source,String page,String title,String body,long generation)throws Exception{
  return ingest(source,page,title,body,generation,null);
 }
 synchronized JSONObject ingest(String source,String page,String title,String body,long generation,InvitationConflicts.Ticket ticket)throws Exception{
  if(!observing(source)||generation!=prefs.getLong("generation",0))return null;
  boolean note=page.equals("notification");
  if(SensitiveText.secret(title)||SensitiveText.secret(body))return null;
  title=SensitiveText.mask(title);
  body=bounded(SensitiveText.mask(body).replaceAll("[ \\t]+"," ").trim(),8000);if(body.length()<(note?8:16))return null;
  prune();
  // NotificationTap prefixes the sender. Match the message independently of its transport.
  if (note && !title.isEmpty() && body.startsWith(title+"\n")) {
   if(validity(now()).correctedStatement(body.substring(title.length()+1)))return null;
   String message=forgotten.capture(body.substring(title.length()+1),false);
   if(message.isBlank())return null;
   body=title+"\n"+message;
  } else body=forgotten.capture(body,!note);
  if(body.length()<(note?8:16))return null;
  SQLiteDatabase d=getWritableDatabase();String hash=digest(source+"\n"+body);
  try(Cursor c=d.rawQuery("SELECT 1 FROM forgotten WHERE digest=?",new String[]{hash})){if(c.moveToFirst())return null;}
  try(Cursor c=d.rawQuery("SELECT id FROM memories WHERE digest=?",new String[]{hash})){
   if(c.moveToFirst()){
    String existing=c.getString(0);
    if(note && ticket!=null && ticket.attach(existing,false))
     Proactive.captured(context,this,source,title,body,now(),existing,ticket);
    return null;
   }
  }
  title=bounded(title,100);String[] lines=body.split("\n",-1);
  // Incremental storage: compare recent pages with the same title; save only new lines, excluding previously seen (previous,current) line pairs.
  ArrayDeque<String[]> recent=recent(d,source,title);String ck=Delta.key(source+"\n"+title+"\n"+lines[0]);Set<String> seen=pairs(d,ck);Set<String> before=new HashSet<>(seen);
  Delta.Result r=Delta.diff(lines,new ArrayList<>(recent),seen);
  recent.addLast(lines);while(recent.size()>Delta.REFS)recent.removeFirst();
  String id=UUID.randomUUID().toString();long now=System.currentTimeMillis();
  StringBuilder keys=new StringBuilder();for(String l:lines){if(keys.length()>0)keys.append(',');keys.append(Delta.key(l));}
  d.beginTransaction();try{
   for(String k:seen)if(!before.contains(k))d.execSQL("INSERT OR IGNORE INTO line_pairs(ck,k) VALUES(?,?)",new Object[]{ck,k});
   if(!r.fresh.isEmpty()){
    for(String l:lines)d.execSQL("INSERT OR IGNORE INTO line_store(k,x) VALUES(?,?)",new Object[]{Delta.key(l),l});
    ContentValues v=new ContentValues();v.put("id",id);v.put("source",source);v.put("page",bounded(page,300));v.put("title",title);v.put("body",r.show);v.put("head",r.head);v.put("fresh",r.freshText);v.put("lines",keys.toString());v.put("digest",hash);v.put("first_seen",now);v.put("last_seen",now);
    d.insertOrThrow("memories",null,v);d.execSQL("INSERT INTO analysis_queue(id,revision,queued_at,due_at) VALUES(?,1,?,?)",new Object[]{id,now,now+20000});
   }
   d.setTransactionSuccessful();
  }finally{d.endTransaction();}
  if(r.fresh.isEmpty())return null;   // Every page line is already stored.
  embedLater(id,Recall.evidenceText(title,r.head,r.show),now);changed();requestAnalysis();
  // Proactive speech defaults off and currently uses only notifications with one clear sender. Multi-person page captures caused replay false positives.
  // A keyless accessibility observation may be stored but cannot track Android removal.
  if(note && ticket!=null){
   ticket.attach(id,true);
   Proactive.captured(context,this,source,title,body,now(),id,ticket);
  }
  return read(id,false);
 }
 /** Check hand-offs and classify short messages outside the SQLite monitor. */
 JSONObject chat(JSONObject input) throws Exception {
    ChatTurn turn = ChatTurn.read(input, context);
    String excluded = turn.exclusion(this);
    boolean keep = excluded == null && turn.worthKeeping(intents);
    return recordChat(turn, excluded, keep);
 }
 /** Conversation memory is on: "Remember Taku conversations" and capture. The Broker is told when this changes (tellBroker). */
 boolean chatsOn(){return prefs.getBoolean("enabled",false)&&prefs.getBoolean("takuChats",false);}
 /**
  * Tells the Broker whether conversation memory is on, so it neither sends turns while it is off nor misses the first ones
  * after it is turned on. On every change and from the maintenance job, in case the Broker restarted or missed one.
  * One sender thread sends in order and reads the switch when it sends, not when asked, so quick toggles end with the
  * current value; notices asked for while one waits are merged. A failed send (the Broker restarting) is retried after
  * 2, 10 and 60 seconds before the maintenance job's next repeat.
  */
 void tellBroker(){if(switchQueued.compareAndSet(false,true))switchSender.execute(()->sendSwitch(0));}
 private final java.util.concurrent.atomic.AtomicBoolean switchQueued=new java.util.concurrent.atomic.AtomicBoolean();
 private final java.util.concurrent.ScheduledExecutorService switchSender=java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"memory-chats-switch");t.setDaemon(true);return t;});
 static final long[] SWITCH_RETRY_S={2,10,60};
 // configure() commits the flags and generation under this monitor. Release it before calling the Broker.
 synchronized JSONObject chatSwitchSnapshot()throws Exception{
  return new JSONObject().put("on",chatsOn()).put("generation",prefs.getLong("generation",0));
 }
 private void sendSwitch(int attempt){
  switchQueued.set(false);   // A change from here on queues another send, which reads the newer value.
  try{BrokerClient.call("chatsSwitch",chatSwitchSnapshot());}
  catch(Exception brokerUnavailable){
   if(attempt<SWITCH_RETRY_S.length)switchSender.schedule(()->{if(!switchQueued.get())sendSwitch(attempt+1);},SWITCH_RETRY_S[attempt],java.util.concurrent.TimeUnit.SECONDS);
   else android.util.Log.w("TakuMemory","Broker not told about conversation memory: "+LibraryAccess.code(brokerUnavailable));
  }
 }
 private synchronized JSONObject recordChat(ChatTurn turn, String excluded, boolean keep) throws Exception {
    JSONObject no = new JSONObject().put("stored", false);
    if (!turn.user()) {
        JSONArray skipped = new JSONArray(kvGet("chatSkipped", "[]"));
        for (int i = 0; i < skipped.length(); i++) {
            if (skipped.optString(i).equals(turn.key())) return no.put("reason", "withMessage");
        }
    }
    if (!chatsOn()) excluded = "off";
    if (excluded != null) {
        if (turn.user()) skipChatTurn(turn.key());
        return no.put("reason", excluded);
    }
    if (!keep) return no.put("reason", "short");

    String text = SensitiveText.mask(turn.text());
    String hash = turn.digest();
    if (explicit.owns(turn, hash)) return no.put("reason", "explicit");
    text = forgotten.capture(text,false);
    if (text.isBlank()) {
        if (turn.user()) skipChatTurn(turn.key());
        return no.put("reason", "forgotten");
    }
    prune();
    SQLiteDatabase db = getWritableDatabase();
    try (Cursor known = db.rawQuery("SELECT 1 FROM forgotten WHERE digest=? UNION ALL "
            + "SELECT 1 FROM memories WHERE digest=?", new String[]{hash, hash})) {
        if (known.moveToFirst()) return no.put("reason", "known");
    }
    String id = UUID.randomUUID().toString();
    long now = System.currentTimeMillis();
    db.beginTransaction();
    try {
        StringJoiner keys = new StringJoiner(",");
        for (String line : text.split("\n", -1)) {
            String key = Delta.key(line);
            keys.add(key);
            db.execSQL("INSERT OR IGNORE INTO line_store(k,x) VALUES(?,?)", new Object[]{key, line});
        }
        ContentValues values = new ContentValues();
        values.put("id", id);
        values.put("source", ChatTurn.SOURCE);
        values.put("page", turn.page());
        values.put("title", ChatTurn.TITLE);
        values.put("body", text);
        values.put("head", "");
        values.put("fresh", text);
        values.put("lines", keys.toString());
        values.put("digest", hash);
        values.put("first_seen", now);
        values.put("last_seen", now);
        values.put("speaker", turn.speaker());
        values.put("analysis", "none");
        db.insertOrThrow("memories", null, values);
        db.setTransactionSuccessful();
    } finally {
        db.endTransaction();
    }
    embedLater(id, Recall.evidenceText(ChatTurn.TITLE, "", text), now);
    changed();
    return new JSONObject().put("stored", true).put("id", id);
 }
 /** Remembers the last 64 turns whose message was dropped, so their replies are dropped too. */
 void skipChatTurn(String key)throws Exception{
  JSONArray skipped=new JSONArray(kvGet("chatSkipped","[]")),kept=new JSONArray();
  for(int i=Math.max(0,skipped.length()-63);i<skipped.length();i++)kept.put(skipped.optString(i));
  kvSet("chatSkipped",kept.put(key).toString());
 }
 /** A message memory wrote itself and handed to Taku: a home-feed prompt (either language) or a reminder from the last week. */
 boolean handoff(String text){
  for(String part:feedPrompts())if(text.contains(part))return true;
  long since=System.currentTimeMillis()-NUDGE_HANDOFF_MS;
  for(Map.Entry<Long,String> line:nudgeLines())if(line.getKey()>=since&&text.contains(line.getValue()))return true;
  return false;
 }
 static final long NUDGE_HANDOFF_MS=7*86400000L;
 /**
  * The lines of the last week's reminders long enough to recognise (weight 12), with when each was sent. Read from the
  * database once, then kept up to date by saveNudge, so a message does not scan the reminders table.
  * Guarded by the store's own monitor, never a second lock: getReadableDatabase() synchronizes on this helper, and
  * saveNudge holds it while it updates the list, so a separate lock taken around the read would invert that order and
  * could deadlock the store. Only the first read waits on the monitor; later reads take the published list.
  */
 static final class NudgeLines {
  private final Object store;
  private final java.util.function.Supplier<List<Map.Entry<Long,String>>> load;
  private volatile List<Map.Entry<Long,String>> lines;
  NudgeLines(Object store,java.util.function.Supplier<List<Map.Entry<Long,String>>> load){this.store=store;this.load=load;}
  List<Map.Entry<Long,String>> get(){
   List<Map.Entry<Long,String>> snapshot=lines;if(snapshot!=null)return snapshot;
   synchronized(store){
    if(lines==null)lines=Collections.unmodifiableList(load.get());
    return lines;
   }
  }
  void saved(long since,java.util.function.Consumer<List<Map.Entry<Long,String>>> append){
   synchronized(store){
    if(lines==null)return; // The first read will see the row in the database.
    List<Map.Entry<Long,String>> out=new ArrayList<>();
    for(Map.Entry<Long,String> line:lines)if(line.getKey()>=since)out.add(line);
    append.accept(out);lines=Collections.unmodifiableList(out);
   }
  }
 }
 private final NudgeLines reminders=new NudgeLines(this,this::readNudgeLines);
 List<Map.Entry<Long,String>> nudgeLines(){return reminders.get();}
 private List<Map.Entry<Long,String>> readNudgeLines(){
  List<Map.Entry<Long,String>> out=new ArrayList<>();
  try(Cursor c=getReadableDatabase().rawQuery("SELECT at,body FROM nudges WHERE at>=?",new String[]{""+(System.currentTimeMillis()-NUDGE_HANDOFF_MS)})){while(c.moveToNext())addNudgeLines(out,c.getLong(0),c.getString(1));}
  return out;
 }
 static void addNudgeLines(List<Map.Entry<Long,String>> out,long at,String body){
  for(String line:body.split("\n")){String l=line.trim();if(ChatTurn.weight(l)>=12)out.add(new AbstractMap.SimpleImmutableEntry<>(at,l));}
 }
 /** A reminder was just saved (saveNudge, which holds the store's monitor): its lines join the cached ones, and lines older than a week leave. */
 private void nudgeSaved(long at,String body){
  reminders.saved(System.currentTimeMillis()-NUDGE_HANDOFF_MS,out->addNudgeLines(out,at,body));
 }
 private volatile List<String> feedPrompts;
 /** The fixed text of the home-feed prompts in both languages: the longest piece of each, read once. */
 List<String> feedPrompts(){
  List<String> out=feedPrompts;if(out!=null)return out;out=new ArrayList<>();
  for(String tag:new String[]{"en","zh"}){
   android.content.res.Configuration conf=new android.content.res.Configuration(context.getResources().getConfiguration());conf.setLocale(Locale.forLanguageTag(tag));
   Context c=context.createConfigurationContext(conf);
   for(int res:new int[]{R.string.feed_plan_prompt,R.string.feed_reply_prompt,R.string.feed_ask_prompt}){
    String longest="";for(String part:c.getString(res).split("%\\d\\$s"))if(part.trim().length()>longest.length())longest=part.trim();
    if(longest.length()>=8)out.add(longest);
   }
  }
  return feedPrompts=Collections.unmodifiableList(out);
 }
 void embedLater(String id,String text,long seen){embedWorker.execute(()->{try{embedNow(id,text,seen);}catch(Exception ignored){}});}
 void embedNow(String id,String text,long seen)throws Exception{
  Embedder e=Recall.embedder(context);if(e==null)return;float[] v=e.encode(bounded(text,600));boolean taku;
  synchronized(this){try(Cursor c=getReadableDatabase().rawQuery("SELECT speaker,title,head,body FROM memories WHERE id=?",new String[]{id})){
   if(!c.moveToFirst() || !text.equals(Recall.evidenceText(c.getString(1),c.getString(2),c.getString(3))))return;
   taku=c.getString(0).equals("assistant");}ContentValues c=new ContentValues();c.put("id",id);c.put("v",Embedder.pack(v));getWritableDatabase().insertWithOnConflict("vectors",null,c,SQLiteDatabase.CONFLICT_REPLACE);
   Recall.removeVector(id);Recall.addVector(id,seen,v,taku);
  }
 }
 /** Vectors missing after a crash, an upgrade or before the model was ready. */
 int ensureVectors()throws Exception{
  immediate.indexMissing();
  if(!kvGet("vectorModel","").equals(Embedder.MODEL_ID)){
   // Vector model changed (quantized since 0.8): recompute document/node vectors, then record the new model.
   Embedder e=Recall.embedder(context);if(e==null)return 0;List<Object[]> nodesTodo=new ArrayList<>();
   synchronized(this){getWritableDatabase().execSQL("DELETE FROM vectors");try(Cursor c=getReadableDatabase().rawQuery("SELECT nid,ver,data FROM nodes",null)){while(c.moveToNext())nodesTodo.add(new Object[]{c.getString(0),c.getInt(1),c.getString(2)});}}
   Recall.resetVectors();
   for(Object[] x:nodesTodo){byte[] v=Embedder.pack(e.encode(Recall.ntext(new JSONObject((String)x[2]))));synchronized(this){ContentValues cv=new ContentValues();cv.put("v",v);getWritableDatabase().update("nodes",cv,"nid=? AND ver=?",new String[]{(String)x[0],""+x[1]});}}
   Recall.invalidateNodes();kvSet("vectorModel",Embedder.MODEL_ID);
  }
  List<String[]> todo=new ArrayList<>();
  synchronized(this){try(Cursor c=getReadableDatabase().rawQuery("SELECT id,title,head,body,first_seen FROM memories WHERE id NOT IN (SELECT id FROM vectors) ORDER BY first_seen",null)){while(c.moveToNext())todo.add(new String[]{c.getString(0),Recall.evidenceText(c.getString(1),c.getString(2),c.getString(3)),""+c.getLong(4)});}}
  for(String[] t:todo)embedNow(t[0],t[1],Long.parseLong(t[2]));return todo.size();
 }
 synchronized float[] vectorOf(String id){try(Cursor c=getReadableDatabase().rawQuery("SELECT v FROM vectors WHERE id=?",new String[]{id})){return c.moveToFirst()?Embedder.unpack(c.getBlob(0)):null;}}
 synchronized String fullText(String keys){return String.join("\n",resolve(getReadableDatabase(),keys));}
 static boolean historical(JSONObject p){
  String view=p.optString("view",p.optBoolean("history",false)?"history":"current");
  if(!view.equals("current") && !view.equals("history"))throw new IllegalArgumentException("INVALID_MEMORY_VIEW");
  return view.equals("history");
 }
 synchronized JSONObject readAny(String id,boolean history)throws Exception{
  return readAny(id,history,history);
 }
 private JSONObject readAny(String id,boolean history,boolean past)throws Exception{
  if(id.matches("n[0-9]{1,7}"))return readNode(id,past);
  if(id.matches("e[0-9]{1,9}")){try(Cursor c=getReadableDatabase().rawQuery("SELECT id FROM memories WHERE rowid=?",new String[]{id.substring(1)})){if(!c.moveToFirst())throw new IllegalArgumentException(context.getString(R.string.error_memory_not_found));id=c.getString(0);}}
  prune();
  JSONObject r=readRow(id,history && past,false);
  MemoryValidity policy=validity(now());
  if(!policy.allows(id,past))throw new IllegalArgumentException(context.getString(R.string.error_memory_not_found));
  r.put("validity",policy.state(id)).put("fullText",fullText(r.optString("lines"))).put("seenAt",localTime(r.getLong("first_seen")));r.remove("lines");r.remove("fresh");return r;
 }
 synchronized JSONObject read(String id,boolean history)throws Exception{requireId(id);pruneExpired();return readRow(id,history);}
 synchronized JSONObject readRow(String id,boolean history)throws Exception{
  return readRow(id,history,true);
 }
 private JSONObject readRow(String id,boolean history,boolean local)throws Exception{
  requireId(id);JSONObject r;
  try(Cursor c=getReadableDatabase().rawQuery("SELECT rowid AS ref,* FROM memories WHERE id=?",new String[]{id})){if(!c.moveToFirst())throw new IllegalArgumentException(context.getString(R.string.error_memory_not_found));r=row(c);r.put("ref","e"+r.getLong("ref"));r.put("text",visible(r.optString("title"),r.optString("head"),r.optString("body")));}
  if(history){JSONArray a=new JSONArray();try(Cursor c=getReadableDatabase().rawQuery("SELECT revision,title,body,at FROM revisions WHERE id=?"+(local?"":" AND local_only=0")+" ORDER BY revision DESC LIMIT 5",new String[]{id})){while(c.moveToNext())a.put(row(c));}r.put("history",a);}
  return r;
 }
 /** Agent search: hybrid keyword + on-device vector + memory graph (see Recall). */
 JSONArray search(String query,int limit)throws Exception{return search(query,limit,Recall.Scope.AUTO,null);}
 JSONArray search(String query,int limit,long[] times)throws Exception{return search(query,limit,Recall.Scope.AUTO,times);}
 /** At most 50 results (20 before 0.18): questions that count or list things across days need more than 20 records. */
 JSONArray search(String query,int limit,Recall.Scope scope,long[] times)throws Exception{
  if(query.length()>500)throw new IllegalArgumentException(context.getString(R.string.error_query_too_long));pruneSoon();
  return Recall.search(this,query,Math.max(1,Math.min(50,limit)),scope,times);
 }
 /**
  * Optional search parameters: takuReplies (true includes Taku's own earlier replies, false leaves them out; absent decides
  * from the query), from and to (YYYY-MM-DD in the device's time zone, inclusive) to search only records first seen then.
  */
 Recall.Scope scope(JSONObject p)throws Exception{
  Boolean taku=p.has("takuReplies")?p.optBoolean("takuReplies"):null;long from=0,to=Long.MAX_VALUE;java.time.ZoneId zone=java.time.ZoneId.systemDefault();
  try{
   if(!p.optString("from").isEmpty())from=java.time.LocalDate.parse(p.getString("from")).atStartOfDay(zone).toInstant().toEpochMilli();
   if(!p.optString("to").isEmpty())to=java.time.LocalDate.parse(p.getString("to")).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()-1;
  }catch(java.time.format.DateTimeParseException|JSONException bad){throw new IllegalArgumentException(context.getString(R.string.error_invalid_search_dates));}
  if(from>to)throw new IllegalArgumentException(context.getString(R.string.error_invalid_search_dates));
  String thread=p.optString("excludeThread"), turn=p.optString("excludeTurn");
  String exclude=thread.isEmpty()||turn.isEmpty()?null:ChatTurn.page(thread,turn,"user");
  String view = p.optString("view","current");
  if (!view.equals("current") && !view.equals("history")) throw new IllegalArgumentException("INVALID_MEMORY_VIEW");
  return new Recall.Scope(taku,from,to,exclude,view.equals("history"));
 }
 volatile long lastPrune;
 /**
  * Retention and expired forget marks before a search, at most once a minute: prune takes the store lock and a write
  * transaction, so on every search it queued reads behind ingestion. The 15-minute maintenance job prunes as well.
  */
 void pruneSoon(){long t=System.currentTimeMillis();if(t-lastPrune<60000L){explicit.reconcileNotes();return;}lastPrune=t;prune();}
 synchronized JSONObject evidenceItem(String id)throws Exception{
  try(Cursor c=getReadableDatabase().rawQuery("SELECT rowid,id,source,title,head,body,first_seen,last_seen,revision,category,speaker FROM memories WHERE id=?",new String[]{id})){
   if(!c.moveToFirst())throw new IllegalArgumentException(context.getString(R.string.error_memory_not_found));String title=c.getString(3),full=(c.getString(4).isEmpty()?"":c.getString(4)+"\n")+c.getString(5);
   // A message the user sent Taku is one thought: cut at 400 characters, one in eight loses its point. Pages and Taku's own
   // (long) replies keep the 400-character excerpt. "cut" tells the caller to read the rest with get.
   int room=Math.max(0,(c.getString(10).equals("user")?800:400)-title.length()-1);String body=bounded(full,room);
   JSONObject item=new JSONObject().put("kind","e").put("id",c.getString(1)).put("ref","e"+c.getLong(0)).put("source",c.getString(2)).put("title",title).put("body",body).put("first_seen",c.getLong(6)).put("last_seen",c.getLong(7)).put("revision",c.getInt(8)).put("category",c.getString(9));
   item.put("seenAt",localTime(c.getLong(6)));
   if(!c.getString(10).isEmpty())item.put("speaker",c.getString(10));   // A Taku conversation turn: "user" said it, or Taku ("assistant") replied.
   if(full.length()>room)item.put("cut",true);
   return item;
  }
 }
 /** When a record was first seen, in the device's time zone ("2026-11-27 Fri 09:15"): epoch milliseconds are easy to misread, and questions about time need the date. */
 static String localTime(long ms){java.time.ZonedDateTime d=java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault());return d.toLocalDate()+" "+Organizer.WD[d.getDayOfWeek().getValue()-1]+" "+String.format(Locale.ROOT,"%02d:%02d",d.getHour(),d.getMinute());}
 synchronized List<String> refsToIds(JSONArray refs){List<String> out=new ArrayList<>();for(int i=0;refs!=null&&i<refs.length();i++){String r=refs.optString(i);if(!r.matches("e[0-9]{1,9}"))continue;try(Cursor c=getReadableDatabase().rawQuery("SELECT id FROM memories WHERE rowid=?",new String[]{r.substring(1)})){if(c.moveToFirst())out.add(c.getString(0));}}return out;}
 JSONObject nodeItem(String nid,JSONObject v)throws Exception{return nodeItem(nid,v,false);}
 JSONObject nodeItem(String nid,JSONObject v,boolean history)throws Exception{
  JSONArray refs=v.optJSONArray(history || !v.has("support") ? "evidence" : "support");
  return new JSONObject().put("kind","n").put("id",nid)
          .put("title","["+v.optString("type")+"] "+v.optString("title")).put("body",Recall.nrender(v,refs))
          .put("when",v.optString("when")).put("status",v.optString("status"))
          .put("validity",MemoryValidity.active(v)?"active":"historical").put("evidence",new JSONArray(refsToIds(refs)))
          .put("first_seen",v.optLong("t")).put("source","memory-graph");
 }
 synchronized JSONObject readNode(String nid)throws Exception{return readNode(nid,true);}
 private JSONObject readNode(String nid,boolean past)throws Exception{
  JSONArray versions=new JSONArray();
  JSONObject latest=null;
  try(Cursor c=getReadableDatabase().rawQuery("SELECT data FROM nodes WHERE nid=? AND t<=? ORDER BY ver",new String[]{nid,""+now()})){
   while(c.moveToNext()){
    latest=new JSONObject(c.getString(0));
    if(!latest.optBoolean("hidden"))versions.put(latest);
   }
  }
  if(latest==null || latest.optBoolean("hidden") || (!past && !MemoryValidity.active(latest)))throw new IllegalArgumentException(context.getString(R.string.error_node_not_found));
  JSONObject item=nodeItem(nid,latest,past);
  if(past)item.put("versions",versions);
  JSONArray ev=new JSONArray();
  MemoryValidity policy=validity(now());
  for(String id:Recall.strings(item.getJSONArray("evidence")))if(policy.allows(id,past))
   ev.put(evidenceItem(id).put("validity",policy.state(id)));
  return item.put("evidenceItems",ev);
 }
 // Graph: append revisions while retaining old ones.
 void applyGraph(JSONArray ups,List<JSONObject> batch,long t)throws Exception{applyGraph(ups,batch,t,-1);}
 /** gen: the derivedGen read when the batch was prepared; a delete or correction since then makes this run discard its result. */
 void applyGraph(JSONArray ups,List<JSONObject> batch,long t,long gen)throws Exception{
  Set<String> eids=new HashSet<>();for(JSONObject e:batch)eids.add(e.getString("ref"));
  Set<String> types=Set.of("person","event","task","preference","item","place","fact"),states=Set.of("active","done","cancelled","superseded");
  List<JSONObject> clean=new ArrayList<>();
  for(int i=0;i<ups.length();i++){JSONObject u=ups.getJSONObject(i);if(!types.contains(u.optString("type"))||!states.contains(u.optString("status"))||u.optString("title").isEmpty()||u.optString("id").isEmpty())continue;clean.add(u);}
  Set<String> rebuilt = new HashSet<>();
  Map<String,JSONObject> plan=new LinkedHashMap<>();int[] next={0};
  synchronized(this){
   ForgetPolicy.Rules rules = forgotten.rules();
   for(Iterator<JSONObject> it=clean.iterator();it.hasNext();){
    JSONObject node=it.next();
    if(forgotten.blockedFact(node)){
     Set<String> refs=Recall.strings(node.optJSONArray("evidence"));
     rebuilt.addAll(refs);
     it.remove();
    }
   }
   SQLiteDatabase d=getReadableDatabase();Set<String> existing=new HashSet<>();Map<String,JSONObject> latest=new HashMap<>();
   try(Cursor c=d.rawQuery("SELECT nid,data FROM nodes ORDER BY ver",null)){while(c.moveToNext()){existing.add(c.getString(0));latest.put(c.getString(0),new JSONObject(c.getString(1)));}}
   if(!rebuilt.isEmpty()){
    rebuilt.retainAll(eids);
    for(JSONObject node:latest.values())rebuilt.removeAll(Recall.strings(node.optJSONArray("evidence")));
    for(JSONObject node:clean)rebuilt.removeAll(Recall.strings(node.optJSONArray("evidence")));
   }
   Map<String,String> newmap=new LinkedHashMap<>();int count=0;   // New node IDs follow the maximum; deleted node IDs are never reused.
   try(Cursor c=d.rawQuery("SELECT COALESCE(MAX(CAST(SUBSTR(nid,2) AS INTEGER)),-1)+1 FROM nodes",null)){c.moveToFirst();count=Math.max(c.getInt(0),Integer.parseInt(kvGet("nextNid","0")));}
   for(JSONObject u:clean){String id=u.getString("id");if((id.startsWith("new:")||!existing.contains(id))&&!newmap.containsKey(id))newmap.put(id,"n"+(count+newmap.size()));}
   next[0]=count+newmap.size();
   for(JSONObject u:clean){
    String nid=newmap.getOrDefault(u.getString("id"),u.getString("id"));JSONObject v=new JSONObject();
    for(String k:new String[]{"type","title","summary","when","due","stake","amount","status"})v.put(k,bounded(u.optString(k),k.equals("summary")?600:120));
    if(u.has("attend"))v.put("attend",u.optBoolean("attend"));   // Whether when requires physical attendance; organizer-supplied, absent from old graphs.
    JSONArray people=new JSONArray();for(String p:Recall.strings(u.optJSONArray("people")))if(!p.isEmpty()&&p.length()<=30)people.put(p);v.put("people",people);
    JSONArray rel=new JSONArray();for(String r:Recall.strings(u.optJSONArray("related"))){String m=newmap.getOrDefault(r,r);if((existing.contains(m)||newmap.containsKey(r))&&!m.equals(nid))rel.put(m);}v.put("related",rel);
    if(rules.blocks(v))v.put("hidden",true);
    LinkedHashSet<String> ev=new LinkedHashSet<>();for(String x:Recall.strings(u.optJSONArray("evidence")))if(eids.contains(x))ev.add(x);
    JSONObject prev=plan.containsKey(nid)?plan.get(nid):latest.get(nid);
    // Keep the complete lineage for deletion, and a separate set for current retrieval.
    Set<String> support = new LinkedHashSet<>();
    if (MemoryValidity.active(v)) {
     if (u.has("currentEvidence")) {
      support.addAll(Recall.strings(u.getJSONArray("currentEvidence")));
      Set<String> permitted = new HashSet<>(ev);
      if (prev!=null && MemoryValidity.active(prev)) permitted.addAll(MemoryValidity.support(prev));
      if (!permitted.containsAll(support)) throw new IllegalArgumentException("INVALID_CURRENT_EVIDENCE");
     } else if (ev.size()==1) {
      // Old producers only declare lineage. A mixed batch does not identify a winner.
      support.addAll(ev);
     } else if (ev.isEmpty() && prev!=null && MemoryValidity.active(prev)) {
      support.addAll(MemoryValidity.support(prev));
     }
    }
    v.put("support",new JSONArray(support));
    if(prev!=null)ev.addAll(Recall.strings(prev.optJSONArray("evidence")));
    v.put("evidence",new JSONArray(ev));v.put("t",t);plan.put(nid,v);existing.add(nid);
   }
  }
  Embedder e=Recall.embedder(context);Map<String,byte[]> vec=new HashMap<>();
  for(Map.Entry<String,JSONObject> x:plan.entrySet())if(e!=null)try{vec.put(x.getKey(),Embedder.pack(e.encode(Recall.ntext(x.getValue()))));}catch(Exception ignored){}
  synchronized(this){
   if(gen>=0&&gen!=derivedGen())throw new IllegalStateException(context.getString(R.string.error_records_changed_while_organizing));
   SQLiteDatabase d=getWritableDatabase();d.beginTransaction();try{
    for(Map.Entry<String,JSONObject> x:plan.entrySet()){int ver=0;try(Cursor c=d.rawQuery("SELECT COALESCE(MAX(ver),0) FROM nodes WHERE nid=?",new String[]{x.getKey()})){c.moveToFirst();ver=c.getInt(0)+1;}
     ContentValues v=new ContentValues();v.put("nid",x.getKey());v.put("ver",ver);v.put("t",t);v.put("data",x.getValue().toString());if(vec.containsKey(x.getKey()))v.put("v",vec.get(x.getKey()));d.insertOrThrow("nodes",null,v);}
    if(!rebuilt.isEmpty())for(JSONObject source:batch){
     String ref=source.getString("ref");
     if(rebuilt.contains(ref))forgotten.excludeRebuilt(d,ref,source.getString("id"));
    }
    MemoryValidity.linkCopies(d,plan.values(),t);
    kvSetIn(d,"nextNid",""+next[0]);
    d.setTransactionSuccessful();}finally{d.endTransaction();}
   invalidateGraph();
  }
  changed();
 }
 // Board: append nightly revisions chronologically; apply Privacy before saving, displaying, or handing to the assistant.
 synchronized JSONObject board()throws Exception{return boardAt(now());}
 synchronized JSONObject boardAt(long t)throws Exception{try(Cursor c=getReadableDatabase().rawQuery("SELECT data FROM boards WHERE t<=? ORDER BY t DESC LIMIT 1",new String[]{""+t})){return c.moveToFirst()?new JSONObject(c.getString(0)):new JSONObject().put("active",new JSONArray()).put("done",new JSONArray());}}
 synchronized long boardTime(long t){try(Cursor c=getReadableDatabase().rawQuery("SELECT t FROM boards WHERE t<=? ORDER BY t DESC LIMIT 1",new String[]{""+t})){return c.moveToFirst()?c.getLong(0):0;}}
 synchronized JSONObject boardView()throws Exception{long t=boardTime(now());JSONObject b=Privacy.cleanBoard(Privacy.suppressBoard(board(),suppressed("board")),today(),retentionCutoff());return new JSONObject().put("updated",t).put("text",Organizer.render(b)).put("board",b);}
 /** What the assistant receives: empty when the user turns the board off for the assistant. */
 synchronized JSONObject agentBoardView()throws Exception{
  if(!granted("agentBoard"))return new JSONObject().put("updated",0).put("text","");
  JSONObject view=boardView(), board=view.getJSONObject("board");
  validity(now()).filter(board.optJSONArray("active"), "name", "state");
  return view.put("text",Organizer.render(board));
 }
 synchronized void saveBoard(long t,JSONObject b)throws Exception{ContentValues v=new ContentValues();v.put("t",t);v.put("data",Privacy.cleanBoard(Privacy.suppressBoard(b,suppressed("board")),today(),null).toString());getWritableDatabase().insertWithOnConflict("boards",null,v,SQLiteDatabase.CONFLICT_REPLACE);changed();}
 // User card: facts about the user and important people, appended chronologically.
 synchronized long profileTime(long t){try(Cursor c=getReadableDatabase().rawQuery("SELECT t FROM profiles2 WHERE t<=? ORDER BY t DESC LIMIT 1",new String[]{""+t})){return c.moveToFirst()?c.getLong(0):0;}}
 synchronized JSONObject profileAt(long t)throws Exception{try(Cursor c=getReadableDatabase().rawQuery("SELECT data FROM profiles2 WHERE t<=? ORDER BY t DESC LIMIT 1",new String[]{""+t})){return c.moveToFirst()?new JSONObject(c.getString(0)):new JSONObject().put("me",new JSONArray()).put("people",new JSONArray());}}
 synchronized void saveProfile(long t,JSONObject p)throws Exception{ContentValues v=new ContentValues();v.put("t",t);v.put("data",Privacy.cleanProfile(Privacy.suppressProfile(p,suppressed("profile")),today(),null).toString());getWritableDatabase().insertWithOnConflict("profiles2",null,v,SQLiteDatabase.CONFLICT_REPLACE);Recall.clearProfileCache();changed();}
 synchronized JSONObject profile()throws Exception{return Privacy.cleanProfile(Privacy.suppressProfile(profileAt(now()),suppressed("profile")),today(),retentionCutoff());}
 /** The whole card, for the user's own view. */
 synchronized JSONObject profileView()throws Exception{JSONObject p=profile();return new JSONObject().put("updated",profileTime(now())).put("text",Organizer.renderProfile(p)).put("profile",p);}
 /** What the assistant receives for one message: the short card plus what this message touches (see Recall.profileFor). */
 JSONObject agentProfileFor(String text)throws Exception{return withCurrentGrants(()->cardForAgent(text));}
 private JSONObject cardForAgent(String text)throws Exception{
  if(!granted("agentProfile"))return new JSONObject().put("updated",0).put("text","");
  long started=android.os.SystemClock.elapsedRealtime(),now,t;JSONObject p;
  synchronized(this){now=now();t=profileTime(now);if(t==0&&!card.any())return new JSONObject().put("updated",0).put("text","");p=validity(now).currentProfile(profile());}
  String card=Recall.profileFor(this,p,text==null?"":text,t,now);
  return new JSONObject().put("updated",t).put("text",card).put("ms",android.os.SystemClock.elapsedRealtime()-started);
 }
 /** The same card at a given moment, for speaking up unprompted (Proactive); independent of the assistant's card switch. */
 JSONObject agentProfileAt(String text,long now)throws Exception{
  long t;JSONObject p;synchronized(this){t=profileTime(now);if(t==0)return new JSONObject().put("updated",0).put("text","");p=validity(now).currentProfile(Privacy.cleanProfile(Privacy.suppressProfile(profileAt(now),suppressed("profile")),today(),retentionCutoff()));}
  return new JSONObject().put("updated",t).put("text",Recall.profileFor(this,p,text==null?"":text,t,now));
 }
 // Previously spoken reminders: settings/suggestions display and duplicate-reminder prevention.
 synchronized long saveNudge(String kind,String title,String body,String anchor,long at){return saveNudge(kind,title,body,anchor,"",at);}
 synchronized long saveNudge(String kind,String title,String body,String anchor,String context,long at){ContentValues v=new ContentValues();v.put("at",at);v.put("kind",kind);v.put("title",bounded(title,120));v.put("body",bounded(body,1200));v.put("anchor",bounded(anchor,120));v.put("context",bounded(context==null?"":context,4000));v.put("id",nextNudge());long id;
  try{getWritableDatabase().insertOrThrow("nudges",null,v);id=v.getAsLong("id");}catch(SQLiteException failed){id=-1;}
  getWritableDatabase().execSQL("DELETE FROM nudges WHERE at<?",new Object[]{at-30L*86400000L});if(id!=-1)nudgeSaved(at,bounded(body,1200));changed();return id;}
 // The id is part of what the reminder is encrypted under, so it has to exist before the row does.
 private long nextNudge(){return android.database.DatabaseUtils.longForQuery(getReadableDatabase(),"SELECT coalesce(max(seq),0)+1 FROM sqlite_sequence WHERE name='nudges"+SealedTables.SUFFIX+"'",null);}
 /** The home-feed card a reminder was published as; `nudge` returns it with the reminder. */
 synchronized void discardNudge(long id){
  String[] args={Long.toString(id)};
  if(android.database.DatabaseUtils.queryNumEntries(getReadableDatabase(),"nudges","id=?",args)==0)return;
  getWritableDatabase().delete("nudges","id=?",args);
  reminders.lines=null;
  changed();
 }
 synchronized boolean hasNudge(long id){return android.database.DatabaseUtils.queryNumEntries(getReadableDatabase(),"nudges","id=?",new String[]{Long.toString(id)})==1;}
 synchronized void nudgeCard(long id,String card){getWritableDatabase().execSQL("UPDATE nudges SET card=? WHERE id=?",new Object[]{card,id});}
 synchronized JSONArray nudges(long since,int limit)throws Exception{JSONArray a=new JSONArray();try(Cursor c=getReadableDatabase().rawQuery("SELECT id,at,kind,title,body,anchor,task,card,feedback FROM nudges WHERE at>=? ORDER BY at DESC LIMIT ?",new String[]{""+since,""+limit})){while(c.moveToNext()){JSONArray f=FeedFeedback.parse(c.getString(8));a.put(new JSONObject().put("id",c.getLong(0)).put("at",c.getLong(1)).put("kind",c.getString(2)).put("title",c.getString(3)).put("body",c.getString(4)).put("anchor",c.getString(5)).put("task",c.getString(6)).put("card",c.getString(7)).put("feedback",f).put("reactions",new JSONArray(FeedFeedback.reactions(f))));}}return a;}
 /** Reminders since then that have a home feed card: {id, card, feedback}, for reading the user's reactions back. */
 synchronized JSONArray nudgeCards(long since)throws Exception{JSONArray a=new JSONArray();try(Cursor c=getReadableDatabase().rawQuery("SELECT id,card,feedback FROM nudges WHERE at>=? AND card!='' ORDER BY at",new String[]{""+since})){while(c.moveToNext())a.put(new JSONObject().put("id",c.getLong(0)).put("card",c.getString(1)).put("feedback",FeedFeedback.parse(c.getString(2))));}return a;}
 synchronized void nudgeFeedback(long id,JSONArray events){getWritableDatabase().execSQL("UPDATE nudges SET feedback=? WHERE id=?",new Object[]{events.toString(),id});changed();}
 /** One reminder with what the model saw, for handing it to the assistant (Broker only). */
 synchronized JSONObject nudge(long id)throws Exception{try(Cursor c=getReadableDatabase().rawQuery("SELECT id,at,kind,title,body,context,task,card,feedback FROM nudges WHERE id=?",new String[]{""+id})){if(!c.moveToFirst())throw new IllegalArgumentException(context.getString(R.string.nudge_gone));return new JSONObject().put("id",c.getLong(0)).put("at",c.getLong(1)).put("kind",c.getString(2)).put("title",c.getString(3)).put("body",c.getString(4)).put("context",c.getString(5)).put("task",c.getString(6)).put("card",c.getString(7)).put("feedback",FeedFeedback.parse(c.getString(8)));}}
 synchronized void nudgeTask(long id,String task){if(!task.matches("[0-9]{13,17}"))throw new IllegalArgumentException(context.getString(R.string.error_invalid_task_id));getWritableDatabase().execSQL("UPDATE nudges SET task=? WHERE id=? AND task=''",new Object[]{task,id});changed();}
 synchronized int nudgesSince(long since,String kind){try(Cursor c=getReadableDatabase().rawQuery("SELECT count(*) FROM nudges WHERE at>=? AND kind=?",new String[]{""+since,kind})){return c.moveToFirst()?c.getInt(0):0;}}
 synchronized void addProactiveUsage(String kind,JSONObject r){JSONObject u=r.optJSONObject("usage");long n=0;if(u!=null){JSONObject t=u.optJSONObject("total");n=t!=null?t.optLong("totalTokens"):u.optLong("totalTokens");}prefs.edit().putLong("usage_"+kind,prefs.getLong("usage_"+kind,0)+n).putLong("runs_"+kind,prefs.getLong("runs_"+kind,0)+1).apply();}
 // User deletes a board/card entry: create a revision and record that it must not be restored.
 static final int SUPPRESS_LIMIT=60;
 synchronized JSONArray suppressed(String kind)throws Exception{return new JSONArray(kvGet("suppress_"+kind,"[]"));}
 /** entry: {kind: board|me|person|note, name?, item?, note?}; newest last, at most SUPPRESS_LIMIT kept. */
 synchronized void suppress(String kind,JSONObject entry)throws Exception{JSONArray a=suppressed(kind),o=new JSONArray();String key=entry.toString();for(int i=Math.max(0,a.length()-SUPPRESS_LIMIT+1);i<a.length();i++)if(!String.valueOf(a.opt(i)).equals(key))o.put(a.opt(i));o.put(entry);kvSet("suppress_"+kind,o.toString());forgotten.suppressVersions(getWritableDatabase());}
 synchronized void deleteBoardItem(String part,String name)throws Exception{
  deleteBoardItem(part,name,null);
 }
 synchronized void deleteBoardItem(String part,String name,String state)throws Exception{
  JSONObject b=board(),hit=null;
  JSONArray rows=b.optJSONArray(part), keep=new JSONArray();
  for(int i=0;rows!=null && i<rows.length();i++){
   JSONObject row=rows.getJSONObject(i);
   if(row.optString("name").equals(name) && (state==null || row.optString("state").equals(state))){
    if(hit!=null)throw new IllegalArgumentException("AMBIGUOUS_BOARD_ITEM");
    hit=row;
   }else keep.put(row);
  }
  if(hit==null)throw new IllegalArgumentException(context.getString(R.string.error_board_changed));
  b.put(part,keep);
  JSONObject rule=Privacy.boardRule(name,hit.optString("state"));
  // Free-form state selects a row for this edit only. If two rows have no
  // distinct occurrence key, a persistent rule would also erase its sibling.
  if(!Privacy.matchesRemainingRow(rule,b))suppress("board",rule);
  saveBoard(Math.max(now(),boardTime(Long.MAX_VALUE)+1),b);
  bumpDerived();
  markRevoked();
 }
 /** kind: me (item is the entry), person (item is the name), or note (item is the name; note is the note/date). */
 synchronized void deleteProfileItem(String kind,String item,String note)throws Exception{
  JSONObject p=profileAt(now());boolean hit=false;
  if(kind.equals("me")){JSONArray a=p.optJSONArray("me"),o=new JSONArray();for(int i=0;a!=null&&i<a.length();i++){JSONObject x=a.getJSONObject(i);if(!hit&&x.optString("item").equals(item)){hit=true;continue;}o.put(x);}p.put("me",o);if(hit)suppress("profile",new JSONObject().put("kind","me").put("item",bounded(item,200)));}
  else{JSONArray a=p.optJSONArray("people"),o=new JSONArray();
   for(int i=0;a!=null&&i<a.length();i++){JSONObject x=a.getJSONObject(i);if(hit||!x.optString("name").equals(item)){o.put(x);continue;}
    if(kind.equals("person")){hit=true;continue;}
    JSONArray notes=x.optJSONArray("notes"),keep=new JSONArray();for(int k=0;notes!=null&&k<notes.length();k++){if(!hit&&notes.optString(k).equals(note)){hit=true;continue;}keep.put(notes.optString(k));}
    JSONArray dates=x.optJSONArray("dates"),keepD=new JSONArray();for(int k=0;dates!=null&&k<dates.length();k++){if(!hit&&dates.optString(k).equals(note)){hit=true;continue;}keepD.put(dates.optString(k));}
    o.put(new JSONObject(x.toString()).put("notes",keep).put("dates",keepD));}
   p.put("people",o);if(hit)suppress("profile",kind.equals("person")?new JSONObject().put("kind","person").put("name",bounded(item,60)):new JSONObject().put("kind","note").put("name",bounded(item,60)).put("note",bounded(note,200)));}
  if(!hit)throw new IllegalArgumentException(context.getString(R.string.error_card_changed));saveProfile(Math.max(now(),profileTime(Long.MAX_VALUE)+1),p);bumpDerived();markRevoked();
 }
 /** Forgets every board and user-card version and rebuilds both from the remaining records at the next organize. */
 synchronized void clearDerived()throws Exception{invalidateDerived(0);markRevoked();}
 /** The user removed or corrected something the assistant may already have seen; the assistant is told on its next turn (HarnessContext). */
 void markRevoked(){kvSet("revokedAt",""+System.currentTimeMillis());}
 long revokedAt(){try{return Long.parseLong(kvGet("revokedAt","0"));}catch(NumberFormatException bad){return 0;}}
 /** Board and card versions written at or after `since` may contain what was just deleted or corrected: drop them, rewind the organizer to the newest version before it, and ask for a rebuild. */
 synchronized void invalidateDerived(long since)throws Exception{
  SQLiteDatabase d=getWritableDatabase();d.beginTransaction();try{
   d.delete("boards","t>=?",new String[]{""+since});d.delete("profiles2","t>=?",new String[]{""+since});
   d.execSQL("DELETE FROM gen_jobs WHERE state NOT IN ('queued','running')");
   long b=through(d,"boards"),p=through(d,"profiles2");
   kvSetIn(d,"boardCursor",""+b);kvSetIn(d,"profile2Cursor",""+p);kvSetIn(d,"rebuildPending","1");kvSetIn(d,"derivedGen",""+(derivedGen()+1));
   d.setTransactionSuccessful();}finally{d.endTransaction();}
  Recall.clearProfileCache();changed();
 }
 /** How far the newest remaining version had read (the "through" it was saved with; older versions: their time). */
 static long through(SQLiteDatabase d,String table){try(Cursor c=d.rawQuery("SELECT t,data FROM "+table+" ORDER BY t DESC LIMIT 1",null)){if(!c.moveToFirst())return 0;try{return new JSONObject(c.getString(1)).optLong("through",c.getLong(0));}catch(Exception bad){return c.getLong(0);}}}
 /** Bumped whenever the user deletes or corrects something the board or card may hold; an organize run that started before it does not save. */
 synchronized long derivedGen(){return Long.parseLong(kvGet("derivedGen","0"));}
 synchronized void bumpDerived(){kvSet("derivedGen",""+(derivedGen()+1));}
 synchronized void commitDerived(String kind,long gen,long t,JSONObject data,long through)throws Exception{
  if(gen!=derivedGen())throw new IllegalStateException(context.getString(R.string.error_derived_changed_while_organizing));
  if(data!=null){if(kind.equals("board"))saveBoard(t,data);else saveProfile(t,data);}
  kvSet(kind.equals("board")?"boardCursor":"profile2Cursor",""+through);
 }
 synchronized void organized(long gen){prefs.edit().putLong("organizedAt",System.currentTimeMillis()).putLong("organizeFailedAt",0).apply();if(gen==derivedGen())kvSet("rebuildPending","0");}
 static void kvSetIn(SQLiteDatabase d,String k,String v){d.execSQL("INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",new Object[]{k,v});}
 // Organization jobs: token plus readback; model requests go only through Assistant Broker.
 synchronized String kvGet(String k,String def){try(Cursor c=getReadableDatabase().rawQuery("SELECT v FROM kv WHERE k=?",new String[]{k})){return c.moveToFirst()?c.getString(0):def;}}
 synchronized void kvSet(String k,String v){getWritableDatabase().execSQL("INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",new Object[]{k,v});}
 // A message prompt belongs to its live capture. Never persist it in the generic
 // job queue or let a restarted process send it without the originating permission.
 private record PendingPrompt(Proactive.Capture capture,String input){}
 private final Map<String,PendingPrompt> livePrompts=new HashMap<>();
 JSONObject generate(String kind,String input)throws Exception{return generate(kind,input,null);}
 JSONObject generate(String kind,String input,Proactive.Capture capture)throws Exception{
  String token=queueGeneration(kind,input,capture);
  try{
   BrokerClient.call("generate",new JSONObject().put("token",token).put("kind",kind));
   long deadline=android.os.SystemClock.elapsedRealtime()+8*60000L;
   while(android.os.SystemClock.elapsedRealtime()<deadline){
    Thread.sleep(800);
    synchronized(this){
     if(capture!=null&&!capture.current(this))throw new java.util.concurrent.CancellationException();
     try(Cursor c=getReadableDatabase().rawQuery("SELECT state,result FROM gen_jobs WHERE token=?",new String[]{token})){
      if(!c.moveToFirst())throw new IllegalStateException(context.getString(R.string.error_organize_batch_lost));
      if(!"done".equals(c.getString(0)))continue;
      JSONObject r=new JSONObject(c.getString(1));
      if(!r.optBoolean("ok"))throw new IllegalStateException(r.optString("message",context.getString(R.string.error_organize_failed)));
      return r;
     }
    }
   }
   throw new IllegalStateException(context.getString(R.string.error_organize_timeout));
  }finally{finishGeneration(token);}
 }
 synchronized String queueGeneration(String kind,String input,Proactive.Capture capture){
  if(capture!=null&&!capture.current(this))throw new java.util.concurrent.CancellationException();
  String token=UUID.randomUUID().toString();
  var db=getWritableDatabase();
  db.execSQL("DELETE FROM gen_jobs WHERE created<?",new Object[]{System.currentTimeMillis()-86400000L});
  ContentValues v=new ContentValues();
  v.put("token",token);v.put("kind",kind);v.put("input",capture==null?input:"");
  v.put("created",System.currentTimeMillis());v.put("state","queued");
  db.insertOrThrow("gen_jobs",null,v);
  if(capture!=null)livePrompts.put(token,new PendingPrompt(capture,input));
  return token;
 }
 synchronized void finishGeneration(String token){
  livePrompts.remove(token);
  getWritableDatabase().delete("gen_jobs","token=?",new String[]{token});
 }
 JSONObject jobInput(String token)throws Exception{
  // A receipt is resolved under the store lock. Never hold it while waiting.
  while(true){
   java.util.concurrent.CompletableFuture<InvitationConflicts.Route> receipt;
   synchronized(this){
    PendingPrompt prompt=livePrompts.get(token);
    receipt=prompt==null?null:prompt.capture.pendingReceipt();
    if(receipt==null)return readJobInput(token);
   }
   receipt.get();
  }
 }
 private JSONObject readJobInput(String token)throws Exception{
  try(Cursor c=getReadableDatabase().rawQuery("SELECT kind,input,state FROM gen_jobs WHERE token=?",new String[]{token})){
   if(!c.moveToFirst()||!(c.getString(2).equals("queued")||c.getString(2).equals("running")))
    throw new IllegalStateException(context.getString(R.string.error_organize_batch_expired));
   String input=c.getString(1);
   var pending=livePrompts.get(token);
   if(pending!=null){
    if(!pending.capture.current(this))throw new java.util.concurrent.CancellationException();
    input=pending.input;
   }else if(input.isEmpty() && ("nudge".equals(c.getString(0))||"check".equals(c.getString(0))))
    throw new IllegalStateException(context.getString(R.string.error_organize_batch_expired));
   getWritableDatabase().execSQL("UPDATE gen_jobs SET state='running' WHERE token=?",new Object[]{token});
   return new JSONObject().put("kind",c.getString(0)).put("input",input).put("model",organizeModel());
  }
 }
 synchronized void jobResult(String token,JSONObject result){getWritableDatabase().execSQL("UPDATE gen_jobs SET state='done',result=? WHERE token=? AND state IN ('queued','running')",new Object[]{result.toString(),token});}
 /** "" recommended models per task, "system" the Taku AI text model, or a model id. */
 String organizeModel(){return prefs.getString("organizeModel","");}
 long usageTotal(){return prefs.getLong("usage_graph",0)+prefs.getLong("usage_board",0)+prefs.getLong("usage_profile2",0);}
 /** One finished organize run: tokens it used and the models that served it, for the settings page. */
 synchronized void organizeRun(long tokensBefore,long at){
  java.util.Set<String> m=new java.util.LinkedHashSet<>();for(String k:new String[]{"graph","board","profile2"}){String x=prefs.getString("runModel_"+k,"");if(!x.isEmpty())m.add(x);}
  if(m.isEmpty())return;   // A run without new content or model calls must not replace the previous record.
  prefs.edit().putLong("lastOrganizeTokens",Math.max(0,usageTotal()-tokensBefore)).putLong("lastOrganizeAt",at).putString("lastOrganizeModels",String.join(" / ",m)).putString("lastOrganizeSource",prefs.getString("runSource","")).remove("runModel_graph").remove("runModel_board").remove("runModel_profile2").remove("runSource").apply();
 }
 synchronized void addUsage(String kind,JSONObject r){
  JSONObject u=r.optJSONObject("usage");long n=0;if(u!=null){JSONObject t=u.optJSONObject("total");n=t!=null?t.optLong("totalTokens"):u.optLong("totalTokens");}
  prefs.edit().putLong("usage_"+kind,prefs.getLong("usage_"+kind,0)+n).putLong("runs_"+kind,prefs.getLong("runs_"+kind,0)+1).putString("model_"+kind,r.optString("model")).putString("runModel_"+kind,r.optString("model")).putString("runSource",r.optString("modelSource",prefs.getString("runSource",""))).apply();
 }
 /** Internal library browsing only. The signed Agent API caps search at 50. */
 synchronized JSONObject browse(String query,String category,String source,int limit,int offset)throws Exception{
  return browse(query,category,source,limit,offset,true);
 }
 /** What an assistant may be shown. Records kept for local management only are left out. */
 private static final String RECALLABLE="id NOT IN (SELECT id FROM recall_exclusions)";
 private JSONObject browse(String query,String category,String source,int limit,int offset,boolean local)throws Exception{
  if(query.length()>500)throw new IllegalArgumentException(context.getString(R.string.error_query_too_long));prune();List<String> args=new ArrayList<>();StringBuilder where=new StringBuilder(local?"1=1":RECALLABLE);
  for(String token:query.trim().split("\\s+")){if(token.isEmpty())continue;where.append(" AND (body LIKE ? ESCAPE '\\' OR head LIKE ? ESCAPE '\\' OR title LIKE ? ESCAPE '\\' OR category LIKE ? ESCAPE '\\')");String t="%"+token.replace("\\","\\\\").replace("%","\\%").replace("_","\\_")+"%";args.add(t);args.add(t);args.add(t);args.add(t);}
  if(!category.isEmpty()){where.append(" AND category=?");args.add(category);}
  if(!source.isEmpty()){where.append(" AND source=?");args.add(source);}
  String[] selection=args.toArray(new String[0]);int count;
  try(Cursor c=getReadableDatabase().rawQuery("SELECT COUNT(*) FROM memories WHERE "+where,selection)){c.moveToFirst();count=c.getInt(0);}
  JSONArray a=new JSONArray();String page=Math.max(0,offset)+","+Math.max(1,Math.min(100,limit));
  try(Cursor c=getReadableDatabase().query("memories",null,where.toString(),selection,null,null,"last_seen DESC,id DESC",page)){while(c.moveToNext()){JSONObject o=row(c);o.put("text",visible(o.optString("title"),o.optString("head"),o.optString("body")));a.put(o);}}
  return new JSONObject().put("items",a).put("total",count);
 }
 /** Records last seen since {@code from}, newest first: Taku conversation turns, screen captures, or both when null. */
 synchronized JSONArray recent(Boolean chats,long from,int limit,int offset,boolean local)throws Exception{
  prune();
  String kind=chats==null?"":chats?" AND source='"+ChatTurn.SOURCE+"'":" AND source<>'"+ChatTurn.SOURCE+"'";
  JSONArray rows=new JSONArray();
  try(Cursor c=getReadableDatabase().rawQuery("SELECT 'e'||rowid AS ref,* FROM memories WHERE last_seen>=?"+kind
          +(local?"":" AND "+RECALLABLE)+" ORDER BY last_seen DESC,id DESC LIMIT ? OFFSET ?",
          new String[]{Long.toString(from),Integer.toString(limit),Integer.toString(offset)})){
   while(c.moveToNext()){
    JSONObject record=row(c);
    rows.put(record.put("text",visible(record.optString("title"),record.optString("head"),record.optString("body"))));
   }
  }
  return rows;
 }
 synchronized List<String> recordedSources(){pruneExpired();List<String> result=new ArrayList<>();try(Cursor c=getReadableDatabase().rawQuery("SELECT DISTINCT source FROM memories ORDER BY source",null)){while(c.moveToNext())result.add(c.getString(0));}return result;}
 synchronized JSONArray suggestionRecords()throws Exception{pruneExpired();JSONArray a=new JSONArray();try(Cursor c=getReadableDatabase().rawQuery("SELECT * FROM memories WHERE task_id<>'' OR suggested_at>0 ORDER BY last_seen DESC,id DESC LIMIT 1000",null)){while(c.moveToNext())a.put(row(c));}return a;}
 // Keep the old version in local management. An edit may make the new revision
 // readable, but must not restore a previously excluded version through history.
 void replaceContent(SQLiteDatabase db,JSONObject old,String title,String body,boolean localHistory)throws Exception{
  String id=old.getString("id");
  int revision=old.getInt("revision");
  long now=System.currentTimeMillis();
  String prior=old.optString("lines").isEmpty()?old.getString("text"):fullText(old.getString("lines"));
  db.execSQL("INSERT INTO revisions(id,revision,title,body,at,local_only) VALUES(?,?,?,?,?,?)",
          new Object[]{id,revision,old.getString("title"),prior,now,localHistory?1:0});
  StringJoiner keys=new StringJoiner(",");
  for(String line:body.split("\n",-1)){
   String key=Delta.key(line);
   keys.add(key);
   db.execSQL("INSERT OR IGNORE INTO line_store(k,x) VALUES(?,?)",new Object[]{key,line});
  }
  db.execSQL("UPDATE memories SET title=?,body=?,head='',fresh=?,lines=?,revision=revision+1,last_seen=?,"
          +"analysis='corrected',decision='none',suggested_at=0 WHERE id=?",
          new Object[]{title,body,body,keys.toString(),now,id});
  explicit.captureAt(db,id,revision+1);
  db.execSQL("DELETE FROM revisions WHERE id=? AND revision<?",new Object[]{id,revision-4});
  releaseLines(db,Arrays.asList(old.optString("lines").split(",")));
  db.delete("analysis_queue","id=?",new String[]{id});
  db.delete("vectors","id=?",new String[]{id});
  Recall.removeVector(id);
  recentPages.clear();
  embedLater(id,Recall.evidenceText(title,"",body),old.getLong("first_seen"));
 }
 /** Text someone typed or dictated into memory: numbers masked, credentials refused with the reason the editor shows. */
 String accepted(String text){
  if(SensitiveText.secret(text))throw new IllegalArgumentException(context.getString(R.string.explicit_sensitive));
  return SensitiveText.mask(text);
 }
 synchronized JSONObject update(String id,int revision,String title,String body)throws Exception{
  title=accepted(title);
  body=accepted(body);
  if(body.isBlank()||body.length()>8000||title.isBlank()||title.length()>100)
   throw new IllegalArgumentException(context.getString(R.string.error_invalid_content));
  JSONObject old=read(id,false);
  if(old.getInt("revision")!=revision)throw new IllegalStateException(context.getString(R.string.error_memory_changed));
  boolean excluded=!validity(now()).allows(id,true);
  if(excluded && ForgetPolicy.value(old.getString("text")).equals(ForgetPolicy.value(body))
          || forgotten.matches(body))throw new IllegalArgumentException("MEMORY_FORGOTTEN");
  SQLiteDatabase db=getWritableDatabase();
  db.beginTransaction();
  try{
   replaceContent(db,old,title,body,excluded);
   db.delete("recall_exclusions","id=?",new String[]{id});
   purgeNodes(db,Set.of(old.getString("ref")),Set.of(id),false);
   invalidateDerived(old.getLong("first_seen"));
   markRevoked();
   db.setTransactionSuccessful();
  }finally{db.endTransaction();invalidateGraph();}
  changed();
  ObservationService.withdraw(id);
  return readRow(id,true,false);
 }
 /** An explicit edit remains available while queries are off, but cannot return old evidence. */
 synchronized JSONObject updateFromOpenAccess(JSONObject p)throws Exception{
  JSONObject result=update(p.getString("id"),p.getInt("revision"),p.getString("title"),p.getString("body"));
  return granted("queryEnabled")?result:new JSONObject().put("id",result.getString("id")).put("revision",result.getInt("revision"));
 }
 /** How long a deleted record can still be restored. */
 static final long UNDO_MS=NotebookStore.UNDO_MS;
 // The view hides a deleted record from every query. These methods are the only ones that look past it.
 private static final String STORED="memories"+SealedTables.SUFFIX;
 /** Hidden at once, with everything derived from it; removed for good when the undo period ends. */
 synchronized void delete(String id)throws Exception{
  JSONObject old=readRow(id,false);SQLiteDatabase d=getWritableDatabase();d.beginTransaction();
  try{
   // The same content must not be captured again while this copy is hidden, or come back as a new record afterwards.
   d.execSQL("INSERT OR REPLACE INTO forgotten(digest,until_at) VALUES(?,?)",new Object[]{old.getString("digest"),System.currentTimeMillis()+30*86400000L});
   d.delete("vectors","id=?",new String[]{id});d.delete("analysis_queue","id=?",new String[]{id});
   purgeNodes(d,Set.of(old.getString("ref")),Set.of(),false);
   invalidateDerived(old.getLong("first_seen"));
   d.execSQL("UPDATE "+STORED+" SET deleted_at=? WHERE id=?",new Object[]{System.currentTimeMillis(),id});
   explicit.captureGone(d,id,true);
   markRevoked();
   d.setTransactionSuccessful();
  }finally{d.endTransaction();}
  recentPages.clear();Recall.removeVector(id);invalidateGraph();changed();ObservationService.withdraw(id);
 }
 synchronized void restore(String id)throws Exception{
  requireId(id);SQLiteDatabase d=getWritableDatabase();
  if(android.database.DatabaseUtils.longForQuery(d,"SELECT count(*) FROM "+STORED+" WHERE id=? AND deleted_at>?",new String[]{id,Long.toString(System.currentTimeMillis()-UNDO_MS)})==0)
   throw new IllegalArgumentException("MEMORY_NOT_RESTORABLE");
  JSONObject back;d.beginTransaction();
  try{
   d.execSQL("UPDATE "+STORED+" SET deleted_at=NULL WHERE id=?",new Object[]{id});
   back=readRow(id,false);
   explicit.captureAt(d,id,back.getInt("revision"));
   d.delete("forgotten","digest=?",new String[]{back.getString("digest")});
   // Its facts were withdrawn with it. Ask for them to be derived again.
   JSONArray redo=graphRedo();redo.put(id);kvSetIn(d,"graphRedo",redo.toString());
   invalidateDerived(back.getLong("first_seen"));
   d.setTransactionSuccessful();
  }finally{d.endTransaction();}
  embedLater(id,Recall.evidenceText(back.getString("title"),back.getString("head"),back.getString("body")),back.getLong("first_seen"));
  invalidateGraph();changed();
 }
 /** Drops lines no stored record refers to any more. A deleted record keeps its own until its undo period ends. */
 private void releaseLines(SQLiteDatabase d,Collection<String> candidates){
  Set<String> unused=new HashSet<>(candidates);unused.remove("");
  if(unused.isEmpty())return;
  try(Cursor c=sealed.stored(d,"memories","lines")){while(!unused.isEmpty()&&c.moveToNext())unused.removeAll(Arrays.asList(c.getString(0).split(",")));}
  for(String k:unused)d.delete("line_store","k=?",new String[]{k});
 }
 private void purgeDeleted(SQLiteDatabase d){
  List<String> ids=new ArrayList<>();
  try(Cursor c=d.rawQuery("SELECT id FROM "+STORED+" WHERE deleted_at<=?",new String[]{Long.toString(System.currentTimeMillis()-UNDO_MS)})){while(c.moveToNext())ids.add(c.getString(0));}
  if(ids.isEmpty())return;
  d.beginTransaction();
  try{
   for(String id:ids){d.delete("revisions","id=?",new String[]{id});d.delete(STORED,"id=?",new String[]{id});}
   List<String> held=new ArrayList<>();
   try(Cursor c=d.rawQuery("SELECT k FROM line_store"+SealedTables.SUFFIX,null)){while(c.moveToNext())held.add(c.getString(0));}
   releaseLines(d,held);
   d.setTransactionSuccessful();
  }finally{d.endTransaction();}
 }
 /** Automatic records and what was derived from them. Saved memories, plans, settings and the saved library stay. */
 synchronized JSONObject clearCaptures()throws Exception{
  SQLiteDatabase d=getWritableDatabase();int removed;List<Long> shown=new ArrayList<>();
  // Captures, analyses and prompts already on their way carry the old numbers and are dropped when they arrive.
  if(!prefs.edit().putLong("generation",prefs.getLong("generation",0)+1).putLong("analysisGeneration",prefs.getLong("analysisGeneration",0)+1).commit())
   throw new IllegalStateException(context.getString(R.string.error_settings_not_saved));
  d.beginTransaction();
  try{
   removed=(int)android.database.DatabaseUtils.queryNumEntries(d,"memories");
   // Home may be out of reach now, so the cards to take down are written down as already expired.
   JSONObject due=ProactiveNotice.expiringCards(this);
   for(String card:ProactiveNotice.onHome(this,due))due.put(card,0);
   kvSetIn(d,"feedExpiring",due.toString());kvSetIn(d,"feedBriefCard","");
   try(Cursor c=d.rawQuery("SELECT id FROM nudges",null)){while(c.moveToNext())shown.add(c.getLong(0));}
   reserveNodeIds(d);
   for(String table:new String[]{"revisions",STORED,"vectors","nodes","line_store","line_pairs","analysis_queue","boards","profiles2","gen_jobs","observation_copies","nudges"})d.delete(table,null,null);
   kvSetIn(d,"graphRedo","[]");
   kvSetIn(d,"clearGeneration",""+(clearGeneration()+1));
   explicit.captureGone(d,null,false);
   invalidateDerived(0);markRevoked();
   d.setTransactionSuccessful();
  }finally{d.endTransaction();}
  cleared=-1;
  recentPages.clear();pairCache.clear();reminders.lines=null;livePrompts.clear();reminderGrants.clear();
  Recall.resetVectors();invalidateGraph();changed();
  for(long id:shown)ProactiveNotice.settle(context,id);
  ProactiveNotice.sweepNow(context,this);
  ObservationService.policyChanged();
  if(chatsOn())tellBroker();
  return new JSONObject().put("removed",removed);
 }
 // Kept in memory because the notification listener reads it without waiting for the store.
 private volatile long cleared=-1;
 /** How often automatic records have been cleared. What was written from them before is not sent any more. */
 long clearGeneration(){
  long known=cleared;
  if(known>=0)return known;
  synchronized(this){return cleared=Long.parseLong(kvGet("clearGeneration","0"));}
 }
 enum Removal { FORGOTTEN, PROMOTED, EXPIRED }
 synchronized void forget(String id)throws Exception{remove(id,Removal.FORGOTTEN);}
 /** Before any node is deleted: remember the next free id, so a later node never takes a deleted node's id. */
 void reserveNodeIds(SQLiteDatabase d){try(Cursor c=d.rawQuery("SELECT COALESCE(MAX(CAST(SUBSTR(nid,2) AS INTEGER)),-1)+1 FROM nodes",null)){c.moveToFirst();int n=c.getInt(0);if(n>Integer.parseInt(kvGet("nextNid","0")))kvSetIn(d,"nextNid",""+n);}}
 private record GraphVersion(int version, JSONObject data) {}

 // Deleting a supplement can expose a still-valid earlier version. Deleting a
 // correction, cancellation or unsupported revision must not promote old evidence.
 private void projectAfterRemoval(SQLiteDatabase db,String nid,GraphVersion latest,GraphVersion survivor,
                                  Set<String> removed,Set<String> redo,Set<String> historical)throws Exception{
  Set<String> remaining=Recall.strings(latest.data.optJSONArray("evidence"));
  remaining.removeAll(removed);
  Set<String> live=MemoryValidity.active(latest.data)?MemoryValidity.support(latest.data):new HashSet<>();
  live.retainAll(remaining);
  Set<String> retired=new LinkedHashSet<>(remaining);
  retired.removeAll(live);
  historical.addAll(retired);

  Set<String> previous=survivor!=null && MemoryValidity.active(survivor.data)
          ? MemoryValidity.support(survivor.data) : Set.of();
  boolean keepPrior=!previous.isEmpty() && live.containsAll(previous);
  if(keepPrior)live.removeAll(previous);
  redo.addAll(live);
  Set<String> kept=survivor==null?Set.of():Recall.strings(survivor.data.optJSONArray("evidence"));
  if(keepPrior && kept.containsAll(retired))return;
  if(survivor==null && retired.isEmpty())return;

  long at=now();
  if(survivor!=null && (keepPrior || retired.containsAll(kept))){
   // Preserve a wholly supported supplement or a wholly historical version.
   // No removed data is copied from the latest version.
   Set<String> lineage=new LinkedHashSet<>(retired);
   lineage.addAll(kept);
   JSONObject prior=survivor.data.put("t",at).put("evidence",new JSONArray(lineage));
   if(keepPrior)prior.put("support",new JSONArray(previous));
   else if(MemoryValidity.active(prior))prior.put("status","superseded").put("support",new JSONArray());
   db.execSQL("INSERT INTO nodes(nid,ver,t,data,v) SELECT nid,?,?,?,v FROM nodes WHERE nid=? AND ver=?",
           new Object[]{latest.version+1,at,prior.toString(),nid,survivor.version});
  }else{
   // Keep only historical references here. A surviving subset of current
   // sources remains searchable while the organizer rebuilds the fact.
   JSONObject marker=new JSONObject().put("t",at).put("hidden",true).put("status","superseded")
           .put("evidence",new JSONArray(retired)).put("support",new JSONArray());
   db.execSQL("INSERT INTO nodes(nid,ver,t,data) VALUES(?,?,?,?)",new Object[]{nid,latest.version+1,at,marker.toString()});
  }
 }

 /** Remove affected revisions together so copies never enqueue one another for rebuilding. */
 void purgeNodes(SQLiteDatabase d, Set<String> refs, Set<String> corrected, boolean forgetFacts)throws Exception{
  reserveNodeIds(d);
  Set<String> editedRefs=new HashSet<>();
  for(String id:corrected)editedRefs.add(readRow(id,false).getString("ref"));
  Map<String,List<GraphVersion>> byNode=new LinkedHashMap<>();
  try(Cursor c=d.rawQuery("SELECT nid,ver,data FROM nodes ORDER BY nid,ver",null)){
   while(c.moveToNext())byNode.computeIfAbsent(c.getString(0),k->new ArrayList<>())
           .add(new GraphVersion(c.getInt(1),new JSONObject(c.getString(2))));
  }
  Set<String> redo=new LinkedHashSet<>(), historical=new HashSet<>();
  for(var entry:byNode.entrySet()){
   String nid=entry.getKey();
   List<GraphVersion> versions=entry.getValue();
   GraphVersion latest=versions.get(versions.size()-1), survivor=null;
   for(GraphVersion version:versions){
    Set<String> evidence=Recall.strings(version.data.optJSONArray("evidence"));
    if(Collections.disjoint(evidence,refs)){
     survivor=version;
     continue;
    }
    // A mixed document can still support other facts after redaction.
    if(forgetFacts && refs.containsAll(evidence) && Collections.disjoint(evidence,editedRefs))
        forgotten.rememberFact(d,version.data);
    d.delete("nodes","nid=? AND ver=?",new String[]{nid,Integer.toString(version.version)});
   }
   if(survivor!=latest)projectAfterRemoval(d,nid,latest,survivor,refs,redo,historical);
  }
  // A previous rebuild request must not bring a now-retired observation back.
  // Another affected fact may still independently need the same source.
  historical.removeAll(redo);
  Set<String> queue=Recall.strings(graphRedo());
  queue.removeAll(refsToIds(new JSONArray(historical)));
  queue.addAll(refsToIds(new JSONArray(redo)));
  queue.addAll(corrected);
  kvSetIn(d,"graphRedo",new JSONArray(queue).toString());
 }
 synchronized JSONArray graphRedo()throws Exception{return new JSONArray(kvGet("graphRedo","[]"));}
 synchronized void graphRedone(Collection<String> ids)throws Exception{JSONArray a=graphRedo(),o=new JSONArray();for(int i=0;i<a.length();i++)if(!ids.contains(a.optString(i)))o.put(a.optString(i));kvSet("graphRedo",o.toString());}
 /** Removes a record and everything derived only from it: its vector, lines no other record holds, and graph nodes it alone supported. */
 synchronized void remove(String id, Removal reason)throws Exception{
  boolean tombstone = reason != Removal.EXPIRED;
  JSONObject old=readRow(id,false);String ref=old.getString("ref");SQLiteDatabase d=getWritableDatabase();d.beginTransaction();try{
   if(reason == Removal.FORGOTTEN){
    String text=old.optString("lines").isEmpty()?old.getString("body"):fullText(old.getString("lines"));
    if ("notification".equals(old.optString("page")) && !old.optString("body").isBlank()
            && old.optString("title").equals(old.optString("head"))) text=old.getString("body");
    forgotten.forget(text,id,ref);
   }
   if(tombstone){
    ContentValues v=new ContentValues();v.put("digest",old.getString("digest"));v.put("until_at",System.currentTimeMillis()+30*86400000L);d.insertWithOnConflict("forgotten",null,v,SQLiteDatabase.CONFLICT_REPLACE);}
   d.delete("revisions","id=?",new String[]{id});d.delete("memories","id=?",new String[]{id});d.delete("analysis_queue","id=?",new String[]{id});d.delete("vectors","id=?",new String[]{id});
   releaseLines(d,Arrays.asList(old.optString("lines").split(",")));
   explicit.captureGone(d,id,reason==Removal.FORGOTTEN);
   if(tombstone){
    if(reason==Removal.PROMOTED)purgeNodes(d,Set.of(ref),Set.of(),false);
    invalidateDerived(old.getLong("first_seen"));
    markRevoked();
   }
   else{   // Retention expiry removes references and nodes supported only by this record, without daily graph rebuilds.
    List<String[]> touched=new ArrayList<>();try(Cursor c=d.rawQuery("SELECT nid,ver,data FROM nodes",null)){while(c.moveToNext()){JSONObject v=new JSONObject(c.getString(2));if(Recall.strings(v.optJSONArray("evidence")).contains(ref))touched.add(new String[]{c.getString(0),""+c.getInt(1),c.getString(2)});}}
    Set<String> drop=new HashSet<>();
    for(String[] n:touched){JSONObject v=new JSONObject(n[2]);LinkedHashSet<String> ev=new LinkedHashSet<>(Recall.strings(v.optJSONArray("evidence")));ev.remove(ref);if(ev.isEmpty())drop.add(n[0]);else{v.put("evidence",new JSONArray(ev));
      if (v.has("support")) {
       Set<String> support = MemoryValidity.support(v);
       support.remove(ref);
       v.put("support", new JSONArray(support));
      }
      d.execSQL("UPDATE nodes SET data=? WHERE nid=? AND ver=?",new Object[]{v.toString(),n[0],n[1]});}}
    if(!drop.isEmpty())reserveNodeIds(d);for(String nid:drop)d.delete("nodes","nid=?",new String[]{nid});
   }
   d.setTransactionSuccessful();}finally{d.endTransaction();}
  recentPages.clear();Recall.removeVector(id);invalidateGraph();
  changed();ObservationService.withdraw(id);
 }
 synchronized boolean analyzed(String id,int revision,long generation,String model,String category,double score,String decision,double confidence,String error)throws Exception{
  if(!prefs.getBoolean("analysisEnabled",false)||generation!=prefs.getLong("generation",0))return false;
  JSONObject r;try{r=read(id,false);}catch(IllegalArgumentException gone){return false;}
  if(r.getInt("revision")!=revision||!sourceAllowed(r.getString("source")))return false;
  ContentValues v=new ContentValues();v.put("analysis",error.isEmpty()?"ready":"error");v.put("model",model);v.put("category",category);v.put("score",score);v.put("decision",decision);v.put("confidence",confidence);
  boolean offer=error.isEmpty()&&actionable(decision)&&confidence>=.75&&granted("proactive")&&granted("queryEnabled");
  v.put("suggested_at",offer?System.currentTimeMillis():0);getWritableDatabase().update("memories",v,"id=? AND revision=?",new String[]{id,""+revision});changed();return offer;
 }
 synchronized JSONObject reserve(String id,int revision,String task)throws Exception{
  JSONObject r=read(id,false);if(!r.getString("task_id").isEmpty())return r;
  if(!task.matches("[0-9]{13,17}"))throw new IllegalArgumentException(context.getString(R.string.error_invalid_task_id));
  if(!sourceAllowed(r.getString("source"))||!granted("analysisEnabled")||!granted("proactive")||!granted("queryEnabled")||!r.getString("model").equals(effectiveModel())||r.getInt("revision")!=revision||!actionable(r.getString("decision"))||r.getDouble("confidence")<.75||r.getLong("suggested_at")==0||System.currentTimeMillis()-r.getLong("suggested_at")>300000)throw new IllegalStateException(context.getString(R.string.error_suggestion_expired));
  ContentValues v=new ContentValues();v.put("task_id",task);v.put("task_state","reserved");getWritableDatabase().update("memories",v,"id=? AND task_id=''",new String[]{id});changed();return read(id,false);
 }
 synchronized void task(String id,String task,String state)throws Exception{requireId(id);ContentValues v=new ContentValues();v.put("task_state",bounded(state,80));
  String changes="id=? AND task_id=? AND task_state<>?";String[] args={id,task,bounded(state,80)};
  if(android.database.DatabaseUtils.queryNumEntries(getReadableDatabase(),"memories",changes,args)==0)return;
  getWritableDatabase().update("memories",v,changes,args);changed();}
 synchronized boolean acquireAnalysisBudget(){
  long now=System.currentTimeMillis(),start=prefs.getLong("analysisHourStart",0),last=prefs.getLong("analysisLast",0);int count=prefs.getInt("analysisCount",0);
  if(now-start>=3600000||start==0){start=now;count=0;}
  if(now-last<15000||count>=60)return false;
  return prefs.edit().putLong("analysisHourStart",start).putLong("analysisLast",now).putInt("analysisCount",count+1).commit();
 }
 synchronized JSONObject status()throws Exception{JSONObject r=config();prune();try(Cursor c=getReadableDatabase().rawQuery("SELECT COUNT(*) FROM memories",null)){c.moveToFirst();r.put("count",c.getInt(0));}cleanQueue();try(Cursor c=getReadableDatabase().rawQuery("SELECT COUNT(*),COALESCE(SUM(CASE WHEN lease<>'' THEN 1 ELSE 0 END),0) FROM analysis_queue",null)){c.moveToFirst();r.put("analysisQueued",c.getInt(0)).put("analysisInFlight",c.getInt(1));}int vectors=0,nodes=0,versions=0,lines=0;SQLiteDatabase rd=getReadableDatabase();try(Cursor c=rd.rawQuery("SELECT (SELECT COUNT(*) FROM vectors),(SELECT COUNT(DISTINCT nid) FROM nodes),(SELECT COUNT(*) FROM nodes),(SELECT COUNT(*) FROM line_store)",null)){c.moveToFirst();vectors=c.getInt(0);nodes=c.getInt(1);versions=c.getInt(2);lines=c.getInt(3);}
  r.put("vectors",vectors).put("graphNodes",nodes).put("graphVersions",versions).put("lines",lines).put("lastError",prefs.getString("lastFailure","")).put("errors",prefs.getLong("errors",0)).put("organizing",Organizer.running).put("organizerState",Organizer.state).put("embedder",Recall.embedder!=null?"ready":Recall.embedderError.isEmpty()?"loading":Recall.embedderError).put("boardUpdated",boardTime(now())).put("profileUpdated",profileTime(now())).put("rebuildPending",kvGet("rebuildPending","0").equals("1")).put("organizedAt",prefs.getLong("organizedAt",0))
   .put("usage",new JSONObject().put("graph",prefs.getLong("usage_graph",0)).put("board",prefs.getLong("usage_board",0)).put("profile",prefs.getLong("usage_profile2",0)).put("graphRuns",prefs.getLong("runs_graph",0)).put("boardRuns",prefs.getLong("runs_board",0)).put("profileRuns",prefs.getLong("runs_profile2",0)).put("graphModel",prefs.getString("model_graph","")).put("boardModel",prefs.getString("model_board","")).put("profileModel",prefs.getString("model_profile2",""))).put("lastOrganize",new JSONObject().put("tokens",prefs.getLong("lastOrganizeTokens",0)).put("at",prefs.getLong("lastOrganizeAt",0)).put("models",prefs.getString("lastOrganizeModels","")).put("source",prefs.getString("lastOrganizeSource","")));
  return r.put("feedFeedbackCursor",kvGet("feedFeedbackCursor","0")).put("analysisBatchAttempts",prefs.getLong("batchAttempts",0)).put("lastBatchSize",prefs.getInt("lastBatchSize",0)).put("schema","taku.memory/4").put("observationConnected",ObservationService.current!=null);}

 static final int BATCH_SIZE=5;static final long MERGE_MS=20000,LEASE_MS=120000;
 synchronized void cleanQueue(){
  SQLiteDatabase d=getWritableDatabase();d.execSQL("DELETE FROM analysis_queue WHERE id NOT IN (SELECT id FROM memories WHERE analysis<>'corrected')");
  try(Cursor c=d.rawQuery("SELECT q.id,m.source FROM analysis_queue q JOIN memories m ON q.id=m.id",null)){while(c.moveToNext())if(!sourceAllowed(c.getString(1)))d.delete("analysis_queue","id=?",new String[]{c.getString(0)});}
 }
 synchronized long budgetDelay(long now){long start=prefs.getLong("analysisHourStart",0),last=prefs.getLong("analysisLast",0);long wait=Math.max(0,last+15000-now);if(start>0&&now-start<3600000&&prefs.getInt("analysisCount",0)>=60)wait=Math.max(wait,start+3600000-now);return wait;}
 synchronized long queueDelay(long now){
  pruneExpired();cleanQueue();if(!prefs.getBoolean("analysisEnabled",false)||(effectiveModel().isEmpty()&&!followsSystem()))return -1;
  long due=Long.MAX_VALUE;try(Cursor c=getReadableDatabase().rawQuery("SELECT due_at,lease,lease_until FROM analysis_queue",null)){while(c.moveToNext())due=Math.min(due,c.getString(1).isEmpty()?c.getLong(0):Math.max(c.getLong(0),c.getLong(2)));}
  return due==Long.MAX_VALUE?-1:Math.max(Math.max(0,due-now),budgetDelay(now));
 }
 synchronized JSONObject claimBatch(long now)throws Exception{
  if(effectiveModel().isEmpty()||queueDelay(now)!=0)return null;SQLiteDatabase d=getWritableDatabase();String token=UUID.randomUUID().toString();JSONArray items=new JSONArray();
  d.execSQL("UPDATE analysis_queue SET lease='',lease_until=0 WHERE lease_until<=?",new Object[]{now});
  try(Cursor c=d.rawQuery("SELECT m.* FROM analysis_queue q JOIN memories m ON q.id=m.id WHERE q.lease='' AND ((q.attempts=0 AND q.queued_at<=?) OR q.due_at<=?) ORDER BY q.queued_at,m.id LIMIT 5",new String[]{""+now,""+now})){while(c.moveToNext())items.put(row(c));}
  if(items.length()==0)return null;
  long start=prefs.getLong("analysisHourStart",0);int count=prefs.getInt("analysisCount",0);if(start==0||now-start>=3600000){start=now;count=0;}
  if(!prefs.edit().putLong("analysisHourStart",start).putLong("analysisLast",now).putInt("analysisCount",count+1).putLong("batchAttempts",prefs.getLong("batchAttempts",0)+1).putInt("lastBatchSize",items.length()).commit())return null;
  d.beginTransaction();try{for(int i=0;i<items.length();i++)d.execSQL("UPDATE analysis_queue SET lease=?,lease_until=?,attempts=attempts+1 WHERE id=?",new Object[]{token,now+LEASE_MS,items.getJSONObject(i).getString("id")});d.setTransactionSuccessful();}finally{d.endTransaction();}
  changed();return new JSONObject().put("token",token).put("generation",prefs.getLong("analysisGeneration",0)).put("model",effectiveModel()).put("modelOverride",prefs.getString("model","")).put("followsSystem",followsSystem()).put("items",items);
 }
 synchronized JSONObject batchEvidence(String token,long generation,String model)throws Exception{
  requireId(token);if(!prefs.getBoolean("analysisEnabled",false)||generation!=prefs.getLong("analysisGeneration",0)||!model.equals(effectiveModel()))throw new IllegalStateException(context.getString(R.string.error_analysis_changed));
  cleanQueue();JSONArray items=new JSONArray();try(Cursor c=getReadableDatabase().rawQuery("SELECT m.* FROM analysis_queue q JOIN memories m ON q.id=m.id WHERE q.lease=? AND q.lease_until>? AND q.revision=m.revision ORDER BY q.queued_at,m.id LIMIT 5",new String[]{token,""+System.currentTimeMillis()})){while(c.moveToNext())items.put(row(c));}
  if(items.length()==0)throw new IllegalStateException(context.getString(R.string.error_batch_expired));return new JSONObject().put("items",items).put("followsSystem",followsSystem()).put("modelOverride",prefs.getString("model",""));
 }
 synchronized JSONArray completeBatch(JSONObject batch,JSONObject answers)throws Exception{
  JSONArray items=batch.getJSONArray("items"),offers=new JSONArray();long generation=batch.getLong("generation");String token=batch.getString("token"),model=batch.getString("model");
  if(!prefs.getBoolean("analysisEnabled",false)||generation!=prefs.getLong("analysisGeneration",0)||!model.equals(effectiveModel()))return offers;
  // Validate the entire response before applying any member; IDs are mapped by the immutable claimed order.
  for(int i=0;i<items.length();i++){String p="r"+i+"_";JSONObject cat=answers.getJSONObject(p+"category"),next=answers.getJSONObject(p+"next_step");if(!Set.of("work","life","travel","learn","other").contains(cat.getString("choice"))||!Set.of("organize","summarize","none").contains(next.getString("choice")))throw new IllegalArgumentException(context.getString(R.string.error_invalid_answer));double n=answers.getJSONObject(p+"importance").getDouble("noul"),v=next.getDouble("confidence");if(!Double.isFinite(n)||!Double.isFinite(v)||n<0||n>1||v<0||v>1)throw new IllegalArgumentException(context.getString(R.string.error_invalid_probability));}
  SQLiteDatabase d=getWritableDatabase();d.beginTransaction();try{for(int i=0;i<items.length();i++){
   JSONObject item=items.getJSONObject(i);String id=item.getString("id"),p="r"+i+"_";
   try(Cursor c=d.rawQuery("SELECT revision FROM analysis_queue WHERE id=? AND lease=?",new String[]{id,token})){if(!c.moveToFirst()||c.getInt(0)!=item.getInt("revision"))continue;}
   String category=switch(answers.getJSONObject(p+"category").getString("choice")){case "work"->"工作";case "life"->"生活";case "travel"->"出行";case "learn"->"学习";default->"其他";};JSONObject next=answers.getJSONObject(p+"next_step");
   if(analyzed(id,item.getInt("revision"),prefs.getLong("generation",0),model,category,answers.getJSONObject(p+"importance").getDouble("noul"),next.getString("choice"),next.getDouble("confidence"),""))offers.put(id);
   d.delete("analysis_queue","id=? AND lease=?",new String[]{id,token});
  }d.setTransactionSuccessful();}finally{d.endTransaction();}changed();return offers;
 }
 synchronized void retryBatch(String token,long now){SQLiteDatabase d=getWritableDatabase();try(Cursor c=d.rawQuery("SELECT id,attempts FROM analysis_queue WHERE lease=?",new String[]{token})){while(c.moveToNext()){long delay=Math.min(1800000L,30000L*(1L<<Math.min(6,Math.max(0,c.getInt(1)-1))));d.execSQL("UPDATE analysis_queue SET lease='',lease_until=0,due_at=? WHERE id=? AND lease=?",new Object[]{now+delay,c.getString(0),token});}}changed();}
 static boolean actionable(String kind){return kind.equals("organize")||kind.equals("summarize");}
 void requireId(String id){if(!id.matches("[a-f0-9-]{36}"))throw new IllegalArgumentException(context.getString(R.string.error_invalid_memory_id));}
 static JSONObject row(Cursor c)throws Exception{JSONObject o=new JSONObject();for(int i=0;i<c.getColumnCount();i++){if(Set.of("rowid","deleted_at").contains(c.getColumnName(i)))continue;switch(c.getType(i)){case Cursor.FIELD_TYPE_INTEGER:o.put(c.getColumnName(i),c.getLong(i));break;case Cursor.FIELD_TYPE_FLOAT:o.put(c.getColumnName(i),c.getDouble(i));break;default:o.put(c.getColumnName(i),c.isNull(i)?JSONObject.NULL:c.getString(i));}}return o;}
 private void background(Runnable work){systemSettingsWorker.execute(()->LibraryAccess.attempt(context,systemSettingsWorker,work));}
 void requestAnalysis(){background(()->AnalysisJob.schedule(context));}
 void changed(){notification.run();}
}
