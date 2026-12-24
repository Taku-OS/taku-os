package org.agentos.lab;

import java.io.IOException;
import java.util.Arrays;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

public final class MediaBridgeTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Work { void run() throws Exception; }
    private static void fails(String code, Work work) throws Exception {
        try { work.run(); throw new AssertionError("Expected " + code); }
        catch (IOException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    private static JSONObject args(String action) { return new JSONObject().put("action", action); }
    private static JSONObject track() { return new JSONObject().put("id",42).put("title","Local Song").put("artist","Artist")
            .put("album","Album").put("durationMs",123456).put("playerPackage","org.lineageos.twelve"); }
    private static JSONObject current() { return new JSONObject().put("activeSession",new JSONObject().put("packageName","org.player")
            .put("appName","Player").put("title","Current Song").put("artist","Artist").put("album","Album")
            .put("durationMs",90000).put("positionMs",1000).put("stateName","playing")); }
    private static void response(JSONObject result) { MemoryBridge.result=new JSONObject().put("ok",true).put("result",result); }
    public static void main(String[] ignored) throws Exception {
        for(String action:new String[]{"tracks","albums","artists","now_playing","play","pause","next","previous","stop","play_track","resolve_track","unknown",""}) {
            check(MediaBridge.observation(args(action))==Set.of("tracks","albums","artists","now_playing").contains(action),"Read classification " + action);
            check(!MediaBridge.requiresApproval(args(action)),"No mandatory full-mode approval " + action);
        }
        check(!MediaBridge.observation(null) && !MediaBridge.requiresApproval(null),"Null classification");
        for(String tool:new String[]{"media","taku_phone.media","taku_phone/media","taku_phone__media"})check(OffDevicePolicy.contained(tool),"Contained " + tool);
        check(!OffDevicePolicy.contained("media_fake"),"No prefix trust");
        JSONObject definition=MediaBridge.definition(),schema=definition.getJSONObject("inputSchema"),fields=schema.getJSONObject("properties");
        check(definition.getString("name").equals("media") && !schema.getBoolean("additionalProperties"),"Tool schema");
        check(fields.getJSONObject("action").getJSONArray("enum").length()==10 && !fields.has("confirmation"),"Internal helper/approval credentials not exposed");
        check(fields.getJSONObject("musicOnly").getBoolean("default") && fields.getJSONObject("limit").getInt("default")==20
                && fields.getJSONObject("limit").getInt("maximum")==50 && fields.getJSONObject("offset").getInt("default")==0,"Library defaults");
        response(new JSONObject().put("items",new JSONArray()));
        JSONObject read=args("tracks").put("query","Alice").put("musicOnly",false).put("albumId",5).put("limit",20);
        MediaBridge.control(read);
        check(read.has("action") && Arrays.equals(Arrays.copyOf(MemoryBridge.command,9),new String[]{"/system/bin/content","call","--user","10",
                "--uri","content://org.agentos.assistant.media","--method","tracks","--arg"}),"Current user/native provider");
        check(!new JSONObject(MemoryBridge.command[9]).has("action") && !new JSONObject(MemoryBridge.command[9]).getBoolean("musicOnly"),"Method separated and filters preserved");
        response(track());
        JSONObject request=args("play_track").put("trackId",42);
        var approval=MediaBridge.prepareApproval(request);
        check(MemoryBridge.command[7].equals("resolve_track"),"Resolves exact track before approval");
        String details=approval.details().toString();
        check(details.contains("Local Song") && details.contains("Artist") && details.contains("Album")
                && details.contains("123456") && details.contains("org.lineageos.twelve"),"Exact track/player metadata");
        check(approval.arguments().getString("packageName").equals("org.lineageos.twelve") && !request.has("packageName"),"Pins player without mutating input");
        request.put("trackId",99);
        MediaBridge.control(approval.arguments());
        check(MemoryBridge.command[7].equals("play_track") && new JSONObject(MemoryBridge.command[9]).getLong("trackId")==42,"Executes approved track");
        for(String action:new String[]{"play","pause","next","previous","stop"}) {
            response(current());
            var prepared=MediaBridge.prepareApproval(args(action));
            check(MemoryBridge.command[7].equals("now_playing") && prepared.details().toString().contains("Current Song")
                    && prepared.details().toString().contains(action) && prepared.details().toString().contains("playing"),"Transport metadata " + action);
            check(prepared.arguments().getString("packageName").equals("org.player"),"Pins active player " + action);
            MediaBridge.control(prepared.arguments());
            check(MemoryBridge.command[7].equals(action) && new JSONObject(MemoryBridge.command[9]).getString("packageName").equals("org.player"),"Transport route " + action);
        }
        response(current().put("activeSession",JSONObject.NULL));
        fails("MEDIA_NO_ACTIVE_SESSION",()->MediaBridge.approvalDetails(args("pause")));
        response(track().put("id",43));
        fails("MEDIA_PROVIDER_ERROR",()->MediaBridge.prepareApproval(args("play_track").put("trackId",42)));
        response(track());
        fails("MEDIA_PROVIDER_ERROR",()->MediaBridge.prepareApproval(args("play_track").put("trackId",42).put("packageName","wrong.player")));
        response(track().put("title","x".repeat(2001)));
        fails("TOO_LARGE_TO_CONFIRM",()->MediaBridge.prepareApproval(args("play_track").put("trackId",42)));
        response(track().put("title","Song\u202e\nTitle"));
        check(MediaBridge.approvalDetails(args("play_track").put("trackId",42)).getString(1).equals("Track: Song  Title"),"Card sanitizes control/format characters");
        for(String code:new String[]{"MEDIA_TRACK_NOT_FOUND","MEDIA_PLAYER_UNAVAILABLE","MEDIA_SESSION_ACCESS_DENIED","MEDIA_NO_ACTIVE_SESSION","MEDIA_PERMISSION_DENIED"}) {
            MemoryBridge.result=new JSONObject().put("ok",false).put("code",code);
            fails(code,()->MediaBridge.control(args("play_track").put("trackId",42)));
            fails(code,()->MediaBridge.prepareApproval(args("play_track").put("trackId",42)));
        }
        MemoryBridge.result=null;fails("MEDIA_PROVIDER_UNAVAILABLE",()->MediaBridge.control(args("now_playing")));
        MemoryBridge.command=null;
        for(Object id:new Object[]{0,-1,1.5,"42",JSONObject.NULL})fails("INVALID_TRACK_ID",()->MediaBridge.control(args("play_track").put("trackId",id)));
        fails("INVALID_TRACK_ID",()->MediaBridge.control(args("play_track")));
        for(Object limit:new Object[]{0,51,1.5,"20"})fails("INVALID_LIMIT",()->MediaBridge.control(args("tracks").put("limit",limit)));
        for(Object offset:new Object[]{-1,Long.MAX_VALUE,0.5})fails("INVALID_OFFSET",()->MediaBridge.control(args("artists").put("offset",offset)));
        fails("INVALID_ARGUMENT",()->MediaBridge.control(args("tracks").put("musicOnly","true")));
        fails("INVALID_ARGUMENT",()->MediaBridge.control(args("tracks").put("albumId",-1)));
        fails("INVALID_ARGUMENT",()->MediaBridge.control(args("pause").put("packageName",new JSONObject())));
        fails("INVALID_ARGUMENT",()->MediaBridge.control(args("pause").put("packageName","org\0player")));
        fails("INVALID_ARGUMENT",()->MediaBridge.control(args("play_track").put("trackId",42).put("uri","https://example.test/music")));
        fails("INVALID_ARGUMENT",()->MediaBridge.control(args("pause").put("approved",true)));
        fails("INVALID_ARGUMENT",()->MediaBridge.control(args("albums").put("sort","recent")));
        fails("INVALID_SORT",()->MediaBridge.control(args("tracks").put("sort","year")));
        fails("MEDIA_ACTION_UNSUPPORTED",()->MediaBridge.control(args("resolve_track")));
        fails("MEDIA_ACTION_UNSUPPORTED",()->MediaBridge.control(null));
        fails("MEDIA_ACTION_UNSUPPORTED",()->MediaBridge.approvalDetails(args("tracks")));
        check(MemoryBridge.command==null,"Invalid inputs rejected before provider call");
        System.out.println("MediaBridgeTest: " + checks + " checks passed");
    }
}
final class MemoryBridge {
    static String[] command; static JSONObject result;
    static String command(String... args) { command=args;return "reply"; }
    static JSONObject contentResult(String output) { return result; }
}
final class PhoneAppCatalog { static int currentUser() { return 10; } }
final class PhoneNativeTools { static JSONObject string(int max) { return new JSONObject().put("type","string").put("maxLength",max); } }
final class NativeBridge {
    static boolean matchesTool(String tool,String name) { return tool.equals(name)||tool.equals("taku_phone."+name)||tool.equals("taku_phone/"+name)||tool.equals("taku_phone__"+name); }
}
