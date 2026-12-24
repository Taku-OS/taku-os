// SPDX-License-Identifier: Apache-2.0
package com.stevesoltys.seedvault.ui.storage

/** The keyboard provider exposes its own external-files directory as a writable SAF root.
 * It qualifies for Seedvault's generic root discovery, but is not a general storage location.
 * Only offer this app-specific root when a recognized Seedvault backup is present. */
internal fun isSetupRestoreRoot(authority: String, documentId: String, hasSupportedBackup: () -> Boolean): Boolean =
    authority != "org.agentos.inputmethod.provider" || documentId != "files" || hasSupportedBackup()
