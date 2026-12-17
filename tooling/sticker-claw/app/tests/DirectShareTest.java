package ai.taku.lab.claw;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.cert.Certificate;
import java.util.*;
import javax.net.ssl.HttpsURLConnection;
import org.json.*;
import static ai.taku.lab.claw.Works.*;
import static ai.taku.lab.claw.PublishTest.*;

/** Runs the real publication and anonymous visitor verifier with synthetic storage,
 * CLI responses and HTTPS responses. Every URL is intercepted; no socket is opened.
 * Android activity/WhatsApp behavior is checked separately by test-direct.sh. */
public final class DirectShareTest {
    private static final String IDENTITY_500 = "sites_api_error_500_identity";
    private static final byte[] MODULES = "offline modules v1".getBytes(StandardCharsets.UTF_8);
    private static final byte[] PROJECT = "offline project v1".getBytes(StandardCharsets.UTF_8);
    private static final Map<String, byte[]> guest = new HashMap<>();
    private static int visitorCalls, candidates, cases;
    private static Runnable visitorAction;

    private record Fixture(Library library, Publisher cli, Publication publication, Request request, String sha) {}

    private static Fixture prepared(File root, String name, boolean web) throws Exception {
        Library lib = new Library(root, name);
        if (web) lib.web = new WebBundle.Info("offline-game", hash("web-v1"), 2);
        Publisher cli = new Publisher(lib);
        String sha = hash(name + "-work");
        return prepare(lib, cli, sha);
    }

    private static Fixture prepare(Library lib, Publisher cli, String sha) throws Exception {
        Publication p = flow(lib, cli, sha);
        p.prepack();
        String revision = lib.live == null ? "" : lib.live.getString("report");
        File archive = lib.folder("build-" + hash(cli.run.getName() + revision + sha));
        Path reportPath = new File(archive, REPORT).toPath();
        JSONObject report = new JSONObject(Files.readString(reportPath));
        JSONArray files = new JSONArray();
        JSONObject works = report.getJSONObject("works");
        for (String work : works.keySet()) {
            String content = "<!DOCTYPE html><html lang=\"en\"><body>Offline work " + work;
            if (lib.web != null) {
                JSONObject resources = new JSONObject()
                        .put("modules", new JSONObject().put("hash", hash(MODULES)).put("size", MODULES.length))
                        .put("project", new JSONObject().put("hash", hash(PROJECT)).put("size", PROJECT.length));
                content += "<script>const resources=" + resources + ";\n</script>";
            }
            byte[] bytes = (content + "</body></html>").getBytes(StandardCharsets.UTF_8);
            String logical = works.getString(work) + "index.html";
            Path page = archive.toPath().resolve("sites/dist/assets" + logical);
            Files.createDirectories(page.getParent());
            Files.write(page, bytes);
            files.put(new JSONObject().put("logicalPath", logical).put("size", bytes.length).put("sha256", hash(bytes)));
        }
        report.put("files", files);
        Files.writeString(reportPath, report.toString());
        p.prepare(); // Re-read the full report before binding the user's approval.
        Request req = p.review(lib.live == null ? "offline-share" : p.slug());
        return new Fixture(lib, cli, p, req, sha);
    }

    private static void expose(Fixture f) throws Exception {
        guest.clear();
        JSONObject record = f.library.live;
        String url = link(record, f.library.owner, f.sha);
        guest.put(url, GuestPage.archived(f.library.folder(record.getString("folder")), record, f.sha));
        String base = "https://" + host(record.getString("slug"));
        guest.put(base + "/bundles/" + hash(MODULES) + ".bin", MODULES);
        guest.put(base + "/bundles/" + hash(PROJECT) + ".bin", PROJECT);
    }

    /** Execute the production gates that precede Android's ACTION_SEND dispatch.
     * A returned candidate means anonymous verification and local guards passed;
     * no Android app is launched by this offline harness. */
    private static JSONObject candidate(Fixture f) throws Exception {
        JSONObject record = f.publication.verifiedForDelivery();
        GuestPage.verify(f.library.folder(record.getString("folder")), record, f.library.owner, f.sha);
        f.library.verify();
        checkReturn(f.library.live, f.library.pending, f.library.owner, f.sha);
        check(link(record, f.library.owner, f.sha).equals(link(f.library.live, f.library.owner, f.sha)), "target_changed");
        candidates++;
        return record;
    }

    private static void confirmedPaths(File root) throws Exception {
        for (String mode : List.of("ready", "poll-active", "recovered-ready", "resumed-acknowledged")) {
            Fixture f = prepared(root, mode, mode.equals("ready"));
            Publisher cli = f.cli;
            if (mode.equals("poll-active")) { cli.pendingRelease = true; cli.pollMode = "late"; }
            if (mode.equals("recovered-ready")) cli.timeoutAfterRelease = true;
            if (mode.equals("resumed-acknowledged")) {
                cli.pendingRelease = true;
                cli.pollMode = "timeout";
                assert !f.publication.publishRecovering(f.request, "private");
                assert f.library.pending != null && f.library.pending.has("release");
                Publication resumed = flow(f.library, cli, f.sha);
                resumed.prepare();
                f = new Fixture(f.library, cli, resumed, resumed.restore(), f.sha);
                cli.pollMode = "late";
            }
            assert f.publication.publishRecovering(f.request, "private");
            assert cli.publishes == 1 && cli.serialResumes == 0 && cli.listings == 0;
            assert cli.authCalls >= 1 && f.library.pending == null;
            if (mode.equals("poll-active")) assert cli.polls > 1;
            if (mode.equals("recovered-ready")) assert cli.statusCalls >= 1;
            expose(f);
            int calls = cli.commands, auth = cli.authCalls, status = cli.statusCalls;
            int guests = visitorCalls;
            cli.statusFails = true; // The next CLI invocation would fail at GET cli-session.
            JSONObject record = candidate(f);
            assert cli.commands == calls && cli.authCalls == auth && cli.statusCalls == status;
            assert visitorCalls == guests + (mode.equals("ready") ? 3 : 1);
            assert VerifiedLink.remember(record, f.library.owner, f.sha, cli.millis()) != null;
            assert directShare(true, false, true, false);
            assert !directShare(false, false, true, false) && !directShare(true, false, true, true);
            assert cli.publishes == 1 && cli.serialResumes == 0 && cli.listings == 0;
            Publication consumed = f.publication;
            denied(IDENTITY_500, consumed::verifiedForDelivery);
            assert cli.statusCalls == status + 1; // Positive control: the failure is armed and proof is one-use.
            cases++;
            System.out.println("PASS " + mode + ": no post-confirmation CLI/account/status request; real guest verification; one upload; one-use proof");
        }
    }

    private static void noHistoricalProof(File root) throws Exception {
        for (String mode : List.of("new-instance", "expired", "clock-backwards", "normal-verified")) {
            Fixture f = prepared(root, "untrusted-" + mode, false);
            assert f.publication.publishRecovering(f.request, "private");
            Publication p = f.publication;
            if (mode.equals("new-instance")) p = flow(f.library, f.cli, f.sha);
            if (mode.equals("expired")) f.cli.elapsed += 60_000;
            if (mode.equals("clock-backwards")) f.cli.elapsed--;
            f.cli.statusFails = true;
            int before = f.cli.statusCalls, beforeGuests = visitorCalls;
            if (mode.equals("normal-verified")) denied(IDENTITY_500, p::verified);
            else denied(IDENTITY_500, p::verifiedForDelivery);
            assert f.cli.statusCalls == before + 1 && visitorCalls == beforeGuests;
            cases++;
        }
        Fixture first = prepared(root, "history", false);
        assert first.publication.publishRecovering(first.request, "private");
        Fixture current = prepare(first.library, first.cli, hash("history-new-work"));
        assert current.publication.publishRecovering(current.request, "private");
        first.cli.statusFails = true;
        Publication historical = flow(first.library, first.cli, first.sha);
        denied(IDENTITY_500, historical::verifiedForDelivery);
        expose(current);
        assert link(candidate(current), current.library.owner, current.sha).endsWith(path(current.sha));
        assert first.cli.publishes == 2 && first.cli.serialResumes == 0;
        cases++;
        System.out.println("PASS later shares, old works, expired/backwards-clock proof and explicit verified() retain remote account/release validation");
    }

    private static void localChanges(File root) throws Exception {
        for (String field : List.of("release", "report", "project", "slug", "digest", "folder", "sha", "listing", "marketplace", "works")) {
            Fixture f = prepared(root, "changed-" + field, false);
            assert f.publication.publishRecovering(f.request, "private");
            f.cli.statusFails = true;
            if (field.equals("works")) f.library.live.getJSONObject("works").put(hash("extra"), path(hash("extra")));
            else f.library.live.put(field, field.equals("slug") ? "changed-site" : "changed");
            int guests = visitorCalls, status = f.cli.statusCalls;
            denied("state_changed", f.publication::verifiedForDelivery);
            assert visitorCalls == guests && f.cli.statusCalls == status && f.cli.publishes == 1;
            cases++;
        }
        for (String change : List.of("account", "pending", "web-version", "web-project")) {
            Fixture f = prepared(root, "local-" + change, change.startsWith("web"));
            assert f.publication.publishRecovering(f.request, "private");
            f.cli.statusFails = true;
            switch (change) {
                case "account" -> f.library.wrongCurrentOwner = true;
                case "pending" -> f.library.pending = new JSONObject().put("sha", hash("new-pending"));
                case "web-version" -> f.library.web = new WebBundle.Info("offline-game", hash("web-v2"), 2);
                case "web-project" -> f.library.web = new WebBundle.Info("other-project", hash("web-v1"), 2);
            }
            String reason = change.equals("account") ? "account_changed" : change.equals("pending") ? "work_not_published" : "web_version_changed";
            int guests = visitorCalls, status = f.cli.statusCalls;
            denied(reason, f.publication::verifiedForDelivery);
            assert visitorCalls == guests && f.cli.statusCalls == status && f.cli.publishes == 1;
            cases++;
        }
        System.out.println("PASS local account, pending publication, web project/version and ten exact-record changes refuse stale confirmation before visiting or sharing");
    }

    private static void guestAndListing(File root) throws Exception {
        for (String change : List.of("html", "code", "account-after-guest")) {
            Fixture f = prepared(root, "visitor-" + change, change.equals("code"));
            assert f.publication.publishRecovering(f.request, "private");
            expose(f);
            f.cli.statusFails = true;
            if (change.equals("html")) guest.put(link(f.library.live, f.library.owner, f.sha), "<!doctype html>old work".getBytes());
            if (change.equals("code")) guest.put("https://offline-share.taku.site/bundles/" + hash(MODULES) + ".bin", "changed-code".getBytes());
            if (change.equals("account-after-guest")) visitorAction = () -> f.library.wrongCurrentOwner = true;
            int before = candidates, status = f.cli.statusCalls;
            denied(change.equals("account-after-guest") ? "account_changed" : "guest_document_changed", () -> candidate(f));
            assert candidates == before && f.cli.statusCalls == status && f.cli.publishes == 1;
            visitorAction = null;
            cases++;
        }
        for (String mode : List.of("ready-listing-failed", "poll-listing-mismatch")) {
            Fixture f = prepared(root, mode, false);
            String listing = "public";
            if (mode.startsWith("ready")) f.cli.failedListing = true;
            else { f.cli.pendingRelease = true; f.cli.pollMode = "unconfirmed-listing"; listing = "private"; }
            assert f.publication.publishRecovering(f.request, listing);
            f.cli.statusFails = true;
            expose(f);
            int status = f.cli.statusCalls;
            JSONObject record = candidate(f);
            assert record.getBoolean("retryListing");
            assert VerifiedLink.remember(record, f.library.owner, f.sha, f.cli.millis()) == null;
            denied(IDENTITY_500, f.publication::retryListing); // Explicit listing-only retry keeps fresh status protection.
            assert f.cli.statusCalls == status + 1 && f.cli.publishes == 1 && f.cli.listings == 0;
            cases++;
        }
        System.out.println("PASS guest HTML/code mismatch and account change during visitor check block candidates; listing failure/mismatch retains explicit decision and protected retry");
    }

    private static void pendingIsNotProof(File root) throws Exception {
        for (String mode : List.of("timeout", "failed", "wrong-owner", "wrong-release", "changed")) {
            Fixture f = prepared(root, "not-live-" + mode, false);
            f.cli.pendingRelease = true;
            f.cli.pollMode = mode;
            switch (mode) {
                case "timeout" -> { assert !f.publication.publishRecovering(f.request, "private"); }
                case "failed" -> denied("deployment_failed", () -> f.publication.publishRecovering(f.request, "private"));
                case "wrong-owner" -> denied("account_changed", () -> f.publication.publishRecovering(f.request, "private"));
                case "wrong-release" -> denied("release_mismatch", () -> f.publication.publishRecovering(f.request, "private"));
                case "changed" -> denied("release_changed", () -> f.publication.publishRecovering(f.request, "private"));
            }
            f.cli.statusFails = true;
            int before = candidates, guests = visitorCalls;
            denied("work_not_published", () -> candidate(f));
            assert candidates == before && visitorCalls == guests && f.library.live == null && f.library.pending != null;
            assert f.cli.publishes == 1 && f.cli.serialResumes == 0;
            cases++;
        }
        System.out.println("PASS pending receipts, deployment timeout/failure, wrong account/release and external edits cannot become share evidence; no duplicate submit/upload");
    }

    private static final class OfflineHttps extends HttpsURLConnection {
        OfflineHttps(URL url) { super(url); }
        @Override public int getResponseCode() {
            assert url.getProtocol().equals("https");
            assert url.getQuery() == null && url.getUserInfo() == null;
            assert getRequestProperty("Authorization") == null && getRequestProperty("Cookie") == null;
            assert !getUseCaches() && !getInstanceFollowRedirects();
            assert getConnectTimeout() == 10000 && getReadTimeout() == 15000;
            assert "no-cache".equals(getRequestProperty("Cache-Control"));
            visitorCalls++;
            if (visitorAction != null) visitorAction.run();
            if (!guest.containsKey(url.toString())) throw new AssertionError("Unexpected offline visitor URL " + url);
            return 200;
        }
        @Override public String getContentType() { return url.getPath().endsWith("/") ? "text/html; charset=utf-8" : "application/octet-stream"; }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(guest.get(url.toString())); }
        @Override public void connect() {}
        @Override public void disconnect() {}
        @Override public boolean usingProxy() { return false; }
        @Override public String getCipherSuite() { return "offline"; }
        @Override public Certificate[] getLocalCertificates() { return new Certificate[0]; }
        @Override public Certificate[] getServerCertificates() { return new Certificate[0]; }
    }

    public static void main(String[] args) throws Exception {
        URL.setURLStreamHandlerFactory(protocol -> new URLStreamHandler() {
            @Override protected URLConnection openConnection(URL url) {
                if (!protocol.equals("https")) throw new AssertionError("Non-HTTPS URL denied: " + protocol);
                return new OfflineHttps(url);
            }
        });
        File root = new File(args[0]);
        confirmedPaths(root);
        noHistoricalProof(root);
        localChanges(root);
        guestAndListing(root);
        pendingIsNotProof(root);
        for (int flags = 0; flags < 16; flags++) {
            assert directShare((flags & 1) != 0, (flags & 2) != 0, (flags & 4) != 0, (flags & 8) != 0) == (flags == 5);
        }
        System.out.println("PASS " + cases + " offline direct-share scenarios; " + visitorCalls + " anonymous visitor requests; 16 foreground/lock combinations; no real network/device/account/share action");
    }
}
