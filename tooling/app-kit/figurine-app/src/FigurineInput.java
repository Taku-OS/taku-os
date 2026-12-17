package org.agentos.generated.figurine;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Shader;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Validates one generated figurine on the phone and writes everything a build packages for it:
 * the model and reference under assets/figurine, the launcher label and the icon foreground.
 */
public final class FigurineInput {
    // The local app installer accepts APKs up to 64 MiB; the viewer and reference need the rest.
    static final long MODEL_LIMIT = 56L * 1024 * 1024;
    private static final long REFERENCE_LIMIT = 24L * 1024 * 1024;
    private static final long REFERENCE_PIXELS = 40_000_000;
    private static final int REFERENCE_EDGE = 1600;
    private static final int TITLE_LIMIT = 40;
    // An adaptive icon layer is 108 dp; launchers keep at least the central 66 dp circle visible.
    private static final int ICON_PX = 432, SUBJECT_PX = ICON_PX * 66 / 108;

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
        checkModel(model);
        Files.copy(model, assets.resolve("model.glb"));
        if (reference != null) {
            Bitmap picture = decode(reference);
            try {
                writeReference(picture, assets.resolve("reference.jpg"));
                writeIcon(picture, project.resolve("res/drawable-nodpi/figurine_icon_foreground.png"));
            } finally {
                picture.recycle();
            }
        }
        Files.write(assets.resolve("figurine.json"), new JSONObject().put("title", title)
                .put("reference", reference != null).toString().getBytes(StandardCharsets.UTF_8));
        writeLabel(project, title);
    }

    static String title(String raw) {
        String title = raw == null ? "" : raw.strip();
        require(!title.isEmpty() && title.codePointCount(0, title.length()) <= TITLE_LIMIT
                && title.codePoints().noneMatch(Character::isISOControl), "The title needs 1 to 40 visible characters");
        return title;
    }

    // Only self-contained glTF 2 binaries: one embedded buffer, embedded textures, at least one mesh.
    static void checkModel(Path file) throws IOException {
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
            JSONObject scene = new JSONObject(new String(json, StandardCharsets.UTF_8));
            JSONArray buffers = scene.getJSONArray("buffers");
            JSONObject buffer = buffers.getJSONObject(0);
            require("2.0".equals(scene.getJSONObject("asset").getString("version"))
                    && scene.getJSONArray("meshes").length() > 0 && buffers.length() == 1 && !buffer.has("uri")
                    && buffer.getLong("byteLength") <= binary && buffer.getLong("byteLength") >= binary - 3,
                    "The model needs a self-contained glTF 2 scene");
            JSONArray required = scene.optJSONArray("extensionsRequired");
            require(required == null || required.length() == 0, "The model uses an unsupported required extension");
            JSONArray images = scene.optJSONArray("images");
            for (int i = 0; images != null && i < images.length(); i++) {
                JSONObject image = images.getJSONObject(i);
                require(!image.has("uri") && image.has("bufferView"), "The model needs embedded textures");
            }
        } catch (JSONException invalid) {
            throw new IllegalArgumentException("Invalid GLB description", invalid);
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

    // The subject, centre-cropped to a disc inside the safe zone, over the template's solid backdrop.
    private static void writeIcon(Bitmap picture, Path file) throws IOException {
        Bitmap icon = Bitmap.createBitmap(ICON_PX, ICON_PX, Bitmap.Config.ARGB_8888);
        try {
            int side = Math.min(picture.getWidth(), picture.getHeight());
            float scale = SUBJECT_PX / (float) side, inset = (ICON_PX - SUBJECT_PX) / 2f;
            Matrix placement = new Matrix();
            placement.setScale(scale, scale);
            placement.postTranslate(inset - (picture.getWidth() - side) / 2f * scale,
                    inset - (picture.getHeight() - side) / 2f * scale);
            BitmapShader shader = new BitmapShader(picture, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            shader.setLocalMatrix(placement);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            paint.setShader(shader);
            new Canvas(icon).drawCircle(ICON_PX / 2f, ICON_PX / 2f, SUBJECT_PX / 2f, paint);
            write(icon, file, Bitmap.CompressFormat.PNG, 100);
        } finally {
            icon.recycle();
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
