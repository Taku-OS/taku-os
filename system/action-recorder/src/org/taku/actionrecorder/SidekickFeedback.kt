package org.taku.actionrecorder

/** Keep the same guidance for local, provider and System AI failures. */
internal enum class SidekickFeedback {
    EXPIRED, TIMEOUT, AI_OFF, DENIED, NO_TEXT, DETAIL, UNAVAILABLE;

    companion object {
        fun from(code: String, reason: String?): SidekickFeedback = when {
            code == "SIDEKICK_SELECTION_EXPIRED" -> EXPIRED
            code.contains("TIMEOUT") || reason == "timeout" -> TIMEOUT
            code == "AI_DISABLED" || reason in setOf("paused", "assistant_off") -> AI_OFF
            code in setOf("PERMISSION_DENIED", "USER_LOCKED", "USER_UNAVAILABLE", "ATTACHMENT_ACCESS_DENIED") -> DENIED
            code == "NO_TEXT" -> NO_TEXT
            !reason.isNullOrEmpty() -> DETAIL
            else -> UNAVAILABLE
        }
    }
}
