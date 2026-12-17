package org.agentos.webpreview;

import java.awt.image.BufferedImage;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.zip.CRC32;
import javax.imageio.ImageIO;

// Exercise actual storage with an isolated temporary directory and optional locally supplied assets.
public final class ClawAssetsTest {
    private static final String KEY = ClawAssets.MANIFEST;
    private static final byte[] PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");

    private static void check(boolean ok) { if (!ok) throw new AssertionError("Unexpected result"); }
    private interface Action { void run() throws Exception; }

    private static void rejects(String expected, Action action) throws Exception {
        try {
            action.run();
            throw new AssertionError("Expected " + expected);
        } catch (IOException error) {
            if (!expected.equals(error.getMessage())) throw error;
        }
    }

    private static byte[] model(String extra) { return model(extra, PNG, 1); }

    private static byte[] model(String extra, byte[] lastMap, int width) {
        int bytes = 240 + lastMap.length;
        // A minimal, single primitive synthetic GLB with three embedded PNGs.
        String metadata = """
            {"asset":{"version":"2.0"},"nodes":[{"mesh":0}],"buffers":[{"byteLength":%d%s}],
             "meshes":[{"primitives":[{"material":0,"indices":3,"attributes":{"POSITION":0,"NORMAL":1,"TEXCOORD_0":2}}]}],
             "textures":[{"source":0},{"source":1},{"source":2}],
             "materials":[{"normalTexture":{"index":0},"pbrMetallicRoughness":{"baseColorTexture":{"index":1},"metallicRoughnessTexture":{"index":2}}}],
             "images":[{"bufferView":4,"mimeType":"image/png"},{"bufferView":5,"mimeType":"image/png"},{"bufferView":6,"mimeType":"image/png"}],
             "accessors":[{"bufferView":0,"componentType":5126,"type":"VEC3","count":3},
              {"bufferView":1,"componentType":5126,"type":"VEC3","count":3},
              {"bufferView":2,"componentType":5126,"type":"VEC2","count":3},
              {"bufferView":3,"componentType":5123,"type":"SCALAR","count":3}],
             "bufferViews":[{"buffer":0,"byteLength":36},{"buffer":0,"byteLength":36,"byteOffset":36},
              {"buffer":0,"byteLength":24,"byteOffset":72},{"buffer":0,"byteLength":6,"byteOffset":96},
              {"buffer":0,"byteLength":68,"byteOffset":104},{"buffer":0,"byteLength":68,"byteOffset":172},
              {"buffer":0,"byteLength":%d,"byteOffset":240}]}
            """.formatted(bytes, extra, lastMap.length);
        while (metadata.length() % 4 != 0) metadata += " ";
        int total = metadata.length() + 28 + bytes;
        ByteBuffer data = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN);
        data.putInt(0x46546c67).putInt(2).putInt(total).putInt(metadata.length()).putInt(0x4e4f534a);
        data.put(metadata.getBytes(StandardCharsets.UTF_8)).putInt(bytes).putInt(0x004e4942);
        int start = data.position();
        data.putFloat(start + 12, width).putFloat(start + 28, 1);
        for (int i = 0; i < 3; i++) data.putFloat(start + 44 + 12 * i, 1);
        data.position(start + 96).putShort((short)0).putShort((short)1).putShort((short)2);
        data.position(start + 104).put(PNG).put(PNG).put(lastMap);
        return data.array();
    }

    private static void handoffFixtures(Path assets) throws IOException {
        Files.createDirectory(assets);
        // Place a private ancillary chunk before IEND to exercise the >5 MiB compact path
        // with a real, tiny PNG. Eight distinct meshes preserve order through compaction.
        int padding = 5 << 20;
        ByteBuffer texture = ByteBuffer.allocate(PNG.length + padding + 12);
        int end = PNG.length - 12;
        texture.put(PNG, 0, end).putInt(padding).putInt(0x746b4161); // tkAa
        CRC32 crc = new CRC32();
        crc.update(texture.array(), end + 4, 4 + padding);
        texture.position(end + 8 + padding).putInt((int)crc.getValue()).put(PNG, end, 12);
        BufferedImage image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB);
        BufferedImage figure = new BufferedImage(1024, 1024, BufferedImage.TYPE_INT_RGB);
        for (int i = 1; i <= 8; i++) {
            image.setRGB(0, 0, i);
            ImageIO.write(image, "png", assets.resolve(i + "-input.png").toFile());
            figure.setRGB(0, 0, i << 8);
            ImageIO.write(figure, "png", assets.resolve(i + "-figure.png").toFile());
            Files.write(assets.resolve(i + "-model.glb"), model("", texture.array(), i));
        }
    }

    private static String hash(Path file) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        try (var out = new DigestOutputStream(OutputStream.nullOutputStream(), sha)) { Files.copy(file, out); }
        return HexFormat.of().formatHex(sha.digest());
    }

    private static String canonical(Map<String, byte[]> source, Map<String, Path> blobs) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        TreeSet<String> all = new TreeSet<>(source.keySet());
        all.addAll(blobs.keySet());
        try (var out = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), sha))) {
            for (String name : all) {
                out.writeShort(name.length());
                out.writeBytes(name);
                if (source.containsKey(name)) {
                    out.writeInt(source.get(name).length);
                    out.write(source.get(name));
                } else {
                    Path file = blobs.get(name);
                    out.writeInt((int)Files.size(file));
                    Files.copy(file, out);
                }
            }
        }
        return HexFormat.of().formatHex(sha.digest());
    }

    private static Map<String, byte[]> source(Map<String, Path> staged, String page) throws Exception {
        StringBuilder text = new StringBuilder("{\"version\":1,\"items\":[");
        for (int i = 1; i <= staged.size() / 2; i++) {
            if (i > 1) text.append(',');
            text.append("{\"id\":").append(i).append(",\"png\":\"").append(hash(staged.get("claw/" + i + ".png")))
                    .append("\",\"glb\":\"").append(hash(staged.get("claw/" + i + ".glb"))).append("\"}");
        }
        text.append("]}");
        return Map.of("index.html", page.getBytes(StandardCharsets.UTF_8), KEY, text.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, Path> copies(Path dir, Map<String, Path> files) throws Exception {
        Map<String, Path> result = new HashMap<>();
        for (var entry : files.entrySet()) {
            Path tmp = Files.createTempFile(dir, "snapshot", ".part");
            Files.copy(entry.getValue(), tmp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            result.put(entry.getKey(), tmp);
        }
        return result;
    }

    static String saveToy(Path dir, ProjectStore store, String project) throws Exception {
        var pair = Map.of("claw/1.png", Files.write(dir.resolve("test.png"), PNG),
                "claw/1.glb", Files.write(dir.resolve("test.glb"), model("")));
        return store.save(project, "", source(pair, "toy"), pair);
    }

    private static void exercise(Path dir, ProjectStore store) throws Exception {
        check(ClawAssets.limit("claw/1.png") == 4 << 20 && ClawAssets.limit("claw/8.glb") == 15 << 20);
        for (String path : List.of("../1.glb", "1.glb", "claw/9.glb", "claw//1.png", "claw/2.GLB", "Claw/1.png",
                "claw/1.glb?x", "claw/2.webp", "claw/1.glb/../1.glb")) check(ClawAssets.limit(path) == 0);
        Path png = Files.write(dir.resolve("orig"), PNG), glb = Files.write(dir.resolve("model"), model(""));
        Map<String, Path> staged = Map.of("claw/1.png", png, "claw/1.glb", glb);
        Map<String, byte[]> first = source(staged,"first");
        String manifest = new String(first.get(KEY), StandardCharsets.UTF_8);
        for (String invalid : List.of(manifest.replace("\"id\":1", "\"id\":2"), manifest.replace(hash(glb),hash(png)),
                manifest.replace("\"id\":1", "\"id\":1,\"extra\":1"), manifest+"{}", "{}", ""))
            rejects("BAD_CLAW_MANIFEST", () -> ClawAssets.parse(invalid.getBytes(StandardCharsets.UTF_8)));
        rejects("CLAW_ASSET_MISMATCH", () -> store.save("demo", "", first));
        rejects("BAD_CLAW_MANIFEST", () -> store.save("demo", "", Map.of("index.html", PNG), staged));
        rejects("CLAW_HASH_MISMATCH", () -> store.save("demo", "", first, Map.of("claw/1.png", glb,"claw/1.glb",png)));
        for (String uri : List.of(",\"uri\":\"file:///forbidden\"", ",\"uri\":\"https://external.invalid\"",
                ",\"u\\u0072i\":\"data:payload\"")) {
            Files.write(glb, model(uri));
            rejects("UNSUPPORTED_GLB", () -> store.save("demo", "", source(staged, "changed"), staged));
        }
        Files.write(glb, Arrays.copyOf(model(""), 36));
        rejects("UNSUPPORTED_GLB", () -> store.save("demo", "", source(staged, "changed"), staged));
        byte[] invalidIndex = model("");
        invalidIndex[invalidIndex.length - 308 + 96] = 3;
        Files.write(glb, invalidIndex);
        rejects("UNSUPPORTED_GLB", () -> store.save("demo", "", source(staged, "changed"), staged));
        byte[] giantTexture = model("");
        giantTexture[giantTexture.length - 68 + 16] = 127;
        Files.write(glb, giantTexture);
        rejects("UNSUPPORTED_GLB", () -> store.save("demo", "", source(staged, "changed"), staged));
        Files.write(glb, model(""));
        Files.write(png, new byte[80]);
        rejects("INVALID_PNG", () -> store.save("demo", "", source(staged, "changed"), staged));
        Files.write(png, PNG);
        try (var file = new RandomAccessFile(glb.toFile(), "rw")) { file.setLength((15 << 20) + 1); }
        rejects("ASSET_LIMIT", () -> store.save("demo", "", source(staged, "changed"), staged));
        Files.write(glb, model(""));
        check(store.current("demo").isEmpty());
        ProjectUpload invalid = new ProjectUpload(0,"demo","",0);
        rejects("INVALID_CHUNK", () -> invalid.append(dir,"claw/9.glb",0,PNG));
        rejects("INVALID_OFFSET", () -> invalid.append(dir,"claw/1.glb",1,PNG));
        rejects("ASSET_LIMIT", () -> invalid.append(dir,"claw/1.png",0,new byte[ProjectUpload.CHUNK+1]));
        invalid.blobBytes = ClawAssets.BATCH_BYTES;
        rejects("ASSET_LIMIT", () -> invalid.append(dir,"claw/1.png",0,PNG));
        invalid.discard();
        check(invalid.blobs.values().stream().noneMatch(Files::exists));
        String a = store.save("demo","", first, copies(dir,staged));
        check(canonical(first,staged).equals(a));
        var snap = store.open("demo", a);
        rejects("INVALID_CHUNK", () -> snap.read("claw/2.glb", 0));
        rejects("INVALID_CHUNK", () -> snap.read("../other", 0));
        rejects("INVALID_CHUNK", () -> snap.read("claw/1.glb", Integer.MAX_VALUE));
        rejects("INVALID_CHUNK", () -> snap.read("index.html", -1));
        var second = source(staged, "second");
        String b = store.save("demo",a,second,copies(dir,staged));
        check(!a.equals(b) && store.open("demo",b).blobs().size() == 2);
        try (var entries = Files.list(dir.resolve("projects/demo/blobs"))) {
            check(entries.count() == 2);
        }
        rejects("UNKNOWN_REVISION", () -> store.open("other",a));
        rejects("REVISION_CONFLICT", () -> store.save("demo",a,first,staged));
        store.restore("demo",b,a);
        Path quota = dir.resolve("projects/demo/blobs/" + "0".repeat(64));
        try (var file = new RandomAccessFile(quota.toFile(), "rw")) { file.setLength(ClawAssets.PROJECT_BYTES); }
        Files.write(glb, model(",\"name\":\"new\""));
        rejects("ASSET_PROJECT_LIMIT", () -> store.save("demo",a,source(staged,"changed"),staged));
        check(store.current("demo").equals(a));
        Files.delete(quota);
        String c = store.save("demo",a,source(staged,"changed"),copies(dir,staged));
        check(!c.equals(a) && !c.equals(b));
        Path bad = store.open("demo",a).blobs().get("claw/1.glb");
        Files.write(bad, new byte[]{1});
        rejects("CLAW_HASH_MISMATCH", () -> store.open("demo",a));
        rejects("CLAW_HASH_MISMATCH", () -> store.restore("demo",c,b));
        check(store.current("demo").equals(c) && store.open("demo",c).blobs().size() == 2);
        System.out.println("Passed manifest, names, profile, digest, corruption, isolation, quotas, dedup, edit and restore.");
    }

    public static void main(String[] args) throws Exception {
        if (args[0].equals("--fixtures")) {
            handoffFixtures(Path.of(args[1]));
            return;
        }
        Path dir = Files.createDirectories(Path.of(args[0]));
        ProjectStore store = new ProjectStore(dir.resolve("projects").toFile());
        exercise(dir, store);
        if (args.length == 1) return;
        Map<String, Path> samples = new HashMap<>();
        long bytes = 0;
        for (int i = 1; i <= 8; i++) {
            samples.put("claw/" + i + ".png", Path.of(args[1], i + "-input.png"));
            samples.put("claw/" + i + ".glb", Path.of(args[2], i + ".glb"));
        }
        for (Path file : samples.values()) bytes += Files.size(file);
        var first = source(samples, "fixture");
        ProjectUpload staged = new ProjectUpload(1000, "local", "", 0);
        for (var entry : samples.entrySet()) {
            int offset = 0;
            try (var input = Files.newInputStream(entry.getValue())) {
                while (true) {
                    byte[] part = input.readNBytes(ProjectUpload.CHUNK);
                    if (part.length == 0) break;
                    staged.append(dir, entry.getKey(), offset, part);
                    offset += part.length;
                }
            }
        }
        String version = store.save("local", "", first, staged.blobs);
        staged.discard();
        check(version.equals(canonical(first, samples)));
        ProjectStore.Snapshot snap = store.open("local", version);
        check(snap.blobs().size() == 16);
        int reads = 0;
        for (String name : snap.paths()) {
            MessageDigest roundtrip = MessageDigest.getInstance("SHA-256");
            int offset = 0;
            while (true) {
                ProjectStore.Chunk part = snap.read(name, offset);
                reads++;
                check(part.bytes().length <= ProjectUpload.CHUNK);
                roundtrip.update(part.bytes());
                offset += part.bytes().length;
                if (part.eof()) break;
            }
            String expected = samples.containsKey(name) ? hash(samples.get(name))
                    : HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(first.get(name)));
            check(HexFormat.of().formatHex(roundtrip.digest()).equals(expected));
        }
        System.out.println("Round trip verified " + reads + " chunks from immutable paths.");
        System.out.println("Passed 8 local pairs in a 32 MiB Java heap. Asset bytes=" + bytes + ", version=" + version);
    }
}
