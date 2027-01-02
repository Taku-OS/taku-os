// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.agentos.lab;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.SystemClock;
import android.system.*;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;

/** Development-image, device-local current-frame relay. No network, camera acquisition or task log. */
final class CameraTryOnRelay {
 static final int MAX_JPEG=400*1024, MAX_JSON=2048, MAX_CONFIG=65536;
 static final String JOURNAL="tryon-phone-recovery.json", BACKUP="tryon-phone-backup.properties";
 static final String PIXEL_RELAY_ROOT = "/data/misc/taku-meeting-camera-relay";
 private static final String CONFIG = "config.properties";
 private static final String STAGED = CONFIG + ".new";
 private static final String DATA_CONTEXT = "u:object_r:taku_camera_effect_data_file:s0";
 private static final String PROCESS_CONTEXT = "u:r:taku_camera_effect:s0";
 private static final List<String> LOADED_RECEIPTS = List.of(
     "config-loaded.sha256", "config-crt-loaded.sha256", "config-preset-loaded.sha256");
 private static final Set<String> RECEIPTS = Set.of(
     "config-loaded.sha256", "config-crt-loaded.sha256", "config-preset-loaded.sha256",
     "config-prepared.sha256", "config-crt-prepared.sha256", "config-preset-prepared.sha256");
 static final Engine engine=new Engine(new DeviceBackend());
 static final ScheduledExecutorService watchdog=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"tryon-relay-watchdog");t.setDaemon(true);return t;});
 static {watchdog.scheduleWithFixedDelay(engine::tick,250,250,TimeUnit.MILLISECONDS);}
 static void initialize(){}
 static JSONObject control(JSONObject request){return engine.control(request);}
 static boolean active(){synchronized(engine){return engine.active!=null;}}
 interface Backend {
  File directory();
  default boolean managesConfig() { return true; }
  default File relayFile(String name) { return new File(new File(directory(), "cloud-relay"), name); }
  void guard() throws Exception;
  String enabled() throws Exception;
  void enable(String value) throws Exception;
  default void enableExpected(String value,String expected)throws Exception {
   if(!enabled().equals(expected))throw new NoSwitchWrite(fail("configuration_changed"));
   enable(value);
  }
  void awaitReceipt(String name, String sha) throws Exception;
  long now();boolean exists(File path)throws Exception;byte[] read(File path,int max)throws Exception;
  void atomic(File path,byte[] bytes,boolean exclusive)throws Exception;void directory(File path)throws Exception;
  void remove(File path)throws Exception;
 }
 static final class Pending extends IOException {}
 static final class NoSwitchWrite extends IOException { NoSwitchWrite(Exception cause){super(cause);} }
 static final class Failure extends IOException {final String code;Failure(String c){code=c;}}
 static Failure fail(String c){return new Failure(c);}
 static JSONObject result(boolean ok,String code)throws JSONException{return new JSONObject().put("ok",ok).put("code",code);}
 static long integer(JSONObject p,String key,long min,long max)throws Exception {
  Object n=p.opt(key);if(!(n instanceof Long)&&!(n instanceof Integer))throw fail("invalid_request");long v=((Number)n).longValue();if(v<min||v>max)throw fail("invalid_request");return v;
 }
 static void keys(JSONObject p,String... allowed)throws Exception {Set<String> set=new HashSet<>(Arrays.asList(allowed));for(Iterator<String> it=p.keys();it.hasNext();)if(!set.contains(it.next()))throw fail("invalid_request");}
 static String sha(byte[] bytes) throws Exception {
  return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
 }
 static byte[] text(String value){return value.getBytes(StandardCharsets.UTF_8);}
 static Properties properties(byte[] value)throws Exception {Properties p=new Properties();p.load(new ByteArrayInputStream(value));return p;}
 static final class Session {
  String id,originalAi,originalSha,temporarySha;byte[] original,temporary;long expiry,lastActivity,started,firstSourceAt,lastSourceAt,lastReturnAt,lastReturnSequence=-1,sourceSequence=-1;
  JSONObject source;boolean published,enabled;String candidateSha;
 }
 static final class Engine {
  final Backend io;Session active;String lastCode="idle",lastSession="";boolean recovered,lastRestored;long nextRecoveryAt;
  Engine(Backend b){io=b;}
  File root(String name){return new File(io.directory(),name);}File relay(String name){return io.relayFile(name);}File lock(String name){return new File(relay("launcher.lock"),name);}
  synchronized JSONObject control(JSONObject request){
   try {
    if(request==null)throw fail("invalid_request");keys(request,"op","args");if(!"cameraTryOn".equals(request.optString("op")))throw fail("invalid_request");
    JSONObject p=request.getJSONObject("args");String action=p.optString("action");
    if(action.equals("available")){
     keys(p,"action");
     if(active!=null)return safeFailure("bridge_busy");
     // Preflight only. Never acquire a lease or change camera configuration.
     io.guard();
     return result(true,"available");
    }
    if(action.equals("start")){keys(p,"action","durationMs");return start(integer(p,"durationMs",1,180000));}
    if(!Arrays.asList("status","source","return","stop").contains(action))throw fail("invalid_request");
    if(action.equals("source"))keys(p,"action","session","lastSourceSeq");else if(action.equals("return"))keys(p,"action","session","header","jpegBase64");else keys(p,"action","session");
    String id=p.getString("session");if(!id.matches("[a-f0-9]{32}"))throw fail("invalid_request");
    if(active==null){recover();if(!lastSession.isEmpty()&&!lastSession.equals(id))throw fail("session_mismatch");if(action.equals("stop"))return idleStop();return result(false,lastCode.equals("idle")?"no_session":lastCode).put("active",false).put("restored",restorationConfirmed());}
    if(!active.id.equals(id))throw fail("session_mismatch");Session s=active;
    if(action.equals("stop"))return stop("stopped");
    validateLease(s);s.lastActivity=io.now();
    if(action.equals("source"))return source(s,integer(p,"lastSourceSeq",-1,Long.MAX_VALUE));
    if(action.equals("return"))return returned(s,p.getJSONObject("header"),p.getString("jpegBase64"));
    return status(s);
   }catch(Failure failure){return safeFailure(failure.code);}
   catch(Exception failure){if(active!=null)stopQuiet("channel_failed");return safeFailure("bridge_failed");}
  }
  JSONObject safeFailure(String code){try{return result(false,code).put("active",active!=null);}catch(Exception impossible){return new JSONObject();}}
  void validateLease(Session s)throws Exception {
   if(io.now()>=s.expiry){stopQuiet("expired");throw fail("expired");}
   Properties p=properties(io.read(relay("session.properties"),MAX_JSON));
   if(!s.id.equals(p.getProperty("session"))||!Long.toString(s.expiry).equals(p.getProperty("expiresElapsedMs"))||p.containsKey("token"))throw fail("lease_changed");
   if(io.managesConfig()){
    Properties owner=properties(io.read(lock("owner.properties"),MAX_JSON));
    if(!s.id.equals(owner.getProperty("session"))||!Long.toString(s.expiry).equals(owner.getProperty("expiresElapsedMs")))throw fail("lease_changed");
   }else if(pixelOwner(s).getLong("expiresElapsedMs")!=s.expiry)throw fail("lease_changed");
  }
  JSONObject pixelOwner(Session s)throws Exception {
   JSONObject owner=new JSONObject(new String(io.read(root(JOURNAL),4096),StandardCharsets.UTF_8));
   if(owner.getInt("version")!=2||!s.id.equals(owner.getString("session"))
       ||!s.originalAi.equals(owner.getString("originalAi")))throw fail("lease_changed");
   return owner;
  }
  JSONObject start(long duration)throws Exception {
   recover();if(active!=null)throw fail("session_busy");
   if(io.exists(root(JOURNAL))||(io.managesConfig()&&io.exists(root(BACKUP))))throw fail("recovery_required");
   io.guard();io.directory(relay(""));
   if(io.exists(relay("session.properties"))||(io.managesConfig()&&io.exists(relay("launcher.lock"))))throw fail("session_busy");
   Session s=new Session();byte[] random=new byte[16];new SecureRandom().nextBytes(random);StringBuilder id=new StringBuilder();for(byte b:random)id.append(String.format(Locale.ROOT,"%02x",b&255));s.id=id.toString();
   s.started=s.lastActivity=io.now();s.expiry=s.started+duration;s.originalAi=io.enabled();
   if(!Arrays.asList("0","1").contains(s.originalAi))throw fail("configuration_invalid");
   if (io.managesConfig()) prepareConfig(s);
   if(io.managesConfig()){
    // mkdir is exclusive against the old PC launcher; never reclaim an unknown/stale lock.
    io.directory(relay("launcher.lock"));
    try {io.atomic(lock("owner.properties"),text("session="+s.id+"\nexpiresElapsedMs="+s.expiry+"\n"),true);}
    catch(Exception failure){throw fail("session_busy");}
   }else{
    // Pixel has a single broker writer. Its exclusive journal is both the
    // ownership record and the durable restoration instruction.
    save(s,true);
   }
   active=s;lastSession=s.id;lastRestored=false;
   try {
    if (io.managesConfig()) {
     io.atomic(root(BACKUP),s.original,true);save(s);
     if(!s.originalSha.equals(s.temporarySha))publish(s,s.temporary,s.originalSha);else io.awaitReceipt("config-loaded.sha256",s.originalSha);
     if(!sha(io.read(root(CONFIG),MAX_CONFIG)).equals(s.temporarySha))throw fail("configuration_changed");
    }
    if(!io.enabled().equals(s.originalAi))throw fail("configuration_changed");
    if(io.managesConfig()){
     io.enable("1");s.enabled=true;save(s);
    }else{
     if(s.originalAi.equals("0")){
      s.enabled=true;save(s);  // Restore only a property transition we may have started.
     }
     try{
      io.enableExpected("1",s.originalAi);
     }catch(NoSwitchWrite unchanged){
      s.enabled=false;save(s);
      throw unchanged;
     }
    }
    if(io.now()>=s.expiry)throw fail("setup_timeout");
    // Setup consumes the caller’s remaining preview budget. Never renew the lease here.
    s.started=s.lastActivity=io.now();save(s);
    if(io.managesConfig())io.atomic(lock("owner.properties"),text("session="+s.id+"\nexpiresElapsedMs="+s.expiry+"\n"),false);
    io.atomic(relay("session.properties"),text("session="+s.id+"\nexpiresElapsedMs="+s.expiry+"\n"),true);
    s.lastActivity=io.now();lastCode="started";
    return status(s).put("code","started");
   }catch(Exception failure){JSONObject stopped=stop("start_failed");if(!stopped.optBoolean("ok"))return stopped;throw fail("start_failed");}
  }
  void prepareConfig(Session s)throws Exception {
   for(String file:new String[]{STAGED,"agent-filter-pending.json","agent-background-pending.json"})
    if(io.exists(root(file)))throw fail("configuration_busy");
   s.original=io.read(root(CONFIG),MAX_CONFIG);s.originalSha=sha(s.original);
   String mode=properties(s.original).getProperty("mode","fake");
   if(!Arrays.asList("lut","solid","image").contains(mode))throw fail("configuration_invalid");
   s.temporary=mode.equals("lut")?join(s.original,text("\n\nintensity=0\n")):s.original;
   s.temporarySha=sha(s.temporary);
   if(s.temporary.length>MAX_CONFIG)throw fail("configuration_invalid");
  }
  static byte[] join(byte[] a,byte[] b){byte[] both=Arrays.copyOf(a,a.length+b.length);System.arraycopy(b,0,both,a.length,b.length);return both;}
  void save(Session s)throws Exception{save(s,!io.exists(root(JOURNAL)));}
  void save(Session s,boolean exclusive)throws Exception {
   JSONObject j=new JSONObject().put("version",io.managesConfig()?1:2).put("session",s.id)
       .put("expiresElapsedMs",s.expiry).put("originalAi",s.originalAi);
   if(io.managesConfig()) j.put("originalSha256",s.originalSha).put("temporarySha256",s.temporarySha)
       .put("published",s.published).put("enabled",s.enabled).put("candidateSha256",s.candidateSha==null?"":s.candidateSha);
   else j.put("switchArmed",s.enabled);
   io.atomic(root(JOURNAL),text(j.toString()),exclusive);
  }
  void publish(Session s,byte[] bytes,String expected)throws Exception {
   if(io.exists(root(STAGED)))throw fail("configuration_busy");String digest=sha(bytes);io.atomic(root(STAGED),bytes,true);s.candidateSha=digest;save(s);
   Properties candidate=properties(bytes);
   io.awaitReceipt(candidate.containsKey("film_preset")?"config-preset-prepared.sha256":candidate.containsKey("crt_profile")?"config-crt-prepared.sha256":"config-prepared.sha256",digest);
   if(!sha(io.read(root(CONFIG),MAX_CONFIG)).equals(expected)||!sha(io.read(root(STAGED),MAX_CONFIG)).equals(digest))throw fail("configuration_changed");
   Map<String,String> stamps=receiptStamps();
   // The engine serializes relay mutations around the same-device atomic rename.
   io.atomic(root(CONFIG),bytes,false);s.published=true;save(s);
   if(sha(io.read(root(STAGED),MAX_CONFIG)).equals(digest))io.remove(root(STAGED));s.candidateSha=null;
   awaitLoaded(digest,stamps);
  }
  private String receiptStamp(String name) throws IOException {
   Path receipt = root(name).toPath();
   try {
    BasicFileAttributes state = Files.readAttributes(receipt, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    if (!state.isRegularFile()) throw fail("invalid_config_receipt");
    return state.fileKey() + ":" + state.lastModifiedTime() + ":" + state.size();
   } catch (NoSuchFileException missing) {
    return "missing";
   }
  }

  private Map<String, String> receiptStamps() throws IOException {
   Map<String, String> stamps = new HashMap<>();
   for (String name : LOADED_RECEIPTS) stamps.put(name, receiptStamp(name));
   return stamps;
  }

  private void awaitLoaded(String sha, Map<String, String> previousStamps) throws Exception {
   Properties activeConfig = properties(io.read(root(CONFIG), MAX_CONFIG));
   List<String> names = new ArrayList<>(List.of("config-loaded.sha256"));
   if (activeConfig.containsKey("crt_profile")) names.add("config-crt-loaded.sha256");
   if (activeConfig.containsKey("film_preset")) names.add("config-preset-loaded.sha256");
   for (String name : names) io.awaitReceipt(name, sha);
   // A matching digest from the previous activation does not acknowledge this publication.
   long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
   while (System.nanoTime() < until) {
    if (!sha(io.read(root(CONFIG), MAX_CONFIG)).equals(sha)) throw fail("configuration_changed");
    boolean current = true;
    for (String name : names) {
     current &= !receiptStamp(name).equals(previousStamps.get(name)) && receiptMatches(root(name), sha);
    }
    if (current) return;
    Thread.sleep(50);
   }
   throw fail("configuration_load_unconfirmed");
  }

  JSONObject status(Session s)throws Exception {return result(true,"running").put("active",true).put("session",s.id).put("expiresElapsedMs",s.expiry).put("lastSourceSeq",s.sourceSequence).put("lastReturnSeq",s.lastReturnSequence).put("colorInput",true);}
  JSONObject source(Session s,long after)throws Exception {
   try {
    byte[] first=io.read(relay("source.json"),MAX_JSON);JSONObject m=new JSONObject(new String(first,StandardCharsets.UTF_8));if(!s.id.equals(m.optString("session")))return result(true,"waiting").put("available",false);validateSource(s,m);
    long seq=integer(m,"sourceSeq",0,Long.MAX_VALUE);if(seq<=after)return result(true,"waiting").put("available",false);
    byte[] jpeg=io.read(relay("source.jpg"),MAX_JPEG),second=io.read(relay("source.json"),MAX_JSON);
    if(!Arrays.equals(first,second)||!sha(jpeg).equals(m.getString("jpegSha256")))return result(true,"waiting").put("available",false);
    int[] dims=jpegDimensions(jpeg);if(dims[0]!=m.getInt("width")||dims[1]!=m.getInt("height"))throw fail("source_invalid");
    long captured=integer(m,"capturedElapsedMs",0,Long.MAX_VALUE),now=io.now();if(captured>now+100||now-captured>2000)return result(true,"waiting").put("available",false);
    s.source=m;s.sourceSequence=seq;s.lastSourceAt=now;if(s.firstSourceAt==0)s.firstSourceAt=now;
    return result(true,"frame").put("available",true).put("header",m).put("jpegBase64",Base64.getEncoder().encodeToString(jpeg));
   }catch(Pending pending){return result(true,"waiting").put("available",false);}
   catch(FileNotFoundException|NoSuchFileException pending){return result(true,"waiting").put("available",false);}
  }
  void validateSource(Session s,JSONObject m)throws Exception {
   keys(m,"session","sourceSeq","camera","stream","generation","modelRotation","width","height","copiedNs","capturedElapsedMs","jpegSha256");
   if(!s.id.equals(m.optString("session")))throw fail("source_invalid");
   integer(m,"sourceSeq",0,Long.MAX_VALUE);integer(m,"camera",0,Integer.MAX_VALUE);integer(m,"stream",0,Integer.MAX_VALUE);integer(m,"generation",0,Long.MAX_VALUE);integer(m,"copiedNs",0,Long.MAX_VALUE);
   long rotation=integer(m,"modelRotation",0,270);if(rotation%90!=0)throw fail("source_invalid");
   long w=integer(m,"width",1,1280),h=integer(m,"height",1,1280);if(w*h>1280*960||!m.optString("jpegSha256").matches("[a-f0-9]{64}"))throw fail("source_invalid");
  }
  JSONObject returned(Session s,JSONObject header,String encoded)throws Exception {
   keys(header,"session","sequence","camera","stream","sourceStream","generation","width","height");
   if(!s.id.equals(header.optString("session")))throw fail("session_mismatch");
   long sequence=integer(header,"sequence",1,Long.MAX_VALUE);if(sequence<=s.lastReturnSequence)throw fail("stale_sequence");
   long camera=integer(header,"camera",0,Integer.MAX_VALUE),stream=integer(header,"stream",0,Integer.MAX_VALUE),sourceStream=integer(header,"sourceStream",0,Integer.MAX_VALUE),generation=integer(header,"generation",0,Long.MAX_VALUE);
   if(stream!=sourceStream)throw fail("invalid_request");
   if(s.source==null||camera!=s.source.getLong("camera")||stream!=s.source.getLong("stream")||generation!=s.source.getLong("generation"))return result(true,"stale_return");
   // Read current producer identity as well: a new generation may have appeared since the last poll.
   try {JSONObject latest=new JSONObject(new String(io.read(relay("source.json"),MAX_JSON),StandardCharsets.UTF_8));validateSource(s,latest);if(camera!=latest.getLong("camera")||stream!=latest.getLong("stream")||generation!=latest.getLong("generation"))return result(true,"stale_return");}catch(Pending pending){return result(true,"stale_return");}
   long w=integer(header,"width",1,1280),h=integer(header,"height",1,1280);if(w*h>1280*960||encoded.length()>(MAX_JPEG+2)/3*4)throw fail("return_invalid");
   byte[] jpeg;try{jpeg=Base64.getDecoder().decode(encoded);}catch(IllegalArgumentException bad){throw fail("return_invalid");}int[] dims=jpegDimensions(jpeg);if(dims[0]!=w||dims[1]!=h)throw fail("return_invalid");
   JSONObject metadata=new JSONObject().put("session",s.id).put("sequence",sequence).put("camera",camera).put("stream",stream).put("sourceStream",stream).put("generation",generation).put("width",w).put("height",h).put("receivedElapsedMs",io.now()).put("jpegSha256",sha(jpeg));
   io.atomic(relay("remote.jpg"),jpeg,false);io.atomic(relay("remote.json"),text(metadata.toString()),false);s.lastReturnSequence=sequence;s.lastReturnAt=io.now();return result(true,"accepted");
  }
  synchronized void tick(){try {recover();Session s=active;if(s==null)return;
   long now=io.now();if(now>=s.expiry){stopQuiet("expired");return;}
   if(now-s.lastActivity>5000){stopQuiet("client_lost");return;}
   if((s.lastSourceAt==0&&now-s.started>30000)||(s.lastSourceAt>0&&now-s.lastSourceAt>4000)){stopQuiet("source_stalled");return;}
   if((s.lastReturnAt==0&&s.firstSourceAt>0&&now-s.firstSourceAt>30000)||(s.lastReturnAt>0&&now-s.lastReturnAt>4000)){stopQuiet("return_stalled");return;}
   validateLease(s);
   if(!io.enabled().equals("1")||(io.managesConfig()&&!sha(io.read(root(CONFIG),MAX_CONFIG)).equals(s.temporarySha)))
    stopQuiet("configuration_changed");
  }catch(Exception error){stopQuiet("channel_failed");}}
  void recover()throws Exception {
   if(recovered||active!=null||io.now()<nextRecoveryAt)return;
   nextRecoveryAt=io.now()+1000;
   if(!io.exists(root(JOURNAL))){
    recovered=!io.managesConfig()||!io.exists(root(BACKUP));
    if(!recovered)lastCode="recovery_required";
    return;
   }
   try{io.guard();}catch(Exception unavailable){recovered=false;lastRestored=false;lastCode="recovery_required";return;}
   try {
    JSONObject j=new JSONObject(new String(io.read(root(JOURNAL),4096),StandardCharsets.UTF_8));
    if(j.getInt("version")!=(io.managesConfig()?1:2))throw fail("recovery_required");
    Session s=new Session();s.id=j.getString("session");s.originalAi=j.getString("originalAi");
    if(!s.id.matches("[a-f0-9]{32}")||!Arrays.asList("0","1").contains(s.originalAi))throw fail("recovery_required");
    s.expiry=j.getLong("expiresElapsedMs");
    if(io.managesConfig()) recoverConfig(s,j);
    active=s;lastSession=s.id;recovered=stop("recovered").optBoolean("ok",false);
   }
   catch(Exception failure){recovered=false;lastCode="recovery_required";lastRestored=false;active=null;}
  }
  void recoverConfig(Session s,JSONObject j)throws Exception {
   s.original=io.read(root(BACKUP),MAX_CONFIG);s.originalSha=sha(s.original);
   if(!s.originalSha.equals(j.getString("originalSha256")))throw fail("recovery_required");
   s.temporarySha=j.getString("temporarySha256");
   if(!s.temporarySha.matches("[a-f0-9]{64}"))throw fail("recovery_required");
   s.published=j.optBoolean("published");s.enabled=j.optBoolean("enabled");
   String candidate=j.optString("candidateSha256","");
   if(!candidate.isEmpty()){
    if(!candidate.matches("[a-f0-9]{64}"))throw fail("recovery_required");
    s.candidateSha=candidate;
   }
  }
  void stopQuiet(String code){try{stop(code);}catch(Exception ignored){lastCode="recovery_required";lastRestored=false;active=null;}}
  boolean restorationConfirmed()throws Exception {return lastRestored&&!io.exists(root(JOURNAL))&&(!io.managesConfig()||!io.exists(root(BACKUP)));}
  JSONObject idleStop()throws Exception {boolean restored=restorationConfirmed();return result(restored,restored?(lastCode.equals("idle")?"no_session":lastCode):"recovery_required").put("active",false).put("restored",restored);}
  JSONObject stop(String code)throws Exception {
   Session s=active;if(s==null)return idleStop();
   try {
    // Never remove another owner or overwrite an external configuration update.
    if(io.managesConfig()){
     Properties lockOwner=properties(io.read(lock("owner.properties"),MAX_JSON));
     if(!s.id.equals(lockOwner.getProperty("session")))throw fail("lease_changed");
    }else pixelOwner(s);
    if(io.exists(relay("session.properties"))){Properties lease=properties(io.read(relay("session.properties"),MAX_JSON));if(!s.id.equals(lease.getProperty("session")))throw fail("lease_changed");io.remove(relay("session.properties"));}
    Thread.sleep(100);boolean pixelsClean=cleanupFrames(s);
    if(io.managesConfig()) restoreConfig(s);else restorePixelSwitch(s);
    if(io.managesConfig()&&!io.enabled().equals(s.originalAi))throw fail("recovery_required");
    if(!pixelsClean||!cleanupFrames(s))throw fail("recovery_required");
    if(io.managesConfig()&&io.exists(lock("owner.properties"))){
     Properties owner=properties(io.read(lock("owner.properties"),MAX_JSON));
     if(!s.id.equals(owner.getProperty("session")))throw fail("lease_changed");
     io.remove(lock("owner.properties"));io.remove(relay("launcher.lock"));
    }
    io.remove(root(JOURNAL));
    if(io.managesConfig())io.remove(root(BACKUP));
    active=null;lastRestored=true;lastCode=code;return result(true,code).put("active",false).put("restored",true);
   }catch(Exception failure){active=null;recovered=false;nextRecoveryAt=io.now()+1000;lastRestored=false;lastCode="recovery_required";return result(false,"recovery_required").put("active",false).put("restored",false);}
  }
  void restoreConfig(Session s)throws Exception {
   if(!sha(io.read(root(BACKUP),MAX_CONFIG)).equals(s.originalSha))throw fail("recovery_required");
   String current=sha(io.read(root(CONFIG),MAX_CONFIG));
   if(!current.equals(s.temporarySha)&&!current.equals(s.originalSha))throw fail("configuration_changed");
   if(!io.enabled().equals(s.originalAi)&&!io.enabled().equals("1"))throw fail("configuration_changed");
   if(s.originalAi.equals("0"))io.enable("0");
   if(io.exists(root(STAGED))){
    if(s.candidateSha==null||!sha(io.read(root(STAGED),MAX_CONFIG)).equals(s.candidateSha))throw fail("recovery_required");
    io.remove(root(STAGED));s.candidateSha=null;
   }
   if(!current.equals(s.originalSha))publish(s,s.original,current);else io.awaitReceipt("config-loaded.sha256",s.originalSha);
   if(!sha(io.read(root(CONFIG),MAX_CONFIG)).equals(s.originalSha))throw fail("configuration_changed");
   if(s.originalAi.equals("1"))io.enable("1");
  }
  void restorePixelSwitch(Session s)throws Exception {
   if(!pixelOwner(s).getBoolean("switchArmed"))return;
   String enabled=io.enabled();
   if(enabled.equals(s.originalAi))return;
   if(!enabled.equals("1"))throw fail("configuration_changed");
   io.enableExpected(s.originalAi,enabled);
   if(!io.enabled().equals(s.originalAi))throw fail("recovery_required");
  }
  boolean cleanupFrames(Session s)throws Exception {
   boolean clean=true;for(String stem:new String[]{"source","remote"})try{JSONObject m=new JSONObject(new String(io.read(relay(stem+".json"),MAX_JSON),StandardCharsets.UTF_8));if(s.id.equals(m.optString("session"))){io.remove(relay(stem+".json"));if(io.exists(relay(stem+".jpg")))io.remove(relay(stem+".jpg"));}else clean=false;}catch(Pending|FileNotFoundException|NoSuchFileException absent){}catch(Exception invalid){clean=false;}return clean;
  }
 }
 static int[] jpegDimensions(byte[] jpeg)throws Exception {
  if(jpeg.length<4||jpeg.length>MAX_JPEG||(jpeg[0]&255)!=255||(jpeg[1]&255)!=216||(jpeg[jpeg.length-2]&255)!=255||(jpeg[jpeg.length-1]&255)!=217)throw fail("jpeg_invalid");
  int p=2;while(p+3<jpeg.length){if((jpeg[p++]&255)!=255)throw fail("jpeg_invalid");while(p<jpeg.length&&(jpeg[p]&255)==255)p++;if(p>=jpeg.length)break;int marker=jpeg[p++]&255;if(marker==0xD9||marker==0xDA)break;if(marker==0x01||marker>=0xD0&&marker<=0xD7)continue;
   if(p+2>jpeg.length)break;int n=(jpeg[p]&255)*256+(jpeg[p+1]&255);if(n<2||p+n>jpeg.length)break;
   if(Arrays.asList(0xC0,0xC1,0xC2,0xC3,0xC5,0xC6,0xC7,0xC9,0xCA,0xCB,0xCD,0xCE,0xCF).contains(marker)){if(n<8)break;int h=(jpeg[p+3]&255)*256+(jpeg[p+4]&255),w=(jpeg[p+5]&255)*256+(jpeg[p+6]&255);if(w<1||h<1||w>1280||h>1280||(long)w*h>1280*960)break;return new int[]{w,h};}p+=n;
  }throw fail("jpeg_invalid");
 }
 static final class DeviceBackend implements Backend {
  private static final int SYSTEM_UID = 1000;
  private static final String BROKER_CONTEXT = "u:r:taku_broker:s0";
  private static final String RELAY_DIRECTORY_CONTEXT = "u:object_r:taku_meeting_relay_dir:s0";
  private static final String CONTROL_CONTEXT = "u:object_r:taku_meeting_relay_control:s0";
  private static final String LEASE_CONTEXT = "u:object_r:taku_meeting_relay_lease:s0";
  private static final String OUTGOING_CONTEXT = "u:object_r:taku_meeting_relay_return:s0";
  private static final String INCOMING_CONTEXT = "u:object_r:taku_meeting_relay_source:s0";
  private static final Set<String> FRAME_NAMES = Set.of("source.json", "source.jpg", "remote.json", "remote.jpg");
  /** Android streams borrowing an external descriptor do not own or close it. */
  static final class OwnedFd implements AutoCloseable {
   final FileDescriptor fd;OwnedFd(FileDescriptor value){fd=value;}
   public void close()throws ErrnoException{if(fd.valid())Os.close(fd);}
  }
  public File directory() { return new File(EffectProperty.dataRoot()); }
  @Override public boolean managesConfig() { return !EffectProperty.pixelProfile(); }
  File pixelDirectory(String name) { return new File(directory().getParentFile(),name); }
  @Override public File relayFile(String name) {
   if(managesConfig())return Backend.super.relayFile(name);
   if(name.isEmpty())return directory();
   if(name.equals("session.properties"))return new File(pixelDirectory("lease"),name);
   if(name.equals("source.json")||name.equals("source.jpg"))return new File(pixelDirectory("source"),name);
   if(name.equals("remote.json")||name.equals("remote.jpg"))return new File(pixelDirectory("return"),name);
   return new File(directory(),name);
  }
  public long now() { return SystemClock.elapsedRealtime(); }

  public void guard() throws Exception {
   if(!managesConfig()){
    Class<?> selinux=Class.forName("android.os.SELinux");
    if(android.os.Process.myUid()!=SYSTEM_UID||!EffectProperty.debuggable()
        ||!Boolean.TRUE.equals(selinux.getMethod("isSELinuxEnforced").invoke(null))
        ||!BROKER_CONTEXT.equals(selinux.getMethod("getContext").invoke(null)))
     throw fail("effect_domain_unavailable");
    path(directory());
    directoryStat(directory().getParentFile());
    for(String name:List.of("control","lease","return","source"))directoryStat(pixelDirectory(name));
    return;
   }
   if (android.os.Process.myUid() != 0 || !command("/system/bin/getenforce").trim().equals("Enforcing")) {
    throw fail("effect_domain_unavailable");
   }
   path(directory());
   directoryStat(directory());
   String pid = command("/system/bin/pidof", "org.taku.camera.effect").trim();
   if (!pid.matches("[1-9][0-9]*")) throw fail("effect_process_unavailable");
   String context = new String(readFile(new File("/proc/" + pid + "/attr/current"), 256), StandardCharsets.UTF_8);
   if (context.endsWith("\u0000")) context = context.substring(0, context.length() - 1);
   if (context.endsWith("\n")) context = context.substring(0, context.length() - 1);
   if (!context.equals(PROCESS_CONTEXT)) throw fail("effect_domain_unavailable");
   for (String property : List.of("vendor.taku.camera.marker", "vendor.taku.camera.replace")) {
    String value = command("/system/bin/getprop", property).trim();
    if (!value.isEmpty() && !value.equals("0")) throw fail("effect_diagnostic_active");
   }
  }

  public String enabled() throws Exception {
   String value = EffectProperty.read().trim();
   if (!value.equals("0") && !value.equals("1")) throw fail("configuration_invalid");
   return value;
  }

  public void enable(String value) throws Exception {
   enableExpected(value,enabled());
  }

  @Override public void enableExpected(String value,String expected)throws Exception {
   boolean[] writing={false};
   try{
    if(!enabled().equals(expected))throw fail("configuration_changed");
    if(!managesConfig()&&expected.equals(value)){
     SwitchGate.requireAvailable(expected);
     return;
    }
    // Pixel's switch CAS binds the owned recovery journal. The private camera
    // configuration is written only by the effect process and its debug tools.
    File transaction = new File(directory(), managesConfig()?CONFIG:JOURNAL);
    String digest = sha(read(transaction, MAX_CONFIG));
    // Prepare the fixed-property writer before the gate closes camera admission.
    try (PreparedPropertySetter setter = PreparedPropertySetter.prepare(value)) {
     SwitchGate.commit(value, digest, expected, () -> {
      if (!sha(read(transaction, MAX_CONFIG)).equals(digest) || !enabled().equals(expected)) {
       throw fail("configuration_changed");
      }
     }, () -> {
      writing[0]=true;
      setter.writeAndAwait();
      if (!enabled().equals(value)) throw fail("effect_switch_unconfirmed");
     });
    }
   }catch(Exception failure){
    if(!managesConfig()&&!writing[0])throw new NoSwitchWrite(failure);
    throw failure;
   }
  }

  public void awaitReceipt(String name, String sha) throws Exception {
   if (!managesConfig()||!RECEIPTS.contains(name) || !sha.matches("[a-f0-9]{64}")) throw fail("invalid_config_receipt");
   File receipt = new File(directory(), name);
   long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
   while (System.nanoTime() < until) {
    if (receiptMatches(receipt, sha)) {
     guard();
     return;
    }
    Thread.sleep(100);
   }
   throw fail("configuration_load_unconfirmed");
  }
  void path(File f)throws Exception {
   if(!managesConfig()){
    File control=directory();
    File parent=f.getParentFile();
    String name=f.getName();
    if(!(f.equals(control)
        ||(parent.equals(control)&&name.equals(JOURNAL))
        ||(parent.equals(pixelDirectory("lease"))&&name.equals("session.properties"))
        ||(parent.equals(pixelDirectory("source"))&&(name.equals("source.json")||name.equals("source.jpg")))
        ||(parent.equals(pixelDirectory("return"))&&(name.equals("remote.json")||name.equals("remote.jpg"))))
        ||!f.getCanonicalPath().equals(f.getPath()))throw fail("path_invalid");
    return;
   }
   String p=f.getPath(),base=directory().getPath();if(!p.equals(base)&&!p.startsWith(base+"/"))throw fail("path_invalid");
   String[] parts=p.substring(base.length()).split("/");for(String part:parts)if(!part.isEmpty()&&!part.matches("[a-zA-Z0-9_.-]+"))throw fail("path_invalid");
   if(!f.getCanonicalPath().equals(p.replaceAll("/+$","")))throw fail("path_invalid");
   File parent=f.getParentFile();if(!f.equals(directory())&&(!parent.equals(directory())&&!parent.equals(new File(directory(),"cloud-relay"))&&!parent.equals(new File(directory(),"cloud-relay/launcher.lock"))))throw fail("path_invalid");
  }
  String label(File f)throws Exception{
   return new String(Os.getxattr(f.getPath(),"security.selinux"),StandardCharsets.UTF_8).replace("\u0000","");
  }
  void directoryStat(File f)throws Exception{
   StructStat st=Os.lstat(f.getPath());
   int uid=0,gid=0,mode=0700;String context=DATA_CONTEXT;
   if(!managesConfig()){
    gid=SYSTEM_UID;
    if(f.equals(directory().getParentFile())){context=RELAY_DIRECTORY_CONTEXT;mode=0750;}
    else if(f.equals(pixelDirectory("source"))){context=INCOMING_CONTEXT;mode=02770;}
    else if(f.equals(pixelDirectory("return"))){context=OUTGOING_CONTEXT;uid=SYSTEM_UID;mode=02770;}
    else if(f.equals(pixelDirectory("lease"))){context=LEASE_CONTEXT;uid=SYSTEM_UID;mode=0750;}
    else if(f.equals(directory())){context=CONTROL_CONTEXT;uid=SYSTEM_UID;}
    else throw fail("path_invalid");
   }
   if(!OsConstants.S_ISDIR(st.st_mode)||st.st_uid!=uid||st.st_gid!=gid||(st.st_mode&07777)!=mode
       ||!label(f).equals(context))throw fail("private_directory_required");
  }
  void privateLabel(File f)throws Exception {Os.setxattr(f.getPath(),"security.selinux",text(DATA_CONTEXT+"\u0000"),0);}
  void ancestors(File f)throws Exception {
   path(f);directoryStat(directory());
   File parent=f.getParentFile();
   if(!managesConfig()){
    directoryStat(directory().getParentFile());
    if(!parent.equals(directory()))directoryStat(parent);
    return;
   }
   if(!parent.equals(directory())){
    directoryStat(new File(directory(),"cloud-relay"));
    if(!parent.equals(new File(directory(),"cloud-relay")))directoryStat(parent);
   }
  }
  public boolean exists(File f)throws Exception {path(f);try{Os.lstat(f.getPath());return true;}catch(ErrnoException missing){if(missing.errno==OsConstants.ENOENT)return false;throw missing;}}
  public void directory(File f)throws Exception {
   if(!managesConfig()){
    path(f);
    if(!f.equals(directory()))throw fail("path_invalid");
    directoryStat(f);return;
   }
   path(f);if(f.equals(new File(directory(),"cloud-relay"))&&exists(f)){directoryStat(f);return;}
   if(exists(f))throw fail("session_busy");Os.mkdir(f.getPath(),0700);privateLabel(f);directoryStat(f);
  }
  public byte[] read(File f,int max)throws Exception {
   ancestors(f);StructStat before;try{before=Os.lstat(f.getPath());}catch(ErrnoException absent){if(absent.errno==OsConstants.ENOENT)throw new Pending();throw absent;}
   regular(f,before,max);regularLabel(f);
   // Close the borrowing stream first, then its raw descriptor, including constructor/read failures.
   try(OwnedFd owned=new OwnedFd(Os.open(f.getPath(),OsConstants.O_RDONLY|OsConstants.O_NOFOLLOW|OsConstants.O_CLOEXEC,0));FileInputStream input=new FileInputStream(owned.fd)){StructStat opened=Os.fstat(owned.fd);regular(f,opened,max);if(opened.st_dev!=before.st_dev)throw fail("private_file_required");
    if(opened.st_ino!=before.st_ino){if(f.getName().equals("source.json")||f.getName().equals("source.jpg"))throw new Pending();throw fail("private_file_changed");}if(opened.st_size!=before.st_size)throw fail("private_file_changed");
    ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] buffer=new byte[8192];int n;while((n=input.read(buffer))!=-1){if(out.size()+n>max)throw fail("private_file_required");out.write(buffer,0,n);}if(out.size()!=opened.st_size)throw fail("private_file_changed");return out.toByteArray();
   }
  }
  void regular(File f,StructStat s,int max)throws Exception{
   int uid=0,gid=0,mode=0600;
   if(!managesConfig()){
    File parent=f.getParentFile();
    uid=parent.equals(pixelDirectory("source"))?0:SYSTEM_UID;gid=SYSTEM_UID;
    mode=f.getName().equals(JOURNAL)?0600:0640;
   }
   if(!OsConstants.S_ISREG(s.st_mode)||s.st_uid!=uid||s.st_gid!=gid||(s.st_mode&07777)!=mode
       ||s.st_size<1||s.st_size>max)throw fail("private_file_required");
  }
  private void regularLabel(File f)throws Exception{
   if(managesConfig())return;
   File parent=f.getParentFile();
   String expected=parent.equals(pixelDirectory("source"))?INCOMING_CONTEXT
       :parent.equals(pixelDirectory("return"))?OUTGOING_CONTEXT
       :parent.equals(pixelDirectory("lease"))?LEASE_CONTEXT:CONTROL_CONTEXT;
   if(!label(f).equals(expected))throw fail("private_file_required");
  }
  public void atomic(File f,byte[] bytes,boolean exclusive)throws Exception {
   ancestors(f);
   if(!managesConfig()&&f.getParentFile().equals(pixelDirectory("source")))throw fail("path_invalid");
   if(exists(f)){StructStat st=Os.lstat(f.getPath());regular(f,st,Math.max(MAX_CONFIG,MAX_JPEG));regularLabel(f);if(exclusive)throw fail("file_busy");}
   File temp=new File(f.getParentFile(),".phone-tryon-"+UUID.randomUUID()+".tmp");
   // Resource ordering preserves the write failure and still cleans the temporary after close failure.
   try(AutoCloseable cleanup=()->{if(temp.exists())Files.delete(temp.toPath());}) {try(OwnedFd owned=new OwnedFd(Os.open(temp.getPath(),OsConstants.O_WRONLY|OsConstants.O_CREAT|OsConstants.O_EXCL|OsConstants.O_NOFOLLOW|OsConstants.O_CLOEXEC,0600));FileOutputStream out=new FileOutputStream(owned.fd)){
    if(!managesConfig()&&(f.getName().equals("session.properties")||FRAME_NAMES.contains(f.getName())))Os.fchmod(owned.fd,0640);
    out.write(bytes);
    if(f.getParentFile().equals(directory())||f.getName().equals("session.properties")||f.getName().equals("owner.properties"))out.getFD().sync();
   }
    if(managesConfig())privateLabel(temp);
    if(exclusive)Os.link(temp.getPath(),f.getPath());else Os.rename(temp.getPath(),f.getPath());
   }
  }
  public void remove(File f)throws Exception {
   ancestors(f);StructStat st;
   try{st=Os.lstat(f.getPath());}catch(ErrnoException missing){
    // cleanupFrames checked the cache metadata's session before calling remove. The
    // effect process may concurrently finish the same owned cleanup after lease removal.
    if(missing.errno==OsConstants.ENOENT&&FRAME_NAMES.contains(f.getName())&&f.equals(relayFile(f.getName())))return;
    throw missing;
   }
   if(OsConstants.S_ISDIR(st.st_mode)){
    if(!managesConfig())throw fail("path_invalid");
    directoryStat(f);Files.delete(f.toPath());
   }else{regular(f,st,Math.max(MAX_JPEG,MAX_CONFIG));regularLabel(f);Files.delete(f.toPath());}
  }
 }


 private static boolean receiptMatches(File receipt, String digest) throws IOException {
  if (!Files.isRegularFile(receipt.toPath(), LinkOption.NOFOLLOW_LINKS)) return false;
  try {
   return new String(readFile(receipt, 128), StandardCharsets.US_ASCII).trim().equals(digest);
  } catch (NoSuchFileException missing) {
   return false;
  }
 }

 private static byte[] readFile(File file, int max) throws IOException {
  try (InputStream input = Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
   return readBounded(input, max);
  }
 }

 private static byte[] readBounded(InputStream input, int max) throws IOException {
  byte[] bytes = input.readNBytes(max + 1);
  if (bytes.length > max) throw fail("relay_file_too_large");
  return bytes;
 }

 /** Fixed device checks only. Subprocess output stays internal and bounded. */
 private static String command(String... args) throws Exception {
  java.lang.Process process = new ProcessBuilder(args).redirectErrorStream(true).start();
  FutureTask<byte[]> reader = new FutureTask<>(() -> {
   try (InputStream input = process.getInputStream()) { return readBounded(input, 8192); }
  });
  Thread thread = new Thread(reader, "tryon-relay-device-check");
  thread.setDaemon(true);
  thread.start();
  try {
   if (!process.waitFor(5, TimeUnit.SECONDS)) throw fail("device_check_timeout");
   byte[] output = reader.get(1, TimeUnit.SECONDS);
   if (process.exitValue() != 0) throw fail("device_check_failed");
   return new String(output, StandardCharsets.UTF_8);
  } finally {
   if (process.isAlive()) process.destroyForcibly();
   reader.cancel(true);
  }
 }

 private interface CommitCheck { void check() throws Exception; }
 /** Same-process private switch lease; all preparation and endpoint discovery
  * precede begin. Only CAS + the existing fixed setter + end run while Ready.
  * No host command, app_process, new endpoint, domain change or policy is added.
  */
 static final class SwitchGate {
  static final int VERSION=1,CODE=5;static final long MAX_LEASE_NS=250_000_000L;
  static final String BRIDGE="org.taku.camera.effect.IBridge";
  static final class Reply {
   int status,version,enabled;long id,epoch,serial,deadline;
  }
  static IBinder endpoint()throws Exception {
   java.lang.reflect.Method check=Class.forName("android.os.ServiceManager").getMethod("checkService",String.class);
   IBinder provider=(IBinder)check.invoke(null,EffectProperty.bridgeService());
   if(provider==null)throw new IOException("相机 provider 不可用");
   IBinder value=(IBinder)IBinder.class.getMethod("getExtension").invoke(provider);
   if(value==null||!BRIDGE.equals(value.getInterfaceDescriptor()))throw new IOException("相机 bridge 不可用");
   return value;
  }
  static Reply call(IBinder endpoint,IBinder owner,int op,long id,long epoch,long serial,int expected,int target,long duration,long[] digest)throws Exception {
   Parcel in=Parcel.obtain(),out=Parcel.obtain();
   try{
    in.writeInterfaceToken(BRIDGE);in.writeInt(VERSION);in.writeInt(op);in.writeStrongBinder(owner);
    in.writeLong(id);in.writeLong(epoch);in.writeLong(serial);in.writeInt(expected);in.writeInt(target);in.writeLong(duration);
    for(long word:digest)in.writeLong(word);
    if(!endpoint.transact(CODE,in,out,0))throw new IOException("相机运行时不支持安全切换 gate");
    Reply value=new Reply();value.status=out.readInt();value.version=out.readInt();value.id=out.readLong();
    value.epoch=out.readLong();value.serial=out.readLong();value.enabled=out.readInt();value.deadline=out.readLong();
    if(value.version!=VERSION||out.dataAvail()!=0)throw new IOException("相机 gate 回执格式无效");
    return value;
   }finally{in.recycle();out.recycle();}
  }
  static Reply cap(IBinder endpoint,IBinder owner)throws Exception {
   Reply r=call(endpoint,owner,0,0,0,0,0,0,0,new long[4]);
   if(r.status!=0)throw new IOException("相机 gate 不可用："+r.status);
   if(r.epoch<=0||r.serial<0||r.enabled<0||r.enabled>1||r.deadline<=0||r.deadline>MAX_LEASE_NS)throw new IOException("相机 gate 能力无效");
   return r;
  }
  static void requireAvailable(String expected)throws Exception {
   if(cap(endpoint(),new Binder()).enabled!=Integer.parseInt(expected))
    throw new IOException("相机效果开关已被其他操作修改");
  }
  static void commit(String target,String sha,String expected,CommitCheck cas,CommitCheck setter)throws Exception {
   if(!target.matches("[01]")||!expected.matches("[01]")||!sha.matches("[a-f0-9]{64}"))throw new IOException("相机 gate 参数无效");
   // Binder reflection, owner, digest, property accessor and CAS preparation are
   // initialized before admission closes. No second JVM or host roundtrip.
   IBinder endpoint=endpoint(),owner=new Binder();long[] digest=new long[4];
   for(int i=0;i<4;i++)digest[i]=Long.parseUnsignedLong(sha.substring(i*16,i*16+16),16);
   Reply before=cap(endpoint,owner);int old=Integer.parseInt(expected),next=Integer.parseInt(target);
   if(before.enabled!=old)throw new IOException("相机效果开关已被其他操作修改");
   Reply ready=call(endpoint,owner,1,0,before.epoch,before.serial,old,next,before.deadline,digest);
   if(ready.status!=0)throw new IOException("相机 gate 排空失败："+ready.status);
   if(ready.id<=0||ready.epoch!=before.epoch||ready.serial!=before.serial||ready.enabled!=old)throw new IOException("相机 gate Ready 未确认");
   boolean writing=false;
   try{
    cas.check(); // Exact published config SHA and enabled CAS, after drain.
    if(System.nanoTime()>=ready.deadline)throw new IOException("相机 gate 写入前已超时");
    writing=true;setter.check();
    Reply done=call(endpoint,owner,2,ready.id,before.epoch,before.serial,old,next,before.deadline,digest);
    if(done.status!=0||done.id!=ready.id||done.epoch!=before.epoch||done.enabled!=next||done.serial==before.serial)
     throw new IOException("相机 gate 提交未确认："+done.status);
   }catch(Exception failure){
    if(writing)throw new IOException("相机切换写入状态不确定，已保留恢复记录",failure);
    try{
     Reply canceled=call(endpoint,owner,3,ready.id,before.epoch,before.serial,old,next,before.deadline,digest);
     if(canceled.status!=0)throw new IOException("相机 gate 取消未确认："+canceled.status);
    }catch(Exception cancel){failure.addSuppressed(cancel);throw new IOException("相机 gate 取消状态不确定，已保留恢复记录",failure);}
    throw failure;
   }
  }
 }
 /** One prepared fixed-property write, never an executor or reusable queue.
  * Cancellation before release cannot trigger native_set. A call already in
  * native IPC cannot be revoked: its timeout is uncertain, never retried.
  */
 static final class PreparedPropertySetter implements AutoCloseable {
  private final long prepareDeadline=System.nanoTime()+5_000_000_000L;
  private final Object lock=new Object();
  private final CountDownLatch ready=new CountDownLatch(1);
  private final FutureTask<Void> task;
  private final Thread thread;
  private boolean released,cancelled;
  private long writeDeadline;
  private PreparedPropertySetter(String value){
   task=new FutureTask<>(()->{
    synchronized(lock){
     ready.countDown();
     while(!released&&!cancelled)lock.wait();
     if(cancelled)return null;
    }
    EffectProperty.writeFixed(value);return null;
   });
   thread=new Thread(task,"camera-fixed-property-setter");thread.setDaemon(true);
  }
  static PreparedPropertySetter prepare(String value)throws Exception {
   if(!"0".equals(value)&&!"1".equals(value))throw new IOException("开关无效");
   EffectProperty.requireSetter(); // Cached reflection, performed outside gate.
   PreparedPropertySetter setter=new PreparedPropertySetter(value);
   try{setter.thread.start();if(!setter.ready.await(Math.max(1,setter.prepareDeadline-System.nanoTime()),TimeUnit.NANOSECONDS))throw new IOException("相机开关写入线程准备超时");return setter;}
   catch(Exception failure){try{setter.close();}catch(Exception cleanup){failure.addSuppressed(cleanup);}throw failure;}
  }
  void writeAndAwait()throws Exception {
   synchronized(lock){
    if(released||cancelled)throw new IOException("相机开关写入任务已结束");
    released=true;writeDeadline=System.nanoTime()+5_000_000_000L;lock.notifyAll();
   }
   try{task.get(Math.max(1,writeDeadline-System.nanoTime()),TimeUnit.NANOSECONDS);}
   catch(TimeoutException timeout){throw new IOException("相机效果开关写入超时，写入状态不确定",timeout);}
   catch(ExecutionException failure){throw new IOException("相机效果开关写入失败",failure.getCause());}
  }
  public void close()throws IOException {
   boolean wasReleased;
   synchronized(lock){wasReleased=released;if(!released){cancelled=true;lock.notifyAll();}}
   // After a timed-out running native call, do not add another wait or pretend
   // to cancel the property service. The existing gate/uncertain journal owns
   // that late-write boundary. No untriggered setter remains after cancel.
   if(wasReleased&&!task.isDone())return;
   long remaining=(wasReleased?writeDeadline:prepareDeadline)-System.nanoTime();
   try{
    if(remaining>0)TimeUnit.NANOSECONDS.timedJoin(thread,remaining);
    if(thread.isAlive())throw new IOException("相机开关写入线程收尾未确认");
   }catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IOException("相机开关写入线程收尾被中断",interrupted);}
  }
 }
 /** The relay checks this live property while holding its frame-control lock.
  * Read Android's property area in-process: a subprocess here can hold up both
  * source and return frames when the device is under scheduling pressure.
  * Cache only the accessor, never the switch value; failures remain closed.
  */
 static final class EffectProperty {
  private static final java.lang.reflect.Method GET=accessor();
  private static final java.lang.reflect.Method SET=setter();
  // Resolve once before the prepared writer/gate path. The read-only build
  // profile selects two fixed pairs; API parameters cannot supply a property.
  private static final String PROFILE=buildProfile();
  private static String buildProfile(){
   if(GET==null)return "";
   try{return (String)GET.invoke(null,"ro.taku.camera.bridge");}
   catch(ReflectiveOperationException|RuntimeException unavailable){return "!unavailable";}
  }
  static String propertyFor(String profile)throws IOException {
   if(profile==null||profile.isEmpty()||profile.equals("ranchu-v2"))return "vendor.taku.camera.ai";
   if(profile.equals("pixel9-framework-v1"))return "sys.taku.camera.ai";
   throw new IOException("相机桥构建配置不受支持");
  }
  static String serviceFor(String profile)throws IOException {
   if(profile==null||profile.isEmpty()||profile.equals("ranchu-v2"))return "android.hardware.camera.provider.ICameraProvider/internal/1";
   if(profile.equals("pixel9-framework-v1"))return "media.camera";
   throw new IOException("相机桥构建配置不受支持");
  }
  static String rootFor(String profile)throws IOException {
   propertyFor(profile); // Validate the same trusted build profile as the switch and Binder endpoint.
   return "pixel9-framework-v1".equals(profile)?"/data/misc/taku-camera-effect":"/data/local/tmp/taku-camera-effect";
  }
  static String dataRoot(){
   try{return pixelProfile()?PIXEL_RELAY_ROOT+"/control":rootFor(PROFILE);}
   catch(IOException unsupported){throw new IllegalStateException("相机桥数据目录构建配置不受支持",unsupported);}
  }
  static boolean pixelProfile(){return "pixel9-framework-v1".equals(PROFILE);}
  static boolean debuggable()throws Exception {
   return GET!=null&&"1".equals(GET.invoke(null,"ro.debuggable"));
  }
  static String bridgeService()throws IOException{return serviceFor(PROFILE);}
  private static java.lang.reflect.Method accessor(){
   try{return Class.forName("android.os.SystemProperties").getMethod("get",String.class);}
   catch(ReflectiveOperationException|LinkageError|RuntimeException unavailable){return null;}
  }
  private static java.lang.reflect.Method setter(){
   try{return Class.forName("android.os.SystemProperties").getMethod("set",String.class,String.class);}
   catch(ReflectiveOperationException|LinkageError|RuntimeException unavailable){return null;}
  }
  static void requireSetter()throws IOException {
   if(GET==null||SET==null)throw new IOException("相机效果固定属性写入不可用");
   propertyFor(PROFILE);
  }
  static void writeFixed(String value)throws IOException {
   if(!"0".equals(value)&&!"1".equals(value))throw new IOException("开关无效");
   requireSetter();
   try{SET.invoke(null,propertyFor(PROFILE),value);}
   catch(ReflectiveOperationException|RuntimeException failure){throw new IOException("相机效果固定属性写入失败",failure);}
  }
  static String read()throws IOException {
   if(GET==null)throw new IOException("相机效果开关读取不可用");
   try{return (String)GET.invoke(null,propertyFor(PROFILE));}
   catch(ReflectiveOperationException|RuntimeException failure){throw new IOException("相机效果开关读取失败",failure);}
  }
 }
}
