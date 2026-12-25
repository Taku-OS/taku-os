// SPDX-License-Identifier: Apache-2.0
package com.stevesoltys.seedvault.restore

/**
 * One app-data restore attempt: it starts once and ends once, by a result or by the user.
 * Callers hold the owning manager's lock. Late Android callbacks never revive an ended attempt.
 */
internal class RestoreAttempt {
    enum class State { NEW, RUNNING, FINISHED, CANCELLED }
    enum class Start { RESTORE, NOTHING_SELECTED, IGNORE }

    var state = State.NEW
        private set
    private var setRequests = 0

    val running get() = state == State.RUNNING

    /** Android rejects an empty package list. Nothing selected completes without a session. */
    fun start(packages: Int): Start = when {
        state != State.NEW -> Start.IGNORE
        packages == 0 -> Start.NOTHING_SELECTED.also { state = State.FINISHED }
        else -> Start.RESTORE.also { state = State.RUNNING }
    }

    /** Publish a result only for the first end of an attempt that the user did not cancel. */
    fun finish(): Boolean = (state == State.NEW || state == State.RUNNING).also {
        if (it) state = State.FINISHED
    }

    /** True if this call ended the attempt. Cancelling after a result changes nothing. */
    fun cancel(): Boolean = (state == State.NEW || state == State.RUNNING).also {
        if (it) state = State.CANCELLED
    }

    /**
     * A slow or briefly unavailable source can report no restore sets. Ask Android once more.
     * After that, restorePackages() decides as upstream does: it rejects a token it did not cache.
     */
    fun requestSetsAgain(found: Boolean): Boolean = !found && setRequests++ == 0
}

/** What Back does on the setup progress page and its result prompts. */
internal enum class SetupRestoreBack {
    /** Restore still running: confirm, then stop the session and return to the wizard. */
    ASK_TO_STOP,
    /** Failed: return to the wizard without a success result. It offers retry or set up as new. */
    LEAVE,
    /** Succeeded: the same step as Continue. */
    CONTINUE;

    companion object {
        /** [failed] is null while no result exists. */
        fun of(failed: Boolean?) = when (failed) {
            null -> ASK_TO_STOP
            true -> LEAVE
            false -> CONTINUE
        }
    }
}
