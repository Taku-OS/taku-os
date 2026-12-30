package org.agentos.assistant;

import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.agentos.lab.SensitiveActionConfirmation;
import org.json.JSONObject;

public final class QuickActionsLogicTest {
    private static int checks;
    private static final String DIGEST = "a".repeat(64);
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Work { void run() throws Exception; }
    private static void fails(String code, Work work) throws Exception {
        try { work.run(); throw new AssertionError("Expected " + code); }
        catch (IllegalArgumentException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    public static void main(String[] ignored) throws Exception {
        for (String secret : new String[]{"Your verification code is 123456", "验证码 112233", "code 123 456", "123456", "١٢٣٤٥٦", "123 456", "A1B2C3", "api_key=abcdefghij",
                "password=hunter2", "bearer abcdef", "sk-abcdefghijklmnopqrstuvwxyz", "ghp_abcdefgh12345", "client_secret=secret",
                "API\u200b_KEY=abc", "ｐａｓｓｗｏｒｄ=abc", "safe".repeat(5000) + " OTP 1234"})
            check(QuickActionsLogic.secret(secret), "Redact complete OTP/credential text");
        for (String safe : new String[]{"Buy milk", "你好，明天见", "https://example.org/notes", "Meeting at 3 PM"})
            check(!QuickActionsLogic.secret(safe), "Safe text remains readable");
        check(QuickActionsLogic.truncate("abc😀z", 4).equals("abc"), "Never split surrogate pair");
        check(QuickActionsLogic.display("a\n\u202eb").equals("a\\u000a\\u202eb"), "Approval escapes controls and bidi");
        check(QuickActionsLogic.title(" ../ hello\\world/\n ", 1).equals("hello world"), "Safe filename title");
        check(QuickActionsLogic.title("A?B:C",1).equals("A B C")&&QuickActionsLogic.title("汉".repeat(100),1)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8).length<=251,"Sanitize MediaStore name before approval");
        check(QuickActionsLogic.title("../", 42).equals("ScreenRecording_42"), "Frozen deterministic default");
        check(QuickActionsLogic.arguments("screen_record_start", Map.of(), false).get("maxDurationSeconds").equals(30), "Default 30 seconds");
        for (Object bad : new Object[]{0, -1, 181, 3600, 1.5, "30", true})
            fails("INVALID_MAX_DURATION", () -> QuickActionsLogic.arguments("screen_record_start", Map.of("maxDurationSeconds", bad), false));
        for (Object bad : new Object[]{0, -1, 1.2, "1", true})
            fails("INVALID_MEDIA_ID", () -> QuickActionsLogic.arguments("wallpaper_set", Map.of("mediaId", bad), false));
        fails("INVALID_TARGET", () -> QuickActionsLogic.arguments("wallpaper_set", Map.of("mediaId", 1, "target", "all"), false));
        fails("INVALID_TEXT", () -> QuickActionsLogic.arguments("clipboard_set", Map.of("text", ""), false));
        fails("INVALID_TEXT", () -> QuickActionsLogic.arguments("clipboard_set", Map.of("text", "x".repeat(16385)), false));
        fails("INVALID_ARGUMENT", () -> QuickActionsLogic.arguments("clipboard_set", Map.of("text", "x", "sensitive", "true"), false));
        fails("INVALID_TEXT", () -> QuickActionsLogic.arguments("clipboard_set", Map.of("text", "\ud800"), false));
        fails("INVALID_LABEL", () -> QuickActionsLogic.arguments("clipboard_set", Map.of("text", "x", "label", "x".repeat(101)), false));
        fails("INVALID_SESSION_ID", () -> QuickActionsLogic.arguments("screen_record_stop", Map.of("sessionId", "x\n"), false));
        for (String field : new String[]{"confirmation", "approved", "imageSha256", "displayName", "path"})
            fails("INVALID_ARGUMENT", () -> QuickActionsLogic.arguments("wallpaper_set", Map.of("mediaId", 1, field, "x"), false));
        fails("QUICK_ACTIONS_ACTION_UNSUPPORTED", () -> QuickActionsLogic.arguments("unknown", Map.of(), false));
        byte[] png = new byte[24]; byte[] magic = {(byte)137,80,78,71,13,10,26,10}; System.arraycopy(magic,0,png,0,8);
        check(QuickActionsLogic.png(png), "PNG header accepted"); png[7] = 0; check(!QuickActionsLogic.png(png), "PNG rejects bad signature");
        byte[] mp4 = new byte[24]; mp4[3]=24; mp4[4]='f';mp4[5]='t';mp4[6]='y';mp4[7]='p';
        check(QuickActionsLogic.mp4(mp4,24), "ftyp box accepted"); check(!QuickActionsLogic.mp4(mp4,20), "Truncated MP4 rejected");
        mp4[3]=1;check(!QuickActionsLogic.mp4(mp4,24), "Malformed ftyp size rejected");
        for (String method : new String[]{"screen_record_start", "consume_screen_record_voucher", "wallpaper_set"}) {
            fails("QUICK_ACTIONS_CONFIRMATION_REQUIRED", () -> QuickActionsStore.call(null, method, new JSONObject()));
            fails("QUICK_ACTIONS_CONFIRMATION_REQUIRED", () -> QuickActionsStore.call(null, method,
                    new JSONObject().put("confirmation", new JSONObject().put("voucher", "forged"))));
        }
        for (String action : new String[]{"screen_record_start", "wallpaper_set"}) {
            JSONObject args = action.equals("screen_record_start") ? new JSONObject().put("action",action).put("title","Exact title").put("maxDurationSeconds",30)
                        .put("withAudio",false).put("relativePath","Movies/ScreenRecordings/")
                    : new JSONObject().put("action",action).put("mediaId",42).put("target","both").put("imageSha256", DIGEST)
                        .put("relativePath","Pictures/").put("volumeName","external_primary").put("generationModified",7).put("displayName","Image.png")
                        .put("mimeType","image/png").put("width",128).put("height",256);
            String decision = UiConfirmationVouchers.phoneApprovalDecision(new JSONObject().put("tool","taku_phone.quick_actions").put("arguments",args));
            String token = UiConfirmationVouchers.issue("card", "thread", "turn", decision);
            JSONObject input = new JSONObject().put("confirmation", new JSONObject().put("key","card").put("threadId","thread").put("turnId","turn").put("voucher",token));
            Map<String,Object> edits = action.equals("screen_record_start")
                    ? Map.of("title","Different","maxDurationSeconds",31)
                    : Map.of("target","lock","volumeName","other","generationModified",8,"relativePath","Other/","displayName","renamed.png",
                            "mimeType","image/jpeg","width",129,"height",257,"imageSha256","b".repeat(64));
            for (var change : edits.entrySet()) {
                JSONObject altered = new JSONObject(args.toString()).put(change.getKey(),change.getValue());
                String different = UiConfirmationVouchers.quickActionDecision(action,altered);
                fails("QUICK_ACTIONS_CONFIRMATION_REQUIRED", () -> QuickActionsStore.consumeConfirmation(input,different));
            }
            for (String field : action.equals("screen_record_start") ? new String[]{"withAudio","relativePath"} : new String[]{"generationModified","mimeType"}) {
                JSONObject invalid = new JSONObject(args.toString()).put(field, true);
                fails("QUICK_ACTIONS_CONFIRMATION_REQUIRED", () -> UiConfirmationVouchers.quickActionDecision(action,invalid));
            }
            JSONObject wrongTurn = new JSONObject(input.toString()); wrongTurn.getJSONObject("confirmation").put("turnId","other");
            fails("QUICK_ACTIONS_CONFIRMATION_REQUIRED", () -> QuickActionsStore.consumeConfirmation(wrongTurn,decision));
            AtomicInteger accepted = new AtomicInteger(), unexpected = new AtomicInteger(); CountDownLatch start = new CountDownLatch(1);
            ArrayList<Thread> workers = new ArrayList<>();
            for (int i=0;i<12;i++) { Thread worker = new Thread(() -> { try { start.await(); QuickActionsStore.consumeConfirmation(input,decision); accepted.incrementAndGet(); }
                catch (IllegalArgumentException expected) { if (!"QUICK_ACTIONS_CONFIRMATION_REQUIRED".equals(expected.getMessage())) unexpected.incrementAndGet(); }
                catch (Exception failure) { unexpected.incrementAndGet(); } }); workers.add(worker); worker.start(); }
            start.countDown(); for (Thread worker:workers) worker.join();
            check(accepted.get()==1&&unexpected.get()==0,"Exactly one voucher consumer under concurrency: "+action);
            fails("QUICK_ACTIONS_CONFIRMATION_REQUIRED", () -> QuickActionsStore.consumeConfirmation(input,decision));
        }
        fails("QUICK_ACTIONS_CONFIRMATION_REQUIRED", () -> SensitiveActionConfirmation.screenRecordStartDecision("title",181,false,"Movies/ScreenRecordings/"));
        fails("QUICK_ACTIONS_CONFIRMATION_REQUIRED", () -> SensitiveActionConfirmation.screenRecordStartDecision("title",30,false,"Movies/Other/"));
        System.out.println("QuickActionsLogicTest: " + checks + " checks passed");
    }
}
