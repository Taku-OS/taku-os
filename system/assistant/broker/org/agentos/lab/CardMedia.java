package org.agentos.lab;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.graphics.Rect;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Card images the agent supplies: a picture cropped from
 * its execution screen or one from a public address. Each is re-encoded under
 * runtime/card-media/<kind>/<id>, served to the app by the system gateway, and named in cards by a
 * taku-media:// handle. The model never writes an image URL into a card. A fetched picture belongs to the
 * Taku account it was fetched for: its ID is made of both, and GenUiImages gives it to no other account.
 */
final class CardMedia {
    private CardMedia() {}

    static final File ROOT = new File(TaskBroker.ROOT, "card-media");
    /** Crops stay thumbnail-sized; fetched covers are drawn wider (hotel and dish photos). */
    static final int CROP_PX = 512, FETCH_PX = 1024;
    private static final int SUBJECT_PX = 2048;
    /** How long an address is not asked again, and how long a new project may use the picture it gave. */
    static final long FETCH_TTL_MS = 24L * 60 * 60 * 1000;
    static final int MAX_PAGE_BYTES = 2_000_000, MAX_IMAGE_BYTES = 2 * 1024 * 1024, MAX_ENTRIES = 2000;
    static final long MAX_CACHE_BYTES = 64L * 1024 * 1024;
    /** For one call, from its lookup to the last byte of the picture, redirects included. */
    private static final long FETCH_BUDGET_NANOS = TimeUnit.SECONDS.toNanos(6);
    private static final Semaphore FETCHES = new Semaphore(2, true);
    /** `settings put secure taku_card_image_fetch 0` turns fetching off; it is on by default. */
    static final String FETCH_SETTING = "taku_card_image_fetch";

    static JSONObject cropSubject(GeneratedFiles files, GeneratedFiles.FileRef source, JSONArray box, BooleanSupplier holder) throws Exception {
        if (box == null) throw new IOException("INVALID_IMAGE_BOX");
        Bitmap piece = region(files.image(source), box, SUBJECT_PX);
        try {
            int[] size = CardMediaPolicy.fit(piece.getWidth(), piece.getHeight(), SUBJECT_PX);
            return new JSONObject().put("path", files.saveInput(encode(piece, Bitmap.CompressFormat.JPEG, SUBJECT_PX, 95), holder).toString())
                    .put("width", size[0]).put("height", size[1]);
        } finally { piece.recycle(); }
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
                    int[] edges = CardMediaPolicy.subjectRect(box, w, h);
                    int side = Math.max(edges[2] - edges[0], edges[3] - edges[1]);
                    double scale = Math.min(1, Math.min(longest / (double) side, Math.sqrt(16_777_216.0 / w / h)));
                    decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                    decoder.setTargetSize(Math.max(1, (int) Math.round(w * scale)), Math.max(1, (int) Math.round(h * scale)));
                    for (int i = 0; i < edges.length; i++) edges[i] = (int) Math.round(edges[i] * scale);
                    if (Math.min(edges[2] - edges[0], edges[3] - edges[1]) < 16) throw new IOException("IMAGE_BOX_TOO_SMALL");
                    decoder.setCrop(new Rect(edges[0], edges[1], edges[2], edges[3]));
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
            byte[] jpeg = encode(piece, Bitmap.CompressFormat.JPEG, CROP_PX, 82);
            String hash = sha256(jpeg);
            store("crop", hash, "jpg", jpeg, new JSONObject().put("kind", "crop").put("createdAt", System.currentTimeMillis()));
            return new JSONObject().put("image", CardMediaPolicy.handle("crop", hash));
        } finally {
            screen.recycle();
        }
    }

    /**
     * The picture at a public address, or the one a public entity's own page shows: the requested image when
     * the page carries it, else the page's cover. The same request of the same account is answered from the
     * cache for {@link #FETCH_TTL_MS}. Neither the log nor the cache keeps the address, only its host for credit.
     */
    static JSONObject fetch(JSONObject args, boolean enabled, String owner, CardMediaPolicy.Download download, BooleanSupplier cancelled) throws Exception {
        if (!enabled) throw new IOException("IMAGE_FETCH_DISABLED");
        String pageUrl = args.optString("pageUrl", ""), imageUrl = args.optString("imageUrl", "");
        if (pageUrl.isEmpty() && imageUrl.isEmpty() || args.optString("entity", "").length() > 120) throw new IOException("INVALID_ARGUMENT");
        if (!pageUrl.isEmpty()) CardMediaPolicy.publicHttps(pageUrl);
        if (!imageUrl.isEmpty()) CardMediaPolicy.publicHttps(imageUrl);
        File index = file("index", digest(owner, pageUrl, imageUrl), "json");
        JSONObject saved = cached(index, owner);
        if (saved == null) saved = download(index, owner, pageUrl, imageUrl, download, cancelled);
        JSONObject result = new JSONObject().put("image", CardMediaPolicy.handle("cache", saved.getString("id"))).put("format", saved.getString("format"))
                .put("width", saved.getInt("width")).put("height", saved.getInt("height")).put("source", saved.getString("source"));
        return pageUrl.isEmpty() ? result : result.put("pageUrl", pageUrl);
    }

    private static synchronized JSONObject cached(File index, String owner) throws Exception {
        long now = System.currentTimeMillis();
        if (!index.isFile()) return null;
        JSONObject entry = new JSONObject(TaskBroker.read(index));
        File meta = file("cache", entry.getString("id"), "json");
        if (entry.getLong("expiresAt") <= now || !meta.isFile()) return null;
        JSONObject saved = new JSONObject(TaskBroker.read(meta));
        File image = file("cache", saved.getString("id"), saved.getString("format"));
        if (!owner.equals(saved.getString("owner")) || !image.isFile()) return null;
        image.setLastModified(now);
        return saved;
    }

    private static JSONObject download(File index, String owner, String pageUrl, String imageUrl, CardMediaPolicy.Download download,
            BooleanSupplier cancelled) throws Exception {
        long deadline = System.nanoTime() + FETCH_BUDGET_NANOS;
        if (!FETCHES.tryAcquire(FETCH_BUDGET_NANOS, TimeUnit.NANOSECONDS)) throw new IOException("IMAGE_FETCH_BUSY");
        try {
            String source = imageUrl;
            if (!pageUrl.isEmpty()) {
                byte[] page = download.get(pageUrl, Set.of("text/html"), MAX_PAGE_BYTES, deadline, cancelled).bytes();
                source = CardMediaPolicy.entityImage(new String(page, StandardCharsets.UTF_8), pageUrl, imageUrl);
                if (source == null) throw new IOException("PAGE_HAS_NO_IMAGE");
            }
            Bitmap bitmap = still(download.get(source, CardMediaPolicy.IMAGE_TYPES, MAX_IMAGE_BYTES, deadline, cancelled));
            try {
                boolean clear = translucent(bitmap);
                byte[] image = encode(bitmap, clear ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG, FETCH_PX, 85);
                if (image.length > MAX_IMAGE_BYTES) throw new IOException("IMAGE_SOURCE_TOO_LARGE");
                String hash = sha256(image), id = digest(owner, hash), format = clear ? "png" : "jpg";
                long now = System.currentTimeMillis(), expires = now + FETCH_TTL_MS;
                JSONObject saved = new JSONObject().put("kind", "cache").put("id", id).put("owner", owner).put("sha256", hash).put("format", format)
                        .put("width", bitmap.getWidth()).put("height", bitmap.getHeight())
                        .put("source", URI.create(pageUrl.isEmpty() ? imageUrl : pageUrl).getHost()).put("createdAt", now).put("expiresAt", expires);
                store("cache", id, format, image, saved);
                remember(index, new JSONObject().put("id", id).put("expiresAt", expires));
                return saved;
            } finally { bitmap.recycle(); }
        } finally { FETCHES.release(); }
    }

    /** Decoded upright and no larger than a card needs, once its size, its type and that it is a still picture are known. */
    private static Bitmap still(CardMediaPolicy.Fetched file) throws IOException {
        String type = CardMediaPolicy.stillImage(file.bytes());
        if (!type.equals(file.type())) throw new IOException("IMAGE_SOURCE_TYPE");
        try {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(file.bytes())), (decoder, info, source) -> {
                int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                try {
                    CardMediaPolicy.requireDecodable(w, h);
                    if (info.isAnimated() || !type.equals(info.getMimeType())) throw new IOException("IMAGE_SOURCE_TYPE");
                } catch (IOException invalid) { throw new UncheckedIOException(invalid); }
                int[] size = CardMediaPolicy.fit(w, h, FETCH_PX);
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                decoder.setTargetSize(size[0], size[1]);
            });
        } catch (UncheckedIOException invalid) { throw invalid.getCause(); }
        catch (IOException damaged) { throw new IOException("IMAGE_UNREADABLE"); }
    }

    private static boolean translucent(Bitmap bitmap) {
        if (!bitmap.hasAlpha()) return false;
        int[] row = new int[bitmap.getWidth()];
        for (int y = 0; y < bitmap.getHeight(); y++) {
            bitmap.getPixels(row, 0, row.length, 0, y, row.length, 1);
            for (int pixel : row) if (pixel >>> 24 != 255) return true;
        }
        return false;
    }

    private static byte[] encode(Bitmap bitmap, Bitmap.CompressFormat format, int longest, int quality) throws IOException {
        int[] size = CardMediaPolicy.fit(bitmap.getWidth(), bitmap.getHeight(), longest);
        Bitmap scaled = size[0] == bitmap.getWidth() && size[1] == bitmap.getHeight() ? bitmap : Bitmap.createScaledBitmap(bitmap, size[0], size[1], true);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!scaled.compress(format, quality, out)) throw new IOException("IMAGE_ENCODE_FAILED");
            return out.toByteArray();
        } finally {
            if (scaled != bitmap) scaled.recycle();
        }
    }

    private static File file(String kind, String id, String extension) {
        return new File(new File(ROOT, kind), id + "." + extension);
    }

    private static File directory(String kind) throws IOException {
        File directory = new File(ROOT, kind);
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("MEDIA_STORAGE_UNAVAILABLE");
        return directory;
    }

    private static synchronized void store(String kind, String id, String extension, byte[] image, JSONObject meta) throws Exception {
        File directory = directory(kind);
        TaskBroker.writeBytes(file(kind, id, extension), image);
        TaskBroker.write(file(kind, id, "json"), meta.toString());
        prune(directory);
    }

    /** Which picture an address gave. Entries that have expired answer nothing and go. */
    private static synchronized void remember(File index, JSONObject entry) throws Exception {
        long now = System.currentTimeMillis();
        for (File other : files(directory("index"), ".json")) if (other.lastModified() < now - FETCH_TTL_MS) other.delete();
        TaskBroker.write(index, entry.toString());
    }

    /** Keeps the pictures used last, as many as fit. */
    private static void prune(File directory) {
        File[] images = files(directory, ".jpg", ".png");
        Arrays.sort(images, Comparator.comparingLong(File::lastModified).reversed());
        long bytes = 0;
        for (int i = 0; i < images.length; i++) {
            bytes += images[i].length();
            if (i < MAX_ENTRIES && bytes <= MAX_CACHE_BYTES) continue;
            String name = images[i].getName();
            images[i].delete();
            new File(directory, name.substring(0, name.lastIndexOf('.')) + ".json").delete();
        }
    }

    private static File[] files(File directory, String... extensions) {
        File[] files = directory.listFiles((parent, name) -> Arrays.stream(extensions).anyMatch(name::endsWith));
        return files == null ? new File[0] : files;
    }

    private static String digest(String... parts) throws Exception {
        return sha256(String.join("\n", parts).getBytes(StandardCharsets.UTF_8));
    }

    static String sha256(byte[] bytes) throws Exception {
        StringBuilder out = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) out.append(String.format("%02x", b & 255));
        return out.toString();
    }
}
