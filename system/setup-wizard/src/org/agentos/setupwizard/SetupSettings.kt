// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.hardware.biometrics.BiometricManager
import java.util.Calendar

internal fun manualTimeTarget(automatic: Boolean, confirmedAt: Calendar, edit: Calendar.() -> Unit): Long? =
    if (automatic) null else confirmedAt.apply(edit).timeInMillis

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
