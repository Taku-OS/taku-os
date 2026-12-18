package org.agentos.generated.figurine;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The opaque triangles of a model {@link FigurineInput#checkModel} accepted, for the launcher icon.
 * Validation already holds the scene to one untransformed node tree over tightly packed accessors
 * inside the buffer, so positions are read as they are. This fails only on what the icon needs
 * beyond that: normals, opaque materials, glTF's texture wraps, and textures and meshes within the
 * render's memory budget.
 */
final class GlbScene {
    // Hyper3D places the figure on a print base; the icon puts it on the template's dish instead.
    private static final Pattern DISH = Pattern.compile("^dish[_ ]?base", Pattern.CASE_INSENSITIVE);
    private static final int FLOAT = 5126;
    private final Path model;
    private final JSONObject doc;
    private final long offset;
    private ByteBuffer data;
    private final Map<Integer, Image> images = new HashMap<>();
    // 600k vertices take 18 MiB interleaved, 3M indices 12 MiB, 4M texels 16 MiB; a primitive's
    // projection costs a little more, so their number is bounded too.
    private int verticesLeft = 600_000, indicesLeft = 3_000_000, texelsLeft = 4 * 1024 * 1024;

    GlbScene(Path model, JSONObject doc, long offset) {
        this.model = model;
        this.doc = doc;
        this.offset = offset;
    }

    List<Mesh> load() throws IOException, JSONException {
        try (FileChannel file = FileChannel.open(model)) {
            data = file.map(FileChannel.MapMode.READ_ONLY, offset, item("buffers", 0).getLong("byteLength"))
                    .order(ByteOrder.LITTLE_ENDIAN);
        }
        List<Mesh> meshes = new ArrayList<>();
        for (int index : shownMeshes()) {
            JSONArray primitives = item("meshes", index).getJSONArray("primitives");
            for (int p = 0; p < primitives.length(); p++) {
                check(meshes.size() < 1024, "Too many primitives");
                meshes.add(readMesh(primitives.getJSONObject(p)));
            }
        }
        check(!meshes.isEmpty(), "The scene shows only a print base");
        return meshes;
    }

    private JSONObject item(String name, int index) throws JSONException {
        return doc.getJSONArray(name).getJSONObject(index);
    }

    /**
     * The meshes the scene's tree shows, each once. A node named as the print base is left out with
     * its subtree; a print base mesh under a node named otherwise is left out alone.
     */
    private Set<Integer> shownMeshes() throws JSONException {
        Set<Integer> shown = new LinkedHashSet<>();
        ArrayDeque<Integer> pending = new ArrayDeque<>();
        JSONArray roots = item("scenes", 0).getJSONArray("nodes");
        for (int i = 0; i < roots.length(); i++) pending.push(roots.getInt(i));
        while (!pending.isEmpty()) {
            JSONObject node = item("nodes", pending.pop());
            if (isPrintBase(node)) continue;
            if (node.has("mesh") && !isPrintBase(item("meshes", node.getInt("mesh")))) shown.add(node.getInt("mesh"));
            JSONArray children = node.optJSONArray("children");
            for (int i = 0; children != null && i < children.length(); i++) pending.push(children.getInt(i));
        }
        return shown;
    }

    private static boolean isPrintBase(JSONObject named) {
        return DISH.matcher(named.optString("name")).find();
    }

    private final class Accessor {
        final int start, count, type;

        /** A float vector of [lanes], or for [lanes] 0 the unsigned indices validation already checked. */
        Accessor(int index, int lanes) throws JSONException {
            JSONObject a = item("accessors", index);
            type = a.getInt("componentType");
            check(lanes == 0 || type == FLOAT && ("VEC" + lanes).equals(a.getString("type")), "Unsupported accessor");
            count = a.getInt("count");
            start = item("bufferViews", a.getInt("bufferView")).optInt("byteOffset") + a.optInt("byteOffset");
        }

        int index(int i) {
            return switch (type) {
                case 5121 -> data.get(start + i) & 255;
                case 5123 -> data.getShort(start + 2 * i) & 65535;
                default -> data.getInt(start + 4 * i);
            };
        }

        void read(float[] out, int offset, int lanes) {
            check(count == out.length / Mesh.STRIDE, "Mismatched attribute counts");
            for (int i = 0; i < count; i++) {
                for (int j = 0; j < lanes; j++) {
                    float value = data.getFloat(start + 4 * (i * lanes + j));
                    check(Float.isFinite(value), "Non-finite attribute");
                    out[i * Mesh.STRIDE + offset + j] = value;
                }
            }
        }
    }

    static final class Mesh {
        // Interleave position, normal and UV. Indices point directly at position offsets.
        static final int STRIDE = 8;
        final float[] vertices;
        final int[] indices;
        final boolean twoSided;
        final float[] base;
        final float roughness, metalness, normalScale;
        final Texture color, orm, normal;

        Mesh(float[] vertices, int[] indices, JSONObject material, JSONObject pbr,
                Texture color, Texture orm, Texture normal) throws JSONException {
            this.vertices = vertices;
            this.indices = indices;
            this.color = color;
            this.orm = orm;
            this.normal = normal;
            twoSided = material.optBoolean("doubleSided");
            base = baseColor(pbr);
            roughness = (float) pbr.optDouble("roughnessFactor", 1);
            metalness = (float) pbr.optDouble("metallicFactor", 1);
            normalScale = normal == null ? 1 : (float) material.getJSONObject("normalTexture").optDouble("scale", 1);
        }

        private static float[] baseColor(JSONObject pbr) throws JSONException {
            float[] color = {1, 1, 1, 1};
            JSONArray factor = pbr.optJSONArray("baseColorFactor");
            if (factor == null) return color;
            check(factor.length() == 4, "Invalid base color");
            for (int i = 0; i < 4; i++) {
                color[i] = (float) factor.getDouble(i);
                check(Float.isFinite(color[i]), "Non-finite base color");
            }
            return color;
        }
    }

    private Mesh readMesh(JSONObject p) throws JSONException {
        if (Thread.interrupted()) throw new CancellationException();
        JSONObject a = p.getJSONObject("attributes");
        Accessor positions = new Accessor(a.getInt("POSITION"), 3);
        Accessor indices = p.has("indices") ? new Accessor(p.getInt("indices"), 0) : null;
        int count = indices == null ? positions.count : indices.count;
        check(count <= indicesLeft && positions.count <= verticesLeft, "Oversized mesh");
        verticesLeft -= positions.count;
        indicesLeft -= count;
        float[] v = new float[positions.count * Mesh.STRIDE];
        positions.read(v, 0, 3);
        new Accessor(a.getInt("NORMAL"), 3).read(v, 3, 3);
        if (a.has("TEXCOORD_0")) new Accessor(a.getInt("TEXCOORD_0"), 2).read(v, 6, 2);
        for (int i = 0; i < v.length; i += Mesh.STRIDE) {
            check(v[i+3] != 0 || v[i+4] != 0 || v[i+5] != 0, "Invalid vertex normal");
        }
        int[] faces = new int[count];
        for (int i = 0; i < count; i++) faces[i] = (indices == null ? i : indices.index(i)) * Mesh.STRIDE;
        JSONObject material = p.has("material") ? item("materials", p.getInt("material")) : new JSONObject();
        check("OPAQUE".equals(material.optString("alphaMode", "OPAQUE")), "Unsupported transparent material");
        JSONObject pbr = material.optJSONObject("pbrMetallicRoughness");
        if (pbr == null) pbr = new JSONObject();
        Texture color = texture(pbr, "baseColorTexture"), orm = texture(pbr, "metallicRoughnessTexture");
        Texture normal = texture(material, "normalTexture");
        check(a.has("TEXCOORD_0") || color == null && orm == null && normal == null, "Missing texture coordinates");
        return new Mesh(v, faces, material, pbr, color, orm, normal);
    }

    /** The texture [key] names, wrapping along each axis as its sampler says. */
    private Texture texture(JSONObject source, String key) throws JSONException {
        if (Thread.interrupted()) throw new CancellationException();
        if (!source.has(key)) return null;
        JSONObject info = source.getJSONObject(key);
        check(info.optInt("texCoord") == 0, "Unsupported texture coordinates");
        JSONObject texture = item("textures", info.getInt("index"));
        JSONObject sampler = texture.has("sampler") ? item("samplers", texture.getInt("sampler")) : new JSONObject();
        return new Texture(image(texture.getInt("source")), Wrap.of(sampler, "wrapS"), Wrap.of(sampler, "wrapT"));
    }

    /** Decodes an image at most 1024 pixels on its longer edge, straight from the mapped buffer, once. */
    private Image image(int image) throws JSONException {
        if (images.containsKey(image)) return images.get(image);
        JSONObject view = item("bufferViews", item("images", image).getInt("bufferView"));
        int start = view.optInt("byteOffset"), size = view.getInt("byteLength");
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeStream(new FigurineInput.BufferInput(data.slice(start, size)), null, options);
        int w = options.outWidth, h = options.outHeight;
        check(w > 0 && h > 0, "Unreadable texture");
        options.inJustDecodeBounds = false;
        options.inSampleSize = 1;
        while (Math.max(w, h) > 1024 * options.inSampleSize) options.inSampleSize *= 2;
        int step = options.inSampleSize;
        texelsLeft -= ((w + step - 1) / step) * ((h + step - 1) / step);
        check(texelsLeft >= 0, "Too many texture pixels");
        Bitmap bitmap = BitmapFactory.decodeStream(new FigurineInput.BufferInput(data.slice(start, size)), null, options);
        check(bitmap != null, "Texture decode failed");
        try {
            Image decoded = new Image(bitmap);
            images.put(image, decoded);
            return decoded;
        } finally {
            bitmap.recycle();
        }
    }

    static final class Image {
        final int w, h;
        final int[] pixels;

        Image(Bitmap bitmap) {
            w = bitmap.getWidth();
            h = bitmap.getHeight();
            pixels = new int[w*h];
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h);
        }
    }

    /** An image as a material samples it: [s] wraps U across its width, [t] wraps V down its height. */
    static final class Texture {
        final Image image;
        final Wrap s, t;

        Texture(Image image, Wrap s, Wrap t) {
            this.image = image;
            this.s = s;
            this.t = t;
        }
    }

    /** glTF's sampler wrap modes, as the viewer's loader hands them to WebGL; any other value is refused. */
    enum Wrap {
        REPEAT(10497), CLAMP_TO_EDGE(33071), MIRRORED_REPEAT(33648);

        private final int code;

        Wrap(int code) {
            this.code = code;
        }

        static Wrap of(JSONObject sampler, String axis) {
            Object code = sampler.opt(axis);
            if (code == null) return REPEAT;
            for (Wrap wrap : values()) {
                if (Integer.valueOf(wrap.code).equals(code)) return wrap;
            }
            throw new IllegalArgumentException("Unsupported texture wrap " + code);
        }

        /** [u] moved by whole periods, or onto the edge it clamps to, so texel coordinates stay small. */
        double fold(double u) {
            return switch (this) {
                case REPEAT -> u - Math.floor(u);
                case CLAMP_TO_EDGE -> Math.max(0, Math.min(1, u));
                case MIRRORED_REPEAT -> u - 2 * Math.floor(u / 2);
            };
        }

        /** The texel WebGL reads for integer coordinate [i] along an axis of [size] texels. */
        int texel(int i, int size) {
            return switch (this) {
                case REPEAT -> Math.floorMod(i, size);
                case CLAMP_TO_EDGE -> Math.max(0, Math.min(size - 1, i));
                case MIRRORED_REPEAT -> {
                    int period = Math.floorMod(i, 2 * size);
                    yield period < size ? period : 2 * size - 1 - period;
                }
            };
        }
    }

    static void check(boolean ok, String reason) {
        if (!ok) throw new IllegalArgumentException(reason);
    }
}
