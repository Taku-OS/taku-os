package org.agentos.assistant;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static org.agentos.assistant.ClawJobs.require;

import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Join the account's verified paid job to the current Agent's source. Only the three authored
 * files and indexed assets enter the renderer. Private receipts, paths and identity stay out.
 */
public final class ClawWeb {
    private static final int M = 1 << 20;
    private static final String SHA = "[0-9a-f]{64}";
    private static final Set<String> CODE = Set.of("index.html", "game.js", "style.css");
    private final Path root;
    private final Callable<String> identity;
    private final String owner;
    interface Host { JSONObject call(String... args) throws Exception; }
    private final Host host;

    ClawWeb(Path root, Callable<String> identity, Host host) throws Exception {
        this.root = root;
        this.identity = identity;
        this.host = host;
        owner = identity.call();
        require(owner.matches(SHA) && root.equals(root.toRealPath()), "ACCOUNT_REQUIRED");
    }

    // Public Android Log API only. Host tests also run this class without android.jar.
    private static void debug(String event) {
        try {
            Class<?> log = Class.forName("android.util.Log");
            String tag = "TakuClawWeb";
            if (Boolean.TRUE.equals(log.getMethod("isLoggable",String.class,int.class).invoke(null,tag,3))) // DEBUG
                log.getMethod("d",String.class,String.class).invoke(null,tag,event);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            // Diagnostics are optional and cannot change a command's result.
        }
    }

    private static JSONObject cli(String... args) throws Exception {
        if ("bindWeb".equals(args[0])) {
            ClawHandoff.bindWeb(args[1],args[2],args[3]);
            return new JSONObject();
        }
        List<String> command = new ArrayList<>();
        command.add("/system_ext/bin/taku-web");
        Collections.addAll(command, args);
        // Evidence includes the plan and console. Drain to private staging so a full
        // pipe cannot stall waitFor(), and never parse a truncated diagnostic.
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        Path log = null;
        if ("evidence".equals(args[0])) {
            log = Path.of(args[3]).resolveSibling("diagnostic.json");
            builder.redirectOutput(log.toFile());
        }
        Process process = builder.start();
        try {
            require(process.waitFor(150, TimeUnit.SECONDS), "WEB_TIMEOUT");
            String output = log == null ? new String(process.getInputStream().readNBytes(4096), UTF_8)
                    : new String(Files.readAllBytes(log),UTF_8);
            for (String line : output.split("\n")) {
                if (process.exitValue() == 0 && line.startsWith("{")) return new JSONObject(line);
                if (line.startsWith("taku-web: ")) {
                    String reason = line.substring(line.lastIndexOf(' ') + 1);
                    if (reason.matches("[A-Z_]{2,64}")) throw new IOException(reason);
                }
            }
            throw new IOException("WEB_HOST_FAILED");
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private static Path directory(Path path) throws IOException {
        if (Files.notExists(path, NOFOLLOW_LINKS)) Files.createDirectory(path);
        require(Files.isDirectory(path, NOFOLLOW_LINKS) && path.equals(path.toRealPath()), "UNSAFE_DIRECTORY");
        return path;
    }

    private void account() throws Exception { require(owner.equals(identity.call()), "ACCOUNT_CHANGED"); }

    // Read only the immutable job inputs. Never reconcile a running worker or start
    // another job just to create, recover or check the Agent's private source.
    private String job(Path ws) throws Exception {
        require(root.equals(ws.getParent()) && ws.getFileName().toString().matches("claw[.][A-Za-z0-9]{8}")
                && Files.isDirectory(ws,NOFOLLOW_LINKS) && ws.equals(ws.toRealPath()), "BAD_WORKSPACE");
        require(owner.equals(ClawJobs.text(ws.resolve("owner"))), "ACCOUNT_CHANGED");
        return ClawJobs.generation(ws,owner,ClawJobs.text(ws.resolve("input.tsv"))).jobId;
    }

    JSONObject prepare(Path ws, String jobId, String project) throws Exception {
        require(project.matches("[a-z][a-z0-9-]{0,47}"), "INVALID_PROJECT");
        require(job(ws).equals(jobId), "JOB_MISMATCH");
        Path draft = directory(ws.resolve("web-"+project));
        Path marker = draft.resolve("job");
        if (Files.notExists(marker,NOFOLLOW_LINKS)) ClawJobs.save(marker,jobId);
        require(jobId.equals(ClawJobs.text(marker)), "JOB_MISMATCH");
        Path code = directory(draft.resolve("src"));
        JSONObject sizes = new JSONObject();
        for (String name : CODE) {
            Path file = code.resolve(name);
            if (Files.exists(file,NOFOLLOW_LINKS)) {
                require(Files.isRegularFile(file,NOFOLLOW_LINKS), "UNSAFE_FILE");
                sizes.put(name,Files.size(file));
            }
        }
        account();
        JSONObject result = new JSONObject().put("project",project).put("source",code.toString())
                .put("draft",draft.toString()).put("files",sizes);
        if (sizes.length()==0) debug("prepare empty");
        return result;
    }

    private String draftJob(Path code) throws Exception {
        Path draft = code.getParent();
        require(draft != null && draft.getParent() != null && code.equals(draft.resolve("src"))
                && draft.getFileName().toString().matches("web-[a-z][a-z0-9-]{0,47}")
                && Files.isDirectory(code,NOFOLLOW_LINKS) && code.equals(code.toRealPath()), "DRAFT_REQUIRED");
        String id = job(draft.getParent());
        require(id.equals(ClawJobs.text(draft.resolve("job"))), "JOB_MISMATCH");
        return id;
    }

    JSONObject write(Path code, String name, InputStream input) throws Exception {
        require(CODE.contains(name), "UNSUPPORTED_SOURCE_FILE");
        String id = draftJob(code);
        // A shell may accept a truncated here-document and report success. Commit
        // only a complete UTF-8 file; leave the last good version intact on failure.
        String end = "\nCLAW_END\n";
        byte[] bytes = input.readNBytes(2*M + end.length());
        require(bytes.length < 2*M + end.length(), "SOURCE_TOO_LARGE");
        String body = new String(bytes,UTF_8);
        require(body.endsWith(end), "INCOMPLETE_SOURCE");
        require(body.indexOf('\0') < 0 && Arrays.equals(bytes,body.getBytes(UTF_8)), "INVALID_SOURCE");
        body = body.substring(0,body.length()-end.length());
        require(!body.isBlank(), "EMPTY_SOURCE");
        Path file = code.resolve(name);
        require(Files.notExists(file,NOFOLLOW_LINKS) || Files.isRegularFile(file,NOFOLLOW_LINKS), "UNSAFE_FILE");
        account();
        require(id.equals(draftJob(code)), "JOB_MISMATCH");
        try { ClawJobs.save(file,body); }
        catch (IOException failure) { throw new IOException("SOURCE_WRITE_FAILED",failure); }
        long size = Files.size(file);
        JSONObject result = new JSONObject().put("file",name).put("bytes",size);
        debug("write bytes="+size);
        return result;
    }

    // Early diagnostics only. The isolated renderer is authoritative for JS,
    // resource loading and real gestures. Never execute authored code here.
    private static void checkModule(Path code) throws IOException {
        String html = new String(Files.readAllBytes(code.resolve("index.html")),UTF_8);
        require(java.util.regex.Pattern.compile("(?i)<script\\b[^>]*\\btype\\s*=\\s*['\"]?module\\b")
                .matcher(html).find(), "MODULE_REQUIRED");
        String scripts = html;
        if (html.contains("game.js")) {
            require(Files.exists(code.resolve("game.js"),NOFOLLOW_LINKS), "GAME_JS_REQUIRED");
            scripts += new String(Files.readAllBytes(code.resolve("game.js")),UTF_8);
        }
        if (html.contains("style.css"))
            require(Files.exists(code.resolve("style.css"),NOFOLLOW_LINKS), "STYLE_CSS_REQUIRED");
        require(scripts.contains("/vendor/three.module.min.js") && scripts.contains("/vendor/claw.js")
                && scripts.contains("loadToys"), "CLAW_LOADER_REQUIRED");
    }

    JSONObject checkSource(Path code, Path temp) throws Exception {
        draftJob(code);
        Path snapshot = Files.createDirectory(temp.resolve("check"));
        copyCode(code,snapshot,false);
        checkModule(snapshot);
        JSONObject result = new JSONObject().put("sourceReady",true);
        debug("sourceReady");
        return result;
    }

    private Path binding(String project, String rev) throws Exception {
        require(project.matches("[a-z][a-z0-9-]{0,47}") && rev.matches(SHA), "INVALID_PROJECT_VERSION");
        Path store = directory(directory(root.resolve(".claw-web-v1")).resolve(owner));
        return directory(store.resolve(project)).resolve(rev);
    }

    private Path workspace(String project, String rev) throws Exception {
        Path receipt = binding(project,rev);
        require(Files.exists(receipt, NOFOLLOW_LINKS), "UNBOUND_CLAW_VERSION");
        String name = ClawJobs.text(receipt);
        require(name.matches("claw[.][A-Za-z0-9]{8}"), "INVALID_BINDING");
        Path ws = root.resolve(name);
        require(ClawJobs.text(ws.resolve("owner")).equals(owner), "ACCOUNT_CHANGED");
        return ws;
    }

    private void copyCode(Path src, Path dest, boolean checkout) throws Exception {
        require(src.startsWith(root) && !src.equals(root) && src.equals(src.toRealPath()), "PRIVATE_SOURCE_REQUIRED");
        int total = 0;
        try (DirectoryStream<Path> paths = Files.newDirectoryStream(src)) {
            for (Path file : paths) {
                String name = file.getFileName().toString();
                if (checkout && name.equals("claw")) continue;
                require(CODE.contains(name), "UNSUPPORTED_SOURCE_FILE");
                ClawJobs.regular(file, 2*M);
                total += (int)Files.size(file);
                require(total <= 2*M, "SOURCE_TOO_LARGE");
                Files.copy(file, dest.resolve(name), NOFOLLOW_LINKS);
            }
        }
        require(Files.exists(dest.resolve("index.html"),NOFOLLOW_LINKS), "MISSING_ENTRY");
        ClawJobs.regular(dest.resolve("index.html"), 2*M);
    }

    // Never replace the raw paid model. Reuse only a matching derivative of these exact bytes.
    private static void compact(Path ws, Path source, Path output) throws Exception {
        if (Files.size(source) <= 5*M) {
            Files.copy(source, output, NOFOLLOW_LINKS);
            return;
        }
        String raw = ClawJobs.digest(source,48*M);
        Path cache = directory(ws.resolve("web-models-v1"));
        Path file = cache.resolve(raw + ".glb"), proof = cache.resolve(raw + ".sha256");
        if (!Files.exists(proof,NOFOLLOW_LINKS)) {
            ClawCompact.compact(source, output);
            String hash = ClawJobs.digest(output,15*M);
            require(raw.equals(ClawJobs.digest(source,48*M)), "MODEL_CHANGED");
            Path tmp = Files.createTempFile(cache, ".model-", ".tmp");
            try {
                Files.copy(output, tmp, StandardCopyOption.REPLACE_EXISTING, NOFOLLOW_LINKS);
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                ClawJobs.save(proof,hash);
            } finally { Files.deleteIfExists(tmp); }
        } else {
            ClawJobs.regular(file,15*M);
            Files.copy(file, output, NOFOLLOW_LINKS);
            require(ClawJobs.text(proof).equals(ClawJobs.digest(output,15*M)), "COMPACT_CHANGED");
        }
    }

    private int stage(Path ws, Path dest, String expectedJob) throws Exception {
        JSONObject plan = ClawJobs.reconcile(root,ws,owner,new String[0],identity);
        require(expectedJob.equals(plan.getString("jobId")), "JOB_MISMATCH");
        require("finish".equals(plan.getString("stage")), "MODEL_NOT_READY");
        String[] inputs = ClawJobs.text(ws.resolve("input.tsv")).split("\n");
        String[] tasks = ClawJobs.text(ws.resolve("tasks.tsv")).split("\n");
        require(inputs.length == tasks.length && tasks.length == plan.getInt("count"), "BAD_RECEIPT_MAP");
        Files.createDirectory(dest);
        Set<String> models = new HashSet<>();
        StringJoiner items = new StringJoiner(",");
        long bytes = 0;
        for (int i = 1; i <= tasks.length; i++) {
            String[] pair = tasks[i-1].split("\t");
            require(pair.length == 2 && pair[0].equals(""+i) && pair[1].matches(ClawJobs.TASK), "BAD_RECEIPT_MAP");
            Path raw = ClawJobs.model(ws.resolve("models").resolve(pair[1]));
            require(raw != null, "MODEL_NOT_READY");
            Path glb = dest.resolve(i+".glb"), png = dest.resolve(i+".png");
            compact(ws,raw,glb);
            Files.copy(ws.resolve("input/"+i+".png"),png,NOFOLLOW_LINKS);
            String image = ClawJobs.digest(png,4*M), model = ClawJobs.digest(glb,15*M);
            require(inputs[i-1].equals(i+"\t"+image), "IMAGE_CHANGED");
            require(models.add(model), "DUPLICATE_MODEL");
            bytes += Files.size(glb)+Files.size(png);
            require(bytes <= 96L*M, "ASSETS_TOO_LARGE");
            items.add("{\"id\":"+i+",\"png\":\""+image+"\",\"glb\":\""+model+"\"}");
        }
        Files.write(dest.resolve("manifest.json"), ("{\"version\":1,\"items\":["+items+"]}").getBytes(UTF_8), CREATE_NEW);
        account();
        return tasks.length;
    }

    private record Snapshot(String revision, String files, SortedMap<String,Path> paths) {}
    private static Snapshot inspect(Path src) throws Exception {
        SortedMap<String,Path> paths = new TreeMap<>();
        try (var files = Files.walk(src,2)) {
            for (var it = files.iterator(); it.hasNext();) {
                Path path = it.next();
                if (path.equals(src) || path.equals(src.resolve("claw")) && Files.isDirectory(path, NOFOLLOW_LINKS)) continue;
                String name = src.relativize(path).toString();
                require(CODE.contains(name) || name.matches("claw/(manifest[.]json|[1-8][.](png|glb))"), "UNEXPECTED_FILE");
                ClawJobs.regular(path, name.endsWith(".glb") ? 15*M : name.endsWith(".png") ? 4*M : 2*M);
                paths.put(name,path);
            }
        }
        require(paths.containsKey("index.html") && paths.containsKey("claw/manifest.json"), "MISSING_ENTRY");
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        StringJoiner files = new StringJoiner(",");
        try (var data = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(),digest))) {
            for (var item : paths.entrySet()) {
                String name = item.getKey();
                Path file = item.getValue();
                int size = (int)Files.size(file);
                data.writeUTF(name);
                data.writeInt(size);
                MessageDigest sha = MessageDigest.getInstance("SHA-256");
                try (var in = new DigestInputStream(Files.newInputStream(file, NOFOLLOW_LINKS),sha)) {
                    require(in.transferTo(data) == size, "FILE_CHANGED");
                }
                files.add("{\"path\":\""+name+"\",\"size\":"+size+",\"sha256\":\""+HexFormat.of().formatHex(sha.digest())+"\"}");
            }
        }
        return new Snapshot(HexFormat.of().formatHex(digest.digest()),files.toString(),paths);
    }

    JSONObject save(Path ws, String project, String base, Path code, Path temp) throws Exception {
        require(project.matches("[a-z][a-z0-9-]{0,47}"), "INVALID_PROJECT");
        if (!"NEW".equals(base)) workspace(project,base);
        String expectedJob = job(ws);
        // Keep checkout and v125 source directories usable. A prepared source
        // inside a job may never be transplanted to a different selection/project.
        boolean draft = code.startsWith(root) && !code.equals(root)
                && root.relativize(code).getName(0).toString().matches("claw[.][A-Za-z0-9]{8}");
        if (draft) {
            require(code.equals(ws.resolve("web-"+project).resolve("src")), "DRAFT_MISMATCH");
            require(expectedJob.equals(draftJob(code)), "JOB_MISMATCH");
        }
        Path src = Files.createDirectory(temp.resolve("source"));
        copyCode(code,src,false);
        if (draft) checkModule(src);
        int count = stage(ws,src.resolve("claw"),expectedJob);
        long bytes = Files.size(src.resolve("claw/manifest.json"));
        for (String name : CODE) if (Files.exists(src.resolve(name), NOFOLLOW_LINKS)) bytes += Files.size(src.resolve(name));
        require(bytes <= 2*M, "SOURCE_TOO_LARGE");
        Snapshot snap = inspect(src);
        require(expectedJob.equals(job(ws)), "JOB_MISMATCH");
        Path record = binding(project,snap.revision);
        // A rejected commit must never authorize an existing project with matching bytes.
        JSONObject saved = host.call("save",project,base,src.toString());
        require(snap.revision.equals(saved.getString("revision")) && project.equals(saved.getString("project")),
                "SNAPSHOT_CHANGED");
        account();
        if (Files.notExists(record,NOFOLLOW_LINKS)) ClawJobs.save(record,ws.getFileName().toString());
        saved.put("count",count).put("published",false);
        debug("save");
        return saved;
    }

    private Snapshot checkout(String project, String rev, Path temp) throws Exception {
        workspace(project,rev);
        Path src = temp.resolve("checkout");
        host.call("checkout",project,rev,src.toString());
        Snapshot snap = inspect(src);
        require(snap.revision.equals(rev), "SNAPSHOT_CHANGED");
        account();
        return snap;
    }

    JSONObject edit(String project, String rev, Path dest, Path temp) throws Exception {
        require(dest.startsWith(root) && dest.getParent().equals(dest.getParent().toRealPath()), "PRIVATE_SOURCE_REQUIRED");
        checkout(project,rev,temp);
        copyCode(temp.resolve("checkout"),Files.createDirectory(dest),true);
        return new JSONObject().put("project",project).put("revision",rev).put("source",dest.toString())
                .put("workspace",workspace(project,rev).toString());
    }

    // Match the latest private-display capture to this revision. A moving scene
    // alone can change pixels; also check the game's diagnostics in order. These
    // untrusted logs do not grant access or replace the host's own gesture gate.
    static void checkEvidence(JSONObject frame, String project, String rev, int count) throws Exception {
        require(project.equals(frame.optString("project")) && rev.equals(frame.optString("revision")),
                "PREVIEW_MISMATCH");
        JSONArray actions = frame.optJSONArray("actions");
        int gestures = 0;
        if (actions != null) for (int i=0; i<actions.length(); i++) {
            JSONObject action = actions.getJSONObject(i);
            if (action.has("tap") || action.has("swipe")) gestures++;
        }
        require(frame.optBoolean("passed") && frame.optBoolean("frameChanged")
                && frame.optJSONArray("errors") != null && frame.getJSONArray("errors").length() == 0
                && gestures > 0 && gestures == frame.optInt("gestures"), "TOUCH_PREVIEW_REQUIRED");
        require(count >= 1 && count <= 8 && frame.optBoolean("assetsReady")
                && frame.optInt("assetsServed") == 2*count, "CLAW_MODELS_NOT_READY");
        JSONArray logs = frame.optJSONArray("logs");
        int step = 0;
        if (logs != null) for (int i=0; i<logs.length(); i++) {
            String line = logs.getString(i).replaceFirst("^[0-9]+ ", "");
            if (line.startsWith("claw:ready:")) step = line.equals("claw:ready:"+count) ? 1 : 0;
            else if (step > 0 && line.equals("claw:miss")) step = 1;
            else if (step > 0 && line.equals("claw:move")) step = 2;
            else if (step == 2 && line.equals("claw:drop")) step = 3;
            else if (step == 3 && line.matches("claw:win:[1-"+count+"]")) step = 4;
        }
        require(step == 4, "GAMEPLAY_PREVIEW_REQUIRED");
    }

    String deliver(String project, String rev) throws Exception {
        Path ws = workspace(project,rev);
        account();
        int count = ClawJobs.text(ws.resolve("input.tsv")).split("\n").length;
        Path proof = Files.createTempDirectory(root,".claw-proof-");
        try {
            JSONObject frame = host.call("evidence",project,rev,proof.resolve("frame.jpg").toString());
            checkEvidence(frame,project,rev,count);
        } finally {
            Files.deleteIfExists(proof.resolve("frame.jpg"));
            Files.deleteIfExists(proof.resolve("diagnostic.json"));
            Files.deleteIfExists(proof);
        }
        account();
        JSONObject reply = host.call("deliver",project,rev);
        require(project.equals(reply.getString("project")) && rev.equals(reply.getString("revision")), "NOT_DELIVERED");
        account();
        host.call("bindWeb",project,rev,owner);
        String result = receipt(project,rev);
        debug("deliver");
        return result;
    }

    String receipt(String project, String rev) throws Exception {
        workspace(project,rev);
        account();
        JSONObject result = host.call("receipt",project,rev);
        require(project.equals(result.getString("project")) && rev.equals(result.getString("revision")), "NOT_DELIVERED");
        account();
        return "taku-web-app:"+project+"@"+rev;
    }

    private static void entry(ZipOutputStream zip, String name) throws IOException {
        ZipEntry item = new ZipEntry(name);
        item.setTimeLocal(java.time.LocalDateTime.of(2000,1,1,0,0));
        zip.putNextEntry(item);
    }

    String archive(String project, String rev, Path temp, Path output) throws Exception {
        receipt(project,rev);
        Snapshot snap = checkout(project,rev,temp);
        String hash = writeArchive(owner,project,rev,snap,output);
        account();
        return hash;
    }

    static String archiveSnapshot(String owner, String project, String rev, Path src, Path output) throws Exception {
        Snapshot snap = inspect(src);
        require(snap.revision.equals(rev), "SNAPSHOT_CHANGED");
        return writeArchive(owner,project,rev,snap,output);
    }

    private static String writeArchive(String owner, String project, String rev, Snapshot snap, Path output)
            throws Exception {
        String manifest = "{\"owner\":\""+owner+"\",\"project\":\""+project+"\",\"version\":\""+rev+
                "\",\"files\":["+snap.files+"]}";
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        try (var zip = new ZipOutputStream(new BufferedOutputStream(new DigestOutputStream(
                Files.newOutputStream(output,CREATE_NEW), hash)))) {
            zip.setLevel(0);
            entry(zip,"web.json");
            zip.write(manifest.getBytes(UTF_8));
            zip.closeEntry();
            for (var item : snap.paths.entrySet()) {
                entry(zip,item.getKey());
                try (InputStream in = Files.newInputStream(item.getValue(),NOFOLLOW_LINKS)) { in.transferTo(zip); }
                zip.closeEntry();
            }
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    String run(String[] args, Path temp) throws Exception {
        if (args.length == 4 && args[0].equals("prepare"))
            return prepare(Path.of(args[1]),args[2],args[3]).toString();
        if (args.length == 3 && args[0].equals("write"))
            return write(Path.of(args[1]),args[2],System.in).toString();
        if (args.length == 2 && args[0].equals("check-source"))
            return checkSource(Path.of(args[1]),temp).toString();
        if (args.length == 5 && args[0].equals("save"))
            return save(Path.of(args[1]),args[2],args[3],Path.of(args[4]),temp).toString();
        if (args.length == 4 && args[0].equals("edit"))
            return edit(args[1],args[2],Path.of(args[3]),temp).toString();
        require(args.length == 3,"INVALID_ARGUMENT");
        String project=args[1], rev=args[2];
        if (args[0].equals("deliver")) return deliver(project,rev);
        if (args[0].equals("receipt")) return receipt(project,rev);
        if (args[0].equals("share")) {
            Path zip = temp.resolve("web.zip");
            String sha = archive(project,rev,temp,zip);
            try (InputStream in = Files.newInputStream(zip,NOFOLLOW_LINKS)) {
                ClawHandoff.launch(owner,sha,in,(int)Files.size(zip),true);
            }
            return "CLAW_WEB_IMPORTED_FOR_CONFIRMATION";
        }
        throw new IllegalArgumentException("INVALID_ARGUMENT");
    }

    public static void main(String[] args) {
        try {
            ClawWeb web = new ClawWeb(ClawJobs.ROOT,ClawIdentity::current,ClawWeb::cli);
            Path temp = Files.createTempDirectory(web.root,".claw-stage-");
            try { System.out.println(web.run(args,temp).replace("\\/","/")); }
            finally {
                try (var tree = Files.walk(temp)) {
                    for (Path file : tree.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) Files.delete(file);
                }
            }
        } catch (Exception | OutOfMemoryError e) {
            String code = e.getMessage();
            System.err.println(code != null && code.matches("[A-Z0-9_]{2,64}") ? code : "CLAW_WEB_FAILED");
            System.exit(1);
        }
    }
}
