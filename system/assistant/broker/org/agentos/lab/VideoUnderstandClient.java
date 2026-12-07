package org.agentos.lab;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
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
    static final long DEFAULT_POLL_TIMEOUT_MS = 90_000L;
    static final long DEFAULT_POLL_INTERVAL_MS = 1_500L;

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

    VideoUnderstandClient() {
        this(VideoUnderstandClient::defaultSend, DEFAULT_POLL_TIMEOUT_MS, DEFAULT_POLL_INTERVAL_MS);
    }

    VideoUnderstandClient(HttpTransport transport, long pollTimeoutMs, long pollIntervalMs) {
        this.transport = transport;
        this.pollTimeoutMs = pollTimeoutMs;
        this.pollIntervalMs = pollIntervalMs;
    }

    static Config loadConfig() throws IOException {
        if (!CONFIG_FILE.isFile()) return new Config("", "", DEFAULT_GEMINI_MODEL);
        try {
            JSONObject obj = new JSONObject(readUtf8(CONFIG_FILE));
            return new Config(
                    obj.optString("supadataApiKey", "").trim(),
                    obj.optString("geminiApiKey", "").trim(),
                    obj.optString("geminiModel", DEFAULT_GEMINI_MODEL).trim());
        } catch (JSONException invalid) {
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

    JSONObject understand(String rawUrl, String rawQuestion, String rawMode, Config config) throws Exception {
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
            return supadataTranscript(url, config.supadataApiKey());
        }
        return supadataExtract(url, question, config.supadataApiKey());
    }

    JSONObject supadataExtract(String url, String prompt, String apiKey) throws Exception {
        long started = System.currentTimeMillis();
        Map<String, String> headers = Map.of(
                "x-api-key", apiKey,
                "Content-Type", "application/json",
                "Accept", "application/json");
        String payload = new JSONObject().put("url", url).put("prompt", prompt).toString();
        HttpResponse init = transport.send("POST", SUPADATA_BASE + "/v1/extract", headers, payload);
        JSONObject result = resolveSupadataAsync(init, "/v1/extract/", apiKey);
        Object data = result.has("data") ? result.get("data") : result;
        JSONObject out = new JSONObject()
                .put("ok", true)
                .put("provider", "supadata")
                .put("mode", "extract")
                .put("url", url)
                .put("data", data)
                .put("localFileSaved", false)
                .put("elapsedMs", System.currentTimeMillis() - started);
        if (result.has("jobId")) out.put("jobId", result.optString("jobId"));
        return out;
    }

    JSONObject supadataTranscript(String url, String apiKey) throws Exception {
        long started = System.currentTimeMillis();
        Map<String, String> headers = Map.of(
                "x-api-key", apiKey,
                "Accept", "application/json");
        String endpoint = SUPADATA_BASE + "/v1/transcript?url="
                + URLEncoder.encode(url, StandardCharsets.UTF_8) + "&mode=auto";
        HttpResponse init = transport.send("GET", endpoint, headers, null);
        JSONObject result = resolveSupadataAsync(init, "/v1/transcript/", apiKey);
        JSONObject out = new JSONObject()
                .put("ok", true)
                .put("provider", "supadata")
                .put("mode", "transcript")
                .put("url", url)
                .put("lang", result.optString("lang", ""))
                .put("availableLangs", result.optJSONArray("availableLangs") != null
                        ? result.getJSONArray("availableLangs") : new JSONArray())
                .put("content", result.has("content") ? result.get("content") : "")
                .put("localFileSaved", false)
                .put("elapsedMs", System.currentTimeMillis() - started);
        return out;
    }

    private JSONObject resolveSupadataAsync(HttpResponse initial, String pollPathPrefix, String apiKey) throws Exception {
        if (initial.status() == 401 || initial.status() == 403) throw new IOException("VIDEO_PROVIDER_AUTH_FAILED");
        if (initial.status() == 404) throw new IOException("VIDEO_NOT_FOUND_OR_PRIVATE");
        if (initial.status() == 429) throw new IOException("VIDEO_PROVIDER_RATE_LIMITED");
        if (initial.status() != 200 && initial.status() != 202) {
            throw new IOException("VIDEO_PROVIDER_HTTP_" + initial.status());
        }
        JSONObject body = parseJson(initial.body());
        if (initial.status() == 200 && !body.has("jobId")) {
            return body;
        }
        String jobId = body.optString("jobId", "").trim();
        if (jobId.isEmpty() || !jobId.matches("[A-Za-z0-9_-]{4,128}")) {
            if (initial.status() == 200) return body;
            throw new IOException("VIDEO_PROVIDER_JOB_INVALID");
        }
        Map<String, String> headers = Map.of("x-api-key", apiKey, "Accept", "application/json");
        long deadline = System.currentTimeMillis() + pollTimeoutMs;
        while (true) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            if (System.currentTimeMillis() >= deadline) throw new IOException("VIDEO_PROVIDER_TIMEOUT");
            if (pollIntervalMs > 0) Thread.sleep(pollIntervalMs);
            HttpResponse poll = transport.send("GET", SUPADATA_BASE + pollPathPrefix + jobId, headers, null);
            if (poll.status() == 401 || poll.status() == 403) throw new IOException("VIDEO_PROVIDER_AUTH_FAILED");
            if (poll.status() == 429) throw new IOException("VIDEO_PROVIDER_RATE_LIMITED");
            if (poll.status() != 200 && poll.status() != 202) {
                throw new IOException("VIDEO_PROVIDER_HTTP_" + poll.status());
            }
            JSONObject statusObj = parseJson(poll.body());
            String status = statusObj.optString("status", "").toLowerCase(Locale.ROOT);
            if ("completed".equals(status)) {
                statusObj.put("jobId", jobId);
                return statusObj;
            }
            if ("failed".equals(status) || "error".equals(status)) {
                String err = statusObj.optString("error", "");
                throw new IOException(err.isEmpty() ? "VIDEO_PROVIDER_FAILED" : "VIDEO_PROVIDER_FAILED:" + err);
            }
            // Some transcript endpoints return content directly on 200 without a status field.
            if (status.isEmpty() && (statusObj.has("content") || statusObj.has("data"))) {
                statusObj.put("jobId", jobId);
                return statusObj;
            }
        }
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
        HttpResponse res = transport.send("POST", endpoint, headers, req.toString());
        if (res.status() == 401 || res.status() == 403) throw new IOException("VIDEO_PROVIDER_AUTH_FAILED");
        if (res.status() == 429) throw new IOException("VIDEO_PROVIDER_RATE_LIMITED");
        if (res.status() != 200) throw new IOException("VIDEO_PROVIDER_HTTP_" + res.status());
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
        HttpURLConnection conn = open(u);
        conn.setRequestMethod(method);
        conn.setConnectTimeout(15_000);
        conn.setReadTimeout(45_000);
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
            InputStream stream = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String responseBody = readBounded(stream, MAX_RESPONSE_BYTES);
            return new HttpResponse(status, responseBody);
        } finally {
            conn.disconnect();
        }
    }

    private static HttpURLConnection open(URL url) throws Exception {
        File proxyFile = new File("/data/local/agentos/network-proxy");
        if (!proxyFile.isFile()) return (HttpURLConnection) url.openConnection();
        URI u = new URI(readUtf8(proxyFile).trim());
        if (!"http".equals(u.getScheme()) || u.getHost() == null || u.getPort() < 1 || u.getPort() > 65535 || u.getUserInfo() != null) {
            throw new IOException("VIDEO_PROXY_UNAVAILABLE");
        }
        return (HttpURLConnection) url.openConnection(new Proxy(Proxy.Type.HTTP, new InetSocketAddress(u.getHost(), u.getPort())));
    }

    private static String readUtf8(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private static String readBounded(InputStream in, int maxBytes) throws Exception {
        if (in == null) return "";
        try (InputStream s = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16 * 1024];
            for (int n; (n = s.read(buf)) != -1;) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                if (n > maxBytes - out.size()) throw new IOException("VIDEO_RESPONSE_TOO_LARGE");
                out.write(buf, 0, n);
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    /** Host CLI entry point for verifying live video links without printing secrets. */
    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("Usage: VideoUnderstandClient <mode:auto|extract|transcript> <url> <question> [supadataKeyFile]");
            System.exit(2);
        }
        String mode = args[0], url = args[1], question = args[2];
        String supadataKey = args.length >= 4 ? readUtf8(new File(args[3])).trim() : "";
        Config config = supadataKey.isEmpty() ? loadConfig() : new Config(supadataKey, "", DEFAULT_GEMINI_MODEL);
        JSONObject result = new VideoUnderstandClient().understand(url, question, mode, config);
        System.out.println(result.toString(2));
    }
}
