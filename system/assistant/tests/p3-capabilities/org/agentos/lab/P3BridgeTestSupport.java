package org.agentos.lab;

import java.io.IOException;
import java.util.Arrays;
import org.json.JSONObject;

final class P3BridgeTestSupport {
    static int checks;
    interface Action { void run() throws Exception; }
    static void check(boolean ok,String message){checks++;if(!ok)throw new AssertionError(message);}
    static void fail(String code,Action action)throws Exception{int before=MemoryBridge.calls;try{action.run();throw new AssertionError("Expected "+code);}catch(IOException|IllegalArgumentException e){check(e.getMessage().equals(code),e.toString());}check(before==MemoryBridge.calls,"Validation before provider call");}
    static void reply(JSONObject result)throws Exception{MemoryBridge.result=new JSONObject().put("ok",true).put("result",result);}
    static void route(String family,String action){check(Arrays.equals(Arrays.copyOf(MemoryBridge.command,9),new String[]{"/system/bin/content","call","--user","10","--uri","content://org.agentos.assistant."+family,"--method",action,"--arg"}),"Current-user provider route");}
}
final class MemoryBridge {
    static String[] command;static JSONObject result;static int calls;
    static String command(String...args){command=args;calls++;return "reply";}
    static JSONObject contentResult(String output){return result;}
}
final class PhoneAppCatalog { static int currentUser(){return 10;} }
final class NativeBridge {
    static boolean matchesTool(String tool,String name){return tool.equals(name)||tool.equals("taku_phone."+name)||tool.equals("taku_phone/"+name)||tool.equals("taku_phone__"+name);}
}
