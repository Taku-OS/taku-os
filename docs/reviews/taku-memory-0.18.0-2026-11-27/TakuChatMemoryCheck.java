package org.agentos.lab;
import org.json.*;
/** JVM check of the Broker side: which turns are sent to memory, with what text, in what order. */
public final class TakuChatMemoryCheck {
 static int n;static void check(boolean b,String what){n++;if(!b)throw new AssertionError(what);System.out.println("ok  "+what);}
 static JSONObject ev(String m,JSONObject p){return new JSONObject().put("method",m).put("params",p);}
 static void settle()throws Exception{Thread.sleep(300);}
 public static void main(String[] a)throws Exception{
  String th="0d6c1a52-6f44-4b71-9c0b-7a1d2f3e4a5b";
  JSONArray input=new JSONArray().put(new JSONObject().put("type","text").put("text","  My bike tune-up cost $25  ")).put(new JSONObject().put("type","text").put("text","[panel context]")).put(new JSONObject().put("type","localImage").put("path","/x.png"));
  TakuChatMemory.starting("turn/start",new JSONObject().put("threadId",th).put("input",input));
  TakuChatMemory.event(ev("turn/started",new JSONObject().put("threadId",th).put("turn",new JSONObject().put("id","t1"))));
  TakuChatMemory.event(ev("item/completed",new JSONObject().put("threadId",th).put("turnId","t1").put("item",new JSONObject().put("type","agentMessage").put("text","Checking memory first."))));
  TakuChatMemory.event(ev("item/completed",new JSONObject().put("threadId",th).put("turnId","t1").put("item",new JSONObject().put("type","agentMessage").put("text","Noted: the chain cost $25."))));
  TakuChatMemory.event(ev("turn/completed",new JSONObject().put("threadId",th).put("turn",new JSONObject().put("id","t1").put("status","completed"))));
  settle();
  check(MemoryBridge.calls.size()==2,"a primary turn sends the user's message and Taku's reply");
  JSONObject u=MemoryBridge.calls.get(0).getJSONObject("params"),r=MemoryBridge.calls.get(1).getJSONObject("params");
  check(MemoryBridge.calls.get(0).getString("method").equals("chat")&&u.getString("speaker").equals("user")&&u.getString("text").equals("My bike tune-up cost $25")&&u.getString("thread").equals(th)&&u.getString("turn").equals("t1"),"the user's text is the first text item, trimmed; panel context and images are not sent");
  check(r.getString("speaker").equals("assistant")&&r.getString("text").equals("Noted: the chain cost $25."),"the reply is the turn's last message, kept as written when plain");
  MemoryBridge.calls.clear();
  TakuChatMemory.starting("turn/start",new JSONObject().put("threadId",th).put("input",input).put("outputSchema",new JSONObject()));
  TakuChatMemory.event(ev("turn/started",new JSONObject().put("threadId",th).put("turn",new JSONObject().put("id","t2"))));
  TakuChatMemory.event(ev("turn/completed",new JSONObject().put("threadId",th).put("turn",new JSONObject().put("id","t2").put("status","completed"))));
  MemoryGen.owned.add("org");
  TakuChatMemory.starting("turn/start",new JSONObject().put("threadId","org").put("input",input));
  TakuChatMemory.event(ev("turn/started",new JSONObject().put("threadId","org").put("turn",new JSONObject().put("id","t3"))));
  TakuChatMemory.starting("thread/realtime/start",new JSONObject().put("threadId",th).put("input",input));
  TakuChatMemory.event(ev("turn/started",new JSONObject().put("threadId",th).put("turn",new JSONObject().put("id","t4"))));
  settle();
  check(MemoryBridge.calls.isEmpty(),"structured tasks, organizer threads and realtime turns are not sent");
  TakuChatMemory.starting("turn/start",new JSONObject().put("threadId",th).put("input",input));
  TakuChatMemory.event(ev("turn/started",new JSONObject().put("threadId",th).put("turn",new JSONObject().put("id","t5"))));
  TakuChatMemory.event(ev("item/completed",new JSONObject().put("threadId",th).put("turnId","t5").put("item",new JSONObject().put("type","agentMessage").put("text","Half an answer"))));
  TakuChatMemory.event(ev("turn/completed",new JSONObject().put("threadId",th).put("turn",new JSONObject().put("id","t5").put("status","interrupted"))));
  settle();
  check(MemoryBridge.calls.size()==1&&MemoryBridge.calls.get(0).getJSONObject("params").getString("speaker").equals("user"),"an interrupted turn keeps the user's message but not the partial reply");
  MemoryBridge.calls.clear();
  TakuChatMemory.event(ev("item/completed",new JSONObject().put("threadId",th).put("turnId","t9").put("item",new JSONObject().put("type","agentMessage").put("text","Unrelated"))));
  TakuChatMemory.event(ev("turn/completed",new JSONObject().put("threadId",th).put("turn",new JSONObject().put("id","t9").put("status","completed"))));
  settle();
  check(MemoryBridge.calls.isEmpty(),"replies of turns whose message was not sent are not sent");
  check(TakuChatMemory.readable(th,"t1","@taku.reply/1\n{\"type\":\"begin\" broken").isEmpty(),"a framed reply that does not parse is not kept as protocol text");
  check(TakuChatMemory.readable(th,"t1","{\"type\":\"note\"} is plain JSON-looking text").startsWith("{"),"text the protocol shows as plain is kept as written");
  long[] now={1_000_000};TakuChatMemory.clock=()->now[0];
  JSONObject image=new JSONObject().put("type","localImage").put("path","/x.png");
  String panel="The user is editing the pinned panel \"Trip\" (panelId: 0d6c1a52-6f44-4b71-9c0b-7a1d2f3e4a5b, matterId: 0d6c1a52-6f44-4b71-9c0b-7a1d2f3e4a5b/trip, sourceVersion: 3). Update this panel in your reply. Its current content:\n{\"title\":\"Trip\"}";
  String plugin="The user attached the plugin \"Figma\" (id: org.example.figma) to this message. Prefer this plugin's tools for this request: draw.";
  MemoryBridge.calls.clear();
  JSONArray[] untyped={new JSONArray().put(image).put(new JSONObject().put("type","text").put("text","Describe the photo please")),new JSONArray().put(new JSONObject().put("type","text").put("text",panel)),new JSONArray().put(new JSONObject().put("type","text").put("text",plugin)).put(image)};
  int t=10;for(JSONArray in:untyped){t++;TakuChatMemory.starting("turn/start",new JSONObject().put("threadId",th).put("input",in));TakuChatMemory.event(ev("turn/started",new JSONObject().put("threadId",th).put("turn",new JSONObject().put("id","t"+t))));}
  settle();
  check(MemoryBridge.calls.isEmpty(),"a turn with no typed text is not sent: not an image's caption, not panel context, not a plugin note");
  String file="User-selected attachment: lease.pdf\nLocal path: /data/user/0/org.agentos.assistant/files/composer-attachments/9f.pdf";
  TakuChatMemory.starting("turn/start",new JSONObject().put("threadId",th).put("input",new JSONArray().put(new JSONObject().put("type","text").put("text",file))));
  TakuChatMemory.event(ev("turn/started",new JSONObject().put("threadId",th).put("turn",new JSONObject().put("id","t15"))));
  TakuChatMemory.starting("turn/start",new JSONObject().put("threadId",th).put("turnTrigger","workspace_interaction").put("input",new JSONArray().put(new JSONObject().put("type","text").put("text","Resume the original task. First call observe_background to look at the current screen."))));
  TakuChatMemory.event(ev("turn/started",new JSONObject().put("threadId",th).put("turn",new JSONObject().put("id","t16"))));
  settle();
  check(MemoryBridge.calls.isEmpty(),"nor a file attachment's note, nor a turn the Broker starts for a screen interaction or hand-back");
  TakuChatMemory.starting("turn/start",new JSONObject().put("threadId",th).put("input",input));
  now[0]+=TakuChatMemory.STALE_MS+1;
  TakuChatMemory.event(ev("turn/started",new JSONObject().put("threadId",th).put("turn",new JSONObject().put("id","t20"))));
  settle();
  check(MemoryBridge.calls.isEmpty(),"a message whose request never started a turn is not attached to a later turn");
  for(int i=0;i<70;i++){TakuChatMemory.starting("turn/start",new JSONObject().put("threadId",th).put("input",input));TakuChatMemory.event(ev("turn/started",new JSONObject().put("threadId",th).put("turn",new JSONObject().put("id","open"+i))));}
  for(int i:new int[]{0,69}){TakuChatMemory.event(ev("item/completed",new JSONObject().put("threadId",th).put("turnId","open"+i).put("item",new JSONObject().put("type","agentMessage").put("text","Reply number "+i))));TakuChatMemory.event(ev("turn/completed",new JSONObject().put("threadId",th).put("turn",new JSONObject().put("id","open"+i).put("status","completed"))));}
  settle();
  check(MemoryBridge.calls.size()==71&&MemoryBridge.calls.get(70).getJSONObject("params").getString("text").equals("Reply number 69"),"turns that never complete are forgotten after 64 open turns, newest kept");
  MemoryBridge.calls.clear();MemoryBridge.answer=new JSONObject().put("stored",false).put("reason","off");
  TakuChatMemory.starting("turn/start",new JSONObject().put("threadId",th).put("input",input));
  TakuChatMemory.event(ev("turn/started",new JSONObject().put("threadId",th).put("turn",new JSONObject().put("id","t30"))));
  settle();
  TakuChatMemory.event(ev("item/completed",new JSONObject().put("threadId",th).put("turnId","t30").put("item",new JSONObject().put("type","agentMessage").put("text","Reply while off"))));
  TakuChatMemory.event(ev("turn/completed",new JSONObject().put("threadId",th).put("turn",new JSONObject().put("id","t30").put("status","completed"))));
  TakuChatMemory.starting("turn/start",new JSONObject().put("threadId",th).put("input",input));
  TakuChatMemory.event(ev("turn/started",new JSONObject().put("threadId",th).put("turn",new JSONObject().put("id","t31"))));
  settle();
  check(MemoryBridge.calls.size()==1,"after memory answers off, neither that turn's reply nor the next minute's turns are sent");
  now[0]+=TakuChatMemory.OFF_MS+1;MemoryBridge.answer=new JSONObject();
  TakuChatMemory.starting("turn/start",new JSONObject().put("threadId",th).put("input",input));
  TakuChatMemory.event(ev("turn/started",new JSONObject().put("threadId",th).put("turn",new JSONObject().put("id","t32"))));
  settle();
  check(MemoryBridge.calls.size()==2,"a minute later turns are sent again");
  System.out.println("TakuChatMemoryCheck: "+n+" checks passed");
 }
}
