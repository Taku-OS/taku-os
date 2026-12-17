package org.agentos.assistant;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import org.agentos.webpreview.PreviewStoreAdapter;
import org.json.*;

public final class ClawWebTest {
    private static Path root;
    private static String owner;
    private static final String project = "mobile-test";
    private static Path temp() throws Exception { return Files.createTempDirectory(root,"stage-"); }
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    private interface Action { void run() throws Exception; }
    private static void fails(String error, Action action) throws Exception {
        try { action.run(); throw new AssertionError("expected " + error); }
        catch (Exception ex) { if (!error.equals(ex.getMessage())) throw ex; }
        System.out.println("rejected "+error);
    }
    private static Path seed(Path assets, String name, int[] slots, boolean cache) throws Exception {
        Path ws=Files.createDirectory(root.resolve("claw."+name));
        Path inputs=Files.createDirectory(ws.resolve("input"));
        Path models=Files.createDirectory(ws.resolve("models"));
        ClawJobs.save(ws.resolve("owner"),owner);
        StringJoiner index = new StringJoiner("\n");
        List<String> tasks = new ArrayList<>();
        int i=0;
        for (int slot : slots) {
            i++;
            Path png=Files.copy(assets.resolve(slot+"-input.png"),inputs.resolve(i+".png"));
            String digest=ClawJobs.digest(png,4194304);
            index.add(i+"\t"+digest);
            if (cache) continue;
            Path figure=assets.resolve(slot+"-figure.png");
            String hash=ClawJobs.digest(figure,4194304);
            Path dest=Files.createDirectory(inputs.resolve(i+".png.vinyl-v1"));
            Files.copy(figure,dest.resolve("figure-"+digest+"-"+hash+".png"));
            String task="simulation-"+slot;
            tasks.add(i+":"+task);
            Files.copy(assets.resolve(slot+"-model.glb"),Files.createDirectory(models.resolve(task)).resolve("model.glb"));
        }
        ClawJobs.save(ws.resolve("input.tsv"),index.toString());
        Collections.reverse(tasks); // Broker completion order differs from selection order.
        JSONObject plan=ClawJobs.reconcile(root,ws,owner,tasks.toArray(new String[0]),()->owner);
        check("finish".equals(plan.getString("stage")) && plan.getInt("restored")== (cache ? slots.length : 0));
        System.out.println("slots="+Arrays.toString(slots)+" paired="+plan.getInt("models")+" restored="+plan.getInt("restored"));
        return ws;
    }

    private static void discard(Path dir) throws Exception {
        try (var stream = Files.walk(dir)) {
            for (Path path:stream.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }

    // Shell test runs one JVM per command. No broker, models, device or host calls.
    private static void draft(String[] args) throws Exception {
        owner="1".repeat(64);
        var web=new ClawWeb(root,()->owner, ignored->{ throw new AssertionError("unexpected host call"); });
        if (args[0].equals("seed")) {
            Path ws=Files.createDirectory(root.resolve("claw.Test0000"));
            Path png=Files.createDirectory(ws.resolve("input")).resolve("1.png");
            Files.writeString(png,"input fixture");
            ClawJobs.save(ws.resolve("owner"),owner);
            ClawJobs.save(ws.resolve("generation.tsv"),"all\t"+"0".repeat(32));
            String manifest="1\t"+ClawJobs.digest(png,1024);
            ClawJobs.save(ws.resolve("input.tsv"),manifest);
            System.out.println(ClawJobs.generation(ws,owner,manifest).jobId);
            return;
        }
        try { System.out.println(web.run(args,temp())); }
        catch (IllegalArgumentException failure) {
            System.err.println(failure.getMessage());
            System.exit(1);
        }
    }

    private static JSONObject interaction(String rev) throws Exception {
        return new JSONObject().put("project",project).put("revision",rev)
                .put("actions",new JSONArray("[{\"swipe\":[150,500,410,500,400]},{\"tap\":[360,990]}]"))
                .put("gestures",2).put("passed",true).put("frameChanged",true).put("errors",new JSONArray())
                .put("assetsReady",true).put("assetsServed",16)
                .put("logs",new JSONArray(List.of("42 claw-assets-ready","8 claw:ready:8","10 claw:move",
                        "11 claw:drop","12 claw:win:6")));
    }

    public static void main(String[] args) throws Exception {
        root=Path.of(args[0]).toRealPath();
        if (args[1].equals("--draft")) { draft(Arrays.copyOfRange(args,2,args.length)); return; }
        Path assets=Path.of(args[1]), sample=Path.of(args[2]), export=Path.of(args[3]);
        owner=args[4];
        var host=new PreviewStoreAdapter(root.resolve("preview"));
        host.account=owner;
        var web=new ClawWeb(root,()->owner,host::call);
        String account=owner;
        Path ws=seed(assets,"Test0001",new int[]{1,2,3,4,5,6,7,8},false);
        String job=ClawJobs.generation(ws,owner,ClawJobs.text(ws.resolve("input.tsv"))).jobId;
        Path code=Path.of(web.prepare(ws,job,project).getString("source"));
        try (var stream=Files.list(sample)) {
            for (Path p:stream.toList()) Files.copy(p,code.resolve(p.getFileName()));
        }
        check(web.checkSource(code,temp()).getBoolean("sourceReady"));
        Files.writeString(code.resolve("secret.txt"),"private");
        fails("UNSUPPORTED_SOURCE_FILE",()->web.save(ws,project,"NEW",code,temp()));
        Files.delete(code.resolve("secret.txt"));
        String rev=web.save(ws,project,"NEW",code,temp()).getString("revision");
        System.out.println("real ProjectStore+ClawCompact (host ImageIO) revision="+rev);
        fails("EVIDENCE_UNAVAILABLE",()->web.deliver(project,rev));
        host.evidence=interaction(rev);
        fails("TOUCH_PREVIEW_REQUIRED",()->web.deliver(project,rev)); // host gate still required
        fails("NOT_DELIVERED",()->web.archive(project,rev,temp(),export));
        host.gesture=true;
        host.evidence=interaction("0".repeat(64));
        fails("PREVIEW_MISMATCH",()->web.deliver(project,rev));
        host.evidence=interaction(rev).put("actions",new JSONArray("[{\"wait\":700}]"));
        fails("TOUCH_PREVIEW_REQUIRED",()->web.deliver(project,rev));
        host.evidence=interaction(rev).put("frameChanged",false);
        fails("TOUCH_PREVIEW_REQUIRED",()->web.deliver(project,rev));
        host.evidence=interaction(rev).put("errors",new JSONArray().put("exception"));
        fails("TOUCH_PREVIEW_REQUIRED",()->web.deliver(project,rev));
        host.evidence=interaction(rev).put("assetsServed",14);
        fails("CLAW_MODELS_NOT_READY",()->web.deliver(project,rev));
        host.evidence=interaction(rev).put("assetsReady",false);
        fails("CLAW_MODELS_NOT_READY",()->web.deliver(project,rev));
        host.evidence=interaction(rev).put("logs",new JSONArray());
        fails("GAMEPLAY_PREVIEW_REQUIRED",()->web.deliver(project,rev));
        host.evidence=interaction(rev);
        host.evidence.getJSONArray("logs").put(4,"12 claw:win:9");
        fails("GAMEPLAY_PREVIEW_REQUIRED",()->web.deliver(project,rev));
        host.evidence=interaction(rev);
        host.evidence.getJSONArray("logs").put(1,"8 claw:ready:7");
        fails("GAMEPLAY_PREVIEW_REQUIRED",()->web.deliver(project,rev));
        host.evidence=interaction(rev);
        host.evidence.getJSONArray("logs").put(2,"10 claw:drop").put(3,"11 claw:move");
        fails("GAMEPLAY_PREVIEW_REQUIRED",()->web.deliver(project,rev));
        host.evidence=interaction(rev);
        host.evidence.getJSONArray("logs").put(4,"12 claw:miss");
        fails("GAMEPLAY_PREVIEW_REQUIRED",()->web.deliver(project,rev));
        host.evidence.getJSONArray("logs").put("13 claw:move").put("14 claw:drop").put("15 claw:win:1");
        ClawWeb.checkEvidence(host.evidence,project,rev,8);
        fails("NOT_DELIVERED",()->web.receipt(project,rev));
        host.evidence=interaction(rev);
        check(web.deliver(project,rev).equals("taku-web-app:"+project+"@"+rev));
        Path stage=temp();
        String first=web.archive(project,rev,stage,export);
        check(first.equals(ClawJobs.digest(export,105<<20)));
        discard(stage);
        System.out.println("simulated touch receipt, real handoff zip="+first+" bytes="+Files.size(export));
        try (var zip=new ZipFile(export.toFile())) {
            check(zip.getEntry("owner")==null && zip.getEntry("tasks.tsv")==null && zip.getEntry("web.json")!=null);
            JSONObject m=new JSONObject(new String(zip.getInputStream(zip.getEntry("claw/manifest.json")).readAllBytes()));
            for (int i=1;i<=8;i++) check(ClawJobs.digest(assets.resolve(i+"-input.png"),4<<20)
                    .equals(m.getJSONArray("items").getJSONObject(i-1).getString("png")));
        }
        Path work=temp(), edit=root.resolve("edited");
        check(web.edit(project,rev,edit,work).getString("workspace").equals(ws.toString()));
        check(!Files.exists(edit.resolve("claw")));
        discard(work);
        Files.writeString(edit.resolve("index.html"),"<!-- edit -->",StandardOpenOption.APPEND);
        String second=web.save(ws,project,rev,edit,temp()).getString("revision");
        check(!rev.equals(second));
        System.out.println("edited revision="+second);
        fails("REVISION_CONFLICT",()->web.save(ws,project,rev,code,temp()));
        host.corrupt=true;
        fails("SNAPSHOT_CHANGED",()->web.archive(project,rev,temp(),export));
        host.corrupt=false;
        stage=temp();
        check(web.archive(project,rev,stage,stage.resolve("second.zip")).equals(first));
        discard(stage);
        System.out.println("old delivered version byte-identical after edit");
        PreviewShareTest.exercise(root,host,project,rev,second,first);
        owner=host.account="f".repeat(64);
        fails("ACCOUNT_CHANGED",()->host.call("receipt",project,rev));
        fails("ACCOUNT_CHANGED",()->web.receipt(project,rev));
        fails("ACCOUNT_CHANGED",()->web.deliver(project,second));
        var switched=new ClawWeb(root,()->owner,host::call);
        fails("UNBOUND_CLAW_VERSION",()->switched.archive(project,rev,temp(),export));
        owner=host.account=account;
        check(web.receipt(project,rev).equals("taku-web-app:"+project+"@"+rev));
        int[] next={8,2,5};
        Path reordered=seed(assets,"Test0002",next,true);
        String changed=web.save(reordered,project,second,edit,temp()).getString("revision");
        check(!changed.equals(second));
        Path copy=temp().resolve("checked");
        host.call("checkout",project,changed,copy.toString());
        for (int i=0;i<next.length;i++) {
            check(Files.mismatch(copy.resolve("claw/"+(i+1)+".png"),assets.resolve(next[i]+"-input.png"))==-1);
            String hash=ClawJobs.digest(assets.resolve(next[i]+"-model.glb"),48<<20);
            check(Files.mismatch(copy.resolve("claw/"+(i+1)+".glb"),ws.resolve("web-models-v1/"+hash+".glb"))==-1);
        }
        System.out.println("changed selection kept model and sticker together, revision="+changed);
        Files.writeString(reordered.resolve("tasks.tsv"),"1\tsimulation-5\n2\tsimulation-2\n3\tsimulation-8\n");
        fails("RECEIPT_CONFLICT",()->web.save(reordered,project,changed,edit,temp()));
        Path all=ClawJobs.fork(root,ws,owner,"all"), models=ClawJobs.fork(root,ws,owner,"models");
        String id=ClawJobs.generation(all,owner,ClawJobs.text(all.resolve("input.tsv"))).jobId;
        fails("JOB_MISMATCH",()->web.prepare(models,id,project));
        Path draft=Path.of(web.prepare(all,id,project).getString("source"));
        fails("DRAFT_MISMATCH",()->web.save(ws,project,changed,draft,temp()));
        fails("DRAFT_MISMATCH",()->web.save(all,"other","NEW",draft,temp()));
        Files.createSymbolicLink(draft.resolve("index.html"),edit.resolve("index.html"));
        fails("UNSAFE_FILE",()->web.write(draft,"index.html",new ByteArrayInputStream("body\nCLAW_END\n".getBytes())));
        fails("UNSUPPORTED_SOURCE_FILE",()->web.write(draft,"../job",InputStream.nullInputStream()));
        fails("SOURCE_TOO_LARGE",()->web.write(draft,"game.js",new ByteArrayInputStream(new byte[(2<<20)+100])));
        Files.delete(draft.resolve("index.html"));
        Files.writeString(draft.resolve("index.html"),"<script type=module></script>");
        fails("CLAW_LOADER_REQUIRED",()->web.save(all,project,changed,draft,temp()));
        ClawJobs.save(draft.getParent().resolve("job"),"0".repeat(64));
        fails("JOB_MISMATCH",()->web.checkSource(draft,temp()));
        fails("MODEL_NOT_READY",()->web.save(all,project,changed,edit,temp()));
        JSONObject remake=ClawJobs.reconcile(root,models,owner,new String[0],()->owner);
        check(remake.getInt("figures")==8 && remake.getInt("models")==0);
        System.out.println("PASS: integration, no network, no Agent or Android UI simulated as acceptance");
    }
}
