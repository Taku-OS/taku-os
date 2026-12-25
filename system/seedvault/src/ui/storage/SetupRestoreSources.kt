// SPDX-License-Identifier: Apache-2.0
package com.stevesoltys.seedvault.ui.storage

/** The keyboard provider exposes its own external-files directory as a writable SAF root.
 * It qualifies for Seedvault's generic root discovery, but is not a general storage location.
 * Only offer this app-specific root when a recognized Seedvault backup is present. */
internal fun isSetupRestoreRoot(authority: String, documentId: String, hasSupportedBackup: () -> Boolean): Boolean =
    authority != "org.agentos.inputmethod.provider" || documentId != "files" || hasSupportedBackup()

/**
 * 06.3 result for the setup wizard: WebDAV needs a network. The wizard shows its own Wi-Fi page
 * with Return to backup, then opens RESTORE_BACKUP again. The value is setupcompat's
 * ResultCodes.RESULT_FIRST_SETUP_USER (Activity.RESULT_FIRST_USER + 100), so it can't collide
 * with RESULT_OK, RESULT_CANCELED or the setupcompat skip/retry codes.
 */
internal const val RESULT_NEEDS_WIFI = 1 + 100

/** Boolean extra (always true) in the [RESULT_NEEDS_WIFI] result data. */
internal const val EXTRA_NEEDS_WIFI = "org.agentos.setupwizard.extra.NEEDS_WIFI"

/** Trimmed WebDAV address, or null when the user left it empty. Upstream rejects a blank URL too. */
internal fun webDavAddress(input: CharSequence?): String? = input?.toString()?.trim()?.takeIf { it.isNotEmpty() }
