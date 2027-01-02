// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.camera.effect;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** Bounded, opt-in development relay. No network, camera acquisition or frame archive.
 * On Pixel the enforcing effect domain and system broker own separate mailboxes.
 * Missing or invalid control means OFF.
 */
public final class CloudFrameRelay implements AutoCloseable {
    static final long SESSION_LIMIT_MS = 210_000, REMOTE_TTL_MS = 1000, FUTURE_SLOP_MS = 100;
    static final int MAX_JPEG_BYTES = 400 * 1024, MAX_PIXELS = 1280 * 960;
    static final Set<PosixFilePermission> FILE_MODE = PosixFilePermissions.fromString("rw-------");
    static final Set<PosixFilePermission> DIR_MODE = PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> PIXEL_FILE_MODE = PosixFilePermissions.fromString("rw-r-----");
    private static final Path PIXEL_ROOT = Path.of("/data/misc/taku-meeting-camera-relay");
    private static final int SYSTEM_UID = 1000;
    private final Path directory;
    private final boolean pixel;
    private final ScheduledExecutorService worker;
    private final AtomicBoolean sourceBusy = new AtomicBoolean();
    private final AtomicLong exported = new AtomicLong(), sourceDrops = new AtomicLong(), received = new AtomicLong(), applied = new AtomicLong(), rejected = new AtomicLong(), fallbacks = new AtomicLong();
    private final Object sourceLock = new Object();
    // Never acquired by offerSource/applyLatest. Serializes cache publication
    // against normal stop/expiry cleanup, including a concurrent close().
    private final Object publishLock = new Object();
    private final AtomicLong cacheDeleted = new AtomicLong();
    private volatile Session session;
    private volatile Source identity;
    private volatile Latest latest;
    private volatile boolean closed;
    private long lastOfferMs = Long.MIN_VALUE, sourceSequence, lastRemoteSequence;
    private volatile long lastSourceMs;
    private long lastStatusMs;
    private String rejectedSession = "";
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);

    public CloudFrameRelay(File configParent) {
        this(configParent, false);
    }

    CloudFrameRelay(File configParent, boolean pixel) {
        this(configParent, pixel, PIXEL_ROOT);
    }

    CloudFrameRelay(File configParent, boolean pixel, Path pixelRoot) {
        this.pixel = pixel;
        directory = pixel ? pixelRoot.resolve("source")
                : configParent.toPath().toAbsolutePath().normalize().resolve("cloud-relay");
        worker = Executors.newSingleThreadScheduledExecutor(command -> {
            Thread thread = new Thread(command, "camera-cloud-relay"); thread.setDaemon(true); return thread;
        });
        worker.scheduleWithFixedDelay(this::poll, 0, 40, TimeUnit.MILLISECONDS);
    }

    private static final class Session {
        final String token; final long expires;
        Session(String token, long expires) { this.token = token; this.expires = expires; }
    }
    private static final class Source {
        final Session session; final int camera, stream, rotation; final long generation;
        Source(Session session, int camera, int stream, int rotation, long generation) {
            this.session = session; this.camera = camera; this.stream = stream; this.rotation = rotation; this.generation = generation;
        }
    }
    private static final class Latest {
        final Source source; final Bitmap bitmap; final long receivedMs, sequence;
        Latest(Source source, Bitmap bitmap, long receivedMs, long sequence) {
            this.source = source; this.bitmap = bitmap; this.receivedMs = receivedMs; this.sequence = sequence;
        }
    }
    static boolean validSession(String token, long expires, long now) {
        return token != null && token.matches("[a-f0-9]{32}") && now >= 0 && expires > now && expires - now <= SESSION_LIMIT_MS;
    }
    static boolean fresh(long timestamp, long now) {
        return timestamp >= 0 && now >= 0 && timestamp <= now + FUTURE_SLOP_MS && now - timestamp <= REMOTE_TTL_MS;
    }
    static boolean validRotation(int rotation) { return rotation == 0 || rotation == 90 || rotation == 180 || rotation == 270; }
    static int[] sourceDimensions(int width, int height, int rotation) {
        if (width < 1 || height < 1 || width > 1280 || height > 1280 || (long) width * height > MAX_PIXELS || !validRotation(rotation))
            throw new IllegalArgumentException("bounded source required");
        // Match the 720x960 portrait encoder input after sensor rotation; never invent pixels.
        boolean turned = rotation % 180 != 0;
        int uprightWidth = turned ? height : width, uprightHeight = turned ? width : height;
        int maxWidth = uprightWidth > uprightHeight ? 960 : 720;
        int maxHeight = uprightWidth > uprightHeight ? 720 : 960;
        float scale = Math.min(1f, Math.min(maxWidth / (float) uprightWidth, maxHeight / (float) uprightHeight));
        int w = Math.max(1, Math.round(width * scale)), h = Math.max(1, Math.round(height * scale));
        return rotation % 180 == 0 ? new int[]{w, h} : new int[]{h, w};
    }
    static float containScale(int sourceWidth, int sourceHeight, int destinationWidth, int destinationHeight, int rotation) {
        if (sourceWidth < 1 || sourceHeight < 1 || destinationWidth < 1 || destinationHeight < 1 || !validRotation(rotation))
            throw new IllegalArgumentException("valid image geometry required");
        int w = rotation % 180 == 0 ? sourceWidth : sourceHeight;
        int h = rotation % 180 == 0 ? sourceHeight : sourceWidth;
        return Math.min(destinationWidth / (float) w, destinationHeight / (float) h);
    }
    private boolean enabled(Session value, long now) { return !closed && value != null && value == session && now < value.expires; }
    private void disable() {
        Session previous = session;
        session = null; identity = null; latest = null;
        if (previous != null) cleanupOwnedCaches(previous.token);
    }
    private void cleanupOwnedCaches(String token) {
        // Current-frame caches contain pixels. They must expire on the device
        // even if the development host or USB connection disappears.
        synchronized (publishLock) {
            if (token == null || !token.matches("[a-f0-9]{32}")) return;
            try {
                requireDirectory();
                // A newly started owner's files are never our cleanup target.
                Path control = relayFile("session.properties");
                if (Files.isRegularFile(control, LinkOption.NOFOLLOW_LINKS)) {
                    try {
                        Properties properties = new Properties();
                        properties.load(new java.io.ByteArrayInputStream(read("session.properties", 4096)));
                        String next = properties.getProperty("session", properties.getProperty("token", ""));
                        if (next.matches("[a-f0-9]{32}") && !next.equals(token)) return;
                    } catch (Exception ignored) { /* Invalid control still expires our own caches. */ }
                }
                try { cleanupPair("source", token); } catch (Exception ignored) { }
                try { cleanupPair("remote", token); } catch (Exception ignored) { }
            } catch (Exception ignored) { /* No widening permissions or following links to clean. */ }
        }
    }
    private void cleanupPair(String prefix, String token) throws Exception {
        String metadataName = prefix + ".json";
        Path metadataPath = relayFile(metadataName), imagePath = relayFile(prefix + ".jpg");
        if (!Files.exists(metadataPath, LinkOption.NOFOLLOW_LINKS)) return;
        byte[] metadata = read(metadataName, 4096);
        if (!token.equals(new JSONObject(new String(metadata, StandardCharsets.UTF_8)).getString("session"))) return;
        // Fail closed for non-private or redirected files. This deliberately
        // leaves unprovable files for an explicit administrative cleanup.
        if (Files.exists(imagePath, LinkOption.NOFOLLOW_LINKS)) {
            requireFile(imagePath);
            if (!Arrays.equals(metadata, read(metadataName, 4096))) return;
            if (Files.deleteIfExists(imagePath)) cacheDeleted.incrementAndGet();
        }
        if (Arrays.equals(metadata, read(metadataName, 4096)) && Files.deleteIfExists(metadataPath))
            cacheDeleted.incrementAndGet();
    }

    /** Called with the local background/LUT result BEFORE any cloud replacement.
     * At most one private Bitmap copy is queued; a busy worker drops newer offers.
     * The processor/slot owns no Bitmap reference after this method returns.
     */
    public void offerSource(Bitmap local, int camera, int stream, int rotation, long generation, long copiedNs) {
        Session current = session;
        long now = SystemClock.elapsedRealtime();
        if (!enabled(current, now)) return;
        if (local == null || local.isRecycled() || camera < 0 || stream < 0 || !validRotation(rotation)
                || local.getWidth() < 1 || local.getHeight() < 1 || local.getWidth() > 1280 || local.getHeight() > 1280
                || (long) local.getWidth() * local.getHeight() > MAX_PIXELS) { sourceDrops.incrementAndGet(); return; }
        Source selected;
        synchronized (sourceLock) {
            if (!enabled(current, now)) return;
            selected = identity;
            if (selected == null || selected.session != current || now - lastSourceMs > 750) {
                selected = new Source(current, camera, stream, rotation, generation); identity = selected; latest = null;
            } else if (selected.camera != camera || selected.stream != stream) { sourceDrops.incrementAndGet(); return; }
            else if (selected.generation != generation || selected.rotation != rotation) {
                selected = new Source(current, camera, stream, rotation, generation); identity = selected; latest = null;
            }
            lastSourceMs = now;
            if (lastOfferMs != Long.MIN_VALUE && now - lastOfferMs < 67 || !sourceBusy.compareAndSet(false, true)) {
                sourceDrops.incrementAndGet(); return;
            }
            lastOfferMs = now;
        }
        Bitmap privateCopy = null;
        try {
            privateCopy = local.copy(Bitmap.Config.ARGB_8888, false);
            if (privateCopy == null) throw new IllegalStateException("copy rejected");
            final Bitmap snapshot = privateCopy;
            final Source source = selected;
            worker.execute(() -> exportSource(snapshot, source, copiedNs, now));
        } catch (Throwable failure) {
            if (privateCopy != null) privateCopy.recycle();
            sourceBusy.set(false); sourceDrops.incrementAndGet();
        }
    }

    boolean wantsUnfilteredInput() {
        return pixel && enabled(session, SystemClock.elapsedRealtime());
    }

    private void exportSource(Bitmap input, Source source, long copiedNs, long capturedMs) {
        Bitmap upright = null;
        try {
            if (!enabled(source.session, SystemClock.elapsedRealtime()) || identity != source) return;
            int[] size = sourceDimensions(input.getWidth(), input.getHeight(), source.rotation);
            upright = Bitmap.createBitmap(size[0], size[1], Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(upright);
            canvas.drawColor(Color.BLACK);
            float scale = containScale(input.getWidth(), input.getHeight(), size[0], size[1], source.rotation);
            canvas.translate(size[0] / 2f, size[1] / 2f); canvas.scale(scale, scale);
            canvas.rotate(source.rotation); canvas.translate(-input.getWidth() / 2f, -input.getHeight() / 2f);
            canvas.drawBitmap(input, 0f, 0f, paint);
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            boolean encoded = false;
            for (int quality : new int[]{94, 88, 76, 60, 40}) {
                output.reset();
                if (upright.compress(Bitmap.CompressFormat.JPEG, quality, output) && output.size() <= MAX_JPEG_BYTES) {
                    encoded = true; break;
                }
            }
            if (!encoded) throw new IllegalStateException("JPEG bound");
            byte[] jpeg = output.toByteArray();
            if (!enabled(source.session, SystemClock.elapsedRealtime()) || identity != source) return;
            JSONObject metadata = new JSONObject().put("session", source.session.token).put("sourceSeq", ++sourceSequence)
                    .put("camera", source.camera).put("stream", source.stream).put("generation", source.generation)
                    .put("modelRotation", source.rotation).put("width", size[0]).put("height", size[1])
                    .put("copiedNs", copiedNs).put("capturedElapsedMs", capturedMs).put("jpegSha256", sha256(jpeg));
            publishSource(source, jpeg, metadata.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable failure) { sourceDrops.incrementAndGet(); }
        finally {
            input.recycle(); if (upright != null) upright.recycle(); sourceBusy.set(false);
        }
    }

    private void publishSource(Source source, byte[] jpeg, byte[] metadata) throws Exception {
        synchronized (publishLock) {
            if (!enabled(source.session, SystemClock.elapsedRealtime()) || identity != source) return;
            atomic("source.jpg", jpeg);
            atomic("source.json", metadata);
            exported.incrementAndGet();
        }
    }

    /** CPU-only, no file reads, network, decoder wait or camera acquisition.
     * Cloud pixels are upright; inverse rotation restores the original HAL buffer.
     * Same-camera preview/encoder streams share the result with contain letterboxing.
     */
    public boolean applyLatest(Bitmap destination, int camera, int stream, int rotation, long generation) {
        return applyLatestValidUntilNs(destination, camera, stream, rotation, generation) > 0;
    }

    /** Returns the original accepted image's monotonic expiry, or zero if unused.
     * The deadline and pixels come from the SAME Latest reference. Callers may
     * cache the rendered result only up to this deadline, never a new full TTL.
     */
    public long applyLatestValidUntilNs(Bitmap destination, int camera, int stream, int rotation, long generation) {
        Session current = session;
        if (!enabled(current, SystemClock.elapsedRealtime())) return 0;
        Latest value = latest;
        Source selected = identity;
        long now = SystemClock.elapsedRealtime();
        if (value == null || selected == null || value.source != selected || selected.session != current
                || selected.camera != camera || selected.generation != generation || selected.rotation != rotation
                || !fresh(value.receivedMs, now) || destination == null || destination.isRecycled() || !destination.isMutable()
                || destination.getWidth() < 1 || destination.getHeight() < 1
                || (long) destination.getWidth() * destination.getHeight() > MAX_PIXELS) {
            fallbacks.incrementAndGet(); return 0;
        }
        long remainingMs = Math.min(REMOTE_TTL_MS - Math.max(0, now - value.receivedMs), current.expires - now);
        long validUntilNs = System.nanoTime() + remainingMs * 1_000_000L;
        // Published bitmaps are immutable by ownership and never manually recycled.
        // A concurrent replacement leaves this local strong reference valid.
        float scale = containScale(value.bitmap.getWidth(), value.bitmap.getHeight(), destination.getWidth(), destination.getHeight(), rotation);
        Canvas canvas = new Canvas(destination);
        canvas.drawColor(Color.BLACK);
        canvas.translate(destination.getWidth() / 2f, destination.getHeight() / 2f);
        canvas.scale(scale, scale); canvas.rotate(-rotation);
        canvas.translate(-value.bitmap.getWidth() / 2f, -value.bitmap.getHeight() / 2f);
        canvas.drawBitmap(value.bitmap, 0f, 0f, paint);
        applied.incrementAndGet(); return validUntilNs;
    }

    private void expireLatest(long now) {
        Latest value = latest;
        Source source = identity;
        // Rejecting a partly published candidate must not renew the old image.
        // Both the accepted image and its source must still belong to this live
        // session; repeated I/O/decode failures can retain it only until its TTL.
        if (value != null && (!enabled(value.source.session, now) || value.source != source
                || now < lastSourceMs || now - lastSourceMs > 750 || !fresh(value.receivedMs, now)))
            latest = null;
    }

    private void poll() {
        if (closed) return;
        boolean controlValid = false;
        try {
            // A missing directory is the permanent default. Nothing is created.
            if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) { disable(); return; }
            requireDirectory();
            if (!Files.exists(relayFile("session.properties"), LinkOption.NOFOLLOW_LINKS)) { disable(); return; }
            byte[] control = read("session.properties", 4096);
            Properties properties = new Properties();
            properties.load(new java.io.ByteArrayInputStream(control));
            String token = properties.getProperty("session", properties.getProperty("token", ""));
            if (properties.containsKey("session") && properties.containsKey("token") && !token.equals(properties.getProperty("token")))
                throw new IllegalArgumentException("session aliases differ");
            long expires = Long.parseLong(properties.getProperty("expiresElapsedMs", "-1"));
            long now = SystemClock.elapsedRealtime();
            if (!validSession(token, expires, now) || token.equals(rejectedSession)) { disable(); return; }
            Session current = session;
            if (current == null || !current.token.equals(token)) {
                disable();
                synchronized (publishLock) {
                    if (closed) return;
                    current = new Session(token, expires); session = current; identity = null; latest = null;
                    lastRemoteSequence = 0; sourceSequence = 0;
                    synchronized (sourceLock) { lastOfferMs = Long.MIN_VALUE; }
                }
            } else if (current.expires != expires) { rejectedSession = token; disable(); return; }
            controlValid = true;
            Source source = identity;
            if (source == null) return;
            Path remote = relayFile("remote.json");
            if (!Files.exists(remote, LinkOption.NOFOLLOW_LINKS)) return;
            byte[] metadataBytes = read("remote.json", 4096);
            JSONObject metadata = new JSONObject(new String(metadataBytes, StandardCharsets.UTF_8));
            long sequence = metadata.getLong("sequence");
            int sourceStream = metadata.has("sourceStream") ? metadata.getInt("sourceStream") : metadata.getInt("stream");
            if (metadata.has("stream") && metadata.getInt("stream") != sourceStream) throw new IllegalArgumentException("stream aliases differ");
            long receivedMs = metadata.getLong("receivedElapsedMs");
            if (!current.token.equals(metadata.getString("session")) || metadata.getInt("camera") != source.camera
                    || sourceStream != source.stream || metadata.getLong("generation") != source.generation
                    || !fresh(receivedMs, now)) { latest = null; return; }
            if (sequence == lastRemoteSequence) return;
            if (sequence < 1 || sequence < lastRemoteSequence) throw new IllegalArgumentException("old sequence");
            String expected = metadata.getString("jpegSha256");
            if (!expected.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("JPEG digest required");
            byte[] jpeg = read("remote.jpg", MAX_JPEG_BYTES);
            if (!expected.equals(sha256(jpeg)) || !Arrays.equals(metadataBytes, read("remote.json", 4096)))
                throw new IllegalArgumentException("remote pair changed");
            BitmapFactory.Options bounds = new BitmapFactory.Options(); bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, bounds);
            if (bounds.outWidth < 1 || bounds.outHeight < 1 || bounds.outWidth > 1280 || bounds.outHeight > 1280
                    || (long) bounds.outWidth * bounds.outHeight > MAX_PIXELS || !"image/jpeg".equals(bounds.outMimeType))
                throw new IllegalArgumentException("bounded JPEG required");
            BitmapFactory.Options options = new BitmapFactory.Options(); options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
            if (bitmap == null) throw new IllegalArgumentException("JPEG decode failed");
            if (enabled(current, SystemClock.elapsedRealtime()) && identity == source && fresh(receivedMs, SystemClock.elapsedRealtime())) {
                latest = new Latest(source, bitmap, receivedMs, sequence); lastRemoteSequence = sequence; received.incrementAndGet();
            } else bitmap.recycle();
        } catch (Exception failure) {
            rejected.incrementAndGet();
            // Malformed control is OFF even if an older session was valid.
            // remote.jpg and remote.json are individually atomic, not a single
            // transaction. A torn candidate (or transient read/decode failure)
            // is ignored; the last verified image keeps its ORIGINAL lifetime.
            if (!controlValid) disable();
        } catch (Throwable failure) {
            // VM/decoder errors are not ordinary publication races.
            latest = null; rejected.incrementAndGet();
            if (!controlValid) disable();
        } finally {
            long now = SystemClock.elapsedRealtime();
            expireLatest(now);
            if (now - lastStatusMs >= 1000 && (!pixel || controlValid)
                    && Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                lastStatusMs = now;
                try { atomic("status.json", status().toString().getBytes(StandardCharsets.UTF_8)); }
                catch (Throwable ignored) { }
            }
        }
    }

    private void requireDirectory() throws Exception {
        Path parent = directory.getParent();
        if (pixel) {
            requirePixelIdentity(parent, true, 0, 0750, "dir");
            requirePixelIdentity(directory, true, 0, 02770, "source");
            requirePixelIdentity(parent.resolve("return"), true, SYSTEM_UID, 02770, "return");
            requirePixelIdentity(parent.resolve("lease"), true, SYSTEM_UID, 0750, "lease");
            return;
        }
        if (Files.isSymbolicLink(parent) || !parent.toRealPath().equals(parent)
                || !Files.getPosixFilePermissions(parent, LinkOption.NOFOLLOW_LINKS).equals(DIR_MODE)
                || Files.isSymbolicLink(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(directory, LinkOption.NOFOLLOW_LINKS).equals(DIR_MODE))
            throw new IllegalArgumentException("private relay directory required");
    }

    private Path relayFile(String name) {
        if (!pixel) return directory.resolve(name);
        return switch (name) {
            case "session.properties" -> directory.resolveSibling("lease").resolve(name);
            case "remote.json", "remote.jpg" -> directory.resolveSibling("return").resolve(name);
            case "source.json", "source.jpg", "status.json" -> directory.resolve(name);
            default -> throw new IllegalArgumentException("unknown relay file");
        };
    }

    private static void requirePixelIdentity(Path path, boolean directory, int uid, int mode, String role)
            throws Exception {
        var stat = Os.lstat(path.toString());
        boolean shapeMatches = directory ? OsConstants.S_ISDIR(stat.st_mode) : OsConstants.S_ISREG(stat.st_mode);
        if (!shapeMatches || stat.st_uid != uid || stat.st_gid != SYSTEM_UID || (stat.st_mode & 07777) != mode)
            throw new IllegalArgumentException("invalid Pixel relay owner or mode");
        if (directory && !path.toRealPath().equals(path))
            throw new IllegalArgumentException("invalid Pixel relay path");
        String context = new String(Os.getxattr(path.toString(), "security.selinux"), StandardCharsets.UTF_8)
                .replace("\u0000", "");
        if (!context.equals("u:object_r:taku_meeting_relay_" + role + ":s0"))
            throw new IllegalArgumentException("invalid Pixel relay context");
    }

    private void requireFile(Path path) throws Exception {
        if (pixel) {
            String role = path.getParent().getFileName().toString();
            requirePixelIdentity(path, false, role.equals("source") ? 0 : SYSTEM_UID, 0640, role);
        } else if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS).equals(FILE_MODE)) {
            throw new IllegalArgumentException("private regular file required");
        }
    }

    private byte[] read(String name, int limit) throws Exception {
        Path path = relayFile(name);
        requireFile(path);
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            ByteArrayOutputStream output = new ByteArrayOutputStream(); byte[] block = new byte[4096]; int count;
            while ((count = input.read(block)) != -1) {
                if (output.size() + count > limit) throw new IllegalArgumentException("file exceeds bound");
                output.write(block, 0, count);
            }
            return output.toByteArray();
        }
    }
    private void atomic(String name, byte[] bytes) throws Exception {
        requireDirectory();
        Path destination = relayFile(name);
        if (!destination.getParent().equals(directory)) throw new IllegalArgumentException("not the producer");
        if (Files.isSymbolicLink(destination)) throw new IllegalArgumentException("symlink destination");
        Path temporary = Files.createTempFile(directory, ".effect-relay-", ".tmp", PosixFilePermissions.asFileAttribute(FILE_MODE));
        try {
            if (pixel) {
                Files.setPosixFilePermissions(temporary, PIXEL_FILE_MODE);
                requireFile(temporary);
            }
            Files.write(temporary, bytes);
            Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
    }
    private static String sha256(byte[] bytes) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder result = new StringBuilder(64);
        for (byte item : digest) result.append(String.format(java.util.Locale.ROOT, "%02x", item & 255));
        return result.toString();
    }
    public JSONObject status() {
        JSONObject result = new JSONObject();
        try {
            Session current = session; Latest remote = latest; long now = SystemClock.elapsedRealtime();
            result.put("enabled", enabled(current, now)).put("sourceExported", exported.get()).put("sourceDropped", sourceDrops.get())
                    .put("remoteReceived", received.get()).put("remoteApplied", applied.get()).put("rejected", rejected.get()).put("localFallback", fallbacks.get())
                    .put("sourceBusy", sourceBusy.get()).put("cacheFilesDeleted", cacheDeleted.get()).put("remoteAgeMs", remote == null ? -1 : Math.max(0, now - remote.receivedMs));
        } catch (Exception ignored) { }
        return result;
    }
    @Override public void close() { closed = true; disable(); worker.shutdownNow(); }
}
