package org.agentos.assistant;

import java.io.File;
import java.io.IOException;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.agentos.lab.LocalAppUpload;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A figurine app the app kit packaged but nobody installed yet. The island offers it without
 * interrupting the user; only their View submits it to the local app installer, whose approval
 * card they confirm, and the installed app then opens. Dismiss and a declined approval discard it.
 */
final class FigurineOffer {
    static final File READY = new File("/data/local/agentos/light-app-lab/figurine");
    private static final Pattern PACKAGE = Pattern.compile("org\\.agentos\\.localapp\\.figurine\\.f[0-9a-f]{32}");
    // The installer's own owner rule; a missing owner is recorded as legacy.
    private static final Pattern OWNER = Pattern.compile("[a-zA-Z0-9_.:/-]{1,256}");

    record App(String packageName, String owner) {
        static App of(String packageName, String owner) throws IOException {
            if (packageName == null || !PACKAGE.matcher(packageName).matches()) throw new IOException("INVALID_FIGURINE_PACKAGE");
            if (owner != null && !OWNER.matcher(owner).matches()) throw new IOException("INVALID_FIGURINE_OWNER");
            return new App(packageName, owner);
        }

        File apk(File ready) {
            return new File(ready, packageName + ".apk");
        }
    }

    record Card(String title, String body, String view, String dismiss) {
        static Card forTitle(String title) {
            if (Locale.getDefault().getLanguage().startsWith("zh"))
                return new Card(title + " 已就绪", "你的 3D 手办已生成，点击即可查看和打印。", "查看", "关闭");
            return new Card(title + " is ready", "Your 3D figurine is ready to view and print.", "View", "Dismiss");
        }

        JSONObject payload() throws Exception {
            return DiningFollowupIsland.payload(title, body, new JSONArray().put("view").put("dismiss"), "view");
        }
    }

    /** The Android side: the island card, the APK's own label, the installer and the launcher. */
    interface Host {
        String label(File apk, String packageName) throws IOException;
        void post(App app, Card card) throws Exception;
        void cancel(String packageName);
        boolean installed(String packageName);
        LocalAppUpload.Result install(File apk, String owner) throws Exception;
        void open(String packageName);
        void failed(String packageName, Exception failure);
    }

    /** nativeFigurineReady: {package, owner?} for an APK the app kit left in READY. */
    static JSONObject offer(Host host, File ready, JSONObject request) throws Exception {
        for (var keys = request.keys(); keys.hasNext(); ) {
            if (!Set.of("package", "owner").contains(keys.next())) throw new IOException("UNSUPPORTED_PARAMETER");
        }
        App app = App.of(request.optString("package", null), request.optString("owner", null));
        File apk = app.apk(ready);
        if (!apk.isFile()) throw new IOException("FIGURINE_APP_MISSING");
        host.post(app, Card.forTitle(host.label(apk, app.packageName())));
        return new JSONObject().put("offered", true).put("package", app.packageName());
    }

    /** View: install on the user's approval, then open. A failed attempt puts the card back. */
    static void view(Host host, File ready, App app) {
        host.cancel(app.packageName());
        File apk = app.apk(ready);
        try {
            if (host.installed(app.packageName())) {
                apk.delete();
                host.open(app.packageName());
                return;
            }
            if (!apk.isFile()) return;
            LocalAppUpload.Result result = host.install(apk, app.owner());
            if (!app.packageName().equals(result.packageName())) throw new IOException("FIGURINE_PACKAGE_CHANGED");
            apk.delete();
            if (result.installed()) host.open(app.packageName());
        } catch (Exception failure) {
            host.failed(app.packageName(), failure);
            try {
                if (apk.isFile()) host.post(app, Card.forTitle(host.label(apk, app.packageName())));
            } catch (Exception unavailable) {
                apk.delete();
            }
        }
    }

    static void dismiss(Host host, File ready, App app) {
        host.cancel(app.packageName());
        app.apk(ready).delete();
    }

    private FigurineOffer() {}
}
