package org.agentos.lab;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.*;

public final class VideoUnderstandClientTest {
    private static int checks;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError(msg);
    }

    private static void expectError(ThrowingRunnable action, String expectedCode) {
        checks++;
        try {
            action.run();
            throw new AssertionError("Expected error: " + expectedCode);
        } catch (IOException e) {
            if (!expectedCode.equals(e.getMessage())) {
                throw new AssertionError("Expected " + expectedCode + " but got " + e.getMessage());
            }
        } catch (Exception e) {
            throw new AssertionError("Unexpected exception: " + e, e);
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void supadataPollRateLimitRecovery(VideoUnderstandClient.Config config) throws Exception {
        AtomicInteger posts = new AtomicInteger();
        AtomicInteger polls = new AtomicInteger();
        long[] timestamps = new long[2];
        VideoUnderstandClient spaced = new VideoUnderstandClient((method, url, headers, body) -> {
            if ("POST".equals(method) && url.equals("https://api.supadata.ai/v1/extract")) {
                posts.incrementAndGet();
                timestamps[0] = System.nanoTime();
                return new VideoUnderstandClient.HttpResponse(202, "{\"jobId\":\"job_rate429\"}");
            }
            if ("GET".equals(method) && url.equals("https://api.supadata.ai/v1/extract/job_rate429")) {
                int n = polls.incrementAndGet();
                if (n == 1) {
                    timestamps[1] = System.nanoTime();
                    return new VideoUnderstandClient.HttpResponse(429, "{\"error\":\"rate limited\"}");
                }
                return new VideoUnderstandClient.HttpResponse(200,
                        "{\"status\":\"completed\",\"data\":{\"answer\":\"Recovered after 429\"}}");
            }
            throw new AssertionError("Unexpected request: " + method + " " + url);
        }, 5_000L, 40L);
        JSONObject recovered = spaced.understand("https://vm.tiktok.com/ZM8abc123/", "What song?", "auto", config);
        check(recovered.getBoolean("ok") && "supadata".equals(recovered.getString("provider")), "recovers from transient 429 during polling");
        check(posts.get() == 1 && polls.get() == 2, "does not recreate paid job on poll 429");
        check(recovered.getJSONObject("data").getString("answer").equals("Recovered after 429"), "returns recovered answer");
        check(timestamps[1] - timestamps[0] >= 30_000_000L, "waits pollIntervalMs before first GET after POST");

        AtomicInteger accepted = new AtomicInteger();
        AtomicInteger limited = new AtomicInteger();
        long[] pollsAt = new long[6];
        VideoUnderstandClient busy = new VideoUnderstandClient((method, url, headers, body) -> {
            if ("POST".equals(method)) {
                accepted.incrementAndGet();
                return new VideoUnderstandClient.HttpResponse(202, "{\"jobId\":\"job_busy\"}");
            }
            check(url.endsWith("/job_busy"), "poll only the accepted job");
            pollsAt[limited.get()] = System.nanoTime();
            if (limited.incrementAndGet() <= 5) return new VideoUnderstandClient.HttpResponse(429, "{}");
            return new VideoUnderstandClient.HttpResponse(200, "{\"status\":\"completed\",\"data\":{}}");
        }, 5_000L, 10L);
        String clip = "https://vm.tiktok.com/ZM8abc123/";
        JSONObject pending = busy.understand("owner", clip, "Read", "auto", config);
        check("pending".equals(pending.getString("status")) && limited.get() == 4, "bounded retries yield a pending job");
        check(pending.getLong("retryAfterMs") >= 40L, "pending retains backoff");
        expectError(() -> busy.understand("owner", clip, "Read", "auto", config), "VIDEO_PROVIDER_RATE_LIMITED");
        check(pollsAt[4] - pollsAt[3] >= 40_000_000L, "early resume honors prior backoff");
        check("job_busy".equals(busy.understand("owner", clip, "Read", "auto", config).getString("jobId")),
                "same owner resumes after repeated rate limits");
        check(accepted.get() == 1 && limited.get() == 6, "no duplicate submission on resume");
    }

    public static void main(String[] args) throws Exception {
        // 1. URL and input validation
        check(VideoUnderstandClient.validateVideoUrl("https://www.tiktok.com/@scout2015/video/6718335390845095173")
                .startsWith("https://www.tiktok.com/"), "accepts canonical TikTok URL");
        check(VideoUnderstandClient.validateVideoUrl("https://vm.tiktok.com/ZM8abc123/")
                .startsWith("https://vm.tiktok.com/"), "accepts short TikTok URL");
        check(VideoUnderstandClient.isYouTubeUrl("https://youtu.be/dQw4w9WgXcQ"), "detects YouTube short host");
        check(!VideoUnderstandClient.isYouTubeUrl("https://www.tiktok.com/@a/video/1"), "TikTok is not YouTube");

        expectError(() -> VideoUnderstandClient.validateVideoUrl("http://www.tiktok.com/@a/video/1"), "VIDEO_URL_INVALID");
        expectError(() -> VideoUnderstandClient.validateVideoUrl("https://user:pass@www.tiktok.com/@a/video/1"), "VIDEO_URL_INVALID");
        expectError(() -> VideoUnderstandClient.validateVideoUrl("https://127.0.0.1/video/1"), "VIDEO_URL_HOST_UNSUPPORTED");
        expectError(() -> VideoUnderstandClient.validateVideoUrl("https://evil.example.com/video/1"), "VIDEO_URL_HOST_UNSUPPORTED");
        expectError(() -> VideoUnderstandClient.validateVideoUrl("https://www.tiktok.com/"), "VIDEO_URL_INVALID");
        expectError(() -> VideoUnderstandClient.validateQuestion("   "), "VIDEO_QUESTION_INVALID");
        expectError(() -> VideoUnderstandClient.validateQuestion("bad\u0007char"), "VIDEO_QUESTION_INVALID");
        expectError(() -> VideoUnderstandClient.normalizeMode("scrape"), "VIDEO_MODE_INVALID");

        // 2. Supadata async /v1/extract flow (202 -> queued -> completed)
        AtomicInteger pollCount = new AtomicInteger();
        VideoUnderstandClient supadataClient = new VideoUnderstandClient((method, url, headers, body) -> {
            check("test-supadata-key".equals(headers.get("x-api-key")), "sends x-api-key header");
            if ("POST".equals(method) && url.equals("https://api.supadata.ai/v1/extract")) {
                JSONObject req = new JSONObject(body);
                check(req.getString("url").contains("tiktok.com"), "passes TikTok url");
                check(req.getString("prompt").equals("What dog appears?"), "passes prompt");
                return new VideoUnderstandClient.HttpResponse(202, "{\"jobId\":\"job_abc123\"}");
            }
            if ("GET".equals(method) && url.equals("https://api.supadata.ai/v1/extract/job_abc123")) {
                if (pollCount.incrementAndGet() == 1) {
                    return new VideoUnderstandClient.HttpResponse(200, "{\"status\":\"active\"}");
                }
                return new VideoUnderstandClient.HttpResponse(200,
                        "{\"status\":\"completed\",\"data\":{\"answer\":\"A golden retriever on a skateboard\"}}");
            }
            throw new AssertionError("Unexpected request: " + method + " " + url);
        }, 5_000L, 0L);

        VideoUnderstandClient.Config supadataOnly = new VideoUnderstandClient.Config("test-supadata-key", "", "");
        supadataPollRateLimitRecovery(supadataOnly);
        JSONObject extracted = supadataClient.understand(
                "https://www.tiktok.com/@scout2015/video/6718335390845095173",
                "What dog appears?", "auto", supadataOnly);
        check(extracted.getBoolean("ok"), "extract ok=true");
        check("supadata".equals(extracted.getString("provider")), "provider=supadata");
        check(!extracted.getBoolean("localFileSaved"), "never saves local video file");
        check(extracted.getJSONObject("data").getString("answer").contains("golden retriever"), "returns extracted answer");
        check(pollCount.get() == 2, "polled until completed");

        // 3. Supadata immediate /v1/transcript flow
        VideoUnderstandClient transcriptClient = new VideoUnderstandClient((method, url, headers, body) -> {
            check("GET".equals(method) && url.startsWith("https://api.supadata.ai/v1/transcript?url=")
                    && url.endsWith("&mode=auto&text=true"), "requests plain text");
            return new VideoUnderstandClient.HttpResponse(200,
                    "{\"lang\":\"en\",\"availableLangs\":[\"en\"],\"content\":[{\"text\":\"Hello world\",\"offset\":0,\"duration\":1500}]}");
        }, 5_000L, 0L);
        JSONObject transcript = transcriptClient.understand(
                "https://www.tiktok.com/@scout2015/video/6718335390845095173",
                "Transcribe", "transcript", supadataOnly);
        check("transcript".equals(transcript.getString("mode")), "mode=transcript");
        check(transcript.getString("content").equals("Hello world"), "legacy segment arrays return as plain text");
        check(!transcript.getBoolean("truncated"), "short transcript not truncated");
        VideoUnderstandClient longTranscript = new VideoUnderstandClient((m, u, h, b) ->
                new VideoUnderstandClient.HttpResponse(200, new JSONObject()
                        .put("content", "x".repeat(VideoUnderstandClient.MAX_TRANSCRIPT_CHARS - 1) + "🎬").toString()),
                0, 0);
        JSONObject limited = longTranscript.understand("https://youtu.be/dQw4w9WgXcQ", "Transcribe", "transcript", supadataOnly);
        check(limited.getBoolean("truncated"), "long result says it was truncated");
        check(limited.getString("content").length() == VideoUnderstandClient.MAX_TRANSCRIPT_CHARS - 1,
                "bounded transcript does not split a surrogate pair");

        String workUrl = "https://www.tiktok.com/@a/video/1";
        AtomicInteger submits = new AtomicInteger(), statusReads = new AtomicInteger();
        VideoUnderstandClient resumable = new VideoUnderstandClient((m, u, h, b) -> {
            if (m.equals("POST")) {
                submits.incrementAndGet();
                return new VideoUnderstandClient.HttpResponse(202, "{\"jobId\":\"job_1234\"}");
            }
            if (statusReads.incrementAndGet() == 1) throw new SocketTimeoutException("Read timed out");
            return new VideoUnderstandClient.HttpResponse(200,
                    "{\"status\":\"completed\",\"result\":{\"data\":{\"answer\":\"Done\"}}}");
        }, 0, 0);
        check(resumable.understand("task-a", workUrl, "Read", "auto", supadataOnly).getString("status").equals("pending"),
                "already-accepted job stays resumable after a poll timeout");
        check(resumable.understand("task-a", workUrl, "Read", "extract", supadataOnly)
                .getJSONObject("data").getString("answer").equals("Done"), "same task resumes original provider job");
        check(submits.get() == 1, "resuming does not restart the paid job");
        resumable.understand("task-b", workUrl, "Read", "auto", supadataOnly);
        check(submits.get() == 2, "a different conversation cannot access another job");

        // 4. YouTube routes directly to Gemini when configured (for multi-hour videos)
        VideoUnderstandClient geminiClient = new VideoUnderstandClient((method, url, headers, body) -> {
            check("POST".equals(method) && url.contains("/v1beta/models/gemini-2.5-flash:generateContent"), "calls Gemini endpoint");
            check("test-gemini-key".equals(headers.get("x-goog-api-key")), "sends x-goog-api-key header");
            JSONObject req = new JSONObject(body);
            JSONArray parts = req.getJSONArray("contents").getJSONObject(0).getJSONArray("parts");
            check(parts.getJSONObject(0).getJSONObject("fileData").getString("fileUri").equals("https://www.youtube.com/watch?v=dQw4w9WgXcQ"),
                    "passes YouTube URL as fileData.fileUri");
            return new VideoUnderstandClient.HttpResponse(200,
                    "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Ending summary at 1:59:10\"}]}}]}");
        }, 5_000L, 0L);
        VideoUnderstandClient.Config both = new VideoUnderstandClient.Config("test-supadata-key", "test-gemini-key", "");
        JSONObject yt = geminiClient.understand(
                "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                "What happens in the last minute?", "auto", both);
        check("gemini".equals(yt.getString("provider")), "YouTube uses Gemini when configured");
        check(yt.getJSONObject("data").getString("answer").contains("1:59:10"), "returns Gemini answer");

        // 5. Error handling & unconfigured rejection
        expectError(() -> supadataClient.understand("https://www.tiktok.com/@a/video/1", "Hi", "auto",
                new VideoUnderstandClient.Config("", "", "")), "VIDEO_UNDERSTAND_NOT_CONFIGURED");
        expectError(() -> supadataClient.understand("https://www.tiktok.com/@a/video/1", "Hi", "auto",
                new VideoUnderstandClient.Config("", "only-gemini", "")), "VIDEO_PROVIDER_UNAVAILABLE_FOR_HOST");
        VideoUnderstandClient authFail = new VideoUnderstandClient((m, u, h, b) ->
                new VideoUnderstandClient.HttpResponse(401, "{\"error\":\"bad key\"}"), 5_000L, 0L);
        expectError(() -> authFail.understand("https://www.tiktok.com/@a/video/1", "Hi", "auto", supadataOnly),
                "VIDEO_PROVIDER_AUTH_FAILED");
        VideoUnderstandClient notFound = new VideoUnderstandClient((m, u, h, b) ->
                new VideoUnderstandClient.HttpResponse(404, "{\"error\":\"not found\"}"), 5_000L, 0L);
        expectError(() -> notFound.understand("https://www.tiktok.com/@a/video/1", "Hi", "transcript", supadataOnly),
                "VIDEO_NOT_FOUND_OR_PRIVATE");

        VideoUnderstandClient timeoutGemini = new VideoUnderstandClient((m, u, h, b) -> {
            throw new SocketTimeoutException("Read timed out");
        }, 0, 0);
        expectError(() -> timeoutGemini.understand("https://youtu.be/dQw4w9WgXcQ", "Read", "auto", both),
                "VIDEO_PROVIDER_TIMEOUT");

        Path temp = Files.createTempDirectory("video-understand");
        Path stored = temp.resolve("video-understand.json");
        try {
            JSONObject status = VideoUnderstandClient.configure(stored,
                    new JSONObject().put("supadataApiKey", "test-provider-key").put("geminiModel", "gemini-custom"));
            check(status.getBoolean("supadataConfigured") && !status.toString().contains("test-provider-key"),
                    "provider status never returns credential values");
            check(Files.getPosixFilePermissions(stored).equals(PosixFilePermissions.fromString("rw-------")),
                    "configuration is private on disk");
            expectError(() -> VideoUnderstandClient.configure(stored, new JSONObject().put("geminiModel", "bad/model")),
                    "VIDEO_UNDERSTAND_CONFIG_INVALID");
            JSONObject cleared = VideoUnderstandClient.configure(stored, new JSONObject().put("supadataApiKey", ""));
            check(!cleared.getBoolean("supadataConfigured") && cleared.getString("geminiModel").equals("gemini-custom"),
                    "credential clearing preserves the other settings");
        } finally {
            Files.deleteIfExists(stored);
            Files.deleteIfExists(temp);
        }

        System.out.println("VideoUnderstandClientTest: " + checks + " checks passed");
    }
}
