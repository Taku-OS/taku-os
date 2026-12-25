// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

/** Settings are the durable state, including across a process death between the two writes. */
internal interface SetupSystem {
    fun verificationRequired(): Boolean
    fun deviceProvisioned(): Boolean
    fun userComplete(): Boolean
    fun userUnlocked(): Boolean
    fun provisionDevice(): Boolean
    fun completeUser(): Boolean
    fun restrictNavigation(restricted: Boolean)
    fun releaseHome()
}

internal enum class SetupStep { WAIT_UNLOCK, FINISH, VERIFY, HOME, RETRY }

internal fun SetupSystem.advance(confirmed: Boolean): SetupStep {
    if (verificationRequired()) {
        restrictNavigation(true)
        return SetupStep.VERIFY
    }
    val provisioned = deviceProvisioned()
    val complete = userComplete()
    if (!provisioned || !complete) {
        restrictNavigation(true)
        // Direct Boot can report a previously available SIM or biometric step as absent.
        // Don't resolve that step or write the user's progress until credential unlock.
        if (!userUnlocked()) return SetupStep.WAIT_UNLOCK
        if (!confirmed) return SetupStep.FINISH
        if (!provisioned && !provisionDevice()) return SetupStep.RETRY
        if (!complete && !completeUser()) return SetupStep.RETRY
        if (!deviceProvisioned() || !userComplete()) return SetupStep.RETRY
    }
    // Restore navigation while HOME can still show Retry. If retiring HOME fails,
    // keep Quickstep out of the recovery screen until the next handoff attempt.
    restrictNavigation(false)
    try {
        releaseHome()
    } catch (failure: RuntimeException) {
        restrictNavigation(true)
        throw failure
    }
    return SetupStep.HOME
}

// Stable handoff IDs, independent of enum ordinals. Android owns connection and credential substeps.
internal enum class Page(val id: String, val section: Int = -1) {
    WELCOME("01"), INFO("01.1"), ACCESS("01.2"),
    LANGUAGE("02", 0), WIFI("03", 1), SIM("04", 1),
    // eSIM detour from 04: add a plan, wait for the carrier, plan ready. Entered only from SIM.
    ESIM("D.4", 1), ESIM_ACTIVATING("D.5", 1), ESIM_READY("D.6", 1),
    TIME("05", 1),
    RESTORE("06", 2), LOCATION("07", 2), DIAGNOSTICS("08", 2),
    // D.1 (vendor device settings) is not offered: it could only open a non-Taku vendor screen.
    // D.2 follows diagnostics in the "apps & privacy" stage (Figma progress dot 3).
    RECOVERY_UPDATES("D.2", 2),
    LOCK("09", 3), NO_BIOMETRIC("D.3", 3), BIOMETRIC("11", 3), THEME("12", 4), NAVIGATION("13", 4), READY("14");

    fun move(forward: Boolean, available: (Page) -> Boolean): Page {
        if (this == INFO || this == ACCESS) return WELCOME
        // Back from the eSIM detour returns to the SIM page (or what precedes it once a SIM is ready).
        if (!forward && this in DETOUR) return if (available(SIM)) SIM else SIM.move(false, available)
        // The optional device screen has a return-to-lock action. Back from lock
        // bypasses it, so the user can still get back to diagnostics.
        if (!forward && this == RECOVERY_UPDATES) return LOCK
        val direction = if (forward) 1 else -1
        var index = ordinal + direction
        while (index in entries.indices) {
            val page = entries[index]
            val optional = page == RECOVERY_UPDATES || page == NO_BIOMETRIC
            if (page != INFO && page != ACCESS && page !in DETOUR && (forward || !optional) && available(page)) return page
            index += direction
        }
        return this
    }

    companion object {
        val DETOUR = setOf(ESIM, ESIM_ACTIVATING, ESIM_READY)

        fun restore(id: String?, available: (Page) -> Boolean): Page {
            // A step saved by an earlier build as D.1 resumes where D.1 used to lead.
            if (id == "D.1") return RECOVERY_UPDATES.takeIf(available) ?: LOCK
            val saved = entries.find { it.id == id } ?: return WELCOME
            if (available(saved)) return saved
            // A lock may have been removed while the confirmation wasn't visible.
            return if (saved == NO_BIOMETRIC) LOCK else saved.move(true, available)
        }
    }
}

internal fun isHomeSwipe(dx: Float, up: Float, density: Float) =
    up > 44f * density && up > kotlin.math.abs(dx)
