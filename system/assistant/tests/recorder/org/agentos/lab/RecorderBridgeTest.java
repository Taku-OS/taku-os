package org.agentos.lab;

import java.io.IOException;
import java.util.Arrays;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

public final class RecorderBridgeTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Work { void run() throws Exception; }
    private static void fails(String code, Work work) throws Exception {
        try { work.run(); throw new AssertionError("Expected " + code); }
        catch (IOException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    private static JSONObject args(String action) { return new JSONObject().put("action",action); }
    private static JSONObject row() { return new JSONObject().put("id",42).put("title","Voice memo").put("displayName","Voice memo.m4a")
            .put("relativePath","Recordings/Sound records/").put("durationMs",1234).put("sizeBytes",5678); }
    private static JSONObject status() { return new JSONObject().put("recording",true).put("activeSession",new JSONObject()
            .put("sessionId","session-1").put("title","Active memo").put("startedAtMs",100).put("elapsedMs",200).put("maxDurationSeconds",300)); }
    private static void response(JSONObject result) { MemoryBridge.result=new JSONObject().put("ok",true).put("result",result); }
    public static void main(String[] ignored) throws Exception {
        for (String action : new String[]{"status","list","get","start","stop","trash","restore","resolve_item","unknown",""}) {
            check(RecorderBridge.observation(args(action))==Set.of("status","list","get").contains(action),"Observation " + action);
            check(RecorderBridge.requiresApproval(args(action))==Set.of("start","trash").contains(action),"Mandatory approval " + action);
        }
        check(!RecorderBridge.observation(null)&&!RecorderBridge.requiresApproval(null),"Null classification");
        for (String alias : new String[]{"recorder","taku_phone.recorder","taku_phone/recorder","taku_phone__recorder"})
            check(OffDevicePolicy.contained(alias),"Contained " + alias);
        check(!OffDevicePolicy.contained("recorder_fake"),"No prefix trust");
        JSONObject schema=RecorderBridge.definition().getJSONObject("inputSchema"), fields=schema.getJSONObject("properties");
        check(!schema.getBoolean("additionalProperties")&&fields.getJSONObject("action").getJSONArray("enum").length()==11,"Public schema");
        check(fields.getJSONObject("maxDurationSeconds").getInt("default")==300&&fields.getJSONObject("maxDurationSeconds").getInt("maximum")==3600,"Bounded duration");
        response(new JSONObject().put("items",new JSONArray()));
        JSONObject list=args("list").put("query","memo").put("includeTrashed",true);
        RecorderBridge.control(list);
        check(list.has("action")&&Arrays.equals(Arrays.copyOf(MemoryBridge.command,9),new String[]{"/system/bin/content","call","--user","10",
                "--uri","content://org.agentos.assistant.recorder","--method","list","--arg"}),"Current user/native provider");
        check(new JSONObject(MemoryBridge.command[9]).getBoolean("includeTrashed"),"Trash filter preserved");
        MemoryBridge.command=null;
        JSONObject start=args("start").put("title","  Exact title😀  ");
        var approval=RecorderBridge.prepareApproval(start);
        check(MemoryBridge.command==null,"Approval does not open microphone");
        check(approval.arguments().getInt("maxDurationSeconds")==300&&!start.has("maxDurationSeconds"),"Freeze default without mutation");
        check(approval.arguments().getString("title").equals("  Exact title😀  "), "Freeze exact title");
        check(RecorderBridge.approvalReason(start).equals("Open the microphone and start a voice recording? A visible notification will remain active until stopped."),
                "Recording prompt explains microphone use and persistent notification");
        check(approval.details().length() == 3 && approval.details().getString(0).equals("Title: " + start.getString("title"))
                && approval.details().getString(1).equals("Maximum duration: 300 seconds")
                && approval.details().getString(2).startsWith("Target folder: Recordings/"),
                "Recording details show only the title, duration and folder");
        start.put("title","changed").put("maxDurationSeconds",3600);
        JSONObject startFrozen=approval.arguments();
        fails("RECORDER_CONFIRMATION_REQUIRED",()->RecorderBridge.control(startFrozen));
        JSONObject confirm=new JSONObject().put("key","card-1").put("threadId","t-1").put("turnId","turn-1").put("voucher","ui-voucher");
        RecorderBridge.control(startFrozen,confirm);
        check(new JSONObject(MemoryBridge.command[9]).getInt("maxDurationSeconds")==300
                &&new JSONObject(MemoryBridge.command[9]).getJSONObject("confirmation").getString("voucher").equals("ui-voucher"),"Execute frozen duration with UI confirmation");
        check(RecorderBridge.prepareApproval(args("start")).arguments().getString("title").startsWith("Recording_"),"Freeze automatic title");
        check(RecorderBridge.approvalDetails(args("start").put("title","bad\u202e\nname")).toString().contains("\\\\u202e"),"Escape card controls");
        for (String action : new String[]{"trash","restore"}) {
            response(row());
            JSONObject request=args(action).put("recordingId",42);
            approval=RecorderBridge.prepareApproval(request);
            check(MemoryBridge.command[7].equals("resolve_item"),"Resolve authoritative item");
            String details=approval.details().toString();
            for (String exact : new String[]{"Voice memo","Voice memo.m4a","Recordings/Sound records/","1234","5678"}) check(details.contains(exact),"Full metadata " + exact);
            request.put("recordingId",99);
            RecorderBridge.control(approval.arguments());
            check(new JSONObject(MemoryBridge.command[9]).getLong("recordingId")==42,"Frozen recording ID");
        }
        response(row().put("id",43));fails("RECORDER_PROVIDER_ERROR",()->RecorderBridge.prepareApproval(args("trash").put("recordingId",42)));
        response(row().put("displayName","x".repeat(2100)));fails("TOO_LARGE_TO_CONFIRM",()->RecorderBridge.prepareApproval(args("restore").put("recordingId",42)));
        response(status());approval=RecorderBridge.prepareApproval(args("stop"));
        check(MemoryBridge.command[7].equals("status")&&approval.arguments().getString("sessionId").equals("session-1")
                &&approval.details().toString().contains("Active memo"),"Stop pins current session and metadata");
        fails("RECORDING_SESSION_MISMATCH",()->RecorderBridge.prepareApproval(args("stop").put("sessionId","other")));
        response(new JSONObject().put("recording",false).put("activeSession",JSONObject.NULL));fails("NO_ACTIVE_RECORDING",()->RecorderBridge.prepareApproval(args("stop")));
        JSONObject pending=status().getJSONObject("activeSession").put("phase","PENDING_SAVE");
        response(new JSONObject().put("recording",false).put("pendingSave",pending));
        fails("RECORDER_SAVE_PENDING",()->RecorderBridge.prepareApproval(args("stop")));
        check(RecorderBridge.prepareApproval(args("stop").put("sessionId","session-1")).details().toString().contains("Retry"),
                "Ask mode retries only the named pending recording without opening the mic");
        check(RecorderBridge.observation(args("playback_status")),"Playback status is read-only");
        for(String action:new String[]{"play","pause","stop_playback"}) check(!RecorderBridge.observation(args(action)) && !RecorderBridge.requiresApproval(args(action)),"Playback uses ordinary write policy");
        response(new JSONObject().put("state","playing").put("recordingId",42).put("positionMs",100));
        check(RecorderBridge.prepareApproval(args("pause")).details().toString().contains("Pause"),"Pause approval");
        check(RecorderBridge.prepareApproval(args("stop_playback")).details().toString().contains("Stop"),"Stop playback approval");
        response(new JSONObject().put("state","preparing").put("recordingId",42));
        check(RecorderBridge.prepareApproval(args("stop_playback")).details().toString().contains("Stop"),"Stop while preparing");
        response(new JSONObject().put("state","playing").put("recordingId",42));
        JSONObject playing = RecorderBridge.control(args("play").put("recordingId",42));
        check(playing.getString("state").equals("playing") && MemoryBridge.plays == 1
                && MemoryBridge.command[7].equals("operation/status")
                && new JSONObject(MemoryBridge.command[9]).getString("operationId").equals("play-1"),
                "Play submits once and waits for the same ticket");
        response(new JSONObject().put("state","idle"));fails("NO_ACTIVE_PLAYBACK",()->RecorderBridge.prepareApproval(args("play")));
        for(Object pos:new Object[]{-1,1.5,"12",JSONObject.NULL}) fails("INVALID_POSITION",()->RecorderBridge.control(args("play").put("recordingId",42).put("positionMs",pos)));
        for (String code : new String[]{"MICROPHONE_PERMISSION_DENIED","RECORDING_ALREADY_ACTIVE","RECORDING_NOT_FOUND","RECORDER_UPDATE_NOT_VERIFIED","RECORDER_CONFIRMATION_REQUIRED"}) {
            MemoryBridge.result=new JSONObject().put("ok",false).put("code",code);
            fails(code,()->RecorderBridge.control(args("start").put("title","Memo").put("maxDurationSeconds",60),confirm));
        }
        MemoryBridge.result=null;fails("RECORDER_SOURCE_UNAVAILABLE",()->RecorderBridge.control(args("status")));
        MemoryBridge.command=null;
        for (Object id : new Object[]{0,-1,1.5,"42",JSONObject.NULL}) fails("INVALID_RECORDING_ID",()->RecorderBridge.control(args("get").put("recordingId",id)));
        for (Object seconds : new Object[]{0,3601,1.5,"300",JSONObject.NULL}) fails("INVALID_MAX_DURATION",()->RecorderBridge.control(args("start").put("maxDurationSeconds",seconds)));
        for (Object limit : new Object[]{0,51,1.5,"20"}) fails("INVALID_LIMIT",()->RecorderBridge.control(args("list").put("limit",limit)));
        fails("INVALID_OFFSET",()->RecorderBridge.control(args("list").put("offset",Long.MAX_VALUE)));
        fails("INVALID_TITLE",()->RecorderBridge.control(args("start").put("title","x".repeat(101))));
        fails("INVALID_TITLE",()->RecorderBridge.control(args("start").put("title",new JSONObject())));
        fails("INVALID_SESSION_ID",()->RecorderBridge.control(args("stop").put("sessionId","")));
        fails("INVALID_ARGUMENT",()->RecorderBridge.control(args("list").put("includeTrashed","true")));
        fails("INVALID_ARGUMENT",()->RecorderBridge.control(args("start").put("approved",true)));
        fails("INVALID_ARGUMENT",()->RecorderBridge.control(args("start").put("path","Music/")));
        fails("RECORDER_ACTION_UNSUPPORTED",()->RecorderBridge.control(args("resolve_item")));
        fails("RECORDER_ACTION_UNSUPPORTED",()->RecorderBridge.control(null));
        fails("RECORDER_ACTION_UNSUPPORTED",()->RecorderBridge.prepareApproval(args("status")));
        check(MemoryBridge.command==null,"Invalid input never reaches provider");
        System.out.println("RecorderBridgeTest: " + checks + " checks passed");
    }
}
final class MemoryBridge {
    static String[] command; static JSONObject result;
    static String command(String... args) { command=args;return "reply"; }
    static int plays;
    static JSONObject contentResult(String output) {
        if ("play".equals(command[7])) {
            if (++plays != 1) throw new AssertionError("Duplicate play request");
            return new JSONObject().put("ok", true).put("result",
                    new JSONObject().put("pending", true).put("operationId", "play-1"));
        }
        return result;
    }
}
final class PhoneAppCatalog { static int currentUser() { return 10; } }
final class PhoneNativeTools { static JSONObject string(int max) { return new JSONObject().put("type","string").put("maxLength",max); } }
final class NativeBridge {
    static boolean matchesTool(String tool,String name) { return tool.equals(name)||tool.equals("taku_phone."+name)||tool.equals("taku_phone/"+name)||tool.equals("taku_phone__"+name); }
}
