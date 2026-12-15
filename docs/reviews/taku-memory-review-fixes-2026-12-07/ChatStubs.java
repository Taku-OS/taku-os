package org.agentos.lab;
import org.json.*;
import java.util.*;
final class MemoryGen { static final Set<String> owned=new HashSet<>(); static boolean owns(String t){return owned.contains(t);} }
final class MemoryBridge {
 static final List<JSONObject> calls=Collections.synchronizedList(new ArrayList<>());
 static volatile JSONObject answer=new JSONObject();static volatile boolean unreachable;
 static JSONObject provider(String method,JSONObject p)throws java.io.IOException{if(unreachable)throw new java.io.IOException("content call failed");calls.add(new JSONObject().put("method",method).put("params",p));return answer;}
}
final class HarnessCatalog { static volatile String thread="";static JSONObject replyContract(){thread=Thread.currentThread().getName();return new JSONObject().put("contractHash","test").put("catalogVersion","test").put("components",new JSONObject());} }
