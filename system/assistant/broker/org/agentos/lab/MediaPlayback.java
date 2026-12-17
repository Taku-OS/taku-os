package org.agentos.lab;

import java.io.IOException;
import java.util.concurrent.TimeoutException;
import org.json.JSONException;
import org.json.JSONObject;

final class MediaPlayback {
    @FunctionalInterface interface Command { String run(String... arguments) throws Exception; }
    @FunctionalInterface interface Output { JSONObject parse(String stdout) throws Exception; }

    static JSONObject read(JSONObject args) throws Exception {
        if (args.length() != 1 || !(args.opt("packageName") instanceof String pkg) || !PhoneSpotify.SPOTIFY_PACKAGE.equals(pkg)) throw new IOException("MEDIA_ARGUMENT_INVALID");
        PhoneAppCatalog.packageName(pkg); WorkspacePolicy.requireAppAllowed(pkg);
        int user = PhoneAppCatalog.currentUser();
        return commandResult(TaskBroker::command, out -> {
            NotebookBridge.requireCurrentUser(user);
            return parse(out, user);
        }, "/system/bin/timeout", "10", "/system/bin/env",
                "CLASSPATH=/system_ext/framework/agentos-task-broker.jar", "/system/bin/app_process", "/system/bin",
                MediaPlaybackProbe.class.getName(), Integer.toString(user), pkg);
    }

    static JSONObject commandResult(Command command, Output output, String... arguments) throws Exception {
        try {
            return output.parse(command.run(arguments).trim());
        } catch (TimeoutException timedOut) {
            return SpotifyApproval.error("SPOTIFY_TIMEOUT");
        } catch (IOException failed) {
            String error = failed.getMessage();
            if ("ANDROID_USER_CHANGED".equals(error)) return SpotifyApproval.error("ANDROID_USER_CHANGED");
            if (error != null && error.startsWith("command exit=124:"))
                return SpotifyApproval.error("SPOTIFY_TIMEOUT");
            String missingSession = "command exit=2: ";
            if (error != null && error.startsWith(missingSession) && error.substring(missingSession.length())
                    .lines().anyMatch("TAKU_MEDIA_CTRL_ERROR:SPOTIFY_NO_ACTIVE_SESSION"::equals)) {
                return SpotifyApproval.error("SPOTIFY_NO_ACTIVE_SESSION");
            }
            return SpotifyApproval.error("MEDIA_SESSION_UNAVAILABLE");
        } catch (JSONException malformed) {
            return SpotifyApproval.error("MEDIA_SESSION_UNAVAILABLE");
        }
    }

    static JSONObject parse(String out, int user) throws Exception {
        int start = out.indexOf("TAKU_MEDIA:");
        if (start < 0) throw new IOException("MEDIA_SESSION_UNAVAILABLE");
        JSONObject result = new JSONObject(out.substring(start + "TAKU_MEDIA:".length()));
        if (result.getInt("userId") != user) throw new IOException("ANDROID_USER_CHANGED");
        return result;
    }
}
