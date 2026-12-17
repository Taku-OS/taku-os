package ai.taku.lab.claw;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.json.*;
import static ai.taku.lab.claw.Works.*;

/** Run only from the serialized Publisher executor. No browser or WebView input is
 * accepted as an identity, destination, published URL or consent. */
final class Publication {
    private final Library library;
    private final Publisher cli;
    private final String sha;
    private final JSONObject live, pending;
    private final java.util.function.Consumer<String> progress;
    private static final long DEPLOY_LIMIT_MS = 180_000;
    interface Clock {
        long millis();
        void sleep(long ms) throws InterruptedException;
    }
    private final Clock clock;
    private Build build;
    private String digest;
    // One delivery in this operation may reuse the exact release just confirmed
    // by the CLI. Never persist this evidence or grant it to a later share flow.
    private record Confirmation(String snapshot, long at) {}
    private Confirmation confirmation;

    Publication(Library library, Publisher cli, String sha,
                java.util.function.Consumer<String> progress) throws Exception {
        this(library, cli, sha, progress, new Clock() {
            public long millis() { return System.nanoTime() / 1_000_000L; }
            public void sleep(long ms) throws InterruptedException { Thread.sleep(ms); }
        });
    }

    Publication(Library library, Publisher cli, String sha,
                java.util.function.Consumer<String> progress, Clock clock) throws Exception {
        this.clock = clock;
        this.library = library;
        this.cli = cli;
        this.sha = sha;
        this.progress = progress;
        live = library.state("live", sha);
        pending = library.state("pending", sha);
        library.verify();
    }

    private JSONObject status(String id) throws Exception {
        check(id.matches(PROJECT), "invalid_project");
        JSONObject reply = cli.cli("sites-status", "--project-id", id);
        check(library.owner.equals(owner(reply)), "account_changed");
        return reply;
    }

    boolean published() throws Exception {
        // An English edition in flight must resume the approved upload before sharing.
        return live != null && live.getJSONObject("works").has(sha)
                && (pending == null || !sha.equals(pending.getString("sha")));
    }

    boolean legacyPage() throws Exception {
        if (live == null || !live.getJSONObject("works").has(sha)
                || live.getJSONObject("works").has(englishId(sha))) return false;
        byte[] page = GuestPage.archived(library.folder(live.getString("folder")), live, sha);
        return new String(page, 0, Math.min(64, page.length), java.nio.charset.StandardCharsets.UTF_8)
                .startsWith("<!DOCTYPE html><html lang=\"zh-CN\"");
    }

    boolean resuming() { return pending != null; }
    boolean acknowledged() { return pending != null && pending.has("release"); }
    String slug() throws Exception { return live == null ? null : live.getString("slug"); }

    private void base() throws Exception {
        if (live == null) return;
        verifySite(cli.cli("sites-list"), library.owner, live);
        verifySite(status(live.getString("project")), library.owner, live);
    }

    // Opening an offline preview must never trigger even a sign-in check.
    void prepack() throws Exception {
        if (pending == null && !published()) localBuild();
    }

    private Build localBuild() throws Exception {
        library.verify();
        String revision = live == null ? "" : live.getString("report");
        String name = pending == null ? "build-" + hash(cli.run.getName() + revision + sha)
                : pending.getString("folder");
        File destination = library.folder(name);
        if (!destination.isDirectory()) {
            check(pending == null, "approved_build_missing");
            List<String> args = new ArrayList<>(List.of("--input", library.html(sha).toString(),
                    "--sha256", sha, "--out", destination.toString()));
            if (library.webInfo(sha) != null) args.addAll(List.of("--web-owner", library.owner));
            if (live != null) {
                File previous = library.folder(live.getString("folder"));
                args.addAll(List.of("--previous", previous.toString(), "--previous-sha256", revision));
            }
            cli.execute(true, null, args.toArray(new String[0]));
        }
        library.verify();
        Build result = new Build(destination, sha, pending == null ? null : pending.getString("report"),
                live == null ? new JSONObject() : live.getJSONObject("works"));
        WebBundle.Info web = library.webInfo(sha);
        check(web == null ? !result.report.has("web") :
                web.project().equals(result.report.getJSONObject("web").optString("project"))
                && web.version().equals(result.report.getJSONObject("web").optString("version"))
                && web.count() == result.count, "web_version_changed");
        return result;
    }

    void prepare() throws Exception {
        check(pending == null || sha.equals(pending.getString("sha")), "other_work_pending");
        check(!published() || legacyPage(), "already_published");
        if (acknowledged()) {
            // Checking a finalized deployment does not need fresh upload quota.
            // awaitDeployment validates the digest and bound artifact together.
            build = localBuild();
            digest = pending.getString("digest");
            return;
        }
        progress.accept("Checking site storage…");
        JSONObject contract = cli.capacity();
        check("sites_contract".equals(contract.getString("status")), "contract_unavailable");
        if (pending == null) base();
        progress.accept("Verifying your game…");
        build = localBuild();
        digest = build.validate(cli.cli("sites-validate", "--project", build.project.toString()));
        // A pending upload may already have reserved its material quota. Let the
        // CLI reconcile it instead of charging the same bytes twice locally.
        if (pending == null) capacity(contract, build.report);
    }

    Request review(String slug) throws Exception {
        library.verify();
        check(pending == null, "pending_approval");
        Request request = new Request(library.owner, build, digest, slug, live);
        progress.accept("Checking the destination…");
        request.preflight(cli.cli(request.args(null)));
        return request;
    }

    Request restore() throws Exception {
        Request request = new Request(library.owner, build, digest, pending.getString("slug"), live);
        request.verify(pending);
        return request;
    }

    private String expectedRelease(Request request, String id) throws Exception {
        check(id.matches(PROJECT), "invalid_project");
        JSONObject validation = cli.cli("sites-validate", "--project", build.project.toString(), "--project-id", id);
        check(digest.equals(build.validate(validation)) && request.digest.equals(digest), "build_changed");
        String artifact = validation.getString("artifact_digest");
        check(artifact.matches(HEX), "invalid_artifact");
        return "rel_" + artifact.substring(0, 32);
    }

    private enum Recovery { RESUME, WAIT, LIVE }

    /** After process death, the CLI may have returned ready and removed its checkpoint
     * before our local transaction. Reconcile against the bound artifact, never republish
     * an active release or assume that a different remote edit was ours. */
    private Recovery recover(Request request, JSONObject approved) throws Exception {
        String id = approved.optString("project", request.project);
        JSONObject list = cli.cli("sites-list");
        check(owner(list).equals(library.owner), "account_changed");
        if (id.isEmpty()) {
            JSONArray sites = list.getJSONArray("sites");
            for (int i=0; i<sites.length(); i++) {
                JSONObject row = sites.getJSONObject(i);
                if (request.hostname.equals(row.getString("hostname"))) id = row.getString("projectId");
            }
            if (id.isEmpty()) return Recovery.RESUME;
        }
        return reconcile(request, approved, id, expectedRelease(request, id), status(id));
    }

    private Recovery reconcile(Request request, JSONObject approved, String id, String expected,
                               JSONObject reply) throws Exception {
        check("sites_status".equals(reply.optString("status")), "status_unavailable");
        check(owner(reply).equals(library.owner), "account_changed");
        JSONObject details = reply.getJSONObject("site");
        JSONObject site = details.has("project") ? details.getJSONObject("project") : details;
        check(id.equals(site.getString("projectId"))
                && request.hostname.equals(site.getString("hostname")), "target_changed");
        check(expected.equals(approved.optString("release", expected)), "release_mismatch");
        String phase = site.optString("status");
        check(!Set.of("error", "failed", "suspended", "deleted", "disabled", "expired", "cancelled")
                .contains(phase), "deployment_failed");
        String current = site.isNull("currentReleaseId") ? "" : site.getString("currentReleaseId");
        if (!expected.equals(current)) {
            check(current.equals(request.prior), "release_changed");
            // A sites_publishing receipt means finalize already succeeded. Poll
            // the project, never run the upload again while it is deploying.
            return approved.has("release") ? Recovery.WAIT : Recovery.RESUME;
        }
        if (!"active".equals(phase) && approved.has("release")) return Recovery.WAIT;
        check("active".equals(phase), "release_not_ready");
        // A lost reply is not permission to overwrite a console edit. Only accept
        // a directory that confirms both the intent and its effective visibility.
        JSONObject directory = details.optJSONObject("directory");
        if (directory == null) directory = site.optJSONObject("directory");
        String choice = "public".equals(approved.getString("listing")) ? "listed" : "unlisted";
        boolean matches = directory != null && choice.equals(directory.optString("listingIntent"))
                && choice.equals(directory.optString("effectiveVisibility"));
        // Never replay a publish after finalize. A different or unconfirmed
        // Marketplace choice uses the existing explicit listing-only dialog.
        JSONObject done = new JSONObject(approved.toString()).put("project", id).put("release", expected)
                .put("works", build.report.getJSONObject("works")).put("marketplace", matches ? choice : "unchanged")
                .put("retryListing", !matches);
        library.verify();
        library.save("live", done);
        rememberConfirmation(done);
        return Recovery.LIVE;
    }

    private void verifyPending(Request request, JSONObject receipt) throws Exception {
        library.verify();
        JSONObject saved = library.state("pending", sha);
        check(saved != null && Objects.equals(stamp(live), stamp(library.state("live", sha)))
                && receipt.getString("project").equals(saved.optString("project"))
                && receipt.getString("release").equals(saved.optString("release"))
                && receipt.getString("listing").equals(saved.optString("listing")), "state_changed");
        request.verify(saved);
    }

    /** An acknowledged deployment has already been finalized. Recompute its
     * local release ID once. Only sites-status is allowed inside the loop. */
    private boolean awaitDeployment(Request request, JSONObject receipt) throws Exception {
        verifyPending(request, receipt);
        String id = receipt.getString("project");
        check(request.project.isEmpty() || id.equals(request.project), "target_changed");
        String expected = expectedRelease(request, id);
        check(expected.equals(receipt.getString("release")), "release_mismatch");
        long start = clock.millis();
        for (long delay = 5_000; ; delay = Math.min(20_000, delay * 2)) {
            verifyPending(request, receipt);
            long elapsed = clock.millis() - start;
            if (elapsed >= DEPLOY_LIMIT_MS) return false;
            progress.accept("Upload complete. Waiting for deployment…");
            try {
                JSONObject reply = cli.readStatus(id, DEPLOY_LIMIT_MS - elapsed);
                verifyPending(request, receipt);
                if (reconcile(request, receipt, id, expected, reply) == Recovery.LIVE) return true;
            } catch (IOException error) {
                if (!Set.of("timeout","sites_network_unavailable").contains(String.valueOf(error.getMessage())))
                    throw error;
            }
            long remaining = DEPLOY_LIMIT_MS - (clock.millis() - start);
            if (remaining <= 0) return false;
            clock.sleep(Math.min(remaining, delay));
        }
    }

    /** Automatic continuation is limited to one retry of a persisted, user-approved
     * publication. Re-check the active release first. Never reset a CLI checkpoint. */
    boolean publishRecovering(Request request, String listing) throws Exception {
        try {
            return publish(request, listing);
        } catch (IOException error) {
            JSONObject saved = library.state("pending", sha);
            if (!Set.of("timeout", "sites_network_unavailable", "sites_upload_incomplete",
                    "sites_material_incomplete").contains(String.valueOf(error.getMessage()))
                    || saved == null || saved.has("release")) throw error;
        }
        progress.accept("Checking the live version. Uploaded files are saved.");
        Publication next = new Publication(library, cli, sha, progress, clock);
        check(next.pending != null && Objects.equals(stamp(live), stamp(next.live)), "state_changed");
        request.verify(next.pending);
        check(listing.equals(next.pending.getString("listing")), "approval_changed");
        next.build = next.localBuild();
        next.digest = next.build.validate(cli.cli("sites-validate", "--project", next.build.project.toString()));
        Request retry = next.restore();
        boolean ready = next.publish(retry, listing);
        confirmation = next.confirmation;
        next.confirmation = null;
        return ready;
    }

    boolean publish(Request request, String listing) throws Exception {
        confirmation = null;
        library.verify();
        check(cli.authenticated(), "account_changed");
        check(Objects.equals(stamp(library.state("live", sha)), stamp(live))
                && Objects.equals(stamp(library.state("pending", sha)), stamp(pending)), "state_changed");
        check(request.build == build && request.owner.equals(library.owner) && request.build.sha.equals(sha)
                && request.digest.equals(digest), "approval_changed");
        if (build.report.has("web") && !acknowledged()) {
            check(digest.equals(build.validate(cli.cli("sites-validate", "--project", build.project.toString()))),
                    "build_changed");
            check(build.reportHash.equals(hash(Files.readAllBytes(new File(build.folder, REPORT).toPath()))),
                    "report_changed");
        }
        JSONObject approved;
        if (pending == null) {
            base();
            approved = request.approve(listing);
            library.verify();
            library.save("pending", approved);
        } else {
            request.verify(pending);
            check(listing.equals(pending.getString("listing")), "approval_changed");
            approved = pending;
            if (approved.has("release")) return awaitDeployment(request, approved);
            Recovery result = recover(request, approved);
            if (result == Recovery.LIVE) return true;
            if (result == Recovery.WAIT) return false;
        }
        library.verify();
        progress.accept(pending == null ? "Preparing upload…" : "Checking which files still need to upload…");
        JSONObject reply;
        try {
            reply = cli.upload(request.args(listing), pending != null, progress);
        } catch (IOException e) {
            // Both errors originate in resolveTarget, before the CLI writes a
            // checkpoint or makes any publish request. Other failures are ambiguous.
            if (pending == null && request.project.isEmpty() && Set.of("sites_slug_unavailable",
                    "sites_not_eligible").contains(String.valueOf(e.getMessage()))) library.forgetRejected(approved);
            throw e;
        }
        JSONObject record = request.release(reply, approved);
        library.verify();
        if (!reply.getBoolean("ready")) {
            library.save("pending", record);
            return awaitDeployment(request, record);
        }
        check(expectedRelease(request, record.getString("project")).equals(record.getString("release")),
                "release_mismatch");
        library.verify();
        library.save("live", record);
        rememberConfirmation(record);
        return true;
    }

    private void verifyCurrent(JSONObject record) throws Exception {
        library.verify();
        checkReturn(record, library.state("pending", sha), library.owner, sha);
        check(sha.equals(record.getString("sha")), "state_changed");
        WebBundle.Info web = library.webInfo(sha);
        check(web == null ? !record.has("webProject") :
                web.project().equals(record.optString("webProject"))
                && web.version().equals(record.optString("webVersion")), "web_version_changed");
    }

    private void rememberConfirmation(JSONObject record) throws Exception {
        verifyCurrent(record);
        confirmation = new Confirmation(record.toString(), clock.millis());
    }

    /** The ready receipt already follows an authenticated active/exact-release
     * check; reconcile does the same for polling and recovery. Consume that proof
     * once, then still let deliver verify the anonymous public page. */
    JSONObject verifiedForDelivery() throws Exception {
        Confirmation recent = confirmation;
        confirmation = null;
        library.verify();
        long now = clock.millis();
        if (recent == null || now < recent.at() || now - recent.at() >= 60_000) return verified();
        JSONObject record = library.state("live", sha);
        verifyCurrent(record);
        check(recent.snapshot().equals(record.toString()), "state_changed");
        return record;
    }

    private static String stamp(JSONObject o) {
        return o == null ? null : o.optString("report") + "/" + o.optString("release");
    }

    static String marketplace(String result) {
        return switch (result) {
            case "listed" -> "active";
            case "unlisted" -> "off";
            case "failed" -> "unconfirmed";
            case "pending" -> "pending";
            default -> "unchanged";
        };
    }

    /** Verify the live project immediately before sharing. The listing is an independent
     * outcome. A listing conflict never triggers another deployment. */
    JSONObject verified() throws Exception {
        library.verify();
        JSONObject record = library.state("live", sha);
        check(record != null, "work_not_published");
        link(record, library.owner, sha);
        JSONObject reply = status(record.getString("project"));
        verifySite(reply, library.owner, record);
        return record;
    }

    void retryListing() throws Exception {
        JSONObject record = verified();
        check(library.state("pending", sha) == null, "other_work_pending");
        check(record.optBoolean("retryListing"), "no_listing_retry");
        String id = record.getString("project");
        String choice = record.getString("listing");
        check(Set.of("public", "private").contains(choice), "invalid_listing");
        library.verify();
        JSONObject result = cli.cli("sites-listing", "--project-id", id, "--listing", choice);
        check("sites_listing_updated".equals(result.getString("status")) && id.equals(result.getString("project_id")),
                "listing_unconfirmed");
        record.put("marketplace", result.getJSONObject("marketplace").getString("status"))
                .put("retryListing", false);
        library.save("live", record);
    }
}
