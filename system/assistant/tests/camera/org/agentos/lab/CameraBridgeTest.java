package org.agentos.lab;

import java.io.IOException;
import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONObject;

public final class CameraBridgeTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Work { void run() throws Exception; }
    private static void fails(String code, Work work) throws Exception {
        try { work.run(); throw new AssertionError("Expected " + code); }
        catch (IOException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    private static JSONObject args(String action) { return new JSONObject().put("action", action); }
    private static JSONObject camera(String id, String facing, boolean flash) {
        return new JSONObject().put("cameraId", id).put("facing", facing).put("flashAvailable", flash);
    }
    private static JSONObject status(JSONArray cameras) { return new JSONObject().put("cameraPermissionGranted", true).put("cameras", cameras); }
    private static void response(JSONObject result) { MemoryBridge.result = new JSONObject().put("ok", true).put("result", result); }
    public static void main(String[] ignored) throws Exception {
        for (String action : new String[]{"status", "torch", "capture_photo", "capture", "", "unknown"}) {
            check(CameraBridge.observation(args(action)) == action.equals("status"), "Observation " + action);
            check(CameraBridge.requiresApproval(args(action)) == action.equals("capture_photo"), "Mandatory capture approval " + action);
        }
        check(!CameraBridge.observation(null) && !CameraBridge.requiresApproval(null), "Null classification");
        for (String alias : new String[]{"camera", "taku_phone.camera", "taku_phone/camera", "taku_phone__camera"}) check(OffDevicePolicy.contained(alias), "Contained " + alias);
        check(!OffDevicePolicy.contained("camera_fake"), "No prefix trust");
        JSONObject schema = CameraBridge.definition().getJSONObject("inputSchema"), fields = schema.getJSONObject("properties");
        check(!schema.getBoolean("additionalProperties") && fields.getJSONObject("action").getJSONArray("enum").length() == 4, "Exact public schema");
        check(fields.getJSONObject("lens").getString("default").equals("back") && fields.getJSONObject("flashMode").getString("default").equals("auto")
                && fields.getJSONObject("saveTo").getString("default").equals("camera"), "Public defaults");
        JSONArray cameras = new JSONArray().put(camera("1", "front", false)).put(camera("usb", "external", true)).put(camera("0", "back", true));
        response(status(cameras));
        CameraBridge.control(args("status"));
        check(Arrays.equals(Arrays.copyOf(MemoryBridge.command, 9), new String[]{"/system/bin/content", "call", "--user", "10",
                "--uri", "content://org.agentos.assistant.camera", "--method", "status", "--arg"}), "Current user/native provider");
        JSONObject input = args("capture_photo");
        var approval = CameraBridge.prepareApproval(input);
        check(MemoryBridge.command[7].equals("status"), "Approval reads status without opening sensor");
        check(input.length() == 1 && approval.arguments().getString("lens").equals("back")
                && approval.arguments().getString("flashMode").equals("auto") && approval.arguments().getString("saveTo").equals("camera"), "Defaults frozen without mutation");
        check(CameraBridge.approvalReason(input).equals("Open the camera and capture a photo? The image will be saved to your photo library."),
                "Capture prompt explains photo storage");
        check(approval.details().toList().equals(Arrays.asList("Lens: back", "Flash mode: auto", "Target folder: DCIM/Camera")),
                "Capture details show only the three parameters, without repeating the prompt");
        input.put("lens", "front").put("flashMode", "off").put("saveTo", "taku");
        JSONObject captureFrozen = approval.arguments();
        fails("CAMERA_CONFIRMATION_REQUIRED", () -> CameraBridge.control(captureFrozen));
        JSONObject confirm = new JSONObject().put("key", "cam-1").put("threadId", "t-1").put("turnId", "turn-1").put("voucher", "ui-voucher");
        CameraBridge.control(captureFrozen, confirm);
        check(MemoryBridge.command[7].equals("capture_photo") && new JSONObject(MemoryBridge.command[9]).getString("lens").equals("back")
                && new JSONObject(MemoryBridge.command[9]).getJSONObject("confirmation").getString("voucher").equals("ui-voucher"), "Execute frozen capture with UI confirmation");
        response(new JSONObject().put("pending", true).put("operationId", "capture-1"));
        int previous = MemoryBridge.submitted;
        check(CameraBridge.control(captureFrozen, confirm).getLong("mediaId") == 42, "Poll until the verified capture is ready");
        check(MemoryBridge.submitted == previous + 1 && MemoryBridge.command[7].equals("operation/status")
                && new JSONObject(MemoryBridge.command[9]).similar(new JSONObject().put("operationId", "capture-1")),
                "Submit once and poll by operation ID without resending confirmation");
        response(status(cameras));
        approval = CameraBridge.prepareApproval(input);
        check(approval.details().toString().contains("Lens: front") && approval.details().toString().contains("Flash mode: off")
                && approval.details().toString().contains("Pictures/Taku"), "Exact alternate capture");
        JSONObject videoInput=args("record_video");
        var video=CameraBridge.prepareApproval(videoInput);
        check(video.arguments().getInt("durationSeconds")==5 && video.arguments().getBoolean("withAudio") && CameraBridge.requiresVoucher(videoInput),"Default video binds audio and duration with voucher");
        video=CameraBridge.prepareApproval(args("record_video").put("withAudio",false).put("lens","front").put("saveTo","taku").put("durationSeconds",60));
        check(video.details().toString().contains("silent video") && video.details().toString().contains("Movies/Taku/") && video.details().toString().contains("60 seconds"),"Silent/video destination clearly approved");
        JSONObject frozenVideo=video.arguments();
        fails("CAMERA_CONFIRMATION_REQUIRED",()->CameraBridge.control(frozenVideo));
        CameraBridge.control(frozenVideo,confirm);
        check(MemoryBridge.command[7].equals("record_video") && !new JSONObject(MemoryBridge.command[9]).getBoolean("withAudio"),"Silent flag reaches provider intact");
        check(NativeProviderCall.timeoutSeconds("record_video",frozenVideo)==95,"60-second video gets recording plus startup/publication budget");
        check(!video.details().toString().contains(CameraBridge.approvalReason(frozenVideo)), "Video prompt shown only once");
        response(new JSONObject().put("pending",true).put("operationId","video-1"));
        int submissions=MemoryBridge.submitted;
        check(CameraBridge.control(frozenVideo,confirm).getLong("mediaId")==42 && MemoryBridge.submitted==submissions+1
                && MemoryBridge.command[7].equals("operation/status") && !MemoryBridge.command[9].contains("voucher"), "Video polls a single submission");
        response(status(cameras));
        for(Object duration:new Object[]{0,61,1.5,Long.MAX_VALUE,"5"}) fails("INVALID_VIDEO_DURATION",()->CameraBridge.prepareApproval(args("record_video").put("durationSeconds",duration)));
        fails("INVALID_ARGUMENT",()->CameraBridge.prepareApproval(args("record_video").put("withAudio","false")));
        fails("FLASH_UNAVAILABLE", () -> CameraBridge.prepareApproval(args("capture_photo").put("lens", "front").put("flashMode", "on")));
        for (boolean enabled : new boolean[]{true, false}) {
            input = args("torch").put("enabled", enabled);
            approval = CameraBridge.prepareApproval(input);
            check(!input.has("cameraId") && approval.arguments().getString("cameraId").equals("0"), "Torch selects/fixes back flash camera");
            check(approval.details().toList().equals(Arrays.asList("Flashlight: " + (enabled ? "on" : "off"), "Camera ID: 0")), "Torch exact approval");
            input.put("enabled", !enabled).put("cameraId", "usb");
            CameraBridge.control(approval.arguments());
            JSONObject sent = new JSONObject(MemoryBridge.command[9]);
            check(sent.getBoolean("enabled") == enabled && sent.getString("cameraId").equals("0"), "Frozen torch state and target");
        }
        check(CameraBridge.prepareApproval(args("torch").put("enabled", false).put("cameraId", "usb")).arguments().getString("cameraId").equals("usb"), "Exact non-back torch");
        fails("TORCH_UNAVAILABLE", () -> CameraBridge.prepareApproval(args("torch").put("enabled", true).put("cameraId", "1")));
        fails("TORCH_UNAVAILABLE", () -> CameraBridge.prepareApproval(args("torch").put("enabled", false).put("cameraId", "missing")));
        response(status(new JSONArray().put(camera("usb", "external", true)).put(camera("1", "front", true))));
        check(CameraBridge.prepareApproval(args("torch").put("enabled", true)).arguments().getString("cameraId").equals("usb"), "First flash fallback");
        fails("CAMERA_NOT_FOUND", () -> CameraBridge.prepareApproval(args("capture_photo")));
        response(status(new JSONArray())); fails("TORCH_UNAVAILABLE", () -> CameraBridge.prepareApproval(args("torch").put("enabled", true)));
        response(status(cameras).put("cameraPermissionGranted", false)); fails("CAMERA_PERMISSION_DENIED", () -> CameraBridge.prepareApproval(args("capture_photo")));
        for (String code : new String[]{"CAMERA_PERMISSION_DENIED", "CAMERA_CONFIRMATION_REQUIRED", "CAMERA_IN_USE", "CAMERA_DISABLED", "CAMERA_BUSY", "CAMERA_CAPTURE_TIMEOUT", "CAMERA_SAVE_NOT_VERIFIED"}) {
            MemoryBridge.result = new JSONObject().put("ok", false).put("code", code);
            fails(code, () -> CameraBridge.control(args("capture_photo"), confirm));
        }
        MemoryBridge.result = null; fails("CAMERA_SOURCE_UNAVAILABLE", () -> CameraBridge.control(args("status")));
        MemoryBridge.command = null;
        for (Object value : new Object[]{JSONObject.NULL, 1, true, "", "external", "BACK"}) fails("INVALID_LENS", () -> CameraBridge.control(args("capture_photo").put("lens", value)));
        for (Object value : new Object[]{JSONObject.NULL, 1, true, "", "always"}) fails("INVALID_FLASH_MODE", () -> CameraBridge.control(args("capture_photo").put("flashMode", value)));
        for (Object value : new Object[]{JSONObject.NULL, 1, true, "", "DCIM/Camera", "../"}) fails("INVALID_SAVE_DESTINATION", () -> CameraBridge.control(args("capture_photo").put("saveTo", value)));
        for (Object value : new Object[]{JSONObject.NULL, 1, "true", "false"}) fails("INVALID_ARGUMENT", () -> CameraBridge.control(args("torch").put("enabled", value)));
        for (Object value : new Object[]{JSONObject.NULL, 1, "", " ", "0\n", "0\u202e", "x".repeat(129)}) fails("INVALID_ARGUMENT", () -> CameraBridge.control(args("torch").put("enabled", true).put("cameraId", value)));
        fails("INVALID_ARGUMENT", () -> CameraBridge.control(args("torch")));
        for (String field : new String[]{"approved", "cameraId", "path", "enabled"}) fails("INVALID_ARGUMENT", () -> CameraBridge.control(args("capture_photo").put(field, true)));
        fails("INVALID_ARGUMENT", () -> CameraBridge.control(args("status").put("enabled", true)));
        fails("CAMERA_ACTION_UNSUPPORTED", () -> CameraBridge.control(null));
        fails("CAMERA_ACTION_UNSUPPORTED", () -> CameraBridge.control(args("capture")));
        fails("CAMERA_ACTION_UNSUPPORTED", () -> CameraBridge.prepareApproval(args("status")));
        check(MemoryBridge.command == null, "Invalid requests never reach provider");
        System.out.println("CameraBridgeTest: " + checks + " checks passed");
    }
}
final class MemoryBridge {

    static String[] command; static JSONObject result;
    static int submitted;
    static String command(String... args) {
        command = args;
        if (args[7].equals("capture_photo") || args[7].equals("record_video")) submitted++;
        if (args[7].equals("operation/status"))
            result = new JSONObject().put("ok", true).put("result", new JSONObject().put("mediaId", 42));
        return "reply";
    }
    static JSONObject contentResult(String output) { return result; }
}
final class PhoneAppCatalog { static int currentUser() { return 10; } }
final class PhoneNativeTools { static JSONObject string(int max) { return new JSONObject().put("type", "string").put("maxLength", max); } }
final class NativeBridge {
    static boolean matchesTool(String tool, String name) { return tool.equals(name) || tool.equals("taku_phone." + name) || tool.equals("taku_phone/" + name) || tool.equals("taku_phone__" + name); }
}
