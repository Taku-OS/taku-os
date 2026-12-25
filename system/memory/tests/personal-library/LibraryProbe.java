package org.agentos.lab;
import org.json.JSONObject;
import java.util.UUID;
public class LibraryProbe {
 static final String thread=UUID.randomUUID().toString(), turn=UUID.randomUUID().toString();
 static JSONObject dispatch(String tool,JSONObject args,boolean ok)throws Exception {
    JSONObject call=new JSONObject().put("threadId",thread).put("turnId",turn).put("tool",tool).put("arguments",args);
    JSONObject reply=PhoneNativeTools.execute(call);
    String text=reply.getJSONArray("contentItems").getJSONObject(0).getString("text");
    if(reply.getBoolean("success")!=ok)throw new AssertionError(text);
    return ok?new JSONObject(text):null;
 }
 public static void main(String[] args)throws Exception{
   NativeBridge.setPhonePermission(thread,"full");
   String tag="Trip"+turn.substring(0,8);
   JSONObject note=dispatch("library_write",new JSONObject().put("kind","note").put("action","create").put("title",tag),true);
   JSONObject entry=dispatch("library_write",new JSONObject().put("kind","memory").put("action","create").put("operationId",turn).put("text",tag+" station"),true);
   JSONObject query=dispatch("library_search",new JSONObject().put("query",tag),true);
   if(!query.getJSONArray("saved").getJSONObject(0).getString("id").equals(note.getString("id")) || !query.getJSONArray("memories").toString().contains(entry.getString("id")))throw new AssertionError("Missing result");
   System.out.println("PASS production Broker library_write and library_search for both stores");
   JSONObject linked=dispatch("library_write",new JSONObject().put("kind","memory").put("action","create")
         .put("operationId",turn+"-excerpt").put("noteId",note.getString("id")).put("noteRevision",note.getInt("revision"))
         .put("text",tag),true);
   if(!linked.getString("source").equals("agent-note"))throw new AssertionError("Missing note source");
   JSONObject remove=new JSONObject().put("kind","note").put("action","delete").put("id",note.getString("id")).put("revision",note.getInt("revision"));
   NativeBridge.setPhonePermission(thread,"readOnly");
   dispatch("library_write",remove,false);
   NativeBridge.setPhonePermission(thread,"ask");
   dispatch("library_write",remove,false);
   NativeBridge.setPhonePermission(thread,"full");
   dispatch("library_write",remove,true);
   JSONObject after=dispatch("library_search",new JSONObject().put("query",tag),true);
   if(after.getJSONArray("memories").toString().contains(linked.getString("id")))throw new AssertionError("Stale note");
   System.out.println("PASS Agent-linked excerpt and source withdrawal");
   dispatch("library_write",new JSONObject().put("kind","memory").put("action","delete").put("id",entry.getString("id")).put("revision",entry.getInt("revision")),true);
   System.out.println("PASS write modes and deletion via the production phone tools");
   System.exit(0);
 }
}
