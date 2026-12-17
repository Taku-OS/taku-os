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
 private static final Set<String> LIVE_PROFILES=Set.of(DEFAULT_LIVE_PROFILE,GEMINI_LIVE_PROFILE,MOSS_LIVE_PROFILE);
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
  * bounded pool and refused when it is full, never by a thread each. Only the audio host passes
  * the check; its long-lived subscriptions get their own threads, at most [MAX_SUBSCRIPTIONS].
  */
 static final int REQUEST_WORKERS=4,REQUEST_QUEUE=16,MAX_SUBSCRIPTIONS=4;
 private static final ExecutorService REQUESTS=new ThreadPoolExecutor(REQUEST_WORKERS,REQUEST_WORKERS,0,TimeUnit.SECONDS,
  new ArrayBlockingQueue<>(REQUEST_QUEUE),r->{Thread t=new Thread(r,"audio-config-peer");t.setDaemon(true);return t;});
 static final Semaphore SUBSCRIPTIONS=new Semaphore(MAX_SUBSCRIPTIONS);
 private static void closeQuietly(LocalSocket socket){try{socket.close();}catch(IOException ignored){}}
 private static boolean trusted(int uid)throws Exception {
  Object pm=Class.forName("android.app.ActivityThread").getDeclaredMethod("getPackageManager").invoke(null);
  Class<?> api=Class.forName("android.content.pm.IPackageManager");
  String[] packages=(String[])api.getMethod("getPackagesForUid",int.class).invoke(pm,uid);
  if(packages==null||packages.length!=1||!packages[0].equals("org.agentos.audio"))return false;
  for(Method method:api.getMethods())if(method.getName().equals("checkUidSignatures")) {
   Object result=method.getParameterCount()==2?method.invoke(pm,uid,1000):method.invoke(pm,uid,1000,0);
   return ((Integer)result)==0;
  }
  return false;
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
 private static final List<String> DICTATION_FIELDS=List.of("primaryProfileId","fallbackProfileId","language");
 /** A complete, valid dictation block (the saved shape), before the fal credential check. */
 private static boolean validDictation(JSONObject value){
  if(value.length()!=DICTATION_FIELDS.size()||!DICTATION_FIELDS.stream().allMatch(value::has))return false;
  Object primary=value.opt("primaryProfileId"),fallback=value.opt("fallbackProfileId"),language=value.opt("language");
  return primary instanceof String&&DICTATION_PROFILES.contains(primary)
   &&(JSONObject.NULL.equals(fallback)||fallback instanceof String&&DICTATION_PROFILES.contains(fallback)&&!fallback.equals(primary))
   &&language instanceof String&&DICTATION_LANGUAGES.contains(language);
 }
 private static JSONObject dictationProfile(JSONObject value)throws Exception {
  Object primary=value.opt("primaryProfileId");
  if(!(primary instanceof String)||!DICTATION_PROFILES.contains(primary))
   throw new AudioConfigFailure("INVALID_ARGUMENT","Select an available home dictation backend");
  Object rawFallback=value.opt("fallbackProfileId");
  if(!(rawFallback instanceof String)&&!JSONObject.NULL.equals(rawFallback))
   throw new AudioConfigFailure("INVALID_ARGUMENT","Select an available fallback backend");
  String fallback=rawFallback instanceof String?(String)rawFallback:null;
  if(fallback!=null&&(!DICTATION_PROFILES.contains(fallback)||fallback.equals(primary)))
   throw new AudioConfigFailure("INVALID_ARGUMENT","The fallback backend must differ from the primary backend");
  Object language=value.opt("language");
  if(!(language instanceof String)||!DICTATION_LANGUAGES.contains(language))
   throw new AudioConfigFailure("INVALID_ARGUMENT","Select an available recognition language");
  if("fal-whisper".equals(primary)||"fal-whisper".equals(fallback)) {
   JSONObject fal=NativeBridge.byok.falSettings();
   if(!fal.optBoolean("configured"))throw new AudioConfigFailure("PROVIDER_NOT_CONFIGURED","First add or save your fal Key again in Taku Audio");
  }
  return new JSONObject().put("primaryProfileId",primary).put("fallbackProfileId",fallback==null?JSONObject.NULL:fallback).put("language",language);
 }
 /**
  * The fields a request names replace the saved ones; the others stay as saved (the defaults when
  * nothing is saved). A page still showing an old value therefore cannot write it back when the
  * user changes a different field. Choosing the saved fallback as primary clears the fallback, as
  * the settings page always did. A saved block that cannot be read is only replaced by a request
  * naming every field.
  */
 private static JSONObject mergeDictation(Object saved,JSONObject request)throws Exception {
  JSONObject base;
  if(DICTATION_FIELDS.stream().allMatch(request::has))base=new JSONObject();
  else if(saved==null)base=new JSONObject().put("primaryProfileId","zipformer").put("fallbackProfileId",JSONObject.NULL).put("language","system");
  else if(saved instanceof JSONObject&&validDictation((JSONObject)saved))base=(JSONObject)saved;
  else throw new AudioConfigFailure("SETTINGS_UNREADABLE","Saved voice settings cannot be read; no configuration was changed");
  JSONObject merged=new JSONObject();
  for(String field:DICTATION_FIELDS)merged.put(field,request.has(field)?request.opt(field):base.opt(field));
  if(request.has("primaryProfileId")&&!request.has("fallbackProfileId")&&merged.opt("primaryProfileId").equals(merged.opt("fallbackProfileId")))
   merged.put("fallbackProfileId",JSONObject.NULL);
  return dictationProfile(merged);
 }
 /** Same root monitor as reading writes, so the merge reads the block it replaces. */
 private static synchronized void writeDictation(JSONObject request,boolean reset)throws Exception {
  if(!DICTATION_SCOPE.equals(request.optString("scope")))
   throw new AudioConfigFailure("INVALID_ARGUMENT","Select an available home dictation settings scope");
  if(!reset&&DICTATION_FIELDS.stream().noneMatch(request::has))
   throw new AudioConfigFailure("INVALID_ARGUMENT","Select a home dictation backend or language");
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
  } else {
   Object saved=existing instanceof JSONObject?dictation.opt(DICTATION_SCOPE):existing;
   dictation.put(DICTATION_SCOPE,mergeDictation(saved,request));
  }
  current.put("dictation",dictation);
  current.put("revision",current.getLong("revision")+1);
  SystemAi.save(new File(SystemAi.ROOT,"audio-settings.json"),current);changed();
 }
 /** First voice per language in the engine's VoiceCatalog, which the settings page shows when none is saved. */
 private static final Map<String,String> DEFAULT_VOICES=Map.of("zh-CN","zh-CN-local-3","en-US","en-US-local-0");
 private static JSONObject readingProfile(String language,Object voice,Object speed)throws Exception {
  double value=speed instanceof Number?((Number)speed).doubleValue():Double.NaN;
  if(!(voice instanceof String)||!((String)voice).matches(java.util.regex.Pattern.quote(language)+"-local-[0-9]{1,3}")||!Double.isFinite(value)||value<.5||value>2)
   throw new AudioConfigFailure("INVALID_ARGUMENT","Select an available reading language, voice, and speed");
  return new JSONObject().put("voiceId",voice).put("speed",value);
 }
 /**
  * Writes the voice and/or speed a request names over the saved profile for that language (the
  * defaults when none is saved), so a page still showing an old voice cannot write it back when
  * only the speed changed, and the reverse. A saved profile that cannot be read is only replaced
  * by a request naming both.
  */
 private static synchronized void writeReading(JSONObject request,boolean reset)throws Exception {
  Object rawLanguage=request.opt("language");
  if(!(rawLanguage instanceof String)||!DEFAULT_VOICES.containsKey(rawLanguage))
   throw new AudioConfigFailure("INVALID_ARGUMENT","Select an available reading language, voice, and speed");
  String language=(String)rawLanguage;
  boolean voice=request.has("voiceId"),speed=request.has("speed");
  if(!reset&&!voice&&!speed)throw new AudioConfigFailure("INVALID_ARGUMENT","Select an available reading language, voice, and speed");
  JSONObject current=audioSettings(),profiles=current.getJSONObject("profiles");
  if(reset)profiles.remove(language);
  else {
   JSONObject base;
   if(voice&&speed)base=new JSONObject();
   else if(!profiles.has(language))base=new JSONObject().put("voiceId",DEFAULT_VOICES.get(language)).put("speed",1.0);
   else {
    Object saved=profiles.opt(language);
    try {base=readingProfile(language,((JSONObject)saved).opt("voiceId"),((JSONObject)saved).opt("speed"));}
    catch(ClassCastException|AudioConfigFailure unreadable){throw new AudioConfigFailure("SETTINGS_UNREADABLE","Saved voice settings cannot be read; no configuration was changed");}
   }
   profiles.put(language,readingProfile(language,voice?request.opt("voiceId"):base.opt("voiceId"),speed?request.opt("speed"):base.opt("speed")));
  }
  current.put("revision",current.getLong("revision")+1);
  SystemAi.save(new File(SystemAi.ROOT,"audio-settings.json"),current);changed();
 }
 private static JSONObject configureReading(JSONObject request)throws Exception {
  writeReading(request,request.optString("op").equals("resetReading"));return snapshot();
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
 private static JSONObject liveSettings(JSONObject audio,JSONObject fal)throws Exception {
  Object profileId=liveProfileId(audio,NativeBridge.byok);
  if(!(profileId instanceof String)||!LIVE_PROFILES.contains(profileId))
   throw new AudioConfigFailure("SETTINGS_UNREADABLE","Select the Live Talk provider again");
  JSONObject gemini=NativeBridge.byok.geminiSettings(),moss=NativeBridge.byok.mossSettings();
  boolean configured=(GEMINI_LIVE_PROFILE.equals(profileId)?gemini:MOSS_LIVE_PROFILE.equals(profileId)?moss:fal).getBoolean("configured");
  return new JSONObject().put("profileId",profileId).put("configured",configured).put("gemini",gemini).put("moss",moss)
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
 private static JSONObject snapshot()throws Exception {
  JSONObject c=SystemAi.config(),reading=audioSettings();
  JSONObject fal=NativeBridge.byok.falSettings();
  return new JSONObject().put("enabled",c.optBoolean("enabled")).put("audioEnabled",c.optBoolean("audioEnabled",true))
   .put("textTranslationConfigured",!MagpieSettings.binding("org.agentos.audio","text").isBlank()).put("systemRevision",c.optLong("revision")).put("audioRevision",reading.getLong("revision")).put("reading",reading.getJSONObject("profiles")).put("dictation",dictation(reading)).put("apps",consumers(c.getJSONObject("apps")))
   .put("fal",fal).put("live",liveSettings(reading,fal)).put("wake",wakeSettings(reading));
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
    case "selectLiveProvider":selectLiveProvider(request.getString("profileId"));break;
    case "configureLiveTalk":configureLiveTalk(request.getBoolean("allowLockedReads"));break;
    case "configureWake":configureWake(request);break;
    case "setAudioEnabled":SystemAi.control(new JSONObject().put("action","configure").put("patch",new JSONObject().put("audioEnabled",request.getBoolean("enabled"))));break;
    case "configureReading","resetReading":writeReading(request,action.equals("resetReading"));break;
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
  // Configure requests name the fields they change; the rest keep their saved values.
  Set<String> optional=switch(action){
   case "configureReading"->Set.of("voiceId","speed");
   case "configureDictation"->Set.of("primaryProfileId","fallbackProfileId","language");
   default->Set.of();
  };
  Set<String> fields=switch(action){
   case "read","removeFalKey","removeLiveKey","removeMossKey"->Set.of("op","action");
   case "saveFalKey","saveLiveKey","saveMossKey"->Set.of("op","action","key");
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
  for(Iterator<String> keys=request.keys();keys.hasNext();)if(!fields.contains(keys.next()))throw new AudioConfigFailure("INVALID_ARGUMENT","Invalid voice settings parameters");
  for(String field:fields)if(!optional.contains(field)&&!request.has(field))throw new AudioConfigFailure("INVALID_ARGUMENT","Invalid voice settings parameters");
  if(!optional.isEmpty()&&optional.stream().noneMatch(request::has))throw new AudioConfigFailure("INVALID_ARGUMENT","Invalid voice settings parameters");
  for(String field:fields){
   if(!request.has(field))continue;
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
   case "falCredential","liveCredential","mossCredential"->"PROVIDER_NOT_CONFIGURED";
   case "prepareTranslation","translate"->"TEXT_TRANSLATION_FAILED";
   default->"UNSUPPORTED_OPERATION";
  };
 }
 private static String failureMessage(String operation,String code){
  return switch(code){
   case "POLICY_REVOKED"->"Voice AI is paused";
   case "PROVIDER_NOT_CONFIGURED"->operation.equals("liveCredential")?"Add or save your Gemini API key again in Taku Audio"
    :operation.equals("mossCredential")?"Add or save your MOSS API key again in Taku Audio":"Add or save your fal Key again in Taku Audio";
   case "SETTINGS_UNREADABLE"->"Saved voice settings cannot be read. Select them again in Taku Audio";
   case "SETTINGS_NOT_SAVED"->"Voice settings could not be saved";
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
   if(!trusted(s.getPeerCredentials().getUid()))return;
   s.setSoTimeout(5000);InputStream input=s.getInputStream();ByteArrayOutputStream request=new ByteArrayOutputStream();int value;
   while((value=input.read())!=-1&&value!=10){if(request.size()>=16384)return;request.write(value);}
   JSONObject message=new JSONObject(request.toString("UTF-8"));String operation=message.optString("op");
   if(!operation.equals("subscribe")){
    JSONObject response;
    try {
     JSONObject result=switch(operation){
      case "settings"->settings(message);
      case "read"->snapshot();
      case "falCredential"->NativeBridge.byok.falCredential();
      case "liveCredential"->NativeBridge.byok.liveCredential();
      case "mossCredential"->NativeBridge.byok.mossCredential();
      case "prepareTranslation"->AudioTextTranslation.prepare();
      case "translate"->AudioTextTranslation.translate(message);
      case "configureReading","resetReading"->configureReading(message);
      default->throw new IOException("Unknown voice configuration operation");
     };
     response=new JSONObject().put("ok",true).put("result",result);
    } catch(Exception error) {
     String code=failureCode(operation,error);
     response=new JSONObject().put("ok",false).put("code",code).put("message",failureMessage(operation,code));
    }
    s.getOutputStream().write((response.toString()+"\n").getBytes(StandardCharsets.UTF_8));return;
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
