package org.agentos.assistant;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.agentos.lab.LocalAppUpload;
import org.json.JSONObject;

/** Offer, View and Dismiss against a recording host: no notifications, installer or launcher. */
public final class FigurineOfferTest implements FigurineOffer.Host {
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

    @Override public String label(File apk, String packageName) throws IOException {
        if (unreadable) throw new IOException("FIGURINE_APP_INVALID");
        return "Nailong";
    }

    @Override public void post(FigurineOffer.App app, FigurineOffer.Card card) {
        events.add("post " + app.packageName() + " " + app.owner() + " " + card.title());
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
        File apk = new File(ready, PACKAGE + ".apk");
        Locale previous = Locale.getDefault();
        try {
            Locale.setDefault(Locale.ENGLISH);
            cards();
            offers(ready, apk);
            views(ready, apk);
        } finally {
            Locale.setDefault(previous);
        }
        System.out.println("FigurineOfferTest: " + checks + " checks passed (recording host; no device actions)");
    }

    private static void cards() throws Exception {
        FigurineOffer.Card card = FigurineOffer.Card.forTitle("Nailong");
        check(card.equals(new FigurineOffer.Card("Nailong is ready", "Your 3D figurine is ready to view and print.",
                "View", "Dismiss")), "English card");
        JSONObject payload = card.payload(), expanded = payload.getJSONObject("expanded");
        check(payload.getInt("version") == 2 && payload.getInt("timeoutS") == 28_800, "Island v2 for eight hours");
        check("view".equals(expanded.getString("primaryAction")) && "view".equals(expanded.getString("tapAction"))
                && "[\"view\",\"dismiss\"]".equals(expanded.getJSONArray("actions").toString()), "View and Dismiss");
        Locale.setDefault(Locale.SIMPLIFIED_CHINESE);
        check(FigurineOffer.Card.forTitle("奶龙").equals(new FigurineOffer.Card("奶龙 已就绪",
                "你的 3D 手办已生成，点击即可查看和打印。", "查看", "关闭")), "Chinese card");
        Locale.setDefault(Locale.ENGLISH);
    }

    private static void offers(File ready, File apk) throws Exception {
        FigurineOfferTest host = new FigurineOfferTest();
        JSONObject request = new JSONObject().put("package", PACKAGE).put("owner", "thread-1");
        rejected(() -> FigurineOffer.offer(host, ready, request), "FIGURINE_APP_MISSING");
        Files.write(apk.toPath(), new byte[] {1});
        rejected(() -> FigurineOffer.offer(host, ready, new JSONObject(request.toString()).put("title", "x")),
                "UNSUPPORTED_PARAMETER");
        for (String name : List.of("org.agentos.localapp.menu.m0123456789abcdef0123456789abcdef",
                PACKAGE.toUpperCase(Locale.ROOT), PACKAGE + "0", "../" + PACKAGE)) {
            rejected(() -> FigurineOffer.offer(host, ready, new JSONObject().put("package", name)), "INVALID_FIGURINE_PACKAGE");
        }
        rejected(() -> FigurineOffer.offer(host, ready, new JSONObject().put("package", PACKAGE).put("owner", "a b")),
                "INVALID_FIGURINE_OWNER");
        host.unreadable = true;
        rejected(() -> FigurineOffer.offer(host, ready, request), "FIGURINE_APP_INVALID");
        check(host.events.isEmpty(), "Nothing posted for a rejected offer");
        host.unreadable = false;
        JSONObject reply = FigurineOffer.offer(host, ready, request);
        check(reply.getBoolean("offered") && PACKAGE.equals(reply.getString("package")), "Offer reply");
        FigurineOffer.offer(host, ready, new JSONObject().put("package", PACKAGE));
        check(host.events.equals(List.of("post " + PACKAGE + " thread-1 Nailong is ready",
                "post " + PACKAGE + " null Nailong is ready")), "The card names the APK's label; owner is optional");
        check(apk.isFile(), "Offering never installs or removes the package");
    }

    private static List<String> view(FigurineOfferTest host, File ready) {
        FigurineOffer.view(host, ready, new FigurineOffer.App(PACKAGE, "thread-1"));
        return host.events;
    }

    private static void views(File ready, File apk) throws Exception {
        String install = "install " + PACKAGE + ".apk thread-1";
        FigurineOfferTest host = new FigurineOfferTest();
        check(view(host, ready).equals(List.of("cancel " + PACKAGE, install, "open " + PACKAGE)) && !apk.exists(),
                "View installs on approval, removes the package file and opens the app");

        Files.write(apk.toPath(), new byte[] {1});
        host = new FigurineOfferTest();
        host.installResult = new LocalAppUpload.Result(false, PACKAGE);
        check(view(host, ready).equals(List.of("cancel " + PACKAGE, install)) && !apk.exists(),
                "A declined approval discards the offer without opening anything");

        Files.write(apk.toPath(), new byte[] {1});
        host = new FigurineOfferTest();
        host.installFailure = new IOException("Installer is busy");
        check(view(host, ready).equals(List.of("cancel " + PACKAGE, install, "failed Installer is busy",
                "post " + PACKAGE + " thread-1 Nailong is ready")) && apk.isFile(), "A failed install puts the card back");

        host = new FigurineOfferTest();
        host.installResult = new LocalAppUpload.Result(true, "org.agentos.localapp.other");
        check(view(host, ready).equals(List.of("cancel " + PACKAGE, install, "failed FIGURINE_PACKAGE_CHANGED",
                "post " + PACKAGE + " thread-1 Nailong is ready")), "Only the offered package opens");

        host = new FigurineOfferTest();
        host.installFailure = new IOException("Timed out waiting for installation");
        host.unreadable = true;
        check(view(host, ready).equals(List.of("cancel " + PACKAGE, install, "failed Timed out waiting for installation"))
                && !apk.exists(), "A package that can no longer be offered is removed");

        host = new FigurineOfferTest();
        check(view(host, ready).equals(List.of("cancel " + PACKAGE)), "Nothing to install once the package is gone");

        Files.write(apk.toPath(), new byte[] {1});
        host = new FigurineOfferTest();
        host.alreadyInstalled = true;
        check(view(host, ready).equals(List.of("cancel " + PACKAGE, "open " + PACKAGE)) && !apk.exists(),
                "An installed figurine just opens");

        Files.write(apk.toPath(), new byte[] {1});
        host = new FigurineOfferTest();
        FigurineOffer.dismiss(host, ready, new FigurineOffer.App(PACKAGE, null));
        check(host.events.equals(List.of("cancel " + PACKAGE)) && !apk.exists(), "Dismiss removes the card and the package");
    }
}
