// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.telephony.TelephonyManager as Phone
import android.telephony.euicc.EuiccManager as Euicc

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
    testActivationCodes()
    testEsimSteps()
}

private fun testActivationCodes() {
    fun valid(code: String, address: String = "") = parseActivationCode(code, address) as? ActivationCode.Valid
    fun problem(code: String, address: String = "") = (parseActivationCode(code, address) as? ActivationCode.Invalid)?.problem
    val full = "LPA:1\$smdp.example.com\$K2-1X7PR0-1F5V3QK"
    check(valid(full) == ActivationCode.Valid(full, false))
    // Pasted or wrapped text, a lower-case prefix and the bare SGP.22 form all normalize to LPA:1$.
    check(valid(" lpa:1\$smdp.example.com\$K2-1X7PR0-\n1F5V3QK ")?.encoded == "LPA:1\$smdp.example.com\$K2-1X7PR0-1F5V3QK")
    check(valid("1\$smdp.example.com\$ABC")?.encoded == "LPA:1\$smdp.example.com\$ABC")
    check(valid("LPA:1\$smdp.example.com\$")?.encoded == "LPA:1\$smdp.example.com\$")
    check(valid("LPA:1\$smdp.example.com:8443\$ABC") != null)
    check(valid("LPA:1\$smdp.example.com\$ABC\$1.3.6.1.4.1.31746\$1")?.confirmationRequired == true)
    check(valid("LPA:1\$smdp.example.com\$ABC\$\$1")?.confirmationRequired == true)
    check(valid("LPA:1\$smdp.example.com\$ABC\$1.3.6.1\$0")?.confirmationRequired == false)
    check(valid("LPA:1\$smdp.example.com\$ABC\$\$")?.confirmationRequired == false)
    // Manual entry: the matching ID with a separate SM-DP+ address.
    check(valid("K2-1X7PR0", " smdp.example.com ")?.encoded == "LPA:1\$smdp.example.com\$K2-1X7PR0")
    check(problem("K2-1X7PR0") == CodeProblem.ADDRESS)
    check(problem("K2-1X7PR0", "https://smdp.example.com") == CodeProblem.ADDRESS)
    check(problem("K2 1X7PR0\u00e9", "smdp.example.com") == CodeProblem.MATCHING_ID)
    check(problem("") == CodeProblem.EMPTY && problem(" \n ") == CodeProblem.EMPTY)
    check(problem("LPA:2\$smdp.example.com\$ABC") == CodeProblem.FORMAT)
    check(problem("LPA:1\$smdp.example.com") == CodeProblem.FORMAT)
    check(problem("LPA:1\$smdp.example.com\$ABC\$oid\$1") == CodeProblem.FORMAT)
    check(problem("LPA:1\$smdp.example.com\$ABC\$\$yes") == CodeProblem.FORMAT)
    for (host in listOf("", "localhost", "smdp..example.com", "-smdp.example.com", "smdp.example.com:0",
            "smdp.example.com:99999", "smdp.example.com:", "smdp.example.123", "smdp.exa_mple.com")) {
        check(problem("LPA:1\$$host\$ABC") == CodeProblem.ADDRESS) { host }
    }
    check(isFullActivationCode(" LPA:1\$x") && isFullActivationCode("1\$x") && !isFullActivationCode("K2-1X7PR0"))
    check(validConfirmationCode(" 1234 ") && !validConfirmationCode("") && !validConfirmationCode("12 34"))
}

private fun testEsimSteps() {
    val ok = Euicc.EMBEDDED_SUBSCRIPTION_RESULT_OK
    val resolvable = Euicc.EMBEDDED_SUBSCRIPTION_RESULT_RESOLVABLE_ERROR
    val error = Euicc.EMBEDDED_SUBSCRIPTION_RESULT_ERROR
    check(esimStep(ok, -1, null) == EsimStep.WAIT_FOR_SIM)
    val code = EsimResolution(RESOLVE_RESOLVABLE_ERRORS, RESOLVABLE_ERROR_CONFIRMATION_CODE)
    check(esimStep(resolvable, -1, code) == EsimStep.ASK_CONFIRMATION)
    check(esimStep(resolvable, -1, code.copy(confirmationRetried = true)) == EsimStep.WRONG_CONFIRMATION)
    check(esimStep(resolvable, -1, EsimResolution(RESOLVE_CONFIRMATION_CODE)) == EsimStep.ASK_CONFIRMATION)
    check(esimStep(resolvable, -1, EsimResolution(RESOLVE_CONFIRMATION_CODE, 0, true)) == EsimStep.WRONG_CONFIRMATION)
    // Consent the wizard can't give: policy rules (alone or with a code), another SIM, unreadable.
    for (resolution in listOf(
        EsimResolution(RESOLVE_RESOLVABLE_ERRORS, RESOLVABLE_ERROR_POLICY_RULES),
        EsimResolution(RESOLVE_RESOLVABLE_ERRORS, RESOLVABLE_ERROR_POLICY_RULES or RESOLVABLE_ERROR_CONFIRMATION_CODE),
        EsimResolution(RESOLVE_RESOLVABLE_ERRORS, 0),
        EsimResolution("android.service.euicc.action.RESOLVE_DEACTIVATE_SIM"),
        EsimResolution("android.service.euicc.action.RESOLVE_NO_PRIVILEGES"),
        EsimResolution(null),
    )) check(esimStep(resolvable, -1, resolution) == EsimStep.PLATFORM_RESOLUTION) { resolution.toString() }
    check(esimStep(resolvable, -1, null) == EsimStep.FAILED)
    check(esimStep(error, Euicc.ERROR_INVALID_ACTIVATION_CODE, null) == EsimStep.WRONG_CODE)
    check(esimStep(error, Euicc.ERROR_ADDRESS_MISSING, null) == EsimStep.WRONG_CODE)
    check(esimStep(error, Euicc.ERROR_INVALID_CONFIRMATION_CODE, null) == EsimStep.WRONG_CONFIRMATION)
    for (failure in listOf(-1, Euicc.ERROR_TIME_OUT, Euicc.ERROR_CONNECTION_ERROR, Euicc.ERROR_CARRIER_LOCKED,
            Euicc.ERROR_EUICC_INSUFFICIENT_MEMORY, Euicc.ERROR_OPERATION_BUSY)) {
        check(esimStep(error, failure, null) == EsimStep.FAILED)
    }
    // An unknown result code never counts as success.
    check(esimStep(7, -1, null) == EsimStep.FAILED)
}
