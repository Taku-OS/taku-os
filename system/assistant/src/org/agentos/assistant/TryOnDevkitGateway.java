// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.agentos.assistant;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Set;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

/**
 * User-authenticated Taku Worker client for Try-On DevKit realtime leases and image services.
 * The Supabase JWT never leaves org.agentos.assistant and is never sent to external media hosts.
 */
final class TryOnDevkitGateway {
    static final int MAX_JSON_BYTES = 128 * 1024;
    static final int MAX_GARMENT_IMAGE_BYTES = 3 * 1024 * 1024;
    static final int MAX_MATTING_INPUT_BYTES = 3 * 1024 * 1024;
    static final int MAX_MATTING_IMAGE_BYTES = 8 * 1024 * 1024;
    private static final Set<String> CAPABILITIES = Set.of("xmax-realtime", "fal-lucy2-vton", "fal-lucy-2-6");
    private static final String UUID_REGEX = "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";
    private static final String REQUEST_ID_REGEX = "[A-Za-z0-9._:~-]{1,240}";

    interface TokenSource {
        String accountSubject();
        String accessToken(boolean forceRefresh) throws Exception;
    }

    interface HttpTransport {
        HttpResponse send(String method, String url, String bearerToken, String requestId,
                byte[] body, int connectTimeoutMs, int readTimeoutMs, int maxBytes) throws IOException;
    }

    static final class HttpResponse {
        final int status;
        final byte[] body;
        HttpResponse(int status, byte[] body) {
            this.status = status;
            this.body = body == null ? new byte[0] : body;
        }
    }

    static final class Failure extends Exception {
        final String code;
        Failure(String code) {
            super(code);
            this.code = code;
        }
    }

    static final class SessionLease {
        final String leaseId;
        final String capabilityId;
        final String ephemeralToken;
        final String authMode;
        final String upstreamEndpoint;
        final String pricingMode;
        final int maxDurationSeconds;

        SessionLease(String leaseId, String capabilityId, String ephemeralToken, String authMode,
                String upstreamEndpoint, String pricingMode, int maxDurationSeconds) {
            this.leaseId = leaseId;
            this.capabilityId = capabilityId;
            this.ephemeralToken = ephemeralToken;
            this.authMode = authMode;
            this.upstreamEndpoint = upstreamEndpoint;
            this.pricingMode = pricingMode;
            this.maxDurationSeconds = maxDurationSeconds;
        }
    }

    private final String workerUrl;
    private final TokenSource tokens;
    private final HttpTransport http;

    TryOnDevkitGateway(Context context) {
        this(TakuAccountClient.DEFAULT_WORKER_URL, authTokenSource(context.getApplicationContext()),
                new UrlConnectionTransport());
    }

    TryOnDevkitGateway(String workerUrl, TokenSource tokens, HttpTransport http) {
        this.workerUrl = workerUrl.endsWith("/") ? workerUrl.substring(0, workerUrl.length() - 1) : workerUrl;
        this.tokens = tokens;
        this.http = http;
    }

    private static TokenSource authTokenSource(Context appContext) {
        return new TokenSource() {
            @Override public String accountSubject() {
                try { return TakuAuthManager.get(appContext).getLocalAccountSubject(); }
                catch (Exception unavailable) { return null; }
            }
            @Override public String accessToken(boolean forceRefresh) throws Exception {
                return TakuAuthManager.get(appContext).getValidAccessToken(forceRefresh);
            }
        };
    }

    boolean isSignedIn() {
        String subject = tokens.accountSubject();
        return subject != null && !subject.isBlank();
    }

    SessionLease startSession(String capabilityId, String region, String requestId) throws Failure {
        if (capabilityId == null || !CAPABILITIES.contains(capabilityId)) {
            throw new Failure("invalid_request");
        }
        String cleanRequestId = (requestId == null || requestId.isBlank()) ? UUID.randomUUID().toString() : requestId.trim();
        if (!cleanRequestId.matches(REQUEST_ID_REGEX)) {
            throw new Failure("invalid_request");
        }
        String cleanRegion = null;
        if (region != null && !region.isBlank()) {
            if (!"global".equals(region) && !"china".equals(region)) {
                throw new Failure("invalid_request");
            }
            if ("xmax-realtime".equals(capabilityId)) {
                cleanRegion = region;
            }
        }
        try {
            JSONObject payload = new JSONObject();
            payload.put("capabilityId", capabilityId);
            payload.put("requestId", cleanRequestId);
            if (cleanRegion != null) payload.put("region", cleanRegion);
            JSONObject reply = postJson("/devkit/v1/realtime/sessions", payload, cleanRequestId, 10_000, 15_000);
            String leaseId = requireString(reply, "leaseId", 64);
            if (!leaseId.matches(UUID_REGEX)) throw new Failure("taku_service_unavailable");
            String ephemeralToken = requireString(reply, "ephemeralToken", 4096);
            String authMode = reply.optString("authMode", "").trim();
            String upstreamEndpoint = reply.optString("upstreamEndpoint", "").trim();
            String pricingMode = reply.optString("pricingMode", "").trim();
            int maxDuration = reply.optInt("maxDurationSeconds", 60);
            if (maxDuration < 1) maxDuration = 1;
            if (maxDuration > 600) maxDuration = 600;
            return new SessionLease(leaseId, capabilityId, ephemeralToken, authMode,
                    upstreamEndpoint, pricingMode, maxDuration);
        } catch (Failure expected) {
            throw expected;
        } catch (Exception malformed) {
            throw new Failure("taku_service_unavailable");
        }
    }

    boolean completeSession(String leaseId, String status, int reportedDurationSeconds) {
        if (leaseId == null || !leaseId.matches(UUID_REGEX)) return false;
        if (!"completed".equals(status) && !"connect_failed".equals(status)) return false;
        int duration = Math.max(0, Math.min(reportedDurationSeconds, 600));
        try {
            JSONObject payload = new JSONObject();
            payload.put("status", status);
            payload.put("reportedDurationSeconds", duration);
            HttpResponse resp = sendWithAuthRetry("POST",
                    workerUrl + "/devkit/v1/realtime/sessions/" + leaseId + "/complete",
                    UUID.randomUUID().toString(),
                    payload.toString().getBytes(StandardCharsets.UTF_8),
                    8_000, 10_000, MAX_JSON_BYTES);
            return (resp.status >= 200 && resp.status < 300)
                    || resp.status == 404 || resp.status == 409 || resp.status == 410;
        } catch (Exception ignored) {
            return false;
        }
    }

    byte[] generateGarment(String prompt) throws Failure {
        if (prompt == null || prompt.isBlank() || prompt.length() > 2000 || prompt.indexOf('\0') >= 0) {
            throw new Failure("invalid_request");
        }
        try {
            JSONObject payload = new JSONObject();
            payload.put("prompt", prompt.trim());
            payload.put("num_images", 1);
            payload.put("output_format", "jpeg");
            JSONObject reply = postJson("/service/nano_banana/text_to_image/generate", payload,
                    UUID.randomUUID().toString(), 10_000, 60_000);
            String imageUrl = extractImageUrl(reply);
            String safeUrl = validatedMediaUrl(imageUrl);
            HttpResponse media = http.send("GET", safeUrl, null, null, null, 10_000, 25_000, MAX_GARMENT_IMAGE_BYTES);
            if (media.status < 200 || media.status >= 300 || media.body.length < 16) {
                throw new Failure("taku_service_unavailable");
            }
            return media.body;
        } catch (Failure expected) {
            throw expected;
        } catch (IOException network) {
            throw new Failure("taku_service_unavailable");
        } catch (Exception malformed) {
            throw new Failure("taku_service_unavailable");
        }
    }

    byte[] matteReference(String mode, byte[] croppedJpeg, String garment) throws Failure {
        boolean liveGarment = "garment".equals(mode);
        if (!liveGarment && !"portrait".equals(mode)) throw new Failure("invalid_request");
        if (croppedJpeg == null || croppedJpeg.length < 4 || croppedJpeg.length > MAX_MATTING_INPUT_BYTES
                || croppedJpeg[0] != (byte) 0xff || croppedJpeg[1] != (byte) 0xd8) {
            throw new Failure("invalid_request");
        }
        if (liveGarment && (garment == null || garment.isBlank() || garment.length() > 500 || garment.indexOf('\0') >= 0)) {
            throw new Failure("invalid_request");
        }
        try {
            JSONObject payload = new JSONObject();
            payload.put("image_url", "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(croppedJpeg));
            payload.put("output_format", "png");
            payload.put("sync_mode", false);
            String path;
            if (liveGarment) {
                path = "/service/fal_sam3/segment";
                payload.put("prompt", garment.trim());
                payload.put("apply_mask", true);
                payload.put("return_multiple_masks", false);
                payload.put("max_masks", 1);
            } else {
                path = "/service/fal_birefnet/matting";
                payload.put("model", "Portrait");
                payload.put("operating_resolution", "1024x1024");
                payload.put("output_mask", false);
                payload.put("refine_foreground", true);
                payload.put("mask_only", false);
            }
            JSONObject reply = postJson(path, payload, UUID.randomUUID().toString(), 10_000, 45_000);
            JSONObject image = liveGarment ? firstMask(reply) : reply.optJSONObject("image");
            if (image == null) throw new Failure("taku_service_unavailable");
            String safeUrl = validatedMediaUrl(image.optString("url", ""));
            HttpResponse media = http.send("GET", safeUrl, null, null, null, 10_000, 25_000, MAX_MATTING_IMAGE_BYTES);
            if (media.status < 200 || media.status >= 300 || media.body.length < 16) {
                throw new Failure("taku_service_unavailable");
            }
            return media.body;
        } catch (Failure expected) {
            throw expected;
        } catch (IOException network) {
            throw new Failure("taku_service_unavailable");
        } catch (Exception malformed) {
            throw new Failure("taku_service_unavailable");
        }
    }

    private JSONObject postJson(String path, JSONObject payload, String requestId,
            int connectTimeoutMs, int readTimeoutMs) throws Failure {
        byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
        HttpResponse resp = sendWithAuthRetry("POST", workerUrl + path, requestId, body,
                connectTimeoutMs, readTimeoutMs, MAX_JSON_BYTES);
        if (resp.status < 200 || resp.status >= 300) {
            throw mapHttpFailure(resp.status, resp.body);
        }
        return parseJsonObject(resp.body);
    }

    private HttpResponse sendWithAuthRetry(String method, String url, String requestId, byte[] body,
            int connectTimeoutMs, int readTimeoutMs, int maxBytes) throws Failure {
        String token = requireAccessToken(false);
        HttpResponse resp;
        try {
            resp = http.send(method, url, token, requestId, body, connectTimeoutMs, readTimeoutMs, maxBytes);
        } catch (IOException network) {
            throw new Failure("taku_service_unavailable");
        }
        if (resp.status == 401 && isSignedIn()) {
            String refreshed = requireAccessToken(true);
            try {
                resp = http.send(method, url, refreshed, requestId, body, connectTimeoutMs, readTimeoutMs, maxBytes);
            } catch (IOException network) {
                throw new Failure("taku_service_unavailable");
            }
        }
        return resp;
    }

    private String requireAccessToken(boolean forceRefresh) throws Failure {
        if (!isSignedIn()) throw new Failure("taku_not_signed_in");
        try {
            String token = tokens.accessToken(forceRefresh);
            if (token == null || token.isBlank() || !token.matches("[!-~]+")) {
                throw new Failure("taku_not_signed_in");
            }
            return token;
        } catch (Failure expected) {
            throw expected;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new Failure("taku_service_unavailable");
        } catch (IOException transientError) {
            if ("ERR_TRANSIENT_OFFLINE".equals(transientError.getMessage()) && isSignedIn()) {
                throw new Failure("taku_service_unavailable");
            }
            throw new Failure("taku_not_signed_in");
        } catch (Exception unavailable) {
            throw new Failure("taku_not_signed_in");
        }
    }

    static Failure mapHttpFailure(int status, byte[] body) {
        String serverCode = extractErrorCode(body);
        if (status == 401) return new Failure("taku_not_signed_in");
        if (status == 402 || "insufficient_credits".equals(serverCode)) {
            return new Failure("taku_insufficient_credits");
        }
        if ("daily_promo_cap_exceeded".equals(serverCode)) {
            return new Failure("taku_daily_cap_exceeded");
        }
        if (status == 429 || "concurrency_limit_exceeded".equals(serverCode)
                || "global_concurrency_limit_exceeded".equals(serverCode)
                || "daily_quota_exceeded".equals(serverCode)) {
            return new Failure("taku_session_busy");
        }
        if (status == 400 || status == 422) return new Failure("invalid_request");
        return new Failure("taku_service_unavailable");
    }

    private static String extractErrorCode(byte[] body) {
        if (body == null || body.length == 0 || body.length > MAX_JSON_BYTES) return "";
        try {
            JSONObject obj = parseJsonObject(body);
            String top = obj.optString("error_code", "");
            if (!top.isEmpty()) return top;
            JSONObject err = obj.optJSONObject("error");
            if (err != null) {
                String nested = err.optString("code", "");
                if (!nested.isEmpty()) return nested;
            }
            return obj.optString("code", "");
        } catch (Exception ignored) {
            return "";
        }
    }

    private static JSONObject parseJsonObject(byte[] bytes) throws Failure {
        try {
            String raw = new String(bytes, StandardCharsets.UTF_8);
            if (raw.indexOf('\0') >= 0) throw new Failure("taku_service_unavailable");
            JSONTokener tokener = new JSONTokener(raw);
            Object parsed = tokener.nextValue();
            if (!(parsed instanceof JSONObject) || tokener.nextClean() != 0) {
                throw new Failure("taku_service_unavailable");
            }
            return (JSONObject) parsed;
        } catch (Failure expected) {
            throw expected;
        } catch (Exception invalid) {
            throw new Failure("taku_service_unavailable");
        }
    }

    private static String requireString(JSONObject obj, String key, int maxLen) throws Failure {
        Object raw = obj.opt(key);
        if (!(raw instanceof String)) throw new Failure("taku_service_unavailable");
        String value = ((String) raw).trim();
        if (value.isEmpty() || value.length() > maxLen || value.codePoints().anyMatch(Character::isISOControl)) {
            throw new Failure("taku_service_unavailable");
        }
        return value;
    }

    private static JSONObject firstMask(JSONObject reply) {
        JSONArray masks = reply.optJSONArray("masks");
        if (masks == null || masks.length() < 1) return null;
        return masks.optJSONObject(0);
    }

    private static String extractImageUrl(JSONObject reply) throws Failure {
        JSONArray images = reply.optJSONArray("images");
        if (images != null && images.length() > 0) {
            JSONObject first = images.optJSONObject(0);
            if (first != null) {
                String u = first.optString("url", "");
                if (!u.isEmpty()) return u;
                u = first.optString("image_url", "");
                if (!u.isEmpty()) return u;
            }
        }
        JSONObject single = reply.optJSONObject("image");
        if (single != null && !single.optString("url", "").isEmpty()) {
            return single.optString("url", "");
        }
        for (String key : new String[]{"imageUrl", "image_url", "url"}) {
            String u = reply.optString(key, "");
            if (!u.isEmpty()) return u;
        }
        throw new Failure("taku_service_unavailable");
    }

    static String validatedMediaUrl(String raw) throws Failure {
        try {
            if (raw == null || raw.isBlank() || raw.length() > 4096) throw new IllegalArgumentException();
            URI uri = new URI(raw);
            String host = uri.getHost();
            if (!"https".equals(uri.getScheme()) || host == null
                    || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                    || (uri.getPort() != -1 && uri.getPort() != 443)
                    || uri.getRawPath() == null || uri.getRawPath().isEmpty()) {
                throw new IllegalArgumentException();
            }
            String lower = host.toLowerCase(java.util.Locale.ROOT);
            boolean allowed = lower.equals("fal.media") || lower.endsWith(".fal.media")
                    || lower.equals("taku.ai") || lower.endsWith(".taku.ai");
            if (!allowed) throw new IllegalArgumentException();
            return uri.toASCIIString();
        } catch (Exception invalid) {
            throw new Failure("taku_service_unavailable");
        }
    }

    static final class UrlConnectionTransport implements HttpTransport {
        @Override public HttpResponse send(String method, String url, String bearerToken, String requestId,
                byte[] body, int connectTimeoutMs, int readTimeoutMs, int maxBytes) throws IOException {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setUseCaches(false);
                conn.setConnectTimeout(connectTimeoutMs);
                conn.setReadTimeout(readTimeoutMs);
                conn.setRequestMethod(method);
                if (bearerToken != null) {
                    conn.setRequestProperty("Authorization", "Bearer " + bearerToken);
                }
                if (requestId != null) {
                    conn.setRequestProperty("X-Request-Id", requestId);
                }
                conn.setRequestProperty("Accept", bearerToken != null ? "application/json" : "*/*");
                conn.setRequestProperty("Cache-Control", "no-store");
                if (body != null) {
                    conn.setDoOutput(true);
                    conn.setFixedLengthStreamingMode(body.length);
                    conn.setRequestProperty("Content-Type", "application/json");
                    try (OutputStream out = conn.getOutputStream()) {
                        out.write(body);
                    }
                }
                int status = conn.getResponseCode();
                InputStream stream = (status >= 200 && status < 300) ? conn.getInputStream() : conn.getErrorStream();
                byte[] bytes = stream == null ? new byte[0] : readBounded(stream, maxBytes);
                return new HttpResponse(status, bytes);
            } finally {
                if (conn != null) conn.disconnect();
            }
        }

        private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
            try (InputStream stream = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = stream.read(buf)) != -1) {
                    if (out.size() + n > maxBytes) throw new IOException("response_too_large");
                    out.write(buf, 0, n);
                }
                return out.toByteArray();
            }
        }
    }
}
