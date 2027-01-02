#!/usr/bin/env python3
"""Run the actual device relay state machine on a host JVM; no ADB, camera, cloud or keys."""
from pathlib import Path
import hashlib
import os
import subprocess
import tempfile
from urllib.request import urlopen

ROOT = Path(__file__).resolve().parents[3]
STUBS = {
 'android/os/SystemClock.java': 'package android.os; public class SystemClock { public static long elapsedRealtime() { return System.nanoTime() / 1_000_000; } }',
 'android/os/Process.java': 'package android.os; public class Process { public static int uid; public static int myUid() { return uid; } }',
 'android/os/SELinux.java': '''package android.os; public final class SELinux {
  public static boolean enforced=true;
  public static String context="u:r:taku_broker:s0";
  public static boolean isSELinuxEnforced(){return enforced;}
  public static String getContext(){return context;}
 }''',
 'android/os/IBinder.java': 'package android.os; public interface IBinder { boolean transact(int code, Parcel in, Parcel out, int flags); String getInterfaceDescriptor(); IBinder getExtension(); }',
 'android/os/Binder.java': '''package android.os;
 public class Binder implements IBinder {
  public boolean transact(int code, Parcel in, Parcel out, int flags) { throw new AssertionError("unexpected host binder call"); }
  public String getInterfaceDescriptor() { return ""; }
  public IBinder getExtension() { return null; }
 }''',
 'android/os/Parcel.java': '''package android.os;
 public class Parcel {
  public static Parcel obtain() { return new Parcel(); }
  public void writeInterfaceToken(String value) {}
  public void writeInt(int value) {}
  public void writeLong(long value) {}
  public void writeStrongBinder(IBinder value) {}
  public int readInt() { return 0; }
  public long readLong() { return 0; }
  public int dataAvail() { return 0; }
  public void recycle() {}
 }''',
 'android/os/SystemProperties.java': '''package android.os;public final class SystemProperties {
 public static String value="0",debug="1";public static int reads;public static boolean fail;
 public static String get(String key) {
  String profile = System.getProperty("tryon.test.profile", "");
  if (key.equals("ro.taku.camera.bridge")) return profile;
  if (key.equals("ro.debuggable")) return debug;
  String expected = profile.equals("pixel9-framework-v1") ? "sys.taku.camera.ai" : "vendor.taku.camera.ai";
  if (!key.equals(expected)) throw new AssertionError("unexpected property " + key);
  reads++;
  if (fail) throw new IllegalStateException("injected property failure");
  return value;
 }
 }''',
 'android/system/ErrnoException.java': 'package android.system;public class ErrnoException extends Exception {public final int errno;public ErrnoException(String op,int value){super(op+":"+value);errno=value;}}',
 'android/system/StructStat.java': 'package android.system;public class StructStat {public long st_size,st_dev,st_ino;public int st_uid,st_gid,st_mode;}',
 'android/system/OsConstants.java': 'package android.system;public class OsConstants {public static final int ENOENT=2,O_RDONLY=0,O_WRONLY=1,O_NOFOLLOW=2,O_CLOEXEC=4,O_CREAT=8,O_EXCL=16;public static boolean S_ISDIR(int x){return (x&0170000)==0040000;}public static boolean S_ISREG(int x){return (x&0170000)==0100000;}}',
 'android/system/Os.java': '''package android.system;
 import java.io.*;import java.nio.file.*;import java.nio.file.attribute.*;import java.nio.charset.StandardCharsets;import java.util.*;
 public class Os {
 static final class Open {final Path path;final RandomAccessFile owner;Open(Path p,RandomAccessFile o){path=p;owner=o;}}
 static final Map<FileDescriptor,Open> opened=new IdentityHashMap<>();
 public static int opens,closes;public static boolean failStat,failClose;public static String deniedPath,foreignOwnerPath,wrongModePath;public static int deniedErrno;
 static ErrnoException error(String op,Exception e){return new ErrnoException(op,e instanceof NoSuchFileException?2:5);}
 public static StructStat lstat(String p)throws ErrnoException{if(p.equals(deniedPath))throw new ErrnoException("injected lstat",deniedErrno);try{BasicFileAttributes a=Files.readAttributes(Path.of(p),BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);StructStat s=new StructStat();s.st_size=a.size();s.st_dev=1;s.st_ino=a.fileKey().hashCode();s.st_uid=s.st_gid=0;s.st_mode=a.isDirectory()?0040700:a.isRegularFile()?0100600:0120600;if(p.equals(foreignOwnerPath))s.st_uid=10001;if(p.equals(wrongModePath))s.st_mode=0100644;return s;}catch(IOException e){throw error("lstat",e);}}
 public static StructStat fstat(FileDescriptor f)throws ErrnoException{if(failStat){failStat=false;throw new ErrnoException("injected fstat",5);}Open o=opened.get(f);if(o==null)throw new ErrnoException("fstat",9);return lstat(o.path.toString());}
 public static FileDescriptor open(String p,int f,int m)throws ErrnoException{try{Path path=Path.of(p);if((f&OsConstants.O_EXCL)!=0&&Files.exists(path,LinkOption.NOFOLLOW_LINKS))throw new IOException("exclusive");RandomAccessFile owner=new RandomAccessFile(p,(f&OsConstants.O_WRONLY)!=0?"rw":"r");FileDescriptor fd=owner.getFD();opened.put(fd,new Open(path,owner));opens++;return fd;}catch(IOException e){throw error("open",e);}}
 public static void close(FileDescriptor f)throws ErrnoException{Open o=opened.remove(f);if(o==null||!f.valid())throw new ErrnoException("double close",9);try{o.owner.close();closes++;}catch(IOException e){throw error("close",e);}if(failClose){failClose=false;throw new ErrnoException("injected close",5);}}
 public static int liveCount(){int n=0;for(FileDescriptor f:opened.keySet())if(f.valid())n++;return n;}
 public static void mkdir(String p,int m)throws ErrnoException{try{Files.createDirectory(Path.of(p));}catch(IOException e){throw error("mkdir",e);}}
 public static void rename(String a,String b)throws ErrnoException{try{Files.move(Path.of(a),Path.of(b),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}catch(IOException e){throw error("rename",e);}}
 public static void fchmod(FileDescriptor f,int mode)throws ErrnoException{Open o=opened.get(f);if(o==null)throw new ErrnoException("fchmod",9);}
 public static void link(String a,String b)throws ErrnoException{try{Files.createLink(Path.of(b),Path.of(a));}catch(IOException e){throw error("link",e);}}
 public static byte[] getxattr(String p,String n){return "u:object_r:taku_camera_effect_data_file:s0".getBytes(StandardCharsets.UTF_8);}
 public static void setxattr(String p,String n,byte[] b,int f){}
 }''',
 # Shadow only the external-descriptor close semantics that differ between Android and the host JDK.
 'org/agentos/lab/FileInputStream.java': '''package org.agentos.lab;import java.io.*;
 class FileInputStream extends java.io.FileInputStream {
 static boolean failConstruct,failRead,closeOwns;final boolean borrowed;
 FileInputStream(File f)throws FileNotFoundException{super(f);borrowed=false;}
 FileInputStream(FileDescriptor f)throws IOException{super(f);borrowed=true;if(failConstruct){failConstruct=false;throw new IOException("injected input constructor");}}
 public int read(byte[] b)throws IOException{if(failRead){failRead=false;throw new IOException("injected read");}return super.read(b);}
 public void close()throws IOException{if(!borrowed||closeOwns)super.close();}
 }''',
 'org/agentos/lab/FileOutputStream.java': '''package org.agentos.lab;import java.io.*;
 class FileOutputStream extends java.io.FileOutputStream {
 static boolean failConstruct,failWrite,closeOwns;final boolean borrowed;
 FileOutputStream(File f)throws FileNotFoundException{super(f);borrowed=false;}
 FileOutputStream(FileDescriptor f)throws IOException{super(f);borrowed=true;if(failConstruct){failConstruct=false;throw new IOException("injected output constructor");}}
 public void write(byte[] b)throws IOException{if(failWrite){failWrite=false;throw new IOException("injected write");}super.write(b);}
 public void close()throws IOException{if(!borrowed||closeOwns)super.close();}
 }''',
}
HARNESS = r'''
package org.agentos.lab;
import org.json.*;import java.io.*;import java.nio.file.*;import java.nio.charset.StandardCharsets;import java.util.*;import java.awt.image.BufferedImage;import javax.imageio.ImageIO;
public final class TryOnRelayHostTest {
 static int checks;static void check(boolean v,String m){checks++;if(!v)throw new AssertionError(m);}
 static byte[] text(String v){return v.getBytes(StandardCharsets.UTF_8);}
 static class Fake implements CameraTryOnRelay.Backend {
  final File root;long now=1000;String ai="0";boolean rejectPrepared,replaceConfig,sourceRace,failLeaseRemoval;String failReadName,vanishBeforeRemove;int observedRemovalErrno;final List<String> events=new ArrayList<>();
  Fake(Path p,String mode)throws Exception{root=p.toFile();Files.createDirectories(p);Files.write(p.resolve("config.properties"),text("# exact original\r\nmode="+mode+"\r\ncustom=x\\\\\r\nintensity=1\r\ncrt_profile={}\r\n"));receipt("config-loaded.sha256",hash("config.properties"));receipt("config-crt-loaded.sha256",hash("config.properties"));}
  public File directory(){return root;}public long now(){return now;}
  public void guard(){}public String enabled(){return ai;}public void enable(String v){events.add("enable:"+v);ai=v;}
  String hash(String f)throws Exception{return CameraTryOnRelay.sha(Files.readAllBytes(root.toPath().resolve(f)));}
  void receipt(String name,String sha)throws Exception{Path t=Files.createTempFile(root.toPath(),"receipt",null);Files.writeString(t,sha+"\n");Files.move(t,root.toPath().resolve(name),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}
  public void awaitReceipt(String name,String sha)throws Exception{
   events.add(name);String file=name.contains("prepared")?"config.properties.new":"config.properties";
   check(hash(file).equals(sha),"receipt identifies exact bytes");
   if(name.contains("prepared")&&rejectPrepared){rejectPrepared=false;throw new IOException("injected");}
   if(name.contains("prepared")&&replaceConfig){replaceConfig=false;Files.writeString(root.toPath().resolve("config.properties"),"mode=solid\nexternal=true\n");}
   receipt(name,sha);if(name.equals("config-crt-prepared.sha256"))receipt("config-prepared.sha256",sha);
  }
  public boolean exists(File f){return Files.exists(f.toPath(),LinkOption.NOFOLLOW_LINKS);}
  public void directory(File f)throws Exception {if(f.getName().equals("cloud-relay")&&exists(f))return;Files.createDirectory(f.toPath());}
  public byte[] read(File f,int max)throws Exception{if(f.getName().equals(failReadName)){failReadName=null;throw new IOException("injected recovery read");}if(sourceRace&&f.getName().equals("source.jpg")){sourceRace=false;throw new CameraTryOnRelay.Pending();}if(!exists(f))throw new CameraTryOnRelay.Pending();if(Files.isSymbolicLink(f.toPath()))throw new IOException("link");byte[] b=Files.readAllBytes(f.toPath());if(b.length<1||b.length>max)throw new IOException("bound");return b;}
  public void atomic(File f,byte[] b,boolean exclusive)throws Exception{if(exclusive&&exists(f))throw new IOException("busy");Path t=Files.createTempFile(f.getParentFile().toPath(),"tmp",null);Files.write(t,b);Files.move(t,f.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}
  public void remove(File f)throws Exception{if(failLeaseRemoval&&f.getName().equals("session.properties")){failLeaseRemoval=false;throw new IOException("injected unlink");}if(f.getName().equals(vanishBeforeRemove)){vanishBeforeRemove=null;Files.delete(f.toPath());try{new CameraTryOnRelay.DeviceBackend().remove(f);}catch(android.system.ErrnoException error){observedRemovalErrno=error.errno;throw error;}return;}Files.delete(f.toPath());}
 }
 static JSONObject call(CameraTryOnRelay.Engine e,String action,JSONObject p)throws Exception{return e.control(new JSONObject().put("op","cameraTryOn").put("args",p.put("action",action)));}
 static class PixelFake extends Fake {
  boolean dieAfterSwitch, externalSwitch;
  PixelFake(Path p)throws Exception{super(p,"lut");}
  @Override public boolean managesConfig(){return false;}
  @Override public void awaitReceipt(String name,String sha){throw new AssertionError("Pixel must not open config receipts");}
  @Override public byte[] read(File f,int max)throws Exception{
   if(f.getName().equals("config.properties")||f.getName().equals(CameraTryOnRelay.BACKUP))
    throw new AssertionError("Pixel must not read private camera config");
   return super.read(f,max);
  }
  @Override public void enable(String v){
   super.enable(v);
   if(dieAfterSwitch){dieAfterSwitch=false;throw new AssertionError("simulated broker death after switch");}
  }
  @Override public void enableExpected(String value,String expected)throws Exception{
   if(externalSwitch){
    ai="1";externalSwitch=false;
    throw new CameraTryOnRelay.NoSwitchWrite(CameraTryOnRelay.fail("configuration_changed"));
   }
   if(!ai.equals(expected))throw new CameraTryOnRelay.NoSwitchWrite(CameraTryOnRelay.fail("configuration_changed"));
   if(!value.equals(expected))enable(value);
  }
 }
 static void pixelRecovery(Path root)throws Exception{
  for(String initial:new String[]{"0","1"}){
   PixelFake f=new PixelFake(root.resolve(initial));f.ai=initial;
   File cameraConfig=new File(f.directory(),"config.properties");
   byte[] unchanged=Files.readAllBytes(cameraConfig.toPath());
   CameraTryOnRelay.Engine e=new CameraTryOnRelay.Engine(f);
   JSONObject preflight=new JSONObject().put("op","cameraTryOn").put("args",new JSONObject().put("action","available"));
   code(e.control(preflight),"available");
   check(f.events.isEmpty() && e.active==null && f.ai.equals(initial),"preflight does not touch output");
   if(initial.equals("0")){
    f.dieAfterSwitch=true;
    try{start(e);throw new IllegalStateException("broker death was not injected");}
    catch(AssertionError death){check(death.getMessage().contains("simulated broker death"),"write may succeed before acknowledgement");}
    check(f.ai.equals("1")&&e.root(CameraTryOnRelay.JOURNAL).isFile()&&!e.relay("session.properties").exists(),
        "property recovery is already durable before the session becomes available");
   }else{
    code(start(e),"started");
    check(f.events.isEmpty(),"Pixel start does not modify the already enabled local effect");
   }
   CameraTryOnRelay.Engine restarted=new CameraTryOnRelay.Engine(f);
   restarted.tick();
   check(restarted.lastRestored&&f.ai.equals(initial),"new broker restores the original property");
   check(!e.root(CameraTryOnRelay.JOURNAL).exists()&&!e.root(CameraTryOnRelay.BACKUP).exists(),
       "Pixel recovery needs no private-config backup");
   check(Arrays.equals(unchanged,Files.readAllBytes(cameraConfig.toPath())),"Pixel never changes camera config");
   String token=start(restarted).getString("session");
   code(call(restarted,"stop",request(token)),"stopped");
   check(f.ai.equals(initial),"normal Pixel stop restores prior property");
  }
  PixelFake changed=new PixelFake(root.resolve("external-switch"));
  changed.externalSwitch=true;
  CameraTryOnRelay.Engine attempt=new CameraTryOnRelay.Engine(changed);
  code(start(attempt),"start_failed");
  check(changed.ai.equals("1")&&!attempt.root(CameraTryOnRelay.JOURNAL).exists(),
      "definite pre-write failure does not restore an external switch change");
 }
 static JSONObject start(CameraTryOnRelay.Engine e)throws Exception{return call(e,"start",new JSONObject().put("durationMs",60000));}
 static JSONObject request(String id){return new JSONObject().put("session",id);}
 static void code(JSONObject value,String expected){check(value.getString("code").equals(expected),"expected "+expected+" got "+value);}
 static byte[] jpeg()throws Exception {ByteArrayOutputStream out=new ByteArrayOutputStream();ImageIO.write(new BufferedImage(48,64,BufferedImage.TYPE_INT_RGB),"JPEG",out);return out.toByteArray();}
 static JSONObject source(Fake f,CameraTryOnRelay.Engine e,String id,long seq,long generation)throws Exception {
  byte[] jpeg=jpeg();JSONObject m=new JSONObject().put("session",id).put("sourceSeq",seq).put("camera",1).put("stream",7).put("generation",generation).put("modelRotation",90).put("width",48).put("height",64).put("copiedNs",f.now*1000000).put("capturedElapsedMs",f.now).put("jpegSha256",CameraTryOnRelay.sha(jpeg));
  Files.write(e.relay("source.jpg").toPath(),jpeg);Files.writeString(e.relay("source.json").toPath(),m.toString());return m;
 }
 static JSONObject remote(String id,long seq,long generation)throws Exception{return request(id).put("header",new JSONObject().put("session",id).put("sequence",seq).put("camera",1).put("stream",7).put("sourceStream",7).put("generation",generation).put("width",48).put("height",64)).put("jpegBase64",Base64.getEncoder().encodeToString(jpeg()));}
 interface Work {void run()throws Exception;}
 static Exception failure(Work work,String message)throws Exception{try{work.run();throw new AssertionError("expected "+message);}catch(Exception e){check((e instanceof CameraTryOnRelay.Failure typed ? typed.code : String.valueOf(e.getMessage())).contains(message),"primary failure retained: "+e);return e;}}
 static void noTemporary(Path root)throws Exception{try(var paths=Files.list(root)){check(paths.noneMatch(p->p.getFileName().toString().startsWith(".phone-tryon-")),"temporary cleaned after failure");}}
 static void cleanupRemovalRaces(Path root)throws Exception {
  Files.createDirectories(root);root=root.toRealPath();
  for(String leaf:new String[]{"source.json","source.jpg","remote.json","remote.jpg"}){
   Fake f=new Fake(root.resolve(leaf.replace('.','-')),"lut");
   System.setProperty("tryon.test.root",f.root.getCanonicalPath());
   CameraTryOnRelay.Engine e=new CameraTryOnRelay.Engine(f);byte[] original=Files.readAllBytes(e.root("config.properties").toPath());
   String id=start(e).getString("session");source(f,e,id,1,8);call(e,"source",request(id).put("lastSourceSeq",-1));code(call(e,"return",remote(id,1,8)),"accepted");
   f.vanishBeforeRemove=leaf;
   JSONObject stopped=call(e,"stop",request(id));
   check(f.vanishBeforeRemove==null,"producer deletion race injected for "+leaf);
   check(stopped.getBoolean("ok")&&stopped.getBoolean("restored"),"owned cache already deleted before real lstat still restores: "+leaf+"; errno="+f.observedRemovalErrno);
   check(f.ai.equals("0")&&Arrays.equals(original,Files.readAllBytes(e.root("config.properties").toPath())),"race retains exact original filter restoration: "+leaf);
   check(!e.root(CameraTryOnRelay.JOURNAL).exists()&&!e.root(CameraTryOnRelay.BACKUP).exists()&&!e.relay("launcher.lock").exists(),"race clears only owned recovery files: "+leaf);
   check(call(e,"stop",request(id)).getBoolean("restored"),"repeated stop confirms restoration after race: "+leaf);
  }
  Fake other=new Fake(root.resolve("foreign-metadata"),"lut");CameraTryOnRelay.Engine e=new CameraTryOnRelay.Engine(other);String id=start(e).getString("session");
  source(other,e,"0".repeat(32),1,8);code(call(e,"stop",request(id)),"recovery_required");
  check(e.relay("source.json").isFile()&&e.relay("source.jpg").isFile(),"another session's metadata and pixels remain untouched");
  check(e.root(CameraTryOnRelay.JOURNAL).exists()&&e.root(CameraTryOnRelay.BACKUP).exists(),"foreign metadata retains recovery record");
 }
 static void cleanupRemovalGuards(Path root)throws Exception {
  Files.createDirectories(root.resolve("cloud-relay"));root=root.toRealPath();System.setProperty("tryon.test.root",root.toString());
  CameraTryOnRelay.DeviceBackend io=new CameraTryOnRelay.DeviceBackend();File cache=root.resolve("cloud-relay/source.json").toFile();Files.writeString(cache.toPath(),"owned");
  for(int errno:new int[]{1,13}){
   android.system.Os.deniedPath=cache.getPath();android.system.Os.deniedErrno=errno;
   try{io.remove(cache);throw new AssertionError("permission error must not be swallowed");}catch(android.system.ErrnoException expected){check(expected.errno==errno,"non-ENOENT errno preserved: "+errno);}
   finally{android.system.Os.deniedPath=null;}
   check(cache.isFile(),"permission failure leaves file untouched");
  }
  android.system.Os.foreignOwnerPath=cache.getPath();
  try{io.remove(cache);throw new AssertionError("foreign uid must fail");}catch(CameraTryOnRelay.Failure expected){check(expected.code.equals("private_file_required"),"foreign file owner still rejected");}
  finally{android.system.Os.foreignOwnerPath=null;}
  android.system.Os.wrongModePath=cache.getPath();
  try{io.remove(cache);throw new AssertionError("public mode must fail");}catch(CameraTryOnRelay.Failure expected){check(expected.code.equals("private_file_required"),"non-private file mode still rejected");}
  finally{android.system.Os.wrongModePath=null;}
  check(cache.isFile(),"owner and permission checks preserve file");
  Files.delete(cache.toPath());Path outside=root.resolve("outside");Files.writeString(outside,"outside");Files.createSymbolicLink(cache.toPath(),outside);
  try{io.remove(cache);throw new AssertionError("symlink must fail");}catch(CameraTryOnRelay.Failure expected){check(expected.code.equals("path_invalid"),"canonical path blocks symlink before missing-leaf handling");}
  check(Files.isSymbolicLink(cache.toPath())&&Files.readString(outside).equals("outside"),"symlink and its target are not deleted");Files.delete(cache.toPath());
  for(File missing:new File[]{root.resolve("unknown.json").toFile(),root.resolve("cloud-relay/unknown.jpg").toFile()}){
   try{io.remove(missing);throw new AssertionError("unowned absent path must fail");}catch(android.system.ErrnoException expected){check(expected.errno==2,"absent non-frame file is not exempt");}
  }
  Files.delete(root.resolve("cloud-relay"));
  try{io.remove(cache);throw new AssertionError("missing ancestor must fail");}catch(android.system.ErrnoException expected){check(expected.errno==2,"missing parent directory is not an owned missing leaf");}
 }
 static void livePropertyReads()throws Exception {
  CameraTryOnRelay.DeviceBackend io=new CameraTryOnRelay.DeviceBackend();
  android.os.SystemProperties.value="0";check(io.enabled().equals("0"),"in-process switch initially off");
  android.os.SystemProperties.value="1";check(io.enabled().equals("1"),"switch changes are observed immediately, not cached");
  for(int i=0;i<256;i++){android.os.SystemProperties.value=(i&1)==0?"0":"1";check(io.enabled().equals(android.os.SystemProperties.value),"watchdog reads current switch without a subprocess");}
  check(android.os.SystemProperties.reads==258,"one live Android property read per check");
  android.os.SystemProperties.value="";failure(()->io.enabled(),"configuration_invalid");
  android.os.SystemProperties.value="2";failure(()->io.enabled(),"configuration_invalid");
  android.os.SystemProperties.fail=true;failure(()->io.enabled(),"读取失败");
  android.os.SystemProperties.fail=false;android.os.SystemProperties.value="0";
 }
 static void descriptorLifecycle(Path root)throws Exception {
  Files.createDirectories(root);root=root.toRealPath();System.setProperty("tryon.test.root",root.toString());
  CameraTryOnRelay.DeviceBackend io=new CameraTryOnRelay.DeviceBackend();File config=root.resolve("config.properties").toFile();byte[] value=text("mode=solid\n");
  for(int i=0;i<256;i++){io.atomic(config,value,false);check(Arrays.equals(io.read(config,1024),value),"real backend round trip");check(android.system.Os.liveCount()==0,"read/write descriptors closed per iteration");}
  check(android.system.Os.opens==android.system.Os.closes,"every externally opened descriptor explicitly closed");
  FileInputStream.failConstruct=true;failure(()->io.read(config,1024),"input constructor");check(android.system.Os.liveCount()==0,"input constructor failure closes fd");
  FileInputStream.failRead=true;failure(()->io.read(config,1024),"injected read");check(android.system.Os.liveCount()==0,"read failure closes fd");
  android.system.Os.failStat=true;android.system.Os.failClose=true;Exception read=failure(()->io.read(config,1024),"injected fstat");check(read.getSuppressed().length==1&&read.getSuppressed()[0].getMessage().contains("injected close"),"read error keeps close failure suppressed");check(android.system.Os.liveCount()==0,"stat plus close failure releases fd");
  FileOutputStream.failConstruct=true;failure(()->io.atomic(config,value,false),"output constructor");check(android.system.Os.liveCount()==0,"output constructor failure closes fd");noTemporary(root);
  FileOutputStream.failWrite=true;android.system.Os.failClose=true;Exception write=failure(()->io.atomic(config,text("changed"),false),"injected write");check(write.getSuppressed().length==1&&write.getSuppressed()[0].getMessage().contains("injected close"),"write error keeps close failure suppressed");check(android.system.Os.liveCount()==0,"write plus close failure releases fd");check(Arrays.equals(Files.readAllBytes(config.toPath()),value),"failed write preserves destination");noTemporary(root);
  android.system.Os.failClose=true;failure(()->io.atomic(config,text("changed"),false),"injected close");check(android.system.Os.liveCount()==0,"standalone close failure releases fd");noTemporary(root);
  FileInputStream.closeOwns=FileOutputStream.closeOwns=true;int before=android.system.Os.closes;
  io.atomic(config,value,false);io.read(config,1024);check(android.system.Os.closes==before&&android.system.Os.liveCount()==0,"owning host streams are not double closed");
  FileInputStream.closeOwns=FileOutputStream.closeOwns=false;
 }
 public static void main(String[] args)throws Exception {
  if(args.length==1&&args[0].equals("--property-api-unavailable")){
   failure(()->new CameraTryOnRelay.DeviceBackend().enabled(),"读取不可用");
   System.out.println("Camera effect property: missing Android getter fails closed.");return;
  }
  if (args.length == 1 && args[0].equals("--pixel-profile")) {
   CameraTryOnRelay.DeviceBackend pixel=new CameraTryOnRelay.DeviceBackend();
   check(pixel.directory().getPath().equals("/data/misc/taku-meeting-camera-relay/control"),
       "Pixel broker resolves a private control directory independent of camera config");
   check(pixel.relayFile("session.properties").getParentFile().getName().equals("lease")
       &&pixel.relayFile("source.jpg").getParentFile().getName().equals("source")
       &&pixel.relayFile("remote.jpg").getParentFile().getName().equals("return"),"per-producer directories");
   failure(()->pixel.guard(),"effect_domain_unavailable"); // Pixel rejects even UID 0 in the wrong contract.
   android.os.Process.uid=1000;android.os.SELinux.context="u:r:system_app:s0";
   failure(()->pixel.guard(),"effect_domain_unavailable");
   android.os.SELinux.context="u:r:taku_broker:s0";android.os.SELinux.enforced=false;
   failure(()->pixel.guard(),"effect_domain_unavailable");
   android.os.SELinux.enforced=true;android.os.SystemProperties.debug="0";
   failure(()->pixel.guard(),"effect_domain_unavailable");
   livePropertyReads();
   System.out.println("Pixel 9 fixed camera property and data directory: " + checks + " checks passed.");
   return;
  }
  Path root=Path.of(args[0]);System.setProperty("tryon.test.root",root.resolve("unused-device").toString());CameraTryOnRelay.watchdog.shutdownNow();Fake f=new Fake(root.resolve("normal"),"lut");byte[] original=Files.readAllBytes(f.root.toPath().resolve("config.properties"));CameraTryOnRelay.Engine e=new CameraTryOnRelay.Engine(f);
  JSONObject begun=start(e);code(begun,"started");check(begun.getBoolean("ok")&&begun.getBoolean("active"),"active receipt");String id=begun.getString("session");check(id.matches("[a-f0-9]{32}"),"random session format");check(begun.getLong("expiresElapsedMs")==61000,"60 second immutable lease");check(f.ai.equals("1"),"activation");check(new String(Files.readAllBytes(e.root("config.properties").toPath()),StandardCharsets.UTF_8).endsWith("\n\nintensity=0\n"),"exact appended neutral intensity");check(Arrays.equals(original,Files.readAllBytes(e.root(CameraTryOnRelay.BACKUP).toPath())),"exact persistent original bytes");
  code(start(e),"session_busy");code(call(e,"status",request("0".repeat(32))),"session_mismatch");code(call(e,"source",request(id).put("lastSourceSeq",-1)),"waiting");
  source(f,e,id,1,8);JSONObject frame=call(e,"source",request(id).put("lastSourceSeq",-1));code(frame,"frame");check(frame.getBoolean("available")&&Base64.getDecoder().decode(frame.getString("jpegBase64")).length==jpeg().length,"bounded frame transport");
  code(call(e,"source",request(id).put("lastSourceSeq",1)),"waiting");f.sourceRace=true;source(f,e,id,2,8);code(call(e,"source",request(id).put("lastSourceSeq",1)),"waiting");code(call(e,"source",request(id).put("lastSourceSeq",1)),"frame");
  code(call(e,"return",remote(id,1,8)),"accepted");check(e.relay("remote.jpg").isFile(),"remote current cache");JSONObject disk=new JSONObject(Files.readString(e.relay("remote.json").toPath()));check(disk.getLong("receivedElapsedMs")==f.now&&disk.getLong("sourceStream")==7,"receipt uses local clock and source identity");code(call(e,"return",remote(id,1,8)),"stale_sequence");
  source(f,e,id,3,9);code(call(e,"return",remote(id,2,8)),"stale_return");call(e,"source",request(id).put("lastSourceSeq",2));code(call(e,"return",remote(id,2,9)),"accepted");JSONObject bad=remote(id,3,9);bad.getJSONObject("header").put("stream",9);code(call(e,"return",bad),"invalid_request");bad=remote(id,3,9).put("jpegBase64",Base64.getEncoder().encodeToString(new byte[]{(byte)255,(byte)216,(byte)255,(byte)217}));code(call(e,"return",bad),"jpeg_invalid");
  JSONObject stopped=call(e,"stop",request(id));check(stopped.getBoolean("ok")&&stopped.getBoolean("restored"),"stop restores");check(f.ai.equals("0")&&Arrays.equals(original,Files.readAllBytes(e.root("config.properties").toPath())),"original off + exact bytes restored");check(!e.relay("source.jpg").exists()&&!e.relay("remote.jpg").exists()&&!e.relay("session.properties").exists()&&!e.relay("launcher.lock").exists(),"all owned pixels and lease cleared");check(!e.root(CameraTryOnRelay.JOURNAL).exists()&&!e.root(CameraTryOnRelay.BACKUP).exists(),"successful recovery journal cleanup");check(call(e,"stop",request(id)).getBoolean("restored"),"repeated stop retains actual confirmed restoration");code(call(e,"stop",request("0".repeat(32))),"session_mismatch");check(f.events.lastIndexOf("enable:0")<f.events.lastIndexOf("config-crt-prepared.sha256"),"off before blackwhite restore");
  for(String mode:new String[]{"solid","image"}){Fake b=new Fake(root.resolve(mode),mode);b.ai="1";byte[] old=Files.readAllBytes(b.root.toPath().resolve("config.properties"));CameraTryOnRelay.Engine x=new CameraTryOnRelay.Engine(b);String s=start(x).getString("session");check(Arrays.equals(old,Files.readAllBytes(x.root("config.properties").toPath())),"background preserved "+mode);check(call(x,"stop",request(s)).getBoolean("restored")&&b.ai.equals("1"),"background restores prior on "+mode);}
  Fake film=new Fake(root.resolve("film-preset"),"lut");Properties filmConfig=CameraTryOnRelay.properties(Files.readAllBytes(film.root.toPath().resolve("config.properties")));
  filmConfig.setProperty("film_preset","{}");
  try(OutputStream out=Files.newOutputStream(film.root.toPath().resolve("config.properties"))){filmConfig.store(out,"original film preset");}
  byte[] originalFilm=Files.readAllBytes(film.root.toPath().resolve("config.properties"));CameraTryOnRelay.Engine filmRelay=new CameraTryOnRelay.Engine(film);
  String filmSession=start(filmRelay).getString("session");
  check(film.events.contains("config-preset-prepared.sha256")&&film.events.contains("config-preset-loaded.sha256"),"relay neutralizes a saved film preset only after preset runtime receipts");
  check(call(filmRelay,"stop",request(filmSession)).getBoolean("restored")&&Arrays.equals(originalFilm,Files.readAllBytes(film.root.toPath().resolve("config.properties"))),"relay restores exact saved film preset bytes");
  check(Collections.frequency(film.events,"config-preset-prepared.sha256")==2&&Collections.frequency(film.events,"config-preset-loaded.sha256")==2,"neutralization and restore each require their own preset acknowledgment");
  Fake lost=new Fake(root.resolve("lost"),"lut");CameraTryOnRelay.Engine l=new CameraTryOnRelay.Engine(lost);String lid=start(l).getString("session");lost.now+=5001;l.tick();check(l.active==null&&l.lastCode.equals("client_lost")&&lost.ai.equals("0"),"independent client loss watchdog restores");check(call(l,"stop",request(lid)).getBoolean("restored"),"stop after watchdog carries confirmed restoration");
  Fake crash=new Fake(root.resolve("crash"),"lut");CameraTryOnRelay.Engine c=new CameraTryOnRelay.Engine(crash);start(c);CameraTryOnRelay.Engine restarted=new CameraTryOnRelay.Engine(crash);restarted.tick();check(restarted.active==null&&restarted.lastCode.equals("recovered")&&crash.ai.equals("0"),"broker restart durable recovery");
  Fake retryRead=new Fake(root.resolve("retry-recovery-read"),"lut");CameraTryOnRelay.Engine rr=new CameraTryOnRelay.Engine(retryRead);start(rr);retryRead.failReadName=CameraTryOnRelay.BACKUP;CameraTryOnRelay.Engine recoverAgain=new CameraTryOnRelay.Engine(retryRead);recoverAgain.tick();check(!recoverAgain.recovered&&recoverAgain.lastCode.equals("recovery_required")&&retryRead.ai.equals("1"),"transient recovery read failure stays retryable");retryRead.now+=999;recoverAgain.tick();check(retryRead.ai.equals("1"),"recovery retry waits for backoff");retryRead.now++;recoverAgain.tick();check(recoverAgain.recovered&&recoverAgain.lastRestored&&retryRead.ai.equals("0")&&!recoverAgain.root(CameraTryOnRelay.JOURNAL).exists(),"watchdog retries failed recovery read and clears journal");
  Fake retryStop=new Fake(root.resolve("retry-stop"),"lut");CameraTryOnRelay.Engine rs=new CameraTryOnRelay.Engine(retryStop);String rsid=start(rs).getString("session");retryStop.failLeaseRemoval=true;code(call(rs,"stop",request(rsid)),"recovery_required");check(!rs.recovered&&rs.relay("session.properties").exists(),"failed lease cleanup keeps durable retry");retryStop.now+=1000;rs.tick();check(rs.recovered&&rs.lastRestored&&retryStop.ai.equals("0")&&!rs.relay("launcher.lock").exists(),"watchdog retries failed stop and restores original state");
  Fake conflict=new Fake(root.resolve("conflict"),"lut");CameraTryOnRelay.Engine cf=new CameraTryOnRelay.Engine(conflict);String cid=start(cf).getString("session");Files.writeString(cf.root("config.properties").toPath(),"mode=solid\nexternal=true\n");code(call(cf,"stop",request(cid)),"recovery_required");check(Files.readString(cf.root("config.properties").toPath()).contains("external=true"),"external config never overwritten");check(cf.root(CameraTryOnRelay.JOURNAL).exists()&&cf.root(CameraTryOnRelay.BACKUP).exists(),"conflict retains durable backup");code(start(cf),"recovery_required");JSONObject failedAgain=call(cf,"stop",request(cid));check(!failedAgain.getBoolean("ok")&&!failedAgain.getBoolean("restored"),"repeated stop cannot hide failed restoration");
  Fake rejected=new Fake(root.resolve("rejected"),"lut");CameraTryOnRelay.Engine re=new CameraTryOnRelay.Engine(rejected);rejected.rejectPrepared=true;code(start(re),"start_failed");check(rejected.ai.equals("0")&&!re.root(CameraTryOnRelay.JOURNAL).exists(),"preparation failure restores and releases");
  Fake busy=new Fake(root.resolve("busy"),"lut");CameraTryOnRelay.Engine be=new CameraTryOnRelay.Engine(busy);Files.createDirectory(be.relay("" ).toPath());Files.createDirectory(be.relay("launcher.lock").toPath());Files.writeString(be.lock("owner.properties").toPath(),"session=other");code(start(be),"session_busy");check(Files.readString(be.lock("owner.properties").toPath()).equals("session=other"),"PC lock untouched");
  Fake owner=new Fake(root.resolve("foreign-owner"),"lut");CameraTryOnRelay.Engine oe=new CameraTryOnRelay.Engine(owner);String oid=start(oe).getString("session");String activeSha=owner.hash("config.properties");Files.writeString(oe.lock("owner.properties").toPath(),"session="+"0".repeat(32)+"\nexpiresElapsedMs=61000\n");code(call(oe,"stop",request(oid)),"recovery_required");check(owner.hash("config.properties").equals(activeSha)&&owner.ai.equals("1")&&oe.relay("session.properties").exists(),"foreign lock ownership is checked before control/config/switch cleanup");
  Fake brief=new Fake(root.resolve("short-lease"),"lut");
  CameraTryOnRelay.Engine shortLease=new CameraTryOnRelay.Engine(brief);
  JSONObject leased=call(shortLease,"start",new JSONObject().put("durationMs",1350));
  check(leased.getLong("expiresElapsedMs")==brief.now+1350,"caller remaining duration is authoritative");
  brief.now+=1350;shortLease.tick();
  check(shortLease.active==null && shortLease.lastCode.equals("expired") && brief.ai.equals("0"),"short lease expires and restores original camera");
  Fake noSource=new Fake(root.resolve("no-source"),"lut");CameraTryOnRelay.Engine ns=new CameraTryOnRelay.Engine(noSource);String nsid=start(ns).getString("session");noSource.now+=30001;call(ns,"status",request(nsid));ns.tick();check(ns.active==null&&ns.lastCode.equals("source_stalled")&&noSource.ai.equals("0"),"missing source independent timeout restores");
  Fake malformed=new Fake(root.resolve("malformed-cache"),"lut");CameraTryOnRelay.Engine mc=new CameraTryOnRelay.Engine(malformed);byte[] mo=Files.readAllBytes(malformed.root.toPath().resolve("config.properties"));String mid=start(mc).getString("session");Files.writeString(mc.relay("source.json").toPath(),"malformed");code(call(mc,"stop",request(mid)),"recovery_required");check(malformed.ai.equals("0")&&Arrays.equals(mo,Files.readAllBytes(mc.root("config.properties").toPath())),"bad cache metadata does not prevent actual filter restoration");check(mc.root(CameraTryOnRelay.JOURNAL).exists(),"unknown pixels retain recovery record");
  Fake expiry=new Fake(root.resolve("expiry"),"lut");CameraTryOnRelay.Engine ex=new CameraTryOnRelay.Engine(expiry);start(ex);expiry.now=61000;ex.tick();check(ex.active==null&&ex.lastCode.equals("expired")&&expiry.ai.equals("0"),"hard expiry restores");
  Fake threeMin=new Fake(root.resolve("three-min"),"lut");CameraTryOnRelay.Engine tm=new CameraTryOnRelay.Engine(threeMin);JSONObject tmStarted=call(tm,"start",new JSONObject().put("durationMs",180000));check(tmStarted.getBoolean("ok")&&tmStarted.getLong("expiresElapsedMs")==threeMin.now+180000,"3-minute lease accepted");code(call(tm,"stop",request(tmStarted.getString("session"))),"stopped");
  for(Object invalid:new Object[]{0,180001,1.5,"180000",true})code(call(ex,"start",new JSONObject().put("durationMs",invalid)),"invalid_request");
  cleanupRemovalRaces(root.resolve("cleanup-races"));cleanupRemovalGuards(root.resolve("cleanup-guards"));
  pixelRecovery(root.resolve("pixel-recovery"));
  descriptorLifecycle(root.resolve("device-backend"));livePropertyReads();
  System.out.println("CameraTryOnRelay host: "+checks+" assertions passed; no device, camera, cloud or credentials.");
 }
}
'''

JSON_NAME = 'json-20240303.jar'
JSON_SHA256 = '3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed'


def json_dependency():
    candidates = (
        ROOT / 'out' / 'ime-replies-host' / JSON_NAME,
        ROOT / 'out' / 'camera-tryon-relay-host' / JSON_NAME,
    )
    for jar in candidates:
        if jar.is_file() and hashlib.sha256(jar.read_bytes()).hexdigest() == JSON_SHA256:
            return jar

    url = f'https://repo.maven.apache.org/maven2/org/json/json/20240303/{JSON_NAME}'
    with urlopen(url, timeout=20) as response:
        content = response.read(100_000)
    if hashlib.sha256(content).hexdigest() != JSON_SHA256:
        raise SystemExit('Unexpected SHA-256 for the org.json test dependency')
    jar = candidates[-1]
    jar.parent.mkdir(parents=True, exist_ok=True)
    jar.write_bytes(content)
    return jar


def main():
    json_jar = json_dependency()
    javac = str(Path(os.environ['JAVA_HOME'])/'bin/javac') if os.environ.get('JAVA_HOME') else 'javac'
    java = str(Path(os.environ['JAVA_HOME'])/'bin/java') if os.environ.get('JAVA_HOME') else 'java'
    with tempfile.TemporaryDirectory(prefix='tryon-relay-host-') as tmp:
        folder = Path(tmp)
        sources = []
        for name, text in STUBS.items():
            p = folder/name
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_text(text)
            sources.append(str(p))
        harness = folder/'org/agentos/lab/TryOnRelayHostTest.java'
        harness.write_text(HARNESS)
        sources.append(str(harness))
        broker = ROOT/'system/assistant/broker/org/agentos/lab'
        # Redirect only the fixed data directory and exercise the production DeviceBackend I/O.
        relay_source = (broker / 'CameraTryOnRelay.java').read_text()
        directory_method = 'public File directory() { return new File(EffectProperty.dataRoot()); }'
        test_directory = 'public File directory() { return new File(System.getProperty("tryon.test.root", EffectProperty.dataRoot())); }'
        assert relay_source.count(directory_method) == 1
        relay_copy = folder / 'org/agentos/lab/CameraTryOnRelay.java'
        relay_copy.write_text(relay_source.replace(directory_method, test_directory))
        sources.append(str(relay_copy))
        classes = folder/'classes'; classes.mkdir()
        subprocess.run([javac, '--release','17','-cp',str(json_jar),'-d',str(classes),*sources],check=True)
        subprocess.run([java,'-Djava.awt.headless=true','-cp',str(classes)+os.pathsep+str(json_jar),'org.agentos.lab.TryOnRelayHostTest',str(folder/'data')],check=True)
        subprocess.run([java, '-Dtryon.test.profile=pixel9-framework-v1', '-cp',
                        str(classes)+os.pathsep+str(json_jar), 'org.agentos.lab.TryOnRelayHostTest',
                        '--pixel-profile'], check=True)
        # A separate JVM must resolve the accessor from scratch. Shadow only the
        # Android API with an absent getter, as on an unsupported/blocked runtime.
        unavailable_source = folder/'unavailable-src/android/os/SystemProperties.java'
        unavailable_source.parent.mkdir(parents=True)
        unavailable_source.write_text('package android.os;public final class SystemProperties {}')
        unavailable_classes = folder/'unavailable-classes'; unavailable_classes.mkdir()
        subprocess.run([javac,'--release','17','-d',str(unavailable_classes),str(unavailable_source)],check=True)
        subprocess.run([java,'-cp',os.pathsep.join(map(str,[unavailable_classes,classes,json_jar])),
                        'org.agentos.lab.TryOnRelayHostTest','--property-api-unavailable'],check=True)

if __name__ == '__main__':
    main()
