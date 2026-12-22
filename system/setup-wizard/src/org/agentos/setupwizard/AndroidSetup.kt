// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.app.Activity
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.UserManager
import android.provider.Settings
import android.service.persistentdata.PersistentDataBlockManager

private fun homeIntent() = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)

internal class AndroidSetup(private val activity: Activity) : SetupSystem {
    private val resolver = activity.contentResolver
    private val pm = activity.packageManager
    private val google = ComponentName("com.google.android.setupwizard", "com.google.android.setupwizard.SetupWizardActivity")

    @Suppress("DEPRECATION") // Some devices still publish the legacy per-user FRP marker.
    override fun verificationRequired(): Boolean {
        // No persistent data partition on some emulators. A service error propagates to retry.
        val block = activity.getSystemService(PersistentDataBlockManager::class.java)
        return block?.isFactoryResetProtectionActive == true ||
            Settings.Secure.getInt(resolver, Settings.Secure.SECURE_FRP_MODE, 0) != 0 ||
            Settings.Global.getInt(resolver, Settings.Global.SECURE_FRP_MODE, 0) != 0
    }

    private fun hasGoogleHome(): Boolean = try {
        pm.getActivityInfo(google, PackageManager.ComponentInfoFlags.of(PackageManager.MATCH_SYSTEM_ONLY.toLong()))
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    fun openVerifier() {
        check(hasGoogleHome()) { "No system verification activity" }
        activity.startActivity(homeIntent().setComponent(google))
    }

    override fun deviceProvisioned() =
        Settings.Global.getInt(resolver, Settings.Global.DEVICE_PROVISIONED, 0) == 1

    override fun userComplete() = Settings.Secure.getInt(resolver, "user_setup_complete", 0) == 1

    override fun userUnlocked() = activity.getSystemService(UserManager::class.java)?.isUserUnlocked == true

    override fun provisionDevice() = activity.getSystemService(UserManager::class.java)!!.isSystemUser &&
        Settings.Global.putInt(resolver, Settings.Global.DEVICE_PROVISIONED, 1)

    override fun completeUser() = Settings.Secure.putInt(resolver, "user_setup_complete", 1)

    override fun restrictNavigation(restricted: Boolean) {
        // The manager owns the binder token. Keep it through rotation and external Settings
        // screens. A completed OTA that never acquired a token needs no status bar call.
        val manager = setupBars ?: if (restricted) {
            checkNotNull(activity.applicationContext.getSystemService(StatusBarManager::class.java))
                .also { setupBars = it }
        } else return
        try {
            // @SystemApi, absent from the public android.jar used for the development APK.
            StatusBarManager::class.java.getMethod("setDisabledForSetup", Boolean::class.javaPrimitiveType)
                .invoke(manager, restricted)
        } catch (failure: ReflectiveOperationException) {
            throw IllegalStateException("Could not change setup navigation", failure)
        }
        if (!restricted) setupBars = null
    }

    override fun releaseHome() {
        // Priority order is Taku Setup (9), Google Setup (5), Taku Home (2). Retire just
        // the setup entry points for this user, never the Google package or its services.
        val flags = PackageManager.DONT_KILL_APP or PackageManager.SYNCHRONOUS
        fun disable(component: ComponentName) = PackageManager.ComponentEnabledSetting(
            component, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, flags
        )
        val changes = mutableListOf(disable(activity.componentName))
        if (hasGoogleHome()) changes.add(disable(google))
        pm.setComponentEnabledSettings(changes)
    }

    private companion object {
        var setupBars: StatusBarManager? = null
    }
}
