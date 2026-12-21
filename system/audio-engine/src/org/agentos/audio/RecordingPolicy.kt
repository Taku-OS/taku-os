// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/** Shared recording limits. Durations are measured on the monotonic audio sample clock. */
internal data class RecordingConfig(
    val segmentSeconds: Int = 300,
    val maxBytes: Long = 500L * 1024 * 1024,
    val vad: Boolean = false,
    val autoTranscribe: Boolean = true,
    val diagnostics: Boolean = false,
    val discardOnStop: Boolean = false,
    val asrModel: String = DEFAULT_ASR,
    val speechOnly: Boolean = true,
) {
    val mediaBudget get() = maxBytes - 32L * 65536
    init {
        require(asrModel == DEFAULT_ASR || asrModel == LEGACY_ASR)
        require(segmentSeconds in 60..900)
        require(maxBytes in MIN_BYTES..MAX_BYTES)
    }
    companion object {
        const val DEFAULT_ASR = "x-asr-zh-en-punct-int8"
        const val LEGACY_ASR = "zipformer-zh-14m"
        fun revision(model: String) = when (model) {
            DEFAULT_ASR -> "2026-06-03"
            LEGACY_ASR -> "2023-02-23"
            "zipformer-en" -> "2023-06-26"
            else -> error("Unknown ASR")
        }
        const val MIN_BYTES = 10L * 1024 * 1024
        const val MAX_BYTES = 2L * 1024 * 1024 * 1024
    }
}

/** A user pause must never be cleared by the removal of a transient interruption. */
internal object RecordingPolicy {
    const val RATE = 16_000
    const val BIT_RATE = 32_000
    /** History and changes require a trusted caller and a currently unlocked device. */
    fun accessError(trusted: Boolean, unlocked: Boolean, method: String): String? = when {
        !trusted -> "PERMISSION_DENIED"
        !unlocked && method !in setOf("recording/status", "recording/stop", "recording/pause") -> "UNLOCK_REQUIRED"
        else -> null
    }

    fun playbackId(path: String?, mode: String): String? {
        if (mode != "r" || path == null || !path.startsWith("/recording/audio/")) return null
        val id = path.removePrefix("/recording/audio/")
        return id.takeIf { runCatching { java.util.UUID.fromString(it).toString() == it }.getOrDefault(false) }
    }

    data class Stored(val id: String, val startedAt: Long, val sizeBytes: Long)

    /** Oldest completed segments only. The active segment is never a rotation candidate. */
    fun evictions(segments: List<Stored>, maxBytes: Long): List<String> {
        require(maxBytes >= 0)
        require(segments.all { it.sizeBytes >= 0 })
        var total = segments.sumOf { it.sizeBytes }
        val remove = mutableListOf<String>()
        for (segment in segments.sortedWith(compareBy<Stored> { it.startedAt }.thenBy { it.id })) {
            if (total <= maxBytes) break
            remove.add(segment.id)
            total -= segment.sizeBytes
        }
        return remove
    }

    fun segmentComplete(samples: Long, settings: RecordingConfig): Boolean =
        samples >= settings.segmentSeconds.toLong() * RATE
}
