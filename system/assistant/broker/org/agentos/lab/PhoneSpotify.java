package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.TimeoutException;
import org.json.*;

/** Local, package-pinned Spotify playback and confirmed foreground search. */
final class PhoneSpotify {
    static final String SPOTIFY_PACKAGE = "com.spotify.music";

    interface DeviceOps {
        JSONObject localControl(String command) throws Exception;
        JSONObject localPlaySearch(String query, String focus) throws Exception;
    }

    static final DeviceOps DEVICE_OPS = new OnDeviceOps();

    static JSONObject execute(JSONObject args, String mode, boolean approved) throws Exception {
        return execute(args, mode, approved, DEVICE_OPS);
    }

    static JSONObject execute(JSONObject args, String mode, boolean approved, DeviceOps ops) throws Exception {
        if (args == null) throw new IOException("SPOTIFY_INVALID_ARGUMENT");
        SpotifyApproval.gate(mode, approved);
        String action = args.optString("action");
        switch (action) {
            case "local_control":
                SpotifyApproval.validateLocalControl(args);
                return ops.localControl(args.getString("command"));
            case "local_play_search":
                SpotifyApproval.validateLocalPlaySearch(args);
                return ops.localPlaySearch(args.getString("query"), args.optString("focus", "any"));
            default: throw new IOException("SPOTIFY_UNSUPPORTED_ACTION");
        }
    }

    private static final class OnDeviceOps implements DeviceOps {
        @Override
        public JSONObject localControl(String command) throws Exception {
            WorkspacePolicy.requireAppAllowed(SPOTIFY_PACKAGE);
            int user = PhoneAppCatalog.currentUser();
            return MediaPlayback.commandResult(TaskBroker::command, out -> {
                NotebookBridge.requireCurrentUser(user);
                return parseMediaCtrl(out, user);
            }, "/system/bin/timeout", "10", "/system/bin/env",
                    "CLASSPATH=/system_ext/framework/agentos-task-broker.jar", "/system/bin/app_process", "/system/bin",
                    SpotifyMediaController.class.getName(), "control", Integer.toString(user), SPOTIFY_PACKAGE, command);
        }

        @Override
        public JSONObject localPlaySearch(String query, String focus) throws Exception {
            WorkspacePolicy.requireAppAllowed(SPOTIFY_PACKAGE);
            PhoneAppCatalog.requireLaunchable(SPOTIFY_PACKAGE);
            int user = PhoneAppCatalog.currentUser();
            File output = new File(TaskBroker.ROOT, "spotify-local-launch");
            String mimeFocus = switch (focus) {
                case "playlist" -> "vnd.android.cursor.item/playlist";
                default -> "vnd.android.cursor.item/*";
            };
            JSONObject arg = new JSONObject()
                    .put("mode", "play_search")
                    .put("query", query)
                    .put("mimeFocus", mimeFocus);
            String started;
            try {
                started = BoundedCommand.run(output, 5000, "/system/bin/content", "call",
                        "--user", Integer.toString(user),
                        "--uri", "content://org.agentos.assistant.agent-gateway",
                        "--method", "nativeSpotifyLaunch",
                        "--arg", arg.toString()).trim();
            } catch (TimeoutException timedOut) {
                return SpotifyApproval.error("SPOTIFY_TIMEOUT");
            } catch (IOException failed) {
                return SpotifyApproval.error("SPOTIFY_LOCAL_LAUNCH_FAILED");
            }
            if (!started.contains("\"launched\":true")) {
                return SpotifyApproval.error("SPOTIFY_LOCAL_LAUNCH_FAILED");
            }
            return new JSONObject()
                    .put("ok", true)
                    .put("action", "local_play_search")
                    .put("packageName", SPOTIFY_PACKAGE)
                    .put("query", query)
                    .put("focus", focus)
                    .put("launched", true)
                    .put("displayId", 0)
                    .put("backgroundScreenUsed", false);
        }

        private static JSONObject parseMediaCtrl(String out, int user) throws Exception {
            int start = out.indexOf("TAKU_MEDIA_CTRL:");
            if (start < 0) throw new IOException("MEDIA_SESSION_UNAVAILABLE");
            JSONObject result = new JSONObject(out.substring(start + "TAKU_MEDIA_CTRL:".length()).trim());
            if (result.getInt("userId") != user) throw new IOException("ANDROID_USER_CHANGED");
            return result;
        }
    }

    static JSONObject definition() throws Exception {
        JSONObject p = new JSONObject().put("action", new JSONObject().put("type", "string").put("enum", new JSONArray()
                .put("local_control").put("local_play_search")));
        for (String key : new String[]{"command", "query", "focus"}) {
            p.put(key, new JSONObject().put("type", "string"));
        }
        return new JSONObject().put("type", "function").put("name", "spotify")
                .put("description", "Spotify local_control (play or pause) or local_play_search (query, optional focus any or playlist). Both require user confirmation. Search opens Spotify on the main screen and may start playback.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties", p)
                        .put("required", new JSONArray().put("action")).put("additionalProperties", false));
    }
}
