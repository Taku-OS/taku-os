// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

/**
 * Failures of the setup HOME, kept in a per-user Secure setting so they survive a process crash and
 * a reboot and are readable before the user unlocks. Format: `<page id>:<count>:<total>`.
 *
 * `count` is consecutive failures of the same page; `total` is every failure since setup started.
 * A page that keeps failing is skipped. Too many failures overall end in a minimal screen that can
 * still finish setup, so a broken page can never keep the phone in a crash loop.
 */
internal data class SetupFailures(val page: String? = null, val count: Int = 0, val total: Int = 0) {
    fun record(pageId: String) =
        SetupFailures(pageId, if (page == pageId) count + 1 else 1, total + 1)

    /** The page drew and the user moved on: its streak ends, the overall total stays. */
    fun cleared(pageId: String) = if (page == pageId) copy(page = null, count = 0) else this

    fun encode(): String? = if (total == 0) null else "${page.orEmpty()}:$count:$total"

    companion object {
        const val SKIP_AFTER = 2
        const val SAFE_AFTER = 5

        fun decode(value: String?): SetupFailures {
            val parts = value?.split(':') ?: return SetupFailures()
            if (parts.size != 3) return SetupFailures()
            val count = parts[1].toIntOrNull()?.coerceIn(0, 1000) ?: return SetupFailures()
            val total = parts[2].toIntOrNull()?.coerceIn(0, 1000) ?: return SetupFailures()
            return SetupFailures(parts[0].ifEmpty { null }, count, total)
        }
    }
}

internal sealed interface Resume {
    data class Show(val page: Page) : Resume
    /** Too many failures, or nothing left to skip to: offer Finish setup on a plain screen. */
    data object Safe : Resume
}

/** Where to resume after a restart, skipping a page that failed [SetupFailures.SKIP_AFTER] times. */
internal fun resumeAfterFailures(saved: Page, failures: SetupFailures, available: (Page) -> Boolean): Resume {
    if (failures.total >= SetupFailures.SAFE_AFTER) return Resume.Safe
    if (failures.page != saved.id || failures.count < SetupFailures.SKIP_AFTER) return Resume.Show(saved)
    if (saved == Page.READY) return Resume.Safe
    val next = saved.move(true, available)
    return if (next == saved) Resume.Safe else Resume.Show(next)
}
