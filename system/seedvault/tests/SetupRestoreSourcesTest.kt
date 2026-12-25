// SPDX-License-Identifier: Apache-2.0
package com.stevesoltys.seedvault.ui.storage

internal fun testSetupRestoreSources() {
    val keyboard = "org.agentos.inputmethod.provider"
    check(!isSetupRestoreRoot(keyboard, "files") { false })
    check(isSetupRestoreRoot(keyboard, "files") { true })
    val generalStorage = listOf(
        "com.android.externalstorage.documents" to "primary:",
        "com.android.externalstorage.documents" to "1234-5678:",
        "de.felixnuesse.extract.vcp" to "remote",
        "example.documents" to "files",
    )
    for ((authority, document) in generalStorage) {
        check(isSetupRestoreRoot(authority, document) { error("General providers must not be probed") })
    }
    println("Setup restore sources tests passed")
}
