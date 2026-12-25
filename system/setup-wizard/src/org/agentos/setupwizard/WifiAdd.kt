// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.net.wifi.WifiConfiguration
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.TextView
import org.agentos.design.*

/**
 * "Add network" ([fixed] = null) and the enterprise sheet for a nearby EAP network: the wizard's
 * own form, never the Settings dialog. Secret entry is FLAG_SECURE and every field is private
 * (see [privateField]). [submit] receives a complete new profile; the caller checks saved ones.
 */
internal fun WizardUi.showWifiForm(
    fixed: AccessPoint?,
    support: WifiSupport,
    submit: (AccessPoint, WifiConfiguration) -> Unit,
) {
    var security = fixed?.security ?: WifiSecurity.PSK
    var method = EapMethod.PEAP
    var phase2 = Phase2.MSCHAPV2
    var ca = CaChoice.SYSTEM
    var hidden = false
    val choices = buildList {
        add(WifiSecurity.OPEN)
        if (support.owe) add(WifiSecurity.OWE)
        if (support.wep && support.wepAllowed) add(WifiSecurity.WEP)
        add(WifiSecurity.PSK)
        if (support.sae) add(WifiSecurity.SAE)
        add(WifiSecurity.EAP)
    }

    val sheet = TakuBottomSheet(dialogContext)
    sheet.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    val form = LinearLayout(dialogContext).apply { orientation = LinearLayout.VERTICAL }
    fun field(label: Int, secure: Boolean, type: Int = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS) =
        privateField(dialogContext, secure).apply {
            setLabel(text(label))
            if (!secure) editText.inputType = type
        }
    val ssid = field(R.string.network_ssid, false)
    val options = TakuListGroup(dialogContext)
    val domain = field(R.string.network_domain, false,
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
    val identity = field(R.string.network_identity, false)
    val anonymous = field(R.string.network_anonymous, false)
    val password = field(R.string.network_password, true)
    val note = TextView(dialogContext).apply {
        TakuTheme.text(this, TakuText.BODY_14, colors.labelsSecondary)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    val extras = TakuListGroup(dialogContext)
    val join = TakuButton(dialogContext).apply {
        hierarchy = TakuButtonHierarchy.PRIMARY
        text = this@showWifiForm.text(R.string.network_join)
        filterTouchesWhenObscured = true
    }

    fun spaced(view: View) = form.addView(view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
        if (form.childCount > 0) topMargin = dp(12)
    })
    if (fixed == null) spaced(ssid)
    spaced(options)
    for (view in listOf(domain, identity, anonymous, password, note)) spaced(view)
    if (fixed == null) {
        spaced(extras)
        WizardGroup(extras, false).toggle(text(R.string.network_hidden), false, text(R.string.network_hidden_hint)) {
            hidden = it
        }
    }
    spaced(join)

    fun <T> choose(title: Int, values: List<T>, selected: T, label: (T) -> String, pick: (T) -> Unit) {
        val chooser = TakuBottomSheet(dialogContext)
        val list = TakuListGroup(dialogContext)
        val group = WizardGroup(list, true)
        for (value in values) group.row(label(value), selected = value == selected) {
            if (!chooser.isShowing) return@row
            chooser.dismiss()
            pick(value)
        }
        chooser.setContent(text(title), list, text(R.string.setup_cancel))
        dialog(chooser)
    }

    lateinit var render: () -> Unit
    render = {
        val enterprise = security.family == WifiFamily.EAP
        val usable = enterprise && (method == EapMethod.PEAP || method == EapMethod.TTLS)
        options.removeAllRows()
        val rows = WizardGroup(options, false)
        if (fixed == null) rows.valueRow(text(R.string.network_security), securityLabel(security)) {
            choose(R.string.network_security, choices, security, { securityLabel(it) }) { security = it; render() }
        }
        if (enterprise) {
            rows.valueRow(text(R.string.network_eap_method), methodLabel(method)) {
                choose(R.string.network_eap_method, EapMethod.entries, method, { methodLabel(it) }) {
                    method = it
                    if (phase2 !in phase2Options(it)) phase2Options(it).firstOrNull()?.let { first -> phase2 = first }
                    render()
                }
            }
            if (usable) {
                rows.valueRow(text(R.string.network_phase2), phase2Label(phase2)) {
                    choose(R.string.network_phase2, phase2Options(method), phase2, { phase2Label(it) }) { phase2 = it; render() }
                }
                rows.valueRow(text(R.string.network_ca), caLabel(ca)) {
                    choose(R.string.network_ca, caOptions(support.tofu), ca, { caLabel(it) }) { ca = it; render() }
                }
            }
        }
        options.visibility = if (fixed == null || enterprise) View.VISIBLE else View.GONE
        domain.visibility = if (usable && ca == CaChoice.SYSTEM) View.VISIBLE else View.GONE
        identity.visibility = if (usable) View.VISIBLE else View.GONE
        anonymous.visibility = identity.visibility
        password.visibility = if (security.personal || usable) View.VISIBLE else View.GONE
        val explanation = when {
            !enterprise -> null
            method == EapMethod.TLS -> R.string.network_certificate_hint
            method == EapMethod.SIM -> R.string.network_eap_sim_hint
            else -> R.string.network_ca_hint
        }
        note.text = explanation?.let { text(it) }
        note.visibility = if (explanation == null) View.GONE else View.VISIBLE
        join.isEnabled = !enterprise || usable
        for (view in listOf(ssid, domain, identity, anonymous, password)) view.setError(null)
    }
    render()

    password.editText.imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
    password.editText.setOnEditorActionListener { _, action, _ -> action == EditorInfo.IME_ACTION_DONE && join.performClick() }

    join.setOnClickListener {
        if (!active || !sheet.isShowing) return@setOnClickListener
        for (view in listOf(ssid, domain, identity, anonymous, password)) view.setError(null)
        val name = fixed?.ssid ?: ssid.editText.text.toString()
        if (fixed == null && !validSsid(ssid.editText.text)) return@setOnClickListener ssid.setError(text(R.string.network_ssid_invalid))
        val ap = AccessPoint(name, security, hidden = fixed?.hidden ?: hidden)
        val config = newNetwork(ap) ?: return@setOnClickListener
        val secret = password.editText.text
        when {
            security.personal -> {
                if (!validWifiPassword(security, secret)) return@setOnClickListener password.setError(text(R.string.network_password_invalid))
                config.setKey(security, wifiKeyValue(security, secret))
            }
            security.family == WifiFamily.EAP -> {
                when (eapProblem(method, phase2, ca, support.tofu, domain.editText.text, identity.editText.text, secret)) {
                    null -> Unit
                    EapProblem.DOMAIN -> return@setOnClickListener domain.setError(text(R.string.network_domain_invalid))
                    EapProblem.IDENTITY -> return@setOnClickListener identity.setError(text(R.string.network_identity_invalid))
                    EapProblem.PASSWORD -> return@setOnClickListener password.setError(text(R.string.network_password_invalid))
                    else -> return@setOnClickListener // TLS, SIM: the note explains, Join is disabled.
                }
                val settings = EapSettings(method, phase2, ca, domain.editText.text.toString(),
                    identity.editText.text.toString(), anonymous.editText.text.toString())
                if (!config.applyEap(settings, secret.toString())) {
                    return@setOnClickListener note.run {
                        text = this@showWifiForm.text(R.string.network_validation_unavailable)
                        visibility = View.VISIBLE
                    }
                }
            }
        }
        password.editText.setText("")
        sheet.dismiss()
        submit(ap, config)
    }

    sheet.setContent(if (fixed == null) text(R.string.network_add_title) else text(R.string.network_join_title, fixed.ssid),
        form, text(R.string.setup_cancel))
    dialog(sheet)
    (if (fixed == null) ssid else identity).editText.requestFocus()
}
