// SPDX-License-Identifier: Apache-2.0
package com.stevesoltys.seedvault.restore

/** Count unique data packages only after Android advances past them. No timer or byte estimate. */
internal class RestoreProgressCounter(packages: Collection<String>, packageManager: String) {
    private val pending = packages.toMutableSet().apply { remove(packageManager) }
    private val total = pending.size

    fun processed(name: String): Int? {
        if (!pending.remove(name)) return null
        // The session can still fail after processing the last package.
        return ((total - pending.size) * 100 / total).coerceAtMost(99)
    }
}
