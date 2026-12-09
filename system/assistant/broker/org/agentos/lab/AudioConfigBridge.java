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
 /** The two package manager answers the caller check needs. */
 interface Packages { String[] forUid(int uid)throws Exception; int signatures(int uid,int other)throws Exception; }
 interface PackagesLookup { Packages get()throws Exception; }
 /**
  * Asks the service manager for the package manager on every check. ActivityThread.getPackageManager()
  * keeps its first proxy for the life of the process; once system_server restarts that proxy is dead,
  * every check throws, and the engine gets no answer until the broker itself is restarted.
  */
 static final PackagesLookup SYSTEM_PACKAGES=()->{
  Object binder=Class.forName("android.os.ServiceManager").getMethod("getService",String.class).invoke(null,"package");
  if(binder==null)throw new IOException("The package manager is not registered");
  Class<?> api=Class.forName("android.content.pm.IPackageManager");
  Object pm=Class.forName("android.content.pm.IPackageManager$Stub").getMethod("asInterface",android.os.IBinder.class).invoke(null,binder);
  return new Packages(){
   @Override public String[] forUid(int uid)throws Exception{return (String[])api.getMethod("getPackagesForUid",int.class).invoke(pm,uid);}
   @Override public int signatures(int uid,int other)throws Exception{
    for(Method method:api.getMethods())if(method.getName().equals("checkUidSignatures"))
     return (Integer)(method.getParameterCount()==2?method.invoke(pm,uid,other):method.invoke(pm,uid,other,0));
    return -3; // PackageManager.SIGNATURE_NO_MATCH
   }
  };
 };
 /** Only the platform-signed audio host; a failed lookup or call refuses this connection and is not remembered. */
 static boolean trusted(int uid,PackagesLookup lookup)throws Exception {
  Packages packages=lookup.get();
  String[] names=packages.forUid(uid);
  if(names==null||names.length!=1||!names[0].equals("org.agentos.audio"))return false;
  return packages.signatures(uid,1000)==0;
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
  * Provider used while audio-settings.json has no liveProfileId. A device that already holds a
  * fal or Gemini key (and no MOSS key) keeps the provider it was using; everything else defaults
  * to MOSS-Live. The first credential save pins this value so adding a key never switches it.
  */
 static String defaultLiveProfile(ByokProviders byok) {
  if(byok.hasKeyFile(ByokProviders.MOSS_FILE))return MOSS_LIVE_PROFILE;
  if(byok.hasKeyFile("fal.json"))return DEFAULT_LIVE_PROFILE;
  if(byok.hasKeyFile(ByokProviders.GEMINI_FILE))return GEMINI_LIVE_PROFILE;
  return MOSS_LIVE_PROFILE;
 }
 /** Two-level standby for Live Talk; the saved value or these defaults, always within range. */
 static JSONObject standby(JSONObject audio)throws Exception {
  JSONObject saved=audio.optJSONObject("liveStandby");
  JSONObject result=new JSONObject().put("enabled",true).put("hotTimeoutSec",15).put("coldTimeoutSec",60).put("lockScreenWakeEnabled",true).put("alwaysOnWake",false).put("wakeMode","keyword").put("keywords",new JSONArray(List.of("Hey Taku","嘿 Taku")));
  if(saved==null)return result;
  // An unreadable saved value falls back to the defaults; it must never break the settings snapshot.
  try{return wakeFields(saved,standbyValue(saved));}catch(AudioConfigFailure invalid){return result;}
 }
 private static JSONObject standbyValue(JSONObject request)throws Exception {
  Object enabled=request.opt("enabled"),hot=request.opt("hotTimeoutSec"),cold=request.opt("coldTimeoutSec"),lock=request.opt("lockScreenWakeEnabled");
  if(!(enabled instanceof Boolean)||!(lock instanceof Boolean)||!(hot instanceof Integer)||!(cold instanceof Integer)
    ||(Integer)hot<5||(Integer)hot>120||(Integer)cold<15||(Integer)cold>600)
   throw new AudioConfigFailure("INVALID_ARGUMENT","Standby needs on/off switches, a 5–120 s hot timeout and a 15–600 s cold timeout");
  return new JSONObject().put("enabled",enabled).put("hotTimeoutSec",hot).put("coldTimeoutSec",cold).put("lockScreenWakeEnabled",lock);
 }
 private static JSONObject wakeFields(JSONObject source,JSONObject target)throws Exception {
  Object enabled=source.has("alwaysOnWake")?source.opt("alwaysOnWake"):false;
  Object mode=source.has("wakeMode")?source.opt("wakeMode"):"keyword";
  JSONArray words=source.has("keywords")?source.optJSONArray("keywords"):new JSONArray(List.of("Hey Taku","嘿 Taku"));
  if(!(enabled instanceof Boolean)||!(mode instanceof String)||!Set.of("keyword","speech").contains(mode)||words==null||words.length()<1||words.length()>2)
   throw new AudioConfigFailure("INVALID_ARGUMENT","Invalid wake settings");
  Set<String> seen=new HashSet<>();
  for(int i=0;i<words.length();i++){
   Object word=words.opt(i);
   if(!(word instanceof String)||!Set.of("Hey Taku","嘿 Taku").contains(word)||!seen.add((String)word))
    throw new AudioConfigFailure("INVALID_ARGUMENT","Invalid wake keyword");
  }
  return target.put("alwaysOnWake",enabled).put("wakeMode",mode).put("keywords",words);
 }
 private static final List<String> STANDBY_FIELDS=List.of("enabled","hotTimeoutSec","coldTimeoutSec","lockScreenWakeEnabled");
 private static final List<String> WAKE_FIELDS=List.of("alwaysOnWake","wakeMode","keywords");
 /**
  * configureLiveStandby and configureWake are patches of the one saved liveStandby value: the request
  * carries any of its command's fields, and a field it leaves out keeps the saved value, or the default
  * a read reports when nothing valid is saved. keywords, when present, replaces the whole list. Read,
  * merge, validation of the merged value and the write share this class's monitor with every other
  * writer of audio-settings.json, so a caller holding an old snapshot cannot put back a field it did
  * not mean to change, and two patches of different fields both land.
  */
 private static synchronized void patchStandby(JSONObject request,List<String> fields)throws Exception {
  JSONObject current;
  try {current=audioSettings();current.getLong("revision");current.getJSONObject("profiles");}
  catch(Exception unreadable){throw new AudioConfigFailure("SETTINGS_UNREADABLE","Saved voice settings cannot be read; no configuration was changed");}
  JSONObject merged=standby(current);
  for(String field:fields)if(request.has(field))merged.put(field,request.get(field));
  JSONObject value=wakeFields(merged,standbyValue(merged));
  if(value.toString().equals(String.valueOf(current.optJSONObject("liveStandby"))))return;
  current.put("liveStandby",value).put("revision",current.getLong("revision")+1);
  SystemAi.save(new File(SystemAi.ROOT,"audio-settings.json"),current);changed();
 }
 /**
  * Live Talk robot remote control: the gateway address, the on/off switch and the camera frame rate
  * are saved here; the gateway's bearer token stays with the voice keys and is only reported masked.
  */
 private static final List<String> ROBOT_FIELDS=List.of("enabled","endpoint","fps");
 static final int ROBOT_FPS_MIN=1,ROBOT_FPS_MAX=5,ROBOT_FPS_DEFAULT=4,ROBOT_ENDPOINT_MAX=200;
 private static final java.util.regex.Pattern ROBOT_ENDPOINT=java.util.regex.Pattern.compile(
  "(https?)://(\\[[0-9A-Fa-f:.]{2,45}\\]|[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*)(?::([1-9][0-9]{0,4}))?");
 private static final java.util.regex.Pattern IPV4=java.util.regex.Pattern.compile("(0|[1-9][0-9]{0,2})\\.(0|[1-9][0-9]{0,2})\\.(0|[1-9][0-9]{0,2})\\.(0|[1-9][0-9]{0,2})");
 /** The saved value or the defaults (off, no address, 4 fps), with the token only as configured/masked. */
 static JSONObject robot(JSONObject audio,JSONObject token)throws Exception {
  JSONObject value=savedRobot(audio);
  return new JSONObject().put("enabled",value.get("enabled")).put("endpoint",value.get("endpoint"))
   .put("tokenConfigured",token.optBoolean("configured")).put("tokenMasked",token.isNull("masked")?JSONObject.NULL:token.get("masked"))
   .put("fps",value.get("fps"));
 }
 private static JSONObject savedRobot(JSONObject audio)throws Exception {
  JSONObject saved=audio.optJSONObject("liveRobot");
  // An unreadable saved value falls back to the defaults; it must never break the settings snapshot.
  if(saved!=null)try{return robotValue(saved);}catch(AudioConfigFailure invalid){}
  return new JSONObject().put("enabled",false).put("endpoint","").put("fps",ROBOT_FPS_DEFAULT);
 }
 private static JSONObject robotValue(JSONObject request)throws Exception {
  Object enabled=request.opt("enabled"),endpoint=request.opt("endpoint"),fps=request.opt("fps");
  if(!(enabled instanceof Boolean)||!(endpoint instanceof String)||!(fps instanceof Integer)||(Integer)fps<ROBOT_FPS_MIN||(Integer)fps>ROBOT_FPS_MAX)
   throw new AudioConfigFailure("INVALID_ARGUMENT","Robot control needs an on/off switch, a gateway address and 1–5 camera frames per second");
  String address=robotEndpoint((String)endpoint);
  if((Boolean)enabled&&address.isEmpty())
   throw new AudioConfigFailure("INVALID_ARGUMENT","Enter the robot gateway address before turning robot control on");
  return new JSONObject().put("enabled",enabled).put("endpoint",address).put("fps",fps);
 }
 /**
  * "" clears the address. Otherwise http(s)://host[:port] and nothing else, at most 200 characters.
  * Plain http carries the bearer token unencrypted, so it is accepted only for this phone and the
  * local network: loopback, RFC 1918, link-local and .local (mDNS) hosts. https is accepted anywhere.
  */
 static String robotEndpoint(String value)throws AudioConfigFailure {
  if(value.isEmpty())return value;
  java.util.regex.Matcher parts=ROBOT_ENDPOINT.matcher(value);
  if(value.length()>ROBOT_ENDPOINT_MAX||!parts.matches()||parts.group(3)!=null&&Integer.parseInt(parts.group(3))>65535)
   throw new AudioConfigFailure("INVALID_ARGUMENT","Enter the robot gateway as http(s)://host[:port] with no path, query or sign-in part");
  String host=parts.group(2).toLowerCase(Locale.ROOT);
  byte[] address=null;
  if(host.startsWith("[")) {
   // Hex digits, colons and dots only, so this parses a literal and never resolves a name.
   try{address=java.net.InetAddress.getByName(host).getAddress();}
   catch(Exception invalid){throw new AudioConfigFailure("INVALID_ARGUMENT","Enter the robot gateway as http(s)://host[:port] with no path, query or sign-in part");}
  } else {
   java.util.regex.Matcher quad=IPV4.matcher(host);
   if(quad.matches()) {
    address=new byte[4];
    for(int i=0;i<4;i++){int part=Integer.parseInt(quad.group(i+1));if(part>255){address=null;break;}address[i]=(byte)part;}
   }
  }
  if(parts.group(1).equals("http")&&!localHost(host,address))
   throw new AudioConfigFailure("INVALID_ARGUMENT","Plain http is only for a robot gateway on this phone or the local network; use https for other hosts");
  return value;
 }
 private static boolean localHost(String host,byte[] address) {
  if(address==null)return !host.matches("[0-9.]+")&&(host.equals("localhost")||host.endsWith(".local"));
  int a=address[0]&255,b=address[1]&255;
  if(address.length==4)return a==127||a==10||a==172&&(b&0xf0)==16||a==192&&b==168||a==169&&b==254;
  boolean loopback=address[15]==1;for(int i=0;i<15;i++)loopback&=address[i]==0;
  return loopback||a==0xfe&&(b&0xc0)==0x80;
 }
 /**
  * A patch: the request carries any of enabled, endpoint and fps, and a field it leaves out keeps the
  * saved value. Read, merge, validation of the merged value and the write share this class's monitor
  * with every other writer of audio-settings.json, so a caller holding an old snapshot cannot put back
  * a field it did not mean to change, and two patches of different fields both land.
  */
 private static synchronized void configureRobot(JSONObject request)throws Exception {
  JSONObject current;
  try {current=audioSettings();current.getLong("revision");current.getJSONObject("profiles");}
  catch(Exception unreadable){throw new AudioConfigFailure("SETTINGS_UNREADABLE","Saved voice settings cannot be read; no configuration was changed");}
  JSONObject merged=savedRobot(current);
  for(String field:ROBOT_FIELDS)if(request.has(field))merged.put(field,request.get(field));
  JSONObject value=robotValue(merged);
  if(value.toString().equals(String.valueOf(current.optJSONObject("liveRobot"))))return;
  current.put("liveRobot",value).put("revision",current.getLong("revision")+1);
  SystemAi.save(new File(SystemAi.ROOT,"audio-settings.json"),current);changed();
 }
 private static JSONObject liveSettings(JSONObject audio,JSONObject fal)throws Exception {
  Object profileId=audio.has("liveProfileId")?audio.opt("liveProfileId"):defaultLiveProfile(NativeBridge.byok);
  if(!(profileId instanceof String)||!LIVE_PROFILES.contains(profileId))
   throw new AudioConfigFailure("SETTINGS_UNREADABLE","Select the Live Talk provider again");
  JSONObject gemini=NativeBridge.byok.geminiSettings(),moss=NativeBridge.byok.mossSettings();
  boolean configured=(GEMINI_LIVE_PROFILE.equals(profileId)?gemini:MOSS_LIVE_PROFILE.equals(profileId)?moss:fal).getBoolean("configured");
  return new JSONObject().put("profileId",profileId).put("configured",configured).put("gemini",gemini).put("moss",moss).put("standby",standby(audio))
   .put("robot",robot(audio,NativeBridge.byok.robotSettings()));
 }
 /** Stores the effective default provider before a voice key changes which default applies. */
 static synchronized void pinLiveDefault()throws Exception {
  JSONObject current;
  try {current=audioSettings();current.getLong("revision");current.getJSONObject("profiles");}
  catch(Exception unreadable){return;}
  if(current.has("liveProfileId"))return;
  current.put("liveProfileId",defaultLiveProfile(NativeBridge.byok)).put("revision",current.getLong("revision")+1);
  SystemAi.save(new File(SystemAi.ROOT,"audio-settings.json"),current);
 }
 private static synchronized void selectLiveProvider(String profileId)throws Exception {
  if(!LIVE_PROFILES.contains(profileId))
   throw new AudioConfigFailure("INVALID_ARGUMENT","Select an available Live Talk provider");
  JSONObject current;
  try {current=audioSettings();current.getLong("revision");current.getJSONObject("profiles");}
  catch(Exception unreadable){throw new AudioConfigFailure("SETTINGS_UNREADABLE","Saved voice settings cannot be read; no configuration was changed");}
  if(profileId.equals(current.opt("liveProfileId")))return;
  current.put("liveProfileId",profileId).put("revision",current.getLong("revision")+1);
  SystemAi.save(new File(SystemAi.ROOT,"audio-settings.json"),current);changed();
 }
 private static JSONObject snapshot()throws Exception {
  JSONObject c=SystemAi.config(),reading=audioSettings();
  JSONObject fal=NativeBridge.byok.falSettings();
  return new JSONObject().put("enabled",c.optBoolean("enabled")).put("audioEnabled",c.optBoolean("audioEnabled",true))
   .put("textTranslationConfigured",!MagpieSettings.binding("org.agentos.audio","text").isBlank()).put("systemRevision",c.optLong("revision")).put("audioRevision",reading.getLong("revision")).put("reading",reading.getJSONObject("profiles")).put("dictation",dictation(reading)).put("apps",consumers(c.getJSONObject("apps")))
   .put("fal",fal).put("live",liveSettings(reading,fal));
 }
 private static JSONObject settingsSnapshot(JSONObject fal)throws Exception {
  JSONObject config=SystemAi.config(),audio=audioSettings();
  if(fal==null)fal=NativeBridge.byok.falSettings();
  return new JSONObject().put("enabled",config.getBoolean("enabled")).put("audioEnabled",config.optBoolean("audioEnabled",true))
   .put("systemRevision",config.getLong("revision")).put("audioRevision",audio.getLong("revision"))
   .put("reading",audio.getJSONObject("profiles")).put("dictation",dictation(audio))
   .put("fal",fal).put("live",liveSettings(audio,fal));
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
    case "saveRobotToken","removeRobotToken":NativeBridge.byok.robotControl(request);break;
    case "configureLiveRobot":configureRobot(request);break;
    case "configureWake":patchStandby(request,WAKE_FIELDS);break;
    case "configureLiveStandby":patchStandby(request,STANDBY_FIELDS);break;
    case "selectLiveProvider":selectLiveProvider(request.getString("profileId"));break;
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
   case "read","removeFalKey","removeLiveKey","removeMossKey","removeRobotToken"->Set.of("op","action");
   case "saveFalKey","saveLiveKey","saveMossKey","saveRobotToken"->Set.of("op","action","key");
   case "configureLiveRobot"->Set.of("op","action","enabled","endpoint","fps");
   case "selectFalModel"->Set.of("op","action","model");
   case "selectLiveProvider"->Set.of("op","action","profileId");
   case "configureWake"->Set.of("op","action","alwaysOnWake","wakeMode","keywords");
   case "configureLiveStandby"->Set.of("op","action","enabled","hotTimeoutSec","coldTimeoutSec","lockScreenWakeEnabled");
   case "setAudioEnabled"->Set.of("op","action","enabled");
   case "configureReading"->Set.of("op","action","language","voiceId","speed");
   case "resetReading"->Set.of("op","action","language");
   case "configureDictation"->Set.of("op","action","scope","primaryProfileId","fallbackProfileId","language");
   case "resetDictation"->Set.of("op","action","scope");
   default->throw new AudioConfigFailure("UNSUPPORTED_OPERATION","Voice settings operation is unavailable");
  };
  // These three are patches: at least one of their fields. Every other action takes exactly its fields.
  boolean patch=Set.of("configureLiveRobot","configureLiveStandby","configureWake").contains(action);
  if(patch?request.length()<3||request.length()>fields.size():request.length()!=fields.size())throw new AudioConfigFailure("INVALID_ARGUMENT","Invalid voice settings parameters");
  for(Iterator<String> keys=request.keys();keys.hasNext();)if(!fields.contains(keys.next()))throw new AudioConfigFailure("INVALID_ARGUMENT","Invalid voice settings parameters");
  for(String field:fields){
   if(patch&&!request.has(field))continue;
   Object value=request.opt(field);
   boolean valid=field.equals("enabled")||field.equals("lockScreenWakeEnabled")||field.equals("alwaysOnWake")?value instanceof Boolean
    :field.equals("keywords")?value instanceof JSONArray
    :field.equals("hotTimeoutSec")||field.equals("coldTimeoutSec")||field.equals("fps")?value instanceof Integer
    :field.equals("speed")?value instanceof Number&&Double.isFinite(((Number)value).doubleValue())
    :field.equals("fallbackProfileId")?value instanceof String||JSONObject.NULL.equals(value)
    :value instanceof String;
   if(!valid)throw new AudioConfigFailure("INVALID_ARGUMENT","Invalid voice settings parameter type");
  }
  return action;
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
   case "robotCredential"->"ROBOT_NOT_CONFIGURED";
   case "prepareTranslation","translate"->"TEXT_TRANSLATION_FAILED";
   default->"UNSUPPORTED_OPERATION";
  };
 }
 private static String failureMessage(String operation,String code){
  return switch(code){
   case "POLICY_REVOKED"->"Voice AI is paused";
   case "PROVIDER_NOT_CONFIGURED"->operation.equals("liveCredential")?"Add or save your Gemini API key again in Taku Audio"
    :operation.equals("mossCredential")?"Add or save your MOSS API key again in Taku Audio":"Add or save your fal Key again in Taku Audio";
   case "ROBOT_NOT_CONFIGURED"->"Add or save the robot gateway token again in Taku Audio";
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
   if(!trusted(s.getPeerCredentials().getUid(),SYSTEM_PACKAGES))return;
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
      case "robotCredential"->NativeBridge.byok.robotCredential();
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
