package org.taku.tryon.realtime;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Bounded synchronous API; invoke from an Activity-owned worker, never the main thread. */
public final class MeetingLookRecommendationClient {
    public static final String SCHEMA = "taku.meeting-look.recommendation.v1";
    private static final Uri URI = Uri.parse("content://org.agentos.assistant.meeting-look");
    private static final ThreadPoolExecutor IO = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(6), task -> { Thread thread = new Thread(task, "meeting-look-proposal-api"); thread.setDaemon(true); return thread; },
            new ThreadPoolExecutor.AbortPolicy());
    private static final Set<String> ERRORS = Set.of("invalid_request", "invalid_model_response", "permission_denied", "not_found",
            "stale_proposal", "already_consumed", "route_changed", "expired", "cancelled", "timeout", "busy", "unavailable",
            "system_ai_disabled", "model_not_configured", "generation_failed", "invalid_response");
    private final Context context;
    static { IO.allowCoreThreadTimeOut(true); }

    public MeetingLookRecommendationClient(Context context) { this.context = context.getApplicationContext(); }
    public Result describe() { return call("describe", extras()); }
    public Result begin(String text, String language, String meetingTitle, String previousProposalId) {
        if (text == null || text.isBlank() || text.length() > 1000 || text.indexOf('\0') >= 0
                || !("en-US".equals(language) || "zh-CN".equals(language))
                || meetingTitle != null && (meetingTitle.length() > 160 || meetingTitle.indexOf('\0') >= 0)
                || previousProposalId != null && !previousProposalId.isEmpty() && !id(previousProposalId)) return Result.failure("invalid_request");
        Bundle input = extras(); input.putString("text", text); input.putString("language", language);
        if (meetingTitle != null && !meetingTitle.isEmpty()) input.putString("meetingTitle", meetingTitle);
        if (previousProposalId != null && !previousProposalId.isEmpty()) input.putString("previousProposalId", previousProposalId);
        return call("begin", input);
    }
    public Result status(String requestId) { return byId("status", requestId, null); }
    public Result confirm(String requestId, String proposalId) { return byId("confirm", requestId, proposalId); }
    public Result cancel(String requestId) { return byId("cancel", requestId, null); }
    private Result byId(String method, String requestId, String proposalId) {
        if (!id(requestId) || method.equals("confirm") && !id(proposalId)) return Result.failure("invalid_request");
        Bundle input = extras(); input.putString("requestId", requestId);
        if (method.equals("confirm")) input.putString("proposalId", proposalId); return call(method, input);
    }
    private static Bundle extras() { Bundle result = new Bundle(); result.putString("schema", SCHEMA); return result; }
    private Result call(String method, Bundle input) {
        Future<Bundle> future = null;
        try {
            future = IO.submit(() -> context.getContentResolver().call(URI, method, null, input));
            Bundle response = future.get(48, TimeUnit.SECONDS);
            return Result.read(response, method, input.getString("requestId", ""));
        } catch (TimeoutException timeout) { if (future != null) future.cancel(true); return Result.failure("timeout"); }
        catch (InterruptedException interrupted) { if (future != null) future.cancel(true); Thread.currentThread().interrupt(); return Result.failure("cancelled"); }
        catch (Exception unavailable) { return Result.failure("unavailable"); }
        finally { IO.purge(); }
    }
    private static boolean id(String value) { return value != null && value.matches("[a-f0-9]{32}"); }

    public static final class Result {
        public final boolean ok;
        public final String state, intent, requestId, id, proposalId, title, reason, garmentPrompt, question, errorCode;
        public final long expiresAtElapsedMs;
        private Result(boolean ok, String state, String intent, String requestId, String proposalId, String title,
                       String reason, String garmentPrompt, String question, String errorCode, long expiresAtElapsedMs) {
            this.ok = ok; this.state = state; this.intent = intent; this.requestId = requestId; this.id = requestId;
            this.proposalId = proposalId; this.title = title; this.reason = reason; this.garmentPrompt = garmentPrompt;
            this.question = question; this.errorCode = errorCode; this.expiresAtElapsedMs = expiresAtElapsedMs;
        }
        private static Result read(Bundle value, String method, String expectedRequestId) {
            if (value == null || !SCHEMA.equals(value.getString("schema"))) return failure("invalid_response");
            try {
                boolean ok = value.getBoolean("ok", false); String state = string(value, "state", 16);
                String requestId = string(value, "requestId", 32), proposalId = string(value, "proposalId", 32);
                String intent = string(value, "intent", 16), title = string(value, "title", 100), reason = string(value, "reason", 400);
                String garment = string(value, "garmentPrompt", 1000), question = string(value, "question", 240), error = string(value, "errorCode", 48);
                if (!Set.of("idle", "pending", "ready", "confirmed", "cancelled", "error").contains(state)
                        || !requestId.isEmpty() && !id(requestId) || !proposalId.isEmpty() && !id(proposalId)
                        || !intent.isEmpty() && !Set.of("meeting_look", "general", "clarify", "cancel").contains(intent)
                        || !error.isEmpty() && !ERRORS.contains(error)) return failure("invalid_response");
                if (!expectedRequestId.isEmpty() && !requestId.isEmpty() && !requestId.equals(expectedRequestId)) return failure("invalid_response");
                if (state.equals("pending") && (!id(requestId) || !intent.isEmpty() || !garment.isEmpty())) return failure("invalid_response");
                if (state.equals("ready") && (!id(requestId) || intent.isEmpty())) return failure("invalid_response");
                if ((state.equals("confirmed") || state.equals("ready") && intent.equals("meeting_look"))
                        && (!id(requestId) || !id(proposalId) || title.isEmpty() || reason.isEmpty() || state.equals("confirmed") && method.equals("confirm") && garment.isEmpty())) return failure("invalid_response");
                if (method.equals("confirm") && ok && (!state.equals("confirmed") || !intent.equals("meeting_look") || garment.isEmpty())) return failure("invalid_response");
                if (!intent.equals("meeting_look") && (!proposalId.isEmpty() || !garment.isEmpty())) return failure("invalid_response");
                if (!ok && error.isEmpty()) return failure("invalid_response");
                return new Result(ok, state, intent, requestId, proposalId, title, reason, garment, question, error, value.getLong("expiresAtElapsedMs", 0));
            } catch (RuntimeException malformed) { return failure("invalid_response"); }
        }
        private static String string(Bundle value, String name, int maximum) {
            Object raw = value.get(name); if (!(raw instanceof String)) throw new IllegalArgumentException();
            String result = (String) raw; if (result.length() > maximum || result.indexOf('\0') >= 0) throw new IllegalArgumentException(); return result;
        }
        private static Result failure(String error) { return new Result(false, "error", "", "", "", "", "", "", "", error, 0); }
    }
}
