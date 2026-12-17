package org.agentos.webpreview;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** A fixed, self-contained Rodin/ClawCompact profile. No paths or URLs are read from model data. */
final class ClawAssets {
    static final String MANIFEST = "claw/manifest.json";
    static final int BATCH_BYTES = 96 << 20;
    static final int PROJECT_BYTES = 256 << 20;
    static final int MAX_FILES = 16;

    static int limit(String path) {
        if (path == null) return 0;
        if (path.matches("claw/[1-8]\\.glb")) return 15 << 20;
        if (path.matches("claw/[1-8]\\.png")) return 4 << 20;
        return 0;
    }

    private static void require(boolean valid) throws IOException {
        if (!valid) throw new IOException("UNSUPPORTED_GLB");
    }

    static Map<String, String> parse(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length > 4096) throw new IOException("BAD_CLAW_MANIFEST");
        Map<String, String> hashes = new HashMap<>();
        HashSet<String> unique = new HashSet<>();
        try {
            String text = new String(bytes, StandardCharsets.UTF_8);
            // Android's JSONObject also accepts non-standard JSON. Allow only the wire schema.
            String clean = text.replaceAll("[\\t\\r\\n ]", "");
            String digest = "\"[0-9a-f]{64}\"";
            String item = "\\{\"id\":[1-8],\"png\":" + digest + ",\"glb\":" + digest + "\\}";
            if (!clean.matches("\\{\"version\":1,\"items\":\\[" + item + "(," + item + "){0,7}\\]\\}"))
                throw new IOException("BAD_CLAW_MANIFEST");
            JSONArray items = new JSONObject(text).getJSONArray("items");
            for (int i = 0; i < items.length(); i++) {
                JSONObject entry = items.getJSONObject(i);
                int id = entry.getInt("id");
                if (id != i + 1) throw new IOException("BAD_CLAW_MANIFEST");
                for (String ext : new String[]{"png", "glb"}) {
                    String hash = entry.getString(ext);
                    if (!ProjectStore.validRevision(hash) || !unique.add(hash)) throw new IOException("BAD_CLAW_MANIFEST");
                    hashes.put("claw/" + id + "." + ext, hash);
                }
            }
        } catch (JSONException failure) {
            throw new IOException("BAD_CLAW_MANIFEST", failure);
        }
        return hashes;
    }

    private static MessageDigest sha() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static String hex(MessageDigest digest) {
        StringBuilder value = new StringBuilder(64);
        for (byte b : digest.digest()) value.append(Integer.toHexString(256 | (b & 255)), 1, 3);
        return value.toString();
    }

    // Exactly the v1 revision format including every byte of each GLB and PNG. Only 64 KiB buffered.
    static String revision(Map<String, byte[]> source, Map<String, Path> blobs, Map<String, String> hashes,
                           boolean inspect) throws IOException {
        if (!blobs.keySet().equals(hashes.keySet())) throw new IOException("CLAW_ASSET_MISMATCH");
        MessageDigest revision = sha();
        TreeSet<String> names = new TreeSet<>(source.keySet());
        names.addAll(blobs.keySet());
        int available = BATCH_BYTES;
        byte[] chunk = new byte[65536];
        try (DataOutputStream out = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), revision))) {
            for (String name : names) {
                out.writeUTF(name);
                if (source.containsKey(name)) {
                    byte[] bytes = source.get(name);
                    out.writeInt(bytes.length);
                    out.write(bytes);
                    continue;
                }
                Path path = blobs.get(name);
                if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw new IOException("MISSING_CLAW_ASSET");
                long size = Files.size(path);
                if (size == 0 || size > limit(name) || size > available) throw new IOException("ASSET_LIMIT");
                available -= (int)size;
                out.writeInt((int)size);
                MessageDigest hash = sha();
                try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
                    int count;
                    while ((count = input.read(chunk)) != -1) {
                        out.write(chunk, 0, count);
                        hash.update(chunk, 0, count);
                    }
                }
                if (!hashes.get(name).equals(hex(hash))) throw new IOException("CLAW_HASH_MISMATCH");
                if (inspect) validate(name, path, (int)size);
            }
        }
        return hex(revision);
    }

    private static void validate(String name, Path path, int size) throws IOException {
        try (DataInputStream input = new DataInputStream(new BufferedInputStream(Files.newInputStream(path, NOFOLLOW_LINKS), 65536))) {
            if (name.endsWith(".png")) {
                if (size < 45 || input.readLong() != 0x89504e470d0a1a0aL || input.readLong() != 0x0000000d49484452L)
                    throw new IOException("INVALID_PNG");
                int w = input.readInt(), h = input.readInt();
                if (w < 1 || h < 1 || w > 4096 || h > 4096) throw new IOException("INVALID_PNG");
                input.skipNBytes(size - 32);
                if (input.readLong() != 0x49454e44ae426082L) throw new IOException("INVALID_PNG");
                return;
            }
            require(size >= 32 && size % 4 == 0);
            ByteBuffer header = ByteBuffer.wrap(input.readNBytes(20)).order(ByteOrder.LITTLE_ENDIAN);
            require(header.getInt() == 0x46546c67 && header.getInt() == 2 && header.getInt() == size);
            int json = header.getInt();
            require(json > 0 && json <= 65536 && json < size - 28 && json % 4 == 0 && header.getInt() == 0x4e4f534a);
            String text = new String(input.readNBytes(json), StandardCharsets.UTF_8);
            require(!text.contains("\\u") && !text.contains("\"uri\"") && !text.contains("\"extensions\"")
                    && !text.contains("\"sparse\""));
            int bin = size - json - 28;
            require(Integer.reverseBytes(input.readInt()) == bin && input.readInt() == 0x42494e00);
            JSONObject doc = new JSONObject(text);
            validateProfile(doc, bin);
            validateBinary(input, doc);
        } catch (JSONException | StackOverflowError invalid) {
            throw new IOException("UNSUPPORTED_GLB", invalid);
        }
    }

    private static void validateBinary(DataInputStream input, JSONObject doc) throws IOException, JSONException {
        JSONArray views = doc.getJSONArray("bufferViews"), accessors = doc.getJSONArray("accessors");
        long pixels = 0;
        for (int i = 0; i < views.length(); i++) {
            int n = views.getJSONObject(i).getInt("byteLength");
            if (i >= accessors.length()) {
                String mime = doc.getJSONArray("images").getJSONObject(i - accessors.length()).getString("mimeType");
                int prefix = Math.min(n, 65536);
                pixels += texturePixels(input.readNBytes(prefix), mime);
                require(pixels <= 8L * 1024 * 1024);
                input.skipNBytes(n - prefix);
            } else if (i % 4 == 3) {
                int vertices = accessors.getJSONObject(i - 3).getInt("count");
                int width = accessors.getJSONObject(i).getInt("componentType") == 5123 ? 2 : 4;
                // Never pass invalid indices to WebGL. Read in blocks to bound verifier memory.
                byte[] chunk = new byte[65536];
                ByteBuffer values = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN);
                for (int offset = 0; offset < n; offset += chunk.length) {
                    int length = Math.min(n - offset, chunk.length);
                    input.readFully(chunk, 0, length);
                    for (int pos = 0; pos < length; pos += width) {
                        int vertex = width == 2 ? values.getShort(pos) & 0xffff : values.getInt(pos);
                        require(vertex >= 0 && vertex < vertices);
                    }
                }
            } else {
                input.skipNBytes(n);
            }
            input.skipNBytes((-n) & 3);
        }
        require(input.read() == -1);
    }

    private static long texturePixels(byte[] bytes, String mime) throws IOException {
        ByteBuffer data = ByteBuffer.wrap(bytes);
        int w = 0, h = 0;
        require(bytes.length >= 24);
        if ("image/png".equals(mime)) {
            require(data.getLong() == 0x89504e470d0a1a0aL && data.getLong() == 0x0000000d49484452L);
            w = data.getInt();
            h = data.getInt();
        } else {
            require(data.getShort() == (short)0xffd8);
            // Android's JPEG encoder emits baseline DCT; progressive images are also supported.
            while (data.remaining() >= 9) {
                require((data.get() & 255) == 255);
                int marker = data.get() & 255;
                int length = data.getShort() & 65535;
                require(length >= 2 && length - 2 <= data.remaining());
                if (marker == 0xc0 || marker == 0xc2) {
                    require(length >= 8 && data.get() == 8);
                    h = data.getShort() & 65535;
                    w = data.getShort() & 65535;
                    break;
                }
                ((java.nio.Buffer)data).position(data.position() + length - 2);
            }
        }
        require(w > 0 && h > 0 && w <= 4096 && h <= 4096);
        return (long)w * h;
    }

    private static void validateProfile(JSONObject doc, int bytes) throws JSONException, IOException {
        require("2.0".equals(doc.getJSONObject("asset").getString("version"))
                && !doc.has("animations") && !doc.has("skins") && doc.getJSONArray("nodes").length() == 1
                && doc.getJSONArray("nodes").getJSONObject(0).getInt("mesh") == 0
                && doc.getJSONArray("buffers").length() == 1 && !doc.getJSONArray("buffers").getJSONObject(0).has("uri")
                && doc.getJSONArray("buffers").getJSONObject(0).getInt("byteLength") == bytes);
        for (String name : new String[]{"extensionsRequired", "extensionsUsed"}) {
            if (doc.has(name)) {
                JSONArray extensions = doc.getJSONArray(name);
                require(extensions.length() == 1 && "KHR_mesh_quantization".equals(extensions.getString(0)));
            }
        }
        JSONArray meshes = doc.getJSONArray("meshes"), images = doc.getJSONArray("images");
        JSONArray primitives = meshes.getJSONObject(0).getJSONArray("primitives");
        JSONArray views = doc.getJSONArray("bufferViews"), accessors = doc.getJSONArray("accessors");
        require(meshes.length() == 1 && primitives.length() > 0 && primitives.length() <= 32
                && accessors.length() == primitives.length() * 4 && views.length() == accessors.length() + 3
                && images.length() == 3 && doc.getJSONArray("textures").length() == 3
                && doc.getJSONArray("materials").length() == 1);
        JSONObject mat = doc.getJSONArray("materials").getJSONObject(0);
        JSONObject pbr = mat.getJSONObject("pbrMetallicRoughness");
        require(mat.getJSONObject("normalTexture").getInt("index") == 0
                && pbr.getJSONObject("baseColorTexture").getInt("index") == 1
                && pbr.getJSONObject("metallicRoughnessTexture").getInt("index") == 2);
        int offset = 0;
        for (int i = 0; i < views.length(); i++) {
            JSONObject view = views.getJSONObject(i);
            int length = view.getInt("byteLength");
            require(view.getInt("buffer") == 0 && view.optInt("byteOffset", 0) == offset
                    && length > 0 && length <= bytes - offset);
            offset = (offset + length + 3) & ~3;
        }
        require(offset == bytes);
        for (int i = 0; i < 3; i++) {
            JSONObject image = images.getJSONObject(i);
            String mime = image.getString("mimeType");
            require(!image.has("uri") && ("image/jpeg".equals(mime) || "image/png".equals(mime))
                    && image.getInt("bufferView") == accessors.length() + i
                    && doc.getJSONArray("textures").getJSONObject(i).getInt("source") == i);
        }
        String[] types = {"VEC3", "VEC3", "VEC2", "SCALAR"};
        int allowance = 2100000;
        for (int i = 0; i < primitives.length(); i++) {
            JSONObject primitive = primitives.getJSONObject(i), attr = primitive.getJSONObject("attributes");
            int base = i * 4;
            require(primitive.optInt("mode", 4) == 4 && primitive.getInt("material") == 0
                    && primitive.getInt("indices") == base + 3 && !primitive.has("targets")
                    && attr.getInt("POSITION") == base && attr.getInt("NORMAL") == base + 1
                    && attr.getInt("TEXCOORD_0") == base + 2);
            int vertices = accessors.getJSONObject(base).getInt("count");
            for (int j = 0; j < 4; j++) {
                JSONObject a = accessors.getJSONObject(base + j), v = views.getJSONObject(base + j);
                int type = a.getInt("componentType"), count = a.getInt("count");
                require(a.getInt("bufferView") == base + j && a.optInt("byteOffset", 0) == 0
                        && !a.has("sparse") && types[j].equals(a.getString("type")) && count > 0
                        && (j == 3 ? count <= allowance && count % 3 == 0 : count == vertices && count <= 650000));
                int stride = switch (j) {
                    case 0 -> type == 5126 ? 12 : 0;
                    case 1 -> type == 5126 ? 12 : type == 5120 && a.optBoolean("normalized") ? 4 : 0;
                    case 2 -> type == 5126 ? 8 : type == 5123 && a.optBoolean("normalized") ? 4 : 0;
                    default -> type == 5125 ? 4 : type == 5123 ? 2 : 0;
                };
                require(stride > 0 && v.optInt("byteStride", stride) == stride && v.getInt("byteLength") == count * stride);
                if (j == 3) allowance -= count;
            }
        }
    }
}
