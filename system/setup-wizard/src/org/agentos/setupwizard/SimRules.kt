// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.telephony.TelephonyManager

internal enum class Sim { READY, ABSENT, CHECKING, LOCKED, ERROR }

// An inactive empty slot can report UNKNOWN even after telephony has announced ABSENT.
// A single sticky broadcast cannot describe multiple slots or override a known card state.
internal fun confirmsEmptySlot(
    supportedModems: Int,
    airplaneMode: Boolean,
    hasCard: Boolean,
    slot: Int,
    reportedState: String?,
) = supportedModems == 1 && !airplaneMode && !hasCard && slot == 0 && reportedState == "ABSENT"

// A NOT_READY modem can represent an idle eSIM, a loading profile or a physical card.
// Only probe a single unresolved port when every other modem is known to be empty.
internal fun classifySims(
    states: List<Int>,
    emptyEuicc: (Int) -> Boolean = { false },
    confirmEmpty: () -> Boolean,
): Sim {
    return when {
        TelephonyManager.SIM_STATE_READY in states -> Sim.READY
        states.any { it == TelephonyManager.SIM_STATE_PIN_REQUIRED ||
            it == TelephonyManager.SIM_STATE_PUK_REQUIRED ||
            it == TelephonyManager.SIM_STATE_NETWORK_LOCKED } -> Sim.LOCKED
        states.isNotEmpty() && states.all { it == TelephonyManager.SIM_STATE_ABSENT } -> Sim.ABSENT
        states.count { it != TelephonyManager.SIM_STATE_ABSENT } == 1 &&
            TelephonyManager.SIM_STATE_NOT_READY in states &&
            emptyEuicc(states.indexOf(TelephonyManager.SIM_STATE_NOT_READY)) -> Sim.ABSENT
        states.singleOrNull() == TelephonyManager.SIM_STATE_UNKNOWN && confirmEmpty() -> Sim.ABSENT
        states.any { it == TelephonyManager.SIM_STATE_UNKNOWN ||
            it == TelephonyManager.SIM_STATE_NOT_READY } -> Sim.CHECKING
        else -> Sim.ERROR
    }
}
