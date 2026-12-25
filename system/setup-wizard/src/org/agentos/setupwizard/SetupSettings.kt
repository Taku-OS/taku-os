// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.app.Activity
import android.hardware.biometrics.BiometricManager
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.abs

/** Independent locks for the two automatic settings. Read-only rows have no click target. */
internal class TimeEditors(private val autoZone: Boolean, private val autoTime: Boolean) {
    fun zone(open: () -> Unit): (() -> Unit)? = if (autoZone) null else open
    fun clock(open: () -> Unit): (() -> Unit)? = if (autoTime) null else open
}

internal val commonTimeZones = listOf("Asia/Tokyo", "Asia/Seoul", "Asia/Shanghai", "Asia/Singapore",
    "Europe/London", "America/Los_Angeles", "America/New_York")

// Collapse legacy links (e.g. Africa/Asmera) without merging cities that merely share an offset.
internal fun setupTimeZones(current: String, available: Array<String>, canonical: (String) -> String): List<String> =
    (commonTimeZones + current + available.filter { '/' in it }.sorted()).distinctBy(canonical)

/** 05.2 uses short whole hours. Keep non-hour offsets and the date's daylight saving adjustment. */
internal fun zoneOffsetLabel(zone: TimeZone, instant: Long): String {
    val minutes = zone.getOffset(instant) / 60_000
    val sign = if (minutes < 0) "-" else "+"
    val remainder = abs(minutes) % 60
    val suffix = if (remainder == 0) "" else ":" + remainder.toString().padStart(2, '0')
    return "GMT$sign${abs(minutes) / 60}$suffix"
}

/** Leave cells outside the displayed month blank, including on a six-week calendar. */
internal fun monthCells(month: YearMonth, firstWeekday: DayOfWeek): List<LocalDate?> {
    val leading = (month.atDay(1).dayOfWeek.value - firstWeekday.value + 7) % 7
    return List(42) { index ->
        val day = index - leading + 1
        if (month.isValidDay(day)) month.atDay(day) else null
    }
}

internal fun manualTimeTarget(
    automatic: Boolean,
    confirmedAt: Calendar,
    years: IntRange? = null,
    edit: Calendar.() -> Unit,
): Long? {
    if (automatic) return null
    // Reject nonexistent local times (DST gaps) and invalid dates instead of rolling
    // forward to a different hour or day. Leave the clock untouched on rejection.
    val candidate = (confirmedAt.clone() as Calendar).apply {
        isLenient = false
        edit()
    }
    return try {
        if (years != null && candidate[Calendar.YEAR] !in years) null else candidate.timeInMillis
    } catch (_: IllegalArgumentException) {
        null
    }
}

internal sealed interface Biometrics {
    data object Unavailable : Biometrics
    data class Sensors(val fingerprint: Boolean, val face: Boolean, val ready: Boolean) : Biometrics
}

// Only an absent or ineligible step is skipped. A service that is still starting must
// keep the saved page intact until the user chooses to retry or continue.
internal fun biometricStep(fingerprint: Boolean, face: Boolean, status: Int?): Biometrics? {
    if (!fingerprint && !face) return null
    return when (status) {
        null, BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE -> Biometrics.Unavailable
        BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> Biometrics.Sensors(fingerprint, face, false)
        BiometricManager.BIOMETRIC_SUCCESS -> Biometrics.Sensors(fingerprint, face, true)
        else -> null
    }
}

// BiometricEnrollBase in the pinned Settings. Skip is a navigation decision only.
// A completed flow may also represent face-only enrollment or a generic error dialog.
internal fun canLeaveFingerprintSetup(result: Int, state: Biometrics?, hasFingerprint: Boolean): Boolean =
    when (result) {
        Activity.RESULT_FIRST_USER + 1 -> true // RESULT_SKIP
        Activity.RESULT_FIRST_USER -> state is Biometrics.Sensors && state.ready &&
            state.fingerprint && hasFingerprint // RESULT_FINISHED
        else -> false
    }

internal enum class RecoveryChoice { UNSUPPORTED, SAVED, FAILED }

internal fun saveRecoveryPreference(
    supported: Boolean,
    enabled: Boolean,
    write: (String) -> Unit,
    read: () -> String
): RecoveryChoice {
    if (!supported) return RecoveryChoice.UNSUPPORTED
    val value = enabled.toString()
    return try {
        write(value)
        if (read() == value) RecoveryChoice.SAVED else RecoveryChoice.FAILED
    } catch (_: Exception) {
        RecoveryChoice.FAILED
    }
}
