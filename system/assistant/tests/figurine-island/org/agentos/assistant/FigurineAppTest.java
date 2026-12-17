package org.agentos.assistant;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import org.agentos.lab.LocalAppUpload;
import org.json.JSONObject;

/**
 * Reminder, chat card read and View against a recording host: no notifications, installer or
 * launcher. A test APK's bytes are the package it declares.
 */
public final class FigurineAppTest implements FigurineApp.Host {
    private static final String PACKAGE = "org.agentos.localapp.figurine.f0123456789abcdef0123456789abcdef";
    private static final String OTHER = "org.agentos.localapp.figurine.ffedcba9876543210fedcba9876543210";
    private static int checks;
    private final List<String> events = new ArrayList<>();
    private boolean alreadyInstalled, unreadable;
    private Exception installFailure;
    private LocalAppUpload.Result installResult = new LocalAppUpload.Result(true, PACKAGE);

    private static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }

    private interface Action { void run() throws Exception; }

    private static void rejected(Action action, String code) throws Exception {
        try {
            action.run();
        } catch (IOException expected) {
            check(code.equals(expected.getMessage()), code + " instead of " + expected.getMessage());
            return;
        }
        throw new AssertionError("Accepted " + code);
    }

    @Override public String packageOf(File apk) {
        try {
            return Files.readString(apk.toPath());
        } catch (IOException unreadable) {
            return null;
        }
    }

    @Override public String label(String packageName, File apk) throws IOException {
        if (unreadable) throw new IOException("FIGURINE_APP_INVALID");
        return apk == null ? "Installed Nailong" : "Nailong";
    }

    @Override public String cover(String packageName, File apk) {
        return unreadable ? null : apk == null ? "data:installed" : "data:staged";
    }

    @Override public void remind(String packageName, FigurineApp.Reminder reminder) throws Exception {
        events.add("remind " + packageName + " " + reminder.title());
    }

    @Override public void cancel(String packageName) { events.add("cancel " + packageName); }

    @Override public boolean installed(String packageName) { return alreadyInstalled; }

    @Override public LocalAppUpload.Result install(File apk, String owner, String packageName) throws Exception {
        events.add("install " + apk.getParentFile().getName() + "/" + apk.getName() + " " + owner + " " + packageName);
        if (installFailure != null) throw installFailure;
        return installResult;
    }

    @Override public void open(String packageName) { events.add("open " + packageName); }

    @Override public void failed(String packageName, Exception failure) { events.add("failed " + failure.getMessage()); }

    /** Installs wait here until the test runs them. */
    private static final class Installs implements java.util.concurrent.Executor {
        final Queue<Runnable> queued = new ArrayDeque<>();
        @Override public void execute(Runnable install) { queued.add(install); }
        void runAll() {
            while (!queued.isEmpty()) queued.remove().run();
        }
    }

    public static void main(String[] args) throws Exception {
        File root = new File(args[0]);
        Locale previous = Locale.getDefault();
        try {
            Locale.setDefault(Locale.ENGLISH);
            reminders();
            requests(storage(root, "requests"));
            reads(storage(root, "reads"));
            views(storage(root, "views"));
            concurrentViews(storage(root, "concurrent"));
            tampering(storage(root, "tampering"));
        } finally {
            Locale.setDefault(previous);
        }
        System.out.println("FigurineAppTest: " + checks + " checks passed (recording host; no device actions)");
    }

    private static FigurineApp.Storage storage(File root, String name) throws IOException {
        File staged = Files.createDirectories(new File(root, name + "/staged").toPath()).toFile();
        return new FigurineApp.Storage(staged, new File(root, name + "/kept"));
    }

    private static void stage(FigurineApp.Storage storage, String declared, String owner) throws IOException {
        Files.writeString(FigurineApp.apk(storage.staged(), PACKAGE).toPath(), declared);
        if (owner != null) Files.writeString(new File(storage.staged(), PACKAGE + ".owner").toPath(), owner);
    }

    private static List<String> names(File directory) {
        String[] names = directory.list();
        if (names == null) return List.of();
        Arrays.sort(names);
        return List.of(names);
    }

    private static List<String> kept(String packageName) {
        return List.of(packageName + ".apk", packageName + ".owner", packageName + ".sha256");
    }

    private static void reminders() throws Exception {
        FigurineApp.Reminder reminder = FigurineApp.Reminder.forTitle("Nailong");
        check(reminder.equals(new FigurineApp.Reminder("Nailong is ready", "Your 3D figurine is ready to view and print.",
                "View", "Dismiss")), "English reminder");
        JSONObject payload = reminder.payload(), expanded = payload.getJSONObject("expanded");
        check(payload.getInt("version") == 2 && payload.getInt("timeoutS") == 28_800, "Island v2 for eight hours");
        check("view".equals(expanded.getString("primaryAction")) && "view".equals(expanded.getString("tapAction"))
                && "[\"view\",\"dismiss\"]".equals(expanded.getJSONArray("actions").toString()), "View and Dismiss");
        Locale.setDefault(Locale.SIMPLIFIED_CHINESE);
        check(FigurineApp.Reminder.forTitle("奶龙").equals(new FigurineApp.Reminder("奶龙 已就绪",
                "你的 3D 手办已生成，点击即可查看和打印。", "查看", "关闭")), "Chinese reminder");
        Locale.setDefault(Locale.ENGLISH);
    }

    private static void requests(FigurineApp.Storage storage) throws Exception {
        FigurineAppTest host = new FigurineAppTest();
        JSONObject request = new JSONObject().put("package", PACKAGE);
        rejected(() -> FigurineApp.remind(host, storage, request), "FIGURINE_APP_MISSING");
        stage(storage, PACKAGE, "thread-1");
        rejected(() -> FigurineApp.remind(host, storage, new JSONObject(request.toString()).put("owner", "thread-1")),
                "UNSUPPORTED_PARAMETER");
        for (String name : List.of("org.agentos.localapp.menu.m0123456789abcdef0123456789abcdef",
                PACKAGE.toUpperCase(Locale.ROOT), PACKAGE + "0", "../" + PACKAGE)) {
            rejected(() -> FigurineApp.remind(host, storage, new JSONObject().put("package", name)), "INVALID_FIGURINE_PACKAGE");
        }
        check(host.events.isEmpty() && names(storage.kept()).isEmpty(), "A rejected request neither reminds nor takes the package");

        check(PACKAGE.equals(FigurineApp.remind(host, storage, request).getString("package")), "Reminder reply");
        check(host.events.equals(List.of("remind " + PACKAGE + " Nailong is ready")), "The reminder names the APK's label");
        check(names(storage.staged()).isEmpty() && names(storage.kept()).equals(kept(PACKAGE)),
                "The first reminder takes the staged APK and owner into the Assistant's storage");
        check("thread-1".equals(Files.readString(new File(storage.kept(), PACKAGE + ".owner").toPath())), "The owner is kept");

        stage(storage, OTHER, "thread-2");
        check(PACKAGE.equals(FigurineApp.remind(host, storage, request).getString("package"))
                && PACKAGE.equals(Files.readString(FigurineApp.apk(storage.kept(), PACKAGE).toPath()))
                && "thread-1".equals(Files.readString(new File(storage.kept(), PACKAGE + ".owner").toPath())),
                "A file staged again after the Assistant took the package changes nothing it keeps");
    }

    private static void reads(FigurineApp.Storage storage) throws Exception {
        JSONObject request = new JSONObject().put("package", PACKAGE);
        FigurineAppTest host = new FigurineAppTest();
        FigurineApp.Views views = new FigurineApp.Views(new Installs());
        rejected(() -> FigurineApp.read(host, storage, views, request), "FIGURINE_APP_MISSING");
        rejected(() -> FigurineApp.read(host, storage, views, new JSONObject().put("package", "x")), "INVALID_FIGURINE_PACKAGE");

        stage(storage, OTHER, "thread-1");
        rejected(() -> FigurineApp.read(host, storage, views, request), "FIGURINE_APP_MISSING");
        check(names(storage.staged()).isEmpty() && names(storage.kept()).isEmpty(),
                "A staged APK that declares another package is not the receipt's app and goes");

        stage(storage, PACKAGE, null);
        check(FigurineApp.read(host, storage, views, request).similar(new JSONObject().put("title", "Nailong")
                .put("opening", false).put("coverUri", "data:staged")),
                "Before installation the card shows the kept APK's label and icon");
        check(names(storage.kept()).equals(kept(PACKAGE)), "The card's first read takes the package too");

        host.alreadyInstalled = true;
        check(FigurineApp.read(host, storage, views, request).similar(new JSONObject().put("title", "Installed Nailong")
                .put("opening", false).put("coverUri", "data:installed")), "Once installed the card shows the installed app");
        host.unreadable = true;
        rejected(() -> FigurineApp.read(host, storage, views, request), "FIGURINE_APP_INVALID");
        check(host.events.isEmpty(), "Reading never reminds, installs or opens");
    }

    private static List<String> view(FigurineAppTest host, FigurineApp.Storage storage) throws IOException {
        Installs installs = new Installs();
        new FigurineApp.Views(installs).view(host, storage, PACKAGE);
        installs.runAll();
        return host.events;
    }

    private static void views(FigurineApp.Storage storage) throws Exception {
        String cancel = "cancel " + PACKAGE, install = "install kept/" + PACKAGE + ".apk thread-1 " + PACKAGE, open = "open " + PACKAGE;
        stage(storage, PACKAGE, "thread-1");

        FigurineAppTest host = new FigurineAppTest();
        host.installResult = new LocalAppUpload.Result(false, PACKAGE);
        check(view(host, storage).equals(List.of(cancel, install)) && names(storage.kept()).equals(kept(PACKAGE)),
                "A declined approval keeps the package for another View");

        host = new FigurineAppTest();
        host.installFailure = new IOException("Installer is busy");
        check(view(host, storage).equals(List.of(cancel, install, "failed Installer is busy")) && names(storage.kept()).equals(kept(PACKAGE)),
                "A failed install keeps the package");

        host = new FigurineAppTest();
        host.installResult = new LocalAppUpload.Result(true, "org.agentos.localapp.other");
        check(view(host, storage).equals(List.of(cancel, install, "failed FIGURINE_PACKAGE_CHANGED")),
                "Only the receipt's package opens");

        host = new FigurineAppTest();
        check(view(host, storage).equals(List.of(cancel, install, open)) && names(storage.kept()).isEmpty(),
                "Not installed: View installs the kept APK for its package on approval, removes it and opens the app");

        host = new FigurineAppTest();
        host.alreadyInstalled = true;
        check(view(host, storage).equals(List.of(cancel, open)), "Installed: View just opens the app");

        host = new FigurineAppTest();
        FigurineAppTest missing = host;
        rejected(() -> view(missing, storage), "FIGURINE_APP_MISSING");
        check(host.events.equals(List.of(cancel)), "Nothing to open once the package is gone");

        stage(storage, PACKAGE, "a b");
        host = new FigurineAppTest();
        check(view(host, storage).equals(List.of(cancel, "install kept/" + PACKAGE + ".apk null " + PACKAGE, open)),
                "An unusable owner record installs as the legacy owner");
    }

    private static void concurrentViews(FigurineApp.Storage storage) throws Exception {
        JSONObject request = new JSONObject().put("package", PACKAGE);
        String cancel = "cancel " + PACKAGE, install = "install kept/" + PACKAGE + ".apk thread-1 " + PACKAGE, open = "open " + PACKAGE;
        Installs installs = new Installs();
        FigurineApp.Views views = new FigurineApp.Views(installs);
        FigurineAppTest host = new FigurineAppTest();
        host.installResult = new LocalAppUpload.Result(false, PACKAGE);
        stage(storage, PACKAGE, "thread-1");

        views.view(host, storage, PACKAGE);
        views.view(host, storage, PACKAGE);
        check(installs.queued.size() == 1, "A second View while the first is pending joins it");
        check(FigurineApp.read(host, storage, views, request).getBoolean("opening"), "The card sees the pending View");

        // Another figurine that is already installed opens without waiting for that install.
        FigurineAppTest installed = new FigurineAppTest();
        installed.alreadyInstalled = true;
        views.view(installed, storage, OTHER);
        check(installed.events.equals(List.of("cancel " + OTHER, "open " + OTHER)) && installs.queued.size() == 1,
                "An installed app opens at once, ahead of another app's pending approval");

        installs.runAll();
        check(host.events.equals(List.of(cancel, cancel, install)), "One approval for the joined Views; the declined one asks no more");
        check(!FigurineApp.read(host, storage, views, request).getBoolean("opening"), "The View is over once the user answered");

        host.installResult = new LocalAppUpload.Result(true, PACKAGE);
        host.events.clear();
        views.view(host, storage, PACKAGE);
        installs.runAll();
        check(host.events.equals(List.of(cancel, install, open)), "After the declined View another one may install");

        host.events.clear();
        FigurineAppTest gone = host;
        rejected(() -> views.view(gone, storage, PACKAGE), "FIGURINE_APP_MISSING");
        check(!views.pending(PACKAGE), "A View with nothing to open does not stay pending");
    }

    private static void tampering(FigurineApp.Storage storage) throws Exception {
        String cancel = "cancel " + PACKAGE;
        stage(storage, PACKAGE, "thread-1");
        FigurineApp.read(new FigurineAppTest(), storage, new FigurineApp.Views(new Installs()), new JSONObject().put("package", PACKAGE));

        File keptApk = FigurineApp.apk(storage.kept(), PACKAGE);
        Files.writeString(keptApk.toPath(), PACKAGE + " ");
        FigurineAppTest host = new FigurineAppTest();
        check(view(host, storage).equals(List.of(cancel, "failed FIGURINE_APP_CHANGED")),
                "A kept APK that is no longer the build the Assistant took is never submitted");

        Files.writeString(keptApk.toPath(), OTHER);
        Files.writeString(new File(storage.kept(), PACKAGE + ".sha256").toPath(),
                java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(OTHER.getBytes())));
        host = new FigurineAppTest();
        check(view(host, storage).equals(List.of(cancel, "failed FIGURINE_APP_CHANGED")),
                "An APK that declares another package is never submitted, whatever digest is recorded");
    }
}
