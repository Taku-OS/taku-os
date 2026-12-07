package org.agentos.lab;
import java.io.IOException;
import org.json.JSONObject;
public final class ForegroundRequestTest {
    private static int checks;
    static void accept(String op,String input)throws Exception{ForegroundRequest.validate(op,new JSONObject(input));checks++;}
    static void refuse(String op,String input)throws Exception{try{ForegroundRequest.validate(op,new JSONObject(input));throw new AssertionError(input);}catch(IOException|org.json.JSONException expected){checks++;}}
    public static void main(String[] args)throws Exception {
        accept("observe","{}");accept("start","{\"frameId\":\"actual\",\"explicit\":true}");
        accept("act","{\"frameId\":\"actual\",\"action\":\"tap\",\"effect\":\"navigate\",\"x\":1,\"y\":2}");
        accept("act","{\"frameId\":\"actual\",\"action\":\"type\",\"effect\":\"edit\",\"nodeId\":\"0.3.1\",\"text\":\"你好😀\"}");
        accept("act","{\"frameId\":\"actual\",\"action\":\"type\",\"effect\":\"edit\",\"nodeId\":\"0\",\"text\":\"\"}");
        accept("act","{\"frameId\":\"actual\",\"action\":\"home\",\"threadId\":\"t\",\"turnId\":\"v\"}");
        accept("status","{\"deniedPackages\":[],\"revision\":\"known\"}");
        for(String injected:new String[]{"callerUid","approved","readOnly","op","targetUid"})refuse("observe","{\""+injected+"\":true}");
        refuse("start","{\"frameId\":\"actual\",\"explicit\":\"true\"}");
        refuse("act","{\"frameId\":\"\",\"action\":\"home\"}");
        refuse("act","{\"frameId\":\"actual\",\"action\":\"tap\",\"effect\":\"navigate\",\"x\":1.5,\"y\":2}");
        refuse("act","{\"frameId\":\"actual\",\"action\":\"tap\",\"effect\":\"navigate\",\"x\":\"1\",\"y\":2}");
        refuse("act","{\"frameId\":\"actual\",\"action\":\"tap\",\"effect\":\"navigate\",\"x\":-1,\"y\":2}");
        refuse("act","{\"frameId\":\"actual\",\"action\":\"home\",\"text\":\"hidden action\"}");
        refuse("act","{\"frameId\":\"actual\",\"action\":\"inject\"}");
        refuse("act","{\"frameId\":\"actual\",\"action\":\"type\",\"effect\":\"edit\",\"nodeId\":\"arbitrary text\",\"text\":\"value\"}");
        refuse("observe","{\"threadId\":\"t\"}");refuse("audit","{\"limit\":1001}");
        refuse("status","{\"deniedPackages\":[]}");refuse("status","{\"recents\":1}");
        refuse("act","{\"frameId\":\"actual\",\"action\":\"tap\",\"x\":1,\"y\":2}");
        refuse("act","{\"frameId\":\"actual\",\"action\":\"tap\",\"effect\":\"approved\",\"x\":1,\"y\":2}");
        accept("act","{\"frameId\":\"actual\",\"action\":\"tap\",\"effect\":\"send\",\"confirmationDetails\":\"Send hello to Alice\",\"x\":1,\"y\":2}");
        System.out.println("Foreground shared wire validation checks: "+checks);
    }
}
