package org.agentos.lab;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.graphics.Rect;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Card images the agent supplies: a picture cropped from
 * its execution screen, a generated preview, or a public page's cover. Each is re-encoded as a
 * JPEG under runtime/card-media/<kind>/<sha256>.jpg, served to the app by the system gateway, and
 * named in cards by a taku-media:// handle. The model never writes an image URL into a card.
 */
final class CardMedia {
    private CardMedia() {}

    static final File ROOT = new File(TaskBroker.ROOT, "card-media");
    /** Crops stay thumbnail-sized; fetched covers are drawn wider (hotel and dish photos). */
    static final int CROP_PX = 512, FETCH_PX = 1024;
    private static final int SUBJECT_PX = 2048;
    static final long FETCH_TTL_MS = 30L * 24 * 60 * 60 * 1000;
    static final int MAX_PAGE_BYTES = 2_000_000, MAX_IMAGE_BYTES = 8_000_000, MAX_ENTRIES = 2000;
    /** `settings put secure taku_card_image_fetch 0` turns fetching off; it is on by default. */
    static final String FETCH_SETTING = "taku_card_image_fetch";

    static JSONObject cropSubject(GeneratedFiles files, GeneratedFiles.PhotoLibrary photos, String path,
            List<String> submitted, JSONArray box) throws Exception {
        if (box == null) throw new IOException("INVALID_IMAGE_BOX");
        Bitmap piece = region(files.subjectImage(path, submitted, photos), box, SUBJECT_PX);
        try {
            int[] size = CardMediaPolicy.fit(piece.getWidth(), piece.getHeight(), SUBJECT_PX);
            return new JSONObject().put("path", files.saveInput(encode(piece, SUBJECT_PX, 95)).toString())
                    .put("width", size[0]).put("height", size[1]);
        } finally { piece.recycle(); }
    }

    static JSONObject generatedPreview(GeneratedFiles files, TurnMedia turn, String path) throws Exception {
        Bitmap preview = region(files.image(turn.preview(path)), null, FETCH_PX);
        byte[] jpeg;
        try { jpeg = encode(preview, FETCH_PX, 85); } finally { preview.recycle(); }
        String hash = sha256(jpeg);
        long now = System.currentTimeMillis();
        store("cache", hash, jpeg, new JSONObject().put("kind", "cache").put("source", "Hyper3D")
                .put("createdAt", now).put("expiresAt", now + FETCH_TTL_MS));
        return new JSONObject().put("image", CardMediaPolicy.handle("cache", hash));
    }

    // ImageDecoder applies EXIF orientation and decodes the first frame of animated WebP.
    // Crop coordinates refer to the scaled image. Bound its scratch space even for a tiny subject.
    private static Bitmap region(byte[] bytes, JSONArray box, int longest) throws IOException {
        try {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(java.nio.ByteBuffer.wrap(bytes)), (decoder, info, source) -> {
                int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                try {
                    if (w < 1 || h < 1 || w > 16384 || h > 16384 || (long) w * h > 64_000_000)
                        throw new IOException("INVALID_IMAGE_SIZE");
                    int[] edges = box == null ? new int[]{0, 0, w, h} : CardMediaPolicy.subjectRect(box, w, h);
                    int side = Math.max(edges[2] - edges[0], edges[3] - edges[1]);
                    double scale = Math.min(1, Math.min(longest / (double) side, Math.sqrt(16_777_216.0 / w / h)));
                    decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                    decoder.setTargetSize(Math.max(1, (int) Math.round(w * scale)), Math.max(1, (int) Math.round(h * scale)));
                    if (box != null) {
                        for (int i = 0; i < edges.length; i++) edges[i] = (int) Math.round(edges[i] * scale);
                        if (Math.min(edges[2] - edges[0], edges[3] - edges[1]) < 16) throw new IOException("IMAGE_BOX_TOO_SMALL");
                        decoder.setCrop(new Rect(edges[0], edges[1], edges[2], edges[3]));
                    }
                } catch (IOException invalid) { throw new UncheckedIOException(invalid); }
            });
        } catch (UncheckedIOException invalid) { throw invalid.getCause(); }
    }

    /** Cut [box] (model coordinates) from a PNG/JPEG frame of the execution screen. */
    static JSONObject crop(byte[] frame, JSONArray box) throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(frame, 0, frame.length, bounds);
        int[] rect = CardMediaPolicy.cropRect(box, bounds.outWidth, bounds.outHeight);
        Bitmap screen = BitmapFactory.decodeByteArray(frame, 0, frame.length);
        if (screen == null) throw new IOException("SCREEN_FRAME_UNAVAILABLE");
        try {
            Bitmap piece = Bitmap.createBitmap(screen, rect[0], rect[1], rect[2], rect[3]);
            byte[] jpeg = encode(piece, CROP_PX, 82);
            String hash = sha256(jpeg);
            store("crop", hash, jpeg, new JSONObject().put("kind", "crop").put("createdAt", System.currentTimeMillis()));
            return new JSONObject().put("image", CardMediaPolicy.handle("crop", hash));
        } finally {
            screen.recycle();
        }
    }

    /**
     * The image for a public entity from its own page: the requested image when the page carries
     * it, else the page's cover. Cached by page and request for 30 days with its source for credit.
     */
    static JSONObject fetch(JSONObject args, boolean enabled) throws Exception {
        if (!enabled) throw new IOException("IMAGE_FETCH_DISABLED");
        String pageUrl = args.getString("pageUrl"), requested = args.optString("imageUrl", "");
        String entity = args.optString("entity", "");
        if (entity.length() > 120) throw new IOException("INVALID_ARGUMENT");
        CardMediaPolicy.publicHttps(pageUrl);
        if (!requested.isEmpty()) CardMediaPolicy.publicHttps(requested);
        String hash = sha256((pageUrl + "\n" + requested).getBytes(StandardCharsets.UTF_8));
        File meta = file("cache", hash, ".json"), image = file("cache", hash, ".jpg");
        if (meta.isFile() && image.isFile()) {
            JSONObject saved = new JSONObject(TaskBroker.read(meta));
            if (saved.optLong("expiresAt") > System.currentTimeMillis()) return result(hash, saved);
        }
        String html = new String(download(pageUrl, MAX_PAGE_BYTES, "text/html"), StandardCharsets.UTF_8);
        String source = CardMediaPolicy.entityImage(html, pageUrl, requested);
        if (source == null) throw new IOException("PAGE_HAS_NO_IMAGE");
        CardMediaPolicy.publicHttps(source);
        byte[] bytes = download(source, MAX_IMAGE_BYTES, "image/");
        Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        if (bitmap == null) throw new IOException("IMAGE_UNREADABLE");
        byte[] jpeg;
        try { jpeg = encode(bitmap, FETCH_PX, 85); } finally { bitmap.recycle(); }
        long now = System.currentTimeMillis();
        JSONObject saved = new JSONObject().put("kind", "cache").put("pageUrl", pageUrl).put("imageUrl", source).put("entity", entity)
            .put("source", URI.create(pageUrl).getHost()).put("createdAt", now).put("expiresAt", now + FETCH_TTL_MS);
        store("cache", hash, jpeg, saved);
        return result(hash, saved);
    }

    private static JSONObject result(String hash, JSONObject saved) throws Exception {
        return new JSONObject().put("image", CardMediaPolicy.handle("cache", hash)).put("source", saved.optString("source")).put("pageUrl", saved.optString("pageUrl"));
    }

    private static byte[] download(String url, int limit, String type) throws Exception {
        return download(url, limit, type, 3);
    }

    /** Each redirect target passes the same public-host check before it is requested. */
    private static byte[] download(String url, int limit, String type, int redirects) throws Exception {
        URI uri = CardMediaPolicy.publicHttps(url);
        CardMediaPolicy.requirePublicHost(uri.getHost());
        HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
        connection.setConnectTimeout(10_000);
        connection.setReadTimeout(15_000);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("User-Agent", "TakuOS-CardImage/1.0");
        try {
            int status = connection.getResponseCode();
            String location = connection.getHeaderField("Location");
            if (status >= 300 && status < 400 && location != null) {
                if (redirects == 0) throw new IOException("IMAGE_TOO_MANY_REDIRECTS");
                return download(uri.resolve(location).toString(), limit, type, redirects - 1);
            }
            return body(connection, status, limit, type);
        } finally {
            connection.disconnect();
        }
    }

    private static byte[] body(HttpURLConnection connection, int status, int limit, String type) throws Exception {
        if (status != 200) throw new IOException("IMAGE_SOURCE_HTTP_" + status);
        String contentType = String.valueOf(connection.getContentType()).toLowerCase(java.util.Locale.ROOT);
        if (!contentType.startsWith(type)) throw new IOException("IMAGE_SOURCE_TYPE");
        if (connection.getContentLengthLong() > limit) throw new IOException("IMAGE_SOURCE_TOO_LARGE");
        try (InputStream in = connection.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[16384];
            int n;
            while ((n = in.read(buffer)) != -1) {
                out.write(buffer, 0, n);
                if (out.size() > limit) throw new IOException("IMAGE_SOURCE_TOO_LARGE");
            }
            return out.toByteArray();
        }
    }

    private static byte[] encode(Bitmap bitmap, int longest, int quality) throws IOException {
        int[] size = CardMediaPolicy.fit(bitmap.getWidth(), bitmap.getHeight(), longest);
        Bitmap scaled = size[0] == bitmap.getWidth() && size[1] == bitmap.getHeight() ? bitmap : Bitmap.createScaledBitmap(bitmap, size[0], size[1], true);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)) throw new IOException("IMAGE_ENCODE_FAILED");
            return out.toByteArray();
        } finally {
            if (scaled != bitmap) scaled.recycle();
        }
    }

    private static File file(String kind, String hash, String suffix) {
        return new File(new File(ROOT, kind), hash + suffix);
    }

    private static synchronized void store(String kind, String hash, byte[] jpeg, JSONObject meta) throws Exception {
        File directory = new File(ROOT, kind);
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("MEDIA_STORAGE_UNAVAILABLE");
        TaskBroker.writeBytes(file(kind, hash, ".jpg"), jpeg);
        TaskBroker.write(file(kind, hash, ".json"), meta.toString());
        prune(directory);
    }

    /** Expired covers go first, then the oldest entries beyond the cap. */
    private static void prune(File directory) {
        File[] metas = directory.listFiles((dir, name) -> name.endsWith(".json"));
        if (metas == null) return;
        long now = System.currentTimeMillis();
        Arrays.sort(metas, Comparator.comparingLong(File::lastModified));
        int kept = metas.length;
        for (File meta : metas) {
            boolean expired = false;
            try { long expires = new JSONObject(TaskBroker.read(meta)).optLong("expiresAt"); expired = expires > 0 && expires < now; } catch (Exception unreadable) { expired = true; }
            if (expired || kept > MAX_ENTRIES) {
                String name = meta.getName().substring(0, meta.getName().length() - 5);
                new File(directory, name + ".jpg").delete();
                meta.delete();
                kept--;
            }
        }
    }

    static String sha256(byte[] bytes) throws Exception {
        StringBuilder out = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) out.append(String.format("%02x", b & 255));
        return out.toString();
    }
}
