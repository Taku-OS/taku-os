package org.agentos.generated.figurine;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Validates one generated figurine on the phone and writes everything a build packages for it:
 * the model and reference under assets/figurine, the launcher label and the icon's figure.
 */
public final class FigurineInput {
    // The local app installer accepts APKs up to 64 MiB; the viewer and reference need the rest.
    static final long MODEL_LIMIT = 56L * 1024 * 1024;
    private static final long REFERENCE_LIMIT = 24L * 1024 * 1024;
    private static final long REFERENCE_PIXELS = 40_000_000;
    private static final int REFERENCE_EDGE = 1600;
    // A 4096×4096 texture already decodes to 64 MiB of RGBA; a figurine needs none larger.
    private static final int TEXTURE_EDGE = 4096;
    // The viewer decodes every texture to RGBA before uploading it, so the textures together may
    // decode to no more than the one largest texture alone: 16 megapixels, 64 MiB. Hyper3D's PBR
    // output is three 2048×2048 maps, 12.6 megapixels.
    private static final long TEXTURE_PIXELS = (long) TEXTURE_EDGE * TEXTURE_EDGE;
    private static final int TITLE_LIMIT = 40;
    // Allow about twice the 2.51 s measured for 500k triangles on one Pixel 9 efficiency core.
    private static final int ICON_TIMEOUT_SECONDS = 5;
    static final String ICON_SUBJECT = "res/drawable-nodpi/figurine_icon_subject.png";

    public static void main(String[] args) {
        try {
            require(args.length == 4, "Pass the title, model, reference (or an empty string) and project");
            prepare(args[0], Paths.get(args[1]), args[2].isEmpty() ? null : Paths.get(args[2]), Paths.get(args[3]));
        } catch (IOException | JSONException | IllegalArgumentException error) {
            System.err.println("Figurine validation failed: " + error.getMessage());
            System.exit(1);
        }
    }

    static void prepare(String rawTitle, Path model, Path reference, Path project) throws IOException, JSONException {
        String title = title(rawTitle);
        Path assets = Files.createDirectories(project.resolve("assets/figurine"));
        require(Files.isRegularFile(model) && Files.size(model) <= MODEL_LIMIT, "Expected a GLB of at most 56 MiB");
        Path packaged = Files.copy(model, assets.resolve("model.glb"));
        GlbScene scene = checkModel(packaged);
        if (reference != null) {
            Bitmap picture = decode(reference);
            try {
                writeReference(picture, assets.resolve("reference.jpg"));
            } finally {
                picture.recycle();
            }
        }
        Files.write(assets.resolve("figurine.json"), new JSONObject().put("title", title)
                .put("reference", reference != null).toString().getBytes(StandardCharsets.UTF_8));
        writeLabel(project, title);
        writeIcon(project, () -> render(scene));
    }

    static String title(String raw) {
        String title = raw == null ? "" : raw.strip();
        require(!title.isEmpty() && title.codePointCount(0, title.length()) <= TITLE_LIMIT
                && title.codePoints().noneMatch(Character::isISOControl), "The title needs 1 to 40 visible characters");
        return title;
    }

    /**
     * Only the form Hyper3D produces and the viewer shows is accepted, whatever else glTF allows: a
     * self-contained glTF 2 binary (one embedded buffer, embedded textures) holding one static,
     * untransformed triangle mesh, tightly packed, with integer fields and no extensions. Returns the
     * validated scene for the launcher icon.
     */
    static GlbScene checkModel(Path file) throws IOException {
        require(Files.isRegularFile(file), "The model is not a regular file");
        try (RandomAccessFile f = new RandomAccessFile(file.toFile(), "r")) {
            require(f.length() >= 32 && f.length() <= MODEL_LIMIT, "The model must be a GLB of at most 56 MiB");
            require(f.readInt() == 0x676c5446 && Integer.reverseBytes(f.readInt()) == 2
                    && Integer.reverseBytes(f.readInt()) == f.length(), "Invalid GLB header");
            int size = Integer.reverseBytes(f.readInt());
            require(size >= 2 && size <= 8 * 1024 * 1024 && size % 4 == 0 && f.readInt() == 0x4a534f4e,
                    "Invalid GLB description");
            byte[] json = new byte[size];
            f.readFully(json);
            int binary = Integer.reverseBytes(f.readInt());
            require(binary > 0 && binary % 4 == 0 && f.readInt() == 0x42494e00 && f.length() == size + 28L + binary,
                    "Incomplete GLB");
            JSONObject gltf = new JSONObject(new String(json, StandardCharsets.UTF_8));
            checkNoExtensions(gltf);
            JSONArray buffers = gltf.getJSONArray("buffers");
            JSONObject buffer = buffers.getJSONObject(0);
            long bufferLength = integer(buffer, "byteLength");
            require("2.0".equals(gltf.getJSONObject("asset").getString("version")) && buffers.length() == 1
                    && !buffer.has("uri") && bufferLength <= binary && bufferLength >= binary - 3,
                    "The model needs a self-contained glTF 2 scene");
            require(!gltf.has("animations") && !gltf.has("skins"), "The model must be a static mesh");
            ByteBuffer data = f.getChannel().map(FileChannel.MapMode.READ_ONLY, size + 28L, bufferLength)
                    .order(ByteOrder.LITTLE_ENDIAN);
            checkViews(gltf, data);
            Set<Integer> shown = checkScene(gltf);
            JSONArray meshes = gltf.getJSONArray("meshes");
            for (int m = 0; m < meshes.length(); m++) checkMesh(gltf, meshes.getJSONObject(m), data);
            checkBounds(gltf, shown, data);
            return new GlbScene(file, gltf, size + 28L);
        } catch (JSONException invalid) {
            throw new IllegalArgumentException("Invalid GLB description", invalid);
        }
    }

    // The viewer's loader supports only some extensions, and a figurine needs none.
    private static void checkNoExtensions(Object value) throws JSONException {
        if (value instanceof JSONObject object) {
            for (Iterator<String> keys = object.keys(); keys.hasNext(); ) {
                String key = keys.next();
                require(!Set.of("extensions", "extensionsUsed", "extensionsRequired").contains(key),
                        "The model uses a glTF extension");
                checkNoExtensions(object.get(key));
            }
        } else if (value instanceof JSONArray array) {
            for (int i = 0; i < array.length(); i++) checkNoExtensions(array.get(i));
        }
    }

    /**
     * GLTFLoader copies the whole buffer view an accessor or image names, so each names a view of its
     * own inside the buffer, and the views they name hold at most the model budget together. The
     * textures are bounded by what they decode to, not by their compressed bytes.
     */
    private static void checkViews(JSONObject gltf, ByteBuffer data) throws JSONException {
        JSONArray views = gltf.getJSONArray("bufferViews"), accessors = gltf.getJSONArray("accessors");
        JSONArray images = gltf.optJSONArray("images");
        Set<Integer> named = new HashSet<>();
        long held = 0, pixels = 0;
        for (int i = 0; i < accessors.length(); i++) {
            JSONObject accessor = accessors.getJSONObject(i);
            require(!accessor.has("sparse"), "The model must be a static mesh");
            require(!accessor.has("normalized"), "An accessor is normalized");
            JSONObject view = ownView(views, named, accessor, data.capacity());
            checkAccessor(accessor, view);
            held += integer(view, "byteLength");
        }
        for (int i = 0; images != null && i < images.length(); i++) {
            JSONObject image = images.getJSONObject(i);
            require(!image.has("uri"), "The model needs embedded textures");
            JSONObject view = ownView(views, named, image, data.capacity());
            pixels = Math.addExact(pixels,
                    texturePixels(data.slice((int) integer(view, "byteOffset", 0), (int) integer(view, "byteLength"))));
            held += integer(view, "byteLength");
        }
        require(held <= MODEL_LIMIT, "The model's buffer views hold more than 56 MiB");
        require(pixels <= TEXTURE_PIXELS, "The model's textures together decode to more than 64 MiB");
    }

    /** The tightly packed buffer view [user] names, which no other accessor or image may name. */
    private static JSONObject ownView(JSONArray views, Set<Integer> named, JSONObject user, long bufferLength)
            throws JSONException {
        require(user.has("bufferView"), "An accessor or image has no data in the model");
        int index = index(user, "bufferView");
        require(index >= 0 && index < views.length(), "An accessor or image has no data in the model");
        require(named.add(index), "Each accessor and image needs a buffer view of its own");
        JSONObject view = views.getJSONObject(index);
        require(!view.has("byteStride"), "A buffer view is interleaved");
        long offset = integer(view, "byteOffset", 0), length = integer(view, "byteLength");
        require(index(view, "buffer") == 0 && offset >= 0 && length > 0 && offset + length <= bufferLength,
                "A buffer view reaches past the model's buffer");
        return view;
    }

    /** An accessor of a known layout, aligned and inside its buffer view, as the loader's typed arrays need. */
    private static void checkAccessor(JSONObject accessor, JSONObject view) throws JSONException {
        int componentBytes = componentBytes(index(accessor, "componentType"));
        int components = switch (accessor.getString("type")) {
            case "SCALAR" -> 1;
            case "VEC2" -> 2;
            case "VEC3" -> 3;
            case "VEC4", "MAT2" -> 4;
            case "MAT3" -> 9;
            case "MAT4" -> 16;
            default -> 0;
        };
        long count = integer(accessor, "count"), offset = integer(accessor, "byteOffset", 0);
        require(componentBytes > 0 && components > 0 && count > 0 && count <= MODEL_LIMIT && offset >= 0,
                "An accessor is malformed");
        require(offset % componentBytes == 0 && integer(view, "byteOffset", 0) % componentBytes == 0,
                "An accessor is not aligned to its components");
        require(offset + count * componentBytes * components <= integer(view, "byteLength"),
                "An accessor reaches past its buffer view");
    }

    private static int componentBytes(int componentType) {
        return switch (componentType) {
            case 5120, 5121 -> 1;
            case 5122, 5123 -> 2;
            case 5125, FLOAT -> 4;
            default -> 0;
        };
    }

    /** Where an accessor's first value lies in the buffer. */
    private static int start(JSONObject gltf, JSONObject accessor) throws JSONException {
        JSONObject view = gltf.getJSONArray("bufferViews").getJSONObject(index(accessor, "bufferView"));
        return (int) (integer(view, "byteOffset", 0) + integer(accessor, "byteOffset", 0));
    }

    /** One scene, whose untransformed nodes form a tree that reaches a mesh; the meshes it shows. */
    private static Set<Integer> checkScene(JSONObject gltf) throws JSONException {
        JSONArray scenes = gltf.getJSONArray("scenes"), nodes = gltf.getJSONArray("nodes");
        require(scenes.length() == 1 && integer(gltf, "scene", 0) == 0, "The model needs exactly one scene");
        boolean[] visited = new boolean[nodes.length()];
        Set<Integer> shown = new HashSet<>();
        JSONArray roots = scenes.getJSONObject(0).getJSONArray("nodes");
        ArrayDeque<Integer> pending = new ArrayDeque<>();
        for (int i = 0; i < roots.length(); i++) pending.push(index(roots, i));
        while (!pending.isEmpty()) {
            int index = pending.pop();
            require(index >= 0 && index < nodes.length() && !visited[index], "The model's nodes do not form a tree");
            visited[index] = true;
            JSONObject node = nodes.getJSONObject(index);
            require(!node.has("matrix") && !node.has("translation") && !node.has("rotation") && !node.has("scale"),
                    "The model's nodes must not be transformed");
            if (node.has("mesh")) {
                int mesh = index(node, "mesh");
                require(mesh >= 0 && mesh < gltf.getJSONArray("meshes").length(), "A node names a missing mesh");
                shown.add(mesh);
            }
            JSONArray children = node.optJSONArray("children");
            for (int i = 0; children != null && i < children.length(); i++) pending.push(index(children, i));
        }
        require(!shown.isEmpty(), "The model's scene has no mesh to show");
        return shown;
    }

    /** Every primitive is a list of whole triangles over a float VEC3 POSITION, indexed within it. */
    private static void checkMesh(JSONObject gltf, JSONObject mesh, ByteBuffer data) throws JSONException {
        JSONArray primitives = mesh.getJSONArray("primitives");
        require(primitives.length() > 0, "A mesh has no primitives");
        for (int p = 0; p < primitives.length(); p++) {
            JSONObject primitive = primitives.getJSONObject(p);
            require(integer(primitive, "mode", TRIANGLES) == TRIANGLES, "A primitive is not a triangle list");
            require(!primitive.has("targets"), "The model must be a static mesh");
            JSONObject attributes = primitive.getJSONObject("attributes");
            for (Iterator<String> names = attributes.keys(); names.hasNext(); ) accessor(gltf, index(attributes, names.next()));
            require(attributes.has("POSITION"), "A primitive has no POSITION");
            JSONObject position = accessor(gltf, index(attributes, "POSITION"));
            require("VEC3".equals(position.getString("type")) && index(position, "componentType") == FLOAT,
                    "A primitive's POSITION is not float VEC3");
            long vertices = integer(position, "count");
            if (!primitive.has("indices")) {
                require(vertices >= 3 && vertices % 3 == 0, "A primitive does not hold whole triangles");
                continue;
            }
            JSONObject indices = accessor(gltf, index(primitive, "indices"));
            int type = index(indices, "componentType");
            long count = integer(indices, "count");
            require("SCALAR".equals(indices.getString("type")) && (type == 5121 || type == 5123 || type == 5125),
                    "A primitive's indices are not unsigned scalars");
            require(count >= 3 && count % 3 == 0, "A primitive does not hold whole triangles");
            // checkViews has placed every index inside the buffer.
            int bytes = componentBytes(type), start = start(gltf, indices);
            for (int i = 0; i < count; i++) {
                int at = start + i * bytes;
                long index = switch (bytes) {
                    case 1 -> data.get(at) & 0xff;
                    case 2 -> data.getShort(at) & 0xffff;
                    default -> data.getInt(at) & 0xffffffffL;
                };
                require(index < vertices, "A primitive's indices reach past its vertices");
            }
        }
    }

    /** The shown vertices span a finite box with size on every axis: the viewer and the STL scale by it. */
    private static void checkBounds(JSONObject gltf, Set<Integer> shown, ByteBuffer data) throws JSONException {
        float[] low = {Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY};
        float[] high = {Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY};
        for (int mesh : shown) {
            JSONArray primitives = gltf.getJSONArray("meshes").getJSONObject(mesh).getJSONArray("primitives");
            for (int p = 0; p < primitives.length(); p++) {
                JSONObject position = accessor(gltf, index(primitives.getJSONObject(p).getJSONObject("attributes"), "POSITION"));
                int start = start(gltf, position);
                for (long i = 0, count = integer(position, "count"); i < count; i++) {
                    for (int axis = 0; axis < 3; axis++) {
                        float value = data.getFloat(start + (int) i * 12 + axis * 4);
                        require(Float.isFinite(value), "The model has a vertex that is not finite");
                        low[axis] = Math.min(low[axis], value);
                        high[axis] = Math.max(high[axis], value);
                    }
                }
            }
        }
        for (int axis = 0; axis < 3; axis++) require(high[axis] > low[axis], "The model is flat along an axis");
    }

    private static final int FLOAT = 5126, TRIANGLES = 4;

    private static JSONObject accessor(JSONObject gltf, int index) throws JSONException {
        JSONArray accessors = gltf.getJSONArray("accessors");
        require(index >= 0 && index < accessors.length(), "A primitive names a missing accessor");
        return accessors.getJSONObject(index);
    }

    /** A JSON integer, never a numeric string or a fraction: the loader would read those differently. */
    private static long integer(JSONObject object, String key) throws JSONException {
        Object value = object.get(key);
        require(value instanceof Integer || value instanceof Long, "The model's " + key + " is not an integer");
        return ((Number) value).longValue();
    }

    private static long integer(JSONObject object, String key, long absent) throws JSONException {
        return object.has(key) ? integer(object, key) : absent;
    }

    /** An index or an enumerated value: a JSON integer in int range. */
    private static int index(JSONObject object, String key) throws JSONException {
        return index(object.get(key), key);
    }

    private static int index(JSONArray array, int position) throws JSONException {
        return index(array.get(position), "node");
    }

    private static int index(Object value, String name) {
        require(value instanceof Integer, "The model's " + name + " is not an integer");
        return (Integer) value;
    }

    /** The pixels the viewer decodes for one texture, read from its header alone. */
    private static long texturePixels(ByteBuffer image) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeStream(new BufferInput(image), null, bounds);
        require(bounds.outWidth > 0 && bounds.outHeight > 0, "A texture could not be read");
        require(bounds.outWidth <= TEXTURE_EDGE && bounds.outHeight <= TEXTURE_EDGE,
                "A texture is larger than 4096×4096");
        return (long) bounds.outWidth * bounds.outHeight;
    }

    /** Bytes of the mapped model, read in place. */
    static final class BufferInput extends InputStream {
        private final ByteBuffer bytes;

        BufferInput(ByteBuffer bytes) {
            this.bytes = bytes;
        }

        @Override public int read() {
            return bytes.hasRemaining() ? bytes.get() & 0xff : -1;
        }

        @Override public int read(byte[] target, int offset, int count) {
            if (count == 0) return 0;
            if (!bytes.hasRemaining()) return -1;
            int read = Math.min(count, bytes.remaining());
            bytes.get(target, offset, read);
            return read;
        }
    }

    private static Bitmap decode(Path file) throws IOException {
        require(Files.isRegularFile(file) && Files.size(file) > 0 && Files.size(file) <= REFERENCE_LIMIT,
                "The reference must be an image of at most 24 MiB");
        byte[] data = Files.readAllBytes(file);
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
        require(bounds.outWidth > 0 && bounds.outHeight > 0
                && (long) bounds.outWidth * bounds.outHeight <= REFERENCE_PIXELS, "The reference could not be read");
        BitmapFactory.Options decode = new BitmapFactory.Options();
        decode.inSampleSize = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / (decode.inSampleSize * 2) >= REFERENCE_EDGE) {
            decode.inSampleSize *= 2;
        }
        Bitmap bitmap = BitmapFactory.decodeByteArray(data, 0, data.length, decode);
        require(bitmap != null, "The reference could not be decoded");
        return bitmap;
    }

    private static void writeReference(Bitmap picture, Path file) throws IOException {
        float scale = Math.min(1f, REFERENCE_EDGE / (float) Math.max(picture.getWidth(), picture.getHeight()));
        Bitmap scaled = Bitmap.createScaledBitmap(picture, Math.max(1, Math.round(picture.getWidth() * scale)),
                Math.max(1, Math.round(picture.getHeight() * scale)), true);
        try {
            write(scaled, file, Bitmap.CompressFormat.JPEG, 90);
        } finally {
            if (scaled != picture) scaled.recycle();
        }
    }

    private static byte[] render(GlbScene scene) throws IOException, JSONException {
        int[] pixels = new FigurineIcon().render(scene.load());
        Bitmap icon = Bitmap.createBitmap(pixels, FigurineIcon.SIZE, FigurineIcon.SIZE, Bitmap.Config.ARGB_8888);
        try {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            require(icon.compress(Bitmap.CompressFormat.PNG, 100, output), "Icon PNG encoding failed");
            return output.toByteArray();
        } finally {
            icon.recycle();
        }
    }

    /**
     * Replaces the template's blank figure with [render]'s within the time budget. A render that
     * fails or runs late leaves the blank figure and never fails the build. Only this waiting
     * thread writes, so a render that returns after the budget cannot replace the blank later.
     */
    static void writeIcon(Path project, Callable<byte[]> render) {
        long start = System.nanoTime(), budget = TimeUnit.SECONDS.toNanos(ICON_TIMEOUT_SECONDS);
        FutureTask<byte[]> task = new FutureTask<>(render);
        try {
            Thread worker = new Thread(task, "figurine-icon");
            worker.setDaemon(true);
            worker.start();
            byte[] png = task.get(budget, TimeUnit.NANOSECONDS);
            if (System.nanoTime() - start > budget) throw new TimeoutException();
            Path staged = Files.write(project.resolve("subject.png"), png);
            Files.move(staged, project.resolve(ICON_SUBJECT),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            System.err.println("Figurine icon rendered in " + (System.nanoTime() - start) / 1_000_000 + " ms");
        } catch (TimeoutException timeout) {
            System.err.println("Figurine icon fallback: render took over " + ICON_TIMEOUT_SECONDS + " seconds");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            System.err.println("Figurine icon fallback: interrupted");
        } catch (ExecutionException | IOException | RuntimeException | OutOfMemoryError error) {
            System.err.println("Figurine icon fallback: " + (error instanceof ExecutionException ? error.getCause() : error));
        } finally {
            task.cancel(true);
        }
    }

    private static void writeLabel(Path project, String title) throws IOException {
        String escaped = title.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        Path values = Files.createDirectories(project.resolve("res/values"));
        Files.write(values.resolve("figurine_label.xml"),
                ("<resources><string name=\"figurine_app_name\" formatted=\"false\">\""
                        + escaped + "\"</string></resources>").getBytes(StandardCharsets.UTF_8));
    }

    private static void write(Bitmap bitmap, Path file, Bitmap.CompressFormat format, int quality) throws IOException {
        Files.createDirectories(file.getParent());
        try (OutputStream output = Files.newOutputStream(file)) {
            require(bitmap.compress(format, quality, output), "The image could not be encoded");
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }

    private FigurineInput() {}
}
