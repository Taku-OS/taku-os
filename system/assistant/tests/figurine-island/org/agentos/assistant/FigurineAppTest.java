package org.agentos.assistant;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.agentos.lab.LocalAppUpload;
import org.json.JSONObject;

/**
 * Reminder, island state, chat card read and View against a recording host: no notifications,
 * installer or launcher. A test APK's bytes are the package it declares; any other bytes do not
 * parse. Work the Assistant hands off the main thread, and installs, wait in queues the test runs.
 */
public final class FigurineAppTest implements FigurineApp.Host {
    private static final String PACKAGE = "org.agentos.localapp.figurine.f0123456789abcdef0123456789abcdef";
    private static final String OTHER = "org.agentos.localapp.figurine.ffedcba9876543210fedcba9876543210";
    private static final String CANCEL = "cancel " + PACKAGE, OPEN = "open " + PACKAGE;
    private static final String INSTALL = "install " + PACKAGE + ".apk thread-1 " + PACKAGE;
    private static final String REMINDER = "post " + PACKAGE + " Nailong is ready";
    private static int checks;
    private final List<String> events = Collections.synchronizedList(new ArrayList<>());
    /** Every notice posted, with what the host would ask SystemUI with. */
    private final List<Posted> posts = Collections.synchronizedList(new ArrayList<>());
    /** When set, posting holds here, between deciding to post and returning, until released. */
    private CountDownLatch postEntered, postRelease;
    /** When set, parsing a staged APK holds here until released. */
    private CountDownLatch parseEntered, parseRelease;
    private volatile boolean alreadyInstalled;
    /** The View installs the app and removes its APK while this read parses it. */
    private boolean installedWhileParsing;
    /** The View installs the app and removes this APK right after the [installedAfterLookup]th installed-app lookup. */
    private File installedApk;
    private int installedAfterLookup;
    private int lookups;
    private int parses, covers;
    private RuntimeException installedFailure;
    private Exception installFailure;
    private RuntimeException openFailure;
    private boolean approved = true;

    private record Posted(String title, boolean retry, BooleanSupplier current, Consumer<Boolean> expanded) {}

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

    @Override public FigurineApp.Card card(String packageName, File apk, boolean includeCover) {
        if (apk == null) return alreadyInstalled ? new FigurineApp.Card(packageName, "Installed Nailong", "data:installed") : null;
        parses++;
        if (includeCover) covers++;
        if (parseEntered != null) {
            parseEntered.countDown();
            await(parseRelease, "The parse was never released");
        }
        if (installedWhileParsing) {
            apk.delete();
            alreadyInstalled = true;
            return null;
        }
        try {
            String declared = Files.readString(apk.toPath());
            return declared.startsWith("org.agentos.") ? new FigurineApp.Card(declared.strip(), "Nailong", includeCover ? "data:staged" : null) : null;
        } catch (IOException gone) {
            return null;
        }
    }

    @Override public String installedVersion(String packageName) {
        if (installedFailure != null) throw installedFailure;
        boolean installed = alreadyInstalled;
        if (++lookups == installedAfterLookup) {
            installedApk.delete();
            alreadyInstalled = true;
        }
        return installed ? "1/1" : null;
    }

    @Override public void post(String packageName, FigurineApp.Notice notice, BooleanSupplier current, Consumer<Boolean> expanded) {
        events.add("post " + packageName + " " + notice.title());
        posts.add(new Posted(notice.title(), notice.view() != null, current, expanded));
        if (postEntered == null) return;
        postEntered.countDown();
        await(postRelease, "The post was never released");
    }

    @Override public void cancel(String packageName) { events.add("cancel " + packageName); }

    @Override public LocalAppUpload.Result install(File apk, String owner, String packageName) throws Exception {
        events.add("install " + apk.getName() + " " + owner + " " + packageName);
        if (installFailure != null) throw installFailure;
        return new LocalAppUpload.Result(approved, packageName);
    }

    @Override public void open(String packageName) {
        if (openFailure != null) throw openFailure;
        events.add("open " + packageName);
    }

    @Override public void failed(String packageName, Exception failure) { events.add("failed " + FigurineApp.code(failure)); }

    private static void await(CountDownLatch latch, String message) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) throw new AssertionError(message);
        } catch (InterruptedException interrupted) {
            throw new AssertionError(message, interrupted);
        }
    }

    private Posted lastPost() {
        return posts.get(posts.size() - 1);
    }

    /** Work waits here until the test runs it, including work that queues more. */
    private static final class Queued implements Executor {
        final Queue<Runnable> queued = new ArrayDeque<>();
        @Override public synchronized void execute(Runnable task) { queued.add(task); }
        void runAll() {
            for (Runnable task; (task = next()) != null; ) task.run();
        }
        private synchronized Runnable next() { return queued.poll(); }
    }

    /** A Views with its own queues for hand-offs and installs. */
    private static final class Fixture {
        final Queued handOffs = new Queued(), installs = new Queued();
        final FigurineApp.Views views = new FigurineApp.Views(handOffs, installs);
        void runAll() {
            while (!handOffs.queued.isEmpty() || !installs.queued.isEmpty()) {
                handOffs.runAll();
                installs.runAll();
            }
        }
    }

    public static void main(String[] args) throws Exception {
        File root = new File(args[0]);
        Locale previous = Locale.getDefault();
        try {
            Locale.setDefault(Locale.ENGLISH);
            notices();
            requests(ready(root, "requests"));
            islandRequests();
            reads(ready(root, "reads"));
            cardCache(ready(root, "card-cache"));
            views(ready(root, "views"));
            concurrentViews(ready(root, "concurrent"));
            failuresBeforeQueueing(ready(root, "failures"));
            refusedLaunches();
            remindersAfterViews(ready(root, "reminders-after-views"));
            reminderRacingView(ready(root, "reminder-race"));
            islandIsNeverHeldBack(ready(root, "no-global-wait"));
            islandStates(ready(root, "island"));
            claimDuringPreparation(ready(root, "claim-race"));
            claimsSurviveRestart(ready(root, "restart"));
            unwritableClaim(ready(root, "unwritable"));
            queuedRecheck(ready(root, "recheck"));
            failureOutcomes(ready(root, "outcomes"));
            islandFailureNotices(ready(root, "island-failures"));
            linkedFiles(root, ready(root, "links"));
            busyInstaller(ready(root, "busy"));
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

    private static String record(File ready) throws IOException {
        File record = FigurineApp.islandFile(ready, PACKAGE);
        return record.exists() ? Files.readString(record.toPath()) : null;
    }

    private static final List<String> STAGED = List.of(PACKAGE + ".apk", PACKAGE + ".owner");
    private static final JSONObject REQUEST = new JSONObject().put("package", PACKAGE);
    private static final JSONObject CLAIM = new JSONObject().put("package", PACKAGE).put("claim", true);

    private static String island(FigurineApp.Views views, FigurineAppTest host, File ready, JSONObject request) throws Exception {
        return views.island(host, ready, request).getString("island");
    }

    private static void notices() throws Exception {
        FigurineApp.Notice reminder = FigurineApp.Notice.reminder("Nailong");
        check(reminder.equals(new FigurineApp.Notice("Nailong is ready", "Your 3D figurine is ready to view and print.",
                "View", "Dismiss")), "English reminder");
        JSONObject payload = reminder.payload(), expanded = payload.getJSONObject("expanded");
        check(payload.getInt("version") == 2 && payload.getInt("timeoutS") == 28_800, "Island v2 for eight hours");
        check("view".equals(expanded.getString("primaryAction")) && "view".equals(expanded.getString("tapAction"))
                && "[\"view\",\"dismiss\"]".equals(expanded.getJSONArray("actions").toString()), "View and Dismiss");

        FigurineApp.Notice busy = FigurineApp.Notice.failure("Nailong", "INSTALLER_BUSY");
        check(busy.equals(new FigurineApp.Notice("Nailong didn't open", "Another app is installing.", "Retry", "Dismiss")),
                "A busy installer offers Retry");
        check("[\"view\",\"dismiss\"]".equals(busy.payload().getJSONObject("expanded").getJSONArray("actions").toString()),
                "Retry is the View action");
        for (String code : List.of("APPROVAL_TIMEOUT", "APPROVAL_FAILED", "INSTALL_FAILED", "OPEN_FAILED"))
            check(FigurineApp.Notice.failure("Nailong", code).view() != null, code + " can be retried");
        FigurineApp.Notice missing = FigurineApp.Notice.failure(null, "FIGURINE_APP_MISSING");
        JSONObject gone = missing.payload().getJSONObject("expanded");
        check(missing.title().equals("Your figurine didn't open") && missing.view() == null
                && "[\"dismiss\"]".equals(gone.getJSONArray("actions").toString()) && !gone.has("primaryAction"),
                "A missing app offers only Dismiss, and an unreadable label leaves the name out");

        Locale.setDefault(Locale.SIMPLIFIED_CHINESE);
        check(FigurineApp.Notice.reminder("奶龙").equals(new FigurineApp.Notice("奶龙 已就绪",
                "你的 3D 手办已生成，点击即可查看和打印。", "查看", "关闭")), "Chinese reminder");
        check(FigurineApp.Notice.failure("奶龙", "APPROVAL_TIMEOUT").equals(new FigurineApp.Notice("奶龙 未能打开",
                "安装请求已过期。", "重试", "关闭")), "Chinese failure");
        Locale.setDefault(Locale.ENGLISH);
    }

    private static void requests(File ready) throws Exception {
        FigurineAppTest host = new FigurineAppTest();
        FigurineApp.Views views = new Fixture().views;
        rejected(() -> views.remind(host, ready, REQUEST), "FIGURINE_APP_MISSING");
        stage(ready, PACKAGE, "thread-1");
        rejected(() -> views.remind(host, ready, new JSONObject(REQUEST.toString()).put("owner", "thread-1")),
                "UNSUPPORTED_PARAMETER");
        for (Object name : List.of("org.agentos.localapp.menu.m0123456789abcdef0123456789abcdef",
                PACKAGE.toUpperCase(Locale.ROOT), PACKAGE + "0", "../" + PACKAGE, 7)) {
            rejected(() -> views.remind(host, ready, new JSONObject().put("package", name)), "INVALID_FIGURINE_PACKAGE");
        }
        rejected(() -> views.remind(host, ready, new JSONObject()), "INVALID_FIGURINE_PACKAGE");
        check(host.events.isEmpty(), "A rejected request does not remind");

        check(views.remind(host, ready, REQUEST).similar(new JSONObject().put("package", PACKAGE).put("reminded", true)),
                "Reminder reply");
        check(host.events.equals(List.of(REMINDER)), "The reminder names the APK's label");
        check(host.covers == 0, "An island reminder reads only the label");
        check("data:staged".equals(views.read(host, ready, REQUEST).optString("coverUri")) && host.covers == 1,
                "Chat still loads the cover after an island title lookup");
        check(names(ready).equals(STAGED), "Reminding leaves the staged package where the app kit put it");
    }

    private static void islandRequests() throws Exception {
        check(FigurinePackage.island(REQUEST).equals(new FigurinePackage.IslandRequest(PACKAGE, false)), "No claim asks only");
        check(FigurinePackage.island(CLAIM).equals(new FigurinePackage.IslandRequest(PACKAGE, true)), "A claim");
        check(!FigurinePackage.island(new JSONObject(REQUEST.toString()).put("claim", false)).claim(), "claim:false asks only");
        for (Object claim : List.of("true", 1, JSONObject.NULL, new JSONObject()))
            rejected(() -> FigurinePackage.island(new JSONObject(REQUEST.toString()).put("claim", claim)), "INVALID_ARGUMENT");
        rejected(() -> FigurinePackage.island(new JSONObject(CLAIM.toString()).put("force", true)), "UNSUPPORTED_PARAMETER");
        rejected(() -> FigurinePackage.island(new JSONObject().put("claim", true)), "INVALID_FIGURINE_PACKAGE");
        rejected(() -> FigurinePackage.island(new JSONObject().put("package", "com.android.settings")), "INVALID_FIGURINE_PACKAGE");
        // figurine/read and figurine/view still take the package alone.
        rejected(() -> FigurinePackage.of(CLAIM), "UNSUPPORTED_PARAMETER");
    }

    private static void reads(File ready) throws Exception {
        FigurineAppTest host = new FigurineAppTest();
        FigurineApp.Views views = new Fixture().views;
        rejected(() -> views.read(host, ready, REQUEST), "FIGURINE_APP_MISSING");
        rejected(() -> views.read(host, ready, new JSONObject().put("package", "x")), "INVALID_FIGURINE_PACKAGE");

        // Another length than the right APK below, so the rewrite in place is another source whatever the clock.
        stage(ready, OTHER + "\n", null);
        rejected(() -> views.read(host, ready, REQUEST), "FIGURINE_APP_MISSING");

        stage(ready, "half-written", null);
        rejected(() -> views.read(host, ready, REQUEST), "FIGURINE_APP_UNREADABLE");
        check(FigurineApp.apk(ready, PACKAGE).isFile(), "An APK that does not parse is kept");
        stage(ready, PACKAGE, null);
        check(views.read(host, ready, REQUEST).similar(new JSONObject().put("title", "Nailong")
                .put("opening", false).put("coverUri", "data:staged")),
                "Once the APK parses the card reads its label and icon, both on the first read");

        host.installedWhileParsing = true;
        Files.writeString(FigurineApp.apk(ready, PACKAGE).toPath(), PACKAGE + "\n");
        check(views.read(host, ready, REQUEST).getString("title").equals("Installed Nailong"),
                "A View that installs the app and removes its APK during the read leaves the read on the installed app");
        check(views.read(host, ready, REQUEST).similar(new JSONObject().put("title", "Installed Nailong")
                .put("opening", false).put("coverUri", "data:installed")),
                "Installed: the card shows the installed app");
        check(host.events.isEmpty(), "Reading never reminds, installs or opens");

        FigurineAppTest finishing = new FigurineAppTest();
        FigurineApp.Views fresh = new Fixture().views;
        stage(ready, "half-written", null);
        finishing.installedApk = FigurineApp.apk(ready, PACKAGE);
        finishing.installedAfterLookup = 2;
        rejected(() -> fresh.read(finishing, ready, REQUEST), "FIGURINE_APP_UNREADABLE");
        check(fresh.read(finishing, ready, REQUEST).getString("title").equals("Installed Nailong"),
                "An install finishing after the read's last lookup asks for another read, never reads as missing");
    }

    /** The card is read once per source; a changed APK or an installed app is read again. */
    private static void cardCache(File ready) throws Exception {
        FigurineAppTest host = new FigurineAppTest();
        FigurineApp.Views views = new Fixture().views;
        stage(ready, PACKAGE, "thread-1");
        views.read(host, ready, REQUEST);
        views.remind(host, ready, REQUEST);
        views.read(host, ready, REQUEST);
        check(host.parses == 1, "The reminder and later reads reuse the first read's card");

        // The app kit replaces the APK: another size, another file.
        File apk = FigurineApp.apk(ready, PACKAGE);
        File replacement = new File(ready, "replacement");
        Files.writeString(replacement.toPath(), PACKAGE + "\n\n");
        Files.move(replacement.toPath(), apk.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        views.read(host, ready, REQUEST);
        check(host.parses == 2, "A replaced APK is read again");

        host.alreadyInstalled = true;
        check(views.read(host, ready, REQUEST).getString("title").equals("Installed Nailong"),
                "Once installed, the card comes from the installed app, not the cached APK");
    }

    private static List<String> view(FigurineAppTest host, File ready) throws IOException {
        Fixture fixture = new Fixture();
        fixture.views.view(host, ready, PACKAGE);
        fixture.runAll();
        return host.events;
    }

    private static void views(File ready) throws Exception {
        stage(ready, PACKAGE, "thread-1");

        FigurineAppTest host = new FigurineAppTest();
        host.approved = false;
        check(view(host, ready).equals(List.of(CANCEL, INSTALL)) && names(ready).equals(List.of(PACKAGE + ".apk", PACKAGE + ".island", PACKAGE + ".owner")),
                "A declined approval keeps the package for another View, and the island's record says it was viewed");

        host = new FigurineAppTest();
        host.installFailure = new LocalAppUpload.Failure("INSTALL_FAILED", "Android install status 1");
        check(view(host, ready).equals(List.of(CANCEL, INSTALL, "failed INSTALL_FAILED")) && names(ready).contains(PACKAGE + ".apk"),
                "A failed install keeps the package");

        host = new FigurineAppTest();
        check(view(host, ready).equals(List.of(CANCEL, INSTALL, OPEN)) && names(ready).isEmpty(),
                "Not installed: View installs the staged APK for the receipt's package, removes it with its records and opens the app");

        host = new FigurineAppTest();
        host.alreadyInstalled = true;
        check(view(host, ready).equals(List.of(CANCEL, OPEN)), "Installed: View just opens the app");

        FigurineAppTest missing = new FigurineAppTest();
        rejected(() -> view(missing, ready), "FIGURINE_APP_MISSING");
        check(missing.events.equals(List.of(CANCEL, "failed FIGURINE_APP_MISSING")), "Nothing to open once the package is gone");
        check(names(ready).isEmpty(), "Without a staged APK the island keeps no record");

        stage(ready, PACKAGE, "a b");
        host = new FigurineAppTest();
        check(view(host, ready).equals(List.of(CANCEL, "install " + PACKAGE + ".apk null " + PACKAGE, OPEN)),
                "An unusable owner record installs as the legacy owner");
    }

    private static void concurrentViews(File ready) throws Exception {
        Fixture fixture = new Fixture();
        FigurineApp.Views views = fixture.views;
        FigurineAppTest host = new FigurineAppTest();
        host.approved = false;
        stage(ready, PACKAGE, "thread-1");

        views.view(host, ready, PACKAGE);
        views.view(host, ready, PACKAGE);
        check(fixture.installs.queued.size() == 1, "A second View while the first is running joins it");
        check(views.read(host, ready, REQUEST).getBoolean("opening"), "The card sees the running View");

        FigurineAppTest installed = new FigurineAppTest();
        installed.alreadyInstalled = true;
        views.view(installed, ready, OTHER);
        check(installed.events.equals(List.of("cancel " + OTHER, "open " + OTHER)) && fixture.installs.queued.size() == 1,
                "An installed figurine opens at once, ahead of another figurine's pending approval");

        fixture.runAll();
        check(host.events.equals(List.of(CANCEL, CANCEL, INSTALL)), "One approval for the joined Views; the declined one asks no more");
        JSONObject read = views.read(host, ready, REQUEST);
        check(!read.getBoolean("opening") && !read.has("outcome"), "The View is over once the user answered, and declining is no failure");

        host.approved = true;
        host.events.clear();
        views.view(host, ready, PACKAGE);
        fixture.runAll();
        check(host.events.equals(List.of(CANCEL, INSTALL, OPEN)), "After the declined View another one may install");

        FigurineAppTest gone = new FigurineAppTest();
        rejected(() -> views.view(gone, ready, PACKAGE), "FIGURINE_APP_MISSING");
        check(!views.running(PACKAGE), "A View with nothing to open does not stay running");
    }

    private static void failuresBeforeQueueing(File ready) throws Exception {
        stage(ready, PACKAGE, "thread-1");
        Fixture fixture = new Fixture();
        FigurineApp.Views views = fixture.views;

        FigurineAppTest host = new FigurineAppTest();
        host.installedFailure = new IllegalStateException("Package manager died");
        rejected(() -> views.view(host, ready, PACKAGE), "INSTALL_FAILED");
        check(!views.running(PACKAGE), "A failure before queueing ends the View");
        host.installedFailure = null;
        views.view(host, ready, PACKAGE);
        check(fixture.installs.queued.size() == 1, "The next View queues its install");
        fixture.runAll();
        check(!views.running(PACKAGE) && host.events.get(host.events.size() - 1).equals(OPEN), "and opens the app");

        stage(ready, PACKAGE, "thread-1");
        FigurineApp.Views refusing = new FigurineApp.Views(new Queued(), install -> { throw new RejectedExecutionException("Shut down"); });
        rejected(() -> refusing.view(new FigurineAppTest(), ready, PACKAGE), "INSTALL_FAILED");
        check(!refusing.running(PACKAGE), "An install the executor refuses ends the View");
    }

    private static void refusedLaunches() throws Exception {
        Fixture fixture = new Fixture();
        FigurineApp.Views views = fixture.views;
        File none = new File("unused");
        FigurineAppTest island = new FigurineAppTest();
        island.alreadyInstalled = true;
        island.openFailure = new SecurityException("Launch refused");
        views.viewFromIsland(island, none, PACKAGE);
        check(island.events.isEmpty(), "The island's View waits for a worker, never runs on the caller's thread");
        fixture.runAll();
        check(island.events.equals(List.of(CANCEL, "failed OPEN_FAILED", "post " + PACKAGE + " Installed Nailong didn't open"))
                && !views.running(PACKAGE) && island.lastPost().retry(),
                "A refused launch from the island ends at a failure notice with Retry");

        FigurineAppTest card = new FigurineAppTest();
        card.alreadyInstalled = true;
        card.openFailure = new SecurityException("Launch refused");
        rejected(() -> views.view(card, none, PACKAGE), "OPEN_FAILED");
        check(card.events.equals(List.of(CANCEL, "failed OPEN_FAILED")) && !views.running(PACKAGE),
                "A refused launch goes back to the chat card as OPEN_FAILED, with nothing on the island");

        FigurineAppTest dropped = new FigurineAppTest();
        new FigurineApp.Views(task -> { throw new RejectedExecutionException("Full"); }, new Queued())
                .viewFromIsland(dropped, none, PACKAGE);
        check(dropped.events.equals(List.of("failed INSTALL_FAILED")), "A View the full queue drops is logged, not run");
    }

    private static void remindersAfterViews(File ready) throws Exception {
        JSONObject skipped = new JSONObject().put("package", PACKAGE).put("reminded", false);
        stage(ready, PACKAGE, "thread-1");

        Fixture fixture = new Fixture();
        FigurineApp.Views views = fixture.views;
        FigurineAppTest host = new FigurineAppTest();
        host.approved = false;
        views.view(host, ready, PACKAGE);
        check(views.remind(host, ready, REQUEST).similar(skipped) && host.events.equals(List.of(CANCEL)),
                "A View in progress keeps the reminder off the island");
        fixture.runAll();
        check(!views.running(PACKAGE) && names(ready).containsAll(STAGED), "The declined View is over and the package is kept");
        check(views.remind(host, ready, REQUEST).similar(skipped) && host.events.equals(List.of(CANCEL, INSTALL)),
                "A reminder arriving after the user tapped View never lights the island again");

        FigurineAppTest installed = new FigurineAppTest();
        installed.alreadyInstalled = true;
        File clean = ready(ready, "installed");
        Files.writeString(FigurineApp.apk(clean, PACKAGE).toPath(), PACKAGE);
        check(new Fixture().views.remind(installed, clean, REQUEST).similar(skipped) && installed.events.isEmpty(),
                "An installed figurine needs no reminder");

        FigurineAppTest other = new FigurineAppTest();
        Files.writeString(new File(ready, OTHER + ".apk").toPath(), OTHER);
        check(views.remind(other, ready, new JSONObject().put("package", OTHER)).getBoolean("reminded")
                && other.events.equals(List.of("post " + OTHER + " Nailong is ready")),
                "Viewing one figurine leaves another figurine's reminder alone");

        FigurineAppTest dismissing = new FigurineAppTest();
        File dismissed = ready(ready, "dismissed");
        Files.writeString(FigurineApp.apk(dismissed, PACKAGE).toPath(), PACKAGE);
        Fixture dismissal = new Fixture();
        dismissal.views.dismiss(dismissing, dismissed, PACKAGE);
        check(dismissing.events.isEmpty(), "Dismiss waits for a worker, never runs on the receiver's thread");
        dismissal.runAll();
        check(dismissal.views.remind(dismissing, dismissed, REQUEST).similar(skipped)
                && dismissing.events.equals(List.of(CANCEL)) && "viewed".equals(record(dismissed)),
                "A dismissed reminder stays closed and its figurine reads as viewed");
    }

    /** A reminder already posting holds its figurine: a View tapped meanwhile closes the island after it lit up. */
    private static void reminderRacingView(File ready) throws Exception {
        stage(ready, PACKAGE, "thread-1");
        FigurineApp.Views views = new Fixture().views;
        FigurineAppTest host = new FigurineAppTest();
        host.postEntered = new CountDownLatch(1);
        host.postRelease = new CountDownLatch(1);
        List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());
        Thread reminder = new Thread(() -> {
            try {
                views.remind(host, ready, REQUEST);
            } catch (Throwable failure) {
                failures.add(failure);
            }
        });
        reminder.start();
        check(host.postEntered.await(10, TimeUnit.SECONDS), "The reminder started posting");
        Thread view = new Thread(() -> {
            try {
                views.view(host, ready, PACKAGE);
            } catch (Throwable failure) {
                failures.add(failure);
            }
        });
        view.start();
        view.join(300);
        check(view.isAlive() && host.events.equals(List.of(REMINDER)), "A View waits for a reminder already posting");
        host.postRelease.countDown();
        reminder.join(10_000);
        view.join(10_000);
        check(failures.isEmpty() && !reminder.isAlive() && !view.isAlive(), "Both finished: " + failures);
        check(host.events.equals(List.of(REMINDER, CANCEL)), "The View's cancel comes after the reminder, so the island ends closed");
        check(!host.posts.get(0).current().getAsBoolean(), "SystemUI is no longer asked to expand the viewed reminder");
    }

    /**
     * The P1 case: one figurine's reminder held mid-post, or mid-parse, never holds another figurine's
     * View or the island's View of the same one, which only hands off.
     */
    private static void islandIsNeverHeldBack(File ready) throws Exception {
        stage(ready, PACKAGE, "thread-1");
        Files.writeString(new File(ready, OTHER + ".apk").toPath(), OTHER);
        Fixture fixture = new Fixture();
        FigurineApp.Views views = fixture.views;
        FigurineAppTest host = new FigurineAppTest();
        host.parseEntered = new CountDownLatch(1);
        host.parseRelease = new CountDownLatch(1);
        Thread reminder = new Thread(() -> {
            try {
                views.remind(host, ready, new JSONObject().put("package", OTHER));
            } catch (Exception ignored) {
                // Checked through the events below.
            }
        });
        reminder.start();
        check(host.parseEntered.await(10, TimeUnit.SECONDS), "Another figurine's reminder is reading its APK");
        long started = System.nanoTime();
        views.viewFromIsland(host, ready, OTHER);
        views.view(host, ready, PACKAGE);
        JSONObject state = views.island(host, ready, REQUEST);
        check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2_000 && fixture.installs.queued.size() == 1
                && "viewed".equals(state.getString("island")),
                "Views and the island's state go on while a reminder reads an APK");
        host.parseRelease.countDown();
        reminder.join(10_000);
        fixture.runAll();
        List<String> events = List.copyOf(host.events);
        check(events.lastIndexOf("cancel " + OTHER) > events.indexOf("post " + OTHER + " Nailong is ready"),
                "The island's View, run once a worker is free, closes the reminder that finished meanwhile");
    }

    private static void islandStates(File ready) throws Exception {
        Fixture fixture = new Fixture();
        FigurineApp.Views views = fixture.views;
        FigurineAppTest host = new FigurineAppTest();
        rejected(() -> views.island(host, ready, REQUEST), "FIGURINE_APP_MISSING");
        stage(ready, PACKAGE, "thread-1");
        check("pending".equals(island(views, host, ready, REQUEST)), "Before the reminder: pending");
        host.alreadyInstalled = true;
        check("viewed".equals(island(views, host, ready, REQUEST)) && "viewed".equals(island(views, host, ready, CLAIM)),
                "An installed app needs no card: viewed, and a claim changes nothing");
        host.alreadyInstalled = false;

        views.remind(host, ready, REQUEST);
        Posted first = host.lastPost();
        check(first.current().getAsBoolean() && "pending".equals(island(views, host, ready, REQUEST)),
                "Posted is not shown: SystemUI has not expanded it yet");
        first.expanded().accept(false);
        fixture.runAll();
        check("pending".equals(island(views, host, ready, REQUEST)), "SystemUI declining to expand (a locked screen) leaves it pending");

        // A second reminder replaces the first: only its own expansion counts.
        views.remind(host, ready, REQUEST);
        Posted second = host.lastPost();
        check(!first.current().getAsBoolean() && second.current().getAsBoolean(), "The replaced reminder is no longer expanded");
        first.expanded().accept(true);
        fixture.runAll();
        check("pending".equals(island(views, host, ready, REQUEST)), "A replaced reminder's late expansion counts for nothing");
        second.expanded().accept(true);
        check("pending".equals(island(views, host, ready, REQUEST)), "SystemUI's answer is recorded off the main thread");
        fixture.runAll();
        check("reminder".equals(island(views, host, ready, REQUEST)) && "reminder".equals(island(views, host, ready, CLAIM))
                && "reminder".equals(record(ready)), "Expanded: reminder, kept on disk, and a claim leaves it the island's message");

        // Claimed before SystemUI expanded the reminder.
        File claimed = ready(ready, "claimed");
        Files.writeString(FigurineApp.apk(claimed, PACKAGE).toPath(), PACKAGE);
        FigurineAppTest home = new FigurineAppTest();
        Fixture claiming = new Fixture();
        FigurineApp.Views claimViews = claiming.views;
        claimViews.remind(home, claimed, REQUEST);
        Posted posted = home.lastPost();
        check("card".equals(island(claimViews, home, claimed, CLAIM)) && "card".equals(record(claimed)),
                "A claim takes the pending island for Home's card once it is kept on disk");
        check(home.events.equals(List.of(REMINDER, CANCEL)) && !posted.current().getAsBoolean(),
                "The posted reminder SystemUI never showed is withdrawn, and expanding it stops");
        posted.expanded().accept(true);
        claiming.runAll();
        check("card".equals(island(claimViews, home, claimed, REQUEST)) && "card".equals(island(claimViews, home, claimed, CLAIM)),
                "Every later answer is card, whatever SystemUI says late");
        check(claimViews.remind(home, claimed, REQUEST).getBoolean("reminded") == false && home.events.equals(List.of(REMINDER, CANCEL)),
                "A reminder after the claim posts nothing");
        claimViews.dismiss(home, claimed, PACKAGE);
        claiming.runAll();
        check("card".equals(island(claimViews, home, claimed, REQUEST)), "A stray Dismiss does not undo Home's claim");
        claimViews.view(home, claimed, PACKAGE);
        check("viewed".equals(island(claimViews, home, claimed, REQUEST)) && "viewed".equals(record(claimed)),
                "Viewing the app afterwards reads as viewed");
    }

    /** Home's claim while the reminder reads its APK wins: the late reminder posts nothing. */
    private static void claimDuringPreparation(File ready) throws Exception {
        stage(ready, PACKAGE, "thread-1");
        FigurineApp.Views views = new Fixture().views;
        FigurineAppTest host = new FigurineAppTest();
        host.parseEntered = new CountDownLatch(1);
        host.parseRelease = new CountDownLatch(1);
        JSONObject[] reply = new JSONObject[1];
        Thread reminder = new Thread(() -> {
            try {
                reply[0] = views.remind(host, ready, REQUEST);
            } catch (Exception ignored) {
                // reply stays null and the check below fails.
            }
        });
        reminder.start();
        check(host.parseEntered.await(10, TimeUnit.SECONDS), "The reminder is reading the APK");
        check("card".equals(island(views, host, ready, CLAIM)), "Home claims the island meanwhile");
        host.parseRelease.countDown();
        reminder.join(10_000);
        check(reply[0] != null && !reply[0].getBoolean("reminded") && host.posts.isEmpty(),
                "The reminder that finished preparing after the claim posts nothing");
    }

    /** What the island settled survives the Assistant restarting: a late reminder still finds it. */
    private static void claimsSurviveRestart(File ready) throws Exception {
        stage(ready, PACKAGE, "thread-1");
        FigurineAppTest host = new FigurineAppTest();
        check("card".equals(island(new Fixture().views, host, ready, CLAIM)), "Claimed");
        FigurineApp.Views restarted = new Fixture().views;
        check(!restarted.remind(host, ready, REQUEST).getBoolean("reminded") && host.posts.isEmpty()
                && "card".equals(island(restarted, host, ready, REQUEST)),
                "After a restart the claim still keeps the reminder off the island");

        Files.writeString(FigurineApp.islandFile(ready, PACKAGE).toPath(), "something else");
        check("pending".equals(island(new Fixture().views, host, ready, REQUEST)), "A record the Assistant did not write means nothing");
    }

    /** A claim the disk does not keep is no claim Home may act on, and nothing reminds meanwhile. */
    private static void unwritableClaim(File ready) throws Exception {
        stage(ready, PACKAGE, "thread-1");
        File blocker = new File(ready, PACKAGE + ".island.new");
        Files.createDirectories(new File(blocker, "occupied").toPath());
        FigurineApp.Views views = new Fixture().views;
        FigurineAppTest host = new FigurineAppTest();
        rejected(() -> views.island(host, ready, CLAIM), "FIGURINE_ISLAND_UNAVAILABLE");
        check(!views.remind(host, ready, REQUEST).getBoolean("reminded") && host.posts.isEmpty(),
                "The Assistant keeps to the claim it could not record");
        Files.delete(new File(blocker, "occupied").toPath());
        Files.delete(blocker.toPath());
        check("card".equals(island(views, host, ready, REQUEST)) && "card".equals(record(ready)),
                "Asked again, the claim is recorded and answered");
    }

    /** After waiting its turn, an install looks again: the app may be installed already, or its APK gone. */
    private static void queuedRecheck(File ready) throws Exception {
        stage(ready, PACKAGE, "thread-1");
        Fixture fixture = new Fixture();
        FigurineAppTest host = new FigurineAppTest();
        fixture.views.view(host, ready, PACKAGE);
        host.alreadyInstalled = true;
        fixture.runAll();
        check(host.events.equals(List.of(CANCEL, OPEN)), "Installed while queued: the app opens without asking the installer");

        FigurineAppTest racing = new FigurineAppTest();
        racing.installedApk = FigurineApp.apk(ready, PACKAGE);
        racing.installedAfterLookup = 2;
        fixture.views.view(racing, ready, PACKAGE);
        fixture.runAll();
        check(racing.events.equals(List.of(CANCEL, OPEN)), "Install finishing during the queued lookup opens the app");
        stage(ready, PACKAGE, "thread-1");
        FigurineAppTest late = new FigurineAppTest();
        fixture.views.view(late, ready, PACKAGE);
        Files.delete(FigurineApp.apk(ready, PACKAGE).toPath());
        fixture.runAll();
        check(late.events.equals(List.of(CANCEL, "failed FIGURINE_APP_MISSING")), "APK gone while queued: FIGURINE_APP_MISSING");
    }

    /** The chat card reads how the last View failed, apart from the user declining. */
    private static void failureOutcomes(File ready) throws Exception {
        stage(ready, PACKAGE, "thread-1");
        Fixture fixture = new Fixture();
        FigurineApp.Views views = fixture.views;
        FigurineAppTest host = new FigurineAppTest();
        for (String code : List.of("INSTALLER_BUSY", "APPROVAL_TIMEOUT", "APPROVAL_FAILED", "INSTALL_FAILED")) {
            host.installFailure = new LocalAppUpload.Failure(code, "detail");
            views.view(host, ready, PACKAGE);
            fixture.runAll();
            JSONObject read = views.read(host, ready, REQUEST);
            check(!read.getBoolean("opening") && "failed".equals(read.optString("outcome")) && code.equals(read.optString("error")),
                    code + " stays readable on the chat card");
        }
        host.installFailure = null;
        host.approved = false;
        views.view(host, ready, PACKAGE);
        check(!views.read(host, ready, REQUEST).has("outcome"), "A new View clears the last failure");
        fixture.runAll();
        check(!views.read(host, ready, REQUEST).has("outcome"), "The user declining is not a failure");
        check(host.posts.isEmpty(), "Views from the chat card never post on the island");
    }

    private static void islandFailureNotices(File ready) throws Exception {
        stage(ready, PACKAGE, "thread-1");
        Fixture fixture = new Fixture();
        FigurineApp.Views views = fixture.views;
        FigurineAppTest host = new FigurineAppTest();
        views.remind(host, ready, REQUEST);
        Posted reminder = host.lastPost();

        host.installFailure = new LocalAppUpload.Failure("APPROVAL_TIMEOUT", "Approval card expired");
        views.viewFromIsland(host, ready, PACKAGE);
        fixture.runAll();
        Posted failure = host.lastPost();
        check(host.events.equals(List.of(REMINDER, CANCEL, INSTALL, "failed APPROVAL_TIMEOUT", "post " + PACKAGE + " Nailong didn't open"))
                && failure.retry(), "A View from the island that failed says so there, with Retry");
        check(!reminder.current().getAsBoolean() && failure.current().getAsBoolean(),
                "The old reminder's expansion can no longer touch the failure notice");
        reminder.expanded().accept(true);
        fixture.runAll();
        check("viewed".equals(island(views, host, ready, REQUEST)), "The old reminder's late expansion changes nothing");

        // Retry is the island's View again: it closes the failure notice first.
        host.events.clear();
        host.installFailure = null;
        host.approved = false;
        views.viewFromIsland(host, ready, PACKAGE);
        fixture.runAll();
        check(host.events.equals(List.of(CANCEL, INSTALL)) && !failure.current().getAsBoolean(),
                "Retry closes the notice; the user declining shows nothing more");

        // The chat card's View joined by the island's: the failure shows on the island.
        host.events.clear();
        host.approved = true;
        host.installFailure = new LocalAppUpload.Failure("INSTALLER_BUSY", "Another install is in progress");
        views.view(host, ready, PACKAGE);
        views.viewFromIsland(host, ready, PACKAGE);
        fixture.runAll();
        check(host.events.equals(List.of(CANCEL, CANCEL, INSTALL, "failed INSTALLER_BUSY", "post " + PACKAGE + " Nailong didn't open")),
                "A View the island joined reports its failure there");

        // Gone before its turn: a missing app offers no Retry.
        host.events.clear();
        views.viewFromIsland(host, ready, PACKAGE);
        Files.delete(FigurineApp.apk(ready, PACKAGE).toPath());
        fixture.runAll();
        check(host.events.equals(List.of(CANCEL, "failed FIGURINE_APP_MISSING", "post " + PACKAGE + " Nailong didn't open"))
                && !host.lastPost().retry(), "A missing app shows the failure with Dismiss only");
    }

    private static void linkedFiles(File root, File ready) throws Exception {
        File elsewhere = Files.createDirectories(new File(root, "elsewhere").toPath()).toFile();
        File target = new File(elsewhere, "planted.apk");
        Files.writeString(target.toPath(), PACKAGE);
        File apk = FigurineApp.apk(ready, PACKAGE);
        Files.createSymbolicLink(apk.toPath(), target.toPath());

        FigurineAppTest host = new FigurineAppTest();
        FigurineApp.Views views = new Fixture().views;
        rejected(() -> views.read(host, ready, REQUEST), "FIGURINE_APP_MISSING");
        rejected(() -> views.remind(host, ready, REQUEST), "FIGURINE_APP_MISSING");
        rejected(() -> views.island(host, ready, CLAIM), "FIGURINE_APP_MISSING");
        rejected(() -> view(host, ready), "FIGURINE_APP_MISSING");
        check(host.events.equals(List.of(CANCEL, "failed FIGURINE_APP_MISSING")) && !views.running(PACKAGE),
                "A link in place of the staged APK is never parsed, reminded of, claimed or installed");

        // Replaced by a link while the install waited its turn: the install never starts.
        Files.delete(apk.toPath());
        stage(ready, PACKAGE, "thread-1");
        Fixture queued = new Fixture();
        FigurineAppTest late = new FigurineAppTest();
        queued.views.view(late, ready, PACKAGE);
        Files.delete(apk.toPath());
        Files.createSymbolicLink(apk.toPath(), target.toPath());
        queued.runAll();
        check(late.events.equals(List.of(CANCEL, "failed FIGURINE_APP_MISSING")) && !queued.views.running(PACKAGE),
                "An APK swapped for a link before its turn is not installed");

        // A linked island record is neither read nor written through.
        Files.delete(apk.toPath());
        Files.delete(FigurineApp.islandFile(ready, PACKAGE).toPath());
        stage(ready, PACKAGE, "thread-1");
        File planted = new File(elsewhere, "island");
        Files.writeString(planted.toPath(), "viewed");
        Files.createSymbolicLink(FigurineApp.islandFile(ready, PACKAGE).toPath(), planted.toPath());
        FigurineAppTest linked = new FigurineAppTest();
        FigurineApp.Views fresh = new Fixture().views;
        check("pending".equals(island(fresh, linked, ready, REQUEST)), "A linked record is not read");
        check("card".equals(island(fresh, linked, ready, CLAIM)) && "card".equals(record(ready))
                && !Files.isSymbolicLink(FigurineApp.islandFile(ready, PACKAGE).toPath())
                && "viewed".equals(Files.readString(planted.toPath())),
                "A claim replaces the link with its own record and leaves what it named alone");

        // A linked owner record is not followed: the install goes out as the legacy owner.
        Files.delete(new File(ready, PACKAGE + ".owner").toPath());
        File owner = new File(elsewhere, "owner");
        Files.writeString(owner.toPath(), "thread-planted");
        Files.createSymbolicLink(new File(ready, PACKAGE + ".owner").toPath(), owner.toPath());
        FigurineAppTest legacy = new FigurineAppTest();
        check(view(legacy, ready).equals(List.of(CANCEL, "install " + PACKAGE + ".apk null " + PACKAGE, OPEN)),
                "A linked owner record installs as the legacy owner");
        check(names(ready).isEmpty() && target.isFile() && owner.isFile() && planted.isFile(),
                "Only the staged entries go, never what a link names");
    }

    private static void busyInstaller(File ready) throws Exception {
        stage(ready, PACKAGE, "thread-1");
        Fixture fixture = new Fixture();
        FigurineApp.Views views = fixture.views;
        FigurineAppTest host = new FigurineAppTest();
        host.installFailure = new LocalAppUpload.Failure("INSTALLER_BUSY", "Another install is in progress");
        views.view(host, ready, PACKAGE);
        fixture.runAll();
        check(host.events.equals(List.of(CANCEL, INSTALL, "failed INSTALLER_BUSY")) && !views.running(PACKAGE)
                && names(ready).containsAll(STAGED), "A busy installer ends the View and keeps the package");

        host.installFailure = null;
        views.view(host, ready, PACKAGE);
        fixture.runAll();
        check(host.events.equals(List.of(CANCEL, INSTALL, "failed INSTALLER_BUSY", CANCEL, INSTALL, OPEN))
                && names(ready).isEmpty() && !views.running(PACKAGE),
                "The next View installs the same package, removes it and opens the app");
    }
}
