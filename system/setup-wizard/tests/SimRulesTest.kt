// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.telephony.TelephonyManager as Phone

internal fun testSimRules() {
    val unknown = listOf(Phone.SIM_STATE_UNKNOWN)
    check(classifySims(unknown) { confirmsEmptySlot(1, false, false, 0, "ABSENT") } == Sim.ABSENT)
    check(classifySims(unknown) { false } == Sim.CHECKING)
    check(!confirmsEmptySlot(2, false, false, 0, "ABSENT"))
    check(!confirmsEmptySlot(1, true, false, 0, "ABSENT"))
    check(!confirmsEmptySlot(1, false, true, 0, "ABSENT"))
    for (slot in listOf(-1, 1)) check(!confirmsEmptySlot(1, false, false, slot, "ABSENT"))
    for (status in listOf(null, "UNKNOWN", "NOT_READY", "LOADED", "LOCKED", "CARD_IO_ERROR")) {
        check(!confirmsEmptySlot(1, false, false, 0, status))
    }
    val absent = Phone.SIM_STATE_ABSENT
    val pending = Phone.SIM_STATE_NOT_READY
    fun withIdlePort(vararg slots: Int) = classifySims(slots.toList(), { it == 1 }) { false }
    check(withIdlePort(absent, pending) == Sim.ABSENT)
    check(withIdlePort(pending, absent) == Sim.CHECKING)
    check(withIdlePort(pending, pending) == Sim.CHECKING)
    check(withIdlePort(Phone.SIM_STATE_UNKNOWN, pending) == Sim.CHECKING)
    check(withIdlePort(Phone.SIM_STATE_CARD_IO_ERROR, pending) != Sim.ABSENT)
    check(withIdlePort(Phone.SIM_STATE_PIN_REQUIRED, pending) == Sim.LOCKED)
    check(withIdlePort(Phone.SIM_STATE_READY, pending) == Sim.READY)
    check(classifySims(listOf(absent, pending)) { false } == Sim.CHECKING)
    fun normal(vararg states: Int) = classifySims(states.toList()) { error("Unexpected secondary query") }
    check(normal() == Sim.ERROR)
    check(normal(Phone.SIM_STATE_CARD_IO_ERROR) == Sim.ERROR)
    check(normal(Phone.SIM_STATE_NOT_READY) == Sim.CHECKING)
    check(normal(Phone.SIM_STATE_PIN_REQUIRED) == Sim.LOCKED)
    check(normal(Phone.SIM_STATE_UNKNOWN, Phone.SIM_STATE_PUK_REQUIRED) == Sim.LOCKED)
    check(normal(Phone.SIM_STATE_UNKNOWN, Phone.SIM_STATE_UNKNOWN) == Sim.CHECKING)
    check(normal(Phone.SIM_STATE_READY) == Sim.READY)
    check(normal(Phone.SIM_STATE_ABSENT) == Sim.ABSENT)
    check(normal(Phone.SIM_STATE_ABSENT, Phone.SIM_STATE_UNKNOWN) == Sim.CHECKING)
    check(normal(Phone.SIM_STATE_ABSENT, Phone.SIM_STATE_ABSENT) == Sim.ABSENT)
    check(normal(Phone.SIM_STATE_UNKNOWN, Phone.SIM_STATE_READY) == Sim.READY)
}
