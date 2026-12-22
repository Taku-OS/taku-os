// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeoutException;
import org.json.JSONArray;
import org.json.JSONObject;

// Only the name matcher is needed by the other tools declared in OffDevicePolicy.
final class NativeBridge {
    static boolean matchesTool(String tool, String name) { return tool.equals(name); }
}

public final class SongBridgeTest {
    private static final String ID = "fb13da99-96b9-4072-9370-aeaa076a4e5d";
    private static final String FILE = "081e305e-d9c8-4dc9-a8cf-3a078dd6feba";
    private static int checks;

    public static void main(String[] args) throws Exception {
        validation();
        scope();
        handshake();
        polling();
        pickerDeadlines();
        cleanup();
        System.out.println("Song broker checks passed: " + checks);
    }

    private static JSONObject ambient() {
        return new JSONObject().put("action", "identify").put("source", "ambient");
    }

    private static JSONObject file() {
        return new JSONObject().put("action", "identify").put("source", "audio_file");
    }

    private static JSONObject found() {
        return new JSONObject().put("ok", true).put("state", "complete").put("matched", true)
                .put("title", "Test }] track").put("artists", new JSONArray().put("Test artist"));
    }

    private static void validation() throws Exception {
        JSONObject caps = new JSONObject().put("action", "capabilities");
        check(OffDevicePolicy.songCapabilities(caps), "capabilities is a read");
        check(!OffDevicePolicy.songCapabilities(ambient()), "identification is an action");
        Fake fake = new Fake();
        JSONObject status = fake.run(caps, "readOnly", false);
        check(status.getBoolean("ok") && !status.has("internal") && "shazam_core".equals(status.opt("provider"))
                && fake.methods.equals(List.of("capabilities")) && fake.sent.length() == 0, "local capabilities");
        fake.failure = "unsupported";
        error(fake.run(caps, "readOnly", false), "SONG_PROVIDER_INVALID_RESPONSE");
        JSONObject approved = OffDevicePolicy.songArguments(file().put("attachmentId", FILE));
        String preview = OffDevicePolicy.approvalDetails(approved).toString();
        check(preview.contains(FILE) && preview.contains("duration_seconds: 8") && preview.contains("audio_file"),
                "approval shows source, attachment and default duration");

        fake = new Fake();
        for (String field : List.of("audio_path", "uri", "confirmed", "requestId", "threadId", "permissionMode")) {
            error(fake.run(file().put(field, FILE), "full", true), "SONG_INVALID_ARGUMENT");
        }
        for (Object invalid : new Object[] {4, 11, 5.5, 8.0, "5", JSONObject.NULL, true, 4294967301L}) {
            error(fake.run(ambient().put("duration_seconds", invalid), "full", true), "SONG_INVALID_DURATION");
        }
        error(fake.run(caps.put("source", "ambient"), "readOnly", false), "SONG_INVALID_ARGUMENT");
        error(fake.run(file().put("attachmentId", "../" + FILE), "full", true), "SONG_INVALID_ATTACHMENT");
        error(fake.run(ambient().put("attachmentId", FILE), "full", true), "SONG_INVALID_ATTACHMENT");
        error(fake.run(file().put("attachmentId", ID), "full", true), "SONG_ATTACHMENT_UNAVAILABLE");
        error(fake.run(new JSONObject().put("action", "identify"), "full", false), "SONG_INVALID_SOURCE");
        error(fake.run(ambient(), "ask", false), "SONG_APPROVAL_REQUIRED");
        error(fake.run(ambient(), "readOnly", true), "SONG_READ_ONLY");
        error(fake.run(ambient(), "", true), "SONG_TURN_STOPPED");
        fake.user = 10;
        error(fake.run(ambient(), "full", false), "SONG_USER_UNSUPPORTED");
        check(fake.methods.isEmpty(), "no provider calls on refusals");
    }

    private static JSONObject initial() {
        return new JSONObject().put("userWords", true).put("composerRequestId", "initial").put("conversationId", "chat")
                .put("attachments", new JSONArray().put(new JSONObject().put("path", "/composer-attachments/" + FILE)));
    }

    private static SongAccess issue(String id) {
        return SongAccess.issue("chat", "turn", id, initial(), "chat", "turn");
    }

    private static void denied(JSONObject input) throws Exception {
        try { SongAccess.resolve(input); throw new AssertionError("invalid ticket accepted"); }
        catch (IOException expected) { check(true, "invalid ticket rejected"); }
    }

    private static void scope() throws Exception {
        check(SongAccess.issue("other", "turn", FILE, initial(), "chat", "turn") == null, "cross-thread");
        check(SongAccess.issue("chat", "other", FILE, initial(), "chat", "turn") == null, "cross-turn");
        check(SongAccess.issue("chat", "turn", FILE, initial().put("userWords", false), "chat", "turn") == null,
                "OpenAccess submission cannot mint an attachment");
        check(issue(ID) == null, "unrelated attachment");
        SongAccess first = issue(FILE);
        check(first != null && first.current(FILE), "initial active message");
        JSONObject request = new JSONObject().put("requestId", ID).put("ticket", first.ticket);
        check(SongAccess.resolve(request).getString("message").equals("initial"), "signed initial message");
        denied(new JSONObject(request.toString()).put("requestId", FILE));
        denied(new JSONObject(request.toString()).put("ticket", FILE));
        SongAccess.steered("chat", "turn", "second", new JSONArray().put(ID));
        check(!first.current(FILE) && issue(FILE) == null, "steer invalidates active receipt and old attachment");
        denied(request);
        try (SongAccess next = issue(ID)) {
            check(next != null && next.current(ID), "appended attachment is eligible");
            request.put("ticket", next.ticket);
            check(SongAccess.resolve(request).getString("message").equals("second"), "trusted appended message");
            SongAccess.steered("other", "turn", "", null);
            check(next.current(ID), "other chat cannot change this grant");
            SongAccess.steered("chat", "turn", "", null);
            check(!next.current(ID) && issue(FILE) == null && issue(ID) == null, "text-only steer clears all");
        }
        denied(request);
        SongAccess.end("other", "turn");
        SongAccess.end("chat", "turn");
        try (SongAccess last = issue(FILE)) {
            request.put("ticket", last.ticket);
            SongAccess.end("chat", "turn");
            denied(request);
        }
    }

    private static void handshake() {
        for (String failure : List.of("startLost", "startInterrupted", "presentLost", "presentInterrupted")) {
            Fake fake = new Fake();
            fake.failure = failure;
            boolean interrupted = failure.endsWith("Interrupted");
            error(fake.run(ambient(), "full", false), interrupted ? "SONG_CANCELLED" : "SONG_BRIDGE_TIMEOUT");
            check(Thread.interrupted() == interrupted, "restored interrupt");
            check(fake.methods.equals(failure.startsWith("start") ? List.of("start")
                    : List.of("start", "present", "cancel")), "lost receipt cannot leave a live dialog: " + failure);
        }
    }

    private static void polling() throws Exception {
        Fake fake = new Fake();
        fake.results.add(new JSONObject().put("ok", true).put("state", "pending"));
        fake.results.add(found().put("debug", "internal"));
        JSONObject result = fake.run(ambient(), "full", false);
        check(result.getBoolean("matched") && !result.has("debug") && result.getString("title").contains("}]"),
                "typed match and preserved delimiters");
        check(fake.methods.equals(List.of("start", "present", "result", "result")) && fake.time == 1_000,
                "one start and spaced result polls");
        check(fake.sent.length() == 2 && fake.sent.getString("source").equals("ambient")
                && fake.sent.getInt("duration_seconds") == 8, "default duration");
        String id = "0123456789ABCDEFGHIJKL";
        fake = new Fake();
        fake.results.add(found().put("spotifyTrackId", id).put("spotifyTrackUrl", "https://example.org"));
        result = fake.run(ambient().put("duration_seconds", 10), "full", false);
        check(result.getString("spotifyTrackUrl").equals("https://open.spotify.com/track/" + id)
                        && !result.has("spotifySearchUrl"), "exact track is rebuilt from ID only");
        fake = new Fake();
        fake.results.add(found().put("spotifyTrackId", "../../fake").put("spotifySearchUrl", "https://example.org")
                .put("title", "晨光 / ?# +&").put("artists", new JSONArray().put("A B")));
        result = fake.run(ambient(), "full", false);
        check(!result.has("spotifyTrackId") && !result.has("spotifyTrackUrl") && result.getString("spotifySearchUrl")
                .equals("https://open.spotify.com/search/%E6%99%A8%E5%85%89%20%2F%20%3F%23%20%2B%26%20A%20B"),
                "no arbitrary URLs or unescaped search terms");
        for (String hint : List.of("Alice Green", "Alice", "Alice Green & Bob", "https://example.org")) {
            fake = new Fake();
            fake.results.add(found().put("title", "Light & Shade").put("artists", new JSONArray().put("Alice Green & Bob"))
                    .put("spotifySearchArtist", hint).put("spotifySearchUrl", "https://example.org"));
            result = fake.run(file(), "ask", true);
            String query = "Light%20%26%20Shade%20Alice%20Green" + (hint.equals("Alice Green") ? "" : "%20%26%20Bob");
            check(result.getString("spotifySearchUrl").equals("https://open.spotify.com/search/" + query)
                    && !result.has("spotifyTrackId") && !result.has("spotifyTrackUrl") && !result.has("spotifySearchArtist")
                    && result.getJSONArray("artists").getString(0).equals("Alice Green & Bob"),
                    "only an exact first credit may narrow the search, never the displayed names");
        }
        for (boolean attached : new boolean[] {true, false}) {
            fake = new Fake();
            fake.results.add(found().put("matched", false));
            JSONObject args = file().put("duration_seconds", 5);
            if (attached) args.put("attachmentId", FILE);
            result = fake.run(args, "ask", true);
            check(result.getBoolean("ok") && !result.getBoolean("matched") && !result.has("title"), "no false match");
            check(!fake.sent.has("attachmentId") && fake.sent.has("attachmentTicket") == attached && fake.sent.getInt("duration_seconds") == 5,
                    "picker versus explicit attachment");
        }
        fake = new Fake();
        fake.results.add(new JSONObject().put("ok", false).put("stage", "decode")
                .put("code", "SONG_AUDIO_SILENT").put("message", "private path"));
        result = fake.run(ambient(), "full", false);
        error(result, "SONG_AUDIO_SILENT");
        check(result.getString("stage").equals("decode") && !result.has("message"), "safe stage and code only");
        for (JSONObject bad : List.of(found().put("title", ""), found().put("artists", new JSONArray()),
                found().put("matched", "true"), found().put("artists", new JSONArray().put("x\ny")))) {
            fake = new Fake();
            fake.results.add(bad);
            error(fake.run(ambient(), "full", false), "SONG_PROVIDER_INVALID_RESPONSE");
        }
    }

    private static void pickerDeadlines() {
        Fake fake = new Fake();
        // Time spent preparing the Activity is not time spent in the picker.
        fake.failure = "slowStart";
        for (int i = 0; i < 170; ++i) fake.results.add(new JSONObject().put("ok", true).put("state", "pending"));
        fake.results.add(new JSONObject().put("ok", false).put("stage", "picker").put("code", "SONG_PICKER_TIMEOUT"));
        JSONObject answer = fake.run(file(), "full", false);
        error(answer, "SONG_PICKER_TIMEOUT");
        check(answer.getString("stage").equals("picker") && !fake.methods.contains("cancel"), "pass through picker timeout");

        fake = new Fake();
        for (int i = 0; i < 289; ++i) fake.results.add(new JSONObject().put("ok", true).put("state", "pending"));
        fake.results.add(found());
        check(fake.run(file(), "full", false).optBoolean("matched") && fake.time == 145_000,
                "late selection still gets its full processing window");

        fake = new Fake();
        error(fake.run(file(), "full", false), "SONG_BRIDGE_TIMEOUT");
        check(fake.time > 145_000 && fake.time <= 157_000 && fake.methods.get(fake.methods.size()-1).equals("cancel"),
                "a stuck local provider is cancelled with no per-poll extension");
    }

    private static void cleanup() {
        for (String failure : List.of("deadline", "timeout", "interrupt", "user", "readOnly", "bad", "missing")) {
            Fake fake = new Fake();
            fake.failure = failure;
            JSONObject reply = fake.run(ambient(), "full", false);
            error(reply, switch (failure) {
                case "deadline", "timeout" -> "SONG_BRIDGE_TIMEOUT";
                case "interrupt" -> "SONG_CANCELLED";
                case "user" -> "SONG_USER_UNSUPPORTED";
                case "readOnly" -> "SONG_READ_ONLY";
                case "bad" -> "SONG_PROVIDER_INVALID_RESPONSE";
                default -> "SONG_PROVIDER_UNAVAILABLE";
            });
            check(Thread.interrupted() == failure.equals("interrupt"), "preserve interruption");
            check(fake.methods.get(fake.methods.size() - 1).equals("cancel") && fake.methods.indexOf("start") == 0
                    && fake.methods.lastIndexOf("start") == 0 && fake.time <= 90_000, "bounded cleanup " + failure);
        }
    }

    private static final class Fake implements SongBridge.Host {
        long time;
        int user;
        String failure = "";
        JSONObject sent;
        final List<String> methods = new ArrayList<>();
        final ArrayDeque<JSONObject> results = new ArrayDeque<>();

        JSONObject run(JSONObject args, String mode, boolean approved) {
            try (SongAccess grant = issue(args.optString("attachmentId"))) {
                return new SongBridge(this).execute(args, approved,
                        () -> time > 0 && failure.equals("readOnly") ? "readOnly" : mode, grant);
            }
        }

        @Override public long now() { return time; }
        @Override public void pause(long ms) throws InterruptedException {
            if (failure.equals("interrupt")) throw new InterruptedException();
            if (failure.equals("user")) user = 10;
            time += ms;
        }

        @Override public String command(long timeout, String... args) throws Exception {
            if (timeout <= 0 || timeout > 5_000) throw new AssertionError("unbounded call");
            if (args[0].equals("/system/bin/am")) return Integer.toString(user);
            if (!List.of(args).subList(0, 7).equals(List.of("/system/bin/content", "call", "--user", "0", "--uri",
                    "content://org.agentos.assistant.open-access", "--method")) || !args[8].equals("--arg"))
                throw new AssertionError("wrong command");
            String method = args[7].substring("song/".length());
            methods.add(method);
            JSONObject data = new JSONObject(args[9]);
            if (method.equals("start") || method.equals("capabilities")) sent = data;
            else if (data.length() != 1 || !ID.equals(data.opt("requestId"))) throw new AssertionError("wrong receipt");
            if (method.equals("result") && failure.equals("timeout")) throw new TimeoutException();
            if (method.equals("result") && failure.equals("missing")) throw new IOException("private");
            JSONObject reply = new JSONObject().put("ok", true);
            switch (method) {
                case "capabilities" -> reply.put("version", failure.equals("unsupported") ? 1 : 2)
                        .put("provider", "shazam_core").put("internal", "private")
                        .put("signedIn", false).put("microphonePermission", false);
                case "start", "present" -> {
                    if (failure.equals("slowStart")) time += 4_000;
                    if (failure.equals(method + "Lost")) throw new TimeoutException();
                    if (failure.equals(method + "Interrupted")) throw new InterruptedException();
                    if (method.equals("start")) reply.put("state", "prepared").put("requestId", ID);
                    else reply.put("state", "pending");
                }
                case "cancel" -> reply.put("state", "cancelled");
                case "result" -> {
                    if (failure.equals("bad")) return "Result: Bundle[{result={}}]";
                    reply = results.isEmpty() ? reply.put("state", "pending") : results.remove();
                }
                default -> throw new AssertionError("unexpected " + method);
            }
            return (method.equals("result") ? "Result: " : "") + "Bundle[{result=" + reply + "}]\n";
        }
    }

    private static void error(JSONObject reply, String code) {
        check(!reply.getBoolean("ok") && code.equals(reply.opt("code")), "expected " + code + ", got " + reply);
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
        checks++;
    }
}
