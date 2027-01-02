package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

public final class QuickActionsBridgeTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Work { void run() throws Exception; }
    private static void fails(String code, Work work) throws Exception {
        try { work.run(); throw new AssertionError("Expected " + code); }
        catch (IOException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    static JSONObject args(String action) { return new JSONObject().put("action", action); }
    public static void main(String[] ignored) throws Exception {
        JSONObject schema=QuickActionsBridge.definition().getJSONObject("inputSchema"), fields=schema.getJSONObject("properties");
        check(!schema.getBoolean("additionalProperties") && schema.getJSONArray("required").getString(0).equals("action"), "Closed schema with required action");
        for(String key:new String[]{"confirmation","imageSha256","stagedName","width","displayName"}) check(!fields.has(key),"Internal field hidden: "+key);
        check(fields.getJSONObject("maxDurationSeconds").getInt("maximum")==180,"Android recording time limit");
        for(String alias:new String[]{"quick_actions","taku_phone.quick_actions","taku_phone/quick_actions","taku_phone__quick_actions"}) check(OffDevicePolicy.contained(alias),"Contained alias");
        for(String action:new String[]{"screenshot","screen_record_start","screen_record_stop","screen_record_status","clipboard_get","clipboard_set","clipboard_clear","wallpaper_get","wallpaper_set","bad"}) {
            check(QuickActionsBridge.observation(args(action))==Set.of("screen_record_status","clipboard_get","wallpaper_get").contains(action),"Observation "+action);
            check(QuickActionsBridge.requiresApproval(args(action))==Set.of("screen_record_start","wallpaper_set").contains(action),"Approval "+action);
            check(QuickActionsBridge.requiresVoucher(args(action))==QuickActionsBridge.requiresApproval(args(action)),"Voucher "+action);
        }
        QuickActionsBridge.control(args("clipboard_get"));
        check(Arrays.equals(Arrays.copyOf(MemoryBridge.last,9),new String[]{"/system/bin/content","call","--user","10","--uri","content://org.agentos.assistant.quick-actions","--method","clipboard_get","--arg"}),"Exact current-user provider");
        JSONObject raw=args("screen_record_start"), frozen=QuickActionsBridge.prepareApproval(raw).arguments();
        check(!raw.has("title")&&frozen.getString("title").startsWith("ScreenRecording_")&&frozen.getInt("maxDurationSeconds")==30,"Freeze defaults without changing input");
        check(!QuickActionsBridge.prepareApproval(raw).details().toString().contains(QuickActionsBridge.approvalReason(raw)), "Show the recording prompt only once");
        check(QuickActionsBridge.prepareApproval(args("screen_record_start").put("title","../ Hello / World")).arguments().getString("title").equals("Hello World"),"Sanitize before approval binding");
        fails("QUICK_ACTIONS_CONFIRMATION_REQUIRED",()->QuickActionsBridge.control(frozen));
        check(!frozen.getBoolean("withAudio")&&frozen.getString("relativePath").equals("Movies/ScreenRecordings/"),"Silent destination frozen");
        PhoneAppCatalog.user=11;
        fails("ANDROID_USER_CHANGED",()->QuickActionsBridge.control(frozen,new JSONObject().put("voucher","real")));
        PhoneAppCatalog.user=10;
        QuickActionsBridge.control(frozen,new JSONObject().put("voucher","real"));
        check(new JSONObject(MemoryBridge.last[9]).getJSONObject("confirmation").getString("voucher").equals("real"),"Out-of-band voucher");
        check(QuickActionsBridge.control(args("screen_record_status")).getBoolean("recording")
                && MemoryBridge.last[7].equals("operation/status"), "Tool polls asynchronous recording status");
        var stop=QuickActionsBridge.prepareApproval(args("screen_record_stop"));
        check(stop.arguments().getString("sessionId").equals("session-1")&&stop.arguments().getString("title").equals("Exact screen")&&stop.details().toString().contains("Exact screen"),"Freeze exact stop session and title");
        fails("RECORDING_SESSION_MISMATCH",()->QuickActionsBridge.prepareApproval(args("screen_record_stop").put("sessionId","wrong")));
        MemoryBridge.active=false;fails("NO_ACTIVE_RECORDING",()->QuickActionsBridge.prepareApproval(args("screen_record_stop")));MemoryBridge.active=true;
        var wallpaper=QuickActionsBridge.prepareApproval(args("wallpaper_set").put("mediaId",42));
        check(wallpaper.arguments().getString("imageSha256").equals("a".repeat(64))&&wallpaper.arguments().getString("target").equals("both"),"Freeze exact image digest and default target");
        check(wallpaper.details().toString().contains("Image.png")&&wallpaper.details().toString().contains("128"),"Real image details");
        check(wallpaper.details().length()<=8&&wallpaper.details().toString().contains("external_primary")
                &&wallpaper.details().toString().contains("77")&&wallpaper.arguments().getString("mimeType").equals("image/png"),"Revision fits one approval card");
        fails("QUICK_ACTIONS_CONFIRMATION_REQUIRED",()->QuickActionsBridge.control(wallpaper.arguments()));
        QuickActionsBridge.control(wallpaper.arguments(),new JSONObject().put("voucher","real"));
        for(JSONObject clip:new JSONObject[]{args("clipboard_set").put("text","OTP 123456"),args("clipboard_set").put("text","hidden").put("sensitive",true),args("clipboard_set").put("text","safe").put("label","password=hunter2")}) {
            String details=QuickActionsBridge.prepareApproval(clip).details().toString();
            check(details.contains("[redacted]")&&!details.contains(clip.getString("text"))&&!details.contains("hunter2"),"No credential preview or label");
        }
        var clip=QuickActionsBridge.prepareApproval(args("clipboard_set").put("text","hi\nthere"));
        check(clip.details().toString().contains("\\\\u000a")&&!clip.arguments().getString("text").equals("hi there"),"Escape display but preserve exact write");
        check(QuickActionsBridge.prepareApproval(args("clipboard_set").put("text","x".repeat(16384))).details().toString().length()<1000,"Bounded approval preview");
        for(String key:new String[]{"confirmation","imageSha256","displayName","width","approved"}) fails("INVALID_ARGUMENT",()->QuickActionsBridge.prepareApproval(args("wallpaper_set").put("mediaId",42).put(key,true)));
        fails("INVALID_MAX_DURATION",()->QuickActionsBridge.control(args("screen_record_start").put("maxDurationSeconds",181)));
        MemoryBridge.error="MEDIA_CHANGED";fails("MEDIA_CHANGED",()->QuickActionsBridge.control(args("wallpaper_get")));MemoryBridge.error="";
        MemoryBridge.missing=true;fails("QUICK_ACTIONS_SOURCE_UNAVAILABLE",()->QuickActionsBridge.control(args("clipboard_get")));MemoryBridge.missing=false;
        MemoryBridge.pending=true;
        check(QuickActionsBridge.control(args("screenshot")).getBoolean("captured")&&MemoryBridge.submits==1&&MemoryBridge.polls==1,"Poll without resubmission");
        MemoryBridge.failPoll=true;
        fails("Memory service timed out",()->QuickActionsBridge.control(args("screenshot")));
        check(MemoryBridge.submits==2&&MemoryBridge.cancels==1,"Lost poll triggers cancellation, never a retry");
        System.out.println("QuickActionsBridgeTest: "+checks+" checks passed");
    }
}
final class MemoryBridge {
    static String[] last; static String error=""; static boolean missing,active=true;
    static int submits,polls,cancels;
    static boolean pending,failPoll;
    static String command(String... args) throws IOException {
        last=args;if(missing)return "";
        if(!error.isEmpty())return new JSONObject().put("ok",false).put("code",error).toString();
        JSONObject result=new JSONObject(), input=new JSONObject(args[9]);
        if(pending) {
            if(args[7].equals("screenshot")){submits++;result.put("pending",true).put("operationId","capture-1");}
            else if(!input.getString("operationId").equals("capture-1"))throw new AssertionError("Wrong ticket");
            else if(args[7].equals("operation/status")){polls++;if(failPoll)throw new IOException("Memory service timed out");result.put("captured",true);}
            else if(args[7].equals("operation/cancel"))cancels++;
        }
        if(args[7].equals("screen_record_status"))result.put("pending",true).put("operationId","status-1");
        if(args[7].equals("operation/status") && "status-1".equals(input.optString("operationId")))result.put("recording",active).put("activeSession",new JSONObject().put("sessionId","session-1").put("title","Exact screen").put("startedAtMs",1).put("elapsedMs",10).put("maxDurationSeconds",30));
        if(args[7].equals("resolve_action"))result.put("mediaId",input.getLong("mediaId")).put("target",input.getString("target")).put("displayName","Image.png").put("width",128).put("height",256).put("imageSha256","a".repeat(64)).put("mimeType","image/png").put("volumeName","external_primary").put("generationModified",77).put("relativePath","Pictures/");
        return new JSONObject().put("ok",true).put("result",result).toString();
    }
    static JSONObject contentResult(String raw) { return raw.isEmpty()?null:new JSONObject(raw); }
}
final class PhoneAppCatalog { static int user=10; static int currentUser() { return user; } }
final class PhoneNativeTools { static JSONObject string(int max) { return new JSONObject().put("type","string").put("maxLength",max); } }
final class TaskBroker { static final File ROOT=new File(System.getProperty("java.io.tmpdir")); }
final class NativeBridge { static boolean matchesTool(String tool,String name){return tool.equals(name)||tool.endsWith("."+name)||tool.endsWith("/"+name)||tool.endsWith("__"+name);} }
