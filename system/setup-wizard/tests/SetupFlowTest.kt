// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.app.Activity
import android.hardware.biometrics.BiometricManager
import java.time.DayOfWeek
import java.time.YearMonth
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
    testWifiJoinRules()
    testSimRules()
    checkNavigationHandoff()
    checkFailureRecovery()
    checkFrpSignals()
    checkHistory()
    checkWheel()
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
    val optional = setOf(Page.RECOVERY_UPDATES, Page.NO_BIOMETRIC)
    val noExtras: (Page) -> Boolean = { it !in optional && it != Page.SIM && it != Page.BIOMETRIC }
    check(Page.entries.distinctBy { it.id }.size == Page.entries.size)
    for (recovery in listOf(false, true)) {
        // An unlocked device, a real lock with biometrics, and a lock without biometrics.
        for (afterLock in listOf(null, Page.BIOMETRIC, Page.NO_BIOMETRIC)) {
            val available: (Page) -> Boolean = {
                when (it) {
                    Page.RECOVERY_UPDATES -> recovery
                    Page.BIOMETRIC, Page.NO_BIOMETRIC -> it == afterLock
                    else -> true
                }
            }
            val flow = Page.entries.filter { available(it) && it != Page.INFO && it != Page.ACCESS && it !in Page.DETOUR }
            flow.forEachIndexed { i, page ->
                check(Page.restore(page.id, available) == page)
                check(page.move(true, available) == (flow.getOrNull(i + 1) ?: page))
                val back = if (page in optional) Page.LOCK
                    else flow.take(i).lastOrNull { it !in optional } ?: page
                check(page.move(false, available) == back)
            }
            check(Page.restore("D.1", available) == if (recovery) Page.RECOVERY_UPDATES else Page.LOCK)
            check(Page.restore("D.2", available) == if (recovery) Page.RECOVERY_UPDATES else Page.LOCK)
            check(Page.restore("D.3", available) == if (afterLock == Page.NO_BIOMETRIC) afterLock else Page.LOCK)
        }
    }
    // The eSIM detour: never part of Back/Continue, resumes in place, returns to SIM.
    val esim: (Page) -> Boolean = { true }
    check(Page.SIM.move(true, esim) == Page.TIME && Page.TIME.move(false, esim) == Page.SIM)
    for (page in Page.DETOUR) {
        check(Page.restore(page.id, esim) == page)
        check(page.move(false, esim) == Page.SIM)
        check(page.move(false) { it != Page.SIM } == Page.WIFI)
        check(page.move(true, esim) == Page.TIME)
        check(Page.restore(page.id) { it !in Page.DETOUR } == Page.TIME)
    }
    check(Page.INFO.move(false, noExtras) == Page.WELCOME)
    check(Page.ACCESS.move(false, noExtras) == Page.WELCOME)
    check(Page.restore(null, noExtras) == Page.WELCOME)
    check(Page.restore("unknown", noExtras) == Page.WELCOME)
    check(Page.restore("04", noExtras) == Page.TIME)
    check(Page.restore("11", noExtras) == Page.THEME)
    check(Page.DIAGNOSTICS.move(true, noExtras) == Page.LOCK)
    check(Page.LOCK.move(true, noExtras) == Page.THEME)

    check(saveRecoveryPreference(false, true, { error("unexpected write") }, { error("unexpected read") })
        == RecoveryChoice.UNSUPPORTED)
    for (enabled in listOf(true, false)) {
        var saved = ""
        check(saveRecoveryPreference(true, enabled, { saved = it }, { saved }) == RecoveryChoice.SAVED)
        check(saved == enabled.toString())
        check(saveRecoveryPreference(true, enabled, {}, { (!enabled).toString() }) == RecoveryChoice.FAILED)
        check(saveRecoveryPreference(true, enabled, { throw SecurityException() }, { saved }) == RecoveryChoice.FAILED)
        check(saveRecoveryPreference(true, enabled, {}, { throw ReflectiveOperationException() }) == RecoveryChoice.FAILED)
    }
    check(!isHomeSwipe(0f, 88f, 2f))
    check(!isHomeSwipe(-100f, 95f, 2f))
    check(!isHomeSwipe(0f, -180f, 2f))
    check(isHomeSwipe(30f, 89f, 2f))
}

private fun checkSettings() {
    val december = YearMonth.of(2026, 12)
    val cells = monthCells(december, DayOfWeek.SUNDAY)
    check(cells[0] == null && cells[2] == december.atDay(1))
    check(cells[19] == december.atDay(18) && cells[20] == december.atDay(19))
    check(cells[32] == december.atEndOfMonth() && cells[33] == null)
    check(monthCells(december, DayOfWeek.MONDAY)[1] == december.atDay(1))
    check(monthCells(YearMonth.of(2024, 2), DayOfWeek.SUNDAY).filterNotNull().size == 29)
    check(monthCells(YearMonth.of(2100, 2), DayOfWeek.MONDAY).filterNotNull().size == 28)
    check(monthCells(YearMonth.of(2026, 8), DayOfWeek.SUNDAY)[36]?.dayOfMonth == 31)

    val zones = setupTimeZones("UTC", arrayOf("Asia/Tokyo", "Asia/Kathmandu", "UTC", "America/St_Johns",
        "Africa/Asmara", "Africa/Asmera", "US/Pacific")) { id ->
        when (id) {
            "Africa/Asmera" -> "Africa/Asmara"
            "US/Pacific" -> "America/Los_Angeles"
            else -> id
        }
    }
    check(zones.take(7) == listOf("Asia/Tokyo", "Asia/Seoul", "Asia/Shanghai", "Asia/Singapore",
        "Europe/London", "America/Los_Angeles", "America/New_York"))
    check(zones.distinct() == zones && zones.containsAll(listOf("UTC", "Asia/Kathmandu", "America/St_Johns")))
    check("Africa/Asmara" in zones && "Africa/Asmera" !in zones && "US/Pacific" !in zones)
    fun offset(id: String, month: Int = Calendar.DECEMBER) = zoneOffsetLabel(java.util.TimeZone.getTimeZone(id),
        GregorianCalendar(2026, month, 18, 12, 0).timeInMillis)
    check(offset("Asia/Tokyo") == "GMT+9" && offset("Asia/Shanghai") == "GMT+8")
    check(offset("Europe/London") == "GMT+0" && offset("Europe/London", Calendar.JULY) == "GMT+1")
    check(offset("America/Los_Angeles") == "GMT-8" && offset("America/Los_Angeles", Calendar.JULY) == "GMT-7")
    check(offset("Asia/Kathmandu") == "GMT+5:45" && offset("America/St_Johns") == "GMT-3:30")

    for (autoZone in listOf(true, false)) for (autoTime in listOf(true, false)) {
        val editors = TimeEditors(autoZone, autoTime)
        val opened = mutableListOf<String>()
        val zone = editors.zone { opened += "zone" }
        val clock = editors.clock { opened += "clock" }
        check(opened.isEmpty())
        check((zone == null) == autoZone && (clock == null) == autoTime)
        zone?.invoke()
        clock?.invoke()
        check(("zone" in opened) == !autoZone && ("clock" in opened) == !autoTime)
    }

    // Confirm a date after waiting in the dialog, then a time just after midnight.
    val confirmed = GregorianCalendar(2026, Calendar.JUNE, 22, 15, 7, 42)
    check(manualTimeTarget(false, confirmed) { set(2026, Calendar.JUNE, 26) } ==
        GregorianCalendar(2026, Calendar.JUNE, 26, 15, 7, 42).timeInMillis)
    val midnight = GregorianCalendar(2026, Calendar.JUNE, 23, 0, 0)
    check(manualTimeTarget(false, midnight) { set(Calendar.HOUR_OF_DAY, 9) } ==
        GregorianCalendar(2026, Calendar.JUNE, 23, 9, 0).timeInMillis)
    check(manualTimeTarget(true, midnight) { error("Automatic time must not be edited") } == null)
    val years = 2024..2037
    check(manualTimeTarget(false, confirmed, years) { set(2024, Calendar.FEBRUARY, 29) } != null)
    check(manualTimeTarget(false, confirmed, years) { set(2025, Calendar.FEBRUARY, 29) } == null)
    check(manualTimeTarget(false, confirmed, years) { set(2023, Calendar.DECEMBER, 31) } == null)
    check(manualTimeTarget(false, confirmed, years) { set(2037, Calendar.DECEMBER, 31) } != null)
    check(manualTimeTarget(false, confirmed, years) { set(2038, Calendar.JANUARY, 1) } == null)
    check(confirmed[Calendar.DAY_OF_MONTH] == 22)
    val spring = GregorianCalendar(java.util.TimeZone.getTimeZone("America/Los_Angeles")).apply {
        set(2026, Calendar.MARCH, 8, 1, 30)
    }
    check(manualTimeTarget(false, spring) { set(Calendar.HOUR_OF_DAY, 2) } == null)
    check(manualTimeTarget(false, spring) { set(Calendar.HOUR_OF_DAY, 3) } != null)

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
    val finished = Activity.RESULT_FIRST_USER
    val enrolled = Biometrics.Sensors(true, true, true)
    check(canLeaveFingerprintSetup(finished, enrolled, true))
    check(canLeaveFingerprintSetup(finished + 1, Biometrics.Unavailable, false)) // explicit skip
    check(!canLeaveFingerprintSetup(finished, enrolled, false))
    check(!canLeaveFingerprintSetup(finished, enrolled.copy(fingerprint = false), true))
    check(!canLeaveFingerprintSetup(finished, enrolled.copy(ready = false), true))
    check(!canLeaveFingerprintSetup(finished, Biometrics.Unavailable, true))
    check(!canLeaveFingerprintSetup(finished + 2, enrolled, true)) // timeout
    check(!canLeaveFingerprintSetup(Activity.RESULT_CANCELED, enrolled, true))
}

private fun checkFailureRecovery() {
    val all = { _: Page -> true }
    val none = SetupFailures()
    check(SetupFailures.decode(null) == none && SetupFailures.decode("garbage") == none)
    check(SetupFailures.decode("09:x:1") == none && none.encode() == null)
    val once = none.record(Page.WIFI.id)
    check(once == SetupFailures("03", 1, 1) && SetupFailures.decode(once.encode()) == once)
    // One crash retries the same page; a second consecutive crash skips it.
    check(resumeAfterFailures(Page.WIFI, once, all) == Resume.Show(Page.WIFI))
    val twice = once.record(Page.WIFI.id)
    check(resumeAfterFailures(Page.WIFI, twice, all) == Resume.Show(Page.SIM))
    check(resumeAfterFailures(Page.WIFI, twice) { it != Page.SIM } == Resume.Show(Page.TIME))
    // A streak belongs to its page: other pages resume normally.
    check(resumeAfterFailures(Page.TIME, twice, all) == Resume.Show(Page.TIME))
    check(twice.record(Page.TIME.id) == SetupFailures("05", 1, 3))
    // Drawing another page ends the streak but not the total.
    check(twice.cleared("03") == SetupFailures(null, 0, 2) && twice.cleared("05") == twice)
    check(SetupFailures.decode(twice.cleared("03").encode()) == SetupFailures(null, 0, 2))
    // The last page can't be skipped, and too many failures overall end on the plain screen.
    check(resumeAfterFailures(Page.READY, SetupFailures("14", 2, 2), all) == Resume.Safe)
    check(resumeAfterFailures(Page.WELCOME, SetupFailures(null, 0, SetupFailures.SAFE_AFTER), all) == Resume.Safe)
    check(resumeAfterFailures(Page.WELCOME, SetupFailures("01", 2, 2), all) == Resume.Show(Page.LANGUAGE))
    check(SetupFailures.decode("03:99999:99999") == SetupFailures("03", 1000, 1000))
    println("Setup recovery: crash streaks, skip, plain finish screen and encoding passed")
}

private fun checkFrpSignals() {
    check(!frpActive(global = 0, secure = 0, block = false))
    check(!frpActive(global = 0, secure = 0, block = null))
    // The service and either setting each turn protection on; an unreachable service never turns it off.
    check(frpActive(global = 0, secure = 0, block = true))
    check(frpActive(global = 1, secure = 0, block = false))
    check(frpActive(global = 1, secure = 0, block = null))
    check(frpActive(global = 0, secure = 1, block = null))
    println("FRP signals passed")
}

private fun checkHistory() {
    val all = { _: Page -> true }
    val h = SetupHistory()
    // Welcome → language → Wi-Fi → time (no SIM) → restore.
    h.forward(Page.WELCOME, Page.LANGUAGE); h.forward(Page.LANGUAGE, Page.WIFI)
    h.forward(Page.WIFI, Page.TIME); h.forward(Page.TIME, Page.RESTORE)
    check(h.encode() == "01,02,03,05")
    check(SetupHistory.decode(h.encode()).encode() == h.encode())
    // Back returns to where the user came from, even if page order differs (SIM is skipped).
    check(h.back(Page.RESTORE) { it != Page.SIM } == Page.TIME)
    check(h.back(Page.TIME, all) == Page.WIFI)
    // Offline WebDAV visits Wi-Fi again, but must preserve the earlier Wi-Fi and time steps.
    val backup = SetupHistory.decode("01,02,03,05")
    repeat(2) {
        backup.forward(Page.RESTORE, Page.WIFI)
        val resumed = SetupHistory.decode(backup.encode())
        check(resumed.returningToBackup)
        check(resumed.back(Page.WIFI, all) == Page.RESTORE)
        check(!resumed.returningToBackup)
        check(resumed.back(Page.RESTORE, all) == Page.TIME)
        check(resumed.back(Page.TIME, all) == Page.WIFI)
        check(backup.back(Page.WIFI, all) == Page.RESTORE)
    }
    check(backup.encode() == "01,02,03,05")
    // An unavailable page on the stack is skipped.
    val g = SetupHistory(listOf("01", "02", "03", "04", "05"))
    check(g.back(Page.TIME) { it != Page.SIM } == Page.WIFI)
    // The eSIM detour is not recorded and its own Back returns to SIM.
    val e = SetupHistory(listOf("03"))
    e.forward(Page.SIM, Page.ESIM); e.forward(Page.ESIM, Page.ESIM_ACTIVATING); e.forward(Page.ESIM_ACTIVATING, Page.ESIM_READY)
    e.forward(Page.ESIM_READY, Page.TIME)
    check(e.encode() == "03,04")
    check(Page.ESIM_READY.let { e.back(it, all) } == Page.SIM)
    check(e.back(Page.TIME, all) == Page.SIM)
    // A loop back to an earlier page trims the stack.
    val l = SetupHistory(listOf("09", "11"))
    l.forward(Page.THEME, Page.LOCK)
    check(l.encode() == "12")
    // Side pages of Welcome go back to Welcome; empty history falls back to page order.
    check(SetupHistory().back(Page.INFO, all) == Page.WELCOME)
    check(SetupHistory().back(Page.WIFI, all) == Page.LANGUAGE)
    check(SetupHistory(List(40) { "02" }).size == 40 && SetupHistory().apply {
        repeat(40) { forward(Page.entries[it % 10 + 3], Page.entries[it % 10 + 4]) }
    }.size <= SetupHistory.MAX)
    println("Setup history: Back to the actual previous page, detour, loops and limits passed")
}

private fun checkWheel() {
    check(wheelIndex(0f, 60, true) == 0 && wheelIndex(59.6f, 60, true) == 0 && wheelIndex(-1f, 60, true) == 59)
    check(wheelIndex(1.4f, 2, false) == 1 && wheelIndex(-3f, 2, false) == 0 && wheelIndex(.49f, 2, false) == 0)
    println("Time drum index rules passed")
}

