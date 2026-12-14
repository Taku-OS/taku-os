package org.agentos.lab;

import java.io.IOException;
import org.json.JSONObject;

final class MediaPlayback {
    static JSONObject read(JSONObject args) throws Exception {
        if (args.length() != 1 || !(args.opt("packageName") instanceof String pkg) || !PhoneSpotify.SPOTIFY_PACKAGE.equals(pkg)) throw new IOException("MEDIA_ARGUMENT_INVALID");
        PhoneAppCatalog.packageName(pkg); WorkspacePolicy.requireAppAllowed(pkg);
        int user = PhoneAppCatalog.currentUser();
        String out = TaskBroker.command("/system/bin/timeout", "10", "/system/bin/env",
                "CLASSPATH=/system_ext/framework/agentos-task-broker.jar", "/system/bin/app_process", "/system/bin",
                MediaPlaybackProbe.class.getName(), Integer.toString(user), pkg).trim();
        NotebookBridge.requireCurrentUser(user);
        return parse(out, user);
    }

    static JSONObject parse(String out, int user) throws Exception {
        int start = out.indexOf("TAKU_MEDIA:");
        if (start < 0) throw new IOException("MEDIA_SESSION_UNAVAILABLE");
        JSONObject result = new JSONObject(out.substring(start + "TAKU_MEDIA:".length()));
        if (result.getInt("userId") != user) throw new IOException("ANDROID_USER_CHANGED");
        return result;
    }
}
