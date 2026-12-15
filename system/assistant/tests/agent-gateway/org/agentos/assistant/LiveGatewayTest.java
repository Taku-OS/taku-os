package org.agentos.assistant;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.json.JSONObject;

/** Live Talk's gateway rules: locked reads, the shared-screen policy and the `live/sendMessage` order. */
public final class LiveGatewayTest {
    private static void check(boolean condition, String label) { if (!condition) throw new AssertionError(label); }
    private interface Checked { void run() throws Exception; }
    private static void rejects(String code, Checked operation) throws Exception {
        try { operation.run(); }
        catch (IOException expected) { if (code.equals(expected.getMessage())) return; throw new AssertionError("Expected " + code, expected); }
        throw new AssertionError("Expected " + code);
    }
    private static JSONObject audio(Object allow) {
        JSONObject live = new JSONObject().put("profileId", "moss-live");
        if (allow != null) live.put("allowLockedReads", allow);
        return new JSONObject().put("live", live);
    }

    public static void main(String[] args) throws Exception {
        lockedReads();
        screenshotPolicy();
        sendOrder();
        concurrentReplay();
        System.out.println("PASS LiveGatewayTest: locked reads, shared-screen policy, reserve-then-store order and replays");
    }

    private static void lockedReads() throws Exception {
        check(!LiveGateway.INSTANCE.locked(false, true), "unlocked and screen on");
        check(LiveGateway.INSTANCE.locked(true, true) && LiveGateway.INSTANCE.locked(false, false), "keyguard or screen off is locked");
        check(LiveGateway.INSTANCE.locked(null, true) && LiveGateway.INSTANCE.locked(false, null), "an unknown state counts as locked");
        check(LiveGateway.INSTANCE.lockedReadsAllowed(audio(true)), "published true: allowed");
        check(!LiveGateway.INSTANCE.lockedReadsAllowed(audio(false)), "turned off: refused");
        check(!LiveGateway.INSTANCE.lockedReadsAllowed(audio(null)), "missing from the snapshot: refused");
        check(!LiveGateway.INSTANCE.lockedReadsAllowed(audio("true")), "a non-boolean value: refused");
        check(!LiveGateway.INSTANCE.lockedReadsAllowed(null), "a failed read: refused");

        long[] now = {1_000};
        int[] reads = {0};
        JSONObject[] published = {audio(true)};
        LiveGateway.LockedReads cache = new LiveGateway.LockedReads(() -> now[0], 10_000, () -> { reads[0]++; return published[0]; });
        check(cache.allowed(false) && reads[0] == 0, "unlocked: allowed without reading the setting");
        check(cache.allowed(true) && reads[0] == 1, "locked: read once");
        now[0] += 9_000;
        check(cache.allowed(true) && reads[0] == 1, "within the window: no second cross-process read");
        published[0] = audio(false);
        now[0] += 1_000;
        check(!cache.allowed(true) && reads[0] == 2, "after the window: read again, and turned off applies");
        check(cache.allowed(false), "unlocked again");
        published[0] = audio(true);
        check(cache.allowed(true) && reads[0] == 3, "a new lock reads afresh");
        cache.allowed(false);
        published[0] = null;
        check(!cache.allowed(true) && !cache.allowed(true) && reads[0] == 5, "a failed read refuses and is not kept");
        JSONObject snapshot = new JSONObject().put("taskId", "12").put("state", "running").put("terminal", false).put("needsUser", true)
                .put("cancellationRequested", false).put("turnId", "turn").put("stepCount", 3).put("pendingKey", "q1")
                .put("progress", "Waiting for user: Which card?").put("reply", "Booked").put("replyTruncated", false);
        JSONObject state = LiveGateway.INSTANCE.stateOnly(snapshot);
        check(!state.has("progress") && !state.has("reply") && !state.has("replyTruncated"), "no result, progress or question text: " + state);
        check(state.getString("state").equals("running") && state.getBoolean("needsUser") && state.getInt("stepCount") == 3
                && state.getBoolean("unlockRequired"), "state stays: " + state);
    }

    private static void screenshotPolicy() {
        Supplier<Boolean> ok = () -> LiveGateway.INSTANCE.screenshotAllowed(true, false, true, () -> "com.example.maps/.Main", pkg -> false);
        check(ok.get(), "an ordinary app on an unlocked, interactive screen");
        check(!LiveGateway.INSTANCE.screenshotAllowed(false, false, true, () -> "com.example.maps/.Main", pkg -> false), "screenshot setting off");
        check(!LiveGateway.INSTANCE.screenshotAllowed(true, true, true, () -> "com.example.maps/.Main", pkg -> false), "locked");
        check(!LiveGateway.INSTANCE.screenshotAllowed(true, null, true, () -> "com.example.maps/.Main", pkg -> false), "unknown keyguard");
        check(!LiveGateway.INSTANCE.screenshotAllowed(true, false, false, () -> "com.example.maps/.Main", pkg -> false), "screen off");
        check(!LiveGateway.INSTANCE.screenshotAllowed(true, false, true, () -> "com.paypal.android.p2pmobile/.Home", pkg -> false), "sensitive app in front");
        check(!LiveGateway.INSTANCE.screenshotAllowed(true, false, true, () -> "org.taku.vault", pkg -> false), "the vault in front");
        check(!LiveGateway.INSTANCE.screenshotAllowed(true, false, true, () -> "com.example.chat/.Main", pkg -> pkg.equals("com.example.chat")), "blocked for workspaces");
        check(!LiveGateway.INSTANCE.screenshotAllowed(true, false, true, () -> "Current app", pkg -> false), "unknown foreground");
        check(!LiveGateway.INSTANCE.screenshotAllowed(true, false, true, () -> { throw new IllegalStateException("no window"); }, pkg -> false), "foreground lookup failed");
        check(!LiveGateway.INSTANCE.screenshotAllowed(true, false, true, () -> "com.example.maps/.Main", pkg -> { throw new IllegalStateException("catalog"); }), "policy lookup failed");
    }

    /** Records each step; [submit] decides whether this call reserved the request. */
    private static final class Steps implements LiveGateway.ScreenSend<String> {
        final List<String> log = new ArrayList<>();
        final List<Boolean> allowed;
        interface Submit { JSONObject run(AgentGatewaySubmissions.Preflight store) throws Exception; }
        Submit submit = store -> { store.check(); return new JSONObject().put("state", "queued"); };
        Checked storeAction = () -> {};
        Steps(Boolean... allowed) { this.allowed = new ArrayList<>(List.of(allowed)); }
        public boolean allowed() { log.add("allowed"); return allowed.isEmpty() || allowed.remove(0); }
        public String decode() { log.add("decode"); return "image"; }
        public void recycle(String image) { log.add("recycle"); }
        public JSONObject submit(AgentGatewaySubmissions.Preflight store) throws Exception { log.add("reserve"); return submit.run(store); }
        public void store(String image) throws Exception { log.add("store"); storeAction.run(); }
        public void discard() { log.add("discard"); }
        public void withoutScreen() { log.add("withoutScreen"); }
        public void settle(JSONObject receipt) { log.add("settle:" + receipt.optString("state")); }
    }

    private static void sendOrder() throws Exception {
        Steps missing = new Steps();
        rejects("SCREENSHOT_UNAVAILABLE", () -> LiveGateway.INSTANCE.sendScreen(false, missing));
        check(missing.log.isEmpty(), "a missing descriptor is refused before anything runs: " + missing.log);
        Steps refused = new Steps(false);
        rejects("SCREENSHOT_UNAVAILABLE", () -> LiveGateway.INSTANCE.sendScreen(true, refused));
        check(refused.log.equals(List.of("allowed")), "a refused policy decodes nothing: " + refused.log);
        Steps changed = new Steps(true, false);
        rejects("SCREENSHOT_UNAVAILABLE", () -> LiveGateway.INSTANCE.sendScreen(true, changed));
        check(changed.log.equals(List.of("allowed", "decode", "allowed", "recycle")), "a policy change during decode reserves nothing: " + changed.log);

        Steps sent = new Steps();
        check(LiveGateway.INSTANCE.sendScreen(true, sent).getString("state").equals("queued"), "sent");
        check(sent.log.equals(List.of("allowed", "decode", "allowed", "reserve", "store", "recycle", "settle:queued")),
                "reserve, then store, then settle: " + sent.log);

        Steps replay = new Steps();
        replay.submit = store -> new JSONObject().put("state", "deliveryUnknown").put("replayed", true);
        LiveGateway.INSTANCE.sendScreen(true, replay);
        check(!replay.log.contains("store") && !replay.log.contains("discard") && replay.log.contains("recycle"),
                "a replay neither writes nor deletes the screenshot: " + replay.log);

        Steps reused = new Steps();
        reused.submit = store -> { throw new IOException("REQUEST_ID_REUSED"); };
        rejects("REQUEST_ID_REUSED", () -> LiveGateway.INSTANCE.sendScreen(true, reused));
        check(!reused.log.contains("discard"), "a conflicting request ID leaves the original screenshot: " + reused.log);

        Steps failed = new Steps();
        failed.submit = store -> { store.check(); throw new IOException("RECEIPT_SAVE_FAILED"); };
        rejects("RECEIPT_SAVE_FAILED", () -> LiveGateway.INSTANCE.sendScreen(true, failed));
        check(failed.log.equals(List.of("allowed", "decode", "allowed", "reserve", "store", "recycle", "discard")),
                "a screenshot this call wrote is discarded when the submission fails: " + failed.log);

        Steps unsaved = new Steps();
        unsaved.storeAction = () -> { throw new IOException("SCREENSHOT_UNAVAILABLE"); };
        JSONObject asText = LiveGateway.INSTANCE.sendScreen(true, unsaved);
        check(asText.getString("state").equals("queued") && unsaved.log.equals(List.of("allowed", "decode", "allowed", "reserve", "store",
                "discard", "withoutScreen", "recycle", "settle:queued")),
                "an unsaved screenshot after the reservation sends the request as text under the same ID: " + unsaved.log);
    }

    /** With the real receipt store: a concurrent replay never touches the file the first call is publishing. */
    private static void concurrentReplay() throws Exception {
        File root = Files.createTempDirectory("live-send-replay-").toFile();
        File screen = new File(root, "screen.png");
        AgentGatewaySubmissions store = new AgentGatewaySubmissions(new File(root, "receipts"));
        CountDownLatch publishing = new CountDownLatch(1), release = new CountDownLatch(1);
        int[] writes = {0}, discards = {0};
        class Send implements LiveGateway.ScreenSend<String> {
            final String image; final boolean first;
            Send(String image, boolean first) { this.image = image; this.first = first; }
            public boolean allowed() { return true; }
            public String decode() { return image; }
            public void recycle(String image) {}
            public JSONObject submit(AgentGatewaySubmissions.Preflight write) throws Exception {
                return store.submit("live-request", "thread", "What is on screen?", write, before -> {
                    if (first) { publishing.countDown(); check(release.await(10, TimeUnit.SECONDS), "released"); }
                    check(Files.readString(screen.toPath()).equals("first"), "the published screenshot is the reserving call's");
                    before.persist("700");
                    return "700";
                });
            }
            public void store(String image) throws Exception { writes[0]++; Files.writeString(screen.toPath(), image); }
            public void discard() { discards[0]++; screen.delete(); }
            public void withoutScreen() {}
            public void settle(JSONObject receipt) { if (receipt.optString("state").equals("notSent")) discard(); }
        }
        FutureTask<JSONObject> first = new FutureTask<>(() -> LiveGateway.INSTANCE.sendScreen(true, new Send("first", true)));
        new Thread(first).start();
        check(publishing.await(10, TimeUnit.SECONDS), "first call publishing");
        JSONObject replay = LiveGateway.INSTANCE.sendScreen(true, new Send("second", false));
        check(replay.getBoolean("replayed") && replay.getString("state").equals("deliveryUnknown"), "the replay sees the request in flight: " + replay);
        check(writes[0] == 1 && discards[0] == 0 && Files.readString(screen.toPath()).equals("first"), "the replay left the screenshot alone");
        release.countDown();
        JSONObject sent = first.get(10, TimeUnit.SECONDS);
        check(sent.getString("state").equals("queued") && sent.getString("taskId").equals("700"), "the first call publishes: " + sent);
        JSONObject later = LiveGateway.INSTANCE.sendScreen(true, new Send("third", false));
        check(later.getBoolean("replayed") && later.getString("state").equals("queued") && writes[0] == 1,
                "a later replay resolves to the published task, not deliveryUnknown: " + later);
    }
}
