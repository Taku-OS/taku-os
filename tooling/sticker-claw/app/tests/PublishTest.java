package ai.taku.lab.claw;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.json.*;
import static ai.taku.lab.claw.Works.*;

/** Exercise real approval, account checks, state transitions and CLI arguments.
 * The CLI and app-private storage are deterministic fakes; no network or credentials. */
public final class PublishTest {
    interface Action { void run() throws Exception; }
    static void denied(String reason, Action run) throws Exception {
        try { run.run(); }
        catch (IOException e) {
            if (reason.equals(e.getMessage())) return;
            throw e;
        }
        throw new AssertionError("Expected " + reason);
    }

    static Publication flow(Library library, Publisher cli, String sha) throws Exception {
        return new Publication(library, cli, sha, message -> {}, cli);
    }

    static void englishEdition(File root) throws Exception {
        Library library = new Library(root, "legacy");
        Publisher cli = new Publisher(library);
        String source = hash("old game");
        Publication original = flow(library, cli, source);
        original.prepare();
        assert original.publish(original.review("legacy-game"), "private");
        File folder = library.folder(library.live.getString("folder"));
        String logical = path(source) + "index.html";
        Path page = folder.toPath().resolve("sites/dist/assets" + logical);
        Files.createDirectories(page.getParent());
        byte[] content = "<!DOCTYPE html><html lang=\"zh-CN\">".getBytes();
        Files.write(page, content);
        Path file = folder.toPath().resolve(REPORT);
        JSONObject report = new JSONObject(Files.readString(file));
        report.put("files", new JSONArray().put(new JSONObject().put("logicalPath", logical)
                .put("size", content.length).put("sha256", hash(content))));
        Files.writeString(file, report.toString());
        library.live.put("report", hash(Files.readAllBytes(file)));
        Publication en = flow(library, cli, source);
        assert en.published() && en.legacyPage();
        String originalLink = link(library.live, library.owner, source);
        en.prepare();
        Request request = en.review(en.slug());
        assert request.build.page.equals(englishId(source));
        assert cli.publishes == 1 && library.pending == null;
        assert originalLink.equals(link(library.live, library.owner, source));
        cli.timeoutsLeft = 1;
        denied("timeout", () -> en.publish(request, "private"));
        Publication retry = flow(library, cli, source);
        assert !retry.published() && retry.resuming();
        retry.prepare();
        assert retry.publish(retry.restore(), "private");
        assert library.live.getJSONObject("works").getString(source).equals(path(source));
        assert link(library.live, library.owner, source).endsWith(path(englishId(source)));
        Publication ready = flow(library, cli, source);
        assert ready.published() && !ready.legacyPage();
        denied("already_published", ready::prepare);
        System.out.println("PASS English edition, original link, confirmation, recovery and reuse");
    }

    public static void main(String[] args) throws Exception {
        englishEdition(new File(args[0]));
        Library library = new Library(new File(args[0]), "person1");
        Publisher cli = new Publisher(library);
        String a = hash("one"), b = hash("two"), c = hash("three"), d = hash("four");
        byte[] html = "<body>这是刚发布的网页</body>".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String edge = "<script type=\"module\" src=\"https://static.cloudflareinsights.com/beacon.min.js/v12\""
                + " defer integrity=\"sha512-example=\" data-cf-beacon='{\"v\":1}' crossorigin=\"anonymous\"></script>\n";
        String guest = "<body>这是刚发布的网页" + edge + "</body>";
        assert GuestPage.matches(html, html);
        assert GuestPage.matches(html, guest.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assert !GuestPage.matches(html, guest.replace("刚发布", "别的").getBytes());
        assert !GuestPage.matches(html, guest.replace("cloudflareinsights.com", "elsewhere.example").getBytes());
        assert !GuestPage.matches(html, guest.replace(" defer", " onload=\"danger()\"").getBytes());
        assert !GuestPage.matches(html, guest.replace("</script>", "alert(1)</script>").getBytes());
        assert !GuestPage.matches(html, guest.replace(edge, edge + edge).getBytes());
        assert !GuestPage.matches(html, "please sign in".getBytes());
        cli.space = 2;
        JSONObject report = new JSONObject().put("materialBytes", 100).put("addedMaterialBytes",2).put("codeBytes",256);
        capacity(cli.capacity(), report);
        denied("no_storage", () -> capacity(cli.capacity(), report.put("addedMaterialBytes",3)));
        cli.space = 2048;
        Publication first = flow(library, cli, a);
        first.prepack();
        assert cli.packCount == 1 && cli.capacities == 2 && cli.commands == 0 && library.pending == null;
        first.prepare();
        assert cli.packCount == 1;
        denied("protected_site", () -> first.review("claw-machine"));
        denied("protected_site", () -> first.review("new-claw-club"));
        denied("invalid_slug", () -> first.review("other.taku.site"));
        denied("invalid_slug", () -> first.review("../else"));
        Request create = first.review("testing-a");
        assert create.build.count == 8;
        assert create.target.equals("testing-a.taku.site");
        denied("missing_listing", () -> create.approve(null));
        denied("missing_listing", () -> create.approve(""));
        assert cli.publishes == 0 && library.pending == null;
        assert first.publish(create, "private");
        String original = link(first.verified(), library.owner, a);
        checkReturn(library.live,null,library.owner,a);
        denied("work_not_published", () -> checkReturn(library.live,null,hash("other"),a));
        denied("work_not_published", () -> checkReturn(library.live,null,library.owner,b));
        denied("work_not_published", () -> checkReturn(null,null,library.owner,a));
        denied("work_not_published", () -> checkReturn(library.live,new JSONObject(),library.owner,a));
        for (int flags=0; flags<16; flags++) {
            boolean direct = directShare((flags&1)!=0, (flags&2)!=0, (flags&4)!=0, (flags&8)!=0);
            assert direct == (flags == 5);
        }
        assert original.equals("https://testing-a.taku.site/works/" + a + "/");
        assert library.live.getString("marketplace").equals("unlisted");
        assert library.pending == null;
        VerifiedLink link = VerifiedLink.remember(library.live, library.owner, a, 100);
        assert link != null && link.valid(library.live, library.owner, a, 60_099);
        assert !link.valid(library.live, library.owner, a, 60_100);
        assert !link.valid(library.live, library.owner, b, 101);
        assert !link.valid(library.live, hash("person2"), a, 101);
        assert !link.valid(library.state("live").put("release", "changed"), library.owner, a, 101);
        assert !link.valid(library.state("live").put("project", "changed"), library.owner, a, 101);
        assert !link.valid(library.state("live").put("listing", "public"), library.owner, a, 101);
        assert VerifiedLink.remember(library.state("live").put("listing", "public"), library.owner, a, 100) == null;
        assert !link.valid(library.state("live").put("retryListing", true), library.owner, a, 101);
        denied("work_not_published", () -> link(library.live, hash("person2"), a));
        assert flow(library, cli, a).published() && cli.publishes == 1;

        Publication update = flow(library, cli, b);
        update.prepare();
        assert update.slug().equals("testing-a");
        denied("target_changed", () -> update.review("another-site"));
        Request reviewed = update.review(update.slug());
        assert reviewed.project.equals("prj_publisher_test");
        denied("approval_changed", () -> reviewed.verify(create.approve("public")));
        assert reviewed.build.count == 2;
        assert cli.publishes == 1;
        cli.pendingRelease = true;
        assert !update.publish(reviewed, "public");
        assert library.pending.getString("listing").equals("public");
        assert library.live.getString("sha").equals(a);
        denied("other_work_pending", () -> flow(library, cli, c).prepare());
        int priorCommands = cli.commands, priorCapacity = cli.capacities;
        Publication resumed = flow(library, cli, b);
        resumed.prepare();
        assert resumed.acknowledged() && cli.commands == priorCommands && cli.capacities == priorCapacity;
        Request retry = resumed.restore();
        denied("approval_changed", () -> resumed.publish(retry, "private"));
        assert !resumed.publishRecovering(retry, "public");
        assert cli.publishes == 2;
        cli.pendingRelease = false;
        cli.release = library.pending.getString("release");
        cli.visibility = "listed";
        assert resumed.publish(retry, "public");
        assert library.pending == null && cli.publishes == 2;
        assert library.live.getString("marketplace").equals("listed");
        assert original.equals(link(first.verified(), library.owner, a));
        assert link(resumed.verified(), library.owner, b).endsWith("/works/" + b + "/");

        cli.wrongOwner = true;
        denied("account_changed", () -> flow(library, cli, c).prepare());
        denied("account_changed", () -> resumed.verified());
        cli.wrongOwner = false;
        String last = cli.release;
        cli.release = "external_edit";
        denied("release_changed", () -> flow(library, cli, c).prepare());
        denied("release_changed", () -> resumed.verified());
        cli.release = last;
        cli.space = 1;
        denied("no_storage", () -> flow(library, cli, c).prepare());
        cli.space = 2048;
        cli.limit = 1;
        denied("artifact_too_large", () -> flow(library, cli, c).prepare());
        cli.limit = 1048576;
        Publication third = flow(library, cli, c);
        third.prepare();
        Request three = third.review(third.slug());
        cli.release = "concurrent_edit";
        denied("release_changed", () -> third.publish(three, "public"));
        cli.release = last;
        cli.failedListing = true;
        assert third.publish(three, "public");
        assert third.verified().getBoolean("retryListing");
        third.retryListing();
        assert cli.publishes == 3 && cli.listings == 1;
        assert third.verified().getString("marketplace").equals("listed");
        denied("no_listing_retry", third::retryListing);

        Publication fourth = flow(library, cli, d);
        fourth.prepare();
        Request four = fourth.review(fourth.slug());
        cli.interruptAfterRelease = true;
        denied("offline", () -> fourth.publish(four, "private"));
        assert library.pending != null;
        Publication replay = flow(library, cli, d);
        replay.prepare();
        assert replay.publish(replay.restore(), "private");
        assert cli.publishes == 4 && replay.verified().getString("sha").equals(d);
        assert original.equals(link(first.verified(), library.owner, a));

        Library other = new Library(new File(args[0]), "person2");
        Publisher second = new Publisher(other);
        Publication independent = flow(other, second, b);
        independent.prepare();
        assert !independent.published() && independent.slug() == null;
        assert independent.publish(independent.review("testing-b"), "private");
        assert !link(independent.verified(), other.owner, b).equals(link(library.live, library.owner, b));
        assert other.live.getJSONObject("works").length() == 1;
        assert library.live.getJSONObject("works").length() == 4;
        testRecovery(new File(args[0]), a, b, c);
        testLateDeployment(new File(args[0]), a, b);
        JSONObject event = new JSONObject().put("status","claw_upload_progress").put("stage","objects")
                .put("completed", 3).put("total",9);
        assert "objects:3:9".equals(islandTransfer(event));
        assert "materials:3:9".equals(islandTransfer(event.put("stage","materials")));
        assert "finalize".equals(islandTransfer(event.put("stage","finalize")));
        assert "deploy".equals(islandTransfer(event.put("stage","deploy")));
        assert islandTransfer(event.put("stage","ready")) == null;
        assert islandTransfer(event.put("stage","objects").put("completed",10)) == null;
        event.put("completed",3);
        System.out.println("PASS transfer stages, 16 foreground/lock states and stale notification guards");
        assert transferProgress(event).contains("3/9");
        assert transferProgress(event.put("stage","materials")).contains("3/9");
        assert transferProgress(event.put("completed",10)) == null;
        assert transferProgress(event.put("stage","unexpected")) == null;
        System.out.println("PASS guest HTML, approvals, 8/2 items, accounts, quotas, immutable links, interrupted upload, listing-only retry");
    }

    private static void testLateDeployment(File root, String sha, String other) throws Exception {
        for (String mode : List.of("late", "failed", "timeout", "network", "changed", "wrong-owner",
                "wrong-host", "wrong-release", "stale", "unconfirmed-listing")) {
            Library lib = new Library(root, "deployed-" + mode);
            Publisher cli = new Publisher(lib);
            Publication p = flow(lib, cli, sha);
            p.prepare();
            Request req = p.review("deployment-test");
            cli.pendingRelease = true;
            cli.pollMode = mode;
            int validations = cli.validations;
            Action publish = () -> p.publishRecovering(req, "private");
            switch (mode) {
                case "failed" -> denied("deployment_failed", publish);
                case "changed" -> denied("release_changed", publish);
                case "wrong-owner" -> denied("account_changed", publish);
                case "wrong-host" -> denied("target_changed", publish);
                case "wrong-release" -> denied("release_mismatch", publish);
                case "stale" -> denied("state_changed", publish);
                case "timeout" -> {
                    assert !p.publishRecovering(req, "private");
                    assert cli.elapsed == 180_000 && cli.polls <= 12 && lib.pending != null;
                    denied("work_not_published", () -> checkReturn(lib.live, lib.pending, lib.owner, sha));
                }
                default -> {
                    assert p.publishRecovering(req, "private");
                    assert cli.elapsed > 60_000 && cli.elapsed < 180_000;
                    assert lib.pending == null && cli.polls <= 12;
                    checkReturn(lib.live, null, lib.owner, sha);
                    denied("work_not_published", () -> checkReturn(lib.live, null, lib.owner, other));
                    assert lib.live.getBoolean("retryListing") == mode.equals("unconfirmed-listing");
                }
            }
            assert cli.publishes == 1 && cli.serialResumes == 0 && cli.listings == 0;
            assert cli.validations == validations + 1;
            if (lib.live == null) assert lib.pending != null;
        }
        for (String error : List.of("sites_slug_unavailable", "sites_not_eligible", "sites_api_error")) {
            Library lib = new Library(root,"denied-" + error);
            Publisher cli = new Publisher(lib);
            Publication p = flow(lib, cli, sha);
            p.prepare();
            Request req = p.review("busy-site");
            cli.reject = error;
            denied(error, () -> p.publishRecovering(req, "private"));
            assert lib.live == null;
            if ("sites_api_error".equals(error)) {
                assert lib.pending != null;
                Publication again = flow(lib,cli,sha);
                again.prepare();
                cli.reject = "sites_slug_unavailable";
                denied("sites_slug_unavailable", () -> again.publishRecovering(again.restore(), "private"));
                assert lib.pending != null;
            } else {
                assert lib.pending == null;
                Publication next = flow(lib,cli,other);
                next.prepare();
                cli.reject = null;
                assert next.publishRecovering(next.review("fresh-site"),"private");
            }
        }
        System.out.println("PASS delayed deployment, bounded read-only polling, terminal states, identity/version changes and rejected new slugs");
    }

    private static void testRecovery(File root, String a, String b, String c) throws Exception {
        Library library = new Library(root, "recover");
        Publisher cli = new Publisher(library);
        Publication first = flow(library, cli, a);
        first.prepare();
        Request request = first.review("recover-test");
        cli.timeoutAfterRelease = true;
        assert first.publishRecovering(request,"private");
        assert cli.publishes == 1 && cli.listings == 0 && library.pending == null;
        assert "unlisted".equals(library.live.getString("marketplace"));
        assert !library.live.getBoolean("retryListing");
        cli.timeoutAfterRelease = false;
        cli.timeoutsLeft = 1;
        Publication second = flow(library, cli, b);
        second.prepare();
        assert second.publishRecovering(second.review(second.slug()), "public");
        assert cli.serialResumes == 1 && cli.publishes == 3 && library.pending == null;
        cli.timeoutsLeft = 2;
        Publication third = flow(library, cli, c);
        third.prepare();
        Request pending = third.review(third.slug());
        denied("timeout", () -> third.publishRecovering(pending, "private"));
        assert library.pending != null && cli.serialResumes == 2 && cli.publishes == 5;
        cli.wrongOwner = true;
        denied("account_changed", () -> third.publishRecovering(pending, "private"));
        assert cli.publishes == 5;
        System.out.println("PASS offline prepack, exact progress, short-lived link, timeout reconciliation and bounded resumption");
    }
}

final class Library {
    final String owner, user;
    final File root;
    JSONObject live, pending;
    boolean wrongCurrentOwner;
    Library(File base, String user) {
        this.user = user;
        owner = hash(user);
        root = new File(base, owner);
        assert root.mkdir();
    }
    void verify() throws IOException { check(!wrongCurrentOwner, "account_changed"); }
    void forgetRejected(JSONObject data) { assert data == pending; pending = null; }
    File folder(String name) { return new File(root, name); }
    WebBundle.Info web;
    WebBundle.Info webInfo(String sha) { return web; }
    File html(String sha) { return new File(root, sha + ".html"); }
    JSONObject state(String key, String sha) { return state(key); }
    JSONObject state(String key) {
        JSONObject obj = key.equals("pending") ? pending : live;
        return obj == null ? null : new JSONObject(obj.toString());
    }
    void save(String key, JSONObject data) {
        if (key.equals("live")) { live = data; pending = null; }
        else pending = data;
    }
}

final class Publisher implements Publication.Clock {
    final File run = new File("tool-v2");
    final Library library;
    final String project = "prj_publisher_test";
    String release = "", hostname = "";
    int publishes, listings, space = 2048, limit = 1048576, packCount, commands, capacities, timeoutsLeft, serialResumes;
    boolean timeoutAfterRelease;
    String pollMode = "", visibility = "unlisted", reject;
    int polls, validations;
    boolean statusFails;
    int statusCalls, authCalls;
    long elapsed;
    public long millis() { return elapsed; }
    public void sleep(long ms) { assert ms > 0 && ms <= 20_000; elapsed += ms; }
    JSONObject readStatus(String id, long remaining) throws Exception {
        assert id.equals(project) && remaining > 0 && remaining <= 180_000;
        polls++;
        if (pollMode.equals("network") && polls <= 2) throw new IOException("sites_network_unavailable");
        if (elapsed > 60_000 && !pollMode.equals("timeout") && !pollMode.isEmpty())
            release = library.pending.getString("release");
        if (pollMode.equals("unconfirmed-listing")) visibility = "listed";
        JSONObject result = cli("sites-status","--project-id",id);
        switch (pollMode) {
            case "failed" -> result.getJSONObject("site").put("status","error");
            case "changed" -> result.getJSONObject("site").put("currentReleaseId","rel_elsewhere");
            case "wrong-owner" -> result.getJSONObject("identity").put("userId","other");
            case "wrong-host" -> result.getJSONObject("site").put("hostname","another.taku.site");
            case "stale" -> library.pending = library.state("pending").put("project", "prj_replaced");
        }
        return result;
    }
    boolean wrongOwner, pendingRelease, failedListing, interruptAfterRelease;
    Publisher(Library library) { this.library = library; }
    boolean authenticated() { authCalls++; return !wrongOwner; }
    JSONObject capacity() {
        capacities++;
        JSONObject policy = new JSONObject().put("canUploadPermanent", true).put("availableBytes", space);
        JSONObject op = new JSONObject().put("id","assets.upload").put("declared",true)
                .put("authorized",true).put("available",true);
        return new JSONObject().put("status","sites_contract")
                .put("owner_assets",new JSONObject().put("policy",policy).put("operations",new JSONArray().put(op)))
                .put("artifact_limits", new JSONObject().put("releaseBytes",limit));
    }

    static String arg(String[] args, String key) { return args[List.of(args).indexOf(key)+1]; }

    void execute(boolean local, Object open, String... args) throws Exception {
        packCount++;
        assert local && open == null;
        File folder = new File(arg(args, "--out"));
        String sha = arg(args, "--sha256");
        JSONObject paths = new JSONObject();
        if (library.live != null) {
            assert arg(args,"--previous-sha256").equals(library.live.getString("report"));
            paths = new JSONObject(library.live.getJSONObject("works").toString());
        } else assert !List.of(args).contains("--previous");
        JSONArray models = new JSONArray();
        for (int i=0; i<(paths.length()==0?8:2); i++) models.put(i);
        String page = paths.has(sha) ? englishId(sha) : sha;
        JSONObject report = new JSONObject().put("models",models).put("inputSha256",sha)
                .put("htmlSha256",hash(sha)).put("workPath",path(page))
                .put("works",paths.put(page,path(page))).put("materialCount",10)
                .put("codeBytes",1024).put("materialBytes",10);
        if (library.web != null) {
            assert arg(args, "--web-owner").equals(library.owner);
            JSONArray items = new JSONArray();
            for (int i=0; i<library.web.count(); i++) items.put(i);
            report.put("models", items).put("web", new JSONObject().put("project", library.web.project())
                    .put("version", library.web.version()));
        }
        assert folder.mkdirs();
        Files.writeString(new File(folder,REPORT).toPath(),report.toString());
    }

    JSONObject upload(String[] args, boolean serial, java.util.function.Consumer<String> progress) throws Exception {
        if (serial) serialResumes++;
        return cli(args);
    }

    JSONObject cli(String... args) throws Exception {
        commands++;
        JSONObject identity = new JSONObject().put("userId",wrongOwner ? "wrong" : library.user)
                .put("productAccess","allowed").put("source","publisher");
        JSONObject reply = new JSONObject().put("identity",identity);
        JSONObject row = new JSONObject().put("hostname",hostname).put("projectId",project)
                .put("currentReleaseId",release).put("status","active");
        if (args[0].equals("sites-status")) {
            statusCalls++;
            if (statusFails) throw new IOException("sites_api_error_500_identity");
            return reply.put("status","sites_status").put("site",
                    row.put("directory",new JSONObject().put("listingIntent",visibility).put("effectiveVisibility",visibility)));
        }
        if (args[0].equals("sites-list")) return reply.put("status","sites_list").put("sites",
                hostname.isEmpty() ? new JSONArray() : new JSONArray().put(row));
        if (args[0].equals("sites-listing")) {
            listings++;
            return reply.put("status","sites_listing_updated").put("project_id",project)
                    .put("marketplace",new JSONObject().put("status","listed"));
        }
        String digest = hash(arg(args,"--project"));
        String artifact = hash(digest + project);
        reply.put("content_digest",digest).put("artifact_digest",artifact)
                .put("total_bytes",1024).put("material_count",10).put("material_bytes",10);
        if (args[0].equals("sites-validate")) {
            validations++;
            return reply.put("status","sites_valid").put("requires_action",false);
        }
        assert args[0].equals("sites-publish");
        boolean create = List.of(args).contains("--slug");
        String host = create ? host(arg(args,"--slug")) : hostname;
        if (!create) assert arg(args,"--project-id").equals(project) && !host.isEmpty();
        String target = create ? host : project;
        if (!List.of(args).contains("--listing")) {
            assert !List.of(args).contains("--confirm-target");
            return reply.put("status","needs_input").put("requires_action",true)
                    .put("confirm_target",target).put("target",new JSONObject().put("hostname",host).put("max",3).put("occupied",1))
                    .put("action_type","ask_user_for_marketplace_listing");
        }
        assert arg(args,"--confirm-target").equals(target);
        assert arg(args,"--listing").equals(library.pending.getString("listing"));
        publishes++;
        if (reject != null) throw new IOException(reject);
        if (timeoutsLeft > 0) {
            timeoutsLeft--;
            throw new IOException("timeout");
        }
        hostname = host;
        String active = "rel_" + artifact.substring(0,32);
        reply.put("release_id",active).put("project_id",project).put("url","https://" + host);
        if (pollMode.equals("wrong-release")) reply.put("release_id","rel_wrong");
        if (pendingRelease) return reply.put("status","sites_publishing").put("ready",false)
                .put("action_type","check_site_status");
        release = active;
        if (timeoutAfterRelease) throw new IOException("timeout");
        if (interruptAfterRelease) throw new IOException("offline");
        String state = arg(args,"--listing").equals("public") ? "listed" : "unlisted";
        if (failedListing) reply.put("action_type","retry_site_listing");
        // The real CLI binds the session internally; ready receipts have no identity field.
        reply.remove("identity");
        return reply.put("status","sites_published").put("ready",true)
                .put("marketplace",new JSONObject().put("status",failedListing ? "failed" : state));
    }
}
