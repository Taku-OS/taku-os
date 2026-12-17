package org.agentos.assistant;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;
import java.util.regex.Pattern;
import org.agentos.lab.LocalAppUpload;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A figurine app the app kit packaged into READY without installing it. The chat's figurine card
 * is the way to it; the island reminds the user once, best effort. Both Views go through view():
 * an installed app opens, otherwise the local app installer shows its approval card and the app
 * opens once installed. The staged APK
 * goes once the app is installed. A declined or failed install keeps it for another View until
 * the app kit's daily sweep.
 */
final class FigurineApp {
    static final File READY = new File("/data/local/agentos/light-app-lab/figurine");
    private static final Pattern PACKAGE = Pattern.compile("org\\.agentos\\.localapp\\.figurine\\.f[0-9a-f]{32}");
    // The installer's own owner rule. The app kit records the building thread beside the APK.
    private static final Pattern OWNER = Pattern.compile("[a-zA-Z0-9_.:/-]{1,256}");

    record Reminder(String title, String body, String view, String dismiss) {
        static Reminder forTitle(String title) {
            if (Locale.getDefault().getLanguage().startsWith("zh"))
                return new Reminder(title + " 已就绪", "你的 3D 手办已生成，点击即可查看和打印。", "查看", "关闭");
            return new Reminder(title + " is ready", "Your 3D figurine is ready to view and print.", "View", "Dismiss");
        }

        JSONObject payload() throws Exception {
            return DiningFollowupIsland.payload(title, body, new JSONArray().put("view").put("dismiss"), "view");
        }
    }

    /** The Android side: the island reminder, app labels and icons, the installer and the launcher. */
    interface Host {
        /**
         * The staged [apk]'s own label, so the reminder and card name exactly what View installs;
         * the installed app's when [apk] is null.
         */
        String label(String packageName, File apk) throws IOException;
        /** The same app's icon as a data: URI, or null when it cannot be drawn. */
        String cover(String packageName, File apk);
        void remind(String packageName, Reminder reminder) throws Exception;
        void cancel(String packageName);
        boolean installed(String packageName);
        LocalAppUpload.Result install(File apk, String owner) throws Exception;
        void open(String packageName);
        void failed(String packageName, Exception failure);
    }

    static String packageName(String value) throws IOException {
        if (value == null || !PACKAGE.matcher(value).matches()) throw new IOException("INVALID_FIGURINE_PACKAGE");
        return value;
    }

    /** A request whose only field is the figurine's package. */
    static String packageName(JSONObject request) throws IOException {
        for (var keys = request.keys(); keys.hasNext(); ) {
            if (!"package".equals(keys.next())) throw new IOException("UNSUPPORTED_PARAMETER");
        }
        return packageName(request.optString("package", null));
    }

    static File apk(File ready, String packageName) {
        return new File(ready, packageName + ".apk");
    }

    private static File ownerFile(File ready, String packageName) {
        return new File(ready, packageName + ".owner");
    }

    /** nativeFigurineReady {package}: the island reminder. The app kit's receipt never waits on it. */
    static JSONObject remind(Host host, File ready, JSONObject request) throws Exception {
        String name = packageName(request);
        File apk = apk(ready, name);
        if (!apk.isFile()) throw new IOException("FIGURINE_APP_MISSING");
        host.remind(name, Reminder.forTitle(host.label(name, apk)));
        return new JSONObject().put("package", name);
    }

    /** figurine/read {package}: the chat card's name and icon, FIGURINE_APP_MISSING once the app is gone. */
    static JSONObject read(Host host, File ready, JSONObject request) throws Exception {
        String name = packageName(request);
        File apk = source(host, ready, name);
        JSONObject app = new JSONObject().put("title", host.label(name, apk));
        String cover = host.cover(name, apk);
        return cover == null ? app : app.put("coverUri", cover);
    }

    /** Before the chat's View is queued, so the card can report an app that is gone. */
    static void requireAvailable(Host host, File ready, String packageName) throws IOException {
        source(host, ready, packageName);
    }

    /** Null for an installed app, else its staged APK. */
    private static File source(Host host, File ready, String packageName) throws IOException {
        if (host.installed(packageName)) return null;
        File apk = apk(ready, packageName);
        if (!apk.isFile()) throw new IOException("FIGURINE_APP_MISSING");
        return apk;
    }

    static void view(Host host, File ready, String packageName) {
        host.cancel(packageName);
        try {
            File apk = source(host, ready, packageName);
            if (apk != null) {
                LocalAppUpload.Result result = host.install(apk, owner(ready, packageName));
                if (!result.installed()) return;
                if (!packageName.equals(result.packageName())) throw new IOException("FIGURINE_PACKAGE_CHANGED");
            }
            apk(ready, packageName).delete();
            ownerFile(ready, packageName).delete();
            host.open(packageName);
        } catch (Exception failure) {
            host.failed(packageName, failure);
        }
    }

    /** The thread that built the app, or null for the installer's legacy owner. */
    private static String owner(File ready, String packageName) {
        try {
            String owner = new String(Files.readAllBytes(ownerFile(ready, packageName).toPath()), StandardCharsets.UTF_8);
            return OWNER.matcher(owner).matches() ? owner : null;
        } catch (IOException absent) {
            return null;
        }
    }

    private FigurineApp() {}
}
