package org.agentos.lab;

import android.media.session.PlaybackState;
import java.io.IOException;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import org.json.JSONArray;
import org.json.JSONObject;

/** Exercising the production broker with host-only playback state and transport doubles. */
public final class SpotifyPlaybackTest {
    private static int checks;
    private static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }
    interface Attempt { void run() throws Exception; }
    private static void reject(String reason, Attempt attempt) throws Exception {
        try { attempt.run(); }
        catch (IOException denied) {
            check(reason.equals(denied.getMessage()), "unexpected failure " + denied);
            return;
        }
        throw new AssertionError("expected " + reason);
    }
    private static final class Device implements PhoneSpotify.DeviceOps {
        int calls;
        public JSONObject localControl(String command) throws Exception {
            calls++;
            return new JSONObject().put("command", command);
        }
        public JSONObject localPlaySearch(String query, String focus) throws Exception {
            calls++;
            return new JSONObject().put("query", query).put("focus", focus);
        }
    }

    private static void helperErrors() throws Exception {
        MediaPlayback.Output unused = output -> {
            throw new AssertionError("Failed helper output must not reach the success parser");
        };
        errorResult("SPOTIFY_NO_ACTIVE_SESSION", MediaPlayback.commandResult(TaskBroker::command, unused,
                "/bin/sh", "-c", "printf 'diagnostic\\nTAKU_MEDIA_CTRL_ERROR:SPOTIFY_NO_ACTIVE_SESSION\\n'\nexit 2"));
        errorResult("MEDIA_SESSION_UNAVAILABLE", MediaPlayback.commandResult(TaskBroker::command, unused,
                "/bin/sh", "-c", "printf 'MEDIA_SESSION_UNAVAILABLE\\n'\nexit 1"));
        errorResult("SPOTIFY_TIMEOUT", MediaPlayback.commandResult(TaskBroker::command, unused,
                "/bin/sh", "-c", "exit 124"));
        errorResult("SPOTIFY_TIMEOUT", MediaPlayback.commandResult(arguments -> {
            throw new TimeoutException("SESSION_CLEANUP_COMMAND_TIMEOUT");
        }, unused));
        errorResult("MEDIA_SESSION_UNAVAILABLE", MediaPlayback.commandResult(arguments -> {
            throw new IOException("command exit=2: TAKU_MEDIA_CTRL_ERROR:SPOTIFY_NO_ACTIVE_SESSION extra");
        }, unused));
        JSONObject playback = MediaPlayback.commandResult(arguments -> "TAKU_MEDIA:{\"userId\":0,\"hasSession\":false}",
                output -> MediaPlayback.parse(output, 0));
        check(!playback.getBoolean("hasSession"), "A successful snapshot without media remains a read result");
        errorResult("ANDROID_USER_CHANGED", MediaPlayback.commandResult(arguments -> "TAKU_MEDIA:{\"userId\":9}",
                output -> MediaPlayback.parse(output, 0)));
    }

    private static void errorResult(String code, JSONObject result) throws Exception {
        check(result.similar(new JSONObject().put("ok", false).put("code", code)), "structured helper error " + code);
        JSONObject reply = SpotifyApproval.toolReply(result, new JSONObject().put("returnTo", "Spotify"));
        JSONObject receipt = new JSONObject(reply.getJSONArray("contentItems").getJSONObject(0).getString("text"));
        check(!reply.getBoolean("success")&&code.equals(receipt.getString("code"))
                        &&"Spotify".equals(receipt.getJSONObject("handedOver").getString("returnTo")),
                "structured helper failure keeps the hand-off " + code);
    }

    public static void main(String[] unused) throws Exception {
        String pkg = "com.spotify.music";
        JSONArray tools = PhoneNativeTools.definitions().getJSONObject(0).getJSONArray("tools");
        int writes = 0, reads = 0;
        for (int i = 0; i < tools.length(); i++) {
            JSONObject tool = tools.getJSONObject(i);
            if (tool.getString("name").equals("spotify")) {
                writes++;
                JSONArray actions = tool.getJSONObject("inputSchema").getJSONObject("properties")
                        .getJSONObject("action").getJSONArray("enum");
                check(actions.length() == 2 && actions.toList().containsAll(Set.of("local_control", "local_play_search")),
                        "only local actions registered");
            }
            if (tool.getString("name").equals("media_playback")) {
                reads++;
                JSONArray packages = tool.getJSONObject("inputSchema").getJSONObject("properties")
                        .getJSONObject("packageName").getJSONArray("enum");
                check(packages.length() == 1 && packages.getString(0).equals(pkg), "only Spotify registered");
            }
        }
        check(reads == 1 && writes == 1, "tool registration");
        check(SpotifyMediaController.COMMANDS.equals(Set.of("play", "pause")), "control allowlist");
        reject("MEDIA_ARGUMENT_INVALID", () -> MediaPlayback.read(new JSONObject().put("packageName", "other.app")));
        reject("MEDIA_ARGUMENT_INVALID", () -> MediaPlayback.read(new JSONObject().put("packageName", pkg).put("userId", 9)));
        check(!MediaPlaybackProbe.snapshot(pkg, null).has("state"), "absence never means paused");
        PlaybackState state = new PlaybackState();
        state.state = 3; state.speed = 1; state.position = 800; state.updated = 100;
        JSONObject session = MediaPlaybackProbe.snapshot(pkg, state);
        check(session.length() == 5 && session.getString("packageName").equals(pkg)
                && session.getInt("state") == 3 && session.getLong("positionMs") == 800
                && session.getDouble("speed") == 1 && session.getLong("updatedElapsedMs") == 100,
                "last reported state and position");
        String response = "info\nTAKU_MEDIA:" + new JSONObject().put("userId", 0)
                .put("sessions", new JSONArray().put(session));
        check(MediaPlayback.parse(response, 0).getJSONArray("sessions").length() == 1, "session decoded");
        reject("ANDROID_USER_CHANGED", () -> MediaPlayback.parse(response, 1));
        reject("MEDIA_SESSION_UNAVAILABLE", () -> MediaPlayback.parse("unavailable", 0));
        helperErrors();

        Device device = new Device();
        JSONObject play = new JSONObject().put("action", "local_control").put("command", "play");
        reject("SPOTIFY_READ_ONLY", () -> PhoneSpotify.execute(play, "readOnly", true, device));
        for (String mode : new String[]{"ask", "full"}) {
            reject("SPOTIFY_CONFIRMATION_REQUIRED", () -> PhoneSpotify.execute(play, mode, false, device));
        }
        reject("SPOTIFY_UNSUPPORTED_ACTION", () -> PhoneSpotify.execute(new JSONObject().put("action", "other"), "full", true, device));
        JSONObject search = new JSONObject().put("action", "local_play_search").put("query", "Lo-fi Beats");
        for (JSONObject invalid : new JSONObject[]{
                new JSONObject(play.toString()).put("command", "skip"),
                new JSONObject(play.toString()).put("approved", true),
                new JSONObject(search.toString()).put("focus", "unknown"),
                new JSONObject(search.toString()).put("query", " "),
                new JSONObject(search.toString()).put("query", "x".repeat(201)),
                new JSONObject(search.toString()).put("query", 42)}) {
            reject("SPOTIFY_INVALID_ARGUMENT", () -> PhoneSpotify.execute(invalid, "full", true, device));
        }
        check(device.calls == 0, "rejected inputs never reach transport");
        for (String command : new String[]{"play", "pause"}) {
            JSONObject args = new JSONObject(play.toString()).put("command", command);
            JSONObject result = PhoneSpotify.execute(args, "ask", true, device);
            check(result.getString("command").equals(command), "exact playback command");
        }
        check(PhoneSpotify.execute(search, "full", true, device).getString("focus").equals("any"), "default search");
        search.put("focus", "playlist");
        SpotifyApproval.Prepared confirmation = SpotifyApproval.prepare(
                new JSONObject().put("tool", "spotify").put("arguments", search));
        search.put("query", "changed");
        confirmation.card().getJSONArray("fields").getJSONObject(1).put("value", "changed");
        JSONObject frozen = new JSONObject(confirmation.callJson()).getJSONObject("arguments");
        JSONObject result = PhoneSpotify.execute(frozen, "full", true, device);
        check(result.getString("focus").equals("playlist") && result.getString("query").equals("Lo-fi Beats"),
                "confirmed query is frozen");
        check(device.calls == 4, "exact transport count");
        System.out.println("SpotifyPlaybackTest: " + checks + " checks passed");
    }
}
