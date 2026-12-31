package org.agentos.lab;

import java.io.IOException;
import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONObject;

public final class PhotosBridgeTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Action { void run() throws Exception; }
    private static void fails(String code, Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (IOException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }

    public static void main(String[] args) throws Exception {
        String[] actions = {"list", "get", "albums", "favorite", "trash", "restore", "save", "create_album", "move"};
        String[] methods = {"media/list", "media/get", "albums/list", "media/favorite", "media/trash", "media/restore", "media/save", "albums/create", "media/move"};
        for (String action : new String[]{"list", "get", "albums", "favorite", "trash", "restore", "save", "unknown", ""}) {
            JSONObject input = new JSONObject().put("action", action);
            check(PhotosBridge.observation(input) == Arrays.asList("list", "get", "albums").contains(action), "Read classifier " + action);
            check(PhotosBridge.requiresApproval(input) == Arrays.asList("trash", "save").contains(action), "Mandatory approval " + action);
        }
        check(!PhotosBridge.observation(null) && !PhotosBridge.requiresApproval(null), "Null closed");
        for (String tool : new String[]{"photos", "taku_phone.photos", "taku_phone/photos", "taku_phone__photos"})
            check(OffDevicePolicy.contained(tool), "Contained exact alias " + tool);
        check(!OffDevicePolicy.contained("photos_fake"), "No prefix trust");
        JSONObject definition = PhotosBridge.definition(), schema = definition.getJSONObject("inputSchema"), fields = schema.getJSONObject("properties");
        check(definition.getString("name").equals("photos") && !schema.getBoolean("additionalProperties"), "Definition");
        check(fields.getJSONObject("action").getJSONArray("enum").length() == 9 && schema.getJSONArray("required").getString(0).equals("action"), "Actions schema");
        check(fields.getJSONObject("limit").getInt("maximum") == 100 && !fields.getJSONObject("includeTrashed").has("default"), "Action-specific bounds/defaults documented");
        MemoryBridge.result = new JSONObject().put("ok", true).put("result", new JSONObject());
        for (int i = 0; i < actions.length; i++) {
            JSONObject input = new JSONObject().put("action", actions[i]).put("mediaId", 42).put("query", "' $(never-run) ; 中文");
            PhotosBridge.control(input);
            check(input.has("action"), "Input preserved");
            check(Arrays.equals(Arrays.copyOf(MemoryBridge.command, 9), new String[]{"/system/bin/content", "call", "--user", "10", "--uri", "content://org.agentos.assistant.photos", "--method", methods[i], "--arg"}), "Exact current-user command " + actions[i]);
            JSONObject forwarded = new JSONObject(MemoryBridge.command[9]);
            check(!forwarded.has("action") && forwarded.getString("query").equals(input.getString("query")), "Single JSON argument; no shell interpolation");
        }
        JSONObject trash = new JSONObject().put("action", "trash").put("mediaId", 42).put("mediaType", "video");
        JSONObject media = new JSONObject().put("mediaId", 42).put("mediaType", "video").put("displayName", "Trip\n\u202e.mp4")
                .put("album", "Camera").put("relativePath", "DCIM/Camera/").put("revision", "revision-13").put("sizeBytes", 98765).put("mimeType", "video/mp4");
        MemoryBridge.result.put("result", media);
        String details = PhotosBridge.approvalDetails(trash).toString();
        check(details.contains("Trip") && details.contains("Camera") && details.contains("98765") && details.contains("video/mp4"), "Trash shows exact authoritative identity, size, type");
        check(!details.contains("\u202e") && details.contains("\\u202e"), "Bidi control escaped");
        JSONObject lookup = new JSONObject(MemoryBridge.command[9]);
        check(MemoryBridge.command[7].equals("media/get") && lookup.getString("mediaType").equals("video") && lookup.getBoolean("includeTrashed"), "Approval reads trash/type correctly");
        check(PhotosBridge.approvalReason(trash).contains("30 days"), "Trash retention explicit");
        JSONObject favorite = new JSONObject(trash.toString()).put("action", "favorite").put("favorite", false);
        check(PhotosBridge.approvalDetails(favorite).toString().contains("false") && !new JSONObject(MemoryBridge.command[9]).getBoolean("includeTrashed"), "Favorite approval shows desired flag, excludes trash");
        favorite.remove("favorite"); fails("INVALID_ARGUMENT", () -> PhotosBridge.approvalDetails(favorite));
        JSONObject save = new JSONObject().put("action", "save").put("sourcePath", "/data/local/agentos/work/new.png");
        check(PhotosBridge.approvalDetails(save).toString().contains("/data/local/agentos/work/new.png") && PhotosBridge.approvalDetails(save).toString().contains("Taku"), "Save source and default album");
        save.put("album", "旅行").put("displayName", "新照片.png");
        check(PhotosBridge.approvalDetails(save).toString().contains("旅行") && PhotosBridge.approvalDetails(save).toString().contains("新照片.png"), "Save exact destination");
        save.put("album", " 旅行 ");
        check(!PhotosBridge.approvalDetails(save).toString().contains(" 旅行 "), "Approval uses the normalized target album");
        save.put("sourcePath", "/data/local/agentos/work/" + "x".repeat(3900));
        check(PhotosBridge.approvalDetails(save).length() > 1 && PhotosBridge.approvalDetails(save).toString().contains("新照片.png"), "Long details split, never truncated");
        for (Object id : new Object[]{0, -1, 0.5, "42", JSONObject.NULL})
            fails("INVALID_MEDIA_ID", () -> PhotosBridge.approvalDetails(new JSONObject(trash.toString()).put("mediaId", id)));
        fails("PHOTO_INVALID_SOURCE", () -> PhotosBridge.approvalDetails(new JSONObject().put("action", "save")));
        fails("INVALID_ALBUM", () -> PhotosBridge.approvalDetails(new JSONObject(save.toString()).put("album", 1)));
        JSONObject move = new JSONObject().put("action", "move").put("mediaId", 42).put("album", " 旅行 ").put("expectedMedia", "forged");
        PhotosBridge.Approval moved = PhotosBridge.prepareApproval(move);
        check(moved.arguments().getString("root").equals("Movies") && moved.arguments().getString("mediaType").equals("video"), "Video default resolved from real item");
        check(moved.details().toString().contains("DCIM/Camera/") && moved.details().toString().contains("Movies/旅行/")
                && moved.details().toString().contains("Trip") && moved.details().toString().contains("98765"), "Move shows current and target details");
        check(moved.arguments().getString("expectedMedia").equals("revision-13") && move.getString("expectedMedia").equals("forged"), "Snapshot bound without input mutation");
        fails("INVALID_ALBUM_ROOT", () -> PhotosBridge.prepareApproval(new JSONObject(move.toString()).put("root", "Pictures")));
        media.put("mediaType", "image");
        fails("INVALID_ALBUM_ROOT", () -> PhotosBridge.prepareApproval(new JSONObject(move.toString()).put("root", "Movies")));
        check(PhotosBridge.prepareApproval(move).arguments().getString("root").equals("Pictures"), "Image default root");
        JSONObject create = new JSONObject().put("action", "create_album").put("album", "新相册");
        check(PhotosBridge.prepareApproval(create).details().toString().contains("Pictures/新相册/"), "Create details show exact directory");
        for (String invalid : new String[]{"", ".hidden", "..", "a/b", "a\\b", "a\u202eb", "a\nb", "x".repeat(65)})
            fails("INVALID_ALBUM", () -> PhotosBridge.prepareApproval(new JSONObject(create.toString()).put("album", invalid)));
        fails("INVALID_ALBUM_ROOT", () -> PhotosBridge.prepareApproval(new JSONObject(create.toString()).put("root", "Download")));
        MemoryBridge.result = new JSONObject().put("ok", false).put("code", "PHOTO_PERMISSION_DENIED");
        fails("PHOTO_PERMISSION_DENIED", () -> PhotosBridge.control(trash));
        fails("PHOTO_PERMISSION_DENIED", () -> PhotosBridge.approvalDetails(trash));
        MemoryBridge.result.put("code", "PHOTO_AMBIGUOUS_ID");
        fails("PHOTO_AMBIGUOUS_ID", () -> PhotosBridge.approvalDetails(trash));
        MemoryBridge.result = null;
        fails("PHOTO_SOURCE_UNAVAILABLE", () -> PhotosBridge.control(trash));
        fails("PHOTO_ACTION_UNSUPPORTED", () -> PhotosBridge.control(new JSONObject().put("action", "delete")));
        fails("PHOTO_ACTION_UNSUPPORTED", () -> PhotosBridge.control(null));
        System.out.println("PhotosBridgeTest: " + checks + " checks passed");
    }
}

final class MemoryBridge {
    static String[] command;
    static JSONObject result;
    static String command(String... args) { command = args; return "reply"; }
    static JSONObject contentResult(String output) { return result; }
}
final class PhoneAppCatalog { static int currentUser() { return 10; } }
final class PhoneNativeTools {
    static JSONObject string(int max) { return new JSONObject().put("type", "string").put("maxLength", max); }
}
final class NativeBridge {
    static boolean matchesTool(String tool, String name) {
        return tool.equals(name) || tool.equals("taku_phone." + name) || tool.equals("taku_phone/" + name) || tool.equals("taku_phone__" + name);
    }
}
