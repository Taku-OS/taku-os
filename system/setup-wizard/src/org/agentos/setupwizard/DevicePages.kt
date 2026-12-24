// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.UserManager
import java.io.File

private const val DEVICE_SETUP = "org.lineageos.settings.device.SUW_SETTINGS"
private const val UPDATER = "org.lineageos.updater"
private const val RECOVERY_UPDATE = "persist.vendor.recovery_update"

private fun Context.isOwner() = getSystemService(UserManager::class.java)?.isSystemUser == true

internal fun Context.deviceSetupIntent(): Intent? = runCatching {
    if (!isOwner()) return null
    val intent = Intent(DEVICE_SETUP)
    val flags = PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY
    val target = packageManager.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(flags.toLong()))
        ?.activityInfo ?: return null
    if (!target.exported || target.packageName == "android" ||
        (target.permission != null && checkSelfPermission(target.permission) != PackageManager.PERMISSION_GRANTED)
    ) return null
    intent.setClassName(target.packageName, target.name)
}.getOrNull()

internal fun WizardUi.deviceSettingsPage() {
    header(text(R.string.device_title), text(R.string.device_hint))
    group { row(text(R.string.device_preferences), text(R.string.device_defaults)) }
    action(text(R.string.setup_continue)) {
        val intent = context.deviceSetupIntent()
        if (intent == null || !launch(intent) { result -> if (result == Activity.RESULT_OK) next() }) {
            message(text(R.string.setup_unavailable_action))
        }
    }
    secondary(text(R.string.security_later)) { activity.show(Page.LOCK) }
}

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
    secondary(text(R.string.recovery_keep)) { choose(false) }
}
