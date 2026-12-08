package org.agentos.lab;
import org.json.*;
import java.util.*;
final class MemoryGen { static final Set<String> owned=new HashSet<>(); static boolean owns(String t){return owned.contains(t);} }
/** Memory as the recorder sees it: status answers whether turns are kept; chat answers as set; unreachable throws. */
final class MemoryBridge {
 static final List<JSONObject> calls=Collections.synchronizedList(new ArrayList<>());
 static volatile boolean kept=true,unreachable=false;
 static volatile JSONObject chatAnswer=new JSONObject().put("stored",true);
 static JSONObject provider(String method,JSONObject p)throws Exception{
  calls.add(new JSONObject().put("method",method).put("params",p));
  if(unreachable)throw new java.io.IOException("memory unavailable");
  if(method.equals("status"))return new JSONObject().put("enabled",kept).put("takuChats",kept);
  return chatAnswer;
 }
 static long count(String method){synchronized(calls){return calls.stream().filter(c->c.optString("method").equals(method)).count();}}
}
final class HarnessCatalog { static JSONObject replyContract(){return new JSONObject().put("contractHash","test").put("catalogVersion","test").put("components",new JSONObject());} }
