package org.agentos.memory;

import android.app.Instrumentation;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import org.json.JSONObject;

/**
 * Real Binder calls from an ordinary untrusted UID on the isolated synthetic emulator:
 * verifies that global Memory configuration is always blocked for external apps and that
 * ordinary Memory grants never confer trusted access to invitation decisions.
 */
public final class OpenAccessQueryTests extends Instrumentation {
 int checks;boolean fixture,granted;
 @Override public void onCreate(Bundle b){super.onCreate(b);fixture=b!=null&&"synthetic-emulator".equals(b.getString("fixture"));granted=b!=null&&"granted".equals(b.getString("access"));start();}
 void check(boolean value,String message){checks++;if(!value)throw new AssertionError(message);}
 JSONObject call(String method,JSONObject parameters)throws Exception{
  Bundle result=getTargetContext().getContentResolver().call(Uri.parse("content://org.agentos.memory.open-access"),method,parameters.toString(),null);
  if(result==null)throw new AssertionError("missing provider result");return new JSONObject(result.getString("result"));
 }
 @Override public void onStart(){Bundle out=new Bundle();Throwable failure=null;try{
  check(fixture&&"ranchu".equals(android.os.Build.HARDWARE),"requires explicit isolated emulator fixture");
  check(android.os.Process.myUid()>=10000&&getTargetContext().checkSelfPermission("org.agentos.memory.ACCESS_MEMORY")!=PackageManager.PERMISSION_GRANTED,"must run without the signature permission");
  JSONObject cfg=call("configure",new JSONObject().put("queryEnabled",true));
  check(!cfg.getBoolean("ok")&&"PERMISSION_DENIED".equals(cfg.optString("code")),"ordinary app must never modify global Memory settings");
  JSONObject status=call("status",new JSONObject());
  check(status.getBoolean("ok")==granted,"verify ordinary memory.read against the expected test mode");
  for(String method:new String[]{"invitationStatus","invitationChanges","invitationCheck","invitationSource"}){
   JSONObject request=switch(method){
    case "invitationSource" -> new JSONObject().put("packageName","");
    case "invitationChanges" -> new JSONObject().put("after",0);
    case "invitationCheck" -> new JSONObject().put("decisionId","d-test").put("decisionRevision",1);
    default -> new JSONObject();
   };
   JSONObject result=call(method,request);
   check(!result.getBoolean("ok") && "PERMISSION_DENIED".equals(result.optString("code"))
           && !result.has("result"),method+" must stay trusted-only, granted="+granted);
  }
  if(!granted)for(String method:MemoryStore.QUERY_METHODS){
   JSONObject result=call(method,new JSONObject().put("id","missing-synthetic-id"));
   check(!result.getBoolean("ok")&&"PERMISSION_DENIED".equals(result.optString("code")),method+" must be denied to ungranted third-party app");
  }
 }catch(Throwable e){failure=e;}
 try{if(failure==null){out.putString("result",new JSONObject().put("passed",true).put("checks",checks).put("ordinaryUid",true).put("granted",granted).toString());finish(-1,out);}else{out.putString("failure",failure.toString());finish(0,out);}}catch(Exception impossible){throw new IllegalStateException(impossible);}
 }
}
