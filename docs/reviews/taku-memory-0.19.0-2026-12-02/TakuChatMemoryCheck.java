package org.agentos.lab;
import org.json.*;
import java.util.concurrent.CompletableFuture;
/** JVM check of the Broker side: which turns are sent to memory, with what text, in what order, and the one-time read-back. */
public final class TakuChatMemoryCheck {
 static int n;static void check(boolean b,String what){n++;if(!b)throw new AssertionError(what);System.out.println("ok  "+what);}
 static JSONObject ev(String m,JSONObject p){return new JSONObject().put("method",m).put("params",p);}
 static void settle()throws Exception{Thread.sleep(300);}
 static final String TH="0d6c1a52-6f44-4b71-9c0b-7a1d2f3e4a5b";
 static JSONObject chat(String prompt){return new JSONObject().put("id","41").put("conversationId",TH).put("prompt",prompt);}
 static JSONObject params(String thread){return new JSONObject().put("threadId",thread).put("input",new JSONArray().put(new JSONObject().put("type","text").put("text","x")));}
 static void started(String thread,String turn){TakuChatMemory.event(ev("turn/started",new JSONObject().put("threadId",thread).put("turn",new JSONObject().put("id",turn))));}
 static void said(String thread,String turn,String text){TakuChatMemory.event(ev("item/completed",new JSONObject().put("threadId",thread).put("turnId",turn).put("item",new JSONObject().put("type","agentMessage").put("text",text))));}
 static void done(String thread,String turn,String status){TakuChatMemory.event(ev("turn/completed",new JSONObject().put("threadId",thread).put("turn",new JSONObject().put("id",turn).put("status",status))));}
 static JSONObject steer(String turn,JSONArray input){return new JSONObject().put("threadId",TH).put("expectedTurnId",turn).put("input",input);}
 static JSONArray text(String t){return new JSONArray().put(new JSONObject().put("type","text").put("text",t));}
 static JSONObject call(int i){return MemoryBridge.calls.get(i).getJSONObject("params");}
 static void task(java.io.File root,String id,JSONObject request,String turn,String done,String reply)throws Exception{
  java.io.File d=new java.io.File(root,id);d.mkdirs();
  java.nio.file.Files.writeString(new java.io.File(d,"request.json").toPath(),request.toString());
  java.nio.file.Files.writeString(new java.io.File(d,"runtime-info.json").toPath(),new JSONObject().put("threadId",request.getString("conversationId")).put("turnId",turn).put("turnStarted",true).toString());
  java.nio.file.Files.writeString(new java.io.File(d,"done").toPath(),done);
  if(!reply.isEmpty())java.nio.file.Files.writeString(new java.io.File(d,"result.txt").toPath(),reply);
 }
 public static void main(String[] a)throws Exception{
  TakuChatMemory.taskTurn(chat("  My bike tune-up cost $25  "),params(TH));
  started(TH,"t1");said(TH,"t1","Checking memory first.");said(TH,"t1","Noted: the chain cost $25.");done(TH,"t1","completed");
  settle();
  check(MemoryBridge.calls.size()==2,"a chat task (a composer or Live Talk message) sends the user's message and Taku's reply");
  JSONObject u=call(0),r=call(1);
  check(MemoryBridge.calls.get(0).getString("method").equals("chat")&&u.getString("speaker").equals("user")&&u.getString("text").equals("My bike tune-up cost $25")&&u.getString("thread").equals(TH)&&u.getString("turn").equals("t1"),"the user's message is the task's prompt, trimmed");
  check(r.getString("speaker").equals("assistant")&&r.getString("text").equals("Noted: the chain cost $25."),"the reply is the turn's last message, kept as written when plain");
  MemoryBridge.calls.clear();
  TakuChatMemory.taskTurn(new JSONObject().put("id","42").put("prompt","Book the table"),params(TH).put("outputSchema",new JSONObject()));started(TH,"t2");
  TakuChatMemory.taskTurn(chat("Prepare a ride to dinner at 7").put("diningRideKey","k"),params(TH));started(TH,"t3");
  TakuChatMemory.taskTurn(chat("Confirm the booking for four").put("diningBookingKey","k"),params(TH));started(TH,"t4");
  MemoryGen.owned.add("org");TakuChatMemory.taskTurn(chat("Organize the evidence"),params("org"));started("org","t5");
  TakuChatMemory.request("turn/start",params(TH),true,CompletableFuture.completedFuture(new JSONObject()));started(TH,"t6");
  settle();
  check(MemoryBridge.calls.isEmpty(),"structured tasks, dining steps the app composes, organizer threads and native turn starts are not sent");
  CompletableFuture<JSONObject> start=new CompletableFuture<>();
  TakuChatMemory.request("thread/start",new JSONObject().put("developerInstructions","You are Taku's background phone Agent."),true,start);
  start.complete(new JSONObject().put("thread",new JSONObject().put("id","jev")));
  TakuChatMemory.taskTurn(chat("Add the dentist visit to my calendar. Verify against the attached screenshot.").put("conversationId","jev"),params("jev"));started("jev","t7");
  settle();
  check(MemoryBridge.calls.isEmpty(),"a task on a thread started with its own instructions (a screen suggestion) is not sent");
  TakuChatMemory.taskTurn(chat("What did the mechanic say about the brakes?"),params(TH));started(TH,"t8");said(TH,"t8","Half an answer");done(TH,"t8","interrupted");
  settle();
  check(MemoryBridge.calls.size()==1&&call(0).getString("speaker").equals("user"),"an interrupted turn keeps the user's message but not the partial reply");
  MemoryBridge.calls.clear();
  said(TH,"t9","Unrelated");done(TH,"t9","completed");
  settle();
  check(MemoryBridge.calls.isEmpty(),"replies of turns whose message was not sent are not sent");
  CompletableFuture<JSONObject> accepted=new CompletableFuture<>();
  TakuChatMemory.request("turn/steer",steer("t10",text("  Also the brakes were $40  ")),true,accepted);
  settle();
  check(MemoryBridge.calls.isEmpty(),"a steered message waits until the runtime accepts it");
  accepted.complete(new JSONObject());said(TH,"t10","Chain $25 and brakes $40, $65 in all.");done(TH,"t10","completed");
  settle();
  check(MemoryBridge.calls.size()==2&&call(0).getString("text").equals("Also the brakes were $40")&&call(0).getString("turn").equals("t10")&&call(1).getString("speaker").equals("assistant"),"a message the user sent while Taku was replying is kept in that turn, and so is the turn's reply");
  MemoryBridge.calls.clear();
  TakuChatMemory.request("turn/steer",steer("t11",text("The screen you were using was closed by the user.")),false,CompletableFuture.completedFuture(new JSONObject()));
  CompletableFuture<JSONObject> refused=new CompletableFuture<>();
  TakuChatMemory.request("turn/steer",steer("t12",text("Make it a table for six")),true,refused);refused.completeExceptionally(new java.io.IOException("no active turn to steer"));
  String plugin="The user attached the plugin \"Figma\" (id: org.example.figma) to this message.";
  String file="User-selected attachment: lease.pdf\nLocal path: /data/user/0/org.agentos.assistant/files/composer-attachments/9f.pdf";
  for(String note:new String[]{plugin,file})TakuChatMemory.request("turn/steer",steer("t13",text(note)),true,CompletableFuture.completedFuture(new JSONObject()));
  TakuChatMemory.request("turn/steer",steer("t14",new JSONArray().put(new JSONObject().put("type","localImage").put("path","/x.png")).put(new JSONObject().put("type","text").put("text","Describe it"))),true,CompletableFuture.completedFuture(new JSONObject()));
  settle();
  check(MemoryBridge.calls.isEmpty(),"not the Broker's own steered notes, a refused steer, or a steer with no typed text (plugin, file or image first)");
  long[] now={1_000_000};TakuChatMemory.clock=()->now[0];
  TakuChatMemory.taskTurn(chat("My bike tune-up cost $25"),params(TH));now[0]+=TakuChatMemory.STALE_MS+1;started(TH,"t20");
  settle();
  check(MemoryBridge.calls.isEmpty(),"a message whose task never started a turn is not attached to a later turn");
  for(int i=0;i<70;i++){TakuChatMemory.taskTurn(chat("Open turn number "+i),params(TH));started(TH,"open"+i);}
  for(int i:new int[]{0,69}){said(TH,"open"+i,"Reply number "+i);done(TH,"open"+i,"completed");}
  settle();
  check(MemoryBridge.calls.size()==71&&call(70).getString("text").equals("Reply number 69"),"turns that never complete are forgotten after 64 open turns, newest kept");
  MemoryBridge.calls.clear();MemoryBridge.answer=new JSONObject().put("stored",false).put("reason","off");
  TakuChatMemory.taskTurn(chat("My bike tune-up cost $25"),params(TH));started(TH,"t30");
  settle();
  said(TH,"t30","Reply while off");done(TH,"t30","completed");
  TakuChatMemory.taskTurn(chat("My bike tune-up cost $25"),params(TH));started(TH,"t31");
  TakuChatMemory.request("turn/steer",steer("t31",text("And the brakes")),true,CompletableFuture.completedFuture(new JSONObject()));
  settle();
  check(MemoryBridge.calls.size()==1,"after memory answers off, neither that turn's reply nor the next minute's messages are sent");
  now[0]+=TakuChatMemory.OFF_MS+1;MemoryBridge.answer=new JSONObject();
  TakuChatMemory.taskTurn(chat("My bike tune-up cost $25"),params(TH));started(TH,"t32");
  settle();
  check(MemoryBridge.calls.size()==2,"a minute later messages are sent again");
  MemoryBridge.calls.clear();
  TakuChatMemory.taskTurn(chat("Remind me about the dentist visit tomorrow").put("memoryNudge",7),params(TH));started(TH,"t40");
  TakuChatMemory.taskTurn(chat("Turn this saved page into a checklist").put("memoryId","x"),params(TH));started(TH,"t41");
  TakuChatMemory.taskTurn(chat("Add this to my calendar. Verify against the attached screenshot.").put("includeScreenshot",true),params(TH));started(TH,"t42");
  TakuChatMemory.taskTurn(chat("What is on my screen right now?").put("includeScreenshot",true).put("composerRequestId","c"),params(TH));started(TH,"t43");
  settle();
  check(MemoryBridge.calls.size()==1&&call(0).getString("turn").equals("t43"),"tasks Taku Memory started and background screen suggestions are not sent; a composer message with a screenshot is");
  java.io.File tasks=java.nio.file.Files.createTempDirectory("tasks").toFile();
  task(tasks,"1001",chat("I moved the dentist to Friday at 3").put("createdAt",1_000L).put("composerRequestId","c"),"t-a","completed","Noted, Friday at 3.");
  task(tasks,"1002",chat("Book us a table for four").put("createdAt",2_000L),"t-b","cancelled","Half");
  task(tasks,"1003",chat("Add the visit to my calendar").put("createdAt",3_000L).put("includeScreenshot",true),"t-c","completed","Added.");
  task(tasks,"1004",chat("Prepare a ride to dinner").put("createdAt",4_000L).put("diningRideKey","k"),"t-d","completed","Ride ready.");
  task(tasks,"1005",chat("Taku Memory reminded the user").put("createdAt",5_000L).put("memoryNudge",3),"t-e","completed","Done.");
  java.io.File early=new java.io.File(tasks,"1006");early.mkdirs();java.nio.file.Files.writeString(new java.io.File(early,"request.json").toPath(),chat("Never started").put("createdAt",6_000L).toString());
  task(tasks,"1007",chat("My sister's birthday is June 2").put("createdAt",500L).put("composerRequestId","c"),"t-f","completed","");
  java.util.List<JSONObject> batches=new java.util.ArrayList<>();
  TakuChatMemory.readBack(tasks,batches::add);
  JSONArray got=batches.get(0).getJSONArray("items");
  check(batches.size()==1&&batches.get(0).getBoolean("last")&&got.length()==4,"read-back keeps chat tasks that carry the user's words and started a turn: not screen suggestions, dining steps, memory's tasks or tasks that never started");
  check(got.getJSONObject(0).getString("text").startsWith("My sister")&&got.getJSONObject(1).getString("speaker").equals("user")&&got.getJSONObject(2).getString("speaker").equals("assistant")&&got.getJSONObject(2).getString("text").equals("Noted, Friday at 3.")&&got.getJSONObject(1).getLong("at")==1_000L&&got.getJSONObject(2).getLong("at")>1_000L,"in time order, each message at the time it was sent, with the reply of a completed turn after it");
  check(got.getJSONObject(3).getString("text").equals("Book us a table for four")&&got.getJSONObject(3).getString("turn").equals("t-b"),"a turn that did not complete keeps the user's message only");
  java.io.File many=java.nio.file.Files.createTempDirectory("many").toFile();
  String longText="长".repeat(7000);
  for(int i=0;i<450;i++)task(many,""+(2000+i),chat(i+" "+longText).put("createdAt",10_000L+i).put("composerRequestId","c"),"m"+i,"completed","");
  batches.clear();TakuChatMemory.readBack(many,batches::add);
  int total=0,lastFlags=0;boolean small=true;for(JSONObject b:batches){total+=b.getJSONArray("items").length();if(b.getBoolean("last"))lastFlags++;if(b.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>TakuChatMemory.READ_BACK_BYTES+1000)small=false;}
  check(total==TakuChatMemory.READ_BACK_TURNS&&batches.get(0).getJSONArray("items").getJSONObject(0).getString("text").startsWith("50 ")&&lastFlags==1&&batches.get(batches.size()-1).getBoolean("last")&&small,"read-back sends the newest 400 messages in batches that fit one command argument, the last batch marked last");
  check(TakuChatMemory.readable(TH,"t1","@taku.reply/1\n{\"type\":\"begin\" broken").isEmpty(),"a framed reply that does not parse is not kept as protocol text");
  check(TakuChatMemory.readable(TH,"t1","{\"type\":\"note\"} is plain JSON-looking text").startsWith("{"),"text the protocol shows as plain is kept as written");
  System.out.println("TakuChatMemoryCheck: "+n+" checks passed");
 }
}
