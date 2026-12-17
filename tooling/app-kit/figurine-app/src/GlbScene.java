package org.agentos.generated.figurine;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.opengl.Matrix;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Static, opaque geometry from the validated GLB's active scene. All positions are in world space. */
final class GlbScene {
    private static final Pattern DISH = Pattern.compile("^dish[_ ]?base", Pattern.CASE_INSENSITIVE);
    private final Path model;
    private final JSONObject doc;
    private final int offset;
    private ByteBuffer data;
    private final List<Mesh> meshes = new ArrayList<>();
    private final Set<Integer> visited = new HashSet<>();
    private final Map<Integer, Texture> textures = new HashMap<>();
    // Count expanded instances too. A small GLB can reference one large accessor many times.
    private int verticesLeft = 600_000, indicesLeft = 3_000_000, texelsLeft = 4 * 1024 * 1024;

    GlbScene(Path model, JSONObject doc, int offset) {
        this.model = model;
        this.doc = doc;
        this.offset = offset;
    }

    List<Mesh> load(int facing) throws IOException, JSONException {
        try (FileChannel file = FileChannel.open(model)) {
            data = file.map(FileChannel.MapMode.READ_ONLY, offset, item("buffers", 0).getInt("byteLength"))
                    .order(ByteOrder.LITTLE_ENDIAN);
        }
        float[] root = new float[16];
        Matrix.setRotateM(root, 0, 90f * facing, 0, 1, 0);
        visit(item("scenes", doc.optInt("scene")).getJSONArray("nodes"), root, 0);
        check(!meshes.isEmpty(), "Empty figurine scene");
        return meshes;
    }

    private JSONObject item(String name, int index) throws JSONException {
        return doc.getJSONArray(name).getJSONObject(index);
    }

    private void visit(JSONArray nodes, float[] parent, int depth) throws JSONException {
        check(depth <= 64, "Node hierarchy too deep");
        for (int i = 0; i < nodes.length(); i++) {
            if (Thread.interrupted()) throw new CancellationException();
            int index = nodes.getInt(i);
            check(visited.add(index), "Repeated scene node");
            JSONObject node = item("nodes", index);
            JSONObject mesh = node.has("mesh") ? item("meshes", node.getInt("mesh")) : null;
            if (DISH.matcher(node.optString("name", mesh == null ? "" : mesh.optString("name"))).find()) continue;
            check(!node.has("skin") && !node.has("extensions"), "Unsupported node transform");
            float[] world = new float[16];
            Matrix.multiplyMM(world, 0, parent, 0, transform(node), 0);
            if (mesh != null) {
                JSONArray primitives = mesh.getJSONArray("primitives");
                check(primitives.length() > 0, "Empty mesh");
                for (int j = 0; j < primitives.length(); j++) {
                    check(meshes.size() < 1024, "Too many primitives");
                    meshes.add(readMesh(primitives.getJSONObject(j), world));
                }
            }
            if (node.has("children")) visit(node.getJSONArray("children"), world, depth + 1);
        }
    }

    private static float[] vector(JSONObject obj, String key, float... defaults) throws JSONException {
        if (!obj.has(key)) return defaults;
        JSONArray a = obj.getJSONArray(key);
        check(a.length() == defaults.length, "Invalid vector length");
        for (int i = 0; i < defaults.length; i++) {
            defaults[i] = (float) a.getDouble(i);
            check(Float.isFinite(defaults[i]), "Non-finite vector");
        }
        return defaults;
    }

    private static float[] transform(JSONObject node) throws JSONException {
        if (node.has("matrix")) return vector(node, "matrix", new float[16]);
        float[] t = vector(node, "translation", 0, 0, 0);
        float[] s = vector(node, "scale", 1, 1, 1);
        float[] q = vector(node, "rotation", 0, 0, 0, 1);
        float x = q[0], y = q[1], z = q[2], w = q[3];
        float[] m = {
                1-2*(y*y+z*z), 2*(x*y+z*w), 2*(x*z-y*w), 0,
                2*(x*y-z*w), 1-2*(x*x+z*z), 2*(y*z+x*w), 0,
                2*(x*z+y*w), 2*(y*z-x*w), 1-2*(x*x+y*y), 0,
                t[0], t[1], t[2], 1
        };
        Matrix.scaleM(m, 0, s[0], s[1], s[2]);
        return m;
    }

    private JSONObject view(int index) throws JSONException {
        JSONObject view = item("bufferViews", index);
        int start = view.optInt("byteOffset"), size = view.getInt("byteLength");
        check(view.getInt("buffer") == 0 && start >= 0 && size > 0 && start <= data.limit() - size,
                "Invalid buffer view");
        return view;
    }

    private final class Accessor {
        final int start, count, stride, type;

        Accessor(int index, int lanes) throws JSONException {
            JSONObject a = item("accessors", index);
            JSONObject v = view(a.getInt("bufferView"));
            type = a.getInt("componentType");
            check(!a.has("sparse") && (lanes == 1 ? type == 5121 || type == 5123 || type == 5125 : type == 5126)
                    && (lanes == 1 ? "SCALAR" : "VEC" + lanes).equals(a.getString("type")), "Unsupported accessor");
            int width = type == 5121 ? 1 : type == 5123 ? 2 : 4 * lanes;
            count = a.getInt("count");
            stride = v.optInt("byteStride", width);
            int local = a.optInt("byteOffset");
            check(count > 0 && local >= 0 && stride >= width
                    && local + (count - 1L) * stride + width <= v.getInt("byteLength"), "Invalid accessor range");
            start = v.optInt("byteOffset") + local;
        }

        int index(int i) {
            int at = start + stride * i;
            return type == 5121 ? data.get(at) & 255 : type == 5123 ? data.getShort(at) & 65535 : data.getInt(at);
        }

        void read(float[] out, int offset, int lanes) {
            check(count == out.length / Mesh.STRIDE, "Mismatched attribute counts");
            for (int i = 0; i < count; i++) {
                for (int j = 0; j < lanes; j++) {
                    float value = data.getFloat(start + i * stride + 4 * j);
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
            base = vector(pbr, "baseColorFactor", 1, 1, 1, 1);
            roughness = (float) pbr.optDouble("roughnessFactor", 1);
            metalness = (float) pbr.optDouble("metallicFactor", 1);
            normalScale = normal == null ? 1 : (float) material.getJSONObject("normalTexture").optDouble("scale", 1);
        }
    }

    private Mesh readMesh(JSONObject p, float[] world) throws JSONException {
        check(p.optInt("mode", 4) == 4 && !p.has("targets"), "Expected static triangles");
        JSONObject a = p.getJSONObject("attributes");
        Accessor positions = new Accessor(a.getInt("POSITION"), 3);
        Accessor indices = p.has("indices") ? new Accessor(p.getInt("indices"), 1) : null;
        int count = indices == null ? positions.count : indices.count;
        check(count % 3 == 0 && count <= indicesLeft && positions.count <= verticesLeft, "Invalid or oversized mesh");
        verticesLeft -= positions.count;
        indicesLeft -= count;
        float[] v = new float[positions.count * Mesh.STRIDE];
        positions.read(v, 0, 3);
        new Accessor(a.getInt("NORMAL"), 3).read(v, 3, 3);
        if (a.has("TEXCOORD_0")) new Accessor(a.getInt("TEXCOORD_0"), 2).read(v, 6, 2);
        float[] inverse = new float[16];
        check(Matrix.invertM(inverse, 0, world, 0), "Singular node transform");
        for (int i = 0; i < v.length; i += Mesh.STRIDE) {
            float x = v[i], y = v[i+1], z = v[i+2], nx = v[i+3], ny = v[i+4], nz = v[i+5];
            check(nx != 0 || ny != 0 || nz != 0, "Invalid vertex normal");
            for (int j = 0; j < 3; j++) {
                v[i+j] = world[j]*x + world[j+4]*y + world[j+8]*z + world[j+12];
                v[i+3+j] = inverse[4*j]*nx + inverse[4*j+1]*ny + inverse[4*j+2]*nz;
            }
        }
        int[] faces = readFaces(indices, count, positions.count, world);
        JSONObject material = p.has("material") ? item("materials", p.getInt("material")) : new JSONObject();
        check("OPAQUE".equals(material.optString("alphaMode", "OPAQUE")), "Unsupported transparent material");
        JSONObject pbr = material.optJSONObject("pbrMetallicRoughness");
        if (pbr == null) pbr = new JSONObject();
        Texture color = texture(pbr, "baseColorTexture"), orm = texture(pbr, "metallicRoughnessTexture");
        Texture normal = texture(material, "normalTexture");
        check(a.has("TEXCOORD_0") || color == null && orm == null && normal == null, "Missing texture coordinates");
        return new Mesh(v, faces, material, pbr, color, orm, normal);
    }

    // Keep the million-index loop separate from the vertex transform so ART can optimize it independently.
    private static int[] readFaces(Accessor indices, int count, int vertices, float[] world) {
        // A reflection reverses winding but the inverse-transpose normals still point out.
        boolean mirror = world[0]*(world[5]*world[10]-world[6]*world[9])
                + world[1]*(world[6]*world[8]-world[4]*world[10])
                + world[2]*(world[4]*world[9]-world[5]*world[8]) < 0;
        int[] faces = new int[count];
        for (int i = 0; i < count; i++) {
            int index = indices == null ? i : indices.index(i);
            check(index >= 0 && index < vertices, "Invalid vertex index");
            faces[mirror ? i + 2 - 2*(i%3) : i] = index * Mesh.STRIDE;
        }
        return faces;
    }

    private Texture texture(JSONObject source, String key) throws JSONException {
        if (Thread.interrupted()) throw new CancellationException();
        if (!source.has(key)) return null;
        JSONObject info = source.getJSONObject(key);
        check(info.optInt("texCoord") == 0 && !info.has("extensions"), "Unsupported texture coordinates");
        int image = item("textures", info.getInt("index")).getInt("source");
        if (textures.containsKey(image)) return textures.get(image);
        JSONObject v = view(item("images", image).getInt("bufferView"));
        int size = v.getInt("byteLength");
        check(size <= 16 * 1024 * 1024 && textures.size() < 32, "Oversized texture set");
        byte[] bytes = new byte[size];
        data.position(v.optInt("byteOffset"));
        data.get(bytes);
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, size, opts);
        int w = opts.outWidth, h = opts.outHeight;
        check(w > 0 && h > 0 && Math.max(w, h) <= 8192, "Invalid texture dimensions");
        opts.inJustDecodeBounds = false;
        opts.inSampleSize = 1;
        while (Math.max(w, h) > 1024 * opts.inSampleSize) opts.inSampleSize *= 2;
        int step = opts.inSampleSize;
        texelsLeft -= ((w + step - 1) / step) * ((h + step - 1) / step);
        check(texelsLeft >= 0, "Too many texture pixels");
        Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, size, opts);
        check(bitmap != null, "Texture decode failed");
        try {
            Texture texture = new Texture(bitmap);
            textures.put(image, texture);
            return texture;
        } finally {
            bitmap.recycle();
        }
    }

    static final class Texture {
        final int w, h;
        final int[] pixels;
        Texture(Bitmap image) {
            w = image.getWidth();
            h = image.getHeight();
            pixels = new int[w*h];
            image.getPixels(pixels, 0, w, 0, 0, w, h);
        }
    }

    static void check(boolean ok, String reason) {
        if (!ok) throw new IllegalArgumentException(reason);
    }
}
