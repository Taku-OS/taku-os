// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import android.net.*;
import java.io.*;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

/** Root-owned settings subscription for the separately signed audio host. No credentials in snapshots. */
final class AudioConfigBridge {
 private static final Map<Closeable,BlockingQueue<String>> subscribers=new ConcurrentHashMap<>();
 static final long KEEPALIVE_SECONDS=10;
 private static String published;
 private static final String DEFAULT_LIVE_PROFILE="fal-grok";
 private static final String GEMINI_LIVE_PROFILE="gemini-live";
 private static final String MOSS_LIVE_PROFILE="moss-live";
 private static final String SKYDIVE_LIVE_PROFILE="skydive";
 private static final String QWEN_LIVE_PROFILE="qwen-omni";
 private static final String LOCAL_LIVE_PROFILE="local";
 /** The same ids as the engine's registry (AudioProfiles.liveProfiles); LiveProfileRegistryTest.py compares them. */
 static final Set<String> LIVE_PROFILES=Set.of(DEFAULT_LIVE_PROFILE,GEMINI_LIVE_PROFILE,MOSS_LIVE_PROFILE,SKYDIVE_LIVE_PROFILE,QWEN_LIVE_PROFILE,LOCAL_LIVE_PROFILE);
 private static boolean started;
 private static LocalServerSocket early;
 /** Takes the socket name before the user unlocks, so an app can't hold it first (see TaskBroker). */
 static synchronized void bindEarly()throws java.io.IOException { if(early==null&&!started)early=new LocalServerSocket("taku-audio-config"); }
 static synchronized void start()throws Exception {
  if(started)return;LocalServerSocket server=early!=null?early:new LocalServerSocket("taku-audio-config");early=null;started=true;
  Thread accept=new Thread(()->{while(true){LocalSocket socket;try{socket=server.accept();}catch(Exception e){break;}
   try{REQUESTS.execute(()->serve(socket));}catch(RejectedExecutionException busy){closeQuietly(socket);}}},"audio-config-listener");accept.setDaemon(true);accept.start();
 }
 /**
  * Any app can connect to the abstract socket, so connections are checked and answered by a small
  * bounded pool and refused when it is full, never by a thread each. Only the audio host can
  * subscribe. The signed Settings UI has a separate, single-operation path for local display.
  */
 static final int REQUEST_WORKERS=4,REQUEST_QUEUE=16,MAX_SUBSCRIPTIONS=4;
 private static final ExecutorService REQUESTS=new ThreadPoolExecutor(REQUEST_WORKERS,REQUEST_WORKERS,0,TimeUnit.SECONDS,
  new ArrayBlockingQueue<>(REQUEST_QUEUE),r->{Thread t=new Thread(r,"audio-config-peer");t.setDaemon(true);return t;});
 static final Semaphore SUBSCRIPTIONS=new Semaphore(MAX_SUBSCRIPTIONS);
 private static void closeQuietly(LocalSocket socket){try{socket.close();}catch(IOException ignored){}}
 /**
  * A handshake waits for Codex and for ChatGPT, so it has its own small pool: it never takes a worker
  * from the settings and credential reads above, and a third one at a time is refused.
  */
 private static final ExecutorService HANDSHAKES=new ThreadPoolExecutor(0,2,30,TimeUnit.SECONDS,new SynchronousQueue<>(),
  r->{Thread t=new Thread(r,"audio-live-handshake");t.setDaemon(true);return t;});
 private static final int MAX_REQUEST_BYTES=16384;
 static String verifiedClient(int uid,String[] packages,boolean signed) {
  if(!signed||packages==null||packages.length!=1)return null;
  // Settings, keys and the sign-in belong to the owner. Nothing here is for another user's copy of an app.
  if(uid<10000||uid>=100000)return null;
  return AUDIO_PACKAGE.equals(packages[0])||AGENT_UI_PACKAGE.equals(packages[0])?packages[0]:null;
 }
 private static String clientPackage(int uid)throws Exception {
  Object pm=Class.forName("android.app.ActivityThread").getDeclaredMethod("getPackageManager").invoke(null);
  Class<?> api=Class.forName("android.content.pm.IPackageManager");
  String[] packages=(String[])api.getMethod("getPackagesForUid",int.class).invoke(pm,uid);
  if(packages==null||packages.length!=1)return null;
  for(Method method:api.getMethods())if(method.getName().equals("checkUidSignatures")) {
   Object result=method.getParameterCount()==2?method.invoke(pm,uid,1000):method.invoke(pm,uid,1000,0);
   return verifiedClient(uid,packages,((Integer)result)==0);
  }
  return null;
 }
 private static JSONObject audioSettings()throws Exception {
  File file=new File(SystemAi.ROOT,"audio-settings.json");
  return file.isFile()?new JSONObject(TaskBroker.read(file)):new JSONObject().put("revision",0).put("profiles",new JSONObject());
 }
 private static final String DICTATION_SCOPE="assistant-entry";
 private static final Set<String> DICTATION_PROFILES=Set.of("zipformer","fal-whisper");
 private static final Set<String> DICTATION_LANGUAGES=Set.of("system","zh-CN","en-US");
 /** Raw saved scope map for the audio host; absent means defaults, a wrong shape is forwarded intact. */
 private static Object dictation(JSONObject settings){return settings.has("dictation")?settings.opt("dictation"):new JSONObject();}
 private static JSONObject dictationProfile(JSONObject request)throws Exception {
  Object primary=request.opt("primaryProfileId");
  if(!DICTATION_SCOPE.equals(request.optString("scope"))||!(primary instanceof String)||!DICTATION_PROFILES.contains(primary))
   throw new AudioConfigFailure("INVALID_ARGUMENT","Select an available home dictation backend and settings scope");
  Object rawFallback=request.opt("fallbackProfileId");
  if(!(rawFallback instanceof String)&&!JSONObject.NULL.equals(rawFallback))
   throw new AudioConfigFailure("INVALID_ARGUMENT","Select an available fallback backend");
  String fallback=rawFallback instanceof String?(String)rawFallback:null;
  if(fallback!=null&&(!DICTATION_PROFILES.contains(fallback)||fallback.equals(primary)))
   throw new AudioConfigFailure("INVALID_ARGUMENT","The fallback backend must differ from the primary backend");
  Object language=request.opt("language");
  if(!(language instanceof String)||!DICTATION_LANGUAGES.contains(language))
   throw new AudioConfigFailure("INVALID_ARGUMENT","Select an available recognition language");
  if("fal-whisper".equals(primary)||"fal-whisper".equals(fallback)) {
   JSONObject fal=NativeBridge.byok.falSettings();
   if(!fal.optBoolean("configured"))throw new AudioConfigFailure("PROVIDER_NOT_CONFIGURED","First add or save your fal Key again in Taku Audio");
  }
  return new JSONObject().put("primaryProfileId",primary).put("fallbackProfileId",fallback==null?JSONObject.NULL:fallback).put("language",language);
 }
 /** Same root monitor as reading writes; BYOK reads stay unsynchronized so no lock order reverses. */
 private static synchronized void writeDictation(JSONObject request,boolean reset)throws Exception {
  if(!DICTATION_SCOPE.equals(request.optString("scope")))
   throw new AudioConfigFailure("INVALID_ARGUMENT","Select an available home dictation settings scope");
  JSONObject current;
  try {current=audioSettings();current.getLong("revision");current.getJSONObject("profiles");}
  catch(Exception unreadable){throw new AudioConfigFailure("SETTINGS_UNREADABLE","Saved voice settings cannot be read; no configuration was changed");}
  Object existing=current.opt("dictation");
  JSONObject dictation;
  if(existing==null)dictation=new JSONObject();
  else if(existing instanceof JSONObject)dictation=(JSONObject)existing;
  else if(reset)throw new AudioConfigFailure("SETTINGS_UNREADABLE","Saved voice settings cannot be read; no configuration was changed");
  else dictation=new JSONObject();
  if(reset) {
   if(!dictation.has(DICTATION_SCOPE))return;
   dictation.remove(DICTATION_SCOPE);
  } else dictation.put(DICTATION_SCOPE,dictationProfile(request));
  current.put("dictation",dictation);
  current.put("revision",current.getLong("revision")+1);
  SystemAi.save(new File(SystemAi.ROOT,"audio-settings.json"),current);changed();
 }
 private static JSONObject readingProfile(JSONObject request,boolean reset)throws Exception {
  String language=request.getString("language");
  if(!Set.of("zh-CN","en-US").contains(language))throw new IOException("Select an available language");
  if(reset)return null;
  String voice=request.getString("voiceId");double speed=request.getDouble("speed");
  if(!voice.matches(java.util.regex.Pattern.quote(language)+"-local-[0-9]{1,3}")||!Double.isFinite(speed)||speed<.5||speed>2)throw new IOException("Select an available voice and speed");
  return new JSONObject().put("voiceId",voice).put("speed",speed);
 }
 private static synchronized void writeReading(String language,JSONObject profile)throws Exception {
  JSONObject current=audioSettings();
  if(profile==null)current.getJSONObject("profiles").remove(language);
  else current.getJSONObject("profiles").put(language,profile);
  current.put("revision",current.getLong("revision")+1);
  SystemAi.save(new File(SystemAi.ROOT,"audio-settings.json"),current);changed();
 }
 private static JSONObject configureReading(JSONObject request)throws Exception {
  JSONObject profile=readingProfile(request,request.optString("op").equals("resetReading"));
  writeReading(request.getString("language"),profile);return snapshot();
 }
 /**
  * Provider used while audio-settings.json has no liveProfileId (the user never chose one). It is
  * computed from the keys present on every read, so saving a key can change it: a MOSS key selects
  * MOSS-Live, otherwise a fal key Grok, otherwise a Gemini key Gemini Live, and no key at all Grok.
  */
 static String defaultLiveProfile(ByokProviders byok) {
  if(byok.hasKeyFile(ByokProviders.MOSS_FILE))return MOSS_LIVE_PROFILE;
  if(byok.hasKeyFile("fal.json"))return DEFAULT_LIVE_PROFILE;
  if(byok.hasKeyFile(ByokProviders.GEMINI_FILE))return GEMINI_LIVE_PROFILE;
  return DEFAULT_LIVE_PROFILE;
 }
 /** The effective provider: the user's explicit choice when one is saved, else [defaultLiveProfile]. */
 static Object liveProfileId(JSONObject audio,ByokProviders byok){return audio.has("liveProfileId")?audio.opt("liveProfileId"):defaultLiveProfile(byok);}
 /** Skydive takes the signed-in account of the owner's phone, and only while the user has it selected. */
 private static void authorizeHandshake(String client)throws Exception {
  JSONObject config=SystemAi.config();
  if(!AUDIO_PACKAGE.equals(client)||!config.optBoolean("enabled")||!config.optBoolean("audioEnabled",true)
    ||!SKYDIVE_LIVE_PROFILE.equals(audioSettings().opt("liveProfileId")))
   throw new AudioConfigFailure("FORBIDDEN","Skydive is not selected or voice is paused");
 }
 /** The one JSON line answering a handshake; failures carry their code and a fixed message only. */
 static String handshake(String client,JSONObject request,SkydiveHandshake skydive)throws JSONException {
  try{
   authorizeHandshake(client);
   JSONObject answer=skydive.exchange(request);
   // Waiting for ChatGPT takes seconds, in which the user may have paused voice or chosen another model.
   authorizeHandshake(client);
   return answer(answer);
  }catch(Exception error){
   String refusal=refusal("exchangeSkydiveOffer",error);
   // The engine still holds an earlier sign-in: tell it, so that its other connections end too.
   if("ACCOUNT_CHANGED".equals(failureCode("exchangeSkydiveOffer",error)))changed();
   return refusal;
  }
 }
 /** Codex reported something about its account ([method] starts with "account/"), which is also Skydive's. */
 static void accountEvent(String method,JSONObject params){
  if(method.equals("account/login/completed")&&params!=null&&params.optBoolean("success"))SkydiveHandshake.SYSTEM.signedInAgain();
  changed();
 }
 private static String answer(JSONObject result)throws JSONException{return new JSONObject().put("ok",true).put("result",result)+"\n";}
 private static String refusal(String operation,Exception error)throws JSONException {
  String code=failureCode(operation,error);
  return new JSONObject().put("ok",false).put("code",code).put("message",failureMessage(operation,code))+"\n";
 }
 /** The saved address of the user's model server, or null. */
 private static String localEndpoint(JSONObject audio)throws JSONException {
  JSONObject local=LocalLiveEndpoint.settings(audio);
  return local.getBoolean("configured")?local.getString("endpoint"):null;
 }
 private static JSONObject liveSettings(JSONObject audio,JSONObject fal)throws Exception {
  // A choice this build does not know is reported as it is saved, and never replaced: every model sends the
  // user's voice somewhere else. Only Live Talk is unavailable then, not the rest of the voice features.
  Object saved=liveProfileId(audio,NativeBridge.byok);
  String profileId=saved instanceof String?(String)saved:"";
  JSONObject gemini=NativeBridge.byok.geminiSettings(),moss=NativeBridge.byok.mossSettings(),qwen=NativeBridge.byok.qwenSettings(),local=LocalLiveEndpoint.settings(audio);
  local.put("key",NativeBridge.byok.localKeySettings(localEndpoint(audio)));
  boolean signedIn=SkydiveHandshake.SYSTEM.signedIn();
  boolean configured=switch(profileId){
   case GEMINI_LIVE_PROFILE->gemini.getBoolean("configured");
   case MOSS_LIVE_PROFILE->moss.getBoolean("configured");
   case QWEN_LIVE_PROFILE->qwen.getBoolean("configured");
   case LOCAL_LIVE_PROFILE->local.getBoolean("configured");
   case SKYDIVE_LIVE_PROFILE->signedIn;
   case DEFAULT_LIVE_PROFILE->fal.getBoolean("configured");
   default->false;
  };
  return new JSONObject().put("profileId",profileId).put("configured",configured)
   .put("error",LIVE_PROFILES.contains(profileId)?JSONObject.NULL:"UNSUPPORTED_PROFILE").put("gemini",gemini).put("moss",moss)
   .put("qwen",qwen).put("local",local).put("chatgptLiveSignedIn",signedIn)
   .put("allowLockedReads",allowLockedReads(audio));
 }
 /**
  * Whether Live Talk may read task results, progress and chat history while the phone is locked.
  * Unset means allowed. A saved value that is not a boolean reads as not allowed: it can only come
  * from a damaged file, and the restrictive answer is the safe one for a privacy switch.
  */
 static boolean allowLockedReads(JSONObject audio){
  JSONObject liveTalk=audio.optJSONObject("liveTalk");
  if(liveTalk==null)return !audio.has("liveTalk");
  if(!liveTalk.has("allowLockedReads"))return true;
  return Boolean.TRUE.equals(liveTalk.opt("allowLockedReads"));
 }
 /** Same root monitor as the other audio-settings.json writes; an unchanged value keeps the revision. */
 private static synchronized void configureLiveTalk(boolean allowLockedReads)throws Exception {
  JSONObject current;
  try {current=audioSettings();current.getLong("revision");current.getJSONObject("profiles");}
  catch(Exception unreadable){throw new AudioConfigFailure("SETTINGS_UNREADABLE","Saved voice settings cannot be read; no configuration was changed");}
  JSONObject liveTalk=current.optJSONObject("liveTalk");
  Object stored=liveTalk==null?null:liveTalk.opt("allowLockedReads");
  // Unchanged: the same saved boolean, or "allow" while unset (which already reads as allowed).
  if(Boolean.valueOf(allowLockedReads).equals(stored)||allowLockedReads&&stored==null&&(liveTalk!=null||!current.has("liveTalk")))return;
  if(liveTalk==null)liveTalk=new JSONObject();
  current.put("liveTalk",liveTalk.put("allowLockedReads",allowLockedReads)).put("revision",current.getLong("revision")+1);
  SystemAi.save(new File(SystemAi.ROOT,"audio-settings.json"),current);changed();
 }
 /**
  * "Hey Taku": `wake: {enabled, allowWhenLocked}` in audio-settings.json, defaults off and allowed when
  * locked. A saved value that is not a boolean reads as the restrictive one (off, not when locked): it can
  * only come from a damaged file, and listening is a microphone switch. Pause and Stop are the audio
  * engine's runtime state and never stored here.
  */
 static JSONObject wakeSettings(JSONObject audio)throws JSONException {
  Object stored=audio.opt("wake");
  JSONObject wake=stored instanceof JSONObject?(JSONObject)stored:null;
  boolean damaged=stored!=null&&wake==null;
  return new JSONObject()
   .put("enabled",wake!=null&&Boolean.TRUE.equals(wake.opt("enabled")))
   .put("allowWhenLocked",!damaged&&(wake==null||!wake.has("allowWhenLocked")||Boolean.TRUE.equals(wake.opt("allowWhenLocked"))));
 }
 /** Same root monitor as the other audio-settings.json writes; only a real change is saved and bumps the revision. */
 private static synchronized void configureWake(JSONObject request)throws Exception {
  JSONObject current;
  try {current=audioSettings();current.getLong("revision");current.getJSONObject("profiles");}
  catch(Exception unreadable){throw new AudioConfigFailure("SETTINGS_UNREADABLE","Saved voice settings cannot be read; no configuration was changed");}
  JSONObject before=wakeSettings(current),after=new JSONObject(before.toString());
  for(String field:WAKE_FIELDS)if(request.has(field))after.put(field,request.getBoolean(field));
  if(after.getBoolean("enabled")==before.getBoolean("enabled")&&after.getBoolean("allowWhenLocked")==before.getBoolean("allowWhenLocked"))return;
  current.put("wake",after).put("revision",current.getLong("revision")+1);
  SystemAi.save(new File(SystemAi.ROOT,"audio-settings.json"),current);changed();
 }
 private static final Set<String> WAKE_FIELDS=Set.of("enabled","allowWhenLocked");
 private static synchronized void selectLiveProvider(String profileId)throws Exception {
  if(!LIVE_PROFILES.contains(profileId))
   throw new AudioConfigFailure("INVALID_ARGUMENT","Select an available Live Talk provider");
  JSONObject current;
  try {current=audioSettings();current.getLong("revision");current.getJSONObject("profiles");}
  catch(Exception unreadable){throw new AudioConfigFailure("SETTINGS_UNREADABLE","Saved voice settings cannot be read; no configuration was changed");}
  // Stored even when it equals the computed default: an explicit choice must not follow later key saves.
  if(profileId.equals(current.opt("liveProfileId")))return;
  current.put("liveProfileId",profileId).put("revision",current.getLong("revision")+1);
  SystemAi.save(new File(SystemAi.ROOT,"audio-settings.json"),current);changed();
 }
 /**
  * Counts the changes of the address of the user's own model server and of its key. A call to it belongs to one
  * number, also when what follows looks like what was there before: the masked key does not tell two keys apart.
  */
 private static final String LOCAL_REVISION="liveLocalRevision";
 private static long localRevision(JSONObject audio){return audio.optLong(LOCAL_REVISION);}
 /**
  * The only way to change the user's own model server or its key: address, key and [LOCAL_REVISION] in one transaction
  * under the monitor of every audio-settings.json write. The number is saved before the key is touched, so should
  * anything fail in between, no call goes on with a key that was to be replaced.
  */
 private static synchronized void changeLocal(JSONObject request)throws Exception {
  JSONObject current;
  try {current=audioSettings();current.getLong("revision");current.getJSONObject("profiles");}
  catch(Exception unreadable){throw new AudioConfigFailure("SETTINGS_UNREADABLE","Saved voice settings cannot be read; no configuration was changed");}
  String address=localEndpoint(current),key=null;
  boolean anotherServer=false;
  String action=request.getString("action");
  switch(action){
   case "saveLocalEndpoint":{
    JSONObject endpoint=LocalLiveEndpoint.checked(request.getString("endpoint"),request.getString("model"));
    if(endpoint.toString().equals(String.valueOf(current.opt(LocalLiveEndpoint.KEY))))return;
    current.put(LocalLiveEndpoint.KEY,endpoint);
    anotherServer=!endpoint.getString("endpoint").equals(address);address=endpoint.getString("endpoint");break;
   }
   case "removeLocalEndpoint":if(current.remove(LocalLiveEndpoint.KEY)==null)return;anotherServer=true;address=null;break;
   case "saveLocalKey":
    // The key was typed for the server the user was looking at. It never goes to one that took its place meanwhile.
    if(!request.getString("expectedEndpoint").equals(address))throw new AudioConfigFailure("SERVER_CHANGED","The address of the model server has changed; the key was not saved");
    key=ByokProviders.localKey(request.getString("key"));break;
   case "removeLocalKey":if(!NativeBridge.byok.hasKeyFile(ByokProviders.LOCAL_FILE))return;break;
   default:throw new AudioConfigFailure("UNSUPPORTED_OPERATION","Unknown model server settings operation");
  }
  if(anotherServer||action.endsWith("LocalKey"))current.put(LOCAL_REVISION,localRevision(current)+1);
  current.put("revision",current.getLong("revision")+1);
  SystemAi.save(new File(SystemAi.ROOT,"audio-settings.json"),current);
  try {
   if(key!=null)NativeBridge.byok.saveLocalKey(key,address);
   else if(anotherServer||action.equals("removeLocalKey"))NativeBridge.byok.removeLocalKey();
  } finally {changed();}
 }
 /** The key for the call that was opened under [revision][LOCAL_REVISION], or a refusal once anything about it changed. */
 static synchronized JSONObject localCredential(JSONObject request)throws Exception {
  JSONObject current=audioSettings();
  if(request.getLong("revision")!=localRevision(current))throw localEndpoint(current)==null
   ?new AudioConfigFailure("PROVIDER_NOT_CONFIGURED","The model server was deleted")
   :new AudioConfigFailure("PROVIDER_CHANGED","The model server or its key has changed");
  return NativeBridge.byok.localCredential(request);
 }
 /** What the engine subscribes to. Unlike [settingsSnapshot] it names what a Skydive or a local call is bound to. */
 private static JSONObject snapshot()throws Exception {
  JSONObject c=SystemAi.config(),reading=audioSettings();
  JSONObject fal=NativeBridge.byok.falSettings();
  String authorization=SkydiveHandshake.SYSTEM.authorization();
  JSONObject live=liveSettings(reading,fal).put("skydiveAuthorization",authorization==null?JSONObject.NULL:authorization)
   .put("localRevision",localRevision(reading));
  return new JSONObject().put("enabled",c.optBoolean("enabled")).put("audioEnabled",c.optBoolean("audioEnabled",true))
   .put("textTranslationConfigured",!MagpieSettings.binding("org.agentos.audio","text").isBlank()).put("systemRevision",c.optLong("revision")).put("audioRevision",reading.getLong("revision")).put("reading",reading.getJSONObject("profiles")).put("dictation",dictation(reading)).put("apps",consumers(c.getJSONObject("apps")))
   .put("fal",fal).put("live",live).put("wake",wakeSettings(reading));
 }
 private static JSONObject settingsSnapshot(JSONObject fal)throws Exception {
  JSONObject config=SystemAi.config(),audio=audioSettings();
  if(fal==null)fal=NativeBridge.byok.falSettings();
  return new JSONObject().put("enabled",config.getBoolean("enabled")).put("audioEnabled",config.optBoolean("audioEnabled",true))
   .put("systemRevision",config.getLong("revision")).put("audioRevision",audio.getLong("revision"))
   .put("reading",audio.getJSONObject("profiles")).put("dictation",dictation(audio))
   .put("fal",fal).put("live",liveSettings(audio,fal)).put("wake",wakeSettings(audio));
 }
 static JSONObject settings(JSONObject request)throws Exception {
  String action=settingsAction(request);
  try {
   JSONObject fal=null;
   switch(action){
    case "read":break;
    case "saveFalKey","removeFalKey","selectFalModel":fal=NativeBridge.byok.falControl(request);break;
    case "saveLiveKey","removeLiveKey":NativeBridge.byok.liveControl(request);break;
    case "saveMossKey","removeMossKey":NativeBridge.byok.mossControl(request);break;
    case "saveQwenKey","removeQwenKey":NativeBridge.byok.qwenControl(request);break;
    case "saveLocalEndpoint","removeLocalEndpoint","saveLocalKey","removeLocalKey":changeLocal(request);break;
    case "selectLiveProvider":selectLiveProvider(request.getString("profileId"));break;
    case "configureLiveTalk":configureLiveTalk(request.getBoolean("allowLockedReads"));break;
    case "configureWake":configureWake(request);break;
    case "setAudioEnabled":SystemAi.control(new JSONObject().put("action","configure").put("patch",new JSONObject().put("audioEnabled",request.getBoolean("enabled"))));break;
    case "configureReading","resetReading":{
     JSONObject profile;
     try{profile=readingProfile(request,action.equals("resetReading"));}
     catch(IOException|JSONException invalid){throw new AudioConfigFailure("INVALID_ARGUMENT","Select an available reading language, voice, and speed");}
     writeReading(request.getString("language"),profile);break;
    }
    case "configureDictation":writeDictation(request,false);break;
    case "resetDictation":writeDictation(request,true);break;
   }
   return settingsSnapshot(fal);
  }catch(AudioConfigFailure failure){throw failure;}
  catch(Exception failure){throw new AudioConfigFailure(action.equals("read")?"CONFIG_UNAVAILABLE":"SETTINGS_NOT_SAVED","Voice settings are temporarily unavailable. Refresh and check their status");}
 }
 private static String settingsAction(JSONObject request)throws Exception {
  if(!"settings".equals(request.opt("op"))||!(request.opt("action") instanceof String))throw new AudioConfigFailure("INVALID_ARGUMENT","Invalid voice settings parameters");
  String action=request.getString("action");
  Set<String> fields=switch(action){
   case "read","removeFalKey","removeLiveKey","removeMossKey","removeQwenKey","removeLocalEndpoint","removeLocalKey"->Set.of("op","action");
   case "saveFalKey","saveLiveKey","saveMossKey"->Set.of("op","action","key");
   case "saveLocalKey"->Set.of("op","action","key","expectedEndpoint");
   // The Model Studio workspace is part of the address, not a secret, and optional.
   case "saveQwenKey"->request.has("workspace")?Set.of("op","action","key","workspace"):Set.of("op","action","key");
   case "saveLocalEndpoint"->Set.of("op","action","endpoint","model");
   case "selectFalModel"->Set.of("op","action","model");
   case "selectLiveProvider"->Set.of("op","action","profileId");
   case "configureLiveTalk"->Set.of("op","action","allowLockedReads");
   // At least one of the two fields; the exact list is enforced below.
   case "configureWake"->wakeFields(request);
   case "setAudioEnabled"->Set.of("op","action","enabled");
   case "configureReading"->Set.of("op","action","language","voiceId","speed");
   case "resetReading"->Set.of("op","action","language");
   case "configureDictation"->Set.of("op","action","scope","primaryProfileId","fallbackProfileId","language");
   case "resetDictation"->Set.of("op","action","scope");
   default->throw new AudioConfigFailure("UNSUPPORTED_OPERATION","Voice settings operation is unavailable");
  };
  if(request.length()!=fields.size())throw new AudioConfigFailure("INVALID_ARGUMENT","Invalid voice settings parameters");
  for(Iterator<String> keys=request.keys();keys.hasNext();)if(!fields.contains(keys.next()))throw new AudioConfigFailure("INVALID_ARGUMENT","Invalid voice settings parameters");
  for(String field:fields){
   Object value=request.opt(field);
   boolean valid=field.equals("enabled")||field.equals("allowLockedReads")||field.equals("allowWhenLocked")?value instanceof Boolean
    :field.equals("speed")?value instanceof Number&&Double.isFinite(((Number)value).doubleValue())
    :field.equals("fallbackProfileId")?value instanceof String||JSONObject.NULL.equals(value)
    :value instanceof String;
   if(!valid)throw new AudioConfigFailure("INVALID_ARGUMENT","Invalid voice settings parameter type");
  }
  return action;
 }
 private static Set<String> wakeFields(JSONObject request)throws AudioConfigFailure {
  Set<String> fields=new HashSet<>(Set.of("op","action"));
  for(String field:WAKE_FIELDS)if(request.has(field))fields.add(field);
  if(fields.size()==2)throw new AudioConfigFailure("INVALID_ARGUMENT","Invalid voice settings parameters");
  return fields;
 }
 /**
  * The engine authorizes callers by package. First-party app keys are not packages, so the
  * Agent UI's key (agent-ui, on unless the user turned it off) also stands for its package: the
  * chat and home voice input there use the engine under that one switch.
  */
 static final String AGENT_UI_PACKAGE="org.agentos.agent";
 static final String AUDIO_PACKAGE="org.agentos.audio";
 static JSONObject consumers(JSONObject apps)throws Exception {
  return new JSONObject(apps.toString()).put(AGENT_UI_PACKAGE,apps.optBoolean("agent-ui",true));
 }
 static synchronized void credentialsChanged()throws Exception {
  try {
   JSONObject current=audioSettings();current.put("revision",current.getLong("revision")+1);
   SystemAi.save(new File(SystemAi.ROOT,"audio-settings.json"),current);
  } finally {changed();}
 }
 static synchronized void attach(Closeable socket,BlockingQueue<String> queue)throws Exception {
  String current=snapshot().toString();
  // A change nobody reported is visible to the new subscriber: hand it to the existing ones too.
  if(published!=null&&!current.equals(published))offerAll(current);
  published=current;queue.add(current);subscribers.put(socket,queue);
 }
 static synchronized void changed() {
  if(subscribers.isEmpty())return;
  try {String next=snapshot().toString();published=next;offerAll(next);}
  catch(Exception e){for(Closeable socket:subscribers.keySet())try{socket.close();}catch(Exception ignored){}subscribers.clear();}
 }
 private static void offerAll(String next){
  for(var entry:subscribers.entrySet())if(!entry.getValue().offer(next)){try{entry.getKey().close();}catch(Exception ignored){}subscribers.remove(entry.getKey());}
 }
 /** Reason codes the engine maps to user messages; exception text is not forwarded. */
 static String failureCode(String operation,Exception error){
  if(error instanceof AudioConfigFailure)return ((AudioConfigFailure)error).code;
  return switch(operation){
   case "read"->"CONFIG_UNAVAILABLE";
   case "settings"->"CONFIG_UNAVAILABLE";
   case "configureReading","resetReading"->"SETTINGS_NOT_SAVED";
   case "configureDictation","resetDictation"->"SETTINGS_NOT_SAVED";
   case "falCredential","liveCredential","mossCredential","qwenCredential","localCredential"->"PROVIDER_NOT_CONFIGURED";
   case "exchangeSkydiveOffer"->"NETWORK_ERROR";
   case "prepareTranslation","translate"->"TEXT_TRANSLATION_FAILED";
   default->"UNSUPPORTED_OPERATION";
  };
 }
 private static String failureMessage(String operation,String code){
  return switch(code){
   case "POLICY_REVOKED"->"Voice AI is paused";
   case "PROVIDER_NOT_CONFIGURED"->operation.equals("liveCredential")?"Add or save your Gemini API key again in Taku Audio"
    :operation.equals("mossCredential")?"Add or save your MOSS API key again in Taku Audio"
    :operation.equals("qwenCredential")?"Add or save your Qwen API key again in Taku Audio"
    :operation.equals("localCredential")?"Save the key of your model server again in Taku Audio":"Add or save your fal Key again in Taku Audio";
   case "LOGIN_REQUIRED"->"Sign in to ChatGPT in Settings";
   case "REFRESH_FAILED"->"The ChatGPT sign-in could not be renewed";
   case "ACCOUNT_CHANGED"->"The ChatGPT sign-in changed during the call";
   case "FORBIDDEN"->"This Skydive session is not allowed";
   case "RATE_LIMITED"->"ChatGPT is limiting this account. Try again later";
   case "BUSY"->"Another Skydive session is being connected";
   case "NETWORK_ERROR"->"ChatGPT could not be reached";
   case "INVALID_SDP"->"The session could not be negotiated";
   case "SETTINGS_UNREADABLE"->"Saved voice settings cannot be read. Select them again in Taku Audio";
   case "SETTINGS_NOT_SAVED"->"Voice settings could not be saved";
   case "SERVER_CHANGED"->"The address of the model server has changed. Check it and save the key again";
   case "TEXT_TRANSLATION_FAILED"->"Text translation did not complete";
   case "CONFIG_UNAVAILABLE"->"Voice configuration is temporarily unavailable";
   case "INVALID_ARGUMENT"->"Invalid voice settings parameters. Check the language, voice, speed, or key";
   case "UNSUPPORTED_OPERATION"->"Voice settings operation is unavailable";
   default->"Voice configuration operation is unavailable";
  };
 }
 private static void serve(LocalSocket socket) {
  boolean handedOff=false;
  try{LocalSocket s=socket;
   int uid=s.getPeerCredentials().getUid();String client=clientPackage(uid);
   if(client==null)return;
   int limit=AGENT_UI_PACKAGE.equals(client)?MAX_REQUEST_BYTES:SkydiveHandshake.MAX_REQUEST_BYTES;
   s.setSoTimeout(5000);InputStream input=s.getInputStream();ByteArrayOutputStream request=new ByteArrayOutputStream();int value;
   while((value=input.read())!=-1&&value!=10){if(request.size()>=limit)return;request.write(value);}
   JSONObject message=new JSONObject(request.toString("UTF-8"));String operation=message.optString("op");
   if(AGENT_UI_PACKAGE.equals(client)){
    if(!"displaySavedKey".equals(operation))return;
    // One native view, one response. Never send the value through the settings API.
    byte[] bytes=NativeBridge.byok.displayKey(message).getBytes(StandardCharsets.UTF_8);
    try {DataOutputStream out=new DataOutputStream(s.getOutputStream());out.writeInt(bytes.length);out.write(bytes);}
    finally {Arrays.fill(bytes,(byte)0);}
    return;
   }
   if(operation.equals("exchangeSkydiveOffer")){
    try{HANDSHAKES.execute(()->{try(socket){socket.getOutputStream().write(handshake(client,message,SkydiveHandshake.SYSTEM).getBytes(StandardCharsets.UTF_8));}catch(Exception ignored){}});handedOff=true;}
    catch(RejectedExecutionException busy){s.getOutputStream().write(refusal(operation,new AudioConfigFailure("BUSY","busy")).getBytes(StandardCharsets.UTF_8));}
    return;
   }
   if(request.size()>MAX_REQUEST_BYTES)return;
   if(!operation.equals("subscribe")){
    String response;
    try {
     JSONObject result=switch(operation){
      case "settings"->settings(message);
      case "read"->snapshot();
      case "falCredential"->NativeBridge.byok.falCredential();
      case "liveCredential"->NativeBridge.byok.liveCredential();
      case "mossCredential"->NativeBridge.byok.mossCredential();
      case "qwenCredential"->NativeBridge.byok.qwenCredential();
      case "localCredential"->localCredential(message);
      case "prepareTranslation"->AudioTextTranslation.prepare();
      case "translate"->AudioTextTranslation.translate(message);
      case "configureReading","resetReading"->configureReading(message);
      default->throw new IOException("Unknown voice configuration operation");
     };
     response=answer(result);
    } catch(Exception error) {response=refusal(operation,error);}
    s.getOutputStream().write(response.getBytes(StandardCharsets.UTF_8));return;
   }
   if(!SUBSCRIPTIONS.tryAcquire())return;
   Thread stream;
   try{stream=new Thread(()->{try{subscribe(socket);}finally{SUBSCRIPTIONS.release();}},"audio-config-subscriber");stream.setDaemon(true);stream.start();}
   catch(Throwable unavailable){SUBSCRIPTIONS.release();throw unavailable;}
   handedOff=true;
  }catch(Exception ignored){}finally{if(!handedOff)closeQuietly(socket);}
 }
 /** The next line for a subscriber: a pushed snapshot, or after an idle period the last one again. */
 static String nextFrame(BlockingQueue<String> queue,String last,long seconds)throws InterruptedException{
  String next=queue.poll(seconds,TimeUnit.SECONDS);return next!=null?next:last;
 }
 private static void subscribe(LocalSocket s){
  try(s){
   BlockingQueue<String> queue=new ArrayBlockingQueue<>(16);attach(s,queue);
   // Pushed by changed() (local writes and Settings change events reported by the assistant's
   // observer, including its resync when it is recreated). An idle period only resends the last
   // snapshot so a closed engine socket is noticed; it never re-reads the configuration.
   String last=null;
   while(true){String next=nextFrame(queue,last,KEEPALIVE_SECONDS);if(next==null)continue;last=next;s.getOutputStream().write((next+"\n").getBytes(StandardCharsets.UTF_8));s.getOutputStream().flush();}
  }catch(Exception ignored){}finally{subscribers.remove(s);}
 }
}
