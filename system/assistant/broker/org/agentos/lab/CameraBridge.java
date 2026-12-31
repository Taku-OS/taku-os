package org.agentos.lab;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Local hardware only; opening the camera always requires native, exact approval. */
final class CameraBridge {
    private static final Map<String, Set<String>> FIELDS = Map.of("status", Set.of(),
            "record_video", Set.of("lens", "durationSeconds", "withAudio", "saveTo"),
            "torch", Set.of("enabled", "cameraId"), "capture_photo", Set.of("lens", "flashMode", "saveTo"));
    record Approval(JSONObject arguments, JSONArray details) {}

    static boolean observation(JSONObject args) { return args != null && "status".equals(args.optString("action")); }
    static boolean requiresApproval(JSONObject args) { return args != null && Set.of("capture_photo", "record_video").contains(args.optString("action")); }
    static boolean requiresVoucher(JSONObject args) { return requiresApproval(args); }
    static String approvalReason(JSONObject args) {
        return args != null && "record_video".equals(args.optString("action")) ? "Open the camera and record a video? The approved audio setting and duration will be used." : requiresApproval(args) ? "Open the camera and capture a photo? The image will be saved to your photo library."
                : "Change the phone flashlight?";
    }
    private static JSONObject payload(JSONObject input) throws Exception {
        if (input == null || !(input.opt("action") instanceof String action) || !FIELDS.containsKey(action))
            throw new IOException("CAMERA_ACTION_UNSUPPORTED");
        if (input.toString().length() > 32_000) throw new IOException("REQUEST_TOO_LARGE");
        JSONObject args = new JSONObject().put("action", action);
        for (var keys = input.keys(); keys.hasNext();) {
            String key = keys.next();
            if (key.equals("action")) continue;
            if (!FIELDS.get(action).contains(key)) throw new IOException("INVALID_ARGUMENT");
            args.put(key, input.get(key));
        }
        if (action.equals("capture_photo")) {
            args.put("lens", option(args, "lens", "back", Set.of("back", "front"), "INVALID_LENS"));
            args.put("flashMode", option(args, "flashMode", "auto", Set.of("auto", "on", "off"), "INVALID_FLASH_MODE"));
            args.put("saveTo", option(args, "saveTo", "camera", Set.of("camera", "taku"), "INVALID_SAVE_DESTINATION"));
        }
        if (action.equals("record_video")) {
            args.put("lens", option(args, "lens", "back", Set.of("back", "front"), "INVALID_LENS"));
            args.put("saveTo", option(args, "saveTo", "camera", Set.of("camera", "taku"), "INVALID_SAVE_DESTINATION"));
            Object duration = args.has("durationSeconds") ? args.opt("durationSeconds") : 5;
            if (!(duration instanceof Integer || duration instanceof Long) || ((Number) duration).longValue() < 1 || ((Number) duration).longValue() > 60)
                throw new IOException("INVALID_VIDEO_DURATION");
            args.put("durationSeconds", duration);
            if (args.has("withAudio") && !(args.opt("withAudio") instanceof Boolean)) throw new IOException("INVALID_ARGUMENT");
            if (!args.has("withAudio")) args.put("withAudio", true);
        }
        if (action.equals("torch")) {
            if (!(args.opt("enabled") instanceof Boolean)) throw new IOException("INVALID_ARGUMENT");
            if (args.has("cameraId")) cameraId(args.opt("cameraId"));
        }
        return args;
    }
    private static String option(JSONObject args, String key, String fallback, Set<String> choices, String code) throws IOException {
        if (!args.has(key)) return fallback;
        if (!(args.opt(key) instanceof String value) || !choices.contains(value)) throw new IOException(code);
        return value;
    }
    private static String cameraId(Object value) throws IOException {
        if (!(value instanceof String id) || id.isBlank() || id.length() > 128
                || id.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
                        || Character.getType(c) == Character.LINE_SEPARATOR || Character.getType(c) == Character.PARAGRAPH_SEPARATOR))
            throw new IOException("INVALID_ARGUMENT");
        return id;
    }
    static JSONArray approvalDetails(JSONObject args) throws Exception { return prepareApproval(args).details(); }
    static Approval prepareApproval(JSONObject input) throws Exception {
        JSONObject args = payload(input);
        String action = args.getString("action");
        if (!requiresApproval(args) && !action.equals("torch")) throw new IOException("CAMERA_ACTION_UNSUPPORTED");
        JSONObject status = callProvider("status", new JSONObject());
        JSONArray cameras = status.getJSONArray("cameras");
        JSONObject target = null;
        for (int i = 0; i < cameras.length(); i++) {
            JSONObject camera = cameras.getJSONObject(i);
            if (requiresApproval(args)) {
                if (args.getString("lens").equals(camera.getString("facing"))) { target = camera; break; }
            } else if (camera.getBoolean("flashAvailable")) {
                if (args.has("cameraId")) {
                    if (args.getString("cameraId").equals(camera.getString("cameraId"))) { target = camera; break; }
                } else {
                    if (target == null) target = camera;
                    if (camera.getString("facing").equals("back")) { target = camera; break; }
                }
            }
        }
        if (target == null) throw new IOException(action.equals("torch") ? "TORCH_UNAVAILABLE" : "CAMERA_NOT_FOUND");
        String id = cameraId(target.get("cameraId"));
        JSONArray details = new JSONArray();
        if (action.equals("capture_photo")) {
            if (!status.getBoolean("cameraPermissionGranted")) throw new IOException("CAMERA_PERMISSION_DENIED");
            if (args.getString("flashMode").equals("on") && !target.getBoolean("flashAvailable")) throw new IOException("FLASH_UNAVAILABLE");
            details.put("Lens: " + args.getString("lens")).put("Flash mode: " + args.getString("flashMode"))
                    .put("Target folder: " + (args.getString("saveTo").equals("camera") ? "DCIM/Camera" : "Pictures/Taku"));
        } else if (action.equals("record_video")) {
            if (!status.getBoolean("cameraPermissionGranted")) throw new IOException("CAMERA_PERMISSION_DENIED");
            details.put("Lens: " + args.getString("lens")).put("Duration: " + args.getInt("durationSeconds") + " seconds")
                    .put("Microphone: " + (args.getBoolean("withAudio") ? "on (record sound)" : "off (silent video)"))
                    .put("Target folder: " + (args.getString("saveTo").equals("camera") ? "DCIM/Camera/" : "Movies/Taku/"));
        } else {
            args.put("cameraId", id);
            details.put("Flashlight: " + (args.getBoolean("enabled") ? "on" : "off")).put("Camera ID: " + id);
        }
        return new Approval(args, details);
    }
    static JSONObject control(JSONObject input) throws Exception { return control(input, null); }

    /** Confirmation travels separately from model arguments, only from NativeBridge's pending-card table. */
    static JSONObject control(JSONObject input, JSONObject confirmation) throws Exception {
        JSONObject args = payload(input);
        String action = args.getString("action"); args.remove("action");
        if (requiresApproval(input)) {
            if (confirmation == null || confirmation.optString("voucher").isEmpty()) {
                throw new IOException("CAMERA_CONFIRMATION_REQUIRED");
            }
            args.put("confirmation", new JSONObject(confirmation.toString()));
        }
        return callProvider(action, args);
    }
    private static JSONObject callProvider(String method, JSONObject args) throws Exception {
        return NativeProviderCall.call("content://org.agentos.assistant.camera", method, args,
                "CAMERA_SOURCE_UNAVAILABLE", "CAMERA_PROVIDER_ERROR");
    }
    static JSONObject definition() throws Exception {
        JSONObject fields = new JSONObject().put("action", enumeration("status", "torch", "capture_photo", "record_video"))
                .put("lens", enumeration("back", "front").put("default", "back"))
                .put("flashMode", enumeration("auto", "on", "off").put("default", "auto"))
                .put("saveTo", enumeration("camera", "taku").put("default", "camera"))
                .put("durationSeconds", new JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 60).put("default", 5))
                .put("withAudio", new JSONObject().put("type", "boolean").put("default", true))
                .put("enabled", new JSONObject().put("type", "boolean"))
                .put("cameraId", PhoneNativeTools.string(128).put("minLength", 1));
        return new JSONObject().put("type", "function").put("name", "camera")
                .put("description", "Inspect cameras, set the flashlight, or take one native photo. status returns cameraPermissionGranted, cameras (cameraId,facing,flashAvailable,sensorOrientation,maxWidth,maxHeight,torchEnabled), hasBackCamera,hasFrontCamera,hasFlashlight. torchEnabled is an observed boolean or null when unknown/unavailable. torch requires boolean enabled; optional cameraId selects an exact flash-capable camera, otherwise first back flash camera then any flash camera. capture_photo takes lens=back|front (default back), flashMode=auto|on|off (default auto), saveTo=camera|taku (default camera, DCIM/Camera or Pictures/Taku). Capturing ALWAYS requires a live, single-use UI confirmation voucher bound to the exact lens, flashMode and saveTo before opening the sensor, even in full mode; CLI calls cannot bypass approval. Do not call confirm_action separately. All writes are blocked readOnly; torch asks in ask and runs in full. Capture uses a brief visible camera notification, a bounded portrait-oriented JPEG and a 10-second hardware deadline. Returns captured,lens,cameraId,flashMode,mediaId,displayName,relativePath,mimeType,sizeBytes,width,height,dateTakenMs,contentUri,readUri; mediaId/readUri work with taku_phone.photos. Images stay in the local MediaStore photo library. Only one capture at a time. record_video takes lens=back|front, durationSeconds=5 (1..60), withAudio=true (false never opens the microphone), saveTo=camera|taku (DCIM/Camera/ or Movies/Taku/). It ALWAYS needs a single-use native approval bound to all four values, even in full mode. Records H.264 MP4 with optional AAC and publishes verified MediaStore Video metadata including durationMs. Shares the photo hardware lock and visible foreground indicator. No preview, upload, or private camera-app state. Permission and camera failures are errors, never empty success.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties", fields)
                        .put("required", new JSONArray().put("action")).put("additionalProperties", false));
    }
    private static JSONObject enumeration(String... values) throws Exception { return new JSONObject().put("type", "string").put("enum", new JSONArray(values)); }
    private CameraBridge() {}
}
