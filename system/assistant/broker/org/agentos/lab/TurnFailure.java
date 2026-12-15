package org.agentos.lab;

import org.json.JSONObject;

/** A closed set of diagnostics for failed runtime turns. Never persist provider text or identifiers. */
enum TurnFailure {
    TURN_USAGE_LIMIT("The model usage limit has been reached."),
    TURN_SESSION_BUDGET("The current session budget has been reached."),
    TURN_RATE_LIMIT("The model service is limiting requests."),
    TURN_OVERLOADED("The model service is overloaded."),
    TURN_SERVER_ERROR("The model service returned a server error."),
    TURN_UNAUTHORIZED("The model service rejected authentication."),
    TURN_FORBIDDEN("The model service denied access."),
    TURN_BAD_REQUEST("The model service rejected the request."),
    TURN_CONTEXT_LIMIT("The conversation exceeds the model context window."),
    TURN_HTTP_FAILED("The model HTTP request failed."),
    TURN_STREAM_FAILED("The model response stream could not connect."),
    TURN_DISCONNECTED("The model response stream disconnected before completion."),
    TURN_ATTEMPTS_EXHAUSTED("The model request exhausted its attempts.");

    final String message;

    TurnFailure(String explanation) {
        message = "[" + name() + "] " + explanation;
    }

    static TurnFailure fromMessage(String message) {
        for (TurnFailure value : values()) if (value.message.equals(message)) return value;
        return null;
    }

    static TurnFailure from(JSONObject error) {
        Object info = error == null ? null : error.opt("codexErrorInfo");
        if (info instanceof String tag) {
            return switch (tag) {
                case "usageLimitExceeded" -> TURN_USAGE_LIMIT;
                case "sessionBudgetExceeded" -> TURN_SESSION_BUDGET;
                case "rateLimitExceeded" -> TURN_RATE_LIMIT;
                case "serverOverloaded" -> TURN_OVERLOADED;
                case "internalServerError" -> TURN_SERVER_ERROR;
                case "unauthorized" -> TURN_UNAUTHORIZED;
                case "badRequest" -> TURN_BAD_REQUEST;
                case "contextWindowExceeded" -> TURN_CONTEXT_LIMIT;
                default -> null;
            };
        }
        // The runtime serializes transport errors as single-tag objects with an optional status.
        if (!(info instanceof JSONObject tags) || tags.length() != 1) return null;
        String tag = tags.keys().next();
        JSONObject detail = tags.optJSONObject(tag);
        if (detail == null) return null;
        TurnFailure transport = switch (tag) {
            case "httpConnectionFailed" -> TURN_HTTP_FAILED;
            case "responseStreamConnectionFailed" -> TURN_STREAM_FAILED;
            case "responseStreamDisconnected" -> TURN_DISCONNECTED;
            case "responseTooManyFailedAttempts" -> TURN_ATTEMPTS_EXHAUSTED;
            default -> null;
        };
        if (transport == null) return null;
        Object status = detail.opt("httpStatusCode");
        if (!(status instanceof Integer code)) return transport;
        if (code == 401) return TURN_UNAUTHORIZED;
        if (code == 403) return TURN_FORBIDDEN;
        if (code == 429) return TURN_RATE_LIMIT;
        if (code >= 500 && code < 600) return TURN_SERVER_ERROR;
        return transport;
    }
}
