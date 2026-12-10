// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * Runs the Taku Audio page's settings requests one at a time. An answer can be older than a change saved while
 * it was on its way (the wake notification's Stop, an Agent), so a focus refresh that arrives during a request
 * is kept and read once after it instead of being dropped. All calls and callbacks are on the main thread;
 * only [execute] runs in [background].
 */
internal class AudioHomeRequests(
    private val execute: (AudioSettingsCommand) -> AudioSettingsSnapshot,
    private val background: (() -> Unit) -> Unit,
    private val main: (() -> Unit) -> Unit,
    private val gone: () -> Boolean,
    private val started: (AudioSettingsCommand) -> Unit,
    private val finished: (AudioSettingsCommand, AudioSettingsSnapshot?, AudioSettingsFailure?) -> Unit,
) {
    var busy = false
        private set
    /** True inside [finished] when a read follows at once, so the page does not act on the answer it just got. */
    var refreshDue = false
        private set

    fun request(command: AudioSettingsCommand) {
        if (busy || gone()) return
        busy = true
        started(command)
        background {
            try {
                val next = execute(command)
                main {
                    if (gone()) return@main
                    busy = false
                    finished(command, next, null)
                    if (refreshDue) { refreshDue = false; request(AudioSettingsCommand.Read) }
                }
            } catch (error: AudioSettingsFailure) {
                main {
                    if (gone()) return@main
                    busy = false
                    refreshDue = false // The page shows the failure and waits for the user's retry.
                    finished(command, null, error)
                }
            }
        }
    }

    /**
     * The page regained focus: read once after the request in flight, which may be the first load or a retry
     * with nothing shown yet. Without one, read now if the page [shows] settings; a page showing a failure or
     * nothing waits for the user. Repeated calls add nothing.
     */
    fun refreshOnFocus(shows: Boolean) { if (busy) refreshDue = true else if (shows) request(AudioSettingsCommand.Read) }

    /** The page is paused; returning to it reads again, so nothing is owed for the focus it had. */
    fun left() { refreshDue = false }
}
