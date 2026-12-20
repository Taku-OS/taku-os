package org.agentos.live.panel

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * A panel while the user is still shaping it by voice: a fragment of HTML that a fast model rewrites on every request.
 * Each finished rewrite is a revision the user can go back to. Saving hands the last one, with everything that was asked
 * for, to whoever builds the real panel.
 *
 * A request that arrives while one is being written replaces it: both are then written together from the last revision.
 * All of it runs on the thread of [scope].
 */
internal class DraftPanel(
    private val scope: CoroutineScope,
    private val writer: Writer,
    private val surface: Surface,
    /** A request came to nothing. Says why, for the model. */
    private val failed: (String) -> Unit,
    /** The draft as it was left, when this is not a new panel. */
    initial: Revision? = null,
) {
    /** [current] is null for a new panel. [selected] is the element the user pointed at, as it stands in [current]. */
    data class Ask(
        val requests: List<String>,
        val current: String?,
        val selected: String?,
    )

    interface Writer {
        /** The whole fragment. [heard] gets what there is of it so far, each time more. Cancellation ends it. */
        suspend fun write(
            ask: Ask,
            heard: (String) -> Unit,
        ): String

        /** [revision] made to work: the same fragment, followed by the script that runs it. */
        suspend fun build(revision: Revision): String
    }

    interface Surface {
        /** [writing]: more of it is on the way. */
        fun show(
            html: String,
            writing: Boolean,
        )

        fun close()
    }

    /** [requests]: everything asked for up to here, oldest first. */
    class Revision(
        val html: String,
        val requests: List<String>,
    )

    private val revisions = ArrayList<Revision>().apply { initial?.let(::add) }
    private var waiting = emptyList<String>()
    private var selected: String? = null
    private var writing: Job? = null

    val isOpen get() = revisions.isNotEmpty() || writing != null
    val isWriting get() = writing != null

    /** Make the panel, or change the one that is there. */
    fun request(text: String) {
        writing?.cancel()
        waiting = waiting + text
        val base = revisions.lastOrNull()
        val ask = Ask(waiting, base?.html, selected.takeIf { base != null })
        if (base == null) surface.show("", writing = true)
        writing =
            scope.launch {
                val html =
                    try {
                        DraftHtml.fragment(writer.write(ask) { surface.show(DraftHtml.fragment(it), writing = true) })
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        null.also { failed(error.message ?: "the draft model did not answer") }
                    }
                writing = null
                waiting = emptyList()
                if (html != null && DraftHtml.usable(html)) {
                    revisions += Revision(html, base?.requests.orEmpty() + ask.requests)
                    if (revisions.size > MOST) revisions.removeAt(0)
                    selected = null
                } else if (html != null) {
                    failed("the draft model wrote nothing that can be shown")
                }
                settle()
            }
    }

    /** The user pointed at [element], or at nothing. It goes with the next request. */
    fun select(element: String?) {
        selected = element?.take(DraftHtml.MAX_SELECTED)
    }

    /** Drops what is being written, else the last revision. False when there is nothing to go back to. */
    fun undo(): Boolean {
        val job = writing
        if (job != null) {
            job.cancel()
            writing = null
            waiting = emptyList()
        } else {
            if (revisions.size < 2) return false
            revisions.removeAt(revisions.lastIndex)
        }
        selected = null
        settle()
        return true
    }

    /** The draft to build from, or null while there is none or it is still being written. */
    fun settled(): Revision? = revisions.lastOrNull().takeIf { writing == null }

    fun close() {
        writing?.cancel()
        writing = null
        waiting = emptyList()
        selected = null
        revisions.clear()
        surface.close()
    }

    private fun settle() {
        val last = revisions.lastOrNull()
        if (last == null) surface.close() else surface.show(last.html, writing = false)
    }

    private companion object {
        const val MOST = 20
    }
}
