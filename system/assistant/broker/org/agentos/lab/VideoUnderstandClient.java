package org.agentos.lab;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.json.*;

/**
 * Cloud video understanding client for public social video links (TikTok, YouTube, Instagram, X, Facebook).
 * Routes TikTok/social links through Supadata (/v1/extract and /v1/transcript) and optionally
 * long-form public YouTube links through Google Gemini API when configured.
 * Zero local media saved to gallery; never logs credentials.
 */
final class VideoUnderstandClient {
    static final String SUPADATA_BASE = "https://api.supadata.ai";
    static final String GEMINI_BASE = "https://generativelanguage.googleapis.com";
    static final String DEFAULT_GEMINI_MODEL = "gemini-2.5-flash";
    static final File CONFIG_FILE = new File("/data/local/agentos/video-understand.json");
    static final int MAX_URL_LENGTH = 2048;
    static final int MAX_QUESTION_LENGTH = 2000;
    static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
    static final long DEFAULT_POLL_TIMEOUT_MS = 25_000L;
    static final long DEFAULT_POLL_INTERVAL_MS = 2_000L;
    static final int MAX_TRANSCRIPT_CHARS = 16_000;
    private static final long PENDING_TTL_NS = TimeUnit.MINUTES.toNanos(30);
    private static final long COMPLETED_TTL_NS = TimeUnit.MINUTES.toNanos(1);
    private static final int MAX_JOBS = 32;
    private static final VideoUnderstandClient SHARED = new VideoUnderstandClient();

    static VideoUnderstandClient shared() { return SHARED; }

    private record JobKey(String owner, String url, String mode, String question, String apiKey) {}

    private static final class Job {
        volatile long expires = System.nanoTime() + PENDING_TTL_NS;
        String id;
        int consecutiveRateLimits;
        long nextPollNs;
        JSONObject result;
    }

    private static final Set<String> TIKTOK_HOSTS = Set.of(
            "tiktok.com", "www.tiktok.com", "m.tiktok.com", "vm.tiktok.com", "vt.tiktok.com");
    private static final Set<String> YOUTUBE_HOSTS = Set.of(
            "youtube.com", "www.youtube.com", "m.youtube.com", "youtu.be");
    private static final Set<String> OTHER_SOCIAL_HOSTS = Set.of(
            "instagram.com", "www.instagram.com",
            "x.com", "www.x.com", "mobile.x.com", "twitter.com", "www.twitter.com", "mobile.twitter.com",
            "facebook.com", "www.facebook.com", "m.facebook.com", "fb.watch");

    record Config(String supadataApiKey, String geminiApiKey, String geminiModel) {
        boolean hasSupadata() { return supadataApiKey != null && !supadataApiKey.isBlank(); }
        boolean hasGemini() { return geminiApiKey != null && !geminiApiKey.isBlank(); }
        String effectiveGeminiModel() {
            return geminiModel != null && geminiModel.matches("[A-Za-z0-9._-]{3,64}")
                    ? geminiModel : DEFAULT_GEMINI_MODEL;
        }
    }

    interface HttpTransport {
        HttpResponse send(String method, String url, Map<String, String> headers, String body) throws Exception;
    }

    record HttpResponse(int status, String body) {}

    private final HttpTransport transport;
    private final long pollTimeoutMs;
    private final long pollIntervalMs;
    private final Map<JobKey, Job> jobs = new HashMap<>();

    VideoUnderstandClient() {
        this(VideoUnderstandClient::defaultSend, DEFAULT_POLL_TIMEOUT_MS, DEFAULT_POLL_INTERVAL_MS);
    }

    VideoUnderstandClient(HttpTransport transport, long pollTimeoutMs, long pollIntervalMs) {
        this.transport = transport;
        this.pollTimeoutMs = pollTimeoutMs;
        this.pollIntervalMs = pollIntervalMs;
    }

    static Config loadConfig() throws IOException {
        return loadConfig(CONFIG_FILE.toPath());
    }

    private static Config loadConfig(Path path) throws IOException {
        if (!Files.isRegularFile(path)) return new Config("", "", DEFAULT_GEMINI_MODEL);
        if (Files.size(path) > 8_192) throw new IOException("VIDEO_UNDERSTAND_CONFIG_INVALID");
        try (InputStream input = Files.newInputStream(path)) {
            JSONObject obj = new JSONObject(BoundedUtf8.read(input, 8_192));
            return new Config(
                    obj.optString("supadataApiKey", "").trim(),
                    obj.optString("geminiApiKey", "").trim(),
                    obj.optString("geminiModel", DEFAULT_GEMINI_MODEL).trim());
        } catch (JSONException | BoundedUtf8.LimitExceeded invalid) {
            throw new IOException("VIDEO_UNDERSTAND_CONFIG_INVALID");
        }
    }

    static String validateVideoUrl(String rawUrl) throws IOException {
        if (rawUrl == null || rawUrl.isBlank() || rawUrl.length() > MAX_URL_LENGTH) {
            throw new IOException("VIDEO_URL_INVALID");
        }
        String trimmed = rawUrl.trim();
        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (URISyntaxException e) {
            throw new IOException("VIDEO_URL_INVALID");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())
                || uri.getRawUserInfo() != null
                || uri.getRawFragment() != null
                || (uri.getPort() != -1 && uri.getPort() != 443)
                || uri.getHost() == null) {
            throw new IOException("VIDEO_URL_INVALID");
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (!TIKTOK_HOSTS.contains(host) && !YOUTUBE_HOSTS.contains(host) && !OTHER_SOCIAL_HOSTS.contains(host)) {
            throw new IOException("VIDEO_URL_HOST_UNSUPPORTED");
        }
        if (uri.getRawPath() == null || uri.getRawPath().length() < 2) {
            throw new IOException("VIDEO_URL_INVALID");
        }
        return trimmed;
    }

    static boolean isYouTubeUrl(String url) {
        try {
            String host = new URI(url).getHost();
            return host != null && YOUTUBE_HOSTS.contains(host.toLowerCase(Locale.ROOT));
        } catch (Exception e) {
            return false;
        }
    }

    static String validateQuestion(String question) throws IOException {
        if (question == null || question.isBlank() || question.length() > MAX_QUESTION_LENGTH) {
            throw new IOException("VIDEO_QUESTION_INVALID");
        }
        for (int i = 0; i < question.length(); i++) {
            char c = question.charAt(i);
            if (Character.isISOControl(c) && c != '\n' && c != '\t') throw new IOException("VIDEO_QUESTION_INVALID");
        }
        return question.trim();
    }

    static String normalizeMode(String mode) throws IOException {
        if (mode == null || mode.isBlank()) return "auto";
        String m = mode.trim().toLowerCase(Locale.ROOT);
        if (m.equals("auto") || m.equals("extract") || m.equals("transcript")) return m;
        throw new IOException("VIDEO_MODE_INVALID");
    }

    static JSONObject configStatus() throws Exception {
        return configStatus(loadConfig());
    }

    private static JSONObject configStatus(Config config) throws Exception {
        return new JSONObject().put("supadataConfigured", config.hasSupadata())
                .put("geminiConfigured", config.hasGemini()).put("geminiModel", config.effectiveGeminiModel());
    }

    static synchronized JSONObject configure(Path path, JSONObject patch) throws Exception {
        if (patch.length() == 0) throw new IOException("VIDEO_UNDERSTAND_CONFIG_INVALID");
        Set<String> fields = Set.of("supadataApiKey", "geminiApiKey", "geminiModel");
        for (Iterator<String> keys = patch.keys(); keys.hasNext();)
            if (!fields.contains(keys.next())) throw new IOException("VIDEO_UNDERSTAND_CONFIG_INVALID");
        Config current = loadConfig(path);
        String supadata = setting(patch, "supadataApiKey", current.supadataApiKey(), "[\\x21-\\x7e]{8,1024}");
        String gemini = setting(patch, "geminiApiKey", current.geminiApiKey(), "[\\x21-\\x7e]{8,1024}");
        String model = setting(patch, "geminiModel", current.effectiveGeminiModel(), "[A-Za-z0-9._-]{3,64}");
        Config next = new Config(supadata, gemini, model);
        JSONObject content = new JSONObject().put("supadataApiKey", supadata).put("geminiApiKey", gemini)
                .put("geminiModel", model);
        Path temporary = Files.createTempFile(path.getParent(), "video-understand-", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            Files.write(temporary, content.toString().getBytes(StandardCharsets.UTF_8));
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
        return configStatus(next);
    }

    private static String setting(JSONObject patch, String name, String old, String format) throws IOException {
        if (!patch.has(name)) return old;
        if (patch.opt(name) instanceof String value && (value.isEmpty() || value.matches(format))) return value;
        throw new IOException("VIDEO_UNDERSTAND_CONFIG_INVALID");
    }

    JSONObject understand(String rawUrl, String rawQuestion, String rawMode, Config config) throws Exception {
        return understand("host", rawUrl, rawQuestion, rawMode, config);
    }

    JSONObject understand(String owner, String rawUrl, String rawQuestion, String rawMode, Config config)
            throws Exception {
        String url = validateVideoUrl(rawUrl);
        String question = validateQuestion(rawQuestion);
        String mode = normalizeMode(rawMode);
        if (config == null || (!config.hasSupadata() && !config.hasGemini())) {
            throw new IOException("VIDEO_UNDERSTAND_NOT_CONFIGURED");
        }
        // Route public YouTube links directly to Gemini when configured and visual/full understanding is requested.
        if (!"transcript".equals(mode) && isYouTubeUrl(url) && config.hasGemini()) {
            return geminiYouTube(url, question, config);
        }
        if (!config.hasSupadata()) {
            throw new IOException("VIDEO_PROVIDER_UNAVAILABLE_FOR_HOST");
        }
        if ("transcript".equals(mode)) {
            return supadata(new JobKey(owner, url, mode, "", config.supadataApiKey()));
        }
        return supadata(new JobKey(owner, url, "extract", question, config.supadataApiKey()));
    }

    private synchronized Job job(JobKey key) throws IOException {
        long now = System.nanoTime();
        jobs.values().removeIf(job -> now - job.expires >= 0);
        Job current = jobs.get(key);
        if (current != null) return current;
        if (jobs.size() >= MAX_JOBS) throw new IOException("VIDEO_PROVIDER_BUSY");
        Job job = new Job();
        jobs.put(key, job);
        return job;
    }

    private JSONObject supadata(JobKey key) throws Exception {
        Job job = job(key);
        synchronized (job) {
            if (job.result != null) return job.result;
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            long started = System.currentTimeMillis();
            boolean transcript = "transcript".equals(key.mode());
            JSONObject providerResult;
            try {
                providerResult = obtainSupadata(key, job, transcript);
            } catch (IOException failure) {
                if (job.id == null || "VIDEO_PROVIDER_FAILED".equals(failure.getMessage())
                        || "VIDEO_NOT_FOUND_OR_PRIVATE".equals(failure.getMessage())) {
                    job.expires = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                }
                throw failure;
            }
            JSONObject out = new JSONObject()
                    .put("ok", true)
                    .put("provider", "supadata")
                    .put("mode", key.mode())
                    .put("url", key.url())
                    .put("localFileSaved", false)
                    .put("elapsedMs", System.currentTimeMillis() - started);
            if (providerResult == null) {
                long retryAfterMs = job.consecutiveRateLimits > 0
                        ? Math.max(1L, job.consecutiveRateLimits * pollIntervalMs) : Math.max(2_000L, pollIntervalMs);
                return out.put("status", "pending").put("retryAfterMs", retryAfterMs);
            }
            if (transcript) {
                String content = transcriptText(providerResult.opt("content"));
                int end = Math.min(content.length(), MAX_TRANSCRIPT_CHARS);
                if (end < content.length() && Character.isHighSurrogate(content.charAt(end - 1))) end--;
                out.put("content", content.substring(0, end)).put("truncated", end < content.length())
                        .put("lang", providerResult.optString("lang", ""))
                        .put("availableLangs", providerResult.optJSONArray("availableLangs") != null
                                ? providerResult.getJSONArray("availableLangs") : new JSONArray());
            } else {
                out.put("data", providerResult.has("data") ? providerResult.get("data") : providerResult);
            }
            if (job.id != null) out.put("jobId", job.id);
            job.result = out;
            job.expires = System.nanoTime() + COMPLETED_TTL_NS;
            return out;
        }
    }

    private static String transcriptText(Object content) throws IOException {
        if (content instanceof String text) return text;
        if (content instanceof JSONArray segments) {
            StringJoiner text = new StringJoiner(" ");
            int length = 0;
            for (int i = 0; i < segments.length() && length <= MAX_TRANSCRIPT_CHARS; i++) {
                JSONObject segment = segments.optJSONObject(i);
                if (segment == null) continue;
                String part = segment.optString("text", "").trim();
                if (!part.isEmpty()) {
                    text.add(part);
                    length += part.length() + 1;
                }
            }
            return text.toString();
        }
        throw new IOException("VIDEO_PROVIDER_INVALID_TRANSCRIPT");
    }

    private JSONObject obtainSupadata(JobKey key, Job job, boolean transcript) throws Exception {
        String endpoint = SUPADATA_BASE + (transcript ? "/v1/transcript" : "/v1/extract");
        Map<String, String> headers = Map.of("x-api-key", key.apiKey(), "Accept", "application/json");
        boolean newlyCreated = job.id == null;
        if (newlyCreated) {
            HttpResponse initial;
            if (transcript) {
                String query = "?url=" + URLEncoder.encode(key.url(), StandardCharsets.UTF_8)
                        + "&mode=auto&text=true";
                initial = send("GET", endpoint + query, headers, null);
            } else {
                Map<String, String> jsonHeaders = new HashMap<>(headers);
                jsonHeaders.put("Content-Type", "application/json");
                String body = new JSONObject().put("url", key.url()).put("prompt", key.question()).toString();
                initial = send("POST", endpoint, jsonHeaders, body);
            }
            checkStatus(initial, true);
            JSONObject body = parseJson(initial.body());
            if (initial.status() == 200 && !body.has("jobId")) return body;
            String id = body.optString("jobId", "").trim();
            if (!id.matches("[A-Za-z0-9_-]{4,128}")) throw new IOException("VIDEO_PROVIDER_JOB_INVALID");
            job.id = id;
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(pollTimeoutMs);
        // Space out the initial poll after POST /v1/extract so 1 req/s provider plans do not
        // reject the first status check with HTTP 429 in the same second as job creation.
        if (newlyCreated && pollIntervalMs > 0) {
            long initialWait = Math.min(TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()), pollIntervalMs);
            if (initialWait > 0) Thread.sleep(initialWait);
        }
        for (boolean first = true; first || deadline - System.nanoTime() > 0; first = false) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            // The same paid job can span calls. Honor its backoff even on an early resume.
            if (job.consecutiveRateLimits > 0) {
                long now = System.nanoTime();
                long waitNs = job.nextPollNs - now;
                if (waitNs > 0) {
                    if (waitNs >= deadline - now) return null;
                    TimeUnit.NANOSECONDS.sleep(waitNs);
                    if (deadline - System.nanoTime() <= 0) return null;
                }
            }
            HttpResponse poll;
            try {
                poll = send("GET", endpoint + "/" + job.id, headers, null);
            } catch (IOException failure) {
                // The paid provider job already exists. Resume it on the next call.
                if ("VIDEO_PROVIDER_TIMEOUT".equals(failure.getMessage())) return null;
                throw failure;
            }
            if (poll.status() == 408 || poll.status() == 504) return null;
            if (poll.status() == 429) {
                job.consecutiveRateLimits = Math.min(5, job.consecutiveRateLimits + 1);
                job.nextPollNs = System.nanoTime()
                        + TimeUnit.MILLISECONDS.toNanos(pollIntervalMs * job.consecutiveRateLimits);
                if (job.consecutiveRateLimits >= 5) throw new IOException("VIDEO_PROVIDER_RATE_LIMITED");
                if (job.consecutiveRateLimits == 4) return null;
                continue;
            }
            job.consecutiveRateLimits = 0;
            checkStatus(poll, true);
            JSONObject payload = parseJson(poll.body());
            String status = payload.optString("status", "").toLowerCase(Locale.ROOT);
            if ("completed".equals(status)) {
                JSONObject result = payload.optJSONObject("result");
                return result != null ? result : payload;
            }
            if ("failed".equals(status) || "error".equals(status)) throw new IOException("VIDEO_PROVIDER_FAILED");
            if (status.isEmpty() && (payload.has("content") || payload.has("data"))) return payload;
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remainingMs <= 0) break;
            if (pollIntervalMs > 0) Thread.sleep(Math.min(remainingMs, pollIntervalMs));
        }
        return null;
    }

    private HttpResponse send(String method, String url, Map<String, String> headers, String body) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        try {
            HttpResponse response = transport.send(method, url, headers, body);
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            return response;
        } catch (SocketTimeoutException timeout) {
            throw new IOException("VIDEO_PROVIDER_TIMEOUT", timeout);
        }
    }

    private static void checkStatus(HttpResponse res, boolean async) throws IOException {
        if (res.status() == 401 || res.status() == 403) throw new IOException("VIDEO_PROVIDER_AUTH_FAILED");
        if (res.status() == 404 && async) throw new IOException("VIDEO_NOT_FOUND_OR_PRIVATE");
        if (res.status() == 429) throw new IOException("VIDEO_PROVIDER_RATE_LIMITED");
        if (res.status() == 408 || res.status() == 504) throw new IOException("VIDEO_PROVIDER_TIMEOUT");
        if (res.status() != 200 && !(async && res.status() == 202))
            throw new IOException("VIDEO_PROVIDER_HTTP_" + res.status());
    }

    JSONObject geminiYouTube(String url, String question, Config config) throws Exception {
        long started = System.currentTimeMillis();
        String model = config.effectiveGeminiModel();
        String endpoint = GEMINI_BASE + "/v1beta/models/" + model + ":generateContent";
        JSONArray parts = new JSONArray()
                .put(new JSONObject().put("fileData", new JSONObject().put("fileUri", url)))
                .put(new JSONObject().put("text", question));
        JSONObject req = new JSONObject().put("contents", new JSONArray()
                .put(new JSONObject().put("parts", parts)));
        Map<String, String> headers = Map.of(
                "x-goog-api-key", config.geminiApiKey(),
                "Content-Type", "application/json",
                "Accept", "application/json");
        HttpResponse res = send("POST", endpoint, headers, req.toString());
        checkStatus(res, false);
        JSONObject json = parseJson(res.body());
        String answer = extractGeminiText(json);
        if (answer.isEmpty()) throw new IOException("VIDEO_PROVIDER_EMPTY_ANSWER");
        return new JSONObject()
                .put("ok", true)
                .put("provider", "gemini")
                .put("model", model)
                .put("mode", "extract")
                .put("url", url)
                .put("data", new JSONObject().put("answer", answer))
                .put("localFileSaved", false)
                .put("elapsedMs", System.currentTimeMillis() - started);
    }

    private static String extractGeminiText(JSONObject json) {
        JSONArray candidates = json.optJSONArray("candidates");
        if (candidates == null || candidates.length() == 0) return "";
        JSONObject first = candidates.optJSONObject(0);
        JSONObject content = first == null ? null : first.optJSONObject("content");
        if (content == null) return "";
        JSONArray parts = content.optJSONArray("parts");
        if (parts == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length(); i++) {
            JSONObject part = parts.optJSONObject(i);
            String text = part == null ? "" : part.optString("text", "");
            if (!text.isEmpty()) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(text);
            }
        }
        return sb.toString().trim();
    }

    private static JSONObject parseJson(String raw) throws IOException {
        if (raw == null || raw.isBlank()) throw new IOException("VIDEO_PROVIDER_INVALID_JSON");
        try {
            return new JSONObject(raw);
        } catch (JSONException e) {
            throw new IOException("VIDEO_PROVIDER_INVALID_JSON");
        }
    }

    private static HttpResponse defaultSend(String method, String url, Map<String, String> headers, String body) throws Exception {
        URL u = new URL(url);
        HttpURLConnection conn = PhoneNetwork.openConnection(u);
        conn.setRequestMethod(method);
        conn.setConnectTimeout(10_000);
        conn.setReadTimeout("generativelanguage.googleapis.com".equals(u.getHost()) ? 180_000 : 15_000);
        conn.setInstanceFollowRedirects(false);
        conn.setRequestProperty("User-Agent", "Taku-Video-Understand/1");
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            conn.setRequestProperty(entry.getKey(), entry.getValue());
        }
        try {
            if (body != null) {
                conn.setDoOutput(true);
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(bytes);
                }
            }
            int status = conn.getResponseCode();
            try (InputStream stream = status >= 400 ? conn.getErrorStream() : conn.getInputStream()) {
                return new HttpResponse(status, stream == null ? "" : BoundedUtf8.read(stream, MAX_RESPONSE_BYTES));
            } catch (BoundedUtf8.LimitExceeded excessive) {
                throw new IOException("VIDEO_RESPONSE_TOO_LARGE", excessive);
            }
        } finally {
            conn.disconnect();
        }
    }

    private static String readUtf8(File file) throws IOException {
        try (InputStream input = Files.newInputStream(file.toPath())) {
            return BoundedUtf8.read(input, 8_192);
        }
    }

}
