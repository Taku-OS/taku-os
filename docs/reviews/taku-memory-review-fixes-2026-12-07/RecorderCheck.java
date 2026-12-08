package org.agentos.lab;
import org.json.*;
import java.util.concurrent.CompletableFuture;

/** JVM check of the Broker recorder fixes from the #116 review: memory's own tasks, steer scope, the user-words flag, and the switch told by memory instead of probed. */
public final class RecorderCheck {
 static int n;static void check(boolean b,String what){n++;if(!b)throw new AssertionError(what);System.out.println("ok  "+what);}
 static final String TH="5f0c2e7a-0000-4000-8000-000000000019";
 static JSONObject ev(String m,JSONObject p){return new JSONObject().put("method",m).put("params",p);}
 static void settle()throws Exception{Thread.sleep(300);}
 static JSONObject chat(String prompt){return new JSONObject().put("id","41").put("conversationId",TH).put("prompt",prompt);}
 static JSONObject params(String thread){return new JSONObject().put("threadId",thread).put("input",new JSONArray().put(new JSONObject().put("type","text").put("text","x")));}
 static void started(String thread,String turn){TakuChatMemory.event(ev("turn/started",new JSONObject().put("threadId",thread).put("turn",new JSONObject().put("id",turn))));}
 static void completed(String thread,String turn,String reply){TakuChatMemory.event(ev("item/completed",new JSONObject().put("threadId",thread).put("turnId",turn).put("item",new JSONObject().put("type","agentMessage").put("text",reply))));TakuChatMemory.event(ev("turn/completed",new JSONObject().put("threadId",thread).put("turn",new JSONObject().put("id",turn).put("status","completed"))));}
 static JSONObject call(int i){return MemoryBridge.calls.get(i).getJSONObject("params");}
 static long chatSends(){return MemoryBridge.count("chat");}

 public static void main(String[] a)throws Exception{
  long[] now={1_000_000};TakuChatMemory.clock=()->now[0];
  TakuChatMemory.setOn(true);

  // Memory's own chat tasks (accepted suggestion, handed-off reminder) are not recorded as the user's words.
  MemoryBridge.calls.clear();
  TakuChatMemory.taskTurn(chat("The user accepted an organization suggestion in Taku Memory. Call taku_phone.memory_get with id abc").put("memoryId","abc"),params(TH));started(TH,"t1");
  TakuChatMemory.taskTurn(chat("提醒").put("memoryNudge",3),params(TH));started(TH,"t2");
  settle();
  check(chatSends()==0,"accepted suggestions and handed-off reminders are not recorded as the user's words");

  // A real composer message is recorded.
  MemoryBridge.calls.clear();
  TakuChatMemory.taskTurn(chat("My bike tune-up cost $25"),params(TH));started(TH,"t3");
  settle();
  check(chatSends()==1&&call(0).getString("speaker").equals("user")&&call(0).getString("text").equals("My bike tune-up cost $25"),"a composer message is recorded");

  // A steer is kept only when the turn's first message was recorded, and only when marked the user's words.
  MemoryBridge.calls.clear();
  TakuChatMemory.taskTurn(chat("Prepare a ride to dinner").put("diningRideKey","k"),params(TH));started(TH,"t4");   // not recorded
  CompletableFuture<JSONObject> intoExcluded=new CompletableFuture<>();
  TakuChatMemory.request("turn/steer",steer("t4","Also bring snacks"),true,intoExcluded);intoExcluded.complete(new JSONObject());
  settle();
  check(chatSends()==0,"a steer into a turn the recorder left out is not recorded, nor is its reply");
  completed(TH,"t4","Ride booked, snacks noted");settle();
  check(chatSends()==0,"and the excluded turn's reply stays out");

  MemoryBridge.calls.clear();
  TakuChatMemory.taskTurn(chat("What did the shop say?"),params(TH));started(TH,"t5");
  CompletableFuture<JSONObject> notUser=new CompletableFuture<>();
  TakuChatMemory.request("turn/steer",steer("t5","and the brakes?"),false,notUser);notUser.complete(new JSONObject());
  settle();
  check(chatSends()==1,"a steer not marked the user's words (an agent or ADB caller) is not recorded");
  CompletableFuture<JSONObject> user=new CompletableFuture<>();
  TakuChatMemory.request("turn/steer",steer("t5","and the brakes?"),true,user);user.complete(new JSONObject());
  settle();
  check(chatSends()==2&&call((int)chatSends()-1).getString("text").equals("and the brakes?"),"a steer marked the user's words, into a recorded turn, is recorded");

  // The switch is told by memory; turning it off stops sends with no probe, turning it on resumes at once.
  TakuChatMemory.setOn(false);MemoryBridge.calls.clear();
  TakuChatMemory.taskTurn(chat("My bike tune-up cost $25"),params(TH));started(TH,"t6");
  completed(TH,"t6","noted");
  settle();
  check(MemoryBridge.calls.isEmpty(),"while memory says off, nothing is sent and no process is started");
  TakuChatMemory.setOn(true);
  TakuChatMemory.taskTurn(chat("My bike tune-up cost $25"),params(TH));started(TH,"t7");
  settle();
  check(chatSends()==1,"the moment memory says on, the next message is recorded (no lost minute)");

  // Before memory has said, the recorder asks status once.
  resetOn();MemoryBridge.calls.clear();MemoryBridge.kept=true;
  TakuChatMemory.taskTurn(chat("My bike tune-up cost $25"),params(TH));started(TH,"t8");
  settle();
  check(MemoryBridge.count("status")==1&&chatSends()==1,"with the switch unknown, the recorder asks status once and then records");

  // Unreachable memory: sends pause for a minute rather than one attempt per turn.
  resetOn();MemoryBridge.calls.clear();MemoryBridge.unreachable=true;
  TakuChatMemory.taskTurn(chat("one"),params(TH));started(TH,"t9");settle();
  long after=MemoryBridge.calls.size();
  TakuChatMemory.taskTurn(chat("two"),params(TH));started(TH,"t10");settle();
  check(MemoryBridge.calls.size()==after,"while memory is unreachable, no further attempt is made for a minute");
  MemoryBridge.unreachable=false;now[0]+=TakuChatMemory.UNREACHABLE_MS+1;
  TakuChatMemory.taskTurn(chat("three"),params(TH));started(TH,"t11");settle();
  check(chatSends()>0,"a minute later it tries again");

  System.out.println("RecorderCheck: "+n+" checks passed");
 }
 static JSONObject steer(String turn,String text){return new JSONObject().put("threadId",TH).put("expectedTurnId",turn).put("input",new JSONArray().put(new JSONObject().put("type","text").put("text",text)));}
 static void resetOn()throws Exception{java.lang.reflect.Field f=TakuChatMemory.class.getDeclaredField("on");f.setAccessible(true);f.set(null,null);java.lang.reflect.Field g=TakuChatMemory.class.getDeclaredField("askedAt");g.setAccessible(true);g.setLong(null,0);}
}
