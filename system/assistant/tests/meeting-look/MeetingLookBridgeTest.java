package org.agentos.lab;
import java.nio.file.*;import java.io.*;import java.util.*;import java.util.concurrent.*;import org.json.*;
public final class MeetingLookBridgeTest {
 static int checks;static void check(boolean yes,String why){checks++;if(!yes)throw new AssertionError(why);}
 static NativeBridge.Call call(String thread)throws Exception{return new NativeBridge.Call("turn/start",new JSONObject().put("threadId",thread));}
 public static void main(String[] args)throws Exception {
  AgentViews.ROOT=Path.of(args[0]).toFile();AgentViews.ROOT.mkdirs();String own="3fbf80ea-2401-478d-98ad-663e11185943",other="aaaaaaaa-2401-478d-98ad-663e11185943";
  NativeBridge.Call first=call(own),second=call(other);MeetingLookBridge.bind(first,"first");MeetingLookBridge.bind(second,"second");
  check(MeetingLookBridge.requestId(first).equals("first"),"metadata belongs to exact call");check(MeetingLookBridge.requestId(first).isEmpty(),"binding consumed once");check(MeetingLookBridge.requestId(second).equals("second"),"another call binding retained");
  NativeBridge.calls.put(1,first);NativeBridge.calls.put(2,second);NativeBridge.inbox.add(first);NativeBridge.inbox.add(second);NativeBridge.state.put(own,new JSONObject());NativeBridge.state.put(other,new JSONObject());NativeBridge.phonePermissions.put(own,"readOnly");NativeBridge.phonePermissions.put(other,"full");
  MeetingLookBridge.forget(own);check(NativeBridge.calls.size()==2,"unowned cleanup cannot touch calls");check(!first.result.isDone(),"unowned cleanup cannot settle a call");
  MeetingLookRecommendations.owned.add(own);CodexAppServer.shared=new CodexAppServer();MeetingLookBridge.forget(own);
  check(first.result.isCompletedExceptionally()&&!second.result.isDone(),"private call cancelled without changing unrelated call");check(NativeBridge.calls.size()==1&&NativeBridge.calls.get(2)==second,"unrelated transport entry retained");check(!NativeBridge.inbox.contains(first)&&NativeBridge.inbox.contains(second),"only exact queued work removed");check(MeetingLookBridge.retiredResponse(1)&&!MeetingLookBridge.retiredResponse(2),"late replies only retired for exact removed call");check(!NativeBridge.state.containsKey(own)&&NativeBridge.state.containsKey(other),"unrelated state retained");check(!NativeBridge.phonePermissions.containsKey(own)&&NativeBridge.phonePermissions.get(other).equals("full"),"unrelated permissions retained");check(NativeBridge.admissions.forgot.equals(List.of(own)),"only private admissions cleared");check(NativeBridge.inbox.stream().anyMatch(c->c.method.equals("taku/meetingLookForget")&&c.params.optString("threadId").equals(own)),"pump owns final model-map cleanup");
  File projection=new File(AgentViews.ROOT,own+".json");Files.writeString(projection.toPath(),"private empty projection");AgentViews.data.put(own,new JSONObject().put("turns",new JSONArray()));MeetingLookBridge.forgetProjection(own);check(!projection.exists()&&!AgentViews.data.containsKey(own),"empty exact private projection removed");
  Files.writeString(projection.toPath(),"retained");AgentViews.data.put(own,new JSONObject().put("turns",new JSONArray().put(new JSONObject().put("id","real-turn"))));try{MeetingLookBridge.forgetProjection(own);throw new AssertionError("nonempty projection removed");}catch(IOException expected){check(projection.exists()&&AgentViews.data.containsKey(own),"nonempty projection preserved");}
  try{MeetingLookBridge.forgetProjection(other);throw new AssertionError("unowned projection removed");}catch(IOException expected){checks++;}
  MeetingLookBridge.bind(second,"remaining");MeetingLookBridge.closed();check(!MeetingLookBridge.retiredResponse(1)&&MeetingLookBridge.requestId(second).isEmpty(),"runtime close clears only helper tombstones and bindings");
  System.out.println("MeetingLookBridgeTest: "+checks+" exact ownership, late reply, projection and cleanup checks passed");
 }
}
final class NativeBridge {
 static final class Call {final String method;final JSONObject params;final CompletableFuture<JSONObject> result=new CompletableFuture<>();Call(String m,JSONObject p){method=m;params=p;}}
 static final Map<Integer,Call> calls=new ConcurrentHashMap<>();static final BlockingQueue<Call> inbox=new LinkedBlockingQueue<>();static final Map<String,JSONObject> state=new HashMap<>();static final Map<String,Object> audio=new HashMap<>();static final Map<String,String> phonePermissions=new HashMap<>();static final Admissions admissions=new Admissions();static boolean enqueue(Call call){return inbox.offer(call);}
 static final class Admissions {final List<String> forgot=new ArrayList<>();void forgetMeetingLook(String id){forgot.add(id);}}
}
final class MeetingLookRecommendations {static final Set<String> owned=new HashSet<>();static boolean owns(String id){return owned.contains(id);}}
final class AgentViews {static File ROOT;static final Map<String,JSONObject> data=new HashMap<>();static JSONObject snapshot(String id){return data.get(id);}static void remove(String id){data.remove(id);}}
final class CodexAppServer {static CodexAppServer shared;}
