// SPDX-License-Identifier: Apache-2.0
package com.stevesoltys.seedvault.restore

import com.stevesoltys.seedvault.ui.recoverycode.testSetupRecoveryWords
import com.stevesoltys.seedvault.ui.storage.testSetupRestoreSources

fun main() {
    testSetupRestoreSources()
    testSetupRecoveryWords()
    testRestoreAttempt()
    val pm = "@pm@"
    val count = RestoreProgressCounter(listOf(pm, "first", "second", "third", "first"), pm)
    check(count.processed(pm) == null)
    check(count.processed("not requested") == null)
    check(count.processed("second") == 33)
    check(count.processed("second") == null)
    check(count.processed("first") == 66)
    check(count.processed("third") == 99) // only the final system result can report 100
    check(count.processed("third") == null)
    check(RestoreProgressCounter(listOf(pm), pm).processed(pm) == null)
    val retry = RestoreProgressCounter(listOf("first", "second"), pm)
    check(retry.processed("first") == 50)
    println("Restore progress tests passed")
}
