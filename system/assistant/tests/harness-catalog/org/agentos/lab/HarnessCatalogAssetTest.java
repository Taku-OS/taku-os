package org.agentos.lab;
import java.nio.file.*;
import java.util.zip.*;
import java.io.*;
import org.json.JSONObject;
public final class HarnessCatalogAssetTest {
 public static void main(String[] args) throws Exception {
  byte[] contract=Files.readAllBytes(Path.of(args[0]));
  Path apk=Files.createTempFile("harness-catalog-", ".apk");
  try {
   TaskBroker.apk=apk.toString();
   try(ZipOutputStream out=new ZipOutputStream(Files.newOutputStream(apk))) {
    entry(out,"assets/native/reply-contract.json",contract);
    entry(out,"assets/skills/large/SKILL.md",new byte[200*1024]);
    entry(out,"res/raw/oversized.json",new byte[128*1024+1]);
   }
   if(!HarnessCatalog.asset("assets/native/reply-contract.json").equals(new String(contract,java.nio.charset.StandardCharsets.UTF_8)))throw new AssertionError("packaged contract was truncated");
   if(HarnessCatalog.asset("assets/skills/large/SKILL.md").length()!=200*1024)throw new AssertionError("skill limit regressed");
   reject("res/raw/oversized.json");
   try(ZipOutputStream out=new ZipOutputStream(Files.newOutputStream(apk))) {
    entry(out,"assets/native/reply-contract.json",new byte[256*1024+1]);
   }
   reject("assets/native/reply-contract.json");
   System.out.println("PASS: actual reply contract ("+contract.length+" bytes), skill allowance, ordinary asset and contract upper bounds");
  } finally { Files.deleteIfExists(apk); }
 }
 static void entry(ZipOutputStream out,String name,byte[] bytes)throws Exception {out.putNextEntry(new ZipEntry(name));out.write(bytes);out.closeEntry();}
 static void reject(String path)throws Exception {try{HarnessCatalog.asset(path);throw new AssertionError("oversized asset accepted: "+path);}catch(IOException expected){if(!expected.getMessage().startsWith("Harness asset too large:"))throw expected;}}
}
final class TaskBroker {static String apk;static String command(String... args){return "package:"+apk;}}
final class MainReplyStream {static String manifestHash(JSONObject value){throw new UnsupportedOperationException();}}
final class HarnessStore {static String hash(String value){throw new UnsupportedOperationException();}static String canonical(JSONObject value){throw new UnsupportedOperationException();}}
