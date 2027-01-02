// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.SystemClock;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONObject;

/** One explicitly authorized screenshot preparation. No camera, disk, logs or raw-image fallback. */
final class TikTokReferenceMatting {
    private static final String QUEUE = "https://queue.fal.run";
    private static final String PORTRAIT_APP = "/fal-ai/birefnet", GARMENT_APP = "/fal-ai/sam-3";
    static final int MAX_INPUT = 3 * 1024 * 1024;
    static final int WIDTH = 768, HEIGHT = 1024, MAX_RESULT = 320 * 1024;
    private static final int MAX_JSON = 128 * 1024;
    private static final int MAX_IMAGE = 8 * 1024 * 1024;
    private static final long MAX_WORK_MS = 90_000;
    private TikTokReferenceMatting() {}

    /** Caller owns its input; the returned white-background JPEG is owned by the caller. */
    static byte[] prepare(byte[] screenshotJpeg, String falKey, long deadlineElapsedMs) throws IOException {
        return prepare(screenshotJpeg, falKey, deadlineElapsedMs, "com.zhiliaoapp.musically");
    }

    static byte[] prepare(byte[] screenshotJpeg, String falKey, long deadlineElapsedMs, String sourcePackage) throws IOException {
        return prepare(screenshotJpeg, falKey, deadlineElapsedMs, sourcePackage, null);
    }

    /** Segment the selected garment within the LIVE observer's tight crop. */
    static byte[] prepareLiveGarment(byte[] croppedJpeg, String garment, String falKey, long deadlineElapsedMs)
            throws IOException {
        return prepare(croppedJpeg, falKey, deadlineElapsedMs, null, garment);
    }

    /** Portrait matting via Taku DevKit (/service/fal_birefnet/matting) using the signed-in Taku account. */
    static byte[] prepareViaDevkit(Context context, byte[] screenshotJpeg, long deadlineElapsedMs, String sourcePackage)
            throws IOException {
        return prepareDevkit(context, screenshotJpeg, deadlineElapsedMs, sourcePackage, null);
    }

    /** Garment segmentation via Taku DevKit (/service/fal_sam3/segment) using the signed-in Taku account. */
    static byte[] prepareLiveGarmentViaDevkit(Context context, byte[] croppedJpeg, String garment, long deadlineElapsedMs)
            throws IOException {
        return prepareDevkit(context, croppedJpeg, deadlineElapsedMs, null, garment);
    }

    private static byte[] prepareDevkit(Context context, byte[] source, long deadlineElapsedMs,
            String sourcePackage, String garment) throws IOException {
        long deadline = Math.min(deadlineElapsedMs, SystemClock.elapsedRealtime() + MAX_WORK_MS);
        boolean liveGarment = garment != null;
        byte[] cropped = null, maskBytes = null;
        try {
            check(deadline);
            if (liveGarment) {
                BitmapFactory.Options bounds = jpegBounds(source);
                if (bounds.outWidth < 128 || bounds.outHeight < 128
                        || Math.max(bounds.outWidth, bounds.outHeight) > 1920)
                    throw failure("matting_invalid_reference");
                cropped = source;
            } else {
                cropped = cropScreenshot(source, deadline, sourcePackage);
            }
            check(deadline);
            maskBytes = TryOnDevkitClient.matteReference(context, liveGarment ? "garment" : "portrait", cropped, garment);
            check(deadline);
            return composeWhite(maskBytes, deadline);
        } catch (TryOnDevkitClient.Failure f) {
            throw failure(f.code);
        } catch (IOException failure) {
            throw failure;
        } catch (Exception | OutOfMemoryError invalid) {
            throw failure("matting_failed");
        } finally {
            if (cropped != null && cropped != source) Arrays.fill(cropped, (byte) 0);
            if (maskBytes != null) Arrays.fill(maskBytes, (byte) 0);
        }
    }

    private static byte[] prepare(byte[] source, String falKey, long deadlineElapsedMs,
            String sourcePackage, String garment) throws IOException {
        long deadline = Math.min(deadlineElapsedMs, SystemClock.elapsedRealtime() + MAX_WORK_MS);
        boolean liveGarment = garment != null;
        String app = liveGarment ? GARMENT_APP : PORTRAIT_APP;
        String endpoint = app + (liveGarment ? "/image" : "/v2");
        String cancel = null;
        boolean completed = false;
        byte[] cropped = null, body = null, maskBytes = null;
        try {
            check(deadline);
            if (falKey == null || falKey.length() < 8 || falKey.length() > 1024
                    || !falKey.matches("[A-Za-z0-9_:.-]+")) throw failure("matting_key_required");
            if (liveGarment) {
                BitmapFactory.Options bounds = jpegBounds(source);
                if (bounds.outWidth < 128 || bounds.outHeight < 128
                        || Math.max(bounds.outWidth, bounds.outHeight) > 1920)
                    throw failure("matting_invalid_reference");
                cropped = source;
            } else {
                cropped = cropScreenshot(source, deadline, sourcePackage);
            }
            JSONObject input = new JSONObject();
            input.put("image_url", "data:image/jpeg;base64," + Base64.encodeToString(cropped, Base64.NO_WRAP));
            input.put("output_format", "png");
            input.put("sync_mode", false);
            if (liveGarment) {
                input.put("prompt", garment);
                input.put("apply_mask", true);
                input.put("return_multiple_masks", false);
                input.put("max_masks", 1);
            } else {
                input.put("model", "Portrait"); input.put("operating_resolution", "1024x1024");
                input.put("output_mask", false); input.put("refine_foreground", true); input.put("mask_only", false);
            }
            body = input.toString().getBytes(StandardCharsets.UTF_8);
            check(deadline);
            // Exactly one submission. An ambiguous network failure is never retried as a new paid job.
            JSONObject submitted = json("POST", QUEUE + endpoint, falKey, body, deadline);
            String id = submitted.optString("request_id", "");
            if (!id.matches("[A-Za-z0-9_-]{8,128}")) throw failure("matting_invalid_response");
            String status = queueUrl(submitted.optString("status_url", ""), app, endpoint, id, "/status");
            String result = queueUrl(submitted.optString("response_url", ""), app, endpoint, id, "");
            cancel = queueUrl(submitted.optString("cancel_url", ""), app, endpoint, id, "/cancel");
            while (true) {
                check(deadline);
                JSONObject progress = json("GET", status, falKey, null, deadline);
                String phase = progress.optString("status", "");
                if ("COMPLETED".equals(phase)) { completed = true; break; }
                if (!"IN_QUEUE".equals(phase) && !"IN_PROGRESS".equals(phase))
                    throw failure("matting_cloud_failed");
                pause(deadline);
            }
            JSONObject resultBody = json("GET", result, falKey, null, deadline);
            JSONObject image = resultBody.optJSONObject("image");
            if (liveGarment) {
                JSONArray masks = resultBody.optJSONArray("masks");
                if (masks == null || masks.length() != 1) throw failure("matting_missing_foreground");
                image = masks.optJSONObject(0);
            }
            if (image == null || !"image/png".equals(image.optString("content_type", "")))
                throw failure("matting_invalid_result");
            String media = mediaUrl(image.optString("url", ""));
            // Media requests never receive the fal credential, including after redirects (which are rejected).
            maskBytes = request("GET", media, null, null, MAX_IMAGE, deadline);
            check(deadline);
            return composeWhite(maskBytes, deadline);
        } catch (IOException failure) {
            // These IOExceptions contain only fixed local codes, never URLs, provider bodies or credentials.
            throw failure;
        } catch (Exception | OutOfMemoryError invalid) {
            throw failure("matting_failed");
        } finally {
            if (!completed && cancel != null) cancelPending(cancel, falKey);
            if (cropped != null && cropped != source) Arrays.fill(cropped, (byte) 0);
            if (body != null) Arrays.fill(body, (byte) 0);
            if (maskBytes != null) Arrays.fill(maskBytes, (byte) 0);
        }
    }

    /** Calibrated to the reviewed 1080x2424 TikTok frame; other apps trim only system bars. */
    static int[] cropBounds(int width, int height) throws IOException {
        return cropBounds(width, height, "com.zhiliaoapp.musically");
    }

    static int[] cropBounds(int width, int height, String sourcePackage) throws IOException {
        if (width < 240 || height < 240 || width > 4096 || height > 4096
                || (long) width * height > 8_000_000L)
            throw failure("matting_unsupported_screen");
        boolean tiktok = "com.zhiliaoapp.musically".equals(sourcePackage)
                || "com.ss.android.ugc.trill".equals(sourcePackage);
        if (tiktok) {
            if (height < 480 || height < width * 1.6 || height > width * 2.8)
                throw failure("matting_unsupported_screen");
            int right = Math.min(width, (int) Math.floor(width * (930.0 / 1080.0)));
            int top = (int) Math.ceil(height * (576.0 / 2424.0));
            int bottom = (int) Math.floor(height * (1657.0 / 2424.0));
            if (right < 160 || bottom - top < 160) throw failure("matting_unsupported_screen");
            return new int[] {0, top, right, bottom};
        }
        int top = (int) Math.ceil(height * 0.06);
        int bottom = (int) Math.floor(height * 0.94);
        if (bottom - top < 160) return new int[] {0, 0, width, height};
        return new int[] {0, top, width, bottom};
    }

    private static BitmapFactory.Options jpegBounds(byte[] source) throws IOException {
        if (source == null || source.length < 4 || source.length > MAX_INPUT
                || source[0] != (byte) 0xff || source[1] != (byte) 0xd8)
            throw failure("matting_invalid_reference");
        BitmapFactory.Options bounds = new BitmapFactory.Options(); bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(source, 0, source.length, bounds);
        if (!"image/jpeg".equals(bounds.outMimeType)) throw failure("matting_invalid_reference");
        return bounds;
    }

    private static byte[] cropScreenshot(byte[] source, long deadline, String sourcePackage) throws IOException {
        BitmapFactory.Options bounds = jpegBounds(source);
        int[] box = cropBounds(bounds.outWidth, bounds.outHeight, sourcePackage);
        Bitmap bitmap = null, crop = null;
        try {
            check(deadline);
            BitmapFactory.Options options = new BitmapFactory.Options(); options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            bitmap = BitmapFactory.decodeByteArray(source, 0, source.length, options);
            if (bitmap == null) throw failure("matting_invalid_reference");
            crop = Bitmap.createBitmap(bitmap, box[0], box[1], box[2] - box[0], box[3] - box[1]);
            check(deadline);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            if (!crop.compress(Bitmap.CompressFormat.JPEG, 92, bytes) || bytes.size() > MAX_INPUT)
                throw failure("matting_invalid_reference");
            return bytes.toByteArray();
        } finally {
            if (crop != null && crop != bitmap) crop.recycle();
            if (bitmap != null) bitmap.recycle();
        }
    }

    private static byte[] composeWhite(byte[] png, long deadline) throws IOException {
        if (png.length < 8 || png[0] != (byte) 0x89 || png[1] != 'P' || png[2] != 'N' || png[3] != 'G')
            throw failure("matting_invalid_result");
        BitmapFactory.Options bounds = new BitmapFactory.Options(); bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(png, 0, png.length, bounds);
        if (!"image/png".equals(bounds.outMimeType) || bounds.outWidth < 32 || bounds.outHeight < 32
                || bounds.outWidth > 4096 || bounds.outHeight > 4096
                || (long) bounds.outWidth * bounds.outHeight > 8_000_000L)
            throw failure("matting_invalid_result");
        Bitmap bitmap = null, white = null;
        int[] row = null;
        try {
            check(deadline);
            BitmapFactory.Options options = new BitmapFactory.Options(); options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            bitmap = BitmapFactory.decodeByteArray(png, 0, png.length, options);
            if (bitmap == null || !bitmap.hasAlpha()) throw failure("matting_missing_foreground");
            int width = bitmap.getWidth(), height = bitmap.getHeight();
            int left = width, top = height, right = 0, bottom = 0;
            long foreground = 0, transparent = 0;
            row = new int[width];
            for (int y = 0; y < height; y++) {
                if ((y & 31) == 0) check(deadline);
                bitmap.getPixels(row, 0, width, 0, y, width, 1);
                for (int x = 0; x < width; x++) {
                    int alpha = row[x] >>> 24;
                    if (alpha > 16) { foreground++; left = Math.min(left, x); right = Math.max(right, x + 1);
                        top = Math.min(top, y); bottom = Math.max(bottom, y + 1); }
                    else transparent++;
                }
            }
            long pixels = (long) width * height;
            if (foreground < pixels / 50 || transparent < pixels / 100 || right <= left || bottom <= top)
                throw failure("matting_missing_foreground");
            white = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(white); canvas.drawColor(Color.WHITE);
            float scale = Math.min(1f, Math.min((WIDTH - 64f) / (right - left), (HEIGHT - 64f) / (bottom - top)));
            float outputWidth = (right - left) * scale, outputHeight = (bottom - top) * scale;
            float x = (WIDTH - outputWidth) / 2f, y = (HEIGHT - outputHeight) / 2f;
            canvas.drawBitmap(bitmap, new Rect(left, top, right, bottom),
                    new RectF(x, y, x + outputWidth, y + outputHeight), new Paint(Paint.FILTER_BITMAP_FLAG));
            check(deadline);
            ByteArrayOutputStream encoded = new ByteArrayOutputStream();
            if (!white.compress(Bitmap.CompressFormat.JPEG, 92, encoded) || encoded.size() > MAX_RESULT)
                throw failure("matting_result_too_large");
            check(deadline);
            return encoded.toByteArray();
        } finally {
            if (row != null) Arrays.fill(row, 0);
            if (bitmap != null) bitmap.recycle();
            if (white != null) white.recycle();
        }
    }

    private static String queueUrl(String raw, String app, String endpoint, String id, String suffix) throws IOException {
        URI uri = checkedUri(raw);
        String expected = app + "/requests/" + id + suffix;
        String versioned = endpoint + "/requests/" + id + suffix;
        if (!"queue.fal.run".equals(uri.getHost()) || uri.getRawQuery() != null
                || !(expected.equals(uri.getRawPath()) || versioned.equals(uri.getRawPath())))
            throw failure("matting_invalid_response");
        return raw;
    }

    static String mediaUrl(String raw) throws IOException {
        URI uri = checkedUri(raw); String host = uri.getHost();
        if (!("fal.media".equals(host) || host != null && host.endsWith(".fal.media")))
            throw failure("matting_invalid_result");
        return raw;
    }

    private static URI checkedUri(String raw) throws IOException {
        try {
            URI uri = new URI(raw);
            if (raw.length() > 4096 || !"https".equals(uri.getScheme()) || uri.getHost() == null
                    || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                    || uri.getPort() != -1 && uri.getPort() != 443)
                throw failure("matting_invalid_response");
            return uri;
        } catch (Exception malformed) { throw failure("matting_invalid_response"); }
    }

    private static JSONObject json(String method, String url, String key, byte[] body, long deadline) throws IOException {
        byte[] bytes = request(method, url, key, body, MAX_JSON, deadline);
        try { return new JSONObject(new String(bytes, StandardCharsets.UTF_8)); }
        catch (Exception malformed) { throw failure("matting_invalid_response"); }
        finally { Arrays.fill(bytes, (byte) 0); }
    }

    private static byte[] request(String method, String raw, String key, byte[] body, int limit, long deadline) throws IOException {
        HttpsURLConnection connection = null;
        Thread watcher = null;
        AtomicBoolean finished = new AtomicBoolean();
        try {
            check(deadline);
            URI uri = checkedUri(raw);
            if (key != null && !"queue.fal.run".equals(uri.getHost())) throw failure("matting_invalid_response");
            connection = (HttpsURLConnection) new URL(raw).openConnection();
            connection.setInstanceFollowRedirects(false); connection.setUseCaches(false);
            connection.setRequestMethod(method);
            connection.setConnectTimeout(timeout(deadline)); connection.setReadTimeout(timeout(deadline));
            connection.setRequestProperty("Cache-Control", "no-store");
            final HttpsURLConnection owned = connection;
            final Thread owner = Thread.currentThread();
            // HttpURLConnection has no write timeout; close this operation's connection on
            // deadline/interruption as well as checking every read, encode and poll boundary.
            watcher = new Thread(() -> {
                try {
                    while (!finished.get()) {
                        if (owner.isInterrupted() || SystemClock.elapsedRealtime() >= deadline) {
                            owned.disconnect(); return;
                        }
                        Thread.sleep(75);
                    }
                } catch (InterruptedException done) { /* Normal request teardown. */ }
            }, "tryon-matting-network-deadline");
            watcher.setDaemon(true); watcher.start();
            if (key != null) connection.setRequestProperty("Authorization", "Key " + key);
            if (body != null) {
                connection.setDoOutput(true); connection.setFixedLengthStreamingMode(body.length);
                connection.setRequestProperty("Content-Type", "application/json");
                try (OutputStream output = connection.getOutputStream()) {
                    for (int offset = 0; offset < body.length; offset += 16384) {
                        check(deadline); output.write(body, offset, Math.min(16384, body.length - offset));
                    }
                }
            }
            check(deadline);
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) throw failure("matting_http_failed");
            if (connection.getContentLengthLong() > limit) throw failure("matting_response_too_large");
            try (InputStream input = connection.getInputStream(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[16384];
                try {
                    int count;
                    while (true) {
                        check(deadline); connection.setReadTimeout(timeout(deadline)); count = input.read(buffer);
                        if (count < 0) break;
                        if ((long) output.size() + count > limit) throw failure("matting_response_too_large");
                        output.write(buffer, 0, count);
                    }
                    check(deadline); return output.toByteArray();
                } finally { Arrays.fill(buffer, (byte) 0); }
            }
        } catch (IOException error) {
            if (Thread.currentThread().isInterrupted()) throw failure("matting_cancelled");
            if (SystemClock.elapsedRealtime() >= deadline) throw failure("matting_deadline");
            // No upstream URL, body or exception is exposed through a failure cause.
            String code = error.getMessage();
            throw failure(code != null && code.matches("matting_[a-z_]+") ? code : "matting_network_failed");
        } catch (Exception invalid) { throw failure("matting_network_failed"); }
        finally {
            finished.set(true); if (watcher != null) watcher.interrupt();
            if (connection != null) connection.disconnect();
        }
    }

    private static void cancelPending(String url, String key) {
        // The job already exists. Give its cancellation a small separate cleanup budget,
        // even when the operation was interrupted or ran out of preparation time.
        boolean interrupted = Thread.interrupted();
        try { request("PUT", url, key, null, MAX_JSON, SystemClock.elapsedRealtime() + 1500); }
        catch (IOException ignored) {}
        finally { if (interrupted) Thread.currentThread().interrupt(); }
    }
    private static int timeout(long deadline) throws IOException {
        check(deadline); return (int) Math.max(1, Math.min(5000, deadline - SystemClock.elapsedRealtime()));
    }
    private static void pause(long deadline) throws IOException {
        check(deadline);
        try { Thread.sleep(Math.min(600, Math.max(1, deadline - SystemClock.elapsedRealtime()))); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw failure("matting_cancelled"); }
    }
    private static void check(long deadline) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw failure("matting_cancelled");
        if (SystemClock.elapsedRealtime() >= deadline) throw failure("matting_deadline");
    }
    private static IOException failure(String code) { return new IOException(code); }
}
