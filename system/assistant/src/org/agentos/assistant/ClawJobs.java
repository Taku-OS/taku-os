package org.agentos.assistant;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import org.json.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Offline planner. Only the broker can authorize, submit, or download a paid job.
 * Keep input, vinyl figure, accepted task and model bound across reordered selections. */
public final class ClawJobs {
    static final Path ROOT = Path.of("/data/local/agentos/work");
    // Preset hashes include the full prompt and options. Keep in sync with TakuServiceTools.
    static final String VINYL = "9c8636c549483dc4d6fd3ad3f3a4601a1ef5bf8bf7a42118b209e7cf16c932b9";
    static final String RODIN = "5246778b36bf2c45ac1a8853d38ec1c0707fea37b77813cdf5956432860d5d7d";
    static final String HEX = "[0-9a-f]{64}";
    static final String TASK = "[a-zA-Z0-9_-][a-zA-Z0-9._-]{0,159}";
    private final Path root, cache;
    private final String account;

    static void require(boolean ok, String code) {
        if (!ok) throw new IllegalArgumentException(code);
    }

    static String hash(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    static String digest(Path path, int max) throws Exception {
        regular(path, max);
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            byte[] b = new byte[65536];
            int n, size = 0;
            while ((n = in.read(b)) > 0) {
                require((size += n) <= max, "FILE_TOO_LARGE");
                md.update(b, 0, n);
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    static void regular(Path p, int limit) throws IOException {
        require(Files.isRegularFile(p, NOFOLLOW_LINKS) && p.equals(p.toRealPath())
                && Files.size(p)>0 && Files.size(p)<=limit, "UNSAFE_FILE");
    }

    private static Path directory(Path p) throws IOException {
        if (!Files.exists(p, NOFOLLOW_LINKS)) Files.createDirectory(p);
        require(Files.isDirectory(p, NOFOLLOW_LINKS) && p.equals(p.toRealPath()), "UNSAFE_DIRECTORY");
        return p;
    }

    static String text(Path p) throws IOException {
        regular(p, 8192);
        return new String(Files.readAllBytes(p), UTF_8).trim();
    }

    static void save(Path p, String value) throws IOException {
        Path tmp = Files.createTempFile(p.getParent(), ".write-", ".tmp");
        try {
            try (FileChannel f = FileChannel.open(tmp, WRITE, NOFOLLOW_LINKS)) {
                ByteBuffer b = UTF_8.encode(value + "\n");
                while (b.hasRemaining()) f.write(b);
                f.force(true);
            }
            Files.move(tmp, p, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(tmp); }
    }

    static String key(String owner, String recipe, String png) throws Exception {
        return hash((owner + "|" + recipe + "|" + png).getBytes(UTF_8));
    }

    ClawJobs(Path root, String owner) throws Exception {
        require(owner.matches(HEX) && root.equals(root.toRealPath()), "ACCOUNT_REQUIRED");
        this.root = root;
        account = owner;
        cache = directory(directory(root.resolve(".claw-models-v2")).resolve(owner));
    }

    // Normal requests retain v124's content-addressed keys across selections and reorderings.
    // An explicit remake gets an immutable generation identifier BEFORE any cache lookup.
    // Knowing the identifier never grants permission to spend.
    public static final class Generation {
        public final String mode, jobId;
        private final String owner;

        private Generation(Path ws, String owner, String manifest) throws Exception {
            this.owner = owner;
            Path file = ws.resolve("generation.tsv");
            String spec = exists(file) ? text(file) : "reuse";
            require(spec.equals("reuse") || spec.matches("(all|models)\t[0-9a-f]{32}"), "BAD_GENERATION");
            mode = spec.split("\t")[0];
            jobId = hash(("claw-job-v1|" + owner + "|" + ws.getFileName() + "|" + spec + "|" + manifest).getBytes(UTF_8));
        }

        public String keyFor(String recipe, String sha) throws Exception {
            return key(owner, recipe, "reuse".equals(mode) ? sha : sha + "|" + jobId);
        }

        public String requestId(boolean model, String sha) throws Exception {
            return "taku-claw-" + keyFor(model ? RODIN : VINYL, sha);
        }

        public String modelReceipt(Path root, String sha, String task) throws Exception {
            if (task != null && "reuse".equals(mode)) {
                Path reverse = root.resolve(".claw-models-v2").resolve(owner)
                        .resolve("task-" + hash(task.getBytes(UTF_8)));
                String binding = text(reverse);
                if (binding.matches(sha + " " + HEX))
                    return "taku-claw-" + key(owner,RODIN,sha + "|" + binding.substring(65));
                require(binding.equals(sha),"RECEIPT_CONFLICT");
            }
            return requestId(true,sha);
        }
    }

    public static Generation generation(Path ws, String owner, String manifest) throws Exception {
        return new Generation(ws, owner, manifest);
    }

    private Path createWorkspace(String mode) throws Exception {
        require(Set.of("reuse","all","models").contains(mode), "BAD_GENERATION");
        // Never re-open an existing directory on a short-name collision.
        Path ws = Files.createDirectory(root.resolve("claw." + UUID.randomUUID().toString().substring(0,8)));
        directory(ws.resolve("input"));
        directory(ws.resolve("models"));
        save(ws.resolve("owner"),account);
        if (!"reuse".equals(mode))
            save(ws.resolve("generation.tsv"),mode + "\t" + UUID.randomUUID().toString().replace("-",""));
        return ws;
    }

    private Path workspace(Path selection, String mode) throws Exception {
        require(root.equals(selection.getParent()) && selection.getFileName().toString().matches("wa[.][A-Za-z0-9]{8}")
                && selection.equals(selection.toRealPath()), "INVALID_SELECTION");
        List<String> rows = Arrays.asList(text(selection.resolve("selection.tsv")).split("\n"));
        require(!rows.isEmpty() && rows.size()<=8, "INVALID_COUNT");
        Path ws = createWorkspace(mode);
        Path inputs = ws.resolve("input");
        StringBuilder index = new StringBuilder();
        Set<String> unique = new HashSet<>();
        int i = 0;
        for (String row : rows) {
            i++;
            String[] parts = row.split("\t");
            require(parts.length==3 && parts[0].equals(""+i) && parts[1].matches(HEX)
                    && parts[2].matches(HEX) && unique.add(parts[2]), "INVALID_SELECTION");
            Path source = selection.resolve(i + ".png");
            regular(source, 2097152);
            Path input = Files.copy(source, inputs.resolve(i + ".png"), NOFOLLOW_LINKS);
            require(digest(input,2097152).equals(parts[2]), "IMAGE_CHANGED");
            index.append(i).append('\t').append(parts[2]).append('\n');
        }
        save(ws.resolve("input.tsv"),index.toString().trim());
        return ws;
    }

    /** Remake an existing selection, preserving even a non-default generation's exact figures. */
    public static synchronized Path fork(Path root, Path source, String owner, String mode) throws Exception {
        require("models".equals(mode) || "all".equals(mode), "BAD_GENERATION");
        ClawJobs jobs = new ClawJobs(root, owner);
        jobs.verifyWorkspace(source);
        String manifest = text(source.resolve("input.tsv"));
        String[] rows = manifest.split("\n");
        require(rows.length >= 1 && rows.length <= 8, "BAD_COUNT");
        Path ws = jobs.createWorkspace(mode);
        for (int i=1; i<=rows.length; i++) {
            Path from = source.resolve("input/" + i + ".png"), target = ws.resolve("input/" + i + ".png");
            String sha = digest(from,4194304);
            require(rows[i-1].equals(i + "\t" + sha), "IMAGE_CHANGED");
            copyVerified(from, target, sha,4194304);
            if ("models".equals(mode)) {
                Path figure = checkedFigure(from,sha);
                require(figure != null,"FIGURE_REQUIRED");
                copyVerified(figure, directory(Path.of(target + ".vinyl-v1")).resolve(figure.getFileName()),
                        digest(figure,4194304),4194304);
            }
        }
        save(ws.resolve("input.tsv"),manifest);
        return ws;
    }

    private void verifyWorkspace(Path ws) throws Exception {
        require(root.equals(ws.getParent()) && ws.getFileName().toString().matches("claw[.][A-Za-z0-9]{8}")
                && ws.equals(ws.toRealPath()) && text(ws.resolve("owner")).equals(account), "ACCOUNT_OR_WORK_CHANGED");
    }

    public static Path model(Path dir) throws Exception {
        if (!Files.exists(dir, NOFOLLOW_LINKS)) return null;
        directory(dir);
        Path glb = null;
        try (DirectoryStream<Path> files=Files.newDirectoryStream(dir)) {
            for (Path p : files) {
                if (!p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".glb")) continue;
                regular(p,50331648);
                if (glb != null) {
                    require(digest(glb,50331648).equals(digest(p,50331648)), "AMBIGUOUS_MODEL");
                    continue; // A repeated free download can have a second, byte-identical name.
                }
                glb = p;
            }
        }
        if (glb != null) validateModel(glb);
        return glb;
    }

    // The broker checks private staging bytes before exposing a .glb to this planner.
    public static void validateModel(Path file) throws IOException {
        regular(file, 50331648);
        long size = Files.size(file);
        try (InputStream stream = Files.newInputStream(file, NOFOLLOW_LINKS)) {
            byte[] header = stream.readNBytes(20);
            ByteBuffer b = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
            require(header.length == 20 && b.getInt() == 0x46546c67 && b.getInt() == 2
                    && b.getInt() == size, "INVALID_GLB");
            int jsonBytes = b.getInt();
            require(jsonBytes >= 4 && (jsonBytes & 3) == 0 && jsonBytes <= size - 20
                    && b.getInt() == 0x4e4f534a, "INVALID_GLB");
        }
    }

    private Path source(String name) throws Exception {
        require(name.matches("claw[.][a-zA-Z0-9]{8}"), "BAD_CACHE_ENTRY");
        Path src = root.resolve(name);
        verifyWorkspace(src);
        return src;
    }

    private static boolean exists(Path file) {
        return Files.exists(file, NOFOLLOW_LINKS);
    }

    private static void copyVerified(Path src, Path dst, String sha, int limit) throws Exception {
        if (!exists(dst)) {
            Path tmp = Files.createTempFile(dst.getParent(), ".copy-", ".tmp");
            try {
                Files.copy(src, tmp, NOFOLLOW_LINKS, StandardCopyOption.REPLACE_EXISTING);
                require(digest(tmp, limit).equals(sha), "CACHE_CHANGED");
                Files.move(tmp, dst, StandardCopyOption.ATOMIC_MOVE);
            } finally { Files.deleteIfExists(tmp); }
        }
        require(digest(dst, limit).equals(sha), "CACHE_CHANGED");
    }

    private static Path figure(Path png, String original) throws Exception {
        Path dir = Path.of(png + ".vinyl-v1");
        if (!exists(dir)) return null;
        Path result = null;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory(dir), "*.png")) {
            for (Path p : files) {
                require(result == null, "AMBIGUOUS_FIGURE");
                String sha = digest(p, 4194304);
                require(p.getFileName().toString().equals("figure-" + original + "-" + sha + ".png"),
                        "FIGURE_CHANGED");
                try (RandomAccessFile img = new RandomAccessFile(p.toFile(), "r")) {
                    require(img.length() >= 45 && img.readLong() == 0x89504e470d0a1a0aL
                            && img.readLong() == 0x0000000d49484452L && img.readInt() == 1024
                            && img.readInt() == 1024, "INVALID_FIGURE");
                    img.seek(img.length() - 12);
                    require(img.readInt() == 0 && img.readLong() == 0x49454e44ae426082L, "INVALID_FIGURE");
                }
                result = p;
            }
        }
        return result;
    }

    private Path restoreFigure(Path ws, int i, String original, Map<Path,String> changes, Generation run) throws Exception {
        Path entry = cache.resolve(run.keyFor(VINYL, original));
        Path png = ws.resolve("input/" + i + ".png");
        Path ref = figure(png, original);
        Path lookup = entry;
        if ("models".equals(run.mode) && ref == null && !exists(entry))
            lookup = cache.resolve(key(account,VINYL,original));
        if (exists(lookup)) {
            String[] parts = text(lookup).split(" ");
            require(parts.length == 3 && parts[1].matches("[1-8]") && parts[2].matches(HEX), "BAD_CACHE_ENTRY");
            if (ref == null) {
                Path old = source(parts[0]).resolve("input/" + parts[1] + ".png");
                require(digest(old, 4194304).equals(original), "INPUT_CHANGED");
                Path saved = figure(old, original);
                require(saved != null, "CHECK_PAID_RECEIPT");
                ref = directory(Path.of(png + ".vinyl-v1")).resolve(saved.getFileName());
                copyVerified(saved, ref, parts[2], 4194304);
            }
            require(digest(ref, 4194304).equals(parts[2]), "FIGURE_CHANGED");
        }
        if (ref != null && !exists(entry)) {
            changes.put(entry, ws.getFileName() + " " + i + " " + digest(ref, 4194304));
        }
        require(ref != null || !"models".equals(run.mode), "FIGURE_REQUIRED");
        return ref;
    }

    private final class Batch {
        final JSONArray indices = new JSONArray(), images = new JSONArray(), requests = new JSONArray();
        void add(int i, Path path, String request) throws Exception {
            if (indices.length() < 4) {
                indices.put(i);
                requests.put(request);
                images.put(path.toString());
            }
        }
        JSONObject plan(JSONObject out, String stage) throws Exception {
            return out.put("stage", stage).put("indices", indices).put("request_ids", requests).put("images_json", images.toString().replace("\\/","/"));
        }
    }

    // The native tool and the standalone skill share the exact same cache, checks and lock.
    public static synchronized JSONObject reconcile(Path root, Path ws, String owner, String[] accepted,
            java.util.concurrent.Callable<String> identity) throws Exception {
        require(owner.equals(identity.call()), "ACCOUNT_CHANGED");
        ClawJobs jobs = new ClawJobs(root, owner);
        try (FileChannel channel = FileChannel.open(jobs.cache.resolve(".lock"), CREATE, WRITE, NOFOLLOW_LINKS);
                var lock = channel.lock()) {
            return jobs.plan(ws, accepted, identity);
        }
    }

    public static String requestId(String owner, boolean model, String sha) throws Exception {
        return "taku-claw-" + key(owner, model ? RODIN : VINYL, sha);
    }

    public static Path checkedFigure(Path png, String sha) throws Exception {
        require(digest(png, 4194304).equals(sha), "IMAGE_CHANGED");
        return figure(png, sha);
    }

    public static String checkedText(Path path) throws Exception { return text(path); }

    // Status queries must never restore files, alter caches or treat a stale progress frame as
    // proof that the assets are complete. A broker restart loses the live worker, not its data.
    public static JSONObject inspect(Path ws, Generation run, String manifest) throws Exception {
        String[] rows = manifest.split("\n");
        require(rows.length >= 1 && rows.length <= 8,"BAD_COUNT");
        int figures = 0, submitted = 0, models = 0;
        StringBuilder tasks = new StringBuilder();
        Path cache = ws.getParent().resolve(".claw-models-v2").resolve(run.owner);
        for (int i=1;i<=rows.length;i++) {
            Path png = ws.resolve("input/" + i + ".png");
            String sha = digest(png,4194304);
            require(rows[i-1].equals(i + "\t" + sha), "IMAGE_CHANGED");
            Path figure = figure(png,sha);
            if (figure == null) continue;
            figures++;
            Path receipt = ws.resolve("vinyl-" + i + ".tsv");
            if (!exists(receipt)) continue;
            String[] row = text(receipt).split("\t");
            String output = digest(figure,4194304);
            require(row.length == 2 && row[0].equals(output) && row[1].matches(TASK), "RECEIPT_CONFLICT");
            tasks.append(i).append('\t').append(row[1]).append('\n');
            submitted++;
            Path entry = cache.resolve(run.keyFor(RODIN,output));
            Path glb = model(ws.resolve("models/" + row[1]));
            if (glb == null || !exists(entry)) continue;
            String[] proof = text(entry).split(" ");
            if (proof.length == 1) continue;
            require(proof.length == 3 && proof[0].equals(row[1]) && proof[2].equals(digest(glb,50331648)),
                    "MODEL_CHANGED");
            models++;
        }
        Path map = ws.resolve("tasks.tsv");
        boolean done = models == rows.length && exists(map) && text(map).equals(tasks.toString().trim());
        return new JSONObject().put("stage",done ? "finish" : "paused").put("count",rows.length)
                .put("figures",figures).put("submitted",submitted).put("models",models);
    }

    JSONObject plan(Path ws, String[] pairs) throws Exception {
        return plan(ws, pairs, ClawIdentity::current);
    }

    private JSONObject plan(Path ws, String[] pairs, java.util.concurrent.Callable<String> identity) throws Exception {
        verifyWorkspace(ws);
        String manifest = text(ws.resolve("input.tsv"));
        Generation run = generation(ws,account,manifest);
        String[] rows = manifest.split("\n");
        require(rows.length > 0 && rows.length <= 8, "BAD_COUNT");
        Map<Integer,String> accepted = new HashMap<>();
        for (String pair : pairs) {
            require(pair.matches("[1-8]:" + TASK), "BAD_RECEIPT_MAP");
            int i = pair.charAt(0) - '0';
            require(i <= rows.length && accepted.put(i, pair.substring(2)) == null, "BAD_RECEIPT_MAP");
        }

        Batch vinyl = new Batch(), rodin = new Batch();
        JSONArray downloads = new JSONArray();
        LinkedHashMap<Path,String> changes = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        StringBuilder tasks = new StringBuilder();
        int figures = 0, models = 0, restored = 0;
        for (int i = 1; i <= rows.length; i++) {
            Path png = ws.resolve("input/" + i + ".png");
            String sha = digest(png, 4194304);
            require(rows[i-1].equals(i + "\t" + sha) && seen.add(sha), "IMAGE_CHANGED");
            Path receipt = ws.resolve("vinyl-" + i + ".tsv");
            Path ref = restoreFigure(ws, i, sha, changes, run);
            String id = accepted.get(i);
            if (ref == null) {
                require(id == null && !exists(receipt), "MISSING_FIGURE");
                vinyl.add(i, png, run.requestId(false,sha));
                continue;
            }
            figures++;
            String output = digest(ref, 4194304);
            require(seen.add(output), "DUPLICATE_FIGURE");
            if (exists(receipt)) {
                String[] row = text(receipt).split("\t");
                require(row.length == 2 && row[0].equals(output) && row[1].matches(TASK)
                        && (id == null || row[1].equals(id)), "RECEIPT_CONFLICT");
                id = row[1];
            }
            Path entry = cache.resolve(run.keyFor(RODIN, output));
            String expected = null;
            String previous = null;
            if (exists(entry)) {
                String[] row = text(entry).split(" ");
                require((row.length == 1 || row.length == 3) && row[0].matches(TASK)
                        && (id == null || id.equals(row[0])), "RECEIPT_CONFLICT");
                id = row[0];
                if (row.length == 3) {
                    require(row[2].matches(HEX), "BAD_CACHE_ENTRY");
                    require(row[1].matches("claw[.][a-zA-Z0-9]{8}"), "BAD_CACHE_ENTRY");
                    previous = row[1];
                    expected = row[2];
                }
            }
            if (id == null) {
                rodin.add(i, ref, run.requestId(true,output));
                continue;
            }
            require(seen.add(id), "DUPLICATE_TASK");
            Path reverse = cache.resolve("task-" + hash(id.getBytes(UTF_8)));
            String binding = "reuse".equals(run.mode) ? output : output + " " + run.jobId;
            if (exists(reverse)) {
                String saved = text(reverse);
                require(saved.equals(binding) || ("reuse".equals(run.mode) && exists(entry)
                        && saved.matches(output + " " + HEX)), "RECEIPT_CONFLICT");
            } else changes.put(reverse, binding);
            if (!exists(receipt)) changes.put(receipt, output + "\t" + id);
            tasks.append(i).append('\t').append(id).append('\n');
            Path dest = ws.resolve("models/" + id);
            Path glb = model(dest);
            if (expected != null && glb == null && exists(root.resolve(previous))) {
                Path old = model(source(previous).resolve("models/" + id));
                if (old != null) {
                    glb = directory(dest).resolve("model.glb");
                    copyVerified(old, glb, expected, 50331648);
                    restored++;
                }
            }
            if (glb == null) {
                if (!exists(entry)) changes.put(entry, id);
                downloads.put(new JSONObject().put("index", i).put("task_uuid", id).put("save_dir", dest.toString()));
            } else {
                String actual = digest(glb, 50331648);
                require((expected == null || actual.equals(expected)) && seen.add(actual), "MODEL_CHANGED");
                if (expected == null || !previous.equals(ws.getFileName().toString())) {
                    changes.put(entry, id + " " + ws.getFileName() + " " + actual);
                }
                // A first-ever request may itself be a remake. Seed ordinary reuse for these
                // completed pairs only if no older selection owns the corresponding key.
                if (!"reuse".equals(run.mode)) {
                    Path savedFigure = cache.resolve(key(account,VINYL,sha));
                    Path savedModel = cache.resolve(key(account,RODIN,output));
                    if (!exists(savedFigure)) changes.put(savedFigure, ws.getFileName() + " " + i + " " + output);
                    if (!exists(savedModel)) changes.put(savedModel, id + " " + ws.getFileName() + " " + actual);
                }
                models++;
            }
        }
        Path map = ws.resolve("tasks.tsv");
        String stage = vinyl.indices.length() > 0 ? "vinyl_batch"
                : rodin.indices.length() > 0 ? "rodin_batch" : downloads.length() > 0 ? "download" : "finish";
        boolean bound = stage.equals("download") || stage.equals("finish");
        if (exists(map)) require(bound && text(map).equals(tasks.toString().trim()), "RECEIPT_CONFLICT");
        else if (bound) changes.put(map, tasks.toString().trim());
        require(account.equals(identity.call()), "ACCOUNT_CHANGED");
        require(run.jobId.equals(generation(ws,account,text(ws.resolve("input.tsv"))).jobId), "BAD_GENERATION");
        for (Map.Entry<Path,String> e : changes.entrySet()) save(e.getKey(), e.getValue());
        JSONObject out = new JSONObject().put("workspace", ws.toString()).put("count", rows.length)
                .put("mode", run.mode).put("jobId",run.jobId)
                .put("figures", figures).put("models", models).put("restored", restored);
        if (stage.equals("vinyl_batch")) return vinyl.plan(out, stage);
        if (stage.equals("rodin_batch")) return rodin.plan(out, stage);
        return out.put("stage", stage).put("items", downloads);
    }

    public static void main(String[] args) {
        try {
            require(args.length >= 2, "USAGE");
            String op = args[0], account = ClawIdentity.current();
            ClawJobs jobs = new ClawJobs(ROOT, account);
            try (FileChannel channel = FileChannel.open(jobs.cache.resolve(".lock"), CREATE, WRITE, NOFOLLOW_LINKS);
                 var lock = channel.lock()) {
                Path ws = Path.of(args[1]);
                if (op.equals("start") && (args.length == 2 || args.length == 3)) {
                    System.out.println(jobs.workspace(ws, args.length == 3 ? args[2] : "reuse"));
                    return;
                }
                if (op.equals("fork") && args.length == 3) {
                    System.out.println(fork(ROOT,ws,account,args[2]));
                    return;
                }
                if (op.equals("init") && args.length == 2) {
                    require(ROOT.equals(ws.getParent()) && ws.getFileName().toString().matches("claw[.][a-zA-Z0-9]{8}")
                            && ws.equals(ws.toRealPath()), "INVALID_WORKSPACE");
                    Files.write(ws.resolve("owner"), (account + "\n").getBytes(UTF_8), CREATE_NEW, NOFOLLOW_LINKS);
                    return;
                }
                if (op.equals("verify") && args.length == 2) {
                    jobs.verifyWorkspace(ws);
                    return;
                }
                require((op.equals("vinyl-plan") && args.length == 2)
                        || (op.equals("vinyl-record") && args.length > 2), "BAD_ACTION");
                JSONObject result = jobs.plan(ws, Arrays.copyOfRange(args, 2, args.length));
                System.out.println(result.toString().replace("\\/", "/"));
            }
        } catch (Exception e) {
            String msg = e.getMessage();
            System.err.println(msg != null && msg.matches("[A-Z_]{2,60}") ? msg : "CLAW_STATE_UNAVAILABLE");
            System.exit(1);
        }
    }
}
