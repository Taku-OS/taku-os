package org.agentos.assistant;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.regex.Pattern;
import org.agentos.lab.LocalAppUpload;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A figurine app the app kit packaged without installing it. The build stages the APK and its
 * owner where every Agent worker can write, so the first time the Assistant sees them (the island
 * reminder or the chat card, right after the build) it takes them into its own storage with the
 * APK's digest and from then on installs only that copy. The chat's figurine card is the way to
 * the app; the island reminds the user once, best effort. Both Views go through [Views]: an
 * installed app opens, otherwise the local app installer shows its approval card and the app opens
 * once installed. The kept copy goes once the app is installed; after a declined or failed install
 * it stays for another View for a day, as the app kit keeps what it staged.
 */
final class FigurineApp {
    static final File READY = new File("/data/local/agentos/light-app-lab/figurine");
    private static final long KEPT_MS = 24L * 60 * 60 * 1000;
    private static final Pattern PACKAGE = Pattern.compile("org\\.agentos\\.localapp\\.figurine\\.f[0-9a-f]{32}");
    // The installer's own owner rule. The app kit records the building thread beside the APK.
    private static final Pattern OWNER = Pattern.compile("[a-zA-Z0-9_.:/-]{1,256}");

    /** Where the app kit stages a package, and where the Assistant keeps the ones it has taken. */
    record Storage(File staged, File kept) {}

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
        /** The package [apk] declares, or null when it is not a readable APK. */
        String packageOf(File apk);
        /**
         * The kept [apk]'s own label, so the reminder and card name exactly what View installs;
         * the installed app's when [apk] is null.
         */
        String label(String packageName, File apk) throws IOException;
        /** The same app's icon as a data: URI, or null when it cannot be drawn. */
        String cover(String packageName, File apk);
        void remind(String packageName, Reminder reminder) throws Exception;
        void cancel(String packageName);
        boolean installed(String packageName);
        /** Installs [apk] only if it declares [packageName]. */
        LocalAppUpload.Result install(File apk, String owner, String packageName) throws Exception;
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

    static File apk(File directory, String packageName) {
        return new File(directory, packageName + ".apk");
    }

    private static File ownerFile(File directory, String packageName) {
        return new File(directory, packageName + ".owner");
    }

    private static File digestFile(File kept, String packageName) {
        return new File(kept, packageName + ".sha256");
    }

    /** nativeFigurineReady {package}: the island reminder. The app kit's receipt never waits on it. */
    static JSONObject remind(Host host, Storage storage, JSONObject request) throws Exception {
        String name = packageName(request);
        File apk = kept(host, storage, name);
        if (apk == null) throw new IOException("FIGURINE_APP_MISSING");
        host.remind(name, Reminder.forTitle(host.label(name, apk)));
        return new JSONObject().put("package", name);
    }

    /**
     * figurine/read {package}: the chat card's name and icon, and whether a View of it is in
     * progress; FIGURINE_APP_MISSING once the app is gone.
     */
    static JSONObject read(Host host, Storage storage, Views views, JSONObject request) throws Exception {
        String name = packageName(request);
        File apk = source(host, storage, name);
        JSONObject app = new JSONObject().put("title", host.label(name, apk)).put("opening", views.pending(name));
        String cover = host.cover(name, apk);
        return cover == null ? app : app.put("coverUri", cover);
    }

    /** Null for an installed app, else its kept APK. */
    private static File source(Host host, Storage storage, String packageName) throws IOException {
        if (host.installed(packageName)) return null;
        File apk = kept(host, storage, packageName);
        if (apk == null) throw new IOException("FIGURINE_APP_MISSING");
        return apk;
    }

    /**
     * The APK the Assistant keeps for [packageName], taken from the app kit's staging the first
     * time it is asked for; null when there is none. A staged file that is not that package's APK
     * goes.
     */
    private static synchronized File kept(Host host, Storage storage, String packageName) throws IOException {
        File kept = storage.kept(), apk = apk(kept, packageName);
        Files.createDirectories(kept.toPath());
        sweep(kept);
        if (apk.isFile()) return apk;
        File staged = apk(storage.staged(), packageName), stagedOwner = ownerFile(storage.staged(), packageName);
        if (!staged.isFile()) return null;
        File part = new File(kept, packageName + ".part");
        try {
            String digest;
            try (OutputStream out = new FileOutputStream(part)) {
                digest = digest(staged, out);
            }
            boolean declared = packageName.equals(host.packageOf(part));
            if (declared) {
                String owner = owner(stagedOwner);
                Files.writeString(ownerFile(kept, packageName).toPath(), owner == null ? "" : owner);
                Files.writeString(digestFile(kept, packageName).toPath(), digest);
                Files.move(part.toPath(), apk.toPath(), StandardCopyOption.ATOMIC_MOVE);
            }
            staged.delete();
            stagedOwner.delete();
            return declared ? apk : null;
        } finally {
            part.delete();
        }
    }

    private static void sweep(File kept) {
        File[] files = kept.listFiles();
        if (files == null) return;
        long expired = System.currentTimeMillis() - KEPT_MS;
        for (File file : files) {
            if (file.lastModified() < expired) file.delete();
        }
    }

    private static void discard(File kept, String packageName) {
        apk(kept, packageName).delete();
        ownerFile(kept, packageName).delete();
        digestFile(kept, packageName).delete();
    }

    /**
     * The Views in progress, one per figurine whichever surface asked: another View of an app
     * whose View is pending joins it, so the installer never asks twice and the app opens once.
     * An installed app opens at once; only installs take turns, as the installer accepts one at a
     * time.
     */
    static final class Views {
        private final Set<String> pending = ConcurrentHashMap.newKeySet();
        private final Executor installs;

        Views(Executor installs) {
            this.installs = installs;
        }

        boolean pending(String packageName) {
            return pending.contains(packageName);
        }

        /** FIGURINE_APP_MISSING when there is nothing to open. */
        void view(Host host, Storage storage, String packageName) throws IOException {
            host.cancel(packageName);
            if (!pending.add(packageName)) return;
            File apk;
            try {
                apk = source(host, storage, packageName);
            } catch (IOException missing) {
                pending.remove(packageName);
                throw missing;
            }
            Executor runner = apk == null ? Runnable::run : installs;
            runner.execute(() -> {
                try {
                    if (apk != null && !install(host, storage, packageName, apk)) return;
                    discard(storage.kept(), packageName);
                    host.open(packageName);
                } catch (Exception failure) {
                    host.failed(packageName, failure);
                } finally {
                    pending.remove(packageName);
                }
            });
        }
    }

    /** True once installed, false when the user declined. */
    private static boolean install(Host host, Storage storage, String packageName, File apk) throws Exception {
        String recorded = Files.readString(digestFile(storage.kept(), packageName).toPath());
        if (!recorded.equals(digest(apk, OutputStream.nullOutputStream())) || !packageName.equals(host.packageOf(apk))) throw new IOException("FIGURINE_APP_CHANGED");
        LocalAppUpload.Result result = host.install(apk, owner(ownerFile(storage.kept(), packageName)), packageName);
        if (!result.installed()) return false;
        if (!packageName.equals(result.packageName())) throw new IOException("FIGURINE_PACKAGE_CHANGED");
        return true;
    }

    /** The thread that built the app, or null for the installer's legacy owner. */
    private static String owner(File record) {
        try {
            String owner = Files.readString(record.toPath(), StandardCharsets.UTF_8);
            return OWNER.matcher(owner).matches() ? owner : null;
        } catch (IOException absent) {
            return null;
        }
    }

    /** Streams [file] to [out] and returns the SHA-256 of what it streamed. */
    private static String digest(File file, OutputStream out) throws IOException {
        MessageDigest sha;
        try {
            sha = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
        try (InputStream in = new DigestInputStream(new FileInputStream(file), sha)) {
            in.transferTo(out);
        }
        return HexFormat.of().formatHex(sha.digest());
    }

    private FigurineApp() {}
}
