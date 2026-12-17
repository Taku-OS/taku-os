package ai.taku.lab.claw;

import java.io.*;
import java.nio.file.*;
import org.json.JSONObject;
import static ai.taku.lab.claw.Works.*;
import static ai.taku.lab.claw.PublishTest.*;

/** Optional system-produced input. The fake CLI uses no credential or service. */
public final class WebBundleTest {
    public static void main(String[] args) throws Exception {
        for (int i=0; i<16; i++) {
            boolean review=WebBundle.requestReview((i&1)!=0,(i&2)!=0,(i&4)!=0,(i&8)!=0);
            assert review == (i==3);
        }
        System.out.println("PASS only a fresh native web share requests review, not history or recreation");
        JSONObject sample = new JSONObject().put("models",new org.json.JSONArray()
                .put(new JSONObject().put("triangles",500000).put("originalTriangles",500000)));
        assert WebBundle.qualityNotice(sample).isEmpty();
        sample.getJSONArray("models").getJSONObject(0).put("triangles",90000);
        assert WebBundle.qualityNotice(sample).contains("90000 triangles");
        sample.put("compactModels",1);
        assert WebBundle.qualityNotice(sample).contains("lower detail");
        sample.getJSONArray("models").getJSONObject(0).put("triangles",500001);
        denied("invalid_web_model",()->WebBundle.qualityNotice(sample));
        if (args.length > 2) System.out.println("PASS review disclosure: "
                + WebBundle.qualityNotice(new JSONObject(Files.readString(Path.of(args[2])))));
        File file = new File(args[1]);
        String sha = hash(Files.readAllBytes(file.toPath()));
        String owner = hash("offline-fixture");
        WebBundle.Info web = WebBundle.inspect(file, owner);
        denied("account_changed", () -> WebBundle.inspect(file, hash("another-account")));
        System.out.println("PASS handoff ZIP " + sha + " project " + web.project() + " version " + web.version()
                + " pairs " + web.count());

        Library lib = new Library(new File(args[0]), "offline-fixture");
        lib.web = web;
        Publisher cli = new Publisher(lib);
        Publication p = flow(lib, cli, sha);
        p.prepare();
        Request req = p.review("offline-claw");
        assert cli.publishes == 0 && lib.pending == null;
        assert req.slotSummary.contains("1/3");
        // Abandon the first review (cancel), then return via a fresh import.
        assert lib.live == null && !p.published();
        Publication fresh = flow(lib, cli, sha);
        fresh.prepare();
        Request freshRequest = fresh.review("offline-claw");
        assert cli.publishes == 0 && lib.pending == null && lib.live == null;
        System.out.println("PASS cancelled first review leaves no site, pending upload or publication");
        JSONObject data = freshRequest.approve("private");
        assert data.getString("webVersion").equals(web.version()) && web.project().equals(data.getString("webProject"));
        for (String field : new String[]{"webVersion", "webProject", "owner", "sha", "report", "digest", "target"}) {
            JSONObject changed = new JSONObject(data.toString()).put(field, "changed");
            denied("approval_changed", () -> freshRequest.verify(changed));
        }
        cli.wrongOwner = true;
        denied("account_changed", () -> fresh.publish(freshRequest,"private"));
        cli.wrongOwner = false;
        cli.timeoutsLeft = 1;
        assert fresh.publishRecovering(freshRequest, "private") && cli.serialResumes == 1;
        assert fresh.verified().getString("sha").equals(sha);
        String old = link(lib.live, owner, sha);
        int publishes = cli.publishes, packs = cli.packCount;
        Publication replay = flow(lib,cli,sha);
        replay.prepack();
        assert replay.published() && old.equals(link(replay.verified(),owner,sha));
        assert publishes == cli.publishes && packs == cli.packCount;
        System.out.println("PASS same-version link verified without pack or new publish");
        VerifiedLink recent = VerifiedLink.remember(lib.live, owner, sha, 0);
        assert recent.valid(lib.live, owner, sha, 59000);
        assert !recent.valid(lib.live, owner, sha, 60000);
        assert !recent.valid(lib.live, hash("other"), sha, 1);
        String changed = hash("different-snapshot");
        lib.web = new WebBundle.Info(web.project(), hash("updated-version"), web.count());
        Publication update = flow(lib, cli, changed);
        update.prepare();
        Request edit = update.review(update.slug());
        denied("approval_changed", () -> edit.verify(data));
        assert update.publish(edit,"private");
        assert link(lib.live, owner, sha).equals(old) && !link(lib.live,owner,changed).equals(old);
        assert !recent.valid(lib.live,owner,sha,1);
        byte[] module = "runtime".getBytes(), code = "project".getBytes();
        JSONObject refs = new JSONObject().put("modules", new JSONObject().put("hash", hash(module)).put("size", module.length))
                .put("project", new JSONObject().put("hash", hash(code)).put("size", code.length));
        byte[] launcher = ("const resources=" + refs + ";\n").getBytes();
        GuestPage.verifyObjects(old,launcher,(url,page)->{
            assert !page && url.startsWith("https://offline-claw.taku.site/bundles/");
            return url.contains(hash(code)) ? code : module;
        });
        denied("guest_document_changed", () -> GuestPage.verifyObjects(old,launcher,(url,page)->module));
        System.out.println("PASS anonymous runtime/project checks and altered bundle rejection");
        System.out.println("PASS web native confirmation, site slots, changed owner/project/version, timeout retry, reshare and update");
    }
}
