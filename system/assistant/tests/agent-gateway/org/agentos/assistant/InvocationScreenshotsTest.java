package org.agentos.assistant;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Whether a composer message carries the invocation screenshot, as frozen into the request that
 * ComposerState reserves. The image is a string and saving it is simulated, so every outcome
 * (saved, failed, nothing to save) runs on the host; files and decoding stay on Android.
 */
public final class InvocationScreenshotsTest {
    private static final String THREAD = "00000000-0000-4000-8000-000000000001";
    private static final String A = "00000000-0000-4000-8000-0000000000a1";
    private static final String B = "00000000-0000-4000-8000-0000000000b2";
    private static final String R1 = "00000000-0000-4000-8000-000000000101";
    private static final String R2 = "00000000-0000-4000-8000-000000000102";
    private static final String R3 = "00000000-0000-4000-8000-000000000103";
    private static final long MAX_AGE = 120_000L;
    private static final long[] NOW = {1_000_000L};
    private static final List<String> SAVED = new ArrayList<>();
    private static boolean saveSucceeds = true;
    private static boolean screenshotsAllowed = true;
    private static final kotlin.jvm.functions.Function0<Boolean> ALLOWED = () -> screenshotsAllowed;

    public static void main(String[] args) throws Exception {
        InvocationScreenshots<String> shots = shots();
        text(send(shots, R1, null, true), "no invocation at all: the message goes as text");

        shots = shots();
        capture(shots, null, false, "screen");
        int before = SAVED.size();
        text(send(shots, R1, null, false), "switch off and no grant: text");
        check(SAVED.size() == before, "switch off and no grant: nothing is saved");
        attached(send(shots, R2, null, true), R2, "switch on with a fresh capture: the screenshot goes with the message");
        check(!shots.current(ALLOWED).getGrant().getAvailable(), "a message without invocationId touches no grant");

        shots = shots();
        capture(shots, null, false, "screen");
        NOW[0] += MAX_AGE;
        attached(send(shots, R1, null, true), R1, "a capture exactly two minutes old is still attached");
        NOW[0] += 1;
        text(send(shots, R2, null, true), "switch on with an expired capture: the frozen options say text, with no screenshot ID or foreground");

        shots = shots();
        capture(shots, A, true, "screen");
        screenshotsAllowed = false;
        text(send(shots, R1, A, true), "screenshots turned off: text");
        screenshotsAllowed = true;
        check(shots.current(ALLOWED) == null, "turning screenshots off drops the held capture and its grant");

        shots = shots();
        String token = shots.begin(NOW[0], null, false);
        shots.receive(token, "Bank", true, () -> { throw new AssertionError("a sensitive foreground is never decoded"); });
        text(send(shots, R1, null, true), "a sensitive app was in front: text");
        shots = shots();
        capture(shots, null, false, null);
        text(send(shots, R1, null, true), "screenshots were off when the capture arrived: text");

        shots = shots();
        capture(shots, B, true, "previous screen");
        text(send(shots, R1, A, true), "another invocation's capture never goes with this overlay's message");
        capture(shots, A, true, "screen");
        check(!shots.grantPending(ALLOWED), "the invocation that sent first forfeits its grant");

        shots = shots();
        shots.begin(NOW[0], A, true);
        text(send(shots, R1, A, true), "the overlay's own capture has not arrived yet: text");
        check(!shots.current(ALLOWED).getGrant().getAvailable(), "that invocation loses its grant");

        shots = shots();
        text(send(shots, R1, A, false), "no capture held for the overlay's invocation: text");
        capture(shots, A, true, "screen");
        check(!shots.grantPending(ALLOWED), "a capture arriving after the message no longer carries the grant");
        text(send(shots, R2, A, false), "and the next message with the switch off stays text");

        shots = shots();
        capture(shots, A, true, "screen");
        attached(send(shots, R1, A, false), R1, "the power-key grant attaches the screenshot with the switch off");
        check(R1.equals(shots.current(ALLOWED).getGrant().getClaimedBy()), "the message holds the grant while it is delivered");
        text(send(shots, R2, A, false), "a grant held by another request: text with the switch off");
        attached(send(shots, R3, A, true), R3, "the switch on still attaches it");
        check(R1.equals(shots.current(ALLOWED).getGrant().getClaimedBy()), "without taking the other request's grant");

        shots = shots();
        capture(shots, A, true, "screen");
        NOW[0] += MAX_AGE + 1;
        text(send(shots, R1, A, false), "an expired capture with its grant: text");
        check(shots.current(ALLOWED).getGrant().getPending(), "the grant is not claimed by a message that cannot carry it");

        shots = shots();
        capture(shots, A, true, "screen");
        saveSucceeds = false;
        text(send(shots, R1, A, false), "the screenshot could not be saved: text, never an error");
        saveSucceeds = true;
        check(R1.equals(shots.current(ALLOWED).getGrant().getClaimedBy()), "the text message keeps the grant it claimed");
        text(send(shots, R2, A, false), "no other message takes it meanwhile");
        shots.settle(R1, "deliveryUnknown");
        text(send(shots, R2, A, false), "an unknown delivery keeps it for a retry of the same request");
        shots.settle(R1, "accepted");
        text(send(shots, R3, A, false), "once the text message is sent, the next message with the switch off carries no screen");

        shots = shots();
        capture(shots, A, true, "screen");
        saveSucceeds = false;
        text(send(shots, R1, A, false), "save failed again");
        saveSucceeds = true;
        shots.settle(R1, "notSent");
        attached(send(shots, R2, A, false), R2, "the text message was not sent: the retry carries the screenshot");

        shots = shots();
        capture(shots, A, true, "screen");
        saveSucceeds = false;
        text(send(shots, R1, A, false), "save failed before the request was stored");
        saveSucceeds = true;
        shots.release(R1);
        check(shots.grantPending(ALLOWED), "discarding the unstored request returns the grant");

        shots = shots();
        token = shots.begin(NOW[0], A, true);
        shots.receive(token, "com.whatsapp/.HomeActivity", false, () -> "chat");
        before = SAVED.size();
        text(send(shots, R1, A, true, "用我常用的表情包做一个娃娃机"), "a sticker claw request over WhatsApp: text");
        check(SAVED.size() == before, "the WhatsApp conversation is never saved for it");
        check(R1.equals(shots.current(ALLOWED).getGrant().getClaimedBy()), "the sticker claw request still holds the grant it spends");
        System.out.println("PASS InvocationScreenshotsTest");
    }

    private static InvocationScreenshots<String> shots() {
        return new InvocationScreenshots<>(MAX_AGE, () -> NOW[0]);
    }

    /** Begins and receives an invocation captured now; [image] null is a capture without a screen. */
    private static void capture(InvocationScreenshots<String> shots, String id, boolean auto, String image) {
        String token = shots.begin(NOW[0], id, auto);
        shots.receive(token, "Maps", false, () -> image);
    }

    /** Reserves a message through ComposerState and returns the options frozen into the request. */
    private static JSONObject send(InvocationScreenshots<String> shots, String requestId, String invocationId, boolean switchOn)
            throws Exception {
        return send(shots, requestId, invocationId, switchOn, "What is on screen?");
    }

    private static JSONObject send(InvocationScreenshots<String> shots, String requestId, String invocationId, boolean switchOn,
            String prompt) throws Exception {
        MemoryPreferences prefs = new MemoryPreferences();
        prefs.edit().putBoolean("includeScreenshot", switchOn).commit();
        String revision = ComposerState.write(prefs, THREAD, "", prompt).getString("revision");
        JSONObject input = new JSONObject().put("threadId", THREAD).put("action", "sendMessage")
                .put("revision", revision).put("requestId", requestId).put("attachmentIds", new JSONArray());
        return ComposerState.INSTANCE.reserveSubmission(prefs, input, (thread, options) -> {
            shots.reserve(requestId, options, invocationId, prompt, ALLOWED, image -> {
                if (saveSucceeds) SAVED.add(requestId + ":" + image);
                return saveSucceeds;
            });
            return kotlin.Unit.INSTANCE;
        }).getFirst().getJSONObject("options");
    }

    private static void text(JSONObject options, String message) {
        check(!options.getBoolean("includeScreenshot") && !options.has("invocationScreenshot")
                && !options.has("invocationForeground"), message);
    }

    private static void attached(JSONObject options, String requestId, String message) {
        check(options.getBoolean("includeScreenshot") && requestId.equals(options.getString("invocationScreenshot"))
                && "Maps".equals(options.getString("invocationForeground"))
                && SAVED.get(SAVED.size() - 1).startsWith(requestId + ":"), message);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
