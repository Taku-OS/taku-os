// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

/**
 * 08D: Back returns to the page the user actually came from, not the previous page in order.
 * The visited pages are kept, oldest first, in a per-user Secure setting (readable before
 * unlock) so Back still works after a restart. The eSIM detour is never recorded: Back from a
 * later page returns to the SIM page, as the design's detour does.
 */
internal class SetupHistory(ids: List<String> = emptyList()) {
    private val pages = ids.mapNotNull { id -> Page.entries.find { it.id == id } }.toMutableList()

    val size get() = pages.size
    val returningToBackup get() = pages.lastOrNull() == Page.RESTORE

    /** Leaving [from] for [to] going forward (Continue, a row, a detour). */
    fun forward(from: Page?, to: Page) {
        if (from == null || from == to || from in Page.DETOUR) return
        // Returning to a page already on the stack (e.g. 11 → 09 → 11) ends the loop there.
        // 06.3 borrows the Wi-Fi page. Keep the first 03 and everything visited since it.
        val existing = if (from == Page.RESTORE && to == Page.WIFI) -1 else pages.indexOf(to)
        if (existing >= 0) {
            while (pages.size > existing) pages.removeAt(pages.size - 1)
        }
        if (pages.lastOrNull() != from) pages += from
        while (pages.size > MAX) pages.removeAt(0)
    }

    /** Where Back goes from [current]: the latest visited page still available, else page order. */
    fun back(current: Page, available: (Page) -> Boolean): Page {
        if (current == Page.INFO || current == Page.ACCESS || current in Page.DETOUR) {
            return current.move(false, available)
        }
        while (pages.isNotEmpty()) {
            val page = pages.removeAt(pages.size - 1)
            // 01.1 and 01.2 are side pages of Welcome, never a Back target from the flow.
            if (page == current || page == Page.INFO || page == Page.ACCESS) continue
            if (page == Page.WELCOME || available(page)) return page
        }
        return current.move(false, available)
    }

    fun encode(): String? = pages.takeIf { it.isNotEmpty() }?.joinToString(",") { it.id }

    companion object {
        const val MAX = 32
        fun decode(value: String?) = SetupHistory(value?.split(',')?.filter { it.isNotBlank() }.orEmpty())
    }
}
