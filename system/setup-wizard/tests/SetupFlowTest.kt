// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.hardware.biometrics.BiometricManager
import java.util.Calendar
import java.util.GregorianCalendar

private class FakeSystem(
    var provisioned: Boolean = false,
    var complete: Boolean = false,
    var protected: Boolean = false,
    var unlocked: Boolean = true
) : SetupSystem {
    val calls = mutableListOf<String>()
    var writeDevice = true
    var writeUser = true
    var persistUser = true
    var restricted = false
    var failRestore = false
    var failHandoff = false
    override fun verificationRequired() = protected
    override fun deviceProvisioned() = provisioned
    override fun userComplete() = complete
    override fun userUnlocked() = unlocked
    override fun provisionDevice(): Boolean {
        calls += "device"
        provisioned = writeDevice
        return writeDevice
    }
    override fun completeUser(): Boolean {
        calls += "user"
        complete = writeUser && persistUser
        return writeUser
    }
    override fun restrictNavigation(restricted: Boolean) {
        if (!restricted) {
            check(provisioned && complete && !protected)
            check(!failRestore)
        }
        this.restricted = restricted
    }
    override fun releaseHome() {
        check(provisioned && complete && !protected && !restricted)
        check(!failHandoff)
        calls += "home"
    }
}

fun main() {
    checkPages()
    checkSettings()
    testFinishGesture()
    testSetupTiming()
    checkNavigationHandoff()
    val fresh = FakeSystem()
    repeat(3) { check(fresh.advance(false) == SetupStep.FINISH && fresh.calls.isEmpty()) }
    check(fresh.advance(true) == SetupStep.HOME)
    check(fresh.calls == listOf("device", "user", "home"))

    // A locked reboot with incomplete setup must not run routing or partial writes.
    for (flags in listOf(false to false, true to false, false to true)) {
        val reboot = FakeSystem(flags.first, flags.second, unlocked = false)
        check(reboot.advance(false) == SetupStep.WAIT_UNLOCK && reboot.restricted)
        check(reboot.advance(true) == SetupStep.WAIT_UNLOCK && reboot.calls.isEmpty())
        reboot.unlocked = true
        check(reboot.advance(false) == SetupStep.FINISH && reboot.calls.isEmpty())
        check(reboot.advance(true) == SetupStep.HOME)
        check(reboot.calls.count { it == "home" } == 1)
    }

    // A provisioned OTA must still retire this HOME for Android's FallbackHome.
    val upgraded = FakeSystem(provisioned = true, complete = true, unlocked = false)
    check(upgraded.advance(false) == SetupStep.HOME && upgraded.calls == listOf("home"))

    val lockedFrp = FakeSystem(protected = true, unlocked = false)
    check(lockedFrp.advance(true) == SetupStep.VERIFY && lockedFrp.calls.isEmpty() && lockedFrp.restricted)
    val frp = FakeSystem()
    check(frp.advance(false) == SetupStep.FINISH)
    frp.protected = true
    check(frp.advance(true) == SetupStep.VERIFY)
    check(frp.advance(false) == SetupStep.VERIFY && frp.calls.isEmpty())
    frp.protected = false
    check(frp.advance(false) == SetupStep.FINISH && frp.calls.isEmpty())

    val partial = FakeSystem()
    partial.writeDevice = false
    check(partial.advance(true) == SetupStep.RETRY && partial.calls == listOf("device") && partial.restricted)
    partial.writeDevice = true
    partial.writeUser = false
    check(partial.advance(true) == SetupStep.RETRY)
    check(partial.advance(false) == SetupStep.FINISH)
    partial.writeUser = true
    partial.persistUser = false
    check(partial.advance(true) == SetupStep.RETRY)
    partial.persistUser = true
    check(partial.advance(true) == SetupStep.HOME)
    check(partial.calls == listOf("device", "device", "user", "user", "user", "home"))
    println("Setup flow: routing, optional pages, home gestures, fresh, resume, locked reboot, upgrade, FRP, interrupted write and failed readback passed")
}

private fun checkNavigationHandoff() {
    val setup = FakeSystem()
    // Includes resuming after a credential screen and recreating the temporary HOME.
    repeat(2) { check(setup.advance(false) == SetupStep.FINISH && setup.restricted) }
    setup.failRestore = true
    check(runCatching { setup.advance(true) }.exceptionOrNull() is IllegalStateException)
    check(setup.restricted && setup.calls == listOf("device", "user"))
    setup.failRestore = false
    setup.failHandoff = true
    check(runCatching { setup.advance(false) }.exceptionOrNull() is IllegalStateException)
    check(setup.restricted && setup.calls == listOf("device", "user"))
    setup.failHandoff = false
    check(setup.advance(false) == SetupStep.HOME && !setup.restricted)
    check(setup.calls == listOf("device", "user", "home"))
}

private fun checkPages() {
    val all: (Page) -> Boolean = { true }
    val noExtras: (Page) -> Boolean = { it != Page.SIM && it != Page.BIOMETRIC }
    check(Page.entries.distinctBy { it.id }.size == Page.entries.size)
    for (available in listOf(all, noExtras)) {
        val flow = Page.entries.filter { available(it) && it != Page.INFO && it != Page.ACCESS }
        flow.forEachIndexed { i, page ->
            check(Page.restore(page.id, available) == page)
            check(page.move(true, available) == (flow.getOrNull(i + 1) ?: page))
            check(page.move(false, available) == (flow.getOrNull(i - 1) ?: page))
        }
        check(Page.INFO.move(false, available) == Page.WELCOME)
        check(Page.ACCESS.move(false, available) == Page.WELCOME)
        check(Page.restore(null, available) == Page.WELCOME)
        check(Page.restore("unknown", available) == Page.WELCOME)
    }
    check(Page.restore("04", noExtras) == Page.TIME)
    check(Page.restore("11", noExtras) == Page.THEME)
    check(!isHomeSwipe(0f, 88f, 2f))
    check(!isHomeSwipe(-100f, 95f, 2f))
    check(!isHomeSwipe(0f, -180f, 2f))
    check(isHomeSwipe(30f, 89f, 2f))
}

private fun checkSettings() {
    // Confirm a date after waiting in the dialog, then a time just after midnight.
    val confirmed = GregorianCalendar(2026, Calendar.JUNE, 22, 15, 7, 42)
    check(manualTimeTarget(false, confirmed) { set(2026, Calendar.JUNE, 26) } ==
        GregorianCalendar(2026, Calendar.JUNE, 26, 15, 7, 42).timeInMillis)
    val midnight = GregorianCalendar(2026, Calendar.JUNE, 23, 0, 0)
    check(manualTimeTarget(false, midnight) { set(Calendar.HOUR_OF_DAY, 9) } ==
        GregorianCalendar(2026, Calendar.JUNE, 23, 9, 0).timeInMillis)
    check(manualTimeTarget(true, midnight) { error("Automatic time must not be edited") } == null)

    for (status in listOf(null, BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE)) {
        val pending = biometricStep(true, false, status)
        check(Page.restore("11") { it != Page.BIOMETRIC || pending != null } == Page.BIOMETRIC)
        check(pending == Biometrics.Unavailable)
    }
    check(biometricStep(false, false, null) == null)
    check(biometricStep(true, false, BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE) == null)
    check(biometricStep(true, false, BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED) ==
        Biometrics.Sensors(true, false, false))
    check(biometricStep(false, true, BiometricManager.BIOMETRIC_SUCCESS) ==
        Biometrics.Sensors(false, true, true))
}
