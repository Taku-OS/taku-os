// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.telephony.TelephonyManager
import android.telephony.euicc.EuiccManager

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

// --- eSIM activation (D.4–D.7) ---------------------------------------------------------------
// GSMA SGP.22 4.1: LPA:1$<SM-DP+ address>$<matching ID>[$<SM-DP+ OID>[$<confirmation code
// required flag>]]. Carriers print the same text under the QR code, or give the SM-DP+ address
// and the matching ID ("activation code") separately for manual entry.

internal enum class CodeProblem { EMPTY, FORMAT, ADDRESS, MATCHING_ID }

internal sealed interface ActivationCode {
    /** [encoded] is what DownloadableSubscription expects; it is never logged or written to disk. */
    data class Valid(val encoded: String, val confirmationRequired: Boolean) : ActivationCode
    data class Invalid(val problem: CodeProblem) : ActivationCode
}

private val hostLabel = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")
private val tld = Regex("[A-Za-z][A-Za-z0-9-]*")
private val oid = Regex("[0-9]+(?:\\.[0-9]+)+")
// SGP.22 asks for upper-case letters, digits and '-'. Reject only what can't be a token (the '$'
// delimiter, spaces, non-ASCII) so a carrier's slightly off-spec code still reaches its server.
private val matchingId = Regex("[!-#%-~]{1,255}")
private val confirmation = Regex("[!-~]{1,255}")

/** A fully qualified SM-DP+ host name, optionally with a port. */
internal fun validSmdpAddress(value: String): Boolean {
    val host = value.substringBefore(':')
    val port = value.substringAfter(':', "")
    if (value.contains(':') && (port.isEmpty() || port.length > 5 || !port.all(Char::isDigit) ||
            port.toInt() !in 1..65535)) return false
    val labels = host.split('.')
    return host.length in 4..253 && labels.size >= 2 && labels.all(hostLabel::matches) && tld.matches(labels.last())
}

/** The code field holds the full LPA text, so the separate SM-DP+ address field isn't needed. */
internal fun isFullActivationCode(code: String): Boolean {
    val text = code.filterNot(Char::isWhitespace)
    return text.startsWith("LPA:", ignoreCase = true) || text.startsWith("1$")
}

/** Whitespace from a paste or a wrapped line is dropped: a valid code contains none. */
internal fun parseActivationCode(code: String, address: String = ""): ActivationCode {
    val text = code.filterNot(Char::isWhitespace)
    if (text.isEmpty()) return ActivationCode.Invalid(CodeProblem.EMPTY)
    if (!isFullActivationCode(text)) {
        val host = address.trim()
        if (!validSmdpAddress(host)) return ActivationCode.Invalid(CodeProblem.ADDRESS)
        if (!matchingId.matches(text)) return ActivationCode.Invalid(CodeProblem.MATCHING_ID)
        return ActivationCode.Valid("LPA:1$$host$$text", confirmationRequired = false)
    }
    val body = if (text.startsWith("LPA:", ignoreCase = true)) text.substring(4) else text
    val fields = body.split('$')
    if (fields.size < 3 || fields[0] != "1") return ActivationCode.Invalid(CodeProblem.FORMAT)
    if (!validSmdpAddress(fields[1])) return ActivationCode.Invalid(CodeProblem.ADDRESS)
    // An empty matching ID is valid: the SM-DP+ then looks up a profile for this EID.
    if (fields[2].isNotEmpty() && !matchingId.matches(fields[2])) return ActivationCode.Invalid(CodeProblem.MATCHING_ID)
    if (fields.getOrElse(3) { "" }.let { it.isNotEmpty() && !oid.matches(it) }) return ActivationCode.Invalid(CodeProblem.FORMAT)
    val flag = fields.getOrElse(4) { "" }
    if (flag !in setOf("", "0", "1")) return ActivationCode.Invalid(CodeProblem.FORMAT)
    return ActivationCode.Valid("LPA:$body", confirmationRequired = flag == "1")
}

internal fun validConfirmationCode(code: String) = confirmation.matches(code.trim())

// android.service.euicc.EuiccService is a system API; the development APK can't reference it.
internal const val RESOLVE_CONFIRMATION_CODE = "android.service.euicc.action.RESOLVE_CONFIRMATION_CODE"
internal const val RESOLVE_RESOLVABLE_ERRORS = "android.service.euicc.action.RESOLVE_RESOLVABLE_ERRORS"
internal const val RESOLVABLE_ERROR_CONFIRMATION_CODE = 1
internal const val RESOLVABLE_ERROR_POLICY_RULES = 1 shl 1

/**
 * What EuiccController wrapped in the resolution PendingIntent of a RESOLVABLE_ERROR result.
 * [action] is null when the wrapped intent couldn't be read.
 */
internal data class EsimResolution(val action: String?, val errors: Int = 0, val confirmationRetried: Boolean = false)

internal enum class EsimStep {
    /** Downloaded and switched: D.5 waits for the SIM to report ready. */
    WAIT_FOR_SIM,
    /** Back to D.4 for the carrier's confirmation code, then a new download with it. */
    ASK_CONFIRMATION, WRONG_CONFIRMATION, WRONG_CODE,
    /** Consent the wizard can't give for the user: another SIM to switch off, profile policy rules. */
    PLATFORM_RESOLUTION,
    /** D.7. */
    FAILED,
}

internal fun esimStep(resultCode: Int, errorCode: Int, resolution: EsimResolution?): EsimStep = when (resultCode) {
    EuiccManager.EMBEDDED_SUBSCRIPTION_RESULT_OK -> EsimStep.WAIT_FOR_SIM
    EuiccManager.EMBEDDED_SUBSCRIPTION_RESULT_RESOLVABLE_ERROR -> when {
        resolution == null -> EsimStep.FAILED
        resolution.action == RESOLVE_CONFIRMATION_CODE ||
            (resolution.action == RESOLVE_RESOLVABLE_ERRORS && resolution.errors == RESOLVABLE_ERROR_CONFIRMATION_CODE) ->
            if (resolution.confirmationRetried) EsimStep.WRONG_CONFIRMATION else EsimStep.ASK_CONFIRMATION
        else -> EsimStep.PLATFORM_RESOLUTION
    }
    else -> when (errorCode) {
        EuiccManager.ERROR_INVALID_ACTIVATION_CODE, EuiccManager.ERROR_ADDRESS_MISSING -> EsimStep.WRONG_CODE
        EuiccManager.ERROR_INVALID_CONFIRMATION_CODE -> EsimStep.WRONG_CONFIRMATION
        else -> EsimStep.FAILED
    }
}
