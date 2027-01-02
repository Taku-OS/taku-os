package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import java.time.Instant;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The Android device sources (screenshot, file_download, sms, device_context, missed_call), sender
 * selectors on bindings, and server-side proposal snooze, through the same entry points the device
 * uses: the native `proactiveEventSource` op, the user surface, the agent tool and the bus timer.
 */
public final class ProactiveNativeSourcesTest {
    private static int checks;
    static final String A = ProactiveEventBusTest.A, B = ProactiveEventBusTest.B;
    static final String ASSISTANT = ProactiveEventSources.ASSISTANT_APP, MEMORY = ProactiveEventSources.MEMORY_APP;
    static final String[] DEVICE_SOURCES = {"screenshot", "file_download", "sms", "device_context", "missed_call"};

    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }

    static void rejects(String code, ProactiveEventBusTest.Action action) throws Exception {
        try { action.run(); }
        catch (IllegalArgumentException | IllegalStateException | SecurityException expected) {
            check(expected.getMessage() != null && expected.getMessage().startsWith(code), "Expected " + code + " got " + expected.getMessage());
            return;
        }
        throw new AssertionError("Expected rejection " + code);
    }

    static ProactiveEvents open(File root) throws Exception {
        ProactiveEventsTest.clock.set(Instant.parse("2026-12-04T01:00:00Z").toEpochMilli());
        return ProactiveEventsTest.open(root);
    }

    static long now() { return ProactiveEventsTest.clock.get(); }

    static void advance(long ms) { ProactiveEventsTest.clock.addAndGet(ms); }

    static JSONObject set(ProactiveEvents events, JSONObject spec) throws Exception {
        return events.control(new JSONObject(spec.toString()).put("action", "set")).getJSONObject("binding");
    }

    static JSONObject bind(ProactiveEvents events, String thread, String source, String key) throws Exception {
        return set(events, new JSONObject().put("threadId", thread).put("source", source).put("matchKey", key).put("authorization", "preauthorized"));
    }

    static JSONObject produce(ProactiveEvents events, String source, JSONObject fields) throws Exception {
        return ProactiveEventSourcesTest.produce(events, ASSISTANT, source, fields);
    }

    static JSONObject payload(ProactiveEvents events, String eventId) throws Exception { return ProactiveEventSourcesTest.payload(events, eventId); }

    static int stored(ProactiveEvents events) throws Exception { return events.bus.snapshot().getJSONArray("events").length(); }

    static JSONObject lastEvent(ProactiveEvents events) throws Exception {
        JSONArray all = events.bus.snapshot().getJSONArray("events");
        return all.getJSONObject(all.length() - 1);
    }

    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("taku-native-sources-test").toFile();
        try {
            registryAndBoundary(new File(root, "boundary"));
            screenshot(new File(root, "screenshot"));
            fileDownload(new File(root, "download"));
            oneTimeCodeFilter();
            sms(new File(root, "sms"));
            missedCall(new File(root, "call"));
            deviceContext(new File(root, "device"));
            notificationSelectors(new File(root, "selectors"));
            proposalSnooze(new File(root, "snooze"));
        } finally {
            ProactiveEventsTest.delete(root);
        }
        System.out.println("ProactiveNativeSourcesTest: " + checks + " checks passed");
    }

    /** Registry, producer identity, anti-forgery and the user-only binding boundary for all five device sources. */
    static void registryAndBoundary(File root) throws Exception {
        ProactiveEvents events = open(root);
        JSONArray sources = events.control(new JSONObject().put("action", "status")).getJSONArray("firstPartySources");
        JSONObject byName = new JSONObject();
        for (int i = 0; i < sources.length(); i++) byName.put(sources.getJSONObject(i).getString("source"), sources.getJSONObject(i));
        for (String source : DEVICE_SOURCES) {
            JSONObject row = byName.getJSONObject(source);
            check(row.getJSONArray("producers").length() == 1 && row.getJSONArray("producers").getString(0).equals(ASSISTANT), source + " comes only from the Assistant");
            check(row.getString("bindableBy").equals("user"), source + " is bound by the user only");
            check(ProactiveEventSources.userGrantOnly(source), source + " is a private reserved source");
        }
        check(byName.getJSONObject("notification").getJSONArray("selectors").length() == 4 && byName.getJSONObject("sms").has("selectors")
                && byName.getJSONObject("missed_call").getJSONArray("senderGrantKeys").getString(0).equals("unknown"), "Selector support is listed");
        for (String source : DEVICE_SOURCES) bind(events, A, source, "*");
        for (String source : DEVICE_SOURCES) {
            // The generic surface cannot forge them, other Taku producers cannot publish them, and nobody else can.
            rejects("EVENT_SOURCE_RESERVED", () -> events.control(new JSONObject().put("action", "publish").put("source", source).put("matchKey", "x").put("payload", new JSONObject())));
            rejects("EVENT_PRODUCER_NOT_AUTHORIZED", () -> ProactiveEventSourcesTest.produce(events, MEMORY, source, new JSONObject()));
            rejects("EVENT_PRODUCER_NOT_AUTHORIZED", () -> ProactiveEventSourcesTest.produce(events, "com.evil.app", source, new JSONObject()));
            rejects("EVENT_PRODUCER_NOT_AUTHORIZED", () -> ProactiveEventSourcesTest.produce(events, ProactiveEventSources.BROKER, source, new JSONObject()));
            rejects("EVENT_SOURCE_RESERVED", () -> events.bus.publish(ProactiveEventBus.Producer.thread(B), source, "x", "", new JSONObject()));
            // An agent cannot grant itself these feeds: not as a binding, a silent buffer or a one-shot wait.
            rejects("EVENT_SOURCE_USER_GRANT_REQUIRED", () -> events.tool(B, new JSONObject().put("action", "subscribe").put("source", source).put("matchKey", "*")));
            rejects("EVENT_SOURCE_USER_GRANT_REQUIRED", () -> events.tool(B, new JSONObject().put("action", "subscribe").put("source", source).put("matchKey", "*").put("cadence", "silent_buffer")));
            rejects("EVENT_SOURCE_USER_GRANT_REQUIRED", () -> events.tool(B, new JSONObject().put("action", "wait").put("source", source).put("matchKey", "*").put("timeoutSeconds", 600)));
        }
        check(stored(events) == 0, "Nothing forged was stored");
        check(ProactiveEvents.definition().getString("description").contains("missed_call carry the user's private data"), "The agent tool names the private device sources");
    }

    static JSONObject shot(long id, String path, String owner, String app) throws Exception {
        JSONObject fields = new JSONObject().put("mediaId", id).put("displayName", "Screenshot_20261204-090000.png").put("relativePath", path)
                .put("takenAt", now()).put("width", 1080).put("height", 2400).put("sizeBytes", 512_000).put("ownerPackage", owner);
        if (app != null) fields.put("appPackage", app);
        return fields;
    }

    static void albumPhoto(File root) throws Exception {
        ProactiveEvents events = open(root);
        check(!events.albumPhotoEnabled().getBoolean("enabled"), "photo producer can skip scans without a binding");
        JSONObject binding = set(events, new JSONObject().put("threadId", A).put("source", "album_photo").put("matchKey", "*")
                .put("authorization", "proposal").put("permissionMode", "ask").put("label", "Higgsfield estimate 1 credit, cap 1").put("instructions", "Run taku-higgsfield after confirmation; re-quote before spending."));
        JSONObject fields = shot(200, "DCIM/Camera/", "com.android.camera", null);
        check(events.albumPhotoEnabled().getBoolean("enabled"), "photo producer sees the enabled binding");
        JSONObject first = produce(events, "album_photo", fields);
        check(first.getInt("deliveries") == 1, "camera creates one private delivery");
        JSONObject saved = payload(events, first.getString("eventId"));
        check(saved.getString("uri").equals("content://media/external/images/media/200") && !saved.has("appPackage"), "canonical photo URI, metadata only");
        check(lastEvent(events).getString("matchKey").equals("camera"), "camera key");
        check(produce(events,"album_photo",fields).getBoolean("duplicate"), "repeat photo deduplicates");
        check(ProactiveEventSources.albumPhoto(shot(201,"Pictures/Imported/","com.example.photos",null)).matchKey().equals("album"), "album key");
        for (String owner : new String[]{"org.agentos.assistant","org.taku.camera"})
            check(ProactiveEventSources.albumPhoto(shot(202,"DCIM/Camera/",owner,null)).skip().equals("taku_self"),"self loop guard");
        check(ProactiveEventSources.albumPhoto(shot(202,"Pictures/", "com.chase.sig.android",null)).skip().equals("sensitive_app"),"sensitive owner");
        check(ProactiveEventSources.albumPhoto(shot(202,"Pictures/Screenshots/","com.example.app",null)).skip().equals("screenshot"),"screenshots excluded");
        check(ProactiveEventSources.albumPhoto(fields.put("pending",true)).skip().equals("pending"),"pending excluded");
        fields.remove("pending"); fields.put("displayName","X".repeat(10000)).put("relativePath","X".repeat(10000)).put("width",-1);
        JSONObject clipped = ProactiveEventSources.albumPhoto(fields).payload();
        check(clipped.getString("displayName").length()<=120 && clipped.getString("relativePath").length()<=120 && clipped.getInt("width")==0 && clipped.toString().length()<8192,"bounded safe schema");
        rejects("EVENT_FIELD_INVALID",()->ProactiveEventSources.albumPhoto(new JSONObject().put("mediaId",0)));
        ProactiveEventsTest.tick(events);
        JSONObject proposal = events.control(new JSONObject().put("action","proposals")).getJSONArray("proposals").getJSONObject(0);
        check(proposal.getString("kind").equals("proposal"),"photo produces confirmation not autonomous generation");
        check(ProactiveEventJobs.proposalMessage(proposal).contains("estimate 1 credit"),"proposal displays owner credit estimate without interpreting payload");
        JSONObject agentWake = new JSONObject(proposal.toString());
        agentWake.getJSONObject("binding").put("createdBy", "agent").put("label", "Untrusted estimate");
        check(!ProactiveEventJobs.proposalMessage(agentWake).contains("Untrusted estimate"), "agent labels are omitted from approvals");
        File job = ProactiveEventsTest.task(root, proposal.getString("taskId"));
        check(!new File(job,"ready").exists(), "no work or spending before confirmation");
        check(ProactiveEventsTest.read(new File(job,"state.json")).getString("message").contains("estimate 1 credit"), "materialized card and notification show estimate");
        events.control(new JSONObject().put("action","confirm").put("taskId",proposal.getString("taskId")).put("permissionMode","ask").put("expectedRevision",proposal.getJSONObject("binding").getLong("revision")));
        check(new File(job,"ready").exists() && ProactiveEventsTest.read(new File(job,"request.json")).getString("permissionMode").equals("ask"), "confirmation queues ordinary approval-gated work");
    }

    static void screenshot(File root) throws Exception {
        ProactiveEvents events = open(root);
        bind(events, A, "screenshot", "*");
        JSONObject first = produce(events, "screenshot", shot(101, "Pictures/Screenshots/", "com.android.systemui", "com.example.maps").put("appLabel", "Maps"));
        check(first.getInt("deliveries") == 1, "A new screenshot is published");
        JSONObject stored = payload(events, first.getString("eventId"));
        check(stored.getLong("mediaId") == 101 && stored.getString("uri").equals("content://media/external/images/media/101") && stored.getInt("width") == 1080
                && stored.getInt("height") == 2400 && stored.getLong("sizeBytes") == 512_000 && stored.getString("appPackage").equals("com.example.maps")
                && stored.getString("appLabel").equals("Maps") && stored.getString("displayName").startsWith("Screenshot_"), "Metadata only: id, URI, name, size, dimensions, app");
        check(!stored.has("pixels") && !stored.has("text"), "No image content");
        check(lastEvent(events).getString("matchKey").equals("com.example.maps") && lastEvent(events).getString("dedupeKey").equals("shot:101"), "Keyed by captured app, deduplicated by media ID");
        check(produce(events, "screenshot", shot(101, "Pictures/Screenshots/", "com.android.systemui", "com.example.maps")).getBoolean("duplicate"), "The same media row is one event");
        int before = stored(events);
        check(produce(events, "screenshot", shot(102, "Pictures/Screenshots/", "org.agentos.notebook", null)).getString("reason").equals("taku_self"), "Taku's own captures are skipped");
        check(produce(events, "screenshot", shot(103, "Pictures/Screenshots/", "com.android.systemui", "org.agentos.assistant")).getString("reason").equals("taku_self"), "Screenshots of Taku itself are skipped");
        check(produce(events, "screenshot", shot(104, "Pictures/Screenshots/", "com.android.systemui", "com.android.keychain")).getString("reason").equals("sensitive_app"), "Screenshots of sensitive apps are skipped");
        check(produce(events, "screenshot", shot(105, "DCIM/Camera/", "com.android.camera", null)).getString("reason").equals("not_screenshot"), "Camera photos are not screenshots");
        check(stored(events) == before, "Skipped screenshots store nothing");
        JSONObject unknown = produce(events, "screenshot", shot(106, "Pictures/Screenshots/", "com.android.systemui", null).put("displayName", "N".repeat(5000)));
        check(unknown.getInt("deliveries") == 1 && lastEvent(events).getString("matchKey").equals("unknown_app")
                && payload(events, unknown.getString("eventId")).getString("displayName").length() <= ProactiveEventSources.MAX_NAME, "Unknown app keyed unknown_app, long names clipped");
        rejects("EVENT_FIELD_INVALID", () -> produce(events, "screenshot", new JSONObject().put("relativePath", "Pictures/Screenshots/")));
    }

    static JSONObject download(long id, String name, String mime, long size, String owner) throws Exception {
        return new JSONObject().put("mediaId", id).put("displayName", name).put("mimeType", mime).put("sizeBytes", size)
                .put("relativePath", "Download/").put("addedAt", now()).put("ownerPackage", owner);
    }

    static void fileDownload(File root) throws Exception {
        ProactiveEvents events = open(root);
        bind(events, A, "file_download", "*");
        bind(events, B, "file_download", "pdf");
        JSONObject pdf = produce(events, "file_download", download(201, "invoice-2026-11.pdf", "application/pdf", 88_000, "com.android.providers.downloads"));
        check(pdf.getInt("deliveries") == 2, "A PDF reaches the wildcard and the pdf binding");
        JSONObject stored = payload(events, pdf.getString("eventId"));
        check(stored.getString("displayName").equals("invoice-2026-11.pdf") && stored.getString("mimeType").equals("application/pdf") && stored.getString("category").equals("pdf")
                && stored.getLong("sizeBytes") == 88_000 && stored.getString("relativePath").equals("Download/") && stored.getString("uri").equals("content://media/external/downloads/201")
                && stored.getString("ownerPackage").equals("com.android.providers.downloads"), "Safe metadata: name, MIME, size, path, URI, downloader");
        check(!stored.has("content") && !stored.has("text"), "File content is never read");
        check(produce(events, "file_download", download(201, "invoice-2026-11.pdf", "application/pdf", 88_000, "com.android.providers.downloads")).getBoolean("duplicate"), "The same row is one event");
        check(!produce(events, "file_download", download(201, "invoice-2026-11.pdf", "application/pdf", 91_000, "com.android.providers.downloads")).getBoolean("duplicate"), "A replaced file (new size) is a new event");
        String[][] kinds = {{"budget.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "spreadsheet"},
                {"notes.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "document"},
                {"talk.mp3", "audio/mpeg", "audio"}, {"photos.zip", "application/zip", "archive"}, {"deck.pptx", "", "presentation"}};
        long id = 210;
        for (String[] kind : kinds) {
            JSONObject result = produce(events, "file_download", download(id++, kind[0], kind[1], 1000, "com.android.providers.downloads"));
            check(result.getInt("deliveries") == 1 && lastEvent(events).getString("matchKey").equals(kind[2]), kind[0] + " is " + kind[2]);
        }
        int before = stored(events);
        check(produce(events, "file_download", download(220, "cat.jpg", "image/jpeg", 1000, "com.android.providers.downloads")).getString("reason").equals("unsupported_type"), "Images are not download events");
        check(produce(events, "file_download", download(221, "app.apk", "application/vnd.android.package-archive", 1000, "com.android.providers.downloads")).getString("reason").equals("unsupported_type"), "Packages are not download events");
        check(produce(events, "file_download", download(222, "a.pdf", "application/pdf", 1, "com.android.providers.downloads").put("pending", true)).getString("reason").equals("pending"), "Unfinished downloads are skipped");
        check(produce(events, "file_download", download(223, "export.pdf", "application/pdf", 1, "org.agentos.assistant")).getString("reason").equals("taku_self"), "Taku's own exports are skipped");
        check(produce(events, "file_download", download(224, "statement.pdf", "application/pdf", 1, "com.android.keychain")).getString("reason").equals("sensitive_app"), "Sensitive app downloads are skipped");
        check(stored(events) == before, "Skipped downloads store nothing");
        rejects("EVENT_FIELD_INVALID", () -> produce(events, "file_download", download(0, "x.pdf", "application/pdf", 1, "com.android.providers.downloads")));
    }

    static void oneTimeCodeFilter() {
        String[] codes = {
                "【某银行】您的验证码是 482913，5分钟内有效，请勿泄露。",
                "验证码：7731",
                "您正在登录，动态口令 556120",
                "校验码 9921，切勿告知他人",
                "您的动态密码为 120394",
                "取件码 8821，请到驿站取件",
                "Your verification code is 449201",
                "123456 is your login code. Do not share it.",
                "G-482913 is your verification code.",
                "Use 5521 as your one-time passcode",
                "Your OTP is 7712",
                "Your verification\u00a0code: 7 3 9 4 8 2", "您的驗\u200b證\u200b碼是 7 3 9 4 8 2",
                "登入碼 123 456", "Code: 12-34-56",
                "Your PIN code: 4F7K2Q",
                "Code 4471 for sign in",
                "Bearer " + "x".repeat(24)};
        for (String code : codes) check(OneTimeCodeFilter.matches(code), "Blocked as a one-time code: " + code);
        String[] plain = {
                "【某银行】您尾号1234的信用卡本期账单金额 3,210.00 元，到期还款日 12月20日。",
                "您的快递已到达小区驿站，请及时领取。",
                "Your flight MU5101 departs at 18:40 from gate B12.",
                "Train G1234 to Shanghai leaves at 09:15, seat 05A.",
                "Reminder: dentist appointment tomorrow at 3 pm.",
                "Mom: dinner at 7?"};
        for (String text : plain) check(!OneTimeCodeFilter.matches(text), "Not a one-time code: " + text);
    }

    static JSONObject message(String sender, String body, long at) throws Exception {
        return new JSONObject().put("sender", sender).put("body", body).put("receivedAt", at);
    }

    static void sms(File root) throws Exception {
        ProactiveEvents events = open(root);
        bind(events, A, "sms", "*");
        // Security red line: one-time codes are dropped before the bus, even with a subscriber on every key.
        String[] codes = {"【某银行】您的验证码是 482913，5分钟内有效，请勿泄露。", "Your verification code is 449201", "您的动态密码为 120394", "Your OTP is 7712"};
        long at = now();
        for (String code : codes) {
            JSONObject dropped = produce(events, "sms", message("10690000", code, at++));
            check(dropped.getBoolean("skipped") && dropped.getString("reason").equals("one_time_code") && dropped.getInt("deliveries") == 0, "Dropped: " + code);
        }
        check(stored(events) == 0, "No one-time code reached the event store");
        check(!events.bus.snapshot().toString().contains("482913") && !events.bus.snapshot().toString().contains("449201"), "No code digits anywhere in bus state");
        JSONObject bill = produce(events, "sms", message("106900088", "您尾号1234的信用卡本期账单金额 3,210.00 元，到期还款日 12月20日。", at++));
        check(bill.getInt("deliveries") == 1 && lastEvent(events).getString("matchKey").equals("bill"), "Bills pass, keyed bill");
        JSONObject stored = payload(events, bill.getString("eventId"));
        check(stored.getString("sender").equals("106900088") && stored.getString("category").equals("bill") && stored.getString("body").contains("账单"), "Sender, category and body");
        check(produce(events, "sms", message("106900088", "您尾号1234的信用卡本期账单金额 3,210.00 元，到期还款日 12月20日。", at - 1)).getBoolean("duplicate"), "Deduplicated by message hash");
        check(produce(events, "sms", message("106900", "您的快递已到达小区驿站，请及时领取。", at++)).getInt("deliveries") == 1 && lastEvent(events).getString("matchKey").equals("delivery"), "Deliveries pass");
        check(produce(events, "sms", message("106900012", "Train G1234 to Shanghai leaves at 09:15, seat 05A.", at++)).getInt("deliveries") == 1 && lastEvent(events).getString("matchKey").equals("travel"), "Travel passes");
        check(produce(events, "sms", message("106900086", "Reminder: dentist appointment tomorrow at 3 pm.", at++)).getInt("deliveries") == 1 && lastEvent(events).getString("matchKey").equals("notice"), "Notices pass");
        // Personal messages reach only a binding whose allow list names the sender, even through `*`.
        int before = stored(events);
        check(produce(events, "sms", message("+86 138-0000-0000", "Mom: dinner at 7?", at++)).getInt("deliveries") == 0 && stored(events) == before, "A personal message reaches nobody by default");
        set(events, new JSONObject().put("threadId", B).put("source", "sms").put("matchKey", "personal").put("allowSenders", new JSONArray().put("+8613800000000")));
        JSONObject mom = produce(events, "sms", message("+86 138-0000-0000", "Mom: dinner at 7?", at++).put("contactName", "Mom"));
        check(mom.getInt("deliveries") == 1 && events.bus.snapshot().getJSONArray("deliveries").getJSONObject(events.bus.snapshot().getJSONArray("deliveries").length() - 1).getString("threadId").equals(B),
                "A whitelisted sender's personal message reaches only the allow-listed binding");
        check(produce(events, "sms", message("+86 139-1111-1111", "Hi, it's Bob", at++)).getInt("deliveries") == 0, "Other personal senders stay out");
        JSONObject big = produce(events, "sms", message("106900088", "账单 " + "x".repeat(5000), at++));
        JSONObject clipped = payload(events, big.getString("eventId"));
        check(clipped.getString("body").length() == ProactiveEventSources.MAX_TEXT && clipped.getBoolean("bodyTruncated") && clipped.getInt("bodyLength") == 5003, "Long bodies are clipped");
        check(produce(events, "sms", message("106900088", "  ", at++)).getString("reason").equals("empty"), "Empty messages are skipped");
        rejects("EVENT_FIELD_INVALID", () -> produce(events, "sms", message("", "账单", now())));
    }

    static JSONObject call(long id, String number, String name, boolean known, String presentation) throws Exception {
        JSONObject fields = new JSONObject().put("callId", id).put("number", number).put("contactKnown", known).put("presentation", presentation).put("at", now());
        if (name != null) fields.put("contactName", name);
        return fields;
    }

    static void missedCall(File root) throws Exception {
        ProactiveEvents events = open(root);
        bind(events, A, "missed_call", "*");
        JSONObject mom = produce(events, "missed_call", call(301, "+8613800000000", "Mom", true, "allowed").put("ringSeconds", 25));
        check(mom.getInt("deliveries") == 1 && lastEvent(events).getString("matchKey").equals("contact") && lastEvent(events).getString("dedupeKey").equals("call:301"), "A contact's missed call is published");
        JSONObject stored = payload(events, mom.getString("eventId"));
        check(stored.getString("contactName").equals("Mom") && stored.getBoolean("contactKnown") && stored.getString("number").equals("+8613800000000") && stored.getInt("ringSeconds") == 25, "Caller, contact and ring time");
        check(produce(events, "missed_call", call(301, "+8613800000000", "Mom", true, "allowed")).getBoolean("duplicate"), "Deduplicated by call ID");
        int before = stored(events);
        check(produce(events, "missed_call", call(302, "", null, false, "restricted")).getString("reason").equals("anonymous"), "Withheld numbers are dropped");
        check(produce(events, "missed_call", call(303, "-1", null, false, "allowed")).getString("reason").equals("anonymous"), "Unknown numbers are dropped");
        check(produce(events, "missed_call", call(304, "+12025550100", null, false, "allowed")).getInt("deliveries") == 0, "A stranger's call reaches nobody by default");
        check(stored(events) == before, "Filtered calls store nothing");
        set(events, new JSONObject().put("threadId", B).put("source", "missed_call").put("matchKey", "unknown").put("allowPatterns", new JSONArray().put("+1202555*")));
        check(produce(events, "missed_call", call(305, "+12025550199", null, false, "allowed")).getInt("deliveries") == 1, "A whitelisted pattern lets an unknown number through");
        rejects("EVENT_FIELD_INVALID", () -> produce(events, "missed_call", call(0, "+1", null, false, "allowed")));
    }

    static JSONObject signal(String signal, String state) throws Exception { return new JSONObject().put("signal", signal).put("state", state); }

    static void deviceContext(File root) throws Exception {
        ProactiveEvents events = open(root);
        bind(events, A, "device_context", "*");
        JSONObject first = produce(events, "device_context", signal("charging", "connected").put("plugType", "usb"));
        check(first.getBoolean("skipped") && first.getString("reason").equals("settling") && stored(events) == 0, "A raw change waits to settle");
        advance(5_000);
        events.tick();
        check(stored(events) == 0, "Not published before the settle window");
        advance(DeviceContextGate.SETTLE_MS);
        events.tick();
        check(stored(events) == 1, "Published once the state held");
        JSONObject event = lastEvent(events);
        JSONObject stored = event.getJSONObject("payload");
        check(event.getString("matchKey").equals("charging.connected") && stored.getString("signal").equals("charging") && stored.getString("state").equals("connected")
                && stored.getString("plugType").equals("usb") && stored.getString("previousState").equals("unknown"), "Signal, state, plug and previous state");
        check(produce(events, "device_context", signal("charging", "connected")).getString("reason").equals("unchanged"), "Repeating the published state is not a transition");
        // Flapping: a disconnect that reverts within the settle window produces nothing.
        produce(events, "device_context", signal("charging", "disconnected"));
        advance(2_000);
        produce(events, "device_context", signal("charging", "connected"));
        advance(DeviceContextGate.SETTLE_MS * 2);
        events.tick();
        check(stored(events) == 1 && events.deviceContext.pending() == 0, "A loose cable flap is absorbed");
        // A real change inside the cooldown waits for the cooldown to end, then reports the final state once.
        ProactiveEventsTest.clock.set(Instant.parse("2026-12-04T02:00:00Z").toEpochMilli());
        produce(events, "device_context", signal("bluetooth_audio", "connected").put("deviceName", "Car Kit").put("deviceId", "a1b2c3d4e5f6a7b8"));
        advance(DeviceContextGate.SETTLE_MS + 1_000);
        events.tick();
        check(stored(events) == 2 && lastEvent(events).getJSONObject("payload").getString("deviceName").equals("Car Kit"), "Bluetooth audio connected");
        produce(events, "device_context", signal("bluetooth_audio", "disconnected").put("deviceId", "a1b2c3d4e5f6a7b8"));
        advance(DeviceContextGate.SETTLE_MS + 1_000);
        events.tick();
        check(stored(events) == 2, "A second transition inside the cooldown is held back");
        advance(DeviceContextGate.COOLDOWN_MS);
        events.tick();
        check(stored(events) == 3 && lastEvent(events).getString("matchKey").equals("bluetooth_audio.disconnected")
                && lastEvent(events).getJSONObject("payload").getString("previousState").equals("connected"), "Released after the cooldown");
        // Separate signals do not share a cooldown.
        produce(events, "device_context", signal("driving", "started"));
        advance(DeviceContextGate.SETTLE_MS + 1_000);
        events.tick();
        check(stored(events) == 4 && lastEvent(events).getString("matchKey").equals("driving.started"), "Driving start is independent");
        rejects("EVENT_FIELD_INVALID", () -> produce(events, "device_context", signal("charging", "on")));
        rejects("EVENT_FIELD_INVALID", () -> produce(events, "device_context", signal("battery", "low")));
        rejects("EVENT_FIELD_INVALID", () -> produce(events, "device_context", signal("bluetooth_audio", "connected").put("deviceId", "AA:BB:CC:DD:EE:FF")));
        rejects("EVENT_SOURCE_UNAVAILABLE", () -> ProactiveEventSources.publish(events.bus, ASSISTANT, "device_context", signal("charging", "connected"), now()));
    }

    static JSONObject notice(String title, String conversation, String text) throws Exception {
        return new JSONObject().put("packageName", "com.example.chat").put("appName", "Chat").put("title", title).put("text", text)
                .put("key", title + conversation + text).put("postedAt", now()).put("conversation", conversation);
    }

    static JSONObject notify(ProactiveEvents events, JSONObject fields) throws Exception {
        return ProactiveEventSourcesTest.produce(events, MEMORY, "notification", fields);
    }

    static void notificationSelectors(File root) throws Exception {
        ProactiveEvents events = open(root);
        // Backward compatible: a binding without selectors still takes every notification of its package.
        bind(events, B, "notification", "com.example.chat");
        JSONObject family = set(events, new JSONObject().put("threadId", A).put("source", "notification").put("matchKey", "com.example.chat")
                .put("allowSenders", new JSONArray().put("Mom")).put("allowPatterns", new JSONArray().put("*Weekend Hike*"))
                .put("denyPatterns", new JSONArray().put("*promo*")));
        check(family.getJSONArray("allowSenders").getString(0).equals("Mom") && !family.has("denySenders"), "Selectors are stored, empty lists omitted");
        check(notify(events, notice("Mom", "", "Dinner?")).getInt("deliveries") == 2, "An allowed sender reaches the filtered binding (and the plain one)");
        check(notify(events, notice("mom", "", "Case-insensitive")).getInt("deliveries") == 2, "Sender matching ignores case");
        check(notify(events, notice("Alice", "Weekend Hike launch", "Ship it")).getInt("deliveries") == 2, "A group matching an allow pattern passes");
        check(notify(events, notice("Bob", "Random group", "lol")).getInt("deliveries") == 1, "Other senders stay out of the filtered binding only");
        check(notify(events, notice("Mom", "promo deals", "50% off")).getInt("deliveries") == 1, "Deny patterns win over allow lists");
        // With a wildcard fallback in the same conversation, a filtered-out event falls back to the wildcard binding.
        JSONObject fallback = bind(events, A, "notification", "*");
        JSONObject loud = notify(events, notice("Carol", "", "Hi"));
        JSONArray deliveries = events.bus.snapshot().getJSONArray("deliveries");
        boolean viaFallback = false;
        for (int i = 0; i < deliveries.length(); i++) {
            JSONObject d = deliveries.getJSONObject(i);
            if (d.getString("eventId").equals(loud.getString("eventId")) && d.getString("threadId").equals(A)) viaFallback = d.getString("bindingId").equals(fallback.getString("id"));
        }
        check(viaFallback, "A filtered-out event is delivered through the conversation's wildcard binding");
        // Deny senders on a wildcard binding; updates keep, replace or clear lists.
        JSONObject muted = set(events, new JSONObject().put("id", fallback.getString("id")).put("denySenders", new JSONArray().put("Carol")));
        check(muted.getJSONArray("denySenders").getString(0).equals("Carol"), "Deny list set on update");
        JSONObject kept = set(events, new JSONObject().put("id", fallback.getString("id")).put("label", "All chats"));
        check(kept.getJSONArray("denySenders").getString(0).equals("Carol"), "An omitted list keeps its value");
        JSONObject cleared = set(events, new JSONObject().put("id", fallback.getString("id")).put("denySenders", new JSONArray()));
        check(!cleared.has("denySenders"), "An empty list clears it");
        // Content never routes: a body that names an allowed sender does not pass a sender selector.
        check(notify(events, notice("Spam", "", "Message from Mom: Weekend Hike")).getInt("deliveries") == 2, "Only sender/title fields are compared, not the body");
        rejects("EVENT_SELECTOR_UNSUPPORTED", () -> set(events, new JSONObject().put("threadId", A).put("source", "calendar").put("matchKey", "*").put("allowSenders", new JSONArray().put("x"))));
        rejects("EVENT_SELECTOR_INVALID", () -> set(events, new JSONObject().put("threadId", A).put("source", "notification").put("matchKey", "com.a.b").put("allowPatterns", new JSONArray().put("**"))));
        rejects("EVENT_SELECTOR_INVALID", () -> set(events, new JSONObject().put("threadId", A).put("source", "notification").put("matchKey", "com.a.b").put("allowSenders", "Mom")));
        JSONArray many = new JSONArray();
        for (int i = 0; i <= ProactiveEventSources.MAX_SELECTOR_ENTRIES; i++) many.put("s" + i);
        rejects("EVENT_SELECTOR_INVALID", () -> set(events, new JSONObject().put("threadId", A).put("source", "notification").put("matchKey", "com.a.b").put("allowSenders", many)));
        check(ProactiveEventSources.globMatch("*a*b?c", "xxaYYbZc") && !ProactiveEventSources.globMatch("a*", "ba")
                && ProactiveEventSources.globMatch("*", "") && !ProactiveEventSources.globMatch("?", ""), "Glob semantics");
        long started = System.nanoTime();
        check(!ProactiveEventSources.globMatch("*a*a*a*a*a*a*a*a*b", "a".repeat(2000)), "Pathological glob");
        check(System.nanoTime() - started < 2_000_000_000L, "Glob matching stays fast on hostile input");
    }

    /** An agent's binding produces a proposal; the user snoozes it on the server, and it asks again when the time comes. */
    static void proposalSnooze(File root) throws Exception {
        ProactiveEvents events = open(root);
        events.tool(A, new JSONObject().put("action", "subscribe").put("source", "mail").put("matchKey", "inbox"));
        events.control(new JSONObject().put("action", "publish").put("source", "mail").put("matchKey", "inbox").put("dedupeKey", "m1").put("payload", new JSONObject().put("subject", "Hi")));
        ProactiveEventsTest.tick(events);
        JSONArray open = events.control(new JSONObject().put("action", "proposals")).getJSONArray("proposals");
        check(open.length() == 1 && open.getJSONObject(0).getString("state").equals("proposed"), "One open proposal");
        String task = open.getJSONObject(0).getString("taskId");
        File job = ProactiveEventsTest.task(root, task);
        int notifiedBefore = ProactiveEventsTest.notified.size();
        rejects("EVENT_SNOOZE_OUT_OF_RANGE", () -> events.control(new JSONObject().put("action", "snooze").put("taskId", task).put("delayMinutes", 0)));
        rejects("EVENT_SNOOZE_OUT_OF_RANGE", () -> events.control(new JSONObject().put("action", "snooze").put("taskId", task).put("delayMinutes", 24 * 60 + 1)));
        rejects("EVENT_SNOOZE_OUT_OF_RANGE", () -> events.control(new JSONObject().put("action", "snooze").put("taskId", task).put("snoozeUntil", now() + 1000)));
        rejects("EVENT_SNOOZE_OUT_OF_RANGE", () -> events.control(new JSONObject().put("action", "snooze").put("taskId", task)));
        rejects("UNSUPPORTED_PARAMETER", () -> events.control(new JSONObject().put("action", "snooze").put("taskId", task).put("delayMinutes", 5).put("threadId", A)));
        JSONObject snoozed = events.control(new JSONObject().put("action", "snooze").put("taskId", task).put("delayMinutes", 30));
        long until = snoozed.getLong("snoozeUntil");
        check(snoozed.getString("state").equals("snoozed") && until == now() + 30 * 60_000L && snoozed.getInt("snoozeCount") == 1, "Snoozed for 30 minutes on the server");
        JSONObject jobState = ProactiveEventsTest.read(new File(job, "state.json"));
        check(jobState.getString("state").equals("needs_user") && jobState.getLong("snoozeUntil") == until && jobState.getString("message").contains("snoozed")
                && !new File(job, "ready").exists(), "The job keeps waiting without ready and records the snooze time");
        check(events.control(new JSONObject().put("action", "status")).getInt("snoozedProposals") == 1, "Status counts snoozed proposals");
        // Durable: a broker restart keeps the snooze.
        ProactiveEvents reopened = ProactiveEventsTest.open(root);
        JSONObject listed = reopened.control(new JSONObject().put("action", "proposals")).getJSONArray("proposals").getJSONObject(0);
        check(listed.getString("state").equals("snoozed") && listed.getLong("snoozeUntil") == until, "snoozeUntil survives a restart");
        // More events on the binding wait behind the snoozed proposal instead of opening a second one.
        reopened.control(new JSONObject().put("action", "publish").put("source", "mail").put("matchKey", "inbox").put("dedupeKey", "m2").put("payload", new JSONObject().put("subject", "Again")));
        advance(10 * 60_000L);
        reopened.tick();
        check(reopened.control(new JSONObject().put("action", "proposals")).getJSONArray("proposals").length() == 1, "No second proposal while snoozed");
        check(ProactiveEventsTest.notified.size() == notifiedBefore, "Nobody is notified while snoozed");
        // The snoozed proposal outlives the 24-hour answer window measured from its creation... after it resurfaces.
        advance(until - now());
        ProactiveEventsTest.tick(reopened);
        JSONObject again = reopened.control(new JSONObject().put("action", "proposals")).getJSONArray("proposals").getJSONObject(0);
        check(again.getString("taskId").equals(task) && again.getString("state").equals("proposed") && !again.has("snoozeUntil") && again.getLong("lastSnoozeUntil") == until,
                "At snoozeUntil the same proposal is pending again");
        check(ProactiveEventsTest.notified.size() == notifiedBefore + 1 && ProactiveEventsTest.notified.get(ProactiveEventsTest.notified.size() - 1).equals(task), "The user is notified again");
        check(ProactiveEventsTest.read(new File(job, "state.json")).getString("message").equals(ProactiveEventJobs.PROPOSED), "The job asks again");
        // A fresh 24-hour window starts at resurfacing; snoozing twice and declining while snoozed both work.
        advance(23 * 3_600_000L);
        ProactiveEventsTest.tick(reopened);
        check(reopened.control(new JSONObject().put("action", "proposals")).getJSONArray("proposals").length() == 1, "Not expired 23 hours after resurfacing");
        JSONObject twice = reopened.control(new JSONObject().put("action", "snooze").put("taskId", task).put("snoozeUntil", now() + 3_600_000L));
        check(twice.getInt("snoozeCount") == 2, "Snoozed again");
        JSONObject declined = reopened.control(new JSONObject().put("action", "decline").put("taskId", task));
        check(declined.getString("state").equals("declined") && new File(job, "done").isFile(), "A snoozed proposal can be declined");
        rejects("EVENT_PROPOSAL_NOT_OPEN", () -> reopened.control(new JSONObject().put("action", "snooze").put("taskId", task).put("delayMinutes", 5)));
        // The follow-up event now gets its own proposal, which can be snoozed and then confirmed early.
        ProactiveEventsTest.tick(reopened);
        JSONArray next = reopened.control(new JSONObject().put("action", "proposals")).getJSONArray("proposals");
        check(next.length() == 1 && !next.getJSONObject(0).getString("taskId").equals(task), "The waiting event opens the next proposal");
        String second = next.getJSONObject(0).getString("taskId");
        reopened.control(new JSONObject().put("action", "snooze").put("taskId", second).put("delayMinutes", 60));
        JSONObject confirmed = reopened.control(new JSONObject().put("action", "confirm").put("taskId", second).put("expectedRevision", next.getJSONObject(0).getJSONObject("binding").getLong("revision")));
        check(confirmed.getString("state").equals("queued") && new File(ProactiveEventsTest.task(root, second), "ready").isFile(), "A snoozed proposal can be confirmed early");
        rejects("EVENT_WAKE_NOT_FOUND", () -> reopened.control(new JSONObject().put("action", "snooze").put("taskId", "999").put("delayMinutes", 5)));
        // Agents cannot snooze: the tool has no such action.
        rejects("EVENT_ACTION_INVALID", () -> reopened.tool(A, new JSONObject().put("action", "snooze")));
    }
}
