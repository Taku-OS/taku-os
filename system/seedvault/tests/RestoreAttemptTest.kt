// SPDX-License-Identifier: Apache-2.0
package com.stevesoltys.seedvault.restore

import com.stevesoltys.seedvault.restore.RestoreAttempt.Start
import com.stevesoltys.seedvault.restore.RestoreAttempt.State

fun testRestoreAttempt() {
    // Nothing selected completes without a session and is not retried as a failure.
    RestoreAttempt().apply {
        check(start(0) == Start.NOTHING_SELECTED && state == State.FINISHED)
        check(start(3) == Start.IGNORE)
        check(!finish() && !cancel())
    }
    // A normal attempt publishes exactly one result. Cancel after a result changes nothing.
    RestoreAttempt().apply {
        check(start(2) == Start.RESTORE && running)
        check(finish() && state == State.FINISHED && !running)
        check(!finish() && !cancel() && state == State.FINISHED)
        check(start(2) == Start.IGNORE)
    }
    // Cancel while running: late callbacks and errors cannot publish a result.
    RestoreAttempt().apply {
        check(start(5) == Start.RESTORE)
        check(cancel() && state == State.CANCELLED && !running)
        check(!finish() && !cancel() && state == State.CANCELLED)
    }
    // Cancel before the worker started: the queued start never opens a session.
    RestoreAttempt().apply {
        check(cancel() && start(5) == Start.IGNORE && state == State.CANCELLED)
    }
    // A startup error before the session publishes its failure once.
    RestoreAttempt().apply {
        check(finish() && start(1) == Start.IGNORE)
    }
    // Missing restore sets: ask Android once more, then let restorePackages() decide.
    RestoreAttempt().apply {
        check(requestSetsAgain(found = false))
        check(!requestSetsAgain(found = false))
    }
    check(!RestoreAttempt().requestSetsAgain(found = true))
    // Back: running asks to stop; failure leaves for the wizard; success continues.
    check(SetupRestoreBack.of(null) == SetupRestoreBack.ASK_TO_STOP)
    check(SetupRestoreBack.of(true) == SetupRestoreBack.LEAVE)
    check(SetupRestoreBack.of(false) == SetupRestoreBack.CONTINUE)
    println("Restore attempt tests passed")
}
