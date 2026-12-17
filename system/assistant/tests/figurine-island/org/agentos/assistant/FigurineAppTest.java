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
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import org.agentos.lab.LocalAppUpload;
import org.json.JSONObject;

/**
 * Reminder, chat card read and View against a recording host: no notifications, installer or
 * launcher. A test APK's bytes are the package it declares; any other bytes do not parse.
 */
public final class FigurineAppTest implements FigurineApp.Host {
    private static final String PACKAGE = "org.agentos.localapp.figurine.f0123456789abcdef0123456789abcdef";
    private static final String OTHER = "org.agentos.localapp.figurine.ffedcba9876543210fedcba9876543210";
    private static int checks;
    private final List<String> events = new ArrayList<>();
    private boolean alreadyInstalled;
    /** The View installs the app and removes its APK while this read parses it. */
    private boolean installedWhileParsing;
    /** The View installs the app and removes this APK right after the read's [installedAfterLookup]th installed-app lookup. */
    private File installedApk;
    private int installedAfterLookup;
    private int lookups;
    private RuntimeException installedFailure;
    private Exception installFailure;
    private RuntimeException openFailure;
    private boolean approved = true;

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

    @Override public FigurineApp.Card card(String packageName, File apk) {
        if (apk == null) {
            FigurineApp.Card installed = alreadyInstalled ? new FigurineApp.Card(packageName, "Installed Nailong", "data:installed") : null;
            if (++lookups == installedAfterLookup) {
                installedApk.delete();
                alreadyInstalled = true;
            }
            return installed;
        }
        if (installedWhileParsing) {
            apk.delete();
            alreadyInstalled = true;
            return null;
        }
        try {
            String declared = Files.readString(apk.toPath());
            return declared.startsWith("org.agentos.") ? new FigurineApp.Card(declared, "Nailong", "data:staged") : null;
        } catch (IOException gone) {
            return null;
        }
    }

    @Override public void remind(String packageName, FigurineApp.Reminder reminder) {
        events.add("remind " + packageName + " " + reminder.title());
    }

    @Override public void cancel(String packageName) { events.add("cancel " + packageName); }

    @Override public boolean installed(String packageName) {
        if (installedFailure != null) throw installedFailure;
        return alreadyInstalled;
    }

    @Override public LocalAppUpload.Result install(File apk, String owner, String packageName) throws Exception {
        events.add("install " + apk.getName() + " " + owner + " " + packageName);
        if (installFailure != null) throw installFailure;
        return new LocalAppUpload.Result(approved, packageName);
    }

    @Override public void open(String packageName) {
        if (openFailure != null) throw openFailure;
        events.add("open " + packageName);
    }

    @Override public void failed(String packageName, Exception failure) { events.add("failed " + failure.getMessage()); }

    /** Installs wait here until the test runs them. */
    private static final class Installs implements Executor {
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
            requests(ready(root, "requests"));
            reads(ready(root, "reads"));
            views(ready(root, "views"));
            concurrentViews(ready(root, "concurrent"));
            failuresBeforeQueueing(ready(root, "failures"));
            refusedLaunches();
        } finally {
            Locale.setDefault(previous);
        }
        System.out.println("FigurineAppTest: " + checks + " checks passed (recording host; no device actions)");
    }

    private static File ready(File root, String name) throws IOException {
        return Files.createDirectories(new File(root, name).toPath()).toFile();
    }

    private static void stage(File ready, String declared, String owner) throws IOException {
        Files.writeString(FigurineApp.apk(ready, PACKAGE).toPath(), declared);
        if (owner != null) Files.writeString(new File(ready, PACKAGE + ".owner").toPath(), owner);
    }

    private static List<String> names(File directory) {
        String[] names = directory.list();
        if (names == null) return List.of();
        Arrays.sort(names);
        return List.of(names);
    }

    private static final List<String> STAGED = List.of(PACKAGE + ".apk", PACKAGE + ".owner");
    private static final JSONObject REQUEST = new JSONObject().put("package", PACKAGE);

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

    private static void requests(File ready) throws Exception {
        FigurineAppTest host = new FigurineAppTest();
        rejected(() -> FigurineApp.remind(host, ready, REQUEST), "FIGURINE_APP_MISSING");
        stage(ready, PACKAGE, "thread-1");
        rejected(() -> FigurineApp.remind(host, ready, new JSONObject(REQUEST.toString()).put("owner", "thread-1")),
                "UNSUPPORTED_PARAMETER");
        for (String name : List.of("org.agentos.localapp.menu.m0123456789abcdef0123456789abcdef",
                PACKAGE.toUpperCase(Locale.ROOT), PACKAGE + "0", "../" + PACKAGE)) {
            rejected(() -> FigurineApp.remind(host, ready, new JSONObject().put("package", name)), "INVALID_FIGURINE_PACKAGE");
        }
        check(host.events.isEmpty(), "A rejected request does not remind");

        check(PACKAGE.equals(FigurineApp.remind(host, ready, REQUEST).getString("package")), "Reminder reply");
        check(host.events.equals(List.of("remind " + PACKAGE + " Nailong is ready")), "The reminder names the APK's label");
        check(names(ready).equals(STAGED), "Reminding leaves the staged package where the app kit put it");
    }

    private static void reads(File ready) throws Exception {
        FigurineAppTest host = new FigurineAppTest();
        FigurineApp.Views views = new FigurineApp.Views(new Installs());
        rejected(() -> FigurineApp.read(host, ready, views, REQUEST), "FIGURINE_APP_MISSING");
        rejected(() -> FigurineApp.read(host, ready, views, new JSONObject().put("package", "x")), "INVALID_FIGURINE_PACKAGE");

        stage(ready, OTHER, null);
        rejected(() -> FigurineApp.read(host, ready, views, REQUEST), "FIGURINE_APP_MISSING");

        stage(ready, "half-written", null);
        rejected(() -> FigurineApp.read(host, ready, views, REQUEST), "FIGURINE_APP_UNREADABLE");
        check(FigurineApp.apk(ready, PACKAGE).isFile(), "An APK that does not parse is kept");
        stage(ready, PACKAGE, null);
        check(FigurineApp.read(host, ready, views, REQUEST).similar(new JSONObject().put("title", "Nailong")
                .put("opening", false).put("coverUri", "data:staged")),
                "Once the APK parses the card reads its label and icon");

        host.installedWhileParsing = true;
        check(FigurineApp.read(host, ready, views, REQUEST).getString("title").equals("Installed Nailong"),
                "A View that installs the app and removes its APK during the read leaves the read on the installed app");
        check(FigurineApp.read(host, ready, views, REQUEST).similar(new JSONObject().put("title", "Installed Nailong")
                .put("opening", false).put("coverUri", "data:installed")),
                "Installed: the card shows the installed app");
        check(host.events.isEmpty(), "Reading never reminds, installs or opens");

        FigurineAppTest finishing = new FigurineAppTest();
        stage(ready, "half-written", null);
        finishing.installedApk = FigurineApp.apk(ready, PACKAGE);
        finishing.installedAfterLookup = 2;
        rejected(() -> FigurineApp.read(finishing, ready, views, REQUEST), "FIGURINE_APP_UNREADABLE");
        check(FigurineApp.read(finishing, ready, views, REQUEST).getString("title").equals("Installed Nailong"),
                "An install finishing after the read's last lookup asks for another read, never reads as missing");
    }

    private static List<String> view(FigurineAppTest host, File ready) throws IOException {
        Installs installs = new Installs();
        new FigurineApp.Views(installs).view(host, ready, PACKAGE);
        installs.runAll();
        return host.events;
    }

    private static void views(File ready) throws Exception {
        String cancel = "cancel " + PACKAGE, install = "install " + PACKAGE + ".apk thread-1 " + PACKAGE, open = "open " + PACKAGE;
        stage(ready, PACKAGE, "thread-1");

        FigurineAppTest host = new FigurineAppTest();
        host.approved = false;
        check(view(host, ready).equals(List.of(cancel, install)) && names(ready).equals(STAGED),
                "A declined approval keeps the package for another View");

        host = new FigurineAppTest();
        host.installFailure = new IOException("Installer is busy");
        check(view(host, ready).equals(List.of(cancel, install, "failed Installer is busy")) && names(ready).equals(STAGED),
                "A failed install keeps the package");

        host = new FigurineAppTest();
        check(view(host, ready).equals(List.of(cancel, install, open)) && names(ready).isEmpty(),
                "Not installed: View installs the staged APK for the receipt's package, removes it and opens the app");

        host = new FigurineAppTest();
        host.alreadyInstalled = true;
        check(view(host, ready).equals(List.of(cancel, open)), "Installed: View just opens the app");

        FigurineAppTest missing = new FigurineAppTest();
        rejected(() -> view(missing, ready), "FIGURINE_APP_MISSING");
        check(missing.events.equals(List.of(cancel)), "Nothing to open once the package is gone");

        stage(ready, PACKAGE, "a b");
        host = new FigurineAppTest();
        check(view(host, ready).equals(List.of(cancel, "install " + PACKAGE + ".apk null " + PACKAGE, open)),
                "An unusable owner record installs as the legacy owner");
    }

    private static void concurrentViews(File ready) throws Exception {
        String cancel = "cancel " + PACKAGE, install = "install " + PACKAGE + ".apk thread-1 " + PACKAGE, open = "open " + PACKAGE;
        Installs installs = new Installs();
        FigurineApp.Views views = new FigurineApp.Views(installs);
        FigurineAppTest host = new FigurineAppTest();
        host.approved = false;
        stage(ready, PACKAGE, "thread-1");

        views.view(host, ready, PACKAGE);
        views.view(host, ready, PACKAGE);
        check(installs.queued.size() == 1, "A second View while the first is running joins it");
        check(FigurineApp.read(host, ready, views, REQUEST).getBoolean("opening"), "The card sees the running View");

        FigurineAppTest installed = new FigurineAppTest();
        installed.alreadyInstalled = true;
        views.view(installed, ready, OTHER);
        check(installed.events.equals(List.of("cancel " + OTHER, "open " + OTHER)) && installs.queued.size() == 1,
                "An installed figurine opens at once, ahead of another figurine's pending approval");

        installs.runAll();
        check(host.events.equals(List.of(cancel, cancel, install)), "One approval for the joined Views; the declined one asks no more");
        check(!FigurineApp.read(host, ready, views, REQUEST).getBoolean("opening"), "The View is over once the user answered");

        host.approved = true;
        host.events.clear();
        views.view(host, ready, PACKAGE);
        installs.runAll();
        check(host.events.equals(List.of(cancel, install, open)), "After the declined View another one may install");

        FigurineAppTest gone = new FigurineAppTest();
        rejected(() -> views.view(gone, ready, PACKAGE), "FIGURINE_APP_MISSING");
        check(!views.running(PACKAGE), "A View with nothing to open does not stay running");
    }

    private static void failuresBeforeQueueing(File ready) throws Exception {
        stage(ready, PACKAGE, "thread-1");
        Installs installs = new Installs();
        FigurineApp.Views views = new FigurineApp.Views(installs);

        FigurineAppTest host = new FigurineAppTest();
        host.installedFailure = new IllegalStateException("Package manager died");
        try {
            views.view(host, ready, PACKAGE);
            throw new AssertionError("The failure reached nobody");
        } catch (IllegalStateException expected) {
            check(!views.running(PACKAGE), "A failure before queueing ends the View");
        }
        host.installedFailure = null;
        views.view(host, ready, PACKAGE);
        check(installs.queued.size() == 1, "The next View queues its install");
        installs.runAll();
        check(!views.running(PACKAGE) && host.events.get(host.events.size() - 1).equals("open " + PACKAGE), "and opens the app");

        stage(ready, PACKAGE, "thread-1");
        FigurineApp.Views refusing = new FigurineApp.Views(install -> { throw new RejectedExecutionException("Shut down"); });
        try {
            refusing.view(new FigurineAppTest(), ready, PACKAGE);
            throw new AssertionError("The rejection reached nobody");
        } catch (RejectedExecutionException expected) {
            check(!refusing.running(PACKAGE), "An install the executor refuses ends the View");
        }
    }

    private static void refusedLaunches() throws Exception {
        FigurineApp.Views views = new FigurineApp.Views(new Installs());
        File none = new File("unused");
        FigurineAppTest island = new FigurineAppTest();
        island.alreadyInstalled = true;
        island.openFailure = new SecurityException("Launch refused");
        views.viewFromIsland(island, none, PACKAGE);
        check(island.events.equals(List.of("cancel " + PACKAGE, "failed Launch refused")) && !views.running(PACKAGE),
                "A refused launch from the island ends at failed, as a failed install does");

        FigurineAppTest card = new FigurineAppTest();
        card.alreadyInstalled = true;
        card.openFailure = new SecurityException("Launch refused");
        try {
            views.view(card, none, PACKAGE);
            throw new AssertionError("The card never heard of the refused launch");
        } catch (SecurityException expected) {
            check(card.events.equals(List.of("cancel " + PACKAGE)) && !views.running(PACKAGE),
                    "A refused launch goes back to the chat card and ends the View");
        }
    }
}
