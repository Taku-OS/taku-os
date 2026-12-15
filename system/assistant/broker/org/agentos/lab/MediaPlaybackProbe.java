package org.agentos.lab;

import android.content.Context;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Looper;
import android.os.SystemClock;
import android.os.UserHandle;
import java.io.IOException;
import org.json.*;

/** Read-only, current-user/package scoped Android media session snapshot; no transport commands. */
public final class MediaPlaybackProbe {
    static JSONObject snapshot(String pkg, PlaybackState state) throws JSONException {
        JSONObject item = new JSONObject().put("packageName", pkg);
        if (state != null) item.put("state", state.getState()).put("positionMs", state.getPosition())
                .put("speed", state.getPlaybackSpeed()).put("updatedElapsedMs", state.getLastPositionUpdateTime());
        return item;
    }

    public static void main(String[] args) {
        try {
            if (args.length != 2 || !args[0].matches("[0-9]{1,6}")) throw new IOException("MEDIA_USER_INVALID");
            PhoneAppCatalog.packageName(args[1]);
            if (!PhoneSpotify.SPOTIFY_PACKAGE.equals(args[1])) throw new IOException("MEDIA_ARGUMENT_INVALID");
            Looper.prepareMainLooper();
            Object thread = Class.forName("android.app.ActivityThread").getMethod("systemMain").invoke(null);
            Context system = (Context) thread.getClass().getMethod("getSystemContext").invoke(thread);
            UserHandle user = (UserHandle) UserHandle.class.getMethod("of", int.class).invoke(null, Integer.parseInt(args[0]));
            Context context = (Context) Context.class.getMethod("createContextAsUser", UserHandle.class, int.class).invoke(system, user, 0);
            // app_process is not forked from Zygote's media bootstrap. Initialize the standard
            // service registerer once in this short-lived helper, without altering system state.
            Class<?> initializer = Class.forName("android.media.MediaFrameworkPlatformInitializer");
            Class<?> serviceManager = Class.forName("android.media.MediaServiceManager");
            if (initializer.getMethod("getMediaServiceManager").invoke(null) == null)
                initializer.getMethod("setMediaServiceManager", serviceManager)
                        .invoke(null, serviceManager.getConstructor().newInstance());
            if (android.os.Process.myUid() == 2000) context = context.createPackageContext("com.android.shell", 0);
            MediaSessionManager manager = context.getSystemService(MediaSessionManager.class);
            JSONArray sessions = new JSONArray();
            // The public overload uses the process user, not the Context's user. The
            // broker runs as system, so explicitly request the verified foreground user.
            @SuppressWarnings("unchecked")
            java.util.List<MediaController> active = (java.util.List<MediaController>)
                    MediaSessionManager.class.getMethod("getActiveSessionsForUser",
                            android.content.ComponentName.class, UserHandle.class).invoke(manager, null, user);
            for (MediaController controller : active) {
                if (!args[1].equals(controller.getPackageName())) continue;
                PlaybackState state = null;
                try { state = controller.getPlaybackState(); } catch (Exception ignored) {}
                sessions.put(snapshot(args[1], state));
            }
            System.out.println("TAKU_MEDIA:" + new JSONObject().put("sessions", sessions)
                    .put("observedElapsedMs", SystemClock.elapsedRealtime()).put("positionIsLastReported", true)
                    .put("userId", Integer.parseInt(args[0])).put("hasSession", sessions.length() > 0));
            System.exit(0);
        } catch (Exception failure) {
            System.out.println("MEDIA_SESSION_UNAVAILABLE"); System.exit(1);
        }
    }
}
