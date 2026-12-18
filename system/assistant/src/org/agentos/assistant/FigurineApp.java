package org.agentos.assistant;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import org.agentos.lab.LocalAppUpload;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A figurine app the app kit packaged into READY without installing it. The chat's figurine card
 * is the way to it; the island reminds the user once, best effort. Every entry goes through
 * [VIEWS]: an installed app opens, otherwise the local app installer shows its approval card and
 * the app opens once installed. As with a menu app, the installer gets what the app kit built: its
 * approval card, signing and integrity checks are the trust boundary, and `begin` names the
 * receipt's package so it takes no other. The staged APK goes once the app is installed; a
 * declined or failed install keeps it for another View until the app kit's daily sweep.
 */
final class FigurineApp {
    static final File READY = new File("/data/local/agentos/light-app-lab/figurine");
    // The installer's own owner rule. The app kit records the building thread beside the APK.
    private static final Pattern OWNER = Pattern.compile("[a-zA-Z0-9_.:/-]{1,256}");
    /** The Assistant's one guard: installs take turns on one thread, so a View returns at once. */
    static final Views VIEWS = new Views(Executors.newSingleThreadExecutor());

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

    /** The package an app declares, its label and its icon as a data: URI (null when it cannot be drawn). */
    record Card(String packageName, String title, String cover) {}

    /** The Android side: the island reminder, app labels and icons, the installer and the launcher. */
    interface Host {
        /** The installed app's card when [apk] is null, else the card [apk] declares; null when there is none. */
        Card card(String packageName, File apk);
        void remind(String packageName, Reminder reminder) throws Exception;
        void cancel(String packageName);
        boolean installed(String packageName);
        /** Uploads [apk] without following a link in its place; the installer rejects it unless it declares [packageName]. */
        LocalAppUpload.Result install(File apk, String owner, String packageName) throws Exception;
        void open(String packageName);
        void failed(String packageName, Exception failure);
    }

    static File apk(File ready, String packageName) {
        return new File(ready, packageName + ".apk");
    }

    private static File ownerFile(File ready, String packageName) {
        return new File(ready, packageName + ".owner");
    }

    /** The APK the app kit staged, never a link or anything else put in its place. */
    private static boolean staged(File apk) {
        return Files.isRegularFile(apk.toPath(), LinkOption.NOFOLLOW_LINKS);
    }

    private static Card card(Host host, File ready, String packageName) throws IOException {
        Card installed = host.card(packageName, null);
        if (installed != null) return installed;
        File apk = apk(ready, packageName);
        Card staged = staged(apk) ? host.card(packageName, apk) : null;
        if (staged != null) {
            if (!packageName.equals(staged.packageName())) throw new IOException("FIGURINE_APP_MISSING");
            return staged;
        }
        // A View installs the app before it removes the APK: settle whether the APK is gone, then look
        // for the app a last time, so an install finishing in between never reads as missing.
        boolean stillStaged = staged(apk);
        installed = host.card(packageName, null);
        if (installed != null) return installed;
        throw new IOException(stillStaged ? "FIGURINE_APP_UNREADABLE" : "FIGURINE_APP_MISSING");
    }

    /**
     * The reminder, the chat card's read and both Views of every figurine, in one place. One View
     * per figurine at a time, whichever surface asked: another View of an app whose View is running
     * joins it, so the installer never asks twice and the app opens once. An installed app opens at
     * once; only installs take turns, as the installer accepts one at a time.
     */
    static final class Views {
        private final Set<String> running = ConcurrentHashMap.newKeySet();
        // Guarded by this: figurines a View has reached. Their reminder has done its job.
        private final Set<String> viewed = new HashSet<>();
        private final Executor installs;

        Views(Executor installs) {
            this.installs = installs;
        }

        boolean running(String packageName) {
            return running.contains(packageName);
        }

        /**
         * nativeFigurineReady {package}: the island reminder, unless a View got there first or the
         * app is already installed. The app kit's receipt never waits on it, so it may arrive after
         * the user tapped View on the chat card; the reminder and a View's start share one lock, so a
         * late reminder never brings the island back.
         */
        synchronized JSONObject remind(Host host, File ready, JSONObject request) throws Exception {
            String name = FigurinePackage.of(request);
            JSONObject reply = new JSONObject().put("package", name);
            if (viewed.contains(name) || host.installed(name)) return reply.put("reminded", false);
            host.remind(name, Reminder.forTitle(card(host, ready, name).title()));
            return reply.put("reminded", true);
        }

        /**
         * figurine/read {package}: the chat card's name and icon, and whether a View of it is running.
         * FIGURINE_APP_MISSING once the app is gone; FIGURINE_APP_UNREADABLE, worth asking again,
         * while its APK cannot be parsed.
         */
        JSONObject read(Host host, File ready, JSONObject request) throws Exception {
            String name = FigurinePackage.of(request);
            Card card = card(host, ready, name);
            JSONObject reply = new JSONObject().put("title", card.title()).put("opening", running(name));
            return card.cover() == null ? reply : reply.put("coverUri", card.cover());
        }

        /**
         * The chat card's View: FIGURINE_APP_MISSING when there is nothing to open, and a launch the
         * system refuses, go back to the card.
         */
        void view(Host host, File ready, String packageName) throws IOException {
            synchronized (this) {
                viewed.add(packageName);
                host.cancel(packageName);
                if (!running.add(packageName)) return;
            }
            // Whoever holds the package in [running] releases it: this call, unless its install was queued.
            boolean queued = false;
            try {
                if (host.installed(packageName)) {
                    host.open(packageName);
                    return;
                }
                File apk = apk(ready, packageName);
                if (!staged(apk)) throw new IOException("FIGURINE_APP_MISSING");
                installs.execute(() -> {
                    try {
                        install(host, ready, packageName, apk);
                    } catch (Exception failure) {
                        host.failed(packageName, failure);
                    } finally {
                        running.remove(packageName);
                    }
                });
                queued = true;
            } finally {
                if (!queued) running.remove(packageName);
            }
        }

        /** The island's View answers no one, so whatever stops it ends at [Host.failed], as a failed install does. */
        void viewFromIsland(Host host, File ready, String packageName) {
            try {
                view(host, ready, packageName);
            } catch (Exception failure) {
                host.failed(packageName, failure);
            }
        }
    }

    /** Opens the app once the user approved its install; a declined one keeps the APK for another View. */
    private static void install(Host host, File ready, String packageName, File apk) throws Exception {
        // The APK may have gone or been replaced while the install waited its turn.
        if (!staged(apk)) throw new IOException("FIGURINE_APP_MISSING");
        File ownerFile = ownerFile(ready, packageName);
        if (!host.install(apk, owner(ownerFile), packageName).installed()) return;
        // The installed app opens even if its staged copy cannot be removed.
        apk.delete();
        ownerFile.delete();
        host.open(packageName);
    }

    /** The thread that built the app, or null for the installer's legacy owner. */
    private static String owner(File record) {
        try (InputStream in = Files.newInputStream(record.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            String owner = new String(in.readNBytes(257), StandardCharsets.UTF_8);
            return OWNER.matcher(owner).matches() ? owner : null;
        } catch (IOException absent) {
            return null;
        }
    }

    private FigurineApp() {}
}
