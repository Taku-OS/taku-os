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
    // 06.3 contract with the wizard: setupcompat RESULT_FIRST_SETUP_USER and a boolean extra.
    check(RESULT_NEEDS_WIFI == 101)
    check(EXTRA_NEEDS_WIFI == "org.agentos.setupwizard.extra.NEEDS_WIFI")
    check(webDavAddress(null) == null && webDavAddress("  \t") == null)
    check(webDavAddress(" https://dav.example/remote.php/webdav ") == "https://dav.example/remote.php/webdav")
    println("Setup restore sources tests passed")
}
