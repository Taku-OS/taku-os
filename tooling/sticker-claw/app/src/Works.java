package ai.taku.lab.claw;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import org.json.*;

/** Each account owns an independent collection. Only a completed, verified release
 * can be used as the base for an update. Interrupted runs keep the same CLI project. */
final class Works {
    static final String HEX = "[a-f0-9]{64}";
    static final String PROJECT = "prj_[a-z0-9][a-z0-9_]{2,62}";
    static final String SLUG = "[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?";
    static final String SUFFIX = ".taku.site";
    static final Set<String> RESERVED = Set.of("claw-machine", "new-claw-club");
    static final String REPORT = "report.json";

    static void check(boolean ok, String reason) throws IOException {
        if (!ok) throw new IOException(reason);
    }

    static String hash(byte[] data) {
        try { return hex(MessageDigest.getInstance("SHA-256").digest(data)); } catch (java.security.NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    static String hex(byte[] digest) {
        StringBuilder out = new StringBuilder(64);
        for (byte b : digest) out.append(Integer.toHexString((b & 255) + 256).substring(1));
        return out.toString();
    }

    static String hash(String s) { return hash(s.getBytes(StandardCharsets.UTF_8)); }

    static String owner(JSONObject reply) throws Exception {
        JSONObject identity = reply.getJSONObject("identity");
        String id = identity.getString("userId").trim();
        check(!id.isEmpty() && !identity.isNull("userId")
                && "allowed".equals(identity.optString("productAccess"))
                && "publisher".equals(identity.optString("source")), "sites_access_denied");
        return hash(id);
    }

    static String host(String slug) throws IOException {
        check(slug.matches(SLUG), "invalid_slug");
        check(!RESERVED.contains(slug), "protected_site");
        return slug + SUFFIX;
    }

    static String englishId(String sha) { return hash("claw-en-v1/" + sha); }

    static String publishedPath(JSONObject live, String sha) throws Exception {
        JSONObject works = live.getJSONObject("works");
        check(path(sha).equals(works.optString(sha)), "work_not_published");
        String page = works.has(englishId(sha)) ? englishId(sha) : sha;
        check(path(page).equals(works.getString(page)), "work_not_published");
        return path(page);
    }

    static String path(String sha) throws IOException {
        check(sha.matches(HEX), "invalid_sha");
        return "/works/" + sha + "/";
    }

    // Never display raw CLI output, paths, credentials or guessed percentages.
    static String transferProgress(JSONObject event) {
        if (!"claw_upload_progress".equals(event.optString("status"))) return null;
        String stage = event.optString("stage");
        if ("finalize".equals(stage)) return "Upload complete. Verifying the build…";
        if ("deploy".equals(stage)) return "Waiting for deployment…";
        int done = event.optInt("completed", -1), total = event.optInt("total", -1);
        if (total < 1 || total > 2048 || done < 0 || done > total) return null;
        return switch (stage) {
            case "objects" -> "Game files uploaded · " + done + "/" + total;
            case "materials" -> "Stickers verified · " + done + "/" + total;
            default -> null;
        };
    }

    static String islandTransfer(JSONObject event) {
        if (transferProgress(event) == null) return null;
        String stage = event.optString("stage");
        if ("objects".equals(stage) || "materials".equals(stage))
            return stage + ":" + event.optInt("completed") + ":" + event.optInt("total");
        return stage;
    }

    static boolean directShare(boolean resumed, boolean closing, boolean interactive, boolean locked) {
        return resumed && !closing && interactive && !locked;
    }

    static void checkReturn(JSONObject live, JSONObject pending, String owner, String sha) throws Exception {
        check(live != null && pending == null && live.getJSONObject("works").has(sha), "work_not_published");
        link(live, owner, sha);
    }

    // Process-local only. Changes to account, work, release, or listing invalidate
    // a successful visitor check. Never cache partially published URLs.
    record VerifiedLink(String owner, String sha, String project, String release, String report,
                        String url, String listing, long checkedAt) {
        private static boolean confirmed(JSONObject site) {
            String status = site.optString("marketplace"), choice = site.optString("listing");
            return !site.optBoolean("retryListing") && (("public".equals(choice) && "listed".equals(status))
                    || ("private".equals(choice) && "unlisted".equals(status)));
        }

        static VerifiedLink remember(JSONObject site, String owner, String sha, long now) throws Exception {
            if (!confirmed(site)) return null;
            return new VerifiedLink(owner, sha, site.getString("project"), site.getString("release"), site.getString("report"),
                    link(site, owner, sha), site.getString("marketplace"), now);
        }

        boolean valid(JSONObject live, String account, String work, long now) throws Exception {
            return live != null && owner.equals(account) && sha.equals(work) && now >= checkedAt
                    && now - checkedAt < 60_000 && release.equals(live.getString("release"))
                    && report.equals(live.getString("report")) && listing.equals(live.getString("marketplace"))
                    && project.equals(live.getString("project")) && confirmed(live) && url.equals(link(live, account, work));
        }
    }

    static void capacity(JSONObject contract, JSONObject report) throws Exception {
        JSONObject assets = contract.getJSONObject("owner_assets");
        JSONObject policy = assets.getJSONObject("policy");
        JSONArray operations = assets.getJSONArray("operations");
        JSONObject upload = null;
        for (int i=0; i<operations.length(); i++) {
            JSONObject op = operations.getJSONObject(i);
            if ("assets.upload".equals(op.optString("id"))) upload = op;
        }
        check(upload != null && upload.optBoolean("declared"), "upload_undeclared");
        check(upload.optBoolean("authorized"), "upload_not_authorized");
        long added = report.optLong("addedMaterialBytes", report.getLong("materialBytes"));
        check(added >= 0 && added <= report.getLong("materialBytes"), "invalid_project");
        check(policy.getBoolean("canUploadPermanent")
                && policy.getLong("availableBytes") >= added, "no_storage");
        check(upload.optBoolean("available"), "upload_unavailable");
        check(contract.getJSONObject("artifact_limits").getLong("releaseBytes")
                >= report.getLong("codeBytes"), "artifact_too_large");
    }

    static void verifySite(JSONObject reply, String owner, JSONObject live) throws Exception {
        check(owner(reply).equals(owner), "account_changed");
        String project = live.getString("project");
        String hostname = host(live.getString("slug"));
        check(project.matches(PROJECT), "invalid_project");
        if ("sites_list".equals(reply.optString("status"))) {
            JSONArray sites = reply.getJSONArray("sites");
            for (int i=0; i<sites.length(); i++) {
                JSONObject row = sites.getJSONObject(i);
                if (project.equals(row.optString("projectId"))
                        && hostname.equals(row.optString("hostname"))) return;
            }
            throw new IOException("site_not_owned");
        }
        check("sites_status".equals(reply.optString("status")), "status_unavailable");
        JSONObject site = reply.getJSONObject("site");
        if (site.has("project")) site = site.getJSONObject("project");
        check(project.equals(site.getString("projectId")) && hostname.equals(site.getString("hostname"))
                && "active".equals(site.optString("status"))
                && !live.getString("release").isEmpty()
                && live.getString("release").equals(site.optString("currentReleaseId")), "release_changed");
    }

    static final class Build {
        final File folder, project;
        final JSONObject report;
        final String sha, page, reportHash;
        final int count;

        Build(File folder, String sha, String expectedReport, JSONObject previous) throws Exception {
            this.folder = folder;
            this.project = new File(folder, "sites");
            this.sha = sha;
            page = previous.has(sha) ? englishId(sha) : sha;
            byte[] data = Files.readAllBytes(new File(folder, REPORT).toPath());
            reportHash = hash(data);
            check(expectedReport == null || reportHash.equals(expectedReport), "report_changed");
            report = new JSONObject(new String(data, StandardCharsets.UTF_8));
            count = report.getJSONArray("models").length();
            JSONObject paths = report.getJSONObject("works");
            check(sha.equals(report.getString("inputSha256")) && count >= 1 && count <= 8
                    && path(page).equals(report.getString("workPath"))
                    && path(page).equals(paths.getString(page))
                    && report.getString("htmlSha256").matches(HEX), "invalid_work");
            check(paths.length() == previous.length() + 1 && !previous.has(page), "history_changed");
            for (Iterator<String> it = previous.keys(); it.hasNext();) {
                String key = it.next();
                check(path(key).equals(previous.getString(key)) && path(key).equals(paths.getString(key)),
                        "history_changed");
            }
        }

        String validate(JSONObject result) throws Exception {
            String digest = result.getString("content_digest");
            check("sites_valid".equals(result.getString("status")) && !result.getBoolean("requires_action")
                    && digest.matches(HEX) && result.getLong("total_bytes") == report.getLong("codeBytes")
                    && result.getLong("material_bytes") == report.getLong("materialBytes")
                    && result.getInt("material_count") == report.getInt("materialCount"), "invalid_project");
            return digest;
        }
    }

    /** Values persisted in app-private state identify the project, exact bytes, base
     * release and listing decision. A new work cannot reuse this decision. */
    static final class Request {
        final String slug, project, digest, prior, target, owner, hostname;
        final Build build;
        String slotSummary = "Creating this site uses one site slot.";

        Request(String owner, Build build, String digest, String slug, JSONObject live) throws Exception {
            check(owner.matches(HEX) && digest.matches(HEX), "invalid_request");
            this.owner = owner;
            this.build = build;
            this.slug = slug;
            this.digest = digest;
            hostname = host(slug);
            project = live == null ? "" : live.getString("project");
            prior = live == null ? "" : live.getString("release");
            check(live == null || project.matches(PROJECT) && slug.equals(live.getString("slug"))
                    && !prior.isEmpty(), "target_changed");
            target = project.isEmpty() ? hostname : project;
        }

        String[] args(String listing) throws IOException {
            List<String> args = new ArrayList<>(List.of("sites-publish", "--project", build.project.toString(),
                    project.isEmpty() ? "--slug" : "--project-id", project.isEmpty() ? slug : project));
            if (listing != null) {
                check(Set.of("public", "private").contains(listing), "missing_listing");
                args.addAll(List.of("--confirm-target", target, "--listing", listing));
            }
            return args.toArray(new String[0]);
        }

        void preflight(JSONObject reply) throws Exception {
            JSONObject targetInfo = reply.getJSONObject("target");
            int max = targetInfo.optInt("max", -1), used = targetInfo.optInt("occupied", -1);
            if (project.isEmpty() && max > used && used >= 0)
                slotSummary = "Site slots used · " + used + "/" + max + ". This game uses one more.";
            check("needs_input".equals(reply.optString("status")) && reply.getBoolean("requires_action")
                    && "ask_user_for_marketplace_listing".equals(reply.optString("action_type"))
                    && target.equals(reply.getString("confirm_target"))
                    && digest.equals(reply.getString("content_digest"))
                    && hostname.equals(reply.getJSONObject("target").getString("hostname"))
                    && reply.getLong("total_bytes") == build.report.getLong("codeBytes")
                    && reply.getLong("material_bytes") == build.report.getLong("materialBytes"), "target_changed");
        }

        JSONObject approve(String listing) throws Exception {
            args(listing);
            check(listing != null, "missing_listing");
            JSONObject approval = new JSONObject().put("owner", owner).put("sha", build.sha).put("report", build.reportHash)
                    .put("folder", build.folder.getName()).put("digest", digest).put("target", target)
                    .put("slug", slug).put("prior", prior).put("listing", listing);
            if (build.report.has("web")) {
                JSONObject web = build.report.getJSONObject("web");
                approval.put("webProject", web.getString("project")).put("webVersion", web.getString("version"));
            }
            return approval;
        }

        void verify(JSONObject saved) throws Exception {
            JSONObject actual = approve(saved.getString("listing"));
            for (Iterator<String> it = actual.keys(); it.hasNext();) {
                String key = it.next();
                check(actual.getString(key).equals(saved.getString(key)), "approval_changed");
            }
        }

        JSONObject release(JSONObject reply, JSONObject pending) throws Exception {
            verify(pending);
            String id = reply.getString("project_id");
            String release = reply.getString("release_id");
            check(id.matches(PROJECT) && (project.isEmpty() || project.equals(id))
                    && ("https://" + hostname).equals(reply.getString("url"))
                    && !release.isEmpty() && release.equals(pending.optString("release", release))
                    && id.equals(pending.optString("project", id)), "release_mismatch");
            String state = reply.getString("status");
            boolean ready = "sites_published".equals(state) && reply.getBoolean("ready");
            check(ready || "sites_publishing".equals(state) && !reply.getBoolean("ready")
                    && "check_site_status".equals(reply.optString("action_type")), "release_not_ready");
            JSONObject record = new JSONObject(pending.toString()).put("project", id).put("release", release);
            if (ready) {
                String marketplace = reply.getJSONObject("marketplace").getString("status");
                check(Set.of("listed", "unlisted", "failed", "pending", "unchanged").contains(marketplace),
                        "unexpected_listing");
                record.put("marketplace", marketplace).put("works", build.report.getJSONObject("works"))
                        .put("retryListing", "retry_site_listing".equals(reply.optString("action_type")));
            }
            return record;
        }
    }

    static String link(JSONObject live, String owner, String sha) throws Exception {
        check(owner.equals(live.getString("owner")), "work_not_published");
        return "https://" + host(live.getString("slug")) + publishedPath(live, sha);
    }
}
