package org.agentos.lab;

import android.content.Context;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Looper;
import android.os.UserHandle;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import org.json.JSONObject;

/** Play or pause the selected user’s active Spotify session, then read back state. */
public final class SpotifyMediaController {
    static final Set<String> COMMANDS = Set.of("play", "pause");

    public static void main(String[] args) {
        try {
            if (args.length < 3 || !args[1].matches("[0-9]{1,6}")) throw new IOException("MEDIA_ARGUMENT_INVALID");
            String mode = args[0];
            int userId = Integer.parseInt(args[1]);
            String pkg = args[2];
            PhoneAppCatalog.packageName(pkg);
            if (!PhoneSpotify.SPOTIFY_PACKAGE.equals(pkg)) throw new IOException("MEDIA_ARGUMENT_INVALID");

            Looper.prepareMainLooper();
            Object thread = Class.forName("android.app.ActivityThread").getMethod("systemMain").invoke(null);
            Context system = (Context) thread.getClass().getMethod("getSystemContext").invoke(thread);
            UserHandle user = (UserHandle) UserHandle.class.getMethod("of", int.class).invoke(null, userId);
            Context context = (Context) Context.class.getMethod("createContextAsUser", UserHandle.class, int.class).invoke(system, user, 0);
            Class<?> initializer = Class.forName("android.media.MediaFrameworkPlatformInitializer");
            Class<?> serviceManager = Class.forName("android.media.MediaServiceManager");
            if (initializer.getMethod("getMediaServiceManager").invoke(null) == null) {
                initializer.getMethod("setMediaServiceManager", serviceManager)
                        .invoke(null, serviceManager.getConstructor().newInstance());
            }
            if (android.os.Process.myUid() == 2000) context = context.createPackageContext("com.android.shell", 0);
            MediaSessionManager manager = context.getSystemService(MediaSessionManager.class);
            @SuppressWarnings("unchecked")
            List<MediaController> active = (List<MediaController>)
                    MediaSessionManager.class.getMethod("getActiveSessionsForUser",
                            android.content.ComponentName.class, UserHandle.class).invoke(manager, null, user);

            if ("control".equals(mode)) {
                if (args.length != 4 || !COMMANDS.contains(args[3])) throw new IOException("MEDIA_COMMAND_INVALID");
                String command = args[3];
                MediaController target = null;
                for (MediaController controller : active) {
                    if (pkg.equals(controller.getPackageName())) {
                        target = controller;
                        break;
                    }
                }
                if (target == null) {
                    System.out.println("TAKU_MEDIA_CTRL_ERROR:SPOTIFY_NO_ACTIVE_SESSION");
                    System.exit(2);
                }
                MediaController.TransportControls controls = target.getTransportControls();
                switch (command) {
                    case "play" -> controls.play();
                    case "pause" -> controls.pause();
                    default -> throw new IOException("MEDIA_COMMAND_INVALID");
                }
                try { Thread.sleep(250); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                PlaybackState after = null;
                try { after = target.getPlaybackState(); } catch (Exception ignored) {}
                System.out.println("TAKU_MEDIA_CTRL:" + new JSONObject()
                        .put("ok", true)
                        .put("userId", userId)
                        .put("packageName", pkg)
                        .put("command", command)
                        .put("effectiveCommand", command)
                        .put("backgroundScreenUsed", false)
                        .put("session", MediaPlaybackProbe.snapshot(pkg, after)));
                System.exit(0);
            }

            throw new IOException("MEDIA_MODE_INVALID");
        } catch (Exception failure) {
            String code = failure.getMessage();
            if (code == null || !code.matches("[A-Z0-9_]{3,64}")) code = "MEDIA_SESSION_UNAVAILABLE";
            System.out.println("TAKU_MEDIA_CTRL_ERROR:" + code);
            System.exit(1);
        }
    }
}
