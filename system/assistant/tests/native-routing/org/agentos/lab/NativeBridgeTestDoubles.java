package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import org.json.JSONArray;
import org.json.JSONObject;

/** Host-only endpoints. NativeBridge and its confirmation validation are production sources. */
final class PhoneNativeTools {
    static JSONObject tool(String name, String description, JSONObject fields, String... required) {
        return new JSONObject().put("name", name).put("properties", fields);
    }
    static JSONObject string(int max) throws Exception {return new JSONObject().put("type","string").put("maxLength",max); }
    @FunctionalInterface interface Dispatch { JSONObject run() throws Exception; }
    static boolean observedAction(JSONObject call){return false;}
    static JSONObject bindActionTarget(JSONObject call){return call;}
    static void actionTurnEnded(String thread,String turn) {}
    static void clearActionReceipts() {}
    static JSONObject rejected(JSONObject call,String reason) throws Exception {return failure(reason);}
    static Dispatch bindForDispatch(JSONObject call,boolean approved,JSONObject spotifyHandoff,JSONObject actionConfirmation) {
        if (NativeBridge.matchesTool(call.optString("tool"), "backup")) {
            String frozen = call.getJSONObject("arguments").toString();
            return () -> {
                if (!NativeBridge.phoneTurnActive(call)) throw new IOException("TURN_NOT_ACTIVE");
                executions.incrementAndGet();
                return text(BackupBridge.control(new JSONObject(frozen), actionConfirmation).toString());
            };
        }
        if (NativeBridge.matchesTool(call.optString("tool"), "calculator")) {
            String frozen = call.getJSONObject("arguments").toString();
            return () -> {
                if (!NativeBridge.phoneTurnActive(call)) throw new IOException("TURN_NOT_ACTIVE");
                executions.incrementAndGet();
                return text(CalculatorBridge.control(new JSONObject(frozen)).toString());
            };
        }
        if (NativeBridge.matchesTool(call.optString("tool"), "updater")) {
            String frozen = call.getJSONObject("arguments").toString();
            return () -> {
                if (!NativeBridge.phoneTurnActive(call)) throw new IOException("TURN_NOT_ACTIVE");
                executions.incrementAndGet();
                return text(UpdaterBridge.control(new JSONObject(frozen)).toString());
            };
        }
        if (NativeBridge.matchesTool(call.optString("tool"), "files") || NativeBridge.matchesTool(call.optString("tool"), "photos")) {
            boolean files = NativeBridge.matchesTool(call.optString("tool"), "files");
            String frozen = call.getJSONObject("arguments").toString();
            return () -> {
                if (!NativeBridge.phoneTurnActive(call)) throw new IOException("TURN_NOT_ACTIVE");
                executions.incrementAndGet();
                return text((files ? FilesBridge.control(new JSONObject(frozen)) : PhotosBridge.control(new JSONObject(frozen))).toString());
            };
        }
        if (NativeBridge.matchesTool(call.optString("tool"), "weather")) {
            String frozen = call.getJSONObject("arguments").toString();
            return () -> {
                executions.incrementAndGet();
                return text(WeatherBridge.control(new JSONObject(frozen)).toString());
            };
        }
        if (NativeBridge.matchesTool(call.optString("tool"), "recorder")) {
            String frozen = call.getJSONObject("arguments").toString();
            return () -> {
                executions.incrementAndGet();
                return text(RecorderBridge.control(new JSONObject(frozen), actionConfirmation).toString());
            };
        }
        if (NativeBridge.matchesTool(call.optString("tool"), "apps")) {
            String frozen = call.getJSONObject("arguments").toString();
            return () -> {
                if (!NativeBridge.phoneTurnActive(call)) throw new IOException("TURN_NOT_ACTIVE");
                executions.incrementAndGet();
                return text(AppsBridge.control(new JSONObject(frozen), actionConfirmation).toString());
            };
        }
        if (NativeBridge.matchesTool(call.optString("tool"), "quick_actions")) {
            String frozen = call.getJSONObject("arguments").toString();
            return () -> {
                if (!NativeBridge.phoneTurnActive(call)) throw new IOException("TURN_NOT_ACTIVE");
                executions.incrementAndGet();
                return text(QuickActionsBridge.control(new JSONObject(frozen), actionConfirmation).toString());
            };
        }
        if (NativeBridge.matchesTool(call.optString("tool"), "camera")) {
            String frozen = call.getJSONObject("arguments").toString();
            return () -> {
                executions.incrementAndGet();
                return text(CameraBridge.control(new JSONObject(frozen), actionConfirmation).toString());
            };
        }
        if (NativeBridge.matchesTool(call.optString("tool"), "media")) {
            String frozen = call.getJSONObject("arguments").toString();
            return () -> {
                executions.incrementAndGet();
                return text(MediaBridge.control(new JSONObject(frozen)).toString());
            };
        }
        if (NativeBridge.matchesTool(call.optString("tool"), "notifications")) {
            String frozen = call.getJSONObject("arguments").toString();
            return () -> {
                executions.incrementAndGet();
                return text(NotificationsBridge.control(new JSONObject(frozen), actionConfirmation).toString());
            };
        }
        if (NativeBridge.matchesTool(call.optString("tool"), "calls") && CallsBridge.requiresVoucher(call.optJSONObject("arguments"))) return () -> {
            if (!NativeBridge.phoneTurnActive(call)) throw new IOException("TURN_NOT_ACTIVE");
            executions.incrementAndGet();
            return text(CallsBridge.control(call.getJSONObject("arguments"), actionConfirmation).toString());
        };
        if (NativeBridge.matchesTool(call.optString("tool"), "sms")) return () -> {
            executions.incrementAndGet();
            return text(SmsBridge.control(call.getJSONObject("arguments"), actionConfirmation).toString());
        };
        return bindForDispatch(call, approved, spotifyHandoff);
    }
    static Dispatch bindForDispatch(JSONObject call,boolean approved,JSONObject spotifyHandoff) {
        return () -> {
            JSONObject result = execute(call);
            if (NativeBridge.matchesTool(call.optString("tool"), "spotify")) {
                return SpotifyApproval.toolReply(new JSONObject().put("ok", result.getBoolean("success")), spotifyHandoff);
            }
            return result;
        };
    }
    // Names the pictures the crop was bound to when it arrived, instead of cropping on the host.
    static Dispatch subjectCrop(JSONObject call) throws Exception {
        String pinned = NativeBridge.media(call).pictures().stream().map(GeneratedFiles.Submitted::path).toList().toString();
        return () -> { executions.incrementAndGet(); return text(pinned); };
    }
    static void bookingTurnStarted(String thread, String turn) {}
    static void clearBookingTurns() {}
    static final AtomicInteger executions=new AtomicInteger();
    static volatile CountDownLatch entered=new CountDownLatch(1),interrupted=new CountDownLatch(1);
    static JSONArray definitions() { return new JSONArray(); }
    static JSONObject text(String value) throws Exception { return new JSONObject().put("success",true).put("text",value); }
    static JSONObject failure(String value) throws Exception { return text(value).put("success",false); }
    static JSONObject execute(JSONObject params) throws Exception {
        executions.incrementAndGet();
        if (NativeBridge.matchesTool(params.optString("tool"), "payment_split"))
            return text(PhoneVenmo.execute(params).toString());
        JSONObject args=params.optJSONObject("arguments");
        if(args!=null && args.optBoolean("block")) {
            entered.countDown();
            try { new CountDownLatch(1).await(); }
            catch(InterruptedException stopped) { interrupted.countDown();throw stopped; }
        }
        if (params.optString("tool").startsWith("memory_")) return text(args.toString());
        return text(NativeBridge.matchesTool(params.optString("tool"), "notebook_save_note")
                ? args.toString() : "executed");
    }
    static void nextBlockingCall() { entered=new CountDownLatch(1);interrupted=new CountDownLatch(1); }
}
final class WorkspacePolicy {
    static void requireAppAllowed(String pkg) {
        if (!pkg.equals("com.example.app")) throw new AssertionError("Workspace app policy is outside this routing test");
    }
}
final class PhoneSurf {
    static final String AUTHORITY = "content://org.taku.surf.open-access";
    static int currentUser() { throw new AssertionError("Surf user lookup requires Android"); }
    static final class Action {
        final boolean write;
        Action(boolean write) { this.write = write; }
    }
    record Request(Action action) {}
    record Prepared(Request request) {}
    static Prepared prepare(JSONObject params) throws Exception {
        String action = params.getJSONObject("arguments").getString("action");
        if (!java.util.Set.of("settings_read", "webapp_inspect").contains(action)) throw new AssertionError("unmocked Surf action");
        return new Prepared(new Request(new Action(action.equals("webapp_inspect"))));
    }
    static JSONObject execute(Prepared prepared, boolean approved) throws Exception {
        PhoneNativeTools.executions.incrementAndGet();
        return PhoneNativeTools.text("Surf fixture");
    }
    static JSONObject failure(Exception error) throws Exception { return PhoneNativeTools.failure(error.getMessage()); }
    static JSONObject toolResult(JSONObject result) throws Exception { return PhoneNativeTools.failure(result.getString("message")); }
    static JSONObject error(String code, String message) { return new JSONObject().put("code", code).put("message", message); }
    static void turnEnded(String thread, String turn) {}
}

final class WorkspaceInspection {
    record ToolResult(JSONObject reply) {}
    static long deadlineNanos() { return System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5); }
    static ToolResult prepareTool(JSONObject call, long deadline) { throw new AssertionError("Inspection requires Android"); }
    static JSONObject toolFailure(String code) throws Exception { return PhoneNativeTools.failure(code); }
    static JSONObject toolFailure(String code, String message) throws Exception { return PhoneNativeTools.failure(message == null ? code : message); }
}

final class ShortcutDefinition {
    enum Effect { READ, WRITE }
    boolean getNeedsConversationConfirmation() { return true; }
}
final class ShortcutFailure extends Exception {
    String getReason() { return null; }
    String getDetail() { return null; }
}
final class ShortcutMatcher {
    static final ShortcutMatcher INSTANCE = new ShortcutMatcher();
    JSONArray candidatesToJson(java.util.List<?> candidates) { return new JSONArray(); }
}
final class ShortcutEngine {
    static final class PreparedModelRun {
        ShortcutDefinition.Effect getEffect() { return ShortcutDefinition.Effect.WRITE; }
        ShortcutDefinition getDefinition() { return new ShortcutDefinition(); }
        String getShortcutId() { return ""; }
        int getRevision() { return 0; }
        String getRequestId() { return ""; }
        void clearInputs() {}
    }
    static final class AmbiguousSelectorException extends Exception {
        java.util.List<?> getCandidates() { return java.util.List.of(); }
    }
    static String normalizeErrorCode(Throwable failure) { return "INTERNAL"; }
    PreparedModelRun prepareModelRun(String thread, String turn, JSONObject arguments) { throw new AssertionError("Shortcuts require Android"); }
    JSONObject executeModelRun(PreparedModelRun prepared, kotlin.jvm.functions.Function0<kotlin.Unit> requireTurnActive) { throw new AssertionError("Shortcuts require Android"); }
    void cancelTurnRuns(String thread, String turn) {}
}
final class ShortcutEngineOnDevice {
    private static final ShortcutEngine ENGINE = new ShortcutEngine();
    static ShortcutEngine shared() { return ENGINE; }
    static void initialize() {}
    static JSONObject control(JSONObject input) { throw new AssertionError("Shortcuts require Android"); }
    static JSONObject modelToolFailure(String code) throws Exception { return PhoneNativeTools.failure(code); }
}

final class PhoneGestures {
    static volatile String badCancellation="";
    static final java.util.List<String> cancellations=new java.util.concurrent.CopyOnWriteArrayList<>();
    static void cancelThreadChecked(String thread)throws Exception {
        cancellations.add(thread);
        if(thread.equals(badCancellation))throw new IOException("synthetic cancellation failure");
    }
    static void releaseTurn(String thread,String turn) {}
    static void endTurn(String thread,String turn) {}
    static void startTurn(String thread,String turn) {}
    static void cancelAll() {}
}
final class WorkspaceExecutionRuntime {static void initialize() {}}
final class MagpieDecisions { JSONObject control(JSONObject input) { return new JSONObject(); } }
final class HarnessCatalog {
    static File apk() { return new File("unused-host-test.apk"); }
}
final class ModelConnection {
    static JSONArray catalog() { throw new AssertionError("Model catalog is outside this routing test"); }
    static JSONArray publicModels(JSONArray catalog) { throw new AssertionError("Model catalog is outside this routing test"); }
    static boolean local() {return false;}
    static boolean running;
    static boolean running() {return running;}
    /** The class whose {@code main("runtime")} plays the app-server. */
    static String runtime = "org.agentos.lab.CodexTaskOwnershipTest";
    static java.util.List<String> command() {return java.util.List.of(System.getProperty("java.home")+"/bin/java","-cp",System.getProperty("java.class.path"),runtime,"runtime");}
    static JSONObject settings() {return new JSONObject().put("model","host-model");}
    static JSONObject read() {return new JSONObject();}
    static JSONObject control(JSONObject input) {return new JSONObject();}
}
final class TakuChatMemory { static String typed(JSONArray input) {return null;} static void request(String method,JSONObject params,boolean userWords,java.util.concurrent.CompletableFuture<JSONObject> result) {} static void taskTurn(JSONObject task,JSONObject params) {} static void event(JSONObject event) {} static void switched(boolean on) {} }
final class MemoryBridge {
    static volatile java.util.concurrent.CountDownLatch previewStarted, previewRelease;

    static JSONObject provider(String method, JSONObject params) { throw new AssertionError(method); }
    static JSONObject lastRecorderRequest;
    static String lastRecorderMethod;
    static int recorderWrites;
    static JSONObject lastCameraRequest;
    static String lastCameraMethod;
    static int backupWrites;
    static JSONObject lastBackupRequest;
    static String backupTransport = "com.stevesoltys.seedvault/.transport.ConfigurableBackupTransport";
    static int appsWrites;
    static JSONObject lastAppsRequest;
    static String lastAppsMethod;
    static JSONObject lastCallsRequest;
    static int callsPlaced;
    static int mmsSent;
    static int cameraWrites;
    static int quickActionsWrites;
    static JSONObject lastQuickActionsRequest;
    static String lastQuickActionsMethod;
    static JSONObject lastMediaRequest;
    static String lastMediaMethod;
    static int mediaWrites;
    static JSONObject lastWeatherRequest;
    static String lastWeatherMethod;
    static int weatherWrites;
    static JSONObject lastSmsRequest;
    static JSONObject lastNotificationsRequest;
    static String lastNotificationsMethod;
    static int notificationWrites;
    static String locationOutput;
    static Exception locationFailure;
    static String command(String... args) throws Exception {
        if (args.length == 10 && (args[5].equals("content://org.taku.weather.data")
                || args[5].matches("content://org[.]agentos[.]assistant[.](camera|media|recorder|notifications)"))
                && NativeBridge.lockHeld()) throw new AssertionError("Provider call held global state lock: " + args[5]);
        if (args.length == 10 && args[5].equals("content://org.taku.weather.data")) {
            if (args[7].equals("get")) return new JSONObject().put("ok", true).put("result", new JSONObject()
                    .put("city", "Guangzhou").put("latitude", 23.1291).put("longitude", 113.2644).put("locationVersion", 3L)
                    .put("available", false).put("stale", true).put("fetchedAt", 0).put("source", "Open-Meteo")).toString();
            lastWeatherRequest = new JSONObject(args[9]); lastWeatherMethod = args[7]; weatherWrites++;
            return new JSONObject().put("ok", true).put("result", new JSONObject().put("command", args[7])).toString();
        }
        if (args.length == 10 && args[5].equals("content://org.agentos.assistant.quick-actions")) {
            if (NativeBridge.lockHeld()) throw new AssertionError("Quick actions IPC must run outside stateLock");
            JSONObject input = new JSONObject(args[9]);
            if (args[7].equals("resolve_action")) return new JSONObject().put("ok",true).put("result",new JSONObject()
                    .put("mediaId",input.getLong("mediaId")).put("target",input.getString("target")).put("imageSha256","a".repeat(64)).put("mimeType","image/png").put("volumeName","external_primary").put("generationModified",77).put("relativePath","Pictures/")
                    .put("displayName","Exact image.png").put("width",128).put("height",256)).toString();
            if (args[7].equals("screen_record_status")) return new JSONObject().put("ok",true).put("result",new JSONObject().put("recording",true)
                    .put("activeSession",new JSONObject().put("sessionId","session-1").put("title","Exact screen")
                            .put("startedAtMs",100).put("elapsedMs",200).put("maxDurationSeconds",30))).toString();
            lastQuickActionsRequest=input; lastQuickActionsMethod=args[7];
            if (java.util.Set.of("screen_record_start","wallpaper_set").contains(args[7])
                    && !"real-ui-voucher".equals(input.optJSONObject("confirmation")==null ? "" : input.getJSONObject("confirmation").optString("voucher")))
                return new JSONObject().put("ok",false).put("code","QUICK_ACTIONS_CONFIRMATION_REQUIRED").toString();
            if (!java.util.Set.of("clipboard_get","wallpaper_get").contains(args[7])) quickActionsWrites++;
            return new JSONObject().put("ok",true).put("result",new JSONObject().put("command",args[7])).toString();
        }
        if (args.length == 10 && args[5].equals("content://org.agentos.assistant.apps")) {
            JSONObject input = new JSONObject(args[9]);
            if (args[7].equals("resolve_action")) return new JSONObject().put("ok",true).put("result",new JSONObject()
                    .put("packageName",input.getString("packageName")).put("appName","Example App").put("appIdentity","a".repeat(64))
                    .put("launchActivity","com.example.app/.Main")).toString();
            lastAppsRequest=input; lastAppsMethod=args[7];
            if (java.util.Set.of("set_permission","revoke_permission").contains(args[7])
                    && !"real-ui-voucher".equals(input.optJSONObject("confirmation")==null ? "" : input.getJSONObject("confirmation").optString("voucher")))
                return new JSONObject().put("ok",false).put("code","APPS_CONFIRMATION_REQUIRED").toString();
            if (java.util.Set.of("launch","set_permission","revoke_permission").contains(args[7])) appsWrites++;
            return new JSONObject().put("ok",true).put("result",new JSONObject().put("command",args[7])).toString();
        }
        if (args.length == 10 && args[5].equals("content://org.agentos.assistant.camera")) {
            if (args[7].equals("status")) return new JSONObject().put("ok",true).put("result",new JSONObject()
                    .put("cameraPermissionGranted",true).put("cameras",new JSONArray()
                            .put(new JSONObject().put("cameraId","0").put("facing","back").put("flashAvailable",true))
                            .put(new JSONObject().put("cameraId","1").put("facing","front").put("flashAvailable",false)))).toString();
            JSONObject input = new JSONObject(args[9]);
            lastCameraRequest=input;lastCameraMethod=args[7];
            if (java.util.Set.of("capture_photo","record_video").contains(args[7]) && !"real-ui-voucher".equals(input.optJSONObject("confirmation") == null ? "" : input.getJSONObject("confirmation").optString("voucher")))
                return new JSONObject().put("ok", false).put("code", "CAMERA_CONFIRMATION_REQUIRED").toString();
            cameraWrites++;
            return new JSONObject().put("ok",true).put("result",new JSONObject().put("command",args[7])).toString();
        }
        if (args.length == 10 && args[5].equals("content://org.agentos.assistant.recorder")) {
            JSONObject input = new JSONObject(args[9]);
            if (args[7].equals("playback_status")) return new JSONObject().put("ok",true).put("result",new JSONObject()
                    .put("state","playing").put("recordingId",42).put("title","Voice memo").put("positionMs",100).put("durationMs",1234)).toString();
            if (args[7].equals("resolve_item")) return new JSONObject().put("ok",true).put("result",new JSONObject()
                    .put("id",input.getLong("recordingId")).put("title","Voice memo").put("displayName","Voice memo.m4a")
                    .put("relativePath","Recordings/Sound records/").put("durationMs",1234).put("sizeBytes",5678)).toString();
            if (args[7].equals("status")) return new JSONObject().put("ok",true).put("result",new JSONObject().put("recording",true)
                    .put("activeSession",new JSONObject().put("sessionId","session-1").put("title","Active memo")
                            .put("startedAtMs",100).put("elapsedMs",200).put("maxDurationSeconds",300))).toString();
            lastRecorderRequest=input;lastRecorderMethod=args[7];
            if (args[7].equals("start") && !"real-ui-voucher".equals(input.optJSONObject("confirmation") == null ? "" : input.getJSONObject("confirmation").optString("voucher")))
                return new JSONObject().put("ok", false).put("code", "RECORDER_CONFIRMATION_REQUIRED").toString();
            if (java.util.Set.of("start","stop","trash","restore","play","pause","stop_playback").contains(args[7])) recorderWrites++;
            return new JSONObject().put("ok",true).put("result",new JSONObject().put("command",args[7])).toString();
        }
        if (args.length == 10 && args[5].equals("content://org.agentos.assistant.media")) {
            JSONObject input = new JSONObject(args[9]);
            JSONObject track = new JSONObject().put("id", input.optLong("trackId", 42)).put("title", "Local Song")
                    .put("artist", "Artist").put("album", "Album").put("durationMs", 123456).put("playerPackage", "org.lineageos.twelve");
            if (args[7].equals("resolve_track")) return new JSONObject().put("ok", true).put("result", track).toString();
            if (args[7].equals("now_playing")) return new JSONObject().put("ok", true).put("result", new JSONObject()
                    .put("activeSession", new JSONObject().put("packageName", "org.lineageos.twelve").put("appName", "Twelve")
                            .put("title", "Local Song").put("artist", "Artist").put("album", "Album").put("durationMs", 123456)
                            .put("stateName", "playing").put("positionMs", 1000))).toString();
            lastMediaRequest = input; lastMediaMethod = args[7];
            if (java.util.Set.of("play", "pause", "next", "previous", "stop", "play_track").contains(args[7])) mediaWrites++;
            return new JSONObject().put("ok", true).put("result", new JSONObject().put("command", args[7])).toString();
        }
        if (args.length == 10 && args[5].equals("content://org.agentos.assistant.notifications")) {
            JSONObject input = new JSONObject(args[9]);
            if (args[7].equals("resolve_action")) return new JSONObject().put("ok", true).put("result", new JSONObject()
                    .put("key", input.getString("key")).put("generation", 7L).put("packageName", "org.chat").put("appName", "Chat")
                    .put("title", "Lunch plan").put("otpRedacted", false).put("clearable", true)
                    .put("actionIndex", input.optInt("actionIndex", -1)).put("actionTitle", "reply".equals(input.optString("action")) ? "Send reply" : "Mark read")
                    .put("hasReply", "reply".equals(input.optString("action"))).put("isAiAction", false)).toString();
            lastNotificationsRequest = input; lastNotificationsMethod = args[7];
            if (java.util.Set.of("dismiss", "act", "reply").contains(args[7])) {
                if (!"real-ui-voucher".equals(input.optJSONObject("confirmation") == null ? "" : input.getJSONObject("confirmation").optString("voucher")))
                    return new JSONObject().put("ok", false).put("code", "NOTIFICATIONS_CONFIRMATION_REQUIRED").toString();
                notificationWrites++;
            }
            return new JSONObject().put("ok", true).put("result", new JSONObject().put("key", input.optString("key"))).toString();
        }
        if (args.length == 10 && args[5].equals("content://org.agentos.assistant.sms")) {
            JSONObject input = new JSONObject(args[9]);
            if (args[7].equals("resolve_recipient")) return new JSONObject().put("ok", true).put("result", new JSONObject()
                    .put("contactName", "Alice").put("address", "+12025550123").put("addressSuffix", "0123").put("body", input.getString("body"))).toString();
            if (args[7].equals("resolve_mms")) return new JSONObject().put("ok",true).put("result",new JSONObject()
                    .put("contactName","Alice").put("address","+12025550123").put("addressMasked","****0123").put("addressSuffix","0123")
                    .put("body",input.getString("body")).put("mediaId",input.getLong("mediaId")).put("attachmentSha256","a".repeat(64))
                    .put("displayName","approved.png").put("mimeType","image/png").put("sizeBytes",123).put("width",8).put("height",8)).toString();
            lastSmsRequest = input;
            if (java.util.Set.of("send","send_mms").contains(args[7]) && !"real-ui-voucher".equals(input.getJSONObject("confirmation").optString("voucher")))
                return new JSONObject().put("ok", false).put("code", "SMS_CONFIRMATION_REQUIRED").toString();
            if (args[7].equals("send_mms")) mmsSent++;
            return new JSONObject().put("ok", true).put("result", new JSONObject().put("sent", java.util.Set.of("send","send_mms").contains(args[7]))).toString();
        }
        if (args.length == 10 && (args[5].equals("content://org.agentos.assistant.photos") || args[5].equals("content://org.agentos.assistant.files"))) {
            if (NativeBridge.lockHeld()) throw new AssertionError("Files/Photos IPC must run outside stateLock");
            boolean files = args[5].endsWith(".files");
            JSONObject current = files ? new JSONObject().put("fileId", 42).put("revision", "file-version").put("displayName", "Invoice.pdf")
                    .put("relativePath", "Download/Receipts/").put("mimeType", "application/pdf").put("sizeBytes", 12345)
                    : new JSONObject().put("mediaId", 42).put("mediaType", "image").put("displayName", "Trip.jpg").put("revision", "exact-media-revision")
                    .put("album", "Camera").put("relativePath", "DCIM/Camera/").put("sizeBytes", 12345).put("mimeType", "image/jpeg");
            JSONObject input = new JSONObject(args[9]);
            if (files && args[7].equals("prepare")) current = new JSONObject().put("source", current).put("targetPath", "Documents/Work/")
                    .put("newName", "Updated.pdf").put("state", "exact-file-snapshot").put("collisions", new JSONArray().put(new JSONObject()
                            .put("fileId", 99).put("displayName", "UPDATED.PDF").put("relativePath", "Documents/Work/").put("sizeBytes", 67890).put("mimeType", "application/pdf")));
            return new JSONObject().put("ok", true).put("result", current).toString();
        }
        if (args.length == 10 && (args[5].equals("content://org.agentos.assistant.calculator") || args[5].equals("content://org.agentos.assistant.updater"))) {
            return new JSONObject().put("ok",true).put("result",new JSONObject().put("marker","authoritative P3 result")).toString();
        }
        if (args.length == 10 && args[5].equals("content://org.agentos.assistant.backup")) {
            JSONObject input = new JSONObject(args[9]); lastBackupRequest = input;
            if (args[7].equals("resolve_action")) return new JSONObject().put("ok",true).put("result",new JSONObject()
                    .put("scope",input.optString("scope","all")).put("activeTransport",backupTransport)).toString();
            if (args[7].equals("trigger_backup")) {
                JSONObject confirmation = input.optJSONObject("confirmation");
                if (confirmation == null || !confirmation.optString("voucher").equals("real-ui-voucher"))
                    return new JSONObject().put("ok",false).put("code","BACKUP_CONFIRMATION_REQUIRED").toString();
                if (!input.optString("activeTransport").equals(backupTransport))
                    return new JSONObject().put("ok",false).put("code","BACKUP_STATE_CHANGED").toString();
                backupWrites++;
            }
            return new JSONObject().put("ok",true).put("result",new JSONObject().put("backupEnabled",true).put("requested",args[7].equals("trigger_backup"))).toString();
        }
        if (args.length == 10 && args[5].equals("content://org.agentos.assistant.device-settings") && args[7].equals("status")) {
            String section = new JSONObject(args[9]).getString("section");
            JSONObject current = switch (section) {
                case "display" -> new JSONObject().put("brightness", 123).put("brightnessMode", "auto").put("autoRotate", true).put("screenTimeoutMs", 60000);
                case "volume" -> new JSONObject().put("alarm", new JSONObject().put("level", 5).put("min", 0).put("max", 10));
                case "sound" -> new JSONObject().put("ringerMode", "normal").put("ringerModeCode", 2);
                case "dnd" -> new JSONObject().put("mode", "off").put("zenMode", 0);
                case "connectivity" -> new JSONObject().put("wifi", true).put("wifiState", "on").put("bluetooth", "on").put("airplaneMode", false);
                default -> throw new AssertionError("Unexpected settings section " + section);
            };
            return new JSONObject().put("ok", true).put("result", new JSONObject().put(section, current)).toString();
        }
        if (args.length == 10 && args[5].equals("content://org.agentos.assistant.clock") && args[7].equals("timer/get")) {
            return new JSONObject().put("ok", true).put("result", new JSONObject().put("timerId", 0).put("anchor", 12345)
                    .put("state", "running").put("label", "Tea")).toString();
        }
        if (args.length == 10 && args[5].equals("content://org.agentos.assistant.clock") && args[7].equals("alarms/get")) {
            return new JSONObject().put("ok", true).put("result", new JSONObject().put("alarmId", 42).put("time", "07:30")
                    .put("days", new JSONArray().put("mon")).put("label", "Wake up").put("enabled", true).put("vibrate", true)).toString();
        }
        if (args.length == 10 && args[5].equals("content://org.agentos.assistant.contacts") && args[7].equals("get")) {
            if (NativeBridge.lockHeld()) throw new AssertionError("Contact preview held the broker lock");
            if (previewStarted != null) {
                previewStarted.countDown();
                if (!previewRelease.await(3, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("Stalled preview");
            }
            return new JSONObject().put("ok", true).put("result", new JSONObject().put("contactId", 42).put("revision", "contact-version")
                    .put("displayName", "Alice").put("phones", new JSONArray().put(new JSONObject().put("suffix", "0123")))).toString();
        }
        if (args.length == 10 && args[5].equals("content://org.agentos.assistant.calls") && args[7].equals("resolve_call")) {
            return new JSONObject().put("ok",true).put("result",new JSONObject().put("number","+12025550123")
                    .put("contactName","Alice").put("numberMasked","****0123").put("numberSuffix","0123")).toString();
        }
        if (args.length == 10 && args[5].equals("content://org.agentos.assistant.calls") && args[7].equals("place_call")) {
            lastCallsRequest = new JSONObject(args[9]);
            if (!"real-ui-voucher".equals(lastCallsRequest.getJSONObject("confirmation").optString("voucher")))
                return new JSONObject().put("ok",false).put("code","CALLS_CONFIRMATION_REQUIRED").toString();
            callsPlaced++;
            return new JSONObject().put("ok",true).put("result",new JSONObject().put("placed",true)).toString();
        }
        if (args.length == 10 && args[5].equals("content://org.agentos.assistant.calls") && args[7].equals("get")) {
            return new JSONObject().put("ok", true).put("result", new JSONObject()
                    .put("contactName", "Alice").put("numberSuffix", "0123").put("presentation", "allowed")).toString();
        }
        if (args.length == 10 && args[5].equals("content://org.agentos.assistant.device-settings")
                && args[7].equals("location/dining_area") && args[9].equals("{}")) {
            if (locationFailure != null) throw locationFailure;
            return new JSONObject().put("ok", true).put("result", new JSONObject()
                    .put("pending", true).put("operationId", "dining-area")).toString();
        }
        if (args.length == 10 && args[5].equals("content://org.agentos.assistant.device-settings")
                && args[7].equals("operation/status") && "dining-area".equals(new JSONObject(args[9]).optString("operationId"))) {
            if (locationOutput.startsWith("TAKU_LOCATION_ERROR:"))
                return new JSONObject().put("ok", false).put("code", locationOutput.substring(20)).toString();
            return new JSONObject().put("ok", true).put("result", new JSONObject(locationOutput.substring(14))).toString();
        }
        if (args.length == 6 && args[4].equals("org.agentos.lab.PhoneLocationProbe") && "current".equals(args[5])) {
            if (locationFailure != null) throw locationFailure;
            if (locationOutput != null) return locationOutput;
        }
        if (args.length == 10 && args[7].equals("approval_event")) {
            if (new JSONObject(args[9]).getLong("eventId") != 25) return "{\"ok\":false,\"code\":\"CALENDAR_EVENT_NOT_FOUND\"}";
            return new JSONObject().put("ok", true).put("result", new JSONObject()
                    .put("title", "Project check-in").put("startIso", "2026-12-08T08:00:00Z").put("timezone", "UTC")).toString();
        }
        throw new UnsupportedOperationException();
    }
    static JSONObject contentResult(String output) { return new JSONObject(output); }
    static JSONObject control(JSONObject input) { return new JSONObject(); }
}
final class MemoryGen {
    static final java.util.List<JSONObject> events=new java.util.ArrayList<>();
    static void event(JSONObject event) { events.add(new JSONObject(event.toString())); }
    static volatile String owned="";
    static boolean owns(String thread) {return !owned.isEmpty()&&owned.equals(thread);}
    static JSONObject run(String kind,String input,String choice) throws Exception {throw new java.io.IOException("No title model on the host");}
}
final class ImeReplies { static JSONObject control(JSONObject input,int uid) { return new JSONObject(); } }
final class AudioConfigBridge { static void start() { throw new AssertionError("Audio service is outside this routing test"); } }
final class AppPermissionPolicy {
    static boolean isRootSocketAllowed(int uid) { throw new AssertionError("App permissions are outside this routing test"); }
    static JSONObject control(JSONObject input, int uid) { throw new AssertionError("App permissions are outside this routing test"); }
}
final class MatterBridge { static JSONObject control(JSONObject input) { throw new AssertionError("Matter service is outside this routing test"); } }
final class AudioBridge { static JSONObject control(JSONObject input) { throw new AssertionError("Audio commands are outside this routing test"); } }
final class DiningPollInput { static JSONObject control(JSONObject input) { throw new AssertionError("Dining input is covered by DiningBrokerTest"); } }
final class SystemAi {
    static final SystemAiSettings.Store SETTINGS = null;
    static JSONObject config() throws Exception { return new JSONObject().put("revision",1); }
    static void requireEnabled() {}
    static void settingsChanged() {}
    static JSONObject control(JSONObject input) { return new JSONObject(); }
    static JSONObject ui(JSONObject input) { throw new AssertionError("UI generation is outside this routing test"); }
    static final class NotSent extends java.io.IOException {}
}
final class PhoneExecutionScreens {
    static final class Admission {final long revision;Admission(long revision){this.revision=revision;}}
    /** Native Vault fills name these; the routing tests never reach a screen. */
    static final class Screen {final String screenKey="",generation="";final int displayId=0;}
    interface Action { JSONObject run(Screen screen)throws Exception; }
    interface Ledger {
        boolean agentAdmitted(String thread)throws Exception;
        Admission admission(String thread)throws Exception;
        boolean admissionCurrent(Admission grant)throws Exception;
        boolean turnStarted(String thread,Admission grant)throws Exception;
    }
}
final class DedicatedScreensOnDevice {
    static final DedicatedScreens shared = new DedicatedScreens();
    static DedicatedScreens shared() { return shared; }
}
final class DedicatedScreens implements PhoneExecutionScreens.Ledger {
    JSONObject browserLease(String thread, String turn) { throw new AssertionError("Browser leases require Android"); }
    enum Use { ACT }
    JSONObject actionTarget(String thread, String turn) { throw new AssertionError("Screen control requires Android"); }
    java.util.function.BooleanSupplier requireActionControl(String thread, String turn, PhoneExecutionScreens.Screen screen,
            JSONObject target) { throw new AssertionError("Screen control requires Android"); }
    JSONObject withScreen(String thread, String turn, Use use, String pkg, PhoneExecutionScreens.Action action) {
        throw new AssertionError("Screen input requires Android");
    }
    java.util.List<String> family=java.util.List.of("parent","child");
    private java.util.function.Predicate<String> fence=thread->false;
    void removalFence(java.util.function.Predicate<String> fence){this.fence=fence;}
    void observeRemovalThread(JSONObject thread){}
    java.util.Set<String> removalFamily(String root){java.util.Set<String> result=new java.util.LinkedHashSet<>(family);result.add(root);return result;}
    org.json.JSONArray removalResources(java.util.Set<String> sessions){
        org.json.JSONArray result=new org.json.JSONArray();
        for(String session:sessions)result.put(new JSONObject().put("session",session).put("resourceId",session));
        return result;
    }
    void removalCancelled(String thread){}
    void cleanupRemoval(JSONObject resource){gone.add(resource.getString("session"));}
    void forgetRemoved(java.util.Set<String> sessions){}
    long revision;boolean allowed=true,resumeRequired;
    public boolean agentAdmitted(String thread){return allowed&&!fence.test(thread);}
    public PhoneExecutionScreens.Admission admission(String thread)throws Exception {if(!allowed)throw new IOException("SCREEN_AGENT_PAUSED");return new PhoneExecutionScreens.Admission(revision);}
    public boolean admissionCurrent(PhoneExecutionScreens.Admission grant){return allowed&&grant!=null&&grant.revision==revision;}
    public boolean turnStarted(String thread,PhoneExecutionScreens.Admission grant){if(grant!=null?!admissionCurrent(grant):!allowed||resumeRequired)return false;resumeRequired=false;return true;}
    final java.util.Map<String,String> nativeTurns = new java.util.HashMap<>();
    final java.util.List<String> nativeCompletions = new java.util.ArrayList<>();
    void nativeTurnStarted(String thread,String turn) { nativeTurns.put(thread,turn); }
    final java.util.Set<String> handbackTurns = new java.util.HashSet<>();
    void nativeTurnStarted(String thread,String turn,boolean handback) { nativeTurnStarted(thread,turn); if(handback)handbackTurns.add(turn); }
    interface CloseDecision { void request(Runnable close); }
    Thread turnEnded(String thread,String turn,boolean successful,CloseDecision decision) {
        nativeCompletions.add(thread+" "+turn+" "+successful);
        nativeTurns.remove(thread,turn);
        return turnEnded(thread);
    }
    public JSONObject describe(String thread) {return new JSONObject().put("bound",false);}

    final java.util.List<String> turnsEnded = new java.util.concurrent.CopyOnWriteArrayList<>();
    Thread turnEnded(String thread) {
        turnsEnded.add(thread);
        return null;
    }
    /** Each session archived or deleted. */
    final java.util.List<String> gone = new java.util.concurrent.CopyOnWriteArrayList<>();
    Thread sessionGone(String thread) {
        gone.add(thread);
        return null;
    }
    void idleTimeout(long ms) {}
    /** Times Codex went away. */
    final java.util.concurrent.atomic.AtomicInteger codexGone = new java.util.concurrent.atomic.AtomicInteger();
    Thread codexGone() {
        codexGone.incrementAndGet();
        return null;
    }
    record ParentNote(String parent, String text) {}
    /** What a refused turn of each closed sub-agent tells its parent. */
    final java.util.Map<String, ParentNote> closed = new java.util.concurrent.ConcurrentHashMap<>();
    ParentNote closedNote(String thread) {
        return closed.get(thread);
    }
    /** Each card shown, as "thread text returnTo"; each card ended, by thread. */
    final java.util.List<String> asked = new java.util.concurrent.CopyOnWriteArrayList<>(),
            ended = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** What the next questionEnded returns. */
    volatile JSONObject handedOver;
    void asked(String thread, String text, String returnTo) {
        asked.add(thread + " " + text + " " + returnTo);
    }
    JSONObject questionEnded(String thread) {
        ended.add(thread);
        JSONObject note = handedOver;
        handedOver = null;
        return note;
    }
}
final class WorkspaceControl {
    static JSONObject control(JSONObject input){return new JSONObject();}
    static boolean isQuiescent(JSONObject runtime){throw new AssertionError("Workspace cleanup is outside this routing test");}
}
final class WorkspaceLaunch {
    static JSONObject launch(JSONObject input){throw new AssertionError("Workspace launch is outside this routing test");}
}
final class WorkspaceJevClose {
    static DedicatedScreens.CloseDecision forTurn(String thread,JSONObject completed){return close -> {};}
}
final class PhoneAppCatalog {
    static volatile int user;
    static int currentUser() { return user; }
    static JSONObject requireLaunchable(String pkg){return new JSONObject();}
    static JSONObject query(JSONObject input) { return new JSONObject(input.toString()).put("legacyCatalog",true); }
}
final class PluginCreator {static JSONObject catalogAdd(java.nio.file.Path path){return new JSONObject();}}
final class SkillCredentials {static JSONObject control(JSONObject input){return new JSONObject();}}
final class MagpieSettings {
    static android.os.Handler handler;
    static void schedule() {}
    static void migrate() { throw new AssertionError("Magpie migration is outside this routing test"); }
    static void migrate(SystemAiSettings.Store store, java.io.File source, java.io.File secretFile) { migrate(); }
    static void sync() { throw new AssertionError("Magpie sync is outside this routing test"); }
    static void sync(SystemAiSettings.Store store, java.io.File source, java.io.File secretFile) { sync(); }
    static JSONObject file(java.io.File file) { throw new AssertionError("Magpie secrets are outside this routing test"); }
    static void save(java.io.File file, JSONObject value) { throw new AssertionError("Magpie secrets are outside this routing test"); }
}

/** These tests route phone tools; unrelated credential endpoints must not execute. */
final class ByokProviders {
    JSONObject control(JSONObject input) {throw new AssertionError("BYOK is outside this routing test");}
}

final class TurnProcesses {
    static final String OWNER_ENV="TAKU_TEST_OWNER";
    TurnProcesses(String instance) {}
    void starting(String thread) {}
    void interrupting(String thread,String turn) {}
    JSONObject event(JSONObject event) {return null;}
    JSONObject workspaceProof(String thread) {return new JSONObject();}
    void close() {}
}
final class HarnessContext {
    interface PrepareHook {void accept(JSONObject request) throws Exception;}
    static PrepareHook prepareHook;
    static boolean auditIncomplete;
    static void prepare(CodexAppServer server,String thread,JSONObject request) throws Exception {if(prepareHook!=null)prepareHook.accept(request);}
    static void event(JSONObject event) {}
    static String background(String thread) {return "";}
    static JSONObject seed() {return new JSONObject().put("text","");}
    static void started(String thread,JSONObject seed) {}
    static void turnStarted(String thread,String turn,String task) {}
    static void turnEnded(String thread,String turn) {}
    static JSONObject read(String thread) {return new JSONObject();}
}
final class AgentSkills {
    static void refresh(CodexAppServer server,boolean force) {}
    static JSONObject readWhileRunning(String thread) {return new JSONObject();}
    static JSONObject control(CodexAppServer server,String method,JSONObject params) {return new JSONObject();}
    static JSONArray selected(String thread) {return new JSONArray();}
}
final class SkillUninstall {static void recover(CodexAppServer server) {}}
final class NotebookBridge {
    static volatile BiConsumer<JSONArray, Boolean> refreshHook;

    static void refreshReferenceGrants(JSONArray turns, boolean newestFirst) {
        BiConsumer<JSONArray, Boolean> hook = refreshHook;
        if (hook != null) hook.accept(turns, newestFirst);
    }
}

// The routing fixtures keep conversation activity persistence outside their scope.
final class ThreadActivity {
    static void forget(String thread) {}
    interface Reader {JSONObject read(String thread) throws Exception;}
    static java.util.List<JSONObject> pinnedBeyond(java.util.function.Predicate<String> listed, Reader reader, String provider) {return java.util.List.of();}
    static JSONObject pinToTop(String thread, boolean pin, long now) {return new JSONObject();}
    static void restored(String thread, long used, long stamped) {}
    static boolean replyPending(String thread) {return false;}
    static void restoreReply(String thread, String reply) {}
    static JSONObject fields(String thread, JSONObject row) {return row;}
    static void event(String method, JSONObject params, boolean named, long now, String reply) {}
    static boolean hasName(JSONObject thread) {return !thread.optString("name").isBlank();}
    static JSONObject markRead(String thread, long now) {
        throw new AssertionError("Thread activity is outside this fixture");
    }
}

/** The routing fixtures exercise Codex; ACP runs against the loopback fixture, except acpThreads' steers. */
final class RuntimeManager {
    static final java.util.Set<String> acpThreads = ConcurrentHashMap.newKeySet();
    static volatile boolean activeCodex = true;
    static boolean isActiveCodex() { return activeCodex; }
    static boolean isCodexThread(String threadId) { return !acpThreads.contains(threadId); }
    static boolean isAnyRuntimeReady() { return CodexAppServer.shared != null; }
    static String threadRuntimeId(String threadId) { return "codex"; }
    static JSONObject control(JSONObject input) { throw new AssertionError("Unexpected runtime control"); }
    static JSONObject createAcpThread() { throw new AssertionError("Unexpected ACP thread"); }
    static boolean hasAcpHistory() { return false; }
    static SessionRemovals.State acpRemovalState(String threadId) { throw new AssertionError("Unexpected ACP removal"); }
    static java.util.List<JSONObject> archivedAcpThreads() { return java.util.List.of(); }
    static void restoreAcpThreads() {}
    static boolean readyForThread(String threadId) { return isAnyRuntimeReady(); }
    static JSONObject readAcpThread(String threadId) { throw new AssertionError("Unexpected ACP read"); }
    static void requireAvailableAcpThread(String threadId) { throw new AssertionError("Unexpected ACP check"); }
    /** No ACP turn runs here. */
    static void stopAcpTurn(String threadId) {}
    static JSONObject controlAcpTurn(String method, JSONObject params) {
        if (method.equals("turn/steer") && acpThreads.contains(params.optString("threadId"))) return new JSONObject();
        throw new AssertionError("Unexpected ACP control");
    }
}

final class NativePollTask {
    static boolean interrupt(JSONObject params) { return false; }
}
