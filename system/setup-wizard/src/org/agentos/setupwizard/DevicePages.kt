// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.content.Context
import android.content.pm.PackageManager
import android.os.UserManager
import java.io.File
import org.agentos.design.TakuButtonHierarchy

private const val UPDATER = "org.lineageos.updater"
private const val RECOVERY_UPDATE = "persist.vendor.recovery_update"

private fun Context.isOwner() = getSystemService(UserManager::class.java)?.isSystemUser == true

// Same vendor capability and opt-out as Lineage SetupWizard. Never run the installer.
// A missing/untrusted Updater is not evidence that this device supports recovery updates.
internal fun Context.supportsRecoveryUpdates(): Boolean = runCatching {
    if (!isOwner() || !File("/vendor/bin/install-recovery.sh").exists()) return false
    val flags = PackageManager.ApplicationInfoFlags.of(PackageManager.MATCH_SYSTEM_ONLY.toLong())
    val updater = packageManager.getApplicationInfo(UPDATER, flags)
    if (!updater.enabled) return false
    val res = packageManager.getResourcesForApplication(updater)
    val hidden = res.getIdentifier("config_hideRecoveryUpdate", "bool", UPDATER)
    hidden == 0 || !res.getBoolean(hidden)
}.getOrDefault(false)

// SystemProperties is only available to the platform build, not the public host SDK.
private fun Context.applyRecoveryPreference(enabled: Boolean) = saveRecoveryPreference(
    supported = supportsRecoveryUpdates(),
    enabled = enabled,
    write = { value ->
        Class.forName("android.os.SystemProperties")
            .getMethod("set", String::class.java, String::class.java).invoke(null, RECOVERY_UPDATE, value)
    },
    read = {
        Class.forName("android.os.SystemProperties")
            .getMethod("get", String::class.java).invoke(null, RECOVERY_UPDATE) as String
    }
)

internal fun WizardUi.recoveryUpdatesPage() {
    header(text(R.string.recovery_title), text(R.string.recovery_hint))
    group { row(text(R.string.recovery_name), text(R.string.recovery_devices)) }
    fun choose(enabled: Boolean) {
        when (context.applyRecoveryPreference(enabled)) {
            RecoveryChoice.SAVED -> next()
            RecoveryChoice.UNSUPPORTED -> {
                if (enabled) message(text(R.string.setup_unavailable_action)) else next()
            }
            RecoveryChoice.FAILED -> confirm(text(R.string.recovery_title), text(R.string.recovery_error),
                text(R.string.setup_continue), negative = text(R.string.setup_go_back)) { next() }
        }
    }
    action(text(R.string.recovery_enable)) { choose(true) }
    secondary(text(R.string.recovery_keep), TakuButtonHierarchy.SECONDARY) { choose(false) }
}
