// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;
import org.taku.tryon.data.FalKeyStore;

import javax.net.ssl.HttpsURLConnection;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;

/**
 * Creates one real garment photograph using the user's existing fal connection.
 * One instance owns one attempt. Call generate off the UI thread; there is no
 * automatic re-submit, fallback image, host proxy, camera access or persistence.
 */
final class MeetingLookGarmentImageClient {
    static final String MODEL = "fal-ai/flux/schnell";
    static final String SUBMIT_URL = "https://queue.fal.run/" + MODEL;
    private static final long LIMIT_MS = 60_000L;
    private static final int MAX_JSON_BYTES = 64 * 1024, MAX_DOWNLOAD_BYTES = 3 * 1024 * 1024;
    private static final String IDENTITY_CONSTRAINT = " Change clothing only. Preserve the same person's face, identity, hair, age, body shape, pose and background. Do not replace the person or transform their character.";
    private final Object lock = new Object();
    private final KeySource keys;
    private final Connections connections;
    private final Clock clock;
    private final Decoder decoder;
    private boolean used, cancelled, remoteFinished, cancelSent, submissionAttempted;
    private long deadline;
    private String cancelUrl, queueKey;
    private HttpsURLConnection active;
    private volatile int lastHttpStatus;

    interface KeySource { String get() throws Exception; }
    interface Connections { HttpsURLConnection open(String url) throws Exception; }
    interface Clock { long now(); void pause(long millis) throws InterruptedException; }
    interface Decoder { RealtimeImage decode(byte[] jpeg) throws Exception; }

    MeetingLookGarmentImageClient(Context context) {
        this(() -> new FalKeyStore(context.getApplicationContext()).get(),
                url -> (HttpsURLConnection) new URL(url).openConnection(), new Clock() {
                    public long now() { return SystemClock.elapsedRealtime(); }
                    public void pause(long millis) throws InterruptedException { Thread.sleep(millis); }
                }, MeetingLookGarmentImageClient::decode);
    }

    /** Dependency seam for host contract tests; production always uses the fixed model above. */
    MeetingLookGarmentImageClient(KeySource keys, Connections connections, Clock clock, Decoder decoder) {
        this.keys = keys; this.connections = connections; this.clock = clock; this.decoder = decoder;
    }

    static final class Failure extends Exception {
        final String code;
        final int httpStatus;
        /** A local cancellation does not prove a submitted cloud task was cancelled or refunded. */
        final boolean submitted;
        Failure(String code, int httpStatus, boolean submitted) {
            super(code); this.code = code; this.httpStatus = httpStatus; this.submitted = submitted;
        }
    }

    static final class Result implements AutoCloseable {
        final RealtimeImage image;
        /** These are the exact normalized JPEG bytes encoded in image.dataUri. */
        final byte[] jpeg;
        final String sha256, model = MODEL, source = "generated";
        private boolean closed;
        Result(RealtimeImage image, byte[] jpeg) throws Exception {
            this.image = image; this.jpeg = jpeg;
            this.sha256 = hex(MessageDigest.getInstance("SHA-256").digest(jpeg));
        }
        @Override public synchronized void close() {
            if (closed) return; closed = true; image.close(); Arrays.fill(jpeg, (byte) 0);
        }
    }

    int diagnosticHttpStatus() { return lastHttpStatus; }

    /** Generates one garment photograph via the signed-in Taku account (worker.taku.ai nano_banana). */
    Result generateViaDevkit(Context context, String title, String garmentPrompt) throws Failure {
        synchronized (lock) {
            if (used) throw failure("garment_already_used");
            used = true; deadline = clock.now() + LIMIT_MS;
        }
        RealtimeImage image = null;
        try {
            if (Looper.myLooper() != null && Looper.myLooper() == Looper.getMainLooper())
                throw failure("garment_wrong_thread");
            check();
            String prompt;
            try { prompt = imagePrompt(title, garmentPrompt); }
            catch (IllegalArgumentException invalid) { throw failure("garment_invalid_request"); }
            synchronized (lock) { submissionAttempted = true; }
            byte[] bytes;
            try { bytes = TryOnDevkitClient.generateGarment(context.getApplicationContext(), prompt); }
            catch (TryOnDevkitClient.Failure f) { throw new Failure(f.code, 0, true); }
            check();
            if (!jpegOrPng(bytes)) throw failure("garment_image_invalid");
            try { image = decodeAny(bytes); }
            catch (Exception | OutOfMemoryError invalid) { throw failure("garment_image_invalid"); }
            check();
            if (image == null || image.preview == null || image.preview.isRecycled()
                    || image.dataUri == null || !image.dataUri.startsWith("data:image/jpeg;base64,"))
                throw failure("garment_image_invalid");
            byte[] normalized = Base64.decode(image.dataUri.substring("data:image/jpeg;base64,".length()), Base64.NO_WRAP);
            if (!jpeg(normalized) || normalized.length > 350 * 1024) throw failure("garment_image_invalid");
            Result accepted = new Result(image, normalized);
            synchronized (lock) {
                check(); image = null; return accepted;
            }
        } catch (Failure expected) { throw expected; }
        catch (Exception ignored) { check(); throw failure("garment_network_failed"); }
        finally {
            if (image != null) image.close();
        }
    }

    Result generate(String title, String garmentPrompt) throws Failure {
        synchronized (lock) {
            if (used) throw failure("garment_already_used");
            used = true; deadline = clock.now() + LIMIT_MS;
        }
        RealtimeImage image = null;
        try {
            if (Looper.myLooper() != null && Looper.myLooper() == Looper.getMainLooper())
                throw failure("garment_wrong_thread");
            check();
            String prompt;
            try { prompt = imagePrompt(title, garmentPrompt); }
            catch (IllegalArgumentException invalid) { throw failure("garment_invalid_request"); }
            String key;
            try { key = keys.get(); }
            catch (Exception unavailable) { check(); throw failure("garment_missing_key"); }
            if (key == null || key.length() < 8 || key.length() > 1024 || !key.matches("[A-Za-z0-9_:.-]+"))
                throw failure("garment_missing_key");
            synchronized (lock) { queueKey = key; }
            JSONObject body = new JSONObject().put("prompt", prompt).put("num_images", 1)
                    .put("num_inference_steps", 4).put("image_size", new JSONObject().put("width", 768).put("height", 768))
                    .put("output_format", "jpeg").put("enable_safety_checker", true);
            JSONObject queued = json("POST", SUBMIT_URL, body, key);
            String id = queued.optString("request_id");
            if (!id.matches("[A-Za-z0-9_-]{1,128}")) throw failure("garment_invalid_response");
            String statusUrl = queueUrl(queued.optString("status_url"), id, "/status");
            String resultUrl = queueUrl(queued.optString("response_url"), id, "");
            String cancellation = queueUrl(queued.optString("cancel_url"), id, "/cancel");
            synchronized (lock) { cancelUrl = cancellation; }
            check();
            while (true) {
                JSONObject status = json("GET", statusUrl, null, key);
                String phase = status.optString("status");
                if (phase.equals("COMPLETED")) break;
                if (!phase.equals("IN_QUEUE") && !phase.equals("IN_PROGRESS"))
                    throw failure("garment_generation_failed");
                clock.pause(Math.min(750L, remaining())); check();
            }
            JSONObject result = json("GET", resultUrl, null, key);
            synchronized (lock) { remoteFinished = true; queueKey = null; }
            check();
            JSONArray images = result.optJSONArray("images");
            JSONArray unsafe = result.optJSONArray("has_nsfw_concepts");
            if (images == null || images.length() != 1 || result.has("error") && !result.isNull("error")
                    || unsafe != null && unsafe.length() > 0 && unsafe.optBoolean(0, false))
                throw failure("garment_invalid_response");
            String media = mediaUrl(images.getJSONObject(0).optString("url"));
            byte[] bytes = request("GET", media, null, null, MAX_DOWNLOAD_BYTES);
            check();
            if (!jpeg(bytes)) throw failure("garment_image_invalid");
            try { image = decoder.decode(bytes); }
            catch (Exception | OutOfMemoryError invalid) { throw failure("garment_image_invalid"); }
            check();
            if (image == null || image.preview == null || image.preview.isRecycled()
                    || image.dataUri == null || !image.dataUri.startsWith("data:image/jpeg;base64,"))
                throw failure("garment_image_invalid");
            byte[] normalized = Base64.decode(image.dataUri.substring("data:image/jpeg;base64,".length()), Base64.NO_WRAP);
            if (!jpeg(normalized) || normalized.length > 350 * 1024) throw failure("garment_image_invalid");
            Result accepted = new Result(image, normalized);
            synchronized (lock) {
                check(); image = null; return accepted;
            }
        } catch (Failure expected) { throw expected; }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw failure("garment_cancelled"); }
        catch (Exception ignored) { check(); throw failure("garment_network_failed"); }
        finally {
            if (image != null) image.close();
            synchronized (lock) {
                if (cancelled || !remoteFinished) requestCloudCancel();
                if (remoteFinished || cancelUrl == null) queueKey = null;
            }
        }
    }

    /** Disconnects local I/O immediately; asks the known queue job to cancel once, without resubmission. */
    void cancel() {
        HttpsURLConnection connection;
        synchronized (lock) { cancelled = true; connection = active; requestCloudCancel(); }
        disconnect(connection);
    }

    private void requestCloudCancel() {
        if (cancelSent || remoteFinished || cancelUrl == null || queueKey == null) return;
        cancelSent = true;
        final String destination = cancelUrl, key = queueKey; queueKey = null;
        Thread cleanup = new Thread(() -> {
            HttpsURLConnection connection = null;
            try {
                connection = connections.open(destination); connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(3000); connection.setReadTimeout(3000); connection.setRequestMethod("PUT");
                connection.setRequestProperty("Authorization", "Key " + key);
                connection.getResponseCode(); // Never read or expose a cancellation response body.
            } catch (Exception ignored) { }
            finally { disconnect(connection); }
        }, "meeting-look-garment-cancel");
        cleanup.setDaemon(true); cleanup.start();
    }

    private JSONObject json(String method, String url, JSONObject body, String key) throws Exception {
        byte[] response = request(method, url, body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8), key, MAX_JSON_BYTES);
        try {
            JSONTokener parser = new JSONTokener(new String(response, StandardCharsets.UTF_8));
            Object value = parser.nextValue(); if (!(value instanceof JSONObject) || parser.nextClean() != 0) throw new IllegalArgumentException();
            return (JSONObject) value;
        } catch (Exception invalid) { throw failure("garment_invalid_response"); }
    }

    private byte[] request(String method, String url, byte[] body, String key, int maximum) throws Exception {
        check(); HttpsURLConnection connection = connections.open(url);
        try {
            synchronized (lock) { check(); active = connection; }
            connection.setInstanceFollowRedirects(false); connection.setConnectTimeout((int) Math.min(10_000L, remaining()));
            connection.setReadTimeout((int) Math.min(15_000L, remaining())); connection.setRequestMethod(method);
            if (key != null) connection.setRequestProperty("Authorization", "Key " + key);
            connection.setRequestProperty("Accept", key == null ? "image/jpeg" : "application/json");
            if (body != null) {
                connection.setDoOutput(true); connection.setFixedLengthStreamingMode(body.length);
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setRequestProperty("X-Fal-No-Retry", "1");
                connection.setRequestProperty("X-Fal-Request-Start-Timeout", "45");
                synchronized (lock) { submissionAttempted = true; }
                try (OutputStream out = connection.getOutputStream()) { check(); out.write(body); }
            }
            check(); int status = connection.getResponseCode(); lastHttpStatus = status; check();
            if (status < 200 || status >= 300) throw failure(status == 401 || status == 403 ? "garment_auth_failed"
                    : status == 402 ? "garment_balance_required" : status == 429 ? "garment_rate_limited" : "garment_http_failed");
            if (connection.getContentLengthLong() > maximum) throw failure("garment_invalid_response");
            try (InputStream in = connection.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192]; int count;
                while ((count = in.read(buffer)) != -1) {
                    check(); if (out.size() + count > maximum) throw failure("garment_invalid_response"); out.write(buffer, 0, count);
                }
                check(); return out.toByteArray();
            }
        } finally {
            synchronized (lock) { if (active == connection) active = null; }
            disconnect(connection);
        }
    }

    static String imagePrompt(String title, String garmentPrompt) {
        if (title == null || title.isBlank() || title.length() > 100 || title.indexOf('\0') >= 0
                || garmentPrompt == null || garmentPrompt.isBlank() || garmentPrompt.length() > 1000 || garmentPrompt.indexOf('\0') >= 0)
            throw new IllegalArgumentException("garment_invalid_request");
        String clothing = garmentPrompt.endsWith(IDENTITY_CONSTRAINT)
                ? garmentPrompt.substring(0, garmentPrompt.length() - IDENTITY_CONSTRAINT.length()).trim() : garmentPrompt.trim();
        if (clothing.isEmpty()) throw new IllegalArgumentException("garment_invalid_request");
        return "Create one realistic studio fashion product photograph of the complete outfit described below. "
                + "Arrange only the garments and accessories as a neat flat lay on a plain warm-white background. "
                + "Show the colors, materials and cut clearly. No human model, person, body, face, mannequin, typography, logo or text. "
                + "This is a clothing reference photograph, not a portrait or a scene. "
                + "Outfit name: " + title.trim() + ". Clothing description: " + clothing;
    }

    static String queueUrl(String value, String id, String suffix) throws Failure {
        try {
            URI uri = new URI(value);
            String path = uri.getRawPath();
            if (!id.matches("[A-Za-z0-9_-]{1,128}") || !"https".equals(uri.getScheme()) || !"queue.fal.run".equals(uri.getHost()) || uri.getPort() != -1
                    || uri.getUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || !path.equals("/fal-ai/flux/requests/" + id + suffix)) throw new IllegalArgumentException();
            return uri.toASCIIString();
        } catch (Exception invalid) { throw new Failure("garment_invalid_response", 0, true); }
    }

    static String mediaUrl(String value) throws Failure {
        try {
            URI uri = new URI(value); String host = uri.getHost();
            if (!"https".equals(uri.getScheme()) || host == null || !(host.equals("fal.media") || host.endsWith(".fal.media"))
                    || uri.getPort() != -1 || uri.getUserInfo() != null || uri.getRawFragment() != null || uri.getRawPath().isEmpty())
                throw new IllegalArgumentException();
            return uri.toASCIIString();
        } catch (Exception invalid) { throw new Failure("garment_invalid_response", 0, true); }
    }

    private static RealtimeImage decodeAny(byte[] bytes) throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options(); bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        if ((!"image/jpeg".equals(bounds.outMimeType) && !"image/png".equals(bounds.outMimeType))
                || bounds.outWidth < 64 || bounds.outHeight < 64
                || bounds.outWidth > 4096 || bounds.outHeight > 4096
                || (long) bounds.outWidth * bounds.outHeight > 16_000_000L)
            throw new IllegalArgumentException();
        Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        if (bitmap == null) throw new IllegalArgumentException();
        try { return RealtimeImage.fromBitmap(bitmap); }
        finally { if (!bitmap.isRecycled()) bitmap.recycle(); }
    }

    private static boolean jpegOrPng(byte[] bytes) {
        if (jpeg(bytes)) return true;
        return bytes != null && bytes.length >= 8 && bytes[0] == (byte) 0x89
                && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G';
    }

    private static RealtimeImage decode(byte[] bytes) throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options(); bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        if (!"image/jpeg".equals(bounds.outMimeType) || bounds.outWidth < 64 || bounds.outHeight < 64
                || bounds.outWidth > 2048 || bounds.outHeight > 2048 || (long) bounds.outWidth * bounds.outHeight > 4_000_000L)
            throw new IllegalArgumentException();
        Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        if (bitmap == null) throw new IllegalArgumentException();
        try { return RealtimeImage.fromBitmap(bitmap); }
        finally { if (!bitmap.isRecycled()) bitmap.recycle(); }
    }

    private long remaining() throws Failure { long left = deadline - clock.now(); if (left <= 0) throw failure("garment_timeout"); return left; }
    private void check() throws Failure {
        synchronized (lock) {
            if (cancelled || Thread.currentThread().isInterrupted()) throw failure("garment_cancelled");
            remaining();
        }
    }
    private Failure failure(String code) { return new Failure(code, lastHttpStatus, submissionAttempted); }
    private static boolean jpeg(byte[] bytes) { return bytes != null && bytes.length >= 4 && (bytes[0] & 255) == 255 && (bytes[1] & 255) == 216 && (bytes[2] & 255) == 255; }
    private static String hex(byte[] bytes) { StringBuilder out = new StringBuilder(); for (byte b : bytes) out.append(String.format(java.util.Locale.ROOT, "%02x", b & 255)); return out.toString(); }
    private static void disconnect(HttpsURLConnection value) { if (value != null) try { value.disconnect(); } catch (Exception ignored) { } }
}
