package org.agentos.assistant;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.agentos.lab.LocalAppUpload;
import org.json.JSONObject;

/** Reminder, chat card read and View against a recording host: no notifications, installer or launcher. */
public final class FigurineAppTest implements FigurineApp.Host {
    private static final String PACKAGE = "org.agentos.localapp.figurine.f0123456789abcdef0123456789abcdef";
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

    @Override public LocalAppUpload.Result install(File apk, String owner) throws Exception {
        events.add("install " + apk.getName() + " " + owner);
        if (installFailure != null) throw installFailure;
        return installResult;
    }

    @Override public void open(String packageName) { events.add("open " + packageName); }

    @Override public void failed(String packageName, Exception failure) { events.add("failed " + failure.getMessage()); }

    public static void main(String[] args) throws Exception {
        File ready = Files.createDirectories(new File(args[0], "figurine").toPath()).toFile();
        Locale previous = Locale.getDefault();
        try {
            Locale.setDefault(Locale.ENGLISH);
            reminders();
            requests(ready);
            reads(ready);
            views(ready);
        } finally {
            Locale.setDefault(previous);
        }
        System.out.println("FigurineAppTest: " + checks + " checks passed (recording host; no device actions)");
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

    private static void requests(File ready) throws Exception {
        File apk = FigurineApp.apk(ready, PACKAGE);
        FigurineAppTest host = new FigurineAppTest();
        JSONObject request = new JSONObject().put("package", PACKAGE);
        rejected(() -> FigurineApp.remind(host, ready, request), "FIGURINE_APP_MISSING");
        Files.write(apk.toPath(), new byte[] {1});
        rejected(() -> FigurineApp.remind(host, ready, new JSONObject(request.toString()).put("owner", "thread-1")),
                "UNSUPPORTED_PARAMETER");
        for (String name : List.of("org.agentos.localapp.menu.m0123456789abcdef0123456789abcdef",
                PACKAGE.toUpperCase(Locale.ROOT), PACKAGE + "0", "../" + PACKAGE)) {
            rejected(() -> FigurineApp.remind(host, ready, new JSONObject().put("package", name)), "INVALID_FIGURINE_PACKAGE");
        }
        host.unreadable = true;
        rejected(() -> FigurineApp.remind(host, ready, request), "FIGURINE_APP_INVALID");
        check(host.events.isEmpty(), "No reminder for a rejected request");
        host.unreadable = false;
        check(PACKAGE.equals(FigurineApp.remind(host, ready, request).getString("package")), "Reminder reply");
        check(host.events.equals(List.of("remind " + PACKAGE + " Nailong is ready")), "The reminder names the APK's label");
        check(apk.isFile(), "A reminder never installs or removes the package");
        apk.delete();
    }

    private static void reads(File ready) throws Exception {
        File apk = FigurineApp.apk(ready, PACKAGE);
        JSONObject request = new JSONObject().put("package", PACKAGE);
        FigurineAppTest host = new FigurineAppTest();
        rejected(() -> FigurineApp.read(host, ready, request), "FIGURINE_APP_MISSING");
        rejected(() -> FigurineApp.requireAvailable(host, ready, PACKAGE), "FIGURINE_APP_MISSING");
        rejected(() -> FigurineApp.read(host, ready, new JSONObject().put("package", "x")), "INVALID_FIGURINE_PACKAGE");

        Files.write(apk.toPath(), new byte[] {1});
        check(FigurineApp.read(host, ready, request).similar(new JSONObject().put("title", "Nailong").put("coverUri", "data:staged")),
                "Before installation the card shows the staged APK's label and icon");
        FigurineApp.requireAvailable(host, ready, PACKAGE);
        apk.delete();

        host.alreadyInstalled = true;
        check(FigurineApp.read(host, ready, request).similar(new JSONObject().put("title", "Installed Nailong").put("coverUri", "data:installed")),
                "Once installed the card shows the installed app");
        FigurineApp.requireAvailable(host, ready, PACKAGE);
        host.unreadable = true;
        rejected(() -> FigurineApp.read(host, ready, request), "FIGURINE_APP_INVALID");
        check(host.events.isEmpty(), "Reading never reminds, installs or opens");
    }

    private static List<String> view(FigurineAppTest host, File ready) {
        FigurineApp.view(host, ready, PACKAGE);
        return host.events;
    }

    private static void views(File ready) throws Exception {
        File apk = FigurineApp.apk(ready, PACKAGE), owner = new File(ready, PACKAGE + ".owner");
        String cancel = "cancel " + PACKAGE, install = "install " + PACKAGE + ".apk thread-1", open = "open " + PACKAGE;
        Files.write(apk.toPath(), new byte[] {1});
        Files.write(owner.toPath(), "thread-1".getBytes(StandardCharsets.UTF_8));

        FigurineAppTest host = new FigurineAppTest();
        host.installResult = new LocalAppUpload.Result(false, PACKAGE);
        check(view(host, ready).equals(List.of(cancel, install)) && apk.isFile() && owner.isFile(),
                "A declined approval keeps the package for another View");

        host = new FigurineAppTest();
        host.installFailure = new IOException("Installer is busy");
        check(view(host, ready).equals(List.of(cancel, install, "failed Installer is busy")) && apk.isFile(),
                "A failed install keeps the package");

        host = new FigurineAppTest();
        host.installResult = new LocalAppUpload.Result(true, "org.agentos.localapp.other");
        check(view(host, ready).equals(List.of(cancel, install, "failed FIGURINE_PACKAGE_CHANGED")),
                "Only the staged package opens");

        host = new FigurineAppTest();
        check(view(host, ready).equals(List.of(cancel, install, open)) && !apk.exists() && !owner.exists(),
                "Not installed: View installs on approval, removes the staged files and opens the app");

        host = new FigurineAppTest();
        host.alreadyInstalled = true;
        check(view(host, ready).equals(List.of(cancel, open)), "Installed: View just opens the app");

        Files.write(apk.toPath(), new byte[] {1});
        host = new FigurineAppTest();
        host.alreadyInstalled = true;
        check(view(host, ready).equals(List.of(cancel, open)) && !apk.exists(), "A leftover package goes once installed");

        host = new FigurineAppTest();
        check(view(host, ready).equals(List.of(cancel, "failed FIGURINE_APP_MISSING")), "Nothing to open once the package is gone");

        Files.write(apk.toPath(), new byte[] {1});
        Files.write(owner.toPath(), "a b".getBytes(StandardCharsets.UTF_8));
        host = new FigurineAppTest();
        check(view(host, ready).equals(List.of(cancel, "install " + PACKAGE + ".apk null", open)),
                "An unusable owner record installs as the legacy owner");
    }
}
